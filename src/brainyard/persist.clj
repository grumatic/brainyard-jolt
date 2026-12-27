;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.persist
  "Session snapshots and resume (RFC-016) — brainyard's
  `components/agent-tui-persist` in the small.

  A session is `<project-dir>/.brainyard/sessions/<session-id>/session.edn`:
  the turns, the counts and the usage, written after every turn. Everything
  else a session holds — the tool registry, the hooks, the permission channel,
  the loop tree — is rebuilt from the project on resume, so nothing that cannot
  be printed is ever written.

  Three rules, each from a failure brainyard recorded:
  - **Write atomically.** A crash mid-write must leave the previous snapshot,
    not half of a new one.
  - **A bad snapshot never stops a run.** Unreadable EDN is reported and the
    session starts fresh; the file is left alone for inspection.
  - **One live process per session.** Two `byj run`s resuming the same
    session would overwrite each other's turns."
  (:require [brainyard.config :as config]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint]
            [clojure.string :as str]
            [brainyard.effect :as fx]
            [brainyard.eventlog :as eventlog]
            [brainyard.events :as events]
            [brainyard.projects :as projects]
            [brainyard.schema :as schema]
            [brainyard.worktree :as worktree]
            [brainyard.version :as version]))

(def schema-version
  "Bumped when a snapshot's shape changes. brainyard has no version key and
  relies on tolerance alone; a version lets an old file be recognised rather
  than half-read."
  1)

;; --- paths ------------------------------------------------------------------------

(defn project-of
  "The project whose sessions `config` reads and writes, as a canonical path."
  [config]
  (config/canonical-dir (or (:project-dir config) (:working-dir config) ".")))

(def kinds
  "What a project's sessions leave, each kept in a folder of its own kind:
  the sessions, their transcripts (RFC-014) and their tasks (RFC-019)."
  ["sessions" "transcripts" "tasks"])

(defn legacy-dir
  "Where `kind` was kept before RFC-016's revision: `<project>/.brainyard/<kind>`.
  Read until it is empty, and moved from (`migrate!`)."
  [config kind]
  (io/file (or (:project-dir config) (:working-dir config) ".") ".brainyard" kind))

(defn project-home
  "The project's folder in the person's registry, `<projects-root>/<slug>`
  (RFC-016's second revision, byj-84c): the one folder that keeps everything
  its runs leave, keyed by the project's path — a worktree's by its own — and
  holding the registry's record of it (RFC-074). The project's own
  `.brainyard` when there is no home. Not created."
  [config]
  (let [p (project-of config)]
    (if-let [d (projects/project-user-dir (projects/projects-root) p)]
      (io/file d)
      (io/file p ".brainyard"))))

(defn- home-dir
  "`<project-home>/<kind>`: the project's folder of `kind` in the person's
  home; the legacy folder when there is no home."
  [config kind]
  (if (projects/projects-root)
    (io/file (project-home config) kind)
    (legacy-dir config kind)))

(declare migrate-once! mark-project!)

(defn state-dir
  "Where the project keeps what its sessions leave of `kind` —
  `\"sessions\"`, `\"transcripts\"` (RFC-014), `\"tasks\"` (RFC-019): the one
  root every such path is built from (byj-7sp.2), the project's folder in the
  registry since RFC-016's second revision (byj-84c.1):
  `<home>/.brainyard/projects/<project-slug>/<kind>/`. The project's legacy
  folders are moved here the first time it is touched (`migrate-once!`), and
  its folder holds its record (`mark-project!`)."
  [config kind]
  (migrate-once! config)
  (mark-project! config)
  (home-dir config kind))

(defn sessions-dir [config] (state-dir config "sessions"))

(defn session-dir
  "Session `id`'s folder: the home's, unless only the legacy folder has it — a
  session a live process of an older byj still holds, left there until it is
  free (`migrate!`)."
  [config id]
  (let [h (io/file (sessions-dir config) (str id))
        old (io/file (legacy-dir config "sessions") (str id))]
    (if (or (.exists h) (not (.exists old))) h old)))

(defn session-env-dir
  "Where the project keeps its sessions' own `.env` files (byj-tbku):
  `<project-home>/sessions.env/`, beside its sessions' folders and not in
  them, so nothing that copies, shares or exports a session's folder carries
  one. Not created."
  [config]
  (home-dir config "sessions.env"))

(defn session-env-file
  "Session `id`'s own `.env`, the last of its environment's files
  (`env-files`, RFC-013): `<project-home>/sessions.env/<id>/.env`, its
  `.secrets.env` beside it. Not created."
  [config id]
  (io/file (session-env-dir config) (str id) ".env"))

(defn env-parent-file
  "Where a forked session `id` names the session it was forked from, whose
  environment files it reads below its own rather than a copy of them
  (byj-o2mg): `<project-home>/sessions.env/<id>/parent`."
  [config id]
  (io/file (session-env-dir config) (str id) "parent"))

(defn- env-parent [config id]
  (let [f (env-parent-file config id)]
    (when (.isFile f)
      (let [p (str/trim (slurp f))] (when (re-matches #"[A-Za-z0-9_-]+" p) p)))))

(defn session-env-chain
  "Session `id`'s environment files, lowest first: the `.env` of each session
  it was forked from, oldest first, then its own (`env-files/snapshot` reads
  each one's `.secrets.env` beside it). A parent is followed in this project
  only, and no further than 20, nor round a loop."
  [config id]
  (loop [chain (list (session-env-file config id)) seen #{(str id)} at (str id)]
    (let [p (env-parent config at)]
      (if (and p (not (seen p)) (< (count chain) 21))
        (recur (conj chain (session-env-file config p)) (conj seen p) p)
        (vec chain)))))

(defn session-dirs
  "Every session folder of the project: the home's, then the legacy folder's
  that the home has not — what listing reads, so a session still left in the
  old place is listed until it moves."
  [config]
  (let [home (sessions-dir config)
        old (legacy-dir config "sessions")
        hs (filter #(.isDirectory ^java.io.File %) (or (when (.isDirectory home) (.listFiles home)) []))
        seen (set (map #(.getName ^java.io.File %) hs))
        os (filter #(and (.isDirectory ^java.io.File %) (not (seen (.getName ^java.io.File %))))
                   (or (when (and (.isDirectory old) (not= (.getCanonicalPath old) (.getCanonicalPath home))) (.listFiles old)) []))]
    (vec (concat hs os))))

(defn session-file [config id] (io/file (session-dir config id) "session.edn"))

(defn lock-file [config id] (io/file (session-dir config id) "lock.edn"))

(defn own-folders
  "The names of the project folders in the home a tool of `config`'s project
  may reach (RFC-016's revision, byj-7sp.6): its own, and — for a
  repository's main checkout — each of its worktrees'. A worktree's reaches
  its own only."
  [config]
  (let [p (project-of config)
        wts (try (worktree/dirs p) (catch Throwable _ [p]))]
    (set (map projects/project-slug (if (= p (first wts)) wts [p])))))

(defn location
  "Where session `id` of the project is kept: `{:session-id :dir :project-dir
  :exists}`, `:exists` whether its directory is there. What a program built on
  byj reads instead of building `.brainyard/sessions/<id>` itself, so the
  place can change under it (byj-7sp.1, RFC-016's revision)."
  [config id]
  (let [d (session-dir config id)]
    {:session-id (str id)
     :dir (.getCanonicalPath d)
     :project-dir (project-of config)
     :exists (.isDirectory d)}))

;; --- pid and liveness -------------------------------------------------------------

(defn- sh [& cmd]
  (try (apply fx/sh {:out :string :err :string} cmd) (catch Throwable _ {:exit 1})))

(defonce ^:private this-pid
  ;; the answer, once there is one: a pid does not change while the process
  ;; runs, and a shell started from a process this size cost 38-121 ms — every
  ;; lock, claim and channel asked again, a session started from the list
  ;; twice on the render loop's thread (byj-2kp3)
  (atom nil))

(defn own-pid
  "This process's pid. jolt has no `ProcessHandle`, so ask the shell — once,
  kept; a shell that fails is asked again next time."
  []
  (or @this-pid
      (let [r (sh "sh" "-c" "echo $PPID")]
        (when (zero? (:exit r))
          (reset! this-pid (str/trim (str (:out r))))))))

(defn alive?
  "Is `pid` a live process? `kill -0` succeeds for a process we may signal, and
  fails with EPERM for one owned by another user — which is a live process, not
  a stale lock. Only \"no such process\" means gone — and a zombie: a process
  that has ended but that its parent has not yet waited for still answers
  `kill -0`, so a session whose headless byj ended that way was held for good
  (byj-974 — run #5's stage, read only in the workbench). A zombie its
  parent reaps between the `kill -0` and the `ps` leaves `ps` saying
  nothing, which once read as not a zombie, so alive: a team member gone
  with its leader listed live again (byj-mzwd). So `ps` saying nothing asks
  `kill -0` once more — gone by then is gone; still there, `ps` could not
  say, and the answer stands."
  [pid]
  (boolean
   (when pid
     (let [signalled? #(let [r (sh "kill" "-0" (str pid))]
                         (or (zero? (:exit r))
                             (str/includes? (str/lower-case (str (:err r))) "not permitted")))]
       (and (signalled?)
            (let [stat (str/trim (str (:out (sh "ps" "-o" "stat=" "-p" (str pid)))))]
              (cond (str/starts-with? stat "Z") false
                    (str/blank? stat) (signalled?)
                    :else true)))))))

(defn- parse-etime
  "`ps -o etime=` ([[dd-]hh:]mm:ss) as seconds, or nil."
  [s]
  (let [s (str/trim (str s))
        [d more] (if (str/includes? s "-") (str/split s #"-" 2) [nil s])
        parts (mapv parse-long (str/split (str more) #":"))]
    (when (and (seq parts) (<= (count parts) 3) (every? some? parts))
      (+ (* 86400 (or (some-> d parse-long) 0)) (reduce (fn [a x] (+ (* a 60) x)) 0 parts)))))

(defn- process-info
  "`{:elapsed seconds :command string}` of `pid` from `ps`, each nil when ps
  cannot say."
  [pid]
  (let [out (str/trim (str (:out (sh "ps" "-o" "etime=,command=" "-p" (str pid)))))
        [et cmd] (str/split out #"\s+" 2)]
    {:elapsed (when-not (str/blank? et) (parse-etime et))
     :command (when-not (str/blank? cmd) cmd)}))

(def ^:private lock-start-slack-ms
  "`ps` gives a start only to the second, and a lock is written just after its
  process starts."
  5000)

(defn held-by?
  "Does the live process `pid` hold a lock taken at `at` (ms)? A pid alive is
  not enough: the system gives a dead byj's pid to another program, which kept
  the session held for good (byj-kwl3). The holder is a byj, started before the
  lock was taken; what `ps` cannot say stands as alive."
  [pid at]
  (boolean
   (and pid (alive? pid)
        (let [{:keys [elapsed]} (process-info pid)]
          (or (nil? at) (nil? elapsed)
              (<= (- (System/currentTimeMillis) (* 1000 elapsed)) (+ at lock-start-slack-ms)))))))

;; --- reading and writing ----------------------------------------------------------

(defn- write-edn!
  "Write atomically: a sibling temp file, then a rename. A crash leaves the
  previous snapshot intact. A rename that fails throws, naming both files:
  its result went unread once, and `save!` reported a snapshot it had not
  written (byj-ku1.1). The temp file's name is its own — it was the
  millisecond, which two writes of one file can share."
  [^java.io.File f data]
  (.mkdirs (.getParentFile f))
  (let [tmp (io/file (.getParentFile f) (str (.getName f) "." (random-uuid) ".tmp"))]
    (try
      (spit tmp (with-out-str (clojure.pprint/pprint data)))
      (when-not (.renameTo tmp f)
        (throw (ex-info (str "could not replace " f " with " tmp) {:file (str f) :tmp (str tmp)})))
      (finally (when (.exists tmp) (.delete tmp))))))

(def snapshot-schema
  "What a session.edn holds, as `save!` writes it (byj-gly.204). What every
  version-1 snapshot has is required; what was added since — the transcript,
  the title, the build, the model — is optional, and typed when it is there,
  so an older snapshot still resumes and a damaged one says where."
  [:map
   [:schema-version :int]
   [:id :string]
   [:turn-count :int]
   [:previous-turns [:vector [:map
                              [:question [:maybe :string]]
                              [:answer [:maybe :string]]
                              [:terminated-by {:optional true} [:maybe :keyword]]
                              [:tool-trail {:optional true} [:vector :string]]
                              ;; the turn it was, since RFC-069; a /compact
                              ;; summary has :compacted, the last turn it covers
                              [:turn {:optional true} :int]]]]
   [:created-at {:optional true} :int]
   [:updated-at {:optional true} :int]
   [:working-dir {:optional true} [:maybe :string]]
   [:project-dir {:optional true} [:maybe :string]]
   [:usage {:optional true} [:maybe :map]]
   [:last-question {:optional true} [:maybe :string]]
   ;; the last question no other session put in (byj-6psj.14)
   [:last-own-question {:optional true} [:maybe :string]]
   [:transcript {:optional true} [:vector [:tuple :keyword :any]]]
   [:conversation-title {:optional true} [:maybe :string]]
   [:brainyard-version {:optional true} [:maybe :string]]
   [:model {:optional true} [:maybe :string]]
   ;; the level /effort set for this session alone, a name or "auto" (byj-zyuf)
   [:effort {:optional true} [:maybe :string]]
   [:next-user-prompt {:optional true} [:maybe :string]]
   ;; each turn's recap, by its number, the last `recaps-kept`: a client
   ;; loading the session shows them under their turns (byj-s5h)
   [:recaps {:optional true} [:maybe [:map-of :int [:map [:recap [:maybe :string]] [:next-step {:optional true} [:maybe :string]]]]]]
   ;; the session this one was forked from (byj-g5n.12), and the turn it
   ;; was cut before when it was (RFC-069)
   [:forked-from {:optional true} [:maybe :string]]
   ;; the session that leads this one, a team member or a workflow stage
   ;; started with --leader (RFC-032, byj-cm4.13)
   [:leader {:optional true} [:maybe :string]]
   [:forked-before-turn {:optional true} [:maybe :int]]])

(declare read-session)

(defn resume-working-dir
  "Where session `id`, resumed in the project `config` names, goes on working
  (byj-cm4.12): the `:working-dir` its snapshot keeps, when it is the project's
  session, that folder is still there and is not the project's own — a
  workflow stage or a team member, kept under the project, that worked in a
  worktree of it. nil keeps the folder the resume was given. Resumed with the
  project as its working dir, such a session was saved so, and its tools went
  on in the main checkout."
  [config id]
  (let [snap (read-session config id)
        wd (:working-dir snap)
        pd (config/canonical-dir (:project-dir config))]
    (when (and (not (:problem snap)) (string? wd) (not (str/blank? wd))
               (.isDirectory (io/file wd))
               (= (config/canonical-dir (:project-dir snap)) pd)
               (not= (config/canonical-dir wd) pd))
      wd)))

(defn read-session
  "A snapshot, or `{:problem …}` — never throws. An unreadable file is left on
  disk: it is the only copy of whatever went wrong. A readable one that is not
  a snapshot's shape is a problem too, named: resuming it would fail somewhere
  later, further from the cause."
  [config id]
  (let [f (session-file config id)]
    (cond
      (not (.isFile f)) {:problem (str "no session " id)}
      :else
      (let [m (try (edn/read-string (slurp f)) (catch Throwable e {::unreadable (ex-message e)}))]
        (cond
          (::unreadable m) {:problem (str (.getPath f) ": unreadable EDN — " (::unreadable m))}
          (not (map? m)) {:problem (str (.getPath f) ": expected a map")}
          (not= schema-version (:schema-version m))
          {:problem (str (.getPath f) ": snapshot version " (:schema-version m)
                         ", this build writes " schema-version)}
          :else (if-let [ps (schema/explain-problems snapshot-schema m)]
                  {:problem (str (.getPath f) ": not a session snapshot — " (str/join "; " ps))}
                  m))))))

(defn set-aside!
  "Session `id`'s snapshot, one `read-session` found a problem in, renamed
  beside itself, so that the session starting fresh under its id does not write
  over the only copy (byj-1v78.96): the new file's path, or nil when there was
  none or it could not be moved."
  [config id]
  (let [f (session-file config id)
        to (io/file (.getParentFile f) (str "session.edn.unread-" (System/currentTimeMillis)))]
    (when (and (.isFile f) (.renameTo f to)) (.getPath to))))

(def transcript-entries
  "How much of the session's own transcript a snapshot keeps, newest last: what
  a resumed front end puts back on the screen. A screenful and then some — the
  full-screen renderer keeps 500 — and not the whole window `/capture` has,
  since the snapshot is rewritten after every turn and an entry can be a whole
  answer."
  500)

(def recaps-kept
  "How many turns' recaps a snapshot keeps, the newest: a recap is a few
  lines, and a long session's oldest are what a client scrolls past."
  200)

(defn- kept-recaps [recaps]
  (when (seq recaps)
    (into (sorted-map) (take-last recaps-kept (sort-by key recaps)))))

(defn save!
  "Write the session's snapshot. Returns the file, or nil when it could not be
  written — persistence must never take a session down with it. `on-error`,
  when given, is handed what stopped it, so the report can say why."
  [config id {:keys [turn-count usage previous-turns question transcript conversation-title model effort last-result recaps injected-by]}
   & [{:keys [on-error]}]]
  (try
    (let [f (session-file config id)
          existing (when (.isFile f) (try (edn/read-string (slurp f)) (catch Throwable _ nil)))]
      (write-edn! f {:schema-version schema-version
                     :id (str id)
                     :created-at (or (:created-at existing) (System/currentTimeMillis))
                     :updated-at (System/currentTimeMillis)
                     ;; absolute, so a resume from another directory restores
                     ;; the session that was saved rather than one like it
                     :working-dir (config/canonical-dir (:working-dir config))
                     :project-dir (config/canonical-dir (:project-dir config))
                     :turn-count (or turn-count 0)
                     :usage usage
                     ;; the session's memory has no :question of its own:
                     ;; its last question is its last turn's (byj-gly.178)
                     :last-question (or question (:question (peek (vec previous-turns))))
                     ;; and the last one no other session put in over its
                     ;; channel (a team member's report, session$send's turn):
                     ;; what names the conversation in a client's list until
                     ;; a recap does, so a report does not rename its leader
                     ;; (byj-6psj.14)
                     :last-own-question (if (:session injected-by)
                                          (:last-own-question existing)
                                          (or question (:question (peek (vec previous-turns)))))
                     :previous-turns (vec previous-turns)
                     ;; what was said, so a resume can say it again (RFC-016)
                     :transcript (vec (take-last transcript-entries transcript))
                     ;; the name the last recap gave it, so a resume is named too
                     :conversation-title conversation-title
                     ;; which build wrote it (RFC-029)
                     :brainyard-version (version/version)
                     ;; the model `/model` switched to, as its label, so a
                     ;; resume asks the same one — brainyard's save-meta! of
                     ;; :model and :provider on a switch. nil: the run's own
                     :model model
                     ;; the level /effort set for this session alone, so a
                     ;; resume asks it again (byj-zyuf). nil: the config's
                     :effort effort
                     ;; what the model thought would be asked next, so a
                     ;; resume offers it again (byj-gly.280.4) — the last
                     ;; turn's; a save with no turn since the resume keeps
                     ;; the one it resumed with
                     :next-user-prompt (if last-result
                                         (not-empty (str/trim (str (:next-user-prompt last-result))))
                                         (:next-user-prompt existing))
                     ;; each turn's recap (byj-s5h)
                     :recaps (kept-recaps recaps)
                     ;; kept across saves: where a fork came from
                     :forked-from (:forked-from existing)
                     ;; and the session that leads it, a member's (byj-cm4.13):
                     ;; kept when it is opened again with no leader
                     :leader (or (not-empty (str (:session-leader config))) (:leader existing))
                     :forked-before-turn (:forked-before-turn existing)})
      ;; the folder this made has its record from the first save on
      (mark-project! config)
      f)
    (catch Throwable e
      (when on-error (try (on-error e) (catch Throwable _ nil)))
      nil)))

(defn numbered
  "`previous-turns` with the turn each one was, newest last ending at turn
  `n`: its own `:turn` (RFC-069), a /compact summary's `:compacted`, or for
  an entry saved before either, counted back from the newest."
  [previous-turns n]
  (let [v (vec previous-turns) c (count v)]
    (vec (map-indexed (fn [i e] [(or (:turn e) (:compacted e) (- n (- c 1 i))) e]) v))))

(defn cut-before
  "A snapshot `snap` as it stood before turn `k` began: its history and its
  transcript without turn `k` and after, `:turn-count` k−1 — or `{:problem}`
  when `k` is not one of its turns or falls inside a /compact summary."
  [snap k]
  (let [n (:turn-count snap 0)
        turns (numbered (:previous-turns snap) n)
        compacted (some (fn [[t e]] (when (:compacted e) t)) turns)]
    (cond
      (not (<= 1 k n)) {:problem (str "the session has turns 1–" n ", not " k)}
      (and compacted (<= k compacted)) {:problem (str "turn " k " is inside the summary /compact made of turns 1–" compacted)}
      :else
      (let [kept (vec (for [[t e] turns :when (< t k)] e))
            tr (vec (:transcript snap))
            ;; a turn's transcript starts with its question, [:you …]: the
            ;; newest is turn n, so turn k's is the (n−k+1)th from the end;
            ;; one the window has let go means all of it came after
            yous (keep-indexed (fn [i [kind]] (when (= :you kind) i)) tr)
            back (- n k -1)
            cut (if (>= (count yous) back) (nth (vec yous) (- (count yous) back)) 0)]
        (assoc snap
               :previous-turns kept
               :transcript (subvec tr 0 cut)
               :turn-count (dec k)
               :last-question (:question (peek kept))
               :next-user-prompt nil
               :recaps (not-empty (into (sorted-map) (filter #(< (key %) k)) (:recaps snap))))))))

(defn fork!
  "A new session `new-id` that starts where `from-id` stands — or stood
  before turn `before-turn` began (`cut-before`, RFC-069): its snapshot,
  copied, with `:forked-from` naming it and times of its own (byj-g5n.12,
  RFC-053), and its parent's environment named, read below its own and
  never copied (byj-o2mg). Nothing else is copied — not its lock, channel, trajectory or
  transcripts — and `from-id` is not touched, so the two go on apart, each
  resumable. `into`, another project's config, writes the new session
  there — a worktree's (byj-8yt) — rather than beside `from-id`. Returns
  the new snapshot's file, or `{:problem …}`: the snapshot unreadable, the
  turn not one to cut before, or `new-id` already a session."
  [config from-id new-id & [{:keys [before-turn into]}]]
  (let [snap (read-session config from-id)
        snap (if (and before-turn (not (:problem snap))) (cut-before snap before-turn) snap)
        to (or into config)]
    (cond
      (:problem snap) snap
      (.exists (session-dir to new-id)) {:problem (str "session " new-id " already exists")}
      :else (let [now (System/currentTimeMillis)
                  f (session-file to new-id)]
              (try (write-edn! f (cond-> (assoc snap :id (str new-id) :forked-from (str from-id) :created-at now :updated-at now)
                                   before-turn (assoc :forked-before-turn before-turn)))
                   ;; its parent's environment is read, never copied: the
                   ;; fork names it, in the same project only (byj-o2mg)
                   (when (= (project-of to) (project-of config))
                     (when (.isDirectory (.getParentFile (session-env-file config from-id)))
                       (let [p (env-parent-file to new-id)]
                         (io/make-parents p)
                         (spit p (str from-id "\n")))))
                   f
                   (catch Throwable e {:problem (str "could not write the fork: " (ex-message e))}))))))

(defn members-of
  "The sessions of the project whose snapshot names `leader` as their leader
  (a team member, a served member: byj-cm4.13), for deleting a leader with
  them (byj-a9d)."
  [config leader]
  (->> (session-dirs config)
       (keep (fn [d] (let [m (read-session config (.getName d))]
                       (when (and (not (:problem m)) (= (str leader) (str (:leader m)))) (.getName d)))))
       vec))

(defn- meta-of
  "Session `id`'s `meta.edn` (its channel's, RFC-031), or {}."
  [config id]
  (let [f (io/file (session-dir config id) "meta.edn")]
    (or (when (.isFile f) (try (let [m (edn/read-string (slurp f))] (when (map? m) m)) (catch Throwable _ nil))) {})))

(defn deleted-at
  "When session `id` was deleted softly (byj-djq), or nil: kept, out of every
  list, until it is undeleted or removed."
  [config id]
  (let [m (meta-of config id)]
    (when (true? (:deleted m)) (or (:deleted-at m) ""))))

(def name-chars
  "How long a session's name may be (byj-cbu5): a row of a list, not a text."
  80)

(defn clean-name
  "`s` as a session's name (byj-cbu5): trimmed, each run of whitespace one
  space, at most `name-chars` characters; nil when nothing is left."
  [s]
  (let [n (str/replace (str/trim (str s)) #"\s+" " ")]
    (when-not (str/blank? n)
      (subs n 0 (min name-chars (count n))))))

(defn session-name
  "Session `id`'s name (byj-cbu5), kept in its `meta.edn`: the first title its
  recap gave it, or what a person renamed it; nil while it has none. Unlike
  `:conversation-title`, which each recap rewrites as the conversation moves
  on, it changes only when a person renames it."
  [config id]
  (clean-name (:name (meta-of config id))))

(defn summaries
  "Every session under the project, newest first: what `--resume` lists. One
  deleted softly (byj-djq) is left out, but with `{:deleted? true}`, which
  gives it too, its `:deleted-at` said. Each has its `:name` (byj-cbu5) when
  it was given one."
  ([config] (summaries config nil))
  ([config {:keys [deleted?]}]
   (->> (session-dirs config)
        (keep (fn [d]
                (let [id (.getName d)
                      meta (meta-of config id)
                      gone (when (true? (:deleted meta)) (or (:deleted-at meta) ""))
                      m (when (or deleted? (nil? gone)) (read-session config id))
                      nm (clean-name (:name meta))]
                  (cond
                    (nil? m) nil
                    (:problem m) {:id id :problem (:problem m)}
                    :else (cond-> (-> (select-keys m [:id :updated-at :created-at :turn-count :usage :last-question
                                                      :last-own-question :conversation-title :model :working-dir :leader])
                                      ;; a snapshot written before :last-question was kept
                                      (update :last-question #(or % (:question (peek (vec (:previous-turns m)))))))
                            nm (assoc :name nm)
                            gone (assoc :deleted-at gone))))))
        (sort-by #(or (:updated-at %) 0) >)
        vec)))

(defn last-run-file
  "Where a full-screen run records the set it has open (byj-gly.178)."
  [config]
  (io/file (sessions-dir config) "last-run.edn"))

(defn write-last-run!
  "Record the sessions a full-screen run has open, in order, and the one in
  front — what `--resume-run` brings back."
  [config {:keys [sessions front]}]
  ;; called on every change of the open sessions, from the screen's own
  ;; thread: a run it could not record is one --resume-run does not bring
  ;; back, never a reason to take the screen down
  (try (write-edn! (last-run-file config) {:sessions (vec sessions) :front front :at (System/currentTimeMillis)})
       (catch Throwable _ nil)))

(defn read-last-run
  "The set the last full-screen run had open, `{:sessions [id …] :front id
  :at}`, keeping only sessions still saved; nil when there is none."
  [config]
  (let [f (last-run-file config)
        m (when (.isFile f) (try (edn/read-string (slurp f)) (catch Throwable _ nil)))
        kept (vec (filter #(.isFile (io/file (session-dir config %) "session.edn")) (:sessions m)))]
    (when (seq kept)
      (assoc m :sessions kept :front (if (some #{(:front m)} kept) (:front m) (first kept))))))

(defn latest-id
  "The most recently updated session, or nil."
  [config]
  ;; one that never ran a turn has nothing to bring back (byj-y6a)
  (:id (first (remove #(or (:problem %) (zero? (or (:turn-count %) 0))) (summaries config)))))

;; --- locking ----------------------------------------------------------------------

(defn- held-dir?
  "Does a live process other than this one hold the session in folder `d`?"
  [^java.io.File d]
  (let [f (io/file d "lock.edn")]
    (when (.isFile f)
      (let [{:keys [pid at]} (try (edn/read-string (slurp f)) (catch Throwable _ nil))]
        (boolean (and pid (not= (str pid) (own-pid)) (held-by? pid at)))))))

(defn- move!
  "`from` renamed to `to`, or moved by `mv` across file systems. true when done."
  [^java.io.File from ^java.io.File to]
  (.mkdirs (.getParentFile to))
  (or (.renameTo from to)
      (= 0 (:exit (sh "mv" (.getPath from) (.getPath to))))))

(defn migrate!
  "The project's legacy folders (`<project>/.brainyard/sessions|transcripts|tasks`)
  moved into its folders in the home (RFC-016's revision, byj-7sp.4): each
  entry the home has not, but a session another live process holds — an older
  byj's, which still writes there — and the folder removed once empty.
  `{:moved n :left [names]}`."
  [config]
  (let [r (atom {:moved 0 :left []})]
    (doseq [kind kinds
            :let [src (legacy-dir config kind)
                  dst (home-dir config kind)]
            :when (and (.isDirectory src) (not= (.getCanonicalPath src) (.getCanonicalPath dst)))]
      (doseq [^java.io.File e (or (.listFiles src) [])
              :let [to (io/file dst (.getName e))]]
        (if (or (.exists to) (and (= "sessions" kind) (.isDirectory e) (held-dir? e)))
          (swap! r update :left conj (str kind "/" (.getName e)))
          (if (move! e to)
            (swap! r update :moved inc)
            (swap! r update :left conj (str kind "/" (.getName e))))))
      (when (empty? (.listFiles src)) (.delete src)))
    (when (pos? (:moved @r)) (mark-project! config))
    @r))

(defonce ^:private migrated
  ;; project path -> what its legacy folders looked like when last moved from
  (atom {}))

(defn auto-migrate?
  "Is a project's legacy folder moved on its own the first time it is touched?
  Only into the person's own home: never into a home a property or
  `BY_PROJECTS_HOME` gave — a test run's — which would carry the sessions of
  a real project a test touched (this repository's own, its git root) into a
  home the next run empties. `migrate!`, called by name, moves anywhere."
  []
  (boolean (and (System/getenv "HOME")
                (empty? (System/getProperty "brainyard.projects-home"))
                (empty? (System/getenv "BY_PROJECTS_HOME")))))

(def ^:private migration-failed
  "Project → when its last migration failed: one is tried again a minute
  later at the soonest, not on every path asked for meanwhile."
  (atom {}))

(defn- migrate-once!
  "`migrate!` the project when its legacy folders are there and have changed
  since this process last moved from them: a stat per kind, and a move only
  the first time a project is touched (or when an older byj added to them);
  only where `auto-migrate?` says so.

  A migration is stamped done only once it is: it was stamped before it ran,
  and one that threw was never tried again in the process and said nothing
  (byj-ku1.4). A failure is written to the project's event log as
  `:session/migration-failed` and tried again a minute later."
  [config]
  (let [stamp (vec (for [k kinds :let [d (legacy-dir config k)]] (when (.isDirectory d) (.lastModified d))))
        p (project-of config)
        now (System/currentTimeMillis)]
    (when (and (some some? stamp) (auto-migrate?) (not= stamp (get @migrated p))
               (< (+ (get @migration-failed p 0) 60000) now))
      (try (migrate! config)
           (swap! migrated assoc p stamp)
           (swap! migration-failed dissoc p)
           (catch Throwable e
             (swap! migration-failed assoc p now)
             (when-let [f (eventlog/log-file config)]
               ;; persist has no bus: the event goes through the one door to
               ;; a handler that is the event log's line
               (events/emit! (fn [event data]
                               (try (io/make-parents f)
                                    (spit f (str (pr-str (eventlog/record {} event data)) "\n") :append true)
                                    (catch Throwable _ nil)))
                             :session/migration-failed {:project (str p) :error (ex-message e)})))))))

(defn- mark-project!
  "The project's folder holds its record once the folder is there — one
  folder, one record (RFC-016's second revision, S5): the registry's, written
  `:listed? false` when the project was never registered (a loop check, an
  evaluation, a loop evaluation's clone), so a folder whose project is gone
  can be told and the list leaves it out (`projects/ensure-record!`)."
  [config]
  (let [d (project-home config)]
    (when (and (projects/projects-root) (.isDirectory d))
      (projects/ensure-record! (projects/projects-root) (project-of config)))))

(defn holder
  "The live process holding `id`, or nil. A lock whose pid is gone is stale and
  ignored — brainyard treats an unknown owner as alive; here a dead pid is
  positive evidence the session is free."
  [config id]
  (let [f (lock-file config id)]
    (when (.isFile f)
      (let [{:keys [pid at]} (try (edn/read-string (slurp f)) (catch Throwable _ nil))]
        (when (and pid (not= (str pid) (own-pid)) (held-by? pid at))
          pid)))))

(def ^:private lock-write-grace-ms
  "How long a lock file that does not parse is taken to be one being written —
  created, its content not yet in — and so held."
  5000)

(defn- read-lock [^java.io.File f]
  (try (let [m (edn/read-string (slurp f))] (when (map? m) m)) (catch Throwable _ nil)))

(defn lock!
  "Claim `id` for this process (or for `pid`, which a test names). Returns
  true, or false when another live process holds it.

  The claim is the lock file's exclusive create, so of two processes that
  find the session free only one takes it: checking `holder` and then
  writing let both (byj-ku1.2). A file that is there is the holder's: ours
  (taken again), a live process's (false), or stale — a dead pid's, or one
  that has not parsed for `lock-write-grace-ms` — which is moved aside and
  the create tried again. The move is a rename to a name of our own, and
  what it moved is read back: a lock another process took in between is put
  back, not lost."
  ([config id] (lock! config id (own-pid)))
  ([config id pid]
   (let [f (lock-file config id)
         claim! (fn [] (write-edn! f {:pid pid :at (System/currentTimeMillis)})
                  (mark-project! config)
                  true)]
     (io/make-parents f)
     (loop [tries 0]
       (if (.createNewFile f)
         (claim!)
         (let [m (read-lock f)]
           (cond
             (and m (= (str (:pid m)) (str pid))) (claim!)
             (and m (:pid m) (held-by? (:pid m) (:at m))) false
             (and (nil? m) (< (- (System/currentTimeMillis) (.lastModified f)) lock-write-grace-ms)) false
             (>= tries 2) false
             :else
             (let [aside (io/file (.getParentFile f) (str "lock." (random-uuid) ".stale"))]
               (when (.renameTo f aside)
                 (let [moved (read-lock aside)]
                   (if (= moved m)
                     (.delete aside)
                     ;; not the stale lock we judged: someone took it meanwhile
                     (do (when (.createNewFile f) (spit f (slurp aside)))
                         (.delete aside)))))
               (recur (inc tries))))))))))

(defn unlock!
  "Release the lock if it is ours. A clean exit leaves no lock file."
  [config id]
  (let [f (lock-file config id)]
    (when (.isFile f)
      (let [{:keys [pid]} (try (edn/read-string (slurp f)) (catch Throwable _ nil))]
        (when (= (str pid) (own-pid)) (.delete f))))))

;; --- notes for a session's next turn (RFC-069, byj-gly.488) ----------------------

(defn notes-file [config id] (io/file (session-dir config id) "notes.edn"))

(defn note!
  "Leave `line` for session `id`'s next turn, which `take-notes!` hands it
  whether the session is live in another process or resumed later: what
  was done to its work tree from outside it (`byj turns rewind`, a `/fork`
  that put the files back). Only for a session there is: saved, or held by
  a live process. True when left.

  Each note is one line appended to `notes.edn`, its string as EDN: notes
  come from other processes, and a read, a conj and a write of the whole
  file lost one of two notes left at once (byj-ku1.3). An append of a line
  this short is one write, which no other append splits."
  [config id line]
  (when (or (.isFile (session-file config id)) (.isFile (lock-file config id)))
    (let [f (notes-file config id)]
      ;; nil, not true, when it could not be written: the note was not left
      (try (io/make-parents f)
           (spit f (str (pr-str (str line)) "\n") :append true)
           true
           (catch Throwable _ nil)))))

(defn- read-notes
  "The notes in a notes file's text, and whether any of it did not read: a
  line per note, or — written by a byj before byj-ku1.3 — one vector."
  [text]
  (let [t (str/trim (str text))]
    (if (str/starts-with? t "[")
      (let [v (try (edn/read-string t) (catch Throwable _ nil))]
        (if (vector? v) [(filterv string? v) false] [[] true]))
      (let [read (for [l (str/split-lines t) :when (not (str/blank? l))]
                   (try (let [x (edn/read-string l)] (if (string? x) x ::bad)) (catch Throwable _ ::bad)))]
        [(filterv string? read) (boolean (some #{::bad} read))]))))

(defn take-notes!
  "Session `id`'s notes, oldest first, and none left behind. The file is
  moved aside before it is read, so a note left meanwhile starts a file of
  its own for the turn after. A file that does not all read is kept, beside
  the session as `notes.<time>.bad`, rather than deleted with what it held;
  the notes that did read are handed on."
  [config id]
  (let [f (notes-file config id)
        taking (io/file (.getParentFile f) (str "notes." (random-uuid) ".taking"))]
    (when (and (.isFile f) (.renameTo f taking))
      (let [[notes bad?] (read-notes (slurp taking))]
        (if bad?
          (.renameTo taking (io/file (.getParentFile f) (str "notes." (System/currentTimeMillis) ".bad")))
          (.delete taking))
        (not-empty notes)))))

;; --- pruning --------------------------------------------------------------------

(defn transcripts-dir [config] (state-dir config "transcripts"))

(defn- delete-tree!
  "Delete `dir`, but only when it is a direct child of `root` — brainyard's
  pruner deletes by path and its own guard is the only thing between a bad id
  and someone's project."
  [^java.io.File root ^java.io.File dir]
  (let [root-path (.getCanonicalPath root)
        dir-path (.getCanonicalPath dir)]
    (when (and (.isDirectory dir)
               (= root-path (some-> (.getParentFile dir) .getCanonicalPath))
               (not= root-path dir-path))
      (doseq [f (reverse (file-seq dir))] (.delete f))
      true)))


(defn- env-referenced
  "The ids whose environment another session's folder names as its parent
  (`env-parent-file`): kept while that one reads it (byj-o2mg)."
  [config]
  (let [root (session-env-dir config)]
    (set (for [^java.io.File d (when (.isDirectory root) (.listFiles root))
               :when (.isDirectory d)
               :let [p (env-parent config (.getName d))]
               :when p]
           p))))

(defn- prune-session-envs!
  "The sessions' own environment folders whose session is gone (deleted,
  pruned, never saved) and which no fork still reads: removed, until none
  is left that only a removed one named. The ids."
  [config]
  (let [root (session-env-dir config)]
    (loop [removed []]
      (let [refs (env-referenced config)
            now (vec (for [^java.io.File d (when (.isDirectory root) (.listFiles root))
                           :let [id (.getName d)]
                           :when (and (.isDirectory d) (not (.exists (session-dir config id)))
                                      (not (refs id))
                                      (delete-tree! root d))]
                       id))]
        (if (seq now) (recur (into removed now)) removed)))))

(defn- delete-session-env!
  "Session `id`'s environment folder removed with it (byj-tbku) — kept while
  a fork reads it, and removed by a later prune once none does (byj-o2mg) —
  and what only it kept."
  [config id]
  (let [root (session-env-dir config)
        parent (env-parent config id)]
    (when (and (not ((env-referenced config) (str id)))
               (delete-tree! root (io/file root (str id)))
               parent
               (not (.exists (session-dir config parent))))
      (recur config parent))))
(defn resumable?
  "Does this directory hold a session someone could continue? A `session.edn`
  is what `--resume` reads; a directory without one is the record of a run that
  ended, not a conversation waiting to go on."
  [dir]
  (.isFile (io/file dir "session.edn")))

(defn- prunable
  "Directories under `root` that may go: not the current session, not held by a
  live process, older than the TTL, and outside the most recent `keep`.
  Age comes from the snapshot when there is one, else the directory's mtime.

  `:unresumable-keep` adds a second, smaller budget for directories with no
  `session.edn` — the record a one-shot `ask` leaves (RFC-025). Those are
  bounded by COUNT ALONE, with no TTL, because the TTL is the thing that lets
  them pile up: nothing younger than 14 days is ever pruned, so a busy day
  leaves a directory per turn and `:keep-sessions` never bites (`byj-gly.89`).

  Counting a resumable session the same way would be a worse bug than the one
  it fixes — a session from yesterday deleted because twenty newer asks
  happened — which is why the two are budgeted apart rather than together."
  [config root {:keys [keep ttl-days unresumable-keep]}]
  (let [now (System/currentTimeMillis)
        ttl-ms (* ttl-days 24 60 60 1000)
        dirs (->> (when (.isDirectory root) (.listFiles root))
                  (filter #(.isDirectory %))
                  (map (fn [d]
                         (let [snap (read-session config (.getName d))]
                           {:dir d :id (.getName d)
                            :at (or (:updated-at snap) (.lastModified d))
                            :resumable? (resumable? d)})))
                  (sort-by :at >))
        recent (set (map :id (take keep dirs)))
        ;; the newest N records of finished runs, counted among themselves
        spare (when unresumable-keep
                (set (map :id (take unresumable-keep (remove :resumable? dirs)))))]
    (for [{:keys [dir id at resumable?]} dirs
          :when (and (not= id (str (:session-id config)))
                     (not (holder config id))
                     (if (and spare (not resumable?))
                       (not (contains? spare id))
                       (and (not (contains? recent id))
                            (> (- now at) ttl-ms))))]
      dir)))

(defn tasks-dir [config] (state-dir config "tasks"))

(declare prune-empty!)

(defn prune-gone!
  "The sessions of every project that is gone — its record's path no longer
  a directory: a worktree removed, a temporary directory deleted — kept
  until `:session-ttl-days` (14), the keep count protecting none of them,
  since nothing will open them in place: each past it, with its transcripts,
  is removed, never one a live process holds (RFC-016's revision, byj-7sp.5).
  A project with none left loses its sessions, transcripts and tasks folders;
  one never registered (`:listed? false`) its whole folder, record and all
  (RFC-016's second revision, S5), and a registered one keeps its record,
  listed missing until a person forgets it (RFC-074). The ids removed."
  [config]
  (if-let [root (projects/projects-root)]
    (let [ttl-ms (* (:session-ttl-days config 14) 24 60 60 1000)
          now (System/currentTimeMillis)
          own (.getCanonicalPath (project-home config))
          at (fn [^java.io.File d]
               (or (:updated-at (try (edn/read-string (slurp (io/file d "session.edn"))) (catch Throwable _ nil)))
                   (.lastModified d)))]
      (vec
       (for [rec (projects/list-projects root {:unlisted? true})
             :when (:missing? rec)
             :let [^java.io.File pd (io/file root (str (:slug rec)))]
             :when (and (.isDirectory pd) (not= own (.getCanonicalPath pd)))
             removed (let [sd (io/file pd "sessions")
                           old (for [^java.io.File d (or (.listFiles sd) [])
                                     :when (and (.isDirectory d) (> (- now (at d)) ttl-ms) (not (held-dir? d)))]
                                 d)
                           gone (vec (for [^java.io.File d old
                                           :when (delete-tree! sd d)]
                                       (do (delete-tree! (io/file pd "transcripts")
                                                         (io/file pd "transcripts" (.getName d)))
                                           (.getName d))))]
                       (when-not (some #(.isDirectory ^java.io.File %) (or (.listFiles sd) []))
                         (if (false? (:listed? rec))
                           (projects/remove-project! root (:slug rec))
                           (doseq [k kinds] (delete-tree! pd (io/file pd k)))))
                       gone)]
         removed)))
    []))

(defn- session-folders [pd]
  (filter #(.isDirectory ^java.io.File %) (or (.listFiles (io/file pd "sessions")) [])))

(defn held-in?
  "Does a live process other than this one hold a session kept in project
  folder `pd`?"
  [pd]
  (boolean (some held-dir? (session-folders pd))))

(defn keeps-folder?
  "Is project folder `pd` kept from a person's `byj project prune` (RFC-016's
  second revision, byj-84c.3): a session in it younger than `ttl-days`, or
  one a live process holds. What the gone-project prune would keep is kept
  from a prune by hand too, until it is past."
  [ttl-days pd]
  (let [ttl-ms (* (or ttl-days 14) 24 60 60 1000)
        now (System/currentTimeMillis)]
    (boolean (some #(or (< (- now (or (:updated-at (try (edn/read-string (slurp (io/file % "session.edn"))) (catch Throwable _ nil)))
                                      (.lastModified ^java.io.File %)))
                           ttl-ms)
                        (held-dir? %))
                   (session-folders pd)))))

(defn session-count
  "How many sessions project folder `pd` keeps."
  [pd]
  (count (session-folders pd)))

(defn rehome!
  "Each session kept in project folder `pd` told its project moved from
  `old` to `new` (S6, `byj project move`): its snapshot's and its
  `meta.edn`'s `:project-dir` and `:working-dir` under `old` rewritten under
  `new`, so a resume opens it there. A file that will not read is left as it
  is. The number of sessions rewritten."
  [pd old new]
  (let [old (str old) new (str new)
        moved (fn [v] (if (and (string? v) (or (= v old) (str/starts-with? v (str old "/"))))
                        (str new (subs v (count old)))
                        v))]
    (count
     (for [d (session-folders pd)
           :let [n (count (for [f ["session.edn" "meta.edn"]
                                :let [file (io/file d f)
                                      m (when (.isFile file) (try (edn/read-string (slurp file)) (catch Throwable _ nil)))]
                                :when (map? m)
                                :let [m2 (reduce (fn [m k] (cond-> m (contains? m k) (update k moved))) m [:project-dir :working-dir])]
                                :when (not= m m2)]
                            (write-edn! file m2)))]
           :when (pos? n)]
       d))))

(defn prune!
  "Remove old session, transcript and task directories. Returns {:removed [ids]}.

  Never removes: this run's own directories, a session another live process
  holds, the most recent `:keep-sessions` (20), or anything newer than
  `:session-ttl-days` (14). brainyard's pruner honours neither the lock nor the
  current session, and runs only when asked; this runs at startup, where the
  cost is one directory listing."
  [config]
  (let [opts {:keep (:keep-sessions config 20) :ttl-days (:session-ttl-days config 14)}
        ;; the sessions root also holds what one-shot runs left behind
        session-opts (assoc opts :unresumable-keep (:keep-ask-records config 200))
        ;; tasks keep their own bounds, which are brainyard's (RFC-019)
        task-opts {:keep (:task-retention-count config 100)
                   :ttl-days (:task-retention-days config 7)}
        roots [[(sessions-dir config) session-opts]
               [(transcripts-dir config) opts]
               [(tasks-dir config) task-opts]]]
    (let [removed (into (into (prune-empty! config) (prune-gone! config))
                        (for [[root o] roots
                              dir (prunable config root o)
                              :when (delete-tree! root dir)]
                          (.getName dir)))]
      ;; and the .env files of the sessions now gone (byj-tbku)
      (prune-session-envs! config)
      {:removed removed})))

(defn delete!
  "Delete a saved session at someone's word — its directory and its
  transcript's (byj-g5n.14) — where `prune!` deletes by age. Returns true, or
  `{:problem …}`: there is no such session, or another live process holds it,
  whose next save would write it back."
  [config id]
  (let [dir (session-dir config id)]
    (cond
      (not (resumable? dir)) {:problem (str "no session " id)}
      (holder config id) {:problem (str "session " id " is held by process " (holder config id))}
      :else (do (delete-tree! (sessions-dir config) dir)
                (delete-tree! (transcripts-dir config) (io/file (transcripts-dir config) (str id)))
                (delete-session-env! config id)
                true))))

;; --- deleted softly, kept until removed (byj-djq) -------------------------------------

(defn- write-meta!
  "`f` merged into session `id`'s `meta.edn`, nil values dropped from it,
  through a file beside it and a rename. The channel merges what it writes
  there (`channel/write-meta!`), so a mark set here outlives a run's start."
  [config id f]
  (let [file (io/file (session-dir config id) "meta.edn")
        m (into {} (remove (comp nil? val)) (merge (meta-of config id) f))
        tmp (io/file (.getParentFile file) ".meta.edn.tmp")]
    (spit tmp (pr-str m))
    (when-not (.renameTo tmp file) (io/copy tmp file) (.delete tmp))))

(defn soft-delete!
  "Session `id` deleted softly at someone's word (byj-djq): marked
  `:deleted true` in its `meta.edn` with when, left out of every list but a
  client's asking for deleted ones, kept until it is undeleted or removed
  (`delete!`). Returns true, or `{:problem …}`: there is no such session, or
  another live process holds it."
  [config id]
  (let [dir (session-dir config id)]
    (cond
      (not (resumable? dir)) {:problem (str "no session " id)}
      (holder config id) {:problem (str "session " id " is held by process " (holder config id))}
      :else (do (write-meta! config id {:deleted true :deleted-at (str (java.time.Instant/now))}) true))))

(defn undelete!
  "Session `id`'s soft delete undone (byj-djq): listed again. true, or
  `{:problem …}` when there is no such session or it is not deleted."
  [config id]
  (cond
    (not (resumable? (session-dir config id))) {:problem (str "no session " id)}
    (nil? (deleted-at config id)) {:problem (str "session " id " is not deleted")}
    :else (do (write-meta! config id {:deleted nil :deleted-at nil}) true)))

(defn name!
  "Session `id` named `s` (byj-cbu5), written in its `meta.edn`, which a live
  process holding the session leaves alone. `{:name n}`, or `{:problem …}`:
  there is no such session, or `s` is blank."
  [config id s]
  (let [n (clean-name s)]
    (cond
      (nil? n) {:problem "a session's name cannot be blank"}
      (not (.isDirectory (session-dir config id))) {:problem (str "no session " id)}
      :else (do (write-meta! config id {:name n}) {:name n}))))

;; --- sessions that never ran a turn (byj-y6a) ---------------------------------------

(def ^:private empty-session-entries
  ;; what a session that never ran a turn has in its directory: its snapshot
  ;; (written when it starts), its lock, its channel's meta and socket
  #{"session.edn" "lock.edn" "meta.edn" "ask.sock"})

(def empty-session-ttl-ms
  "How long a session that never ran a turn is kept once no process holds it:
  a day, so one opened before its process stopped (a workbench restarted) is
  still there to open, and no longer, so they do not pile up."
  (* 24 60 60 1000))

(defn in-open-team?
  "Is session `id` an open team's leader, or one of its members not closed
  (RFC-032)? Read from the rosters' files — `teams/<team>/team.edn` in the
  project's folder of the home, where `brainyard.teams` keeps them — since
  persist cannot ask teams, which needs it (byj-6psj.8)."
  [config id]
  (let [sid (str id)
        dir (io/file (projects/runtime-path (or (:project-dir config) (:working-dir config) ".") "teams"))]
    (boolean
     (some (fn [^java.io.File d]
             (let [f (io/file d "team.edn")
                   t (when (.isFile f) (try (edn/read-string (slurp f)) (catch Throwable _ nil)))]
               (and (map? t) (nil? (:closed-at t))
                    (or (= sid (str (:leader t)))
                        (some #(and (= sid (str (:session-id %))) (not (:closed? %))) (:members t))))))
           (or (.listFiles dir) [])))))

(defn empty-session?
  "Has session `id` nothing to bring back? Its snapshot says no turn, and
  nothing the person chose in it — a model switched to, a level /effort set
  (byj-zyuf), a name — or it has
  no snapshot and nothing but what a live session keeps. Never the record a
  one-shot `ask` leaves (a trajectory), which `prune!` budgets, nor an open
  team's leader or member: its team brings it back as itself (`team$resume`),
  a member that never worked included (byj-6psj.8)."
  [config id]
  (let [dir (session-dir config id)
        names (set (map #(.getName ^java.io.File %) (or (.listFiles dir) [])))]
    (boolean
     (and (.isDirectory dir)
          (every? empty-session-entries names)
          (not (in-open-team? config id))
          (if (contains? names "session.edn")
            (let [snap (read-session config id)]
              (and (not (:problem snap)) (zero? (or (:turn-count snap) 0))
                   (nil? (:model snap)) (nil? (:effort snap)) (str/blank? (str (:conversation-title snap)))))
            true)))))

(defn- held-by-a-live-process?
  "Is `id` held by a live process, this one included (`holder` leaves this
  process out)? `own` is this process's pid, asked once by the caller."
  [config id own]
  (let [f (lock-file config id)]
    (when (.isFile f)
      (let [{:keys [pid at]} (try (edn/read-string (slurp f)) (catch Throwable _ nil))]
        (boolean (and pid (or (= (str pid) own) (held-by? pid at))))))))

(defn remove-empty!
  "Remove session `id` when it never ran a turn and no other process holds it:
  what a session that ends with no turn leaves (byj-y6a). True when removed."
  [config id]
  (when (and (empty-session? config id) (nil? (holder config id)))
    (delete-tree! (sessions-dir config) (session-dir config id))
    (delete-tree! (transcripts-dir config) (io/file (transcripts-dir config) (str id)))
    (delete-session-env! config id)
    true))

(defn prune-empty!
  "Remove the sessions that never ran a turn, are held by no live process, and
  were last touched more than `empty-session-ttl-ms` ago (byj-y6a): what a
  process stopped before its session's first turn leaves. Never this run's own.
  Returns the ids removed."
  ([config] (prune-empty! config (System/currentTimeMillis)))
  ([config now]
   (let [root (sessions-dir config)
         own (own-pid)]
     (vec (for [^java.io.File d (when (.isDirectory root) (.listFiles root))
                :let [id (.getName d)]
                :when (and (.isDirectory d)
                           (not= id (str (:session-id config)))
                           (empty-session? config id)
                           (not (held-by-a-live-process? config id own))
                           (> (- now (or (:updated-at (when (resumable? d) (read-session config id))) (.lastModified d)))
                              empty-session-ttl-ms)
                           (delete-tree! root d))]
            (do (delete-tree! (transcripts-dir config) (io/file (transcripts-dir config) id))
                id))))))

;; --- resume ---------------------------------------------------------------------

(defn restore
  "The session memory a snapshot restores: the turns, the counts, the usage and
  the transcript, the conversation's name, a switched model's label and the
  level `/effort` set.
  `:history-context` is NOT restored — it is rendered from the
  turns, and re-deriving it means one source of truth (RFC-004). A snapshot
  written before the transcript was kept restores with none."
  [snapshot]
  (merge {:transcript []}
         (select-keys snapshot [:previous-turns :turn-count :usage :transcript :conversation-title :model :effort :recaps])))

(defn describe
  "One line for the user: what was resumed, and how far it got.

  `:turn-count` counts every turn the session ran; `:previous-turns` holds what
  it still remembers, and `/clear` makes those differ. Saying only the first
  greets someone with `3 turn(s)` and then shows them one (`byj-gly.75`), so
  when they differ the line says both."
  [{:keys [id turn-count previous-turns usage updated-at]}]
  (str "↻ resumed " id " · " (or turn-count 0) " turn(s)"
       (let [remembered (count previous-turns)]
         (when (not= remembered (or turn-count 0))
           (str " (" remembered " remembered)")))
       (when-let [c (:llm-calls usage)] (str " · " c " LLM call(s)"))
       (when updated-at
         (let [mins (quot (- (System/currentTimeMillis) updated-at) 60000)]
           (cond (< mins 1) " · last active just now"
                 (< mins 60) (str " · last active " mins "m ago")
                 (< mins 1440) (str " · last active " (quot mins 60) "h ago")
                 :else (str " · last active " (quot mins 1440) "d ago"))))))
