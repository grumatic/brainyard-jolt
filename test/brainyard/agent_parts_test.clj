;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.agent-parts-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agent-parts :as parts]
            [brainyard.agents :as agents]))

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
