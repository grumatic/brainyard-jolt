;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.catalog
  "What a session of a project is offered, as a program reads it (byj-2ijm):
  its skills, its tools and its predictors, each said to be byj's own
  (`builtin`), the person's, in every project (`user`), or the project's
  (`project`) — as `byj agent` lists the agents. `byj skill`, `byj tool` and
  `byj predictor` print it.

  Read only. The tools are the registry a turn here would be built with — on
  a mock model, with no MCP server started, so a server's tools are not in it
  (`byj mcp tools NAME` lists those) — and building it writes nothing."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [brainyard.agent :as agent]
            [brainyard.agents :as agents]
            [brainyard.discovery :as discovery]
            [brainyard.predictor :as predictor]
            [brainyard.programs :as programs]
            [brainyard.schema :as schema]
            [brainyard.skills :as skills]
            [brainyard.toolbox :as toolbox]))

(def scopes
  "Whose a skill, tool or predictor is, most local first: the project's, the
  person's (in every project, or theirs alone for this one), byj's own."
  ["project" "user" "builtin"])

(def kinds #{:skill :tool :predictor})

;; --- skills ------------------------------------------------------------------------

(defn skill-scope
  "A skill root's scope (`skills/roots`) as one of `scopes`: an agent's own
  skill is its project's; `local`, the person's own for this project, kept in
  their home, is the person's."
  [s]
  (case (some-> s name)
    "builtin" "builtin"
    ("project" "agent") "project"
    "user"))

(defn- skill-row [s]
  (cond-> {:id (:id s) :name (:name s) :title (:title s) :description (:description s)
           :type (some-> (:backend s) name) :scope (skill-scope (:scope s))
           :where (some-> (:scope s) name) :path (:path s)}
    (:shadowed? s) (assoc :shadowed-by (str "skill$" (:name s)))
    (seq (:tags s)) (assoc :tags (vec (:tags s)))))

(defn skill-rows
  "Every skill a session here lists, most local first, each with the tool id
  that calls it (`skills/resolve-names`): a shadowed one keeps an id of its
  own and says which one shadows it."
  [config]
  (mapv skill-row (skills/resolve-names (skills/list-skills config))))

(defn- one-skill [config nm]
  (let [ss (skills/resolve-names (skills/list-skills config))
        s (or (first (filter #(= nm (:id %)) ss))
              (first (filter #(and (= nm (:name %)) (not (:shadowed? %))) ss)))]
    (when s
      (cond-> (skill-row s)
        (:content s) (assoc :content (:content s))))))

;; --- tools -------------------------------------------------------------------------

(defn- tool-ctx
  "The ctx a turn here is built with, on a mock model and with no event log."
  [config]
  (agent/make-ctx {:config (assoc config :event-log? false)
                   :lm {:provider :mock :format :mock :model "mock"}}))

(defn tool-scope
  "A tool's scope from its id: a project's Tool Lisp tool (`user$tool$…`) is
  the project's; an agent's tool is where its agent is defined
  (`agent-source`, a fn of the agent's name to its `:source`); the rest byj's."
  [id agent-source]
  (cond
    (str/starts-with? id toolbox/id-prefix) "project"
    (str/starts-with? id "agent$")
    (get {"project" "project" "user" "user"} (agent-source (subs id (count "agent$"))) "builtin")
    :else "builtin"))

(defn- scope-of-tool [config]
  (let [src (into {} (map (juxt :name :source)) (:agents (agents/load-agents config)))
        skill (into {} (map (juxt :id :scope)) (skill-rows config))]
    (fn [id] (or (skill id) (tool-scope id src)))))

(defn- tool-row [t scope-of]
  (let [id (:name t)]
    {:id id :family (discovery/tool-family id) :type (discovery/tool-type t)
     :description (:description t) :scope (scope-of id)}))

(defn tool-rows
  "Every tool a turn here is given, by id."
  [config]
  (let [scope-of (scope-of-tool config)]
    (->> (vals @(:tools (tool-ctx config)))
         (map #(tool-row % scope-of))
         (sort-by :id)
         vec)))

(defn- plain
  "A schema form as JSON can hold it: what is not data said as text."
  [form]
  (walk/postwalk
   (fn [x] (if (or (nil? x) (string? x) (number? x) (boolean? x) (keyword? x) (coll? x)) x (str x)))
   form))

(defn- one-tool [config nm]
  (let [ctx (tool-ctx config)
        reg (:tools ctx)
        t (get @reg nm)]
    (when t
      (cond-> (assoc (tool-row t (scope-of-tool config))
                     :input-schema (plain (schema/tool-schema t))
                     :effects (vec (sort (map #(subs (str %) 1) (toolbox/effects reg nm)))))
        (:output-schema t) (assoc :output-schema (plain (:output-schema t)))
        (= :composite (:kind t)) (assoc :calls (vec (sort (map str (:calls t)))))))))

;; --- predictors --------------------------------------------------------------------

(defn- program-list [config]
  (if-let [c (first (filter #(= "program$list" (:name %)) (programs/commands config)))]
    ((:fn c) {} {:config config})
    {:predictors []}))

(defn predictor-place
  "A predictor's scope and file: a bundled id (no `user/`) is byj's; a
  `user/…` one is the file it is read from — its agent's own `predictors/`
  (`agent`, when it is an agent's), then the project's, then the person's."
  [config id agent]
  (if-not (str/starts-with? (str id) "user/")
    {:scope "builtin"}
    (let [rel (str id ".edn")
          project (or (:project-dir config) (:working-dir config) ".")
          home (System/getenv "HOME")
          places (concat
                  (when-let [d (some-> agent agents/predictor-dir)]
                    [[(io/file d rel) (if (= "user" (:source agent)) "user" "project")]])
                  [[(io/file project ".brainyard" "predictors" rel) "project"]]
                  (when home [[(io/file home ".brainyard" "predictors" rel) "user"]]))]
      (or (first (for [[f scope] places :when (.isFile f)]
                   {:scope scope :file (.getPath f)}))
          {:scope "project"}))))

(defn predictor-rows
  "`program$list`'s predictors — strategy, params source, datasets — each
  with its scope and file."
  [config]
  (let [by-name (into {} (map (juxt :name identity)) (:agents (agents/load-agents config)))]
    (vec (for [p (:predictors (program-list config))]
           (merge p (predictor-place config (:id p) (some-> (:agent p) by-name)))))))

(defn- fields [entries]
  (vec (for [e entries :when (vector? e)
             :let [[k a b] e
                   [props s] (if (map? a) [a b] [nil a])]]
         (cond-> {:name (name k) :type (if (keyword? s) (name s) (pr-str s))}
           (:desc props) (assoc :desc (:desc props))))))

(defn- one-predictor [config nm]
  (when-let [row (first (filter #(= nm (:id %)) (predictor-rows config)))]
    (let [agent (some #(when (= (:agent row) (:name %)) %) (:agents (agents/load-agents config)))
          roots (cond->> (vec (programs/predictor-roots config))
                  (some-> agent agents/predictor-dir) (into [(agents/predictor-dir agent)]))
          p (try (predictor/load-predictor nm roots) (catch Throwable e {::error (ex-message e)}))]
      (if-let [e (::error p)]
        (assoc row :error e)
        (cond-> (assoc row
                       :instructions (get-in p [:signature :instructions])
                       :inputs (fields (get-in p [:signature :inputs]))
                       :outputs (fields (get-in p [:signature :outputs])))
          (:description p) (assoc :description (:description p))
          (:tier p) (assoc :tier (name (:tier p))))))))

;; --- the API -----------------------------------------------------------------------

(defn rows
  "Every one of `kind` (:skill, :tool or :predictor) a session here is
  offered, each with its `:scope`."
  [kind config]
  (case kind
    :skill (skill-rows config)
    :tool (tool-rows config)
    :predictor (predictor-rows config)))

(defn one
  "The one of `kind` named `nm` — a skill by its tool id or its name, a tool
  or a predictor by its id — in full, or nil when there is none: a skill's
  SKILL.md body, a tool's schemas and effects, a predictor's instructions and
  fields."
  [kind config nm]
  (case kind
    :skill (one-skill config (str nm))
    :tool (one-tool config (str nm))
    :predictor (one-predictor config (str nm))))
