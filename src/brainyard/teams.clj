;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.teams
  "Agent teams (RFC-032) — the port's; brainyard has none.

  A leader session runs a team of member sessions on one piece of work. A
  member is a headless session (`jolt run:byj --serve`, RFC-031) with a role,
  and a role is an agent spec (RFC-018). The leader hands a member work over the
  session channel exactly as `session$send` does, so an assignment is a
  background task of the leader's (RFC-019): `task$wakeup` resumes the leader
  as each one lands, and several members work at once.

  A member is started as a background task of the leader's too. That is what
  makes a team end with its leader: a session cancels its tasks when it
  closes, and cancelling a process task destroys its process tree. Nothing a
  session starts outlives it.

  What this namespace knows: the roster, starting and stopping a member, and
  sending one work. HOW to lead — splitting a task, writing an assignment a
  member can act on without the conversation, checking what comes back — is
  `resources/brainyard/prompts/team-lead.md`, handed to the leader when it
  creates a team, the way a skill's procedure arrives when it is called
  (RFC-017)."
  (:require [brainyard.tool-words :as tool-words]
            [brainyard.words :as words]
            [brainyard.projects :as projects]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.channel :as channel]
            [brainyard.effect :as fx]
            [brainyard.env-files :as env-files]
            [brainyard.persist :as persist]
            [brainyard.tasks :as tasks]
            [brainyard.update :as update]
            [brainyard.version :as version]
            [brainyard.worktree :as worktree]))

;; --- the roster --------------------------------------------------------------------------

(defn teams-dir
  "Where the project's teams' rosters are kept — each member's session, task
  and state, the leader's live record: in the project's folder of the home,
  not the repository (byj-9f8)."
  [config]
  (projects/runtime-path (or (:project-dir config) (:working-dir config) ".") "teams"))

(defn- team-file [config id] (io/file (teams-dir config) (str id) "team.edn"))

(defn read-team [config id]
  (let [f (team-file config id)]
    (when (.isFile f) (try (edn/read-string (slurp f)) (catch Throwable _ nil)))))

(defn- write-team! [config {:keys [id] :as team}]
  (let [f (team-file config id)]
    (.mkdirs (.getParentFile f))
    (spit f (pr-str team))
    team))

(defn current-team
  "The open team this session leads, or nil."
  [config]
  (let [me (:session-id config)
        dir (teams-dir config)]
    (->> (when (.isDirectory dir) (.listFiles dir))
         (keep #(read-team config (.getName %)))
         (filter #(and (= me (:leader %)) (nil? (:closed-at %))))
         (sort-by :created-at >)
         first)))

(def ^:private roster-lock
  "The roster is read, changed and written by the leader's tools and by its
  dispatcher at once: one at a time."
  (Object.))

(defn- update-team! [config id f & args]
  (locking roster-lock
    (write-team! config (apply f (read-team config id) args))))

(defn- slug [s]
  (-> (str/lower-case (str s)) (str/replace #"[^a-z0-9-]+" "-") (str/replace #"^-+|-+$" "")))

;; --- starting a member ----------------------------------------------------------------

(defn- sh-quote [s] (str "'" (str/replace (str s) "'" "'\\''") "'"))

(def ^:private running-binary
  ;; the file this process was started from, asked of the OS once (lsof on
  ;; macOS, /proc on Linux)
  (delay (update/executable-path (persist/own-pid) update/shell)))

(defn member-command
  "The command that starts a member: `:team-member-command` when set, else
  `jolt run:byj` from the checkout this code runs from, else `run` of the
  binary this process was started from (`exe`), so a leader started from a
  byj that is not the PATH's (a workbench's BYJ_BIN, a build under test, a
  release of its own) starts its members from the same byj, never from an
  older or newer one first on PATH (byj-6psj.13); `byj run` when that file
  cannot be found."
  ([config] (member-command config (version/source-root) @running-binary))
  ([config checkout exe]
   (or (not-empty (:team-member-command config))
       (when checkout "jolt run:byj")
       (when (and (not (str/blank? (str exe))) (.isFile (io/file (str exe))))
         (str (sh-quote exe) " run"))
       "byj run")))

(defn- add-worktree!
  "A git worktree of the project for one member, on a branch of its own, so
  members editing code at once never edit the same files."
  [config team-id member]
  (let [project (or (:project-dir config) (:working-dir config))]
    ;; in the project's folder of the home, not the roster's (byj-84c.5)
    (worktree/add! project (projects/runtime-path project "worktrees" (str "team-" team-id) member)
                   (str "team/" team-id "/" member))))

(defn- live-labelled
  "The live sessions labelled `label`, among the project's and its other
  checkouts' (a member or a stage working in a worktree, byj-9f8)."
  [config label]
  (filter #(and (:live? %) (= label (:label %)))
          (concat (channel/sessions config {:live-only? true}) (channel/checkout-sessions config))))

(defn- await-live
  "The member's session once it is live — found by its label — or nil after
  `timeout-ms`. A session live under the label before it was started
  (`before`, ids) is not it: one a stopped workflow run left running answers
  to the label first, and was taken for the new one, which came up beside it
  with no one to ask it (byj-27kl)."
  [config label timeout-ms & [before]]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)
        before (set before)]
    (loop []
      (let [s (if (seq before)
                (first (remove #(before (:session-id %)) (live-labelled config label)))
                (channel/find-session config label))]
        (cond (:session-id s) s
              (> (System/currentTimeMillis) deadline) nil
              :else (do (Thread/sleep 200) (recur)))))))

(defn member-shell-command
  "The shell line `start-session!` runs: the headless session's project, the
  process it lives under, its environment `env`, then the member command with
  its flags. `parent-pid` — the leader's process — goes in as
  `BYJ_PARENT_PID`, so the session closes itself within two seconds of that
  process being gone (`main/watch-parent`), killed outright as well as ended;
  before, only the leader's session closing ended it, and a leader's process
  killed left its members running with no one to ask (byj-6psj.7)."
  [config {:keys [project label work-dir resume agent provider model env parent-pid]}]
  (str "BY_PROJECT_DIR=" (sh-quote project)
       (when (not (str/blank? (str parent-pid))) (str " BYJ_PARENT_PID=" (sh-quote parent-pid)))
       (apply str (for [[k v] env] (str " " k "=" (sh-quote v))))
       " exec " (member-command config) " --serve"
       " --label " (sh-quote label)
       ;; its permission prompts go to this session's person
       " --leader " (sh-quote (:session-id config))
       " --working-dir " (sh-quote work-dir)
       (when resume (str " --resume " (sh-quote resume)))
       (when agent (str " --agent " (sh-quote agent)))
       (when provider (str " -p " (sh-quote provider)))
       (when model (str " -m " (sh-quote model)))))

(defn start-session!
  "A headless session (RFC-031) started as a background task of `ctx`'s
  session, so it ends with it, and waited for until it is live: labelled
  `label`, working in `working-dir` (the project's when nil), with `agent`'s
  persona and on `provider`/`model` when given, continuing session `resume`
  when given, its environment `env` (name → value) on top of the project's.
  Its permission prompts go to `ctx`'s session's person; `who` names it in
  the error when it does not come up. Teams' members are
  these, and so are a workflow run's stages that work in a session of their
  own (RFC-076). `{:session-id :task-id :label}`, or `{:error}`."
  [{:keys [config] :as ctx} {:keys [label working-dir agent provider model resume env task-name who]}]
  (let [project (or (:project-dir config) (:working-dir config))
        work-dir (or working-dir (:working-dir config) project)
        ;; a worktree of the project's repository is its own project, with
        ;; the .brainyard/ its branch has, its records in its own folder of
        ;; the home and its turns its own (byj-9f8); anywhere else, the
        ;; project's
        own (when working-dir
              (let [wd (.getCanonicalPath (io/file (str working-dir)))]
                (some #{wd} (rest (worktree/dirs project)))))
        ;; it lives under this process, the leader's (byj-6psj.7)
        ;; what answers to the label already: not the session started here (byj-27kl)
        before (map :session-id (live-labelled config label))
        cmd (member-shell-command config {:project (or own project) :label label :work-dir work-dir
                                          :resume resume :agent agent :provider provider :model model
                                          :env env :parent-pid (persist/own-pid)})
        task-id (tasks/start! ctx {:name (or task-name (str "session " label))
                                   :job-type :team-member
                                   ;; its ending is its caller closing it, not a result
                                   :quiet? true
                                   :task-fn (fn [append!]
                                              (tasks/bash-task {:command cmd
                                                                :timeout (* 24 3600 1000)
                                                                :working-dir (or (version/source-root) project)
                                                                ;; what this session's .env files give: its
                                                                ;; own as the member's environment, the
                                                                ;; person's and project's read again by it
                                                                ;; from its own files (byj-tbku)
                                                                :env (some-> (:env-fn ctx) env-files/process-env)}
                                                               append!))})
        live (await-live config label (:team-spawn-timeout-ms config 60000) before)]
    (if live
      {:session-id (:session-id live) :task-id task-id :label label}
      (do (tasks/cancel! (:task-registry ctx) task-id)
          {:error (str (or who label) " did not come up within "
                       (:team-spawn-timeout-ms config 60000) " ms — task$detail " task-id " has its output")}))))

(defn- launch!
  "Run member `entry` of `team` as a headless session and wait until it is
  live (`start-session!`): a background task of the leader's, so it ends
  with the leader. With `resume`, the member's own session is continued,
  history and all. Returns the entry with its task and session ids, or
  `{:error}`."
  [{:keys [config] :as ctx} team {:keys [name agent provider model worktree] :as entry} & [resume]]
  (let [label (str (:id team) "/" name)
        r (start-session! ctx {:label label :working-dir worktree :agent agent :provider provider :model model
                               :resume resume
                               ;; a member leads no team of its own
                               :env {"BY_TEAM_TOOLS" "false"}
                               :task-name (str "team member " label) :who (str "member " name)})]
    (if (:error r)
      r
      (assoc entry :label label :task-id (:task-id r) :session-id (:session-id r)
             :started-at (System/currentTimeMillis)))))

(defn spawn!
  "Start member `name` of the open team: a headless session labelled
  `<team>/<name>`, with `agent`'s persona when given, on `provider`/`model`
  when given, in its own git worktree when `worktree?`. Returns the member's
  roster entry, or `{:error}`."
  [{:keys [config] :as ctx} {:keys [name agent provider model worktree]}]
  (let [team (current-team config)
        member (slug name)
        max-n (:max-team-members config 4)]
    (cond
      (nil? team) {:error "no open team — team$create first"}
      (str/blank? member) {:error "a member needs a name"}
      (some #(= member (:name %)) (:members team)) {:error (str "the team already has a member named " member)}
      (>= (count (remove :closed? (:members team))) max-n)
      {:error (str "the team has its " max-n " members (:max-team-members)")}
      (nil? (:task-registry ctx)) {:error "no task registry here to run a member in"}
      :else
      (let [wt (when worktree (add-worktree! config (:id team) member))]
        (if (:error wt)
          wt
          (let [entry (launch! ctx team (cond-> {:name member :agent agent :provider provider :model model}
                                          wt (assoc :worktree (:dir wt) :branch (:branch wt))))]
            (when-not (:error entry)
              (update-team! config (:id team) update :members (fnil conj []) entry))
            ;; its worktree has the .brainyard/ of the commit it starts from,
            ;; which the member reads: what is not committed is not there (byj-9f8)
            (cond-> entry
              (and (not (:error entry)) (:unshared wt))
              (assoc :warning (tool-words/says "teams/spawn!" {:paths (str/join ", " (map #(str/trim (subs % (min 3 (count %)))) (:unshared wt)))})))))))))

(defn resume!
  "Bring the open team's members back after its leader was resumed: they
  died with the leader's process. Each is its own session continued
  (`--resume`), under its old label, role, model and worktree. A member still
  live is left alone, and one closed stays closed — but `member`, named,
  is started again as itself even when it was closed, and is the team's
  again (byj-6psj.11): a client's Start after its Stop (`team$close`), which
  `spawn!` refuses, the name being taken."
  [{:keys [config] :as ctx} & [{:keys [member]}]]
  (if-let [team (current-team config)]
    (let [live (set (map :session-id (filter :live? (concat (channel/sessions config) (channel/checkout-sessions config)))))
          named (when-not (str/blank? (str member))
                  (first (filter #(= (slug member) (:name %)) (:members team))))
          gone (if named
                 (when-not (live (:session-id named)) [named])
                 (remove #(or (:closed? %) (live (:session-id %))) (:members team)))]
      (cond
        (and (not (str/blank? (str member))) (nil? named)) {:error (str "no member " (pr-str member) " — team$status names them")}
        (nil? (:task-registry ctx)) {:error "no task registry here to run a member in"}
        :else
        (let [results (mapv (fn [m] [m (launch! ctx team (dissoc m :closed?) (:session-id m))]) gone)]
          (update-team! config (:id team) update :members
                        (fn [ms] (mapv (fn [m] (or (some (fn [[old new]] (when (and (= (:name old) (:name m)) (not (:error new))) new))
                                                         results)
                                                   m))
                                       ms)))
          {:resumed (vec (for [[m r] results :when (not (:error r))] (:name m)))
           :already-live (vec (for [m (if named [named] (:members team))
                                    :when (and (or named (not (:closed? m))) (live (:session-id m)))]
                                (:name m)))
           :failed (vec (for [[m r] results :when (:error r)] {:name (:name m) :error (:error r)}))})))
    {:error "no open team"}))

;; --- work --------------------------------------------------------------------------------

(defn- member-of [team name]
  (let [n (slug name)]
    (first (filter #(and (= n (:name %)) (not (:closed? %))) (:members team)))))

(defn member-named
  "The member `name` names of the open team `config`'s session leads — open or closed, so a stopped
  assistant's routines are still its own (byj-p5x0) — or nil."
  [config name]
  (when-let [team (current-team config)]
    (let [n (slug name)]
      (or (member-of team name)
          (last (filter #(= n (:name %)) (:members team)))))))

(defn open-members
  "The members of the open team `config`'s session leads, not closed."
  [config]
  (some->> (current-team config) :members (remove :closed?) vec))

(defn assign!
  "Hand member `name` of the open team `task`, without waiting: the answer is a
  background task of the leader's. Recorded on the roster."
  [{:keys [config] :as ctx} {:keys [member task]}]
  (let [team (current-team config)
        m (when team (member-of team member))]
    (cond
      (nil? team) {:error "no open team — team$create first"}
      (nil? m) {:error (str "no member " (pr-str member) " — team$status names them")}
      (str/blank? (str task)) {:error "an assignment needs a task"}
      :else
      (let [r (channel/assign-task! config ctx (:session-id m) task)]
        (if (:error r)
          (cond-> r
            (not-any? #(and (:live? %) (= (:session-id m) (:session-id %)))
                      (concat (channel/sessions config) (channel/checkout-sessions config)))
            (assoc :error (str "member " (pr-str member) " is not live — team$resume brings it back, then assign again")))
          (do (update-team! config (:id team) update :assignments (fnil conj [])
                            {:member (:name m) :task-id (:task-id r) :task task
                             :at (System/currentTimeMillis)})
              {:member (:name m) :task-id (:task-id r)
               :note "task$wakeup to be resumed when it lands; team$status shows every assignment"}))))))

(defn- clip [s n] (let [s (str s)] (if (> (count s) n) (str (subs s 0 n) "…") s)))

(defn- running-assignment?
  "Is member `name` working on one of this leader's assignments?"
  [team task-registry name]
  (some (fn [{:keys [member task-id]}]
          (and (= member name)
               (= :running (:status (tasks/snapshot task-registry task-id)))))
        (:assignments team)))

(defn- dispatch-loop
  "The team's board, worked by the leader's kernel rather than its model: each
  member that is up and free gets the next queued task. Ends — its result every
  answer it dispatched — once the queue is empty and those are all answered,
  or the team is closed. `dev/brainyard/dev/team_dispatch_spike.clj` measured
  why: pulling finishes 3–22% sooner than a leader assigning on each wakeup,
  and costs no leader turn per task (RFC-032, byj-gly.253.11)."
  [{:keys [config task-registry] :as ctx} team-id]
  (loop [mine []]
    (let [team (read-team config team-id)]
      (if (or (nil? team) (:closed-at team))
        {:answers (vec mine) :note "the team was closed"}
        (let [live (set (map :session-id (filter :live? (concat (channel/sessions config) (channel/checkout-sessions config)))))
              free (->> (:members team)
                        (remove :closed?)
                        (filter #(live (:session-id %)))
                        (remove #(running-assignment? team task-registry (:name %))))
              handed (loop [free free queue (:queue team) handed []]
                       (if (and (seq free) (seq queue))
                         (let [{:keys [task]} (first queue)
                               ;; the leader waits on the dispatcher, not on each
                               ;; of these: none of them wakes it on its own
                               r (assign! (assoc ctx :quiet-tasks? true) {:member (:name (first free)) :task task})]
                           (update-team! config team-id update :queue #(vec (rest %)))
                           (recur (rest free) (rest queue)
                                  (cond-> handed (:task-id r) (conj (assoc r :task task)))))
                         handed))
              mine (into mine handed)
              open (filter #(= :running (:status (tasks/snapshot task-registry (:task-id %)))) mine)]
          (if (and (empty? (:queue (read-team config team-id))) (empty? open))
            {:answers (mapv (fn [{:keys [member task-id task]}]
                              (let [r (:result (tasks/snapshot task-registry task-id))]
                                (cond-> {:member member :task (clip task 120)}
                                  (:answer r) (assoc :answer (:answer r))
                                  (:error r) (assoc :error (:error r)))))
                            mine)}
            (do (Thread/sleep 200) (recur mine))))))))

(defn enqueue!
  "Put `task` on the open team's board, and make sure a dispatcher works it.
  Returns where it stands and the dispatcher's task id: `task$wakeup` on it
  resumes the leader once every queued task is answered."
  [{:keys [config task-registry] :as ctx} task]
  (let [team (current-team config)]
    (cond
      (nil? team) {:error "no open team — team$create first"}
      (str/blank? (str task)) {:error "an assignment needs a task"}
      (nil? task-registry) {:error "no task registry here to dispatch from"}
      :else
      (let [t (update-team! config (:id team) update :queue (fnil conj []) {:task task :at (System/currentTimeMillis)})
            running (some-> (:dispatcher t) (#(tasks/snapshot task-registry %)) :status (= :running))
            dispatcher (if running
                         (:dispatcher t)
                         (let [id (tasks/start! ctx {:name (str "team " (:id team) " dispatcher")
                                                     :job-type :team-dispatch
                                                     :task (fx/task-of #(dispatch-loop ctx (:id team)))})]
                           (update-team! config (:id team) assoc :dispatcher id)
                           id))]
        {:queued (count (:queue t)) :dispatcher-task-id dispatcher
         :note "the next free member takes it; task$wakeup on the dispatcher resumes you once every queued task is answered"}))))


(defn status
  "The open team: each member, live or not, and each assignment with where it
  stands and, once answered, the start of its answer."
  [{:keys [config task-registry]}]
  (if-let [team (current-team config)]
    (let [live (set (map :session-id (filter :live? (concat (channel/sessions config) (channel/checkout-sessions config)))))
          ;; what each member's answers so far cost, from the answers themselves
          spent (reduce (fn [acc {:keys [member task-id]}]
                          (let [u (some-> task-registry (tasks/snapshot task-id) :result :usage)]
                            (cond-> acc
                              u (update member #(merge-with + (or % {}) (select-keys u [:llm-calls :cost]))))))
                        {} (:assignments team))]
      (cond->
       {:team (:id team)
       :members (mapv (fn [m] (cond-> (-> (select-keys m [:name :agent :model :worktree :branch :session-id])
                                          (assoc :live? (contains? live (:session-id m))))
                                (spent (:name m)) (assoc :spent (spent (:name m)))))
                      (remove :closed? (:members team)))
       :assignments (mapv (fn [{:keys [member task-id task]}]
                            (let [t (when task-registry (tasks/snapshot task-registry task-id))
                                  r (:result t)]
                              (cond-> {:member member :task-id task-id :task (clip task 120)
                                       ;; an assignment the leader's earlier process
                                       ;; was waiting on went with it
                                       :status (if t (some-> (:status t) name) "lost")}
                                (:answer r) (assoc :answer (clip (:answer r) 400))
                                (:error r) (assoc :error (:error r)))))
                          (:assignments team))}
       (seq (:queue team))
       (assoc :queued (mapv #(clip (:task %) 120) (:queue team)))

       (some #(and (not (:closed? %)) (not (live (:session-id %)))) (:members team))
       (assoc :note "a member is not live — team$resume brings the team's members back")))
    {:error "no open team — team$create first"}))

(defn list-teams
  "The project's teams as data (`byj session teams --json`, byj-6psj.4): each
  roster, newest first — its id, its leader, when it was created and closed,
  its members (`name`, `session-id`, `agent`, `provider`, `model`,
  `worktree`, `branch`, `closed?`, `live?`) and the tasks on its board — for a
  program that starts again and must know which leaders to open and which
  teams to resume, without reading the rosters itself. Live as `status`
  reads it: the project's live sessions, its checkouts' too."
  [config]
  (let [dir (teams-dir config)
        live (set (map :session-id (filter :live? (concat (channel/sessions config) (channel/checkout-sessions config)))))
        given (fn [m] (into {} (remove (comp nil? val)) m))]
    {:teams (->> (when (.isDirectory dir) (.listFiles dir))
                 (keep #(read-team config (.getName ^java.io.File %)))
                 (sort-by #(- (or (:created-at %) 0)))
                 (mapv (fn [t]
                         (given
                          {:id (:id t) :leader (:leader t) :created-at (:created-at t) :closed-at (:closed-at t)
                           :members (mapv (fn [m]
                                            (given (assoc (select-keys m [:name :session-id :agent :provider :model :worktree :branch])
                                                          :closed? (when (:closed? m) true)
                                                          :live? (contains? live (:session-id m)))))
                                          (:members t))
                           :queued (not-empty (mapv #(clip (:task %) 120) (:queue t)))}))))}))

(defn close-sessions!
  "Headless sessions `ms` (each `{:session-id :task-id}`) closed: each asked
  to close over its channel, and its process task cancelled after `grace-ms`
  if it has not ended. One that closes ends as a session ends, its lock
  released and its process waited for; a task cancelled is killed, and on
  jolt a process killed may be left unwaited for, a zombie (byj-974). Teams'
  members and a workflow run's stage sessions are closed so."
  [{:keys [config task-registry]} ms]
  (doseq [m ms]
    (when-let [s (and (:session-id m) (channel/find-session config (:session-id m)))]
      (when (:ask-socket-path s)
        (try (channel/request! (:ask-socket-path s) {:op :close-session} 5000)
             (catch Throwable _ nil)))))
  (doseq [m ms]
    (when (and task-registry (:task-id m))
      (let [deadline (+ (System/currentTimeMillis) (:team-close-grace-ms config 10000))]
        (loop []
          (let [t (tasks/snapshot task-registry (:task-id m))]
            (when (and t (= :running (:status t)))
              (if (> (System/currentTimeMillis) deadline)
                (tasks/cancel! task-registry (:task-id m))
                (do (Thread/sleep 100) (recur))))))))))

(defn close!
  "Close member `name`, or — with no name — the whole team: each member is
  asked to close over its channel, and its process task is cancelled after
  `grace-ms` if it has not. A worktree is left where it is, with its branch:
  what a member wrote is the leader's to merge."
  [{:keys [config task-registry]} {:keys [member]}]
  (if-let [team (current-team config)]
    (let [targets (if member
                    (keep #(member-of team %) [member])
                    (remove :closed? (:members team)))]
      (if (and member (empty? targets))
        {:error (str "no member " (pr-str member))}
        (do
          (close-sessions! {:config config :task-registry task-registry} targets)
          (let [names (set (map :name targets))]
            (update-team! config (:id team)
                          (fn [t] (cond-> (update t :members (fn [ms] (mapv #(cond-> % (names (:name %)) (assoc :closed? true)) ms)))
                                    (nil? member) (assoc :closed-at (System/currentTimeMillis))))))
          (cond-> {:closed (vec (map :name targets))}
            (some :worktree targets)
            (assoc :worktrees (vec (keep #(when (:worktree %) (select-keys % [:name :worktree :branch])) targets))
                   :note (tool-words/says "teams/close!"))))))
    {:error "no open team"}))

;; --- the tools -----------------------------------------------------------------------------

(defn- protocol []
  (words/text "prompts/team-lead.md"))

(defn commands
  "The leader's tools: create a team, start its members, hand them work, see
  where it stands, and close it."
  [config]
  [{:name "team$create" :kind :command
    :description (tool-words/description "team$create")
    :input-schema [:map [:name {:optional true} [:string {:desc (tool-words/description "team$create :name")}]]]
    :output-schema [:or [:map [:team :string] [:protocol :string]] [:map [:error :string]]]
    :effects #{:fs/write}
    :fn (fn [{:keys [name]} _]
          (if-let [t (current-team config)]
            {:error (str "this session already leads team " (:id t) " — team$close it first")}
            (let [id (str (or (not-empty (slug name)) "team") "-" (Long/toString (mod (System/currentTimeMillis) 1679616) 36))]
              (write-team! config {:id id :leader (:session-id config) :created-at (System/currentTimeMillis)
                                   :members [] :assignments []})
              {:team id :protocol (or (protocol) "")})))}
   {:name "team$spawn" :kind :command
    :description (tool-words/description "team$spawn")
    :input-schema [:map
                   [:name [:string {:desc (tool-words/description "team$spawn :name")}]]
                   [:agent {:optional true} [:string {:desc (tool-words/description "team$spawn :agent")}]]
                   [:provider {:optional true} :string]
                   [:model {:optional true} :string]
                   [:worktree {:optional true} [:boolean {:desc (tool-words/description "team$spawn :worktree")}]]]
    :output-schema [:or [:map [:name :string] [:session-id [:maybe :string]] [:task-id :string]] [:map [:error :string]]]
    :effects #{:process :session/send}
    :fn (fn [args ctx] (spawn! ctx args))}
   {:name "team$assign" :kind :command
    :description (tool-words/description "team$assign")
    ;; `question` too, the word session$ask and session$send use: a model that
    ;; learned one of them reached for it here, and was refused
    :input-schema [:map [:member {:optional true} [:string {:desc (tool-words/description "team$assign :member")}]]
                   [:task {:optional true} [:string {:desc (tool-words/description "team$assign :task")}]]
                   [:question {:optional true} [:string {:desc (tool-words/description "team$assign :question")}]]]
    :output-schema [:or [:map [:member :string] [:task-id :string]]
                    [:map [:queued :int] [:dispatcher-task-id :string]]
                    [:map [:error :string]]]
    :effects #{:session/send}
    :fn (fn [args ctx]
          (let [args (update args :task #(or (not-empty %) (:question args)))]
            (if (str/blank? (str (:member args))) (enqueue! ctx (:task args)) (assign! ctx args))))}
   {:name "team$status" :kind :command
    :description (tool-words/description "team$status")
    :input-schema [:map]
    :output-schema [:or [:map [:team :string] [:members [:vector :any]] [:assignments [:vector :any]]] [:map [:error :string]]]
    :effects #{:fs/read}
    :fn (fn [_ ctx] (status ctx))}
   {:name "team$resume" :kind :command
    :description (tool-words/description "team$resume")
    :input-schema [:map [:member {:optional true} [:string {:desc (tool-words/description "team$resume :member")}]]]
    :output-schema [:or [:map [:resumed [:vector :string]]] [:map [:error :string]]]
    :effects #{:process :session/send}
    :fn (fn [args ctx] (resume! ctx args))}
   {:name "team$close" :kind :command
    :description (tool-words/description "team$close")
    :input-schema [:map [:member {:optional true} :string]]
    :output-schema [:or [:map [:closed [:vector :string]]] [:map [:error :string]]]
    :effects #{:process :session/send}
    :fn (fn [args ctx] (close! ctx args))}])
