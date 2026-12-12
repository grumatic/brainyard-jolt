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
  makes of them is `loop-author/check`'s.

  `add!` writes a part into an agent from a template, for `byj agent add`
  (byj-zk1i.2); `try-tool!` runs one of its tools outside a turn, for `byj
  agent try` (byj-zk1i.4). `check` is all of `byj agent check NAME`, and
  `check-draft` the same of a spec not yet written, laid over the agent's
  directory as it stands — `meta-agent$validate`'s (byj-w5sk)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [brainyard.agent :as agent]
            [brainyard.agent-cases :as agent-cases]
            [brainyard.agent-reach :as agent-reach]
            [brainyard.agents :as agents]
            [brainyard.bt :as bt]
            [brainyard.config :as config]
            [brainyard.loop-author :as loop-author]
            [brainyard.loop-eval :as loop-eval]
            [brainyard.predictor :as predictor]
            [brainyard.project-loops :as project-loops]
            [brainyard.schema :as schema]
            [brainyard.session :as session]
            [brainyard.skills :as skills]
            [brainyard.tools :as tools]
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

;; --- the whole agent -------------------------------------------------------------------

(defn loop-report
  "Saved agent `a`'s own `:loop` checked as its turns run it (byj loops check
  --agent): `{:loop {:path :hash :problems} :status {:nodes :ready :missing
  :failing}}` — the ReAct loop for an agent with none of its own that
  attaches to its slots, since what it attached is checked only there
  (byj-zk1i.1); nil for an agent that does neither."
  [config a]
  (when-let [lp (or (agents/loop-path a)
                    (when (seq (try (project-loops/agent-attachments (:dir a)) (catch Throwable _ nil)))
                      agent/react-loop))]
    (let [ctx (agent/make-ctx {:lm {:provider :mock :format :mock :model "mock"}
                               :config (agents/persona-config a config)})
          fo (-> (loop-author/ctx-opts ctx) (update :registry merge session/registry)
                 ;; what its caller hands it is on its blackboard from the start (byj-tfc4)
                 (update :initial into (agents/input-keys a)))
          {:keys [tree problems hash]} (loop-author/check-tree-name lp fo)
          st (when tree (loop-author/status tree fo))]
      {:loop {:path lp :hash hash :problems (vec problems)}
       :status (select-keys st [:nodes :ready :missing :failing])})))

(defn check
  "Saved agent `a` checked whole, as `byj agent check NAME` says it: its
  spec and reach (`agent-reach/check`), every part (`problems`) and its loop
  (`loop-report`)."
  [config a]
  ;; with its directory, so its own tools are matched and reached (byj-z1s3)
  (merge (agent-reach/check config (dissoc a :source))
         {:defined-in (str (:dir a))
          :part-problems (problems config a)}
         (loop-report config a)))

(defn- copy-dir! [^java.io.File from ^java.io.File to]
  (doseq [^java.io.File f (file-seq from)
          :when (.isFile f)
          :let [t (io/file to (rel from f))]]
    (io/make-parents t)
    (io/copy f t)))

(defn check-draft
  "A spec not yet written, checked as `check` checks a saved agent: laid over
  a scratch copy of its directory as it stands — its tools, predictors and
  cases — with its `agent.edn` what writing it would give (the keys there
  kept, the call's replacing them), its prose, and its `:loop`, the tree's
  text, as `loop.edn` (byj-w5sk). The copy is removed after. Nil for a spec
  that does not parse."
  [config {nm :name :as spec}]
  (let [existing (io/file (agents/write-dir config) (str nm))
        root (io/file (System/getProperty "java.io.tmpdir") (str "byj-draft-" (random-uuid)))
        d (io/file root (str nm))]
    (try
      (when (.isDirectory existing) (copy-dir! existing d))
      ;; over the person's own agent or a built-in, from its whole spec, as persist! writes it (byj-8569)
      (let [replaced (agents/replaced-agent config nm)
            base (agents/replaced-spec replaced)]
        (when-let [from (some-> (:dir replaced) io/file)] (copy-dir! from d))
        (.mkdirs d)
        (let [f (io/file d "agent.edn")
              before (if (.isFile (io/file existing "agent.edn"))
                       (try (edn/read-string (slurp (io/file existing "agent.edn"))) (catch Throwable _ nil))
                       (dissoc base :loop-text))
              loop-text (or (:loop spec) (when-not (.isFile (io/file existing "agent.edn")) (:loop-text base)))
              m (cond-> (merge before (apply dissoc spec :loop :instruction :tool-context agents/asked-keys)
                               (select-keys spec agents/grant-keys))
                  (some? loop-text) (assoc :loop "loop.edn"))]
          (spit f (pr-str m))
          (when-not (str/blank? (str (:instruction spec))) (spit (io/file d "instruction.md") (:instruction spec)))
          (when-not (str/blank? (str (:tool-context spec))) (spit (io/file d "tool-context.md") (:tool-context spec)))
          (when (some? loop-text) (spit (io/file d "loop.edn") (str loop-text)))
          (when-let [a (:agent (agents/parse-agent (str nm) m d))]
            (dissoc (check config a) :defined-in))))
      (finally
        (doseq [^java.io.File x (reverse (file-seq root))] (.delete x))))))

;; meta-agent$validate checks a draft as byj agent check checks a saved agent (byj-w5sk)
(reset! agents/draft-check check-draft)

;; --- adding one ----------------------------------------------------------------------

(defn kinds
  "The parts an agent is given by `add!` (`resources/brainyard/agents/parts/
  index.edn`): `{kind {:about :files}}`, each kind's resource files and the
  path each is written to under the agent's directory."
  []
  (edn/read-string (slurp (io/resource "brainyard/agents/parts/index.edn"))))

(def ^:private id-re #"[a-z][a-z0-9-]*")

(defn- slot-keyword [s]
  (when-not (str/blank? (str s)) (keyword (str/replace (str s) #"^:" ""))))

(defn- loop-slots
  "The slots of agent `a`'s loop, expanded without attachments: `{id
  contract}`."
  [config a]
  (let [pd (:project-dir config)
        lp (or (agents/loop-path a) agent/react-loop)]
    (project-loops/slots (bt/expand (agent/resolve-tree lp pd) #(agent/resolve-tree % pd)))))

(defn add!
  "Write part `kind` named `id` into saved agent `a` from its template (byj
  agent add, byj-zk1i.2): each file with `__name__` the agent's name and
  `__id__` the part's. A slot attachment names its slot, which must be one
  of the agent's loop, and is added to `loops/ext/attach.edn` after what is
  attached there; its template says the slot's contract. `{:kind :id
  :files}`, or `{:error}` — nothing is written for an agent with no
  directory of its own, a kind or id that is not one, a slot its loop has
  not, or a file already there."
  [config a kind id & [slot]]
  (let [spec (get (kinds) (str kind))
        nm (:name a)
        dir (:dir a)
        slots (when (= "slot" (str kind)) (try (loop-slots config a) (catch Throwable t {::error (ex-message t)})))
        sk (slot-keyword slot)
        contract (get slots sk)
        fill (fn [text]
               (-> text
                   (str/replace "__name__" (str nm))
                   (str/replace "__id__" (str id))
                   (str/replace "__slot__" (str sk))
                   (str/replace "__reads__" (str/join " " (map pr-str (sort (keys (:reads contract))))))
                   (str/replace "__writes__" (str/join " " (map pr-str (sort (keys (:writes contract))))))))
        targets (when spec (vec (for [[res target] (sort (:files spec))]
                                  [res (io/file (str dir) (fill target))])))
        attach (io/file (project-loops/agent-ext-dir dir) "attach.edn")
        attached (when (and (= "slot" (str kind)) (.isFile attach))
                   (try (edn/read-string (slurp attach)) (catch Throwable t {::error (ex-message t)})))]
    (cond
      (str/blank? (str dir))
      {:error (str "agent " nm " has no directory of its own to write in")}
      (nil? spec)
      {:error (str "no part " (pr-str (str kind)) " — " (str/join "|" (sort (keys (kinds)))))}
      (not (re-matches id-re (str id)))
      {:error (str "a part's id is lowercase letters, digits and hyphens, from a letter: " (pr-str (str id)))}
      (::error slots) {:error (str "the agent's loop does not load: " (::error slots))}
      (and (= "slot" (str kind)) (nil? contract))
      {:error (str (if sk (str "the agent's loop has no slot " sk) "a slot attachment names its slot")
                   ;; a loop of its own may leave none open: said, not a bare dash (byj-drnx)
                   (if (seq slots)
                     (str " — " (str/join ", " (map str (sort-by str (keys slots)))))
                     "; its loop leaves no slot open"))}
      (::error attached) {:error (str "loops/ext/attach.edn does not read: " (::error attached))}
      (and attached (not (map? attached))) {:error "loops/ext/attach.edn is not {slot-id [name …]}"}
      (some (fn [[_ f]] (.exists f)) targets)
      {:error (str (rel dir (some (fn [[_ f]] (when (.exists f) f)) targets)) " is already there")}
      :else
      (let [written (vec (for [[res f] targets]
                           (do (io/make-parents f)
                               (spit f (fill (slurp (io/resource (str "brainyard/agents/parts/" res)))))
                               (rel dir f))))]
        (when (= "slot" (str kind))
          (io/make-parents attach)
          ;; {:react/ext-after-tools […]} as a person writes it, not #:react{…} (byj-eypq)
          (spit attach (binding [*print-namespace-maps* false]
                         (with-out-str (pp/pprint (update (or attached {}) sk (fnil conj []) (str id)))))))
        {:kind (str kind) :id (str id)
         :files (cond-> written (= "slot" (str kind)) (conj (rel dir attach)))}))))

;; --- how a part is written -----------------------------------------------------------

(def part-formats
  "The parts `byj agent format` says how to write, each its resource under
  `resources/brainyard/agents/formats/` (byj-zk1i.3)."
  ["predictor" "tool" "case" "slot"])

(def formats
  "What `format-text` says how to write: an agent's parts, and a loop, as
  `byj loops format` and `loop$format` say it."
  (conj part-formats "loop"))

(defn format-text
  "How `kind` is written, as `byj agent format` prints it and
  `meta-agent$format` gives it to a model (byj-54gx): `{:text}`, with
  `:problems` where a slot's loop could not be read, or `{:error}` for a kind
  there is not or an agent `nm` there is not. A predictor, a case; a tool,
  with the Tool Lisp its body is written in; a slot attachment, with the
  slots of agent `nm`'s loop, the ReAct loop's without `nm`; a loop. The
  project's words applied."
  [config kind nm]
  (let [kind (str kind)
        text #(slurp (io/resource (str "brainyard/agents/formats/" % ".md")))]
    (binding [words/*project-dir* (:project-dir config)]
      (cond
        (not (some #{kind} formats))
        {:error (str "no part " (pr-str kind) " — " (str/join "|" formats))}

        (= "loop" kind) {:text (str (words/text "prompts/loop-format.md") "\n")}

        (= "tool" kind) {:text (str (text kind) ((requiring-resolve 'brainyard.toolbox/language)) "\n")}

        (= "slot" kind)
        (let [found (when-not (str/blank? (str nm)) (agents/spec-for config nm nil))
              pd (:project-dir config)
              lp (or (some-> (:agent found) agents/loop-path) agent/react-loop)
              problems (atom [])
              slots (when-not (:error found)
                      (try (project-loops/slots (bt/expand (agent/resolve-tree lp pd) #(agent/resolve-tree % pd)))
                           (catch Throwable e (swap! problems conj (ex-message e)) nil)))]
          (if-let [e (:error found)]
            {:error e}
            (cond-> {:text (str (text kind)
                                "## The slots of " (if (:agent found) (str nm "'s loop") "the ReAct loop") "\n\n"
                                (if (empty? slots)
                                  "None.\n"
                                  (apply str
                                         (for [[id {:keys [reads writes on-failure]}] (sort-by (comp str key) slots)]
                                           (str "    " id "\n"
                                                "      reads      " (str/join " " (map pr-str (sort (keys reads)))) "\n"
                                                "      writes     " (str/join " " (map pr-str (sort (keys writes)))) "\n"
                                                "      on-failure " (pr-str on-failure) "\n")))))}
              (seq @problems) (assoc :problems @problems))))

        :else {:text (text kind)}))))

;; --- trying a tool -------------------------------------------------------------------

(defn own-tool-text
  "Tool `tool` of agent `nm`'s own as it stands — its record and its body,
  `tools/<tool>.edn` and `.clj` — or nil when the agent has no such tool:
  what a try is of, so a tool changed since it was tried is untried."
  [config nm tool]
  (when-let [d (:dir (:agent (agents/spec-for config nm nil)))]
    (let [f #(io/file d "tools" (str tool %))]
      (when (.isFile (f ".edn"))
        (str (slurp (f ".edn")) "\n" (when (.isFile (f ".clj")) (slurp (f ".clj"))))))))

(defn untried-tools
  "The tools of agent `nm`'s own that `loop-text` calls and that `tries` —
  `{[agent tool] text}`, what `tool$test` ran in this ctx (byj-i0t8) — has
  not run as they now stand, sorted: what `meta-agent$validate` says as
  `untried-tools`, since a loop's check sees what its tree names and never
  what a tool returns."
  [config nm loop-text tries]
  (let [called (distinct (map second (re-seq (re-pattern (str "user\\$tool\\$" (java.util.regex.Pattern/quote (str nm))
                                                               "\\$([a-z0-9][a-z0-9-]*)"))
                                             (str loop-text))))]
    (vec (sort (for [t called
                     :let [text (own-tool-text config nm t)]
                     :when (and text (not= text (get tries [(str nm) t])))]
                 t)))))

(defn- delete-tree! [^java.io.File f]
  (when (.isDirectory f) (doseq [c (.listFiles f)] (delete-tree! c)))
  (.delete f))

(defn try-tool!
  "Call tool `tool` of agent `nm` once on `args`, outside a turn, as the
  agent's turns would call it (byj agent try, byj-zk1i.4): in a scratch copy
  of the project — its `.brainyard/` but secrets, and the paths `copy`
  names — with the agent's persona, its own tools and what it delegates, and
  the gate as a loop evaluation's clone has it, nobody to ask. `tool` is an
  id, or a name: the agent's own first, then the project's.

  `{:tool :result}` with `:output-problems` for a result its `:output-schema`
  does not describe, `{:error}` for a tool not there — one of the agent's
  that does not compile says why — and `:dir` when `keep?`; otherwise the
  copy is removed."
  [cfg nm tool args & [{:keys [copy keep?]}]]
  (let [dir (agent-cases/scratch! (:project-dir cfg) {:copy copy})
        skipped (atom [])]
    (try
      (let [loaded (config/load-config {:working-dir dir :project-dir dir})
            c (merge (loop-eval/clone-config (:config loaded) dir) {:event-log? false})
            base (session/with-persona {:config c :lm {:provider :mock :format :mock :model "mock"}} nm {:turn? true})]
        (if-not base
          {:error (str "no agent named " nm)}
          (let [ctx (agent/make-ctx (assoc base :on-event (fn [e d] (when (= e :tools/user-tool-skipped) (swap! skipped conj d)))))
                reg @(:tools ctx)
                t (some #(get reg %) [(str tool) (str "user$tool$" nm "$" tool) (str "user$tool$" tool)])
                own-file (str (io/file dir ".brainyard" "agents" (str nm) "tools" (str tool ".edn")))]
            (cond-> (cond
                      t (let [r (tools/call-tool t (or args {}) ctx)
                              ps (when-not (tools/failed? r) (schema/output-problems t r))]
                          (cond-> {:tool (:name t) :result r}
                            (seq ps) (assoc :output-problems ps)))
                      :else
                      (if-let [sk (first (filter #(= own-file (str (:file %))) @skipped))]
                        {:error (str "tools/" tool ".edn does not compile: " (str/join "; " (:problems sk)))}
                        {:error (str "no tool " tool " in " nm "'s turns")}))
              keep? (assoc :dir dir)))))
      (finally
        (when-not keep? (delete-tree! (io/file dir)))))))
