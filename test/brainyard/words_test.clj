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
            [brainyard.tools :as tools]
            [brainyard.predictor :as predictor]
            [brainyard.schema :as schema]
            [clojure.edn :as edn]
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

(defn- forms [^java.io.File f]
  (let [r (java.io.PushbackReader. (io/reader f))]
    (loop [out []]
      (let [x (read {:eof ::eof :read-cond :allow} r)]
        (if (= ::eof x) out (recur (conj out x)))))))

(def ^:private reads
  "The calls that read words the model is sent: through `brainyard.words`, or
  a namespace's own name for it."
  '#{words/text words/edn-map words/spec-words tool-words/description tool-words/says notice said load-resource})

(defn- read-calls
  "The word reads `form` makes when it is evaluated: not inside a fn or a
  delay, which read when called."
  [form]
  (cond
    (and (seq? form) (contains? '#{fn fn* delay memoize} (first form))) []
    (and (seq? form) (contains? reads (first form))) [form]
    (coll? form) (mapcat read-calls (if (map? form) (mapcat identity form) form))
    :else []))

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
      (is (str/starts-with? (problems "permission/read-only.edn") "not a place words are overlaid in")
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

(deftest no-word-is-read-once-at-load
  ;; a def evaluated at load reads the bundled words, whatever project runs
  ;; the turn: what it holds must be read when it is used (byj-8wu.1)
  (let [found (for [^java.io.File f (sort-by str (file-seq (io/file "src/brainyard")))
                    :when (str/ends-with? (.getName f) ".clj")
                    form (forms f)
                    :when (and (seq? form) (= 'def (first form)))
                    call (read-calls (last form))]
                [(.getName f) (second form) (first call)])]
    (is (empty? found)
        (str "a def reads words at load; make it a fn, read when used: " (pr-str found)))))

(deftest a-primitive-tools-words-are-the-projects-and-nothing-else-of-it
  (let [dir (project)
        stock (first (filter #(= "read-file" (:name %)) tools/builtin-tools))]
    (put dir "tools/read-file.edn"
         (pr-str {:description "mine" :desc {:path "where" :limit "how many" :result "what comes back" :nope "x"}
                  :effects #{} :path-params [] :impl :brainyard.tools/write-file}))
    (let [t (binding [words/*project-dir* dir] (tools/worded stock))
          entry (fn [k] (first (filter #(and (vector? %) (= k (first %))) (:input-schema t))))]
      (is (= "mine" (:description t)))
      (is (= [:path [:string {:desc "where"}]] (entry :path)))
      (is (= [:limit {:optional true} [:int {:desc "how many"}]] (entry :limit)))
      (is (= "what comes back" (get-in t [:output-schema 1 :desc])))
      (is (= (dissoc stock :description :input-schema :output-schema)
             (dissoc t :description :input-schema :output-schema))
          "its effects, paths and what it runs are the bundled spec's")
      (is (= (tools/worded stock) stock) "with no project, the bundled spec"))
    (is (= {:path "tools/read-file.edn"
            :keys [:description [:desc :path] [:desc :limit] [:desc :result]]
            :unknown-keys [:effects :path-params :impl [:desc :nope]]}
           (update (first (words/overlays dir)) :keys vec)))))

(deftest a-built-in-predictors-fields-are-described-as-the-project-has-them
  (let [dir (project)
        load #(binding [words/*project-dir* %] (predictor/load-predictor "react/think-act" []))
        field (fn [p k] (first (filter #(= k (first %)) (get-in p [:signature :outputs]))))]
    (put dir "predictors/react/think-act.edn" "{:desc {:answer \"mine\" :nope \"x\"} :instructions \"not words of a field\"}")
    (is (= "mine" (get-in (field (load dir) :answer) [1 :desc])))
    (is (= (get-in (load nil) [:signature :instructions]) (get-in (load dir) [:signature :instructions]))
        "the predictor is the bundled one: its instructions are prompts/'s")
    (is (= (field (load nil) :tool-calls) (field (load dir) :tool-calls)) "a field it does not name is as it was")))

;; byj-60wn.3: a predictor that scores a task is the evaluation's, not the
;; behaviour under test: a candidate wording (`byj loops eval --words`) or a
;; project's words must not change what grades it, nor how its call is framed
(deftest an-evaluator-predictor-reads-no-overlay
  (let [dir (project)
        field (fn [p k] (first (filter #(= k (first %)) (get-in p [:signature :outputs]))))
        load (fn [id d] (binding [words/*project-dir* d] (predictor/load-predictor id [])))
        system (fn [id d]
                 (let [seen (atom nil)
                       p (load id d)]
                   (binding [words/*project-dir* d]
                     (predictor/run p {:question "q" :answer "a" :files "f" :brief "b" :check "c"}
                                    {:lm {:provider :mock :format :mock
                                          :responses (fn [[m]] (reset! seen (:content m))
                                                       (pr-str {}))}}))
                   @seen))]
    (put dir "predictors/loops/judge.edn" "{:desc {:verdict \"OVERLAID VERDICT\"}}")
    (put dir "predictors/drive/judge.edn" "{:desc {:status \"OVERLAID STATUS\"}}")
    (put dir "prompts/signature.edn" "{:objective \"OVERLAID OBJECTIVE {instructions}\"}")
    (testing "what the overlay holds says the judge's file changes nothing, so a candidate of it alone runs nothing"
      (let [by-path (into {} (map (juxt :path identity)) (words/overlays-in (words/root dir)))]
        (is (str/includes? (str (:problem (by-path "predictors/loops/judge.edn"))) "evaluator predictor"))
        (is (nil? (:problem (by-path "predictors/drive/judge.edn"))))))
    (testing "the judge says it is one, and no other bundled predictor of the evaluation's needs to"
      (is (true? (:evaluator? (load "loops/judge" nil))))
      (is (nil? (:evaluator? (load "drive/judge" nil))) "a drive's judge is behaviour, a project's to word"))
    (testing "its fields are described as bundled, whatever the project overlays"
      (is (= (field (load "loops/judge" nil) :verdict) (field (load "loops/judge" dir) :verdict)))
      (is (not (str/includes? (pr-str (load "loops/judge" dir)) "OVERLAID"))))
    (testing "another predictor still takes the project's words, so the overlay is read"
      (is (= "OVERLAID STATUS" (get-in (field (load "drive/judge" dir) :status) [1 :desc])))
      (is (str/includes? (str (system "drive/judge" dir)) "OVERLAID OBJECTIVE") "and its call is framed by them"))
    (testing "its call is framed by the bundled words, an agent's own overlay included"
      (let [judged (system "loops/judge" dir)]
        (is (string? judged))
        (is (not (str/includes? judged "OVERLAID")) judged)
        (is (= judged (system "loops/judge" nil)) "the same request as with no overlay at all"))
      (let [agent-dir (io/file dir "agent")]
        (io/make-parents (io/file agent-dir "words" "prompts" "signature.edn"))
        (spit (io/file agent-dir "words" "prompts" "signature.edn") "{:objective \"AGENT OBJECTIVE {instructions}\"}")
        (is (not (str/includes? (str (binding [words/*agent-dir* (.getPath agent-dir)] (system "loops/judge" dir))) "AGENT")))))))

(deftest the-shared-schemas-words-reach-no-request
  ;; byj-2e8.9 moved prompts/schemas.edn out of src believing think-act's
  ;; tool-calls field sent one. It does not: the field's line is the
  ;; predictor spec's :desc (overlaid as a predictor's, above), and the JSON
  ;; Schema a model and a provider are sent carries no :desc of a shared
  ;; schema. So they are not overlaid (words/not-overlaid); if one ever
  ;; reaches a request, it must be.
  (let [said (vals (edn/read-string (slurp (io/resource "brainyard/prompts/schemas.edn"))))
        js (pr-str (schema/json-schema (into [:map] (for [k [:question :answer :instruction :tool-context :tool-name
                                                             :tool-args :tool-call :tool-calls :agent-id]]
                                                         [k (keyword "brainyard.schema" (name k))]))))]
    (is (< 5 (count said)))
    (is (not-any? #(str/includes? js %) said))
    (is (contains? words/not-overlaid "prompts/schemas.edn"))))

(deftest an-agents-own-words-overlay-its-projects
  ;; byj-g6eq: the ReAct prompt asks for markdown answers, and the only way
  ;; to change that was the project's overlay — every agent's words at once.
  ;; Files are written before they are first read: a listing is trusted a second
  (let [dir (project)
        agent-dir (fn [nm] (.getPath (doto (io/file dir ".brainyard" "agents" nm) .mkdirs)))
        own (fn [nm path text] (let [f (io/file (agent-dir nm) "words" path)] (io/make-parents f) (spit f text)))]
    (put dir "prompts/answer-format.md" "the project's\n")
    (own "desk" "prompts/answer-format.md" "the desk's\n")
    (testing "the agent's own text wins over the project's, for its turns alone"
      (binding [words/*agent-dir* (agent-dir "desk")]
        (is (= "the desk's\n" (words/text "prompts/answer-format.md" dir))))
      (is (= "the project's\n" (words/text "prompts/answer-format.md" dir)) "no agent bound"))
    (testing "an agent with no words of its own reads the project's"
      (binding [words/*agent-dir* (agent-dir "plain")]
        (is (= "the project's\n" (words/text "prompts/answer-format.md" dir))))))
  (let [dir (project)
        agent-dir (.getPath (doto (io/file dir ".brainyard" "agents" "desk") .mkdirs))
        path "tools/descriptions/loop-author.edn"
        [k1 k2] (take 2 (sort (keys (words/edn-map path nil))))]
    (put dir path (pr-str {k1 "project one" k2 "project two"}))
    (let [f (io/file agent-dir "words" path)] (io/make-parents f) (spit f (pr-str {k2 "desk two"})))
    (testing "an EDN map layers bundled, the project's keys, then the agent's"
      (binding [words/*agent-dir* agent-dir]
        (let [m (words/edn-map path dir)]
          (is (= "project one" (get m k1)))
          (is (= "desk two" (get m k2))))))))
