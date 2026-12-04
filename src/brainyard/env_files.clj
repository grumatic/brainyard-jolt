;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.env-files
  "A run's environment from its `.env` files (RFC-013 \"The environment\",
  byj-tbku): the person's `~/.brainyard/.env`, the project's `.env` and a
  session's own (`persist/session-env-file`), merged in that order, each
  filling what the one below it left unset; a variable the process itself
  has, not blank, wins over every file.

  brainyard's `core/env_files.clj` overlays an agent's file on the child
  processes it spawns; here the layers are the person's, the project's and
  the session's, and what they give reaches the processes a session starts —
  the bash tool, a task, an MCP server, a model run as a process — through
  `process-env` (divergence `session-env-file`).

  An env-fn made here carries its box as metadata, so whatever holds the
  env-fn (a ctx, a subagent's ctx, an MCP box) can give a child process what
  the files say without being handed anything else. Mechanism only."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.config :as config]
            [brainyard.projects :as projects]))

(defn parse
  "A `.env` file's text as {name value}: `NAME=value` lines, `export`
  allowed, one pair of surrounding quotes taken off, `#` lines skipped."
  [text]
  (into {}
        (for [line (str/split-lines (str text))
              :let [line (str/trim line)
                    [_ k v] (re-matches #"(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(.*)" line)]
              :when (and k (not (str/starts-with? line "#")))]
          [k (-> v str/trim (str/replace #"^\"(.*)\"$" "$1") (str/replace #"^'(.*)'$" "$1"))])))

;; --- what the process itself has ----------------------------------------------------

(def keys-var
  "The variable a byj names, in a child's environment, the keys it gave that
  child from its user's and project's `.env` (comma-separated): the child
  reads them as unset and takes them from its OWN files, so a byj started for
  another project gets that project's values, not the parent's. What a
  session's own `.env` gave is not listed: it reaches the child as its
  environment, and wins there as it did in the parent."
  "BY_ENV_FILE_KEYS")

(defn- given-keys []
  (set (remove str/blank? (map str/trim (str/split (str (System/getenv keys-var)) #",")))))

(defn real
  "The process's own value of `k`: nil when it is blank, or when the byj that
  started this one gave it from a file (`keys-var`)."
  [k]
  (let [v (System/getenv k)]
    (when-not (or (str/blank? v) (contains? (given-keys) k)) v)))

;; --- the files ------------------------------------------------------------------------

(defn user-file
  "The person's `.env`: `~/.brainyard/.env` — beside the registry of
  projects, so a test's own home has its own (`projects/projects-root`)."
  []
  (if-let [root (projects/projects-root)]
    (io/file (.getParentFile (io/file root)) ".env")
    (io/file (str (System/getenv "HOME")) ".brainyard" ".env")))

(defn- canonical [f] (try (.getCanonicalPath (io/file f)) (catch Throwable _ (.getAbsolutePath (io/file f)))))

(defn project-file
  "The project's `.env` for `dir`: `dir`'s own; for a linked worktree with
  none, its main checkout's; else the nearest walking up. The person's own
  file is never the project's: walking up from a folder under
  `~/.brainyard` (a chat's home) passes it by."
  [dir]
  (let [user (canonical (user-file))
        env-in (fn [d] (let [f (io/file d ".env")]
                         (when (and (.isFile f) (not= user (canonical f))) f)))
        d (.getAbsoluteFile (io/file (str (or dir "."))))]
    (or (env-in d)
        (some-> (projects/main-checkout (str d)) env-in)
        (loop [d (.getParentFile d)]
          (when d (or (env-in d) (recur (.getParentFile d))))))))

(defn guarded
  "The variables a session's own `.env` never sets: every `:permissions`
  key's BY_* and the sandbox's. That file is the one an agent can reach in
  the session's folder of the home, and what it wrote there would loosen
  its own permissions from its next turn. A project's `.env` sets them as
  its config.edn does, as it always has."
  []
  (set (for [[k {:keys [family]}] config/config-items :when (= :permissions family)]
         (config/env-name k))))

(defn- guarded? [g k] (or (contains? g k) (str/starts-with? k "BY_SANDBOX")))

(defn- read-file [f]
  (try (when (and f (.isFile (io/file f))) (parse (slurp f))) (catch Throwable _ nil)))

(defn snapshot
  "What the files say for a session working in `dir` whose own `.env` is
  `session-file` (nil: none): `{:layers [{:layer :file :values}…] :values
  {k v} :sources {k layer} :refused {k layer}}`, the layers lowest first —
  `:user`, `:project`, `:session` — each present only when its file is; a
  later layer's value wins over an earlier one's. `:refused` is what the
  session's file named of `guarded`, left out."
  [dir session-file]
  (let [g (guarded)
        layers (vec (for [[layer f] [[:user (user-file)] [:project (project-file dir)] [:session session-file]]
                          :let [vs (read-file f)]
                          :when vs]
                      {:layer layer :file (canonical f) :values vs}))
        refused (into {} (for [{:keys [layer values]} layers
                               :when (= :session layer)
                               k (keys values)
                               :when (guarded? g k)]
                           [k layer]))
        kept (fn [{:keys [layer values]}]
               (if (not= :session layer) values (into {} (remove (fn [[k _]] (guarded? g k)) values))))]
    {:layers layers
     :values (apply merge {} (map kept layers))
     :sources (into {} (for [l layers k (keys (kept l))] [k (:layer l)]))
     :refused refused}))

;; --- a box, re-read at a turn's start ------------------------------------------------

(defn box
  "A run's or a session's environment as it stands: `dir`, the session's own
  `.env` (`session-file`, nil for none) and the snapshot last read."
  ([dir] (box dir nil))
  ([dir session-file]
   (atom {:dir dir :session-file session-file :snapshot (snapshot dir session-file)})))

(defn refresh!
  "Read `b`'s files again — with `session-file` when given, the session's
  own `.env` from now on. The keys whose value changed (an added key, a
  removed one, another value), sorted; empty when none did."
  ([b] (refresh! b ::same))
  ([b session-file]
   (let [{:keys [dir] :as m} @b
         sf (if (= ::same session-file) (:session-file m) session-file)
         now (snapshot dir sf)
         before (:values (:snapshot m))
         after (:values now)]
     (reset! b (assoc m :session-file sf :snapshot now))
     (vec (sort (for [k (distinct (concat (keys before) (keys after)))
                      :when (not= (get before k) (get after k))]
                  k))))))

(defn env-fn
  "How a name becomes a value for a run reading `b`: the process's own
  value, else the files'. Carries `b`, so `process-env` can find it."
  [b]
  (with-meta (fn [k] (or (real k) (get-in @b [:snapshot :values k])))
    {::box b}))

(defn box-of
  "The box an env-fn made by `env-fn` reads, else nil."
  [f]
  (::box (meta f)))

(defn file-env
  "What the files give a child of the run `f` (an env-fn) starts: {k v} of
  every value the process does not have itself, and `keys-var` naming those
  that came from the person's or the project's file. Empty for an env-fn of
  no box."
  [f]
  (if-let [b (box-of f)]
    (let [{:keys [values sources]} (:snapshot @b)
          given (into {} (for [[k v] values :when (nil? (real k))] [k v]))
          listed (sort (for [k (keys given) :when (not= :session (get sources k))] k))]
      (cond-> given (seq listed) (assoc keys-var (str/join "," listed))))
    {}))

(defn process-env
  "The whole environment for a child process of the run `f` (an env-fn) —
  what jolt's `:env` replaces the environment with: this process's, less
  what a parent byj gave from its files, with `file-env` over it. nil when
  that is the process's own, so the caller passes no `:env` at all."
  [f]
  (let [fe (file-env f)
        given (given-keys)]
    (when (or (seq fe) (seq given))
      (merge (apply dissoc (into {} (System/getenv)) keys-var given) fe))))

;; --- what a person sees, and the session's file written ------------------------------

(defn describe
  "The keys a session working in `dir` with `session-file` has from its
  files, for a person to read: `[{:name :layer :value :overridden :refused}]`
  by name, the value masked (`mask`), `:overridden` when the process's own
  value wins over the file's, `:refused` when the session's file named a
  guarded key."
  [dir session-file mask]
  (let [{:keys [values sources refused]} (snapshot dir session-file)]
    (vec (sort-by :name
                  (concat (for [[k v] values]
                            (cond-> {:name k :layer (name (get sources k)) :value (mask v)}
                              (real k) (assoc :overridden true)))
                          (for [[k layer] refused :when (not (contains? values k))]
                            {:name k :layer (name layer) :refused true}))))))

(defn mask
  "`v` as a person is shown it: its length's worth of `•`, at most 8, with
  its last four characters when it is long enough to keep them hidden."
  [v]
  (let [v (str v) n (count v)]
    (cond (zero? n) ""
          (< n 12) (apply str (repeat (min n 8) "•"))
          :else (str (apply str (repeat 8 "•")) (subs v (- n 4))))))

(defn write!
  "Write `text` as `f`, a session's `.env`, readable by its owner alone; an
  empty text removes it. The file."
  [f text]
  (let [f (io/file f)]
    (if (str/blank? (str text))
      (do (.delete f) f)
      (do (io/make-parents f)
          (spit f (let [t (str text)] (if (str/ends-with? t "\n") t (str t "\n"))))
          (.setReadable f false false) (.setReadable f true true)
          (.setWritable f false false) (.setWritable f true true)
          f))))
