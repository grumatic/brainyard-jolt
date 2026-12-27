;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.teams-test
  "Agent teams (RFC-032): a leader starts members as live sessions of their
  own, hands them work over the session channel, sees where it stands, and
  closes them. The members here are real `jolt run:byj --serve` processes on
  the mock model."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.channel :as channel]
            [brainyard.config :as config]
            [brainyard.persist :as persist]
            [brainyard.schedule :as schedule]
            [brainyard.tasks :as tasks]
            [brainyard.teams :as teams]
            [jolt.process :as p]))

(defn- fresh-project [name]
  (let [d (io/file "target/teams-test" name)]
    (when (.exists d) @(p/process {:out :string :err :string} "rm" "-rf" (.getPath d)))
    (.mkdirs d)
    (let [dir (.getCanonicalPath d)]
      (doseq [args [["init" "-q"] ["config" "user.email" "t@t"] ["config" "user.name" "t"]
                    ["commit" "-q" "--allow-empty" "-m" "start"]]]
        @(apply p/process {:dir dir :out :string :err :string} "git" args))
      dir)))

(defn- tool [config n] (some #(when (= n (:name %)) %) (teams/commands config)))

(defn- settled [reg id]
  (loop [n 0]
    (let [t (tasks/snapshot reg id)]
      (if (or (not= :running (:status t)) (> n 3000)) t (do (Thread/sleep 10) (recur (inc n)))))))

(deftest a-leader-runs-a-team-of-live-sessions
  (let [dir (fresh-project "team")
        leader {:project-dir dir :working-dir dir :session-id "1790000000100-leader01"
                :ask-timeout-ms 30000 :team-spawn-timeout-ms 90000 :team-close-grace-ms 10000}
        ctx {:config leader :task-registry (tasks/registry)}
        call (fn [n args] ((:fn (tool leader n)) args ctx))]
    (try
      (testing "creating a team hands the leader how to lead one"
        (let [{:keys [team protocol]} (call "team$create" {:name "Port the docs"})]
          (is (str/starts-with? team "port-the-docs-"))
          (is (str/includes? protocol "A member has **not seen this conversation**"))
          (is (str/includes? (:error (call "team$create" {})) "already leads team"))))
      (testing "a member is a live session of its own, found by its team label"
        (let [m (call "team$spawn" {:name "Checker" :provider "mock"})]
          (is (= "checker" (:name m)) (pr-str m))
          (is (re-matches #"\d{13}-[0-9a-f]{8}" (str (:session-id m))))
          (is (= [(:session-id m)] (map :session-id (filter :live? (channel/sessions leader)))))
          (is (str/includes? (:error (call "team$spawn" {:name "checker" :provider "mock"})) "already has a member"))))
      (testing "an assignment returns at once and lands as the leader's background task"
        (let [{:keys [task-id]} (call "team$assign" {:member "checker" :task "count the files"})
              t (settled (:task-registry ctx) task-id)]
          (is (= :completed (:status t)))
          (is (str/includes? (get-in t [:result :answer]) "count the files"))))
      (testing "status shows the member and what it answered"
        (let [{:keys [members assignments]} (call "team$status" {})]
          (is (= [{:name "checker" :live? true}] (map #(select-keys % [:name :live?]) members)))
          (is (= 1 (get-in (first members) [:spent :llm-calls])) "what its answers cost, per member")
          (is (= ["completed"] (map :status assignments)))
          (is (str/includes? (:answer (first assignments)) "count the files"))))
      (testing "a member in a worktree works on a branch of its own"
        (let [m (call "team$spawn" {:name "editor" :provider "mock" :worktree true})]
          (is (.isDirectory (io/file (:worktree m))) (pr-str m))
          (is (str/starts-with? (:branch m) "team/"))
          (is (str/includes? (:out @(p/process {:dir dir :out :string} "git" "branch" "--list" "team/*"))
                             (:branch m)))))
      (testing "closing the team closes every member, and leaves the worktree to merge"
        (let [r (call "team$close" {})]
          (is (= #{"checker" "editor"} (set (:closed r))))
          (is (= ["editor"] (map :name (:worktrees r))))
          (is (empty? (filter :live? (channel/sessions leader))))
          (is (nil? (teams/current-team leader)) "the team is closed")))
      (finally
        (tasks/cancel-all! (:task-registry ctx))))))

(deftest an-assignment-waits-the-teams-timeout-not-the-channels
  ;; byj-tsd3: team$assign's ask waits :team-assign-timeout-ms, marked an
  ;; assignment so the member waits it too, not :ask-timeout-ms (five minutes)
  (let [sent (atom nil)
        cfg {:ask-timeout-ms 300000 :team-assign-timeout-ms 3600000}
        ctx {:config cfg :task-registry (tasks/registry)}]
    (try
      (with-redefs-fn {#'channel/target-of (fn [_ s] {:byj {:session-id s}})
                       #'channel/ask-over (fn [_ _ msg wait] (reset! sent [msg wait]) {:status :ok :answer "done"})}
        (fn []
          (let [{:keys [task-id]} (channel/assign-task! cfg ctx "1790000000100-member01" "research it")]
            (is (= :completed (:status (settled (:task-registry ctx) task-id))))
            (is (= [{:op :ask :question "research it" :timeout-ms 3600000 :assignment true} 3605000] @sent)))))
      (is (= 3600000 (get-in config/config-items [:team-assign-timeout-ms :default])) "an hour by default")
      (finally (tasks/cancel-all! (:task-registry ctx))))))

(deftest what-a-team-refuses
  (let [dir (fresh-project "refuse")
        leader {:project-dir dir :working-dir dir :session-id "1790000000200-leader02" :max-team-members 0}
        ctx {:config leader :task-registry (tasks/registry)}
        call (fn [n args] ((:fn (tool leader n)) args ctx))]
    (is (= {:error "no open team — team$create first"} (call "team$spawn" {:name "x"})))
    (is (= {:error "no open team — team$create first"} (call "team$assign" {:member "x" :task "t"})))
    (call "team$create" {})
    (is (str/includes? (:error (call "team$spawn" {:name "x"})) "(:max-team-members)"))
    (is (= {:error "no member \"x\" — team$status names them"} (call "team$assign" {:member "x" :task "t"})))
    (is (= {:error "an assignment needs a task"} (call "team$assign" {:task " "})))
    (is (= 1 (:queued (call "team$assign" {:question "t"})))
        "`question`, session$ask's word, is taken as the task")
    (is (= {:closed []} (call "team$close" {})))
    (tasks/cancel-all! (:task-registry ctx))))

(deftest a-resumed-leader-brings-its-team-back
  (let [dir (fresh-project "resume")
        leader {:project-dir dir :working-dir dir :session-id "1790000000400-leader04"
                :ask-timeout-ms 30000 :team-spawn-timeout-ms 90000 :team-close-grace-ms 10000}
        before {:config leader :task-registry (tasks/registry)}
        call (fn [ctx n args] ((:fn (tool leader n)) args ctx))]
    (call before "team$create" {})
    (let [{:keys [session-id]} (call before "team$spawn" {:name "keeper" :provider "mock"})
          {:keys [task-id]} (call before "team$assign" {:member "keeper" :task "remember this"})]
      (settled (:task-registry before) task-id)
      ;; the leader's process ends: everything it started goes with it
      (tasks/cancel-all! (:task-registry before))
      ;; A member is a whole `jolt run:byj --serve` going down; under six
      ;; shards that once took past the 10 s this waited, and the resumed
      ;; leader found it still live (byj-4ps). A minute, and said plainly
      ;; when even that is not enough, rather than three assertions later.
      (let [deadline (+ (System/currentTimeMillis) 60000)]
        (loop [] (when (and (seq (filter :live? (channel/sessions leader))) (< (System/currentTimeMillis) deadline))
                   (Thread/sleep 100) (recur))))
      (let [left (filter :live? (channel/sessions leader))]
        ;; byj-69w: what is left, should one be — its task, and its process
        (is (empty? left)
            (str "the member went down with its leader; its task "
                 (pr-str (select-keys (tasks/snapshot (:task-registry before)
                                                      (some #(when (= "team-member" (name (:job-type %))) (:id %))
                                                            (tasks/summaries (:task-registry before))))
                                      [:status :error]))
                 ", its process "
                 (pr-str (for [s left] (:out @(p/process {:out :string :err :string}
                                                          "ps" "-o" "pid,ppid,stat,etime,command" "-p" (str (:owner-pid s)))))))))
      (let [after {:config leader :task-registry (tasks/registry)}]
        (try
          (testing "the resumed leader sees its team, the member down, and what it was waiting on lost"
            (let [{:keys [members assignments note]} (call after "team$status" {})]
              (is (= [false] (map :live? members)))
              (is (= ["lost"] (map :status assignments)))
              (is (str/includes? note "team$resume")))
            (is (= {:error "member \"keeper\" is not live — team$resume brings it back, then assign again"}
                   (call after "team$assign" {:member "keeper" :task "t"}))
                "and work for it is refused with what to do (byj-1v78.100)"))
          (testing "team$resume brings the member back as the same session, with its history"
            (is (= {:resumed ["keeper"] :already-live [] :failed []} (call after "team$resume" {})))
            (is (= [session-id] (map :session-id (filter :live? (channel/sessions leader)))))
            (let [{:keys [task-id]} (call after "team$assign" {:member "keeper" :task "what did I ask?"})
                  t (settled (:task-registry after) task-id)]
              (is (str/includes? (get-in t [:result :answer]) "1 previous turn(s) in context"))))
          (testing "and a second resume leaves a live member alone"
            (is (= {:resumed [] :already-live ["keeper"] :failed []} (call after "team$resume" {}))))
          (finally
            (call after "team$close" {})
            (tasks/cancel-all! (:task-registry after))))))))

(deftest the-board-hands-each-task-to-the-next-free-member
  (let [dir (fresh-project "board")
        leader {:project-dir dir :working-dir dir :session-id "1790000000500-leader05"
                :ask-timeout-ms 30000 :team-spawn-timeout-ms 90000 :team-close-grace-ms 10000}
        ctx {:config leader :task-registry (tasks/registry)}
        call (fn [n args] ((:fn (tool leader n)) args ctx))]
    (try
      (call "team$create" {})
      (call "team$spawn" {:name "one" :provider "mock"})
      (call "team$spawn" {:name "two" :provider "mock"})
      (let [queued (mapv #(call "team$assign" {:task (str "task " %)}) (range 5))
            dispatcher (:dispatcher-task-id (first queued))]
        (testing "every task goes on the board, worked by one dispatcher"
          (is (every? #(= dispatcher (:dispatcher-task-id %)) queued))
          (is (= [1 2 3 4 5] (map :queued queued))))
        (testing "the dispatcher lands once every task is answered, with every answer"
          (let [t (settled (:task-registry ctx) dispatcher)
                answers (get-in t [:result :answers])]
            (is (= :completed (:status t)))
            (is (= (set (map #(str "task " %) (range 5))) (set (map :task answers))))
            (is (every? #(str/includes? (:answer %) "task ") answers))
            (is (= #{"one" "two"} (set (map :member answers))) "both members worked")))
        (testing "the board is empty, and status shows what each did"
          (let [{:keys [queued assignments]} (call "team$status" {})]
            (is (nil? queued))
            (is (= 5 (count assignments)))
            (is (every? #(= "completed" (:status %)) assignments)))))
      (finally (call "team$close" {}) (tasks/cancel-all! (:task-registry ctx))))))

(deftest a-member-lives-under-its-leaders-process
  ;; byj-6psj.7: a leader's process killed outright left its members running
  ;; with no one to ask; the member is told the process it lives under, and
  ;; main/watch-parent closes it once that process is gone
  (let [cfg {:project-dir "/p" :working-dir "/p" :session-id "1790000000100-leader01"}
        line (teams/member-shell-command cfg {:project "/p" :label "t1/mail" :work-dir "/p/wt"
                                              :env {"BY_TEAM_TOOLS" "false"} :parent-pid "4242"
                                              :agent "mail" :provider "mock"})]
    (is (str/starts-with? line "BY_PROJECT_DIR='/p' BYJ_PARENT_PID='4242' BY_TEAM_TOOLS='false' exec "))
    (is (str/includes? line " --serve --label 't1/mail' --leader '1790000000100-leader01' --working-dir '/p/wt'"))
    (is (str/ends-with? line " --agent 'mail' -p 'mock'"))
    (is (not (str/includes? (teams/member-shell-command cfg {:project "/p" :label "x" :work-dir "/p"}) "BYJ_PARENT_PID"))
        "none when no process is named")))

(deftest a-member-runs-the-byj-its-leader-runs
  ;; byj-6psj.13: a leader started from a byj that is not the PATH's (a
  ;; workbench's BYJ_BIN) started its members from the PATH's, an older one
  ;; whose routines never reported; from a binary a member runs that binary
  (let [d (io/file "target/teams-test/its byj")
        _ (.mkdirs d)
        exe (io/file d "byj")
        _ (spit exe "#!/bin/sh\n")
        path (.getCanonicalPath exe)]
    (is (= (str "'" path "' run") (teams/member-command {} false path)) "the binary's own, quoted")
    (is (= "jolt run:byj" (teams/member-command {} true path)) "from a checkout, the checkout's")
    (is (= "byj run" (teams/member-command {} false (str path "-gone"))) "a file that is gone: the PATH's")
    (is (= "byj run" (teams/member-command {} false nil)) "none found: the PATH's")
    (is (= "my-byj run" (teams/member-command {:team-member-command "my-byj run"} false path)) "the setting first")))

(deftest a-closed-member-is-started-again-by-name
  ;; byj-6psj.11: a client's Stop is team$close {member}, its Start
  ;; team$resume — which brought back only members that died with the leader,
  ;; and spawn! refuses the name, so a stopped member could never come back
  (let [dir (fresh-project "again")
        leader {:project-dir dir :working-dir dir :session-id "1790000000300-leader03"
                :ask-timeout-ms 30000 :team-spawn-timeout-ms 90000 :team-close-grace-ms 10000}
        ctx {:config leader :task-registry (tasks/registry)}
        call (fn [n args] ((:fn (tool leader n)) args ctx))
        live #(set (map :session-id (filter :live? (channel/sessions leader))))]
    (try
      (call "team$create" {:name "again"})
      (let [{:keys [session-id]} (call "team$spawn" {:name "mail" :provider "mock"})]
        (is (= ["mail"] (:closed (call "team$close" {:member "mail"}))))
        (is (not (contains? (live) session-id)))
        (testing "with no name, a closed member stays closed"
          (is (= [] (:resumed (call "team$resume" {})))))
        (testing "named, it is started again as the same session, the team's again"
          (is (= ["mail"] (:resumed (call "team$resume" {:member "mail"}))))
          (is (contains? (live) session-id))
          (is (= [{:name "mail" :live? true :session-id session-id}]
                 (map #(select-keys % [:name :live? :session-id]) (:members (call "team$status" {})))))
          (is (= ["mail"] (:already-live (call "team$resume" {:member "mail"}))) "a live one is left alone"))
        (is (str/includes? (:error (call "team$resume" {:member "nobody"})) "no member")))
      (finally (call "team$close" {})))))

(deftest the-projects-teams-are-listed-for-a-program-that-starts-again
  ;; byj-6psj.4: a program that starts again (the workbench after a restart)
  ;; learns which leaders to open and which teams to resume without reading
  ;; the rosters itself
  (let [dir (fresh-project "list")
        cfg {:project-dir dir :working-dir dir}
        put! (fn [t] (let [f (io/file (teams/teams-dir cfg) (:id t) "team.edn")] (io/make-parents f) (spit f (pr-str t))))]
    (put! {:id "old-1" :leader "1790000000001-aaaaaaaa" :created-at 100 :closed-at 200 :members []})
    (put! {:id "inbox-2" :leader "1790000000002-bbbbbbbb" :created-at 300
           :members [{:name "mail" :session-id "1790000000003-cccccccc" :agent "mail" :model nil :task-id "t1"}
                     {:name "old" :session-id "1790000000004-dddddddd" :closed? true}]
           :queue [{:task "sort the inbox" :at 1}]})
    (let [{:keys [teams]} (teams/list-teams cfg)]
      (is (= ["inbox-2" "old-1"] (map :id teams)) "newest first")
      (is (= {:id "inbox-2" :leader "1790000000002-bbbbbbbb" :created-at 300
              :members [{:name "mail" :session-id "1790000000003-cccccccc" :agent "mail" :live? false}
                        {:name "old" :session-id "1790000000004-dddddddd" :closed? true :live? false}]
              :queued ["sort the inbox"]}
             (first teams)))
      (is (= 200 (:closed-at (second teams)))))
    (is (= {:teams []} (teams/list-teams {:project-dir (fresh-project "none") :working-dir (fresh-project "none2")})) "none")))

(deftest a-members-routine-reports-to-its-leader-as-it-asks
  ;; byj-6psj.5: a headless member's routine turn, ended, is put into its
  ;; leader as a turn from it (:leader) or a note for the leader's people
  ;; (:note); :quiet keeps it in the member; its cost counts against its day
  (let [dir (fresh-project "report")
        leader "1792900000000-aaaaaaaa"
        member "1792900000001-bbbbbbbb"
        lcfg {:project-dir dir :working-dir dir :ask-timeout-ms 5000}
        mcfg {:project-dir dir :working-dir dir :session-id member :session-leader leader}
        _ (persist/lock! lcfg leader)
        notes (atom [])
        ch (doto (channel/open! lcfg leader {:cancel! (constantly true) :label "the-leader"})
             (channel/attach! {:note! (fn [text from] (swap! notes conj [text from]))}))
        ended! (fn [question answer] ((requiring-resolve 'brainyard.session/routine-ended!)
                                      {:config mcfg :st-memory (atom {}) :emit (fn [_ _])}
                                      question {:answer answer :usage {:cost 0.01}}))
        t0 1791504000000
        job! (fn [mode n] (schedule/add! dir {:prompt (str "check " n) :cron "* * * * *" :title (str "inbox " n)
                                              :session member :report mode :expires? false} t0))]
    (try
      (testing ":leader — a turn of the leader's, from the member, naming the routine"
        (let [j (job! "leader" 1)]
          (is (= "check 1" (schedule/ready-turn! dir member (+ t0 60000))))
          (is (= :ok (:status (ended! "check 1" "two new mails"))))
          (let [{:keys [text from]} (channel/next-turn! ch)]
            (is (str/includes? text "[routine inbox 1]"))
            (is (str/includes? text "two new mails"))
            (is (= member from)))
          (is (= 0.01 (:usd-today (schedule/read-spec dir (:id j)))) "its cost, the job's day's")
          (schedule/remove! dir (:id j))))
      (testing ":note — for the leader's people, never a turn"
        (let [j (job! "note" 2)]
          (is (= "check 2" (schedule/ready-turn! dir member (+ t0 120000))))
          (ended! "check 2" "nothing new")
          (is (= [[(str "[" member " · inbox 2] nothing new") member]] @notes))
          (is (nil? (channel/next-turn! ch)) "no turn")
          (schedule/remove! dir (:id j))))
      (testing ":quiet — kept in the member"
        (let [j (job! "quiet" 3)]
          (is (= "check 3" (schedule/ready-turn! dir member (+ t0 180000))))
          (is (nil? (ended! "check 3" "kept")))
          (is (nil? (channel/next-turn! ch)))
          (is (= 1 (count @notes)))
          (schedule/remove! dir (:id j))))
      (testing "a turn no job started reports nothing"
        (is (nil? (ended! "what the person asked" "an answer"))))
      (finally
        (channel/close! ch)
        (persist/unlock! lcfg leader)))))

(deftest a-session-started-under-a-label-is-the-new-one-not-one-already-live
  ;; byj-27kl: a session a stopped workflow run left running answers to the
  ;; label first; the one started is awaited, not it
  (let [old {:session-id "1790000000750-oldone01" :live? true :label "workflow-3/root"}
        new {:session-id "1790000000751-newone01" :live? true :label "workflow-3/root"}
        polls (atom 0)]
    (with-redefs [channel/sessions (fn [_ & _] (if (< (swap! polls inc) 3) [old] [new old]))
                  channel/checkout-sessions (fn [_] [])]
      (is (= (:session-id new) (:session-id (#'teams/await-live {} "workflow-3/root" 5000 [(:session-id old)]))))
      (is (nil? (#'teams/await-live {} "workflow-3/root" 300 [(:session-id old) (:session-id new)]))
          "none new: none, when the time is up"))))
