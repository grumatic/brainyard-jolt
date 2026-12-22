;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.leakage-test
  "A candidate that quotes a task it is measured on is caught, and ordinary
  words are not (RFC-078 \"The leakage critic\", byj-60wn.13)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.leakage :as leakage]
            [brainyard.project-loops :as project-loops]))

(defn- check [cmd] [{:type :command :name "check" :run cmd}])

(def ^:private tasks
  [{:id "3f70ddddabd6" :split :val
    :question "Which function in src/app/words.clj decides whether a path is a primitive tool's spec? Write its name into fn.txt."
    :checks (check "test \"$(tr -d '[:space:]' < fn.txt)\" = spec-kind")}
   {:id "aa11bb22cc33" :split :train :question "tidy up the two-line header" :checks (check "make app/test")}
   {:id "dd44ee55ff66" :question "fix the tests" :checks (check "make app/test")}])

(def ^:private in-force
  '[:sequence {:id :t/turn :doc "Answer the question that was asked."}
    [:predictor {:id :t/think :predictor :react/think-act :max-n 8}]])

(defn- with-step [text] (conj in-force [:action {:id :t/seed :fn :mem/set :set {:hint text}}]))

(defn- leaks [candidate & [before]] (leakage/leaks tasks (or before [in-force]) [candidate]))

(deftest a-leaked-question-is-named-with-its-task
  (testing "whole, in a string of a tree"
    (let [[l & more] (filter #(= :question (:kind %)) (leaks (with-step (:question (first tasks)))))]
      (is (nil? more) "one run of words is one match")
      (is (= {:task "3f70ddddabd6" :split :val :kind :question} (dissoc l :text)))
      (is (str/starts-with? (:text l) "Which function in src/app/words.clj decides"))
      (is (str/ends-with? (:text l) "into fn.txt"))))
  (testing "a part of it, in another case and with other punctuation between"
    (is (= [{:task "3f70ddddabd6" :split :val :kind :question :text "decides whether a path is a primitive tool's"}]
           (leaks (with-step "When a turn DECIDES, whether a\npath is \"a primitive\" (tool's) own, look twice.")))))
  (testing "a question shorter than the run is matched whole, and three words are no quotation"
    (is (= [] (leaks (with-step "Always fix the tests before answering."))))
    (is (= [{:task "q" :kind :question :text "rename the old module"}]
           (leakage/leaks [{:id "q" :question "rename the old module"}] [in-force] ["first, rename the old module"])))))

(deftest a-leaked-id-or-name-is-named-with-its-task
  (is (= [{:task "aa11bb22cc33" :split :train :kind :id :text "aa11bb22cc33"}]
         (leaks (with-step "for aa11bb22cc33 do nothing"))))
  (testing "an answer only the check holds, as a keyword in the tree"
    (is (= [{:task "3f70ddddabd6" :split :val :kind :identifier :text "spec-kind"}]
           (leaks (conj in-force [:action {:id :t/x :fn :mem/set :set {:p :spec-kind}}])))))
  (testing "a file the task names"
    (is (= ["fn.txt"] (map :text (leaks (with-step "Write the answer to fn.txt."))))))
  (testing "a check several tasks have is the project's, and a question's hyphens are prose"
    (is (= [] (leaks (with-step "Run make app/test, and give a two-line answer."))))))

(deftest a-clean-candidate-and-what-is-in-force-already-are-no-leak
  (testing "a change that shares ordinary words"
    (is (= [] (leaks (with-step "Decide whether the question needs a tool; write its name before you call it.")))))
  (testing "text already in force, kept or moved, is not the candidate's"
    (let [had (with-step (str (:question (first tasks)) " aa11bb22cc33 spec-kind"))]
      (is (seq (leaks had)))
      (is (= [] (leaks had [had])) "kept")
      (is (= [] (leaks (conj had [:action {:id :t/more :fn :react/init}]) [had])) "beside a new step")
      (is (= [{:task "aa11bb22cc33" :split :train :kind :id :text "aa11bb22cc33"}]
             (leaks (with-step (str (:question (first tasks)) " aa11bb22cc33"))
                    [(with-step (:question (first tasks)))]))
          "only what is new is named")))
  (testing "the bundled loops, against this repository's own set"
    (let [cases (map-indexed (fn [i c] (assoc c :id (str "case-" i) :checks (check (:check c))))
                             (edn/read-string (slurp ".brainyard/loops/tasks/meta10.cases.edn")))]
      (is (= [] (leakage/leaks cases [] (map project-loops/bundled-tree ["react" "session"])))))))

(deftest a-words-directory-is-read-file-by-file
  (let [d (io/file "target/leakage-test/words")
        md (io/file d "prompts" "answer-format.md")
        ed (io/file d "prompts" "loop-notices.edn")]
    (io/make-parents md)
    (spit md "- answer\n")
    (spit ed (pr-str {:note "a path is a primitive\ntool's spec, always"}))
    (is (= [{:task "3f70ddddabd6" :split :val :kind :question :text "a path is a primitive tool's spec"}]
           (leakage/leaks tasks [] (leakage/dir-texts d)))
        "a newline in an EDN string parts two words, and is no part of either")))

(deftest the-bundled-harness-is-all-of-it
  ;; a built binary reads only what the index names; a file missing from it
  ;; is one whose own words a candidate would be refused for (byj-60wn.15)
  (is (= (into {} (for [d ["loops" "prompts" "tools" "predictors"]
                        :let [root (io/file "resources/brainyard" d)]]
                    [d (set (for [^java.io.File f (file-seq root)
                                  :when (and (.isFile f) (not (str/starts-with? (.getName f) ".")))]
                              (subs (.getPath f) (inc (count (.getPath root))))))]))
         (update-vals (edn/read-string (slurp (io/resource "brainyard/improve/harness.edn"))) set)))
  (is (= [] (leakage/leaks [{:id "t" :question "say what deps.edn declares" :checks []}] (leakage/bundled-texts) ["read deps.edn"]))
      "deps.edn is a name the harness uses, so a candidate may"))
