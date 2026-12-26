;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.dev.memory-synonyms-spike
  "byj-tj23: ways for a memory to be hinted when its question names it in
  other words (RFC-042), over the questions, memories and labels
  memory_hint_replay_spike left in target/memory-hint-replay/.

    ask      a model gives each question more words to match on: a call a turn
    pick     a model picks from the memories' keys and first lines: a call a turn
    words    a model gives each MEMORY the words people would ask for it in:
             a call a memory, once, and none a turn

  The model's answers are kept in target/memory-synonyms/, which git ignores;
  only counts are printed, but by `show`. Questions go 30 to a call there; one
  to a call, as a session would send, for every 6th question, are

    single   `pick`, of the memories' keys and first lines
    names    `pick`, of the keys alone

  It spends, but for `report` and `show`. What was built, the names given to
  the turn's own model, is measured live by memory_hint_spike's `names-live`.

      jolt -A:dev -m brainyard.dev.memory-synonyms-spike ask|pick|words|single|names MODEL SHARD SHARDS
      jolt -A:dev -m brainyard.dev.memory-synonyms-spike show single|names
      jolt -A:dev -m brainyard.dev.memory-synonyms-spike report"
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.llm :as llm]
            [brainyard.memory :as memory]
            [brainyard.predictor :as predictor]))

(def from-dir "target/memory-hint-replay")
(def dir "target/memory-synonyms")

(defn- cut [s n] (let [s (str s)] (subs s 0 (min n (count s)))))
(defn- line [s] (cut (first (str/split-lines (str s))) 120))

(def words-out [:vector [:map [:id :string] [:words [:vector :string]]]])

(def specs
  {"ask" {:id "dev/ask-words" :strategy :predict :tier :light
          :description "Say which words a note a request needs would hold."
          :instructions "Each request below was made to a coding agent of a project that keeps short notes, mostly in English. For each, give up to 12 single words such a note would hold if it bore on the request: the request's own subject in English, and its synonyms and technical names. Only words that set the subject apart, never ones any request would share. A request with no subject gets none."
          :inputs [[:requests {:desc "Numbered"} :string]]
          :outputs [[:needs {:desc "One entry per request, by its number"} words-out]]}
   "pick" {:id "dev/pick-notes" :strategy :predict :tier :light
           :description "Pick the notes a request needs."
           :instructions "Below are the names and first lines of a coding project's notes, and some requests made to its agent. For each request, name the notes the agent should read first: a rule that applies to this very work, a fact the answer rests on, a trap this work runs into. A shared subject is not enough. Most requests need none: leave them out. At most two each."
           :inputs [[:notes {:desc "Name and first line"} :string] [:requests {:desc "Numbered"} :string]]
           :outputs [[:needs {:desc "One entry per request that needs a note: its number, and the notes' names as words"} words-out]]}
   "words" {:id "dev/note-words" :strategy :predict :tier :light
            :description "Say in which words people would ask for the work a note bears on."
            :instructions "A coding project keeps short notes for its agent. A note is found when a request shares words with it, and people ask in other words than the note's, and in English or Korean. For each note, give up to 20 single words a person would use in a request this note bears on, which the note does not hold: what they would call the work, the thing or the trouble, in English and in Korean, about half each. Only words that set this note's subject apart from the project's other notes, never ones any request would share."
            :inputs [[:notes {:desc "Each note's name and text"} :string]]
            :outputs [[:needs {:desc "One entry per note, by its name"} words-out]]}})

(defn- data [] (edn/read-string (slurp (io/file from-dir "data.edn"))))

(defn- batches [cmd {:keys [questions memories]}]
  (if (= cmd "words")
    (for [[[from repo] ms] (sort-by key (group-by (juxt :from :repo) memories)) b (partition-all 8 ms)]
      {:from from :repo repo :in {:notes (str/join "\n\n" (map #(str "## " (:key %) "\n" (cut (:content %) 1200)) b))}})
    (for [[from repo ms] (if (= cmd "pick")
                           (for [[[from repo] ms] (sort-by key (group-by (juxt :from :repo) memories))] [from repo ms])
                           (for [repo (sort (distinct (map :repo memories)))] [nil repo nil]))
          b (partition-all 30 (filter #(= repo (:repo %)) questions))]
      {:from from :repo repo
       :in (cond-> {:requests (str/join "\n\n" (map #(str (:n %) ". " (cut (str/replace (:q %) #"\s+" " ") 700)) b))}
             ms (assoc :notes (str/join "\n" (map #(str "- " (:key %) " — " (line (:content %))) ms))))})))

(defn spend! [cmd model shard shards]
  (let [lm (llm/create-lm :claude-code #(System/getenv %) {:model model})
        s (predictor/compile-spec (specs cmd))
        rows (vec (for [[i b] (map-indexed vector (batches cmd (data))) :when (= shard (mod i shards))
                        :let [r (try (predictor/run s (:in b) {:lm lm}) (catch Throwable e {:error (ex-message e)}))]]
                    (do (println cmd i (count (get-in r [:outputs :needs])) (or (:error r) "") (pr-str (:usage r))) (flush)
                        {:from (:from b) :repo (:repo b) :error (:error r) :needs (get-in r [:outputs :needs])})))]
    (io/make-parents (io/file dir "x"))
    (spit (io/file dir (str cmd "-" shard ".edn")) (pr-str rows))))

;; every 6th question, of all its repository's memories, stored and proposed
(defn single! [out model shard shards]
  (let [{:keys [questions memories]} (data)
        lm (llm/create-lm :claude-code #(System/getenv %) {:model model})
        s (predictor/compile-spec (specs "pick"))
        stores (group-by :repo memories)
        sample (filter #(stores (:repo %)) (take-nth 6 questions))
        rows (vec (for [[i q] (map-indexed vector sample) :when (= shard (mod i shards))
                        :let [t (System/currentTimeMillis)
                              r (try (predictor/run s {:notes (str/join "\n" (map #(str "- " (:key %) (when (= out "single") (str " — " (line (:content %))))) (stores (:repo q))))
                                                       :requests (str (:n q) ". " (cut (str/replace (:q q) #"\s+" " ") 700))}
                                                    {:lm lm})
                                     (catch Throwable e {:error (ex-message e)}))]]
                    {:n (:n q) :repo (:repo q) :error (:error r) :ms (- (System/currentTimeMillis) t) :usage (:usage r)
                     :keys (set (mapcat :words (get-in r [:outputs :needs])))}))]
    (spit (io/file dir (str out "-" shard ".edn")) (pr-str rows))))

(defn- answers [cmd]
  (mapcat #(edn/read-string (slurp %))
          (filter #(str/starts-with? (.getName ^java.io.File %) (str cmd "-")) (or (.listFiles (io/file dir)) []))))

(def gates {:min-score 4.25 :min-share 0.5 :min-cover 0.25 :length 0.25})

(defn report []
  (let [{:keys [questions memories]} (data)
        needs (into #{} (mapcat :needs) (mapcat #(edn/read-string (slurp %))
                                                (filter #(str/starts-with? (.getName ^java.io.File %) "labels-") (.listFiles (io/file from-dir)))))
        stores (group-by (juxt :from :repo) memories)
        num #(some-> (re-find #"\d+" (str %)) parse-long)
        asked (into {} (for [r (answers "ask") {:keys [id words]} (:needs r)] [(num id) words]))
        picked (into {} (for [r (answers "pick") {:keys [id words]} (:needs r)] [[(:from r) (num id)] (set words)]))
        said (into {} (for [r (answers "words") {:keys [id words]} (:needs r)] [[(:from r) (:repo r) id] words]))
        plain (fn [ms q] (memory/rank ms (:q q) gates))
        more (fn [ms] (mapv #(update % :content str " " (str/join " " (said [(:from %) (:repo %) (:key %)]))) ms))
        ways {"words match (now)" plain
              "ask, when none" (fn [ms q] (or (seq (plain ms q))
                                              (memory/rank ms (str/join " " (asked (:n q))) gates)))
              "pick, when none" (fn [ms q] (or (seq (plain ms q))
                                               (filter #((get picked [(:from (first ms)) (:n q)] #{}) (:key %)) ms)))
              "pick, always" (fn [ms q] (filter #((get picked [(:from (first ms)) (:n q)] #{}) (:key %)) ms))
              "memory's words" (fn [ms q] (memory/rank (more ms) (:q q) gates))
              "memory's words, when none" (fn [ms q] (or (seq (plain ms q)) (memory/rank (more ms) (:q q) gates)))}]
    (println "errors" (count (filter :error (mapcat answers ["ask" "pick" "words"])))
             "memories without words" (count (remove #(seq (said [(:from %) (:repo %) (:key %)])) memories)) "of" (count memories))
    (doseq [[from label] [[:stored "stored"] [:proposed "proposed"]]]
      (let [rows (for [q questions :let [ms (stores [from (:repo q)])] :when (seq ms)] [q ms])
            korean #(re-find #"[가-힣]" (:q %))
            want (for [[q ms] rows m ms :when (needs [(:n q) (:key m)])] q)]
        (println label (count rows) "questions," (count want) "needs," (count (filter korean want)) "of them asked in Korean")
        (doseq [[w f] ways]
          (let [hits (for [[q ms] rows h (f ms q)] [(boolean (needs [(:n q) (:key h)])) (boolean (korean q))])
                right (filter first hits)]
            (println (format "  %-26s %3d right of %3d (%d%%) · Korean %d of %d · turns %d" w (count right) (count hits)
                             (quot (* 100 (count right)) (max 1 (count hits)))
                             (count (filter second right)) (count (filter second hits))
                             (count (filter (fn [[q ms]] (seq (f ms q))) rows))))))))))

(defn report-single
  "The questions asked one to a call: right and wrong against the words match on
  the same questions and store, and what a call took. With `show`, each pair
  on which the pick and the labels differ, for a reader — a person's own words."
  [out show]
  (let [{:keys [questions memories]} (data)
        needs (into #{} (mapcat :needs) (mapcat #(edn/read-string (slurp %))
                                                (filter #(str/starts-with? (.getName ^java.io.File %) "labels-") (.listFiles (io/file from-dir)))))
        stores (group-by :repo memories)
        rows (answers out)
        by-n (into {} (map (juxt :n identity)) questions)
        score (fn [w f] (let [hits (for [r rows k (f r)] (boolean (needs [(:n r) k])))]
                          (println (format "  %-18s %d right of %d · turns %d" w (count (filter true? hits)) (count hits) (count (filter (comp seq f) rows))))))
        words (fn [r] (map :key (memory/rank (stores (:repo r)) (:q (by-n (:n r))) gates)))
        pick (fn [r] (filter (:keys r) (distinct (map :key (stores (:repo r))))))
        ms (vec (sort (map :ms rows)))]
    (println out (count rows) "questions," (count (filter :error rows)) "errors,"
             (count (for [r rows k (distinct (map :key (stores (:repo r)))) :when (needs [(:n r) k])] k)) "needs")
    (score "words match" words) (score "pick" pick)
    (score "pick, when none" #(or (seq (words %)) (pick %)))
    (println "  ms: median" (ms (quot (count ms) 2)) "p90" (ms (quot (* 9 (count ms)) 10))
             "· $ a call" (/ (reduce + (keep (comp :cost-usd :usage) rows)) (count rows)))
    (when show
      (doseq [r rows k (distinct (concat (pick r) (for [m (stores (:repo r)) :when (needs [(:n r) (:key m)])] (:key m))))
              :let [p (boolean ((:keys r) k)) l (boolean (needs [(:n r) k]))] :when (not= p l)]
        (println (if p "\nPICK ONLY " "\nLABEL ONLY") (:n r) (cut (str/replace (:q (by-n (:n r))) #"\s+" " ") 260) "\n   =>" k "—"
                 (cut (:content (first (filter #(= k (:key %)) (stores (:repo r))))) 220))))))

(defn -main [cmd & [model shard shards]]
  (case cmd
    "report" (do (report) (report-single "single" false) (report-single "names" false))
    "show" (report-single model true)
    ("single" "names") (single! cmd model (parse-long shard) (parse-long shards))
    (spend! cmd model (parse-long shard) (parse-long shards))))
