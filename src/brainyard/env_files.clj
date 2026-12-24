;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.env-files
  "A run's environment from its `.env` and `.secrets.env` files (RFC-013
  \"The environment\", byj-tbku, byj-o2mg), each kept in the person's home,
  never in a work tree: the person's `~/.brainyard/`, the project's folder of
  the home (`<project-home>/`, a linked worktree reading its main checkout's)
  and a session's own (`persist/session-env-file`, its parent's below it when
  it was forked), merged in that order, each filling what the one below it
  left unset; a variable the process itself has, not blank, wins over every
  file.

  What a `.env` says reaches the processes a session starts — the bash tool,
  a task, an MCP server, a model run as a process — through `process-env`:
  the model can read it there. What a `.secrets.env` says reaches only byj
  itself (a provider's key), an MCP server whose spec needs it by name, and a
  model run as a process the key its provider takes: never the bash tool, a
  task or a child's environment, so the model is not shown it by asking for
  the environment.

  The work tree's own `.env` is the application's. byj reads it for one more
  release below the project's file of the home, saying so (`:tree`).

  brainyard's `core/env_files.clj` overlays an agent's file on the child
  processes it spawns; here the layers are the person's, the project's and
  the session's (divergence `session-env-file`).

  An env-fn made here carries its box as metadata, so whatever holds the
  env-fn (a ctx, a subagent's ctx, an MCP box) can give a child process what
  the files say without being handed anything else. Mechanism only."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.effect :as fx]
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

(defn- sets-bypass?
  "Does variable `k` with value `v` choose `:permission-mode :bypass`
  (byj-br8z)?"
  [k v]
  (and (= (config/env-name :permission-mode) k) (= :bypass (config/coerce "keyword" v))))

(defn real
  "The process's own value of `k`: nil when it is blank, when the byj that
  started this one gave it from a file (`keys-var`), or when it chooses
  bypass in a shell an agent started: that is a person's to choose, and a
  team member started there asks its leader instead (byj-br8z)."
  [k]
  (let [v (System/getenv k)]
    (when-not (or (str/blank? v) (contains? (given-keys) k)
                  (and (sets-bypass? k v) (fx/tool-shell? #(System/getenv %))))
      v)))

;; --- the files ------------------------------------------------------------------------

(def env-name
  "A layer's file of variables the session's processes are given."
  ".env")

(def secrets-name
  "A layer's file of variables the session's processes are not given: byj's
  own, an MCP server's that names one, a model process's key (byj-o2mg)."
  ".secrets.env")

(defn env-file?
  "Is `f` one of the files a session's environment is read from — a `.env` or
  a `.secrets.env` by its name? What every copy, export and share leaves out
  (byj-o2mg)."
  [f]
  (contains? #{env-name secrets-name} (.getName (io/file (str f)))))

(defn user-file
  "The person's `.env` (`nm` another of the layer's files, `secrets-name`):
  `~/.brainyard/.env` — beside the registry of projects, so a test's own home
  has its own (`projects/projects-root`)."
  ([] (user-file env-name))
  ([nm]
   (if-let [root (projects/projects-root)]
     (io/file (.getParentFile (io/file root)) nm)
     (io/file (str (System/getenv "HOME")) ".brainyard" nm))))

(defn- canonical [f] (try (.getCanonicalPath (io/file f)) (catch Throwable _ (.getAbsolutePath (io/file f)))))

(defn home-of
  "`dir`'s folder in the person's registry, `<projects-root>/<slug>` — the
  project's home (RFC-016's second revision) — or nil with no registry. Not
  created."
  [dir]
  (when-let [root (projects/projects-root)]
    (some-> (projects/project-user-dir root (canonical (str (or dir ".")))) io/file)))

(defn project-target
  "Where `dir`'s project keeps its `nm`: its home's, or, for a linked worktree,
  its main checkout's, which the worktree reads rather than a copy of its own
  (byj-o2mg). nil with no registry. Not created."
  ([dir] (project-target dir env-name))
  ([dir nm]
   (some-> (home-of (or (projects/main-checkout (canonical (str (or dir ".")))) dir)) (io/file nm))))

(defn project-file
  "The project's `nm` (`env-name` by default) for `dir`, in the home: `dir`'s
  home's; for a linked worktree with none, its main checkout's; else the
  nearest folder up's home's — a session in a project's subfolder reads the
  project's. nil when there is none."
  ([dir] (project-file dir env-name))
  ([dir nm]
   (let [in (fn [d] (when-let [h (home-of d)] (let [f (io/file h nm)] (when (.isFile f) f))))
         d (.getAbsoluteFile (io/file (str (or dir "."))))]
     (or (in d)
         (some-> (projects/main-checkout (str d)) in)
         (loop [d (.getParentFile d)]
           (when d (or (in d) (recur (.getParentFile d)))))))))

(defn tree-file
  "The work tree's own `.env` for `dir` — the application's, which byj read as
  the project's until byj-o2mg and reads for one more release below the
  home's (`:tree`): `dir`'s own; for a linked worktree with none, its main
  checkout's; else the nearest walking up. The person's own file is never
  it: walking up from a folder under `~/.brainyard` (a chat's home) passes it
  by."
  [dir]
  (let [user (canonical (user-file))
        env-in (fn [d] (let [f (io/file d env-name)]
                         (when (and (.isFile f) (not= user (canonical f))) f)))
        d (.getAbsoluteFile (io/file (str (or dir "."))))]
    (or (env-in d)
        (some-> (projects/main-checkout (str d)) env-in)
        (loop [d (.getParentFile d)]
          (when d (or (env-in d) (recur (.getParentFile d))))))))

(defn secrets-beside
  "The `.secrets.env` beside a session's `.env` `f`."
  [f]
  (io/file (.getParentFile (io/file (str f))) secrets-name))

(defn loose?
  "Can anyone but its owner read `f`? false when the file system says nothing
  of it (no POSIX permissions)."
  [f]
  (try (boolean (some #(contains? #{"GROUP_READ" "OTHERS_READ" "GROUP_WRITE" "OTHERS_WRITE"} (str %))
                      (java.nio.file.Files/getPosixFilePermissions (.toPath (io/file (str f)))
                                                                   (make-array java.nio.file.LinkOption 0))))
       (catch Throwable _ false)))

(defn guarded
  "The variables a session's own files never set: every `:permissions`
  key's BY_* and the sandbox's. Those files are the ones an agent could
  reach in the session's folder of the home, and what it wrote there would
  loosen its own permissions from its next turn. A project's `.env` sets
  them as its config.edn does, as it always has."
  []
  (set (for [[k {:keys [family]}] config/config-items :when (= :permissions family)]
         (config/env-name k))))

(defn- guarded? [g k] (or (contains? g k) (str/starts-with? k "BY_SANDBOX")))

(defn- read-file [f]
  (try (when (and f (.isFile (io/file f))) (parse (slurp f))) (catch Throwable _ nil)))

(defn- session-files
  "A session's own `.env` files, lowest first: nil, one file, or its parents'
  and then its own (`persist/session-env-chain`)."
  [sf]
  (cond (nil? sf) []
        (sequential? sf) (vec (remove nil? sf))
        :else [sf]))

(defn snapshot
  "What the files say for a session working in `dir` whose own `.env` is
  `session-file` — nil for none, or the files of its fork's chain, its
  parents' first (`persist/session-env-chain`):

    {:layers [{:layer :kind :file :values}…]  lowest first
     :values {k v} :sources {k layer}         the .env files'
     :secrets {k v} :secret-sources {k layer} the .secrets.env files'
     :refused {k layer}                       what a session's file may not set
     :problems [{:file :message}…]}           a file others can read

  The layers are `:user`, `:tree` (the work tree's `.env`, one more release),
  `:project`, `:parent` (a fork's parents') and `:session`, each present only
  when its file is; `:kind` `:env` or `:secret`; a later layer's value wins
  over an earlier one's. A `.secrets.env` anyone but its owner can read is
  not read; a `.env` so is read and named in `:problems`."
  [dir session-file]
  (let [g (guarded)
        sfs (session-files session-file)
        own (last sfs)
        files (concat [[:user :env (user-file)] [:tree :env (tree-file dir)] [:project :env (project-file dir)]]
                      (for [f sfs] [(if (= f own) :session :parent) :env f])
                      [[:user :secret (user-file secrets-name)] [:project :secret (project-file dir secrets-name)]]
                      (for [f sfs] [(if (= f own) :session :parent) :secret (secrets-beside f)]))
        read (for [[layer kind f] files
                   :when (and f (.isFile (io/file (str f))))
                   :let [loose (loose? f)
                         said (when-not (and loose (= :secret kind)) (read-file f))
                         bypass? (boolean (some (fn [[k v]] (sets-bypass? k v)) said))]]
               {:layer layer :kind kind :file (canonical f) :loose loose :bypass? bypass?
                ;; no file turns bypass on, as no config.edn does (byj-br8z)
                :values (cond-> said bypass? (dissoc (config/env-name :permission-mode)))})
        problems (vec (concat
                       (for [{:keys [file bypass?]} read :when bypass?]
                         {:file file :message (str (config/file-problem :permission-mode :bypass) "; ignored")})
                       (for [{:keys [kind file loose]} read :when loose]
                        {:file file :message (if (= :secret kind)
                                               "others can read it, so it is not read: chmod 600 it"
                                               "others can read it: chmod 600 it")})))
        layers (vec (for [l read :when (:values l)] (dissoc l :loose :bypass?)))
        session? #(contains? #{:session :parent} (:layer %))
        refused (into {} (for [l layers :when (session? l) k (keys (:values l)) :when (guarded? g k)]
                           [k (:layer l)]))
        kept (fn [l] (if (session? l) (into {} (remove (fn [[k _]] (guarded? g k)) (:values l))) (:values l)))
        of (fn [kind] (filter #(= kind (:kind %)) layers))]
    {:layers layers
     :values (apply merge {} (map kept (of :env)))
     :sources (into {} (for [l (of :env) k (keys (kept l))] [k (:layer l)]))
     :secrets (apply merge {} (map kept (of :secret)))
     :secret-sources (into {} (for [l (of :secret) k (keys (kept l))] [k (:layer l)]))
     :refused refused
     :problems problems}))

;; --- a box, re-read at a turn's start ------------------------------------------------

(defn box
  "A run's or a session's environment as it stands: `dir`, the session's own
  `.env` (`session-file`, nil for none, or its fork's chain) and the snapshot
  last read."
  ([dir] (box dir nil))
  ([dir session-file]
   (atom {:dir dir :session-file session-file :snapshot (snapshot dir session-file)})))

(defn refresh!
  "Read `b`'s files again — with `session-file` when given, the session's
  own `.env` (or its chain) from now on. The keys whose value changed in
  either kind of file (an added key, a removed one, another value), sorted;
  empty when none did."
  ([b] (refresh! b ::same))
  ([b session-file]
   (let [{:keys [dir] :as m} @b
         sf (if (= ::same session-file) (:session-file m) session-file)
         now (snapshot dir sf)
         both #(merge (:secrets %) (:values %))
         before (both (:snapshot m))
         after (both now)]
     (reset! b (assoc m :session-file sf :snapshot now))
     (vec (sort (for [k (distinct (concat (keys before) (keys after)))
                      :when (not= (get before k) (get after k))]
                  k))))))

(defn env-fn
  "How a name becomes a value for a run reading `b`: the process's own
  value, else the `.env` files', else the `.secrets.env` files' — byj's own
  reading, as a provider's key is. Carries `b`, so `process-env` can find
  it."
  [b]
  (with-meta (fn [k] (or (real k)
                         (get-in @b [:snapshot :values k])
                         (get-in @b [:snapshot :secrets k])))
    {::box b}))

(defn box-of
  "The box an env-fn made by `env-fn` reads, else nil."
  [f]
  (::box (meta f)))

(defn secret?
  "Does the run `f` (an env-fn) have `k` from a `.secrets.env` alone — not
  the process's, not a `.env`'s? Such a value goes to no process but one that
  names it (byj-o2mg)."
  [f k]
  (boolean
    (when-let [b (box-of f)]
      (let [{:keys [values secrets]} (:snapshot @b)]
        (and (nil? (real k)) (not (contains? values k)) (contains? secrets k))))))

(defn source-of
  "Where the run `f` (an env-fn) has `k` from, never its value: \"env\" (the
  process's own), else the layer and kind of the file that gives it —
  \"user-env\", \"project-secret\", \"session-env\"… — or nil when it has none.
  An env-fn of no box (a test's map) says \"env\" for a name it gives
  (byj-t0mz: where `byj doctor` says a provider's key comes from)."
  [f k]
  (cond
    (real k) "env"
    (box-of f) (let [{:keys [values sources secrets secret-sources]} (:snapshot @(box-of f))]
                 (cond (contains? values k) (str (name (get sources k)) "-env")
                       (contains? secrets k) (str (name (get secret-sources k)) "-secret")))
    (not (str/blank? (str (f k)))) "env"))

(defn file-env
  "What the files give a child of the run `f` (an env-fn) starts: {k v} of
  every `.env` value the process does not have itself, and `keys-var` naming
  those that came from the person's, the work tree's or the project's file,
  which a byj child reads from its own. `secrets`, names, adds those of a
  `.secrets.env` — a model process's key. Empty for an env-fn of no box."
  ([f] (file-env f nil))
  ([f secrets]
   (if-let [b (box-of f)]
     (let [{:keys [values sources]} (:snapshot @b)
           given (into {} (for [[k v] values :when (nil? (real k))] [k v]))
           listed (sort (for [k (keys given) :when (not (contains? #{:session :parent} (get sources k)))] k))
           named (into {} (for [k secrets :when (secret? f k)] [k (get-in @b [:snapshot :secrets k])]))]
       (cond-> (merge given named) (seq listed) (assoc keys-var (str/join "," listed))))
     {})))

(defn process-env
  "The whole environment for a child process of the run `f` (an env-fn) —
  what jolt's `:env` replaces the environment with: this process's, less
  what a parent byj gave from its files, with `file-env` over it, and of the
  `.secrets.env` files' only the keys `secrets` names. nil when that is the
  process's own, so the caller passes no `:env` at all."
  ([f] (process-env f nil))
  ([f secrets]
   (let [fe (file-env f secrets)
         given (given-keys)]
     (when (or (seq fe) (seq given))
       (merge (apply dissoc (into {} (System/getenv)) keys-var given) fe)))))

;; --- what a person sees, and a file written ------------------------------------------

(defn describe
  "The keys a session working in `dir` with `session-file` has from its
  files, for a person to read: `[{:name :kind :layer :value :overridden
  :refused}]` by name and kind — `:kind` \"env\" or \"secret\" — the value
  masked (`mask`), `:overridden` when the process's own value wins over the
  file's, `:refused` when a session's file named a guarded key."
  [dir session-file mask]
  (let [{:keys [values sources secrets secret-sources refused]} (snapshot dir session-file)]
    (vec (sort-by (juxt :name :kind)
                  (concat (for [[k v] values]
                            (cond-> {:name k :kind "env" :layer (name (get sources k)) :value (mask v)}
                              (real k) (assoc :overridden true)))
                          (for [[k v] secrets]
                            (cond-> {:name k :kind "secret" :layer (name (get secret-sources k)) :value (mask v)}
                              (or (real k) (contains? values k)) (assoc :overridden true)))
                          (for [[k layer] refused :when (not (or (contains? values k) (contains? secrets k)))]
                            {:name k :layer (name layer) :refused true}))))))

(defn mask
  "`v` as a person is shown it: its length's worth of `•`, at most 8, with
  its last four characters when it is long enough to keep them hidden."
  [v]
  (let [v (str v) n (count v)]
    (cond (zero? n) ""
          (< n 12) (apply str (repeat (min n 8) "•"))
          :else (str (apply str (repeat 8 "•")) (subs v (- n 4))))))

(defn- owner-only!
  "`f` readable and writable by its owner alone; a folder, enterable by its
  owner alone too."
  [^java.io.File f]
  (.setReadable f false false) (.setReadable f true true)
  (.setWritable f false false) (.setWritable f true true)
  (when (.isDirectory f) (.setExecutable f false false) (.setExecutable f true true))
  f)

(defn write!
  "Write `text` as `f`, an environment's file, readable by its owner alone
  (mode 600, byj-o2mg) — and a folder made for it, enterable by its owner
  alone (700); one there already, `~/.brainyard` or a project's home, is left
  as it is. An empty text removes it. The file."
  [f text]
  (let [f (io/file f)]
    (if (str/blank? (str text))
      (do (.delete f) f)
      (do (when-not (.isDirectory (.getParentFile f))
            (io/make-parents f)
            (owner-only! (.getParentFile f)))
          ;; made owner-only before it holds anything
          (when-not (.exists f) (spit f "") (owner-only! f))
          (spit f (let [t (str text)] (if (str/ends-with? t "\n") t (str t "\n"))))
          (owner-only! f)))))

(defn- quote-value
  "`v` as a `.env` line writes it: bare when it is plain, else in double
  quotes — a value with a double quote or a newline is refused."
  [v]
  (let [v (str v)]
    (when (re-find #"[\"\n\r]" v) (throw (ex-info "a .env value holds no double quote or line break" {})))
    (if (re-matches #"[A-Za-z0-9_./:@+,=-]*" v) v (str "\"" v "\""))))

(defn- sets-key?
  "Whether `line` of an environment's file sets `k`."
  [k line]
  (= k (second (re-matches #"\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=.*" line))))

(defn sets?
  "Whether the environment's file `f` sets `k`."
  [f k]
  (let [f (io/file f)]
    (boolean (and (.isFile f) (some #(sets-key? k %) (str/split-lines (slurp f)))))))

(defn set-value!
  "`f`, an environment's file, with `k` set to `v` — nil removes it — its
  other lines kept as they are: the line that set `k` replaced, or one
  added. The file emptied of every line is removed. The file."
  [f k v]
  (when-not (re-matches #"[A-Za-z_][A-Za-z0-9_]*" (str k))
    (throw (ex-info (str "a variable's name is letters, digits and _, not starting with a digit: " k) {})))
  (let [f (io/file f)
        lines (if (.isFile f) (str/split-lines (slurp f)) [])
        sets-k? #(sets-key? k %)
        kept (vec (remove sets-k? lines))
        lines' (if (nil? v) kept (conj kept (str k "=" (quote-value v))))]
    (write! f (if (every? str/blank? lines') "" (str/join "\n" lines')))))
