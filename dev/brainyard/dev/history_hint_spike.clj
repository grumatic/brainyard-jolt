;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.dev.history-hint-spike
  "byj-nc3z: would a turn be better off told of the earlier turns its question
  is about, as RFC-042 tells it of memories?

  Offline, no model: every question a person asked, replayed in time order
  against the turns OTHER sessions of its project had finished by then. What
  a hinted turn is worth is judged by what the two turns DID: it is `related`
  when both touched a file few turns touch. The same is counted for the
  newest turns and for turns drawn at random, so a rate means something.

  Prints numbers only, unless asked for `samples`: the questions are a
  person's own.

  Run:  jolt -A:dev -e \"(require 'brainyard.dev.history-hint-spike) (brainyard.dev.history-hint-spike/report)\""
  (:require [clojure.string :as str]
            [brainyard.memory :as memory]
            [brainyard.persist :as persist]
            [brainyard.projects :as projects]
            [brainyard.trajectory :as trajectory]))

(defn- files-of
  "The files a record's calls name, by their last two parts: a worktree's and
  its main checkout's are one."
  [r]
  (set (for [it (:iterations r) t (:tools it)
             :let [a (:args t)]
             s (when (map? a) (re-seq #"[\w./-]+\.(?:clj|cljc|edn|md|ts|tsx|js|py|sh|json|css|html|el|ya?ml)\b" (pr-str (vals a))))]
         (str/join "/" (take-last 2 (str/split s #"/"))))))

(defn- by-hand?
  "A person's question, not a notice, a report or a routine's prompt."
  [r]
  (let [q (str/trim (str (:question r)))]
    (and (not (:owner r)) (not (:injected-by r)) (not (str/blank? q))
         (not (re-find #"^(\[[a-z-]+\]|Agent stopped|Run #|/|!|<)" q))
         ;; a workflow's or a delegation's prompt, which no person typed
         (not (str/includes? q "[/loop"))
         (not (re-find #"(?i)^(run (feature|new-app)|again \d|the person, handing|stage \w+ of run|review the branch workflow|fix only this review|i'm resuming|work on the bead|you are )" q)))))

(defn load-turns
  "Every registered project's turns, `{repository [turn …]}` oldest first; a
  worktree's are its main checkout's."
  []
  (->> (for [{:keys [path slug worktree-of]} (projects/list-projects (projects/projects-root) {:unlisted? true})
             :when path
             :let [c {:project-dir path :working-dir path}]
             d (persist/session-dirs c)
             :let [id (.getName ^java.io.File d)]
             r (remove :owner (trajectory/read-trajectories c id))
             :let [q (str (:question r)) a (str (trajectory/record-answer r))]]
         {:repo (or worktree-of slug) :session id :turn (:turn r) :at (or (:ts r) 0) :q q :a a :hand? (by-hand? r)
          :files (files-of r) :qw (set (memory/keywords q)) :aw (set (memory/keywords (subs a 0 (min 1500 (count a)))))})
       (group-by :repo)
       (into {} (map (fn [[k v]] [k (vec (sort-by :at v))])))))

(defn- prepare [turns]
  (let [n (count turns)
        file-df (frequencies (mapcat :files turns))
        rare (set (for [[f d] file-df :when (<= d (max 3 (* 0.05 n)))] f))
        idf (fn [k] (let [df (frequencies (mapcat k turns))]
                      (into {} (for [[w d] df] [w (Math/log (/ (+ 17.0 n) (+ 1.0 d)))]))))
        turns (mapv #(assoc % :rare (set (filter rare (:files %))) :qaw (into (:qw %) (:aw %))) turns)]
    {:turns turns :idf {:qw (idf :qw) :qaw (let [df (frequencies (mapcat :qaw turns))]
                                             (into {} (for [[w d] df] [w (Math/log (/ (+ 17.0 n) (+ 1.0 d)))])))}}))

(defn cases
  "The questions replayed: a person's, whose turn touched a rare file, with
  20 or more earlier turns of other sessions to hint from. A question asked
  again and again is replayed once, and the same past question is in the pool
  once: a /loop's prompt, matched with itself, made 82% of the strictest
  setting's hints look related. At most `per-repo`
  a repository, spread evenly."
  [by-repo per-repo]
  (vec (for [[_ ts] by-repo
             :let [{:keys [turns idf]} (prepare ts)
                   once (fn [ts] (vals (into {} (map (juxt #(str/trim (:q %)) identity)) ts)))
                   qs (for [t (sort-by :at (once turns))
                            :when (and (:hand? t) (seq (:rare t)) (seq (:qw t)))
                            :let [pool (vec (sort-by :at (once (filter #(and (< (:at %) (:at t)) (not= (:session %) (:session t)) (:hand? %)
                                                                                  (not= (str/trim (:q %)) (str/trim (:q t))))
                                                                            turns))))]
                            :when (>= (count pool) 20)]
                        {:t t :pool pool :idf idf})
                   step (max 1 (quot (count qs) per-repo))]
             c (take per-repo (take-nth step qs))]
         c)))

(defn hints
  "The turns a question is told of: `:doc` (`:qw`, the past question's words;
  `:qaw`, its answer's too), at least `:min-score` of shared rarity, at least
  `:cover` of the question's own, half the best's, `:max` of them. With
  `:cos`, instead, at least that cosine of the two texts' rarities, which a
  long text that holds a word of everything does not reach."
  [{:keys [t pool idf]} {:keys [doc min-score cover max cos] :or {cover 0 max 3 min-score 0}}]
  (let [w (idf doc)
        sum (fn [ws] (reduce + 0.0 (map #(get w % 0) ws)))
        total (sum (:qw t))
        sq (fn [ws] (reduce + 0.0 (map #(let [x (get w % 0)] (* x x)) ws)))
        own (sq (:qw t))
        like (fn [p] (let [d (* own (sq (doc p)))]
                       (if (pos? d) (/ (sq (filter (doc p) (:qw t))) (Math/sqrt d)) 0)))
        scored (->> pool
                    (map (fn [p] (assoc p :score (if cos (like p) (sum (filter (doc p) (:qw t)))))))
                    (filter #(or (nil? cos) (>= (:score %) cos)))
                    (filter #(and (>= (:score %) min-score) (or cos (>= (:score %) (* cover total)))))
                    (sort-by (juxt (comp - :score) (comp - :at))))
        best (:score (first scored) 0)]
    (vec (take max (filter #(>= (* 2 (:score %)) best) scored)))))

(defn- related? [t p] (boolean (some (:rare t) (:rare p))))

(def settings
  (vec (for [doc [:qw :qaw] cover [0 0.3 0.5] s [4.5 8 12]] {:doc doc :min-score s :cover cover})))

(def cosines
  (vec (for [doc [:qw :qaw] c [0.2 0.3 0.4 0.5]] {:doc doc :cos c})))

(defn- refers-back?
  "Does the question itself speak of an earlier time?"
  [t]
  (boolean (re-find #"(?i)지난번|저번|이전 세션|예전에|전에 (했|만든|물|말|논의)|last time|previous session|earlier session|we (did|discussed|decided)" (:q t))))

(defn- pct [a b] (if (pos? b) (format "%d%%" (Math/round (/ (* 100.0 a) b))) "-"))

(defn- line [label cs pick]
  (let [runs (for [c cs] [(:t c) (pick c)])
        given (filter (comp seq second) runs)
        hs (for [[t ps] given p ps] (related? t p))]
    (println (format "%-46s given %4s · related %4s of %d · any related %4s of turns given"
                     label (pct (count given) (count cs)) (pct (count (filter true? hs)) (count hs)) (count hs)
                     (pct (count (filter (fn [[t ps]] (some #(related? t %) ps)) given)) (count given))))))

(defn report
  ([] (report 200))
  ([per-repo]
   (let [by-repo (load-turns)
         cs (cases by-repo per-repo)
         firsts (set (for [[_ ts] by-repo [_ s] (group-by :session ts) :let [f (first (filter :hand? s))] :when f] [(:session f) (:at f)]))
         first? (fn [c] (firsts [(:session (:t c)) (:at (:t c))]))
         hand (filter :hand? (mapcat val by-repo))
         r (java.util.Random. 7)]
     (println (count cs) "questions replayed, of" (count (distinct (map (comp :repo :t) cs))) "repositories; pool"
              (quot (reduce + (map (comp count :pool) cs)) (max 1 (count cs))) "turns on average")
     (println (count hand) "questions by hand in all," (count (filter refers-back? hand)) "speak of an earlier time")
     (line "3 at random" cs (fn [{:keys [pool]}] (vec (repeatedly 3 #(nth pool (.nextInt r (count pool)))))))
     (line "3 newest" cs (fn [{:keys [pool]}] (take-last 3 pool)))
     (doseq [s settings] (line (pr-str s) cs #(hints % s)))
     (doseq [s cosines] (line (pr-str s) cs #(hints % s)))
     (let [fs (filterv first? cs)]
       (println "\na session's first question:" (count fs))
       (line "3 newest" fs (fn [{:keys [pool]}] (take-last 3 pool)))
       (doseq [s [{:doc :qw :min-score 8 :cover 0.3} {:doc :qaw :min-score 8 :cover 0.3} {:doc :qw :cos 0.3} {:doc :qaw :cos 0.2}]]
         (line (pr-str s) fs #(hints % s)))))))

(defn samples
  "`n` replayed questions with what `setting` hints, to be read by a person."
  [n setting]
  (let [cut (fn [s n] (let [s (str/replace (str s) #"\s+" " ")] (subs s 0 (min n (count s)))))
        cs (filterv #(seq (hints % setting)) (cases (load-turns) 120))]
    (doseq [[i c] (map-indexed vector (take n (take-nth (max 1 (quot (count cs) n)) cs)))]
      (println (str "\nQ" i) (cut (:q (:t c)) 160))
      (doseq [h (hints c setting)]
        (println "  -" (format "%.2f" (double (:score h))) (if (related? (:t c) h) "R" " ") (cut (:q h) 130))))))
