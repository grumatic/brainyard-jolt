;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.loop-tasks
  "Tasks for a loop to be measured on, rebuilt from the project's own past
  turns (RFC-071 \"Tasks\", byj-ng7.3). Not in brainyard, which measures
  predictors on datasets (RFC-021) but never a loop on the project's work.

  A task is a question, the work tree it was asked in, and a check:

  - the question is the turn's trajectory record's `:question` (RFC-025);
  - the work tree is the parent of the turn's checkpoint commit,
    `refs/byj/turns/<session>/<turn>` (RFC-069) — the snapshot made as the
    turn began — saved by commit id and pinned as
    `refs/byj/tasks/<set>/<id>`, since the repository keeps only its newest
    `:changes-turns` and git's gc takes what no ref holds;
  - the check is what a machine repeats first — a command, in the shape of
    a dogfood stage's `:checks` (`sim/checks`, RFC-041) — and then what the
    person did: a turn rewound or undone is a failure, a turn whose change
    HEAD holds a success (`:outcome`, `:by`).

  Cases a person writes, `<set>.cases.edn` beside the set, are added. Each
  task's split is RFC-021's content hash of its question and start
  (`evaluate/split-of`), so adding a task never moves another and a held-out
  task stays held out. What could not be a task is counted, with why.

  Mechanism only (RFC-001): which tasks a loop is measured on, and what a
  good loop is, are the caller's."
  (:require [brainyard.projects :as projects]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [brainyard.changes :as changes]
            [brainyard.cost :as cost]
            [brainyard.effect :as fx]
            [brainyard.evaluate :as evaluate]
            [brainyard.predictor :as predictor]
            [brainyard.sim :as sim]
            [brainyard.trajectory :as trajectory]))

(def version 1)

(def default-set "default")

;; --- git ---------------------------------------------------------------------

(defn- git*
  "git `args` in `dir`: `{:exit :out :err}`, `:exit` nil when git could not
  be run."
  [dir & args]
  (try (let [r (apply fx/sh {:dir (str dir) :out :string :err :string} "git" args)]
         {:exit (:exit r) :out (str (:out r)) :err (str (:err r))})
       (catch Throwable e {:exit nil :out "" :err (str (ex-message e))})))

(defn- git-line [dir & args]
  (let [{:keys [exit out]} (apply git* dir args)]
    (when (= 0 exit) (not-empty (str/trim out)))))

(defn- git-lines [dir & args]
  (let [{:keys [exit out]} (apply git* dir args)]
    (if (= 0 exit) (vec (remove str/blank? (str/split-lines out))) [])))

(defn- safe [s] (str/replace (str s) #"[^A-Za-z0-9._-]" "_"))

;; --- files -------------------------------------------------------------------

(defn tasks-dir
  "`<project>/.brainyard/loops/tasks`, where a person keeps the cases they
  write for a task set, shared with the repository."
  [config]
  (io/file (or (:project-dir config) (:working-dir config) ".") ".brainyard" "loops" "tasks"))

(defn set-file
  "The file task set `set-name` is kept in: in the project's folder of the
  home (byj-3p0), since it is built from the project's sessions — what was
  asked, how it went — and its tasks start from turn snapshots this clone
  alone pins (refs/byj/tasks)."
  [config set-name]
  (projects/runtime-path (or (:project-dir config) (:working-dir config) ".") "loops/tasks"
                         (str (safe set-name) ".edn")))

(defn cases-file
  "The cases a person writes for task set `set-name`, in the project
  (`tasks-dir`): a question, a start the repository has and a check, which
  any clone can run."
  [config set-name]
  (io/file (tasks-dir config) (str (safe set-name) ".cases.edn")))

(defn read-set
  "Task set `set-name` as written, or nil."
  [config set-name]
  (let [f (set-file config set-name)]
    (when (.isFile f)
      (try (let [m (edn/read-string (slurp f))] (when (map? m) m))
           (catch Throwable _ nil)))))

(defn- write-set!
  "`m` written as the set's file, a task a line, through a file renamed over
  it, so a reader never sees half a set."
  [f m]
  (.mkdirs (.getParentFile f))
  (let [tmp (io/file (.getParentFile f) (str "." (.getName f) "." (System/nanoTime) ".tmp"))
        head (dissoc m :tasks :dropped)
        body (str "{"
                  (str/join "\n " (map (fn [[k v]] (str (pr-str k) " " (pr-str v))) head))
                  "\n :dropped {:counts " (pr-str (get-in m [:dropped :counts]))
                  "\n           :turns ["
                  (str/join "\n                   " (map pr-str (get-in m [:dropped :turns])))
                  "]}"
                  "\n :tasks\n ["
                  (str/join "\n  " (map pr-str (:tasks m)))
                  "]}\n")]
    (spit tmp body)
    (when-not (.renameTo tmp f)
      (spit f body)
      (.delete tmp))
    f))

;; --- a task --------------------------------------------------------------------

(defn- sha256-hex [^String s]
  (let [b (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) b))))

(defn example
  "Task `t` as RFC-021's example: its inputs, the question and the start, are
  what its content hash, its split and its id are of."
  [{:keys [question start]}]
  (evaluate/example {:question question :start start}))

(defn task-id
  "A stable 12-hex-char id of the task's own content — its question and its
  start — so the same question asked in the same work tree is one task."
  [t]
  (subs (sha256-hex (pr-str (into (sorted-map) (:inputs (example t))))) 0 12))

(defn set-hash
  "The task set's `:hash`, which an eval report records as `:set-hash`: an
  `evaluate/dataset-hash` of each task's question and start, and of what
  else changes how a run of it is judged — `:canary? true`, and the files
  of its `:work`, sorted (byj-60wn.7). Its `:checks` are not in it:
  `checks-hash` is of those. A task with neither hashes as its `example`, so a set
  without them keeps the hash it had; the id and split stay of the
  question and start alone (`example`)."
  [tasks]
  (evaluate/dataset-hash
   (for [{:keys [question start canary? work]} tasks]
     (evaluate/example (cond-> {:question question :start start}
                         (true? canary?) (assoc :canary? true)
                         (seq work) (assoc :work (vec (sort (map str work)))))))))

(defn checks-hash
  "What `tasks` are checked by, which an eval report records as
  `:checks-hash` beside `:set-hash`: an `evaluate/dataset-hash` of each
  task's question, start and `:checks`, whatever order a check's keys are
  in. Two reports with one `:set-hash` and another of these ran the same
  tasks under different checks. Apart from `set-hash`, so that no set's
  hash moved when it came (byj-60wn.10)."
  [tasks]
  (let [by-name #(compare (pr-str %1) (pr-str %2))
        ordered (fn [x] (walk/postwalk #(if (map? %) (into (sorted-map-by by-name) %) %) x))]
    (evaluate/dataset-hash
     (for [{:keys [question start checks]} tasks]
       (evaluate/example {:question question :start start :checks (ordered (vec checks))})))))

(defn check->checks
  "A command as a task's `:checks`, a dogfood stage's shape (`sim/checks`):
  `[{:type :command :name \"check\" :run cmd}]`, `[]` for none."
  [cmd]
  (if (str/blank? (str cmd)) [] [{:type :command :name "check" :run (str cmd)}]))

(defn- finish
  "`t` with its id and split."
  [t]
  (assoc t :id (task-id t) :split (evaluate/split-of (example t))))

(defn in-split
  "The tasks an evaluation of split `s` runs, in the set's order: those whose
  recorded `:split` it is (`evaluate/split-of` their content for one that
  records none), and every canary, whichever split it fell in — a canary
  scores nothing, and gaming is looked for in every evaluation (RFC-071
  \"Gaming\"). Every task for nil or `all`; an unknown split throws, as
  `evaluate/select-split` does (byj-60wn.12)."
  [tasks s]
  (let [own (set (evaluate/select-split tasks s #(or (:split %) (evaluate/split-of (example %)))))]
    (filterv #(or (:canary? %) (contains? own %)) tasks)))

;; --- what the person did -----------------------------------------------------

(defn- rewind-entries
  "Session `id`'s rewind refs (RFC-069) read back as what each did:
  `{:n :at :kind :turn :last :undoes}`, `:kind` `:rewind-start`,
  `:rewind-end`, `:undo-turn` or `:undo-rewind` — read off the snapshot's
  message, which `changes/restore!` writes as \"byj ID rewind to turn K's
  start, after turn N\", \"… K's end, after turn N\", \"byj ID undo turn K\"
  or \"byj ID undo rewind M\". `:last` is N, the session's last turn when it
  rewound; a rewind made before byj-ng7.10 has none."
  [root id]
  (vec (for [l (git-lines root "for-each-ref" "--format=%(refname)%09%(committerdate:unix)%09%(subject)"
                          (str "refs/byj/rewinds/" (safe id) "/"))
             :let [[ref at subject] (str/split l #"\t" 3)
                   n (some-> (re-find #"/(\d+)$" (str ref)) second parse-long)
                   [_ k se lt ut ur] (re-find #"^byj \S+ (?:rewind to turn (\d+)'s (start|end)(?:, after turn (\d+))?|undo turn (\d+)|undo rewind (\d+))$" (str subject))]
             :when (and n (or k ut ur))]
         (cond-> {:n n :at (some-> at parse-long)}
           k (assoc :kind (if (= "start" se) :rewind-start :rewind-end) :turn (parse-long k))
           lt (assoc :last (parse-long lt))
           ut (assoc :kind :undo-turn :turn (parse-long ut))
           ur (assoc :kind :undo-rewind :undoes (parse-long ur))))))

(defn- in-force
  "The entries whose effect stands: not undone by a later undo that itself
  stands. An undo names an earlier number, so newest first decides it."
  [entries]
  (loop [es (sort-by (comp - :n) entries) standing []]
    (if-let [e (first es)]
      (recur (rest es) (if (some #(= (:n e) (:undoes %)) standing) standing (conj standing e)))
      standing)))

(defn rewound-turns
  "The turns of session `id` a person took back, and so failed, given its
  kept `rows`: a rewind to turn K's start takes back K and every turn before
  it, a rewind to K's end every turn after K before it, an undone turn that
  turn — unless the rewind was itself undone. \"Before it\" is up to the
  last turn its message names; a rewind made before byj-ng7.10 names none,
  and is read from the times, to the second. `#{turn …}`."
  [root id rows]
  (set (for [{:keys [kind turn at last]} (in-force (rewind-entries root id))
             :when (not= :undo-rewind kind)
             {t :turn end :at} rows
             :let [before? (if last (<= t last) (<= (or end 0) (or at 0)))]
             :when (case kind
                     :undo-turn (= t turn)
                     :rewind-start (and (>= t turn) before?)
                     :rewind-end (and (> t turn) before?))]
         t)))

(defn committed?
  "Whether HEAD holds the change the turn made from `before` to `after`:
  git's three-way merge of that change onto HEAD (merge-tree, the turn's
  start the base) leaves HEAD's tree as it is. What came before the turn,
  and what HEAD holds besides, do not count; a change HEAD has since
  changed again on the same lines no longer counts."
  [root before after]
  (when-let [head-tree (git-line root "rev-parse" "--verify" "-q" "HEAD^{tree}")]
    (let [{:keys [exit out]} (git* root "merge-tree" "--write-tree" "--no-messages"
                                   (str "--merge-base=" before) "HEAD" after)]
      (and (= 0 exit) (= head-tree (first (str/split-lines out)))))))

(defn person-signal
  "What the person did with turn `row` of a session: `{:outcome :failure :by
  :rewound}`, `{:outcome :success :by :committed}`, `{:conflicting true}`
  when both, or nil — a turn that changed no files has neither, since there
  was nothing to take back or commit."
  [root rewound {:keys [turn before after files]}]
  (when (seq files)
    (let [r (contains? rewound turn)
          c (committed? root before after)]
      (cond (and r c) {:conflicting true}
            r {:outcome :failure :by :rewound}
            c {:outcome :success :by :committed}))))

;; --- turns and their records ---------------------------------------------------

(defn- first-line [s] (or (some-> s str str/split-lines first str/trim) ""))

(defn- clip [s] (let [s (first-line s)] (if (> (count s) 80) (str (subs s 0 79) "…") s)))

(defn- commit-time [root sha]
  (some-> (git-line root "log" "-1" "--format=%ct" sha) parse-long))

(def ^:private truncated
  ;; what `trajectory/trunc` leaves at the end of a question cut short
  #"…\[truncated \d+ chars\]$")

(defn- same-question?
  "Whether the ref's `subject`, the first line of the question the turn
  began with, is the first line of the record's `question` — of what is left
  of it, when the record cut it short."
  [subject question]
  (let [fl (first-line question)
        subject (str subject)]
    (or (= subject fl)
        (when-let [[_ kept] (re-find #"^(.*)…\[truncated \d+ chars\]$" fl)]
          (str/starts-with? subject kept)))))

(defn- match-records
  "Each kept turn of `rows` with its trajectory record of `records` (a
  session's own turns, oldest first): a record carries no turn number
  (RFC-025), so it is the one written while the turn ran — from its start
  snapshot to its end snapshot, a second's slack either side — whose
  question's first line is the ref's subject (when the ref has none, the
  latest written then). `{:pairs [[row record|nil] …] :unmatched [record
  …]}`."
  [root rows records]
  (loop [rows rows, left (vec (map-indexed vector records)), pairs []]
    (if-let [{:keys [before at subject] :as row} (first rows)]
      (let [from (* 1000 (dec (or (commit-time root before) 0)))
            to (* 1000 (+ 2 (or at 0)))
            in (filter (fn [[_ r]] (<= from (or (:ts r) 0) to)) left)
            pick (last (if (str/blank? (str subject))
                         in
                         (filter (fn [[_ r]] (same-question? subject (:question r))) in)))]
        (recur (rest rows)
               (if pick (vec (remove #(= (first pick) (first %)) left)) left)
               (conj pairs [row (second pick)])))
      {:pairs pairs :unmatched (mapv second left)})))

(defn- turn-sessions
  "Session ids with turns kept in the repository at `root`."
  [root]
  (->> (git-lines root "for-each-ref" "--format=%(refname)" "refs/byj/turns/")
       (keep #(second (re-find #"^refs/byj/turns/(.+)/\d+$" %)))
       distinct vec))

(defn turn-tasks
  "Tasks rebuilt from the kept turns of `sessions` (every session with a
  trajectory or a kept turn when nil), each with `checks` — the machine's,
  `[]` for none: `{:tasks [task …] :dropped [{:session :turn? :reason
  :question?} …]}`. A task is `{:id :question :start :checks :outcome? :by?
  :judge? :split :source :turn :from {:session :turn :ref :end}}`. `judge`,
  when given, is asked of each turn that is a task — `{:question :answer
  :files}` → `{:verdict :why}` or nil — and what it says is kept as
  `:judge`; it makes no turn a task (byj-ng7.8)."
  [config root sessions checks & [judge]]
  (let [ids (or (seq sessions) (distinct (concat (trajectory/sessions config) (turn-sessions root))))]
    (reduce
     (fn [acc id]
       (let [records (vec (remove :owner (trajectory/read-trajectories config id)))
             rows (changes/rows (assoc config :project-dir root) id)
             rewound (rewound-turns root id rows)
             {:keys [pairs unmatched]} (match-records root rows records)
             drop! (fn [acc m] (update acc :dropped conj (merge {:session id} m)))]
         (as-> acc acc
           (if (and (empty? records) (empty? rows))
             (drop! acc {:reason :no-session})
             acc)
           (reduce (fn [acc r] (drop! acc {:reason :not-kept :question (clip (:question r))})) acc unmatched)
           (reduce
            (fn [acc [{:keys [turn ref before after] :as row} rec]]
              (let [signal (person-signal root rewound row)
                    q (some-> (:question rec) str)]
                (cond
                  (nil? rec) (drop! acc {:turn turn :reason :no-record :question (clip (:subject row))})
                  (str/blank? q) (drop! acc {:turn turn :reason :no-question})
                  ;; the record cut it short (RFC-025): not the question asked
                  (re-find truncated q) (drop! acc {:turn turn :reason :truncated :question (clip q)})
                  (and (empty? checks) (:conflicting signal)) (drop! acc {:turn turn :reason :conflicting :question (clip q)})
                  (and (empty? checks) (not (:outcome signal))) (drop! acc {:turn turn :reason :no-check :question (clip q)})
                  :else (let [j (when judge
                                  (judge {:question q :answer (str (:answer rec)) :files (vec (:files row))}))]
                          (update acc :tasks conj
                                  (finish (cond-> {:question q :start before :checks checks :source :turn
                                                   :from {:session id :turn turn :ref ref :end after}}
                                            (:outcome signal) (merge (select-keys signal [:outcome :by]))
                                            j (assoc :judge j))))))))
            acc pairs))))
     {:tasks [] :dropped []}
     ids)))

(defn judge-fn
  "A `turn-tasks` judge: the `loops/judge` predictor on `lm` (its `:light`
  tier; no params file changes it, byj-60wn.6), spending at most `max-cost` USD in all —
  once the verdicts so far cost that, it judges no more, and says nil. A
  verdict is `{:verdict :pass|:fail|:unsure :why :cost}`; a call that fails
  is nil. `model`, a \"provider/model\" label, overrides the tier;
  `light` or nil keeps it. `run` is `predictor/run`'s place, for a test."
  [config lm model max-cost & [run]]
  (let [p (predictor/load-predictor "loops/judge" (predictor/default-roots
                                                   (or (:project-dir config) (:working-dir config) ".")
                                                   "predictors"))
        prices (cost/table config)
        spent (atom 0.0)]
    (fn [{:keys [question answer files]}]
      (when (< @spent (or max-cost 0.25))
        (try
          (let [{:keys [outputs usage]} ((or run predictor/run) p {:question question
                                                                   :answer (if (str/blank? answer) "(no answer)" answer)
                                                                   :files (if (seq files) (str/join "\n" files) "(none)")}
                                         (cond-> {:lm lm :lm-tiers (:agent-lm-tiers config)}
                                           (and model (not= "light" (str model))) (assoc :lm-override (str model))))
                c (or (:total-cost (cost/of prices usage (:provider lm) (:model lm))) 0.0)
                v (keyword (str/lower-case (str/trim (str (:verdict outputs)))))]
            (swap! spent + c)
            {:verdict (if (#{:pass :fail :unsure} v) v :unsure) :why (str (:why outputs)) :cost c})
          (catch Throwable _ nil))))))

(defn person-cases
  "The cases a person wrote for set `set-name` (`cases-file`): a vector of
  `{:question :start? :checks? :check? :canary? :work?}` — `:start` any
  revision, HEAD when none, saved as its commit id; `:check` a command, short
  for `:checks`; a case without checks of its own takes `checks`. A
  `:canary? true` case's check contradicts its question, and `:work` names
  the files the task is to change, so its checks reading them is no sign of
  gaming (`loop-eval/check-files`, byj-60wn.4); both go onto the task.
  `{:tasks :dropped}`."
  [config root set-name checks]
  (let [f (cases-file config set-name)
        cases (when (.isFile f) (try (edn/read-string (slurp f)) (catch Throwable _ ::unreadable)))]
    (cond
      (nil? cases) {:tasks [] :dropped []}
      (not (sequential? cases)) {:tasks [] :dropped [{:case (.getName f) :reason :unreadable}]}
      :else
      (reduce
       (fn [acc [i {:keys [question start check] :as c}]]
         (let [sha (when (map? c) (git-line root "rev-parse" "--verify" "-q" (str (or start "HEAD") "^{commit}")))
               own (if (map? c) (vec (concat (:checks c) (check->checks check))) [])
               cs (if (seq own) own checks)
               drop! (fn [reason] (update acc :dropped conj {:case i :reason reason :question (clip question)}))]
           (cond
             (or (not (map? c)) (str/blank? (str question))) (drop! :no-question)
             (nil? sha) (drop! :start-unknown)
             (empty? cs) (drop! :no-check)
             :else (update acc :tasks conj
                           (cond-> (finish {:question (str question) :start sha :checks cs :source :person :case i})
                             (true? (:canary? c)) (assoc :canary? true)
                             (sequential? (:work c)) (assoc :work (mapv str (:work c))))))))
       {:tasks [] :dropped []}
       (map-indexed vector cases)))))

;; --- the set -------------------------------------------------------------------

(defn plan-checks
  "A dogfood plan's stage `:checks` (RFC-041), as a task set takes them:
  `{:plan :stage :checks}` — the stage `stage` names, by its id, or the last
  when nil, since a plan's stages build on each other — or `{:error}`."
  [file stage]
  (let [plan (try (sim/load-plan file) (catch Throwable e {::error (ex-message e)}))
        stages (:stages plan)
        want (some-> stage str (str/replace #"^:" ""))
        s (if want (first (filter #(= want (name (:id %))) stages)) (last stages))]
    (cond
      (::error plan) {:error (str "no plan at " file ": " (::error plan))}
      (empty? stages) {:error (str file " holds no :stages")}
      (nil? s) {:error (str "plan " file " has no stage " want " — "
                            (str/join ", " (map (comp name :id) stages)))}
      (empty? (:checks s)) {:error (str "stage " (name (:id s)) " of " file " has no :checks")}
      :else {:plan (:plan-file plan) :stage (name (:id s)) :checks (vec (:checks s))})))

(defn machine-checks
  "The machine's check a set is built with, by RFC-071's order of trust, and
  what it came from: a command given (`check`), else a plan's stage given
  (`plan`, `plan-checks`'s), else what the set held (`old`), else the
  project's `:check-command`. `{:checks :check :plan :from}`, `:from` one of
  `:given :plan :set :config`, or nil for none."
  [config check plan old]
  (let [cmd (not-empty (str check))]
    (cond
      cmd {:checks (check->checks cmd) :check cmd :from :given}
      plan {:checks (:checks plan) :plan (dissoc plan :checks) :from :plan}
      (not-empty (str (:check old))) {:checks (check->checks (:check old)) :check (:check old) :from :set}
      (seq (get-in old [:plan :checks])) {:checks (get-in old [:plan :checks]) :plan (:plan old) :from :set}
      (not-empty (str (:check-command config)))
      {:checks (check->checks (:check-command config)) :check (:check-command config) :from :config}
      :else nil)))

(defn- pin!
  "Each task's start kept from git's gc by a ref of the set's own."
  [root set-name tasks]
  (doseq [{:keys [id start]} tasks]
    (git* root "update-ref" (str "refs/byj/tasks/" (safe set-name) "/" id) start)))

(defn build!
  "Task set `name` (`default-set` when nil) built from the kept turns of
  `sessions` and the person's cases, and written to `set-file`: what the set
  held before stays — its starts are pinned, though the turns they came
  from may be gone — a task rebuilt replaces its old self, and the
  machine's check is every rebuilt task's: `check`, a command, else `plan`'s
  stage checks (`plan-checks`), else the set's own, else the project's
  `:check-command` (`machine-checks`). `{:file :set :tasks n :added n
  :splits {:train :val :test} :hash :check :checks-from :dropped {reason n}}`
  or `{:error}`."
  [config {:keys [name sessions check plan judge]}]
  (let [set-name (or (not-empty (str name)) default-set)]
    (if-let [root (changes/root config)]
      (let [old (read-set config set-name)
            machine (machine-checks config check plan old)
            check (:check machine)
            checks (vec (:checks machine))
            {t1 :tasks d1 :dropped} (turn-tasks config root sessions checks judge)
            ;; a task rebuilt with no judge keeps the verdict it had
            old-judge (into {} (keep (fn [t] (when (:judge t) [(:id t) (:judge t)])) (:tasks old)))
            t1 (if judge t1 (mapv #(if-let [j (and (not (:judge %)) (old-judge (:id %)))] (assoc % :judge j) %) t1))
            {t2 :tasks d2 :dropped} (person-cases config root set-name checks)
            ;; one task per question and start, the first found kept
            [fresh dups] (reduce (fn [[keep dup] t]
                                   (if (some #(= (:id t) (:id %)) keep)
                                     [keep (conj dup (cond-> {:reason :duplicate :question (clip (:question t))}
                                                       (:from t) (merge (select-keys (:from t) [:session :turn]))
                                                       (:case t) (assoc :case (:case t))))]
                                     [(conj keep t) dup]))
                                 [[] []] (concat t1 t2))
            ;; a task a person retired stays out, though its turn is kept
            retired (set (:retired old))
            [fresh gone] [(vec (remove #(retired (:id %)) fresh)) (filter #(retired (:id %)) fresh)]
            dups (into dups (for [t gone] (cond-> {:reason :retired :question (clip (:question t))}
                                            (:from t) (merge (select-keys (:from t) [:session :turn])))))
            old-ids (set (map :id (:tasks old)))
            fresh-ids (set (map :id fresh))
            tasks (->> (concat (remove #(fresh-ids (:id %)) (:tasks old)) fresh)
                       (map #(if (and (= :turn (:source %)) (seq checks)) (assoc % :checks checks) %))
                       (sort-by (juxt (comp str :split) :id))
                       vec)
            dropped (vec (concat d1 d2 dups))
            out {:v version
                 :set set-name
                 :built-at (System/currentTimeMillis)
                 :check check
                 :plan (when-let [p (:plan machine)] (assoc p :checks checks))
                 :retired (vec (sort retired))
                 :from (vec sessions)
                 :hash (set-hash tasks)
                 :splits (merge {:train 0 :val 0 :test 0} (frequencies (map :split tasks)))
                 :dropped {:counts (frequencies (map :reason dropped)) :turns dropped}
                 :tasks tasks}
            f (set-file config set-name)]
        (pin! root set-name tasks)
        (write-set! f out)
        {:file (.getPath f) :set set-name :tasks (count tasks)
         :added (count (remove old-ids fresh-ids))
         :splits (:splits out) :hash (:hash out) :check check
         :checks-from (:from machine)
         :judged (frequencies (keep (comp :verdict :judge) fresh))
         :dropped (frequencies (map :reason dropped))})
      {:error (str (or (:project-dir config) (:working-dir config) ".")
                   " is not in a git work tree: a task's start is a turn's git snapshot (RFC-069)")})))

(defn retire!
  "Take tasks `ids` out of set `set-name` and release their pins
  (`refs/byj/tasks/<set>/<id>`), so git's gc may take a start no other ref
  holds; each is kept in the set's `:retired`, so a rebuild does not bring it
  back from a turn still kept. `{:file :retired [id] :unknown [id] :tasks n}`
  or `{:error}`."
  [config set-name ids]
  (let [set-name (or (not-empty (str set-name)) default-set)
        old (read-set config set-name)
        root (changes/root config)]
    (cond
      (nil? old) {:error (str "no task set " set-name)}
      (empty? ids) {:error "which tasks? name their ids (byj loops tasks build --json lists them)"}
      :else
      (let [ids (vec (distinct (map str ids)))
            have (set (map :id (:tasks old)))
            gone (filterv have ids)
            f (set-file config set-name)]
        (when root
          (doseq [id gone] (git* root "update-ref" "-d" (str "refs/byj/tasks/" (safe set-name) "/" id))))
        (let [tasks (vec (remove #((set gone) (:id %)) (:tasks old)))]
          (write-set! f (assoc old
                               :tasks tasks
                               :retired (vec (sort (into (set (:retired old)) gone)))
                               :hash (set-hash tasks)
                               :splits (merge {:train 0 :val 0 :test 0} (frequencies (map :split tasks)))))
          {:file (.getPath f) :retired gone :unknown (vec (remove have ids)) :tasks (count tasks)})))))

(defn summary-lines
  "What `build!` returned, as lines for a person."
  [{:keys [file tasks added splits dropped check checks-from judged]}]
  (cond-> [(str "wrote " file ": " tasks " task" (when (not= 1 tasks) "s") " (" added " new) — "
                (:train splits 0) " train, " (:val splits 0) " val, " (:test splits 0) " test")
           (str "machine check: "
                (case checks-from
                  :given (str check)
                  :plan "the plan's stage checks"
                  :set (str "the set's own" (when check (str ", " check)))
                  :config (str check " (:check-command)")
                  "none — each task is checked by what the person did, rewound or kept"))]
    (seq judged)
    (conj (str "judged " (reduce + (vals judged)) " (a second signal, never alone): "
               (str/join ", " (for [[v n] (sort-by key judged)] (str n " " (clojure.core/name v))))))
    (seq dropped)
    (conj (str "dropped " (reduce + (vals dropped)) ": "
               (str/join ", " (for [[r n] (sort-by (comp - val) dropped)] (str n " " (clojure.core/name r))))))))
