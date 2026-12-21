;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.words
  "The words the model reads, found where a project may have changed them
  (byj-8wu, RFC-001). They are `resources/brainyard/`'s — `prompts/` and
  `tools/descriptions/`, moved out of src by byj-2e8 — and a project overlays
  any of them with a file at the same path under `<project>/.brainyard/words/`,
  as its `.brainyard/loops/<name>.edn` is found before the bundled loop:
  a `.md` (or any text) whole, an `.edn` map key by key, merged onto the
  bundled one, so a project changes one notice or one description without
  copying the rest. A primitive tool's spec and a built-in predictor's have
  their words overlaid and nothing else (`spec-words`, byj-8wu.1). A file there with no bundled counterpart, and a key the
  bundled map does not have, change nothing and are named by `overlays`.

  Nothing else is overlaid: what a gate decides by (`permission/read-only.edn`)
  is behaviour, not words, and a loop, a predictor and an agent have places of
  their own. The directory is the person's, as a loop is: the gates refuse a
  tool writing it (RFC-012).

  Which project is the turn's: a reader passes its `:project-dir`, or reads
  `*project-dir*`, which the kernel binds where a turn's ctx is made, where a
  leaf runs and where a tool is called. With none, the bundled words are
  read, byte for byte what they were.

  An overlay is read again once it changes: the files under the directory are
  listed at most once a second per project, and a change in any of them —
  added, removed, written — is a new generation of what is read."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:dynamic *project-dir*
  "The project whose overlay is read when a reader names none; nil reads the
  bundled words. Bound by the kernel (`agent/make-ctx`, `bt` leaves,
  `tools/call-tool`)."
  nil)

(def ^:dynamic *agent-dir*
  "The directory of the agent a turn runs as, whose own `words/` is read
  before the project's overlay (byj-g6eq); nil for none. Bound by the kernel
  where it binds `*project-dir*`, from the run's `:agent-dir`."
  nil)

(def dir
  "Where a project's overlay is, under its root."
  ".brainyard/words")

(def overlaid
  "The resource directories under `resources/brainyard/` a project may overlay."
  ["prompts/" "tools/descriptions/"])

(def not-overlaid
  "Files under `resources/brainyard/` a project might name and that are not
  overlaid, with why."
  {"prompts/schemas.edn" "the shared schemas' :desc reach no request: the JSON Schema a model is sent carries none of them, and a field naming one is described by its predictor's spec"
   "tools/descriptions/index.edn" "names the bundled files; an overlay changes words, it adds no file of them"
   "tools/index.edn" "names the primitive tools; an overlay changes their words, not which there are"})

(defn spec-kind
  "`:tool` for a primitive tool's spec (`tools/<name>.edn`), `:predictor` for a
  built-in predictor's (`predictors/<id>.edn`), else nil: specs whose WORDS
  alone a project overlays — `{:description …, :desc {name …}}` for a tool,
  its own line and its arguments' and result's (`:result`); `{:desc {field
  …}}` for a predictor, its fields' — never what they do (byj-8wu.1)."
  [path]
  (when-not (contains? not-overlaid path)
    (cond
      (re-matches #"tools/[a-z0-9-]+\.edn" path) :tool
      (re-matches #"predictors/[a-z0-9-]+/[a-z0-9-]+\.edn" path) :predictor)))

(defn- overlaid? [path]
  (and (some #(str/starts-with? path %) overlaid) (not (contains? not-overlaid path))))

(defn root
  "`project-dir`'s overlay directory, whether it exists or not; nil with none."
  [project-dir]
  (when-not (str/blank? (str project-dir))
    (io/file (str project-dir) dir)))

;; --- what is there ---------------------------------------------------------------

(def ^:private listings (atom {}))

(def ^:private listing-ms
  "How long a project's listing is trusted before it is taken again."
  1000)

(defn- list-files [^java.io.File d]
  (into (sorted-map)
        (for [^java.io.File f (file-seq d)
              :when (.isFile f)
              :let [rel (str/replace (subs (.getPath f) (inc (count (.getPath d)))) "\\" "/")]
              :when (not (str/starts-with? (.getName f) "."))]
          [rel [(.lastModified f) (.length f)]])))

(defn- generation-at
  "What overlay directory `d` holds, `{path [modified length]}`, taken again
  when the last look is over a second old."
  [^java.io.File d]
  (let [k (.getPath d)
        now (System/currentTimeMillis)
        {:keys [at files]} (get @listings k)]
    (if (and at (< (- now at) listing-ms))
      files
      (let [files (if (.isDirectory d) (list-files d) {})]
        (swap! listings assoc k {:at now :files files})
        files))))

(defn generation
  "What `project-dir`'s overlay holds — `{path [modified length]}`, `{}` for
  none — taken again when the last look is over a second old. Two equal
  generations read the same words."
  [project-dir]
  (if-let [^java.io.File d (root project-dir)]
    (generation-at d)
    {}))

(defn agent-root
  "An agent's own overlay directory, `<agent-dir>/words`, or nil."
  [agent-dir]
  (when-not (str/blank? (str agent-dir))
    (io/file (str agent-dir) "words")))

(defn agent-generation
  "What `*agent-dir*`'s own overlay holds, `{}` for none."
  []
  (if-let [d (agent-root *agent-dir*)] (generation-at d) {}))

;; --- reading ---------------------------------------------------------------------

(defn- bundled-text [path]
  (or (some-> (io/resource (str "brainyard/" path)) slurp)
      (throw (ex-info (str "resource not found: brainyard/" path) {:path path}))))

(def ^:private bundled-edn
  (memoize (fn [path] (edn/read-string (bundled-text path)))))

(def ^:private cache (atom {}))

(defn- cached [k f]
  (if-let [[_ v] (find @cache k)]
    v
    (let [v (f)] (swap! cache assoc k v) v)))

(defn- project-overlay-of
  "The overlay file of `path` in `project-dir`, with its stamp, or nil."
  [project-dir path]
  (when (overlaid? path)
    (when-let [stamp (get (generation project-dir) path)]
      [(io/file (root project-dir) path) stamp])))

(defn- agent-overlay-of
  "The overlay file of `path` in `*agent-dir*`'s own words/, with its stamp,
  or nil (byj-g6eq)."
  [path]
  (when (overlaid? path)
    (when-let [d (agent-root *agent-dir*)]
      (when-let [stamp (get (generation-at d) path)]
        [(io/file d path) stamp]))))

(defn- overlay-of
  "The overlay file of `path` a turn reads: its agent's own, else its
  project's, with its stamp, or nil."
  [project-dir path]
  (or (agent-overlay-of path) (project-overlay-of project-dir path)))

(defn- input-names
  "The argument names of a malli `[:map …]` input schema."
  [schema]
  (when (and (vector? schema) (= :map (first schema)))
    (keep #(when (and (vector? %) (keyword? (first %))) (first %)) (rest schema))))

(defn- spec-names
  "What a spec's `:desc` overlay may name."
  [kind spec]
  (set (case kind
         :tool (conj (vec (input-names (:input-schema spec))) :result)
         :predictor (map first (concat (:inputs spec) (:outputs spec))))))

(defn- spec-overlay
  "An overlay of a spec's words as read: `{:map m}`, or `{:problem why}`."
  [kind spec ^java.io.File f]
  (let [m (try (edn/read-string (slurp f)) (catch Throwable e e))]
    (cond
      (instance? Throwable m) {:problem (str "unreadable EDN: " (ex-message m))}
      (not (map? m)) {:problem "not a map: {:description …, :desc {name …}}"}
      :else {:map m})))

(defn spec-words
  "A primitive tool's or a built-in predictor's words (`spec-kind`) as the
  project overlays them: `{:description s, :desc {name s}}` holding only what
  the spec has (a tool's line, its arguments' and `:result`'s; a predictor's
  fields'), or nil with no overlay."
  ([path] (spec-words path *project-dir*))
  ([path project-dir]
   (when-let [kind (spec-kind path)]
     (when-let [stamp (get (generation project-dir) path)]
       (let [f (io/file (root project-dir) path)]
         (cached [:spec (.getPath f) stamp]
                 #(when-let [m (:map (spec-overlay kind (bundled-edn path) f))]
                    (let [names (spec-names kind (bundled-edn path))
                          desc (into {} (filter (fn [[k v]] (and (names k) (string? v)))) (:desc m))]
                      (not-empty (cond-> {}
                                   (and (= :tool kind) (string? (:description m))) (assoc :description (:description m))
                                   (seq desc) (assoc :desc desc)))))))))))

(defn text
  "The text at `path` under `resources/brainyard/` (\"prompts/answer-format.md\"):
  the agent's own overlay of it when the turn's agent has one, else the
  project's, else the bundled file."
  ([path] (text path *project-dir*))
  ([path project-dir]
   (if-let [[f stamp] (overlay-of project-dir path)]
     (cached [:text (.getPath ^java.io.File f) stamp] #(slurp f))
     (cached [:text path] #(bundled-text path)))))

(defn edn-map
  "The EDN map at `path` under `resources/brainyard/`, with the project's
  overlay of it merged on key by key. An overlay that is not a map is not
  read (`overlays` says why)."
  ([path] (edn-map path *project-dir*))
  ([path project-dir]
   ;; bundled, then the project's keys, then the agent's own (byj-g6eq)
   (let [bundled (bundled-edn path)
         layer (fn [base [f stamp]]
                 (cached [:edn (.getPath ^java.io.File f) stamp (hash base)]
                         #(let [m (try (edn/read-string (slurp f)) (catch Throwable _ nil))]
                            (if (map? m) (merge base (select-keys m (keys bundled))) base))))]
     (cond-> bundled
       (project-overlay-of project-dir path) (layer (project-overlay-of project-dir path))
       (agent-overlay-of path) (layer (agent-overlay-of path))))))

;; --- what a turn was given ---------------------------------------------------------

(defn- bundled? [path] (some? (io/resource (str "brainyard/" path))))

(defn overlays-in
  "What the words directory `d` — a project's `.brainyard/words`, or a
  candidate laid out as one — overlays: one map a file, its
  `:path` under `resources/brainyard/`, and `:keys` an EDN overlay changes;
  with `:problem` when it changes nothing — no such bundled file, a
  directory nobody may overlay, an evaluator predictor (`:evaluator? true`,
  byj-60wn.3), an unreadable or non-map EDN, keys the bundled map does not
  have (`:unknown-keys`). Empty when there is no overlay."
  [^java.io.File d]
  (vec (for [[path _] (if (and d (.isDirectory d)) (list-files d) {})]
         (cond
           (contains? not-overlaid path) {:path path :problem (str "not overlaid: " (not-overlaid path))}
           (not (or (overlaid? path) (spec-kind path)))
           {:path path :problem "not a place words are overlaid in (prompts/, tools/descriptions/, tools/<name>.edn, predictors/<id>.edn)"}
           (not (bundled? path)) {:path path :problem "no bundled file at this path"}
           ;; a predictor that scores a task is read as bundled, whatever
           ;; overlays it (predictor/load-predictor, byj-60wn.3)
           (and (= :predictor (spec-kind path)) (:evaluator? (bundled-edn path)))
           {:path path :problem "not overlaid: an evaluator predictor is read as bundled (byj-60wn.3)"}
           (spec-kind path)
           (let [kind (spec-kind path)
                 {m :map :keys [problem]} (spec-overlay kind (bundled-edn path) (io/file d path))
                 names (spec-names kind (bundled-edn path))
                 tops (if (= :tool kind) #{:description :desc} #{:desc})]
             (if problem
               {:path path :problem problem}
               (let [ks (concat (when (and (= :tool kind) (contains? m :description)) [:description])
                                (for [k (keys (:desc m)) :when (names k)] [:desc k]))
                     unknown (concat (remove tops (keys m))
                                     (for [k (keys (:desc m)) :when (not (names k))] [:desc k]))]
                 (cond-> {:path path :keys (vec ks)}
                   (seq unknown) (assoc :unknown-keys (vec unknown))))))
           (str/ends-with? path ".edn")
           (let [m (try (edn/read-string (slurp (io/file d path))) (catch Throwable e e))
                 known (set (keys (bundled-edn path)))]
             (cond
               (instance? Throwable m) {:path path :problem (str "unreadable EDN: " (ex-message m))}
               (not (map? m)) {:path path :problem "not a map; an EDN overlay is merged key by key"}
               :else (let [unknown (vec (remove known (keys m)))]
                       (cond-> {:path path :keys (vec (sort-by str (filter known (keys m))))}
                         (seq unknown) (assoc :unknown-keys unknown)))))
           :else {:path path}))))

(defn overlays
  "What `project-dir` overlays, for the turn's record (`overlays-in`)."
  [project-dir]
  (if-let [d (root project-dir)] (overlays-in d) []))
