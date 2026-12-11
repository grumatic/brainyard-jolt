;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.agent-pack
  "An agent as one file, and back (`byj agent pack`, `byj agent install`,
  byj-payl.12).

  A pack is an EDN map:

      {:byj-agent 1                ; the format
       :name \"desk\" :byj \"v0.3.23-…\"
       :files {\"agent.edn\" \"…\" \"loop.edn\" \"…\" \"tools/note.clj\" \"…\" …}   ; its directory
       :project-tools {\"lookup-order.edn\" \"…\" \"lookup-order.clj\" \"…\"}  ; what it needs of the project's
       :requires {:tools [\"read-file\"] :mcp [\"mail\"]}}                  ; what must be there already

  `:files` is the agent's whole directory — agent.edn, its instruction, loop,
  predictors, own tools, words and test cases — but a secrets file. The
  project's user tools it takes are those its `:tools` grant and those any of
  its tools call, transitively. What it names that is neither — a primitive,
  another family's command, an MCP server's tool — is `:requires`: a project
  it is installed in must have it.

  Installing writes nothing when an agent of that name is there already, or
  when a project tool of a name it carries is there with other content; a
  tool there with the same content is left as it is."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint]
            [clojure.string :as str]
            [brainyard.agent :as agent]
            [brainyard.agents :as agents]
            [brainyard.toolbox :as toolbox]
            [brainyard.version :as version]))

(def format-version 1)

(defn- rel [^java.io.File root ^java.io.File f]
  (str/replace (subs (.getPath f) (inc (count (.getPath root)))) java.io.File/separator "/"))

(defn- secret? [^java.io.File f] (str/starts-with? (.getName f) ".env"))

(defn- dir-files
  "Every file under `d` but secrets and dotfiles, `{relative-path text}`."
  [^java.io.File d]
  (into (sorted-map)
        (for [^java.io.File f (file-seq d)
              :when (and (.isFile f) (not (secret? f)) (not (str/starts-with? (.getName f) ".")))]
          [(rel d f) (slurp f)])))

(defn- user-tool-name
  "A project user tool's bare name from its id, nil for any other id — an
  agent's own (`user$tool$<agent>$…`) included."
  [id]
  (let [[_ n] (re-matches #"user\$tool\$([a-z][a-z0-9-]*)" (str id))] n))

(defn pack
  "Agent `nm` of the project `config` names, as a pack (above), or `{:error}`."
  [config nm]
  (let [a (first (filter #(= (str nm) (:name %)) (:agents (agents/load-agents config))))]
    (cond
      (nil? a) {:error (str "no agent named " (pr-str (str nm)))}
      (str/blank? (str (:dir a))) {:error (str "agent " nm " is built in: it has no directory to pack")}
      :else
      (let [ctx (agent/make-ctx {:config (agents/persona-config a config)
                                 :lm {:provider :mock :format :mock :model "mock"}})
            reachable (merge (:delegated-tools ctx) @(:tools ctx))
            ;; the project's user tools it is granted, then what any tool it
            ;; can reach calls, transitively
            granted (filter user-tool-name (keys @(:tools ctx)))
            closure (loop [todo (vec (keys @(:tools ctx))) seen #{}]
                      (if-let [n (first todo)]
                        (if (seen n)
                          (recur (rest todo) seen)
                          (recur (into (vec (rest todo)) (:calls (get reachable n))) (conj seen n)))
                        seen))
            needed (sort (distinct (concat granted (filter user-tool-name closure))))
            tools-dir (toolbox/tools-dir (:project-dir config))
            project-tools (into (sorted-map)
                                (for [id needed
                                      :let [n (user-tool-name id)]
                                      ext [".edn" ".clj"]
                                      :let [f (io/file tools-dir (str n ext))]
                                      :when (.isFile f)]
                                  [(str n ext) (slurp f)]))
            ;; what it names that it does not carry: the project must have it
            names (map str (:tools a))
            requires {:tools (vec (sort (remove #(str/starts-with? % "user$tool$") names)))
                      :mcp (vec (sort (distinct (keep #(second (re-matches #"mcp\$([^$*]+)\$.*" %)) names))))}]
        {:byj-agent format-version
         :name (:name a)
         :byj (version/version)
         :files (dir-files (io/file (:dir a)))
         :project-tools project-tools
         :requires requires}))))

(defn write-pack!
  "`p` written to `f` as EDN; `f`'s path."
  [p f]
  (io/make-parents (io/file f))
  (spit f (with-out-str (clojure.pprint/pprint p)))
  (.getPath (io/file f)))

(defn read-pack
  "The pack in file `f`, or `{:error}`."
  [f]
  (let [p (try (edn/read-string (slurp f)) (catch Throwable e {::error (ex-message e)}))]
    (cond
      (::error p) {:error (str "not a pack: " (::error p))}
      (not (and (map? p) (= format-version (:byj-agent p)) (string? (:name p)) (map? (:files p))))
      {:error (str f " is not an agent pack this byj reads (:byj-agent " format-version ")")}
      :else p)))

(defn install!
  "Pack `p` written into `agents-root` (a .brainyard/agents directory) and
  its project tools into `project-dir`'s .brainyard/tools: `{:dir :files
  :tools-written :tools-kept}`, or `{:error}` with nothing written."
  [p agents-root project-dir]
  (let [tools-dir (toolbox/tools-dir project-dir)
        nm (:name p)
        dir (io/file agents-root nm)
        safe? (fn [path] (and (not (str/includes? path "..")) (not (str/starts-with? path "/"))))
        clashes (for [[n text] (:project-tools p)
                      :let [f (io/file tools-dir n)]
                      :when (and (.isFile f) (not= text (slurp f)))]
                  n)]
    (cond
      (not (re-matches agents/name-re (str nm))) {:error (str "the pack's name is not an agent's: " (pr-str nm))}
      (.exists dir) {:error (str "agent " nm " is already written in " (.getPath dir))}
      (seq clashes) {:error (str "a project tool of the same name is here with other content: "
                                 (str/join ", " (sort clashes)) " — nothing was written")}
      (not (every? safe? (concat (keys (:files p)) (keys (:project-tools p)))))
      {:error "the pack names a path outside the agent's directory"}
      :else
      (let [files (vec (for [[path text] (sort (:files p))
                             :let [f (io/file dir path)]]
                         (do (io/make-parents f) (spit f text) (.getPath f))))
            written (vec (for [[n text] (sort (:project-tools p))
                              :let [f (io/file tools-dir n)]
                              :when (not (.isFile f))]
                          (do (io/make-parents f) (spit f text) n)))]
        {:dir (.getPath dir) :files files
         :tools-written written
         :tools-kept (vec (remove (set written) (sort (keys (:project-tools p)))))}))))
