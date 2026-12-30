;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.permission
  "The tool permission gate (RFC-012) — brainyard's
  `agent/common/tool_permission.clj`, as two built-in hooks on the gated
  `:agent.tool-use/pre` event (RFC-011):

    tool-deny-gate        priority 95   :tool-deny-tools, :tool-deny-effects
    path-permission-gate  priority 90   :allowed-dirs (brainyard's write/read path check)
    tool-permission-gate  priority 85   :tool-approval-patterns, :tool-ask-effects

  Both ship inert: with no patterns configured they read one config key and
  abstain, so the default agent behaves exactly as before.

  A refusal is `:replace`, never `:block` — the model reads `{:error …}` and the
  turn goes on (a block would end it, which is the wrong shape for \"ask again
  with permission\"). An allow is an abstention, not a licence: it only means
  this gate has nothing to say, and a later gate may still refuse."
  (:require [clojure.edn :as edn]
            [brainyard.words :as words]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.configbox :as configbox]
            [brainyard.config :as config]
            [brainyard.effect :as fx]
            [brainyard.events :as events]
            [brainyard.env-files :as env-files]
            [brainyard.persist :as persist]
            [brainyard.projects :as projects]
            [brainyard.profile :as profile]
            [clojure.set]
            [brainyard.toolbox :as toolbox]))

;; --- matching ---------------------------------------------------------------------

(defn glob->re
  "brainyard's `util.core.glob/glob->re`: only `*` is special (any run of
  characters); everything else is literal. Whole-name, case-sensitive."
  [pat]
  (re-pattern (str "^" (->> (str/split (str pat) #"\*" -1)
                            (map #(str/replace % #"([.\\+?^$\[\](){}|/-])" "\\\\$1"))
                            (str/join ".*"))
                   "$")))

(defn glob-match? [glob target]
  (boolean (re-matches (glob->re glob) (str target))))

(defn first-match
  "The first glob in `globs` matching `target` — the pattern, because it is what
  an approval is remembered under."
  [globs target]
  (first (filter #(glob-match? % target) globs)))

;; --- mode -------------------------------------------------------------------------

(defn container?
  "brainyard's `container-detected?`, in the small: an explicit BY_CONTAINER, or
  Docker's marker file."
  []
  (or (= "1" (System/getenv "BY_CONTAINER"))
      (.exists (io/file "/.dockerenv"))))

(defn resolve-mode
  "brainyard's `resolve-permission-mode`: :auto means approve in a container and
  ask outside one; an unknown mode asks. Where :auto asks, the auto-mode
  classifier decides first (`ask`, byj-gly.285). `:bypass` runs what
  `:auto-approve` runs; what it skips besides is `ask-person`'s (byj-br8z)."
  [mode]
  (case mode
    :bypass :auto-approve
    :auto (if (container?) :auto-approve :ask-each-time)
    (:auto-approve :ask-each-time :deny-by-default) mode
    :ask-each-time))

;; --- refusals ---------------------------------------------------------------------

(defn- read-resource [path]
  (edn/read-string (slurp (or (io/resource path)
                              (throw (ex-info (str "resource not found: " path) {:path path}))))))

(defn- said
  "Words `k` of `prompts/permission.edn`, each `{name}` filled from `m` in one
  pass, so a filled-in value — a command, a path — is never read for names."
  ([k] (said k {}))
  ([k m]
   (str/replace (or (get (words/edn-map "prompts/permission.edn") k) (throw (ex-info (str "no permission words " k) {:words k})))
                #"\{([a-z-]+)\}"
                (fn [[whole n]] (if-let [[_ v] (find m (keyword n))] (str v) whole)))))

(def ^:private read-only
  "The programs the gates count as only reading, `permission/read-only.edn`
  (byj-2e8.6): policy as data, read once."
  (read-resource "brainyard/permission/read-only.edn"))

(defn approval-hint
  "The hint of a call refused for want of the person's approval."
  []
  (said :approval))

(defn deny-hint
  "The hint of a call `:tool-deny-tools` refuses."
  []
  (said :deny))

(defn deny-replace
  "brainyard's `deny-replace`: the refusal the model reads, as a tool result."
  [{:keys [by display reason reason-prefix error-prefix hint]}]
  {:result :replace
   :by by
   :reason (str reason-prefix ": " display " — " reason)
   :replacement {:error (str error-prefix ": " display ". " reason ". " hint)}})

(declare mode bypass? config command-segments program-of)

(defn verdict-key
  "What a classifier verdict on `request` is remembered under for the session
  (byj-gly.285.2): the turn's `question` — the same call can be right for one
  request and wrong for another — the kind of request, its tool, and what the
  person's prompt would remember an answer by: a path's parent directory, a
  command's program, an approval's pattern."
  [request question]
  (let [{:keys [type action tool path command pattern args]} request
        cmd (or command (:command args))]
    (cond-> [question type action tool pattern
             (some-> path io/file .getParent)
             ;; a command asked about for what it does is remembered by its whole
             ;; line: `rm ./build/tmp` allowed must not let `rm -rf ./src` through
             ;; (byj-gly.285.4); otherwise by its program
             (if (= :command type) (some-> cmd str str/trim) (some-> cmd str command-segments first program-of))]
      ;; a held call is asked something else — whether the request decided it
      ;; (byj-jnnb) — and its verdict is not an unheld one's
      (:held request) (conj (:held request)))))

(defn classifier-hint
  "What a call the auto-mode classifier blocked says about letting one through:
  the person decides, not a turn — there is no override at the block itself."
  []
  (said :classifier))

(defn- classifies?
  "Does the auto-mode classifier decide where `ctx`'s gates would ask? The
  mode in force is `:auto`, `:auto-mode-classifier?` is on and the ctx carries
  `:auto-classify`."
  [ctx]
  (and (= :auto (mode ctx)) (config ctx :auto-mode-classifier? true) (some? (:auto-classify ctx))))

(defn remembered-answer
  "What the person answered for the session about `request` on the ask channel
  `pfn` — `{:allowed true}` or `{:denied true :reason}` — or nil when they kept
  nothing of it: the channel's own memory, read without asking, through the
  `::remembered` lookup its fn carries as metadata (`asking-permission-fn`,
  `acp/permission-fn`). A channel with none remembers nothing here (byj-w1xl)."
  [pfn request]
  (when-let [look (some-> pfn meta ::remembered)]
    (look request)))

(defn- classify
  "The auto-mode classifier's verdict on `request`, or nil when it does not
  run: it runs only when the mode in force is `:auto` (outside a container,
  where `:auto` would ask), `:auto-mode-classifier?` is on and the ctx carries
  `:auto-classify` (byj-gly.285.1) — or, with `held?`, a held call's question
  in `:auto-approve` as well (`decided-by-request`). Anything but allow or
  block — ask, the `unsure` of a project's older params, and a classifier that
  throws — is `:ask`, the person's (byj-3325); a cancelled turn is not
  swallowed."
  [ctx request & {:keys [held?]}]
  (when (or (classifies? ctx)
            (and held? (= :auto-approve (mode ctx))
                 (config ctx :auto-mode-classifier? true) (some? (:auto-classify ctx))))
    (let [f (:auto-classify ctx)]
      ;; an allow or a block is remembered for the session, so the same call
      ;; for the same request costs one model call (byj-gly.285.2); an ask is
      ;; not — the person was asked, and may be asked about it again
      (let [cache (:classifier-verdicts ctx)
            ;; who started the turn, too: a held call allowed on the person's
            ;; words is not allowed again in a turn they did not start (byj-2sk7)
            k (verdict-key request (str (some-> (:st-memory ctx) deref :asked-by name (str ": "))
                                        (some-> (:st-memory ctx) deref :question)))
            t0 (System/currentTimeMillis)
            r (if-let [hit (some-> cache deref (get k))]
                (assoc hit :cached? true)
                (let [r (try
                          (let [{:keys [verdict] :as r} (f request ctx)]
                            (if (#{:allow :block} verdict) r (assoc r :verdict :ask)))
                          (catch Throwable e
                            (if (fx/cancelled? e)
                              (throw e)
                              {:verdict :ask :failed? true
                               ;; which model failed, where it is known (byj-2l3b)
                               :reason (if-let [c (:classifier (ex-data e))]
                                         (said :classifier-failed-by {:classifier c :error (ex-message e)})
                                         (said :classifier-failed {:error (ex-message e)}))})))]
                  (when (and cache (#{:allow :block} (:verdict r)))
                    (swap! cache assoc k (select-keys r [:verdict :reason])))
                  r))]
        (events/emit! ctx :permission/classified
                      {:verdict (:verdict r) :reason (:reason r) :tool (:tool request)
                       :display (:display request) :type (:type request)
                       :cached? (boolean (:cached? r)) :ms (- (System/currentTimeMillis) t0)})
        r))))

(defonce ^:private ask-counter (atom 0))

(defn- ask-summary
  "What a person is asked about, in a line: the prompt's own display, an
  access's action in front — what `:permission/asked` carries to a watcher
  (RFC-043), who sees it and cannot answer it."
  [{:keys [type action display]}]
  (str (when (and (= :file-access type) action) (str (name action) " ")) display))

(defn with-agent-mode
  "`request` with the mode of `ctx`'s agent's own, when it has one
  (`:agent-mode`): a team member's ask carries it, so a leader in `:bypass`
  does not answer for an agent that asked to be held (byj-br8z)."
  [ctx request]
  (let [own (config ctx :agent-permission-mode nil)]
    (cond-> request own (assoc :agent-mode own))))

(defn- ask-person
  "Hand `request` to the person through `:permission-fn`, refusing with
  `refuse` (fn [reason]) when they deny it or there is no fn (`headless`:
  headless is fail-closed). A request handed to the person is said as
  `:permission/asked {:id :tool :summary}`, and its answer as
  `:permission/decided {:id :tool :decision}` — read only, for a watcher on
  the session channel (RFC-043): nothing answers a prompt from there.
  In `:bypass` nobody is asked and the call runs, headless too (byj-br8z)."
  [ctx request refuse headless]
  (when-not (bypass? ctx)
    (if-let [pfn (:permission-fn ctx)]
      (let [id (str "perm-" (swap! ask-counter inc))
            tool (some-> (or (:tool request) (some-> (:action request) name)) str)
            _ (events/emit! ctx :permission/asked {:id id :tool tool :summary (ask-summary request)})
            waiting events/*awaiting*
            _ (when waiting (swap! waiting assoc id (ask-summary request)))
            ;; the ask carries how long it may wait (`:permission-ask-timeout-ms`,
            ;; 0 for ever), for a channel that keeps its own time (byj-fyuj)
            resp (try (pfn (assoc (with-agent-mode ctx request) :timeout-ms (get-in ctx [:config :permission-ask-timeout-ms] 300000)))
                      (catch Throwable e
                        {:denied true :reason (str "permission prompt error: " (ex-message e))})
                      (finally (when waiting (swap! waiting dissoc id))))]
        (events/emit! ctx :permission/decided (cond-> {:id id :tool tool :decision (if (:allowed resp) :allow :deny)}
                                                (:expired resp) (assoc :expired true)))
        (when-not (:allowed resp)
          (refuse (or (:reason resp) "denied by user"))))
      (refuse headless))))

(defn- ask
  "What a gate does where it would ask the person about `request`. In `:auto`,
  the classifier decides first: allow lets the call run, block refuses it with
  the classifier's reason and how a person lets such a call through, ask (or a
  classifier that failed) asks as before — or refuses, with
  `:auto-mode-on-unsure :deny`. Then the person (`ask-person`).

  What the person answered for the session (an always, a deny always) comes
  before the classifier: the person decides, not a model, and a model asked
  again may answer otherwise — an always was overruled by a later block, and
  paid a classifier call on every repeat (byj-w1xl)."
  [ctx request refuse headless]
  (let [kept (when (classifies? ctx) (remembered-answer (:permission-fn ctx) request))
        {:keys [verdict reason question risk failed?]} (when-not kept (classify ctx request))]
    (cond
      kept (when-not (:allowed kept) (refuse (or (:reason kept) "denied by user")))
      (= :allow verdict) nil
      (= :block verdict) (refuse (str "blocked by auto mode: " reason ". " (classifier-hint)))
      (and (= :ask verdict) (= :deny (config ctx :auto-mode-on-unsure :ask)))
      (refuse (str "the auto-mode classifier left it to the person (" reason ") and :auto-mode-on-unsure is :deny"))
      ;; an ask carries what the classifier wrote for the person: what is
      ;; asked, what the call does, what could go wrong (byj-ik7a)
      :else (ask-person ctx (cond-> request
                              (= :ask verdict) (assoc :explain (cond-> {:question question :reason reason :risk risk}
                                                                 failed? (assoc :failed? true))))
                        refuse headless))))

(defn- refuse-approval [display reason]
  (deny-replace {:by "tool-permission-gate" :display display :reason reason
                 :reason-prefix "Tool permission refused"
                 :error-prefix "Tool call refused (permission)"
                 :hint (approval-hint)}))

;; --- the gates --------------------------------------------------------------------

(defn- effects-of
  "`tool-name`'s effects: its static set (`toolbox/effects`), and with the call's `args` what its `:effects-for`
  adds for that call — `session$send` to another project's session, `:session/other-project` (byj-cczg). A failing
  `:effects-for` adds nothing."
  ([ctx tool-name] (effects-of ctx tool-name nil))
  ([ctx tool-name args]
   (when-let [reg (:tools ctx)]
     (when-let [t (get @reg tool-name)]
       (into (toolbox/effects reg tool-name)
             (when-let [f (and (map? args) (:effects-for t))]
               (try (set (f args)) (catch Throwable _ #{}))))))))

(defn- config [ctx k default] (get-in ctx [:config k] default))

(defn allowed-dirs
  "The directories a path may be under: `:allowed-dirs` (unset: brainyard's
  defaults), and those a person added for this session with `/allow-path`
  (`:allowed-dirs-box`, byj-gly.145) — read at every gate, as the mode is."
  [ctx working-dir]
  (vec (distinct (concat (or (seq (config ctx :allowed-dirs nil)) (config/default-allowed-dirs working-dir))
                         (some-> (:allowed-dirs-box ctx) deref)))))

(def ^:private strictness
  "The permission modes, strictest first: `:auto` lets the classifier allow
  what `:ask-each-time` would ask about. A mode nobody knows asks, as
  `resolve-mode` has it."
  {:deny-by-default 0 :ask-each-time 1 :auto 2 :auto-approve 3 :bypass 4})

(defn stricter-mode
  "The stricter of modes `a` and `b`; either may be nil (byj-yctd)."
  [a b]
  (cond (nil? a) b
        (nil? b) a
        (<= (get strictness b 1) (get strictness a 1)) b
        :else a))

(defn mode
  "The permission mode in force: what a person last chose in the front end
  (`:permission-mode-box`, which shift+tab cycles), else the config's. Read at
  every gate, so a change reaches the next tool call — mid-turn included.
  An agent's own `:permission-mode` (`:agent-permission-mode`, set by
  `agents/persona-config`) narrows it and never widens it: a child takes its
  caller's box, and an agent that asked for :auto-approve still asks where
  its caller does (byj-yctd)."
  [ctx]
  (stricter-mode (or (some-> (:permission-mode-box ctx) deref)
                     (config ctx :permission-mode :auto))
                 (config ctx :agent-permission-mode nil)))

(defn bypass?
  "Is the mode in force `:bypass` (byj-br8z)? Then no gate asks the person
  anything, what the project's profile holds at `:ask` and what is otherwise
  asked every time included, and no classifier runs. What is refused outright
  is refused still: the deny keys, a login or a key, a profile's `:never`, the
  files no tool writes."
  [ctx]
  (= :bypass (mode ctx)))

(defn bypass-refused
  "Why `mode` may not be chosen in this process, or nil when it may: `:bypass`
  is a person's to choose, not an agent's for a byj its shell starts
  (`fx/tool-shell?`, byj-br8z). Asked wherever a run's mode is chosen: the
  flag, the SDK's and ACP's sessions (byj-p9g0), and shift+tab (`next-mode`).
  A guard and not a boundary, as the variable it reads is."
  [mode]
  (when (and (= :bypass (some-> mode keyword)) (fx/tool-shell? #(System/getenv %)))
    "permission-mode bypass is a person's to choose: it is not taken from a shell an agent started"))

(def modes
  "Every permission mode, named and said for a person choosing one: ACP's
  session modes, and `byj config --json`'s choices (byj-d9q)."
  [{:id "auto" :name "Auto" :description "A classifier decides each gated call and asks only when needed"}
   {:id "ask-each-time" :name "Ask each time" :description "Every gated call is asked about"}
   {:id "auto-approve" :name "Auto-approve" :description "Gated calls run without asking"}
   {:id "deny-by-default" :name "Deny by default" :description "Gated calls are refused"}
   {:id "bypass" :name "Bypass" :description "Nothing asks, what the project's profile holds included; for automation, at your own risk"}])

(defn mode-refused
  "Why `mode` may not be a run's, or nil when it may: one byj does not have,
  which the gates would read as `:ask-each-time` — a `deny-by-default` typed
  wrong asked where it should refuse (byj-1v78.60) — or `:bypass` where it is
  not a person's choice (`bypass-refused`)."
  [mode]
  (or (when (and mode (not (some #(= (name mode) (:id %)) modes)))
        (str "permission-mode is one of " (str/join ", " (map :id modes)) ", not " (pr-str (name mode))))
      (bypass-refused mode)))

(def cycle-modes
  "The modes shift+tab steps through, in order. `:bypass` is last, so a person
  going from `:auto` to `:ask-each-time` never passes through it.
  `:deny-by-default` is not one: it is a policy a config sets, not a posture a
  person toggles into."
  [:auto :auto-approve :ask-each-time :bypass])

(defn next-mode
  "The mode after `m` in `cycle-modes`; the first for one outside it. One that
  may not be chosen in this process (`bypass-refused`) is stepped over."
  [m]
  (let [i (or (first (keep-indexed #(when (= m %2) %1) cycle-modes)) -1)]
    (first (remove bypass-refused (drop (inc i) (concat cycle-modes cycle-modes))))))

(defn deny-gate
  "Priority 95. A tool matching `:tool-deny-tools`, or with an effect in
  `:tool-deny-effects`, is refused whatever the mode and whatever
  `:tool-allow-tools` says — brainyard's `::tool-deny-gate`, plus the effect
  rule (divergence `permission-by-effects`)."
  [{:keys [tool-name args]} ctx _opts]
  (let [deny (config ctx :tool-deny-tools [])
        deny-fx (config ctx :tool-deny-effects #{})
        pattern (when (seq deny) (first-match deny tool-name))
        effect (when (seq deny-fx) (first (sort (filter (set deny-fx) (effects-of ctx tool-name args)))))]
    (when (or pattern effect)
      (deny-replace {:by "tool-deny-gate" :display tool-name
                     :reason (if pattern
                               (str "denied by :tool-deny-tools pattern " (pr-str pattern))
                               (str "denied by :tool-deny-effects " effect))
                     :reason-prefix "Tool permission refused"
                     :error-prefix "Tool call refused (denied)"
                     :hint (deny-hint)}))))

(defn- server-asks
  "The pattern, `mcp$<server>$<glob>`, of the `:ask-tools` glob of
  `tool-name`'s MCP server's own spec that names it, or nil (RFC-024,
  byj-1yz3): a server's spec asks about its own tools, more than the config
  does, never less — it is no permission key, and a spec only adds a
  question."
  [ctx tool-name]
  (when-let [[_ server tool] (re-matches #"mcp\$([^$]+)\$(.+)" (str tool-name))]
    (let [globs (get-in ctx [:config :mcp-servers server :ask-tools])]
      (when (seq globs)
        (some->> (first-match globs tool) (str "mcp$" server "$"))))))

(declare project-profile profile-effect-rule profile-effects profile-hold)

(defn- spec-hold
  "What a gate does with a write of an agent's spec (`agent-spec-file`, a
  shell line `named-agent-spec-files` names): the person decides it, in every
  mode, every time (`:every-time?`), as `grant-hold` decides a model's
  `meta-agent$create` that grants (byj-vtbj); refused under
  `:deny-by-default` and where nobody can be asked."
  [ctx by display request]
  (let [refuse #(deny-replace {:by by :display display :reason %
                               :reason-prefix "Agent spec write refused"
                               :error-prefix "Tool call refused (agent spec)"
                               :hint (said :agent-spec)})]
    (if (= :deny-by-default (resolve-mode (mode ctx)))
      (refuse (said :refused-agent-spec-deny-by-default))
      (ask-person ctx (assoc request :every-time? true :why (said :why-agent-spec))
                  refuse
                  (said :refused-agent-spec-headless)))))

(defn- grant-hold
  "What the gate does with a call carrying `:agents/grant` — a model writing
  an agent's `:tools`, `:deny-tools`, `:config` or `:lm` (byj-yba9): the
  person decides it, in every mode, `:auto-approve` included, and every time
  (`:every-time?`, never remembered), as a profile write is. The classifier
  never answers it, nor the person's own request: what the agent may do is
  what they are shown. Refused under `:deny-by-default` and where nobody can
  be asked."
  [ctx tool-name args fx]
  (let [refuse #(deny-replace {:by "tool-permission-gate" :display tool-name :reason %
                               :reason-prefix "Tool permission refused"
                               :error-prefix "Tool call refused (permission)"
                               :hint (said :agent-grant)})]
    (if (= :deny-by-default (resolve-mode (mode ctx)))
      (refuse (said :refused-grant-deny-by-default))
      (ask-person ctx {:type :tool-use :action :call :tool tool-name :display tool-name
                       :pattern :agents/grant :args args :effects fx :every-time? true
                       ;; what it grants, before the prose that may run past the screen
                       :args-first [:tools :deny-tools :config :lm :loop]
                       :why (said :why-agent-grant)}
                  refuse
                  (said :refused-grant-headless)))))

(defn permission-gate
  "Priority 85. A tool matching `:tool-approval-patterns` or its MCP
  server's own `:ask-tools` (and not `:tool-allow-tools`), or with an effect
  in `:tool-ask-effects`, needs permission — brainyard's
  `::tool-permission-gate` with `gate-verdict`:

  - `:auto-approve` abstains;
  - `:deny-by-default` refuses;
  - `:ask-each-time` asks ctx's `:permission-fn` — `(fn [request])` →
    `{:allowed true}` or `{:denied true :reason …}`; a throwing fn refuses with
    its message, and no fn at all refuses (headless is fail-closed)."
  [{:keys [tool-name args]} ctx _opts]
  (let [approve (config ctx :tool-approval-patterns [])
        allow (config ctx :tool-allow-tools [])
        ;; an effect the project's profile governs is the profile's to decide, not :tool-ask-effects' (byj-lt2s)
        spec (profile/presets)
        fx (effects-of ctx tool-name args)
        prule (when (some (profile-effects spec) fx)
                (profile-effect-rule (project-profile ctx) spec fx))
        ask-fx (cond-> (set (config ctx :tool-ask-effects #{})) prule (clojure.set/difference (:effects prule)))]
    (cond
      ;; the profile's :never refuses before anyone is asked
      (and prule (= :never (:level prule)))
      (profile-hold ctx "tool-permission-gate" prule tool-name
                    {:type :tool-use :action :call :tool tool-name :display tool-name :args args :effects fx})
      ;; an agent's reach or model, written by a model: the person's, every time (byj-yba9)
      (contains? (set fx) :agents/grant)
      (grant-hold ctx tool-name args fx)
      (and prule (not= :act (:level prule)))
      (profile-hold ctx "tool-permission-gate" prule tool-name
                    {:type :tool-use :action :call :tool tool-name :display tool-name :args args :effects fx})
      :else
    (when-not (and (seq allow) (first-match allow tool-name))
      (let [pattern (or (when (seq approve) (first-match approve tool-name))
                        (some->> (server-asks ctx tool-name) pr-str (str ":mcp-servers' :ask-tools ")))
            effect (when (seq ask-fx) (first (sort (filter ask-fx fx))))]
        (when (or pattern effect)
          (case (resolve-mode (mode ctx))
            :auto-approve nil
            :deny-by-default (refuse-approval tool-name "permission mode is :deny-by-default")
            (ask ctx {:type :tool-use :action :call :tool tool-name
                      :pattern (or pattern effect) :display tool-name
                      ;; brainyard sends the name alone; a human
                      ;; deciding about `bash` needs the command
                      :args args :effects fx
                      :why (if pattern
                             (said :why-tool-pattern {:pattern (pr-str pattern)})
                             (said :why-tool-effect {:effect effect}))}
                 #(refuse-approval tool-name %)
                 "no interactive permission channel (headless)"))))))))

(defn tool-verdict
  "What a call of `tool-name` meets at `deny-gate` and `permission-gate` now,
  before any argument is known — what `/tools` shows beside a tool
  (byj-gly.273.1): `{:verdict :deny|:ask|:allow :why}`. The same rules, asked
  without calling anything. The path and command gates look at the arguments,
  so a call can still be asked about or refused there; the verdict says so."
  [tool-name ctx]
  (let [deny (config ctx :tool-deny-tools [])
        deny-fx (config ctx :tool-deny-effects #{})
        fx (effects-of ctx tool-name)
        denied (or (when (seq deny) (some->> (first-match deny tool-name) pr-str (str ":tool-deny-tools ")))
                   (when (seq deny-fx) (some->> (first (sort (filter (set deny-fx) fx))) (str ":tool-deny-effects "))))
        allowed (let [allow (config ctx :tool-allow-tools [])] (and (seq allow) (first-match allow tool-name)))
        asked (when-not allowed
                (or (let [approve (config ctx :tool-approval-patterns [])]
                      (when (seq approve) (some->> (first-match approve tool-name) pr-str (str ":tool-approval-patterns "))))
                    (some->> (server-asks ctx tool-name) pr-str (str ":mcp-servers' :ask-tools "))
                    (let [ask-fx (config ctx :tool-ask-effects #{})]
                      (when (seq ask-fx) (some->> (first (sort (filter (set ask-fx) fx))) (str ":tool-ask-effects "))))))
        m (resolve-mode (mode ctx))]
    (cond
      denied {:verdict :deny :why (str "refused by " denied)}
      (not asked) {:verdict :allow :why (if allowed "allowed by :tool-allow-tools" "no rule asks about it")}
      (= :auto-approve m) {:verdict :allow :why (str asked " — approved: the mode is " (if (bypass? ctx) :bypass :auto-approve))}
      (= :deny-by-default m) {:verdict :deny :why (str asked " — refused: the mode is :deny-by-default")}
      :else {:verdict :ask :why (str "asks first: " asked)})))

;; --- paths ------------------------------------------------------------------------

(defn- canonical [f]
  (try (.getCanonicalPath (io/file f)) (catch Throwable _ (.getAbsolutePath (io/file f)))))

(defn under?
  "Is `path` `dir` itself or inside it? Canonical and segment-aware, so /tmpfoo
  is not under /tmp — brainyard compares raw string prefixes and lets it
  through (divergence `path-match-by-segment`). The root is its own prefix:
  every path is under /, which `:allowed-dirs [\"/\"]` means (byj-gly.466)."
  [dir path]
  (let [d (canonical dir) p (canonical path)]
    (or (= d p) (str/starts-with? p (if (str/ends-with? d "/") d (str d "/"))))))

(defn call-paths
  "The paths a call names: the args of the tool's `:path-params`, resolved
  against the working dir. A user tool has none of its own — the primitives it
  calls are gated as they run."
  [tool args working-dir]
  (for [k (:path-params tool)
        :let [v (get args k)]
        :when (string? v)]
    (if (.isAbsolute (io/file v)) v (str (io/file (or working-dir ".") v)))))

(defn- expand-home [d home]
  (let [d (str d)]
    (if (and home (or (= "~" d) (str/starts-with? d "~/"))) (str home (subs d 1)) d)))

(defn denied-list
  "The `:denied-paths` a call is held to: the config's, the folder that
  keeps the project's sessions' own environment files
  (`persist/session-env-dir`) — a session that wrote its own would have it
  read at its next turn (byj-tbku) — and the person's and the project's
  `.env` and `.secrets.env` in the home (byj-o2mg). Not a setting: no config
  lets a tool reach them."
  [ctx]
  (let [cfg (:config ctx)
        own (try (str (persist/session-env-dir cfg)) (catch Throwable _ nil))
        dir (or (:project-dir cfg) (:working-dir cfg))
        files (try (vec (for [nm [env-files/env-name env-files/secrets-name]
                              f [(env-files/user-file nm) (when dir (env-files/project-target dir nm))]
                              :when f]
                          (str f)))
                   (catch Throwable _ []))
        ;; a starting server's header file, a token in it (byj-59pf)
        files (conj files (str (.getParentFile (io/file (env-files/user-file))) "/mcp-headers"))]
    (cond-> (into (vec (config ctx :denied-paths (get-in config/config-items [:denied-paths :default]))) files)
      own (conj own))))

(defn- there?
  "Is there anything at `f` to keep: a file, or a directory with something in
  it. One that cannot be listed counts as holding something."
  [f]
  (let [f (io/file f)]
    (and (.exists f)
         (or (not (.isDirectory f))
             (let [names (.list f)] (or (nil? names) (pos? (count names))))))))

(defn denied-path
  "The `:denied-paths` entry a call's `paths` reach, or nil: a path under one,
  though it is not there yet, or a directory holding one that is there
  (`there?`, byj-1xnx), which a recursive read would open (byj-1wv.115.40). `~`
  is `home`."
  [denied paths home]
  (first (for [d denied
               :let [full (expand-home d home)]
               p paths
               :when (or (under? full p) (and (under? p full) (there? full)))]
           d)))

(defn foreign-sessions
  "What path `p` reaches of another project's folder in the registry, which
  keeps everything that project's runs leave — its sessions, transcripts,
  tasks, logs, delegations' records, workflow runs, worktrees (RFC-016's
  second revision, byj-84c.7): another project's folder or anything in it,
  or the registry's folder above them all (a recursive read would open
  every project's). nil for this project's own folder, and a main
  checkout's worktrees' (`persist/own-folders`); for anything under this
  project's own directory, though it lies in another's folder (a worktree is
  checked out in its main checkout's); for the registry's records of where
  each project is (`index.edn`, a folder's `project.edn`); for anything
  else; or when `:project-homes-shared?` opens them. `{:folder :holds?}`,
  `:holds?` when `p` is the registry's folder or above it: what lists names
  alone opens nothing of them there."
  [ctx p]
  (when-not (config ctx :project-homes-shared? false)
    (when-let [root (some-> (projects/projects-root) canonical)]
      (let [cp (canonical p)]
        (cond
          (under? cp root) {:folder root :holds? true}
          (not (under? root cp)) nil
          ;; this project's own tree, checked out in another's folder (a
          ;; worktree in its main checkout's) — not a project above the
          ;; registry, the person's home, whose tree holds every folder
          (let [pd (persist/project-of (:config ctx))]
            (and (under? root pd) (under? pd cp))) nil
          :else
          (let [[slug f & more] (str/split (subs cp (inc (count root))) #"/")]
            (when-not (or (= "index.edn" slug)
                          (and (= projects/project-file f) (empty? more))
                          ((persist/own-folders (:config ctx)) slug))
              {:folder (str root "/" slug) :holds? false})))))))

(defn holds-only?
  "Does `path` only hold `:denied-paths` entry `d` — a directory above it,
  neither the entry nor anything under it? What lists such a directory's
  names opens nothing of the entry; what reads its files recursively would
  (byj-all)."
  [d path home]
  (let [full (expand-home d home)]
    (and (under? path full) (not (under? full path)))))

(def ^:private env-entries
  "What a project's folder in the home keeps its environment in: its `.env`
  and `.secrets.env`, and its sessions' own (`persist/session-env-dir`)."
  #{env-files/env-name env-files/secrets-name "sessions.env"})

(defn- env-entry-in
  "The path of an environment entry that is there in project folder `dir`, or
  nil."
  [dir]
  (first (for [n (sort env-entries) :let [f (io/file dir n)] :when (there? f)] (.getPath f))))

(defn project-env-entry
  "The environment entry of ANY project's folder in the registry that path `p`
  reaches, or nil (byj-1h5k): `<projects-root>/<slug>/` `.env`, `.secrets.env`
  or `sessions.env`, when `p` is one or under one, told by where the path
  lies, so one not there yet is an entry too; and when `p` is a project's
  folder, or the registry's or one above it, an entry that is there in it
  (`env-entry-in`, byj-1xnx), nil when none is. Both the path as written and
  what it resolves to are looked at: an entry may be a link, or be linked to."
  [p]
  (when-let [root (some-> (projects/projects-root) canonical)]
    (let [real (io/file (canonical p))
          root? (fn [d] (and d (= root (canonical d))))
          up (fn [f] (take-while some? (iterate #(some-> % .getParentFile) f)))]
      (or (first (for [f [(.getAbsoluteFile (io/file (str p))) real]
                       a (up f)
                       :let [folder (.getParentFile a)]
                       ;; macOS's file system ignores case: a .ENV written
                       ;; where there is no .env yet is the project's .env
                       :when (and (contains? env-entries (str/lower-case (.getName a)))
                                  (or (root? (some-> folder .getParentFile))
                                      ;; a `..` on the way to an entry that is a link
                                      (root? (some-> folder canonical io/file .getParentFile))))]
                   (.getPath a)))
          (cond
            (under? real root) (some env-entry-in (.listFiles (io/file root)))
            ;; the registry's own files lie beside the projects' folders
            (and (root? (.getParentFile real))
                 (not= projects/index-file (.getName real))
                 (not (.isFile real)))
            (env-entry-in real))))))

(defn held-entry
  "What of a person's logins and keys path `p` reaches, or nil: an entry of
  `denied` (`denied-list`), or any project's environment files
  (`project-env-entry`), which no config opens, `:project-homes-shared?`
  included. A folder that only holds the latter and is another project's
  (`foreign-sessions`) is left to the refusal that says so."
  [ctx denied p home]
  (or (denied-path denied [p] home)
      (when-let [d (project-env-entry p)]
        (when-not (and (holds-only? d p home) (foreign-sessions ctx p))
          d))))

(declare scan-quotes)

(defn home-paths
  "The paths a shell `command` names from the home, spelled `~`, `$HOME` or
  `${HOME}` (byj-t4ze), with `home` in its place: the spelling alone or with a
  `/` after it, at the start of a word; `\"$HOME\"/…` too. A bare `$HOME` in
  single quotes, which the shell leaves as written, names nothing, as a quoted
  bare `~` does not. A `~` before anything else --
  `~0.4 ms` in a commit message, `~user`, `a~/b` -- names nothing of the
  person's home; read as a bare `~` it was the home itself, which holds every
  :denied-paths entry, and refused the command (provenance P-52). Nor does a
  bare `~` in quotes, which the shell never expands -- awk's `$9 ~ /re/`
  was read as the home and refused a line (byj-all) -- though a `~/…` there
  still names one, for a `sh -c '…'` expands it; nor bash's `=~` match."
  [command home]
  (let [s (str command)
        n (count s)
        ;; the `$` of `$'…'` ends a word's spelling here, as its quote does
        dollars (atom #{})
        ;; on a line the gate does not read, nothing counts as quoted
        quoted (let [qs (transient {})
                     {:keys [unread?]} (scan-quotes s (fn [i _ q] (when q (assoc! qs i q))) #(swap! dollars conj %))
                     qs (persistent! qs)]
                 (if unread? {} qs))
        space? #(some? (re-matches #"\s" (str %)))
        stop? #(or (space? %) (contains? #{\" \' \> \; \| \&} %))
        at? (fn [i c] (and (< i n) (= c (.charAt s i))))]
    (vec (for [i (range n)
               :let [tilde? (= \~ (.charAt s i))
                     spelling (cond
                                tilde? "~"
                                (not= \$ (.charAt s i)) nil
                                (str/starts-with? (subs s i) "$HOME") "$HOME"
                                (str/starts-with? (subs s i) "${HOME}") "${HOME}")]
               :when spelling
               :let [prev (when (pos? i) (.charAt s (dec i)))
                     j (+ i (count spelling))
                     ;; "$HOME"/x: the quotes close and the path goes on
                     j (if (and (not tilde?) (= \" prev) (at? j \") (at? (inc j) \/)) (inc j) j)
                     end (or (first (filter #(or (contains? @dollars %) (stop? (.charAt s %))) (range j n))) n)
                     tail (subs s j end)]
               :when (or (nil? prev) (space? prev) (contains? #{\" \' \=} prev))
               ;; not ~user, nor $HOMEBREW_PREFIX
               :when (or (= "" tail) (str/starts-with? tail "/"))
               :when (or (seq tail) (if tilde? (nil? (get quoted i)) (not= \' (get quoted i))))
               :when (not (and tilde? (= "" tail) (= \= prev) (or (< i 2) (space? (.charAt s (- i 2))))))]
           (str home tail)))))

(defn loop-file
  "The project loop a write to `path` would make live or take away, or nil:
  a file `<name>.edn` directly in `<project-dir>/.brainyard/loops` — a loop
  `agent/resolve-tree` finds before the bundled one, or `history.edn` — or
  that directory itself. `project-loops/loops-dir` says where it is; this
  namespace cannot require that one, which `hookbox` would reach through
  `loop-author`. What is under it in a directory of its own makes no loop
  live (RFC-071, byj-ng7.12), but for `ext/`, whose every file is a tree
  attached to a slot or the list of them, and is guarded whole (RFC-072).
  `tasks/`, `evals/` and `proposals/` make none live either, but they are
  what scores a candidate and what argues for one, and are guarded as such:
  `evaluator-file`, and `cases-file` for the cases a person writes into
  `tasks/` (byj-60wn.1)."
  [project-dir path]
  (when (and project-dir (not (str/blank? (str project-dir))) path)
    (let [dir (canonical (io/file (str project-dir) ".brainyard" "loops"))
          ext (canonical (io/file dir "ext"))
          agents (canonical (io/file (str project-dir) ".brainyard" "agents"))
          p (canonical path)]
      (when (or (= dir p)
                (= ext p)
                (str/starts-with? p (str ext "/"))
                (and (str/ends-with? p ".edn")
                     (= dir (some-> (io/file p) .getParentFile .getPath)))
                ;; an agent's own attachments, held as the project's are
                ;; (byj-payl.14): <agent>/loops/ext and all under it
                (when (str/starts-with? p (str agents "/"))
                  (re-matches #"[^/]+/loops/ext(/.*)?" (subs p (inc (count agents))))))
        p))))

(defn named-loop-files
  "The project loop files a shell `command` names: `.brainyard/loops/<name>.edn`,
  and `.brainyard/loops/ext` or anything under it (RFC-072), as written in
  it, relative or absolute. A tripwire, as `:denied-paths` in a command is:
  a shell reaches a file by other spellings (RFC-071, byj-ng7.12)."
  [command]
  (vec (distinct (map second (re-seq #"(\.brainyard/loops/(?:ext(?:/[^\s\"';|&>)]*)?|[\w-]+\.edn))(?:$|[\s\"';|&>)])"
                                     (str command))))))

(defn words-file
  "The project's own words a write to `path` would change, or nil: anything
  under `<project-dir>/.brainyard/words`, or that directory itself — what the
  model is told, every later session over (`brainyard.words`, byj-8wu). Like
  a loop, the person's to make live."
  [project-dir path]
  (when (and project-dir (not (str/blank? (str project-dir))) path)
    (let [dir (canonical (io/file (str project-dir) ".brainyard" "words"))
          p (canonical path)]
      (when (or (= dir p) (str/starts-with? p (str dir "/")))
        p))))

(defn profile-file
  "The project's profile a write to `path` would change, or nil:
  `<project-dir>/.brainyard/profile.edn` (RFC-073). Like a loop, it is the
  person's: how far an agent goes on its own is not the agent's to raise.
  `profile/profile-file` says where it is; this namespace does not require
  that one, as it does not require `project-loops`."
  [project-dir path]
  (when (and project-dir (not (str/blank? (str project-dir))) path)
    (let [f (canonical (io/file (str project-dir) ".brainyard" "profile.edn"))]
      (when (= f (canonical path)) f))))

(defn agent-spec-file
  "The agent spec a write to `path` would change, or nil: `agent.edn` directly
  in an agent's directory under `<project-dir>/.brainyard/agents/` or the
  person's `~/.brainyard/agents/` — what the agent may do, which model it runs
  on and which loop, the person's to decide (byj-vtbj, RFC-018). Its other
  files are not: a tool of its own is compiled against what its spec gives,
  and prose and cases change nothing it can reach."
  [project-dir path]
  (when path
    (let [p (canonical path)
          roots (keep #(when (and % (not (str/blank? (str %))))
                         (canonical (io/file (str %) ".brainyard" "agents")))
                      [project-dir (System/getenv "HOME")])]
      (when (and (= "agent.edn" (.getName (io/file p)))
                 (some #(= % (some-> (io/file p) .getParentFile .getParentFile .getPath)) roots))
        p))))

(defn cases-file
  "The cases of a task set a write to `path` would change, or nil:
  `<project-dir>/.brainyard/loops/tasks/<set>.cases.edn`, where a person
  writes the questions a candidate loop is measured on and the check that
  scores each (RFC-071 \"Tasks\"). The person's, with an agent's help: a
  tool's write of one is asked of them every time, and refused where nobody
  can be asked, so a headless run never edits what scores it (byj-60wn.1)."
  [project-dir path]
  (when (and project-dir (not (str/blank? (str project-dir))) path)
    (let [dir (canonical (io/file (str project-dir) ".brainyard" "loops" "tasks"))
          p (canonical path)]
      (when (and (str/ends-with? p ".cases.edn")
                 (= dir (some-> (io/file p) .getParentFile .getPath)))
        p))))

(def ^:private evaluator-kinds
  ;; as projects/runtime-kinds and partial-kinds name them, found under the
  ;; project's folder of the home and its .brainyard/ alike
  ;; (projects/runtime-locations): the task sets a candidate is measured on,
  ;; the reports that measured it, the proposals that argue for it, a
  ;; predictor's params with its datasets, evals and proposals, and the
  ;; archives of improvement runs, which the next parent and the finalists
  ;; are chosen from (RFC-078, byj-60wn.14)
  ["loops/tasks" "loops/evals" "loops/proposals" "programs" "improve"])

(defn evaluator-roots
  "The directories `evaluator-file` guards for the project at `project-dir`:
  `evaluator-kinds` under its `.brainyard/` and under its folder of the
  home (`projects/runtime-locations`, computed, nothing created), its
  `.brainyard/predictors/user`, and the person's own `~/.brainyard/programs`
  and `~/.brainyard/predictors/user`, the second scope a predictor and its
  params are read from (`predictor/default-roots`)."
  [project-dir]
  (let [home (System/getenv "HOME")
        project? (and project-dir (not (str/blank? (str project-dir))))
        b (when project? (io/file (str project-dir) ".brainyard"))]
    (mapv canonical
          (concat (when project? (mapcat #(projects/runtime-locations project-dir %) evaluator-kinds))
                  (when b [(io/file b "predictors" "user")])
                  (when (and home (not (str/blank? home)))
                    [(io/file home ".brainyard" "programs")
                     (io/file home ".brainyard" "predictors" "user")])))))

(defn evaluator-file
  "What scores a candidate, or argues for one, that a write to `path` would
  change, or nil: anything in `evaluator-roots` — a task set and its checks,
  an evaluation's report, a staged proposal and its evidence, a predictor's
  params (every later turn's system message), a user predictor or an
  improvement run's archive — or one of those directories itself. No
  tool's to write, in any mode, so a run that is being measured can never
  edit what judges it (byj-60wn.1). A set's cases are not: they are
  `cases-file`'s, the person's to decide."
  [project-dir path]
  (when path
    (let [p (canonical path)]
      (when (and (nil? (cases-file project-dir path))
                 (some #(under? % p) (evaluator-roots project-dir)))
        p))))

(declare command-segments segment-text program-of lists-names-only?)

(defn- one-of
  "A pattern matching any of `words` as written, alone or before a space."
  [words]
  (str "(?:" (str/join "|" (map #(str/replace % #"[.*+?^$\\|()\[\]{}]" (fn [c] (str "\\" c))) words)) ")(?:\\s|$)"))

(def ^:private git-keeping
  ;; git commands that read the profile or record it as it is, and change
  ;; nothing of the file: committing the profile /init staged is the person's
  ;; next step, and a simulation's was refused by the tripwire (byj-71w.7).
  ;; Which ones is permission/read-only.edn's :profile-git
  (re-pattern (str "^git (?:-C \\S+ )?" (one-of (:profile-git read-only)))))

(def ^:private profile-reading
  ;; commands that read what they name and write nothing of it: a model
  ;; reads the profile with grep or sed -n as often as with read-file, and
  ;; was refused (byj-bdd). Which ones is permission/read-only.edn's
  ;; :profile-readers
  (re-pattern (str "^" (one-of (:profile-readers read-only)))))

(defn- redirects-to-file?
  "Does shell `segment` redirect into a file, not a descriptor or /dev/null."
  [segment]
  (str/includes? (str/replace (str segment) #"\d*>>?\s*(?:&\d+|/dev/null)" "") ">"))

(defn- reads-profile-only?
  "Does shell `segment` only read what it names: a reading command, or git
  recording or reading the file as it is, with no redirection but to a
  descriptor or /dev/null, and sed or awk not editing in place."
  [segment]
  (let [t (segment-text segment)]
    (and (not (redirects-to-file? segment))
         (or (some? (re-find git-keeping t))
             (and (some? (re-find profile-reading t))
                  (not (and (re-find #"^(?:sed|awk|gawk)\s" t)
                            (some #(re-find #"^(?:-[A-Za-z]*i|--in-place|inplace$)" %) (str/split t #"\s+")))))))))

(defn- only-reads?
  "Does `segment` of shell `line` only read what it names
  (`reads-profile-only?`), or is it a `find` that only lists names: nothing in
  the line that could run, open or remove what it finds (`lists-names-only?`),
  and no redirection into a file. A `find -name` for a guarded file waited on
  an answer no one gave (byj-1v78.38)."
  [segment line]
  (or (reads-profile-only? segment)
      (and (= "find" (some-> (program-of segment) (str/replace #"^.*/" "")))
           (lists-names-only? segment line)
           (not (redirects-to-file? segment)))))

(def ^:private profile-writing
  ;; byj's own writer of the profile, `byj profile write` (byj-ph3): byj by any path, its options before the command
  #"(?:^|/)byj(?:\s+-\S+(?:\s+[^-\s]\S*)?)*\s+profile\s+write(?:\s|$)")

(def ^:private profile-guard
  "Which shell lines can write the profile, permission/profile-guard.edn
  (RFC-073, byj-ax9l): policy as data, read once."
  (read-resource "brainyard/permission/profile-guard.edn"))

(def ^:private profile-word-re
  ;; the profile as one shell word: relative, absolute, or after HEAD: or of=
  #"(?:^|[/:=])\.brainyard/profile\.edn$")

(defn- profile-word?
  "Is shell word `w`, its quotes off, the profile as written in it?"
  [w]
  (some? (re-find profile-word-re (str/replace (str w) #"^(?:\$?[\"'])+|[\"']+$" ""))))

(defn- redirect-target
  "The shell word `s` begins with, where a redirection's target starts: up to
  whitespace or one of `; | & < > )`, a `$(...)` inside it kept whole, so
  `$(pwd)/.brainyard/profile.edn` is one word and not `$(pwd` (byj-9nnc)."
  [s]
  (let [s (str s) n (count s)]
    (loop [i 0 depth 0]
      (if (>= i n)
        s
        (let [c (.charAt s i)]
          (cond
            (and (= c \$) (< (inc i) n) (= \( (.charAt s (inc i)))) (recur (+ i 2) (inc depth))
            (and (pos? depth) (= c \))) (recur (inc i) (dec depth))
            (and (zero? depth) (contains? #{\space \tab \newline \return \; \| \& \< \> \)} c)) (subs s 0 i)
            :else (recur (inc i) depth)))))))

(defn- redirects-into-profile?
  "Does `segment` redirect output (`>`, `>>`, `>|`, `&>`, `N>`) into the
  profile? Only a `>` outside quotes is a redirection: `grep -c '>' f` is not."
  [segment]
  (let [s (str segment)
        at (transient [])]
    (scan-quotes s (fn [i c q] (when (and (nil? q) (= c \>)) (conj! at i))))
    (boolean
      (some (fn [i]
              (let [after (subs s (inc i))
                    after (subs after (count (re-find #"^[>|&\s]*" after)))]
                (profile-word? (redirect-target after))))
            (persistent! at)))))

(defn- quoted-text
  "What of `segment` is inside quotes, run together: the code an interpreter
  or sed or awk is given."
  [segment]
  (let [cs (transient [])]
    (scan-quotes (str segment) (fn [_ c q] (when q (conj! cs c))))
    (apply str (persistent! cs))))

(defn- git-subcommand
  "The git subcommand of a segment's `args` after `git`, past -C and -c."
  [args]
  (loop [as args]
    (let [w (first as)]
      (cond (nil? w) nil
            (contains? #{"-C" "-c"} w) (recur (drop 2 as))
            (str/starts-with? w "-") (recur (rest as))
            :else w))))

(defn- output-flag?
  "Is shell word `arg` the flag `flag`, one that names a file its program
  writes (`sort -o`, `git log --output=`)? A short flag may sit in a cluster
  or carry its file on it (`-ro`, `-oFILE`), a long one is matched by its
  start (`--output=FILE`). Which flags, per program, is
  permission/profile-guard.edn's :output-flags (byj-9nnc)."
  [flag arg]
  (if (str/starts-with? flag "--")
    (str/starts-with? arg flag)
    (and (str/starts-with? arg "-") (not (str/starts-with? arg "--"))
         (str/includes? arg (subs flag 1)))))

(defn- writes-profile?
  "Can shell `segment`, which names the profile, WRITE it (RFC-073 What
  counts as changing the profile, byj-ax9l): a redirection into it outside
  quotes, a writer program with it as the destination, an in-place edit, a git
  subcommand that changes the working file, an interpreter carrying a write
  marker, or a program not known as a reader. Which programs are which is
  permission/profile-guard.edn and read-only.edn's."
  [segment]
  (let [g profile-guard
        t (segment-text segment)
        words (remove str/blank? (str/split t #"\s+"))
        prog (some-> (first words) (str/replace #"^.*/" ""))
        args (rest words)
        in? (fn [k] (contains? (set (get g k)) prog))
        reads (into (set (:profile-readers read-only)) (:readers g))
        flag? #(str/starts-with? % "-")
        marker? (fn [k text] (boolean (some #(str/includes? text %) (get g k))))
        out-flags (get-in g [:output-flags prog])
        out-flag? (boolean (some (fn [a] (some #(output-flag? % a) out-flags)) args))]
    (or (redirects-into-profile? segment)
        (cond
          out-flag? true
          (= "git" prog) (not (contains? (into (set (:profile-git read-only)) (:git-read g))
                                         (git-subcommand args)))
          (and (in? :in-place)
               (some #(re-find #"^(?:-[A-Za-z]*i|--in-place|inplace$)" %) args)) true
          (in? :code) (let [q (quoted-text segment)]
                        (and (str/includes? q ".brainyard/profile.edn") (marker? :code-markers q)))
          (in? :dest-last) (profile-word? (last (remove flag? args)))
          (in? :any-arg) (boolean (some profile-word? args))
          (in? :dest-of) (boolean (some #(and (str/starts-with? % "of=") (profile-word? %)) args))
          (in? :dest-second) (boolean (some profile-word? (rest (remove flag? args))))
          (in? :interpreters) (boolean (or (not (some (set (:inline-flags g)) (take-while flag? args)))
                                           (marker? :write-markers t)))
          (contains? reads prog) false
          :else true))))

(defn- without-heredoc-bodies
  "A shell `command` with the body of each heredoc dropped, where the body is
  text and not code (byj-hbmz): a `<<WORD` on a line whose every segment runs
  a program of permission/profile-guard.edn's :heredoc-data (cat, tee, ...),
  up to the line that is WORD. The line with the `<<` stays and is judged, so
  `cat > .brainyard/profile.edn <<EOF` is still asked. A body is kept, and so
  judged line by line, when the line feeds anything else (`bash <<EOF`,
  `cat <<EOF | bash`, a `<<<`), or when WORD is unquoted and the body holds a
  `$(` or a backquote, which the shell runs. Which `<<` opens a body is
  `scan-quotes`' answer, so one in a comment or in quotes opens none; a line
  it does not read keeps every body."
  [command]
  (let [s (str command)
        data (set (:heredoc-data profile-guard))
        data-line? (fn [l] (and (not (str/includes? l "<<<"))
                                (every? #(contains? data (some-> (program-of %) (str/replace #"^.*/" "")))
                                        (command-segments l))))
        {:keys [heredocs unread?]} (scan-quotes s (fn [_ _ _]))
        ;; a line ending in a pipe feeds the program named after the body
        text? (fn [{[a b] :head :keys [from to quoted?]}]
                (and (data-line? (subs s a b))
                     (not (re-find #"\|&?\s*$" (subs s a b)))
                     (or quoted? (not (re-find #"\$\(|`" (subs s from to))))))
        [kept end] (reduce (fn [[out end] {:keys [from to]}] [(str out (subs s end from)) to])
                           ["" 0]
                           (when-not unread? (filter text? heredocs)))]
    (str kept (subs s end))))

(defn named-profile-files
  "The project profile a shell `command` can write, `.brainyard/profile.edn`,
  as written in it, relative or absolute: a vector of it, empty when no
  segment can write it. A line that only names or reads it by any means (a
  reader, a copy of it elsewhere, a `>` inside quotes, test, nl, git grep, an
  interpreter with no write marker) is not counted; one that can write it is
  asked of the person, every time (RFC-073, byj-bdd, byj-ax9l): every turn
  ends in a checkpoint, so a change is a step back away, and the person still
  sees each one first. Each segment is judged on its own."
  [raw-command]
  (let [command (without-heredoc-bodies raw-command)]
  (vec (distinct (concat
                   (for [seg (command-segments command)
                         :when (re-find #"\.brainyard/profile\.edn(?:$|[\s\"';|&>)])" (str seg))
                         :when (writes-profile? seg)]
                     ".brainyard/profile.edn")
                   ;; `byj profile write` writes it without naming it (byj-ph3)
                   (for [seg (command-segments command)
                         :when (re-find profile-writing (segment-text seg))]
                     ".brainyard/profile.edn"))))))

(def ^:private agent-installing
  ;; byj's own writers of an agent's spec from what is not its text: a pack, `byj agent install FILE` (byj-vtbj)
  #"(?:^|/)byj(?:\s+-\S+(?:\s+[^-\s]\S*)?)*\s+agent\s+install(?:\s|$)")

(defn named-agent-spec-files
  "The agent specs a shell `command` names, `agent.edn` as written in it —
  `.brainyard/agents/<name>/agent.edn`, or bare after a `cd` into the agent's
  directory, so any `agent.edn` — in a segment that may change it: one that
  only reads it is not counted. `byj agent install`, which writes one from a
  pack, counts as naming it. The gate asks the person, every time, about a
  line this names (byj-vtbj): a model wrote an agent's `:tools` with a shell
  heredoc, unasked, where `meta-agent$create` would have asked."
  [command]
  (vec (distinct (concat
                   (for [seg (command-segments command)
                         :when (not (only-reads? seg command))
                         [_ f] (re-seq #"(?:^|[\s\"'=:<>])((?:[^\s\"';|&<>)]*/)?agent\.edn)(?:$|[\s\"';|&>)])" (str seg))]
                     f)
                   (for [seg (command-segments command)
                         :when (re-find agent-installing (segment-text seg))]
                     ".brainyard/agents/*/agent.edn")))))

(def ^:private improve-running
  ;; `byj improve run`: byj by any path, through env or a checkout's `jolt run:byj`, options anywhere before `run`
  #"^(?:(?:\S*/)?env(?:\s+(?:-u\s+\S+|-\S+|[A-Za-z_]\w*=\S*))*\s+)?(?:(?:\S*/)?byj|(?:\S*/)?jolt\s+run:byj)(?:\s+-\S+(?:\s+[^-\s]\S*)?)*?\s+improve(?:\s+-\S+(?:\s+[^-\s]\S*)?)*?\s+run(?:\s|$)")

(defn starts-improvement-run?
  "Does shell `command` start an improvement run (RFC-078), which a person
  does? `byj improve status` and `archive` only read, and are not counted. A
  tripwire over the command's own refusal (`improve-sweep/refused`), which
  goes by a variable a line could unset (byj-60wn.16)."
  [command]
  (boolean (some #(re-find improve-running (segment-text %)) (command-segments command))))

(defn named-words-files
  "The project's own words a shell `command` names, `.brainyard/words` or
  anything under it, in a segment that may change them: one that only reads
  (grep, cat, sed -n, git diff, …, no redirection into a file) is not
  counted, so the agent can read what it is told (byj-8wu)."
  [command]
  (vec (distinct (for [seg (command-segments command)
                       :when (not (only-reads? seg command))
                       [_ f] (re-seq #"(\.brainyard/words(?:/[^\s\"';|&>)]*)?)(?:$|[\s\"';|&>)])" (str seg))]
                   f))))

(defn named-evaluator-files
  "What scores a candidate a shell `command` names, in a segment that may
  change it — `.brainyard/loops/{tasks,evals,proposals}`, `.brainyard/programs`,
  `.brainyard/improve` or `.brainyard/predictors/user`, in a project or the home's
  `.brainyard/projects/<slug>/`, or anything under one — as written in it.
  One that only reads (cat, grep, sed -n, …, no redirection into a file) is
  not counted: a report is there to be read (byj-60wn.1). A tripwire, as
  `named-words-files` is."
  [command]
  (vec (distinct (for [seg (command-segments command)
                       :when (not (only-reads? seg command))
                       [_ f] (re-seq #"(\.brainyard/(?:projects/[^\s\"';|&>)/]+/)?(?:loops/(?:tasks|evals|proposals)|programs|improve|predictors/user)(?:/[^\s\"';|&>)]*)?)(?:$|[\s\"';|&>)])" (str seg))]
                   f))))

(defn cases-only?
  "Do the evaluator files a shell line names (`named-evaluator-files`) all
  name a task set's cases, `<set>.cases.edn` directly in `loops/tasks/` of a
  project: a line the person is asked about, not one refused (byj-60wn.1)."
  [named]
  (and (seq named)
       (every? #(re-find #"(?:^|/)\.brainyard/loops/tasks/[^/]+\.cases\.edn$" %) named)))

(def ^:private removing
  ;; the commands that take a directory away whole, or move it
  #"^(?:sudo )?(?:rm|rmdir|mv|unlink|trash)(?:\s|$)")

(defn- holds-guarded
  "What of a project's loop and profile directory `d` holds: `:profile` when
  its `profile.edn` is there, `:loop` when a loop file or `ext/` is in its
  `loops/` (or in `d`, when `d` is that `loops/`), `:words` when its `words/`
  holds a file (or `d` is that `words/`, byj-8wu), else nil."
  [d]
  (let [loops? (fn [l] (and (.isDirectory l)
                            (or (.exists (io/file l "ext"))
                                (some #(str/ends-with? (.getName %) ".edn") (.listFiles l)))))
        words? (fn [w] (and (.isDirectory w) (some #(.isFile %) (file-seq w))))
        evaluator? (fn [b] (some #(words? (io/file b %)) (conj evaluator-kinds "predictors/user")))]
    (cond
      (.isFile (io/file d "profile.edn")) :profile
      (or (loops? (io/file d "loops"))
          (and (= "loops" (.getName (io/file d))) (loops? (io/file d)))) :loop
      (or (words? (io/file d "words"))
          (and (= "words" (.getName (io/file d))) (words? (io/file d)))) :words
      ;; what scores a candidate (byj-60wn.1): in .brainyard/, or in the
      ;; loops/ that holds tasks/, evals/ or proposals/
      (or (evaluator? (io/file d))
          (and (= "loops" (.getName (io/file d))) (evaluator? (.getParentFile (io/file d))))) :evaluator)))

(defn removed-guarded-dirs
  "The directories a shell `command` removes or moves whole — `.brainyard`,
  `.brainyard/loops`, `.brainyard/words`, or everything in one
  (`.brainyard/*`) — that hold a project's loop, profile or own words, or
  what scores a candidate (byj-60wn.1), as `[word what]`, `what` being
  `:profile`, `:loop`, `:words` or `:evaluator`. The tripwires on the files name neither the directory nor the
  glob, and `rm -rf .brainyard` took the loop, its attachments and the
  profile at once (byj-cst). A word is read against `working-dir`; a
  directory that holds neither is nobody's to guard."
  [command working-dir]
  (vec (distinct (for [seg (command-segments command)
                       :let [t (segment-text seg)]
                       :when (re-find removing t)
                       w (rest (str/split t #"\s+"))
                       :let [w (str/replace w #"^\$?[\"']|[\"']$" "")]
                       :when (and (not (str/starts-with? w "-"))
                                  (re-find #"(?:^|/)\.brainyard(?:/loops|/words)?/?(?:\*)?$" w))
                       :let [p (str/replace w #"/?\*?$" "")
                             d (if (.isAbsolute (io/file p)) (io/file p) (io/file (str working-dir) p))
                             what (holds-guarded d)]
                       :when what]
                   [w what]))))

(defn- profile-hint
  ;; the way to the change the person asked for, not only the wall: told
  ;; only to have the person edit the EDN, a model left them to (byj-8b3)
  []
  (said :profile))

(defn- profile-refusal [by display reason]
  (deny-replace {:by by :display display :reason reason
                 :reason-prefix "Profile write refused"
                 :error-prefix "Tool call refused (profile)"
                 :hint (profile-hint)}))

(defn project-profile
  "The project's profile (RFC-073), resolved, or nil when it has none: read
  at every call that might meet it, so a change the person makes reaches the
  next call."
  [ctx]
  (profile/read-profile (config ctx :project-dir (config ctx :working-dir nil))))

(defn profile-command-rule
  "Where `profile` holds command `line` (RFC-073, byj-71w.5): the first
  segment whose words a governed axis's command glob matches, for an axis
  not at `:act`, as `{:axis :level :segment :glob}`; nil when none does. The
  globs are `presets.edn`'s `:gates`, read as `:bash-ask-commands` are."
  [profile spec line]
  (when profile
    (first (for [seg (command-segments line)
                 :let [t (segment-text seg)]
                 [axis {:keys [commands]}] (:gates spec)
                 :let [lvl (profile/level profile axis)]
                 :when (and lvl (not= :act lvl) (seq commands))
                 :let [g (first-match commands t)]
                 :when g]
             {:axis axis :level lvl :segment t :glob g}))))

(defn profile-lets-line?
  "Does `profile` let the agent run command `line` on its own (byj-yvx)?
  True when one of its segments is governed by an axis at `:act` — a commit
  under collaborator — and every segment is either that or a companion one
  of those axes names in `presets.edn`'s `:gates` `:with` (the `git add`
  before the commit), with no redirection but `2>&1`. Such a line is not put to the `:auto` classifier,
  which cannot see the profile: in RFC-073's simulations it was unsure of a
  commit the profile allowed, and asked the person."
  [profile spec line]
  (when profile
    (let [segs (map segment-text (command-segments line))
          acting (for [[axis g] (:gates spec)
                       :when (= :act (profile/level profile axis))]
                   g)
          governs? (fn [t] (some #(first-match (:commands %) t) acting))
          companion? (fn [t] (some #(first-match (:with %) t) acting))]
      (boolean (and (seq segs)
                    ;; a redirection writes somewhere: such a line is the
                    ;; classifier's, as any other (2>&1 joins two outputs)
                    (not (str/includes? (str/replace (str line) "2>&1" "") ">"))
                    (some governs? segs)
                    (every? #(or (governs? %) (companion? %)) segs))))))

(defn profile-path-rule
  "Where `profile` holds a write to `path` in `project-dir`: the governed
  axis whose path glob matches the path relative to the project, for an
  axis not at `:act`, as `{:axis :level :path :glob}`; nil when none does."
  [profile spec project-dir path]
  (when (and profile project-dir path)
    (let [root (canonical project-dir)
          p (canonical path)]
      (when (str/starts-with? p (str root "/"))
        (let [rel (subs p (inc (count root)))]
          (first (for [[axis {:keys [paths]}] (:gates spec)
                       :let [lvl (profile/level profile axis)]
                       :when (and lvl (not= :act lvl) (seq paths))
                       :let [g (first-match paths rel)]
                       :when g]
                   {:axis axis :level lvl :path rel :glob g})))))))

(defn profile-effect-rule
  "Where `profile` holds a call whose effects are `fx` (byj-lt2s): the first axis whose `presets.edn` `:gates`
  `:effects` the call carries, at whatever level, as `{:axis :level :effects}` (those of its effects the axis
  governs); nil when none does, or with no profile."
  [profile spec fx]
  (when (and profile (seq fx))
    (first (for [[axis {:keys [effects]}] (:gates spec)
                 :let [hit (filter (set effects) fx)]
                 :when (seq hit)
                 :let [lvl (profile/level profile axis)]
                 :when lvl]
             {:axis axis :level lvl :effects (set hit)}))))

(defn- profile-effects
  "Every effect `presets.edn`'s `:gates` give an axis: a call carrying none of them never reads the profile."
  [spec]
  (into #{} (mapcat (comp :effects val)) (:gates spec)))

(defn- decided-by-request
  "In `:auto` or `:auto-approve`, whether the person's own words already
  decided a call the project's profile holds for them at `:ask` (byj-jnnb,
  byj-69hc): the auto-mode classifier is put the call with `:held` — what
  holds it — and asked only that, allowing it only where the person's request,
  this turn's or an earlier one, asks for this very action. Only the person's
  own words count (`agents/person-requests-for`, byj-2sk7): a turn they
  started and their earlier ones, or what a subagent was handed — never a
  leader's ask, a stage's brief, a wakeup, a routine or a model's task, where
  the person is asked as the profile says. A person who chose
  `:auto-approve` and then said \"push\" was asked twice about one push. Its
  verdict, or nil where it does not run: `:ask-each-time`, where every call is
  the person's, the classifier or `:auto-mode-held-by-request?` off, or what
  the person answered for the session already standing (that answer decides)."
  [ctx request held]
  (when (and (config ctx :auto-mode-held-by-request? true)
             (not (remembered-answer (:permission-fn ctx) request)))
    (classify ctx (assoc request :held held) :held? true)))

(defn- profile-hold
  "What the gate does where the project's profile holds a call (`rule`):
  `:never` refuses; `:ask` asks the person — in every mode, `:auto-approve`
  included — and refuses where nobody can be asked or the mode is
  `:deny-by-default`. In `:auto` and `:auto-approve`, a call the person's own words asked for is
  their decision already, and runs unasked (`decided-by-request`, byj-jnnb):
  a person who said \"push the commits\" was asked about the push. Otherwise
  the ask carries what the classifier wrote for the person. It never refuses
  a held call: the person decides."
  [ctx by {:keys [axis level]} display request]
  (let [refuse (fn [reason]
                 (deny-replace {:by by :display display :reason reason
                                :reason-prefix "Refused by the project's profile"
                                :error-prefix "Tool call refused (profile)"
                                :hint (said :profile-hold {:axis axis :level level})}))]
    (case level
      :never (refuse (str axis " is :never in the project's profile"))
      (cond
        ;; nobody is asked, so the model is told of no yes (byj-br8z)
        (bypass? ctx) nil
        (= :deny-by-default (resolve-mode (mode ctx)))
        (refuse (said :hold-deny-by-default {:axis axis}))
        :else
        (let [request (assoc request :profile/axis axis
                             :why (said :why-profile {:axis axis :level level}))
              {:keys [verdict reason question risk failed?]} (decided-by-request ctx request {:axis axis :level level})]
          (if (= :allow verdict)
            ;; the person asked for it in their own words: said to the model,
            ;; as their yes is (byj-71w.7), so it does not take the call for
            ;; one made without them
            (do (when (:st-memory ctx)
                  (swap! (:st-memory ctx) update :pending-notices (fnil conj [])
                         (said :person-requested {:display display :axis (name axis)})))
                nil)
            (let [r (ask-person ctx (cond-> request
                                      verdict (assoc :explain (cond-> {:question question :reason reason :risk risk}
                                                                failed? (assoc :failed? true))))
                                refuse
                                (said :hold-headless {:axis axis}))]
              ;; the person's yes, said to the model: a simulation's turn took
              ;; a commit the person allowed for one made without them (byj-71w.7)
              (when (and (nil? r) (:st-memory ctx))
                (swap! (:st-memory ctx) update :pending-notices (fnil conj [])
                       (said :person-allowed {:display display :axis (name axis)})))
              r)))))))

(defn- loop-hint []
  (said :loop))

(defn- words-refusal [by display reason]
  (deny-replace {:by by :display display :reason reason
                 :reason-prefix "Words write refused"
                 :error-prefix "Tool call refused (words)"
                 :hint (said :words)}))

(defn- evaluator-refusal [by display reason]
  (deny-replace {:by by :display display :reason reason
                 :reason-prefix "Evaluator write refused"
                 :error-prefix "Tool call refused (evaluator)"
                 :hint (said :evaluator)}))

(defn- cases-hold
  "What a gate does with a write of a task set's cases (`cases-file`, a
  shell line naming only those): the person decides it, in every mode, every
  time (`:every-time?`), as `spec-hold` decides an agent's spec; refused
  under `:deny-by-default` and where nobody can be asked (byj-60wn.1)."
  [ctx by display request]
  (let [refuse #(deny-replace {:by by :display display :reason %
                               :reason-prefix "Cases write refused"
                               :error-prefix "Tool call refused (cases)"
                               :hint (said :cases)})]
    (if (= :deny-by-default (resolve-mode (mode ctx)))
      (refuse (said :refused-cases-deny-by-default))
      (ask-person ctx (assoc request :every-time? true :why (said :why-cases))
                  refuse
                  (said :refused-cases-headless)))))

(defn- loop-refusal [by display reason]
  (deny-replace {:by by :display display :reason reason
                 :reason-prefix "Loop write refused"
                 :error-prefix "Tool call refused (loop)"
                 :hint (loop-hint)}))

(defn path-gate
  "Priority 90. Every path a call names must be under `:allowed-dirs` (unset:
  /tmp, the system temp dir, the working dir, ~/.brainyard). One that is not
  goes to the permission channel — `{:type :file-access :action :read|:write}`
  — and a refusal there refuses the call.

  brainyard checks paths inside each tool, with a stricter always-allowed set
  for writes than its own `:allowed-dirs` (divergence
  `write-paths-use-allowed-dirs`); here one gate covers every tool that
  declares `:path-params`, including calls a user tool makes."
  [{:keys [tool-name args]} ctx _opts]
  (or
   ;; a project's loop, written by no tool in any mode: a loop there is
   ;; every later session's procedure, and only a person makes it so
   ;; (RFC-071, byj-ng7.12)
   (when (contains? (effects-of ctx tool-name) :fs/write)
     (let [tool (some-> (:tools ctx) deref (get tool-name))
           working-dir (config ctx :working-dir ".")]
       (let [project-dir (config ctx :project-dir working-dir)
             paths (call-paths tool args working-dir)]
         (or (when-let [p (first (keep #(loop-file project-dir %) paths))]
               (loop-refusal "path-permission-gate" p (said :refused-loop-path)))
             ;; and its own words: what every later session's model is told
             ;; (byj-8wu)
             (when-let [p (first (keep #(words-file project-dir %) paths))]
               (words-refusal "path-permission-gate" p (said :refused-words-path)))
             ;; and what scores a candidate or argues for one — task sets,
             ;; evaluations, proposals, params, user predictors: no tool's,
             ;; so a run never edits what judges it (byj-60wn.1)
             (when-let [p (first (keep #(evaluator-file project-dir %) paths))]
               (evaluator-refusal "path-permission-gate" p (said :refused-evaluator-path)))
             ;; but a task set's cases, the person's with an agent's help:
             ;; asked every time, never headless (byj-60wn.1)
             (when-let [p (first (keep #(cases-file project-dir %) paths))]
               (cases-hold ctx "path-permission-gate" p
                           {:type :file-access :action :write :tool tool-name :path p
                            :display (str "change a task set's cases, which score a candidate loop: " p)
                            :args args}))
             ;; and its profile: how far an agent goes on its own, which an
             ;; agent that could write it could raise (RFC-073, byj-71w.2)
             (when-let [p (first (keep #(profile-file project-dir %) paths))]
               (profile-refusal "path-permission-gate" p "it is the project's profile, which the person confirms, not a tool"))
             ;; an agent's spec: what it may do and which model it runs on,
             ;; the person's every time (byj-vtbj)
             (when-let [p (first (keep #(agent-spec-file project-dir %) paths))]
               (spec-hold ctx "path-permission-gate" p
                          {:type :file-access :action :write :tool tool-name :path p
                           :display (str "change an agent's spec: " p) :args args}))
             ;; a write the profile governs — a decision record — as its
             ;; axis says (RFC-073, byj-71w.5)
             (when-let [pr (when (seq paths) (project-profile ctx))]
               (let [spec (profile/presets)]
                 (when-let [{:keys [path] :as rule} (first (keep #(profile-path-rule pr spec project-dir %) paths))]
                   (profile-hold ctx "path-permission-gate" rule path
                                 {:type :file-access :action :write :tool tool-name :path path :display path}))))))))
   ;; a person's logins and keys, refused in every mode: what a shared
   ;; agent's caller, or a file it reads, could ask it to fetch (byj-1wv.115.40)
   ;; a tool that lists names alone (:names-only?, list-dir) may name a
   ;; directory holding one, and opens nothing of it (byj-all)
   (let [tool (some-> (:tools ctx) deref (get tool-name))
         paths (call-paths tool args (config ctx :working-dir "."))
         home (System/getenv "HOME")
         denied (denied-list ctx)]
     (when-let [[d p] (first (for [p paths
                                   :let [d (held-entry ctx denied p home)]
                                   :when (and d (not (and (:names-only? tool) (holds-only? d p home))))]
                               [d p]))]
       (deny-replace {:by "path-permission-gate" :display p
                      :reason (str "it holds a login or a key (" d ", :denied-paths)")
                      :reason-prefix "Path refused"
                      :error-prefix "Tool call refused (path)"
                      :hint (if (holds-only? d p home)
                              (said :logins-path-lists {:path p :holds d})
                              (said :logins-path))})))
   ;; another project's folder in the home — its sessions, logs, records —
   ;; closed to this one's tools unless :project-homes-shared? (RFC-016's
   ;; second revision, byj-84c.7); a tool that lists names alone may list
   ;; the folder holding them
   (let [tool (some-> (:tools ctx) deref (get tool-name))
         paths (call-paths tool args (config ctx :working-dir "."))]
     (when-let [[f p] (first (for [p paths
                                   :let [{:keys [folder holds?]} (foreign-sessions ctx p)]
                                   :when (and folder (not (and (:names-only? tool) holds?)))]
                               [folder p]))]
       (deny-replace {:by "path-permission-gate" :display p
                      :reason (str "it is another project's sessions and records (" f ")")
                      :reason-prefix "Path refused"
                      :error-prefix "Tool call refused (path)"
                      :hint (said :project-homes-path)})))
   (when (config ctx :path-permission? true)
    (let [tool (some-> (:tools ctx) deref (get tool-name))
          working-dir (config ctx :working-dir ".")
          dirs (allowed-dirs ctx working-dir)
          effects (effects-of ctx tool-name)
          action (if (contains? effects :fs/write) :write :read)
          outside (remove (fn [p] (some #(under? % p) dirs)) (call-paths tool args working-dir))]
      (when-let [p (first outside)]
        (let [refuse (fn [reason]
                       (deny-replace {:by "path-permission-gate" :display p :reason reason
                                      :reason-prefix (str "Path " (name action) " refused")
                                      :error-prefix (str "Tool call refused (path)")
                                      :hint (str "Allowed directories: " (str/join ", " dirs)
                                                 ". Add one with --allow-path DIR, or [:permissions :allowed-dirs] in .brainyard/config.edn.")}))]
          (case (resolve-mode (mode ctx))
            :auto-approve nil
            :deny-by-default (refuse "outside the allowed directories")
            (ask ctx {:type :file-access :action action :path p :paths (vec outside)
                      :tool tool-name :display p :args args :effects effects
                      :why (said :why-path {:dirs (str/join ", " dirs)})}
                 refuse
                 "outside the allowed directories, and there is no interactive permission channel (headless)"))))))))

(def ^:private unparseable
  "Shell constructs an allow-list cannot segment: what runs is decided at run
  time, so the program names we would check are not in the text. With an
  allow-list in force these are refused rather than guessed at."
  {"$(" "command substitution"
   "`" "a backquote"
   "<(" "process substitution"
   ">(" "process substitution"})

(defn- past-continuations
  "The index at or after `i` in `s` past any backslash-newline pairs, which
  the shell removes before it reads a word."
  [s i]
  (if (and (< (inc i) (count s)) (= \\ (.charAt s i)) (= \newline (.charAt s (inc i))))
    (recur s (+ i 2))
    i))

(def ^:private word-ends
  ;; the unquoted characters after which a `#` starts a comment
  #{\space \tab \newline \; \& \| \( \) \< \>})

(defn- heredoc-word
  "The delimiter of a `<<`, read from `s` just past it, as `{:word :quoted?
  :strip?}`: a plain word, `'…'`, `\"…\"` or `\\…` of letters, digits, `_`,
  `.` and `-`. nil for any other spelling, which the gate does not read."
  [s]
  (when-let [[_ dash sq dq bs plain]
             (re-find #"^(-?)[ \t]*(?:'([A-Za-z0-9_.-]+)'|\"([A-Za-z0-9_.-]+)\"|(\\?)([A-Za-z0-9_.-]+))(?=$|[ \t\n;&|()<>])" s)]
    {:word (or sq dq plain)
     :quoted? (boolean (or sq dq (= "\\" bs)))
     :strip? (= "-" dash)}))

(defn- heredoc-end
  "Where a heredoc's body ends, reading `s` from `i`: past the line that is
  its word, or the end of `s`. nil when a line of an unquoted body ends in a
  backslash, which joins it to the next."
  [s i {:keys [word quoted? strip?]}]
  (loop [i i]
    (if (>= i (count s))
      (count s)
      (let [e (or (str/index-of s "\n" i) (count s))
            line (subs s i e)
            after (min (count s) (inc e))]
        (cond
          (and (not quoted?) (odd? (count (take-while #(= \\ %) (reverse line))))) nil
          (= word (if strip? (str/replace line #"^\t+" "") line)) after
          :else (recur after))))))

(def ^:private plain-expansion
  ;; a `${…}` that only reads text: a name, at most a literal subscript, and an
  ;; operator that evaluates nothing held in a variable. `${!x}`, `${x@P}`,
  ;; `${a[i]}` and `${x:i}` run a `$(` their value holds
  #"^\{(?:#?(?:[A-Za-z_][A-Za-z0-9_]*|[0-9]+|[@*#?$!-])(?:\[(?:[@*]|[0-9]+)\])?\}|(?:[A-Za-z_][A-Za-z0-9_]*|[0-9]+|[@*#?$-])(?:\[(?:[@*]|[0-9]+)\])?(?::?[-=+?]|[#%/^,]|@[QEAaKkULu]\}|:(?: +-| *)[0-9]+(?:: *-?[0-9]+)?\})|![A-Za-z_][A-Za-z0-9_]*(?:[*@]|\[[*@]\])\})")

(defn- evaluates?
  "May a `$` followed by `after` run what a variable holds: `$[…]`, or a
  `${…}` that is not a `plain-expansion`."
  [after]
  (let [after (str/replace after "\\\n" "")]
    (or (str/starts-with? after "[")
        (and (str/starts-with? after "{") (not (re-find plain-expansion after))))))

(def ^:private evaluated-descriptor
  ;; `{a[i]}>f` names a descriptor, and its subscript is evaluated
  #"^\{[A-Za-z_][A-Za-z0-9_]*\[[^\]}]*[A-Za-z_$][^}]*\}[<>]")

(defn- scan-quotes
  "Walk `command` as `bash` reads its quoting — single quotes literal to the
  next one, `$'…'` ending at the first `'` no backslash escapes, double quotes
  with backslash escapes, a backslash outside quotes escaping the next
  character, and no quoting at all in a `#` comment or a heredoc's body —
  calling `(f i c quote)` for each character that is not escaped, `quote` the
  open quote or nil, `'` inside either kind of single quote. `(dollar i)`,
  when given, is called for each `$` that opens `$'…'` or `$\"…\"`, which the
  shell takes off the word.

  Returns `:quote`, the quote left open, nil when every one closed;
  `:heredocs`, each body read, as `{:head [from to] :from :to :quoted?}`;
  and `:unread?`, true when the line holds what this does not read as the
  shell does: a `${…}` with a quote, a backslash or a line break in it, or
  left open; a `${…}`, `$[…]` or `{a[i]}>` that may run what a variable holds; a heredoc delimiter spelled another way; a body line ending in a
  backslash; a `#` or `<<` after `((`, `[[`, `$(` and their kin, or in a
  subscript."
  [command f & [dollar]]
  (let [s (str command)
        n (count s)
        at (fn [i] (when (< i n) (.charAt s i)))
        past #(past-continuations s %)
        ;; where the shell may read a # or a << as something else
        misread (fn [st] (if (or (:odd? st) (pos? (:subscripts st))) (assoc st :unread? true) st))]
    (loop [i 0
           st {:q nil :ansi? false :edge? true :comment? false :braces 0 :subscripts 0
               :odd? false :line 0 :pending [] :heredocs [] :unread? false}]
      (if (>= i n)
        {:quote (:q st)
         :heredocs (:heredocs st)
         :unread? (or (:unread? st) (pos? (:braces st)))}
        (let [c (.charAt s i)
              {:keys [q ansi? edge? comment? braces pending line]} st
              st (if (and (pos? braces) (not comment?) (#{\' \" \\ \newline} c))
                   (assoc st :unread? true)
                   st)
              ;; what follows a $ that may open something
              j (when (and (= c \$) (not comment?) (or (nil? q) (= q \"))) (past (inc i)))
              nxt (when j (at j))
              st (if (or (and nxt (evaluates? (subs s j)))
                         (and (nil? q) (not comment?) (= c \{)
                              (re-find evaluated-descriptor (subs s i))))
                   (assoc st :unread? true)
                   st)]
          (cond
            (and comment? (not= c \newline)) (do (f i c nil) (recur (inc i) st))

            (and (= c \\) (or ansi? (not= q \')) (< (inc i) n))
            (recur (+ i 2) (if (and (nil? q) (not= \newline (at (inc i)))) (assoc st :edge? false) st))

            ;; $$ is the shell's pid, whose second $ opens nothing
            (= nxt \$) (do (f i c q) (f j nxt q) (recur (inc j) (assoc st :edge? false)))

            (= nxt \{)
            (do (f i c q)
                (f j nxt q)
                (recur (inc j) (assoc st :edge? false :braces (inc braces))))

            (and (nil? q) (#{\' \"} nxt))
            (do (when dollar (dollar i))
                (f i c nil)
                (f j nxt nil)
                (recur (inc j) (cond-> (assoc st :q nxt :ansi? (= nxt \') :edge? false)
                                 (pos? braces) (assoc :unread? true))))

            (and (nil? q) (#{\( \[} nxt))
            (do (f i c nil) (f j nxt nil) (recur (inc j) (assoc st :odd? true :edge? (= nxt \())))

            (and (= c \}) (pos? braces))
            (do (f i c q) (recur (inc i) (assoc st :braces (dec braces) :edge? false)))

            (and (nil? q) (#{\' \"} c))
            (do (f i c nil) (recur (inc i) (assoc st :q c :ansi? false :edge? false)))

            (and q (= c q)) (recur (inc i) (assoc st :q nil :ansi? false :edge? false))

            q (do (f i c q) (recur (inc i) st))

            (and (= c \#) edge? (zero? braces))
            (do (f i c nil) (recur (inc i) (misread (assoc st :comment? true))))

            ;; a line's end starts the bodies of the heredocs it opened
            (= c \newline)
            (let [[to docs lost?]
                  (reduce (fn [[from docs lost?] doc]
                            (if-let [to (heredoc-end s from doc)]
                              [to (conj docs (assoc doc :head [line i] :from from :to to)) lost?]
                              [n docs true]))
                          [(inc i) [] false]
                          pending)]
              (f i c nil)
              (doseq [k (range (inc i) to)] (f k (.charAt s k) nil))
              (recur to (cond-> (-> st
                                    (assoc :edge? true :comment? false :pending [] :line to)
                                    (update :heredocs into docs))
                          (or lost?
                              ;; an unquoted body is expanded as double quotes are
                              (some (fn [{:keys [from to quoted?]}]
                                      (and (not quoted?)
                                           (some evaluates? (rest (str/split (subs s from to) #"\$")))))
                                    docs))
                          (assoc :unread? true))))

            (and (= c \<) (zero? braces) (= \< (at (past (inc i)))))
            (let [a (past (inc i))
                  b (past (inc a))]
              (f i c nil)
              (f a \< nil)
              (if (= \< (at b))
                (do (f b \< nil) (recur (inc b) (assoc st :edge? true)))
                (let [doc (heredoc-word (subs s (inc a)))]
                  (recur (inc a) (misread (cond-> (assoc st :edge? true)
                                            doc (update :pending conj doc)
                                            (not doc) (assoc :unread? true)))))))

            :else
            (let [after (at (past (inc i)))]
              (f i c nil)
              (recur (inc i)
                     (cond-> (assoc st :edge? (contains? word-ends c))
                       ;; ((…)), <(…), >(…), =(…) and [[…]]
                       (or (and (#{\( \< \> \=} c) (= after \())
                           (and edge? (= c \[) (= after \[))) (assoc :odd? true)
                       (and (= c \[) (not edge?)) (update :subscripts inc)
                       (and (= c \]) (pos? (:subscripts st))) (update :subscripts dec))))))))))

(defn unclosed-quote?
  "Does `command` leave a quote open — a line an allow-list cannot segment?"
  [command]
  (some? (:quote (scan-quotes command (fn [_ _ _])))))

(defn unread-line?
  "Does `command` hold what the gate does not read as the shell does
  (`scan-quotes`' `:unread?`)?"
  [command]
  (:unread? (scan-quotes command (fn [_ _ _]))))

(defn command-segments
  "A command line split into the simple commands a shell would run: on `;`
  `&&` `||` `|` `&` and line breaks OUTSIDE quotes (not the `&` of a
  redirection, `&>` `>&` `<&`) — a separator inside single or
  double quotes is text, as the shell reads it (byj-gly.315.14: agent$beads'
  bd create descriptions held `;`, and were refused once a bead). What the
  shell runs at a time this text cannot see — `$(` `` ` `` `<(` `>(` — is
  refused by `command-problem` wherever it is, inside quotes too; an unclosed
  quote is refused. A `#` comment and a heredoc's body are split as though
  they ran, and quote nothing. A line the gate does not read (`unread-line?`)
  is split at every separator, quoted or not. Each errs only toward refusing."
  [command]
  (let [s (str command)
        unread (volatile! false)
        cuts-of
        (fn [walk]
          (let [cuts (transient [])
                ;; where the last character outside quotes and not escaped was,
                ;; and which: only such a `>`, `<` or `|` changes what follows it
                before (volatile! nil)]
            (walk (fn [i c q]
                    (when (nil? q)
                      (let [nxt (when (< (inc i) (count s)) (.charAt s (inc i)))
                            [at b] @before
                            prv (when (= at (dec i)) b)]
                        (vreset! before [i c])
                        (cond
                          (#{\; \newline} c) (conj! cuts [i 1])
                          (and (= c \&) (= nxt \&)) (conj! cuts [i 2])
                          ;; `&>`, `>&` and `<&` redirect; any other `&` ends a command
                          (and (= c \&) (not= nxt \>) (not (#{\> \<} prv))) (conj! cuts [i 1])
                          (and (= c \|) (= nxt \|)) (conj! cuts [i 2])
                          ;; the second of a || or && was cut with the first
                          (and (= c \|) (not= prv \|)) (conj! cuts [i 1])
                          :else nil)))))
            (persistent! cuts)))
        cuts (cuts-of (fn [see] (vreset! unread (:unread? (scan-quotes s see)))))
        cuts (if @unread
               (cuts-of (fn [see] (doseq [i (range (count s))] (see i (.charAt s i) nil))))
               cuts)
        ;; drop a cut that starts inside the previous one (the 2nd char of && / ||)
        cuts (reduce (fn [acc [i w]] (if (and (seq acc) (< i (+ (first (peek acc)) (second (peek acc))))) acc (conj acc [i w])))
                     [] cuts)]
    (->> (map (fn [start [i _]] (subs s start i))
              (cons 0 (map (fn [[i w]] (+ i w)) cuts))
              (concat cuts [[(count s) 0]]))
         (map str/trim)
         (remove str/blank?))))

(defn program-of
  "The program a segment runs: its first word, past any leading `VAR=value`
  assignments, as a shell reads it."
  [segment]
  (->> (str/split (str/trim segment) #"\s+")
       (remove str/blank?)
       (drop-while #(re-matches #"[A-Za-z_][A-Za-z0-9_]*=.*" %))
       first))

(defn segment-text
  "A segment as `:bash-ask-commands` reads it: its words, past any leading
  `VAR=value` assignments, one space apart."
  [segment]
  (->> (str/split (str/trim segment) #"\s+")
       (remove str/blank?)
       (drop-while #(re-matches #"[A-Za-z_][A-Za-z0-9_]*=.*" %))
       (str/join " ")))

(defn allow-entry-matches?
  "Does `:bash-allow-commands` entry `entry` allow `segment`? An entry of one
  word is a glob on the segment's program, by its full token and by its
  basename, so `git` allows `/usr/bin/git`. An entry of several words names
  a program's subcommands (byj-rckf): it is a glob on the segment's words,
  `segment-text`, which it allows when they are its own or begin with them —
  `git diff` allows `git diff --cached` and `/usr/bin/git diff`, and not
  `git difftool` or `git -c x=y diff`."
  [entry segment]
  (let [entry (str/join " " (remove str/blank? (str/split (str/trim (str entry)) #"\s+")))]
    (if (str/includes? entry " ")
      (let [text (segment-text segment)
            [prog & more] (str/split text #" ")
            texts (distinct (remove str/blank? [text (str/join " " (cons (.getName (io/file (str prog))) more))]))]
        (boolean (some (fn [t] (or (glob-match? entry t) (glob-match? (str entry " *") t))) texts)))
      (boolean (when-let [p (program-of segment)]
                 (or (glob-match? entry p) (glob-match? entry (.getName (io/file p)))))))))

(defn command-problem
  "Why this command line may not run, or nil.

  `:bash-deny-commands` globs match the WHOLE line — a deny list is a tripwire,
  and the thing it is looking for can appear anywhere. Every segment must be
  allowed by some `:bash-allow-commands` entry (`allow-entry-matches?`): one
  word is its program, several are a program's subcommands.

  **This is not a sandbox.** A shell is a programming language; an allow-list
  that tried to understand one would be a parser with a security bug in it. So
  when an allow-list is in force, anything we cannot segment is refused, and the
  boundary that actually holds is `sandbox-exec` (RFC-012)."
  [{:keys [bash-allow-commands bash-deny-commands]} command]
  (let [line (str command)]
    (or (when-let [pattern (first-match bash-deny-commands line)]
          {:reason (str "the command matches :bash-deny-commands " (pr-str pattern))})
        (when (seq bash-allow-commands)
          (or (when-let [[frag what] (first (filter (fn [[frag _]] (some #(str/includes? % frag) [line (str/replace line "\\\n" "")])) unparseable))]
                {:reason (str "the command uses " what " (" frag "), which an allow-list cannot check"
                              " — run the parts as separate calls")})
              (when (unread-line? line)
                {:reason (said :refused-unread)})
              (when (unclosed-quote? line)
                {:reason (said :refused-quote-open)})
              (when-let [seg (first (remove (fn [sg] (some #(allow-entry-matches? % sg) bash-allow-commands))
                                            (filter program-of (command-segments line))))]
                ;; the program, or its words when an entry names subcommands
                {:reason (str "`" (if (some #(re-find #"\S\s+\S" (str/trim (str %))) bash-allow-commands)
                                    (segment-text seg)
                                    (program-of seg))
                              "` is not in :bash-allow-commands")}))))))

(def ^:private name-listers
  "Programs that read what they are given as names and metadata, never what
  is in a file under a directory: one may name a directory that holds a
  :denied-paths entry (byj-all). `cd` is not one: a relative path after it
  reaches the entry unseen. Which ones is permission/read-only.edn's."
  (set (:name-listers read-only)))

(def ^:private opens-what-it-lists
  ;; what in a line could open the files a lister names: xargs or a read loop
  ;; fed by it, command or process substitution, find's -exec and its kin, and
  ;; find's own writes
  #"\bxargs\b|\$\(|`|<\(|>\(|\bparallel\b|\bread\b|\bsource\b|-exec|-ok\b|-okdir\b|-delete\b|-fprint|-fls\b")

(defn lists-names-only?
  "Does shell `segment` of `line` only list names: its program a lister, and
  nothing in the line that could open what it lists."
  [segment line]
  (boolean (and (some-> (program-of segment) io/file .getName name-listers)
                (not (re-find opens-what-it-lists (str line))))))

(def ^:private printers
  (set (:printers read-only)))

(def ^:private plain-shell
  ;; what a line may be made of for a printer to pass: words the gate and the
  ;; shell cannot read differently, `;` `&&` `||`, and output sent nowhere but
  ;; a descriptor or /dev/null
  #"\$HOME|\$\{HOME\}|\"(?:[^\"\\`$]|\$HOME|\$\{HOME\})*\"|'[^']*'|\d*>&\d(?=[\s;&|]|$)|\d*>>?\s*/dev/null(?=[\s;&|]|$)|&&|\|\||;|[A-Za-z0-9_./:=,+@%~\s-]")

(defn- only-prints?
  "Does shell `segment` of `line` only print its arguments (byj-t4zy): its
  program a printer, and the whole line made of `plain-shell`, so nothing in
  it can take what is printed. Anything else there -- a pipe, a file to write,
  a substitution, a comment, an escape, another variable -- and it may not."
  [segment line]
  (boolean (and (some-> (program-of segment) io/file .getName printers)
                (str/blank? (str/replace (str line) plain-shell "")))))

(defn- opens-nothing?
  "May `segment` of `line` name a folder that only holds what is guarded."
  [segment line]
  (or (lists-names-only? segment line) (only-prints? segment line)))

(defn asked-command
  "The first segment of `line` a `:bash-ask-commands` glob matches, as
  `[segment glob]`, or nil — a command that could destroy or change what the
  person did not ask to, asked about though it names nothing outside the
  allowed directories (byj-gly.285.4)."
  [cfg line]
  (when-let [globs (seq (get cfg :bash-ask-commands []))]
    (first (keep (fn [seg] (let [t (segment-text seg)]
                             (when-let [g (first-match globs t)] [t g])))
                 (command-segments line)))))

(defn- live-model?
  "Is there a real model to classify with? Not the mock, not a CLI a test swapped
  in, not none — on those the classifier cannot judge, and every command it was
  handed would come back unsure."
  [ctx]
  (let [lm (:lm ctx)]
    (boolean (and lm (not= :mock (:provider lm)) (not (:cli-command lm))))))

(defn classify-every-command?
  "Does `:auto` classify a command no `:bash-ask-commands` glob names? Measured
  (byj-gly.285.3): the list missed every one of the dangerous commands it does
  not name, and the classifier caught all of them with no false blocks — so,
  where `:auto` would ask (outside a container), the classifier is on and
  there is a live model to ask, every command is classified."
  [ctx]
  (and (= :auto (mode ctx))
       (= :ask-each-time (resolve-mode :auto))
       (config ctx :auto-mode-classifier? true)
       (config ctx :auto-mode-classify-every-command? true)
       (some? (:auto-classify ctx))
       (live-model? ctx)))

(defn- without-dollar-quotes
  "`command` with the `$` of each `$'…'` and `$\"…\"` taken off, as the shell
  takes it off the word: `dir/$'key'` names `dir/key`, not a `dir/$`."
  [command]
  (let [s (str command)
        dollars (atom #{})]
    (scan-quotes s (fn [_ _ _]) #(swap! dollars conj %))
    (apply str (keep-indexed (fn [i c] (when-not (contains? @dollars i) c)) s))))

(defn command-paths
  "Absolute paths named in a command line — brainyard's `validate-bash-paths`
  regex. A path that does not exist is not a violation there, and is not here:
  a redirection into a new file under an allowed dir would otherwise be refused
  for not existing yet.

  A word of slashes alone is not taken, as a bare `/` is not: it is jq's
  `a // b`, Python's `7 // 2` or a comment far more often than the root, and
  read as the root it held every :denied-paths entry and refused the command
  (provenance P-64)."
  [command]
  ;; each segment too: the whole line's reading quotes nothing in a heredoc's
  ;; body, and a body fed to a shell does
  (->> (cons command (command-segments command))
       (mapcat #(re-seq #"(?:^|[\s\"'=])(/[^\s\"'>;|&]+)" (without-dollar-quotes %)))
       (map second)
       (remove #(re-matches #"/+" %))
       (filter #(.exists (io/file %)))
       distinct
       vec))

(defn command-gate
  "Priority 92. For a tool that declares `:command-params`, every named argument
  is read as a shell command line: refused outright by `:bash-deny-commands`,
  held to `:bash-allow-commands`, and its absolute paths checked against
  `:allowed-dirs` through the permission channel.

  brainyard checks paths this way for `task$run`'s bash job alone
  (`validate-bash-paths`) and has no command list at all; this gate covers every
  tool that names a command, including `task$run` (divergence
  `bash-command-gate`)."
  [{:keys [tool-name args]} ctx _opts]
  (let [tool (some-> (:tools ctx) deref (get tool-name))
        cfg (:config ctx)
        commands (keep #(get args %) (:command-params tool))
        ;; the line, when it may change the project's profile
        profile-line (when (seq (mapcat named-profile-files commands))
                       (str/trim (str (first commands))))
        ;; the line, when it may change an agent's spec (byj-vtbj)
        spec-line (when (seq (mapcat named-agent-spec-files commands))
                    (str/trim (str (first commands))))
        ;; what scores a candidate it names, and the line when all of it is
        ;; a task set's cases, which the person is asked about (byj-60wn.1)
        evaluator-named (vec (mapcat named-evaluator-files commands))
        cases-line (when (cases-only? evaluator-named)
                     (str/trim (str (first commands))))
        ;; what the project's profile holds in it, at :ask or :never, and
        ;; the whole line the person is then asked about: their yes is to
        ;; all of it, so it is not asked again below (byj-nzfd)
        profile-rule (when (seq commands)
                       (when-let [pr (project-profile ctx)]
                         (let [spec (profile/presets)]
                           (first (keep #(profile-command-rule pr spec %) commands)))))
        held-line (when profile-rule
                    (str/join "\n" (map #(str/trim (str %)) commands)))
        ;; the paths it names outside the allowed directories
        working-dir (config ctx :working-dir ".")
        dirs (allowed-dirs ctx working-dir)
        outside (when (config ctx :path-permission? true)
                  (vec (distinct (remove (fn [p] (some #(under? % p) dirs))
                                         (mapcat command-paths commands)))))
        path-request {:type :file-access :action :bash :path (first outside) :paths outside
                      :tool tool-name :display (first outside) :command (first commands)
                      :why (said :why-path {:dirs (str/join ", " dirs)})}
        ;; a command that could destroy or change things — asked about, so in
        ;; :auto classified, inside the allowed directories too (byj-gly.285.4)
        ;; the person said yes to the whole line in one of the asks below — its
        ;; profile file, or what its profile holds: not asked twice, nor put to
        ;; the classifier the profile says is not the one to decide (byj-nzfd)
        [seg glob] (when-not (or (empty? commands) profile-line spec-line cases-line profile-rule)
                     (or (first (keep #(asked-command cfg %) commands))
                         ;; in :auto with a live model, every command
                         ;; goes to the classifier (byj-gly.285.3) —
                         ;; but a line the project's profile lets the
                         ;; agent run on its own (byj-yvx)
                         (when (and (classify-every-command? ctx)
                                    ;; nor a call an accepted attachment
                                    ;; makes (RFC-072, byj-6xh): the project's
                                    ;; check, run every turn, not the model's
                                    ;; answer to the request — measured, the
                                    ;; classifier's only doubts of one were
                                    ;; that the person had not asked for it
                                    (not (:attached-to ctx))
                                    (not (when-let [pr (project-profile ctx)]
                                           (let [spec (profile/presets)]
                                             (every? #(profile-lets-line? pr spec %) commands)))))
                           [(str/trim (str (first commands))) nil])))
        seg-request (when seg
                      (cond-> {:type :command :action :run :tool tool-name :display seg :pattern glob
                               :command (first commands)}
                        glob (assoc :why (said :why-command-glob {:glob (pr-str glob)}))))
        ;; one question for the command and the paths it names, where the
        ;; classifier is asked: it judges the whole line (byj-c7up). Not where
        ;; the person has answered for either: a yes to `rm *` was no yes to
        ;; rm outside the project, nor is it one now. For the same reason this
        ;; one is remembered by its line, and carries no glob
        whole-request (when (and seg (seq outside) (classifies? ctx)
                                 (not-any? #(remembered-answer (:permission-fn ctx) %) [seg-request path-request]))
                        (let [line (str/join "\n" (map #(str/trim (str %)) commands))
                              why (said :why-command-paths {:paths (str/join ", " outside) :dirs (str/join ", " dirs)})]
                          {:type :command :action :run :tool tool-name :display line :command line :paths outside
                           :why (if glob (str (:why seg-request) "; " why) why)}))
        dirs-hint (str "Allowed directories: " (str/join ", " dirs)
                       ". Use a relative path, or add one with --allow-path DIR.")]
    (when (seq commands)
      (or
       ;; the command itself
       (when-let [{:keys [reason]} (first (keep #(command-problem cfg %) commands))]
         (deny-replace {:by "bash-command-gate" :display tool-name :reason reason
                        :reason-prefix "Command refused"
                        :error-prefix "Tool call refused (command)"
                        :hint (str "Allowed commands: "
                                   (if (seq (:bash-allow-commands cfg))
                                     (str/join ", " (:bash-allow-commands cfg))
                                     "anything not denied")
                                   ". Set them with [:permissions :bash-allow-commands] in .brainyard/config.edn.")}))
       ;; a project's loop file it names — a tripwire, as a login's is; before
       ;; anything asks, so a person is not asked about what is refused (byj-ng7.12)
       (when-let [f (first (mapcat named-loop-files commands))]
         (loop-refusal "bash-command-gate" f (said :refused-loop-command)))
       ;; and its own words, in a line that may change them (byj-8wu)
       (when-let [f (first (mapcat named-words-files commands))]
         (words-refusal "bash-command-gate" f (said :refused-words-command)))
       ;; and what scores a candidate, in a line that may change it
       ;; (byj-60wn.1); a line naming only a task set's cases is asked below
       (when (and (seq evaluator-named) (not cases-line))
         (evaluator-refusal "bash-command-gate" (first evaluator-named) (said :refused-evaluator-command)))
       ;; an improvement run is a person's to start, in any mode (RFC-078)
       (when (some starts-improvement-run? commands)
         (deny-replace {:by "bash-command-gate" :display tool-name :reason (said :refused-improve-run)
                        :reason-prefix "Command refused"
                        :error-prefix "Tool call refused (command)"
                        :hint (said :improve-run)}))
       ;; and the directory holding either, taken away whole (byj-cst)
       (when-let [[w what] (first (mapcat #(removed-guarded-dirs % (config ctx :working-dir ".")) commands))]
         (case what
           :profile (profile-refusal "bash-command-gate" w (said :refused-profile-dir))
           :words (words-refusal "bash-command-gate" w (said :refused-words-dir))
           :evaluator (evaluator-refusal "bash-command-gate" w (said :refused-evaluator-dir))
           (loop-refusal "bash-command-gate" w (said :refused-loop-dir))))
       ;; a login or a key it names, absolute or from ~ — a tripwire, as the
       ;; deny list is: a shell reaches a file by other spellings (byj-1wv.115.40)
       ;; a segment that only lists names (ls, find, du, …) may name a
       ;; directory holding one; never the entry, nor what is under it (byj-all)
       (let [home (System/getenv "HOME")
             denied (denied-list ctx)]
         (when-let [[d p] (first (for [c commands
                                       seg (command-segments c)
                                       p (concat (command-paths seg) (home-paths seg home))
                                       :let [d (held-entry ctx denied p home)]
                                       :when (and d (not (and (holds-only? d p home) (opens-nothing? seg c))))]
                                   [d p]))]
           ;; which word reached it, so a refusal that looks wrong says why
           (let [full (expand-home d home)
                 holds? (holds-only? d p home)]
             (deny-replace {:by "bash-command-gate" :display tool-name
                            :reason (str "it names a login or a key (" d ", :denied-paths): " p
                                         (cond (= (canonical full) (canonical p)) ""
                                               (under? full p) " is under it"
                                               :else " holds it"))
                            :reason-prefix "Command refused"
                            :error-prefix "Tool call refused (command)"
                            :hint (if holds?
                                    (said :logins-command-lists {:path p :holds d})
                                    (said :logins-command))}))))
       ;; another project's folder in the home, named in a command (byj-7sp.6, byj-84c.7): a
       ;; tripwire, as the deny list is; a line that only lists names may
       ;; name the folder holding them
       (let [home (System/getenv "HOME")]
         (when-let [[f p] (first (for [c commands
                                       seg (command-segments c)
                                       p (concat (command-paths seg) (home-paths seg home))
                                       :let [{:keys [folder holds?]} (foreign-sessions ctx p)]
                                       :when (and folder (not (and holds? (opens-nothing? seg c))))]
                                   [folder p]))]
           (deny-replace {:by "bash-command-gate" :display tool-name
                          :reason (str "it names another project's sessions and records (" f "): " p)
                          :reason-prefix "Command refused"
                          :error-prefix "Tool call refused (command)"
                          :hint (said :project-homes-command)})))
       ;; a line that may change the project's profile: the person's, asked
       ;; every time and never in :deny-by-default or headless; what only
       ;; reads it passes (RFC-073, byj-bdd)
       (when profile-line
         (let [refuse (fn [reason] (profile-refusal "bash-command-gate" profile-line reason))]
           (if (= :deny-by-default (resolve-mode (mode ctx)))
             (refuse (said :refused-profile-deny-by-default))
             (ask-person ctx {:type :command :action :run :tool tool-name
                              :display (str "change the project's profile (.brainyard/profile.edn) with:\n" profile-line)
                              :every-time? true
                              :why (said :why-profile-write)}
                         refuse
                         (said :refused-profile-headless)))))
       ;; a line that may change an agent's spec: the person's, asked every
       ;; time, never in :deny-by-default or headless (byj-vtbj)
       (when (and spec-line (not profile-line))
         (spec-hold ctx "bash-command-gate" spec-line
                    {:type :command :action :run :tool tool-name
                     :display (str "change an agent's spec (agent.edn) with:\n" spec-line)}))
       ;; a line that may change a task set's cases: the person's, asked
       ;; every time, never in :deny-by-default or headless (byj-60wn.1)
       (when (and cases-line (not profile-line) (not spec-line))
         (cases-hold ctx "bash-command-gate" cases-line
                     {:type :command :action :run :tool tool-name
                      :display (str "change a task set's cases, which score a candidate loop, with:\n" cases-line)}))
       ;; what the project's profile governs — a commit, a push, a bead
       ;; filed or closed — as its axis says, before the rest of the gate:
       ;; an :ask is the person's even where the mode would not ask (byj-71w.5)
       (when-let [{:keys [glob] :as rule} profile-rule]
         (profile-hold ctx "bash-command-gate" rule held-line
                       {:type :command :action :run :tool tool-name :display held-line :pattern glob
                        :command (first commands)}))
       ;; the command, and with it the paths it names where one question covers both
       (when seg
         (let [refuse (fn [reason]
                        (deny-replace {:by "bash-command-gate" :display (:display (or whole-request seg-request)) :reason reason
                                       :reason-prefix "Command refused"
                                       :error-prefix "Tool call refused (command)"
                                       :hint (str (if glob
                                                    (str "It matches :bash-ask-commands " (pr-str glob) ".")
                                                    "In :auto every command is classified (:auto-mode-classify-every-command?).")
                                                  (when whole-request (str " " dirs-hint)))}))]
           (case (resolve-mode (mode ctx))
             :auto-approve nil
             :deny-by-default (refuse "permission mode is :deny-by-default")
             ;; a command classified for no glob is asked about only by the
             ;; classifier, whose explanation says why (byj-ik7a)
             (ask ctx (or whole-request seg-request)
                  refuse
                  "it asks first, and there is no interactive permission channel (headless)"))))
       ;; the paths it names, where the question above did not cover them
       (when-let [p (when-not whole-request (first outside))]
         (let [refuse (fn [reason]
                        (deny-replace {:by "bash-command-gate" :display p :reason reason
                                       :reason-prefix "Path access refused"
                                       :error-prefix "Tool call refused (path)"
                                       :hint dirs-hint}))]
           (case (resolve-mode (mode ctx))
             :auto-approve nil
             :deny-by-default (refuse (str "the command names " p ", outside the allowed directories"))
             (ask ctx path-request
                  refuse
                  (str "the command names " p
                       ", outside the allowed directories, and there is no interactive permission channel")))))))))

;; --- the ask channel --------------------------------------------------------------

(defn grant-for
  "What a `remember` answer writes for this request: `[key value]`, or nil when
  the request is not one a config key can express.

  A file access grants its PARENT DIRECTORY, which is the unit the prompt asks
  about and remembers by — granting the single file would ask again for its
  sibling, which is not what the person answered."
  [{:keys [type pattern display path]}]
  (cond
    ;; a command asked about by :bash-ask-commands: remembered for the session
    ;; only — no config key says "run this without asking" (byj-gly.285.4)
    (= :command type) nil
    (= :file-access type)
    (when-let [d (or (some-> path io/file .getParent) path)]
      [:allowed-dirs d])
    :else
    (when-let [g (or pattern display)]
      [:tool-allow-tools g])))

(defn- ask-description-lines
  "The lines of a permission ask that say what it is about: what runs, its
  effects, its arguments one to a line, and why it is asked (byj-e4fx,
  RFC-012). A terminal's ask puts its menu after them; ACP's
  `session/request_permission` carries them as the tool call's content, the
  client's own buttons being its menu (byj-fyuj).

  An ask the auto-mode classifier made carries its `:explain` (byj-ik7a): its
  question to the person heads the ask, then what the call does and what
  could go wrong, in the person's language, and what runs after them.

  What it is about comes first, where a screen too small for the whole ask
  still shows it (byj-3thn): why it is asked before the arguments, the
  arguments its hold names (`:args-first`, an agent's grant) before the
  rest, and arguments of one line before those of several, an agent's
  instruction or a file's content."
  [{:keys [display args effects type action why explain args-first command]}]
  (let [what (str (when (and (= :file-access type) action) (str (name action) " ")) display)
        {:keys [question reason risk failed?]} explain
        question (some-> question str str/trim not-empty)
        explained (when explain
                    (cond-> []
                      (not (str/blank? reason)) (conj (said (if failed? :ask-unchecked :ask-does) {:reason (str/trim reason)}))
                      (not (str/blank? risk)) (conj (said :ask-risk {:risk (str/trim risk)}))
                      question (conj (said :ask-runs {:what what}))))
        first? (set (map keyword args-first))
        text-of (fn [v] (if (string? v) v (pr-str v)))
        arg-lines (cond
                    (map? args) (vec (for [[k v] (sort-by (fn [[k v]] [(if (first? (keyword k)) 0 1)
                                                                      (if (str/includes? (text-of v) "\n") 1 0)])
                                                          args)]
                                       (said :ask-arg {:name (if (keyword? k) (name k) (str k))
                                                       :value (str/replace (text-of v) "\n" "\n    ")})))
                    (seq args) [(said :ask-arg {:name "args" :value (pr-str args)})])]
    (vec (concat [(or question (said :ask-heading {:what what}))]
                 explained
                 ;; the whole line a yes runs: an ask about a path it names
                 ;; said only the path (byj-1v78.73)
                 (when-not (or (str/blank? (str command)) (str/includes? what (str command)))
                   [(said :ask-command {:command (str/replace (str/trim (str command)) "\n" "\n    ")})])
                 (when (seq effects) [(said :ask-effects {:effects (str/join ", " (map #(if (keyword? %) (name %) (str %)) (sort effects)))})])
                 (when (seq why) [(said :ask-why {:why why})])
                 arg-lines))))

(defn ask-description
  "What a permission request is about, as the text a person is asked over: the
  lines the terminal's ask opens with, without its menu — for a channel with
  buttons of its own, as ACP's `session/request_permission` (byj-fyuj)."
  [req]
  (str/join "\n" (ask-description-lines req)))

(defn loosening-request
  "The request a person's `/config` line that loosens the gate is confirmed
  with before it is written (byj-36u3): `change` is `configbox/change`'s
  answer, `file` the one it would write. Asked every time — a yes covers the
  one write — and it shows what goes out of a list and what comes in, or the
  value before and after."
  [{:keys [key unset? file change timeout-ms]}]
  (let [{:keys [now then removed added]} change
        word #(if (keyword? %) (subs (str %) 1) (str %))
        listed #(str/join ", " (sort (map word %)))
        list? (some? removed)
        any? (and (= :only (get-in config/config-items [key :loosens])) (empty? then))]
    {:type :tool-use :action :call :tool "/config" :pattern "/config" :every-time? true
     :display (str "/config " (when unset? "unset ") (name key))
     :why (said (if any? :why-loosens-any :why-loosens))
     :args (into (array-map)
                 (cond-> []
                   (and list? (seq removed)) (conj [:removed (listed removed)])
                   (and list? (seq added)) (conj [:added (listed added)])
                   (not list?) (conj [:now (word now)] [:then (word then)])
                   file (conj [:file (str file)])))
     :timeout-ms timeout-ms}))

(defn ask-expired-refusal
  "The refusal an ask nobody answered becomes: `:expired`, with the words that
  tell the model no one answered in `seconds` s (byj-e4fx). Every channel that
  can time out answers with it, the TUI's through `asking-permission-fn` and
  ACP's as it is (byj-fyuj)."
  [display seconds]
  {:denied true :expired true
   :reason (said :ask-expired {:display display :seconds seconds})})

(defn- ask-question
  "What `asking-permission-fn` puts to its ask channel (byj-e4fx, RFC-012): what
  runs, its arguments one to a line, why it is asked (`:why`, filled by the gate
  that asks), what each offered answer does — and last the menu, which a
  renderer makes its buttons from. Every word is `prompts/permission.edn`'s.

  A channel that answers with buttons (`dialog?`, the TUI's) is not given the
  letter legend, which says again what its buttons say, only what they do not:
  what always and deny always cover, and what remember writes where (byj-2or8)."
  [{:keys [every-time?] :as req} key can-remember? config dialog?]
  (let [grant (when (and can-remember? (not every-time?)) (grant-for req))
        grant-words (when grant
                      {:grant (str (name (first grant)) " " (pr-str (second grant)))
                       :file (str (configbox/scope-file config :auto))})
        legend (cond
                 (and dialog? every-time?) []
                 dialog? (cond-> [(said :ask-scope {:key key})]
                           grant (conj (said :ask-scope-remember grant-words)))
                 every-time? [(said :ask-yes-every) (said :ask-no)]
                 :else (cond-> [(said :ask-yes) (said :ask-no) (said :ask-always {:key key})]
                         grant (conj (said :ask-remember grant-words))
                         true (conj (said :ask-deny-always {:key key}))))
        menu (if every-time?
               "[y]es / [n]o > "
               (str "[y]es once / [n]o / [a]lways"
                    (when grant " / [r]emember (writes config)")
                    " / [d]eny always > "))]
    (str "\n"
         (str/join "\n" (concat (ask-description-lines req) legend [menu])))))

(defn- ask-expired?
  "Whether an ask channel's answer says no one answered: the bare sentinel
  `:permission/expired`, or `{:permission/expired ms}`, which also carries how
  long the ask waited (byj-jakb)."
  [raw]
  (or (= :permission/expired raw)
      (and (map? raw) (contains? raw :permission/expired))))

(defn- ask-expired-seconds
  "How many seconds an expired ask waited, for the words that say so: what the
  channel reported in its answer, which is the value it really waited on, and
  only for a bare sentinel `:permission-ask-timeout-ms` of `config` (default
  300000). The two can differ for a caller that gives them separately, which is
  why the answer wins (byj-jakb)."
  [raw config]
  (let [waited (when (map? raw) (:permission/expired raw))
        ms (if (and (integer? waited) (pos? waited))
             waited
             (or (:permission-ask-timeout-ms config) 300000))]
    (quot ms 1000)))

(defn asking-permission-fn
  "A `:permission-fn` over a terminal: `ask` is (fn [prompt] line-or-nil) — the
  session's own reader — and answers are remembered for the session, keyed by
  the pattern that matched, as brainyard's TUI does: y/n once, a/d for good.

  With `config`, a fifth answer — `r` — also writes the grant to
  `.brainyard/config.edn`, so the next run does not ask again (`byj-gly.83`).
  Beside a `/config` line the person typed (`configbox/typed-keys`), that write
  is the only route by which a permission key is ever persisted, and a human
  pressing a key in a terminal is the whole of what makes it allowed:
  `config$set` refuses these keys, and no command may ask as a person.

  `say` reports what was written, because a config file changed quietly by
  answering a prompt is the thing worth not doing.

  `nil` (end of input) denies. A channel that can time out answers `:permission/expired`, which refuses and says no one
  answered (byj-e4fx, RFC-012). `byj run`'s terminal is one (byj-hph6): its
  fourth argument `ask-timed`, (fn [prompt ms] line-or-expired), is used in
  place of `ask` when the request carries a positive `:timeout-ms`, and
  Ctrl-C cancels the turn (divergence `permission-prompt-cli`).

  A request with `:every-time?` — a write of the project's profile, an
  install — is asked each time and its answer kept for nothing: the menu is
  yes or no, and any other answer is a no (byj-8b3). An always given once to
  `init$profile` let a later profile through unasked.

  An `ask` whose metadata says `::dialog` answers with buttons of its own (the
  TUI's): its question leaves out the letter legend (`ask-question`, byj-2or8)."
  ([ask] (asking-permission-fn ask nil nil nil))
  ([ask config say] (asking-permission-fn ask config say nil))
  ([ask config say ask-timed]
   (let [remembered (atom {})
         can-remember? (boolean (and config (configbox/scope-file config :auto)))
         key-of (fn [{:keys [display pattern type action path]}]
                  (if (= :file-access type)
                    ;; remembered per parent directory, as brainyard does
                    (str action " " (or (some-> path io/file .getParent) path))
                    (or pattern display)))]
     ;; what it keeps, readable without asking: the gate consults it before
     ;; the auto-mode classifier (`remembered-answer`, byj-w1xl)
     (with-meta
      (fn [{:keys [display pattern args effects type action path every-time? timeout-ms] :as req}]
       (let [key (key-of req)]
         (if-let [r (when-not every-time? (get @remembered key))]
           r
           (let [question (ask-question req key can-remember? config (boolean (::dialog (meta ask))))
                 ;; a channel that can abandon its read (`ask-timed`, (fn [question
                 ;; ms])) is handed the gate's `:timeout-ms`; one that cannot is
                 ;; asked as ever (byj-hph6)
                 raw (if (and ask-timed (integer? timeout-ms) (pos? timeout-ms))
                       (ask-timed question timeout-ms)
                       (ask question))
                 expired? (ask-expired? raw)
                 answer (str/trim (str (when-not expired? raw)))
                 allow {:allowed true}
                 deny {:denied true :reason "denied by user"}
                 note (fn [msg] (when say (say msg)))
                 answer (if (and every-time? (not (#{"y" "yes"} answer))) "n" answer)
                 expired (ask-expired-refusal display (ask-expired-seconds raw config))]
             (if expired?
               (do (note (said :ask-expired-note {:display display
                                                  :seconds (ask-expired-seconds raw config)}))
                   expired)
             (case answer
               ("y" "yes") allow
               ("a" "always") (do (swap! remembered assoc key allow) allow)
               ("r" "remember")
               (do (swap! remembered assoc key allow)
                   (if-let [[k v] (and can-remember? (grant-for req))]
                     (let [r (configbox/grant! config :auto k v (str "granted at the prompt: " key))]
                       (cond
                         (:already? r) (note (str "already in config: " k " " (pr-str v)))
                         (:ok? r) (note (str "saved to " (:path r) " — " (name k) " now " (pr-str (:now r))))
                         :else (note (str "could not save (" (:error r) ") — allowed for this session only"))))
                     (note "nothing to save for this request — allowed for this session only"))
                   allow)
               ("d" "deny") (let [r {:denied true :reason (str "denied for this session (" key ")")}]
                              (swap! remembered assoc key r)
                              r)
               deny))))))
      {::remembered (fn [req] (when-not (:every-time? req) (get @remembered (key-of req))))}))))
