;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.agent-parts
  "An agent's parts, each read as its turns will read it (byj-zk1i.1): its
  own tools, predictors, skills, slot attachments, words and test cases.

  Every one of them is loaded leniently where a turn loads it — a tool that
  does not compile is skipped with an event, a skill with no SKILL.md is no
  skill, an overlay of a word nobody has changes nothing — so a fault in
  one shows later, in another place, or never. `problems` reads them all at
  once and says what of each the turn would not get, for `byj agent check`.
  A tool's or skill's mere absence is no problem; what the agent's own loop
  makes of them is `loop-author/check`'s."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.agent :as agent]
            [brainyard.agent-cases :as agent-cases]
            [brainyard.agents :as agents]
            [brainyard.bt :as bt]
            [brainyard.predictor :as predictor]
            [brainyard.project-loops :as project-loops]
            [brainyard.skills :as skills]
            [brainyard.words :as words]))

(defn- rel
  "`f`'s path under the agent's directory `dir`, `/`-separated."
  [dir f]
  (let [base (.getPath (io/file (str dir)))
        p (.getPath (io/file (str f)))]
    (str/replace (if (str/starts-with? p (str base java.io.File/separator))
                   (subs p (inc (count base)))
                   p)
                 java.io.File/separator "/")))

(defn- problem [part file text] {:part part :file file :problem text})

;; --- tools ---------------------------------------------------------------------------

(defn tool-problems
  "The agent's own tools that its turns would not have: each one `make-ctx`
  skips, as it skips it, with the agent's persona applied — so a body is
  compiled against what the agent's turns can call."
  [config a]
  (let [d (io/file (str (:dir a)) "tools")]
    (when (.isDirectory d)
      (let [skipped (atom [])
            base (.getPath d)]
        (agent/make-ctx {:lm {:provider :mock :format :mock :model "mock"}
                         :config (agents/persona-config a config)
                         :on-event (fn [e data]
                                     (when (and (= e :tools/user-tool-skipped)
                                                (str/starts-with? (str (:file data)) base))
                                       (swap! skipped conj data)))})
        (vec (for [{:keys [file problems]} @skipped]
               (problem :tool (rel (:dir a) file)
                        (str "does not compile, so no turn has it: " (str/join "; " problems)))))))))

;; --- predictors ----------------------------------------------------------------------

(defn predictor-problems
  "The agent's predictor files that do not load: an invalid spec, an `:id`
  that is not its path, or a file outside `predictors/user/`, which no id
  reaches."
  [a]
  (when-let [root (agents/predictor-dir a)]
    (let [user (io/file root "user")]
      (vec (concat
            (for [f (file-seq (io/file root))
                  :when (and (.isFile f) (str/ends-with? (.getName f) ".edn")
                             (not (str/starts-with? (.getPath f) (str (.getPath user) java.io.File/separator))))]
              (problem :predictor (rel (:dir a) f)
                       "is not under predictors/user/, so no predictor id reaches it"))
            (for [id (predictor/list-ids [root])
                  :when (and (predictor/user-id? id) (.isFile (io/file root (str id ".edn"))))
                  :let [e (try (predictor/load-predictor id [root]) nil
                               (catch Throwable t (ex-message t)))]
                  :when e]
              (problem :predictor (rel (:dir a) (io/file root (str id ".edn"))) e)))))))

;; --- skills --------------------------------------------------------------------------

(defn skill-problems
  "What under the agent's `skills/` is not offered as a skill — a file, a
  directory with no SKILL.md, one that does not read — or is offered with
  no description, so the model has nothing to say when to use it."
  [a]
  (let [d (io/file (str (:dir a)) "skills")]
    (when (.isDirectory d)
      (vec (for [c (sort-by #(.getName %) (.listFiles d))
                 :let [md (io/file c "SKILL.md")
                       text (cond
                              (not (.isDirectory c)) "is not a skill: a skill is a directory holding SKILL.md"
                              (not (.isFile md)) "holds no SKILL.md, so it is not offered"
                              :else (let [s (try (skills/parse-skill (.getName c) (slurp md))
                                                 (catch Throwable t {::unread (ex-message t)}))]
                                      (cond
                                        (::unread s) (str "does not read: " (::unread s))
                                        (str/blank? (:description s))
                                        "has no description, so the model is offered it with nothing to say when to use it")))]
                 :when text]
             (problem :skill (rel (:dir a) (if (.isFile md) md c)) text))))))

;; --- slot attachments ----------------------------------------------------------------

(defn slot-problems
  "The agent's `loops/ext/`: an attach.edn or attached tree that does not
  read — every turn of the agent would fail on it — and a slot attached to
  that the agent's loop does not have, where the attachment runs nowhere."
  [config a]
  (let [ext (project-loops/agent-ext-dir (:dir a))
        attach (io/file ext "attach.edn")]
    (when (.isFile attach)
      (let [read (try {:ok (project-loops/agent-attachments (:dir a))}
                      (catch Throwable t {:error (ex-message t)}))]
        (if-let [e (:error read)]
          [(problem :slot (rel (:dir a) attach) e)]
          (let [pd (:project-dir config)
                lp (or (agents/loop-path a) agent/react-loop)
                here (try (set (keys (project-loops/slots
                                      (bt/expand (agent/resolve-tree lp pd) #(agent/resolve-tree % pd)))))
                          (catch Throwable _ nil))]
            (vec (for [[slot atts] (sort-by (comp str key) (:ok read))
                       :when (and here (not (here slot)))
                       {n :name} atts]
                   (problem :slot (rel (:dir a) attach)
                            (str n " is attached to " slot ", a slot the agent's loop does not have, so it runs nowhere"))))))))))

;; --- words ---------------------------------------------------------------------------

(defn word-problems
  "The agent's `words/` overlays that change nothing, as `words/overlays-in`
  finds them."
  [a]
  (when-let [d (words/agent-root (:dir a))]
    (vec (for [{:keys [path unknown-keys] p :problem} (words/overlays-in d)
               :when (or p unknown-keys)]
           (problem
            :words (str "words/" path)
            (or p (str "changes nothing, no word the bundled file has: "
                             (str/join ", " (map pr-str unknown-keys)))))))))

;; --- cases ---------------------------------------------------------------------------

(defn case-problems
  "The agent's test cases that `byj agent test` could not run."
  [a]
  (vec (for [{:keys [id] p :problem} (agent-cases/load-cases a)
             :when p]
         (problem :case (str "tests/" id ".edn") p))))

;; --- all of them ---------------------------------------------------------------------

(defn problems
  "Every part of saved agent `a` that its turns would not get as written,
  `[{:part :file :problem}]`, `:file` under the agent's directory: tools,
  predictors, skills, slot attachments, words, cases, in that order."
  [config a]
  (vec (concat (tool-problems config a)
               (predictor-problems a)
               (skill-problems a)
               (slot-problems config a)
               (word-problems a)
               (case-problems a))))
