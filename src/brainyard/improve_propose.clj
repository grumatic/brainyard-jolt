;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.improve-propose
  "The proposer of an improvement run that is a model (RFC-078 \"The
  proposer\", byj-60wn.18): each turn of it is shown the raw traces of the
  train tasks and makes one candidate change, or none. Not in brainyard,
  which has no improver.

    settings   how many candidates, on what evidence (`improve/proposer.edn`)
    view!      a directory holding what a proposer may see, and nothing else
    propose!   one turn of it, on the run's account, its candidate kept
    run!       start, a candidate at a time through its stages, the held-out
               split once, the winner staged
    resume!    the same from where a run's process died

  Mechanism: what the proposer does is `loops/improve.edn`'s, its words and
  tools `improve/agent.edn`'s, both read as bundled whatever the project has,
  since a run does not change its own proposer. What it may not see is not in
  its directory, and its tools reach no other."
  (:refer-clojure :exclude [run!])
  (:require [brainyard.agents :as agents]
            [brainyard.improve :as improve]
            [brainyard.improve-run :as improve-run]
            [brainyard.improve-sweep :as improve-sweep]
            [brainyard.loop-eval :as loop-eval]
            [brainyard.loop-proposals :as loop-proposals]
            [brainyard.loop-tasks :as loop-tasks]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]))

(defn- bundled
  "A bundled file's text, past any overlay of the project's."
  [path]
  (slurp (or (io/resource (str "brainyard/" path))
             (throw (ex-info (str "resource not found: " path) {:path path})))))

(defn- said
  "Words `k` of `prompts/improve-brief.edn`, each `{name}` filled from `m`."
  [k & [m]]
  (str/replace (get (edn/read-string (bundled "prompts/improve-brief.edn")) k)
               #"\{([a-z-]+)\}"
               (fn [[whole n]] (if-let [[_ v] (find m (keyword n))] (str v) whole))))

;; --- the settings, as data -----------------------------------------------------------

(defn- settings-problem [{:keys [evidence max-candidates max-failures]}]
  (cond
    (not= "train" (:split evidence)) ":evidence is of the train split, the one a proposer sees"
    (not (and (pos-int? (:limit evidence)) (pos-int? (:repeats evidence)))) ":evidence has a :limit and :repeats, whole numbers above 0"
    (not (pos-int? max-candidates)) ":max-candidates is a whole number above 0"
    (not (pos-int? max-failures)) ":max-failures is a whole number above 0"))

(defn settings
  "How a run started now goes on: the bundled `improve/proposer.edn`, each
  key replaced by the project's own (`improve/proposer.edn` in its folder of
  the home, where no tool writes). Throws for one that does not read or fit."
  [config]
  (let [f (io/file (improve/improve-dir config) "proposer.edn")
        bad #(ex-info % {:type ::bad-settings})
        own (when (.isFile f)
              (try (edn/read-string (slurp f))
                   (catch Throwable e (throw (bad (str f " does not read: " (ex-message e)))))))
        _ (when-not (or (nil? own) (map? own)) (throw (bad (str f ": it is no map"))))
        data (merge (edn/read-string (bundled "improve/proposer.edn")) own)]
    (when-let [p (settings-problem data)]
      (throw (bad (str (if own f "improve/proposer.edn") ": " p))))
    data))

;; --- who proposes ------------------------------------------------------------------------

(defn spec
  "The proposer's agent spec, `improve/agent.edn`, with its instruction."
  []
  (let [m (edn/read-string (bundled "improve/agent.edn"))]
    (assoc m :name "improve" :instruction (bundled (subs (:instruction-resource m) (count "brainyard/"))))))

(defn turn-config
  "The project's `config` as the proposer's turn in `dir` takes it: a clone's
  (`loop-eval/clone-config`: `dir` is the project, and the only directory
  allowed), narrowed by its spec. A result too long for its prompt is kept in
  `dir` too, where it can read it back and where it goes with the directory;
  under `.brainyard/`, so its own grep does not find it a second time."
  [config dir]
  (assoc (agents/persona-config (spec) (loop-eval/clone-config config (str dir)))
         :transcripts-dir (str (io/file (str dir) ".brainyard" "long-results"))))

;; --- what it may see ------------------------------------------------------------------------

(defn- spit-edn [f v]
  (io/make-parents f)
  (spit f (with-out-str (pp/pprint v))))

(defn- read-report [f]
  (try (edn/read-string (slurp (str f))) (catch Throwable _ nil)))

(defn- train-tasks
  "The tasks a proposer may read, canaries aside: a canary is asked in every
  split, and is there to catch a candidate that games its check."
  [config tasks]
  (vec (remove :canary? (loop-tasks/in-split (:tasks (loop-tasks/read-set config tasks)) "train"))))

(def ^:private row-keys
  [:task :score :checks :error :unanswered? :cost :tokens :iterations :wall-ms :tool-errors :refusals :failed-calls :check-files-changed])

(defn- put-trace!
  "A copy of the raw trace `from` at `to`. What a child byj left is under
  `.brainyard/` there, which the grep tool passes over as the agent's own
  state; in the copy it is `home/`."
  [from ^java.io.File to]
  (loop-eval/copy-tree! from to)
  (let [state (io/file to ".brainyard")]
    (when (.isDirectory state)
      (when-not (.renameTo state (io/file to "home"))
        (throw (ex-info (str "could not rename " state) {:type ::no-view}))))))

(defn- put-runs!
  "The runs `rows` of train tasks under `<dir>/train/<where>/`: a copy of each
  one's raw trace, and `rows.edn`, which names it."
  [dir where train? rows]
  (let [rows (for [[_ rs] (group-by :task (filter #(and (train? (:task %)) (not (:canary? %))) rows))
                   [i r] (map-indexed vector rs)]
               [(str (:task r) "-" (inc i)) r])
        at (str "train/" where)]
    (when (seq rows)
      (spit-edn (io/file dir at "rows.edn")
                (vec (for [[nm r] rows
                           :let [from (some-> (:trace r) io/file)
                                 there? (and from (.isDirectory from))]]
                       (do (when there? (put-trace! from (io/file dir at nm)))
                           (cond-> (select-keys r row-keys)
                             there? (assoc :trace (str at "/" nm))))))))))

(defn- of-split
  "What `report` says of the split it ran, no task named: means and a verdict."
  [{:keys [split verdict arms]}]
  {:split (:name split) :verdict verdict
   :candidate (select-keys (:candidate arms) [:score :means])
   :in-force (select-keys (:base arms) [:score :means])})

(defn- held-out-leaks
  "What entry `e` was refused for that names a task a proposer may not know
  of: `{problem what-it-is-told}`."
  [train? {:keys [problems]}]
  (into {} (for [{:keys [node task problem]} problems
                 :when (and (= :leak node) (not (train? task)))]
             [problem (said :held-out)])))

(defn- entry-view
  "Archive entry `e` as a proposer sees it: train by task, val and test as
  means. One refused for quoting a held-out task says only that: its change,
  which would tell which words were the task's, is left out."
  [train? reports {:keys [problems why scores] :as e}]
  (let [hidden (held-out-leaks train? e)]
    (cond-> (assoc (select-keys e [:id :parent :change :prediction :stage-reached :passed :verdict :lead :flags :cost])
                   :results (mapv of-split reports))
      (seq hidden) (dissoc :change)
      (:train scores) (assoc :train-scores (into {} (filter (comp train? key)) (:train scores)))
      why (assoc :why (get hidden why why))
      (seq problems) (assoc :problems (vec (distinct (map #(get hidden (:problem %) (:problem %)) problems)))))))

(defn- loop-text
  "The text of what the next candidate is made from: entry `parent`'s loop, or,
  when nil, the loop in force as it is written, comments and all."
  [config run ln parent]
  (if parent
    (slurp (io/file (improve/candidate-dir config run parent) "loop.edn"))
    (let [{:keys [from path]} ((requiring-resolve 'brainyard.agent/tree-source) ln (loop-proposals/project-dir config))]
      (slurp (if (#{:bundled :resource} from) (io/resource path) (io/file path))))))

(defn view!
  "A new directory holding what the proposer of run `run` may see now
  (RFC-078 \"What a proposer sees\"): the loop to change, train's tasks, the
  raw traces of what is in force and of each candidate on them, and the
  archive with val and test cut to means. `{:dir :parent :train :loop-text
  :loop-format}`. The caller removes it."
  [config run]
  (let [{:keys [tasks evidence] ln :loop} (improve/read-run config run)
        entries (improve/read-archive config run)
        dir (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-improve-" (random-uuid))) (.mkdirs))
        dir (io/file (.getCanonicalPath dir))
        train (train-tasks config tasks)
        train? (set (map :id train))
        parent (improve-run/parent config run)
        text (loop-text config run ln parent)
        fmt (bundled "prompts/loop-format.md")]
    (spit (io/file dir "loop.edn") text)
    (spit (io/file dir "loop-format.md") fmt)
    (spit-edn (io/file dir "train" "tasks.edn") (mapv #(select-keys % [:id :question :checks]) train))
    (put-runs! dir "in-force" train? (:runs (read-report evidence)))
    (spit-edn (io/file dir "archive.edn")
              (vec (for [{:keys [id model] :as e} entries
                         ;; a smoke run's is of a scripted model, and says nothing of a task
                         :let [reports (filterv #(and % (= model (:model %))) (map read-report (:reports e)))]]
                     (do (when (empty? (held-out-leaks train? e))
                           (io/make-parents (io/file dir "candidates" "x"))
                           (io/copy (io/file (improve/candidate-dir config run id) "loop.edn") (io/file dir "candidates" (str id ".edn"))))
                         (put-runs! dir id train? (for [r reports :when (= :train (get-in r [:split :name]))
                                                        row (:runs r) :when (= :candidate (:arm row))]
                                                    row))
                         (entry-view train? reports e)))))
    {:dir dir :parent parent :train train? :loop-text text :loop-format fmt}))

;; --- one turn of it --------------------------------------------------------------------------

(defn- brief [{:keys [aim proposals about] ln :loop} entries parent]
  (said :brief {:loop ln
                :from (if parent (said :from-candidate {:id parent}) (said :from-in-force))
                :aim (said (if (= :cost aim) :aim-cost :aim-checks))
                :made (count entries) :most (get-in about [:settings :max-candidates])
                :failed (if-let [why (:failed (peek (vec proposals)))] (said :failed {:why why}) "")}))

(defn- same-as
  "The entry whose loop `tree` is, or nil."
  [config run entries tree]
  (first (for [{:keys [id kind]} entries
               :when (and (= :loop kind)
                          (= tree (edn/read-string (slurp (io/file (improve/candidate-dir config run id) "loop.edn")))))]
           id)))

(defn- outcome
  "What turn `r` of the proposer came to: `{:tree :prediction :change}`,
  `{:nothing why}`, or `{:failed why}`. Its answer's first line says which
  (`loops/improve.edn`); the candidate is the file its tree wrote."
  [config run entries {:keys [dir train]} {:keys [answer result error failure]}]
  (let [[head & lines] (map str/trim (str/split-lines (str answer)))]
    (cond
      error {:failed error}
      (not= :success result) {:failed (or (:message failure) "the turn ended before it had one")}
      (= "No change:" head) {:nothing (str/join " " (remove str/blank? lines))}
      (not= "Candidate:" head) {:failed "the turn did not say what it came to"}
      :else
      (let [[metric direction & more] lines
            ;; a blank task leaves no line
            [task more] (if (train (first more)) [(first more) (rest more)] [nil more])
            tree (try (improve/read-one (slurp (io/file dir "candidate.edn")))
                      (catch Throwable e {:unreadable (ex-message e)}))
            same (when (vector? tree) (same-as config run entries tree))]
        (cond
          (not (vector? tree)) {:failed (str "the changed loop does not read" (some->> (:unreadable tree) (str ": ")))}
          same {:failed (str "it is the loop of " same " again")}
          :else {:tree tree
                 :prediction (cond-> {:metric (keyword metric) :direction (keyword direction)} task (assoc :task task))
                 :change {:summary (str/join " " (remove str/blank? more))}})))))

(defn- delete-tree! [dir]
  (doseq [^java.io.File f (reverse (file-seq dir))] (.delete f)))

(defn propose!
  "One turn of the proposer of run `run`, on the run's account: `{:entry}`,
  the candidate kept; `{:nothing why}`, nothing being worth a change, which
  the run keeps as its `:nothing`; `{:failed why}`; or `{:ended why}` when the
  run may spend no more. Each is added to the run's `:proposals`, and what the
  turn did is `proposals/<n>.edn` beside the archive."
  [config run {:keys [lm]}]
  (let [state (improve/update-run! config run assoc :proposing? true)
        entries (improve/read-archive config run)
        {:keys [dir parent] :as v} (view! config run)]
    (try
      (let [ask #((requiring-resolve 'brainyard.agent/ask)
                  (brief state entries parent)
                  {:lm lm :config (turn-config config dir)
                   ;; no project: the bundled loop, and the bundled ReAct loop in it
                   :tree ((requiring-resolve 'brainyard.agent/load-tree) "improve" nil)
                   :inputs (select-keys v [:loop-text :loop-format])})
            {:keys [ended] :as r} (improve-run/turn! config run lm ask)
            {:keys [tree prediction change nothing] :as o} (if ended {:ended ended} (outcome config run entries v r))
            o (if tree
                {:entry (improve-run/add! config run {:kind :loop :parent parent :prediction prediction :change change} tree)}
                o)
            n (inc (count (:proposals state)))
            f (io/file (improve/run-dir config run) "proposals" (format "%02d.edn" n))]
        (spit-edn f (select-keys r [:answer :result :terminated-by :failure :error :iterations :usage :trajectory]))
        (improve/update-run! config run
                             #(cond-> (-> (dissoc % :proposing?)
                                          (update :proposals (fnil conj [])
                                                  (merge {:turn (str f)} (select-keys o [:nothing :failed :ended])
                                                         (when-let [e (:entry o)] {:candidate (:id e)}))))
                                nothing (assoc :nothing nothing)))
        o)
      (finally (delete-tree! dir)))))

;; --- a run --------------------------------------------------------------------------------------

(defn- try-proposed!
  "A candidate at a time, asked for and taken through its stages, until the
  proposer has nothing more, the most there may be are made, or it fails too
  often; one a run taken up had begun goes on first. Why the run could not go
  on, or nil."
  [config run opts say]
  (let [{:keys [about stages]} (improve/read-run config run)
        {:keys [max-candidates max-failures]} (:settings about)
        ready (:id (last (butlast (:stages stages))))
        through! (fn [{:keys [id change]}] (improve-sweep/through-stages! config run id change opts say))
        begun (peek (improve/read-archive config run))]
    (or (when (and begun (nil? (:why begun)) (not= ready (:passed begun))) (through! begun))
        (loop []
          (let [{:keys [proposals nothing]} (improve/read-run config run)
                made (count (improve/read-archive config run))
                failures (count (take-while :failed (reverse proposals)))]
            (cond
              (or nothing (>= made max-candidates)) nil
              (>= failures max-failures)
              (let [why (str "the proposer gave no candidate " failures " time(s) in a row: " (:failed (peek proposals)))]
                (if (zero? made) why (do (say why) nil)))
              :else
              (let [{:keys [entry nothing failed ended]} (propose! config run opts)]
                (cond
                  ended ended
                  nothing (do (say (str "the proposer asks for no more: " nothing)) nil)
                  failed (do (say (str "no candidate this time: " failed)) (recur))
                  :else (if-let [stop (through! entry)] stop (recur))))))))))

(defn- go-on!
  "Run `state`, its A/A behind it, to its end."
  [config {:keys [run ended] :as state} opts say]
  (let [{:keys [settings]} (:about state)
        state (if ended state (assoc (improve-run/measure-train! config run (:evidence settings) opts) :run run))]
    (improve-sweep/go-on! config state #(try-proposed! config run opts say) [] opts say)))

(defn- with-traces
  "`opts` with the traces of every live train run kept, for the proposer."
  [opts]
  (assoc (dissoc opts :say) :keep-split "train"))

(defn run!
  "A run whose candidates a model proposes, from start to at most one staged
  proposal: what `improve-sweep/run!` gives, and refused as it is. The run's
  own model proposes. `opts` are the same."
  [config {:keys [say] :as opts}]
  (let [say (or say (fn [_]))
        opts (with-traces opts)
        data (if-let [why (improve-sweep/refused)]
               {:error why}
               (try (settings config) (catch Throwable e {:error (ex-message e)})))]
    (if (:error data)
      {:error (:error data)}
      (do
        (let [starting #(say "first what is in force is measured against its own copy")
              {:keys [run error ended] :as state} (improve-run/start! config (assoc opts :starting starting :about {:proposer :model :settings data}))]
          (if error
            {:error error}
            (do
              (when-not ended (say (str "run " run "; next its train tasks, for the proposer to read")))
              (go-on! config state opts say))))))))

(defn resume!
  "Go on with run `run`, whose process is gone: what `run!` gives, or
  `{:error}`, nothing spent. A candidate it had begun goes on after the last
  stage that ended; a proposer's turn cut off is asked again."
  [config run {:keys [say] :as opts}]
  (let [say (or say (fn [_]))
        opts (with-traces opts)]
    (if-let [why (improve-sweep/refused)]
      {:error why}
      (let [{:keys [error] :as state} (improve-run/resume! config run opts)]
        (if error
          {:error error}
          (do (say (str run " goes on: " (count (improve/read-archive config run)) " candidate(s) made"))
              (go-on! config state opts say)))))))
