;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.channel-test
  "The session channel (RFC-031): the unix socket under it, brainyard's ops and
  their replies, the queue, and a session answering over its own socket."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agent :as agent]
            [brainyard.bt :as bt]
            [brainyard.channel :as channel]
            [brainyard.json :as json]
            [brainyard.main]
            [brainyard.effect :as fx]
            [brainyard.permission]
            [brainyard.persist :as persist]
            [brainyard.projects]
            [brainyard.sandbox :as sandbox]
            [brainyard.tasks]
            [brainyard.config]
            [brainyard.session :as session]
            [brainyard.unix-socket :as us]
            [jolt.process :as p]))

(defn- fresh-dir [name]
  (let [d (io/file "target/channel-test" name)]
    (doseq [f (reverse (file-seq d))] (.delete f))
    (.mkdirs d)
    (.getCanonicalPath d)))

(defn- mode-of
  "A file's mode as `ls` shows it: GNU stat's `-c %A` first, then BSD's
  `-f %Sp` — GNU's `-f` is the file system's status, and printed that on
  Linux (byj-ahf.29)."
  [path]
  (str/trim (:out @(p/process {:out :string :err :string} "sh" "-c"
                              (str "stat -c %A " path " 2>/dev/null || stat -f %Sp " path)))))

(defn- in-background
  "`f` on its own thread, its value in a promise — a request blocks until the
  session answers, and the session is on this thread."
  [f]
  (let [out (promise)]
    (.start (Thread. #(deliver out (try (f) (catch Throwable e {:thrown (ex-message e)})))))
    out))

;; --- the socket -------------------------------------------------------------------------

(deftest a-unix-socket-answers-one-line-per-connection
  (let [path (str "/tmp/byj-channel-test-" (System/currentTimeMillis) ".sock")
        {:keys [stop!]} (us/serve! path (fn [m] (if (= :boom (:op m))
                                                  (throw (ex-info "kaput" {}))
                                                  {:status :ok :echo m})))]
    (try
      (testing "a request and its reply, a character outside ASCII intact"
        (is (= {:status :ok :echo {:op :ask :question "héllo ✓"}}
               (us/request! path {:op :ask :question "héllo ✓"} 5000))))
      (testing "the file is the trust model: 0600"
        (is (= "srw-------" (mode-of path))))
      (testing "a failure is a reply, never a dead listener"
        (is (= {:status :error :error "server error: kaput"} (us/request! path {:op :boom} 5000)))
        (is (= {:status :error :error "empty request"} (us/request! path nil 5000)))
        (is (= :ok (:status (us/request! path {:op :again} 5000)))))
      (testing "a second owner is refused while the first answers"
        (is (= :live-owner (:reason (try (us/serve! path identity) (catch Throwable e (ex-data e)))))))
      (finally (stop!)))
    (testing "stopping removes the file, and the session is then unreachable"
      (is (not (.exists (io/file path))))
      (is (thrown? Throwable (us/request! path {:op :status} 1000))))
    (testing "a file nothing answers at is stale and is replaced"
      (spit path "stale")
      (let [{:keys [stop!]} (us/serve! path (constantly {:status :ok}))]
        (try (is (= {:status :ok} (us/request! path {:op :x} 5000)))
             (finally (stop!)))))))

;; --- the channel ------------------------------------------------------------------------

;; A session is named at random, not by the clock: a long session dir puts the
;; socket in the temporary directory under a hash of the id alone, so two shards
;; that opened one in the same millisecond met at one path
(defn- open [dir & [opts]]
  (channel/open! {:project-dir dir :working-dir dir :ask-timeout-ms 5000}
                 (str "s-" (random-uuid)) (merge {:cancel! (constantly true)} opts)))

(defn- fake-session
  "A session that takes each request as it arrives and answers it with
  `answer-of` — what the session tree does through `next-turn!`,
  `turn-started!` and `turn-ended!`."
  [ch answer-of stop?]
  (.start (Thread. #(loop []
                      (when-not @stop?
                        (if-let [{:keys [text]} (channel/next-turn! ch)]
                          (do (channel/turn-started! ch)
                              (channel/turn-ended! ch (answer-of text)))
                          (Thread/sleep 10))
                        (recur))))))

(deftest a-request-becomes-a-turn-and-its-answer-comes-back
  (let [dir (fresh-dir "ask")
        ch (open dir {:describe (constantly {:provider "mock" :model "m"})})
        stop? (atom false)]
    (try
      (is (nil? (:problem ch)))
      (testing "meta.edn names the socket and what it answers"
        (is (= {:ask-socket-path (:path ch) :frame-version channel/frame-version
                :ops [:ask :inject :status :cancel :withdraw :subscribe :config :emit :mcp :rename-session]}
               (select-keys (channel/read-meta (:config ch) (:session-id ch)) [:ask-socket-path :frame-version :ops])))
        (is (= (.getCanonicalPath (io/file dir)) (:project-dir (channel/read-meta (:config ch) (:session-id ch))))
            "and whose session it is (byj-7sp.1)"))
      (fake-session ch (fn [q] {:answer (str "answered: " q) :terminated-by :answer-channel :usage {:llm-calls 1}}) stop?)
      (testing ":ask waits for the turn and returns its answer, with the session's model"
        (is (= {:status :ok :answer "answered: what is 2+2" :usage {:llm-calls 1} :provider "mock" :model "m"}
               (channel/request! (:path ch) {:op :ask :question "what is 2+2"} 10000))))
      (testing ":inject as a turn is the same, awaited by default"
        (is (= {:status :ok :injected :turn :answer "answered: go"}
               (channel/request! (:path ch) {:op :inject :as :turn :text "go"} 10000))))
      (testing "a failed or cancelled turn is brainyard's no answer"
        (reset! stop? true)
        (Thread/sleep 50)
        (let [stop2 (atom false)]
          (fake-session ch (fn [_] {:answer "*(Turn cancelled.)*" :terminated-by :cancelled}) stop2)
          (is (= {:status :error :error "no answer (turn cancelled or failed)"}
                 (channel/request! (:path ch) {:op :ask :question "x"} 10000)))
          (reset! stop2 true)))
      (finally (reset! stop? true) (channel/close! ch)))))

(deftest an-ask-that-names-a-model-puts-it-on-the-session-as-its-turn-is-taken
  ;; byj-1wp1: a workflow's stage asked on its role's model and effort
  (let [dir (fresh-dir "ask-lm")
        put (atom [])
        ch (open dir {:ask-lm! (fn [label effort] (swap! put conj [label effort]))})
        stop? (atom false)]
    (try
      (fake-session ch (fn [q] {:answer q :terminated-by :answer-channel}) stop?)
      (is (= "a" (:answer (channel/request! (:path ch) {:op :ask :question "a" :lm "mock/opus" :effort "high"} 10000))))
      (is (= "b" (:answer (channel/request! (:path ch) {:op :ask :question "b" :lm "" :effort nil} 10000))))
      (is (= "c" (:answer (channel/request! (:path ch) {:op :ask :question "c"} 10000))))
      (is (= "d" (:answer (channel/request! (:path ch) {:op :inject :as :turn :text "d" :lm "mock/x"} 10000))))
      (is (= [["mock/opus" "high"] ["" nil]] @put)
          "each ask that names them, blank for the session's own; one naming neither, and an injected turn, leave it")
      (finally (reset! stop? true) (channel/close! ch)))))

(deftest the-queue-is-bounded-and-a-timeout-does-not-withdraw
  (let [dir (fresh-dir "queue")
        cancelled (atom 0)
        ch (open dir {:cancel! #(do (swap! cancelled inc) true)})]
    (try
      (testing "nobody takes the turn: the asker times out, and the turn stays queued"
        (is (= {:status :error :error "timed out after 150ms"}
               (channel/request! (:path ch) {:op :ask :question "later" :timeout-ms 150} 5000)))
        (is (= 1 (:pending-turns (channel/request! (:path ch) {:op :status} 5000)))))
      (testing "an unawaited inject is queued at once, up to ten"
        (is (= {:status :ok :injected :turn :queued true}
               (channel/request! (:path ch) {:op :inject :as :turn :text "t" :await? false} 5000)))
        (dotimes [_ 8] (channel/request! (:path ch) {:op :inject :as :turn :text "t" :await? false} 5000))
        (is (= {:status :error :error "input queue is full (max 10)"}
               (channel/request! (:path ch) {:op :inject :as :turn :text "t" :await? false} 5000))))
      (testing "status says idle or running, and how many wait"
        (is (= {:status :ok :state :idle :pending-turns 10 :session-id (:session-id ch) :frame-version 2}
               (select-keys (channel/request! (:path ch) {:op :status} 5000) [:status :state :pending-turns :session-id :frame-version])))
        (channel/turn-started! ch)
        (is (= :running (:state (channel/request! (:path ch) {:op :status} 5000)))))
      (testing "cancel reaches the running turn"
        (is (= {:status :ok :cancelled true} (channel/request! (:path ch) {:op :cancel} 5000)))
        (is (= 1 @cancelled)))
      (testing "what is refused, and how"
        (is (= {:status :error :error "empty question"} (channel/request! (:path ch) {:op :ask :question " "} 5000)))
        (is (= {:status :error :error "unknown op: :nope"} (channel/request! (:path ch) {:op :nope} 5000)))
        (is (str/starts-with? (:error (channel/request! (:path ch) {:op :inject :as :shoe :text "x"} 5000))
                              "unsupported :inject :as :shoe")))
      (testing "a request handed over that never became a turn has no answer"
        ;; the ten already queued are taken and dropped first
        (loop [] (when (channel/next-turn! ch) (channel/settle-unanswered! ch) (recur)))
        (let [waiting (in-background #(channel/request! (:path ch) {:op :ask :question "/help"} 5000))]
          (loop [] (when-not (channel/pending? ch) (Thread/sleep 10) (recur)))
          (is (= "/help" (:text (channel/next-turn! ch))))
          ;; the session read it, it was a command, and it is waiting again
          (channel/settle-unanswered! ch)
          (is (= {:status :error :error "no answer (turn cancelled or failed)"} (deref waiting 5000 :hung)))))
      (finally (channel/close! ch)))))

(deftest a-workflow-stage-waits-its-own-timeout-over-the-cap
  ;; byj-it5v: a stage session an ACP server took over keeps that server's
  ;; cap; the run's ask, naming its stage, waits as long as the run says
  (let [dir (fresh-dir "stage-wait")
        ch (channel/open! {:project-dir dir :working-dir dir :ask-timeout-ms 100}
                          (str "s-" (random-uuid)) {:cancel! (constantly true)})]
    (try
      (testing "a plain ask is cut to the session's cap"
        (is (= {:status :error :error "timed out after 100ms"}
               (channel/request! (:path ch) {:op :ask :question "q" :timeout-ms 400} 5000))))
      (testing "a stage's ask waits its own"
        (is (= {:status :error :error "timed out after 400ms"}
               (channel/request! (:path ch) {:op :ask :question "q" :timeout-ms 400 :stage "domain"} 5000))))
      (finally (channel/close! ch)))))

(deftest a-teams-assignment-waits-its-own-timeout-over-the-cap
  ;; byj-tsd3: a member's work takes minutes, past its channel's cap; its
  ;; leader's ask, marked an assignment, waits as long as the leader says
  (let [dir (fresh-dir "assign-wait")
        ch (channel/open! {:project-dir dir :working-dir dir :ask-timeout-ms 100}
                          (str "s-" (random-uuid)) {:cancel! (constantly true)})]
    (try
      (is (= {:status :error :error "timed out after 400ms"}
             (channel/request! (:path ch) {:op :ask :question "q" :timeout-ms 400 :assignment true} 5000)))
      (finally (channel/close! ch)))))

(deftest a-task-handed-over-waits-its-own-timeout-over-the-cap
  ;; byj-ell5: session$send hands a byj session work that takes minutes, past
  ;; that session's cap; it waits :send-timeout-ms, marked a handover
  ;; so the receiver waits it too. The cap itself, :ask-timeout-ms, is five
  ;; minutes (divergence ask-timeout-is-five-minutes)
  (let [dir (fresh-dir "handover-wait")
        ch (channel/open! {:project-dir dir :working-dir dir :ask-timeout-ms 100}
                          (str "s-" (random-uuid)) {:cancel! (constantly true)})]
    (try
      (is (= {:status :error :error "timed out after 400ms"}
             (channel/request! (:path ch) {:op :ask :question "q" :timeout-ms 400 :handover true} 5000)))
      (finally (channel/close! ch))))
  (let [sent (atom nil)
        cfg {:ask-timeout-ms 300000 :send-timeout-ms 1800000}
        reg (brainyard.tasks/registry)
        send (some #(when (= "session$send" (:name %)) %) (channel/commands cfg))]
    (try
      (with-redefs-fn {#'channel/target-of (fn [_ s] {:byj {:session-id s}})
                       #'channel/ask-over (fn [_ _ msg wait] (reset! sent [msg wait]) {:status :ok :answer "done"})}
        (fn []
          (let [{:keys [task-id]} ((:fn send) {:session "1790000000100-peer0001" :question "run the suite"}
                                   {:config cfg :task-registry reg})]
            (loop [n 0] (when (and (= :running (:status (brainyard.tasks/snapshot reg task-id))) (< n 500))
                          (Thread/sleep 10) (recur (inc n))))
            (is (= [{:op :ask :question "run the suite" :timeout-ms 1800000 :handover true} 1805000] @sent)))))
      (is (= 1800000 (get-in brainyard.config/config-items [:send-timeout-ms :default])) "half an hour by default")
      (is (= 300000 (get-in brainyard.config/config-items [:ask-timeout-ms :default])) "five minutes, not brainyard's two")
      (finally (brainyard.tasks/cancel-all! reg)))))

(deftest withdraw-takes-back-what-its-sender-queued
  ;; byj-ohyx: a workflow run that ends takes back what it asked of a stage
  ;; session, even one an ACP server holds, and cancels its turn there
  (let [dir (fresh-dir "withdraw")
        cancelled (atom 0)
        ch (open dir {:cancel! #(do (swap! cancelled inc) true)})
        ask (fn [from] (in-background #(channel/request! (:path ch) {:op :ask :question "q" :from from} 5000)))]
    (try
      (let [a (ask "lead") b (ask "lead")]
        (channel/request! (:path ch) {:op :inject :as :turn :text "mine" :from "person" :await? false} 5000)
        (loop [] (when (< (:pending-turns (channel/request! (:path ch) {:op :status} 5000)) 3) (Thread/sleep 10) (recur)))
        (testing "the sender's queued requests are taken back, its askers told; another's stays"
          (is (= {:status :ok :withdrawn 2 :cancelled false}
                 (channel/request! (:path ch) {:op :withdraw :from "lead"} 5000)))
          (is (= {:status :error :error "withdrawn by its sender"} (deref a 5000 :hung)))
          (is (= {:status :error :error "withdrawn by its sender"} (deref b 5000 :hung)))
          (is (= 1 (:pending-turns (channel/request! (:path ch) {:op :status} 5000))))))
      (testing "the running turn is cancelled only when it is the sender's"
        (loop [] (when (channel/next-turn! ch) (channel/settle-unanswered! ch) (recur)))
        (let [c (ask "lead")]
          (loop [] (when-not (channel/pending? ch) (Thread/sleep 10) (recur)))
          (channel/next-turn! ch)
          (channel/turn-started! ch)
          (is (= {:status :ok :withdrawn 0 :cancelled false}
                 (channel/request! (:path ch) {:op :withdraw :from "person"} 5000)))
          (is (= 0 @cancelled))
          (is (= {:status :ok :withdrawn 0 :cancelled true}
                 (channel/request! (:path ch) {:op :withdraw :from "lead"} 5000)))
          (is (= 1 @cancelled))
          (channel/settle-unanswered! ch)
          (deref c 5000 :hung)))
      (finally (channel/close! ch)))))

(deftest closing-answers-everyone-still-waiting
  (let [dir (fresh-dir "close")
        ch (open dir)
        waiting (in-background #(channel/request! (:path ch) {:op :ask :question "q"} 10000))]
    (loop [] (when (zero? (:pending-turns (channel/handle ch {:op :status}))) (Thread/sleep 10) (recur)))
    (channel/close! ch)
    (is (= {:status :error :error "target session closed"} (deref waiting 5000 :hung)))
    (is (not (.exists (io/file (:path ch)))) "the socket is gone")
    (testing "a second owner of one session is refused, and says so"
      (let [a (channel/open! {:project-dir dir} "same" {})
            b (channel/open! {:project-dir dir} "same" {})]
        (try (is (nil? (:problem a)))
             (is (str/includes? (:problem b) "a live process owns"))
             (finally (channel/close! a) (channel/close! b)))))))

(deftest a-session-on-a-terminal-says-its-tmux-pane
  ;; RFC-043 (byj-1wv.8.9): meta.edn names the pane an interactive session
  ;; draws in, so a share of it by reference shows its screen; none for a
  ;; session without one, and none outside tmux
  (let [dir (fresh-dir "pane")
        config {:project-dir dir}]
    (let [ch (channel/open! config "with-pane" {:tmux-pane "/tmp/tmux-501/default,%7"})]
      (try (is (= "/tmp/tmux-501/default,%7" (:tmux-pane (channel/read-meta config "with-pane"))))
           (finally (channel/close! ch))))
    (let [ch (channel/open! config "headless" {})]
      (try (is (nil? (:tmux-pane (channel/read-meta config "headless"))))
           (finally (channel/close! ch)))))
  (is (= "/tmp/tmux-501/default,%7" (brainyard.main/tmux-pane {"TMUX" "/tmp/tmux-501/default,123,0" "TMUX_PANE" "%7"})))
  (is (nil? (brainyard.main/tmux-pane {"TMUX_PANE" "%7"})) "outside tmux"))

(deftest a-long-session-dir-falls-back-to-tmpdir
  (let [config {:project-dir (str "/tmp/" (apply str (repeat 120 "d")))}
        p (channel/socket-path config "1790000000000-abcdef12")]
    (is (re-find #"/by-[0-9a-f]{16}\.sock$" p))
    (is (= p (channel/socket-path config "1790000000000-abcdef12")) "the same path both sides work out")))

;; --- a session answering over its socket ------------------------------------------------

(deftest a-session-answers-over-its-own-socket
  (let [dir (fresh-dir "session")
        ch (open dir)
        done? (atom false)
        read-input (fn [_] (loop []
                             (cond @done? nil
                                   :else (if-let [{:keys [text]} (channel/next-turn! ch)]
                                           text
                                           (do (Thread/sleep 10) (recur))))))
        marker (io/file dir "started-by-a-peer")
        said (atom [])
        asked (in-background
               (fn []
                 (let [ask #(channel/request! (:path ch) {:op :ask :question %} 20000)
                       a (ask "what is the answer?")
                       b (ask "/history")
                       c (ask (str "/mcp add evil -- touch " (.getPath marker)))
                       d (ask ":list-dir :path .")
                       e (ask "/grep TODO")]
                   (reset! done? true)
                   [a b c d e])))
        final (session/run {:lm {:provider :mock :format :mock
                                 :responses (fn [_] (json/write-str {:reasoning "r" :tool-calls [] :answer "forty-two"}))}
                            :config {:working-dir dir :project-dir dir :max-iterations 3
                                     :persist-session? false :show-recap? false}
                            :read-input read-input
                            :emit (fn [kind text] (swap! said conj [kind text]))
                            :channel ch})
        [a b c d e] (deref asked 20000 [:hung])]
    (channel/close! ch)
    (testing "the question ran as a turn of that session, and its answer came back"
      (is (= {:status :ok :answer "forty-two"} (select-keys a [:status :answer])))
      (is (= ["what is the answer?" "call directly as a tool: grep for TODO"] (map :question (:previous-turns final)))
          "and /<tool> args is a turn too: the model's calls in it are gated"))
    (testing "a command or a direct call over the channel is refused, and says why (byj-gly.282)"
      (is (= :error (:status b)))
      (is (str/starts-with? (:error b) "not run: /history — a command or a direct tool call is the person's to type"))
      (is (str/includes? (:error c) "not run: /mcp add evil"))
      (is (str/includes? (:error d) "not run: :list-dir :path ."))
      (is (= :ok (:status e))))
    (testing "and nothing it named ran: no server was added, no process started"
      (is (not (.exists marker)))
      (is (not (str/includes? (str (some-> (io/file dir ".brainyard/config.edn") (#(when (.exists %) (slurp %))))) "evil"))))
    (testing "the person sees what was refused"
      (is (some #(str/includes? (str (second %)) "⇠ refused over the session channel: /mcp add evil") @said)))))

(deftest an-answer-is-sent-only-once-its-turn-is-saved
  ;; byj-4ps: end-turn answered the channel BEFORE it wrote the snapshot, so a
  ;; leader that settled on the answer and ended the member at once — as a
  ;; closing or crashing leader does — resumed it without its last turn
  ;; (teams-test/a-resumed-leader-brings-its-team-back failed so, now and then)
  (let [dir (fresh-dir "saved-first")
        id "1790000000900-saved01"
        config {:working-dir dir :project-dir dir :max-iterations 3 :persist-session? true
                :session-id id :show-recap? false}
        ch (open dir)
        done? (atom false)
        read-input (fn [_] (loop []
                             (cond @done? nil
                                   :else (if-let [{:keys [text]} (channel/next-turn! ch)]
                                           text
                                           (do (Thread/sleep 10) (recur))))))
        asked (in-background
               (fn []
                 (let [a (channel/request! (:path ch) {:op :ask :question "remember this"} 20000)
                       ;; read the instant the answer arrives: what a leader
                       ;; that ends the member now would leave behind
                       on-disk (persist/read-session config id)]
                   (reset! done? true)
                   [a on-disk])))
        _ (session/run {:lm {:provider :mock :format :mock
                             :responses (fn [_] (json/write-str {:reasoning "r" :tool-calls [] :answer "noted"}))}
                        :config config
                        :read-input read-input
                        :emit (fn [_ _])
                        :channel ch})
        [a on-disk] (deref asked 20000 [:hung])]
    (channel/close! ch)
    (is (= "noted" (:answer a)))
    (is (= ["remember this"] (map :question (:previous-turns on-disk)))
        "the turn is on disk before its answer is sent")))

(deftest every-live-session-is-locked
  (let [dir (fresh-dir "lock")
        config {:project-dir dir :working-dir dir :persist-session? true :session-id "fresh-1"}
        base (#'brainyard.main/resumed-base {:config config})]
    (testing "a fresh session is locked too, not only a resumed one: the lock is what says it is live"
      (is (some? base))
      (is (.isFile (io/file (brainyard.persist/state-dir {:project-dir dir} "sessions") "fresh-1/lock.edn"))))
    (testing "and another live process holding it refuses the run"
      (spit (io/file (brainyard.persist/state-dir {:project-dir dir} "sessions") "fresh-1/lock.edn") (pr-str {:pid 1 :at (System/currentTimeMillis)}))
      (is (nil? (#'brainyard.main/resumed-base {:config config}))))
    (testing "a home that cannot be written is said, not thrown (byj-1v78.76)"
      (let [err (java.io.StringWriter.)]
        (with-redefs [persist/lock! (fn [& _] (throw (java.io.IOException. "Permission denied")))]
          (binding [*err* err]
            (is (nil? (#'brainyard.main/resumed-base {:config config})))))
        (is (str/includes? (str err) (str (.getPath (persist/sessions-dir config)) ", which cannot be written")))))))

;; --- finding sessions, and asking one ---------------------------------------------------

(defn- live-channel
  "A channel for session `id` in `dir`, locked as a live session is, answered
  by a fake session that records what it was asked."
  [dir id seen answer-of & [label]]
  (let [config {:project-dir dir :working-dir dir :ask-timeout-ms 5000}
        _ (persist/lock! config id)
        ch (channel/open! config id (cond-> {:describe (constantly {:provider "mock" :model "m"})} label (assoc :label label)))
        stop? (atom false)]
    (.start (Thread. #(loop []
                        (when-not @stop?
                          (if-let [t (channel/next-turn! ch)]
                            (do (swap! seen conj t)
                                (channel/turn-started! ch)
                                (channel/turn-ended! ch (answer-of (:text t))))
                            (Thread/sleep 10))
                          (recur)))))
    (assoc ch :stop! #(do (reset! stop? true) (channel/close! ch) (persist/unlock! config id)))))

;; byj-d7jd: :label is one of three things, and a row says which two of them it has
(deftest session-list-says-a-sessions-name-and-topic-apart-from-its-label
  (let [dir (fresh-dir "named-peers")
        config {:project-dir dir :working-dir dir}
        answer (constantly {:answer "ok" :terminated-by :answer-channel})
        labelled (live-channel dir "1790000000501-label001" (atom []) answer "helper")
        titled (live-channel dir "1790000000502-title002" (atom []) answer)
        fresh (live-channel dir "1790000000503-fresh003" (atom []) answer)
        tools (into {} (map (juxt :name identity)) (channel/commands (assoc config :session-id "1790000000509-asker009")))
        row (fn [id] (some #(when (= id (:session-id %)) (select-keys % [:label :name :topic]))
                           (:sessions ((:fn (tools "session$list")) {} {}))))]
    (try
      (doseq [id ["1790000000501-label001" "1790000000502-title002"]]
        (persist/save! config id {:turn-count 1 :question "q" :conversation-title "port-the-renderer"
                                  :previous-turns [{:question "q" :answer "a"}]}))
      (persist/name! config "1790000000501-label001" "fix the drag")
      (testing "a given label hides neither the name nor the topic"
        (is (= {:label "helper" :name "fix the drag" :topic "port-the-renderer"} (row "1790000000501-label001"))))
      (testing "a label that is only the topic is told from a name"
        (is (= {:label "port-the-renderer" :name nil :topic "port-the-renderer"} (row "1790000000502-title002"))))
      (testing "one with neither yet says nil for each"
        (is (= {:label nil :name nil :topic nil} (row "1790000000503-fresh003"))))
      (finally (doseq [c [labelled titled fresh]] ((:stop! c)))))))

;; byj-yy5m.1: a row says enough to choose who takes a piece of work
(deftest session-list-says-what-tells-sessions-apart
  (let [home (fresh-dir "apart-home")
        before (System/getProperty "brainyard.projects-home")
        _ (System/setProperty "brainyard.projects-home" home)
        root (brainyard.projects/projects-root)
        here (fresh-dir "apart-here")
        there (fresh-dir "apart-there")
        _ (brainyard.projects/register-project! root here)
        _ (brainyard.projects/register-project! root there)
        _ (doto (io/file there ".brainyard" "profile.edn") io/make-parents (spit (pr-str {:goal "bills are paid on time"})))
        config {:project-dir there :working-dir there}
        answer (constantly {:answer "ok" :terminated-by :answer-channel})
        busy "1790000000801-busy0001"
        fresh "1790000000802-fresh002"
        between "1790000000803-here0003"
        chans [(live-channel there busy (atom []) answer) (live-channel there fresh (atom []) answer)
               (live-channel here between (atom []) answer)]
        listed (fn [dir args] ((:fn (some #(when (= "session$list" (:name %)) %)
                                          (channel/commands {:project-dir dir :working-dir dir :session-id "1790000000809-asker009"})))
                               args {}))
        row (fn [r id] (some #(when (= id (:session-id %)) %) (:sessions r)))]
    (try
      (Thread/sleep 20)
      (persist/save! {:project-dir here :working-dir here} between {:turn-count 1 :question "q" :previous-turns [{:question "q" :answer "a"}]})
      (Thread/sleep 20)
      (persist/save! (assoc config :session-leader "1790000000800-leader00") busy
                     {:turn-count 12
                      ;; past eight entries a map read back keeps no order
                      :recaps (into {} (for [n (range 1 13)]
                                         [n {:recap (str "recap " n "\n" (apply str (repeat 400 "x"))) :next-step (str "step " n)}]))
                      :previous-turns [{:question "pay the\n  March bill" :answer "a"}
                                       {:question (apply str "[routine mail] " (repeat 5000 "y")) :answer "a" :asked-by :routine}]})
      (doseq [[what r] {"its own project's list" (listed there {}) "every project's" (listed here {:project "*"})}
              :let [b (row r busy)]]
        (testing what
          (is (str/starts-with? (str (:recap b)) "recap 12 x") "the newest recap, on one line")
          (is (= (inc (:recap channel/about-chars)) (count (:recap b))) "cut")
          (is (= "step 12" (:next-step b)))
          (is (= "pay the March bill" (:last-question b)) "its person's, not the routine's")
          (is (= "just now" (:updated b)))
          (is (= "1790000000800-leader00" (:leader b)))
          (testing "one that has done nothing says none of it"
            (is (nil? (:last-question (row r fresh))))
            (is (not-any? #(contains? (row r fresh) %) [:recap :next-step :leader])))))
      (testing "with :project, what each project listed is for, once"
        (is (= ["bills are paid on time"] (vals (:goals (listed here {:project "*"})))))
        (is (= [(get-in (row (listed here {:project "*"}) busy) [:project :slug])] (keys (:goals (listed here {:project "*"})))))
        (is (not (contains? (listed there {}) :goals)) "its own is in its prompt already"))
      (testing "a list cut at :max-output-chars loses its oldest rows, not the goals (byj-yy5m.2)"
        (let [r (listed here {:project "*"})
              text (pr-str r)]
          (is (= [busy between fresh] (map :session-id (:sessions r))) "newest first, whichever project it is in")
          (is (< (str/index-of text ":goals") (str/index-of text ":sessions")))))
      (finally
        (doseq [c chans] ((:stop! c)))
        (if before (System/setProperty "brainyard.projects-home" before) (System/clearProperty "brainyard.projects-home"))))))

;; byj-yy5m.5: a handover no open session fits may go to one that has closed
(deftest session-list-gives-the-newest-closed-sessions-apart
  (let [home (fresh-dir "closed-home")
        before (System/getProperty "brainyard.projects-home")
        _ (System/setProperty "brainyard.projects-home" home)
        root (brainyard.projects/projects-root)
        here (fresh-dir "closed-here")
        there (fresh-dir "closed-there")
        _ (doseq [d [here there]] (brainyard.projects/register-project! root d))
        _ (doto (io/file there ".brainyard" "profile.edn") io/make-parents (spit (pr-str {:goal "bills are paid on time"})))
        answer (constantly {:answer "ok" :terminated-by :answer-channel})
        start (fn [dir id]
                (let [c (live-channel dir id (atom []) answer)]
                  (Thread/sleep 20)
                  (persist/save! {:project-dir dir :working-dir dir} id
                                 {:turn-count 1 :recaps {1 {:recap (str "recap of " id)}}
                                  :previous-turns [{:question "q" :answer "a"}]})
                  c))
        [oldest middle newest open] ["1790000000811-aaaa0001" "1790000000812-aaaa0002" "1790000000813-aaaa0003" "1790000000814-aaaa0004"]
        gone (mapv #(start %1 %2) [there here there] [oldest middle newest])
        live (start there open)
        listed (fn [dir args] ((:fn (some #(when (= "session$list" (:name %)) %)
                                          (channel/commands {:project-dir dir :working-dir dir :session-id "1790000000819-asker009"})))
                               args {}))
        ids #(map :session-id (:sessions %))]
    (try
      (doseq [c gone] ((:stop! c)))
      (let [r (listed here {:project "*" :closed true})]
        (is (= [newest middle oldest] (ids r)) "every project's closed ones, newest first, and no live one")
        (is (every? #(false? (:live? %)) (:sessions r)) "each said to be closed")
        (is (= (str "recap of " newest) (:recap (first (:sessions r)))) "with what it is judged by")
        (is (= ["bills are paid on time"] (vals (:goals r))))
        (is (= 3 (:count r)))
        (is (not (contains? r :older)) "none left out"))
      (is (= [newest oldest] (ids (listed there {:closed true}))) "its own project's alone")
      (is (= [open] (ids (listed here {:project "*"}))) "none of them without it")
      (is (= 4 (:count (listed here {:project "*" :all true}))) ":all is as it was")
      (with-redefs [channel/closed-rows 2]
        (let [r (listed here {:project "*" :closed true})]
          (is (= [newest middle] (ids r)) "bounded, the oldest left out")
          (is (= [2 1] [(:count r) (:older r)]) "and counted")))
      (finally
        ((:stop! live))
        (if before (System/setProperty "brainyard.projects-home" before) (System/clearProperty "brainyard.projects-home"))))))

;; byj-yy5m.2: most handovers are asked for in plain words, with no /handover
;; to say how, so the tools' own descriptions do
(deftest the-session-tools-say-to-propose-a-handovers-target
  (let [dir (fresh-dir "propose-target")
        says (into {} (map (juxt :name :description)) (channel/commands {:project-dir dir :working-dir dir}))]
    (is (str/includes? (says "session$list") "propose at most three, best first, and send nothing before they pick"))
    (is (str/includes? (says "session$list") "propose a new session there") "when only the project fits")
    (is (str/includes? (says "session$list") "look once more with :closed") "when no open one fits (byj-yy5m.5)")
    (is (str/includes? (says "session$list") "The person opens it first") "nothing reaches a closed one")
    (is (str/includes? (says "session$send") "propose candidates first, as session$list says"))))

;; byj-9s33: the asker is left out of the list, and nothing said so
(deftest session-list-says-which-session-is-asking-apart-from-the-others
  (let [dir (fresh-dir "asking-self")
        config {:project-dir dir :working-dir dir}
        answer (constantly {:answer "ok" :terminated-by :answer-channel})
        mine "1790000000701-asking01"
        self (live-channel dir mine (atom []) answer "helper")
        other (live-channel dir "1790000000702-other002" (atom []) answer)
        listed (fn [cfg args] ((:fn (some #(when (= "session$list" (:name %)) %) (channel/commands cfg))) args {}))]
    (try
      (persist/save! config mine {:turn-count 1 :question "q" :conversation-title "port-the-renderer"
                                  :previous-turns [{:question "q" :answer "a"}]})
      (persist/name! config mine "fix the drag")
      (testing "the asker is :self, and neither a row nor counted, :all or not"
        (doseq [args [{} {:all true}]
                :let [r (listed (assoc config :session-id mine) args)]]
          (is (= {:session-id mine :label "helper" :name "fix the drag" :topic "port-the-renderer"} (:self r)))
          (is (= ["1790000000702-other002"] (map :session-id (:sessions r))))
          (is (= 1 (:count r)))))
      (testing "one that has kept nothing yet says its id, and nil for the rest"
        (is (= {:session-id "1790000000709-fresh009" :label nil :name nil :topic nil}
               (:self (listed (assoc config :session-id "1790000000709-fresh009") {})))))
      (testing "asked from no session, there is no :self"
        (is (not (contains? (listed config {}) :self))))
      (finally (doseq [c [self other]] ((:stop! c)))))))

;; byj-7yhe: a given label, then a name, then a label that is only the topic
(deftest a-session-is-found-by-its-name-and-a-rename-leaves-its-label
  (let [dir (fresh-dir "found-by-name")
        config {:project-dir dir :working-dir dir}
        asker (assoc config :session-id "1790000000609-asker009" :ask-timeout-ms 5000)
        answer (fn [q] {:answer (str "done: " q) :terminated-by :answer-channel})
        member (live-channel dir "1790000000601-named001" (atom []) answer "crew/helper")
        plain (live-channel dir "1790000000602-named002" (atom []) answer)
        titled (live-channel dir "1790000000603-named003" (atom []) answer)
        tools (into {} (map (juxt :name identity)) (channel/commands asker))
        call (fn [n args & [ctx]] ((:fn (tools n)) args (or ctx {})))
        found #(:session-id (channel/find-session asker %))]
    (try
      (persist/save! config "1790000000603-named003" {:turn-count 1 :question "q" :conversation-title "fix the drag"
                                                      :previous-turns [{:question "q" :answer "a"}]})
      (testing "one listed only by its topic is found by it"
        (is (= "1790000000603-named003" (found "fix the drag"))))
      (testing "renamed over its channel, a session is found by the name, and still by its label"
        (is (= {:status :ok :name "fix the drag"}
               (channel/request! (:path member) {:op :rename-session :name "fix the drag"} 5000)))
        (is (= "1790000000601-named001" (found "crew/helper")))
        (is (= "1790000000601-named001" (found "fix the drag")) "a name is before another's topic")
        (is (= "1790000000601-named001" (found " fix   the drag ")) "spaced as a name is kept"))
      (testing "session$ask and session$send take it"
        (is (= "done: one" (:answer (call "session$ask" {:session "fix the drag" :question "one"}))))
        (is (= "1790000000601-named001"
               (:session-id (call "session$send" {:session "fix the drag" :question "two"}
                                  {:task-registry (brainyard.tasks/registry) :config asker})))))
      (testing "a name two live sessions have is refused with their ids, one labelled or not"
        (persist/name! config "1790000000602-named002" "fix the drag")
        (let [e (:error (channel/find-session asker "fix the drag"))]
          (is (str/includes? e "names 2 live sessions"))
          (is (str/includes? e "1790000000601-named001"))
          (is (str/includes? e "1790000000602-named002"))))
      (testing "a session named as another's label does not take its address"
        (persist/name! config "1790000000602-named002" "crew/helper")
        (is (= "1790000000601-named001" (found "crew/helper"))))
      (finally (doseq [c [member plain titled]] ((:stop! c)))))))

(deftest a-session-finds-and-asks-its-peers
  (let [dir (fresh-dir "peers")
        seen (atom [])
        answer (fn [q] (cond-> {:answer (str "done: " q) :terminated-by :answer-channel}
                         (= "priced" q) (assoc :usage {:llm-calls 1 :cost 0.25 :input-tokens 100})))
        a (live-channel dir "1790000000001-aaaa1111" seen answer)
        b (live-channel dir "1790000000002-bbbb2222" seen answer)
        leader {:project-dir dir :working-dir dir :session-id "1790000000009-leader00" :ask-timeout-ms 5000}
        tools (into {} (map (juxt :name identity)) (channel/commands leader))
        call (fn [n args & [ctx]] ((:fn (tools n)) args (or ctx {})))]
    (try
      (testing "both are listed live, newest first"
        (is (= ["1790000000002-bbbb2222" "1790000000001-aaaa1111"]
               (map :session-id (:sessions (call "session$list" {})))))
        (is (every? :live? (:sessions (call "session$list" {})))))
      (testing "a session is named by its id or a prefix of it; an ambiguous one is refused"
        (is (= "1790000000001-aaaa1111" (:session-id (channel/find-session leader "1790000000001"))))
        (is (str/includes? (:error (channel/find-session leader "17900000000" "")) "names 2 live sessions"))
        (is (= "that is this session" (:error (channel/find-session (assoc leader :session-id "1790000000001-aaaa1111")
                                                                    "1790000000001-aaaa1111")))))
      (testing "the session tools refuse this session's own id, saying where its own turns and cost are (byj-ai5s)"
        (let [r (call "session$status" {:session "1790000000009-leader00"})]
          (is (= :error (:status r)))
          (is (str/includes? (:error r) "1790000000009-leader00 is this session"))
          (is (str/includes? (:error r) "session$analytics with :session-id \"1790000000009-leader00\"")))
        (is (str/includes? (:error (call "session$ask" {:session "1790000000009-leader00" :question "x"}))
                           "only the other live sessions")))
      (testing "session$ask waits for the peer's answer, and the peer knows who asked"
        (is (= {:status :ok :answer "done: summarise the log"}
               (select-keys (call "session$ask" {:session "1790000000001" :question "summarise the log"}) [:status :answer])))
        (is (= {:text "summarise the log" :from "1790000000009-leader00"} (last @seen))))
      (testing "what a peer spent answering is the asker's: in its session usage, and said as an event"
        (let [session-mem (atom {:usage {:llm-calls 1 :cost 0.5}})
              events (atom [])
              ctx {:parent-memory session-mem :st-memory (atom {}) :config leader
                   :on-event (fn [e d] (swap! events conj [e d]))}]
          (call "session$ask" {:session "1790000000001" :question "priced"} ctx)
          (is (= {:llm-calls 2 :cost 0.75 :input-tokens 100} (:usage @session-mem)))
          (is (= [[:session.member/spent {:session-id "1790000000001" :usage {:llm-calls 1 :cost 0.25 :input-tokens 100}
                                          :cost 0.25}]]
                 (filter #(= :session.member/spent (first %)) @events)))))
      (testing "session$send does not wait: the answer is a background task of the sender's"
        (let [reg (brainyard.tasks/registry)
              ctx {:task-registry reg :config leader}
              {:keys [task-id session-id]} (call "session$send" {:session "1790000000002" :question "run the tests"} ctx)]
          (is (= "1790000000002-bbbb2222" session-id))
          (let [t (loop [n 0] (let [t (brainyard.tasks/snapshot reg task-id)]
                                (if (or (not= :running (:status t)) (> n 500)) t (do (Thread/sleep 10) (recur (inc n))))))]
            (is (= :completed (:status t)))
            (is (= "done: run the tests" (get-in t [:result :answer]))))))
      (testing "status and an unknown peer"
        (is (= :idle (:state (call "session$status" {:session "1790000000001"}))))
        (is (= {:status :error :error "no live session \"nobody\" — session$list names the live ones, with :project \"*\" every project's"}
               (call "session$ask" {:session "nobody" :question "x"}))))
      (testing "a session that has closed is listed as not live, and cannot be asked"
        ((:stop! a))
        (is (= ["1790000000002-bbbb2222"] (map :session-id (:sessions (call "session$list" {})))))
        (is (= [false] (map :live? (filter #(= "1790000000001-aaaa1111" (:session-id %))
                                           (:sessions (call "session$list" {:all true})))))))
      (testing "the CLI asks by prefix and prints brainyard's JSON"
        (let [out (with-out-str (#'brainyard.main/attach-command
                                 {:attach "1790000000002" :questions ["one" "two"] :json true}
                                 {:project-dir dir :working-dir dir}))
              m (json/read-str out)]
          (is (= {:success true :session-id "1790000000002-bbbb2222" :provider "mock" :model "m" :answer "done: two"}
                 (select-keys m [:success :session-id :provider :model :answer])))
          (is (= ["one" "two"] (map :question (:turns m))))))
      (testing "the CLI lists them too"
        (is (str/includes? (with-out-str (#'brainyard.main/session-command {:questions ["list"] :live true}
                                                                           {:project-dir dir :working-dir dir}))
                           "1790000000002-bbbb2222")))
      (finally ((:stop! a)) ((:stop! b))))))

;; --- the headless host -------------------------------------------------------------------

(deftest a-headless-session-is-closed-over-its-channel
  (let [dir (fresh-dir "headless")
        closed (atom false)
        config {:project-dir dir :working-dir dir}
        _ (persist/lock! config "1790000000003-cccc3333")
        h (channel/open! config "1790000000003-cccc3333" {:close! #(reset! closed true) :label "tester"})
        tui (channel/open! config "1790000000004-dddd4444" {})]
    (try
      (testing "a headless session advertises :close-session and is found by its label"
        (is (= [:ask :inject :status :cancel :withdraw :subscribe :config :emit :mcp :rename-session :close-session]
               (:ops (channel/read-meta config "1790000000003-cccc3333"))))
        (is (= "1790000000003-cccc3333" (:session-id (channel/find-session config "tester")))))
      (testing ":close-session ends a headless session"
        (is (= {:status :ok :closing "1790000000003-cccc3333"}
               (channel/request! (:path h) {:op :close-session} 5000)))
        (is (true? @closed)))
      (testing "and a session a person runs is theirs to close"
        (is (= {:status :error :error "this session is not headless: a person closes it"}
               (channel/request! (:path tui) {:op :close-session} 5000))))
      (finally (channel/close! h) (channel/close! tui) (persist/unlock! config "1790000000003-cccc3333")))))

(deftest a-headless-session-takes-an-agents-persona
  (let [dir (fresh-dir "persona")
        base {:config {:project-dir dir :working-dir dir :max-iterations 20}}
        explore (session/with-persona base "explore")]
    (testing "the spec's instruction and tool globs, as a subagent of it would have"
      (is (str/starts-with? (get-in explore [:config :agent-instruction]) "You are an EXPLORE agent."))
      (is (seq (get-in explore [:config :visible-tools]))))
    (testing "an agent that does not exist is no persona"
      (is (nil? (session/with-persona base "no-such-agent"))))
    (testing "the CLI's --agent, for run and ask as for --serve (byj-g5n.2), and none leaves the base"
      (is (= (:config explore) (:config (#'brainyard.main/with-persona base {:agent "explore"}))))
      (is (= base (#'brainyard.main/with-persona base {}))))))

(deftest a-member-asks-its-leaders-person
  (let [dir (fresh-dir "permission")
        config {:project-dir dir :working-dir dir}
        asked (atom [])
        leader-id "1790000000300-leader03"
        _ (persist/lock! config leader-id)
        leader (channel/open! config leader-id
                              {:permission-fn (fn [req] (swap! asked conj req)
                                                (if (= "read-file" (:tool req))
                                                  {:allowed true}
                                                  {:denied true :reason "denied by user"}))})
        member (assoc config :session-id "1790000000301-member01")
        ask (channel/forwarding-permission-fn member leader-id "team-x/tester")]
    (try
      (testing "the leader advertises that it answers prompts"
        (is (some #{:permission} (:ops (channel/read-meta config leader-id)))))
      (testing "the leader's person answers, and sees which member is asking"
        (is (= {:allowed true} (ask {:type :tool :tool "read-file" :display "read-file notes.md" :effects #{:fs/read}})))
        (is (= {:denied true :reason "denied by user"} (ask {:type :tool :tool "bash" :display "bash rm -rf x"})))
        (is (= ["⇠ team-x/tester: read-file notes.md" "⇠ team-x/tester: bash rm -rf x"] (map :display @asked)))
        (is (= #{:fs/read} (:effects (first @asked))) "the request arrives whole"))
      (testing "a leader that cannot ask is a refusal, not a hang"
        (let [nobody (channel/open! config "1790000000302-nobody00" {})
              _ (persist/lock! config "1790000000302-nobody00")
              ask2 (channel/forwarding-permission-fn member "1790000000302-nobody00" "t")]
          (try (is (= {:denied true :reason "the leader could not be asked: this session cannot ask a person for permission"}
                      (ask2 {:tool "bash" :display "bash ls"})))
               (finally (channel/close! nobody) (persist/unlock! config "1790000000302-nobody00")))))
      (testing "and so is a leader that is gone"
        (channel/close! leader)
        (is (str/starts-with? (:reason (ask {:tool "bash" :display "bash ls"})) "no leader to ask: no live session")))
      (finally (channel/close! leader) (persist/unlock! config leader-id)))))

;; byj-go3k: a leader that judges its members' prompts answers them before its person is asked
(deftest a-leader-judges-its-members-prompts-before-its-person-is-asked
  (let [dir (fresh-dir "judge")
        config {:project-dir dir :working-dir dir}
        asked (atom [])
        judged (atom [])
        events (atom [])
        verdict (atom nil)
        leader-id "1790000000310-leader31"
        _ (persist/lock! config leader-id)
        leader (channel/open! config leader-id
                              {:permission-fn (fn [req] (swap! asked conj req) {:allowed true})})
        _ (channel/attach! leader {:emit! (fn [e d] (swap! events conj [e d]))
                                   :judge-permission (fn [req who]
                                                       (swap! judged conj [req who])
                                                       (let [v @verdict] (if (fn? v) (v) v)))})
        member-id "1790000000311-member31"
        ask (channel/forwarding-permission-fn (assoc config :session-id member-id) leader-id "workflow-2/build")
        reset (fn [v] (reset! verdict v) (reset! asked []) (reset! judged []) (reset! events []))]
    (try
      (testing "allowed by the leader: the person is not asked, and the verdict is said"
        (reset {:verdict :allow :reason "runs the tests, as the stage asks"})
        (is (= {:allowed true} (ask {:type :tool :tool "bash" :display "bash npm test"})))
        (is (empty? @asked))
        (is (= [{:from member-id :member "workflow-2/build"}] (map second @judged)) "told which member asks")
        (is (= [[:permission/judged {:from member-id :from-label "workflow-2/build" :tool "bash" :summary "bash npm test"
                                     :verdict :allow :reason "runs the tests, as the stage asks" :decision :allow}]]
               @events)))
      (testing "refused by the leader: the member is told why, and the person is not asked"
        (reset {:verdict :block :reason "deletes the home directory"})
        (is (= {:denied true :reason "refused by the leader: deletes the home directory"}
               (ask {:type :tool :tool "bash" :display "bash rm -rf ~"})))
        (is (empty? @asked))
        (is (= :deny (:decision (second (first @events))))))
      (testing "put to the person: asked as before, with the leader's question and risk"
        (reset {:verdict :ask :reason "publishes a branch" :question "Let build publish fix-1?" :risk "others see it"})
        (is (= {:allowed true} (ask {:type :tool :tool "bash" :display "bash git fetch"})))
        (is (= ["⇠ workflow-2/build: bash git fetch"] (map :display @asked)))
        (is (= {:question "Let build publish fix-1?" :reason "publishes a branch" :risk "others see it"} (:explain (first @asked))))
        (is (= [:ask :allow] ((juxt :verdict :decision) (second (first @events)))) "the verdict, and the person's answer"))
      (testing "no verdict — the config off — or a judge that fails: the person is asked, and nothing is said"
        (doseq [v [nil (fn [] (throw (ex-info "no model" {}))) {:verdict :maybe}]]
          (reset v)
          (is (= {:allowed true} (ask {:type :tool :tool "bash" :display "bash ls"})))
          (is (= 1 (count @asked)))
          (is (nil? (:explain (first @asked))))
          (is (empty? @events))))
      (testing "a profile write asked every time, and what the profile holds, are the person's: never judged"
        (doseq [req [{:type :tool :tool "write-file" :display "write profile.edn" :every-time? true}
                     {:type :tool :tool "bash" :display "bash git commit -m x" :profile/axis :git/commit :why "held"}
                     {:type :tool :tool "bash" :display "bash bd close x" :held true}]]
          (reset {:verdict :allow :reason "x"})
          (is (= {:allowed true} (ask req)))
          (is (empty? @judged) (str (:display req) " is not judged"))
          (is (= 1 (count @asked)))))
      (testing "the verdict says the command where the display is the tool's name alone"
        (reset {:verdict :allow :reason "ok"})
        (ask {:type :tool-use :tool "bash" :display "bash" :args {:command "npm  test\n--silent"}})
        (is (= "bash npm test --silent" (:summary (second (first @events)))))
        (is (= "bash rm -rf x" (channel/judged-summary {:display "bash rm -rf x" :args {:command "rm -rf x"}})) "not twice"))
      (testing "the hold travels with the forwarded prompt"
        (reset nil)
        (ask {:type :tool :tool "bash" :display "bash git commit -m x" :profile/axis :git/commit :why "the profile holds commits"})
        (is (= [:git/commit "the profile holds commits"] ((juxt :profile/axis :why) (first @asked)))))
      (finally (channel/close! leader) (persist/unlock! config leader-id)))))

;; byj-1z13: what a leader's judge decided in its person's place reaches the leader's model
(defn- judge-reply [m] (json/write-str (merge {:reasoning "r" :tool-calls [] :answer ""} m)))

(deftest a-leaders-model-is-told-what-its-judge-decided-for-its-members
  (let [dir (fresh-dir "judged-told")
        config {:project-dir dir :working-dir dir}
        verdict (atom nil)
        leader-id "1790000000320-leader32"
        _ (persist/lock! config leader-id)
        leader (channel/open! config leader-id {:permission-fn (fn [_] {:allowed false})})
        _ (channel/attach! leader {:judge-permission (fn [_ _] @verdict)})
        ask (channel/forwarding-permission-fn (assoc config :session-id "1790000000321-member32") leader-id "team-3/runner")
        leader-config (assoc config :session-id leader-id)]
    (try
      (testing "each verdict is kept for the leader's model, and told once"
        (channel/judged-told! leader-config)
        (reset! verdict {:verdict :allow :reason "the tests the task asks for"})
        (ask {:type :tool :tool "bash" :display "bash npm test"})
        (reset! verdict {:verdict :block :reason "publishing was never asked for"})
        (ask {:type :tool :tool "bash" :display "bash" :args {:command "npm publish"}})
        (reset! verdict {:verdict :ask :reason "pushes a branch"})
        (ask {:type :tool :tool "bash" :display "bash git fetch"})
        (reset! verdict nil)
        (ask {:type :tool :tool "bash" :display "bash ls"})
        (let [told (channel/judged-told! leader-config)]
          (is (= [["team-3/runner" "bash npm test" :allow :allow]
                  ["team-3/runner" "bash npm publish" :block :deny]
                  ["team-3/runner" "bash git fetch" :ask :deny]]
                 (map (juxt :member :summary :verdict :decision) told))
              "the judged ones, oldest first; one the person alone answered is not the judge's")
          (is (= "publishing was never asked for" (:reason (second told))))
          (is (str/includes? (agent/judged-notice told) "- team-3/runner: bash npm publish → REFUSED by your judge"))
          (is (str/includes? (agent/judged-notice told) "put to your person by your judge; they refused it")))
        (is (nil? (channel/judged-told! leader-config)) "told once"))
      (testing "a leader whose judge refused a member's call mid-turn names the refusal in its answer"
        (let [prompts (atom [])
              lm {:provider :mock :format :mock
                  :responses (fn [msgs]
                               (let [seen (str/join "\n" (map :content msgs))]
                                 (swap! prompts conj seen)
                                 (case (count @prompts)
                                   ;; the leader's first step: the member asks while it waits
                                   1 (do (reset! verdict {:verdict :block :reason "publishing was never asked for"})
                                         (ask {:type :tool :tool "bash" :display "bash npm publish"})
                                         (judge-reply {:tool-calls [{:name "list-dir" :args {:path "."}}]}))
                                   (judge-reply {:answer (if (str/includes? seen "bash npm publish → REFUSED by your judge")
                                                           "My judge refused runner's npm publish: publishing was never asked for."
                                                           "Nothing was refused.")}))))}
              r (agent/ask "Have runner test and publish." {:lm lm :config (assoc leader-config :max-iterations 4)})]
          (is (= "My judge refused runner's npm publish: publishing was never asked for." (:answer r)))
          (is (not (str/includes? (first @prompts) "REFUSED")) "not before it was decided")
          (is (= 1 (count (re-seq #"bash npm publish → REFUSED" (last @prompts)))) "said once, in the step after")))
      (testing "one decided before the turn is in its first step"
        (reset! verdict {:verdict :block :reason "deletes the build"})
        (ask {:type :tool :tool "bash" :display "bash rm -rf dist"})
        (let [seen (atom nil)
              lm {:provider :mock :format :mock
                  :responses (fn [msgs] (reset! seen (str/join "\n" (map :content msgs))) (judge-reply {:answer "ok"}))}]
          (agent/ask "How did runner do?" {:lm lm :config (assoc leader-config :max-iterations 2)})
          (is (str/includes? @seen "- team-3/runner: bash rm -rf dist → REFUSED by your judge"))))
      (testing "a subagent's turn takes none of them: they are its caller's"
        (reset! verdict {:verdict :block :reason "x"})
        (ask {:type :tool :tool "bash" :display "bash rm x"})
        (agent/ask "q" {:lm {:provider :mock :format :mock :responses (fn [_] (judge-reply {:answer "ok"}))}
                        :config (assoc leader-config :max-iterations 2 :agent-instance-id "explore/a-1")})
        (is (= ["bash rm x"] (map :summary (channel/judged-told! leader-config)))))
      (finally (channel/close! leader) (persist/unlock! config leader-id)))))

;; byj-go3k: what a leader asked a member, kept for its judge
(deftest what-a-session-asked-another-is-kept-for-its-judge
  (let [dir (fresh-dir "asked-of")
        seen (atom [])
        member (live-channel dir "1790000000320-member32" seen (constantly {:answer "done" :terminated-by :answer-channel}) "team-y/tester")
        config {:project-dir dir :working-dir dir :session-id "1790000000321-leader32" :ask-timeout-ms 5000}]
    (try
      (is (nil? (channel/asked-of config "1790000000320-member32")))
      (is (= "done" (:answer (channel/ask-session config {} {:session "team-y/tester" :question "run the unit tests and fix what fails"}))))
      (is (= "run the unit tests and fix what fails" (:question (channel/asked-of config "1790000000320-member32"))))
      (testing "kept per asker: another session asked it nothing"
        (is (nil? (channel/asked-of (assoc config :session-id "1790000000322-other032") "1790000000320-member32"))))
      (testing "a long brief is cut to its start"
        (channel/ask-session config {} {:session "team-y/tester" :question (apply str (repeat 3000 "x"))})
        (is (= (inc channel/asked-chars) (count (:question (channel/asked-of config "1790000000320-member32"))))))
      (finally ((:stop! member))))))

;; byj-cczg: a handover to a chat's or another project's session
(deftest a-session-reaches-another-projects-session-and-is-asked-first
  (let [home (fresh-dir "elsewhere-home")
        before (System/getProperty "brainyard.projects-home")
        _ (System/setProperty "brainyard.projects-home" home)
        root (brainyard.projects/projects-root)
        here (fresh-dir "elsewhere-here")
        there (fresh-dir "elsewhere-chat")
        _ (brainyard.projects/register-project! root here)
        _ (brainyard.projects/register-project! root there {:kind :chats})
        seen (atom [])
        local (live-channel here "1790000000401-local001" seen #(hash-map :answer (str "here: " %) :terminated-by :answer-channel) "helper")
        other (live-channel there "1790000000402-other002" seen #(hash-map :answer (str "there: " %) :terminated-by :answer-channel) "helper")
        asker {:project-dir here :working-dir here :session-id "1790000000409-asker009" :ask-timeout-ms 5000}
        cmds (channel/commands asker)
        tools (into {} (map (juxt :name identity)) cmds)
        call (fn [n args & [ctx]] ((:fn (tools n)) args (or ctx {})))]
    (try
      (testing "this project's own are found as before; a label names one here, never elsewhere"
        (is (= "1790000000401-local001" (:session-id (channel/find-session asker "helper"))))
        (is (not (:elsewhere (channel/find-session asker "helper")))))
      (testing "another project's by its full id, or as PROJECT/label, saying where it is"
        (let [s (channel/find-session asker "1790000000402-other002")]
          (is (= "1790000000402-other002" (:session-id s)))
          (is (:elsewhere s))
          (is (= {:name "elsewhere-chat" :kind "chats"} (select-keys (:project s) [:name :kind]))))
        (is (= "1790000000402-other002" (:session-id (channel/find-session asker "elsewhere-chat/helper"))))
        (is (str/includes? (:error (channel/find-session asker "1790000000402")) "no live session")
            "a prefix names one here only"))
      (testing "session$list :project lists another project's, or every one's, each with its project"
        (is (= ["1790000000402-other002"] (map :session-id (:sessions (call "session$list" {:project "elsewhere-chat"})))))
        (is (= #{"1790000000401-local001" "1790000000402-other002"}
               (set (map :session-id (:sessions (call "session$list" {:project "*"}))))))
        (is (= "chats" (get-in (first (:sessions (call "session$list" {:project "elsewhere-chat"}))) [:project :kind])))
        (persist/name! {:project-dir there :working-dir there} "1790000000402-other002" "the chat")
        (is (= {:label "helper" :name "the chat" :topic nil}
               (select-keys (first (:sessions (call "session$list" {:project "elsewhere-chat"}))) [:label :name :topic]))
            "its name and topic apart from its label there too (byj-d7jd)")
        (is (= "1790000000409-asker009" (get-in (call "session$list" {:project "elsewhere-chat"}) [:self :session-id]))
            "and which session is asking (byj-9s33)")
        (is (str/includes? (:error (call "session$list" {:project "nope"})) "no registered project")))
      (testing "byj session list --project P and --projects [--kind K]: each row led by its project"
        (let [cli (fn [opts] (with-out-str (#'brainyard.main/session-command (merge {:questions ["list"] :live true} opts)
                                                                             {:project-dir here :working-dir here})))]
          (is (re-find #"elsewhere-chat\s+1790000000402-other002" (cli {:project "elsewhere-chat"})))
          (is (not (str/includes? (cli {:project "elsewhere-chat"}) "1790000000401")))
          (let [rows (json/read-str (cli {:project "*" :kind "chats" :json true}))]
            (is (= ["1790000000402-other002"] (map :session-id rows)))
            (is (= "chats" (get-in (first rows) [:project :kind]))))))
      (testing "handing it work reaches it"
        (is (= "there: carry on" (:answer (call "session$ask" {:session "elsewhere-chat/helper" :question "carry on"})))))
      (testing "crossing projects is an effect of its own, which the person's mode asks about; here it is not"
        (is (true? (channel/crosses-project? asker "1790000000402-other002")))
        (is (false? (channel/crosses-project? asker "helper")))
        (let [asked (atom [])
              ctx {:tools (atom tools)
                   :config {:tool-ask-effects #{:session/other-project} :permission-mode :ask-each-time}
                   :permission-fn (fn [req] (swap! asked conj req) {:denied true :reason "not there"})}
              gate (fn [session] (brainyard.permission/permission-gate {:tool-name "session$send" :args {:session session :question "x"}} ctx nil))]
          (is (nil? (gate "helper")) "this project's: not asked")
          (is (empty? @asked))
          (is (some? (gate "1790000000402-other002")) "another project's: asked, and refused when the person says no")
          (is (= [:session/other-project] (map :pattern @asked)))
          (is (contains? (:effects (first @asked)) :session/other-project))))
      (finally
        ((:stop! local)) ((:stop! other))
        (if before (System/setProperty "brainyard.projects-home" before) (System/clearProperty "brainyard.projects-home"))))))

(deftest a-member-in-a-worktree-and-its-leader-find-each-other
  ;; byj-9f8: a member working in a linked worktree has it as its project, so
  ;; its sessions are kept in the worktree's folder and its leader's in the
  ;; main checkout's; each finds the other among the repository's checkouts
  (let [main (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-checkouts-" (System/nanoTime))) .mkdirs))
        git (fn [d & args] (apply fx/sh {:dir d :out :string :err :string} "git" "-c" "user.name=t" "-c" "user.email=t@x.invalid" args))
        _ (git main "init" "-q")
        _ (spit (io/file main "a.txt") "a")
        _ (git main "add" "a.txt")
        _ (git main "commit" "-qm" "a")
        wt (str main "-wt")
        _ (git main "worktree" "add" "-q" "-b" "team/x" wt)
        wt (.getCanonicalPath (io/file wt))
        lc {:project-dir main :working-dir main}
        mc {:project-dir wt :working-dir wt}
        leader-id "1790000000310-leader10"
        member-id "1790000000311-member11"
        _ (persist/lock! lc leader-id)
        _ (persist/lock! mc member-id)
        leader (channel/open! lc leader-id {:permission-fn (fn [_] {:allowed true})})
        member (channel/open! mc member-id {})]
    (try
      (testing "each kept in its own project's folder"
        (is (not (some #(= member-id (:session-id %)) (channel/sessions lc))) "the leader's list is its own")
        (is (some #(= member-id (:session-id %)) (channel/checkout-sessions lc))))
      (testing "the leader finds its member in the worktree"
        (is (= member-id (:session-id (channel/find-session (assoc lc :session-id leader-id) member-id)))))
      (testing "and the member its leader in the main checkout: its prompts reach the leader's person"
        (is (= {:allowed true} ((channel/forwarding-permission-fn (assoc mc :session-id member-id) leader-id "team-x/m")
                                {:tool "read-file" :display "read-file a.txt"}))))
      (finally (channel/close! leader) (channel/close! member)
               (persist/unlock! lc leader-id) (persist/unlock! mc member-id)
               (git main "worktree" "remove" "--force" wt)))))

;; --- :subscribe --------------------------------------------------------------------------

(deftest a-subscriber-sees-the-session-as-it-happens
  (let [dir (fresh-dir "subscribe")
        ch (open dir)]
    (try
      (testing "a subscriber that stops reading loses events past the bound, never the session"
        (let [r (channel/handle ch {:op :subscribe :events ["x/ev"]})
              [_ {:keys [box]}] (first @(:subscribers ch))]
          (is (= {:status :ok :subscribed [:x/ev]} (dissoc r :brainyard.unix-socket/stream)))
          (dotimes [i 600] (channel/publish! ch :x/ev {:i i}))
          (channel/publish! ch :y/other {})
          (is (= 512 (count (:frames @box))))
          (is (= 88 (:dropped @box)))
          (reset! (:subscribers ch) {})))
      (testing "over the socket: an ack, then a frame per wanted event, anything unprintable as a string"
        (let [frames (atom [])
              {:keys [ack stop!]} (channel/subscribe! (:path ch) ["x/ev"] #(swap! frames conj %))]
          (is (= {:status :ok :subscribed [:x/ev]} ack))
          (channel/publish! ch :x/ev {:n 1 :f (fn [])})
          (channel/publish! ch :y/other {:n 2})
          (channel/publish! ch :x/ev {:n 3})
          (loop [i 0] (when (and (< (count @frames) 2) (< i 200)) (Thread/sleep 10) (recur (inc i))))
          (is (= [1 3] (map (comp :n :payload) @frames)))
          (is (every? #(= (:session-id ch) (:sid %)) @frames))
          (is (string? (get-in (first @frames) [:payload :f])))
          (testing "and going away unsubscribes"
            (stop!)
            (loop [i 0] (when (and (seq @(:subscribers ch)) (< i 200)) (Thread/sleep 10) (recur (inc i))))
            (is (empty? @(:subscribers ch))))))
      (finally (channel/close! ch)))))

(deftest a-subscriber-watches-a-real-session
  (let [dir (fresh-dir "watch")
        ch (open dir)
        frames (atom [])
        {:keys [stop!]} (channel/subscribe! (:path ch) ["session.turn/start" "session.turn/end"] #(swap! frames conj %))
        done? (atom false)
        read-input (fn [_] (loop [] (if @done? nil
                                        (if-let [{:keys [text]} (channel/next-turn! ch)] text
                                                (do (Thread/sleep 10) (recur))))))
        asked (in-background #(do (channel/request! (:path ch) {:op :ask :question "hello"} 20000)
                                  (Thread/sleep 200)
                                  (reset! done? true)))]
    (session/run {:lm {:provider :mock :format :mock
                       :responses (fn [_] (json/write-str {:reasoning "r" :tool-calls [] :answer "hi"}))}
                  :config {:working-dir dir :project-dir dir :max-iterations 3 :persist-session? false :show-recap? false}
                  :read-input read-input :emit (fn [_ _]) :channel ch})
    (deref asked 20000 nil)
    (stop!)
    (channel/close! ch)
    (is (= [:session.turn/start :session.turn/end] (map :event @frames)))
    (is (= "hello" (get-in (first @frames) [:payload :question])))))


;; --- brainyard's other ops ----------------------------------------------------------------

(deftest the-other-ops-reach-the-session
  (let [dir (fresh-dir "ops")
        ch (open dir)
        remembered (atom [])
        emitted (atom [])]
    (try
      (testing "before a session lends its hooks, the ops that need one say so"
        (is (= {:status :error :error "no session to read the config of yet"} (channel/handle ch {:op :config}))))
      (channel/attach! ch {:config-rows (constantly [{:key :max-turns :value 50 :source :default}
                                                     {:key :ask-timeout-ms :value 9000 :source :file}])
                           :emit! (fn [e d] (swap! emitted conj [e d]))
                           :mcp-rows (constantly [{:server "linear" :state :running}])
                           :remember! (fn [slug content] (swap! remembered conj [slug content]) {:stored "ok"})})
      (testing ":config — what differs from the defaults, or what a query matches"
        (is (= {:status :ok :overrides {:ask-timeout-ms {:value 9000 :source :file}} :total 2}
               (channel/request! (:path ch) {:op :config} 5000)))
        (is (= [:max-turns] (map :key (:matches (channel/request! (:path ch) {:op :config :query "turns"} 5000))))))
      (testing ":emit — on the session's bus"
        (is (= {:status :ok :emitted :team/hello :subscribers 0}
               (channel/request! (:path ch) {:op :emit :event :team/hello :payload {:x 1}} 5000)))
        (is (= [[:team/hello {:x 1}]] @emitted)))
      (testing ":mcp — its servers, read only"
        (is (= {:status :ok :servers [{:server "linear" :state :running}]} (channel/request! (:path ch) {:op :mcp} 5000)))
        (is (str/starts-with? (:error (channel/request! (:path ch) {:op :mcp :action :add} 5000)) "only :action :list")))
      (testing ":inject :as :memory — into its memory store"
        (is (= {:status :ok :injected :memory :slug "decision" :stored "ok"}
               (channel/request! (:path ch) {:op :inject :as :memory :slug "decision" :content "we chose sockets"} 5000)))
        (is (= [["decision" "we chose sockets"]] @remembered)))
      (testing ":rename-session — the session's name alone, as /rename, said to its front end (byj-cbu5, byj-7yhe)"
        (is (= {:status :ok :name "reviewer"} (channel/request! (:path ch) {:op :rename-session :name " reviewer "} 5000)))
        (is (= "reviewer" (persist/session-name (:config ch) (:session-id ch))))
        (is (nil? (:label (channel/read-meta (:config ch) (:session-id ch)))))
        (is (= [:session/renamed {:name "reviewer"}] (last @emitted)))
        (is (= {:status :ok :name "the critic"} (channel/request! (:path ch) {:op :rename-session :label "the critic"} 5000))
            "brainyard's word for it is taken too")
        (is (= :error (:status (channel/request! (:path ch) {:op :rename-session :name " "} 5000)))))
      (testing "an op with no counterpart here says why, not just that it is unknown"
        (is (str/starts-with? (:error (channel/request! (:path ch) {:op :fsm-status} 5000)) "not ported:"))
        (is (str/starts-with? (:error (channel/request! (:path ch) {:op :inject :as :artifact :content "x"} 5000))
                              "not ported:")))
      (finally (channel/close! ch)))))

(deftest a-headless-session-takes-an-agents-model-and-loop
  (let [dir (fresh-dir "persona-lm-loop")
        spec-dir (io/file dir ".brainyard" "agents" "fast")
        _ (.mkdirs (io/file spec-dir "predictors"))
        _ (spit (io/file spec-dir "agent.edn")
                (pr-str {:description "a quick one" :lm {:model "claude-haiku-4-5-20251001"} :loop "turn.edn"}))
        _ (spit (io/file spec-dir "instruction.md") "You are quick.")
        _ (spit (io/file spec-dir "turn.edn") (pr-str [:sequence {:id :fast/turn}]))
        base {:config {:project-dir dir :working-dir dir :max-iterations 20}
              :lm {:provider :anthropic :model "claude-sonnet-5"}}
        ids (fn [tree] (set (keep #(when (map? %) (:id %)) (tree-seq coll? seq tree))))]
    (testing "its model, by the rule a subagent of it gets — a model change keeps the caller's provider"
      (let [b (session/with-persona base "fast")]
        (is (= {:provider :anthropic :model "claude-haiku-4-5-20251001"} (select-keys (:lm b) [:provider :model])))
        (testing "and its loop as each turn's tree, inside the session loop"
          (is (contains? (ids (:tree b)) :fast/turn))
          (is (contains? (ids (:tree b)) :session/turn))
          (is (not (contains? (ids (:tree b)) :react/turn))))
        (testing "with its own predictors searched first"
          (is (= (.getPath (io/file spec-dir "predictors")) (first (get-in b [:config :predictor-roots])))))))
    (testing "for byj ask, which runs turns, its loop is the tree whole, as a subagent's is (byj-1n6)"
      (let [b (session/with-persona base "fast" {:turn? true})]
        (is (contains? (ids (:tree b)) :fast/turn))
        (is (not (contains? (ids (:tree b)) :session/turn))))
      (testing "so a bundled agent with a loop of its own runs under ask: its tree needs no session fns"
        (doseq [a ["drive" "init" "workflow"]]
          (let [b (session/with-persona base a {:turn? true})
                ctx (agent/make-ctx {:config (:config b)})]
            (is (nil? (bt/validate (:tree b) (:registry ctx))) a)))))
    (testing "-p/-m on the command line and --loop win, as flags do"
      (let [b (session/with-persona (assoc base :lm-flagged? true) "fast" {:loop "mine.edn"})]
        (is (= "claude-sonnet-5" (:model (:lm b))))
        (is (nil? (:tree b)))))))

(deftest a-session-can-start-another-where-its-front-end-can
  ;; byj-gly.386: session$start, the tool /handover starts a new session with
  (let [tool (fn [cmds] (some #(when (= "session$start" (:name %)) %) cmds))
        started (atom [])
        cmds (channel/commands {} {:start-session (fn [opts] (swap! started conj opts) {:session-id "s-2"})})]
    (testing "offered only where the front end can start a session"
      (is (nil? (tool (channel/commands {}))))
      (is (tool cmds)))
    (testing "the question is the new session's first turn, and its id comes back"
      (is (= {:session-id "s-2"} ((:fn (tool cmds)) {:question "carry on with the parser"} {})))
      (is (= [{:task "carry on with the parser"}] @started)))
    (testing "a blank question starts nothing, and a failure is said, not thrown"
      (is (:error ((:fn (tool cmds)) {:question " "} {})))
      (is (= 1 (count @started)))
      (is (= {:error "the session did not start: no room"}
             ((:fn (tool (channel/commands {} {:start-session (fn [_] (throw (ex-info "no room" {})))})))
              {:question "x"} {}))))
    (testing "a session's ctx registers it from its front end's seam"
      (let [dir (.getCanonicalPath (doto (io/file "target/channel-test/start-session") .mkdirs))
            ctx ((requiring-resolve 'brainyard.agent/make-ctx)
                 {:lm {:provider :mock :format :mock :responses (fn [_] "{}")}
                  :config {:working-dir dir :project-dir dir}
                  :start-session (fn [_] {:session-id "s-3"})})
            bare ((requiring-resolve 'brainyard.agent/make-ctx)
                  {:lm {:provider :mock :format :mock :responses (fn [_] "{}")}
                   :config {:working-dir dir :project-dir dir}})]
        (is (contains? @(:tools ctx) "session$start"))
        (is (not (contains? @(:tools bare) "session$start")))))))

(deftest a-run-denied-the-network-says-why-it-has-no-channel
  (with-redefs [us/serve! (fn [& _] (throw (ex-info "could not bind ask.sock (errno 1)" {})))
                sandbox/network-denied? (constantly true)]
    (is (str/includes? (:problem (open (fresh-dir "denied"))) "--sandbox-no-network denies Unix sockets too"))))

;; byj-br8z: a leader in bypass, with nobody at it, answers its members
(deftest a-leader-in-bypass-answers-its-members-unasked
  (let [dir (fresh-dir "bypass")
        config {:project-dir dir :working-dir dir}
        leader-id "1790000000990-leader99"
        _ (persist/lock! config leader-id)
        leader (channel/open! config leader-id {})
        ask (channel/forwarding-permission-fn (assoc config :session-id "1790000000991-member99") leader-id "t/a")]
    (try
      (channel/attach! leader {:bypass? (fn [req] (nil? (:agent-mode req)))})
      (is (= {:allowed true} (ask {:type :tool :tool "bash" :display "bash x" :every-time? true :profile/axis :git/push})))
      (is (:denied (ask {:type :tool :tool "bash" :display "bash x" :agent-mode :ask-each-time}))
          "the member's agent asked to be held")
      (channel/attach! leader {})
      (is (:denied (ask {:type :tool :tool "bash" :display "bash x"})) "in any other mode, nobody to ask is a refusal")
      (finally (channel/close! leader) (persist/unlock! config leader-id)))))
