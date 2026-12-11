;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.agent-cases-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agent-cases :as cases]))

(defn- project!
  "A project of this test's own, outside this repository: a pipeline agent
  (`desk`: a predictor, then a user tool that writes) and a ReAct agent
  (`clerk`: the same tool, its model choosing), each given only the tool."
  []
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "agent-cases-" (System/nanoTime))) .mkdirs))
        by (io/file dir ".brainyard")
        put (fn [p text] (let [f (io/file by p)] (io/make-parents f) (spit f text)))]
    (put "tools/note.edn" (pr-str {:name "note" :description "Write a note."
                                   :input-schema [:map [:id :string] [:text :string]]
                                   :output-schema [:or [:map [:message :string]] [:map [:error-message :string]]]}))
    (put "tools/note.clj" "(fn [{:keys [id text]}] (write-file {:path (str \"notes/\" id \".txt\") :content text}) {:message (str \"noted \" id)})")
    (put ".env" "SECRET=do-not-copy\n")
    (put "agents/desk/agent.edn" (pr-str {:instruction "You file notes." :tools ["user$tool$note"] :loop "loop.edn"}))
    (put "agents/desk/predictors/user/desk-sort.edn"
         (pr-str {:id "user/desk-sort" :strategy :predict :instructions "Sort the request."
                  :inputs [[:question {:desc "q"} :string]]
                  :outputs [[:kind {:desc "k"} [:enum "note" "other"]] [:id {:desc "i"} :string]]}))
    (put "agents/desk/loop.edn"
         (pr-str '[:sequence {:id :d/turn}
                   [:action {:id :d/sort :fn :predictor/run :predictor "user/desk-sort"
                             :in {:question :question} :out {:kind :kind :id :id}}]
                   [:action {:id :d/note :fn :tool/run :tool "user$tool$note"
                             :in {:id :id :text :question} :out {:answer :message}}]]))
    (put "agents/clerk/agent.edn" (pr-str {:instruction "You file notes." :tools ["user$tool$note"]}))
    dir))

(defn- case! [dir agent id c]
  (let [f (io/file dir ".brainyard" "agents" agent "tests" (str id ".edn"))]
    (io/make-parents f)
    (spit f (pr-str c))))

(deftest an-agents-cases-run-on-a-scripted-model-in-a-scratch-copy
  ;; byj-payl.9: an agent had no test of its own; simulating one took a jolt
  ;; script against internal APIs
  (let [dir (project!)
        config {:project-dir dir :working-dir dir}]
    (case! dir "desk" "files-a-note"
           {:question "note A-1 please"
            :replies {"user/desk-sort" [{:kind "note" :id "A-1"}]}
            :expect {:answered true :answer "noted A-1" :called ["user$tool$note"]
                     :files {"notes/A-1.txt" "note A-1"} :max-llm-calls 1}})
    (case! dir "desk" "a-reply-outside-the-enum"
           {:question "note it"
            :replies {"user/desk-sort" ["{\"kind\": \"shipping\", \"id\": \"A-2\"}"]}
            :expect {:answered false :failure-node :d/sort :no-files ["notes/A-2.txt"]}})
    (case! dir "desk" "expects-what-does-not-happen"
           {:question "note A-3"
            :replies {"user/desk-sort" [{:kind "note" :id "A-3"}]}
            :expect {:answer "never said" :not-called ["user$tool$note"]}})
    (case! dir "clerk" "the-model-calls-the-tool"
           {:question "note B-1"
            :replies {"react/think-act" [{:tool-calls [{:name "user$tool$note" :args {:id "B-1" :text "hi"}}]}
                                         {:answer "noted B-1"}]}
            :expect {:answered true :called ["user$tool$note"] :not-called ["write-file"]
                     :files {"notes/B-1.txt" "hi"}}})
    (case! dir "clerk" "unscripted"
           {:question "note C-1" :replies {} :expect {:answered true}})
    (testing "a pipeline agent's cases: one that passes, one expecting its failure, one that fails"
      (let [r (cases/run-cases config "desk")
            by-id (into {} (map (juxt :id identity)) (:cases r))]
        (is (= 2 (:passed r)))
        (is (= 1 (:failed r)))
        (is (:passed? (by-id "files-a-note")))
        (is (= 1 (:llm-calls (by-id "files-a-note"))))
        (is (:passed? (by-id "a-reply-outside-the-enum")) (pr-str (by-id "a-reply-outside-the-enum")))
        (is (= #{"the answer does not match \"never said\": \"noted A-3\""
                 "user$tool$note was called, and the case says it must not be"}
               (set (:problems (by-id "expects-what-does-not-happen")))))))
    (testing "a ReAct agent's case scripts its model's tool calls"
      (let [r (cases/run-cases config "clerk" {:only ["the-model-calls-the-tool"]})]
        (is (= 1 (:passed r)) (pr-str r))))
    (testing "a predictor the case scripts nothing for fails, saying so"
      (let [{:keys [passed? problems]} (first (:cases (cases/run-cases config "clerk" {:only ["unscripted"]})))]
        (is (not passed?))
        (is (some #(str/includes? % "scripts no reply for predictor react/think-act") problems) (pr-str problems))))
    (testing "the turns ran in a copy: the project holds no note, and the copy is gone"
      (is (not (.exists (io/file dir "notes")))))
    (testing "a kept copy has the project's .brainyard/ but its secrets"
      (let [c (first (:cases (cases/run-cases config "desk" {:only ["files-a-note"] :keep? true})))
            kept (io/file (:dir c))]
        (is (.isFile (io/file kept "notes" "A-1.txt")))
        (is (.isFile (io/file kept ".brainyard" "agents" "desk" "loop.edn")))
        (is (not (.exists (io/file kept ".brainyard" ".env"))))
        (doseq [f (reverse (file-seq kept))] (.delete f))))
    (testing "a case recorded from a model's own replies replays to the same end"
      ;; a mock stands in for the live model: what it says is what the case keeps
      (case! dir "clerk" "recorded" {:question "note D-1"})
      (let [said (atom [{:reasoning "" :tool-calls [{:name "user$tool$note" :args {:id "D-1" :text "hello"}}]
                         :answer "" :goal-achieved false :next-user-prompt ""}
                        {:reasoning "" :tool-calls [] :answer "noted D-1" :goal-achieved true :next-user-prompt ""}])
            live {:provider :mock :format :mock :model "live"
                  :responses (fn [_] (let [[x] (swap-vals! said #(vec (rest %)))]
                                       ((requiring-resolve 'brainyard.json/write-str) (first x))))}
            rec (cases/record-case! config "clerk" "recorded" live)
            kept ((requiring-resolve 'clojure.edn/read-string)
                  (slurp (io/file dir ".brainyard" "agents" "clerk" "tests" "recorded.edn")))]
        (is (= 2 (count (get-in rec [:replies "react/think-act"]))))
        (is (= {:answered true :called ["user$tool$note"]} (:expect kept)))
        (is (= "note D-1" (:question kept)) "the person's own words kept")
        (is (= 1 (:passed (cases/run-cases config "clerk" {:only ["recorded"]})))
            "replayed on the script it recorded, the case passes")
        (is (not (.exists (io/file dir "notes"))) "the recording ran in a copy too")))
    (testing "an agent with no cases, and one nobody defines, are said"
      (is (str/includes? (:error (cases/run-cases {:project-dir dir :working-dir dir} "nobody")) "no agent named"))
      (case! dir "clerk" "x" {:question "q" :replies {}})
      (is (str/includes? (:error (cases/run-cases config "clerk" {:only ["none-such"]})) "no cases")))))

(deftest two-agents-are-compared-on-the-same-cases
  ;; byj-payl.13: whether a changed agent is better than the one before it was
  ;; a matter of trying both by hand. A mock stands in for the live model:
  ;; it answers well for the agent whose own instruction says SHARP (the roster
  ;; in every prompt names both)
  (let [dir (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "agent-eval-" (System/nanoTime))) .mkdirs))
        put (fn [p text] (let [f (io/file dir ".brainyard" p)] (io/make-parents f) (spit f text)))
        config {:project-dir dir :working-dir dir}
        live {:provider :mock :format :mock :model "live"
              :responses (fn [[system]]
                           ((requiring-resolve 'brainyard.json/write-str)
                            {:reasoning "" :tool-calls [] :goal-achieved true :next-user-prompt ""
                             :answer (if (str/includes? (str (:content system)) "## Instructions\nSHARP") "approved" "not sure")}))}]
    (put "agents/sharp/agent.edn" (pr-str {:instruction "SHARP: approve refunds." :tools []}))
    (put "agents/dull/agent.edn" (pr-str {:instruction "Answer something." :tools []}))
    (doseq [i (range 6)]
      (put (str "agents/sharp/tests/case-" i ".edn")
           (pr-str {:question (str "refund " i "?") :expect {:answered true :answer "approved"}})))
    (testing "each agent's pass rate, per case, and a verdict for the one that passes"
      (let [r (cases/eval-agents config "sharp" "dull" {:repeats 2 :lm live})]
        (is (= 1.0 (get-in r [:arms "sharp" :pass-rate])))
        (is (= 0.0 (get-in r [:arms "dull" :pass-rate])))
        (is (= 12 (get-in r [:arms "sharp" :runs]) (get-in r [:arms "dull" :runs])))
        (is (= 6 (count (:cases r))))
        (is (str/includes? (:verdict r) "sharp") (:verdict r))
        (is (not (str/includes? (:verdict r) "dull is better")))
        (testing "and why each agent's runs of a case failed (byj-amud)"
          (is (= (set (map #(str "case-" %) (range 6))) (set (map :case (:failures r)))))
          (is (every? #(= "dull" (:agent %)) (:failures r)) "sharp failed nothing")
          (is (every? #(= [2 2] [(:failed %) (:runs %)]) (:failures r)))
          (is (every? #(= 1 (count (:problems %))) (:failures r)) "the same problem twice is said once")
          (is (str/includes? (first (:problems (first (:failures r)))) "does not match \"approved\""))
          (is (= "not sure" (:answer (first (filter #(= "dull" (:agent %)) (:runs r)))))))))
    (testing "a spend cap reached stops it before the next run, and says so"
      (let [r (cases/eval-agents config "sharp" "dull" {:repeats 2 :lm live :max-cost 0.0})]
        (is (str/includes? (:stopped r) "spend cap"))
        (is (= 0 (get-in r [:arms "sharp" :runs])))))
    (testing "an agent nobody defines is said"
      (is (str/includes? (:error (cases/eval-agents config "sharp" "nobody" {:lm live})) "no agent named")))))
