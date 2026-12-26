;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.dev.memory-hint-replay-spike
  "byj-slyo: which memories the questions people really asked are hinted
  (RFC-042), against which of them a reader says each question needs.

  Three steps, each kept in target/memory-hint-replay/, which git ignores:
  the questions and memories are a person's own, so only counts are printed.

    load!   the recorded questions of the repositories SLUG…, and their
            memories: the store's, and those memory_candidates_spike proposed
    label!  a model names, once, the memories each question needs. It spends:
            a `claude -p` call for every 30 questions
    report  each setting of `memory/rank` against those labels; no model

      jolt -A:dev -m brainyard.dev.memory-hint-replay-spike load SLUG…
      jolt -A:dev -m brainyard.dev.memory-hint-replay-spike label MODEL SHARD SHARDS
      jolt -A:dev -m brainyard.dev.memory-hint-replay-spike report"
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.llm :as llm]
            [brainyard.memory :as memory]
            [brainyard.persist :as persist]
            [brainyard.predictor :as predictor]
            [brainyard.projects :as projects]
            [brainyard.secrets :as secrets]
            [brainyard.session-history :as session-history]))

(def dir "target/memory-hint-replay")

(defn- cut [s n] (let [s (str s)] (subs s 0 (min n (count s)))))

(defn- by-hand? [q]
  (not (re-find #"^(\[[a-z-]+\]|Agent stopped|/|Run #|Stage |The person, handing|run (feature|new-app)|again \d)|\[/loop" q)))

(defn load! [slugs]
  (let [ps (filter #((set slugs) (or (:worktree-of %) (:slug %)))
                   (projects/list-projects (projects/projects-root) {:unlisted? true}))
        turns (vec (for [{:keys [path slug worktree-of]} ps
                         :let [c {:project-dir path :working-dir path}]
                         d (persist/session-dirs c)
                         t (session-history/texts c (.getName ^java.io.File d))
                         :when (not (str/blank? (str (:question t))))]
                     {:repo (or worktree-of slug) :session (.getName ^java.io.File d) :at (:at t)
                      :q (secrets/redact-str (str (:question t)))}))
        ended (fn [id] (reduce max 0 (map :at (filter #(= id (:session %)) turns))))
        proposed (for [f (or (.listFiles (io/file "target/memory-candidates")) []) :when (str/ends-with? (.getName f) ".edn")
                       r (edn/read-string (slurp f)) c (:candidates r)]
                   {:repo (:repo r) :key (:key c) :content (:memory c) :at (ended (:id r)) :from :proposed})
        stored (for [{:keys [path slug worktree-of]} ps :when (not worktree-of)
                     m (:memories (memory/list-memories {:project-dir path :working-dir path}))]
                 {:repo slug :key (:key m) :content (:content m) :at 0 :from :stored})
        questions (->> turns (filter #(by-hand? (:q %))) (sort-by :at)
                       (reduce (fn [[seen out] t] (let [k [(:repo t) (str/trim (:q t))]]
                                                    (if (seen k) [seen out] [(conj seen k) (conj out t)])))
                               [#{} []])
                       second
                       (map-indexed #(assoc %2 :n %1)) vec)]
    (io/make-parents (io/file dir "data.edn"))
    (spit (io/file dir "data.edn") (pr-str {:turns turns :questions questions :memories (vec (concat stored proposed))}))
    (println (count turns) "turns," (count questions) "questions," (count stored) "stored and" (count proposed) "proposed memories")))

(defn- data [] (edn/read-string (slurp (io/file dir "data.edn"))))

(def spec
  {:id "dev/label-hints" :strategy :predict :tier :standard
   :description "Say which stored notes each question needs."
   :instructions "A coding project keeps short notes for its agents. Below are the notes and some questions people asked an agent of that project. For each question, name the notes that an agent about to work on it would do WORSE without: the note says a rule that applies to this very work, a fact the answer rests on, or a trap this work runs into. Sharing words or a general subject with the question is not enough. Most questions need no note: leave them out. Name at most two for a question."
   :inputs [[:notes {:desc "Each note's key and text"} :string] [:questions {:desc "Numbered"} :string]]
   :outputs [[:needs {:desc "One entry per question and note it needs"}
              [:vector [:map [:question :int] [:key :string]]]]]})

(defn label! [model shard shards]
  (let [{:keys [questions memories]} (data)
        lm (llm/create-lm :claude-code #(System/getenv %) {:model model})
        s (predictor/compile-spec spec)
        batches (for [[repo qs] (sort-by key (group-by :repo questions)) b (partition-all 30 qs)] [repo b])
        rows (vec (for [[i [repo b]] (map-indexed vector batches) :when (= shard (mod i shards))
                        :let [ms (filter #(= repo (:repo %)) memories)]
                        :when (seq ms)
                        :let [r (try (predictor/run s {:notes (str/join "\n\n" (map #(str "## " (:key %) "\n" (cut (:content %) 900)) ms))
                                                       :questions (str/join "\n\n" (map #(str (:n %) ". " (cut (str/replace (:q %) #"\s+" " ") 700)) b))}
                                                    {:lm lm})
                                     (catch Throwable e {:error (ex-message e)}))
                              ok (set (map :n b)) ks (set (map :key ms))]]
                    (do (println repo (count b) "questions" (count (get-in r [:outputs :needs])) "needs" (or (:error r) "") (pr-str (:usage r))) (flush)
                        {:error (:error r) :asked ok
                         :needs (set (for [{:keys [question key]} (get-in r [:outputs :needs]) :when (and (ok question) (ks key))] [question key]))})))]
    (spit (io/file dir (str "labels-" shard ".edn")) (pr-str rows))))

(def settings
  [{:min-score 4.5 :min-share 0.5}
   {:min-score 4.5 :min-share 0.5 :length 0.25}
   {:min-score 4.5 :min-share 0.5 :min-cover 0.25}
   {:min-score 4.5 :min-share 0.5 :min-cover 0.25 :length 0.25}
   ;; the session tree's (loops/session.edn :session/memory-hint)
   {:min-score 4.25 :min-share 0.5 :min-cover 0.25 :length 0.25}
   {:min-score 4.5 :min-share 0.5 :min-cover 0.35 :length 0.25}
   {:min-score 4.5 :min-share 0.5 :min-cover 0.45}
   {:min-score 6 :min-share 0.5 :min-cover 0.35}])

(defn report
  "For each setting, over each repository's stored and its proposed memories
  apart: the turns hinted, and of the memories hinted those the labels say the
  question needs. Every question is asked of every memory, whenever either was
  made: what is measured is the match."
  []
  (let [{:keys [questions memories]} (data)
        needs (into #{} (mapcat :needs) (mapcat #(edn/read-string (slurp %))
                                                (filter #(str/starts-with? (.getName ^java.io.File %) "labels-") (.listFiles (io/file dir)))))
        stores (group-by (juxt :from :repo) memories)]
    (doseq [s settings]
      (println (pr-str s))
      (doseq [from [:stored :proposed]]
        (let [rs (for [q questions :let [ms (stores [from (:repo q)])] :when (seq ms)]
                   {:need (count (filter #(needs [(:n q) (:key %)]) ms))
                    :hits (mapv #(boolean (needs [(:n q) (:key %)])) (memory/rank ms (:q q) s))})
              hits (mapcat :hits rs)]
          (println (format "  %-9s %d questions, %d hinted · %d right of %d hints · %d needed" (name from) (count rs)
                           (count (filter (comp seq :hits) rs)) (count (filter true? hits)) (count hits) (reduce + (map :need rs)))))))))

(defn -main [cmd & args]
  (case cmd
    "load" (load! args)
    "label" (let [[model shard shards] args] (label! model (parse-long shard) (parse-long shards)))
    "report" (report)))
