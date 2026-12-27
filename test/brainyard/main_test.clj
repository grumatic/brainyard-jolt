;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.main-test
  "The CLI's own wiring — the decisions `-main` makes before a turn exists.

  Mostly this is where the run's session id is settled, because everything
  downstream is named after it: the event sinks, the agent's spill directory
  and the session snapshot all have to agree on which run this is."
  (:require [brainyard.programs :as programs]
            [brainyard.projects :as projects]
            [brainyard.toolbox :as toolbox]
            [brainyard.deps :as deps]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.config :as config]
            [brainyard.main :as main]
            [brainyard.launch :as launch]
            [brainyard.changes :as changes]
            [brainyard.effect]
            [brainyard.agent-reach :as agent-reach]
            [brainyard.agents :as agents]
            [brainyard.persist :as persist]
            [brainyard.tui :as tui]
            [brainyard.rail-state :as rail-state]
            [brainyard.eventlog :as eventlog]
            [brainyard.json :as json]
            [jolt.process :as p]))

;; --- the run's session id (byj-gly.76) ----------------------------------------------

(deftest completions-name-what-exists
  (testing "the curated models are offered first, then each provider's default, once each"
    (let [{:keys [items from]} (main/model-completions "/model anth")]
      (is (= ["anthropic/claude-opus-5-5" "Anthropic Claude Opus 5.5 (flagship)"] (first items)))
      (is (= 1 (count (filter #(= "anthropic/claude-sonnet-5" (first %)) items)))
          "the default is also curated, and listed once")
      (is (= 7 from) "the replacement starts after the command"))
    (is (= [["mock/mock" "mock"]] (:items (main/model-completions "/model mock")))
        "a provider with nothing curated still offers its default")
    (is (nil? (main/model-completions "/model zzz")))
    (is (nil? (main/model-completions "/model anthropic/claude-sonnet-5"))
        "a label typed in full is offered nothing, so Enter sends it")
    (is (nil? (main/model-completions "not a command"))))

  (testing "an @token names a file, and the walk skips what a menu should not show"
    (let [dir (str "target/main-test/paths-" (System/currentTimeMillis))]
      (.mkdirs (java.io.File. (str dir "/src")))
      (.mkdirs (java.io.File. (str dir "/target")))
      (.mkdirs (java.io.File. (str dir "/.git")))
      (spit (str dir "/src/one.clj") "")
      (spit (str dir "/src/two.clj") "")
      (spit (str dir "/target/built.clj") "")
      (spit (str dir "/.git/config") "")
      (let [{:keys [items from]} (main/path-completions dir "read @src/")]
        (is (= [["@src/one.clj" ""] ["@src/two.clj" ""]] items))
        (is (= 5 from)))
      (is (nil? (main/path-completions dir "read @target/")) "build output is not a file you name")
      (is (nil? (main/path-completions dir "read @.git/")) "nor is a hidden directory")
      (is (nil? (main/path-completions dir "nothing to complete")))
      (testing "@here, what the person is looking at in their editor, first (byj-gly.453)"
        (is (= ["@here" "what you are looking at in emacs"] (first (:items (main/path-completions dir "explain @he")))))
        (is (= "@here" (ffirst (:items (main/path-completions dir "explain @")))) "before the files")
        (is (not-any? #(= "@here" (first %)) (:items (main/path-completions dir "read @src/"))))))))

(deftest restart-runs-the-same-command-line-resuming-what-was-open
  ;; byj-8uy0: its questions were asked, and what it resumed is replaced by
  ;; what was open when it ended; every other flag holds
  (is (= ["run" "-p" "claude-code" "-m" "haiku" "--resume-run"]
         (main/restart-args ["run" "-p" "claude-code" "-q" "hi" "-m" "haiku" "--resume-latest"] {:resume-run true})))
  (is (= ["-C" "/w" "run" "--inline" "-r" "s-2"]
         (main/restart-args ["-C" "/w" "run" "--inline" "-r" "s-1" "--question" "again"] {:resume "s-2"})))
  (is (= ["--resume-run"] (main/restart-args ["--resume-run"] {:resume-run true})))
  (testing "a run main* makes with no -main around it offers no restart"
    (is (nil? main/*restart*))))

(deftest a-run-always-has-a-session-id-before-anything-captures-it
  ;; The defect: the id was generated inside agent/ask, which runs long after
  ;; -main has built its :on-event sinks from this config. The prediction log
  ;; returned nil without an id and was silently a no-op for every run that did
  ;; not hand-pin one. That log is gone, but the id still has to be here: every
  ;; record carries :session, and a dataset groups by it, so a run without one
  ;; writes records no session can be told apart from another's.
  (testing "an ask gets one, and it is the one the sink stamps records with"
    (let [c (main/run-config {} {:project-dir "/tmp/x"} :ask)]
      (is (some? (:session-id c)))
      (is (= (str (:session-id c))
             (:session (eventlog/record {:session (:session-id c)} :predictor/call {})))
          "the sink built from this config stamps what it writes")))

  (testing "two runs of the same project do not share one"
    (is (not= (:session-id (main/run-config {} {} :ask))
              (:session-id (main/run-config {} {} :ask)))))

  (testing "a pinned id is still honoured"
    (is (= "pinned" (:session-id (main/run-config {} {:session-id "pinned"} :ask)))))

  (testing "a session does too, and it is not marked as resuming anything"
    (let [c (main/run-config {} {} :run)]
      (is (some? (:session-id c)))
      (is (nil? (:resume c))))))

(deftest resuming-settles-on-the-resumed-id-not-a-fresh-one
  ;; The second half of the same defect: resumed-base used to assoc the id in
  ;; AFTER the sinks had closed over the old config, so a resumed run wrote its
  ;; records to whichever directory the sink had captured first.
  (testing "--resume names the session, and says so"
    (let [c (main/run-config {:resume "abc-123"} {:session-id "fresh"} :run)]
      (is (= "abc-123" (:session-id c)))
      (is (= "abc-123" (:resume c)))))

  (testing "a pinned id does not outrank the session actually being resumed"
    (is (= "abc-123" (:session-id (main/run-config {:resume "abc-123"}
                                                   {:session-id "pinned"} :run)))))

  (testing "--resume is a session flag: an ask ignores it rather than adopting its id"
    (let [c (main/run-config {:resume "abc-123"} {} :ask)]
      (is (not= "abc-123" (:session-id c)))
      (is (nil? (:resume c))))))

(deftest resume-latest-takes-the-newest-saved-session
  (let [dir (io/file "target/main-test-resume")
        _ (do (when (.isDirectory dir) (run! io/delete-file (reverse (file-seq dir))))
              (.mkdirs dir))
        config {:project-dir (.getPath dir)}
        ;; a real snapshot, so latest-id ranks it rather than skipping it as
        ;; unreadable — it sorts on the snapshot's :updated-at, not file mtime
        write-session (fn [id updated-at]
                        (persist/save! config id {:turn-count 1 :question "q"
                                                  :previous-turns [] :usage {}})
                        (let [f (persist/session-file config id)]
                          (spit f (pr-str (assoc (persist/read-session config id)
                                                 :updated-at updated-at)))
                          f))]
    (testing "with nothing saved it starts fresh rather than failing"
      (let [c (main/run-config {:resume-latest true} config :run)]
        (is (some? (:session-id c)))
        (is (nil? (:resume c)) "nothing was resumed")))

    (testing "with sessions saved it continues the most recently updated"
      (write-session "older" 1000)
      (let [f (write-session "newer" 2000)
            c (main/run-config {:resume-latest true} config :run)]
        (is (.isFile f))
        (is (= "newer" (:session-id c)))
        (is (= "newer" (:resume c)))))))

(deftest an-inline-resume-prints-what-was-said-on-a-terminal-only
  ;; byj-gly.135: the inline front end showed a resumed session's one-line
  ;; notice and nothing of the conversation it resumed
  (let [transcript [[:you "what is here?"]
                    [:tool {:tool-name "list-dir" :tool-args {:path "."} :tool-result "{:entries [\"notes.txt\"]}"}]
                    [:answer "one file"]]
        printed (atom [])
        passed (atom [])
        bus (fn [e d] (swap! passed conj e))]
    (testing "on a terminal, the history is printed as /capture writes it"
      ((main/replaying-resume bus true #(swap! printed conj %)) :session/resumed {:transcript transcript})
      (is (= ["› what is here?\n⏺ list-dir {:path \".\"} → {:entries [\"notes.txt\"]}\none file"] @printed)))
    (testing "and every event still reaches the bus"
      (is (= [:session/resumed] @passed)))
    (testing "into a pipe it is not printed — the old turns are not the output"
      (reset! printed [])
      ((main/replaying-resume bus false #(swap! printed conj %)) :session/resumed {:transcript transcript})
      (is (empty? @printed)))
    (testing "nothing else prints anything"
      ((main/replaying-resume bus true #(swap! printed conj %)) :session.turn/start {:turn 1})
      (is (empty? @printed)))))

(deftest the-event-log-is-written-whoever-is-watching
  ;; byj-gly.141: the full-screen session replaced the bus with the renderer's
  ;; handler, and wrote no event log at all. The bus now takes its viewer as an
  ;; argument, and the sinks stand behind whichever one it is.
  (let [dir (.getPath (doto (io/file "target/main-test" (str "bus-" (System/currentTimeMillis))) .mkdirs))
        config {:project-dir dir :working-dir dir :session-id "s1"}
        seen (atom [])
        bus (main/event-bus config (fn [e _] (swap! seen conj e)))]
    (bus :session.turn/start {:turn 1 :question "hi"})
    (testing "the viewer sees the event"
      (is (= [:session.turn/start] @seen)))
    (testing "and the event log has it, as it would under the tracer"
      (let [f (eventlog/log-file config)]
        (is (.isFile f))
        (is (clojure.string/includes? (slurp f) ":session.turn/start"))))
    (testing "a bus with no viewer still writes the log"
      ((main/event-bus config nil) :session.turn/end {:terminated-by :answer})
      (is (clojure.string/includes? (slurp (eventlog/log-file config)) ":session.turn/end")))))

(deftest the-run-says-how-to-resume-what-it-saved
  ;; brainyard's format-resume-hint (byj-gly.252)
  (let [turn (fn [q] {:question q})]
    (testing "one session saved: its first question and the command"
      (is (= "Session saved.\n  count the lines  byj run --resume 179-ab"
             (main/resume-hint [{:session-id "179-ab" :persisted? true :turn-count 2
                                 :previous-turns [(turn "count the lines") (turn "again")]}]))))
    (testing "several: each, the commands lined up, a long label cut"
      (let [[head & lines] (clojure.string/split-lines
                           (main/resume-hint [{:session-id "a" :persisted? true :turn-count 1 :previous-turns [(turn "one")]}
                                              {:session-id "b" :persisted? true :turn-count 1
                                               :previous-turns [(turn "a first question that goes on well past forty characters")]}]))
            [rows [all]] (split-with #(clojure.string/includes? % "--resume ") lines)]
        (is (= "2 sessions saved." head))
        (is (clojure.string/starts-with? (first rows) "  one "))
        (is (clojure.string/includes? (second rows) "well past…"))
        (is (= 1 (count (distinct (map #(clojure.string/index-of % "byj run --resume") rows)))) "one column")
        (is (= ["a" "b"] (map #(last (clojure.string/split % #" ")) rows)))
        (is (= "  all of them, as they were: byj run --resume-run" all)
            "and the set, which comes back together (byj-gly.178)")))
    (testing "nothing is said for a session with no turn, one not written to disk, or none at all"
      (is (nil? (main/resume-hint [{:session-id "c" :persisted? true :turn-count 0}])))
      (is (nil? (main/resume-hint [{:session-id "d" :persisted? false :turn-count 3}])))
      (is (nil? (main/resume-hint [nil]))))))

(deftest a-run-asks-the-configured-model-not-whichever-key-is-set
  (testing "nothing said: claude-code's sonnet, whatever API keys the environment holds (byj-gly.366)"
    (is (= [:claude-code "sonnet"] (main/run-lm-choice nil nil {:default-lm (:default-lm config/defaults)}))
        "the key's own default")
    (is (= [:claude-code "sonnet"] (main/run-lm-choice nil nil {}))
        "an unset key is the fallback, not the first provider with a key")
    (is (= [:claude-code "haiku"] (main/run-lm-choice nil nil {:default-lm "claude-code/haiku"})) "haiku when a config says so"))
  (testing ":default-lm names one, and -m replaces its model"
    (is (= [:anthropic "claude-sonnet-5"] (main/run-lm-choice nil nil {:default-lm "anthropic/claude-sonnet-5"})))
    (is (= [:claude-code "sonnet"] (main/run-lm-choice nil "sonnet" {:default-lm "claude-code/haiku"}))))
  (testing "-p wins, with -m or that provider's own default"
    (is (= [:openai nil] (main/run-lm-choice :openai nil {:default-lm "claude-code/haiku"})))
    (is (= [:openai "gpt-5"] (main/run-lm-choice :openai "gpt-5" {:default-lm "claude-code/haiku"}))))
  (testing "a label that is not provider/model is reported and the fallback used"
    (is (= [:claude-code "sonnet"] (main/run-lm-choice nil nil {:default-lm "bogus"}))))
  (testing "nor one naming a provider byj does not have: said, with those it has (byj-c4j3)"
    (let [said (atom [])]
      (is (= [:claude-code "sonnet"] (launch/lm-choice nil nil {:default-lm "bogus/x"} #(swap! said conj %))))
      (is (str/includes? (str (first @said)) "unknown provider \"bogus\" — one of: anthropic, bedrock, claude-code")))))

;; --- a headless session ends with its starter (byj-1wv.42) ---------------------------

(deftest a-served-session-closes-when-its-starter-is-gone
  (testing "the watch asks while the starter lives and calls on-gone once it is gone"
    (let [alive (atom true)
          asked (atom [])
          gone (promise)
          stop (main/watch-parent "4242" #(deliver gone :gone)
                                  :ms 10
                                  :alive? (fn [pid] (swap! asked conj pid) @alive))]
      (try
        (Thread/sleep 60)
        (is (not (realized? gone)) "a live starter leaves the session alone")
        (is (seq @asked))
        (is (every? #{"4242"} @asked) "it asks after the pid it was given")
        (reset! alive false)
        (is (= :gone (deref gone 2000 :timeout)))
        (let [n (count @asked)]
          (Thread/sleep 60)
          (is (= n (count @asked)) "the watch stops once it has fired"))
        (finally (stop)))))
  (testing "an on-gone that throws still stops the watch"
    (let [calls (atom 0)
          stop (main/watch-parent "4242" #(do (swap! calls inc) (throw (ex-info "broken pipe" {})))
                                  :ms 10 :alive? (constantly false))]
      (try (Thread/sleep 80)
           (is (= 1 @calls))
           (finally (stop)))))
  (testing "no pid, or not a pid, starts no watch"
    (is (nil? (main/watch-parent nil #(throw (ex-info "fired" {})))))
    (is (nil? (main/watch-parent "" #(throw (ex-info "fired" {})))))
    (is (nil? (main/watch-parent "abc" #(throw (ex-info "fired" {})))))
    (is (nil? (main/watch-parent "0" #(throw (ex-info "fired" {}))))))
  (testing "a real pid that has ended reads as gone"
    (let [gone (promise)
          stop (main/watch-parent "999999" #(deliver gone :gone) :ms 10)]
      (try (is (= :gone (deref gone 5000 :timeout)))
           (finally (some-> stop (apply [])))))))

(deftest a-closed-pipe-is-told-from-any-other-failure
  ;; byj-gly.368: `byj … | head` printed jolt's unhandled IOException
  (let [epipe (java.io.IOException. "display-string: failed on #<binary output port stdout>: broken pipe")]
    (is (main/broken-pipe? epipe))
    (is (main/broken-pipe? (ex-info "while printing the report" {} epipe)) "through its cause")
    (is (not (main/broken-pipe? (java.io.IOException. "No such file or directory"))))
    (is (not (main/broken-pipe? (ex-info "broken pipe, said a message" {}))) "only an IOException says so")))

(deftest byjs-agents-are-told-apart-by-what-they-reach
  ;; as a headless session started as each would run them (byj-1wv.47)
  (let [dir (.getPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "by-reach-" (System/nanoTime))) .mkdirs))
        config {:project-dir dir :working-dir dir :permission-mode :auto-approve :default-lm "claude-code/sonnet"}
        r #(agent-reach/agent-reach config %)]
    (is (= :runs (:level (r "explore")))
        "explore's shell has no allow list: it runs what it is told and reaches the network (byj-1wv.115.39)")
    (is (get-in (r "explore") [:shell :any]) "explore's shell has no allow-list either; its deny patterns are a tripwire")
    (is (:reads-anywhere (r "explore")))
    (is (= :writes (:level (r "plan"))))
    (is (get-in (r "plan") [:shell :any]) "plan's shell has no allow-list")
    (is (= :writes (:level (r "edit"))))
    (is (seq (:hands-off (r "claude"))) "claude hands work to Claude Code")
    (is (some #{"codex$open"} (:hands-off (r "codex"))) "codex hands work to Codex (byj-4odu)")
    (is (= :every-tool (:level (r "default"))))
    (is (= :auto-approve (:permission-mode (r "explore"))))
    (is (nil? (r "no-such-agent")))))

(deftest byj-agent-takes-the-one-by-name
  ;; byj-gly.441: `byj agent --name NAME`, where it was a bare word
  (let [dir (.getPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "by-agent-name-" (System/nanoTime))) .mkdirs))
        config {:project-dir dir :working-dir dir :default-lm "claude-code/sonnet"}
        run (fn [& args]
              (let [err (java.io.StringWriter.)
                    code (atom nil)
                    out (binding [*err* err]
                          (with-out-str (reset! code (#'main/agent-command (main/parse-args (vec args)) config))))]
                {:code @code :out out :err (str err)}))]
    (testing "by --name, in full"
      (let [{:keys [code out]} (run "agent" "--name" "explore" "--json")]
        (is (= 0 code))
        (is (= "explore" (:name (json/read-str out))))))
    (testing "a bare word is refused with the flag said, and nothing listed"
      (let [{:keys [code out err]} (run "agent" "explore")]
        (is (= 2 code))
        (is (str/includes? err "byj agent --name explore"))
        (is (str/blank? out))))
    (testing "an unknown name"
      (is (= 1 (:code (run "agent" "--name" "no-such-agent")))))))

(deftest an-agents-reach-counts-what-its-user-tools-and-its-agents-do
  ;; byj-payl.6: an agent whose user tool writes was reported as reading, and
  ;; one handing work to it as handing off: a user tool's own effects are its
  ;; body's, which does everything through its calls
  (let [dir (.getPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "by-agent-reach-" (System/nanoTime))) .mkdirs))
        tools (doto (io/file dir ".brainyard" "tools") .mkdirs)
        agent! (fn [n spec] (let [d (doto (io/file dir ".brainyard" "agents" n) .mkdirs)]
                              (spit (io/file d "agent.edn") (pr-str spec))))
        config {:project-dir dir :working-dir dir :default-lm "claude-code/sonnet"
                :agent-roots [(str dir "/.brainyard/agents")] :builtin-agents? false}
        reach (fn [n] (agent-reach/spec-reach config (first (filter #(= n (:name %)) (:agents (agents/load-agents config)))) {}))]
    (spit (io/file tools "note.edn") (pr-str {:name "note" :description "Write a note." :input-schema [:map [:text :string]]}))
    (spit (io/file tools "note.clj") "(fn [{:keys [text]}] (write-file {:path \"note.txt\" :content text}))")
    (agent! "clerk" {:instruction "You keep notes." :tools ["user$tool$note"]})
    (agent! "desk" {:instruction "You take requests." :tools ["read-file" "agent$clerk"]})
    (agent! "loop-a" {:instruction "a" :tools ["agent$loop-b"]})
    (agent! "loop-b" {:instruction "b" :tools ["agent$loop-a" "user$tool$note"]})
    (testing "a user tool writes what its body writes, though the agent was not given write-file"
      (let [r (reach "clerk")]
        (is (= :writes (:level r)))
        (is (= ["user$tool$note"] (:writes r)))
        (is (= 1 (:tool-count r)))))
    (testing "what an agent it hands work to writes, it writes"
      (let [r (reach "desk")]
        (is (= :writes (:level r)))
        (is (= [] (:writes r)) "it writes nothing itself")
        (is (= ["agent$clerk"] (:writes-through r) (:hands-off r)))
        (is (= 2 (:tool-count r)))))
    (testing "two agents handing work to each other are each counted once"
      (is (= :writes (:level (reach "loop-a")))))))

(declare run-main)

(deftest a-new-agent-is-written-from-a-template-and-checks-clean
  ;; byj agent new: an agent had to be written by hand — agent.edn,
  ;; instruction.md, a loop and its predictors — from a format nothing
  ;; printed. Each template's agent checks clean as written, and runs
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "by-agent-new-" (System/nanoTime))) .mkdirs))
        config {:project-dir dir :working-dir dir :default-lm "claude-code/sonnet"
                :agent-roots [(str dir "/.brainyard/agents")] :builtin-agents? false}
        new! (fn [& args] (let [code (atom nil)
                                out (with-out-str (reset! code (#'main/agent-command (main/parse-args (into ["agent" "new"] args)) config)))]
                            {:code @code :out out}))
        adir #(io/file dir ".brainyard" "agents" %)]
    (testing "the ReAct template, the default: an instruction and the tools its model picks among"
      (let [{:keys [code out]} (new! "desk")]
        (is (= 0 code) out)
        (is (str/includes? out "wrote "))
        (is (str/includes? (slurp (io/file (adir "desk") "instruction.md")) "You are desk."))
        (let [spec (edn/read-string (slurp (io/file (adir "desk") "agent.edn")))]
          (is (= ["read-file"] (:tools spec)))
          (is (true? (get-in spec [:config :compact-saved-tool-args?])) "a user tool's arguments listed (byj-v61p)"))))
    (testing "the loop template: its own loop and a predictor, named for it, checked as its turns run them"
      (let [{:keys [code]} (new! "triage" "loop" "--json")
            r (json/read-str (:out (new! "triage2" "loop" "--json")))]
        (is (= 0 code))
        (is (.isFile (io/file (adir "triage") "predictors" "user" "triage" "answer.edn")) "named for the agent (byj-payl.10)")
        (is (= "loop" (get-in r [:written :template])))
        (is (= [] (get-in r [:loop :problems])))
        (is (= 0 (get-in r [:status :missing])))))
    (testing "each template's own cases pass as written"
      (doseq [n ["desk" "triage"]]
        (let [code (atom nil)
              out (with-out-str (reset! code (#'main/agent-command (main/parse-args ["agent" "test" n]) config)))]
          (is (= 0 @code) out))))
    (testing "an agent from the loop template answers, on the mock provider"
      (let [{:keys [out exit]} (run-main "-p" "mock" "-C" dir "ask" "--agent" "triage" "hello")]
        (is (nil? exit))
        (is (str/includes? out "hello"))))
    (testing "nothing is written for a name already there, a name that is not one, or a template there is not"
      (is (= 1 (:code (new! "desk"))))
      (is (= 1 (:code (new! "Not A Name"))))
      (is (= 1 (:code (new! "other" "nosuch"))))
      (is (not (.exists (adir "other")))))))

(deftest an-agents-declared-inputs-are-on-its-blackboard-when-its-loop-is-checked
  ;; byj-tfc4: what a caller hands an agent is a key its loop reads from the
  ;; start, as :question is; checked without it, the read looked like a typo
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-agent-inputs-" (System/nanoTime))) .mkdirs))
        adir (doto (io/file dir ".brainyard" "agents" "k") .mkdirs)]
    (spit (io/file adir "agent.edn") (pr-str {:instruction "x" :tools [] :loop "loop.edn"
                                             :inputs [[:order-id {:desc "the order"} :string]]}))
    (spit (io/file adir "loop.edn") (pr-str '[:sequence {:id :k/turn}
                                              [:action {:id :k/say :fn :mem/join :in {:a :order-id} :out {:answer :x}}]]))
    (is (str/starts-with? (:out (run-main "-p" "mock" "-C" dir "loops" "check" "--agent" "k")) "ok — "))
    (let [r (json/read-str (:out (run-main "-p" "mock" "-C" dir "agent" "check" "k" "--json")))]
      (is (= [] (get-in r [:loop :problems]))))))

(deftest an-agents-part-formats-are-there-for-a-person-to-read
  ;; byj-zk1i.3: byj loops format gave a person the loop's format; every
  ;; other part's was in a prompt the model reads or in an RFC
  (let [dir (.getPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "by-agent-format-" (System/nanoTime))) .mkdirs))
        config {:project-dir dir :working-dir dir :agent-roots [(str dir "/.brainyard/agents")] :builtin-agents? false}
        fmt (fn [& words] (let [code (atom nil)
                                out (with-out-str (reset! code (#'main/agent-command (main/parse-args (into ["agent" "format"] words)) config)))]
                            {:code @code :out out}))]
    (testing "with no kind, the kinds"
      (let [{:keys [code out]} (fmt)]
        (is (= 0 code))
        (is (every? #(str/includes? out (str "  " %)) ["predictor" "tool" "case" "slot"]))))
    (testing "each kind says where its file goes"
      (is (str/includes? (:out (fmt "predictor")) "predictors/user/<agent>/<name>.edn"))
      (is (str/includes? (:out (fmt "case")) "tests/<id>.edn"))
      (is (str/includes? (:out (fmt "tool")) "tools/<name>.clj")))
    (testing "a tool's is followed by the Tool Lisp its body is written in"
      (is (str/includes? (:out (fmt "tool")) (str/trim (first (str/split-lines (toolbox/language)))))))
    (testing "a slot's lists the slots of the loop, each with its contract"
      (let [out (:out (fmt "slot"))]
        (is (str/includes? out ":react/ext-answer-check"))
        (is (str/includes? out "on-failure :fail"))))
    (testing "no such part: exit 1"
      (is (= 1 (:code (binding [*err* (java.io.StringWriter.)] (fmt "nosuch"))))))))

(deftest a-saved-agent-is-checked-whole-by-name
  ;; byj-payl.4: byj agent check read a JSON spec and said nothing of a saved
  ;; agent's loop, nor of a user tool whose body calls what the agent cannot
  ;; reach — both found only when a turn failed
  (let [dir (.getPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "by-agent-whole-" (System/nanoTime))) .mkdirs))
        tools (doto (io/file dir ".brainyard" "tools") .mkdirs)
        agent! (fn [n spec & [files]]
                 (let [d (doto (io/file dir ".brainyard" "agents" n) .mkdirs)]
                   (spit (io/file d "agent.edn") (pr-str spec))
                   (doseq [[f text] files] (spit (io/file d f) text))))
        config {:project-dir dir :working-dir dir :default-lm "claude-code/sonnet"
                :agent-roots [(str dir "/.brainyard/agents")] :builtin-agents? false}
        check (fn [n] (let [code (atom nil)
                            out (with-out-str (reset! code (#'main/agent-command (main/parse-args ["agent" "check" n "--json"]) config)))]
                        {:code @code :r (json/read-str out)}))]
    (spit (io/file tools "note.edn") (pr-str {:name "note" :description "Write a note." :input-schema [:map [:text :string]]}))
    (spit (io/file tools "note.clj") "(fn [{:keys [text]}] (write-file {:path \"note.txt\" :content text}))")
    (agent! "clerk" {:instruction "You keep notes." :tools ["user$tool$note"]})
    (agent! "denied" {:instruction "You keep notes." :tools ["user$tool$note"] :deny-tools ["write-file"]})
    (agent! "looped" {:instruction "x" :tools ["read-file"] :loop "loop.edn"}
            {"loop.edn" (pr-str '[:sequence {:id :l/turn}
                                  [:action {:id :l/ask :fn :predictor/run :predictor "user/nosuch"
                                            :in {:text :question} :out {:answer :label}}]])})
    (testing "a saved agent that reaches what it needs checks clean, its body's call delegated"
      (let [{:keys [code r]} (check "clerk")]
        (is (= 0 code))
        (is (= [] (:blocked-calls r)))
        (is (= :writes (keyword (:level r))))))
    (testing "a user tool whose body calls what the agent denies is said, and fails the check"
      (let [{:keys [code r]} (check "denied")]
        (is (= 1 code))
        (is (= [{:tool "user$tool$note" :calls ["write-file"]}] (:blocked-calls r)))))
    (testing "a saved agent's own loop is checked as its turns run it"
      (let [{:keys [code r]} (check "looped")]
        (is (= 1 code))
        (is (str/ends-with? (get-in r [:loop :path]) "looped/loop.edn"))
        (is (some #(str/includes? (:problem %) "user/nosuch") (get-in r [:loop :problems])))
        (is (= 1 (get-in r [:status :missing])))))
    (testing "each part of it is read as its turns read it, and a part that does not read fails the check (byj-zk1i.1)"
      (agent! "parted" {:instruction "x" :tools ["read-file"]})
      (let [f (io/file dir ".brainyard" "agents" "parted" "tests" "broken.edn")]
        (io/make-parents f)
        (spit f "[:not a case"))
      (let [{:keys [code r]} (check "parted")]
        (is (= 1 code))
        (is (= [{:part "case" :file "tests/broken.edn"}] (mapv #(select-keys % [:part :file]) (:part-problems r))))))
    (testing "a ReAct agent's own slot attachments are checked in the loop they go into"
      (agent! "slotted" {:instruction "x" :tools ["read-file"]})
      (let [ext (doto (io/file dir ".brainyard" "agents" "slotted" "loops" "ext") .mkdirs)]
        (spit (io/file ext "attach.edn") (pr-str {:react/ext-after-tools ["ask"]}))
        (spit (io/file ext "ask.edn") (pr-str [:action {:id :s/ask :fn :predictor/run :predictor "user/nosuch"
                                                        :in {:text :question} :out {:x :label}}])))
      (let [{:keys [code r]} (check "slotted")]
        (is (= 1 code))
        (is (= "brainyard/loops/react.edn" (get-in r [:loop :path])))
        (is (some #(str/includes? (:problem %) "user/nosuch") (get-in r [:loop :problems])))))
    (testing "an agent's own tool counts in its reach, as its turns are given it (byj-pg1q)"
      (agent! "owner" {:instruction "x" :tools ["read-file"]})
      (let [t (doto (io/file dir ".brainyard" "agents" "owner" "tools") .mkdirs)]
        (spit (io/file t "jot.edn") (pr-str {:name "jot" :description "Write a note." :input-schema [:map [:text :string]]}))
        (spit (io/file t "jot.clj") "(fn [{:keys [text]}] (write-file {:path \"jot.txt\" :content text}))"))
      (let [{:keys [code r]} (check "owner")
            reach (agent-reach/agent-reach config "owner")]
        (is (= 0 code))
        (is (= :writes (keyword (:level r))) "it writes nothing by its :tools alone, and had checked as reading")
        (is (= ["user$tool$owner$jot"] (:writes r)))
        (is (some #{"user$tool$owner$jot"} (:tool-names r)))
        (is (= (:writes reach) (:writes r)) "byj agent --name says the same")))
    (testing "an agent nobody defines is said"
      (let [{:keys [code r]} (check "nosuch")]
        (is (= 1 code))
        (is (false? (:valid r)))))))

(deftest an-agent-spec-is-checked-before-anyone-writes-it
  ;; byj-cdj9: a program writing a spec for a person (the workbench's
  ;; assistants) checks it first: a :tools glob reaching nothing was silently
  ;; nothing
  (let [dir (.getPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "by-agent-check-" (System/nanoTime))) .mkdirs))
        config {:project-dir dir :working-dir dir :default-lm "claude-code/sonnet"
                :mcp-servers {:mail {:command "true"}}}
        spec {"name" "probe" "instruction" "You read and report." "description" "reads"
              "tools" ["read-file" "web-*" "mcp$mail$*" "mcp$nosuch$*" "skill$no-such-skill"]
              "config" {"bash-allow-commands" ["git"]}}
        check #(agent-reach/check config (agent-reach/spec-of %))
        run (fn [spec]
              (let [code (atom nil)
                    out (binding [*in* (java.io.BufferedReader. (java.io.StringReader. (json/write-str spec)))]
                          (with-out-str (reset! code (#'main/agent-command (main/parse-args ["agent" "check" "--json"]) config))))]
                {:code @code :r (json/read-str out)}))]
    (testing "its reach, the tools it resolves to, and the globs that reach nothing"
      (let [r (check spec)]
        (is (:valid r))
        (is (not (:exists r)))
        (is (= ["mcp$nosuch$*" "skill$no-such-skill"] (:unmatched r))
            "a connector set up here is reached though its server is not running; one not set up, and a skill not installed, are not")
        (is (some #{"read-file"} (:tool-names r)))
        (is (some #{"web-search"} (:tool-names r)))
        (is (not (some #{"bash"} (:tool-names r))) "its :tools name no shell")
        (is (= ["mail"] (:services r)))
        (is (= :writes (:level r)) "the mail server's tools may change something there")))
    (testing "a spec loading would refuse says why, and resolves nothing"
      (let [r (check {"name" "Not A Name"})]
        (is (false? (:valid r)))
        (is (seq (:errors r)))
        (is (= [] (:tool-names r)))))
    (testing "one of a name already defined says where"
      (let [d (doto (io/file dir ".brainyard" "agents" "probe") .mkdirs)]
        (spit (io/file d "agent.edn") "{:name \"probe\"}")
        (spit (io/file d "instruction.md") "Old words.")
        (let [r (check spec)]
          (is (:exists r))
          (is (str/includes? (:defined-in r) "probe")))))
    (testing "the command: JSON on stdin, exit 1 while a glob reaches nothing, 0 once none does"
      (let [{:keys [code r]} (run spec)]
        (is (= 1 code))
        (is (= ["mcp$nosuch$*" "skill$no-such-skill"] (:unmatched r))))
      (is (= 0 (:code (run (assoc spec "tools" ["read-file" "mcp$mail$*"]))))))
    (testing "byj ask --agent-spec takes the spec's persona, as --agent a saved one's"
      (let [f (io/file dir "spec.json")
            _ (spit f (json/write-str (assoc spec "tools" ["read-file"])))
            base (#'main/with-persona {:config config :lm {:provider :mock}} {:agent-spec (.getPath f)})]
        (is (= "You read and report." (get-in base [:config :agent-instruction])))
        (is (= ["read-file"] (get-in base [:config :visible-tools])))))))

(deftest each-session-in-a-window-logs-as-itself
  ;; byj-gly.387: a session started in the window after the first logged its
  ;; events under the FIRST session's id — the bus was built from the run's config
  (let [dir (.getCanonicalPath (doto (io/file "target/main-test/bus-per-session") .mkdirs))
        built-for (atom [])
        base {:config {:working-dir dir :project-dir dir :session-id "first-1" :persist-session? false
                       :max-iterations 2}
              :lm {:provider :mock :format :mock :responses (fn [_] "{\"reasoning\":\"r\",\"tool-calls\":[],\"answer\":\"ok\"}")}
              :event-bus-for (fn [cfg viewer] (swap! built-for conj (:session-id cfg)) viewer)}
        {:keys [renderer session-fn session-id]} (#'main/tui-session {} base (atom :auto) false {})]
    ((:end-input! renderer))
    (session-fn)
    (is (not= "first-1" session-id) "a second session has an id of its own")
    (is (= [session-id] @built-for) "and its event bus was built for that id, not the first session's")))

(deftest a-sessions-rails-are-the-runs-kept-ones
  ;; byj-gly.457: the store the run reads hands each session's renderer the
  ;; rails as they were left and its views their folds, and keeps what changes
  (let [dir (.getCanonicalPath (doto (io/file "target/main-test/kept-rails") .mkdirs))
        f (rail-state/file dir)
        _ (io/make-parents f)
        _ (spit f (pr-str {:frame {:left {:open? true :view 0 :cols 30} :right {:open? false :view 0}}
                           :folds {:stack/folded #{"Project"}}}))
        store (rail-state/store dir)
        base {:config {:working-dir dir :project-dir dir :session-id "kept-1" :persist-session? false
                       :max-iterations 2}
              :lm {:provider :mock :format :mock :responses (fn [_] "{\"reasoning\":\"r\",\"tool-calls\":[],\"answer\":\"ok\"}")}}
        {:keys [renderer]} (#'main/tui-session {:rails-store store} base (atom :auto) false {})
        c (:cells renderer)
        stack (first (get-in c [:rail-views :left]))
        heading (first ((:items stack)))]
    (is (= "▸ Project" (:label heading)) "Project folded, as it was left")
    (tui/resize! c {:w 200 :h 30})
    (is (true? (get-in @(:rails c) [:left :open?])) "the left rail open, as it was left")
    (is (= 30 (get-in @(:rails c) [:left :cols])))
    ((:act stack) heading)
    (swap! (:rails c) assoc-in [:left :cols] 34)
    (is (= {:frame {:left {:open? true :view 0 :cols 34} :right {:open? false :view 0}}
            :folds {:stack/folded #{}}}
           (edn/read-string (slurp f)))
        "what changed is kept in the file")
    ((:end-input! renderer))))

;; --- where the command stands (byj-gly.420) -----------------------------------------

(deftest options-stand-before-the-command-as-after-it
  (let [cmd (fn [& args] (select-keys (main/parse-args (vec args)) [:command :questions :working-dir :provider :model]))]
    (testing "after it, as always"
      (is (= {:command :turns :questions ["list"] :working-dir "/tmp/x"} (cmd "turns" "list" "-C" "/tmp/x"))))
    (testing "before it, as git -C DIR status: once this asked the default model \"eval exam\""
      (is (= {:command :turns :questions ["list"] :working-dir "/tmp/x"} (cmd "-C" "/tmp/x" "turns" "list")))
      (is (= {:command :run :questions [] :provider :mock :model "mock"} (cmd "-p" "mock" "-m" "mock" "run"))))
    (testing "an option's value is never taken for the command"
      (is (= {:command :ask :questions ["hi"] :model "ask"} (cmd "-m" "ask" "--prompt" "hi"))))
    (testing "a word that names no command is one byj does not have, never a question (byj-gxh)"
      (let [unknown #(:unknown-command (main/parse-args (vec %&)))]
        (is (= "explain" (unknown "-C" "/tmp/x" "explain" "run")) "run, after it, is a word, not the command")
        (is (= "what" (unknown "what" "is" "this")))
        (is (= "eval" (unknown "eval" "exam")) "Share's commands are not byj's (RFC-070 D4)"))
      (is (= {:command :ask :questions ["turns"]} (cmd "ask" "turns")) "ask named, the next word is its question"))
    (testing "nothing but options is run"
      (is (= :run (:command (main/parse-args ["-V"]))))
      (is (= :run (:command (main/parse-args [])))))))

;; --- run is the default; --prompt asks (byj-4dx) ---------------------------------

(deftest run-is-the-default-and-prompt-asks-one-question
  (let [cmd (fn [& args] (select-keys (main/parse-args (vec args)) [:command :questions :provider :errors]))]
    (testing "byj alone is a session; its first questions are -q's, a turn each, never bare words (byj-gxh)"
      (is (= {:command :run :questions []} (cmd)))
      (is (= {:command :run :questions ["fix it"]} (cmd "-q" "fix it")))
      (is (= {:command :run :questions ["fix it" "then this"]} (cmd "run" "-q" "fix it" "--question" "then this")))
      (is (= "fix" (:unknown-command (main/parse-args ["fix" "it"]))) "a word that names no command is one byj does not have")
      (is (= ["byj run takes its first question by -q, not as words: byj run -q \"fix it\""]
             (:errors (cmd "run" "fix" "it")))))
    (testing "--prompt is ask: one question, answered and done, as `claude -p`"
      (is (= {:command :ask :questions ["hi"]} (cmd "--prompt" "hi")))
      (is (= {:command :ask :questions ["hi"]} (cmd "run" "--prompt" "hi")) "run named, --prompt still asks")
      (is (= {:command :ask :questions ["hi"]} (cmd "ask" "--prompt" "hi")))
      (is (= {:command :ask :questions ["hi"] :provider :mock} (cmd "-p" "mock" "--prompt" "hi"))
          "-p is still --provider, brainyard's"))
    (testing "--attach with no command is ask, the only command it means anything to"
      (is (= :ask (:command (main/parse-args ["-A" "s1" "q"]))))
      (is (= :ask (:command (main/parse-args ["--attach" "s1" "-q" "q"])))))
    (testing "what --prompt cannot mean is said, before anything runs"
      (is (= ["--prompt needs the question: --prompt TEXT"] (:errors (cmd "--prompt"))))
      (is (= ["--prompt asks one question, not `session`: byj --prompt TEXT"]
             (:errors (cmd "session" "list" "--prompt" "q")))))))

(deftest session-and-agent-are-singular-and-answer-to-their-old-names
  ;; byj-gly.435: `session` and `agent`; `sessions` (brainyard's) and
  ;; `agents` still reach them, for scripts and a byj-share asking by the old name
  (let [cmd (fn [& args] (select-keys (main/parse-args (vec args)) [:command :questions]))]
    (is (= {:command :session :questions ["list"]} (cmd "session" "list")))
    (is (= {:command :session :questions ["list"]} (cmd "sessions" "list")))
    (is (= {:command :agent :questions ["explore"]} (cmd "agent" "explore")))
    (is (= {:command :agent :questions ["explore"]} (cmd "agents" "explore")))
    ;; byj-84c: `project`, one with brainyard's `projects`, which still reaches it
    (is (= {:command :project :questions ["list"]} (cmd "project" "list")))
    (is (= {:command :project :questions ["list"]} (cmd "projects" "list")))
    (is (= "what" (:unknown-command (main/parse-args ["what" "sessions"]))) "only as the command")))

(deftest the-help-is-the-commands-wherever-the-options-stand
  ;; byj-gly.436: the help read its command off the raw args, stopping at the
  ;; first option, so `byj -p mock session -h` printed the top page
  (let [help #(with-out-str (apply #'main/main* %&))]
    (is (str/starts-with? (help "session" "-h") "NAME:\n byj session - "))
    (is (str/starts-with? (help "-p" "mock" "session" "-h") "NAME:\n byj session - ") "an option and its value before it")
    (is (str/starts-with? (help "-C" "/tmp/x" "sessions" "list" "-h") "NAME:\n byj session list - ") "and a subcommand, by the old name")
    (is (str/starts-with? (help "-p" "mock" "-h") "NAME:\n byj - ") "no command: the top page")
    (is (str/starts-with? (help "what" "is" "this" "-h") "NAME:\n byj - ") "a question names no command")))

(defn- run-main
  "`byj args…` in this process: `{:exit :out :err}`, the exit the code
  `main/*exit*` was handed, nil for none (byj-gly.442: these ran byj as a
  process, seven seconds of the serial suite)."
  [& args]
  (let [err (java.io.StringWriter.)
        code (atom nil)
        out (with-out-str
              (binding [*err* err
                        main/*exit* (fn [c] (throw (ex-info "exit" {::exit c})))]
                (try (apply #'main/main* args)
                     (catch clojure.lang.ExceptionInfo e
                       (if-let [c (::exit (ex-data e))] (reset! code c) (throw e))))))]
    {:exit @code :out out :err (str err)}))

(deftest a-command-never-sandboxed-refuses-the-sandbox-flags
  (testing "acp and update say so and run nothing (byj-1v78.58)"
    (doseq [[args flag] [[["--sandbox" "acp"] "--sandbox"]
                         [["--sandbox-no-network" "update" "--check"] "--sandbox-no-network"]]]
      (let [{:keys [exit err]} (apply run-main args)]
        (is (= 2 exit))
        (is (str/includes? err (str "does not take " flag))))))
  (testing "a flag that does nothing without --sandbox is told"
    (is (:warn (#'main/unsandboxed-words {:command :ask :sandbox-no-network true} (constantly nil))))
    (is (nil? (#'main/unsandboxed-words {:command :ask :sandbox-no-network true} {"BY_SANDBOX" "1"}))))
  (testing "ask --attach only sends to another session"
    (is (:refuse (#'main/unsandboxed-words {:command :ask :attach "s" :sandbox true} (constantly nil)))))
  (testing "the commands that reach the relaunch are left to it"
    (doseq [opts [{:command :run} {:command :ask} {:command :programs}
                  {:command :loops :questions ["check"]}]]
      (is (nil? (#'main/unsandboxed-words (assoc opts :sandbox true) (constantly nil))))))
  (testing "BY_SANDBOX is told, not refused, and a sandboxed child hears nothing"
    (is (:warn (#'main/unsandboxed-words {:command :update} {"BY_SANDBOX" "1"})))
    (is (nil? (#'main/unsandboxed-words {:command :update :sandbox true} {"BY_SANDBOX_CHILD" "1"})))))

;; byj-br8z: bypass is the person's to choose, not an agent's for a byj it starts
(deftest bypass-is-taken-from-a-person-and-not-from-an-agents-shell
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "bypass-flag-" (System/nanoTime))) .mkdirs))
        byj #(run-main "-C" dir "-p" "mock" "--permission-mode" % "--print-config")]
    (testing "a person's flag sets it"
      (with-redefs [brainyard.effect/tool-shell? (constantly false)]
        (is (re-find #"(?m)^:permission-mode +caller +:bypass" (:out (byj "bypass"))))))
    (testing "from a shell an agent started it is refused, and any other mode is not"
      (with-redefs [brainyard.effect/tool-shell? (constantly true)]
        (let [{:keys [exit out err]} (byj "bypass")]
          (is (= 2 exit))
          (is (= "" out) "nothing ran")
          (is (str/includes? err "a person's to choose")))
        (is (re-find #"(?m)^:permission-mode +caller +:ask-each-time" (:out (byj "ask-each-time"))))))))

;; byj-oryr: a run in bypass could not be told from any other by its output
(deftest a-runs-output-names-its-permission-mode
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "mode-said-" (System/nanoTime))) .mkdirs))]
    (with-redefs [brainyard.effect/tool-shell? (constantly false)]
      (doseq [m ["bypass" "auto-approve"]]
        (let [{:keys [out err]} (run-main "-C" dir "ask" "-p" "mock" "--permission-mode" m "-v" "--json" "hi")]
          (is (= m (:permission-mode (json/read-str out))))
          (is (str/includes? err (str " · permission mode " m " · "))))))))

;; --- no model provider ready: the mock (byj-1uqz) -------------------------------------

(deftest a-question-naming-no-provider-is-answered-by-the-mock-while-none-is-ready
  ;; a project of its own outside this repository, so its turns are kept there (byj-gly.88)
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "fallback-ask-" (System/nanoTime))) .mkdirs))]
    (with-redefs [launch/fallback-reason (fn [p _] (str "no model provider is ready — " (name p) " needs a sign-in to Claude Code"))]
      (let [{:keys [out err]} (run-main "-C" dir "ask" "hello there")]
        (testing "the answer on stdout is the mock's echo"
          (is (str/starts-with? out "(mock) hello there")))
        (testing "why, and what to set up, on stderr"
          (is (str/includes? err "answered by the mock: no model provider is ready — claude-code needs a sign-in to Claude Code"))
          (is (str/includes? err "set up claude-code: install it")))))
    (testing "-p names one: asked as named, nothing said"
      (with-redefs [launch/fallback-reason (fn [_ _] "no model provider is ready")]
        (let [{:keys [out err]} (run-main "-C" dir "-p" "mock" "ask" "hi")]
          (is (str/starts-with? out "(mock) hi"))
          (is (not (str/includes? err "answered by the mock"))))))))

(deftest the-hook-installs-are-named-for-their-agents
  ;; `byj hook claude-settings` beside `byj hook codex-flags`; `settings`, its
  ;; name in v0.3.18 and v0.3.19, still answers for a script written then
  (let [{:keys [exit out]} (run-main "hook" "claude-settings")]
    (is (= 0 exit))
    (is (str/includes? out "\"PreToolUse\""))
    (is (str/includes? out "hook pretooluse"))
    (is (str/includes? out "--unix-socket") "the command asks byj hook serve first (byj-ywp)"))
  (is (= (:out (run-main "hook" "claude-settings")) (:out (run-main "hook" "settings"))))
  (let [{:keys [exit err]} (run-main "hook" "bogus")]
    (is (= 2 exit))
    (is (str/includes? err "pretooluse, serve, claude-settings, codex-flags"))))

(deftest an-interrupt-before-there-is-a-turn-to-cancel-still-cancels-it
  ;; byj-1v78.86: the turn is put together on the calling thread; a ctrl-c
  ;; then was dropped, and the answer waited for
  (let [interrupt! (atom nil)]
    (with-redefs [brainyard.effect/on-interrupt (fn [handler f] (reset! interrupt! handler) (f))
                  brainyard.agent/ask-task (fn [_ _]
                                             (fn [_ failure]
                                               (@interrupt!)
                                               #(failure (InterruptedException. "cancelled"))))]
      (binding [*err* (java.io.StringWriter.)]
        (is (= {:error "cancelled" :terminated-by :cancelled}
               (deref (future (#'main/ask-cancellably "hi" {})) 5000 :hung)))))))

(deftest one-question-takes-up-no-session
  ;; byj-1v78.90: `byj --prompt q --resume ID` answered without the history
  (doseq [args [["--prompt" "q" "--resume" "x"] ["ask" "--resume-latest" "q"] ["ask" "--serve" "q"]]]
    (let [{:keys [exit out err]} (apply run-main "-p" "mock" args)]
      (is (= 2 exit) (pr-str args))
      (is (str/includes? err "does not take --") (pr-str args))
      (is (str/blank? out))))
  (is (str/includes? (:out (run-main "-p" "mock" "ask" "--json" "--resume" "x" "q")) "\"error\"")))

(deftest an-unknown-option-stops-every-command
  ;; byj-gly.437: the check stood after the commands that need no session,
  ;; so `byj --bogus agent` listed the agents and said nothing of --bogus; a
  ;; regression lists agents or sessions, never asks a model
  (doseq [args [["--bogus" "agent"] ["session" "list" "--bogus"]]]
    (let [{:keys [exit out err]} (apply run-main args)]
      (testing (str/join " " args)
        (is (= 2 exit))
        (is (str/starts-with? err "unknown option --bogus"))
        (is (str/ends-with? (str/trim err) "unknown option --bogus") "and under the help, which is longer than a screen (byj-1v78.84)")
        (is (str/includes? err (str "byj " (first (remove #(str/starts-with? % "-") args)))) "with the command's help")
        (is (str/blank? out) "and nothing of the command's own")))))

(deftest an-unknown-provider-is-a-usage-error-before-any-model
  ;; byj-c4j3: it reached llm/create-lm and ended in a stack trace
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-provider-" (System/nanoTime))) .mkdirs))
        made (atom 0)
        make launch/make-lm
        says "unknown provider \"not-a-provider\" — one of: anthropic, bedrock, claude-code, codex"]
    (with-redefs [launch/make-lm (fn [& args] (swap! made inc) (apply make args))]
      (testing "--json: the error as data"
        (let [{:keys [exit out err]} (run-main "-C" dir "ask" "-p" "not-a-provider" "-m" "x" "--json" "This must not call a model")]
          (is (= 2 exit))
          (is (str/includes? (str (:error (json/read-str out))) says))
          (is (not (str/includes? (str out err) "Unhandled exception")))))
      (testing "in words otherwise, whatever the command"
        (doseq [args [["ask" "-p" "not-a-provider" "hi"] ["-p" "not-a-provider"] ["-p" "not-a-provider" "acp"]]]
          (let [{:keys [exit out err]} (apply run-main "-C" dir args)]
            (is (= 2 exit))
            (is (str/starts-with? err (str "byj: " says)))
            (is (str/blank? out)))))
      (is (zero? @made) "no model was made to call")
      (testing "one it has goes on to the answer"
        (is (str/includes? (:out (run-main "-C" dir "ask" "-p" "mock" "--json" "hi")) "(mock) hi"))
        (is (= 1 @made))))))

(deftest print-tree-says-where-each-loop-was-found
  ;; RFC-071, byj-ng7.1: the project's own loop is found before the bundled
  ;; one, and --print-tree says which, as EDN comments so it still reads
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-print-tree-" (System/nanoTime))) .mkdirs))
        f (io/file dir ".brainyard" "loops" "react.edn")
        print-tree #(:out (run-main "-C" dir "--print-tree" "--loop" %))]
    (let [out (print-tree "session")]
      (is (str/starts-with? out ";; session — bundled, brainyard/loops/session.edn\n;; brainyard/loops/react.edn — bundled, brainyard/loops/react.edn\n"))
      (is (vector? (edn/read-string out)) "the rest is the tree"))
    (io/make-parents f)
    (spit f (pr-str [:action {:id :mine :fn :react/terminated? :based-on {:loop "react" :hash "abcdef012345" :byj "v9"}}]))
    (let [out (print-tree "session")]
      (is (str/includes? out (str ";; brainyard/loops/react.edn — the project's " (.getPath f)
                                  ", based on the bundled react abcdef012345 (byj v9)\n")))
      (is (str/includes? out ":id :mine") "and the tree it prints is the one that runs"))))

(deftest a-loop-is-checked-under-loops-and-flow-is-its-old-name
  ;; byj-6b9o: byj flow checked, inspected and edited a loop and byj loops
  ;; measured one, while a workflow (RFC-076) is another thing; the six are
  ;; loops' now, and flow still answers for the scripts that say it
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-loops-author-" (System/nanoTime))) .mkdirs))
        byj #(apply run-main "-p" "mock" "-C" dir %&)]
    (try
      (let [now (byj "loops" "check")
            old (byj "flow" "check")]
        (is (str/starts-with? (:out now) "ok — ") "the ReAct loop, checked")
        (is (= (:out now) (:out old)) "flow is the same command"))
      (is (str/includes? (:out (byj "flow" "format")) "## The seven node kinds"))
      (let [{:keys [exit err]} (byj "loops" "nosuch")]
        (is (= 2 exit))
        (is (str/includes? err "check, status, brief, probe, patch, format, tasks build")))
      (finally (run! #(.delete ^java.io.File %) (reverse (file-seq (io/file dir))))))))

(deftest an-agents-own-loop-and-predictors-are-seen-where-it-is-checked
  ;; byj-payl.7: an agent's predictors/ was searched by its turns and by
  ;; nothing else — loops check called its predictors not found, --print-tree
  ;; printed the bundled loop, --print-predictor threw, programs list left
  ;; them out — and its turns lost the project's predictors besides
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-agent-loop-" (System/nanoTime))) .mkdirs))
        adir (io/file dir ".brainyard" "agents" "tri")
        loop-file (.getPath (io/file adir "loop.edn"))
        spec (fn [id] {:id id :strategy :predict :instructions "Classify."
                       :inputs [[:text {:desc "t"} :string]] :outputs [[:label {:desc "l"} :string]]})
        byj #(apply run-main "-p" "mock" "-C" dir %&)]
    (.mkdirs (io/file adir "predictors" "user"))
    (.mkdirs (io/file dir ".brainyard" "predictors" "user"))
    (spit (io/file adir "agent.edn") (pr-str {:instruction "You triage." :tools ["read-file"] :loop "loop.edn"}))
    (spit (io/file adir "predictors" "user" "classify.edn") (pr-str (spec "user/classify")))
    ;; the project's own, which the agent's loop uses too
    (spit (io/file dir ".brainyard" "predictors" "user" "shared.edn") (pr-str (spec "user/shared")))
    (spit loop-file (pr-str '[:sequence {:id :tri/turn}
                              [:action {:id :tri/classify :fn :predictor/run :predictor "user/classify"
                                        :in {:text :question} :out {:label :label}}]
                              [:action {:id :tri/shared :fn :predictor/run :predictor "user/shared"
                                        :in {:text :label} :out {:answer :label}}]]))
    (testing "loops check of the agent's own loop file is a check of that agent, flag or none"
      (is (str/starts-with? (:out (byj "loops" "check" loop-file)) "ok — "))
      (is (str/starts-with? (:out (byj "loops" "check" "--agent" "tri")) "ok — ") "its own loop when no tree is named"))
    (testing "loops status sees both predictors ready"
      (let [out (:out (byj "loops" "status" "--agent" "tri"))]
        (is (str/includes? out "2 ready · 0 missing"))))
    (testing "loops brief takes the node alone when the agent names the tree"
      (is (str/includes? (:out (byj "loops" "brief" "--agent" "tri" ":tri/classify")) ":tri/classify")))
    (testing "loops format prints the loop format a model reads through loop$format (byj-payl.8)"
      (let [out (:out (byj "loops" "format"))]
        (is (str/includes? out "## The seven node kinds"))
        (is (str/includes? out "## Worked example"))))
    (testing "an agent nobody defines is said, not checked as something else"
      (let [{:keys [exit err]} (byj "loops" "check" "--agent" "nosuch")]
        (is (= 1 exit))
        (is (str/includes? err "no agent named \"nosuch\""))))
    (testing "--print-tree with --agent prints the agent's loop"
      (is (str/includes? (:out (byj "--agent" "tri" "--print-tree")) ":tri/turn")))
    (testing "--print-predictor with --agent finds the agent's predictor"
      (let [{:keys [out exit]} (byj "--agent" "tri" "--print-predictor" "user/classify")]
        (is (nil? exit))
        (is (str/includes? out "user/classify"))))
    (testing "programs list names the agent's predictors, with the agent"
      (let [ps (:predictors (json/read-str (:out (byj "programs" "list" "--json"))))]
        (is (some #(= {:id "user/classify" :agent "tri"} (select-keys % [:id :agent])) ps))
        (is (some #(and (= "user/shared" (:id %)) (nil? (:agent %))) ps))))
    (testing "the agent's turns search its predictors first, then the project's and the person's"
      (let [{:keys [agent]} ((requiring-resolve 'brainyard.agents/spec-for)
                             {:project-dir dir :working-dir dir} "tri" nil)
            roots (:predictor-roots ((requiring-resolve 'brainyard.agents/persona-config) agent {:project-dir dir}))]
        (is (= (.getPath (io/file adir "predictors")) (first roots)))
        (is (= (.getAbsolutePath (io/file dir ".brainyard" "predictors")) (second roots)))))))

(deftest a-measurement-that-cannot-be-had-is-said-in-a-line
  ;; byj-gly.440: a model or a dataset programs eval cannot have was an
  ;; unhandled exception and its trace. On the mock provider, outside this
  ;; repository, so it spends nothing and leaves nothing here
  (let [dir (io/file (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-programs-" (System/nanoTime))) .mkdirs)))
        ;; a dataset is kept in the project's folder of the home (byj-3p0)
        ds ((requiring-resolve 'brainyard.programs/dataset-file) {:project-dir (.getPath dir)} "react/think-act" "one")
        byj #(apply run-main "-p" "mock" "-C" (str dir) "programs" %&)]
    (io/make-parents ds)
    (spit ds (pr-str {:examples [{:inputs {:question "q"} :labels {:answer "a"}}]}))
    (doseq [[args said] [[["eval" "react/think-act" "nosuch"] "programs eval: no dataset nosuch for react/think-act"]
                         [["eval" "react/think-act" "one" "--lm" "nosuch/x"] "programs eval: Unresolvable :lm nosuch/x"]
                         [["compile" "react/think-act" "nosuch"] "programs compile: no dataset nosuch"]]]
      (let [{:keys [exit err]} (apply byj args)]
        (testing (str/join " " args)
          (is (= 1 exit))
          (is (str/includes? err said) err)
          (is (not (str/includes? err "Unhandled exception"))))))
    (testing "--trials reaches the compile, and one that is no count starts none (byj-60wn.23)"
      (let [asked (atom [])]
        (with-redefs [brainyard.programs/compile-predictor (fn [_ _ _ opts] (swap! asked conj ((juxt :optimizer :trials) opts)) {})]
          (byj "compile" "react/think-act" "one" "--optimizer" "instruction-propose" "--trials" "3")
          (doseq [v ["0" "some"]]
            (let [{:keys [exit err]} (byj "compile" "react/think-act" "one" "--trials" v)]
              (is (= 2 exit) v)
              (is (str/includes? err "--trials needs a whole number above 0") err))))
        (is (= [["instruction-propose" 3]] @asked))))))

(deftest programs-build-dataset-builds-what-the-tool-builds
  ;; byj-pqln: RFC-021 said program$build-dataset was the CLI's too, and
  ;; `byj programs` had no such subcommand. Outside this repository, on the
  ;; mock provider, so it spends nothing
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-build-dataset-" (System/nanoTime))) .mkdirs))
        sink (eventlog/sink {:project-dir dir :working-dir dir :session-id "s1"})
        byj #(apply run-main "-p" "mock" "-C" dir "programs" %&)]
    (doseq [n [1 2 3]]
      (sink :predictor/call {:predictor-id "user/double" :inputs {:n (str n)} :outputs {:doubled (str (* 2 n))}}))
    (testing "the dataset eval and compile read, and its summary"
      (let [{:keys [exit out]} (byj "build-dataset" "user/double" "silver" "--json")
            r (json/read-str out)]
        (is (contains? #{nil 0} exit))
        (is (= [3 3 1] ((juxt :examples :records :sessions) r)) out)
        (is (.isFile (io/file (str (:path r)))))))
    (testing "--max-examples caps it"
      (is (= 1 (:examples (json/read-str (:out (byj "build-dataset" "user/double" "one" "--max-examples" "1" "--json")))))))
    (testing "nothing usable is said in a line, exit 1"
      (let [{:keys [exit err]} (byj "build-dataset" "user/nope" "x")]
        (is (= 1 exit))
        (is (str/includes? err "programs build-dataset: No usable prediction records for user/nope") err)
        (is (not (str/includes? err "Unhandled exception")))))))

(deftest byj-config-gives-the-settings-as-data-and-writes-as-config-set-does
  ;; byj-d9q: for the workbench's settings page. Only the project's file is
  ;; written; the person's own is read, as any run reads it
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-config-" (System/nanoTime))) .mkdirs))
        f (io/file dir ".brainyard" "config.edn")
        _ (io/make-parents f)
        _ (spit f "{:agent {:config {:max-iterations 30 :bogus 1 :show-recap? \"no\"}}}")
        cfg #(apply run-main "-C" dir "config" %&)
        item (fn [j k] (some #(when (= k (:key %)) %) (:items j)))]
    (testing "every key, its type, default, value, source and whether it may be written"
      (let [{:keys [exit out]} (cfg "--json")
            j (json/read-str out)]
        (is (= 0 exit))
        (is (= {:path (.getPath f) :exists true} (get-in j [:files :project])))
        (is (= {:key "max-iterations" :family "loop" :type "integer" :default 100 :value 30 :source "project"
                :doc "Iteration ceiling for one turn." :writable true :changed true :nextSession false
                ;; each scope's own value (byj-4t9n)
                :scopes {:project 30}}
               (item j "max-iterations")))
        (is (= ["default" "concise" "explanatory"] (:enum (item j "output-style"))))
        (is (= [false "permissions"] ((juxt :writable :family) (item j "permission-mode"))))
        (is (str/includes? (:whyNot (item j "permission-mode")) "permission key"))
        (is (= #{["unknown" "bogus"] ["wrong-value" "show-recap?"]}
               (set (map (juxt :kind :key) (filter #(= (.getPath f) (:file %)) (:problems j)))))
            "what a file held that was dropped, a key at a time")
        (is (some #(= {:id "claude-code" :defaultModel "opus" :efforts ["low" "medium" "high" "xhigh" "max"]} %) (get-in j [:choices :providers]))
            "each with the effort levels it takes (byj-zpx9)")
        (is (some #(= ["claude-code" "haiku" true] ((juxt :provider :model :light) %)) (get-in j [:choices :models])))
        (is (= ["auto" "ask-each-time" "auto-approve" "deny-by-default" "bypass"] (mapv :id (get-in j [:choices :permissionModes]))))))
    (testing "set: a JSON value as the key's type, through every check, with a snapshot"
      (let [{:keys [exit out]} (cfg "set" "max-iterations" "40" "--json")
            r (json/read-str out)]
        (is (= 0 exit))
        (is (= [true "max-iterations" 40 30 "project" (.getPath f)] ((juxt :ok :key :value :was :scope :file) r)))
        (is (.isFile (io/file (:snapshot r)))))
      (is (= "concise" (:value (json/read-str (:out (cfg "set" "output-style" "\"concise\"" "--json")))))
          "a keyword key's string")
      (is (= 0 (:exit (cfg "set" "output-style" "explanatory"))) "and a bare word, as config$set takes one")
      (is (= {:max-iterations 40 :output-style :explanatory}
             (select-keys (get-in (edn/read-string (slurp f)) [:agent :config]) [:max-iterations :output-style]))))
    (testing "refused as a session's /config refuses: a permission key, a wrong type, no such key"
      (doseq [[args stage] [[["tool-allow-tools" "[\"bash\"]"] "writable"]
                            [["max-iterations" "\"many\""] "schema"]
                            [["agent-lm-tiers" "\"just a string\""] "schema"]
                            [["no-such-key" "1"] "writable"]]]
        (let [{:keys [exit out]} (apply cfg "set" (concat args ["--json"]))]
          (is (= 1 exit))
          (is (= stage (:stage (json/read-str out))) (str args))))
      (is (str/includes? (:error (json/read-str (:out (cfg "set" "agent-lm-tiers" "\"just a string\"" "--json"))))
                         "got \"just a string\"")
          "the refusal names the value as it was given, not its first word (byj-ob0)")
      (is (nil? (get-in (edn/read-string (slurp f)) [:agent :config :tool-allow-tools])))
      (is (= 1 (:exit (cfg "set" "max-iterations" "1" "--scope" "everywhere")))))
    (testing "unset: the key gone from the file, its default in force again"
      (let [r (json/read-str (:out (cfg "unset" "max-iterations" "--json")))]
        (is (= [true true 40] ((juxt :ok :unset :was) r))))
      (is (not (contains? (get-in (edn/read-string (slurp f)) [:agent :config]) :max-iterations)))
      (is (= ["default" 100] ((juxt :source :value) (item (json/read-str (:out (cfg "--json"))) "max-iterations")))))
    (testing "without --json, as --print-config"
      (is (re-find #"max-iterations\s+default\s+100" (:out (cfg)))))))

(deftest a-command-byj-does-not-have-asked-for-as-data-is-refused-not-asked
  ;; byj-tyz: `byj deps -C DIR --json` on a byj without deps ran "deps" as a
  ;; question — a model's turn, a session saved — and exited 0
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-unknown-" (System/nanoTime))) .mkdirs))
        {:keys [exit out]} (run-main "-p" "mock" "nosuch" "-C" dir "--json")]
    (is (= 1 exit))
    (is (= {:error "unknown command nosuch"} (json/read-str out)))
    (is (not (.exists (io/file (brainyard.persist/state-dir {:project-dir dir} "sessions")))) "no turn ran, no session was saved"))
  (testing "without --json, said on stderr, exit 2, and how to ask instead (byj-gxh)"
    (let [{:keys [exit out err]} (run-main "-p" "mock" "what" "is" "this")]
      (is (= 2 exit))
      (is (= "" out))
      (is (str/includes? err "unknown command \"what\""))
      (is (str/includes? err "byj -q \"what is this\""))))
  (testing "a named command's, --prompt's, --attach's and -q's are questions still"
    (is (= :ask (:command (main/parse-args ["-A" "s1" "q"]))))
    (is (= [:run "nosuch"] ((juxt :command :unknown-command) (main/parse-args ["-C" "/tmp" "nosuch" "--json" "x"]))))
    (is (= [:ask nil] ((juxt :command :unknown-command) (main/parse-args ["ask" "what" "--json"]))))
    (is (= [:ask nil] ((juxt :command :unknown-command) (main/parse-args ["--prompt" "what" "--json"]))))
    (is (nil? (:unknown-command (main/parse-args ["-q" "what" "--json"]))))
    (is (= :deps (:command (main/parse-args ["deps" "--json"]))))))

(deftest byj-deps-gives-the-dependencies-as-data-and-writes-them-whole
  ;; byj-9dv: for the workbench's dependencies tab, which has no EDN of its own
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-deps-cli-" (System/nanoTime))) .mkdirs))
        deps! (fn [in & args] (with-in-str (or in "") (apply run-main "-C" dir "deps" args)))
        spec "{\"projects\": {\"up\": {\"path\": \"../no-such-dir\", \"kind\": \"upstream\"}},
               \"roles\": {\"design\": {}, \"implement\": {}},
               \"handoffs\": [{\"from\": \"design\", \"to\": \"implement\", \"gives\": [{\"kind\": \"note\"}]}]}"]
    (testing "no files: both said absent, nothing to check"
      (let [{:keys [exit out]} (deps! nil "--json")
            j (json/read-str out)]
        (is (= 0 exit))
        (is (= {:path (str dir "/.brainyard/deps.edn") :exists false} (get-in j [:files :spec])))
        (is (= [{} {} [] []] ((juxt :spec :local :checks :problems) j)))))
    (testing "write: the spec from JSON on stdin, then read as data"
      (let [{:keys [exit out]} (deps! spec "write" "--json")]
        (is (= 0 exit))
        (is (= {:ok true :file (str dir "/.brainyard/deps.edn") :snapshot nil} (json/read-str out))))
      (is (= :upstream (get-in (edn/read-string (slurp (io/file dir ".brainyard" "deps.edn"))) [:projects :up :kind])))
      (let [j (json/read-str (:out (deps! nil "--json")))]
        (is (= "upstream" (get-in j [:spec :projects :up :kind])))
        (is (= #{"project-missing" "never-reviewed" "unbound-role" "not-ready"} (set (map :kind (:checks j)))))))
    (testing "--local writes the machine's file"
      (is (= 0 (:exit (deps! "{\"bindings\": {\"design\": [\"s-1\"]}}" "write" "--local" "--json"))))
      (is (= {:design ["s-1"]} (:bindings (edn/read-string (slurp (deps/local-file dir)))))))
    (testing "refused: not JSON, a role that is not one; exit 1 and the stage"
      (is (= [1 "input"] (let [{:keys [exit out]} (deps! "{nope" "write" "--json")] [exit (:stage (json/read-str out))])))
      (is (= [1 "check"] (let [{:keys [exit out]} (deps! "{\"handoffs\": [{\"from\": \"a\", \"to\": \"b\"}]}" "write" "--json")]
                           [exit (:stage (json/read-str out))]))))
    (testing "without --json, a summary"
      (let [{:keys [exit out]} (deps! nil)]
        (is (= 0 exit))
        (is (str/includes? out "handoff design → implement"))))
    (is (= 2 (:exit (deps! nil "bogus"))))))

(deftest byj-workflow-gives-the-runs-as-data-and-keeps-a-verdict
  ;; byj-edw.4: the runs /workflow keeps, for a client
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-workflow-cli-" (System/nanoTime))) .mkdirs))
        wf! (fn [& args] (apply run-main "-C" dir "workflow" args))
        f (projects/runtime-path dir "workflow-runs" "1.edn")]
    (testing "no runs"
      (is (= {:runs []} (json/read-str (:out (wf! "runs" "--json")))))
      (is (str/includes? (:out (wf! "runs")) "No runs yet.")))
    (io/make-parents f)
    (spit f (pr-str {:n 1 :workflow :fix :status :done :work "make it fast" :stages [{:stage :implement :status :done}]
                     :log ["✓ implement — done"] :stopped "Every stage is done."}))
    (testing "as data, every run or one"
      (let [j (json/read-str (:out (wf! "runs" "--json")))]
        (is (= [{:n 1 :workflow "fix" :status "done" :work "make it fast" :stages [{:stage "implement" :status "done"}]
                 :log ["✓ implement — done"] :stopped "Every stage is done."}]
               (:runs j))))
      (is (= 1 (count (:runs (json/read-str (:out (wf! "runs" "1" "--json")))))))
      (is (= 1 (:exit (wf! "runs" "2" "--json"))) "a run there is not")
      (is (str/includes? (:out (wf! "runs")) "#1 fix — done — make it fast")))
    (testing "a verdict, kept with the run"
      (is (= {:ok true :run 1} (json/read-str (:out (wf! "verdict" "1" "pass" "looks" "good" "--json")))))
      (is (= "looks good" (:note (edn/read-string (slurp f)))))
      (is (= 1 (:exit (wf! "verdict" "1" "meh")))))
    (testing "a running run stopped from outside its session (byj-cm4.4)"
      (spit (projects/runtime-path dir "workflow-runs" "2.edn")
            (pr-str {:n 2 :workflow :fix :status :running :work "w" :stages [{:stage :implement :status :working}] :log []}))
      (is (= {:ok true :run 2} (json/read-str (:out (wf! "stop" "2" "not" "now" "--json")))))
      (let [r (edn/read-string (slurp (projects/runtime-path dir "workflow-runs" "2.edn")))]
        (is (= :stopped (:status r)))
        (is (= "not now" (:stopped r)))
        (is (= ["■ not now"] (:log r))))
      (is (= 1 (:exit (wf! "stop" "2"))) "it is not running now")
      (is (= 1 (:exit (wf! "stop" "1"))) "nor is a run that is done")
      (is (str/includes? (:out (wf! "stop" "1")) "Run #1 is not running: it is done.")))
    (is (= 2 (:exit (wf! "bogus"))))))

(deftest byj-doctor-json-gives-the-report-as-data
  ;; byj-mmd: for the workbench's Doctor panel. The machine is read through
  ;; seams here: no tool is run, no keychain or network asked
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-doctor-" (System/nanoTime))) .mkdirs))]
    (spit (io/file dir "AGENTS.md") "# a\n")
    (with-redefs [brainyard.init/tool-status (fn [req & _] {:name (:name req) :command (:command req) :need (:need req)
                                                            :for (:for req) :available? false :install []})
                  brainyard.update/install-lines (constantly [{:name "byj" :runs-by-name? false :text "- byj: not on PATH" :note? false}])
                  brainyard.claude-usage/usage (constantly {:logged-in? false :limits []})]
      (let [{:keys [exit out]} (run-main "-C" dir "doctor" "--json")
            j (json/read-str out)
            text (:out (run-main "-C" dir "doctor"))]
        (is (= 0 exit) "0 whatever the checks say: the data says what is wrong")
        (is (= dir (get-in j [:project :dir])) "-C names the project")
        (is (some #(= {:id "agents-md" :ok true} (select-keys % [:id :ok])) (get-in j [:project :checks])))
        (is (seq (:missingRequired j)) "every tool is missing here")
        (is (= [{:name "byj" :version nil :path nil :origin nil :runsByName false :text "- byj: not on PATH"}] (:installed j)))
        (is (= {:signedIn false} (select-keys (:claude j) [:signedIn])))
        (is (nil? (:subscription j)))
        (is (= text (str (:text j) "\n")) "without --json, the same report as text, as before")))
    (testing "no report at all: non-zero, and why"
      (with-redefs [brainyard.init/check (fn [& _] (throw (ex-info "boom" {})))]
        (let [{:keys [exit out]} (run-main "-C" dir "doctor" "--json")]
          (is (= 1 exit))
          (is (= {:error "no doctor report: boom"} (json/read-str out))))))))

(deftest byj-turns-lists-a-session-s-turns-and-diffs-one
  ;; RFC-069: a scratch repository outside this one, two turns made through
  ;; brainyard.changes as the session makes them, read back by the CLI
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-turns-" (System/nanoTime))) .mkdirs))
        sh #(apply brainyard.effect/sh {:dir dir :out :string :err :string} %&)
        cfg {:project-dir dir :session-id "s-cli"}]
    (sh "git" "init" "-q")
    (spit (io/file dir "a") "a\n")
    (sh "git" "add" "a")
    (sh "git" "-c" "commit.gpgSign=false" "-c" "user.name=x" "-c" "user.email=x@example.invalid" "commit" "-qm" "i")
    (changes/begin-turn! cfg 1 "make b")
    (spit (io/file dir "b") "b\n")
    (changes/end-turn! cfg)
    (changes/begin-turn! cfg 2 "just talk")
    (changes/end-turn! cfg)
    (let [{:keys [exit out]} (run-main "-C" dir "turns" "list" "s-cli")
          [l1 l2] (str/split-lines out)]
      (is (= 0 exit))
      (is (re-matches #"\s+1  1 file\s+\S+  make b" l1) l1)
      (is (re-matches #"\s+2  -\s+\S+  just talk" l2) "a turn that changed nothing is listed too"))
    (let [{:keys [exit out]} (run-main "-C" dir "turns" "list" "s-cli" "--json")]
      (is (= 0 exit))
      (is (= [["b"] []] (mapv :files (json/read-str out)))))
    (let [{:keys [exit out]} (run-main "-C" dir "turns" "diff" "s-cli")]
      (is (= 0 exit))
      (is (str/includes? out "+++ b/b\n@@ -0,0 +1 @@\n+b\n") "the last turn that changed files"))
    (is (= (run-main "-C" dir "turns" "diff" "s-cli") (run-main "-C" dir "emacs" "changes" "s-cli")) "byj emacs changes says the same")
    (let [{:keys [exit err]} (run-main "-C" dir "turns" "diff" "s-cli" "2")]
      (is (= 1 exit))
      (is (str/includes? err "changed no files")))
    (testing "the files put back, and taken back"
      (let [{:keys [exit out]} (run-main "-C" dir "turns" "rewind" "s-cli" "1")]
        (is (= 0 exit))
        (is (str/starts-with? out "1 file put back: b\nwhat was there is kept as refs/byj/rewinds/s-cli/1"))
        (is (not (.exists (io/file dir "b")))))
      (is (= 0 (:exit (run-main "-C" dir "turns" "undo" "s-cli"))))
      (is (.exists (io/file dir "b")))
      (is (= ["b"] (:files (json/read-str (:out (run-main "-C" dir "turns" "undo-turn" "s-cli" "1" "--json"))))))
      (is (not (.exists (io/file dir "b"))))
      (is (= 2 (:exit (run-main "-C" dir "turns" "rewind" "s-cli"))) "no turn named"))
    (testing "a turn whose file was changed after it is said to be kept back by the conflict, not already so (byj-v55)"
      (spit (io/file dir "b") "b\nmore\n")
      (let [{:keys [exit out err]} (run-main "-C" dir "turns" "undo-turn" "s-cli" "1")]
        (is (= 1 exit))
        (is (not (str/includes? out "already as they were")))
        (is (str/includes? err "turn 1's change was not taken back: what came after it changed b too")))
      (is (= "b\nmore\n" (slurp (io/file dir "b"))) "nothing written"))
    (testing "a fork cut before turn 2, the files put back to its start"
      (persist/save! {:working-dir dir :project-dir dir} "s-cli"
                     {:turn-count 2 :previous-turns [{:question "make b" :answer "made" :turn 1} {:question "just talk" :answer "ok" :turn 2}]})
      (spit (io/file dir "b") "b\n")
      (let [{:keys [exit out]} (run-main "-C" dir "turns" "fork" "s-cli" "2" "--json")
            {:keys [session-id before-turn files]} (json/read-str out)]
        (is (= 0 exit))
        (is (= 2 before-turn))
        (is (= [] files) "turn 2 changed nothing: the files are as it found them")
        (is (= ["make b"] (map :question (:previous-turns (persist/read-session {:project-dir dir} session-id))))))
      (is (= 1 (:exit (run-main "-C" dir "turns" "fork" "s-cli" "5"))) "not one of its turns"))
    (testing "the session is told at its next turn, by a note left with it (byj-gly.488)"
      (let [c {:working-dir dir :project-dir dir}]
        (is (= 0 (:exit (run-main "-C" dir "turns" "rewind" "s-cli" "1"))))
        (is (= ["/rewind 1: the person put the work tree back as it was when turn 1 began. Changed on disk: b. What was written to those files after that is no longer there: read a file again before relying on what it held. (Done from outside this session, with byj turns rewind.)"]
               (persist/take-notes! c "s-cli")))
        (let [{:keys [session-id]} (json/read-str (:out (run-main "-C" dir "turns" "fork" "s-cli" "2" "keep-files" "--json")))]
          (is (re-find #"^This session was forked from session s-cli before its turn 2, keeping the files as they were"
                       (first (persist/take-notes! c session-id))))
          (is (nil? (persist/take-notes! c "s-cli")) "the files did not move: the session forked from has nothing to be told"))))
    (testing "not while a turn runs in the work tree (byj-gly.487): pid 1 is a live process, not this one"
      (let [d (io/file (str/trim (:out (sh "git" "rev-parse" "--path-format=absolute" "--git-path" "byj/running"))))]
        (.mkdirs d)
        (spit (io/file d "s-other") (pr-str {:session "s-other" :turn 3 :pid 1 :at 0}))
        (let [{:keys [exit err]} (run-main "-C" dir "turns" "undo" "s-cli")]
          (is (= 1 exit))
          (is (str/includes? err "session s-other is in the middle of turn 3 in this work tree (process 1)")))
        (.delete (io/file d "s-other"))))
    (is (= 2 (:exit (run-main "-C" dir "turns" "diff"))) "no session named")
    (is (= 2 (:exit (run-main "-C" dir "turns"))) "no subcommand")))

(deftest the-verbose-trace-says-why-a-streamed-reply-starts-again
  ;; byj-6ski: a call that gives its reply again through StructuredOutput
  ;; restarts the stream too, and -v said every restart was a failed call
  (let [said (fn [why] (let [w (java.io.StringWriter.)]
                         (binding [*err* w]
                           (let [t (main/tracer {:verbose true})]
                             (t :agent.llm/chunk {:field :reasoning :text "first"})
                             (t :agent.llm/stream-restarted (cond-> {:predictor-id "p"} why (assoc :why why)))))
                         (str w)))]
    (is (str/includes? (said :retry) "the call failed while streaming; trying it again"))
    (is (str/includes? (said nil) "trying it again") "an event from before :why, as a retry")
    (let [s (said :structured-output)]
      (is (str/includes? s "given again, as structured output"))
      (is (not (str/includes? s "failed")) "no failure is claimed"))))

(deftest the-session-list-reads-off-the-loop-thread
  ;; byj-2cgo: the list is drawn eight times a second, and it read the saved
  ;; sessions, Claude Code's and Codex's and tmux on the loop thread whenever
  ;; their memos ran out — 57-1037 ms to open, and every key waited behind it
  (let [gate (promise)
        ;; bounded, so a source read on the asking thread fails the timing
        ;; below rather than hanging the suite
        held (fn [v] (fn [& _] (deref gate 3000 nil) v))
        awaited (fn [pred] (let [deadline (+ (System/currentTimeMillis) 2000)]
                             (loop [] (cond (pred) true
                                            (> (System/currentTimeMillis) deadline) false
                                            :else (do (Thread/sleep 2) (recur))))))]
    (with-redefs [persist/summaries (held [{:id "s1" :turn-count 2 :last-question "what is it"}])
                  persist/holder (constantly nil)
                  brainyard.claude-host/running (held #{})
                  brainyard.claude-host/running-in (held #{})
                  brainyard.claude-sessions/sessions (held {:live [] :saved [{:id "c1" :title "a claude one"}]})
                  brainyard.claude-agent/records (held [])
                  brainyard.codex-host/claim-pending! (held nil)
                  brainyard.codex-sessions/sessions (held {:live [] :saved [{:id "x1" :title "a codex one"}]})
                  brainyard.codex-host/running-in (held #{})
                  brainyard.children/saved (held [{:id "kid"}])]
      (let [{:keys [saved claude-now records-now codex-now children-saved]} (main/list-sources {:project-dir "/nowhere"})
            t0 (System/currentTimeMillis)]
        (testing "each answers at once, from memory, while what it reads is held"
          (is (nil? (saved)))
          (is (nil? (claude-now)))
          (is (nil? (records-now)))
          (is (nil? (codex-now)))
          (is (= [] (children-saved "s1")))
          (is (< (- (System/currentTimeMillis) t0) 500) "none of them waited"))
        (deliver gate true)
        (testing "and with what it read, once that lands"
          (is (awaited #(= ["s1"] (mapv :session-id (saved)))))
          (is (awaited #(= ["c1"] (mapv :id (:saved (claude-now))))))
          (is (awaited #(= [] (records-now))))
          (is (awaited #(= ["x1"] (mapv :id (:saved (codex-now))))))
          (is (awaited #(= [{:id "kid"}] (children-saved "s1")))))))))

(deftest a-value-an-option-cannot-read-is-a-usage-error
  ;; byj-1v78.1, .2, .3, .14: each ran on with the default, or ended in a
  ;; stack trace
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-usage-" (System/nanoTime))) .mkdirs))]
    (doseq [[args says] [[["-n" "abc" "session" "list"] "-n needs a whole number above 0"]
                         [["-n" "0" "session" "list"] "-n needs a whole number above 0"]
                         [["-r" "" "session" "list"] "-r needs a session id"]
                         [["-C" "/nonexistent-byj" "-p" "mock" "--prompt" "hi"] "no such directory"]
                         [["-C" dir "-p" "mock" "-l" "/nonexistent.edn" "ask" "hi"] "loop tree not found"]
                         [["-C" dir "--print-tree" "-l" "/nonexistent.edn"] "loop tree not found"]
                         ;; byj-1v78.60, .61, .62, .64, .66
                         [["-C" dir "-p" "mock" "--permission-mode" "deny-by-defalt" "ask" "hi"]
                          "--permission-mode is one of auto, "]
                         [["-C" dir "-p" "mock" "--params" "/nonexistent.edn" "ask" "hi"] "--params /nonexistent.edn: no such file"]
                         [["-C" dir "-p" "mock" "--params" dir "ask" "hi"] (str "--params " dir)]
                         [["-C" dir "-p" "mock" "--agent-spec" "/nonexistent.json" "ask" "hi"]
                          "--agent-spec /nonexistent.json: no such file"]
                         [["-C" dir "-p" "mock" "ask" ""] "a question is blank"]
                         [["-C" dir "-p" "mock" "ask" "-q" "  " "-q" "b"] "a question is blank"]
                         [["--web" "--web-port" "abc"] "--web-port needs a whole number from 0"]
                         [["--web" "--web-max-clients" "-1"] "--web-max-clients needs a whole number from 0"]
                         [["emacs" "install-el" "a"] "unexpected argument a"]
                         [["loops" "format" "zzz"] "unexpected argument zzz"]]]
      (let [{:keys [exit err]} (apply run-main args)]
        (testing (str/join " " args)
          (is (= 2 exit))
          (is (str/includes? err says))))))
  (testing "an option the command line ends on needs its value (byj-1v78.46)"
    (doseq [flag ["-p" "-m" "-C" "-l" "--agent" "--sandbox-profile" "--sandbox-allow-write"
                  "--allow-path" "--deny-effects"]]
      (let [{:keys [exit err]} (run-main "-p" "mock" "--prompt" "hi" flag)]
        (testing flag
          (is (= 2 exit))
          (is (str/includes? err (str flag " needs a value"))))))
    (is (= ["--check needs a value"] (:errors (main/parse-args ["loops" "tasks" "build" "--check"]))))
    (is (empty? (:errors (main/parse-args ["update" "--check"]))))
    (is (empty? (:errors (main/parse-args ["--share"])))))
  (testing "a negative number is a value, not an option"
    (is (empty? (:errors (main/parse-args ["config" "set" "max-iterations" "-5"]))))))

(deftest an-option-that-does-nothing-here-is-said
  ;; byj-1v78.63, .68: a rule or a directory typed wrong did nothing, unsaid
  (let [words (fn [opts tree] (#'main/idle-option-words opts {:lm {:provider :mock :format :mock :model "mock"}
                                                             :config {:event-log? false :working-dir "."} :tree tree} "."))]
    (is (empty? (words {:allowed-dirs ["src" "/"] :tool-deny-effects #{:fs/write :process} :tool-ask-effects #{:net/http}} [])))
    (is (= ["--allow-path /nonexistent-byj: no such directory"] (words {:allowed-dirs ["/nonexistent-byj"]} [])))
    (is (= #{"--deny-effects fs/wrte: no tool here has this effect" "--ask-effects zzz: no tool here has this effect"}
           (set (words {:tool-deny-effects #{:fs/wrte :fs/write} :tool-ask-effects #{:zzz}} []))))
    (is (some? (first (words {:todo-slug "x"} [:sequence {}]))))
    (is (empty? (words {:todo-slug "x"} [:sequence {} [:action {:in {:slug :config/todo-slug}}]])))))

(deftest sessions-lists-what-can-be-resumed
  ;; byj-1v78.65: an ask's record was a row reading "no session ID"
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-sessions-" (System/nanoTime))) .mkdirs))
        cfg {:project-dir dir}]
    (.mkdirs (persist/session-dir cfg "1700000000000-aaaaaaaa"))
    (is (str/includes? (:out (run-main "-C" dir "--sessions")) "no saved sessions"))
    (spit (io/file (doto (persist/session-dir cfg "1700000000001-bbbbbbbb") .mkdirs) "session.edn") "{:broken")
    (let [{:keys [out]} (run-main "-C" dir "--sessions")]
      (is (str/includes? out "1700000000001-bbbbbbbb") "one that does not read is still said")
      (is (not (str/includes? out "aaaaaaaa"))))))

(deftest what-is-missing-from-a-command-is-said
  ;; byj-1v78.47: "nil" for a word not given, and a stack trace from
  ;; `programs proposals`
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-missing-" (System/nanoTime))) .mkdirs))]
    (doseq [[args code says] [[["programs" "proposals"] 1 "usage: byj programs proposals ID"]
                              [["programs" "build-dataset"] 1 "usage: byj programs build-dataset ID NAME"]
                              [["programs" "build-dataset" "react"] 1 "usage: byj programs build-dataset ID NAME"]
                              [["programs" "eval"] 1 "usage: byj programs eval ID DATASET"]
                              [["programs" "compile"] 1 "usage: byj programs compile ID DATASET"]
                              [["turns"] 2 "turns: needs a subcommand"]
                              [["loops"] 2 "loops: needs a subcommand"]
                              [["improve"] 2 "improve: needs a subcommand"]
                              [["emacs"] 2 "emacs: needs a subcommand"]
                              [["turns" "zzz"] 2 "turns: unknown subcommand \"zzz\""]]]
      (let [{:keys [exit err]} (apply run-main "-C" dir "-p" "mock" args)]
        (testing (str/join " " args)
          (is (= code exit))
          (is (str/includes? err says) err))))))

(deftest an-env-unset-that-would-leave-the-secret-is-refused
  ;; byj-1v78.19: it said "unset" and the secret stayed
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-envunset-" (System/nanoTime))) .mkdirs))]
    (with-in-str "v" (run-main "-C" dir "env" "set" "QA_TOKEN" "--secret"))
    (let [{:keys [exit err]} (run-main "-C" dir "env" "unset" "QA_TOKEN")]
      (is (= 1 exit))
      (is (str/includes? err "--secret")))
    (is (str/includes? (:out (run-main "-C" dir "env")) "QA_TOKEN"))
    (run-main "-C" dir "env" "unset" "QA_TOKEN" "--secret")
    (is (not (str/includes? (:out (run-main "-C" dir "env")) "QA_TOKEN")))))

(deftest what-is-not-there-is-not-removed-or-decided
  ;; byj-1v78.20, byj-1v78.21: a stack trace, and "removed" of a server there never was
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-absent-" (System/nanoTime))) .mkdirs))]
    (doseq [[args says] [[["mcp" "remove" "zzz"] "no server zzz"]
                         [["programs" "reject" "zzz"] "usage: byj programs reject"]
                         [["programs" "reject" "zzz" "p1"] "no proposal p1 for zzz"]
                         [["programs" "accept" "zzz" "p1"] "no proposal p1 for zzz"]]]
      (let [{:keys [exit out err]} (apply run-main "-C" dir args)]
        (testing (str/join " " args)
          (is (= 1 exit))
          (is (str/includes? (str out err) says)))))
    (testing "nor is a proposal settled before asked about again (byj-1v78.107)"
      (let [f (io/file (programs/proposals-dir {:project-dir dir} "user/x") "p9" "status.edn")]
        (io/make-parents f)
        (spit f "{:status :accepted}")
        (let [{:keys [exit out err]} (run-main "-C" dir "programs" "accept" "user/x" "p9")]
          (is (= 1 exit))
          (is (str/includes? (str out err) "proposal p9 is accepted already"))
          (is (not (str/includes? (str out err) "Accept?"))))))))

(deftest a-check-makes-nothing-and-an-unread-argument-is-said
  ;; byj-1v78.22, byj-1v78.23
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-unread-" (System/nanoTime))) .mkdirs))
        new (io/file dir "new")]
    (let [{:keys [exit err]} (run-main "-C" dir "init" (str new) "--check")]
      (is (= 2 exit))
      (is (str/includes? err "no such directory"))
      (is (not (.exists new))))
    (doseq [args [["doctor" "zzz"] ["project" "list" "zzz"] ["turns" "list" "a" "zzz"]]]
      (let [{:keys [exit err]} (apply run-main "-C" dir args)]
        (testing (str/join " " args)
          (is (= 2 exit))
          (is (str/includes? err "unexpected argument zzz")))))))

(deftest a-missing-session-is-not-resumed
  ;; byj-1v78.28: it was warned of, a new session opened, and the exit 0
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-nores-" (System/nanoTime))) .mkdirs))
        {:keys [exit err]} (with-in-str "" (run-main "-C" dir "-p" "mock" "run" "-r" "nosuchid"))]
    (is (= 1 exit))
    (is (str/includes? err "no persisted session named 'nosuchid'"))))

(deftest no-command-makes-the-directory-c-names
  ;; byj-1v78.26: config set and env set made it
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "byj-noc-" (System/nanoTime))) .mkdirs))
        gone (io/file dir "nowhere")]
    (doseq [args [["config" "set" "max-iterations" "5"] ["env" "set" "K"]]]
      (let [{:keys [exit err]} (with-in-str "v" (apply run-main "-C" (str gone) args))]
        (testing (str/join " " args)
          (is (= 2 exit))
          (is (str/includes? err "no such directory")))))
    (is (not (.exists gone)))))

;; byj-1v78.55: a row is one line, whatever the session's first question was
(deftest session-list-names-a-session-it-cannot-read
  ;; byj-1v78.96: it was left out unsaid
  (with-redefs [brainyard.main/session-rows (fn [_ _] [{:session-id "good"}])
                persist/summaries (fn [& _] [{:id "good" :problem "p"} {:id "torn" :problem "/x/session.edn: unreadable EDN"} {:id "fine"}])]
    (is (= ["not read: torn — /x/session.edn: unreadable EDN"]
           (vec (#'main/unread-lines {} [{:session-id "good"}]))))))

(deftest session-list-keeps-a-row-to-one-line
  (with-redefs [brainyard.main/session-rows (fn [_ _] [{:session-id "1790000000001" :label "Work through it.\n\n[/drive] more"}])]
    (let [out (with-out-str (#'main/session-command {:questions ["list"]} {:project-dir "/tmp" :working-dir "/tmp"}))]
      (is (= 1 (count (str/split-lines out))))
      (is (str/includes? out "Work through it. [/drive] more")))))
