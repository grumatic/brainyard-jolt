;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.delegation
  "How a project's delegations have gone, measured from its own trajectory
  (byj-kjs.2): which worker — `explore`, `general-purpose`, `claude`,
  `codex`, a project's own agent — answered which work, for what cost and
  in what time.

  The choice of worker stays the model's. What changes is what it chooses
  from: `:delegation/table`, a leaf for the `:react/ext-question-check` slot
  (RFC-072), puts the table in the turn's context once a worker has done a
  kind of work often enough to say anything, and nothing before. It asks no
  model: the rows are `trajectory/delegations` (byj-kjs.1), counted. The
  words the model reads are `prompts/delegation-table.md`'s."
  (:require [clojure.string :as str]
            [brainyard.trajectory :as trajectory]
            [brainyard.words :as words]))

(def min-runs
  "How many runs of one worker on one work-tier before it is listed: fewer
  says more about luck than about the worker."
  3)

(def max-sessions
  "How many of the project's newest sessions are read for it, each turn."
  50)

(defn- median [xs]
  (let [v (vec (sort xs)) n (count v)]
    (when (pos? n)
      (if (odd? n) (v (quot n 2)) (/ (+ (v (dec (quot n 2))) (v (quot n 2))) 2.0)))))

(defn working-model
  "The model that did a delegation's work: the Claude Code or Codex
  session's, when it drove one, else the worker's own (`:model`)."
  [row]
  (or (:session-model row) (:model row)))

(defn table
  "`rows` (`trajectory/delegations`) grouped by worker, the work-tier its
  caller gave (`:any` when it gave none), the model that did the work
  (`working-model`) and the session's permission mode or sandbox, when it
  had one — the same worker on another model or mode did not do as well
  (byj-kjs.4): `[{:worker :work-tier :model :mode :runs :answered :done :cost
  :seconds}]`, `:answered` the share that ended in an answer, `:done` the
  share the turn took for done of the runs that said (`trajectory/delegation-row`,
  byj-kjs.5; nil when none did), `:cost` the
  median of the runs whose cost is known (nil when none is), `:seconds` the
  median duration — only the groups of at least `min-runs` runs, by worker,
  tier, model, mode."
  [rows & [{:keys [min-runs] :or {min-runs min-runs}}]]
  (->> rows
       (group-by (juxt :worker #(or (:work-tier %) "any") working-model :session-mode))
       (keep (fn [[[worker tier model mode] rs]]
               (when (>= (count rs) min-runs)
                 {:worker worker :work-tier tier :model model :mode mode :runs (count rs)
                  :answered (/ (count (filter :success rs)) (double (count rs)))
                  :done (let [said (filter #(some? (:done %)) rs)]
                          (when (seq said) (/ (count (filter :done said)) (double (count said)))))
                  :cost (median (keep :cost rs))
                  :seconds (some-> (median (keep :duration-ms rs)) (/ 1000.0))})))
       (sort-by (juxt :worker :work-tier #(str (:model %)) #(str (:mode %))))
       vec))

(defn render
  "`groups` (`table`) as the words the model reads, `prompts/delegation-table.md`
  with `{rows}`, `{min-runs}` and `{sessions}` filled."
  [groups {:keys [min-runs sessions]}]
  (let [pct #(if % (str (Math/round (* 100 (double %))) "%") "unknown")
        row (fn [{:keys [worker work-tier model mode runs answered done cost seconds]}]
              (str "| agent$" worker " | " work-tier " | " (or model "unknown") (when mode (str " (" mode ")")) " | "
                   runs " | " (pct answered) " | " (pct done) " | "
                   (if cost (format "$%.3f" (double cost)) "unknown") " | "
                   (if seconds (str (Math/round (double seconds)) " s") "unknown") " |"))]
    (-> (words/text "prompts/delegation-table.md")
        (str/replace "{min-runs}" (str min-runs))
        (str/replace "{sessions}" (str sessions))
        (str/replace "{rows}" (str/join "\n" (map row groups)))
        str/trim)))

(defn ^{:reads #{} :writes #{:ext/context}}
  table-action
  "Action `:delegation/table`: the project's delegation table in the turn's
  context (`:ext/context`, which `:react/fold-ext-question` puts under its
  heading), when any worker has `:min-runs` runs (node opt, `min-runs`
  unless said) of a work-tier among the newest `:max-sessions` sessions;
  nothing otherwise."
  [{:keys [st-memory node config]}]
  (let [n (or (:min-runs node) min-runs)
        sessions (or (:max-sessions node) max-sessions)
        groups (table (trajectory/delegations config {:max-sessions sessions}) {:min-runs n})]
    (when (seq groups)
      (swap! st-memory update :ext/context
             (fn [c] (conj (vec (if (sequential? c) c (when c [c])))
                           (render groups {:min-runs n :sessions sessions})))))))
