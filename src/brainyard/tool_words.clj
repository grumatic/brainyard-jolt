;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.tool-words
  "What the model reads of a built-in tool: its description, by tool id
  (byj-2e8.5), and its arguments' and result's, as \"<tool> :arg\" and
  \"<tool> result :field\", and what its tools say back, by
  \"<namespace>/<definition>\" (`says`, byj-2e8.9). The words are
  `resources/brainyard/tools/descriptions/`'s, a file per namespace, named in
  that folder's `index.edn`;
  the tool's body, schema and effects stay where they are, in the namespace
  that runs it. A primitive tool's whole spec is already a resource
  (`resources/brainyard/tools/<name>.edn`, RFC-010) and is not here.

  A description with a part only known at run time — an agent's own line,
  an MCP server's name, a configured limit — has a `{name}` for it, filled in
  one pass, so a filled-in value is never read for names again. A project
  overlays any of them in `.brainyard/words/tools/descriptions/<file>.edn`,
  key by key (`brainyard.words`, byj-8wu)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.words :as words]))

(def ^:private dir "tools/descriptions/")

(def ^:private index
  ;; the files: a built binary cannot list a resource directory. Not
  ;; overlaid — a project changes words, it adds no file of them
  (delay (edn/read-string (slurp (io/resource (str "brainyard/" dir "index.edn"))))))

(defn- build [project-dir]
  (reduce (fn [m file]
            (let [words (words/edn-map (str dir file ".edn") project-dir)]
              (when-let [twice (seq (filter #(contains? m %) (keys words)))]
                (throw (ex-info (str "tool descriptions given twice: " (str/join ", " twice)) {:file file})))
              (merge m words)))
          {}
          @index))

(def ^:private tables (atom {}))

(defn- table
  "Every description by tool id, as `*project-dir*`'s overlay has them
  (byj-8wu): built once a generation of it."
  []
  (let [project-dir words/*project-dir*
        ;; an agent's own words too, which overlay the project's (byj-g6eq)
        k [(some-> (words/root project-dir) .getPath) (words/generation project-dir)
           (some-> (words/agent-root words/*agent-dir*) .getPath) (words/agent-generation)]]
    (or (get @tables k)
        (let [t (build project-dir)] (swap! tables assoc k t) t))))

(defn descriptions
  "Every description by tool id."
  []
  (table))

(defn description
  "The description of tool `id`, each `{name}` filled from `m`."
  ([id] (description id {}))
  ([id m]
   (str/replace (or (get (table) id)
                    (throw (ex-info (str "no description for tool " id " in " dir) {:tool id})))
                #"\{([a-z-]+)\}"
                (fn [[whole n]] (if-let [[_ v] (find m (keyword n))] (str v) whole)))))

(defn says
  "What a tool says back to the model — an error that says what to do next, a
  note, a refusal — `id` (\"<namespace>/<definition>\") with each `{name}`
  filled from `m`, as `description` fills a description (byj-2e8.9)."
  ([id] (description id {}))
  ([id m] (description id m)))
