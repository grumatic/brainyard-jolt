;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.dev.leakage-survey
  "How many words in a row are a quotation of a task, and which names are a
  task's own (byj-60wn.13, RFC-078 \"The leakage critic\")?

      jolt -A:dev -m brainyard.dev.leakage-survey [CASES.edn]

  No model. The tasks are a set's cases, meta10's when none is named.

  - **False matches**: each bundled loop and each file of words is taken as if
    a candidate had just written it, against all the others as the harness in
    force. None was written from these tasks, so a match is ordinary words.
  - **Quotations caught**: each question put into a candidate whole, and with
    every k-th word changed, as a proposer that rewords a little would."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.leakage :as leakage]))

(def ^:private places ["loops" "prompts" "tools" "predictors"])

(defn harness
  "Each bundled loop's and words file's text, `[[path text] …]`."
  []
  (vec (for [p places
             ^java.io.File f (sort-by str (file-seq (io/file "resources/brainyard" p)))
             :when (.isFile f)]
         [(str f) (first (leakage/dir-texts f))])))

(defn cases [file]
  (vec (map-indexed (fn [i c] {:id (str "case-" i) :question (:question c)
                               :checks (or (:checks c) [{:type :command :name "check" :run (:check c)}])})
                    (edn/read-string (slurp file)))))

(defn- reword [q k]
  (str/join " " (map-indexed (fn [i w] (if (= (dec k) (mod i k)) "xyzzy" w)) (str/split q #"\s+"))))

(defn -main [& [file]]
  (let [ts (cases (or file ".brainyard/loops/tasks/meta10.cases.edn"))
        h (harness)
        texts (mapv second h)
        kind (fn [k ls] (filter #(= k (:kind %)) ls))
        rest-of (fn [i] (into (subvec texts 0 i) (subvec texts (inc i))))
        ;; matches of file i taken as new, for each length
        ;; a file that matches nothing by itself matches nothing beside the
        ;; rest, so only the others are held against the whole harness
        sweep (fn [n] (vec (mapcat (fn [i] (when (seq (leakage/leaks ts [] [(texts i)] {:n n}))
                                             (map #(assoc % :file (first (h i))) (leakage/leaks ts (rest-of i) [(texts i)] {:n n}))))
                                   (range (count h)))))
        caught (fn [n f] (count (filter (fn [t] (seq (kind :question (leakage/leaks [t] [] [(f (:question t))] {:n n})))) ts)))]
    (println (count ts) "tasks;" (count h) "files," (reduce + (map #(count (str/split % #"\s+")) texts)) "words")
    (println "words of a question:" (str/join " " (sort (map #(count (str/split (:question %) #"\s+")) ts))))
    (println "\n n | files matched, of" (count h) "| questions matched | caught whole | every 8th word changed | every 6th | every 5th")
    (doseq [n (range 2 11)]
      (let [ms (kind :question (sweep n))]
        (println (format "%2d | %3d | %2d | %2d | %2d | %2d | %2d" n (count (distinct (map :file ms))) (count (distinct (map :task ms)))
                         (caught n identity) (caught n #(reword % 8)) (caught n #(reword % 6)) (caught n #(reword % 5))))
        (when (<= 4 n) (doseq [m (distinct (map (juxt :text :file) ms))] (println "      " (pr-str m))))))
    (println "\nnames matched when a bundled file is taken as new:")
    (doseq [m (distinct (map (juxt :text :file) (kind :identifier (sweep 10))))] (println "  " (pr-str m)))
    (println "\na task's own names, * the harness uses already:")
    (let [used (set (map :text (leakage/leaks ts [] texts {:n 10})))]
      (doseq [[id ws] (sort-by (comp parse-long #(subs % 5) key) (leakage/task-identifiers ts))]
        (println "  " id (str/join " " (map #(str (when (used %) "*") %) (sort ws))))))))
