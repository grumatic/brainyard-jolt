;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.dev.config-hints-spike
  "Config suggestions' thresholds, measured offline (byj-kre5.4): the four
  signals of `brainyard.config-hints` counted over the trajectories of past
  simulation runs, at no model cost.

      jolt -A:dev -m brainyard.dev.config-hints-spike ~/Projects/byj-sim

  Per session: its records, the model's calls and failed calls, each
  signal's raw count (cut results over `:max-output-chars`, the most a
  procedure shape or a `tool$run` body shape repeated, unbound tools), the
  candidates past their thresholds under the defaults, and the first record
  after which any candidate passed (when the session tree would first have
  judged). Then, per signal, how many sessions passed it."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.config :as config]
            [brainyard.config-hints :as ch]
            [brainyard.persist :as persist]
            [brainyard.tool-distill :as tool-distill]
            [brainyard.trajectory :as trajectory]))

(defn defaults
  "Every config key at its default, in project `dir`."
  [dir]
  (assoc (into {} (for [[k v] config/config-items] [k (:default v)])) :project-dir dir))

(defn session-records
  "`[[session-id records]]` for project `dir`, records oldest first."
  [dir]
  (for [s (persist/session-dirs {:project-dir dir})
        :when (.isDirectory ^java.io.File s)
        :let [rs (try (vec (sort-by :ts (trajectory/read-trajectories {:project-dir dir} (.getName ^java.io.File s))))
                      (catch Throwable _ []))]
        :when (seq rs)]
    [(.getName ^java.io.File s) rs]))

(defn- model-calls [rs]
  (for [r rs it (:iterations r) c (:tools it) :when (trajectory/model-call? c)] c))

(def plain-tools
  "Tools every turn reaches for: a shape made only of them is an edit cycle,
  not a procedure worth a skill."
  #{"bash" "read-file" "write-file" "update-file" "grep" "list-dir"
    "list-tools" "get-tool-info" "search"})

(defn- max-repeat [xs]
  (if (seq xs) (apply max (vals (frequencies xs))) 0))

(defn session-row [dir sid rs]
  (let [cfg (defaults dir)
        hints (ch/hints)
        calls (model-calls rs)
        answered (filter :success rs)
        shapes (filter #(>= (count %) 2) (map ch/procedure-shape answered))
        bodies (keep tool-distill/body-shape (ch/run-bodies rs))
        cands (ch/candidates cfg rs hints)
        first-at (some (fn [n] (when (seq (ch/candidates cfg (subvec rs 0 n) hints)) n))
                       (range 1 (inc (count rs))))]
    {:project (.getName (io/file dir)) :session sid
     :records (count rs) :answered (count answered)
     :calls (count calls) :failed (count (filter #(or (:error? %) (:failed? %)) calls))
     :cuts (count (ch/cut-results rs (:max-output-chars cfg)))
     :cuts-over-4000 (count (filter #(and (number? (:full-chars %)) (> (:full-chars %) 4000)) calls))
     :unbound (count (ch/unbound-calls rs hints))
     :cuts-spilled (count (filter #(and (number? (:full-chars %)) (> (:full-chars %) (:max-output-chars cfg)) (:spilled %)) calls))
     :cuts-read-back (let [cs (vec calls)]
                       (count (for [[i c] (map-indexed vector cs)
                                    :when (and (number? (:full-chars c)) (> (:full-chars c) (:max-output-chars cfg)) (:spilled c))
                                    :when (some #(str/includes? (pr-str (:args %)) (str (:spilled c))) (subvec cs (inc i)))]
                                c)))
     :procedure-max (max-repeat shapes)
     :body-max (max-repeat bodies)
     :specific-max (max-repeat (filter #(some (complement plain-tools) %) shapes))
     :specific-repeated (vec (for [[s n] (frequencies (filter #(some (complement plain-tools) %) shapes)) :when (>= n 2)]
                               (str (str/join " → " s) " ×" n)))
     :candidates (mapv (juxt :signal :count) cands)
     :evidence (vec (mapcat :evidence cands))
     :shapes (vec (map #(str/join " → " %) shapes))
     :first-at first-at}))

(defn- project-dirs
  "`arg` itself when it is a project with sessions, else the directories in it
  (a root such as ~/Projects/byj-sim)."
  [arg]
  (if (seq (session-records arg))
    [(io/file arg)]
    (sort (filter #(.isDirectory ^java.io.File %) (or (.listFiles (io/file arg)) [])))))

(defn -main [& args]
  (let [args (or (seq args) [(str (System/getProperty "user.home") "/Projects/byj-sim")])
        dirs (vec (mapcat project-dirs args))
        rows (vec (for [d dirs [sid rs] (session-records (str d))] (session-row (str d) sid rs)))]
    (doseq [r rows] (prn r))
    (println)
    (println "sessions:" (count rows) " projects:" (count dirs))
    (println "sessions with any candidate:" (count (filter (comp seq :candidates) rows)))
    (doseq [sig [:unbound-tool :cut-result :repeated-procedure :repeated-body]]
      (println (format "  %-20s %d" (name sig)
                       (count (filter #(some (fn [[s _]] (= s sig)) (:candidates %)) rows)))))
    (println "cuts per session (over :max-output-chars):" (frequencies (map :cuts rows)))
    (println "cuts / spilled / read back afterwards, sessions with cuts:")
    (doseq [r rows :when (pos? (:cuts r))]
      (println "  " (:session r) "calls" (:calls r) "cuts" (:cuts r) "spilled" (:cuts-spilled r) "read-back" (:cuts-read-back r)))
    (println "cuts per session (over 4000):" (frequencies (map :cuts-over-4000 rows)))
    (println "unbound per session:" (frequencies (map :unbound rows)))
    (println "procedure max repeat:" (frequencies (map :procedure-max rows)))
    (println "body max repeat:" (frequencies (map :body-max rows)))
    (println "first-at (record):" (frequencies (keep :first-at rows)))
    (println "records per session:" (frequencies (map :records rows)))
    (println "\nrepeated-procedure evidence, by how many sessions showed it:")
    (doseq [[e n] (take 25 (sort-by (comp - val) (frequencies (mapcat :evidence rows))))]
      (println (format "  %3d  %s" n e)))
    (println "\nprocedure max repeat, plain-tool shapes left out:" (frequencies (map :specific-max rows)))
    (println "sessions passing at repeats 2 / 3, plain shapes left out:"
             (count (filter #(>= (:specific-max %) 2) rows)) "/" (count (filter #(>= (:specific-max %) 3) rows)))
    (println "their repeated shapes:")
    (doseq [r rows :when (seq (:specific-repeated r))]
      (println "  " (:project r) (:specific-repeated r)))
    (println "\nanswered-turn shapes (>= 2 tools), by turns, top 25:")
    (doseq [[s n] (take 25 (sort-by (comp - val) (frequencies (mapcat :shapes rows))))]
      (println (format "  %3d  %s" n s)))))
