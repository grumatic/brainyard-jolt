;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.agent-pack-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agent-pack :as pack]
            [brainyard.agent-reach :as agent-reach]
            [brainyard.agents :as agents]))

(defn- project! []
  (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "agent-pack-" (System/nanoTime))) .mkdirs)))

(defn- put [dir path text] (let [f (io/file dir path)] (io/make-parents f) (spit f text)))

(defn- tool [nm body]
  [(pr-str {:name nm :description (str nm ".") :input-schema [:map [:text :string]]
            :output-schema [:or [:map [:ok :boolean]] [:map [:error-message :string]]]})
   body])

(defn- config [dir] {:project-dir dir :working-dir dir :agent-roots [(str dir "/.brainyard/agents")] :builtin-agents? false})

(deftest an-agent-travels-as-one-file-with-the-project-tools-it-needs
  ;; byj-payl.12: an agent was a directory to copy, and its tools stayed behind
  (let [a (project!)
        [note-spec note-body] (tool "note" "(fn [{:keys [text]}] (user$tool$helper {:text text}) {:ok true})")
        [helper-spec helper-body] (tool "helper" "(fn [{:keys [text]}] (write-file {:path \"n.txt\" :content text}) {:ok true})")
        [other-spec other-body] (tool "unrelated" "(fn [_] {:ok true})")]
    (doseq [[n s b] [["note" note-spec note-body] ["helper" helper-spec helper-body] ["unrelated" other-spec other-body]]]
      (put a (str ".brainyard/tools/" n ".edn") s)
      (put a (str ".brainyard/tools/" n ".clj") b))
    (put a ".brainyard/agents/desk/agent.edn" (pr-str {:instruction "You file notes." :tools ["user$tool$note" "read-file"]}))
    (put a ".brainyard/agents/desk/instruction.md" "You file notes.\n")
    (put a ".brainyard/agents/desk/tools/stamp-it.edn" (first (tool "stamp-it" "")))
    (put a ".brainyard/agents/desk/tools/stamp-it.clj" "(fn [_] {:ok true})")
    (put a ".brainyard/agents/desk/words/prompts/answer-format.md" "Plain sentences.\n")
    (put a ".brainyard/agents/desk/tests/answers.edn" (pr-str {:question "q"}))
    (put a ".brainyard/agents/desk/.env" "SECRET=no\n")
    (let [p (pack/pack (config a) "desk")]
      (testing "its whole directory but secrets, the project tools it is granted and those they call, and what it requires"
        (is (= #{"agent.edn" "instruction.md" "tools/stamp-it.edn" "tools/stamp-it.clj"
                 "words/prompts/answer-format.md" "tests/answers.edn"}
               (set (keys (:files p)))))
        (is (= #{"note.edn" "note.clj" "helper.edn" "helper.clj"} (set (keys (:project-tools p)))) "the unrelated tool stays")
        (is (= ["read-file"] (get-in p [:requires :tools]))))
      (testing "it reads back as it was written"
        (let [f (str a "/desk.byj-agent.edn")]
          (pack/write-pack! p f)
          (is (= p (pack/read-pack f)))))
      (testing "installed elsewhere, the agent and its tools are there, and it checks clean"
        (let [b (project!)
              r (pack/install! p (io/file b ".brainyard" "agents") b)]
          (is (= ["helper.clj" "helper.edn" "note.clj" "note.edn"] (:tools-written r)))
          (is (.isFile (io/file b ".brainyard" "agents" "desk" "tools" "stamp-it.clj")))
          (let [c (agent-reach/check (config b) (first (filter #(= "desk" (:name %)) (:agents (agents/load-agents (config b))))))]
            (is (:valid c))
            (is (= [] (:blocked-calls c)))
            (is (some #{"user$tool$desk$stamp-it"} (:tool-names c)) "its own tool, under its prefix"))
          (testing "again: the agent is there, nothing is written"
            (is (str/includes? (:error (pack/install! p (io/file b ".brainyard" "agents") b)) "already written")))))
      (testing "a project whose tool of that name says otherwise is left as it is"
        (let [c (project!)]
          (put c ".brainyard/tools/note.clj" "(fn [_] {:ok false})")
          (is (str/includes? (:error (pack/install! p (io/file c ".brainyard" "agents") c)) "note.clj"))
          (is (not (.exists (io/file c ".brainyard" "agents" "desk"))))
          (is (= "(fn [_] {:ok false})" (slurp (io/file c ".brainyard" "tools" "note.clj"))))))
      (testing "a pack naming a path outside the agent's directory is refused"
        (let [d (project!)]
          (is (str/includes? (:error (pack/install! (assoc-in p [:files "../../escape.txt"] "x") (io/file d ".brainyard" "agents") d))
                             "outside"))
          (is (not (.exists (io/file d "escape.txt")))))))))
