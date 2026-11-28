;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.words-test
  "A project's own words (byj-8wu): `.brainyard/words/` overlays the bundled
  prompts and tool descriptions, a text file whole and an EDN map key by key,
  read again once it changes; what it cannot change it says."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.tool-words :as tool-words]
            [brainyard.words :as words]))

(defn- project []
  (let [d (io/file (System/getProperty "java.io.tmpdir") (str "byj-words-" (random-uuid)))]
    (.mkdirs d)
    (.getCanonicalPath d)))

(defn- put [dir path text]
  (let [f (io/file dir ".brainyard" "words" path)]
    (io/make-parents f)
    (spit f text)))

(defn- bundled [path] (slurp (io/resource (str "brainyard/" path))))

(deftest with-no-overlay-the-bundled-words-are-read
  (let [dir (project)]
    (is (= (bundled "prompts/answer-format.md") (words/text "prompts/answer-format.md" dir)))
    (is (= (bundled "prompts/answer-format.md") (words/text "prompts/answer-format.md" nil)))
    (is (= (bundled "prompts/answer-format.md") (words/text "prompts/answer-format.md")) "no project bound")
    (is (= [] (words/overlays dir)))))

(deftest a-text-overlay-is-the-whole-file
  (let [dir (project)]
    (put dir "prompts/answer-format.md" "only this\n")
    (is (= "only this\n" (words/text "prompts/answer-format.md" dir)))
    (is (= "only this\n" (binding [words/*project-dir* dir] (words/text "prompts/answer-format.md"))))
    (is (= [{:path "prompts/answer-format.md"}] (words/overlays dir)))))

(deftest an-edn-overlay-changes-its-keys-alone
  (let [dir (project)
        bundled-map (words/edn-map "prompts/loop-notices.edn" nil)]
    (put dir "prompts/loop-notices.edn" "{:no-action \"mine\" :not-a-notice \"x\"}")
    (let [m (words/edn-map "prompts/loop-notices.edn" dir)]
      (is (= "mine" (:no-action m)))
      (is (= (dissoc bundled-map :no-action) (dissoc m :no-action)) "every other key is the bundled one")
      (is (not (contains? m :not-a-notice)) "a key the bundled map has not is not read"))
    (is (= [{:path "prompts/loop-notices.edn" :keys [:no-action] :unknown-keys [:not-a-notice]}]
           (words/overlays dir)))))

(deftest an-overlay-that-changes-nothing-says-why
  (let [dir (project)]
    (put dir "prompts/loop-notices.edn" "[:not :a :map]")
    (put dir "prompts/no-such.md" "x")
    (put dir "prompts/schemas.edn" "{:question \"q\"}")
    (put dir "permission/read-only.edn" "{:name-listers [\"rm\"]}")
    (is (= (words/edn-map "prompts/loop-notices.edn" nil) (words/edn-map "prompts/loop-notices.edn" dir)))
    (let [problems (into {} (map (juxt :path :problem)) (words/overlays dir))]
      (is (str/starts-with? (problems "prompts/loop-notices.edn") "not a map"))
      (is (= "no bundled file at this path" (problems "prompts/no-such.md")))
      (is (str/starts-with? (problems "prompts/schemas.edn") "not overlaid"))
      (is (str/starts-with? (problems "permission/read-only.edn") "not a directory words are overlaid in")
          "what a gate decides by is not words"))))

(deftest a-changed-overlay-is-read-again
  (let [dir (project)]
    (put dir "prompts/answer-format.md" "first\n")
    (is (= "first\n" (words/text "prompts/answer-format.md" dir)))
    (Thread/sleep 1100)
    (put dir "prompts/answer-format.md" "second, longer\n")
    (is (= "second, longer\n" (words/text "prompts/answer-format.md" dir)))))

(deftest a-tools-description-is-the-projects
  (let [dir (project)
        stock (tool-words/description "config$read")]
    (put dir "tools/descriptions/configbox.edn" "{\"config$read\" \"mine, for {who}\"}")
    (is (= "mine, for you" (binding [words/*project-dir* dir] (tool-words/description "config$read" {:who "you"}))))
    (is (= stock (tool-words/description "config$read")) "another project, or none, keeps the bundled")
    (is (= (tool-words/description "config$set")
           (binding [words/*project-dir* dir] (tool-words/description "config$set"))))))
