;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.workflow
  "/workflow (RFC-076): the `workflow$*` commands agent$workflow's loop
  (`brainyard/loops/workflow.edn`) and its turns call to keep a project's
  workflows — the named graphs of stages `.brainyard/deps.edn` holds under
  `:workflows` (RFC-075, byj-dls) — and to run one.

  Keeping them: `workflow$list` and `workflow$show` read them; `workflow$save`
  and `workflow$remove` change one, held to what `byj deps write` holds a
  spec to, shown to the person and written through `deps/write!` only on
  their yes, as `profile$edit` writes the profile.

  Running one (`byj-edw.2`): `workflow$start` opens a run — kept as
  `~/.brainyard/projects/<slug>/workflow-runs/<n>.edn` — and gives its first stage's brief;
  each stage is a ReAct turn the tree includes; `workflow$check` says what
  the turn left and whether what the stage hands on is ready
  (`deps/run-give-row`); the master role's judgement is the predictor
  `workflow/judge`'s; `workflow$settle` hands on to the next stage, has the
  stage go again, or stops the run, under the profile's limits; and
  `workflow$report` is the answer. The order is the tree's.

  Where a stage works (`byj-edw.3`): in this turn, in the project — or,
  for a run in a worktree of its own and for a role whose `:session` is
  `:own`, in a headless session of its own (`teams/start-session!`), in
  a worktree of its own when the role says `:worktree`, asked its brief
  over the session channel by `workflow$delegate`. A stage whose role is
  `:upstream` works where the stage handing to it did. Each stage's session
  is bound to its role in `deps-local.edn`, and each handoff kept there.

  Mechanism only (RFC-001). Every word a model or the person reads is
  `resources/brainyard/workflow/words.edn`'s.

  brainyard has no counterpart; the workbench authors and runs these
  workflows from its own UI, and this is byj's own way to, from a session."
  (:require [brainyard.cost :as cost]
            [brainyard.tool-words :as tool-words]
            [brainyard.projects :as projects]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [brainyard.channel :as channel]
            [brainyard.deps :as deps]
            [brainyard.drive :as drive]
            [brainyard.effect :as fx]
            [brainyard.events :as events]
            [brainyard.flock :as flock]
            [brainyard.json :as json]
            [brainyard.llm :as llm]
            [brainyard.permission :as permission]
            [brainyard.persist :as persist]
            [brainyard.profile :as profile]
            [brainyard.tasks :as tasks]
            [brainyard.teams :as teams]
            [brainyard.which :as which]
            [brainyard.worktree :as worktree]))

(def words-resource "brainyard/workflow/words.edn")

(defn words [] (edn/read-string (slurp (io/resource words-resource))))

(defn- fill
  "`s` with each `{name}` of `vars` filled in one pass, so a value filled in
  — a stage's answer, which may hold braces of its own — is never filled
  again."
  [s vars]
  (str/replace (str s) #"\{([A-Za-z-]+)\}"
               (fn [[m k]] (let [k (keyword k)] (if (contains? vars k) (str (get vars k)) m)))))

(defn- dir-of [config args]
  (or (not-empty (str (:dir args))) (:project-dir config) (:working-dir config) "."))

(defn- id-name [k] (if (keyword? k) (name k) (str k)))

(defn- given
  "`v` when a tool's caller gave it: not nil, not a blank string."
  [v]
  (when-not (or (nil? v) (and (string? v) (str/blank? v))) v))

(defn- ask-person
  "Ask the person through the turn's permission channel (RFC-012), as
  profile$edit does: nil when they allow it, else why not.
  In `:bypass` nobody is asked: nil (byj-br8z)."
  [ctx request]
  (when-not (permission/bypass? ctx)
    (if-let [pf (:permission-fn ctx)]
      (let [r (try (pf (permission/with-agent-mode ctx request)) (catch Throwable e {:denied true :reason (ex-message e)}))]
        (when-not (:allowed r) (or (not-empty (str (:reason r))) "declined")))
      "there is no person to ask in this run")))

;; --- a workflow, in words ---------------------------------------------------------

(defn order
  "The stages of workflow `w` in the order a run works them: each after
  every stage that links to it, ties by name — the order `byj deps write`
  keeps them in. Stages a cycle would hold back come last, by name."
  [{:keys [stages links]}]
  (let [ids (sort-by id-name (keys stages))
        known (set ids)
        preds (reduce (fn [m {:keys [from to]}] (update m to (fnil conj #{}) from)) {} links)]
    (loop [done [] left ids]
      (if (empty? left)
        done
        (if-let [s (first (filter (fn [s] (every? (set done) (filter known (preds s)))) left))]
          (recur (conj done s) (remove #{s} left))
          (into done left))))))

(defn give-words
  "Give `g` of a link, in words: a `:bead` give, deprecated, as the issue
  it is (`deps/bead-as-issue`)."
  [w g]
  (let [gw (:gives w)
        g (deps/bead-as-issue g)]
    (case (:kind g)
      :file (fill (:file gw) {:paths (str/join ", " (:paths g))})
      :issue (if (:id g) (fill (:issue gw) {:id (:id g)}) (fill (:issues gw) {:parent (:parent g)}))
      :branch (:branch gw)
      :note (:note gw)
      (id-name (:kind g)))))

(defn gives-words [w gives]
  (if (seq gives) (str/join ", " (map #(give-words w %) gives)) (:no-gives w)))

(defn role-words
  "Role `r` of `spec`: its id, its title and what it does."
  [spec r]
  (let [{:keys [title does]} (get-in spec [:roles r])]
    (str (id-name r) (when (given title) (str " (" title ")")) (when (given does) (str " — " does)))))

(defn describe
  "Workflow `id` of `spec`, `wf`, as lines: its title and purpose, its
  stages in a run's order, each stage's role, each link's gives, and its
  master."
  [w spec id wf]
  (let [{:keys [title does master stages links]} wf]
    (vec (concat
          [(str (id-name id) (when (given title) (str " — " title)) (when (given does) (str ": " does)))
           (str "  runs: " (str/join " → " (map id-name (order wf))))]
          (for [s (order wf)
                :let [st (get stages s) r (deps/stage-role s st)]]
            (str "  stage " (id-name s) (when (given (:title st)) (str " (" (:title st) ")"))
                 ": role " (role-words spec r)
                 (when (given (:does st)) (str "; here: " (:does st)))))
          (for [{:keys [from to gives]} links]
            (str "  link " (id-name from) " → " (id-name to) ": gives " (gives-words w gives)))
          [(str "  master: " (if master (role-words spec master) "none"))]))))

(defn- workflow-errors
  "The errors `byj deps write` would refuse `spec`'s workflows with: a
  stage or master playing no role, a link naming no stage, a cycle."
  [dir spec]
  (deps/structural-errors dir (select-keys spec [:roles :workflows]) []))

;; --- reading ------------------------------------------------------------------------

(declare runs run-line)

(defn list-workflows
  "`workflow$list`: each of the project's workflows, its stages in order
  and its master; the roles they can play; and what stands in the way of
  writing the spec. `{:text}`."
  [config args]
  (let [dir (dir-of config args)
        w (words)
        {spec :value probs :problems} (deps/read-spec dir)
        ws (sort-by (comp id-name key) (:workflows spec))
        errs (workflow-errors dir spec)
        all-runs (runs dir)]
    {:text (str/join
            "\n"
            (concat
             (if (empty? ws)
               [(:none w)]
               (cons "Workflows (.brainyard/deps.edn):"
                     (for [[id wf] ws]
                       (str "\n" (id-name id)
                            (when (given (:title wf)) (str " — " (:title wf)))
                            (when (given (:does wf)) (str ": " (:does wf)))
                            "\n  " (str/join " → " (map id-name (order wf)))
                            (when (:master wf) (str "; master " (id-name (:master wf))))
                            (when-let [r (first (filter #(= id (:workflow %)) all-runs))]
                              (str "\n  last run " (run-line r)))))))
             [""
              (if (seq (:roles spec))
                (str "Roles: " (str/join "; " (for [r (sort-by id-name (keys (:roles spec)))] (role-words spec r))))
                (:roles-none w))]
             (when (seq errs) (cons "\nErrors:" (map #(str "- " (:message %)) errs)))
             (when (seq probs) (cons "\nProblems reading it:" (map #(str "- " (:key %) " " (:message %)) probs)))))}))

(defn- known-words
  "What follows \"No workflow X in .brainyard/deps.edn\": the ones it has, what
  stands in the way of reading it, or how one is added. A file that did not
  read once said to add one (byj-1v78.98)."
  [spec probs]
  (let [ws (seq (:workflows spec))]
    (cond
      (seq probs) (str (when ws (str "; it has " (str/join ", " (sort (map (comp id-name key) ws)))))
                       (fill (:known-unread (words)) {:problems (str/join "; " (map #(str/trim (str (:key %) " " (:message %))) probs))}))
      ws (str "; it has " (str/join ", " (sort (map (comp id-name key) ws))))
      :else ": /workflow adds one")))

(defn show-workflow
  "`workflow$show`: one workflow whole — its stages, the role each plays
  and what that role does, each link's gives, its master — and the errors
  that name it. `{:text :found?}`."
  [config args]
  (let [dir (dir-of config args)
        w (words)
        {spec :value probs :problems} (deps/read-spec dir)
        id (keyword (str/replace (str/trim (str (:id args))) #"^:" ""))
        wf (get-in spec [:workflows id])]
    (if-not wf
      {:found? false
       :text (if (seq probs)
               (str "No workflow " (id-name id) " in .brainyard/deps.edn" (known-words spec probs) ".")
               (str "No workflow " (id-name id) " in .brainyard/deps.edn."
                    (when-let [ws (seq (keys (:workflows spec)))]
                      (str " It has: " (str/join ", " (sort (map id-name ws))) "."))))}
      {:found? true
       :text (str/join "\n" (concat (describe w spec id wf)
                                    (for [e (workflow-errors dir spec)
                                          :when (= id (get-in e [:target :workflow]))]
                                      (str "  error: " (:message e)))
                                    (for [r (take 5 (filter #(= id (:workflow %)) (runs dir)))]
                                      (str "  run " (run-line r)))))})))

;; --- changing one -------------------------------------------------------------------

(defn- parse-value
  "A tool argument that holds data — a workflow's stages, links or roles:
  as given when the caller passed a map or a list, else read as EDN, else as
  JSON. `{:ok v}`, `{:ok nil}` when not given, or `{:error}`."
  [v]
  (cond (or (map? v) (sequential? v)) {:ok v}
        (nil? (given v)) {:ok nil}
        :else (let [s (str/trim (str v))]
                (try {:ok (edn/read-string s)}
                     (catch Throwable _
                       (try {:ok (json/read-str s)}
                            (catch Throwable e {:error (str "neither EDN nor JSON (" (ex-message e) ")")})))))))

(defn- problems-text [probs]
  (str/join "; " (map #(str (or (not-empty (str (:key %))) "it") " " (:message %)) probs)))

(defn- shown-change
  "What changes from workflow lines `before` to `after`, a line each: the
  lines gone with `- `, the lines new with `+ `."
  [before after]
  (let [b (set before) a (set after)]
    (str/join "\n" (concat (for [l before :when (not (a l))] (str "- " (str/trim l)))
                           (for [l after :when (not (b l))] (str "+ " (str/trim l)))))))

(defn- write-spec!
  "The spec `after` written through `deps/write!` once the person said yes
  to `display`: `{:written? :text}`."
  [ctx dir tool display args after done-text]
  (if-let [why (ask-person ctx {:type :tool-use :action :call :tool tool :pattern tool
                                :display display :args args :effects #{:fs/write}})]
    {:written? false :text (str "Nothing was written (" why "). What the person was asked:\n\n" display)}
    (let [r (deps/write! dir :spec after)]
      (if (:ok r)
        {:written? true
         :text (str done-text (when (:snapshot r) (str " The old file is kept as " (:snapshot r) ".")))}
        {:written? false :text (str "Nothing was written: " (:error r))}))))

(defn save-workflow
  "`workflow$save`: workflow `:id` added, or changed — the fields given
  replace its own, the rest kept. `:stages` and `:links` are its whole
  stages and links when given (EDN or JSON); `:roles` adds or changes roles
  (a map of id to `{:title :does :lm :effort}`), and a role a stage or the master names
  that the spec has not is added bare. A `:bead` give in its links, which
  is deprecated, is written as the `:issue` give that says the same
  (`deps/bead-as-issue`), and said. Held to what `byj deps write` holds a
  spec to; shown to the person as what changes and written only on their
  yes. `{:written? :text}`."
  [config ctx args]
  (let [dir (dir-of config args)
        w (words)
        id-s (str/replace (str/trim (str (:id args))) #"^:" "")
        {spec :value probs :problems} (deps/read-spec dir)
        no (fn [why] {:written? false :text (str "The workflow was not saved: " why ".")})
        parsed (into {} (for [k [:stages :links :roles]] [k (parse-value (get args k))]))
        bad (some (fn [[k r]] (when (:error r) (str (name k) " is " (:error r)))) parsed)]
    (cond
      (not (re-matches #"[A-Za-z0-9_][A-Za-z0-9_.-]*" id-s))
      (no (str "\"" id-s "\" is not an id: letters, digits, _ . and -, not starting with . or -"))
      (seq probs) (no (fill (:unreadable w) {:problems (problems-text probs)}))
      bad (no bad)
      :else
      (let [id (keyword id-s)
            before (get-in spec [:workflows id])
            master (some-> (given (:master args)) str str/trim (str/replace #"^:" ""))
            raw (cond-> (or before {})
                  (given (:title args)) (assoc :title (str (:title args)))
                  (given (:does args)) (assoc :does (str (:does args)))
                  (#{"none" "-"} master) (dissoc :master)
                  (and master (not (#{"none" "-"} master))) (assoc :master master)
                  (some? (:ok (:stages parsed))) (assoc :stages (:ok (:stages parsed)))
                  (some? (:ok (:links parsed))) (assoc :links (:ok (:links parsed))))
            {wv :value wp :problems} (deps/clean-spec {:workflows {id raw}})
            {rv :value rp :problems} (deps/clean-spec {:roles (or (:ok (:roles parsed)) {})})
            cleaned (get-in wv [:workflows id])
            ;; a :bead give, deprecated, written as the issue it is (byj-5q4)
            wf (cond-> cleaned
                 (:links cleaned) (update :links (fn [ls] (mapv #(cond-> % (:gives %) (update :gives (partial mapv deps/bead-as-issue))) ls))))
            as-issue? (not= cleaned wf)
            named (distinct (concat (for [[s st] (:stages wf)] (deps/stage-role s st))
                                    (when (:master wf) [(:master wf)])))
            roles (merge-with merge (or (:roles spec) {}) (:roles rv))
            fresh (remove #(contains? roles %) named)
            roles (into roles (for [r fresh] [r {}]))
            after (-> spec (assoc-in [:workflows id] wf) (assoc :roles roles))
            errs (filter #(= id (get-in % [:target :workflow])) (workflow-errors dir after))
            added-roles (for [r (sort-by id-name (keys roles)) :when (not= (get roles r) (get-in spec [:roles r]))]
                          (str "  " (if (contains? (:roles spec) r) "role " "new role ") (role-words after r)))]
        (cond
          (seq wp) (no (problems-text wp))
          (seq rp) (no (str "roles: " (problems-text rp)))
          (empty? (:stages wf)) (no "a workflow needs at least one stage")
          (seq errs) (no (str/join "; " (map :message errs)))
          (= after spec) (no "what was asked is what it says already")
          :else
          (let [lines (describe w after id wf)
                shown (str/join "\n" (concat (if before
                                               (remove str/blank? [(shown-change (describe w spec id before) lines)])
                                               lines)
                                             added-roles
                                             (when as-issue? [(:as-issue w)])))]
            (write-spec! ctx dir "workflow$save"
                         (fill (if before (:ask-change w) (:ask-add w)) {:id id-s :shown shown})
                         {:id id-s} after
                         (str "The person said yes: workflow " id-s " is "
                              (if before "changed" "added") " in .brainyard/deps.edn.\n\n" shown "\n\n"))))))))

(defn remove-workflow
  "`workflow$remove`: workflow `:id` taken out of the spec, shown to the
  person and written only on their yes; the roles it played stay, as the
  roles of the project's other workflows and handoffs. `{:written? :text}`."
  [config ctx args]
  (let [dir (dir-of config args)
        w (words)
        id-s (str/replace (str/trim (str (:id args))) #"^:" "")
        id (keyword id-s)
        {spec :value probs :problems} (deps/read-spec dir)
        wf (get-in spec [:workflows id])]
    (cond
      (nil? wf) {:written? false :text (str "No workflow " id-s " in .brainyard/deps.edn"
                                                   (when (seq probs) (known-words spec probs)) "; nothing was removed.")}
      (seq probs) {:written? false :text (str "Nothing was removed: " (fill (:unreadable w) {:problems (problems-text probs)}))}
      :else
      (let [shown (str/join "\n" (describe w spec id wf))
            ws (dissoc (:workflows spec) id)
            after (if (seq ws) (assoc spec :workflows ws) (dissoc spec :workflows))]
        (write-spec! ctx dir "workflow$remove" (fill (:ask-remove w) {:id id-s :shown shown})
                     {:id id-s} after
                     (str "The person said yes: workflow " id-s " is removed from .brainyard/deps.edn."))))))

;; --- a run (byj-edw.2) --------------------------------------------------------------

(def ^:private sh-timeout-ms 60000)

(defn- sh
  "`argv` run in `dir`: `{:exit :out :err}`, as deps' bd and gh fns answer."
  [dir & argv]
  (let [r (fx/run!! (apply fx/process-task {:dir (str dir) :out :string :err :string} argv) sh-timeout-ms)]
    (if-let [ok (:ok r)]
      {:exit (:exit ok) :out (str (:out ok)) :err (str (:err ok))}
      {:exit -1 :out "" :err (if (:timeout r) "no answer in time" (str (:err r)))})))

(defn- git-out [dir & args]
  (let [r (apply sh dir "git" args)] (when (= 0 (:exit r)) (str/trim (:out r)))))

(defn- git-lines [dir & args]
  (vec (remove str/blank? (str/split-lines (str (apply git-out dir args))))))

(defn- tree-pathspec
  "What a work tree's change is read from, leaving out what a run itself
  writes: beads, brainyard's own folder and Claude Code's — and the paths
  `allowed` (a role's `:may-change`, byj-mtl8), which a stage may change."
  [allowed]
  (into ["--" "." ":!.beads" ":!.brainyard" ":!.claude"] (map #(str ":!" %)) allowed))

(defn- tree-dirty
  "The work tree at `dir` as `git status --porcelain` says it: each line
  without its leading blanks (git-out trims the first), a vec. Beyond the
  paths `allowed`."
  [dir allowed]
  (mapv #(str/replace % #"^\s+" "") (apply git-lines dir "status" "--porcelain" (tree-pathspec allowed))))

(defn tree-delta
  "The paths a work tree changed in a stage's turn (byj-kyf5): `before` and
  `now` are `tree-dirty`'s lines at the turn's start and now; a line in one
  and not the other names a path that changed, and `commit-paths` are those
  the turn's commits changed. A sorted vec, empty when it is as it was. A
  file modified before the turn and modified again in it reads as it was:
  status says the same of both."
  [before now commit-paths]
  (let [path #(str/replace % #"^\S+\s+" "")
        b (set before) n (set now)]
    (vec (sort (distinct (concat (map path (remove b now)) (map path (remove n before)) commit-paths))))))

(defn builds-nothing?
  "Does stage `st` of `run` play a role that says it builds nothing — its
  `:builds` false (byj-kyf5)? A role that names none builds."
  [run st]
  (false? (:builds (get-in run [:roles (:role st)]))))

(defn may-change
  "The paths stage `st` of `run` may change though its role builds nothing —
  the role's `:may-change` (byj-mtl8): a vec of strings, empty when it names
  none, where any changed path counts."
  [run st]
  (vec (filter string? (:may-change (get-in run [:roles (:role st)])))))

(defn stage-check
  "The command stage `st` of run `run` is held to, its workflow's stage
  `:check` as the run took it at its start, or nil (byj-ijm7)."
  [run st]
  (given (some-> (get-in run [:def :stages (:stage st) :check]) str str/trim)))

(defn- now [] (str (java.time.Instant/ofEpochMilli (System/currentTimeMillis))))

(defn- num-of
  "A run's number as given: a number, or a string of one, `#` before it or not."
  [x]
  (cond (number? x) x (string? x) (parse-long (str/replace (str/trim x) #"^#" "")) :else nil))

(defn- clip [s n]
  (let [s (str/trim (str s))] (if (> (count s) n) (str (subs s 0 n) "…") s)))

(defn stage-attempts
  "How many turns one stage gets in a run: config's
  `:workflow-stage-attempts`, at least 1."
  [config]
  (max 1 (or (num-of (:workflow-stage-attempts config)) 3)))

(defn- few-paths
  "Paths as a list for a reader: a few of them, and how many more."
  [ps]
  (str (str/join ", " (take 4 ps)) (when (> (count ps) 4) (str " and " (- (count ps) 4) " more"))))

(defn- unshared-words
  "`git status --porcelain` lines of `.brainyard/` as a list for a person:
  the paths, a few of them."
  [lines]
  (let [ps (map #(str/trim (subs % (min 3 (count %)))) lines)]
    (few-paths ps)))

(defn runs-dir [dir] (projects/runtime-path dir "workflow-runs"))

(defn run-file [dir n] (io/file (runs-dir dir) (str n ".edn")))

(defn read-run
  "Run `n` of the project at `dir`, or nil."
  [dir n]
  (try (let [f (run-file dir n)]
         (when (.isFile f) (let [m (edn/read-string (slurp f))] (when (map? m) m))))
       (catch Throwable _ nil)))

(defn- write-run!
  "`run` written whole, through a file beside it and a rename. The file's
  name is its own write's, as persist's is: one shared name let the stage's
  session and the runner, writing one run at once, rename it from under each
  other (byj-5oy). Two such writes do not merge: the later whole write is
  the run, and what only the earlier one held is lost."
  [dir run]
  (let [f (run-file dir (:n run))
        tmp (io/file (.getParentFile f) (str "." (:n run) ".edn." (random-uuid) ".tmp"))]
    (io/make-parents f)
    (try
      (spit tmp (with-out-str (pp/pprint run)))
      (when-not (.renameTo tmp f) (io/copy tmp f))
      (finally (when (.exists tmp) (.delete tmp))))
    run))

(defn- last-n-file [dir] (io/file (runs-dir dir) ".last-n"))

(defn- last-n
  "The highest number a removed run had (byj-frz), 0 when none was: a new
  run's number stays above it, so it never names a removed run's branch,
  worktree folder or sessions' labels."
  [dir]
  (or (try (some-> (last-n-file dir) slurp str/trim parse-long) (catch Throwable _ nil)) 0))

(defn runs
  "Every run kept for the project at `dir`, newest first."
  [dir]
  (->> (.listFiles (runs-dir dir))
       (keep (fn [^java.io.File f]
               (when-let [[_ n] (re-matches #"(\d+)\.edn" (.getName f))] (read-run dir (parse-long n)))))
       (sort-by :n >)
       vec))

(defn- next-n!
  "The next run's number, taken: kept in `.last-n` as it is given, one
  process at a time, so two runs opened at once never share one
  (byj-zgjx.2). A start that fails after it leaves the number unused, and a
  branch or worktree left under a number holds up one start, not every one."
  [dir]
  (flock/holding (io/file (runs-dir dir) ".last-n.lock") 10000 "another run is taking its number"
                 #(let [n (inc (reduce max (last-n dir) (map :n (runs dir))))]
                    (spit (last-n-file dir) (str n "\n"))
                    n)))

(defn- tracker-opts
  "What deps checks a bead or issue give with: bd and gh as config's
  `:bd-path` and `:gh-path` find them, and the profile's trackers."
  [config p]
  (let [bd (which/on-path "bd" (or (:bd-path config) (System/getenv "PATH")))
        gh (which/on-path "gh" (or (:gh-path config) (System/getenv "PATH")))]
    (cond-> {:issues (vec (:issues p)) :path-env (or (:bd-path config) (System/getenv "PATH"))}
      bd (assoc :bd-fn (fn [d & args] (apply sh d bd args)))
      gh (assoc :gh-fn (fn [d & args] (apply sh d gh args))))))

(defn- release-item!
  "The bead or GitHub issue `run` claimed released, when it is still in
  progress: a line for the log, or nil."
  [tl run]
  (when-let [id (and (:claimed? run) (:item run))]
    (when (and (drive/reachable? tl id) (= "in_progress" (:status (drive/show-item tl id))))
      (drive/unclaim! tl id)
      (str "↺ " id " released: the run did not finish it"))))

(defn- over?
  "Whether `run`, still marked running, has ended: it was this session's —
  a session's turns run one at a time — or its process is gone."
  [config run]
  (let [sid (not-empty (str (:session-id config)))]
    (or (and sid (= sid (str (:session run))))
        (not (persist/alive? (:pid run))))))

(defn- settle-left!
  "Each run still marked running whose session is over marked stopped, its
  claim released: a run cancelled or gone in a stage's turn."
  [config dir tl w]
  (doseq [r (runs dir) :when (and (= :running (:status r)) (over? config r))]
    (let [line (release-item! tl r)]
      (write-run! dir (cond-> (assoc r :status :stopped :stopped (get-in w [:stops :left]) :ended-at (now))
                        line (update :log (fnil conj []) line))))))

(defn- master-words [w run]
  (if-let [m (get-in run [:def :master])]
    (role-words {:roles (:roles run)} m)
    (:no-master w)))

(defn- profile-words [w p]
  (if-let [g (given (:goal p))]
    (fill (:profile w) {:goal (str/trim g)
                        :scope (str (when-let [in (seq (get-in p [:scope :in]))] (fill (:scope-in w) {:in (str/join "; " in)}))
                                    (when-let [out (seq (get-in p [:scope :out]))] (fill (:scope-out w) {:out (str/join "; " out)})))})
    ""))

(defn- expected
  "What the profile expects of a finished stage's commit, in words."
  [w p]
  (get-in w [:expect (or (profile/level p :git/commit) :ask)]))

(defn- out-links [run s] (filterv #(= s (:from %)) (get-in run [:def :links])))

(defn- place-dir
  "The directory `place` works in: its own, else the project `dir`."
  [dir place]
  (str (or (:dir place) dir)))

(defn- left-apart
  "What the stages handing to stage `i` of `run` left outside its own work
  tree (byj-zgjx.1): a stage two stages hand to works where the last of them
  did, and one in a new worktree starts from a commit, so another's branch, or
  files left uncommitted where it worked, are not there. `pdir` is where stage
  `i` works, nil for a worktree not made yet, and `head` the commit it is at.
  For each stage that left some, `{:stage :dir :branch :commits :files}`:
  how many commits of its branch `head` has not (one picked over counts as
  there), and the files uncommitted in its directory."
  [dir run i pdir head]
  (let [{s :stage} (nth (:stages run) i)
        by-id (into {} (map (juxt :stage identity)) (:stages run))]
    (vec (for [from (distinct (for [{:keys [from to]} (get-in run [:def :links]) :when (= s to)] from))
               :let [f (by-id from)
                     fdir (place-dir dir (:place f))]
               :when (and (= :done (:status f)) (not= fdir (some-> pdir str)) (.isDirectory (io/file fdir)))
               :let [tip (git-out fdir "rev-parse" "HEAD")
                     n (if (and tip (given head))
                         (count (git-lines fdir "rev-list" "--cherry-pick" "--right-only" "--no-merges" (str head "..." tip)))
                         0)
                     files (mapv #(str/replace % #"^\S+\s+" "") (tree-dirty fdir []))]
               :when (or (pos? n) (seq files))]
           {:stage from :dir fdir :commits n :files files
            :branch (let [b (git-out fdir "rev-parse" "--abbrev-ref" "HEAD")] (if (contains? #{nil "" "HEAD"} b) (str tip) b))}))))

(defn- apart-words
  "What `left-apart` found of one stage, for the brief of the stage it hands to."
  [w {:keys [stage dir branch commits files]}]
  (str (when (pos? commits) (fill (:apart w) {:from (id-name stage) :branch branch :dir dir :k commits}))
       (when (seq files) (fill (:apart-files w) {:from (id-name stage) :dir dir :paths (few-paths files)}))))

(defn- held-to
  "What stage `st` of `run` is held to beyond its role's words, said in its
  brief before its turn and not only after it failed it (byj-zgjx.7): that its
  role builds nothing, but for the paths it may change, and its own check."
  [w run st]
  (str (when (builds-nothing? run st)
         (let [a (may-change run st)]
           (if (seq a)
             (fill (:held-tree-but w) {:allowed (str/join ", " a)})
             (:held-tree w))))
       (when-let [c (stage-check run st)] (fill (:held-check w) {:command c}))))

(defn- brief-of
  "Stage `i` of `run`'s brief: the run and its work, the profile's goal and
  scope, the workflow's flow, the stage's role, what the stages linking to
  it handed it — and where that is when it is not in the stage's own work
  tree (`apart`, `left-apart`'s) — what it hands on, and what
  `workflow$check` will hold it to: what the profile expects of a commit, its
  role's limits and its own check (`held-to`)."
  [w p run i apart]
  (let [{:keys [def stages]} run
        spec {:roles (:roles run)}
        {s :stage r :role} (nth stages i)
        by-id (into {} (map (juxt :stage identity)) stages)
        handed (apply str (for [{:keys [from to gives]} (:links def)
                                :let [f (by-id from)]
                                :when (and (= s to) (= :done (:status f)))]
                            (fill (:handed w) {:from (id-name from) :role (id-name (:role f)) :gives (gives-words w gives)
                                               :answer (or (not-empty (str/trim (str (:answer f)))) (:no-progress w))})))
        handed (str handed (apply str (map #(apart-words w %) apart)))
        outs (out-links run s)
        here (get-in def [:stages s])]
    (fill (:brief w)
          {:n (:n run) :workflow (id-name (:workflow run))
           :title (if (given (:title def)) (str " (" (:title def) ")") "")
           :work (:work-text run) :profile (profile-words w p)
           ;; a run built on a branch says so (byj-cm4.3)
           :builds (str (when-let [of (:again run)]
                          ;; run again (byj-cm4.2): the verdict and what to change, before all else
                          (str (fill (:again w) {:of of
                                                 :verdict (if-let [v (:again-verdict run)] (fill (:again-verdict w) {:verdict (id-name v)}) "")
                                                 :note (or (given (:again-note run)) (fill (:no-note w) {:of of}))})
                               ;; again from a named stage (byj-1eou): the stages kept
                               (when-let [from (:again-stage run)]
                                 (str " " (fill (:again-from w)
                                                {:of of :stage (id-name from)
                                                 :kept (str/join ", " (for [st stages :when (:kept st)] (id-name (:stage st))))})))
                               "\n\n"))
                        (when-let [f (given (:from run))] (str (fill (:builds w) {:from f}) "\n\n")))
           :flow (str/join " → " (map (comp id-name :stage) stages))
           :stage (id-name s)
           ;; the brief ends the role with its own full stop
           :role (str/replace (str (role-words spec r) (when (given (:does here)) (str "; in this workflow: " (:does here))))
                              #"\.\s*$" "")
           :handed handed
           :next (if (seq outs)
                   (str/join "\n" (for [{:keys [to gives]} outs] (fill (:hands-on w) {:to (id-name to) :gives (gives-words w gives)})))
                   (:last w))
           :expect (expected w p)
           :held (held-to w run (nth stages i))
           :end (if (seq outs)
                  (fill (:end-on w) {:to (str/join " and " (map (comp id-name :to) outs))})
                  (:end-last w))})))

(defn- item-of
  "The bead or GitHub issue `work` starts with, as its tracker says it —
  `{:id :title :description :status :more}`, :more the words after it — or
  nil when it names none. Punctuation closing the id is not part of it:
  workflow/route writes `ID: the rest`, and `rc-qjc:` named no bead, so the
  stages were told that line and not the bead (byj-kh8n.1)."
  [tl work]
  (let [work (str/trim (str work))
        tok (first (str/split work #"\s+"))
        id (str/replace (str tok) #"[:,.;)\]]+$" "")]
    (when (and (not (str/blank? id))
               (or (drive/github-id? id) (re-matches #"[A-Za-z][A-Za-z0-9_]*-[A-Za-z0-9]+(?:\.\d+)*" id))
               (drive/reachable? tl id))
      (when-let [it (drive/show-item tl id)]
        (assoc it :id id :more (str/trim (subs work (count tok))))))))

;; --- where a stage works (byj-edw.3) ------------------------------------------------

(defn- elsewhere? [place] (not= :here (:key place :here)))

(defn- handing-stage
  "The stage that hands stage `i` of `run` its work: of those linking to
  it and done, the last in the run's order; nil for a stage nothing hands to."
  [run i]
  (let [s (:stage (nth (:stages run) i))
        froms (set (for [{:keys [from to]} (get-in run [:def :links]) :when (= s to)] from))]
    (last (filter #(and (froms (:stage %)) (= :done (:status %))) (take i (:stages run))))))

(defn- place-of
  "Where stage `i` of `run` works, as its role's `:session` says (RFC-075):
  `:own`, a session of its own — keyed by the stage — in a new worktree
  when the role says `:worktree` (branched from where the stage handing to
  it worked), else in that stage's directory; `:upstream`, the default,
  where the stage handing to it worked, or the run's own place (`:root`)
  for a stage nothing hands to. A place is `{:key :here}` — this turn, in
  the project — or `{:key k :dir d}`, a session keyed `k` working in `d`;
  a new worktree's place says its `:branch` and `:from`, and gets its
  `:dir` when the stage's turn begins (`workflow$delegate`)."
  [dir run i]
  (let [{s :stage r :role} (nth (:stages run) i)
        role (get-in run [:roles r])
        upstream (or (:place (handing-stage run i)) (:root run) {:key :here})]
    (if (= :own (:session role))
      (if (:worktree role)
        {:key s :branch (str "workflow/" (id-name (:workflow run)) "-" (:n run) "-" (id-name s))
         :from (place-dir dir upstream)}
        {:key s :dir (place-dir dir upstream)})
      upstream)))

(defn stage-asks
  "The model and effort stage `i` of `run` asks (byj-1wp1): its workflow's
  stage's `:lm` and `:effort`, each over its role's as the run took them at
  its start; nil for one neither names, which is the session's."
  [run i]
  (let [{s :stage r :role} (nth (:stages run) i)
        st (get-in run [:def :stages s])
        role (get-in run [:roles r])]
    {:lm (or (given (:lm st)) (given (:lm role)))
     :effort (or (given (:effort st)) (given (:effort role)))}))

(defn master-asks
  "The model and effort run `run`'s master role asks for its judgement of
  each stage (byj-1wp1); nil for one it does not name."
  [run]
  (let [role (get-in run [:roles (get-in run [:def :master])])]
    {:lm (given (:lm role)) :effort (given (:effort role))}))

(defn- asks-out
  "What a run command hands the loop of what the next turn asks (byj-1wp1):
  `:lm` and `:effort`, the stage's the run is at, and `:master-lm` and
  `:master-effort`, its master's; each blank for the session's, and all of them
  for an answer that stops or a run not kept."
  [dir n out]
  (let [run (when (and n (not (:stop out))) (read-run dir n))
        i (:at run)
        {:keys [lm effort]} (when (and run i (< i (count (:stages run)))) (stage-asks run i))
        m (when run (master-asks run))
        s #(if (keyword? %) (name %) (str (or % "")))]
    (assoc out :lm (s lm) :effort (s effort) :master-lm (s (:lm m)) :master-effort (s (:effort m)))))

(defn- begin-stage
  "`run` with stage `i` begun: where it works, the HEAD it began at there,
  its brief, and the model and effort it asks when it names them
  (`stage-asks`)."
  [w p dir run i]
  (let [place (place-of dir run i)
        head (or (git-out (or (:dir place) (:from place) dir) "rev-parse" "HEAD") "")
        ;; a stage whose role builds nothing: how its work tree was at the start
        ;; (a new worktree starts clean), to compare after its turn (byj-kyf5)
        tree (when (builds-nothing? run (nth (:stages run) i))
               (if (:branch place) [] (tree-dirty (or (:dir place) dir) (may-change run (nth (:stages run) i)))))
        asks (into {} (remove (comp nil? val)) (stage-asks run i))
        run (update-in run [:stages i] #(merge (apply dissoc % [:lm :effort])
                                               (cond-> {:status :working :started-at (now) :place place :head head} tree (assoc :tree tree))
                                               asks))]
    (assoc-in run [:stages i :brief] (brief-of w p run i (left-apart dir run i (when (or (:dir place) (not (:branch place))) (place-dir dir place)) head)))))

(defn- update-local!
  "deps-local.edn rewritten as `f` of it: what byj deps reads of the
  sessions playing each role and the handoffs made (RFC-075). Bookkeeping:
  a write that fails stops no run."
  [dir f]
  (try (let [{local :value} (deps/read-local dir)]
         (deps/write! dir :local (f local)))
       (catch Throwable _ nil)))

(defn- note-begun!
  "Stage `i` of `run` begun in session `sid`: bound to its role, and, on its
  first turn, the handoff to it from each stage handing it work kept."
  [dir run i sid]
  (when (given sid)
    (let [{r :role k :attempts} (nth (:stages run) i)
          to (:stage (nth (:stages run) i))
          linked (set (for [l (get-in run [:def :links]) :when (= to (:to l))] (:from l)))
          ;; each stage that handed it work, not only the one it works on from
          froms (distinct (for [f (:stages run) :when (and (linked (:stage f)) (= :done (:status f)))] (:role f)))]
      (update-local! dir (fn [local]
                           (cond-> local
                             (not (some #{sid} (get-in local [:bindings r])))
                             (update-in [:bindings r] (fnil conj []) sid)
                             (and (seq froms) (zero? (or k 0)))
                             (update :handed (fnil into []) (for [f froms] {:from f :to r :session sid :at (java.util.Date.)}))))))))

(defn- master-session
  "The live session playing run `run`'s master role, as deps-local.edn binds
  sessions to roles (RFC-075): the last bound that is live, never this one;
  nil when none is."
  [config dir run]
  (when-let [m (get-in run [:def :master])]
    (let [{local :value} (try (deps/read-local dir) (catch Throwable _ nil))]
      (some #(let [s (channel/find-session config %)] (when-not (:error s) s))
            (reverse (get-in local [:bindings m]))))))

(defn master-tell
  "How the master's session is told (byj-cm4.8): config's
  `:workflow-master-tell` — `:turn`, each telling a turn of its own; `:note`,
  each a note for people only, which costs nothing and is never a turn; or
  `:end`, the default, the run's start and handoffs as notes and its end as a
  turn, so the master answers once, about the whole run."
  [config]
  (let [m (some-> (:workflow-master-tell config) given name keyword)]
    (if (#{:turn :note :end} m) m :end)))

(defn- tell-master!
  "Run `run`'s master session told `text` (byj-cm4.5): `end?` for how the run
  ended. As `master-tell` says, a turn of its own (queued, taken when it is
  idle, not waited for) or a note for people only (RFC-043, never a turn) —
  the master's judge still decides. A line for the run's log, or nil when no
  session plays the master."
  [config dir run text & [end?]]
  (when-let [s (master-session config dir run)]
    (let [mode (master-tell config)
          turn? (or (= :turn mode) (and end? (= :end mode)))
          msg (if turn?
                {:op :inject :as :turn :text text :await? false :from (:session-id config)}
                {:op :inject :as :note :text text :from (:session-id config)})
          r (try (channel/request! (:ask-socket-path s) msg 5000)
                 (catch Throwable e {:status :error :error (ex-message e)}))
          who (or (given (:label s)) (:session-id s))]
      (if (= :ok (:status r))
        (str "→ " who " (the master) told" (when-not turn? " in a note"))
        (str "→ " who " (the master) not told: " (or (:error r) "no answer"))))))

(defn start-run
  "`workflow$start`: open a run of workflow `:workflow` on `:work` — words,
  or a bead id or GitHub issue (`#N`) first, which the run claims and, when
  it is done, closes as the profile's `:issue/close` says. A run kept as
  running whose session is over is first marked stopped. Stops with why when
  the project has no profile, the workflow is not there or cannot be
  written, or there is no work. `:worktree` true runs it in a worktree of
  its own, on a branch `workflow/<workflow>-<n>`, each stage in a session
  there. `:from` names the branch or commit that worktree starts from (HEAD
  when absent; byj-cm4.3), and asks for one: refused before opening when it
  is not a commit; the record keeps it as `:from`, its commit as `:base`, and
  each brief says what the run builds on. `:by-hand` yes has the run wait
  after each stage judged done, `:paused`, for the person to hand it on
  (`workflow$resume`; byj-cm4.1). `{:stop :stopped :run :brief :master
  :elsewhere}`, `:elsewhere` whether the first stage works in a session of
  its own."
  [config ctx args]
  (let [dir (dir-of config args)
        w (words)
        p (profile/read-profile dir)
        tl (drive/tools config args dir p)
        wid (keyword (str/replace (str/trim (str (:workflow args))) #"^:" ""))
        {spec :value probs :problems} (deps/read-spec dir)
        wf (get-in spec [:workflows wid])
        work (str/trim (str (:work args)))
        errs (filter #(= wid (get-in % [:target :workflow])) (workflow-errors dir spec))
        from (given (some-> (:from args) str str/trim))
        ;; workflow$again's (byj-cm4.2): the worktree of the run it is again
        ;; of, and that run
        given-root (::root args)
        again (::again args)
        ;; workflow$again's from a named stage (byj-1eou): the earlier run's
        ;; records of the stages before it, kept as done
        kept (vec (::kept args))
        k (count kept)
        yes? (fn [v] (contains? #{true "true" "yes"} (cond-> v (string? v) (-> str/trim str/lower-case))))
        by-hand? (yes? (:by-hand args))
        ;; a branch to build on asks for a worktree of its own (byj-cm4.3)
        isolate? (or (some? from)
                     (contains? #{true "true" "yes"} (cond-> (:worktree args) (string? (:worktree args)) (-> str/trim str/lower-case))))
        stop (fn [why] {:stop true :stopped why :run "" :brief "" :master "" :elsewhere false})]
    (when p (settle-left! config dir tl w))
    (cond
      (nil? p) (stop (get-in w [:stops :no-profile]))
      (nil? wf) (stop (fill (get-in w [:stops :no-workflow])
                            {:workflow (id-name wid)
                             :known (known-words spec probs)}))
      (seq errs) (stop (fill (get-in w [:stops :errors]) {:workflow (id-name wid) :errors (str/join "; " (map :message errs))}))
      (str/blank? work) (stop (get-in w [:stops :no-work]))
      (and from (nil? (git-out dir "rev-parse" "--verify" "--quiet" (str from "^{commit}"))))
      (stop (fill (get-in w [:stops :no-ref]) {:ref from}))
      :else
      (let [item (item-of tl work)
            {:keys [Kind]} (when item (get-in (drive/words) [:kinds (if (drive/github-id? (:id item)) :github :beads)]))
            n (next-n! dir)
            wt (when (and isolate? (not given-root))
                 (worktree/add! dir (io/file (runs-dir dir) (str n) "worktree") (str "workflow/" (id-name wid) "-" n) from))
            stages (order wf)
            role-of #(deps/stage-role % (get-in wf [:stages %]))
            roles (into {} (for [r (distinct (concat (map role-of stages) (when (:master wf) [(:master wf)])))]
                             [r (get-in spec [:roles r])]))
            head (or (git-out (or (:dir given-root) dir) "rev-parse" (str (or (when-not given-root from) "HEAD") "^{commit}")) "")
            claimed? (boolean (when (and item (not= "closed" (:status item)) (not (:error wt)))
                                (:ok? (drive/claim! tl (:id item)))))
            run {:n n :workflow wid :status :running
                 :work work
                 :work-text (if item
                              (str (fill (:item w) {:Kind Kind :id (:id item) :title (:title item)
                                                    :description (str/trim (str (:description item)))})
                                   (let [more (:more item)]
                                     (when-not (str/blank? more) (str "\n\n" more))))
                              work)
                 :item (:id item) :claimed? claimed?
                 :session (str (:session-id config)) :pid (persist/own-pid)
                 :started-at (now) :base head
                 :branch (git-out dir "rev-parse" "--abbrev-ref" "HEAD")
                 :def wf :roles roles :at k :failures 0 :usd 0 :log []
                 :root (cond given-root given-root
                             (:dir wt) {:key :root :dir (:dir wt) :branch (:branch wt)}
                             :else {:key :here})
                 :stages (vec (map-indexed (fn [i s]
                                             (if (< i k)
                                               (update (nth kept i) :kept #(or % (:again again)))
                                               {:stage s :role (role-of s) :status :pending :attempts 0}))
                                           stages))}]
        (if (:error wt)
          (stop (:error wt))
          (let [run (begin-stage w p dir (cond-> run
                                           from (assoc :from from)
                                           by-hand? (assoc :by-hand true)
                                           again (merge again)
                                           (pos? k) (update :log conj (str "↩ again of #" (:again again) " from " (id-name (nth stages k))
                                                                           ": " (str/join ", " (map id-name (take k stages)))
                                                                           " kept as done there")))
                                 k)
                place (get-in run [:stages k :place])
                ;; the session supervising it told it has started (byj-cm4.5)
                told (tell-master! config dir run (fill (:tell-start w) {:n n :workflow (id-name wid)
                                                                         :title (if (given (:title wf)) (str " (" (:title wf) ")") "")
                                                                         :work (:work-text run)
                                                                         :flow (str/join " → " (map id-name stages))
                                                                         :master (master-words w run)}))
                run (cond-> run
                      told (update :log conj told)
                      ;; what of .brainyard/ is not committed is not in its
                      ;; worktree, whose sessions read their branch's (byj-9f8)
                      (:unshared wt) (update :log conj (fill (:unshared w) {:paths (unshared-words (:unshared wt))})))]
            (write-run! dir run)
            (when-not (elsewhere? place) (note-begun! dir run k (:session-id config)))
            {:stop false :stopped "" :run n :brief (get-in run [:stages k :brief]) :master (master-words w run)
             :elsewhere (elsewhere? place)}))))))

(defn check-timeout-ms
  "How long a stage's own check runs before it is stopped and taken as
  failed: config's `:workflow-check-timeout-ms` (byj-ijm7)."
  [config]
  (or (num-of (:workflow-check-timeout-ms config)) 1800000))

(def ^:private check-tail-lines
  "How many of the last lines a check printed are kept with the stage, and
  handed to its next turn."
  60)

(def ^:private check-tail-chars
  "The most characters of those lines kept, the last ones."
  4000)

(defn- tail-of [out]
  (let [t (str/join "\n" (take-last check-tail-lines (str/split-lines (str/trimr (str out)))))]
    (if (> (count t) check-tail-chars) (str "…" (subs t (- (count t) check-tail-chars))) t)))

(defn- check-refusal
  "Why stage `st`'s check `cmd` may not run now, nil when it may, or
  `::asked` when the person just said yes. It is held to what a command a
  session runs is held to: `:bash-deny-commands` and `:bash-allow-commands`
  (`permission/command-problem`), and `task$run`'s verdict — refused, or
  asked through the turn's permission channel once a run, the yes kept with
  the run as `:checks-allowed`."
  [config ctx run st cmd pdir]
  (let [ctx (update ctx :config #(or % config))]
    (or (:reason (permission/command-problem (:config ctx) cmd))
        (let [{:keys [verdict why]} (permission/tool-verdict "task$run" ctx)]
          (case verdict
            :deny why
            :ask (when-not (some #{cmd} (:checks-allowed run))
                   (or (ask-person ctx {:type :command :action :run :tool "workflow$check" :pattern "workflow$check"
                                        :display (fill (:ask-check (words)) {:stage (id-name (:stage st)) :n (:n run)
                                                                             :command cmd :dir pdir})
                                        :args {:command cmd}})
                       ::asked))
            nil)))))

(defn- run-check
  "Command `cmd` run in `pdir` by bash, its output and errors as one, for at
  most `timeout` ms, its process tree ended then: `{:exit :tail :s}`, or
  `{:timeout true :tail :s}`. A cancelled turn ends it and is not taken as
  its result."
  [cmd pdir timeout]
  (let [t0 (System/currentTimeMillis)
        r (fx/run!! (fx/process-task {:dir (str pdir) :in "" :out :string :err :out :env (fx/tool-shell-env nil)} "bash" "-c" cmd) timeout)
        s (quot (- (System/currentTimeMillis) t0) 1000)]
    (cond
      (:interrupted r) (throw (InterruptedException. "interrupted while a stage's check ran"))
      (contains? r :ok) {:exit (:exit (:ok r)) :tail (tail-of (:out (:ok r))) :s s}
      (:timeout r) {:timeout true :tail "" :s s}
      :else {:exit -1 :tail (str (or (some-> (:err r) ex-message) (:err r))) :s s})))

(defn check-failed?
  "Did stage `st`'s check fail on its current turn — ran and did not end
  with 0, or ran out of time? A check not run (refused) is not failed here."
  [st]
  (let [c (:check st)]
    (boolean (and c (= (:attempt c) (:attempts st 0)) (not (:refused c))
                  (or (:timeout c) (not= 0 (:exit c)))))))

(defn- check-said [w {:keys [command exit timeout refused tail s]}]
  (let [tail (or (not-empty tail) (:no-progress w))]
    (cond
      refused (fill (get-in w [:check-ran :refused]) {:command command :why refused})
      timeout (fill (get-in w [:check-ran :timeout]) {:command command :s s :tail tail})
      (= 0 exit) (fill (get-in w [:check-ran :passed]) {:command command :s s})
      :else (fill (get-in w [:check-ran :failed]) {:command command :exit exit :s s :tail tail}))))

(defn check-stage
  "`workflow$check`: what the current stage's turn of run `:run` left —
  the work tree's uncommitted files, the commits since the stage began —
  each give of the links it hands on by, checked from that and from its
  `:answer` (`deps/run-give-row`), and what the profile expects of finished
  work; and the stage's own check, when its workflow names one
  (`stage-check`, byj-ijm7): run in that work tree, held to what a command a
  session runs is held to (`check-refusal`), its exit and last lines kept as
  the stage's `:check`, marked with the turn it checked. Kept with the stage.
  Changes the project only as the check does. `{:text}`."
  ([config args] (check-stage config {} args))
  ([config ctx args]
  (let [dir (dir-of config args)
        w (words)
        n (num-of (:run args))
        run (when n (read-run dir n))]
    (if-not run
      {:text (str "No run " (:run args) " to check.")}
      (let [p (profile/read-profile dir)
            i (:at run)
            {s :stage r :role head :head k :attempts place :place :as st} (nth (:stages run) i)
            ;; the stage's own work tree: the project's, or its worktree's
            pdir (place-dir dir place)
            dirty (git-lines pdir "status" "--porcelain" "--" "." ":!.beads" ":!.brainyard" ":!.claude")
            changed (when (given head)
                      (distinct (concat (git-lines pdir "diff" "--name-only" head)
                                        (git-lines pdir "ls-files" "-o" "--exclude-standard"))))
            log (when (given head) (git-lines pdir "log" (str head "..HEAD") "--format=%h %s"))
            opts (tracker-opts config p)
            ;; the work of a stage handing to it, on a branch still not in its tree
            apart (filter #(pos? (:commits %)) (left-apart dir run i pdir (git-out pdir "rev-parse" "HEAD")))
            ev {:changed (remove #(re-find #"^\.(brainyard|beads|claude)/" %) changed)
                :commits (count log) :answer (:answer args)}
            outs (out-links run s)
            rows (vec (for [{:keys [to gives]} outs]
                        {:to to :gives (mapv #(deps/run-give-row pdir % ev opts) gives)}))
            gw (fn [g row] (str (give-words w g) " — " (if (:ready row) "ready" "not ready") " (" (:detail row) ")"))
            ;; the stage's own check (byj-ijm7), after what the turn left is read
            ;; a stage whose role builds nothing: what its turn changed in the
            ;; work tree, against how it was at the start (byj-kyf5)
            moved (when (and (builds-nothing? run st) (vector? (:tree st)))
                    (let [allowed (may-change run st)]
                      (tree-delta (:tree st) (tree-dirty pdir allowed)
                                  (when (given head) (apply git-lines pdir "diff" "--name-only" (str head "..HEAD") (tree-pathspec allowed))))))
            cmd (stage-check run st)
            refusal (when cmd (check-refusal config ctx run st cmd pdir))
            ck (when cmd
                 (merge {:command cmd :attempt (or k 0) :at (now)}
                        (if (string? refusal)
                          {:refused refusal}
                          (run-check cmd pdir (check-timeout-ms config)))))]
        (write-run! dir (cond-> (assoc-in run [:stages i :gives]
                                          (vec (for [{:keys [to gives]} rows]
                                                 {:to to :ready (every? :ready gives) :gives (mapv #(select-keys % [:kind :ready :detail]) gives)})))
                          ck (assoc-in [:stages i :check] ck)
                          (some? moved) (assoc-in [:stages i :tree-changed] {:attempt (or k 0) :paths (vec moved)})
                          (= ::asked refusal) (update :checks-allowed (fnil conj []) cmd)))
        {:text (str/join "\n"
                         (remove nil?
                         (concat
                          [(fill (:check-head w) {:stage (id-name s) :role (id-name r) :n n :k (inc k) :max (stage-attempts config)})
                           (when (elsewhere? place)
                             (str "Worked in " pdir (when-let [b (or (:branch place) (git-out pdir "rev-parse" "--abbrev-ref" "HEAD"))] (str ", on " b))))
                           (str "Uncommitted: " (if (seq dirty) (str/join ", " (map #(subs % (min 3 (count %))) dirty)) "nothing"))
                           (str "Commits since the stage began: " (if (seq log) (str/join "; " log) "none"))]
                          (if (seq outs)
                            (for [[{:keys [to gives]} row] (map vector outs rows)]
                              (fill (:check-gives w) {:to (id-name to)
                                                      :gives (if (seq gives) (str/join "; " (map gw gives (:gives row))) (:no-gives w))}))
                            [(:check-last w)])
                          (for [a apart]
                            (fill (:check-apart w) {:from (id-name (:stage a)) :branch (:branch a) :k (:commits a)}))
                          (when ck [(check-said w ck)])
                          (when (seq moved) [(fill (:check-tree w) {:paths (str/join ", " moved)})])
                          [(str "Expected: " (expected w p))])))})))))

(defn done-checks
  "The done checks an issue's `description` lists under its Done when — a
  heading (`## Done when`) or a line `Done when:` — each a list item that
  starts with its id, `- D1: …`, a line that wraps going on with the item
  before it; the list ends at the next heading. `[{:id \"D1\" :text …}]`,
  empty for none (byj-kh8n.2)."
  [description]
  (let [lines (str/split-lines (str description))
        start (first (keep-indexed (fn [i l] (when (re-find #"(?i)^\s*(?:#+\s*)?\**done when\**\s*:?\s*$" l) i)) lines))]
    (if-not start
      []
      (->> (drop (inc start) lines)
           (take-while #(not (re-find #"^\s*#" %)))
           (reduce (fn [acc l]
                     (if-let [[_ id text] (re-find #"^\s*[-*•]\s*\**(D\d+)\**\s*[:.)—–-]\s*(.*)$" l)]
                       (conj acc {:id id :text (str/trim text)})
                       (if (and (seq acc) (not (str/blank? l)) (not (re-find #"^\s*[-*•]" l)))
                         (update-in acc [(dec (count acc)) :text] str " " (str/trim l))
                         acc)))
                   [])
           (filterv #(not (str/blank? (:text %))))))))

(defn checks-said
  "Each of `checks` as a verification turn's `answer` says it — a line
  `D1: met — evidence` or `D1: not met — why` — with `:met` and
  `:evidence`; a check the answer does not say is not met (byj-kh8n.2)."
  [w checks answer]
  (let [said (reduce (fn [m l]
                       (if-let [[_ id verdict more] (re-find #"(?i)^[\s\-*•`]*\**(D\d+)\**\s*[:.)—–-]?\s*\**(not met|met)\**\b[\s:.,—–-]*(.*)$" l)]
                         (let [id (str/upper-case id)]
                           (if (contains? m id) m (assoc m id {:met (= "met" (str/lower-case verdict)) :evidence (str/trim more)})))
                         m))
                     {} (str/split-lines (str answer)))]
    (vec (for [{:keys [id] :as c} checks]
           (merge c (get said id {:met false :evidence (:check-not-said w)}))))))

(defn- close-item!
  "The run's bead or issue closed, its stages done, as the profile's
  `:issue/close` says: a log line."
  [ctx tl w p run summary]
  (when-let [id (:item run)]
    (let [it (when (drive/reachable? tl id) (drive/show-item tl id))
          no (cond
               (nil? it) (str (if (drive/github-id? id) "gh" "bd") " could not read it")
               (= "closed" (:status it)) nil
               :else (case (profile/level p :issue/close)
                       :act nil
                       :never "the profile has no agent close one"
                       (ask-person ctx {:type :tool-use :action :call :tool "workflow$settle" :pattern "workflow$settle"
                                        :display (fill (:ask-close w) {:id id :title (:title it) :n (:n run)
                                                                       :workflow (id-name (:workflow run)) :summary summary})
                                        :args {:item id}})))]
      (cond
        (= "closed" (:status it)) (str "✓ " id " was closed in its turn")
        no (str "• " id " left open: " no)
        :else (let [r (drive/close! tl id (str "/workflow run #" (:n run) " of " (id-name (:workflow run)) ": " summary))]
                (if (:ok? r) (str "✓ " id " closed") (str "• " id " close failed: " (:said r))))))))

(defn- held-for-person
  "What the project's profile `p` holds for the person, a line an axis: those
  at `:ask` or `:never`. No profile holds what the default preset does
  (byj-xxsu)."
  [p]
  (let [p (or p (profile/resolve-profile {}))
        held (for [a (:axes (profile/presets))
                   :when (#{:ask :never} (profile/level p (:id a)))]
               (str "- " (:covers a)))]
    (if (seq held) (str/join "\n" held) "(nothing)")))

(defn- leader-answered
  "The run's leader's answer to the judge's ask (byj-xxsu, RFC-076 \"The
  leader answers the judge's ask\"): `{:verdict :answer|:ask :answer
  :reason}` from the seam `::answer-ask` the agent lends the commands
  (`agent/leader-answer`), where the session's config has
  `:workflow-leader-answers?`; nil when it is off, there is no seam, or it
  fails, and the person is asked as before."
  [config ctx m]
  (let [f (::answer-ask config)]
    (when (and f (:workflow-leader-answers? (merge config (:config ctx))))
      (try (let [r (f (update m :earlier (fn [e] (if (seq e)
                                                   (str/join "\n" (for [x e] (str "- " (:question x) " → " (:answer x))))
                                                   "(none)")))
                      ctx)
                 v (some-> (:verdict r) name str/trim str/lower-case keyword)]
             (when (#{:answer :ask} v) (assoc r :verdict v)))
           (catch Throwable _ nil)))))

(defn settle-stage
  "`workflow$settle`: act on the judge's decision on the current stage
  of run `:run`. `done` hands on to the next stage, with its brief, or —
  the last stage done — ends the run, closing its bead or issue as the
  profile says; `retry` has the stage go again, with what was missing and
  what its turn ended saying, until it has had `stage-attempts` turns;
  `ask` ends the run with the question, unless the run's leader answers it
  in its person's place (`:workflow-leader-answers?`, byj-xxsu): then the
  stage goes again with the answer, kept as the stage's `:answered`;
  `stop` ends it saying why. A stage whose own
  check failed on this turn is not done, whatever the judgement: it goes
  again, the check's last lines in its brief; one whose check was not run
  cannot be called done, and the run stops saying why (byj-ijm7). The
  profile's `:failures` and `:usd` limits stop it too. A run that ends unfinished
  releases its claim. Every step is a line of the run's log, and what the
  stage's turn spent is said as this tool's spend.
  `{:stop :stopped :brief :stage :elsewhere}`, `:elsewhere` whether the
  next turn works in a session of its own."
  [config ctx args]
  (let [dir (dir-of config args)
        w (words)
        n (num-of (:run args))
        run (when n (read-run dir n))]
    (cond
      (not run)
      {:stop true :stopped (str "No run " (:run args) ".") :brief "" :stage ""}
      ;; stopped from outside its session (byj workflow stop, byj-cm4.4): the
      ;; record says so, and the run ends here, as it is
      (not= :running (:status run))
      {:stop true :stopped (str (:stopped run)) :brief "" :stage "" :elsewhere false}
      :else
      (let [p (profile/read-profile dir)
            tl (drive/tools config args dir p)
            i (:at run)
            st (nth (:stages run) i)
            sname (id-name (:stage st))
            judged (keyword (str/lower-case (str/trim (str (:status args)))))
            ;; the stage's own check on this turn (byj-ijm7): failed, the
            ;; stage is not done whatever the judgement — it goes again with
            ;; what the check printed; not run, it cannot be called done
            ck (let [c (:check st)] (when (and c (= (:attempt c) (:attempts st 0))) c))
            failed? (check-failed? st)
            not-run? (boolean (:refused ck))
            ;; paths a stage whose role builds nothing changed on this turn (byj-kyf5):
            ;; its work is not handed on, whatever the judgement
            tc (let [t (:tree-changed st)]
                 (when (and t (= (:attempt t) (:attempts st 0)) (seq (:paths t))) (:paths t)))
            exit-said (if (:timeout ck) "timeout" (:exit ck))
            status (cond (and (or failed? tc) (= :done judged)) :retry
                         (and not-run? (= :done judged)) :stop
                         :else judged)
            summary (cond (and failed? (= :done judged)) (fill (:check-failed w) {:command (:command ck) :exit exit-said})
                          (and tc (= :done judged)) (fill (:tree-changed w) {:stage sname :paths (str/join ", " tc)})
                          (and not-run? (= :done judged)) (fill (:check-not-run w) {:command (:command ck) :why (:refused ck)})
                          :else (str/trim (str (:summary args))))
            ;; kept and handed on whole: its end says what the next stage
            ;; should do (byj-3jhe)
            answer (str/trim (str (:answer args)))
            k (inc (:attempts st 0))
            cost (let [c (some-> (:stage-usage args) :cost)] (when (and (number? c) (pos? c)) c))
            spent (+ (or (some-> (:usage args) :cost) 0) (or cost 0))
            limits (:stop p)
            run (-> run (update :usd (fnil + 0) (or cost 0)) (update-in [:stages i] assoc :attempts k))
            line (fn [run l] (update run :log (fnil conj []) l))
            end (fn [run why & [log-line]]
                  (let [run (cond-> (assoc run :status (if (= why (get-in w [:stops :finished])) :done :stopped)
                                           :stopped why :ended-at (now))
                              log-line (line log-line))
                        released (when (= :stopped (:status run)) (release-item! tl run))
                        run (cond-> run released (line released))]
                    (write-run! dir run)
                    {:stop true :stopped why :brief "" :stage "" :elsewhere false}))
            usd-hit? (and (:usd limits) (>= spent (:usd limits)))
            usd-why (fill (get-in w [:stops :usd]) {:n (:usd limits)})]
        (cond->
          (case status
            :done
            (let [run (-> run
                          (update-in [:stages i] assoc :status :done :summary summary :answer answer :ended-at (now))
                          (assoc :failures 0)
                          (line (str "✓ " sname " — " summary)))
                  ;; the master's session told each handoff (byj-cm4.5)
                  told (when (< (inc i) (count (:stages run)))
                         (tell-master! config dir run (fill (if (:by-hand run) (:tell-waits w) (:tell-handed w)) {:n n :stage sname
                                                                              :next (id-name (:stage (nth (:stages run) (inc i))))
                                                                              :summary summary
                                                                              :answer (or (not-empty answer) (:no-progress w))})))
                  run (cond-> run told (line told))]
              (if (< (inc i) (count (:stages run)))
                (cond
                  usd-hit? (end run usd-why)
                  ;; handed on by hand (byj-cm4.1): the next stage's brief kept,
                  ;; the run waiting for /workflow resume
                  (:by-hand run)
                  (let [nxt (id-name (:stage (nth (:stages run) (inc i))))
                        why (fill (get-in w [:stops :paused]) {:n n :stage nxt})
                        run (-> (begin-stage w p dir (assoc run :at (inc i)) (inc i))
                                (assoc-in [:stages (inc i) :status] :pending)
                                (assoc :status :paused :stopped why)
                                (line (str "‖ " why)))]
                    (write-run! dir run)
                    {:stop true :stopped why :brief "" :stage "" :elsewhere false})
                  :else
                  (let [run (begin-stage w p dir (assoc run :at (inc i)) (inc i))
                        place (get-in run [:stages (inc i) :place])]
                    (write-run! dir run)
                    (when-not (elsewhere? place) (note-begun! dir run (inc i) (:session-id config)))
                    {:stop false :stopped "" :brief (get-in run [:stages (inc i) :brief])
                     :stage (id-name (:stage (nth (:stages run) (inc i)))) :elsewhere (elsewhere? place)}))
                ;; the run held to its issue's done checks before it ends
                ;; (byj-kh8n.2): a turn of its own runs them where the work is
                (if-let [checks (when-let [id (and (:item run) (not (:checks run)) (:item run))]
                                  (some-> (when (drive/reachable? tl id) (drive/show-item tl id)) :description done-checks not-empty))]
                  (let [wd (place-dir dir (or (get-in run [:stages i :place]) (:root run)))
                        b (fill (:verify w) {:n n :workflow (id-name (:workflow run)) :id (:item run) :dir wd
                                             :checks (str/join "\n" (for [c checks] (fill (:verify-check w) c)))})
                        run (-> run (assoc :verify {:checks checks :dir wd})
                                (line (fill (:verifying w) {:k (count checks) :id (:item run)})))]
                    (write-run! dir run)
                    {:stop false :stopped "" :brief b :stage "verify" :elsewhere false :verifying true})
                  (let [closed (close-item! ctx tl w p run summary)]
                    (end (cond-> run closed (line closed)) (get-in w [:stops :finished]))))))
            :retry
            (let [failures (inc (:failures run 0))
                  run (-> run (assoc :failures failures)
                          (update-in [:stages i] assoc :summary summary :answer answer)
                          (line (str "↻ " sname " — " summary)))]
              (cond
                (and (:failures limits) (>= failures (:failures limits)))
                (end run (fill (get-in w [:stops :failures]) {:n failures}))
                usd-hit? (end run usd-why)
                (>= k (stage-attempts config))
                (end run (fill (get-in w [:stops :stage-spent]) {:stage sname :k k :why summary}))
                :else
                (let [why (if failed?
                            (str summary "\n\n" (fill (:retry-check w) {:command (:command ck) :exit exit-said
                                                                          :tail (or (not-empty (:tail ck)) (:no-progress w))}))
                            (if tc
                              (str summary "\n\n" (fill (:retry-tree w) {:paths (str/join ", " tc)})
                                   (when-let [a (seq (may-change run st))]
                                     (str " " (fill (:retry-tree-allowed w) {:allowed (str/join ", " a)}))))
                              summary))
                      b (fill (:retry w) {:stage sname :n n :why why :k (inc k) :max (stage-attempts config)
                                          :progress (or (not-empty answer) (:no-progress w)) :brief (:brief st)})]
                  (write-run! dir run)
                  {:stop false :stopped "" :brief b :stage sname :elsewhere (elsewhere? (:place st))})))
            :ask
            (let [q (str/trim (str (:question args)))
                  asked (if (str/blank? q) summary q)
                  ;; the run's leader answers in its person's place, opt-in
                  ;; (byj-xxsu): only while the stage has a turn left and the
                  ;; budget holds, so an answer never runs past a limit
                  said (when (and (< k (stage-attempts config)) (not usd-hit?))
                         (leader-answered config ctx {:question asked :stage sname :brief (:brief st) :said answer
                                                      :held (held-for-person p) :earlier (:answered st)}))
                  a (when (= :answer (:verdict said)) (some-> (:answer said) str str/trim not-empty))]
              (if a
                (let [run (-> run
                              (update-in [:stages i] assoc :summary summary :answer answer)
                              (update-in [:stages i :answered] (fnil conj [])
                                         {:question asked :answer a :reason (str (:reason said)) :attempt k :at (now)})
                              (line (str "↪ " sname " — " (fill (:answered-line w) {:question asked :answer a}))))
                      b (fill (:answered w) {:stage sname :n n :question asked :answer a :k (inc k) :max (stage-attempts config)
                                             :progress (or (not-empty answer) (:no-progress w)) :brief (:brief st)})]
                  (write-run! dir run)
                  (events/emit! ctx :workflow/answered {:run n :stage sname :question asked :answer a :reason (str (:reason said))})
                  {:stop false :stopped "" :brief b :stage sname :elsewhere (elsewhere? (:place st))})
                (end (-> run
                         (update-in [:stages i] assoc :summary summary :answer answer :question q)
                         (line (str "? " sname " — " summary)))
                     (fill (get-in w [:stops :asks]) {:stage sname :question asked})
                     (when-let [r (some-> (:reason said) str str/trim not-empty)]
                       (str "? " sname " — " (fill (:left-line w) {:reason r}))))))
            (end (update-in run [:stages i] assoc :summary summary :answer answer)
                 (fill (get-in w [:stops :cannot]) {:stage sname :why summary})
                 (str "✗ " sname " — " summary)))
          :always (merge (cost/tool-spend (:stage-usage args))))))))

(defn verify-run
  "`workflow$verified`: the run's issue's done checks as the verification
  turn's `:answer` says them (`checks-said`), kept with run `:run` as
  `:checks` and a log line each. Every one met, the run is done and its
  issue closed as the profile says; one not met, or not said, ends it
  stopped naming them, its claim released, for /workflow again told what
  to change. What the turn spent (`:stage-usage`) is the run's, said as
  this tool's spend. `{:stop :stopped :verifying}` (byj-kh8n.2)."
  [config ctx args]
  (let [dir (dir-of config args)
        w (words)
        n (num-of (:run args))
        run (when n (read-run dir n))]
    (cond
      (not run) {:stop true :stopped (str "No run " (:run args) ".") :verifying false}
      (not= :running (:status run)) {:stop true :stopped (str (:stopped run)) :verifying false}
      :else
      (let [p (profile/read-profile dir)
            tl (drive/tools config args dir p)
            cost (let [c (some-> (:stage-usage args) :cost)] (when (and (number? c) (pos? c)) c))
            checks (checks-said w (get-in run [:verify :checks]) (:answer args))
            unmet (remove :met checks)
            run (-> run
                    (update :usd (fnil + 0) (or cost 0))
                    (assoc :checks checks)
                    (dissoc :verify)
                    (update :log (fnil into []) (for [c checks] (fill (if (:met c) (:check-met w) (:check-unmet w)) c))))
            run (if (seq unmet)
                  (let [run (assoc run :status :stopped :ended-at (now)
                                   :stopped (fill (get-in w [:stops :unmet]) {:n n :items (str/join ", " (map :id unmet))}))
                        released (release-item! tl run)]
                    (cond-> run released (update :log conj released)))
                  (let [closed (close-item! ctx tl w p run (str (:summary (last (:stages run)))))]
                    (cond-> (assoc run :status :done :ended-at (now) :stopped (get-in w [:stops :finished]))
                      closed (update :log conj closed))))]
        (write-run! dir run)
        (cond-> {:stop true :stopped (:stopped run) :verifying false} :always (merge (cost/tool-spend (:stage-usage args))))))))

(defn- brief-issue?
  "Whether an issue's `description` is a run's brief /workflow prepare
  wrote: its Done when and a stage of its own (byj-kh8n.3)."
  [description]
  (boolean (and (re-find #"(?m)^\s*#+\s*Done when" (str description))
                (re-find #"(?m)^\s*#+\s*Stage: " (str description)))))

(defn prepare-run
  "`workflow$prepare`: the brief of a turn that prepares a run with the
  person (byj-kh8n.3) — what each stage of workflow `:workflow` must know or
  decide about work `:work`, settled from the sources or asked, filed as a
  run's brief: an issue in the profile's tracker that every stage is told
  whole and that the run is held to by its done checks. Work that is a
  brief filed before (`brief-issue?`) has the person's answers put in it.
  `{:stop :stopped :brief}`: stopped, with why, for no profile, no work, no
  tracker or no such workflow."
  [config args]
  (let [dir (dir-of config args)
        w (words)
        p (profile/read-profile dir)
        work (str/trim (str (:work args)))
        tl (when p (drive/tools config args dir p))
        item (when (and tl (given work)) (item-of tl work))
        existing (when (brief-issue? (:description item)) item)
        wid (some-> (or (given (str/trim (str (:workflow args))))
                        (some->> (:description existing) (re-find #"(?m)^\s*Workflow:\s*:?([A-Za-z0-9_-]+)") second))
                    (str/replace #"^:" "") keyword)
        {spec :value probs :problems} (deps/read-spec dir)
        ws (:workflows spec)
        wid (or wid (when (= 1 (count ws)) (key (first ws))))
        tracker (:tracker (first (:issues p)))
        stop (fn [why] {:stop true :stopped why :brief ""})]
    (cond
      (nil? p) (stop (get-in w [:stops :no-profile]))
      (str/blank? work) (stop (get-in w [:stops :no-work]))
      (nil? tracker) (stop (get-in w [:stops :no-tracker]))
      (not (get ws wid))
      (stop (fill (get-in w [:stops :no-workflow])
                  {:workflow (if wid (id-name wid) "")
                   :known (known-words spec probs)}))
      :else
      (let [shown (:text (show-workflow config (assoc args :id (id-name wid))))
            template (fill (:brief-template w) {:workflow (id-name wid)})
            file (if existing
                   (fill (:prepare-existing w) {:id (:id existing) :description (str/trim (:description existing))
                                                :update (if (= :github tracker)
                                                          (fill (:update-github w) {:id (:id existing)})
                                                          (fill (:update-beads w) {:id (:id existing)}))})
                   (fill (:prepare-new w) {:template template
                                           :create (if (= :github tracker)
                                                     (fill (:create-github w) {:workflow (id-name wid)})
                                                     (fill (:create-beads w) {:workflow (id-name wid)
                                                                              :parent (if item (str " --parent " (:id item)) "")}))}))]
        {:stop false :stopped ""
         :brief (fill (:prepare w) {:workflow (id-name wid) :work work :shown shown
                                    :profile (profile-words w p) :file file})}))))

(defn review-run
  "`workflow$review`: the brief of a turn that reviews ended run `:run` for
  the person against its brief (byj-kh8n.3): its record — stages, retries,
  done checks, log, spend, where its work is — and what to recommend. The
  turn changes nothing. `{:stop :stopped :brief}`: stopped for a run not
  there or not ended."
  [config args]
  (let [dir (dir-of config args)
        w (words)
        n (num-of (:run args))
        run (when n (read-run dir n))
        p (profile/read-profile dir)
        stop (fn [why] {:stop true :stopped why :brief ""})]
    (cond
      (nil? run) (stop (str "No run " (:run args) "."))
      (#{:running :paused} (:status run)) (stop (fill (get-in w [:stops :review-unended]) {:n n :status (id-name (:status run))}))
      :else
      (let [places (distinct (keep #(get-in % [:place :dir]) (:stages run)))
            wd (or (last places) (get-in run [:root :dir]) (str dir))
            of-item (when-let [id (:item run)] (map :n (filter #(= id (:item %)) (runs dir))))
            record (str/join "\n"
                             (concat
                              [(str "status: " (id-name (:status run)) " — " (:stopped run))
                               (str "work: " (clip (:work run) 300))
                               (str "brief: " (or (:item run) "none: the work was words"))
                               (str "spent: $" (format "%.2f" (double (or (:usd run) 0))))]
                              (for [st (:stages run)]
                                (str "stage " (id-name (:stage st)) " (" (id-name (:role st)) "): " (id-name (:status st))
                                     ", " (:attempts st 0) " turn(s)"
                                     (when (given (:summary st)) (str " — " (:summary st)))
                                     (when (given (:question st)) (str " — asked: " (:question st)))
                                     (when-let [c (:check st)] (str " — its check `" (:command c) "` exit " (if (:timeout c) "timeout" (:exit c))))))
                              (if (seq (:checks run))
                                (for [c (:checks run)] (str "done check " (:id c) " (" (:text c) "): " (if (:met c) "met" "not met") " — " (:evidence c)))
                                ["done checks: not run"])
                              ["log:"]
                              (map #(str "  " %) (:log run))
                              (when (given (:verdict run)) [(str "verdict: " (id-name (:verdict run)) (when (given (:note run)) (str " — " (:note run))))])
                              (when (next of-item) [(str "runs of this brief: " (str/join ", " (map #(str "#" %) (sort of-item))))])))]
        {:stop false :stopped ""
         :brief (fill (:review w) {:n n :workflow (id-name (:workflow run)) :record record
                                   :base (or (given (:base run)) "its base") :dir wd
                                   :item (or (:item run) "none")
                                   :limits (let [l (:stop p)]
                                             (or (given (str/join ", " (remove nil? [(when (:usd l) (str "$" (:usd l))) (when (:failures l) (str (:failures l) " failures in a row"))])))
                                                 "none set"))})}))))

(defn stage-timeout-ms
  "How long a stage worked in a session of its own is waited for:
  config's `:workflow-stage-timeout-ms`."
  [config]
  (or (num-of (:workflow-stage-timeout-ms config)) 3600000))

(defn- live-session [config sid]
  (when (given sid)
    (let [s (channel/find-session config sid)] (when-not (:error s) s))))

(defn- kept-session?
  "Is session `sid` still kept where a stage working in `dir` keeps its
  sessions — the worktree's own folder of the home when `dir` is a worktree
  of the project (byj-9f8), else the project's — so that it can be continued
  (byj-6q15)?"
  [config dir sid]
  (and (given sid)
       (boolean (some #(persist/resumable? (persist/session-dir (assoc config :project-dir %) sid))
                      (distinct (remove nil? [(some-> dir str) (:project-dir config)]))))))

(def progress-every-ms
  "How often a stage's progress, watched in its session, is written to its run."
  5000)

(defn- watch-progress!
  "Stage `i` of run `n`, worked in live session `sid`, watched while it works
  (`channel/subscribe!`, RFC-031): each tool call counted, the last one and
  the last thought kept, and what its turns spent, written to the stage's
  `:progress` at most every `progress-every-ms` and once at the end — so
  `byj workflow runs` says what a stage worked elsewhere is doing while it
  does it, not only when it ends (byj-cm4.7). Only `:progress` is written,
  over the record as it is then, and only while the run is running. `say`,
  given, is told a line for each call and thought as they come — the
  `workflow$delegate` step's progress, what a client shows under the call
  while it waits (byj-hzfq). Returns the fn that stops it; a session that
  cannot be watched is not, and stops nothing."
  [config dir n i sid & [say]]
  (let [s (channel/find-session (dissoc config :session-id) sid)]
    (if (or (:error s) (not (given (:ask-socket-path s))))
      (fn [& _] nil)
      (let [prog (atom {:steps 0 :usd 0})
            written (atom 0)
            write! (fn [force?]
                     (let [t (System/currentTimeMillis)]
                       (when (or force? (>= (- t @written) progress-every-ms))
                         (reset! written t)
                         (when-let [r (read-run dir n)]
                           (when (= :running (:status r))
                             (write-run! dir (assoc-in r [:stages i :progress] (assoc @prog :at (now)))))))))
            on-frame (fn [{:keys [event payload]}]
                       (case event
                         :agent.tools/calls
                         (let [cs (:tool-calls payload)
                               c (last cs)]
                           (swap! prog #(cond-> (update % :steps + (count cs))
                                          c (assoc :last (clip (str (:tool-name c) " " (pr-str (or (:tool-args c) {}))) 200))))
                           (when say
                             (doseq [c cs]
                               (try (say (str "→ " (:tool-name c) " " (clip (pr-str (or (:tool-args c) {})) 160)))
                                    (catch Throwable _ nil))))
                           (write! false))
                         :agent.think/reasoning
                         (when (given (:reasoning payload))
                           (swap! prog assoc :thought (clip (:reasoning payload) 300))
                           (when say (try (say (str "· " (clip (str/replace (str (:reasoning payload)) #"\s+" " ") 200)))
                                          (catch Throwable _ nil))))
                         ;; each model call's spend as it comes: the turn's own
                         ;; end is told after the stage's ask is answered,
                         ;; when the watch has stopped (byj-cm4.11)
                         :agent.llm/response
                         (when-let [c (some-> payload :usage :cost)]
                           (when (and (number? c) (pos? c)) (swap! prog update :usd + c)))
                         :session.turn/end (write! true)
                         nil))
            sub (try (channel/subscribe! (:ask-socket-path s)
                                         [:agent.tools/calls :agent.think/reasoning :agent.llm/response :session.turn/end] on-frame)
                     (catch Throwable _ nil))]
        ;; stopped with what the stage's turn spent, as its ask's reply says
        ;; it: that, the whole turn's, is what is kept
        (fn [& [spent]]
          (when-let [stop (:stop! sub)] (try (stop) (catch Throwable _ nil)))
          (when (and (number? spent) (pos? spent)) (swap! prog assoc :usd spent))
          (when sub (write! true)))))))

(defn- close-left!
  "Session `sid`, a headless stage session a stopped run left running, closed:
  what the run asked of it taken back, then asked to close over its channel,
  and waited for until it is no longer live, up to `:team-close-grace-ms`.
  The row it had while live, `:owner-pid` saying its process, once it has
  closed; nil when it is still live (byj-27kl)."
  [config sid]
  (let [row (live-session config sid)]
    (try (channel/withdraw config sid) (catch Throwable _ nil))
    (try (teams/close-sessions! {:config config} [{:session-id sid}]) (catch Throwable _ nil))
    (let [deadline (+ (System/currentTimeMillis) (:team-close-grace-ms config 10000))]
      (loop []
        (cond (not (live-session config sid)) (or row {:session-id sid})
              (> (System/currentTimeMillis) deadline) nil
              :else (do (Thread/sleep 200) (recur)))))))

(defn delegate-stage
  "`workflow$delegate`: the current stage of run `:run` worked in the
  session its place names (`place-of`): the one it already has when it is
  live in the headless task the run started (another process holding it,
  it is left to that one, byj-ilrq), else a headless session started for it (`teams/start-session!`),
  in a new worktree first when the place asks for one — labelled
  `workflow-<n>/<key>`, on this turn's provider and model, its permission
  prompts this session's person's. It is bound to the stage's role, asked
  the stage's `:brief` over the session channel, and waited for up to
  `stage-timeout-ms`. A session the run had for this key that is no longer
  live — closed by the report when the run waited for the person — is
  continued (`--resume`), history and all, so a run that goes on works on in
  the session its stages worked in; a new one only when that one is gone, the
  earlier kept under `:earlier` (byj-6q15). What it spent is this session's (`session$ask`), and
  is added to the run's `:usd` here, so the profile's `:usd` limit holds a
  run whose stages work elsewhere. `{:answer :usage}` — `:usage` empty, so
  the spend is not counted twice — the answer saying why when there is none."
  [config ctx args]
  (let [dir (dir-of config args)
        n (num-of (:run args))
        run (when n (read-run dir n))]
    (cond
      (not run)
      {:answer (str "(no run " (:run args) ")") :usage {}}
      (not= :running (:status run))
      {:answer (str "(the run was stopped: " (:stopped run) ")") :usage {}}
      :else
      (let [i (:at run)
            {:keys [place] :as st} (nth (:stages run) i)
            k (:key place)
            wt (when (and (:branch place) (not (:dir place)) (not= :root k))
                 (worktree/add! dir (io/file (runs-dir dir) (str n) (id-name k)) (:branch place) (given (:head st))))
            place (cond-> place (:dir wt) (assoc :dir (:dir wt)))
            known (get-in run [:sessions k])
            found (live-session config (:session-id known))
            ;; live, it is the run's only while the headless task the run
            ;; started for it runs (byj-ilrq); held by another process — an
            ;; ACP server that took it over when the person opened it, the
            ;; person's own byj — it is left to its holder, whose config is not
            ;; the stage's, and the stage works in a session of its own
            live? (and found (= :running (some-> (:task-registry ctx) (tasks/snapshot (:task-id known)) :status)))
            label (str "workflow-" n "/" (id-name k))
            ;; held by a headless session under the stage's own label, one the run
            ;; started before it was stopped and left running: closed, then
            ;; continued below, so no second session works beside it (byj-27kl)
            left (when (and found (not live?) (= label (:label found)) (some #{:close-session} (:ops found)))
                   (close-left! config (:session-id known)))
            found (when-not left found)
            held (when (and found (not live?)) found)
            ;; the run went on after waiting: its session, closed then, continued (byj-6q15)
            resume (when (and (not found) (kept-session? config (:dir place) (:session-id known)))
                     (:session-id known))
            ;; the model and effort the stage asks, else this turn's (byj-1wp1):
            ;; its session started on them, and each of its turns asked on
            ;; them, as one session works every stage keyed alike
            {asked-effort :effort :as asks} (stage-asks run i)
            lm (llm/asked-lm (or (some-> (:lm-box ctx) deref) (:lm ctx)) (:lm asks) asked-effort
                             (or (:env-fn ctx) #(System/getenv %)))
            ;; the level as asked, which the stage's session puts on its own
            ;; model: this one's may not take it
            effort (some-> (or asked-effort (:effort lm) (get-in lm [:ignored-params :effort])) name)
            sess (or (when live? known)
                     (when-not (:error wt)
                       (let [r (teams/start-session! ctx {:label label :working-dir (:dir place)
                                                          :resume resume
                                                          :provider (some-> (:provider lm) id-name)
                                                          :model (some-> (:model lm) str)
                                                          ;; its turn may be the stage's whole work
                                                          :env {"BY_ASK_TIMEOUT_MS" (str (stage-timeout-ms config))
                                                                "BY_TEAM_TOOLS" "false"}
                                                          :task-name (str "workflow run #" n ", " (id-name k))
                                                          :who (str "the session for stage " (id-name (:stage st)))})]
                         (if (:error r) r (assoc r :dir (:dir place))))))
            why (or (:error wt) (:error sess))
            ;; the sessions this key worked in before the one it works in now
            earlier (vec (distinct (concat (:earlier known)
                                           (when (and (given (:session-id known)) (not= (:session-id known) (:session-id sess)))
                                             [(:session-id known)]))))
            run (cond-> (assoc-in run [:stages i :place] place)
                  (and sess (not why)) (assoc-in [:sessions k] (cond-> (select-keys sess [:session-id :task-id :label :dir])
                                                                 (seq earlier) (assoc :earlier earlier)))
                  (:unshared wt) (update :log (fnil conj []) (fill (:unshared (words)) {:paths (unshared-words (:unshared wt))}))
                  (and left sess (not why)) (update :log (fnil conj []) (fill (:left-running (words))
                                                                              {:session (:session-id known)
                                                                               :pid (or (:owner-pid left) "?")
                                                                               :stage (id-name (:stage st))}))
                  (and held sess (not why)) (update :log (fnil conj []) (fill (:held-elsewhere (words))
                                                                              {:session (:session-id known)
                                                                               :pid (or (:owner-pid held) "?")
                                                                               :stage (id-name (:stage st))
                                                                               :new (:session-id sess)})))]
        ;; every stage keyed alike works where this one does
        (write-run! dir (update run :stages
                                (fn [ss] (mapv #(if (and (= k (get-in % [:place :key])) (:dir place)) (assoc-in % [:place :dir] (:dir place)) %) ss))))
        (if why
          {:answer (str "(the stage could not be worked in a session of its own: " why ")") :usage {}}
          (do (note-begun! dir run i (:session-id sess))
              (let [t (stage-timeout-ms config)
                    ;; what the stage does while it does it, kept with it (byj-cm4.7)
                    ;; and what it does said as this step's progress, live (byj-hzfq)
                    stop-progress (watch-progress! config dir n i (:session-id sess)
                                                   #(events/emit! ctx :agent.tree/step-progress {:line %}))
                    r (try (channel/ask-session config ctx {:session (:session-id sess) :question (:brief args) :timeout-ms t
                                                            :lm (llm/lm-label lm) :effort effort
                                                            ;; waited for t wherever the session is held (byj-it5v)
                                                            :stage (id-name (:stage st))})
                           (catch Throwable e (stop-progress) (throw e)))
                    ;; its time is up and its turn may still run (a request that
                    ;; times out is not withdrawn): that turn is cancelled, so the
                    ;; stage's check reads the work as it was left and its next
                    ;; turn does not queue behind this one (byj-it5v)
                    _ (when (some->> (:error r) str (re-find #"^timed out"))
                        (try (channel/cancel-turn config (:session-id sess)) (catch Throwable _ nil)))
                    cost (some-> r :usage :cost)
                    _ (stop-progress cost)]
                ;; session$ask counted it as this session's spend already; the
                ;; run's own :usd, which the profile's :usd limit is held to,
                ;; takes it here, as workflow$settle takes an in-turn stage's
                (when (and (number? cost) (pos? cost))
                  (when-let [now-run (read-run dir n)]
                    (write-run! dir (update now-run :usd (fnil + 0) cost))))
                {:answer (if (:error r)
                           (str "(the stage's session " (:session-id sess) " did not answer: " (:error r) ")")
                           (str (:answer r)))
                 :usage {}})))))))

(defn- snapshot-leader
  "The leader session `sid`'s snapshot names (byj-cm4.13), read where it is
  kept — the folder its stage worked in, else the run's — or nil."
  [dirs sid]
  (some (fn [d] (when d
                  (let [m (persist/read-session {:project-dir d} sid)]
                    (when-not (:problem m) (not-empty (str (:leader m)))))))
        dirs))

(defn stage-sessions-of
  "The sessions runs started for their stages (each run's `:sessions`, and
  the `:earlier` each key worked in, byj-6q15) that session `leader` leads,
  for deleting a leader with its members (byj-a9d). A session is led by the
  leader its snapshot names, else by its run's `:session`: a run resumed in
  another session moves to it, and the sessions started before stay the
  earlier leader's (byj-7wlv)."
  [dir leader]
  (->> (runs dir)
       (mapcat (fn [r]
                 (for [s (vals (:sessions r))
                       sid (remove nil? (cons (:session-id s) (:earlier s)))
                       :when (= (str leader) (or (snapshot-leader [(:dir s) dir] sid) (str (:session r))))]
                   sid)))
       distinct vec))

(defn- close-sessions!
  "The sessions `run` started for its stages closed as a team's members are
  (`teams/close-sessions!`): asked over their channel, their tasks cancelled
  only if they have not ended within the grace, so each ends as a session
  ends, its lock released (byj-974); their worktrees and branches stay.
  First what the run asked of each and is still queued there is taken back,
  and a turn of the run's it still runs cancelled (`channel/withdraw`,
  byj-ohyx): a session an ACP server holds — one the person opened — has no
  `:close-session` and no task of the run's, and would go on with them. Lines
  for the report."
  [config ctx run]
  (let [ss (sort-by (comp id-name key) (:sessions run))]
    (when config
      (doseq [sid (distinct (mapcat (fn [[_ s]] (remove nil? (cons (:session-id s) (:earlier s)))) ss))]
        (try (channel/withdraw config sid) (catch Throwable _ nil))))
    (try (teams/close-sessions! ctx (map val ss)) (catch Throwable _ nil))
    (vec (for [[_ {:keys [label dir]}] ss]
           (str "  " label " — closed" (when dir (str "; its work is in " dir)))))))

(defn- merged-into
  "The branch among `places` (work trees) that has all of `d`'s commits and
  more, or nil: the one of the two there is left to merge (byj-zgjx.5)."
  [places d]
  (when-let [tip (git-out d "rev-parse" "HEAD")]
    (some (fn [o]
            (let [t (git-out o "rev-parse" "HEAD")]
              (when (and t (not= t tip) (git-out d "merge-base" "--is-ancestor" tip t))
                (git-out o "rev-parse" "--abbrev-ref" "HEAD"))))
          places)))

(defn report-run
  "`workflow$report`: the answer. For a turn that managed the workflows
  (`:managing`), that turn's `:answer`, and what it spent
  (`:stage-usage`) said as this tool's spend; for run `:run`, each step's
  line, why it ended and the commits since it began; for a run that never
  opened, why not. The sessions a run started for its stages are closed,
  and its worktrees said, one merged into another told so. `{:text :done}`,
  `:done` whether the run finished, every stage and done check of it, or, for
  a managing turn, what that turn said of itself (`:achieved`; byj-zgjx.4)."
  [config ctx args]
  (let [dir (dir-of config args)
        w (words)
        n (num-of (:run args))
        run (when n (read-run dir n))
        stopped (str/trim (str (:stopped args)))
        managing? (contains? #{true "true"} (:managing args))]
    (cond
      managing? (cond-> {:done (contains? #{true "true"} (:achieved args)) :text (or (given (str/trim (str (:answer args)))) (str "/workflow: " stopped))} :always (merge (cost/tool-spend (:stage-usage args))))
      (not run)
      {:done false :text (str "/workflow: " (if (str/blank? stopped) "no run was opened." stopped))}
      :else
      (let [run (if (= :running (:status run))
                  ;; the step limit ended it with a stage still to go
                  (write-run! dir (assoc run :status :stopped :ended-at (now)
                                         :stopped (if (str/blank? stopped) "the step limit was reached." stopped)))
                  run)
            ;; the master's session told how it ended (byj-cm4.5)
            told (when-not (= :paused (:status run))
                   (tell-master! config dir run (fill (:tell-end w) {:n (:n run) :workflow (id-name (:workflow run))
                                                                   :stopped (:stopped run)
                                                                   :log (if (seq (:log run)) (str/join "\n" (:log run)) "nothing was done.")})
                                 true))
            run (if told (write-run! dir (update run :log (fnil conj []) told)) run)
            closed (close-sessions! config ctx run)
            ;; where its work is: the project, or the worktrees its stages worked in
            places (distinct (for [st (:stages run) :let [pl (:place st)] :when (and (:dir pl) (not= (str dir) (:dir pl)))] (:dir pl)))
            commits (when (given (:base run))
                      (distinct (mapcat #(git-lines % "log" "--format=%h %s" "-n" "20" (str (:base run) "..HEAD"))
                                        (cons (str dir) places))))]
        {:done (= :done (:status run))
         :text (str (fill (:report-head w) {:n (:n run) :workflow (id-name (:workflow run))
                                            :title (if (given (get-in run [:def :title])) (str " (" (get-in run [:def :title]) ")") "")
                                            :work (clip (:work run) 200)})
                    "\n" (if (seq (:log run)) (str/join "\n" (:log run)) "nothing was done.")
                    "\n\nEnded: " (:stopped run)
                    (when (seq commits) (str "\nCommits since it began:\n" (str/join "\n" (map #(str "  " %) commits))))
                    (when (seq places)
                      (str "\nWorktrees, kept for you to merge or remove:\n"
                           (str/join "\n" (for [d places] (str "  " d (when-let [b (git-out d "rev-parse" "--abbrev-ref" "HEAD")] (str " (" b ")"))
                                                                  (when-let [o (merged-into places d)] (fill (:merged-into w) {:branch o})))))))
                    (when (seq closed) (str "\nIts sessions:\n" (str/join "\n" closed)))
                    "\n\n" (fill (if (= :paused (:status run)) (:report-paused w) (:report-tail w)) {:n (:n run)}))}))))

(defn runs-report
  "`byj workflow runs --json` (byj-edw.4): the project's runs as data,
  newest first — or run `n` alone — each record as
  `~/.brainyard/projects/<slug>/workflow-runs/<n>.edn` keeps it, a keyword as its name, as
  `byj deps --json` gives its files. `{:runs [run …]}`."
  [dir & [n]]
  {:runs (mapv deps/json-value (if n (keep identity [(read-run dir n)]) (runs dir)))})

(defn- run-line
  "A run on a line. One still marked running whose process is gone is said to
  be cut off (byj-1v78.99): it is settled only when the next run starts, or
  when it is resumed."
  [run]
  (str "#" (:n run) " " (id-name (:workflow run)) " — "
       (if (and (= :running (:status run)) (not (persist/alive? (:pid run))))
         (fill (:run-cut-off (words)) {:n (:n run)})
         (name (:status run)))
       (when-let [v (:verdict run)] (str ", " (name v)))
       " — " (clip (:work run) 80)))

(defn list-runs
  "`workflow$runs`: the project's runs, newest first, `:limit` of them
  (10), of workflow `:workflow` when given, each with how it ended and the
  person's verdict. `{:text}`."
  [config args]
  (let [dir (dir-of config args)
        wid (some-> (given (:workflow args)) str str/trim (str/replace #"^:" "") keyword)
        lim (or (num-of (:limit args)) 10)
        rs (take lim (cond->> (runs dir) wid (filter #(= wid (:workflow %)))))]
    {:text (if (seq rs)
             (str/join "\n" (for [r rs]
                              (str (run-line r)
                                   (when (given (:stopped r)) (str "\n    " (:stopped r)))
                                   (when (given (:note r)) (str "\n    note: " (:note r))))))
             "No runs yet.")}))

(defn record-verdict
  "`workflow$verdict`: the person's word on run `:run` — `pass`,
  `changes` or `fail`, and a `:note` — kept with it. `{:text}`."
  [config args]
  (let [dir (dir-of config args)
        n (num-of (:run args))
        run (when n (read-run dir n))
        v (keyword (str/lower-case (str/trim (str (:verdict args)))))]
    (cond
      (nil? run) {:text (str "No run " (:run args) ".")}
      (not (#{:pass :changes :fail} v)) {:text "A verdict is pass, changes or fail."}
      :else (do (write-run! dir (cond-> (assoc run :verdict v :verdict-at (now))
                                  (given (:note args)) (assoc :note (str/trim (str (:note args))))))
                {:text (str "Kept with run #" n ": " (name v)
                            (when (given (:note args)) (str " — " (str/trim (str (:note args))))) ".")}))))

(defn again-run
  "`workflow$again` (byj-cm4.2): run `:run` — ended, done or stopped — again:
  a new run of the same workflow on the same work, as `workflow$start` opens
  one, kept as `:again N`. It works where that run did: in its worktree and
  branch when it had one still there, else in a new one when it worked
  apart (from what it built on), else here. Each stage's brief opens with
  the run it is again of, its verdict, and what to change — `:note`, else
  the verdict's note. Its issue is claimed again unless it was closed; a run
  handed on by hand is again. Refused for a run still running or waiting (`/workflow resume`).
  `:stage` names the stage to begin again at (byj-1eou): the stages before it
  in the workflow's order, each done in that run, are kept as they were —
  their answers, what they handed on, where they worked — marked `:kept N`,
  and are not worked again; that stage and the ones after it are. Refused for
  a stage the workflow does not have, one the run did not get to (a stage
  before it not done), and when the work of those stages is no longer where
  it was (its worktree gone). As `workflow$start`."
  [config ctx args]
  (let [dir (dir-of config args)
        w (words)
        n (num-of (:run args))
        old (when n (read-run dir n))
        stage (some-> (given (some-> (:stage args) str str/trim)) (str/replace #"^:" "") keyword)
        stop (fn [why] {:stop true :stopped why :run "" :brief "" :master "" :elsewhere false})]
    (cond
      (nil? old) (stop (str "No run " (:run args) "."))
      (#{:running :paused} (:status old)) (stop (fill (get-in w [:stops :not-ended]) {:n n}))
      :else
      (let [root (:root old)
            kept? (and (:dir root) (.isDirectory (io/file (str (:dir root)))))
            apart? (= :root (:key root))
            ;; the workflow as it is now, which the run again works (as workflow$start reads it)
            wf (when stage (get-in (:value (deps/read-spec dir)) [:workflows (:workflow old)]))
            ids (when wf (order wf))
            i (when wf (first (keep-indexed #(when (= stage %2) %1) ids)))
            by-id (into {} (map (juxt :stage identity)) (:stages old))
            before (when i (take i ids))
            undone (first (remove #(= :done (:status (by-id %))) before))
            gone (when i (first (keep #(let [d (get-in (by-id %) [:place :dir])]
                                         (when (and d (not (.isDirectory (io/file (str d))))) d))
                                      before)))
            again {:again n}]
        (cond
          (and wf (nil? i))
          (stop (fill (get-in w [:stops :no-stage]) {:workflow (id-name (:workflow old)) :stage (id-name stage)
                                                      :stages (str/join ", " (map id-name ids))}))
          (and i (or undone (= :pending (:status (by-id stage) :pending))))
          (stop (fill (get-in w [:stops :not-reached]) {:n n :stage (id-name stage) :undone (id-name (or undone stage))}))
          (and (pos? (or i 0)) (or gone (and apart? (not kept?))))
          (stop (fill (get-in w [:stops :not-kept]) {:n n :stage (id-name stage) :dir (str (or gone (:dir root)))}))
          :else
          (start-run config ctx
                     (cond-> {:dir (:dir args) :workflow (id-name (:workflow old)) :work (:work old)
                              ::again (cond-> again
                                        (pos? (or i 0)) (assoc :again-stage stage)
                                        (:verdict old) (assoc :again-verdict (:verdict old))
                                        (or (given (some-> (:note args) str str/trim)) (given (:note old)))
                                        (assoc :again-note (or (given (some-> (:note args) str str/trim)) (given (:note old)))))}
                       (pos? (or i 0)) (assoc ::kept (mapv by-id before))
                       (:by-hand old) (assoc :by-hand "yes")
                       kept? (assoc ::root root :worktree "yes")
                       (and apart? (not kept?)) (assoc :worktree "yes" :from (:from old)))))))))

(defn- close-headless!
  "The headless sessions run `run` started for its stages, live, closed at once
  as its report would close them (`close-sessions!`): what the run asked of
  each taken back, then each asked to close over its channel. A run stopped
  from outside may never reach its report — its session's turn over, or
  waiting on a stage — and they went on, each a process (byj-27kl). Only one
  under its stage's label that offers `:close-session`: one an ACP server
  holds, opened by the person, is theirs. The ids asked to close."
  [config run]
  (let [prefix (str "workflow-" (:n run) "/")
        ids (vec (for [[_ s] (:sessions run)
                       :let [row (live-session config (:session-id s))]
                       :when (and row (some-> (:label row) (str/starts-with? prefix))
                                  (some #{:close-session} (:ops row)))]
                   (:session-id row)))]
    (doseq [sid ids] (try (channel/withdraw config sid) (catch Throwable _ nil)))
    (try (teams/close-sessions! {:config config} (map #(hash-map :session-id %) ids)) (catch Throwable _ nil))
    ids))

(defn stop-run
  "`byj workflow stop N` (byj-cm4.4): end run `:run`, running or paused,
  from outside the session running it — a client listing the runs, the
  person at a shell. It is marked stopped with why (`:why`, else the
  person's word), its claim released, and a line logged. Its session reads
  the record between steps (`workflow$settle`, `workflow$delegate`) and ends
  the run there; its report closes the sessions the run started.
  `{:ok :text}`, `:ok` false for a run that is not there or not running."
  [config args]
  (let [dir (dir-of config args)
        w (words)
        n (num-of (:run args))
        run (when n (read-run dir n))]
    (cond
      (nil? run) {:ok false :text (str "No run " (:run args) ".")}
      (not (#{:running :paused} (:status run)))
      {:ok false :text (fill (get-in w [:stops :not-running]) {:n n :status (id-name (:status run))})}
      :else
      (let [p (profile/read-profile dir)
            tl (drive/tools config args dir p)
            why (or (given (some-> (:why args) str str/trim)) (get-in w [:stops :by-person]))
            run (-> run
                    (assoc :status :stopped :stopped why :ended-at (now))
                    (update :log (fnil conj []) (str "■ " why)))
            released (release-item! tl run)
            run (cond-> run released (update :log conj released))]
        (write-run! dir run)
        (let [closed (close-headless! config run)]
          {:ok true :text (str "Run #" n " stopped: " why (when released (str "\n" released))
                               (when (seq closed) (str "\n" (fill (get-in w [:stops :closed]) {:sessions (str/join ", " closed)}))))})))))

(defn remove-run
  "`byj workflow remove N` (byj-frz): run `:run`'s record removed, for a
  client listing the runs that the person is done with. Refused while it is
  running or paused (`byj workflow stop` first). Its sessions, its branch and
  its worktree are left as they are; the folder beside the record its
  worktree was made in goes only when nothing is left in it. Its number is
  kept as the last given (`.last-n`), so no later run takes it.
  `{:ok :text}`, `:ok` false for a run that is not there or not ended."
  [config args]
  (let [dir (dir-of config args)
        w (words)
        n (num-of (:run args))
        run (when n (read-run dir n))]
    (cond
      (nil? run) {:ok false :text (str "No run " (:run args) ".")}
      (#{:running :paused} (:status run))
      {:ok false :text (fill (get-in w [:stops :not-removable]) {:n n :status (id-name (:status run))})}
      :else
      (let [f (run-file dir n)
            folder (io/file (runs-dir dir) (str n))]
        (when (> n (last-n dir)) (spit (last-n-file dir) (str n "\n")))
        (io/delete-file f true)
        (when (and (.isDirectory folder) (empty? (.list folder))) (io/delete-file folder true))
        {:ok true :text (fill (get-in w [:stops :removed]) {:n n})}))))

(defn resume-run
  "`workflow$resume` (byj-cm4.1): go on with run `:run` from the stage it is
  at — one waiting to be handed on by hand (`:paused`), or one that stopped
  with a stage left (an ask, a limit, its session over, stopped from
  outside) — in this session. The stage is begun again (where it works, the
  HEAD there, its brief), its turns counted afresh, `:note` — what the person
  adds — put before its brief as about this stage only (`:resume-note`: the
  later stages are worked in their own turns, and a note does not change what
  the role does; byj-7e7v), and the run's issue claimed again. Refused
  while another live session runs it, and for a run that is done
  (`/workflow again`). `{:stop :stopped :run :brief :master :elsewhere}`, as
  `workflow$start`."
  [config ctx args]
  (let [dir (dir-of config args)
        w (words)
        n (num-of (:run args))
        run (when n (read-run dir n))
        stop (fn [why] {:stop true :stopped why :run "" :brief "" :master "" :elsewhere false})]
    (cond
      (nil? run) (stop (str "No run " (:run args) "."))
      (and (= :running (:status run)) (not (over? config run)))
      (stop (fill (get-in w [:stops :running-elsewhere]) {:n n :session (:session run)}))
      (or (= :done (:status run)) (>= (:at run 0) (count (:stages run))))
      (stop (fill (get-in w [:stops :done-already]) {:n n}))
      :else
      (let [p (profile/read-profile dir)
            tl (drive/tools config args dir p)
            i (:at run)
            note (given (some-> (:note args) str str/trim))
            it (when-let [id (:item run)] (when (drive/reachable? tl id) (drive/show-item tl id)))
            claimed? (boolean (or (and (:claimed? run) (= "in_progress" (:status it)))
                                  (when (and it (not= "closed" (:status it))) (:ok? (drive/claim! tl (:item run))))))
            before (:session run)
            run (-> run
                    (assoc :status :running :session (str (:session-id config)) :pid (persist/own-pid) :claimed? claimed?)
                    (dissoc :stopped :ended-at)
                    (assoc-in [:stages i :attempts] 0))
            run (begin-stage w p dir run i)
            run (cond-> run
                  note (update-in [:stages i :brief] #(str (fill (:resume-note w) {:note note}) "\n\n" %)))
            sname (id-name (:stage (nth (:stages run) i)))
            run (update run :log (fnil conj []) (str "▶ " sname " — " (if note (str "handed on: " note) "handed on")))
            ;; gone on in another session: the run is its now, the sessions
            ;; started before stay the earlier one's (byj-7wlv)
            run (cond-> run
                  (and (given (str before)) (not= (str before) (:session run)))
                  (update :log (fnil conj []) (str "↪ run by session " (:session run) " now, not " before)))
            place (get-in run [:stages i :place])]
        (write-run! dir run)
        (when-not (elsewhere? place) (note-begun! dir run i (:session-id config)))
        {:stop false :stopped "" :run n :brief (get-in run [:stages i :brief]) :master (master-words w run)
         :elsewhere (elsewhere? place)}))))

;; --- the commands -------------------------------------------------------------------

(defn commands
  "The `workflow$*` commands (RFC-076)."
  [config]
  (let [opt (fn [k desc] [k {:optional true} [:any {:desc desc}]])
        dir (opt :dir (tool-words/description "workflow$* :dir"))]
    [{:name "workflow$list" :kind :command
      :description (tool-words/description "workflow$list")
      :input-schema [:map dir]
      :output-schema [:map [:text :string]]
      :effects #{:fs/read}
      :fn (fn [args _] (list-workflows config args))}
     {:name "workflow$show" :kind :command
      :description (tool-words/description "workflow$show")
      :input-schema [:map dir [:id [:string {:desc (tool-words/description "workflow$show :id")}]]]
      :output-schema [:map [:text :string] [:found? :any]]
      :effects #{:fs/read}
      :fn (fn [args _] (show-workflow config args))}
     {:name "workflow$save" :kind :command
      :description (tool-words/description "workflow$save")
      :input-schema [:map dir
                     [:id [:string {:desc (tool-words/description "workflow$save :id")}]]
                     [:title {:optional true} [:string {:desc (tool-words/description "workflow$save :title")}]]
                     [:does {:optional true} [:string {:desc (tool-words/description "workflow$save :does")}]]
                     [:master {:optional true} [:string {:desc (tool-words/description "workflow$save :master")}]]
                     [:stages {:optional true} [:any {:desc (tool-words/description "workflow$save :stages")}]]
                     [:links {:optional true} [:any {:desc (tool-words/description "workflow$save :links")}]]
                     [:roles {:optional true} [:any {:desc (tool-words/description "workflow$save :roles")}]]]
      :output-schema [:map [:text :string] [:written? :any]]
      :effects #{:fs/read :fs/write}
      :fn (fn [args ctx] (save-workflow config ctx args))}
     {:name "workflow$remove" :kind :command
      :description (tool-words/description "workflow$remove")
      :input-schema [:map dir [:id [:string {:desc (tool-words/description "workflow$remove :id")}]]]
      :output-schema [:map [:text :string] [:written? :any]]
      :effects #{:fs/read :fs/write}
      :fn (fn [args ctx] (remove-workflow config ctx args))}
     {:name "workflow$runs" :kind :command
      :description (tool-words/description "workflow$runs")
      :input-schema [:map dir (opt :workflow (tool-words/description "workflow$runs :workflow")) (opt :limit (tool-words/description "workflow$runs :limit"))]
      :output-schema [:map [:text :string]]
      :effects #{:fs/read}
      :fn (fn [args _] (list-runs config args))}
     {:name "workflow$verdict" :kind :command
      :description (tool-words/description "workflow$verdict")
      :input-schema [:map dir [:run [:any {:desc (tool-words/description "workflow$verdict :run")}]] [:verdict [:string {:desc (tool-words/description "workflow$verdict :verdict")}]]
                     (opt :note (tool-words/description "workflow$verdict :note"))]
      :output-schema [:map [:text :string]]
      :effects #{:fs/read :fs/write}
      :fn (fn [args _] (record-verdict config args))}
     {:name "workflow$start" :kind :command
      :description (tool-words/description "workflow$start")
      :input-schema [:map dir (opt :workflow (tool-words/description "workflow$start :workflow")) (opt :work (tool-words/description "workflow$start :work"))
                     (opt :worktree (tool-words/description "workflow$start :worktree"))
                     (opt :from (tool-words/description "workflow$start :from"))
                     (opt :by-hand (tool-words/description "workflow$start :by-hand"))]
      :output-schema [:map [:stop :any] [:stopped :any] [:run :any] [:brief :any] [:master :any] [:elsewhere {:optional true} :any]
                      [:lm {:optional true} :any] [:effort {:optional true} :any]
                      [:master-lm {:optional true} :any] [:master-effort {:optional true} :any]]
      :effects #{:fs/read :fs/write :process}
      :fn (fn [args ctx] (let [out (start-run config ctx args)] (asks-out (dir-of config args) (num-of (:run out)) out)))}
     {:name "workflow$again" :kind :command
      :description (tool-words/description "workflow$again")
      :input-schema [:map dir (opt :run (tool-words/description "workflow$again :run")) (opt :note (tool-words/description "workflow$again :note"))
                     (opt :stage (tool-words/description "workflow$again :stage"))]
      :output-schema [:map [:stop :any] [:stopped :any] [:run :any] [:brief :any] [:master :any] [:elsewhere {:optional true} :any]
                      [:lm {:optional true} :any] [:effort {:optional true} :any]
                      [:master-lm {:optional true} :any] [:master-effort {:optional true} :any]]
      :effects #{:fs/read :fs/write :process}
      :fn (fn [args ctx] (let [out (again-run config ctx args)] (asks-out (dir-of config args) (num-of (:run out)) out)))}
     {:name "workflow$resume" :kind :command
      :description (tool-words/description "workflow$resume")
      :input-schema [:map dir (opt :run (tool-words/description "workflow$resume :run")) (opt :note (tool-words/description "workflow$resume :note"))]
      :output-schema [:map [:stop :any] [:stopped :any] [:run :any] [:brief :any] [:master :any] [:elsewhere {:optional true} :any]
                      [:lm {:optional true} :any] [:effort {:optional true} :any]
                      [:master-lm {:optional true} :any] [:master-effort {:optional true} :any]]
      :effects #{:fs/read :fs/write :process}
      :fn (fn [args ctx] (let [out (resume-run config ctx args)] (asks-out (dir-of config args) (num-of (:run out)) out)))}
     {:name "workflow$check" :kind :command
      :description (tool-words/description "workflow$check")
      :input-schema [:map dir (opt :run (tool-words/description "workflow$check :run")) (opt :answer (tool-words/description "workflow$check :answer"))]
      :output-schema [:map [:text :string]]
      :effects #{:fs/read :fs/write :process}
      :fn (fn [args ctx] (check-stage config ctx args))}
     {:name "workflow$settle" :kind :command
      :description (tool-words/description "workflow$settle")
      :input-schema [:map dir (opt :run (tool-words/description "workflow$settle :run")) (opt :status (tool-words/description "workflow$settle :status"))
                     (opt :question (tool-words/description "workflow$settle :question"))
                     (opt :summary (tool-words/description "workflow$settle :summary"))
                     (opt :answer (tool-words/description "workflow$settle :answer"))
                     (opt :usage (tool-words/description "workflow$settle :usage")) (opt :stage-usage (tool-words/description "workflow$settle :stage-usage"))]
      :output-schema [:map [:stop :any] [:stopped :any] [:brief :any] [:stage :any] [:elsewhere {:optional true} :any]
                      [:lm {:optional true} :any] [:effort {:optional true} :any]
                      [:master-lm {:optional true} :any] [:master-effort {:optional true} :any]
                      [:usage-cost-usd {:optional true} :any] [:usage-counts {:optional true} :any] [:verifying {:optional true} :any]]
      :effects #{:fs/read :fs/write :process}
      :fn (fn [args ctx] (asks-out (dir-of config args) (num-of (:run args)) (merge {:verifying false} (settle-stage config ctx args))))}
     {:name "workflow$prepare" :kind :command
      :description (tool-words/description "workflow$prepare")
      :input-schema [:map dir (opt :workflow (tool-words/description "workflow$prepare :workflow")) (opt :work (tool-words/description "workflow$prepare :work"))]
      :output-schema [:map [:stop :any] [:stopped :any] [:brief :any]]
      :effects #{:fs/read :process}
      :fn (fn [args _ctx] (prepare-run config args))}
     {:name "workflow$review" :kind :command
      :description (tool-words/description "workflow$review")
      :input-schema [:map dir (opt :run (tool-words/description "workflow$review :run"))]
      :output-schema [:map [:stop :any] [:stopped :any] [:brief :any]]
      :effects #{:fs/read :process}
      :fn (fn [args _ctx] (review-run config args))}
     {:name "workflow$verified" :kind :command
      :description (tool-words/description "workflow$verified")
      :input-schema [:map dir (opt :run (tool-words/description "workflow$verified :run"))
                     (opt :answer (tool-words/description "workflow$verified :answer"))
                     (opt :stage-usage (tool-words/description "workflow$verified :stage-usage"))]
      :output-schema [:map [:stop :any] [:stopped :any] [:verifying :any] [:usage-cost-usd {:optional true} :any] [:usage-counts {:optional true} :any]]
      :effects #{:fs/read :fs/write :process}
      :fn (fn [args ctx] (verify-run config ctx args))}
     {:name "workflow$report" :kind :command
      :description (tool-words/description "workflow$report")
      :input-schema [:map dir (opt :run (tool-words/description "workflow$report :run")) (opt :stopped (tool-words/description "workflow$report :stopped"))
                     (opt :managing (tool-words/description "workflow$report :managing"))
                     (opt :achieved (tool-words/description "workflow$report :achieved")) (opt :answer (tool-words/description "workflow$report :answer"))
                     (opt :stage-usage (tool-words/description "workflow$report :stage-usage"))]
      :output-schema [:map [:text :string] [:done :boolean] [:usage-cost-usd {:optional true} :any] [:usage-counts {:optional true} :any]]
      :effects #{:fs/read :fs/write :process}
      :fn (fn [args ctx] (report-run config ctx args))}
     {:name "workflow$delegate" :kind :command
      :description (tool-words/description "workflow$delegate")
      :input-schema [:map dir (opt :run (tool-words/description "workflow$delegate :run")) (opt :brief (tool-words/description "workflow$delegate :brief"))]
      :output-schema [:map [:answer :any] [:usage :any]]
      :effects #{:fs/read :fs/write :process :session/send}
      :fn (fn [args ctx] (delegate-stage config ctx args))}]))
