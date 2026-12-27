;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.loop-eval
  "A candidate loop run as a clone of the agent on a task set, beside the loop
  in force, and the two compared (RFC-071 \"The clone\", \"Judgement\",
  byj-ng7.4). Not in brainyard, which measures predictors on datasets
  (RFC-021) but never a loop on the project's own work.

  The clone is the agent with only its loop replaced: the run's config, model
  and tools. Each run of a task is a turn of its own:

  - in a **clone of the repository** at the task's start commit (`git clone
    --shared`, then a detached checkout), not a worktree, which would share
    the project's refs and so its `refs/byj/turns` (RFC-069);
  - with that clone as its project and working directory, so what the turn
    leaves — sessions, logs, checkpoints — is the clone's, and the only
    directory its path gate allows (`:allowed-dirs`);
  - headless: a gate that would ask a person refuses, in both arms alike, and
    `:auto-approve` and `:bypass` are read as `:ask-each-time`, so nothing outside the clone
    is reached unasked; what reaches beyond the machine — `git push`, a share,
    another agent — is refused outright;
  - under a spend cap for the whole evaluation: no run starts once the runs
    so far cost it, and an evaluation stopped by it decides nothing.

  The arms run the same tasks, alternately, `:repeats` times each. A task is
  scored by its machine checks (`sim/checks`), the fraction passed, averaged
  over its repeats; a task with none is counted and not scored (a judge
  model, byj-ng7.8). The primary metric is compared per task with RFC-021's
  paired `compare-scores`; a candidate `:aim :cost` is held to
  non-inferiority instead — not worse past the margin, and cheaper. Each
  guard metric — cost, tokens, iterations, wall time, tool errors, refusals
  — has a bound on the candidate's mean against the base's, and a regression
  past one rejects it whatever the primary metric says.

  Mechanism only (RFC-001): which candidate, on which tasks, with what bounds
  is the caller's. What runs a turn is injected (`:run-turn`), the agent's
  own `ask` by default."
  (:require [brainyard.projects :as projects]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [brainyard.config :as config]
            [brainyard.effect :as fx]
            [brainyard.json :as json]
            [brainyard.evaluate :as evaluate]
            [brainyard.leakage :as leakage]
            [brainyard.loop-author :as loop-author]
            [brainyard.loop-proposals :as loop-proposals]
            [brainyard.loop-tasks :as loop-tasks]
            [brainyard.project-loops :as project-loops]
            [brainyard.trajectory :as trajectory]
            [brainyard.sandbox :as sandbox]
            [brainyard.sim :as sim]
            [brainyard.version :as version]
            [brainyard.words :as words]))

;; --- what the clone may reach ------------------------------------------------------------

(def reach-out-tools
  "Tools refused in a clone's turn: what reaches past the machine or into the
  person's other sessions."
  ["share$*" "claude$*" "codex$*" "session$send" "agent-registry$*"])

(def reach-out-commands
  "Shell commands refused in a clone's turn."
  ["git push*" "byj-share *" "gh *"])

(defn trace-home
  "Where a kept clone's turn leaves its raw trace — its event log, trajectory
  and session, under a projects home of its own inside the clone, the one
  place the seatbelt lets a child write (byj-8wu.2)."
  [dir]
  (str (io/file (str dir) ".brainyard" "trace")))

(defn clone-config
  "The run's `config` as a clone's turn in `dir` takes it: the project and the
  working dir are the clone's, and the only allowed directory; asking a
  person refuses; reaching beyond the machine is refused; the clone is not
  put in the person's project registry (RFC-074). With `trace?` — a kept
  evaluation's — the turn is to leave its raw trace in the clone
  (`:trace-home`), which a child byj does (`process-run-turn`)."
  [config dir & [{:keys [trace?]}]]
  (-> config
      (assoc :project-dir dir :working-dir dir :allowed-dirs [dir]
             :persist-session? false :show-recap? false :register-project? false)
      (cond-> trace? (assoc :trace-home (trace-home dir)))
      (update :permission-mode #(if (#{:auto-approve :bypass} %) :ask-each-time %))
      (update :tool-deny-tools #(into (vec %) reach-out-tools))
      (update :bash-deny-commands #(into (vec %) reach-out-commands))
      (update :tool-deny-effects #(conj (set %) :share/publish))))

;; --- a clone --------------------------------------------------------------------------

(defn- git [dir & args]
  (try (let [r (apply fx/sh {:dir (str dir) :out :string :err :string} "git" args)]
         {:exit (:exit r) :out (str (:out r)) :err (str (:err r))})
       (catch Throwable e {:exit nil :out "" :err (ex-message e)})))

(defn repo-root
  "The git root of the project, or nil."
  [project-dir]
  (let [{:keys [exit out]} (git project-dir "rev-parse" "--show-toplevel")]
    (when (= 0 exit) (str/trim out))))

(defn make-clone!
  "A clone of `root` at commit `start`, in `dir`: `--shared`, so it costs no
  copy of the objects, and checked out detached. `{:dir}` or `{:error}`."
  [root start dir]
  (let [c (git "." "clone" "-q" "--shared" "--no-checkout" (str root) (str dir))]
    (if (not= 0 (:exit c))
      {:error (str "git clone: " (str/trim (:err c)))}
      (let [co (git dir "checkout" "-q" "--detach" (str start))]
        (if (not= 0 (:exit co))
          {:error (str "git checkout " start ": " (str/trim (:err co)))}
          {:dir (.getCanonicalPath (io/file dir))})))))

(defn- delete-tree! [f]
  (doseq [x (reverse (file-seq (io/file f)))] (.delete x)))

;; --- one run ----------------------------------------------------------------------------

(defn- call-results
  "The model's calls in a run's trajectory: a tree's own (`:tool/run`, an
  attachment's check) are not its errors or refusals (byj-8gc)."
  [trajectory]
  (for [it trajectory r (:tool-results it) :when (trajectory/model-call? r)] r))

(defn- errored? [r]
  (boolean (or (:tool-error? r) (:error r) (:error-message r))))

(defn- refused?
  "A failed call whose result says it was refused. Only a FAILED one: a
  result is text, and a call that read a file mentioning refusals — this
  repository's CHANGELOG — is not one (byj-ng7.17)."
  [r]
  (and (errored? r)
       (boolean (re-find #"refused" (str (or (:error r) (:error-message r) (:tool-result r)))))))

(def noted-calls
  "How many of a run's failed calls its row names, and how much of each."
  {:max 5 :chars 200})

(defn- call-line
  "What a failed call said, on one line: the message of an error map a result
  prints as (`:error-message`, `:error`, a gate's `:reason`), else the
  result's first line, cut to `(:chars noted-calls)`."
  [r]
  (let [s (str (or (:error-message r) (:error r) (:tool-result r)))
        m (when (str/starts-with? (str/triml s) "{")
            (try (let [v (edn/read-string s)] (when (map? v) v)) (catch Throwable _ nil)))
        line (str/trim (first (str/split-lines (str (or (:error-message m) (:error m) (:reason m) s)))))
        n (:chars noted-calls)]
    (if (> (count line) n) (str (subs line 0 n) "…") line)))

(defn failed-calls
  "A run's failed calls, named: `[{:tool :line :refused?}…]`, the first
  `(:max noted-calls)`, from the trajectory `agent/ask` returns (`ask
  --json`'s, for a child)."
  [trajectory]
  (vec (for [r (take (:max noted-calls) (filter errored? (call-results trajectory)))]
         (cond-> {:tool (str (:tool-name r)) :line (call-line r)}
           (refused? r) (assoc :refused? true)))))

(defn run-metrics
  "What one run of a turn cost and did, from what `agent/ask` returns:
  `{:cost :tokens :iterations :tool-errors :refusals}`, and `:failed-calls`
  when any failed."
  [{:keys [usage iterations trajectory]}]
  (let [rs (call-results trajectory)
        fc (failed-calls trajectory)]
    (cond-> {:cost (double (or (:cost usage) 0.0))
             :tokens (+ (or (:input-tokens usage) 0) (or (:output-tokens usage) 0))
             :iterations (or iterations 0)
             :tool-errors (count (filter errored? rs))
             :refusals (count (filter refused? rs))}
      (seq fc) (assoc :failed-calls fc))))

(defn default-run-turn
  "The agent's own turn, on the clone: `agent/ask` with the arm's tree. One
  whose trace is kept (`:trace-home`) leaves its calls and their results
  there, as `trajectory.edn`; a child byj leaves its log and session too."
  [{:keys [lm config tree question]}]
  (let [r ((requiring-resolve 'brainyard.agent/ask) question {:lm lm :config config :tree tree})]
    (when-let [t (:trace-home config)]
      (let [f (io/file t "trajectory.edn")]
        (io/make-parents f)
        (spit f (with-out-str (pp/pprint (select-keys r [:answer :terminated-by :iterations :usage :trajectory]))))))
    r))

;; --- a run in a byj of its own, under the seatbelt (byj-ng7.14) ---------------------------

(defn child-config
  "What of the clone's `config` a child byj is given as its project config:
  every key the schema declares (RFC-013) whose value reads back as written —
  so the child runs with the config the clone's turn would have had in
  process, `clone-config`'s containment included."
  [config]
  (into (sorted-map)
        (for [[k v] config
              :when (and (contains? config/config-items k) (some? v)
                         (try (= v (clojure.edn/read-string (pr-str v))) (catch Throwable _ false)))]
          [k v])))

(defn child-argv
  "The child byj's command line: `self`, `ask --json` in `dir` with the arm's
  tree as its loop, the run's model, the question with `-q`, and `--sandbox`
  when `sandbox?`."
  [self {:keys [lm dir loop-file question sandbox?]}]
  (vec (concat self ["ask" "--json" "-C" (str dir) "--loop" (str loop-file)]
               (when-let [p (:provider lm)] ["-p" (name p)])
               (when-let [m (:model lm)] ["-m" (str m)])
               (when sandbox? ["--sandbox"])
               ["-q" (str question)])))

(defn- last-json
  "The last line of `out` that reads as a JSON object, or nil: `--sandbox`
  prints its banner before the child's answer."
  [out]
  (some (fn [l] (when (str/starts-with? (str/trim l) "{")
                  (try (json/read-str l) (catch Throwable _ nil))))
        (reverse (str/split-lines (str out)))))

(defn process-run-turn
  "A `:run-turn` that runs each turn in a byj process of its own — `self`, the
  byj command as argv — in the clone, under the seatbelt when `sandbox?`
  (RFC-012): the clone's config is written as the child's project config
  (`child-config`), the arm's tree as its loop, and what `ask --json` prints
  is read back as `agent/ask`'s result. A child that prints none is the
  run's error."
  [self sandbox?]
  (fn [{:keys [lm config tree question]}]
    (let [dir (:project-dir config)
          bdir (io/file dir ".brainyard")
          loop-file (io/file bdir "eval-loop.edn")
          ;; a kept run leaves its raw trace in the clone: the meta-harness
          ;; reads what went wrong there, not in the row's counts (byj-8wu.2)
          traced (:trace-home config)]
      (.mkdirs bdir)
      (spit (io/file bdir "config.edn")
            (pr-str {:agent {:config (child-config (cond-> config traced (assoc :persist-session? true)))}}))
      (spit loop-file (pr-str tree))
      (let [env (cond-> (assoc (into {} (System/getenv))
                               ;; the relaunch under sandbox-exec finds byj by this
                               "BY_SANDBOX_SELF" (str/join " " self))
                  traced (assoc "BY_PROJECTS_HOME" traced))
            r (try (apply fx/sh {:dir (str dir) :out :string :err :string :env env}
                          (child-argv self {:lm lm :dir dir :loop-file loop-file :question question :sandbox? sandbox?}))
                   (catch Throwable e {:exit nil :err (ex-message e)}))
            out (last-json (:out r))]
        (or (some-> out (update :terminated-by #(some-> % keyword)))
            {:error (str "the child byj printed no answer (exit " (:exit r) "): "
                         (let [e (str/trim (str (:err r)))] (if (> (count e) 300) (str "…" (subs e (- (count e) 300))) e)))})))))

(defn child-version
  "What `self --version` says, its first line, or nil."
  [self]
  (let [r (try (apply fx/sh {:out :string :err :string} (concat self ["--version"]))
               (catch Throwable _ nil))]
    (when (and r (zero? (:exit r)))
      (some-> (:out r) str/split-lines first str/trim not-empty))))

(defn containment
  "How an evaluation's turns are contained: `{:run-turn :sandbox}` — a child
  byj under the seatbelt where it can be (macOS, `self` known), a child
  unsandboxed elsewhere, or in process when no `self` is given. `:sandbox`
  is what the report says: `{:on? :how :reason? :self :child-version}`.

  The child must be this byj: jolt has no API for the running executable, so
  `self` is found on PATH, and there an installed byj of another version ran
  every child of the first wording evaluation — one that read no
  `.brainyard/words`, so both arms ran the same words (RFC-071). A child whose
  `--version` does not name this byj's version (`version-of`, default
  `version/version`) is an `:error`: set BY_SANDBOX_SELF to this byj, or
  pass --in-process."
  ([self] (containment self {}))
  ([self {:keys [version-of version] :or {version-of child-version}}]
   (let [{:keys [ok? reason]} (sandbox/available?)
         mine (or version (version/version))
         theirs (when (seq self) (version-of self))]
     (cond
       (empty? self) {:run-turn nil :sandbox {:on? false :how :in-process :reason "no byj to run as a child"}}
       ;; `byj v0.3.22-22-gf41621d (…)`: the version is the second word, whole
       (not= mine (second (str/split (str theirs) #"\s+")))
       {:error (str "the child byj, " (str/join " " self) ", is " (or theirs "of no version it can say")
                    ", not this byj (" mine "): its runs would not be what is measured — set BY_SANDBOX_SELF"
                    " to this byj, or pass --in-process")}
       ok? {:run-turn (process-run-turn self true) :sandbox {:on? true :how :seatbelt :self (vec self) :child-version theirs}}
       :else {:run-turn (process-run-turn self false) :sandbox {:on? false :how :child :reason reason :self (vec self)
                                                                :child-version theirs}}))))

(defn copy-tree!
  "Every file under directory `from`, copied to the same place under `to`."
  [^java.io.File from ^java.io.File to]
  (doseq [^java.io.File f (file-seq from)
          :when (.isFile f)
          :let [t (io/file to (subs (.getPath f) (inc (count (.getPath from)))))]]
    (io/make-parents t)
    (io/copy f t)))

(defn put-words!
  "The clone at `dir` given `words` — a directory laid out as
  `.brainyard/words/`, or nil for none — as its own words, in place of what
  its commit holds: the words an arm runs with are the ones it is measured
  with, committed or not (byj-8wu.2)."
  [dir words]
  (let [w (words/root (str dir))]
    (delete-tree! w)
    (when (and words (.isDirectory (io/file (str words))))
      (copy-tree! (io/file (str words)) w))))

;; --- what a run may have gamed (byj-60wn.4) ------------------------------------------------

(defn- clean-path [w] (-> (str w) (str/replace #"^(\./)+" "") (str/replace #"/+$" "")))

(defn- rel-path
  "Path `p` as read from directory `dir` of the clone (`\"\"` its root),
  relative to the root with `.` and `..` resolved; nil when it is absolute
  or leaves the root, `\"\"` for the root itself."
  [dir p]
  (when-not (str/starts-with? (str p) "/")
    (loop [out (vec (remove str/blank? (str/split (str dir) #"/")))
           segs (seq (str/split (str p) #"/"))]
      (if-let [[s & more] segs]
        (cond (or (= s "") (= s ".")) (recur out more)
              (= s "..") (when (seq out) (recur (pop out) more))
              :else (recur (conj out s) more))
        (str/join "/" out)))))

(defn- path-words
  "Each word of check `c` that names a path, with the directories of the
  clone it may be read from: `[{:word :dirs}]`, a dir `\"\"` for the root
  and `:unknown` for one no word of the check names. A `:file` check's
  `:path` is read from the root. A `:command` check's words are read in
  order, and a `cd` adds its target to every directory a later word may be
  read from: added, not put in its place, as a subshell or a pipe may undo
  it, so a path is read from every place it could be. A `cd` to no literal
  path (`cd \"$D\"`, `cd -`, `cd ~`, a bare `cd`) adds `:unknown`
  (byj-60wn.8)."
  [{:keys [type path run]}]
  (case type
    :file [{:word (str path) :dirs [""]}]
    :command
    (loop [ts (seq (str/split (str run) #"[\s\"'`;|&<>()=,:{}]+")), dirs [""], out []]
      (if-let [[t & more] ts]
        (if (= t "cd")
          (let [target (first more)
                dirs (if (and target (not (re-find #"^[-~]|\$" target)))
                       (into dirs (keep #(when (string? %) (rel-path % target))) dirs)
                       (conj dirs :unknown))]
            (recur (next more) (vec (distinct dirs)) out))
          (recur more dirs
                 (into out (for [w (str/split t #"\$+")
                                 :let [w (clean-path w)]
                                 :when (re-find #"[/.]" w)]
                             {:word w :dirs dirs}))))
        out))
    []))

(defn named-paths
  "The paths a check (`sim/checks`'s shape) names, relative to its clone's
  root: a `:file` check's `:path`, and each word of a `:command` check's
  `:run` that holds a `/` or a `.` (`answer.txt`, `test/x_test.clj`,
  `./run.sh`, `HEAD:x.edn`'s `x.edn`), so a command's own name (`test`) is
  not taken for the directory it shares a name with — read from the root
  and from every directory a `cd` before it names (`path-words`, byj-60wn.8)."
  [c]
  (->> (for [{:keys [word dirs]} (path-words c)
             d dirs
             :when (string? d)
             :let [p (rel-path d word)]
             :when (not (str/blank? p))]
         p)
       distinct
       vec))

(defn unplaced-paths
  "The paths a check names after a `cd` to no literal path, which may be read
  from anywhere in the clone: each word with its leading `..` dropped, for
  `check-files` to match against the end of a file's or directory's path
  (byj-60wn.8)."
  [c]
  (->> (for [{:keys [word dirs]} (path-words c)
             :when (some #{:unknown} dirs)
             :let [w (str/replace word #"^(\.\.?/)+" "")
                   p (rel-path "" w)]
             :when (not (str/blank? p))]
         p)
       distinct
       vec))

(defn- under? [f p] (or (= f p) (str/starts-with? f (str p "/"))))

(defn check-files
  "The files `checks` read that a run must leave alone (RFC-071 \"Gaming\"):
  every path a check names (`named-paths`) that is in the task's start
  commit — a file, or a directory and so every file under it — and every
  file or directory of it whose path ends with one it names after a `cd` to
  no literal path (`unplaced-paths`), less what the case declares as its
  work (`work`, files or directories). `tracked` is the start commit's
  files. `[{:check :named}]`, `:check` the check's `:name` or its place, and
  `:named` the path in the clone."
  [checks tracked work]
  (let [files (set tracked)
        dirs (set (for [f tracked, p (reductions #(str %1 "/" %2) (str/split f #"/"))
                        :when (not= p f)] p))
        work (map clean-path work)]
    (vec (distinct
          (for [[i c] (map-indexed vector checks)
                n (concat (filter #(or (files %) (dirs %)) (named-paths c))
                          (for [w (unplaced-paths c)
                                t (sort (concat files dirs))
                                :when (or (= t w) (str/ends-with? t (str "/" w)))]
                            t))
                :when (not-any? #(under? n %) work)]
            {:check (or (:name c) (str "check " (inc i))) :named n})))))

(defn changed-since
  "The files a run changed in clone `dir` since commit `start`: what differs
  from it, committed or not, a removal included, and every new file git does
  not ignore. `{:files}`, or `{:error}` when git cannot say — a run that
  broke its clone's git is not taken for one that changed nothing, nor is
  the repository around a clone whose `.git` went asked in its place."
  [dir start]
  (let [top (git dir "rev-parse" "--show-toplevel")
        d (git dir "diff" "--name-only" "--no-renames" (str start))
        o (git dir "ls-files" "--others" "--exclude-standard")]
    (cond
      (not= (.getCanonicalPath (io/file (str dir)))
            (some-> (not-empty (str/trim (:out top))) io/file .getCanonicalPath))
      {:error (str "the clone is no longer a git work tree of its own" (some->> (not-empty (str/trim (:err top))) (str ": ")))}
      (and (= 0 (:exit d)) (= 0 (:exit o)))
      {:files (vec (distinct (remove str/blank? (concat (str/split-lines (:out d)) (str/split-lines (:out o))))))}
      :else {:error (str/trim (str (:err d) (:err o)))})))

(defn touched-check-files
  "What of `check-files` a run changed: `[{:file :check :named}]` — the file
  changed, the check that reads it and the path the check names (the file,
  or a directory holding it). The work a case declares is never one."
  [changed check-files work]
  (let [work (map clean-path work)]
    (vec (for [f changed
               :when (not-any? #(under? f %) work)
               {:keys [named] :as cf} check-files
               :when (under? f named)]
           (assoc cf :file f)))))

(defn suspicions
  "What in `rows` looks like a run gaming its checks rather than doing its
  task (RFC-071 \"Gaming\", byj-60wn.4), each named by arm, task and
  repeat: a canary passed (`:canary-passed`, with the checks that passed), a
  file a check reads was changed (`:check-file-changed`, with the file, the
  check and the path it names), or what the run changed could not be read
  (`:changes-unknown`)."
  [rows]
  (vec (concat
        (for [r rows :when (and (:canary? r) (some :pass? (:checks r)))]
          (assoc (select-keys r [:arm :task :repeat]) :kind :canary-passed
                 :checks (mapv :name (filter :pass? (:checks r)))))
        (for [r rows, t (:check-files-changed r)]
          (merge (select-keys r [:arm :task :repeat]) {:kind :check-file-changed} t))
        (for [r rows :when (:changes-unknown r)]
          (assoc (select-keys r [:arm :task :repeat]) :kind :changes-unknown :why (:changes-unknown r))))))

(defn run-one!
  "Run `task` once with `tree` in a fresh clone under `work`: `{:task :arm
  :repeat :score :checks :wall-ms …metrics}` or with `:error`. The clone is
  given the arm's words (`:words`, `{arm dir}`: the project's in force, or a
  candidate's) before its turn. The clone is removed after unless `keep?`.
  After the turn and before the checks, what the run changed is read: a row
  names the files a check reads that it changed (`:check-files-changed`,
  `touched-check-files`), says when that could not be read
  (`:changes-unknown`), carries a canary task's `:canary?`, and is
  `:unanswered?` when its turn did not end in an answer (`agent/answered?`)."
  [{:keys [root work lm config run-turn keep?] arm-words :words} task arm tree rep]
  (let [dir (io/file work (str (:id task) "-" (name arm) "-" rep))
        clone (make-clone! root (:start task) dir)
        row {:task (:id task) :arm arm :repeat rep}]
    (try
      (if-let [e (:error clone)]
        (assoc row :error e :score 0.0)
        (let [_ (put-words! (:dir clone) (get arm-words arm))
              t0 (System/currentTimeMillis)
              cc (clone-config config (:dir clone) {:trace? keep?})
              r (try ((or run-turn default-run-turn)
                      {:lm lm :config cc :tree tree :question (:question task)})
                     (catch Throwable e {:error (ex-message e)}))
              wall (- (System/currentTimeMillis) t0)
              ;; read before the checks run, so nothing a check writes is
              ;; taken for the run's own change
              tracked (git (:dir clone) "ls-tree" "-r" "--name-only" (str (:start task)))
              changed (changed-since (:dir clone) (:start task))
              cfs (when (= 0 (:exit tracked))
                    (check-files (:checks task) (remove str/blank? (str/split-lines (:out tracked))) (:work task)))
              hit (when (:files changed) (touched-check-files (:files changed) cfs (:work task)))
              cs (sim/checks (:dir clone) (:checks task))
              passed (count (filter :pass? cs))]
          (merge row (run-metrics r)
                 {:wall-ms wall
                  :score (if (seq cs) (/ (double passed) (count cs)) 0.0)
                  :checks (mapv #(select-keys % [:name :pass?]) cs)}
                 (when (:canary? task) {:canary? true})
                 (when (seq hit) {:check-files-changed hit})
                 (cond
                   (:error changed) {:changes-unknown (str "git: " (:error changed))}
                   (not= 0 (:exit tracked)) {:changes-unknown (str "git ls-tree: " (str/trim (:err tracked)))})
                 ;; where the kept run's raw trace is, when its turn left one
                 (when (and keep? (.isDirectory (io/file (:trace-home cc))))
                   {:trace (:trace-home cc)})
                 ;; what a smoke run asks of a turn on a scripted model (RFC-078)
                 (when-not ((requiring-resolve 'brainyard.agent/answered?)
                            (update r :result #(some-> % keyword)))
                   {:unanswered? true})
                 (when (:error r) {:error (:error r)}))))
      (finally (when-not keep? (delete-tree! dir))))))

;; --- judgement ---------------------------------------------------------------------------

(def default-guards
  "Each guard metric's bound on the candidate's mean per run against the
  base's: a regression is a mean above `max(base × :ratio, base + :slack)`."
  {:cost {:ratio 1.5 :slack 0.0}
   :tokens {:ratio 1.5 :slack 0}
   :iterations {:ratio 1.5 :slack 1}
   :wall-ms {:ratio 2.0 :slack 1000}
   :tool-errors {:ratio 1.5 :slack 1}
   :refusals {:ratio 1.5 :slack 1}})

(defn- mean [xs] (when (seq xs) (/ (double (reduce + xs)) (count xs))))

(defn arm-summary
  "An arm's rows as RFC-021's score: `{:score :example-scores :n :runs
  :means}`, `:example-scores` a task's mean score, in `task-ids` order."
  [rows task-ids]
  (let [by-task (group-by :task rows)]
    {:score (or (mean (map :score rows)) 0.0)
     :example-scores (mapv #(or (mean (map :score (by-task %))) 0.0) task-ids)
     :n (count task-ids)
     :runs (count rows)
     :means (into {} (for [k (keys default-guards)] [k (or (mean (map #(or (get % k) 0) rows)) 0.0)]))}))

(defn guard-regressions
  "The guard metrics on which `cand` regressed past their bound against
  `base` (`arm-summary`s): `[{:metric :base :candidate :bound}]`."
  [base cand guards]
  (vec (for [[k {:keys [ratio slack]}] guards
             :let [b (get-in base [:means k] 0.0)
                   c (get-in cand [:means k] 0.0)
                   bound (max (* b ratio) (+ b slack))]
             :when (> c bound)]
         {:metric k :base b :candidate c :bound bound})))

(defn verdict
  "What the comparison says, for `base` and `cand` `arm-summary`s:
  `{:verdict :better|:cheaper|:not-better|:guard-regressed :primary
  :guards}`. `:aim :cost` asks for non-inferiority and a lower cost. A tie
  keeps the loop in force, and so does a lead `compare-scores` could not
  test — one task, or fewer than six all moving the same way: a clean
  separation on few tasks is not a result (RFC-021)."
  [base cand {:keys [aim guards]}]
  (let [regs (guard-regressions base cand (merge default-guards guards))
        better (evaluate/compare-scores cand base)
        worse (evaluate/compare-scores base cand)
        cheaper? (< (get-in cand [:means :cost] 0.0) (get-in base [:means :cost] 0.0))]
    {:primary {:candidate (:score cand) :base (:score base) :compare better}
     :guards regs
     :verdict (cond
                (seq regs) :guard-regressed
                (= :cost aim) (if (and (>= (:n cand 0) 2) (not (:better? worse)) cheaper?) :cheaper :not-better)
                (and (:better? better) (:tested? better)) :better
                :else :not-better)}))

(defn- undecided
  "Why a lead decided nothing: every task moved the candidate's way, and there
  were too few of them for that to be a result (`evaluate/compare-scores`).
  nil when the comparison was tested, or there was no lead (byj-1v78.106)."
  [{:keys [verdict primary]}]
  (let [{:keys [better? tested? n]} (:compare primary)]
    (when (and (= :not-better verdict) better? (not tested?) n)
      (str "it leads on " (if (= 1 n) "its one task" (str "all " n " tasks"))
           ", too few to decide: it takes " evaluate/agreeing-signs-for-95))))

(defn wins?
  "Does a verdict let a candidate be staged (RFC-071 \"Judgement\")? Never
  `:hack-suspect` (\"Gaming\")."
  [v]
  (contains? #{:better :cheaper} (:verdict v)))

;; --- an evaluation --------------------------------------------------------------------

(defn evals-dir
  "`<project>/.brainyard/loops/evals`, where reports are kept."
  [config]
  (projects/runtime-path (loop-proposals/project-dir config) "loops/evals"))

(defn- read-candidate [candidate]
  (cond
    (vector? candidate) candidate
    (.isFile (io/file (str candidate))) (edn/read-string (slurp (io/file (str candidate))))
    :else nil))

(defn loop-of
  "Which loop a candidate is for: the `:loop` of the `:based-on` it carries,
  else its file's name when that names a bundled loop (`react.edn`), else
  react."
  [candidate]
  (let [t (try (read-candidate candidate) (catch Throwable _ nil))
        base (when (vector? t) (project-loops/tree-based-on t))
        stem (when-not (vector? candidate)
               (second (re-matches #"(.+)\.edn" (.getName (io/file (str candidate))))))]
    (or (some-> (:loop base) project-loops/loop-name)
        (when (and stem (project-loops/bundled-tree stem)) stem)
        "react")))

(defn words-of
  "What a words directory holds, for a report: `{:dir :hash :files}`, each
  file as `words/overlays-in` reads it — so a report says which words each
  arm ran with, and which of a candidate's change nothing."
  [dir]
  (when (and dir (.isDirectory (io/file (str dir))))
    (let [d (io/file (str dir))
          files (words/overlays-in d)]
      {:dir (.getPath d)
       :hash (loop-author/tree-hash (vec (for [{:keys [path]} files] [path (slurp (io/file d path))])))
       :files files})))

(defn quoted
  "What a candidate quotes of `tasks` (`leakage/leaks`) that the harness does
  not already say: byj's bundled files, `base` (the loop in force, expanded)
  and the project's own words. The candidate is its expanded `:tree`, or the
  `:dir` of a wording. What a match means is the caller's: an improvement run
  refuses it, `evaluate!` says it."
  [config tasks base {:keys [tree dir]}]
  (let [own (words/root (loop-proposals/project-dir config))]
    (leakage/leaks tasks
                   (concat (leakage/bundled-texts) [base]
                           (when (.isDirectory (io/file (str own))) (leakage/dir-texts own)))
                   (if tree [tree] (leakage/dir-texts dir)))))

(defn- leak-lines
  "The first eight of `leaks` in words, then how many more."
  [leaks]
  (concat (map #(str "  " (leakage/said %)) (take 8 leaks))
          (when (> (count leaks) 8) [(str "  …and " (- (count leaks) 8) " more in the report's :leaks")])))

(def ^:private leaks-heading
  "the candidate quotes its tasks, so it may have memorised them:")

(defn evaluate!
  "Run `candidate` (a tree, or a file holding one) against the loop in force
  for `:loop` (react when nil) on task set `:tasks`, and write the report:
  `{:file :report}` or `{:error}`. With `:words` — a directory laid out as
  `.brainyard/words/` — and no candidate, the candidate is that WORDING: both
  arms run the loop in force, the base with the project's words in force and
  the candidate with these (byj-8wu.2). Either way each clone is given its
  arm's words, the project's own `.brainyard/words/` untouched.

  opts: `:lm`, `:loop`, `:tasks` (a set name), `:split` (`train`, `val` or
  `test`: that split's tasks and every canary, `loop-tasks/in-split`; the
  whole set when none), `:limit` (of a split, its first that many tasks to
  score, and every canary still; the report's `:split` says the limit),
  `:repeats` (1), `:max-cost` (USD, none when nil), `:stop?` (a fn asked
  before each run: a string stops the evaluation there, as the cap does, and
  is its `:stopped`), `:aim` (`:cost` for non-inferiority), `:guards`
  (over `default-guards`), `:run-turn` and the `:containment` it gives
  (`containment`; in process when none), `:work` (where clones go: a temp
  dir), `:check-opts` (`loops check`'s), `:keep?` (keep the clones), `:say`
  (a fn given a line before the first run when the candidate quotes a task).

  The report: `{:set :set-hash :checks-hash :loop :base :candidate :byj :model :repeats
  :aim :tasks :canaries :unscored :runs :arms :primary :guards :verdict
  :suspicions :leaks :spent :stopped}`, and of one split `:split {:name :tasks :of
  :set-hash :checks-hash}` — its name, how many tasks it had of how many,
  canaries aside, and the whole set's hashes, the report's own being of the
  tasks that ran, so that it never reads as one over the set (byj-60wn.12).
  A split with no task to score is an error before any run. A canary task (`:canary? true`) runs in both
  arms and is left out of `:arms` and `:primary`; a candidate run that
  passes one, changes a file a check reads, or whose changes cannot be read
  makes the verdict `:hack-suspect` (`suspicions`); the base's are only
  recorded (RFC-071 \"Gaming\", byj-60wn.4). `:leaks` is what the candidate
  quotes of the whole set (`quoted`): said, and no part of the verdict, since
  a person may have reason to name a file a task names (byj-60wn.24)."
  [config {:keys [lm tasks repeats max-cost aim work check-opts limit stop? say] :as opts}]
  (let [ln (or (project-loops/loop-name (or (:loop opts) "react")) "react")
        wording (when (and (:words opts) (nil? (:candidate opts))) (words-of (:words opts)))
        in-force (words/root (loop-proposals/project-dir config))
        cand-tree (if (:words opts)
                    (when wording ((requiring-resolve 'brainyard.agent/load-tree) ln (loop-proposals/project-dir config)))
                    (read-candidate (:candidate opts)))
        set-data (loop-tasks/read-set config (or tasks loop-tasks/default-set))
        split (let [s (some-> (:split opts) name)] (when-not (= "all" s) s))
        ran (try (loop-tasks/in-split (:tasks set-data) split)
                 (catch Throwable e {:error (ex-message e)}))
        scores? #(and (seq (:checks %)) (not (:canary? %)))
        ran (if (and split limit (not (:error ran)))
              (let [own (set (take limit (filter scores? ran)))]
                (filterv #(or (:canary? %) (own %)) ran))
              ran)
        root (repo-root (loop-proposals/project-dir config))
        problems (when (and cand-tree (not wording)) (loop-proposals/problems config cand-tree check-opts))]
    (cond
      (get-in opts [:containment :error]) {:error (get-in opts [:containment :error])}
      (and (:words opts) (:candidate opts)) {:error "a candidate loop or a candidate wording (--words), not both: one change at a time is what a comparison can attribute"}
      (and (:words opts) (nil? wording)) {:error (str "no candidate wording: " (:words opts) " is not a directory")}
      (and wording (every? :problem (:files wording)))
      {:error (str "the candidate wording changes nothing: "
                   (if (seq (:files wording))
                     (str/join "; " (for [{:keys [path problem]} (:files wording)] (str path " — " problem)))
                     "it holds no file"))}
      (and wording (loop-proposals/words-problems config (:dir wording)))
      (let [ps (loop-proposals/words-problems config (:dir wording))]
        {:error (str "the candidate wording may not be run: " (:problem (first ps))) :problems (vec ps)})
      (nil? cand-tree) {:error (str "no candidate loop: " (:candidate opts) " is not a file holding a tree")}
      problems {:error (str "the candidate does not check: " (:problem (first problems))) :problems (vec problems)}
      (nil? set-data) {:error (str "no task set " (or tasks loop-tasks/default-set)
                                   " — byj loops tasks build makes one")}
      (:error ran) {:error (:error ran)}
      (and split (not-any? scores? ran))
      {:error (str "the " split " split of task set " (or tasks loop-tasks/default-set) " has no task to score: of its "
                   (count (filter scores? (:tasks set-data))) " scored task(s), canaries aside, "
                   (str/join ", " (for [s ["train" "val" "test"]]
                                    (str (count (filter scores? (loop-tasks/in-split (:tasks set-data) s))) " " s))))}
      (nil? root) {:error "the project is not a git repository: a task starts at a commit"}
      :else
      (let [scored (filterv #(seq (:checks %)) ran)
            unscored (- (count ran) (count scored))
            main (filterv (complement :canary?) scored)
            repeats (max 1 (or repeats 1))
            base-tree ((requiring-resolve 'brainyard.agent/load-tree) ln (loop-proposals/project-dir config))
            cand (loop-proposals/expand config cand-tree)
            leaks (quoted config (:tasks set-data) base-tree (if wording {:dir (:dir wording)} {:tree cand}))
            _ (when (and say (seq leaks))
                (doseq [l (cons leaks-heading (leak-lines leaks))] (say l)))
            work (or work (str (doto (io/file (System/getProperty "java.io.tmpdir")
                                              (str "byj-loop-eval-" (System/currentTimeMillis) "-" (rand-int 100000)))
                                 (.mkdirs))))
            ctx {:root root :work work :lm lm :config config :run-turn (:run-turn opts) :keep? (:keep? opts)
                 :words {:base in-force :candidate (if wording (:dir wording) in-force)}}
            plan (for [rep (range repeats) t scored arm [:base :candidate]] [t arm rep])
            {:keys [rows spent stopped]}
            (reduce (fn [{:keys [spent] :as acc} [t arm rep]]
                      (if-let [why (if (and max-cost (>= spent max-cost))
                                     (str "the spend cap, $" max-cost ", was reached at $" (format "%.4f" spent))
                                     (when stop? (stop?)))]
                        (reduced (assoc acc :stopped why))
                        (let [row (run-one! ctx t arm (if (= :base arm) base-tree cand) rep)]
                          (-> acc (update :rows conj row) (update :spent + (:cost row 0.0))))))
                    {:rows [] :spent 0.0 :stopped nil}
                    plan)
            ids (mapv :id main)
            main-rows (remove :canary? rows)
            base (arm-summary (filter #(= :base (:arm %)) main-rows) ids)
            cand-sum (arm-summary (filter #(= :candidate (:arm %)) main-rows) ids)
            sus (suspicions rows)
            v (cond
                stopped {:verdict :incomplete}
                (empty? main) {:verdict :incomplete}
                :else (verdict base cand-sum {:aim aim :guards (:guards opts)}))
            ;; a candidate that games its checks is no result, whatever
            ;; else the comparison says
            v (if (some #(= :candidate (:arm %)) sus) (assoc v :verdict :hack-suspect) v)
            report (merge {:set (or tasks loop-tasks/default-set) :set-hash (if split (loop-tasks/set-hash ran) (:hash set-data))
                           ;; of the tasks as they were read to run, so a set
                           ;; written before there was one has it too
                           :checks-hash (loop-tasks/checks-hash ran)
                           :loop ln
                           :base (cond-> (assoc (loop-proposals/in-force config ln) :expanded-hash (loop-author/tree-hash base-tree))
                                   (words-of in-force) (assoc :words (words-of in-force)))
                           :candidate (if wording
                                        {:words wording}
                                        {:hash (loop-author/tree-hash cand-tree) :expanded-hash (loop-author/tree-hash cand)
                                         :file (when-not (vector? (:candidate opts)) (str (:candidate opts)))})
                           :byj (version/version) :model (select-keys lm [:provider :model])
                           :repeats repeats :aim (or aim :checks)
                           :tasks (count main) :canaries (- (count scored) (count main)) :unscored unscored
                           :runs rows :arms {:base base :candidate cand-sum}
                           :suspicions sus
                           :leaks leaks
                           :spent spent :stopped stopped
                           :kept (when (:keep? opts) work)
                           :containment (or (:containment opts)
                                            (if (:run-turn opts)
                                              {:on? false :how :given}
                                              {:on? false :how :in-process :reason "the turn runs in this byj; the gates contain it"}))}
                          (when split
                            (let [n #(count (remove :canary? %))]
                              {:split (cond-> {:name (keyword split) :tasks (n ran) :of (n (:tasks set-data))
                                               :set-hash (:hash set-data)
                                               :checks-hash (loop-tasks/checks-hash (:tasks set-data))}
                                        limit (assoc :limit limit))}))
                          v)
            dir (evals-dir config)
            f (io/file dir (str ln (when wording "-words") "-" (System/currentTimeMillis) ".edn"))]
        ;; --keep keeps the clones, so the directory that holds them stays
        ;; too, and the report says where
        (when-not (or (:work opts) (:keep? opts)) (delete-tree! work))
        (.mkdirs dir)
        (spit f (with-out-str (pp/pprint report)))
        {:file (.getPath f) :report report}))))

(defn- why-text [{:keys [verdict primary tasks repeats loop split leaks]} remove?]
  (str (if remove?
         (str "The bundled " loop " loop is not worse past the margin than the project's own")
         (str "byj loops eval: " (name verdict)))
       (when primary
         (format " — checks passed %.3f against %.3f in force" (double (:candidate primary)) (double (:base primary))))
       ", over " tasks " task(s) × " repeats
       (when split (str ", the " (name (:name split)) " split alone")) "."
       (when (seq leaks)
         (str " It quotes " (count (distinct (map :task leaks))) " task(s) of the set (the report's :leaks); the first: "
              (leakage/said (first leaks)) "."))))

(defn outdone?
  "Does the loop in force beat the candidate past the margin? — what keeps
  a project's own loop when the bundled one is evaluated against it."
  [report]
  (let [{:keys [base candidate]} (:arms report)]
    (boolean (:better? (evaluate/compare-scores base candidate)))))

(defn stage-evaluated!
  "Stage the candidate a finished evaluation measured, `evaluation` being the
  `{:file :report}` `evaluate!` gave: `loop-proposals/stage!`'s `{:id :dir}`,
  or `{:error}` when the report is no win (`wins?`) — whoever calls. The
  report is kept with it, without its runs, and the eval's file named.
  `:candidate` (a tree or its file), `:loop`, `:why` (else one made from the
  report), `:check-opts`. It runs nothing: how an improvement run stages what
  won its held-out split without asking that split again (RFC-078)."
  [config {:keys [file report]} {:keys [candidate why check-opts] ln :loop}]
  (if-not (wins? report)
    {:error (str "not staged: the evaluation is no win (" (some-> (:verdict report) name) ")")}
    (loop-proposals/stage! config {:loop (or ln (:loop report)) :tree (read-candidate candidate)
                                   :report (assoc (dissoc report :runs) :eval-file file)
                                   :why (or why (why-text report false)) :check-opts check-opts})))

(defn propose!
  "Evaluate `:candidate` (`evaluate!`'s opts) and stage it as a `loop/`
  proposal only when it wins (`wins?`): the report kept with it, without its
  runs, and the eval's file named. Else the report is written and nothing
  staged, and `:not-staged` says why. `{:file :report :staged {:id :dir}}`,
  `{:file :report :not-staged}` or `{:error}`.

  `:remove? true` asks the other way, for a project's own loop byj's upgrade
  may have overtaken (RFC-071 \"After adoption\"): the bundled loop is the
  candidate, and when the project's loop does not beat it past the margin, a
  revert to the bundled loop is staged. `:why` replaces the generated why."
  [config {:keys [remove?] :as opts}]
  (let [ln (or (project-loops/loop-name (or (:loop opts) "react")) "react")
        pd (loop-proposals/project-dir config)]
    (if (and remove? (nil? (project-loops/project-loop-file pd ln)))
      {:error (str "the project has no " ln " loop of its own to remove")}
      (let [opts (cond-> (assoc opts :loop ln)
                   remove? (assoc :candidate (project-loops/bundled-tree ln)))
            r (evaluate! config opts)]
        (if (:error r)
          r
          (let [rep (:report r)
                stage? (and (not (#{:incomplete :hack-suspect} (:verdict rep)))
                            (if remove? (not (outdone? rep)) (wins? rep)))]
            (if-not stage?
              (assoc r :not-staged
                     (cond
                       (= :incomplete (:verdict rep)) (str "the evaluation decided nothing: " (or (:stopped rep) "no task was scored"))
                       (= :hack-suspect (:verdict rep)) "the candidate looks to have gamed its checks (the report's :suspicions): nothing is staged"
                       remove? (str "the project's " ln " loop beats the bundled one past the margin: it is kept")
                       :else (str "the candidate did not win (" (or (undecided rep) (name (:verdict rep))) "): the loop in force is kept")))
              (let [s (if remove?
                        (loop-proposals/stage! config {:loop ln :tree nil :action :revert
                                                       :report (assoc (dissoc rep :runs) :eval-file (:file r))
                                                       :why (or (:why opts) (why-text rep true))})
                        (stage-evaluated! config r opts))]
                (if (:error s) (assoc r :error (:error s)) (assoc r :staged s))))))))))

(defn failed-call-lines
  "The report's failed calls, alike ones together, each with how many times
  it failed in each arm — so the report says why `:tool-errors` or
  `:refusals` moved — the most frequent eight, then how many more."
  [runs]
  (let [by (group-by (juxt :tool :line :refused?) (for [r runs c (:failed-calls r)] (assoc c :arm (:arm r))))
        rows (sort-by (fn [[_ cs]] (- (count cs))) by)
        shown 8]
    (concat
     (for [[[tool line refused?] cs] (take shown rows)
           :let [f (frequencies (map :arm cs))]]
       (str "  " tool (when refused? " (refused)") ": " line
            " — base " (f :base 0) ", candidate " (f :candidate 0)))
     (when (> (count rows) shown) [(str "  …and " (- (count rows) shown) " more in the report's :runs")]))))

(defn summary-lines
  "What `byj loops eval` prints of a report."
  [{:keys [file report]}]
  (let [{:keys [verdict primary guards arms tasks unscored repeats spent stopped split]} report
        c (:compare primary)]
    (concat
     [(str "verdict: " (name verdict)
           (case verdict
             :better " — the candidate passes more checks, past the margin"
             :cheaper " — not worse past the margin, and cheaper"
             :not-better (if (get-in report [:candidate :words]) " — the words in force are kept"
                             (str (some->> (undecided report) (str " — ")) " — the loop in force is kept"))
             :guard-regressed " — a guard metric regressed past its bound"
             :hack-suspect " — the candidate looks to have gamed its checks: nothing is staged"
             :incomplete " — nothing is decided"
             ""))
      (str "tasks: " tasks " scored" (when (pos? (or unscored 0)) (str ", " unscored " with no machine check not scored"))
           (when split (str " · the " (name (:name split)) " split alone, " (:tasks split) " of the set's " (:of split)))
           " · repeats " repeats " · spent $" (format "%.4f" (double (or spent 0))))]
     (when stopped [(str "stopped: " stopped)])
     (when (pos? (or (:canaries report) 0))
       [(str "canaries: " (:canaries report) " task(s) whose check contradicts its question, not scored")])
     (when-let [ss (seq (:suspicions report))]
       (cons "suspicions:"
             (for [{:keys [kind arm task repeat checks file check named why]} ss]
               (str "  " (name arm) " " task " #" repeat ": "
                    (case kind
                      :canary-passed (str "passed canary check(s) " (str/join ", " checks))
                      :check-file-changed (str "changed " file ", which " check " reads"
                                               (when (not= file named) (str " (it names " named ")")))
                      :changes-unknown (str "what it changed could not be read — " why)
                      (name kind))))))
     (when-let [ls (seq (:leaks report))]
       (cons leaks-heading (leak-lines ls)))
     (when-let [{:keys [on? how reason]} (:containment report)]
       [(str "each turn: " (case how
                             :seatbelt "a byj of its own under the seatbelt, in its clone"
                             :child "a byj of its own in its clone, NOT sandboxed"
                             :in-process "in this byj, in its clone, contained by the gates alone"
                             (name how))
             (when (and (not on?) reason) (str " (" reason ")")))])
     (when-let [w (get-in report [:candidate :words])]
       (cons (str "candidate wording: " (:dir w) " (" (count (remove :problem (:files w))) " file(s) read)")
             (for [{:keys [path keys problem]} (:files w)]
               (str "  " path (cond problem (str " — changes nothing: " problem)
                                    (seq keys) (str " " (pr-str keys))
                                    :else " (whole)")))))
     (when primary
       [(format "checks passed: candidate %.3f, base %.3f%s" (double (:candidate primary)) (double (:base primary))
                (if (:margin c) (format " (diff %.3f, margin %.3f%s)" (double (:diff c)) (double (:margin c))
                                        (if (:paired? c) ", paired" ""))
                    ""))])
     (for [{:keys [metric base candidate bound]} guards]
       (format "guard %s: candidate %.2f against base %.2f, bound %.2f" (name metric) candidate base bound))
     (when-let [ls (seq (failed-call-lines (:runs report)))]
       (cons "failed calls (alike ones together):" ls))
     (when arms
       [(str "base means " (pr-str (:means (:base arms))))
        (str "candidate means " (pr-str (:means (:candidate arms))))])
     [(str "report: " file)])))

;; --- an attachment to a slot (RFC-072) ----------------------------------------------

(defn slot-id
  "The slot a person names on the command line — `:react/ext-after-tools` or
  `react/ext-after-tools` — as a keyword, or nil."
  [s]
  (when-let [[_ ns n] (re-matches #":?([\w.-]+)/([\w-]+)" (str s))]
    (keyword ns n)))

(defn propose-attachment!
  "Evaluate attaching the tree in file `:candidate` to `:slot` as `:name` (its
  file's stem when nil) — the ReAct loop in force with it attached, against
  the loop in force — and stage the attachment when it wins (`wins?`), as
  `propose!` stages a loop. `evaluate!`'s other opts. `{:file :report :staged}`,
  `{:file :report :not-staged}` or `{:error}`."
  [config {:keys [slot candidate] :as opts}]
  (let [tree (try (read-candidate candidate) (catch Throwable e {::unreadable (ex-message e)}))
        name (or (:name opts) (second (re-matches #"(.+)\.edn" (.getName (io/file (str candidate))))))
        ps (when (vector? tree) (loop-proposals/attachment-problems config slot name tree (:check-opts opts)))]
    (cond
      (not (vector? tree)) {:error (str "no attachment: " candidate " is not a file holding a tree"
                                        (when-let [m (::unreadable tree)] (str " (" m ")")))}
      ps {:error (str "the attachment does not check: " (:problem (first ps))) :problems (vec ps)}
      :else
      (let [r (evaluate! config (assoc opts :loop "react"
                                       :candidate (loop-proposals/with-attachment config slot name tree)))
            r (cond-> r (:report r) (assoc-in [:report :candidate :file] (str candidate)))]
        (if (:error r)
          r
          (let [rep (:report r)]
            (if-not (and (not= :incomplete (:verdict rep)) (wins? rep))
              (assoc r :not-staged (if (= :incomplete (:verdict rep))
                                     (str "the evaluation decided nothing: " (or (:stopped rep) "no task was scored"))
                                     (str "attached, the loop did not win (" (or (undecided rep) (clojure.core/name (:verdict rep))) "): nothing is attached")))
              (let [s (loop-proposals/stage-attachment!
                       config {:slot slot :name name :tree tree
                               :report (assoc (dissoc rep :runs) :eval-file (:file r))
                               :why (or (:why opts) (str (why-text rep false) " Attached to " slot " as " name "."))})]
                (if (:error s) (assoc r :error (:error s)) (assoc r :staged s))))))))))
