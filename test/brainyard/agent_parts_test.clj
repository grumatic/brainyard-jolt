;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.agent-parts-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agent-parts :as parts]
            [brainyard.agents :as agents]
            [brainyard.schema :as schema]))

(defn- project! []
  (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "agent-parts-" (System/nanoTime))) .mkdirs)))

(defn- put [dir path text] (let [f (io/file dir path)] (io/make-parents f) (spit f text)))

(defn- config [dir] {:project-dir dir :working-dir dir :agent-roots [(str dir "/.brainyard/agents")] :builtin-agents? false})

(defn- agent-named [dir nm]
  (first (filter #(= nm (:name %)) (:agents (agents/load-agents (config dir))))))

(deftest every-part-of-an-agent-is-read-as-its-turns-read-it
  ;; byj-zk1i.1: one broken file in each part of a new agent, and byj agent
  ;; check said it was fine, exit 0 — each fault showed later, elsewhere, or never
  (let [d (project!)
        _ (agents/new-agent! (io/file d ".brainyard" "agents") "desk" nil)
        a ".brainyard/agents/desk/"]
    (testing "an agent from the template has no part problems"
      (is (= [] (parts/problems (config d) (agent-named d "desk")))))
    (put d (str a "tools/lookup.edn") (pr-str {:name "lookup" :description "x" :input-schema "[:map [:id :string]]"}))
    (put d (str a "tools/lookup.clj") "(this is not (closed")
    (put d (str a "predictors/user/desk/orphan.edn") (pr-str {:id "user/desk/orphan" :strategy :predict :outputs [[:x :nope]]}))
    (put d (str a "predictors/classify.edn") (pr-str {:id "user/classify"}))
    (put d (str a "skills/bare/SKILL.md") "# A title and nothing else\n")
    (.mkdirs (io/file d a "skills" "empty"))
    (put d (str a "skills/fine/SKILL.md") "---\nname: fine\ndescription: Say hello.\n---\nHello.\n")
    (put d (str a "loops/ext/attach.edn") (pr-str {:no-such-slot ["missing.edn"]}))
    (put d (str a "words/prompts/no-such.md") "x")
    (put d (str a "tests/broken.edn") "[:not a case")
    (let [ps (parts/problems (config d) (agent-named d "desk"))
          by (group-by (juxt :part :file) ps)]
      (testing "each fault, by part and file"
        (is (= #{[:tool "tools/lookup.edn"]
                 [:predictor "predictors/classify.edn"]
                 [:predictor "predictors/user/desk/orphan.edn"]
                 [:skill "skills/bare/SKILL.md"]
                 [:skill "skills/empty"]
                 [:slot "loops/ext/attach.edn"]
                 [:words "words/prompts/no-such.md"]
                 [:case "tests/broken.edn"]}
               (set (keys by))))
        (is (re-find #"does not compile" (:problem (first (by [:tool "tools/lookup.edn"])))))
        (is (re-find #"missing required `instructions`" (:problem (first (by [:predictor "predictors/user/desk/orphan.edn"])))))
        (is (re-find #"no predictor id reaches it" (:problem (first (by [:predictor "predictors/classify.edn"])))))
        (is (re-find #"no description" (:problem (first (by [:skill "skills/bare/SKILL.md"]))))))
      (testing "a skill with a description is no problem"
        (is (not-any? #(= "skills/fine/SKILL.md" (:file %)) ps))))
    (testing "an attachment that reads, to a slot its loop has not, runs nowhere; to one it has, it is fine"
      (put d (str a "loops/ext/note.edn") (pr-str [:action {:id :guard/note :fn :mem/set :set {:x "y"}}]))
      (put d (str a "loops/ext/attach.edn") (pr-str {:no/such-slot ["note"]}))
      (is (re-find #"runs nowhere" (:problem (first (parts/slot-problems (config d) (agent-named d "desk"))))))
      (put d (str a "loops/ext/attach.edn") (pr-str {:react/ext-after-tools ["note"]}))
      (is (empty? (parts/slot-problems (config d) (agent-named d "desk")))))))

(deftest an-agent-from-either-template-has-no-part-problems
  (doseq [t ["react" "loop"]]
    (let [d (project!)]
      (agents/new-agent! (io/file d ".brainyard" "agents") "desk" t)
      (is (= [] (parts/problems (config d) (agent-named d "desk"))) t))))

(deftest each-part-is-added-from-its-template-and-checks-clean
  ;; byj-zk1i.2: after byj agent new, a part was written by hand from a path
  ;; and an id one had to know
  (let [d (project!)
        _ (agents/new-agent! (io/file d ".brainyard" "agents") "desk" nil)
        a #(agent-named d "desk")]
    (testing "each kind, at the path and id its turns read it by"
      (is (= ["predictors/user/desk/classify.edn"] (:files (parts/add! (config d) (a) "predictor" "classify"))))
      (is (= ["tools/lookup.clj" "tools/lookup.edn"] (:files (parts/add! (config d) (a) "tool" "lookup"))))
      (is (= ["skills/greet/SKILL.md"] (:files (parts/add! (config d) (a) "skill" "greet"))))
      (is (= ["tests/refund.edn"] (:files (parts/add! (config d) (a) "case" "refund"))))
      (is (= ["loops/ext/remind.edn" "loops/ext/attach.edn"]
             (:files (parts/add! (config d) (a) "slot" "remind" ":react/ext-after-tools")))))
    (testing "what was written checks clean"
      (is (= [] (parts/problems (config d) (a)))))
    (testing "a second attachment to a slot goes after the first"
      (parts/add! (config d) (a) "slot" "lint" "react/ext-after-tools")
      (is (= {:react/ext-after-tools ["remind" "lint"]}
             (read-string (slurp (io/file d ".brainyard/agents/desk/loops/ext/attach.edn")))))
      (is (str/starts-with? (slurp (io/file d ".brainyard/agents/desk/loops/ext/attach.edn")) "{:react/ext-after-tools")
          "written as a person writes it, not as #:react{…} (byj-eypq)"))
    (testing "the slot's template says its contract"
      (is (re-find #"may write only :ext/notices" (slurp (io/file d ".brainyard/agents/desk/loops/ext/remind.edn")))))
    (testing "nothing is written for a part already there, an id that is not one, a kind or slot there is not"
      (is (re-find #"already there" (:error (parts/add! (config d) (a) "tool" "lookup"))))
      (is (re-find #"lowercase" (:error (parts/add! (config d) (a) "tool" "Bad"))))
      (is (re-find #"no part" (:error (parts/add! (config d) (a) "widget" "x"))))
      (is (re-find #"no slot :nosuch" (:error (parts/add! (config d) (a) "slot" "x" "nosuch"))))
      (is (not (.exists (io/file d ".brainyard/agents/desk/loops/ext/x.edn")))))
    (testing "an agent whose own loop leaves no slot open is told so (byj-drnx)"
      (agents/new-agent! (io/file d ".brainyard" "agents") "router" "loop")
      (let [e (:error (parts/add! (config d) (agent-named d "router") "slot" "x" ":react/ext-after-tools"))]
        (is (re-find #"no slot :react/ext-after-tools; its loop leaves no slot open$" e) e)))))

(deftest a-person-tries-an-agents-tool-outside-a-turn
  ;; byj-zk1i.4: tool$test was the model's; a person found a tool's fault
  ;; only in a turn
  (let [d (project!)
        _ (agents/new-agent! (io/file d ".brainyard" "agents") "desk" nil)
        a ".brainyard/agents/desk/"
        cfg (config d)]
    (put d "data/x.txt" "hello")
    (put d (str a "tools/peek.edn") (pr-str {:name "peek" :description "Read x." :input-schema [:map]}))
    (put d (str a "tools/peek.clj") "(fn [_] {:text (:content (read-file {:path \"data/x.txt\"}))})")
    (put d (str a "tools/scribble.edn") (pr-str {:name "scribble" :description "w." :input-schema [:map]
                                                 :output-schema [:map [:ok :boolean]]}))
    (put d (str a "tools/scribble.clj") "(fn [_] (write-file {:path \"data/y.txt\" :content \"y\"}) {:ok \"yes\"})")
    (put d (str a "tools/broken.edn") (pr-str {:name "broken" :description "b." :input-schema [:map]}))
    (put d (str a "tools/broken.clj") "(fn [_] (")
    (testing "by its name, the agent's own, on the files --copy names"
      (is (= {:tool "user$tool$desk$peek" :result {:text "hello"}}
             (parts/try-tool! cfg "desk" "peek" {} {:copy ["data"]}))))
    (testing "without them, the copy has none"
      (is (nil? (get-in (parts/try-tool! cfg "desk" "peek" {}) [:result :text]))))
    (testing "what it writes lands in the copy, and a result its :output-schema does not describe is said"
      (let [r (binding [schema/*record?* false] ; the mismatch is the point
                (parts/try-tool! cfg "desk" "scribble" {} {:copy ["data"] :keep? true}))]
        (is (seq (:output-problems r)))
        (is (.isFile (io/file (:dir r) "data" "y.txt")))
        (is (not (.exists (io/file d "data" "y.txt"))) "not in the project")))
    (testing "one that does not compile says why; one that is not there says so"
      (is (re-find #"tools/broken.edn does not compile" (:error (parts/try-tool! cfg "desk" "broken" {}))))
      (is (re-find #"no tool nosuch in desk's turns" (:error (parts/try-tool! cfg "desk" "nosuch" {}))))
      (is (re-find #"no agent named nobody" (:error (parts/try-tool! cfg "nobody" "peek" {})))))))

(defn- command [cmds nm] (:fn (first (filter #(= nm (:name %)) cmds))))

(deftest the-model-tests-an-agents-own-tool-as-its-turns-run-it
  ;; byj-2q8t: agent-author wrote expense-desk's own tool, then tool$test said
  ;; 'no tool load-claim' — it looked in the session's registry, where an
  ;; agent's own tools are not — and the loop was written untried
  (let [d (project!)
        _ (agents/new-agent! (io/file d ".brainyard" "agents") "desk" nil)
        a ".brainyard/agents/desk/"
        cfg (config d)
        test! (command ((requiring-resolve 'brainyard.toolbox/authoring-tools) (atom {}) d) "tool$test")
        ctx {:config cfg}]
    (put d "data/x.txt" "hello")
    (put d (str a "tools/peek.edn") (pr-str {:name "peek" :description "Read x." :input-schema [:map]}))
    (put d (str a "tools/peek.clj") "(fn [_] {:text (:content (read-file {:path \"data/x.txt\"}))})")
    (put d (str a "tools/scribble.edn") (pr-str {:name "scribble" :description "w." :input-schema [:map]
                                                 :output-schema [:map [:ok :boolean]]}))
    (put d (str a "tools/scribble.clj") "(fn [_] (write-file {:path \"data/y.txt\" :content \"y\"}) {:ok \"yes\"})")
    (testing "with agent, by its name, in a copy holding what copy names"
      (is (= {:text "hello"} (test! {:name "peek" :agent "desk" :copy ["data"]} ctx))))
    (testing "by its id, which names its agent"
      (is (= {:text "hello"} (test! {:name "user$tool$desk$peek" :copy ["data"]} ctx))))
    (testing "what it writes stays in the copy; a result unlike its :output-schema is said"
      (let [r (binding [schema/*record?* false] (test! {:name "scribble" :agent "desk" :copy ["data"]} ctx))]
        (is (= {:ok "yes"} (:result r)))
        (is (seq (:output-problems r))))
      (is (not (.exists (io/file d "data" "y.txt")))))
    (testing "a name not in the session says to name its agent"
      (is (re-find #"no tool peek; a tool of an agent's own is tested with agent set"
                   (:error (test! {:name "peek"} ctx)))))
    (testing "an agent there is not, or a tool it has not, says so"
      (is (re-find #"no agent named nobody" (:error (test! {:name "peek" :agent "nobody"} ctx))))
      (is (re-find #"no tool nosuch in desk's turns" (:error (test! {:name "nosuch" :agent "desk"} ctx)))))))

(deftest a-tool-of-an-agents-own-calls-another-once-that-one-is-written
  ;; byj-i0t8: a tool written beside the one it calls, which failed, was told
  ;; only what the agent may call, and the model took it that an agent's own
  ;; tools cannot call each other
  (let [d (project!)
        _ (agents/new-agent! (io/file d ".brainyard" "agents") "desk" nil)
        create! (command ((requiring-resolve 'brainyard.toolbox/authoring-tools) (atom {}) d) "tool$create")
        ctx {:config (config d)}
        approve {:name "approve" :agent "desk" :description "Approve." :input-schema "[:map]"
                 :body "(fn [_] (user$tool$desk$peek {}))"}]
    (testing "before the one it calls is written, it says so, and to write that one first"
      (let [e (:error (create! approve ctx))]
        (is (re-find #"user\$tool\$desk\$peek: not written yet" e) e)
        (is (re-find #"tool\$create it first, in a call before this one" e))
        (is (not (re-find #"may call only what" e)))))
    (testing "once it is written, the call compiles"
      (is (not (:error (create! {:name "peek" :agent "desk" :description "Peek." :input-schema "[:map]"
                                 :body "(fn [_] {:ok true})"} ctx))))
      (is (not (:error (create! approve ctx)))))
    (testing "a call the agent cannot make is still said to be one"
      (is (re-find #"may call only what desk's turns can call"
                   (:error (create! (assoc approve :name "other" :body "(fn [_] (no-such-tool {}))") ctx)))))))

(deftest validate-says-which-tools-its-loop-calls-are-untried
  ;; byj-i0t8: a loop's check sees the names its tree calls, never what a
  ;; tool returns; validate says which of its own it calls tool$test has not
  ;; run as they now stand
  (let [d (project!)
        _ (agents/new-agent! (io/file d ".brainyard" "agents") "desk" "loop")
        a ".brainyard/agents/desk/"
        cfg (config d)
        tries (atom {})
        ctx {:config cfg :tool-tries tries}
        validate! (command (agents/authoring-tools cfg nil) "meta-agent$validate")
        test! (command ((requiring-resolve 'brainyard.toolbox/authoring-tools) (atom {}) d) "tool$test")
        loop-text (pr-str [:sequence {:id :desk/turn}
                           [:action {:id :desk/peek :fn :tool/run :tool "user$tool$desk$peek" :out {:answer :text}}]
                           [:action {:id :desk/poke :fn :tool/run :tool "user$tool$desk$poke"}]])
        untried #(:untried-tools (validate! {:name "desk" :loop loop-text} ctx))]
    (doseq [t ["peek" "poke"]]
      (put d (str a "tools/" t ".edn") (pr-str {:name t :description "x." :input-schema [:map]}))
      (put d (str a "tools/" t ".clj") "(fn [_] {:text \"hi\"})"))
    (testing "before any try, each tool of its own the loop calls"
      (is (= ["peek" "poke"] (untried))))
    (testing "a try of one leaves the other"
      (test! {:name "peek" :agent "desk"} ctx)
      (is (= ["poke"] (untried))))
    (testing "a tool changed since its try is untried again; all tried, none is said"
      (put d (str a "tools/peek.clj") "(fn [_] {:text \"hello\"})")
      (test! {:name "user$tool$desk$poke"} ctx)
      (is (= ["peek"] (untried)))
      (test! {:name "peek" :agent "desk"} ctx)
      (is (nil? (untried))))))

(deftest the-model-reads-how-a-part-is-written-without-a-shell
  ;; byj-54gx: agent-author ran `byj agent format case` in the shell, as it
  ;; was told, and the auto-mode classifier put it to the person
  (let [d (project!)
        _ (agents/new-agent! (io/file d ".brainyard" "agents") "desk" "loop")
        cfg (config d)
        fmt (command (agents/authoring-tools cfg nil) "meta-agent$format")]
    (testing "each kind, as byj agent format prints it"
      (doseq [k ["predictor" "tool" "case" "slot"]]
        (is (= (:text (parts/format-text cfg k nil)) (:format (fmt {:kind k} {:config cfg}))) k))
      (is (re-find #"Tool Lisp" (:format (fmt {:kind "tool"} {:config cfg})))))
    (testing "a loop, as loop$format gives it"
      (is (str/includes? (:format (fmt {:kind "loop"} {:config cfg}))
                         (str/trim ((requiring-resolve 'brainyard.words/text) "prompts/loop-format.md")))))
    (testing "a slot names the agent's loop, the ReAct loop's without one"
      (is (re-find #"The slots of the ReAct loop" (:format (fmt {:kind "slot"} {:config cfg}))))
      (is (re-find #"The slots of desk's loop" (:format (fmt {:kind "slot" :agent "desk"} {:config cfg})))))
    (testing "a kind there is not, an agent there is not"
      (is (re-find #"no part \"widget\"" (:error (parts/format-text cfg "widget" nil))))
      (is (:error (fmt {:kind "slot" :agent "nobody"} {:config cfg}))))))

(deftest an-agents-own-tools-are-matched-and-reached-by-its-check
  ;; byj-z1s3: byj agent check and meta-agent$validate saw an agent's own
  ;; tools as reaching nothing, and left what they do out of its reach
  (let [d (project!)
        cfg (config d)
        a ".brainyard/agents/desk/"]
    (put d (str a "agent.edn") (pr-str {:description "d" :tools ["read-file" "user$tool$desk$record"]}))
    (put d (str a "instruction.md") "You record.")
    (put d (str a "tools/record.edn") (pr-str {:name "record" :description "Record x." :input-schema [:map]}))
    (put d (str a "tools/record.clj") "(fn [_] (write-file {:path \"data/r.txt\" :content \"r\"}) {:ok true})")
    (testing "a saved agent: its own tool is matched, and what it writes is the agent's reach"
      (let [r (parts/check cfg (agent-named d "desk"))]
        (is (= [] (:unmatched r)))
        (is (= :writes (:level r)))
        (is (some #{"user$tool$desk$record"} (:tool-names r)))))
    (testing "a draft over its directory says the same"
      (let [r (parts/check-draft cfg {:name "desk" :instruction "You record." :tools ["read-file" "user$tool$desk$record"]})]
        (is (= [] (:unmatched r)))
        (is (= :writes (:level r)))))
    (testing "a tool of its own that runs bash makes it a shell, as bash does"
      (put d (str a "tools/git-read.edn") (pr-str {:name "git-read" :description "git diff." :input-schema [:map]}))
      (put d (str a "tools/git-read.clj") "(fn [_] {:out (:output (bash {:command \"git diff\"}))})")
      (let [r (parts/check-draft cfg {:name "desk" :instruction "x" :tools ["read-file" "user$tool$desk$git-read"]})]
        (is (some? (:shell r)) (pr-str (select-keys r [:level :shell])))
        (is (#{:runs :writes} (:level r)))))
    (testing "a tool it does not have still reaches nothing"
      (is (= ["user$tool$desk$nosuch"]
             (:unmatched (parts/check-draft cfg {:name "desk" :instruction "x" :tools ["read-file" "user$tool$desk$nosuch"]})))))))
