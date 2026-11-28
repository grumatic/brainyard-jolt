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
  copying the rest. A file there with no bundled counterpart, and a key the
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

(def dir
  "Where a project's overlay is, under its root."
  ".brainyard/words")

(def overlaid
  "The resource directories under `resources/brainyard/` a project may overlay."
  ["prompts/" "tools/descriptions/"])

(def not-overlaid
  "Files under `overlaid` that are read once for the process, not for a
  project, and so are not overlaid, with why."
  {"prompts/schemas.edn" "read once, into the process's schema registry, before any project is known"
   "tools/descriptions/index.edn" "names the bundled files; an overlay changes words, it adds no file of them"})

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

(defn generation
  "What `project-dir`'s overlay holds — `{path [modified length]}`, `{}` for
  none — taken again when the last look is over a second old. Two equal
  generations read the same words."
  [project-dir]
  (if-let [^java.io.File d (root project-dir)]
    (let [k (.getPath d)
          now (System/currentTimeMillis)
          {:keys [at files]} (get @listings k)]
      (if (and at (< (- now at) listing-ms))
        files
        (let [files (if (.isDirectory d) (list-files d) {})]
          (swap! listings assoc k {:at now :files files})
          files)))
    {}))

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

(defn- overlay-of
  "The overlay file of `path` in `project-dir`, with its stamp, or nil."
  [project-dir path]
  (when (overlaid? path)
    (when-let [stamp (get (generation project-dir) path)]
      [(io/file (root project-dir) path) stamp])))

(defn text
  "The text at `path` under `resources/brainyard/` (\"prompts/answer-format.md\"):
  the project's overlay of it when there is one, else the bundled file."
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
   (let [bundled (bundled-edn path)]
     (if-let [[f stamp] (overlay-of project-dir path)]
       (cached [:edn (.getPath ^java.io.File f) stamp]
               #(let [m (try (edn/read-string (slurp f)) (catch Throwable _ nil))]
                  (if (map? m) (merge bundled (select-keys m (keys bundled))) bundled)))
       bundled))))

;; --- what a turn was given ---------------------------------------------------------

(defn- bundled? [path] (some? (io/resource (str "brainyard/" path))))

(defn overlays
  "What `project-dir` overlays, for the turn's record: one map a file, its
  `:path` under `resources/brainyard/`, and `:keys` an EDN overlay changes;
  with `:problem` when it changes nothing — no such bundled file, a
  directory nobody may overlay, an unreadable or non-map EDN, keys the bundled
  map does not have (`:unknown-keys`). Empty when there is no overlay."
  [project-dir]
  (vec (for [[path _] (generation project-dir)]
         (cond
           (contains? not-overlaid path) {:path path :problem (str "not overlaid: " (not-overlaid path))}
           (not (overlaid? path)) {:path path :problem "not a directory words are overlaid in (prompts/, tools/descriptions/)"}
           (not (bundled? path)) {:path path :problem "no bundled file at this path"}
           (str/ends-with? path ".edn")
           (let [m (try (edn/read-string (slurp (io/file (root project-dir) path))) (catch Throwable e e))
                 known (set (keys (bundled-edn path)))]
             (cond
               (instance? Throwable m) {:path path :problem (str "unreadable EDN: " (ex-message m))}
               (not (map? m)) {:path path :problem "not a map; an EDN overlay is merged key by key"}
               :else (let [unknown (vec (remove known (keys m)))]
                       (cond-> {:path path :keys (vec (sort-by str (filter known (keys m))))}
                         (seq unknown) (assoc :unknown-keys unknown)))))
           :else {:path path}))))
