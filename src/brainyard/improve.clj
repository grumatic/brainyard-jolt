;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.improve
  "An improvement run's archive, and the choice of the next parent (RFC-078
  \"The archive\", \"Choosing a parent\", byj-60wn.14). Not in brainyard, which
  has no improver.

    ~/.brainyard/projects/<slug>/improve/<run>/
      archive.edn        a vector, one entry a candidate, the oldest first
      run.edn            what the run itself is and has spent (`improve-run`)
      candidates/<id>/   loop.edn, words/ or params.edn, and prediction.edn

  Mechanism: it is told what to keep, and does not know when or why it is
  called, runs no stage and judges nothing. Every candidate is kept, the
  loser and the `:hack-suspect` too; nothing here takes one out.

  An archive is what a run learned, so it is never guessed at: one that is
  missing, will not read or is not an archive throws, and is left as it is.
  A write goes to a file beside it and is renamed over it, so a process that
  dies leaves the archive as it was. Writes of one process take turns; two
  processes writing one run's archive are not guarded against, a run being
  one process's.

  No tool writes any of it (`permission/evaluator-kinds`)."
  (:require [brainyard.loop-eval :as loop-eval]
            [brainyard.loop-proposals :as loop-proposals]
            [brainyard.projects :as projects]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]))

;; --- where ----------------------------------------------------------------------

(defn improve-dir
  "`improve/` of the project's folder of the home, which holds a directory a
  run (`projects/runtime-path`)."
  [config]
  (projects/runtime-path (loop-proposals/project-dir config) "improve"))

(defn- bare
  "`s` when it names one directory entry; throws for anything that could
  name another place."
  [what s]
  (if (and (string? s) (re-matches #"[A-Za-z0-9_][A-Za-z0-9._-]*" s))
    s
    (throw (ex-info (str "not a " what ": " (pr-str s)) {:type ::bad-name}))))

(defn run-dir
  "The directory of run `run`. Not created."
  [config run]
  (io/file (improve-dir config) (bare "run" run)))

(defn archive-file
  "Run `run`'s `archive.edn`."
  [config run]
  (io/file (run-dir config run) "archive.edn"))

(defn candidate-dir
  "Where run `run` keeps candidate `id`'s own files. Not created."
  [config run id]
  (io/file (run-dir config run) "candidates" (bare "candidate" id)))

;; --- reading and writing ----------------------------------------------------------

(defn- read-one
  "The one EDN form `text` holds; throws when it holds none, a broken one, or
  anything after it, which `edn/read-string` would pass over."
  [text]
  (with-open [r (java.io.PushbackReader. (java.io.StringReader. text))]
    (let [v (edn/read {:eof ::none} r)]
      (when (or (= ::none v) (not= ::none (edn/read {:eof ::none} r)))
        (throw (ex-info "it does not hold one value" {})))
      v)))

(defn- archive?
  "Is `v` what an archive holds: a vector of maps, each with an `:id` of its
  own?"
  [v]
  (and (vector? v)
       (every? #(and (map? %) (string? (:id %))) v)
       (or (empty? v) (apply distinct? (map :id v)))))

(defn read-archive
  "Run `run`'s entries, the oldest first. Throws when its archive is missing,
  will not read, or is not an archive: what a run learned is never taken for
  nothing, which the next write would then make true."
  [config run]
  (let [f (archive-file config run)
        unreadable #(ex-info (str "the archive " f " cannot be read: " % "; it is left as it is")
                             {:type ::unreadable :file (str f)})
        v (try (if (.isFile f) (read-one (slurp f)) ::missing)
               (catch Throwable e (throw (unreadable (ex-message e)))))]
    (cond
      (= ::missing v) (throw (unreadable "there is no such file"))
      (not (archive? v)) (throw (unreadable "it is no vector of entries with an :id each"))
      :else v)))

(defn- edn-text
  "`v` as EDN text that reads back as `v`, whatever printer limits are bound;
  throws when it does not, as a fn or an exception in it would not."
  [v]
  (let [text (binding [*print-length* nil *print-level* nil] (with-out-str (pp/pprint v)))]
    (when-not (= v (try (read-one text) (catch Throwable _ ::broken)))
      (throw (ex-info "not kept: it holds a value that does not read back from EDN" {:type ::not-edn})))
    text))

(defn- write-whole!
  "`v` to `f` through a file beside it and a rename: `f` holds what it held
  or all of `v`. A rename that fails throws, and is not made good by a copy,
  which could stop half way."
  [^java.io.File f v]
  (let [text (edn-text v)
        tmp (io/file (.getParentFile f) (str "." (.getName f) "." (random-uuid) ".tmp"))]
    (try
      (spit tmp text)
      (when-not (.renameTo tmp f)
        (throw (ex-info (str "could not replace " f) {:type ::not-written :file (str f)})))
      (finally (.delete tmp)))))

(def ^:private lock (Object.))

(defn new-run!
  "A directory for a new run, holding an empty archive: the run's name, which
  every other fn here takes."
  [config]
  (let [dir (doto (improve-dir config) (.mkdirs))
        ts (System/currentTimeMillis)
        ;; mkdir claims the name: false when another run has it
        run (first (filter #(.mkdir (io/file dir %))
                           (cons (str "run-" ts) (map #(str "run-" ts "-" %) (range 2 100)))))]
    (when-not run
      (throw (ex-info (str "could not make a run's directory in " dir) {:type ::not-written})))
    (write-whole! (archive-file config run) [])
    run))

;; --- the run's own state ----------------------------------------------------------

(defn run-file
  "Run `run`'s `run.edn`."
  [config run]
  (io/file (run-dir config run) "run.edn"))

(defn read-run
  "What run `run` is and has done, the map `improve-run` keeps. Throws when it
  is missing or will not read, as `read-archive` does: what a run has spent,
  and whether it asked the held-out split, is never taken for nothing."
  [config run]
  (let [f (run-file config run)
        v (try (if (.isFile f) (read-one (slurp f)) (throw (ex-info "there is no such file" {})))
               (catch Throwable e
                 (throw (ex-info (str "the run " f " cannot be read: " (ex-message e)) {:type ::unreadable :file (str f)}))))]
    (when-not (map? v)
      (throw (ex-info (str "the run " f " cannot be read: it is no map") {:type ::unreadable :file (str f)})))
    v))

(defn update-run!
  "Run `run`'s state made `(f state & args)`, `{}` for one that has none yet,
  written whole; the state as it is now."
  [config run f & args]
  (locking lock
    (let [now (apply f (if (.exists (run-file config run)) (read-run config run) {}) args)]
      (write-whole! (run-file config run) now)
      now)))

(defn runs
  "The names of the project's runs, the oldest first."
  [config]
  (vec (sort (for [^java.io.File d (or (.listFiles (improve-dir config)) [])
                   :when (and (.isDirectory d) (str/starts-with? (.getName d) "run-"))]
               (.getName d)))))

(def ^:private one-file
  ;; the kinds whose change is one value; a :words change is a directory
  {:loop "loop.edn" :params "params.edn"})

(defn- next-id
  "The first of c01, c02 … after the entries that neither an entry nor a
  directory has: a run stopped between the two left files with no entry."
  [config run entries]
  (let [taken (set (map :id entries))]
    (first (remove #(or (taken %) (.exists (candidate-dir config run %)))
                   (map #(format "c%02d" %) (iterate inc (inc (count entries))))))))

(defn add-candidate!
  "Keep a new candidate of run `run`, and return its entry, with the `:id` it
  was given.

  `entry` holds `:kind` (`:loop`, `:words` or `:params`), `:prediction` (a
  map), `:parent` (the id of an entry, nil when made from what is in force)
  and whatever else is known of it: `:diff-hash`, `:byj`, `:model`, `:set`,
  `:set-hash`, `:checks-hash`. `change` is what it proposes: the tree, the
  params, or for `:words` the directory that holds them, copied.

  Its files are written before its entry, so an entry always has them. It
  starts with no scores, no reports and a cost of 0. Throws, with the archive
  as it was, for an unknown kind, no prediction, a words directory that is
  not there, and a parent that is no entry or is `:hack-suspect`."
  [config run {:keys [kind parent prediction] :as entry} change]
  (locking lock
    (let [entries (read-archive config run)
          bad #(throw (ex-info (str "not kept: " %) {:type ::bad-candidate}))
          p (first (filter #(= parent (:id %)) entries))]
      (cond
        (not (or (= :words kind) (one-file kind))) (bad (str "a candidate is a :loop, :words or :params, not " (pr-str kind)))
        (not (map? prediction)) (bad "a candidate carries a prediction, a map")
        (contains? entry :id) (bad "a candidate is given its :id here")
        (and parent (nil? p)) (bad (str "its parent " (pr-str parent) " is no entry of " run))
        (= :hack-suspect (:verdict p)) (bad (str "its parent " parent " is :hack-suspect"))
        (and (= :words kind) (not (.isDirectory (io/file (str change))))) (bad (str change " is not a directory of words"))
        (and (not= :words kind) (nil? change)) (bad "it changes nothing"))
      (let [id (next-id config run entries)
            e (merge {:scores {} :cost 0.0 :reports [] :traces []} entry {:id id :parent parent})
            ;; before any file is made: what cannot be kept leaves nothing
            _ (edn-text e)
            d (doto (candidate-dir config run id) (.mkdirs))]
        (if (= :words kind)
          (loop-eval/copy-tree! (io/file (str change)) (doto (io/file d "words") (.mkdirs)))
          (write-whole! (io/file d (one-file kind)) change))
        (write-whole! (io/file d "prediction.edn") prediction)
        (write-whole! (archive-file config run) (conj entries e))
        e))))

(def ^:private settled
  ;; what a candidate is and was expected to do: a prediction rewritten once
  ;; the result is known would be none
  [:id :parent :kind :diff-hash :prediction])

(defn update-entry!
  "`stage-end`, what a stage that ended learned of candidate `id` of run
  `run`, added to its entry; the entry as it is now. Called as each stage ends, so a run stopped
  half way keeps what it had learned.

  - `:scores`, `{split {task score}}`: a split's scores beside the others'
  - `:cost`, USD of this stage: added to what the earlier ones cost. nil is a
    stage nobody could price, and the whole is then nil and stays so, never
    the sum of the rest; a stage that spent nothing gives no `:cost`, or 0
  - `:reports`, `:traces`: added after the earlier ones
  - anything else, `:stage-reached` and `:verdict` first: put in place of
    what was there

  Throws, with the archive as it was, for a candidate that has no entry, and
  for a change to what it was made as: `:id`, `:parent`, `:kind`,
  `:diff-hash`, `:prediction`."
  [config run id stage-end]
  (locking lock
    (let [entries (read-archive config run)
          i (first (keep-indexed (fn [i e] (when (= id (:id e)) i)) entries))
          fixed (filter #(contains? stage-end %) settled)]
      (when (nil? i)
        (throw (ex-info (str "no candidate " (pr-str id) " in " run) {:type ::no-entry})))
      (when (seq fixed)
        (throw (ex-info (str "not changed: " (str/join ", " fixed) " of a candidate is what it was made with")
                        {:type ::settled})))
      (let [e (nth entries i)
            {:keys [scores cost reports traces]} stage-end
            now (cond-> (merge e (dissoc stage-end :scores :cost :reports :traces))
                  scores (update :scores merge scores)
                  (contains? stage-end :cost) (assoc :cost (when (and cost (:cost e)) (+ (:cost e) cost)))
                  reports (update :reports into reports)
                  traces (update :traces into traces))]
        (write-whole! (archive-file config run) (assoc entries i now))
        now))))

;; --- the next parent ------------------------------------------------------------

(defn- val-scores
  "`e`'s score on each of `tasks`, or nil when it has not all of them, or
  there are none to have."
  [e tasks]
  (let [ss (map #(get-in e [:scores :val %]) tasks)]
    (when (and (seq ss) (every? number? ss)) ss)))

(defn- saved
  "The dollars a run `e` won by, when it won by cost and has failed nothing
  since; 0 for any other, and for what is in force."
  [{:keys [lead why]}]
  (if (and (= :cost (:metric lead)) (nil? why)) (or (:by lead) 0) 0))

(defn- dominates?
  "Does `a` score as well as `b` on every one of `tasks`, and better on one,
  and save as much? Never when either was not scored on all of them. A run
  aimed at cost lets a candidate score a little lower, within the margin, so
  its checks alone do not say that it is outdone (byj-60wn.25)."
  [a b tasks]
  (let [as (val-scores a tasks)
        bs (val-scores b tasks)]
    (boolean (and as bs (every? true? (map >= as bs)) (some true? (map > as bs))
                  (>= (saved a) (saved b))))))

(defn front
  "The Pareto front of `entries` and what is in force, over `val-tasks`, the
  ids of every val task that scores (canaries aside): the entries scored on
  all of them, less any `:hack-suspect`, and `in-force`, `{:scores {:val
  {task score}}}`; each that no other dominates. In force first, its `:id`
  nil, then the entries as the archive has them, the oldest first. Equal
  scores dominate neither way, so both are kept, and one that won by cost is
  dominated only by one that saved as much. In force with no scores, or
  not all of them, can be compared with nothing and is kept. Pure."
  [entries in-force val-tasks]
  (let [members (into [(assoc in-force :id nil)]
                      (filter #(and (not= :hack-suspect (:verdict %)) (val-scores % val-tasks)))
                      entries)]
    (filterv (fn [m] (not-any? #(dominates? % m val-tasks) members)) members)))

(defn choose-parent
  "What the next candidate is made from, as its `:parent` says it: the id of
  an entry, or nil for what is in force. Of the `front`, the one with the
  fewest children — every entry made from it counts, whatever became of it —
  then the cheaper, then the older. What is in force cost the run nothing
  and is older than any entry; an entry with a nil `:cost`, which nobody
  could price, comes after every priced one. Pure."
  [entries in-force val-tasks]
  (let [children (frequencies (map :parent entries))
        age (into {nil -1} (map-indexed (fn [i e] [(:id e) i])) entries)
        rank (fn [{:keys [id cost]}]
               (let [cost (if (nil? id) 0 cost)]
                 [(get children id 0) (if cost 0 1) (or cost 0) (age id)]))]
    (:id (first (sort-by rank (front entries in-force val-tasks))))))
