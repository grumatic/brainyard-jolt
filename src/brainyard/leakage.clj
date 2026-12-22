;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.leakage
  "Does a candidate quote the tasks it is measured on (RFC-078 \"The leakage
  critic\", byj-60wn.13)? One that does has memorised them, and its score
  says nothing of the next task. Not in brainyard, which measures no loop.

  Mechanical, no model: what the candidate says that the harness in force
  does not is held against each task by the words they share in a row, the
  task's id, and the identifiers that are the task's own. What a candidate is
  — a tree, a directory of words — and when it is asked about are the
  caller's."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]))

(def words-in-a-row
  "How many words of a question in a row are a quotation, measured on the
  bundled loops and words against meta10 (RFC-078,
  `dev/brainyard/dev/leakage_survey.clj`)."
  5)

;; --- text --------------------------------------------------------------------------

(defn- tokens
  "The words of `s` as written: split at whitespace, double quotes, brackets,
  commas and what a shell separates by, with the punctuation around each
  taken off and that inside kept, so a path, a qualified name or `tool's` is
  one word."
  [s]
  (->> (str/split (str s) #"[\s\"`,;|&<>()=$\[\]{}]+")
       (map #(str/replace % #"^[^\p{L}\p{N}]+|[^\p{L}\p{N}]+$" ""))
       (remove str/blank?)
       vec))

(defn text-of
  "`x` as the text a candidate or the harness says: a string as it is, a tree
  or any other data every string, keyword, symbol and number in it — not its
  printed form, where a newline in a string is a backslash and an n."
  [x]
  (if (coll? x)
    (str/join " " (map #(if (string? %) % (pr-str %)) (remove coll? (tree-seq coll? seq x))))
    (str x)))

(defn file-text
  "What a file named `name` that holds `s` says (`text-of`): an EDN file as the
  data it reads as, any other, or one that does not read, as it is."
  [name s]
  (text-of (or (when (str/ends-with? (str name) ".edn")
                 (try (edn/read-string s) (catch Throwable _ nil)))
               s)))

(defn dir-texts
  "What each file under directory `d` says (`file-text`): a words directory,
  `.brainyard/words/` or a candidate's."
  [d]
  (vec (for [^java.io.File f (sort-by str (file-seq (io/file (str d))))
             :when (.isFile f)]
         (file-text (.getName f) (slurp f)))))

(defn bundled-texts
  "What each bundled file of loops, words, tools and predictors says: the
  harness as byj ships it. They are named by
  `resources/brainyard/improve/harness.edn`, since a built binary cannot list
  a resource directory."
  []
  (vec (for [[dir names] (edn/read-string (slurp (io/resource "brainyard/improve/harness.edn")))
             n names]
         (file-text n (slurp (io/resource (str "brainyard/" dir "/" n)))))))

;; --- what is a task's own ------------------------------------------------------------

(defn- identifier?
  "Does word `w` look like a name rather than prose: a path, a file, a
  qualified or snake_case name, or one in camelCase, of four characters or
  more (a shell's `-qF` is none)."
  [w]
  (boolean (and (re-find #"\p{L}" w) (<= 4 (count w))
                (or (re-find #"[./_:]" w) (re-find #"[a-z][A-Z]" w)))))

(defn task-identifiers
  "The names that could give each of `tasks` away, `{id #{word}}`, as written:
  from its question, those that look like one (`identifier?`); from its
  checks, those and the hyphenated ones, since a check holds the answer
  (`spec-kind`) where a question's hyphens are mostly prose (`two-line`). A
  check several tasks have is the project's, not a task's, and gives none."
  [tasks]
  (let [shared (set (for [[c n] (frequencies (mapcat (comp distinct :checks) tasks)) :when (> n 1)] c))]
    (into {} (for [{:keys [id question checks]} tasks]
               [id (into (set (filter identifier? (tokens question)))
                         (filter #(or (identifier? %) (re-find #"\p{L}{2}-\p{L}{2}" %))
                                 (tokens (text-of (vec (for [c checks :when (not (shared c))]
                                                         (vals (dissoc c :type :name))))))))]))))

;; --- the critic ----------------------------------------------------------------------

(defn- grams [n ws] (map vec (partition n 1 ws)))

(defn- runs
  "The stretches of `ws` whose every `n` words in a row are in `hit?`, each as
  written: matches that overlap or touch are one."
  [n ws hit?]
  (let [lower (mapv str/lower-case ws)
        at (keep-indexed (fn [i g] (when (hit? g) i)) (grams n lower))]
    (mapv (fn [[from to]] (str/join " " (subvec (vec ws) from to)))
          (reduce (fn [acc i]
                    (if (and (seq acc) (<= i (second (peek acc))))
                      (conj (pop acc) [(first (peek acc)) (+ i n)])
                      (conj acc [i (+ i n)])))
                  [] at))))

(defn leaks
  "What `candidate` says of `tasks` that `in-force` does not already say:
  `[{:task :split :kind :text}]`, empty when it is clean.

  `candidate` and `in-force` are collections of texts or data (`text-of`): the
  loop or the words a candidate proposes, and the harness as it stands — what
  the candidate would replace, and as much of the rest as the caller has,
  since a name the harness uses anyway gives no task away. `:kind` is
  `:question` for `:n` (`words-in-a-row`) of its words in a row, or the whole
  of a shorter question of four words or more; `:id` for the task's id; and
  `:identifier` for a name of the task's own (`task-identifiers`). Case is
  not looked at. `:text` is what matched, as the task has it, and `:split`
  the task's, for a caller that may not say it to whoever wrote the
  candidate."
  [tasks in-force candidate & [{:keys [n] :or {n words-in-a-row}}]]
  (let [lower (fn [xs] (mapv str/lower-case (mapcat (comp tokens text-of) xs)))
        before (lower in-force)
        after (lower candidate)
        new-words (set/difference (set after) (set before))
        size (fn [ws] (min n (count ws)))
        asked (for [t tasks] (assoc t ::words (tokens (:question t))))
        ;; only the grams some question has are looked for in the harness
        by-size (into {} (for [k (distinct (map (comp size ::words) asked)) :when (>= k (min n 4))]
                           (let [wanted (set (mapcat #(grams k (mapv str/lower-case (::words %)))
                                                     (filter #(= k (size (::words %))) asked)))
                                 found (fn [ws] (set (filter wanted (grams k ws))))]
                             [k (set/difference (found after) (found before))])))
        names (task-identifiers tasks)]
    (vec (for [{:keys [id split] ws ::words} asked
               m (concat
                  (when-let [hits (by-size (size ws))]
                    (for [r (runs (size ws) ws hits)] {:kind :question :text r}))
                  (when (contains? new-words (str/lower-case (str id))) [{:kind :id :text (str id)}])
                  (for [w (sort (names id)) :when (contains? new-words (str/lower-case w))]
                    {:kind :identifier :text w}))]
           (merge {:task id} (when split {:split split}) m)))))

(defn said
  "One of `leaks`' matches in words."
  [{:keys [task kind text]}]
  (str "it quotes task " task ": its " (name kind) " " (pr-str text)))
