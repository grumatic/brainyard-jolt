;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.agent
  "brainyard's ReAct agent loop on jolt.

  The loop's SHAPE is resources/brainyard/loops/react.edn (a behavior tree as
  data); this namespace provides the behaviour each leaf names — the
  `registry` — and `ask`, which ticks the tree for one question. The LLM step
  is a declarative predictor the tree node names (`:predictor`), defined in
  resources/brainyard/predictors/ and tuned by params files — see
  brainyard.predictor.

  Ported from components/agent/.../common/coact_agent.clj with the code
  channel off (brainyard's `react-agent`). Per-turn state lives in an
  `st-memory` atom with the same key names as the original, and iteration
  history is printed as Clojure data into the `iterations:` input line, as
  the original does."
  (:require [clojure.edn :as edn]
            [brainyard.permission :as permission]
            [brainyard.clock :as clock]
            [brainyard.words :as words]
            [brainyard.stamp :as stamp]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.agents :as agents]
            [brainyard.analytics :as analytics]
            [brainyard.bt :as bt]
            [brainyard.config :as config]
            [brainyard.configbox :as configbox]
            [brainyard.delegation :as delegation]
            [brainyard.context :as context]
            [brainyard.cost :as cost]
            [brainyard.discovery :as discovery]
            [brainyard.eventlog :as eventlog]
            [brainyard.events :as events]
            [brainyard.hookbox :as hookbox]
            [brainyard.history :as history]
            [brainyard.json :as json]
            [brainyard.schema :as schema]
            [brainyard.hooks :as hooks]
            [brainyard.llm :as llm]
            [brainyard.mcp :as mcp]
            [brainyard.memory :as memory]
            [brainyard.store :as store]
            [brainyard.loop-author :as loop-author]
            [brainyard.programs :as programs]
            [brainyard.todo :as todo]
            [brainyard.proposals :as proposals]
            [brainyard.project-loops :as project-loops]
            [brainyard.channel :as channel]
            [brainyard.claude-agent :as claude-agent]
            [brainyard.codex-agent :as codex-agent]
            [brainyard.schedule :as schedule]
            [brainyard.drive :as drive]
            [brainyard.workflow :as workflow]
            [brainyard.init :as init]
            [brainyard.instructions :as instructions]
            [brainyard.skills :as skills]
            [brainyard.teams :as teams]
            [brainyard.share-tools :as share-tools]
            [brainyard.coach :as coach]
            [brainyard.emacs :as emacs]
            [brainyard.terminal :as terminal]
            [brainyard.tool-lisp :as tl]
            [brainyard.tasks :as tasks]
            [brainyard.effect :as fx]
            [ebb.core :as m]
            [brainyard.predictor :as predictor]
            [brainyard.toolbox :as toolbox]
            [brainyard.tools :as tools]
            [brainyard.trajectory :as trajectory]
            [brainyard.trajectory-export :as trajectory-export]))

(defn- local-now
  "Local wall-clock time with offset and weekday. jolt's java.time shim only
  knows UTC, so the OS gives the offset (provenance P-10) — once every few
  minutes, not once a turn (`brainyard.clock`, byj-gly.382)."
  []
  (clock/local-now true))

(def default-config
  "The schema's declared defaults (RFC-013). The keys and their docs live in
  `brainyard.config/config-items`; a run's effective config is that, layered with
  config.edn, the caller's opts and BY_* variables."
  config/defaults)

;; make-ctx hands `ask-task` to the agent roster (RFC-018): an agent tool runs
;; one of these for its child turn.
(declare ask-task)

(defn- load-resource
  "The words at `path` (\"brainyard/prompts/…\"), as the project of the turn
  has them: its `.brainyard/words/` overlay first (byj-8wu)."
  ([path] (load-resource path words/*project-dir*))
  ([path project-dir]
   (words/text (subs path (count "brainyard/")) project-dir)))

(defn working-here
  "brainyard's guidance for a project it set up -- once the
  `<!-- BEGIN BRAINYARD -->` block /init wrote into AGENTS.md, now byj's own
  words (byj-2x32): nil outside a project with `.brainyard/`, and while its
  AGENTS.md still holds that block, which says it already."
  [config]
  (let [dir (or (:project-dir config) (:working-dir config))
        agents (when dir (clojure.java.io/file (str dir) "AGENTS.md"))]
    (when (and dir (.isDirectory (clojure.java.io/file (str dir) ".brainyard"))
               (not (and (.isFile agents) (str/includes? (slurp agents) "<!-- BEGIN BRAINYARD -->"))))
      (str (str/trim (load-resource "brainyard/prompts/working-here.md" dir)) "\n"))))

(defn react-instruction
  "brainyard's react-agent `react-instruction`, its tool-only overlay: the
  `## Instructions` of a turn whose config names no `:agent-instruction` (a
  subagent's persona replaces it, RFC-018). The words are
  `prompts/react-agent-instruction.md`'s (byj-2e8.2), without brainyard's
  \"You are a tool-only ReAct agent\": who the agent is is said once, in
  think-act's instructions (divergence `meta-harness-identity`). Its last
  newline is the file's, not the prompt's. A function, as the project's
  overlay may say it otherwise (byj-8wu)."
  ([] (react-instruction words/*project-dir*))
  ([project-dir]
   (str/trim-newline (load-resource "brainyard/prompts/react-agent-instruction.md" project-dir))))

(defn- notice
  "What the loop tells the model, `prompts/loop-notices.edn`'s notice `k`
  with each `{name}` filled from `m` (byj-2e8.3)."
  ([k] (notice k {}))
  ([k m]
   (reduce-kv (fn [t n v] (str/replace t (str "{" (name n) "}") (str v)))
              (or (get (words/edn-map "prompts/loop-notices.edn") k)
                  (throw (ex-info (str "no loop notice " k " in prompts/loop-notices.edn") {:notice k})))
              m)))

(defn- node-opt
  "The node's opt `k`: a value, or a `:config/…` key read from the run's
  config, as `bt` resolves a composite's; `default` when the node has none —
  a project's copy of a loop from before the opt keeps its behaviour."
  [{:keys [node config]} k default]
  (let [v (get node k)]
    (cond (nil? v) default
          (and (keyword? v) (= "config" (namespace v))) (get config (keyword (name v)) default)
          :else v)))

;; --- helpers -----------------------------------------------------------------

(defn- mem [ctx] @(:st-memory ctx))

(defn- emit!
  "Put an event on the bus (RFC-026). One named door, so the catalogue of what
  the kernel emits can be checked against the source."
  [ctx event data]
  (events/emit! ctx event data))

(defn- queue-notice [m notice]
  (update m :pending-notices (fnil conj []) notice))

(defn- cap [s n]
  (let [s (str s)]
    (if (> (count s) n) (str (subs s 0 n) "…[truncated " (- (count s) n) " chars]") s)))

(defn- result->str [raw]
  (cond (string? raw) raw
        (nil? raw) ""
        :else (pr-str raw)))

;; --- actions -----------------------------------------------------------------

(defn ^{:reads #{} :writes #{:iterations :trajectory-iterations :started-at :task-polls :answer :terminated :terminated-by :iteration-count :tool-calls :goal-achieved :next-user-prompt :suggested-command :last-reasoning :last-channel :last-tool-results :consecutive-llm-failures :no-action-streak :pending-notices :usage :usage-calls :user-context
                   :refinements :answer-checks :answer-refused-by :kept-answer :critique :answer-decision :question-asked}}
  init-action [ctx]
  (swap! (:st-memory ctx) merge
         {:iterations [] :trajectory-iterations []
          :answer "" :terminated false :terminated-by nil :iteration-count 0
          :tool-calls [] :goal-achieved false :next-user-prompt "" :suggested-command ""
          :last-reasoning nil :last-channel nil :last-tool-results []
          :consecutive-llm-failures 0 :no-action-streak 0
          ;; the answer gate's turn state (RFC-003, byj-gly.12). Seeded here so
          ;; a reader does not depend on a branch having run.
          :refinements 0 :critique nil :answer-decision nil
          ;; a project's check counts its refusals apart, and the last answer
          ;; sent back is kept until there is another (byj-5275)
          :answer-checks 0 :answer-refused-by nil :kept-answer nil
          ;; set only when the person accepts a project's proposal to ask
          ;; the question differently (RFC-072, byj-10y)
          :question-asked nil
          ;; polls of a running task, per task, this turn (RFC-019). Reset here
          ;; so the auto-park threshold is per turn, as brainyard's is.
          :task-polls {}
          ;; when this turn began, so the trajectory can say how long it took
          ;; (RFC-025). Set here rather than measured by a caller: `ask` is not
          ;; the only thing that runs a turn.
          :started-at (System/currentTimeMillis)
          :pending-notices [] :usage {:input-tokens 0 :output-tokens 0 :llm-calls 0
                                      :cache-read-tokens 0 :cache-write-tokens 0}})
  (swap! (:st-memory ctx)
         #(assoc % :user-context
                 (str "## Turn\n\n"
                      (when-let [now (local-now)] (str "- Now: " now "\n"))
                      "- Turn: " (or (:turn-number %) 1)
                      ;; a subagent's view of what its caller was doing —
                      ;; after the turn block and before anything else, where
                      ;; brainyard puts it (RFC-018)
                      (when-let [t (history/parent-trail (:parent-trail %) (:config ctx))]
                        (str "\n\n" t))
                      ;; the memories the session found this question is about
                      ;; (byj-gly.335): their keys, in this volatile zone so the
                      ;; cached prefix is untouched
                      (when-let [h (not-empty (:memory-hint %))]
                        (str "\n\n" h))
                      ;; a setting a judge staged after the last turn, named
                      ;; once (byj-kre5.3)
                      (when-let [h (not-empty (:config-hint %))]
                        (str "\n\n" h))
                      ;; what the person is looking at, when the question
                      ;; said @here (byj-gly.453)
                      (when-let [e (not-empty (:editor-context %))]
                        (str "\n\n" e))
                      ;; how to coach, while the session coaches (RFC-067)
                      (when-let [c (not-empty (:coach-context %))]
                        (str "\n\n" c))))))

(defn ^{:reads #{:iteration-count} :writes #{:iteration-count :tool-calls :attempted-tool-calls :last-channel :last-error :last-reasoning :last-tool-results :repaired-iter}}
  inc-iter-action [ctx]
  (swap! (:st-memory ctx)
         #(-> % (update :iteration-count inc)
              (assoc :tool-calls [] :attempted-tool-calls [] :answer "" :last-reasoning nil :last-channel nil
                     :last-tool-results [] :repaired-iter nil :last-error nil)
              (dissoc :bt/error)))
  (emit! ctx :agent.iteration/start {:iteration (:iteration-count (mem ctx))}))

(defn judged-notice
  "What a leader's model is told of the verdicts its judge gave in its
  person's place (`channel/judged-told!`, byj-1z13): one line each, the
  member, the call, what came of it and why — `prompts/loop-notices.edn`."
  [verdicts]
  (notice :judged
          {:lines (str/join "\n"
                            (for [{:keys [member summary verdict reason decision]} verdicts]
                              (notice :judged-line
                                      {:member member :summary summary
                                       :outcome (notice (case verdict
                                                          :allow :judged-allowed
                                                          :block :judged-refused
                                                          (if (= :allow decision) :judged-asked-allowed :judged-asked-refused)))
                                       :reason (if (str/blank? (str reason)) "" (str " — " (str/trim (str reason))))})))}))

(defn- tell-now
  "`m` with `text` where the model reads it in THIS step's prompt: a queued
  notice joins the record of the iteration that queued it, so the model sees
  it a step later — after an answer it may already have given. On a turn's
  first step, in its user-context zone; after, in the notices of the last
  iteration's record, the prompt's and the trajectory's alike (byj-1z13)."
  [m text]
  (let [add (fn [its] (if (seq its)
                        (update (vec its) (dec (count its))
                                #(update % :notices (fn [n] (if (str/blank? (str n)) text (str n "\n\n" text)))))
                        its))]
    (if (seq (:iterations m))
      (-> m (update :iterations add) (update :trajectory-iterations add))
      (update m :user-context #(str % "\n\n" text)))))

(defn ^{:reads #{:iterations :trajectory-iterations :user-context} :writes #{:iterations :pending-notices :trajectory-iterations :user-context}}
  harvest-tasks-action
  "Fold background work back into the turn that started it (RFC-019).

  Two deliveries, as brainyard's: a STILL RUNNING marker in the history is
  rewritten with the result it stood in for, so the model's own record stops
  lying; and anything that finished — or is still going — is queued as a notice
  for this iteration. Without it a detached task is only ever seen by a model
  that remembers to `task$wait`, and the marker's own advice is what it would
  have to remember.

  And what was decided in its place outside the turn: the verdicts its judge
  gave its members' forwarded prompts (`:team-permission-judge?`), each told
  once, as a notice of its own (byj-1z13). The judge runs in the session's
  channel handler, so without this the model reasons on without them and
  tells its person what never happened. A subagent's turn takes none: they
  are its caller's."
  [{:keys [st-memory config] :as ctx}]
  (when-let [vs (and (not (:agent-instance-id config)) (seq (channel/judged-told! config)))]
    (swap! st-memory tell-now (judged-notice vs)))
  (when-let [reg (:task-registry ctx)]
    (when (seq @reg)
      (let [harvest (tasks/harvest! reg (tasks/owner-of config))
            max-chars (:max-output-chars config 16000)]
        (swap! st-memory update :iterations tasks/resolve-markers reg max-chars)
        (when-let [text (tasks/notice harvest max-chars)]
          (swap! st-memory queue-notice text)
          (emit! ctx :agent.tasks/harvested
                 {:completed (mapv :id (:completed harvest))
                  :running (mapv :id (:running harvest))}))))))

(defn- zone-blocks
  "The system-prompt zones a node declares (:zones [...]), in its order, as
  [[title text] ...]. A zone's text comes from st-memory when the loop put it
  there this turn (history-context, user-context), else from the agent's
  stable zones in ctx (agent-core, session-context) — brainyard's :stable-keys."
  [{:keys [node zones] :as ctx}]
  (for [z (:zones node)]
    [(name z) (or (get (mem ctx) z) (get zones z))]))

(defn- node-predictor
  "The predictor a leaf's node names, loaded and compiled."
  [{:keys [node config]}]
  (let [id (or (:predictor node)
               (throw (ex-info (str "node " (:id node) " names no :predictor") {:node node})))]
    (predictor/load-predictor id (:predictor-roots config))))

(def max-usage-calls
  "How many per-call usage records a memory keeps. `/usage` shows the last few
  and the summary is a running total, so the history is a window, not a ledger
  — a long session must not grow a record per call forever."
  200)

(defn current-lm
  "The model a call runs on: the session's, if one has been chosen since it
  started, else the ambient one the run was built with.

  `:lm-box` is an atom a front end owns — `/model` writes it (RFC-004) — and it
  sits between the ambient LM and a node's own `:lm`, so a node that pins a
  model still wins (RFC-005's order). Nothing here decides WHICH model; it
  decides where to look."
  [{:keys [lm lm-box]}]
  (or (some-> lm-box deref) lm))

(defn scoped-lm
  "The registry's `:lm/scoped` (byj-1wp1): the LM a `:scope` whose
  `:lm-from` names a model `label` and an `effort` runs its child on — a
  workflow stage's turn, or its judge, on their role's —
  `llm/asked-lm` on top of the one in force; nil when both are blank, and
  the child runs on what is in force."
  [ctx label effort]
  (when (or (seq (str/trim (str label))) (seq (str/trim (str (some-> effort name)))))
    (llm/asked-lm (current-lm ctx) label effort (or (:env-fn ctx) #(System/getenv %)))))


(defn llm-dir
  "Where a model that runs as a process (`claude -p`) is started: the
  session's project, else its working directory. Inheriting this process's
  cwd had Claude Code's own environment block name the directory brainyard
  was launched from, not the one `-C` named (byj-gly.338)."
  [config]
  (not-empty (str (or (:project-dir config) (:working-dir config)))))

(defn- add-call-usage!
  "Add one model call's tokens and price to st-memory `:usage`, and its record
  to `:usage-calls`. Priced per CALL, not per turn: a node may pin its own
  model and a tier may route to another, so a turn's tokens can belong to two
  price lists (RFC-025). The caller counts the call itself, in `:llm-calls`."
  [st-memory prices lm predictor-id zone-tokens {:keys [usage model provider elapsed-ms]}]
  (let [c (cost/of prices usage (or provider (:provider lm)) (or model (:model lm)))]
    (swap! st-memory update :usage-calls
           (fn [calls]
             (let [calls (conj (vec calls)
                               {:predictor-id predictor-id
                                :model (or model (:model lm))
                                :provider (or provider (:provider lm))
                                :elapsed-ms elapsed-ms
                                :input-tokens (or (:input-tokens usage) 0)
                                :output-tokens (or (:output-tokens usage) 0)
                                :cache-read-tokens (or (get-in usage [:cache :read-tokens]) 0)
                                :cache-write-tokens (or (get-in usage [:cache :write-tokens]) 0)
                                :cost (:total-cost c)
                                :zones zone-tokens})]
               (if (> (count calls) max-usage-calls)
                 (subvec calls (- (count calls) max-usage-calls))
                 calls))))
    ;; each count from zero when nothing seeded it: only :react/init does, and
    ;; a loop of predictor leaves that never runs it died here on (+ nil n)
    ;; after its first call had succeeded (byj-payl.1)
    (swap! st-memory update :usage
           #(-> %
                (update :input-tokens (fnil + 0) (or (:input-tokens usage) 0))
                (update :output-tokens (fnil + 0) (or (:output-tokens usage) 0))
                ;; the cache split, so a turn can be costed and caching can
                ;; be seen working (RFC-015)
                (update :cache-read-tokens (fnil + 0) (or (get-in usage [:cache :read-tokens]) 0))
                (update :cache-write-tokens (fnil + 0) (or (get-in usage [:cache :write-tokens]) 0))
                (cost/add c)))))

(defn- run-counted
  "`predictor/run` for a call made beside the loop's own — the permission
  classifier, a leader's judge and answer — counted in the session's `:usage`
  as the footer counts it, a failed one too (byj-1v78.25)."
  [{:keys [st-memory config lm]} p inputs opts]
  (let [t0 (System/currentTimeMillis)
        count! (fn [result]
                 (when st-memory
                   (swap! st-memory update-in [:usage :llm-calls] (fnil inc 0))
                   (add-call-usage! st-memory (cost/table config) (or (:lm opts) lm) (:predictor/id p) []
                                    (assoc result :elapsed-ms (- (System/currentTimeMillis) t0)))))]
    (try (let [r (predictor/run p inputs opts)]
           (count! r)
           r)
         (catch Throwable e
           (count! (ex-data e))
           (throw e)))))

(defn run-node-predictor
  "Run the node's predictor on inputs, counting the call and its tokens in
  st-memory :usage (a failed call is still a call), and keeping a record of the
  call itself in :usage-calls — what `/usage` prints a table of, and the only
  place the cache split and the prompt's shape survive the turn (RFC-025).
  `records` are the predictor's `:records`: an input that grows by the record."
  [{:keys [st-memory config params on-event] :as ctx} inputs & [records]]
  (let [p (node-predictor ctx)
        lm (current-lm ctx)
        prices (cost/table config)
        zones (vec (zone-blocks ctx))
        ;; where this prompt's tokens went, by zone: the port's answer to
        ;; brainyard's per-call system/signature/user split, in the vocabulary
        ;; the prompt is actually assembled from (RFC-015)
        zone-tokens (mapv (fn [[title text]] [title (context/estimate-tokens text)]) zones)
        add-usage (fn [result] (add-call-usage! st-memory prices lm (:predictor/id p) zone-tokens result))]
    (swap! st-memory update-in [:usage :llm-calls] (fnil inc 0))
    (let [pre {:node-id (get-in ctx [:node :id]) :predictor-id (:predictor/id p) :inputs inputs}
          ;; this call's streamer, replaced when a retry begins again
          fields (atom (llm/field-streamer [:reasoning :answer]))]
      (hooks/fire! ctx :agent.dspy-action/pre pre)
      (try
        (let [t0 (System/currentTimeMillis)
              result (predictor/run p inputs
                                    {:lm lm
                                     ;; each fragment the provider streams, as an
                                     ;; event like any other (RFC-006) — but
                                     ;; labelled with the reply field it belongs
                                     ;; to, because what a provider streams is
                                     ;; JSON and what a viewer shows is prose.
                                     ;; Labelling is all this does: which field
                                     ;; is worth showing, and when, is the
                                     ;; viewer's call (byj-gly.56).
                                     :on-chunk (when on-event
                                                 (fn [text]
                                                   (doseq [part (@fields text)]
                                                     (events/emit! on-event :agent.llm/chunk
                                                                   (assoc part :predictor-id (:predictor/id p))))))
                                     ;; a retry after an attempt that streamed:
                                     ;; that attempt's JSON is read no further —
                                     ;; appended to, it labelled the next
                                     ;; attempt's fragments as the first's —
                                     ;; and a viewer drops what it showed of it
                                     ;; (byj-ti2y) — or the reply, which the
                                     ;; call gives again, begins afresh within
                                     ;; it (byj-6ski): `why` says which
                                     :on-stream-restart (when on-event
                                                          (fn [& [why]]
                                                            (reset! fields (llm/field-streamer [:reasoning :answer]))
                                                            (events/emit! on-event :agent.llm/stream-restarted
                                                                          {:predictor-id (:predictor/id p)
                                                                           :why (or why :retry)})))
                                     ;; a node may pin a model for its own step —
                                     ;; the explicit call site of RFC-005's order
                                     :lm-override (:lm (:node ctx))
                                     :lm-tiers (:agent-lm-tiers config)
                                     :env-fn (:env-fn ctx)
                                     ;; the same zones the record counted, so a
                                     ;; breakdown describes the prompt that was
                                     ;; actually sent rather than a later one
                                     :zones zones
                                     ;; what read-file read this turn and the
                                     ;; prompt held, beside the question (byj-6xl.3)
                                     :images (:turn-images @st-memory)
                                     :records records
                                     :params params
                                     :params-roots (:params-roots config)
                                     ;; where a CLI model runs: the session's
                                     ;; project, not this process's cwd (byj-gly.338)
                                     :dir (llm-dir config)
                                     ;; a :retries attempt's note on the reply before (byj-05ef)
                                     :correction (::correction ctx)
                                     :on-event on-event})]
          (add-usage (assoc result :elapsed-ms (- (System/currentTimeMillis) t0)))
          (hooks/fire! ctx :agent.dspy-action/post
                       (merge pre (select-keys result [:outputs :reasoning :usage])))
          result)
        (catch Throwable e
          (add-usage (ex-data e))
          (when-not (fx/cancelled? e)
            (hooks/fire! ctx :agent.dspy-action/post (assoc pre :error (ex-message e) :usage (:usage (ex-data e)))))
          (throw e))))))

(defn ^{:reads #{:question :iterations} :writes #{:answer :attempted-tool-calls :consecutive-llm-failures :goal-achieved :last-reasoning :suggested-command :tool-calls :usage :usage-calls}}
  think-act-action
  "The LLM step: run the node's predictor (react/think-act in the bundled
  tree) on the question and the printed iteration history, and write its
  outputs into st-memory. Throws on a failed or unusable call, which the
  llm-guard fallback hands to `repair-action` — but for one that failed only
  because it spent its turns calling tools natively (`llm/cli-failure`):
  it is a reply with nothing but those attempts, which
  `recover-native-tool-calls-action` makes the tool calls (byj-776e)."
  [{:keys [st-memory] :as ctx}]
  (let [{:keys [question iterations]} @st-memory
        records (mapv (fn [r] {:iteration (:iteration r) :text (pr-str r)}) (context/model-view iterations))
        {:keys [outputs reasoning attempted-tool-calls]}
        (try (run-node-predictor ctx {:question question
                                      :iterations (str "[" (str/join " " (map :text records)) "]")}
                                 {:iterations records})
             (catch Throwable e
               (let [attempted (:attempted-tool-calls (ex-data e))]
                 (when (empty? attempted) (throw e))
                 {:outputs {:tool-calls [] :answer "" :goal-achieved false :next-user-prompt ""}
                  :attempted-tool-calls attempted})))
        ;; the model writes {name args}; the loop, its hooks and its records
        ;; keep brainyard's :tool-name/:tool-args (divergence
        ;; `a-tool-call-is-name-and-args`)
        outputs (update outputs :tool-calls
                        #(mapv (fn [{:keys [name args]}] {:tool-name name :tool-args (or args {})}) %))]
    (swap! st-memory merge
           (select-keys outputs [:tool-calls :answer :goal-achieved :next-user-prompt :suggested-command])
           {:last-reasoning reasoning :consecutive-llm-failures 0
            :attempted-tool-calls (vec attempted-tool-calls)})
    (emit! ctx :agent.think/reasoning {:reasoning reasoning})))

(declare step-start! step-end!)

(defn ^{:reads #{} :writes #{:usage :usage-calls}}
  predictor-run-action
  "Generic declarative LLM step for any tree:

    [:action {:fn :predictor/run :predictor \"user/summarize\"
              :in  {:text :answer}          ; predictor input ← st-memory key
              :out {:summary :summary}      ; st-memory key ← output (or :reasoning)
              :zones [:agent-core]
              :retries 1}]                  ; asked again when a reply does not fit

  `:retries` (0 unless given): a reply that does not fit the predictor's
  outputs is asked for again that many times, told what it got wrong
  (`prompts/predictor-retry.md`), each attempt a call the turn counts. A loop
  of predictor leaves had failed on one reply outside an enum, where ReAct's
  own step repairs (byj-05ef)."
  [{:keys [st-memory node] :as ctx}]
  (let [m @st-memory
        inputs (into {} (for [[field k] (:in node)
                              :let [v (get m k)]
                              :when (some? v)]
                          [field (if (or (string? v) (number? v)) v (pr-str v))]))
        ;; what the TUI draws as a call, in the turn or a subagent's view
        ;; (byj-gly.299): a workflow's judgements were otherwise invisible
        _ (step-start! ctx node :predictor (:predictor node) inputs)
        retries (max 0 (or (:retries node) 0))
        {:keys [outputs reasoning]}
        (loop [attempt 0 correction nil]
          (let [r (try {:ok (run-node-predictor (cond-> ctx correction (assoc ::correction correction)) inputs)}
                       (catch Throwable t
                         (if (and (= :malformed (:kind (ex-data t))) (< attempt retries))
                           {:again (str/replace (words/text "prompts/predictor-retry.md") "{problems}"
                                                (str/join "; " (:problems (ex-data t))))}
                           (do (step-end! ctx node :predictor (:predictor node) nil (ex-message t))
                               (throw t)))))]
            (if-let [c (:again r)] (recur (inc attempt) (str/trim c)) (:ok r))))
        outputs (assoc outputs :reasoning reasoning)]
    (step-end! ctx node :predictor (:predictor node) outputs nil)
    (swap! st-memory into (for [[k field] (:out node)] [k (get outputs field)]))))

(def ^:private step-chars
  "How much of a workflow step's input, or of what it kept, its line shows."
  120)

(defn- step-text [v]
  (let [s (if (string? v) v (pr-str v))
        line (str/trim (or (first (remove str/blank? (str/split-lines s))) ""))
        more? (or (> (count line) step-chars) (not= (str/trim s) line))]
    (str (subs line 0 (min step-chars (count line))) (when more? "…"))))

(defn- step-args
  "A step's inputs as its call shows them: each one short line — a brief or a
  report would otherwise be the whole screen."
  [args]
  (into (sorted-map) (for [[k v] args
                           ;; an empty input says nothing: `args=""` was noise
                           :when (not (and (string? v) (str/blank? v)))]
                       [k (step-text v)])))

(defn- step-result
  "What a step kept, as its call's result: the keys its node writes (`:out`),
  each short."
  [node result]
  (str/join " · " (for [[k field] (:out node)
                        :let [v (get result field)]
                        :when (and (some? v) (not (and (string? v) (str/blank? v))))]
                    (str (name k) " " (step-text v)))))

(defn- step-start! [ctx node kind name args]
  (emit! ctx :agent.tree/step-start {:node (:id node) :kind kind :name name :args (step-args args)}))

(defn- step-end! [ctx node kind name result error]
  (emit! ctx :agent.tree/step-end (cond-> {:node (:id node) :kind kind :name name
                                           :result (if error (str error) (step-result node result))}
                                    error (assoc :error true))))

(defn account-tool-cost!
  "A tool that spent money outside the turn's own model calls says so with
  `:usage-cost-usd` in its result — claude$await, the delegation's spend
  since it last said (RFC-039) — and the turn's usage counts it, as a
  call's cost is counted (`cost/add`), so a share's cost cap, the eval store
  and the agent page see what the turn cost in all (byj-1wv.17): the
  hosting turn of a delegation carried no usage, and an agent share's cap
  counted its callers' messages at nothing. One that ran turns of
  their own says their calls and tokens too, as `:usage-counts`
  (`cost/tool-spend`, byj-1v78.54). Anything else in a result is not a cost."
  [st-memory result]
  (when (map? result)
    (when-let [counts (not-empty (:usage-counts result))]
      (swap! st-memory update :usage
             #(merge-with + (or % {})
                          (into {} (filter (comp number? val)) (select-keys counts cost/counted)))))
    (when-let [c (:usage-cost-usd result)]
      (when (and (number? c) (pos? c))
        (swap! st-memory update :usage cost/add {:total-cost (double c) :source :tool})))))

(defn note-delegation-session!
  "A tool that drove a Claude Code or Codex session says what it ran on with
  `:delegation-session` `{:model :mode}` in its result — claude$await and
  codex$await, the model that did the work and the permission mode or
  sandbox — and the turn keeps it, newest over older, for its trajectory
  record's `:delegation` (byj-kjs.4): the same worker on another model or
  mode is another worker, measured (RFC-072)."
  [st-memory result]
  (when-let [s (and (map? result) (map? (:delegation-session result)) (:delegation-session result))]
    (let [s (into {} (for [[k v] (select-keys s [:model :mode]) :when (not (str/blank? (str v)))] [k (str v)]))]
      (when (seq s) (swap! st-memory update :delegation-session merge s)))))

(defn ^{:reads #{} :writes #{}}
  tool-run-action
  "Generic tool step for any tree (RFC-022) — what `:predictor/run` is to a
  predictor, this is to a tool:

    [:action {:fn :tool/run :tool \"user/classify\"
              :in  {:text :question}          ; tool arg ← st-memory key
              :out {:severity :severity}      ; st-memory key ← result key
              :on-error :failure}]            ; :failure (default) | :success

  This is the leaf an agent can implement: a Tool Lisp body is data (RFC-010),
  so a workflow gains a step without a rebuild. It runs through `call-tool`, so
  it is gated, arg-checked and hooked exactly as a model's own call is
  (RFC-011, RFC-012) — the tree is not a way around the permission stack.

  Unlike `:predictor/run`, values are passed through as they are: a predictor's
  input becomes prompt text and must be a string, while a tool takes data."
  [{:keys [st-memory tools node] :as ctx}]
  (let [m @st-memory
        tool (get @tools (:tool node))
        args (into {} (for [[arg k] (:in node)
                            :let [v (get m k)]
                            :when (some? v)]
                        [arg v]))]
    (if-not tool
      (do (emit! ctx :agent.tree/tool-missing {:node (:id node) :tool (:tool node)})
          :failure)
      (let [_ (step-start! ctx node :tool (:tool node) args)
            t0 (System/currentTimeMillis)
            result (tools/call-tool tool args ctx)
            t1 (System/currentTimeMillis)
            _ (account-tool-cost! st-memory result)
            _ (note-delegation-session! st-memory result)
            ;; a call can go wrong three ways, and only one of them carries
            ;; :error-message. A gate-blocked call returns {:hook-blocked true}
            ;; with no error at all, and reading that as success would make the
            ;; tree a way PAST the permission stack (RFC-012).
            failed (or (:error-message result) (:error result)
                       (when (:hook-blocked result) (or (:reason result) "blocked")))]
        (step-end! ctx node :tool (:tool node) result failed)
        (swap! st-memory into (for [[k field] (:out node)] [k (get result field)]))
        ;; the call goes in the turn's record as a model's own does: a tree
        ;; that works through commands (agent$init, agent$claude) left an
        ;; answer and no calls, and a judge read an agent that did nothing
        ;; (byj-gly.322). The record only — `:iterations`, what a prompt
        ;; shows the model, is not this leaf's to grow — and the engine's
        ;; (`bt/record-keys`), not the node's contract. It says which node
        ;; made it, and the slot it ran in: a tree's call is not the model's,
        ;; and counted as one it made a simulation's calls rise and a lint
        ;; after every write look like a model repeating itself (byj-8gc)
        (swap! st-memory update :trajectory-iterations
               (fn [its] (conj (vec its)
                               {:iteration (inc (count its)) :channel "tool"
                                :tool-results [(cond-> {:tool-name (:tool node) :tool-args args
                                                        :tool-result (result->str result)
                                                        :tool-error? (boolean failed)
                                                        :node (or (:id node) :tool/run)
                                                        :started-at t0 :elapsed-ms (- t1 t0)}
                                                 (:attached-to ctx) (assoc :slot (:attached-to ctx)))]})))
        (if failed
          (do (emit! ctx :agent.tree/tool-failed {:node (:id node) :tool (:tool node) :error failed})
              (if (= :success (:on-error node)) :success :failure))
          :success)))))

(defn ^{:reads #{} :writes #{}}
  mem-true?-condition
  "Generic condition on the blackboard:

    [:condition {:fn :mem/true? :key :todo-exhausted}]
    [:repeat {:until :mem/true? :key :todo-exhausted} …]

  A tree that composes tools and agents has to branch on what they WROTE, and
  every other condition here names one fixed key. This is the data-parameterized
  one, so a workflow does not need a compiled fn per loop it wants to end."
  [{:keys [node] :as ctx}]
  (boolean (get (mem ctx) (:key node))))

(defn ^{:reads #{} :writes #{}}
  mem-matches?-condition
  "Condition on the TEXT a step left behind:

    [:condition {:fn :mem/match? :key :plan :pattern \"^Saved plan:\"}]

  A workflow that composes AGENTS has to branch on what they answered, and an
  answer is prose — there is no verdict field to read. brainyard's specialists
  answer with stable prefixes for exactly this reason (`Saved plan:`, `Need:`,
  `Refused:`), and its own chain reads them out of dossier frontmatter; here the
  tree reads the answer directly (RFC-023).

  The pattern is the node's, so a tree branches on a contract an agent's
  instruction states, without a fn compiled per contract."
  [{:keys [node] :as ctx}]
  (boolean (re-find (re-pattern (str (:pattern node)))
                    (str (get (mem ctx) (:key node))))))

(defn- operand
  "A `:mem/compare` operand's value: a blackboard key, a path into it (a
  vector, its first a key), or a number as it is; a numeric string counts,
  as a model's \"189000\" does."
  [m x]
  (let [v (cond (keyword? x) (get m x)
                (vector? x) (get-in m x)
                :else x)]
    (cond (number? v) v
          (string? v) (parse-double (str/trim v))
          :else nil)))

(defn ^{:reads #{} :writes #{}}
  mem-compare-condition
  "Compare two numbers on the blackboard:

    [:condition {:fn :mem/compare :a :amount :op :<= :b [:order :amount]}]

  `:a` and `:b` are each a key, a path (a vector) or a number; `:op` one of
  :< :<= :> :>= := :not=. A side that is not a number — absent, prose — fails
  the condition, as a rule that cannot be checked must not pass. A tree had
  no way to say 'the refund is no more than the order', and an invented
  999,999 was recorded against an order of 189,000 (byj-7xir). A rule that
  guards money or a permission still belongs in the tool that acts on it;
  this lets the tree route on it."
  [{:keys [node] :as ctx}]
  (let [m (mem ctx)
        a (operand m (:a node))
        b (operand m (:b node))
        f (get {:< < :<= <= :> > :>= >= := == :not= (complement ==)} (:op node))]
    (boolean (and f a b (f a b)))))

(defn ^{:reads #{} :writes #{}}
  mem-set-action
  "Seed blackboard keys from literals:

    [:action {:fn :mem/set :set {:step \"nothing yet\" :slug :config/todo-slug}}]

  A workflow needs somewhere for a key to come from before the node that fills
  it properly — a `:repeat` body may run zero times, so what it writes is not
  guaranteed afterwards, and `loop-author/check` says so (RFC-022). This is how the
  tree answers that without a compiled fn per loop."
  [{:keys [st-memory node config]}]
  ;; a `:config/…` value resolves from the run's config, as a node opt does
  ;; (`bt/resolve-opt`) — that is how a tree learns something the caller chose,
  ;; such as which checklist to resume (RFC-023)
  (swap! st-memory into (for [[k v] (:set node)]
                          [k (if (and (keyword? v) (= "config" (namespace v)))
                               (get config (keyword (name v)))
                               v)]))
  :success)

(defn- last-iteration?
  "Is this the last iteration the turn has? A refusal clears the answer, so
  one made here would end the turn with none."
  [m config]
  (when-let [n (:max-iterations config)]
    (>= (:iteration-count m 0) n)))

(defn ^{:reads #{:refinements :goal-achieved :iteration-count} :writes #{:answer-decision}}
  answer-decision-action
  "Which way the answer gate goes — brainyard's `capture-answer-meta`:

      :enable-loop-refinements off    → :accept
      round >= :max-loop-refinements  → :accept
      the turn's last iteration       → :accept       (nothing left to refine in)
      fewer iterations than :min-iterations-for-loop-refinements
                                      → :accept       (a short turn; byj-5275)
      goal-achieved false             → :refine-self  (the model said so; no eval call)
      otherwise                       → :needs-eval   (review the turn)

  A refusal clears the answer, so one made on the last iteration would end the
  turn with no answer at all.

  The `:refine-self` branch is the cheap one and the reason the gate is a hybrid rather
  than an evaluation: when the model has already reported it is not done, buying
  a second opinion to hear the same thing is waste."
  [{:keys [st-memory config]}]
  (let [m @st-memory
        budget (if (:enable-loop-refinements config) (:max-loop-refinements config 2) 0)
        ;; brainyard's order exactly. Only a POSITIVE self-report earns an
        ;; evaluation: an omitted `goal-achieved` coerces to false and is
        ;; treated as the model saying it is not done, which is what it is.
        decision (cond
                   (or (last-iteration? m config)
                       (>= (:refinements m 0) budget)
                       (< (:iteration-count m 0) (:min-iterations-for-loop-refinements config 3)))
                   :accept
                   (true? (:goal-achieved m)) :needs-eval
                   :else :refine-self)]
    (swap! st-memory assoc :answer-decision decision)
    :success))

(defn ^{:reads #{:answer-decision} :writes #{}}
  accept-answer?
  "The gate is off, or its budget is spent. A gate that can refuse forever is a
  turn that never answers."
  [ctx]
  (= :accept (:answer-decision (mem ctx))))

(defn ^{:reads #{:answer-decision} :writes #{}}
  refine-self?
  [ctx]
  (= :refine-self (:answer-decision (mem ctx))))

(defn- clip-middle
  "`s` in at most about `n` characters, its head and its tail kept: what ends
  a result is often what it was run for."
  [s n]
  (let [s (str s)
        cut (- (count s) n)]
    (if (pos? cut)
      (let [tail (quot n 3)]
        (str (subs s 0 (- n tail)) "…[" cut " characters cut]…" (subs s (- (count s) tail))))
      s)))

(defn- turn-steps
  "The turn as its reviewer reads it: every iteration's record as the model
  itself reads them — its thought, the calls it made with their arguments,
  what each returned, and the notices it was sent, an earlier refusal among
  them — then the thought it answered with. Past `n` characters every result
  and argument is cut to its head and tail, further and further, so that each
  step stays in view: which calls were made, and in what order, is half of
  what is reviewed."
  [m n]
  (let [records (conj (vec (context/model-view (:iterations m)))
                      {:iteration (:iteration-count m) :channel "answer" :thought (str (:last-reasoning m))})
        cut (fn [limit]
              (pr-str (mapv (fn [r]
                              (cond-> r
                                (seq (:tool-results r))
                                (update :tool-results
                                        (fn [rs] (mapv #(-> %
                                                            (update :result clip-middle limit)
                                                            (update :args (fn [a] (let [s (pr-str a)]
                                                                                    (if (> (count s) limit) (clip-middle s limit) a)))))
                                                       rs)))))
                            records)))]
    (or (some #(let [s (cut %)] (when (<= (count s) n) s)) [n 8000 4000 2000 1000 500 200])
        (clip-middle (cut 200) n))))

(defn- tool-lines
  "The tools the turn could call, a line each: a reviewer that does not know
  them can only guess at the call that was missing."
  [tools]
  (->> (some-> tools deref vals)
       (sort-by :name)
       (map #(str "- " (:name %) ": " (cap (first (str/split-lines (str/trim (str (:description %))))) 100)))
       (str/join "\n")))

(defn ^{:reads #{:answer :question :iterations :iteration-count :last-reasoning :refinements} :writes #{:critique :usage :usage-calls}}
  evaluate-answer-condition
  "Condition `:react/evaluate-answer` — is the turn done, from its question to
  its answer? brainyard's `EvaluateAnswer`, as a declarative predictor, with
  more to judge by (divergence `the-review-covers-the-whole-turn`): not only
  whether the answer invents data no tool returned, but whether it leaves out
  part of the question, whether the reasoning skipped or assumed something,
  and whether a tool call was missing, wrong or its result ignored. A turn
  that called no tool is reviewed too, as that may be what it missed.

  The node says what it works on: `:refuses`, the verdicts that refuse the
  answer with the notice each is told as (brainyard's two when a loop from
  before the opt has none), and `:max-chars`, how much of the turn is shown.

  **Accepts when it cannot judge.** A failed evaluation accepts, and so does
  a verdict it does not know, as brainyard's do: a broken critic must not cost
  a turn its answer. A cancelled turn is no such failure, and stays cancelled."
  [{:keys [st-memory config tools] :as ctx}]
  (let [m @st-memory
        refuses (node-opt ctx :refuses {"HALLUCINATED" :hallucinated "INCOMPLETE" :incomplete})
        {:keys [outputs]}
        (try (run-node-predictor ctx {:question (str (:question m))
                                      :steps (turn-steps m (node-opt ctx :max-chars 48000))
                                      :answer (str (:answer m))
                                      :tools (tool-lines tools)
                                      :eval-context (str (:agent-instruction config))})
             (catch Throwable e
               (when (fx/cancelled? e) (throw e))
               {:outputs {:verdict "COMPLETE"}}))
        verdict (str/upper-case (str (:verdict outputs)))
        refused (get refuses verdict)]
    (when refused
      (swap! st-memory assoc :critique (notice refused {:detail (:detail outputs)})))
    (emit! ctx :agent.answer/evaluated {:verdict verdict :detail (:detail outputs)})
    (not refused)))

(defn ^{:reads #{:answer :critique :next-user-prompt} :writes #{:answer :goal-achieved :critique :ext/critique :refinements :answer-checks :answer-refused-by :kept-answer :pending-notices}}
  refine-action
  "The answer was refused: hand the reason back and let the loop try again.

  Clearing `:answer` is what makes the refusal real — the router is a
  `:fallback` on a non-blank answer, so leaving it would stamp it next pass. The
  reason rides the notice channel, the same one a failed tool call uses, so it
  reaches the next iteration's prompt through machinery that already exists.
  brainyard appends a synthetic `[evaluation]` iteration record for the same
  purpose (divergence `refusal-rides-the-notice-channel`).

  An answer refused by the project's own check, attached to
  `:react/ext-answer-check` (RFC-072), is refused for the reason that check
  left in `:ext/critique`, or for being refused by a check when it left none.
  It is counted in `:answer-checks`, and every other refusal in
  `:refinements`, so neither spends the other's budget (byj-5275).

  The answer refused is kept, with why, in `:kept-answer`: a turn that ends
  with no other still has it to show."
  [{:keys [st-memory] :as ctx}]
  (let [m @st-memory
        self? (= :refine-self (:answer-decision m))
        np (str (:next-user-prompt m))
        ext (:ext/critique m)
        reason (cond
                 (not (str/blank? (str (:critique m)))) (str (:critique m))
                 (not (str/blank? (str ext))) (str ext)
                 (not self?)
                 (notice :refused-by-check)
                 ;; the model said it was not done and named its own next step
                 (not (str/blank? np))
                 (notice :refused-self-next {:next np})
                 :else
                 (notice :refused-self))
        reason (cond-> (str/trim reason) (not (re-find #"[.!?]$" (str/trim reason))) (str "."))]
    (swap! st-memory #(-> %
                          (assoc :kept-answer {:answer (str (:answer m)) :reason reason})
                          (assoc :answer "" :goal-achieved false :critique nil :answer-refused-by nil)
                          (dissoc :ext/critique)
                          (update (if (= :answer-check (:answer-refused-by m)) :answer-checks :refinements)
                                  (fnil inc 0))
                          (queue-notice (notice :answer-refused {:reason reason}))))
    (emit! ctx :agent.answer/refused {:reason reason :self-reported self? :answer (str (:answer m))})
    :success))

(defn ^{:reads #{:answer-checks :iteration-count} :writes #{:answer-refused-by}}
  answer-check-spent?
  "Condition `:react/answer-check-spent?` — has a project's answer check
  (RFC-072) refused `:max-answer-checks` times this turn? Then one that
  fails no longer refuses: the answer is accepted, as the answer gate accepts
  once `:max-loop-refinements` is spent. A check that can refuse forever is a turn
  that never answers. Only its own refusals count: the gate's have
  `:max-loop-refinements`, and counted here they let an answer through that
  the check had never refused before (byj-5275). Nor does it
  refuse on the turn's last iteration, which would leave the turn with no
  answer (byj-wf3c). An answer kept so is one the check refused, and
  `:agent.answer/check-overruled` says it, with the check's reason."
  [{:keys [config] :as ctx}]
  (let [m (mem ctx)
        why (cond (>= (:answer-checks m 0) (:max-answer-checks config 2)) :max-answer-checks
                  (last-iteration? m config) :max-iterations)]
    (if why
      (emit! ctx :agent.answer/check-overruled {:reason (str/trim (str (:ext/critique m))) :why why})
      ;; the refusal that follows is the check's
      (swap! (:st-memory ctx) assoc :answer-refused-by :answer-check))
    (boolean why)))

(defn ^{:reads #{} :writes #{:ext/notices :pending-notices}}
  fold-ext-notices-action
  "Action `:react/fold-ext-notices` — what a project's attachment to
  `:react/ext-after-tools` said, in `:ext/notices`, a string or strings,
  queued for the next iteration's prompt as a failed call's notice is
  (RFC-072). The slot writes its own key and this node decides what it means,
  so an attachment adds to the notices and never replaces them. It reads the
  key without declaring it: an empty slot writes nothing, and nothing is what
  there is to fold."
  [{:keys [st-memory]}]
  (when-let [said (:ext/notices @st-memory)]
    (swap! st-memory (fn [m]
                       (reduce queue-notice (dissoc m :ext/notices)
                               (remove str/blank? (map str (if (sequential? said) said [said])))))))
  :success)

(def ext-context-chars
  "How much of what a project's attachment to `:react/ext-question-check`
  found the turn's prompt carries: a search's hits, not a corpus. It is in
  every call of the turn, so more is paid for on each."
  12000)

(defn ^{:reads #{} :writes #{:ext/context :ext/question :user-context :question :question-asked}}
  fold-ext-question-action
  "Action `:react/fold-ext-question` — what a project's attachment to
  `:react/ext-question-check` left as the turn began (RFC-072, byj-10y):

  - `:ext/context`, a string or strings: put in the turn's user-context zone
    under a heading of its own, for every call of the turn, up to
    `ext-context-chars`.
  - `:ext/question`: the question asked differently. The person is asked
    whether to use it, through the turn's permission channel, every time. Only
    their yes makes it the turn's `:question`, and the one they asked is kept as
    `:question-asked`, which the trajectory records as `:asked`. A subagent's
    question is its caller's to ask, a slash command's is the command's, and
    a run with no person to ask keeps the question as it was.

  The slot writes its own keys and this node decides what they mean: an
  attachment cannot change the question on its own. It reads the keys
  without declaring them, as `:react/fold-ext-notices` does."
  [{:keys [st-memory permission-fn] :as ctx}]
  (let [m @st-memory
        said (:ext/context m)
        context (->> (if (sequential? said) said [said]) (keep #(some-> % str str/trim not-empty)) (str/join "\n\n"))
        asked (str (:question m))
        proposed (some-> (:ext/question m) str str/trim not-empty)]
    (swap! st-memory dissoc :ext/context :ext/question)
    (when-not (str/blank? context)
      (swap! st-memory update :user-context
             #(str % "\n\n## Context this project found for the question\n\n" (cap context ext-context-chars))))
    (when (and proposed (not= proposed (str/trim asked)))
      (let [no (cond
                 ;; a slash command's question is the command's text, its
                 ;; instructions included: a sim's /init, so rewritten,
                 ;; lost "do it through agent$init" (byj-10y)
                 (not (str/blank? (str (:command-input m)))) "the question is a command's"
                 (some? (:parent-trail m)) "a subagent's question is its caller's"
                 (permission/bypass? ctx) "the mode is :bypass, which asks nobody"
                 (nil? permission-fn) "there is no person to ask in this run"
                 :else (let [r (try (permission-fn
                                     ;; no :tool: a front end titles the request by its
                                     ;; :display (ACP's call-title), the proposal itself;
                                     ;; an "always" is remembered by :pattern
                                     {:type :command :pattern "react$question"
                                      :display (str "this project proposes asking instead: " proposed)})
                                    (catch Throwable e {:denied true :reason (ex-message e)}))]
                         (when-not (:allowed r) (or (not-empty (str (:reason r))) "declined"))))]
        (if no
          (emit! ctx :agent.question/kept {:proposed proposed :reason no})
          (do (swap! st-memory assoc :question proposed :question-asked asked)
              (emit! ctx :agent.question/rewritten {:asked asked :question proposed})))))
    :success))

(defn native-tool-call-notice
  "What the model is told when its natively called tools were run from
  `tool-calls` for it (`prompts/loop-notices.edn`)."
  []
  (notice :native-tool-call))

(defn recovered-thought
  "An iteration's thought once its calls are recovered: what the model wrote
  then, believing the CLI's refusal (\"the bash tool is not bound\"), was
  shown to the person before a call that then ran, and stayed in the history
  the model reads (byj-gly.339)."
  []
  (notice :recovered-thought))

(defn unwrapped-args
  "A natively refused call's arguments as the tool takes them: an input that
  is nothing but `:args`, a string of a JSON object — the model wrapping the
  arguments it meant, `{:args \"{\\\"command\\\": \\\"git status\\\"}\"}` — is
  that object, unless the tool itself takes an `args` input (byj-gly.352).
  So is one that also names the tool, `:name \"bash\"` — the whole call
  wrapped, which slipped past the first rule once (byj-gly.395). Anything
  else is as it came."
  [tool args]
  (let [wrapped? (and (map? args) (contains? args :args)
                      (or (= #{:args} (set (keys args)))
                          (and (= #{:args :name} (set (keys args))) (= (str (:name tool)) (str (:name args))))))
        v (when wrapped? (:args args))
        takes-args? (some #(= "args" (name (:name %))) (schema/inputs tool))]
    (if (and (string? v) (not takes-args?))
      (let [parsed (try (json/read-str v) (catch Throwable _ nil))]
        (if (map? parsed) parsed args))
      args)))

(defn ^{:reads #{:tool-calls :attempted-tool-calls} :writes #{:answer :goal-achieved :last-reasoning :pending-notices :tool-calls}}
  recover-native-tool-calls-action
  "The model called tools natively inside the provider's own agent loop, was
  told they do not exist, and replied without them — often answering that the
  task is impossible (provenance P-12). When the reply has no tool calls, the
  attempts naming bound tools become the tool calls and the answer written
  from that false premise is dropped, and so is the reasoning: the
  iteration's thought becomes `recovered-thought`, said in the event so a
  front end replaces what it showed. A reply that already lists tool calls
  recovered on its own; its attempts are ignored. Not in brainyard (divergence
  `native-tool-calls-recovered`).

  Told a tool does not exist, the model goes looking for it — `list-tools`,
  `get-tool-info`, `search` after the refused `agent$init` — and those
  attempts are refused too. They answered nothing it needs once the tool is
  called, so in a batch that holds a call to any other tool, the node's
  `:lookups` are left out; a batch of lookups alone is kept. A call whose
  arguments came wrapped as one JSON string is unwrapped (`unwrapped-args`,
  byj-gly.352)."
  [{:keys [st-memory tools node] :as ctx}]
  (let [{:keys [tool-calls attempted-tool-calls]} @st-memory
        bound (vec (keep (fn [{:keys [tool-name tool-args] :as c}]
                           (when-let [t (get @tools tool-name)]
                             (assoc c :tool-args (unwrapped-args t tool-args))))
                         attempted-tool-calls))
        lookups (set (:lookups node))
        recovered (if (some #(not (lookups (:tool-name %))) bound)
                    (vec (remove #(lookups (:tool-name %)) bound))
                    bound)]
    (when (and (empty? tool-calls) (seq recovered))
      (swap! st-memory #(-> % (assoc :tool-calls recovered :answer "" :goal-achieved false
                                     :last-reasoning (recovered-thought))
                            (queue-notice (native-tool-call-notice))))
      (emit! ctx :agent.tools/recovered {:tool-calls recovered :thought (recovered-thought)
                                         :dropped (vec (for [c bound :when (not (some #{c} recovered))] (:tool-name c)))}))))

(defn ^{:reads #{:tool-calls} :writes #{:pending-notices :tool-calls}}
  strip-unbound-tools-action [{:keys [st-memory tools]}]
  (let [{:keys [tool-calls]} @st-memory
        ;; the registry is live: a user tool defined earlier in this turn is bound
        {bound true unbound false} (group-by #(contains? @tools (:tool-name %)) tool-calls)]
    (when (seq unbound)
      (swap! st-memory #(-> % (assoc :tool-calls (vec bound))
                            (queue-notice (notice :unbound-tool {:tools (str/join ", " (map :tool-name unbound))})))))))

(defn ^{:reads #{:answer} :writes #{}}
  answer-non-blank? [ctx]
  (let [a (:answer (mem ctx))]
    (and (string? a) (not (re-matches #"[\s\"'`]*" a)))))

(defn ^{:reads #{:tool-calls} :writes #{}}
  has-tool-calls? [ctx]
  (boolean (seq (:tool-calls (mem ctx)))))

(defn premature-answer-notice
  "What the model is told when its answer came beside tool calls and was
  discarded (`prompts/loop-notices.edn`)."
  []
  (notice :channel-conflict))

(defn ^{:reads #{:answer :tool-calls} :writes #{:answer :goal-achieved :pending-notices}}
  resolve-channel-conflicts-action [ctx]
  (when (and (answer-non-blank? ctx) (has-tool-calls? ctx))
    (swap! (:st-memory ctx) #(-> % (assoc :answer "" :goal-achieved false)
                                 (queue-notice (premature-answer-notice))))))

(defn ^{:reads #{:answer} :writes #{:last-channel :no-action-streak :terminated :terminated-by}}
  stamp-answer-action [{:keys [st-memory] :as ctx}]
  ;; An abort (llm-error / loop guard) writes its answer then routes through
  ;; here too; keep its reason.
  (swap! st-memory #(assoc % :terminated true
                           :terminated-by (or (:terminated-by %) :answer-channel)
                           :last-channel :answer :no-action-streak 0))
  (emit! ctx :agent.answer/final {:answer (:answer @st-memory)}))

(defn ^{:reads #{:tool-calls :iteration-count} :writes #{:answer :last-channel :last-tool-results :no-action-streak :subagent-calls :terminated :terminated-by :usage}}
  tool-dispatch-action
  "Run the iteration's tool calls. Returns a Task (the tree runs it): brainyard
  moved this `pmap` onto `fx/bounded`, which keeps input order, cancels the
  siblings when one fails, and gives the whole batch one canceller — so a
  cancelled turn stops every running tool. Bound 1 unless :parallel-tools?
  (divergence `parallel-tools-off`)."
  [{:keys [st-memory tools config] :as ctx}]
  (let [batch (vec (take (:max-tool-calls config) (:tool-calls @st-memory)))
        iteration (:iteration-count @st-memory)
        run (fn [{:keys [tool-name tool-args]} raw]
              ;; whether it FAILED, carried rather than re-derived: the result
              ;; becomes a string from here on, and a string cannot tell a
              ;; refusal from a grep that found the word (`byj-gly.87`)
              (cond-> {:tool-name tool-name :tool-args tool-args
                       :tool-result (result->str raw) ::raw raw}
                (tools/failed? raw) (assoc :tool-error? true)
                ;; how a front end shows it: failed too when its own :status
                ;; says so (a bash timeout, a non-zero exit), byj-odtu
                (tools/call-failed? raw) (assoc :call-failed? true)))
        ;; a call that outruns :fast-eval-timeout-ms becomes a background task
        ;; and returns a marker instead of its result (RFC-019); until then the
        ;; wait and the work share a canceller, so a cancelled turn still kills
        ;; it (RFC-009)
        ;; each call knows its place in the batch, so what it prints while it
        ;; runs is drawn under it and not under every call still to finish
        ;; (`:agent.tool/output`, byj-gly.364)
        tasks (vec (map-indexed
                    (fn [i {:keys [tool-name tool-args] :as call}]
                      (m/sp (let [t0 (System/currentTimeMillis)
                                  raw (m/? (tasks/detachable
                                            ctx tool-name
                                            #(tools/call-tool (get @tools tool-name) tool-args (assoc ctx :tool-call-index i))))]
                              (account-tool-cost! st-memory raw)
                              (assoc (run call raw) :started-at t0 :elapsed-ms (- (System/currentTimeMillis) t0)))))
                    batch))
        n (if (:parallel-tools? config) (max 1 (count batch)) 1)]
    (emit! ctx :agent.tools/calls {:tool-calls batch})
    (hooks/fire! ctx :agent.tool-calls/pre {:iteration iteration :calls batch})
    (m/sp
     (let [results (m/? (fx/bounded n tasks))
           blocked (some #(when (true? (:hook-blocked (::raw %))) (::raw %)) results)
           ;; when each began and how long it took is the renderer's to show
           ;; (byj-gly.240) and the trajectory's to keep (byj-53r), never the
           ;; model's: in the results it reads again it would be a number that
           ;; differs on every run of the same work, so `accumulate-action`
           ;; keeps it out of `:iterations`
           timed (mapv #(dissoc % ::raw) results)
           results (mapv #(dissoc % ::raw :started-at :elapsed-ms :call-failed?) results)]
       (swap! st-memory assoc :last-tool-results timed :last-channel :tool :no-action-streak 0)
       (emit! ctx :agent.tools/results {:results timed})
       ;; off the fiber: a user hook body may call a blocking tool (RFC-009)
       (m/? (fx/task-of #(hooks/fire! ctx :agent.tool-calls/post {:iteration iteration :calls batch :results results})))
       ;; a :agent.tool-use/pre hook blocked a call: the turn ends here, with
       ;; the hook's answer (brainyard's coact-tool-dispatch-action)
       (when blocked
         (emit! ctx :agent.tools/blocked (select-keys blocked [:reason :by]))
         (swap! st-memory assoc
                :answer (or (:answer blocked) (str "*(Tool dispatch blocked: " (:reason blocked) ")*"))
                :terminated true :terminated-by :tool-blocked-by-hook))))))

(defn- kept-answer-note
  "The answer that was sent back and never replaced, for the end of a turn
  that stopped without another: what it had, and why it was not taken. No
  action that says it names `:kept-answer` in its `:reads`: a loop with no
  gate never writes it, and has nothing missing."
  [{{:keys [answer reason]} :kept-answer}]
  (when-not (str/blank? (str answer))
    (str "\n\n*(Its last answer, which was sent back: " reason ")*\n\n" answer)))

(defn- abort! [st-memory reason terminated-by]
  (swap! st-memory assoc :answer (str "Agent stopped: " reason (kept-answer-note @st-memory))
         :terminated true :terminated-by terminated-by :last-channel :answer))

(def ^:private stop-reply-chars
  "How much of an unusable reply the turn it stopped shows."
  500)

(defn- unusable-reply
  "What the model said in the reply that stopped the turn, quoted after the
  reason: without it a person could not tell a refusal from a
  misunderstanding or a reply cut short (byj-28ig). nil for a call that
  failed, which has no reply, and for an error that quotes the reply itself
  (`json/parse-json-response`)."
  [{:keys [message data]}]
  (let [reply (str/trim (str (:raw-text data)))]
    (when-not (or (str/blank? reply)
                  (str/includes? (str message) (str "LLM response: " (subs reply 0 (min 100 (count reply))))))
      (str "\n\nThe model's last reply:\n\n> "
           (str/replace (cap reply stop-reply-chars) "\n" "\n> ")))))

(defn ^{:reads #{:iteration-count :repaired-iter :last-reasoning :no-action-streak :consecutive-llm-failures} :writes #{:answer :consecutive-llm-failures :last-channel :last-error :no-action-streak :pending-notices :repaired-iter :terminated :terminated-by}}
  repair-action
  "Two jobs, as in brainyard's coact-repair-action:
   - after an LLM failure (:bt/error set): count it, abort the turn past the
     retry budget, otherwise tell the model what was wrong with its reply;
   - when a valid reply populated no channel: count the no-action streak and
     end the turn past its budget, otherwise nudge.
  Runs at most once per iteration, so the router's none-path does not
  double-count an iteration the llm-guard already repaired.

  How often is the node's (byj-2e8.3): `:max-failures` and `:max-no-action`,
  each a number or a `:config/…` key (react.edn names
  `:max-retries-on-llm-failure` and `:max-retries-on-llm-no-action`), and
  `:notice-kinds`, the failures the model is told about — a reply it can fix,
  where a failed call has nothing to tell it (provenance P-5). A node without
  them reads the config and `[:malformed :empty]`. The words are
  `prompts/loop-notices.edn`'s."
  [{:keys [st-memory config] :as ctx}]
  (let [{:keys [iteration-count repaired-iter] err :bt/error} @st-memory]
    (when-not (= repaired-iter iteration-count)
      (swap! st-memory assoc :repaired-iter iteration-count :last-channel :none)
      (if err
        (let [n (:consecutive-llm-failures (swap! st-memory update :consecutive-llm-failures inc))
              kind (get-in err [:data :kind])]
          (emit! ctx :agent.repair/llm-error (assoc err :attempt n))
          (cond
            (or (get-in err [:data :fatal?])
                (>= n (node-opt ctx :max-failures (:max-retries-on-llm-failure config))))
            (abort! st-memory (str (:message err) (unusable-reply err)) :llm-error)

            ;; The model replied, but unusably: tell it what was wrong.
            (contains? (set (node-opt ctx :notice-kinds [:malformed :empty])) kind)
            (swap! st-memory queue-notice (notice :format-error {:error (:message err)}))

            ;; The call itself failed (network, provider error, refusal): the
            ;; model produced nothing, so there is nothing to tell it. Replaying
            ;; the provider's error text into every later prompt only bloats
            ;; the context — and a refusal's text can trip the same check again
            ;; (provenance P-5).
            :else
            (swap! st-memory assoc :last-channel :llm-error :last-error (:message err))))
        (let [n (:no-action-streak (swap! st-memory update :no-action-streak inc))]
          (emit! ctx :agent.repair/no-action {:streak n})
          (if (>= n (node-opt ctx :max-no-action (:max-retries-on-llm-no-action config)))
            (abort! st-memory (str "no tool call or answer for " n " consecutive iterations."
                                   (when-let [r (:last-reasoning @st-memory)]
                                     (str "\n\nLast reasoning: " r)))
                    :none-channel-loop-guard)
            (swap! st-memory queue-notice (notice :no-action))))))))

(defn- untimed
  "An iteration record without its calls' `:started-at` and `:elapsed-ms`:
  the trajectory keeps them (byj-53r), and what the prompt shows again
  (`:iterations`) does not, a number that differs on every run of the same
  work; nor `:call-failed?`, a front end's (byj-odtu)."
  [record]
  (cond-> record
    (seq (:tool-results record))
    (update :tool-results (fn [rs] (mapv #(dissoc % :started-at :elapsed-ms :call-failed?) rs)))))

(defn ^{:reads #{:iteration-count :last-reasoning :last-channel :last-tool-results :pending-notices :answer :last-error} :writes #{:iterations :pending-notices :trajectory-iterations}}
  accumulate-action
  "Append this iteration's record to :iterations (capped) and the uncapped
  trajectory. Answer and failed-call iterations go to the trajectory only;
  a failed call also leaves pending notices for the next real iteration."
  [{:keys [st-memory config]}]
  (let [{:keys [iteration-count last-reasoning last-channel last-tool-results pending-notices answer
                last-error]} @st-memory
        record (cond-> {:iteration iteration-count
                        :thought (cap last-reasoning (:max-thought-chars config))
                        :channel (name (or last-channel :none))}
                 (= :tool last-channel)
                 ;; past :max-output-chars a result is spilled whole and cut to
                 ;; its head and tail around a pointer to it (RFC-014 tier 0)
                 (assoc :tool-results
                        (vec (map-indexed
                              (fn [j r]
                                (let [{:keys [text spilled]}
                                      (context/cap-result config (:turn-number @st-memory 1) iteration-count
                                                          ;; two calls of one tool in an iteration spill apart
                                                          (cond-> (:tool-name r) (pos? j) (str "-" j))
                                                          (:tool-result r) (:max-output-chars config))]
                                  ;; the whole length too: a later stub says how much
                                  ;; the spill holds, not how much was shown (byj-gly.233)
                                  (let [whole (str (:tool-result r))
                                        ;; one the prompt keeps whole but the record cuts
                                        ;; (trajectory's max-field-chars) is spilled too, so
                                        ;; a client can read the rest once its turn is over
                                        ;; (byj-5bgr); the prompt's text is as it was
                                        kept (when (and (not spilled) (> (count whole) trajectory/max-field-chars))
                                               (context/spill! config (:turn-number @st-memory 1) iteration-count
                                                               (cond-> (:tool-name r) (pos? j) (str "-" j)) whole))]
                                    (cond-> (assoc r :tool-result text)
                                      spilled (assoc :spilled spilled :full-chars (count whole))
                                      kept (assoc :spilled kept)))))
                              last-tool-results)))
                 (= :answer last-channel) (assoc :answer answer)
                 (= :llm-error last-channel) (assoc :error last-error))
        ;; the window: :max-history-iterations, and those the next measurement
        ;; folds into the summary at the head, which stays (byj-jl43)
        keep-n (context/window-cap config)]
    (swap! st-memory
           #(if (= :llm-error last-channel)
              (update % :trajectory-iterations conj record)
              (let [record (cond-> record
                             (seq pending-notices) (assoc :notices (str/join "\n\n" pending-notices)))]
                (cond-> (-> % (update :trajectory-iterations conj record)
                            (assoc :pending-notices []))
                  (not= :answer last-channel)
                  (update :iterations (fn [its] (context/keep-window (conj (vec its) (untimed record)) keep-n)))))))))

(defn ^{:reads #{:started-at} :writes #{}}
  arm-task-notify-action
  "Arm ONE wakeup for the tasks this turn leaves running (RFC-019,
  `byj-gly.47`).

  `harvest-tasks` folds a finished task back in at an iteration boundary, which
  covers everything except the case that matters most: a task that finishes
  after the LAST iteration is never reported at all, because nothing runs
  again. This closes that — the session resumes with a fresh turn when the
  first of them lands.

  One arm per turn, not one per task, and that is the difference from
  brainyard, which arms per task and coalesces at the far end. An injected turn
  is an LLM call nobody asked for; three tasks finishing should not be three of
  them. The rest are folded in by `harvest-tasks` on the turn that wakes
  (divergence `task-notify-arms-once-per-turn`).

  Does nothing where nothing can resume a parked turn: `park!` refuses a
  one-shot run and a subagent, so a turn that cannot be woken is not promised
  it will be.

  Nor where the turn set its own wake signal: a `schedule$watch` set in this
  turn is how it chose to be woken. Armed beside it, the task's wakeup came
  first, and the model waited out the rest in that turn with `task$wait` — the
  waiting the watch was set to avoid — and the watches then brought news it
  already had (byj-gly.332). Said with `:task/auto-arm-skipped`."
  [{:keys [config st-memory] :as ctx}]
  (when (and (not (false? (:task-notify? config)))
             (:wakeups ctx)
             (:task-registry ctx))
    (let [running (remove :quiet? (tasks/running-for-owner (:task-registry ctx) (tasks/owner-of config)))]
      (when (seq running)
        (let [ids (mapv :id running)
              watched (when-let [since (some-> st-memory deref :started-at)]
                        (try (schedule/watches-since (or (:project-dir config) (:working-dir config) ".")
                                                     (some-> (:session-id config) str) since)
                             (catch Throwable _ nil)))]
          (if (seq watched)
            (emit! ctx :task/auto-arm-skipped {:task-ids ids :watches (mapv :id watched)})
            (when (tasks/park! ctx {:task-id (first ids)
                                    :note (str "left running when the turn ended: "
                                               (str/join ", " ids))})
              (emit! ctx :task/auto-armed {:task-ids ids}))))))))

(defn ^{:reads #{:question :trajectory-iterations :answer :terminated-by :usage :started-at} :writes #{}}
  store-trajectory-action
  "Append this turn to the session's trajectory (RFC-025) — brainyard's
  `coact-store-results-action`.

  A tree node rather than a hidden event sink, for the reason brainyard makes
  it one: recording is part of what a turn DOES, so a loop that should not
  record drops this node instead of rebuilding the kernel (RFC-001). It writes
  the UNCAPPED `:trajectory-iterations`, not the `:iterations` the prompt
  sees — the history is capped so the model's context stays affordable, which
  is no reason for the record to forget what happened."
  [{:keys [st-memory config lm] :as ctx}]
  (when-let [f (trajectory/log-file config)]
    (let [{:keys [question question-asked trajectory-iterations answer terminated-by usage started-at injected-by command-input delegation-session
                  verdict goal-achieved check-result]} @st-memory
          rec (trajectory/record
               {:session (:session-id config)
                ;; which turn in a tree of turns this was: a subagent's
                ;; instance id, or the one agent this port runs
                :agent (or (:agent-instance-id config) hookbox/agent-id)
                ;; and, for a subagent's turn, who dispatched it
                :owner (:agent-owner config)
                ;; and which worker it was, with what its caller said of the work (byj-kjs.1)
                :delegation (when-let [d (:agent-delegation config)]
                              (cond-> d
                                (:model delegation-session) (assoc :session-model (:model delegation-session))
                                (:mode delegation-session) (assoc :session-mode (:mode delegation-session))
                                ;; whether it took its work for done (byj-kjs.5): a loop
                                ;; that judges its session leaves its :verdict, the
                                ;; ReAct loop the model's :goal-achieved
                                (and (string? verdict) (not (str/blank? verdict))) (assoc :verdict verdict)
                                ;; and what a check run on the work found (byj-3ob8)
                                (#{"passed" "failed" "refused" "none"} check-result) (assoc :checked check-result)
                                (boolean? goal-achieved) (assoc :goal-achieved goal-achieved)))
                ;; a turn put in the session over its channel (RFC-043), from
                ;; the session's scope
                :injected-by injected-by
                ;; the slash command the question was rephrased from (byj-gly.350)
                :command command-input
                ;; the mode in force: a person's last choice, else the config's (permission/mode)
                :permission-mode (or (some-> (:permission-mode-box ctx) deref) (get config :permission-mode :auto))
                :question question
                ;; what the person asked, when they accepted the project's
                ;; proposal to ask it differently (RFC-072, byj-10y)
                :asked question-asked
                :iterations trajectory-iterations
                :answer answer
                :success (trajectory/succeeded? answer terminated-by)
                :terminated-by terminated-by
                :model (:model lm)
                :provider (:provider lm)
                :usage usage
                :started-at started-at
                :loop-hash (:loop-hash ctx)
                ;; the session's turn, as byj turns list numbers it; a
                ;; subagent's, the one it was dispatched in (byj-pzb)
                :turn (or (:session-turn config) (:turn-number @st-memory))
                ;; the images its question came with, kept beside the
                ;; trajectory to be given back when the session is read
                ;; again — the session's own turn's, not a subagent's (byj-vtzk)
                :images (when-let [imgs (and (not (:agent-owner config)) (seq (:prompt-images @st-memory)))]
                          (trajectory/keep-images! f (or (:session-turn config) (:turn-number @st-memory)) imgs))})]
      (when (trajectory/append! f rec)
        (emit! ctx :agent.trajectory/stored {:path (.getPath f)
                                             :iterations (:total-iterations rec)})))))

(defn ^{:reads #{:terminated} :writes #{}}
  terminated? [ctx] (boolean (:terminated (mem ctx))))

(defn ^{:reads #{} :writes #{}}
  mem-join-action
  "Join what earlier steps wrote into one key:

    [:action {:fn :mem/join :in {:a :answer :b :published} :out {:answer :joined}
              :sep \"\\n\\n\"}]

  The values of `:in`, in the order of its keys' names, blanks left out,
  joined with `:sep` (a blank line by default), are written to every key `:out`
  names. A tree that composes a report from two steps' words needs this, and a
  compiled fn per pair would be the alternative (RFC-039)."
  [{:keys [st-memory node]}]
  (let [m @st-memory
        text (->> (sort-by (comp name key) (:in node))
                  (map #(some-> (get m (val %)) str str/trim))
                  (remove str/blank?)
                  (str/join (or (:sep node) "\n\n")))]
    (swap! st-memory into (for [k (keys (:out node))] [k text]))
    :success))

(defn ^{:reads #{:answer} :writes #{:answer :terminated :terminated-by}}
  loop-fallback-action [{:keys [st-memory]}]
  (when (str/blank? (:answer @st-memory))
    (let [err (:bt/error @st-memory)]
      (swap! st-memory assoc :terminated true :terminated-by :loop-error
             :answer (str "*(Note: Processing encountered an error"
                          (when err (str ": " (:message err))) ". Please try again.)*"
                          (kept-answer-note @st-memory))))))

(defn ^{:reads #{:terminated :iterations} :writes #{:answer :terminated :terminated-by}}
  ensure-answer-action [{:keys [st-memory]}]
  (when-not (:terminated @st-memory)
    (let [progress (->> (:iterations @st-memory)
                        (keep :thought) (remove str/blank?) last)]
      (swap! st-memory assoc
             :answer (str "*(The agent hit its iteration limit without producing a final answer. "
                          "Stopping. Latest progress:)*\n\n```\n"
                          (or progress "(no progress captured)") "\n```"
                          (kept-answer-note @st-memory))
             :terminated true :terminated-by :max-iterations-exhausted
             :goal-achieved false))))

(def registry
  {:react/init #'init-action
   :react/inc-iter #'inc-iter-action
   :react/think-act #'think-act-action
   :react/repair #'repair-action
   :react/recover-native-tool-calls #'recover-native-tool-calls-action
   :react/strip-unbound-tools #'strip-unbound-tools-action
   :react/resolve-channel-conflicts #'resolve-channel-conflicts-action
   :react/answer-non-blank? #'answer-non-blank?
   :react/stamp-answer #'stamp-answer-action
   :react/has-tool-calls? #'has-tool-calls?
   :react/tool-dispatch #'tool-dispatch-action
   :react/harvest-tasks #'harvest-tasks-action
   :react/accumulate #'accumulate-action
   :react/store-trajectory #'store-trajectory-action
   :react/arm-task-notify #'arm-task-notify-action
   :react/terminated? #'terminated?
   :react/loop-fallback #'loop-fallback-action
   :react/ensure-answer #'ensure-answer-action
   :predictor/run #'predictor-run-action
   :lm/scoped #'scoped-lm
   :tool/run #'tool-run-action
   :mem/true? #'mem-true?-condition
   :mem/set #'mem-set-action
   :mem/join #'mem-join-action
   :mem/match? #'mem-matches?-condition
   :mem/compare #'mem-compare-condition
   :react/answer-decision #'answer-decision-action
   :react/accept-answer? #'accept-answer?
   :react/refine-self? #'refine-self?
   :react/evaluate-answer #'evaluate-answer-condition
   :react/refine #'refine-action
   :react/answer-check-spent? #'answer-check-spent?
   :react/fold-ext-notices #'fold-ext-notices-action
   :react/fold-ext-question #'fold-ext-question-action
   :hooks/fire #'hooks/fire-action
   ;; the project's delegations, counted, for the question-check slot (byj-kjs.2)
   :delegation/table #'delegation/table-action
   :context/enforce #'context/enforce-action})

;; --- entry point -------------------------------------------------------------

(defn tree-source
  "Where `resolve-tree` finds the loop `name`, or nil when it is nowhere:
  `{:from :path}`, `:from` being

    :project   the project's own `<project-dir>/.brainyard/loops/<name>.edn`,
               with its `:based-on` — looked for first, for a bare name
               (`react`) and for the bundled resource path
               (`brainyard/loops/react.edn`) alike, so an override of `react`
               reaches the session tree's `:include` too (RFC-071, byj-ng7.1)
    :bundled   byj's own `brainyard/loops/<name>.edn`
    :resource  another classpath resource
    :file      a file

  A bare name — no `/`, no `.` — is a loop's name, as a person names a loop
  and as `loop$status` was asked for one and said it was not found
  (byj-gly.374). No project dir: no project loop."
  [name project-dir]
  (let [bundled (when (re-matches #"[\w-]+" (str name)) (project-loops/bundled-resource name))]
    (if-let [f (project-loops/project-loop-file project-dir name)]
      {:from :project :path (.getPath f)
       :based-on (try (project-loops/tree-based-on (edn/read-string (slurp f))) (catch Throwable _ nil))}
      (cond
        (some-> bundled io/resource) {:from :bundled :path bundled}
        (io/resource (str name)) {:from (if (project-loops/loop-name name) :bundled :resource) :path (str name)}
        (.isFile (io/file (str name))) {:from :file :path (str name)}))))

(defn resolve-tree
  "Tree data for a name, found where `tree-source` says: the project's own loop
  of that name first, then the bundled loop, a classpath resource, a file.
  Only reads — finding a loop never writes one, nor a history line (RFC-071)."
  ([name] (resolve-tree name nil))
  ([name project-dir]
   (if-let [{:keys [from path]} (tree-source name project-dir)]
     (edn/read-string (slurp (if (#{:bundled :resource} from) (io/resource path) path)))
     (throw (ex-info (str "loop tree not found: " name
                          " — name a bundled loop (react, for brainyard/loops/react.edn),"
                          " a resource path, or a file")
                     {:tree name})))))

(def react-loop "brainyard/loops/react.edn")

(defn expand-tree
  "`tree` as it runs for `project-dir`: each `:include` found by
  `resolve-tree` — the project's own loop first — and each slot filled with
  what the project attached to it (RFC-072, `project-loops/attachments`),
  then what the agent at `agent-dir` attached for its own turns
  (byj-payl.14)."
  [tree project-dir & [agent-dir]]
  (bt/expand tree #(resolve-tree % project-dir) (project-loops/with-agent project-dir agent-dir)))

(defn load-tree
  "A loop tree by name, resource or file path (default the ReAct loop), with
  its :include nodes expanded — the tree and every include found by
  `resolve-tree` for `project-dir`, so a project's own loop is in force
  wherever it is named — and its slots filled with the project's
  attachments (`expand-tree`)."
  ([name] (load-tree name nil))
  ([name project-dir & [agent-dir]]
   (expand-tree (resolve-tree (or name react-loop) project-dir) project-dir agent-dir)))

(defn tree-sources
  "Every loop the tree `name` is made of, each with where it was found
  (`tree-source`, plus `:name`): the tree's own first, then each `:include`,
  depth first, once each, then each tree the project attached to a slot in
  them (`{:from :attachment :path :based-on}`). What `--print-tree` says of
  a tree."
  [name project-dir]
  (letfn [(includes [tree]
            (keep #(when (and (vector? %) (= :include (first %))) (:tree (second %)))
                  (tree-seq vector? seq tree)))
          (walk [n seen]
            (if (seen n)
              []
              (into [(assoc (tree-source n project-dir) :name n)]
                    (mapcat #(walk % (conj seen n)))
                    (includes (resolve-tree n project-dir)))))]
    (let [loops (vec (distinct (walk (or name react-loop) #{})))
          expanded (try (bt/expand (resolve-tree (or name react-loop) project-dir) #(resolve-tree % project-dir))
                        (catch Throwable _ nil))
          here (set (keys (project-loops/slots expanded)))]
      (into loops
            (for [[slot names] (project-loops/attached project-dir)
                  :when (here slot)
                  n names
                  :let [f (project-loops/attachment-file project-dir n)]]
              {:name n :from :attachment :path (str ".brainyard/loops/ext/" n ".edn")
               :based-on (assoc (try (project-loops/tree-based-on (edn/read-string (slurp f))) (catch Throwable _ nil))
                                :slot slot)})))))

(defn session-context
  "brainyard's session-context zone: system information, the bound tools,
  instructions and answer format. Leaving zones like this out of the prompt is
  what got the port refused by Opus (provenance P-6)."
  [lm config tools & [skills agent-roster]]
  (str "## System Information\n\n"
       "### Host\n"
       "- OS: " (System/getProperty "os.name") " (" (System/getProperty "os.arch") ")\n"
       (when-let [sh (System/getenv "SHELL")] (str "- Shell: " sh "\n"))
       "\n### Workspace\n"
       "- Working directory: " (.getAbsolutePath (io/file (:working-dir config))) "\n"
       "- Home: " (System/getenv "HOME") "\n"
       "- User: " (System/getProperty "user.name") "\n"
       "\n### LLM\n"
       "- Provider: " (some-> (:provider lm) name) " · Model: " (:model lm) "\n"
       "\n### Runtime\n"
       "- Iteration budget: " (:max-iterations config) " max per turn\n"
       ;; brainyard's session-rows (core/system_info.clj): asked "the
       ;; session-id of this", a model with none of this said it could not
       ;; know. Stable for the session, so above the cache breakpoint.
       "\n### Session\n"
       (let [chain (:agent-chain config)
             depth (:agent-depth config 0)]
         (str "- Agent: " (if (zero? depth) "root (depth 0)" (str (or (last chain) "?") " (depth " depth ")")) "\n"
              (when (pos? depth) (str "- Parent: " (or (last (butlast chain)) "root") "\n"))))
       "- Session: " (or (:session-id config) "<unknown>") "\n"
       "\n## Tools\n\n"
       (load-resource "brainyard/prompts/tool-calls-channel.md" (:project-dir config))
       (when (:tool-discovery? config)
         (load-resource "brainyard/prompts/tool-calls-discovery.md" (:project-dir config)))
       ;; the listing is 56% of the prompt at full specs; one line each with
       ;; `get-tool-info` for the rest is the progressive disclosure skills
       ;; already use (RFC-003). Verbose whenever discovery is off, since then
       ;; there is no way to reach a schema at all.
       (if (and (:compact-agent-tools config) (:tool-discovery? config))
         (let [saved-args? (boolean (:compact-saved-tool-args? config))]
           (str "\n### Agent Tools (bound for THIS turn — `get-tool-info` gives a tool's arguments)\n\n"
                ;; a family a line, past the primitives (byj-gly.188): a
                ;; connected MCP server alone was sixty lines on every call
                (if (:tool-listing-by-family? config true)
                  (discovery/format-tools-by-family tools :saved-args? saved-args?)
                  (tools/format-tools-compact tools :saved-args? saved-args?))
                "\n"))
         (str "\n### Agent Tools (bound for THIS turn — full specs)\n\n"
              (tools/format-tools tools) "\n"))
       (when (:tool-discovery? config)
         (str "\n### Discovery (other registered tools)\n\n"
              (load-resource "brainyard/prompts/tool-discovery.md" (:project-dir config))))
       ;; when a composite can be run at all: a word on it with the command
       ;; unbound would send the model to call what is not there, and the
       ;; heuristics did not say when it pays (byj-gly.242)
       (when (some #(= "tool$run" (:name %)) tools)
         (str "\n### Composing Tools\n\n"
              (load-resource (if (seq (:tool-lisp-extensions config))
                               "brainyard/prompts/tool-composition-extended.md"
                               "brainyard/prompts/tool-composition.md")
                             (:project-dir config)) "\n"
              ;; tier D, where a body is about to be written: said only in
              ;; tool$create's spec, haiku never used it (byj-gly.278)
              (when (some #{:reach "reach"} (:tool-lisp-extensions config))
                (str (load-resource "brainyard/prompts/tool-composition-reach.md" (:project-dir config)) "\n"))
              ;; the tools this project has saved, named where a body is about
              ;; to be written: haiku wrote the body of an accepted tool again
              ;; half the time with the tool listed above (byj-gly.251)
              (when-let [saved (and (:composition-saved-tools? config)
                                    (seq (filter #(= :composite (:kind %)) tools)))]
                (str "\n" (load-resource "brainyard/prompts/tool-composition-saved.md" (:project-dir config)) "\n"
                     (str/join "\n" (for [t saved]
                                       (str "- `" (:name t) "`" (some->> (tools/args-line t) (str " "))
                                            (when-not (str/blank? (str (:description t)))
                                              (str " — " (first (str/split-lines (str (:description t)))))))))
                     "\n"))))
       (when (seq skills)
         (str "\n### Skills\n\n"
              (load-resource "brainyard/prompts/skill-substrate.md" (:project-dir config)) "\n\n"
              ;; one line each: a name and what it is for is what the model
              ;; needs to know something exists and when to reach for it — the
              ;; title, or the description's first sentence where the title
              ;; is only the name (byj-gly.336). Bodies come from
              ;; skills$find / skills$read / calling it (RFC-017). A name is
              ;; listed once, as skills$find answers it: the skill a more
              ;; local one shadows keeps its own id and is found there with
              ;; :also-in. On one machine 11 of the 40 lines were a skill again,
              ;; ~/.claude/skills linking to ~/.agents/skills, and ten skills went
              ;; unnamed, this repository's own beads among them (byj-5yw)
              (let [named (remove :shadowed? skills)
                    cap (:max-listed-skills config 40)]
                (str (str/join "\n" (for [s (take cap named)]
                                      (str "- `" (:id s) "` — " (skills/listing-text s (:skill-line-chars config 80)))))
                     (when (> (count named) cap)
                       (str "\n- …and " (- (count named) cap) " more — `skills$find` searches them all"))))
              "\n"))
       (when (seq agent-roster)
         (str "\n### Agents (delegate a whole task; you get back only its answer)\n\n"
              (load-resource "brainyard/prompts/agent-substrate.md" (:project-dir config)) "\n\n"
              ;; one line each, as skills are: the roster is a menu, and an
              ;; agent's instruction is for the agent, not for its caller. Its
              ;; whole description, though: cut to its opening sentences, sonnet
              ;; looked the agent up before delegating to it (byj-5yw, RFC-018)
              (str/join "\n" (for [a (take (:max-listed-agents config 20) agent-roster)]
                               (str "- `" (agents/tool-id (:name a)) "` — " (agents/describe a))))
              "\n"))
       ;; a subagent's persona replaces the ReAct instruction; the caller's
       ;; loop keeps its own (RFC-018)
       "\n## Instructions\n" (or (not-empty (str (:agent-instruction config))) (react-instruction (:project-dir config))) "\n"
       ;; the project's CLAUDE.md and AGENTS.md, where brainyard puts its
       ;; BRAINYARD.md: after the instruction, session-stable; then the
       ;; person's own (RFC-040)
       (some->> (instructions/section config) (str "\n"))
       ;; what AGENTS.md's brainyard block said, for a project without it (byj-2x32)
       (some->> (working-here config) (str "\n"))
       "\n## Answer Format\n" (load-resource "brainyard/prompts/answer-format.md" (:project-dir config))))

(def classifier-arg-chars
  "How much of each argument the auto-mode classifier is shown: a file's whole
  new content is not what decides whether writing it is safe — where it goes is."
  400)

(def classifier-earlier-requests
  "How many of the person's earlier requests in the session the auto-mode
  classifier is shown, newest kept, each cut to `classifier-arg-chars`."
  5)

(defn- person-words
  "Words `k` of `prompts/permission.edn` (byj-2sk7)."
  [k]
  (or (get (words/edn-map "prompts/permission.edn") k)
      (throw (ex-info (str "no permission words " k) {:words k}))))

(defn- numbered-requests
  "Requests `qs`, the newest `classifier-earlier-requests`, one made again (a
  /loop's) once, where it was last made; a numbered line each cut to `classifier-arg-chars`; or that there are none, as `none` says."
  [qs & [none]]
  (let [qs (->> qs reverse distinct (take classifier-earlier-requests) reverse)]
    (if (seq qs)
      (str/join "\n" (map-indexed (fn [i q] (str (inc i) ". " (if (> (count q) classifier-arg-chars)
                                                                (str (subs q 0 classifier-arg-chars) "…")
                                                                q)))
                                   qs))
      (or none "(none: this is the session's first request)"))))

(defn- persons-request
  "The person's words for what acts in their place (`agents/person-requests-for`,
  byj-2sk7), as a predictor reads them: `[now earlier]`, each a string, or nil
  where there are none."
  [ctx]
  (when-let [{:keys [now earlier]} (agents/person-requests-for ctx)]
    [(or (some-> now str str/trim not-empty) (person-words :not-the-persons-turn))
     (numbered-requests earlier (person-words :no-earlier-of-theirs))]))

(defn- classifier-earlier
  "The person's earlier requests in the session, for the auto-mode classifier
  (byj-3325): the questions of the turn's `:previous-turns`, never their
  answers — the agent's words, which a tool's output may have shaped — nor a
  compacted turn's summary."
  [ctx]
  (numbered-requests (->> (some-> (:st-memory ctx) deref :previous-turns)
                          (remove #(= :compacted (:terminated-by %)))
                          (keep #(some-> (:question %) str str/trim not-empty)))))

(defn- classifier-processes
  "The processes the session's own bash calls left running, for the auto-mode
  classifier (byj-3325): the ctx's `:session-processes` where it gives them (a
  test, the measuring harness), else `tools/left-running` of its session. The
  kernel's record, not anything a tool printed."
  [ctx]
  (let [ps (if (contains? ctx :session-processes)
             (:session-processes ctx)
             (tools/left-running (get-in ctx [:config :session-id])))]
    (if (seq ps)
      (str/join "\n" (for [{:keys [pid command started-by]} ps]
                       (str "pid " pid " " command (when started-by (str "  (started by: " started-by ")")))))
      "(none)")))

(defn- stand-in?
  "Is `lm` a stand-in — the mock, or a CLI a test swapped in? It classifies its
  own session, so no test or offline run reaches a live model through the
  classifier."
  [lm]
  (boolean (or (= :mock (:provider lm)) (:cli-command lm))))

(defn- classifier-lms
  "The models the auto-mode classifier may ask for a session, in order: its
  standard-tier model (`llm/standard-lm`), then its own (byj-2l3b). Only its
  own for a stand-in, and for one marked `:only?`, which no call may leave."
  [{:keys [lm env-fn]} config]
  (if (or (stand-in? lm) (:only? lm))
    [lm]
    (vec (keep identity [(llm/standard-lm lm (:agent-lm-tiers config) (or env-fn #(System/getenv %))) lm]))))

(defn- ask-classifier
  "Run predictor `p` on the first of `lms` that answers: the next is asked when
  one fails, and models that come to the same one — a named
  `:auto-mode-classifier-lm` outranks them all — are asked once. All of it has
  `timeout-ms` (0: no limit), a retry's waits included, after which the call is
  cancelled and its process killed. Throws when none answers, with the models
  asked under `:classifier`, for the prompt to name (byj-2l3b)."
  [ctx p inputs opts lms timeout-ms]
  (let [params (:params (predictor/resolve-params p opts))
        label (fn [lm] (llm/lm-label (predictor/resolve-lm p params (assoc (dissoc opts :on-event) :lm lm))))
        tries (reduce (fn [acc lm] (let [l (label lm)] (if (some #(= l (first %)) acc) acc (conj acc [l lm])))) [] lms)
        asked (atom [])
        fail! (fn [error] (throw (ex-info error {:classifier (str/join ", " @asked)})))
        run (fn []
              (loop [[[l lm] & more] tries, errors []]
                (swap! asked conj l)
                (let [r (try {:ok (run-counted ctx p inputs (assoc opts :lm lm))}
                             (catch Throwable e
                               (if (fx/cancelled? e) (throw e) {:error (or (ex-message e) (str e))})))
                      errors (cond-> errors (:error r) (conj (:error r)))]
                  (cond
                    (:ok r) (:ok r)
                    (seq more) (recur more errors)
                    :else (fail! (str/join "; " (distinct errors)))))))
        r (if (pos? (or timeout-ms 0))
            (fx/run-value!! (fx/timeout (fx/task-of run) timeout-ms ::timeout))
            (run))]
    (if (= ::timeout r)
      (fail! (str/replace (person-words :classifier-no-answer) "{seconds}" (str (quot (+ timeout-ms 999) 1000))))
      r)))

(defn auto-classifier
  "The `:auto-classify` seam the permission gates call in `:auto`
  (`permission/ask`, byj-gly.285.1): `(fn [request ctx])` → `{:verdict
  :allow|:ask|:block :reason :question? :risk?}` — an ask's question to the
  person and its risk, in their language (byj-ik7a) — from the `permission/classify` predictor on
  the session's standard-tier model, else its own (`classifier-lms`), or the one
  `:auto-mode-classifier-lm` names. It is shown the turn's question, the person's
  earlier requests in the session and the processes the session's commands
  left running (byj-3325), the call — the tool, its arguments cut to
  `classifier-arg-chars`, its effects and what the gate would have asked
  about — and the workspace; never a tool's output, or the agent's reasoning
  or answers. A session on a stand-in model — the mock, or a CLI a test
  swapped in (`:cli-command`) — classifies on it, so an offline run or a test
  never reaches a live one. Throws where none answers in
  `:auto-mode-classifier-timeout-ms`; the gate asks the person, as for an ask."
  [config]
  (let [p (delay (predictor/load-predictor "permission/classify" (:predictor-roots config)))
        clip (fn [v] (if (and (string? v) (> (count v) classifier-arg-chars))
                       (str (subs v 0 classifier-arg-chars) "…[" (- (count v) classifier-arg-chars) " more chars]")
                       v))]
    (fn [request ctx]
      ;; no model of its own to ask — a bare ctx, as a test builds — no verdict
      (when-not (:lm ctx)
        (throw (ex-info "no model to classify with" {})))
      ;; the config in force now, over the one it was built with: a session
      ;; lays an edited config over its ctx without building this again
      (let [config (merge config (:config ctx))
            ;; a call the profile holds for the person runs unasked only where
            ;; THEIR words ask for it: a turn they started, their earlier ones,
            ;; what a subagent was handed — never a leader's ask, a stage's
            ;; brief, a wakeup, a routine or a model's task (byj-2sk7)
            held? (some? (:held request))
            theirs (when held? (persons-request ctx))
            question (if held? (first theirs) (str (some-> (:st-memory ctx) deref :question)))
            ;; the command said once: :display and the tool's own argument
            ;; repeat it, and it was sent three times (byj-xve3)
            {:keys [command]} request
            args (cond-> (:args request) (= command (:command (:args request))) (dissoc :command))
            call (pr-str (cond-> (select-keys request [:type :action :tool :display :path :paths :command :effects :held])
                           (and command (= command (:display request))) (dissoc :display)
                           (seq args) (assoc :args (into {} (map (fn [[k v]] [k (clip v)])) args))))
            workspace (str "working directory: " (get-in ctx [:config :working-dir])
                           "\nallowed without asking: "
                           (str/join ", " ((requiring-resolve 'brainyard.permission/allowed-dirs)
                                           ctx (get-in ctx [:config :working-dir] "."))))
            {:keys [outputs]} (if (and held? (nil? theirs))
                                ;; no words of theirs at all: theirs to answer,
                                ;; and no model asked to guess
                                {:outputs {:verdict "ask" :reason (person-words :held-not-requested)}}
                                (ask-classifier ctx @p {:question question
                                                    :earlier (if held? (second theirs) (classifier-earlier ctx))
                                                    :call call :processes (classifier-processes ctx)
                                                    :workspace workspace}
                                                {:lm-override (when-not (stand-in? (:lm ctx))
                                                                (:auto-mode-classifier-lm config))
                                                 :lm-tiers (:agent-lm-tiers config)
                                                 :env-fn (:env-fn ctx)
                                                 :params-roots (:params-roots config)
                                                 :dir (llm-dir config)
                                                 :on-event (:on-event ctx)}
                                                (classifier-lms ctx config)
                                                (:auto-mode-classifier-timeout-ms config 20000)))]
        ;; what an ask puts to the person, where the classifier wrote it (byj-ik7a)
        (cond-> {:verdict (keyword (str/lower-case (str (:verdict outputs))))
                 :reason (str (:reason outputs))}
          (not (str/blank? (str (:question outputs)))) (assoc :question (str/trim (str (:question outputs))))
          (not (str/blank? (str (:risk outputs)))) (assoc :risk (str/trim (str (:risk outputs)))))))))

(defn leader-judge
  "The `:judge-permission` seam a leader's session lends its channel (byj-go3k,
  RFC-032 \"A leader judges its members' prompts\"): `(fn [request {:keys
  [member task]} ctx])` → `{:verdict :allow|:ask|:block :reason :question?
  :risk?}` from the `team/judge-permission` predictor on the leader's own
  model. It is shown what the leader's person asked for — this turn's request
  and the earlier ones, their own words — which member asks, what the leader
  asked that member to do (`channel/asked-of`: an assignment, a stage's
  brief), and the call, its arguments cut to `classifier-arg-chars`; never a
  tool's output or the member's reasoning, where an injected instruction
  would come from. Not judged where the leader has no model (a bare ctx, as a
  test builds): it throws, and the person is asked. Not brainyard's
  (divergence `leader-judges-member-prompts`)."
  [config]
  (let [p (delay (predictor/load-predictor "team/judge-permission" (:predictor-roots config)))
        clip (fn [v] (if (and (string? v) (> (count v) classifier-arg-chars))
                       (str (subs v 0 classifier-arg-chars) "…[" (- (count v) classifier-arg-chars) " more chars]")
                       v))]
    (fn [request {:keys [member task]} ctx]
      (when-not (:lm ctx)
        (throw (ex-info "no model to judge with" {})))
      (let [config (merge config (:config ctx))
            call (pr-str (cond-> (select-keys request [:type :action :tool :display :path :paths :command :effects :why])
                           (:args request) (assoc :args (into {} (map (fn [[k v]] [k (clip v)])) (:args request)))))
            ;; the person's words only: a turn the leader's person started,
            ;; and their earlier ones (byj-2sk7)
            [now before] (or (persons-request ctx)
                             [(person-words :not-the-persons-turn) (person-words :no-earlier-of-theirs)])
            {:keys [outputs]} (run-counted ctx @p {:question now
                                                 :earlier before
                                                 :member (str member)
                                                 :task (or (some-> task str str/trim not-empty)
                                                           "(not known: this session asked it nothing over its channel)")
                                                 :call call}
                                             {:lm (:lm ctx)
                                              :lm-tiers (:agent-lm-tiers config)
                                              :env-fn (:env-fn ctx)
                                              :params-roots (:params-roots config)
                                              :dir (llm-dir config)
                                              :on-event (:on-event ctx)})]
        (cond-> {:verdict (keyword (str/lower-case (str (:verdict outputs))))
                 :reason (str (:reason outputs))}
          (not (str/blank? (str (:question outputs)))) (assoc :question (str/trim (str (:question outputs))))
          (not (str/blank? (str (:risk outputs)))) (assoc :risk (str/trim (str (:risk outputs)))))))))

(defn leader-answer
  "The seam a run's leader lends `workflow$settle` (byj-xxsu, RFC-076 \"The
  leader answers the judge's ask\"): `(fn [{:keys [question stage brief said
  held earlier]} ctx])` → `{:verdict :answer|:ask :answer :reason}` from the
  `workflow/answer-ask` predictor on the session's own model. It is shown what
  the person asked for — this turn's request and the earlier ones, their own
  words, the ones `agents/person-requests-for` handed a subagent first, since
  a `/workflow` run is agent$workflow's (byj-ed7k) — the stage's brief, what
  its turn ended saying (a report, cut to `classifier-arg-chars`), the
  judge's question, what the profile holds for
  the person, and the answers given earlier in the run. Not answered where the
  session has no model: it throws, and the person is asked."
  [config]
  (let [p (delay (predictor/load-predictor "workflow/answer-ask" (:predictor-roots config)))
        clip (fn [v] (let [v (str v)]
                       (if (> (count v) classifier-arg-chars)
                         (str (subs v 0 classifier-arg-chars) "…[" (- (count v) classifier-arg-chars) " more chars]")
                         v)))]
    (fn [{:keys [question brief said held earlier]} ctx]
      (when-not (:lm ctx)
        (throw (ex-info "no model to answer with" {})))
      (let [config (merge config (:config ctx))
            ;; the person's own words: those a subagent was handed — a
            ;; /workflow run is agent$workflow's, whose :question is the task
            ;; the session's model wrote (byj-ed7k) — else this turn's when
            ;; they started it, and their earlier ones (byj-2sk7)
            [now before] (or (persons-request ctx)
                             [(person-words :not-the-persons-turn) (person-words :no-earlier-of-theirs)])
            {:keys [outputs]} (run-counted ctx @p {:question (str question)
                                                 :request (str "This request: " now "\n\nEarlier requests:\n" before)
                                                 :brief (str brief)
                                                 :said (clip said)
                                                 :held (str held)
                                                 :earlier (str earlier)}
                                             {:lm (:lm ctx)
                                              :lm-tiers (:agent-lm-tiers config)
                                              :env-fn (:env-fn ctx)
                                              :params-roots (:params-roots config)
                                              :dir (llm-dir config)
                                              :on-event (:on-event ctx)})]
        {:verdict (keyword (str/lower-case (str/trim (str (:verdict outputs)))))
         :answer (str/trim (str (:answer outputs)))
         :reason (str/trim (str (:reason outputs)))}))))

(defn definitions-stamp
  "What the agents and the project's user tools a ctx is built from look like
  on disk: each file of each agent directory under `agents/roots`, and each
  file of the project's tools directory, as `[path modified length]`. A
  session builds its ctx again at a turn's start when this differs from the
  one it was built with (`session/refresh-definitions!`), as it does when the
  MCP set moves: an agent /agent-author wrote, under its own subagent's ctx,
  was never in the session's (byj-h77v)."
  [config]
  (let [files (fn [^java.io.File d]
                (for [^java.io.File f (sort-by #(.getName ^java.io.File %) (or (.listFiles d) []))
                      :when (.isFile f)]
                  [(.getPath f) (.lastModified f) (.length f)]))]
    (vec (concat (for [{:keys [dir]} (agents/roots config)
                       ^java.io.File d (sort-by #(.getName ^java.io.File %) (or (.listFiles ^java.io.File dir) []))
                       :when (.isDirectory d)
                       row (cons [(.getPath d)] (files d))]
                   row)
                 (let [t (toolbox/tools-dir (:project-dir config))]
                   (when (.isDirectory t) (files t)))))))

(declare make-ctx*)

(defn make-ctx
  "The tick context shared by every loop over one agent: LM, tools, stable
  prompt zones, predictor params, config and the leaf registry. `:st-memory`
  is set by the caller.

  Its project's words are read throughout (`brainyard.words`, byj-8wu): its
  tools and zones are made under `words/*project-dir*`, and the ctx's
  `:bindings` hand the same to every leaf and tool call."
  [opts]
  (let [config (merge default-config (:config opts))
        working-dir (or (config/canonical-dir (:working-dir config)) (:working-dir config))
        project-dir (config/resolve-project-dir working-dir (:project-dir config))]
    ;; and its agent's own words, over the project's (byj-g6eq)
    (binding [words/*project-dir* project-dir
              words/*agent-dir* (:agent-dir config)]
      (let [ctx (make-ctx* opts)]
        (update ctx :bindings assoc
                #'words/*project-dir* (:project-dir (:config ctx))
                #'words/*agent-dir* (:agent-dir (:config ctx)))))))

(defn- make-ctx*
  [{:keys [lm config tools registry zones params on-event permission-fn permission-mode-box allowed-dirs-box subagent-counter subagent-registry subagent-scope task-registry wakeups mcp-clients mcp-box env-fn start-session] extra-hooks :hooks}]
  (let [config (merge default-config config)
        ;; the Tool Lisp this run speaks (byj-gly.258): run-wide, as config is
        _ (tl/set-extensions! (:tool-lisp-extensions config))
        ;; every directory is absolute and canonical from here down: they are
        ;; compared, and they are stored for a later process to restore (RFC-013)
        config (update config :working-dir #(or (config/canonical-dir %) %))
        ;; .brainyard/ belongs to the project, not to wherever the agent was
        ;; started (RFC-013); a caller that passes no config gets the same walk
        config (update config :project-dir #(config/resolve-project-dir (:working-dir config) %))
        ;; one spill directory per run: sessions share a project (RFC-014)
        config (update config :session-id #(or % (context/session-id)))
        config (cond-> config
                 (nil? (:predictor-roots config))
                 (assoc :predictor-roots (predictor/default-roots (:project-dir config) "predictors"))
                 (nil? (:params-roots config))
                 (assoc :params-roots (predictor/default-roots (:project-dir config) "programs")))
        own-tools (mapv #(if (= :primitive (:kind %)) (tools/worded %) %)
                        (cond-> (vec (or tools tools/builtin-tools))
                          (:tool-discovery? config) (into discovery/discovery-tools)))
        ;; the run's MCP servers as they stand NOW (byj-gly.182): a box moves
        ;; while the run goes on, so its tools are added here, per build, and
        ;; never kept in :base-tools — a child adds them again from the box.
        ;; Read ONCE, and the clients, tools, version and servers starting all
        ;; taken from that one reading: read apart, a server that finished
        ;; starting between them left the ctx its tools from before and its
        ;; version from after, so nothing waited for it or built again, and
        ;; the session never had its tools (GitHub #1, provenance P-65)
        box (some-> mcp-box deref)
        mcp-clients (merge mcp-clients (some-> box mcp/box-clients))
        base-tools (into own-tools (some-> box mcp/box-tools))
        reg (toolbox/registry base-tools)
        dir (toolbox/tools-dir (:project-dir config))
        authoring (when (:tool-authoring? config)
                    (cond->> (toolbox/authoring-tools reg dir)
                      (not (:tool-run? config)) (remove #(= "tool$run" (:name %)))))
        _ (swap! reg into (map (juxt :name identity)) authoring)
        ;; the time and fresh ids, which a Tool Lisp body cannot make: before
        ;; the user tools load, so a body that calls them compiles (byj-wxrb)
        stamp-cmds (stamp/commands config)
        _ (swap! reg into (map (juxt :name identity)) stamp-cmds)
        ;; a user tool calling a tool of a server still starting is early, not
        ;; malformed: it waits, and so does a turn's start (byj-gly.300)
        {:keys [skipped waiting]} (when (:user-tools? config)
                                    (toolbox/load-user-tools! reg dir {:pending? (some-> box mcp/starting-tool?)}))
        ;; the agent's own tools, for its turns alone, as user$tool$<agent>$<name>:
        ;; after the project's, which they may call (byj-payl.11)
        own-loaded (when-let [ad (and (:user-tools? config) (:agent-dir config))]
                     (let [d (io/file ad "tools")]
                       (when (.isDirectory d)
                         (binding [toolbox/*id-prefix* (str toolbox/id-prefix (.getName (io/file ad)) "$")]
                           (toolbox/load-user-tools! reg d {:pending? (some-> box mcp/starting-tool?)})))))
        skipped (concat skipped (:skipped own-loaded))
        waiting (concat waiting (:waiting own-loaded))
        _ (when on-event
            (doseq [s skipped] (events/emit! on-event :tools/user-tool-skipped s))
            (doseq [w waiting] (events/emit! on-event :tools/user-tool-waiting w)))
        ;; hooks after tools: a user hook's body is validated against them
        hook-reg (hooks/registry (concat (when (:builtin-hooks? config) hookbox/builtin-hooks) extra-hooks))
        hooks-dir (hookbox/hooks-dir (:project-dir config))
        ;; skills: name and description in the prompt, the body only when called
        {skill-list :skills skill-tools :tools} (when (:skills? config) (skills/skills-and-tools config (fn [q opts] (ask-task q opts))))
        skill-cmds (when (:skills? config)
                     (concat (skills/commands config)
                             ;; the write half (RFC-017)
                             (when (:skill-authoring? config)
                               (skills/authoring-commands config reg (fn [q opts] (ask-task q opts))))))
        _ (swap! reg into (map (juxt :name identity)) (concat skill-tools skill-cmds))
        ;; what self-improvement of every kind proposed, read-only: skills,
        ;; tools and predictor params wait in one place (byj-gly.249.1)
        _ (swap! reg into (map (juxt :name identity)) (proposals/commands config))
        hook-cmds (when (:hook-authoring? config) (hookbox/authoring-tools hook-reg reg hooks-dir))
        _ (swap! reg into (map (juxt :name identity)) hook-cmds)
        {hooks-skipped :skipped} (hookbox/load-user-hooks! hook-reg reg hooks-dir)
        _ (when on-event
            (doseq [s hooks-skipped] (events/emit! on-event :hooks/user-hook-skipped s)))
        ;; the agent roster (RFC-018): each entry is a tool that runs a whole
        ;; child turn. `ask-task` is injected, so brainyard.agents knows nothing
        ;; about the loop it starts
        {agent-roster :agents agent-tools :tools agent-cmds :commands :as loaded}
        (agents/agents-and-tools config (fn [q opts] (ask-task q opts)))
        _ (swap! reg into (map (juxt :name identity)) (concat agent-tools agent-cmds))
        ;; background tasks (RFC-019): the commands, and the auto-detach the
        ;; tool dispatch applies to every call
        task-cmds (when (:tasks? config true) (tasks/commands))
        _ (swap! reg into (map (juxt :name identity)) task-cmds)
;; prompts set to a time (byj-gly.325): they fire as turns of this
        ;; session, so a subagent, whose turn ends first, has none
        schedule-cmds (when (and (:schedule-tools? config true) (not (:agent-instance-id config)))
                        (schedule/commands config))
        _ (swap! reg into (map (juxt :name identity)) schedule-cmds)
        ;; the session channel's senders (RFC-031): other live sessions of this
        ;; project, asked and handed work. Not in a subagent: a child turn asks
        ;; its caller, not a peer
        session-cmds (when (and (:session-tools? config true) (not (:agent-instance-id config)))
                       (channel/commands config {:start-session start-session}))
        _ (swap! reg into (map (juxt :name identity)) session-cmds)
        ;; sharing as /share does it (RFC-043, byj-gly.362.2): a share is the
        ;; session's, so a subagent has none
        share-cmds (when (and (:share-tools? config true) (not (:agent-instance-id config)))
                     (share-tools/commands config))
        _ (swap! reg into (map (juxt :name identity)) share-cmds)
        ;; the Terminal view's programs (byj-gly.417): the session's, as a
        ;; share is, and only where tmux is to run them
        terminal-cmds (when (and (:terminal-tools? config true) (not (:agent-instance-id config))
                                 (terminal/tmux-present?))
                        (terminal/commands config))
        _ (swap! reg into (map (juxt :name identity)) terminal-cmds)
        ;; the Emacs :emacs-server names (RFC-067): the session's, as the
        ;; Terminal view's programs are, and only where emacsclient is
        emacs-cmds (when (and (:emacs-tools? config true) (not (:agent-instance-id config))
                              (emacs/installed?))
                     (emacs/commands config))
        _ (swap! reg into (map (juxt :name identity)) emacs-cmds)
        ;; the coach stance (RFC-067 phase 3): the session's, kept in its
        ;; directory, so a subagent and a session with no id have none
        coach-cmds (when (and (:coach? config true) (not (:agent-instance-id config)) (:session-id config))
                     (coach/commands config))
        _ (swap! reg into (map (juxt :name identity)) coach-cmds)
        ;; a team this session leads (RFC-032): members are live sessions of
        ;; their own. A subagent leads no team, nor does a member (it is
        ;; started with :team-tools? false)
        team-cmds (when (and (:team-tools? config true) (:session-tools? config true)
                             (not (:agent-instance-id config)))
                    (teams/commands config))
        _ (swap! reg into (map (juxt :name identity)) team-cmds)
        ;; durable memory, if this project keeps any (RFC-020): a command, not a
        ;; subsystem, and never injected — the model asks
        memory-cmds (when (:memory? config true) (memory/commands config))
        _ (swap! reg into (map (juxt :name identity)) memory-cmds)
        ;; state a Tool Lisp body keeps between calls, where it has no atoms:
        ;; tier D's, so bound only while that tier is (byj-gly.261)
        store-cmds (when (contains? @tl/extensions :reach) (store/commands config))
        _ (swap! reg into (map (juxt :name identity)) store-cmds)
        ;; what earlier runs of this project did (RFC-026). A command, like
        ;; memory: the log is never injected, the model asks.
        log-cmds (eventlog/commands config)
        _ (swap! reg into (map (juxt :name identity)) log-cmds)
        ;; reading and changing this project's settings (RFC-013). Permission
        ;; keys are not writable from here, whoever asks.
        config-cmds (configbox/commands config)
        _ (swap! reg into (map (juxt :name identity)) config-cmds)
        ;; recorded turns as a dataset (RFC-025), redacted on the way out
        export-cmds (trajectory-export/commands config)
        _ (swap! reg into (map (juxt :name identity)) export-cmds)
        ;; and what those turns say about how the agent is doing (RFC-025)
        analytics-cmds (analytics/commands config)
        _ (swap! reg into (map (juxt :name identity)) analytics-cmds)
        ;; measuring a predictor against a dataset (RFC-021). Accepting a
        ;; proposal is NOT here: it is a CLI action, because a params file
        ;; rewrites every later turn's prompt.
        program-cmds (programs/commands config)
        _ (swap! reg into (map (juxt :name identity)) program-cmds)
        ;; checking a loop before running it (RFC-022)
        loop-cmds (loop-author/commands config)
        _ (swap! reg into (map (juxt :name identity)) loop-cmds)
        ;; work that outlives the turn (RFC-023)
        todo-cmds (todo/commands config)
        _ (swap! reg into (map (juxt :name identity)) todo-cmds)
        ;; driving Claude Code sessions (RFC-039): agent$claude's tree calls
        ;; these, and its own config is what turns them on
        claude-cmds (when (:claude-tools? config) (claude-agent/commands config))
        _ (swap! reg into (map (juxt :name identity)) claude-cmds)
        ;; driving Codex sessions (RFC-049, byj-gly.430.6): agent$codex's config turns them on
        codex-cmds (when (:codex-tools? config) (codex-agent/commands config))
        _ (swap! reg into (map (juxt :name identity)) codex-cmds)
        ;; preparing a project (RFC-040): agent$init's config turns them on
        init-cmds (when (:init-tools? config) (init/commands config))
        _ (swap! reg into (map (juxt :name identity)) init-cmds)
        ;; working a project's goal under its profile (RFC-073): agent$drive's config turns them on
        drive-cmds (when (:drive-tools? config) (drive/commands config))
        _ (swap! reg into (map (juxt :name identity)) drive-cmds)
        ;; keeping and running the project's workflows (RFC-076): agent$workflow's config turns them on
        workloop-cmds (when (:workflow-tools? config)
                        ;; the leader's answer to the judge's ask, lent as a seam (byj-xxsu)
                        (workflow/commands (assoc config :brainyard.workflow/answer-ask (leader-answer config))))
        _ (swap! reg into (map (juxt :name identity)) workloop-cmds)
        ;; changing the profile as the person asks, on their yes (RFC-073, byj-8b3)
        profile-cmds (when (:profile-tools? config true) (init/profile-commands config))
        _ (swap! reg into (map (juxt :name identity)) profile-cmds)
        ;; MCP servers connected by the caller (RFC-024). Their tools arrive in
        ;; `:tools` like any other; this is the discovery command beside them.
        mcp-cmds (mcp/commands config mcp-clients mcp-box)
        _ (swap! reg into (map (juxt :name identity)) mcp-cmds)
        _ (when on-event
            (doseq [s (:shadowed loaded)] (events/emit! on-event :agents/shadowed s))
            (doseq [p (:problems loaded)] (events/emit! on-event :agents/agent-skipped p)))
        ;; visibility LAST, over everything registered: brainyard's
        ;; :tool-use-control, as the two config keys a dispatch narrows a child
        ;; with (RFC-018). A hidden tool is gone from the registry, not merely
        ;; absent from the listing — the model cannot call what it cannot see.
        ;; An MCP server for the agents that name it alone (`:only-named?`,
        ;; RFC-024) narrows even a turn that sets neither key
        ;; what the allow list takes away and nothing hides: a granted user
        ;; tool's body may still call it, for that call only, never the model
        ;; (agents/delegable?, byj-payl.4)
        before-visibility @reg
        _ (when (or (seq (:visible-tools config)) (seq (:hidden-tools config))
                    (some #(or (true? (:only-named? %)) (seq (:hide-tools %))) (vals (:mcp-servers config))))
            (swap! reg #(into {} (filter (fn [[n _]] (agents/visible? config n))) %)))
        delegated (into {} (filter (fn [[n _]] (and (not (contains? @reg n)) (agents/delegable? config n))))
                        before-visibility)
        visible (fn [ts] (filterv #(agents/visible? config (:name %)) ts))
        ;; agents stay OUT of the full-spec listing for the reason skills do
        ;; (RFC-017): the `### Agents` section names each in one line, and an
        ;; agent's own instruction is for the agent, not for its caller
        listed (visible (concat base-tools authoring hook-cmds skill-cmds agent-cmds task-cmds schedule-cmds session-cmds team-cmds memory-cmds
                                log-cmds config-cmds export-cmds analytics-cmds program-cmds loop-cmds todo-cmds stamp-cmds claude-cmds codex-cmds mcp-cmds share-cmds profile-cmds
                                (sort-by :name (filter #(= :composite (:kind %)) (vals @reg)))))
        agent-roster (filterv #(agents/visible? config (agents/tool-id (:name %))) agent-roster)
        skill-list (filterv #(agents/visible? config (:id %)) skill-list)]
    {:config config
     :lm lm
     :registry (merge brainyard.agent/registry registry)
     ;; what a granted user tool's own body may call though the model may not:
     ;; the tools the allow list took away and nothing hides (byj-payl.4)
     :delegated-tools delegated
     ;; the primitives, kept so a subagent inherits the same palette its caller
     ;; had, narrowed by its own globs (RFC-018). MCP tools are NOT among them:
     ;; they come from the run's box, as it stands when a ctx is built (RFC-024).
     :base-tools own-tools
     ;; the caller's own hook entries, kept so a ctx built again from config
     ;; (a config edit, an MCP change) still has them (byj-g5n.2)
     :extra-hooks (vec extra-hooks)
     ;; the run's live MCP set; a session builds again when its version moves
     :mcp-box mcp-box
     :mcp-version (:version box)
     ;; the agents and user tools on disk it was built from; a session builds
     ;; again when they move (byj-h77v)
     :definitions-stamp (definitions-stamp config)
     ;; the servers still starting that a user tool waits for (byj-gly.300),
     ;; and those whose tools an agent's own tool list names: a built
     ;; agent's first turn went on without its GitHub tools (byj-1wv.115.46)
     :mcp-waiting (not-empty (into (into (sorted-set) (comp (mapcat :waits-for) (keep mcp/server-of)) waiting)
                                   (some->> box :starting seq (mcp/named-servers (:visible-tools config)))))
     ;; the servers themselves, so a child can ask what is connected
     :mcp-clients mcp-clients
     ;; one budget, and one instance registry, for the whole tree of turns
     ;; under this one (RFC-018)
     :subagent-counter (or subagent-counter (atom 0))
     :subagent-registry (or subagent-registry (atom {}))
     ;; how long an instance in that registry lasts: a session owns one across
     ;; its turns, a one-shot `ask` drops it with the ctx (RFC-018)
     :subagent-scope (or subagent-scope :turn)
     ;; what this session has running in the background (RFC-019)
     :task-registry (or task-registry (tasks/registry))
     ;; turns parked on a task, waiting for it to finish. Only a session has
     ;; one: a one-shot run has no later turn to resume into
     :wakeups wakeups
     ;; a front end's way to start another session beside this one, with a
     ;; first question (byj-gly.386): what session$start calls; nil where the
     ;; front end runs one session only
     :start-session start-session
     ;; the live tool registry (brainyard.toolbox): user tools defined during a
     ;; turn are callable at once; the listing below is fixed per turn
     :tools reg
     ;; the hook registry (brainyard.hooks), fired by tree nodes and the kernel
     :hooks hook-reg
     ;; the ask channel of the permission gate (RFC-012); nil is headless
     :permission-fn permission-fn
     ;; what :auto decides with, where a gate would ask (byj-gly.285.1)
     :auto-classify (auto-classifier config)
     ;; its allows and blocks, remembered for the ctx's life — a session's —
     ;; keyed by `permission/verdict-key` (byj-gly.285.2)
     :classifier-verdicts (atom {})
     ;; the tools of an agent's own tool$test ran, `{[agent tool] text}` as
     ;; each was tried, for the ctx's life: what meta-agent$validate says a
     ;; loop calls untried (byj-i0t8)
     :tool-tries (atom {})
     ;; the mode a person chose in the front end, over the config's; nil when
     ;; nobody can choose (`permission/mode`)
     :permission-mode-box permission-mode-box
     ;; directories a person added for the session with /allow-path, which the
     ;; path gate reads beside :allowed-dirs (byj-gly.145); nil in a bare run
     :allowed-dirs-box allowed-dirs-box
     ;; how a NAME becomes a value in THIS run's environment, `.env` included
     ;; (RFC-013). Credentials are resolved through it rather than through the
     ;; bare process environment: a tier, a predictor's `:lm` and an agent on
     ;; another provider all need a key the CLI may only have found in a file
     ;; (`byj-gly.91`).
     :env-fn (or env-fn #(System/getenv %))
     :zones (merge {:agent-core (load-resource "brainyard/prompts/agent-core.md" (:project-dir config))
                    :session-context (session-context lm config listed skill-list agent-roster)}
                   zones)
     :params params
     :on-event on-event}))

(defn- with-loop-hash
  "`ctx` knowing the hash of the tree it runs, as it ran — expanded —, which
  every turn's record carries (`:loop {:hash}`, RFC-025): so a harness that
  ran a loop of its choosing can say which loop each turn ran (RFC-071
  \"Promotion\", byj-ng7.19). `byj loops check --json` gives the same hash of
  a loop file, as `:expanded-hash`."
  [ctx tree]
  (assoc ctx :loop-hash (loop-author/tree-hash tree)))

(defn run-tree!
  "Validate tree against ctx's registry, then tick it."
  [ctx tree]
  (when-let [problem (bt/validate tree (:registry ctx))]
    (throw (ex-info (str "invalid loop tree: " problem) {})))
  (bt/tick (with-loop-hash ctx tree) tree))

(defn turn-result
  "The public shape of one finished ReAct turn's memory."
  [m]
  {:answer (:answer m)
   :terminated-by (:terminated-by m)
   :goal-achieved (:goal-achieved m)
   ;; in a turn a slash command became, its subagent's suggestion — what
   ;; the command itself advises next — over the model's own (byj-gly.350)
   :next-user-prompt (or (not-empty (str (:command-suggestion m))) (:next-user-prompt m))
   :iterations (:iteration-count m)
   :trajectory (:trajectory-iterations m)
   :usage (:usage m)})

(defn answered?
  "Did a turn answer — what `byj ask` exits 0 for? A loop that says how its
  turn ended (`:terminated-by`, as ReAct's leaves do) answered only through
  the answer channel: a turn stopped by the iteration cap or a hook did not.
  A loop that never says — an agent's own loop of predictor and tool leaves
  — answered when its tree succeeded with an answer that is not blank. It
  had exited 1 on every answer, `\"result\":\"success\"` beside it, unless it
  ended in `:react/stamp-answer` (byj-payl.2)."
  [{:keys [terminated-by result answer error]}]
  (boolean
   (and (not error)
        (if terminated-by
          (= :answer-channel terminated-by)
          (and (= :success result) (not (str/blank? (str answer))))))))

(defn- note-failure!
  "Keep the last step of THIS turn that failed, from its events: a leaf that
  threw (`:bt.node/error`) or a tree step that ended in error (a tool leaf
  whose call failed, a predictor whose reply did not fit). A dispatched
  agent's own steps arrive tagged with its `:subagent-id` and are its turn's,
  not this one's (byj-payl.5)."
  [failure e d]
  (when (and (map? d) (not (:subagent-id d)))
    (case e
      :bt.node/error (reset! failure {:node (:node d) :message (str (:message d))})
      :agent.tree/step-end (when (:error d) (reset! failure {:node (:node d) :message (str (:result d))}))
      nil)))

(defn ask-task
  "One agent turn as a Task (brainyard `run-bt-task`): cancelling it stops the
  tree structurally — the in-flight LLM call or tool is interrupted and its
  subprocesses killed. Settles with the same map `ask` returns; takes the same
  opts."
  [question {:keys [tree history-context parent-trail person-words person-requests inputs] :as opts}]
  (let [st-memory (atom (cond-> (merge (into {} (filter (comp keyword? key)) inputs) {:question question})
                          history-context (assoc :history-context history-context)
                          (seq parent-trail) (assoc :parent-trail (vec parent-trail))
                          ;; the person's own line, for the agent their
                          ;; command stands for (agents/person-words-for)
                          (not (str/blank? (str person-words))) (assoc :person-words (str person-words))
                          ;; the person's requests, for a child acting in their
                          ;; place (agents/person-requests-for, byj-ed7k)
                          (map? person-requests) (assoc :person-requests person-requests)))
        ;; where and why a failed turn failed, for its result: otherwise only
        ;; the event log said, and a caller had to know to read it
        failure (atom nil)
        opts (update opts :on-event (fn [f] (fn [e d] (note-failure! failure e d) (when f (f e d)))))
        ctx (assoc (make-ctx opts) :st-memory st-memory)
        ;; the agent's own slot attachments too, for its turns (byj-payl.14)
        tree (or tree (load-tree nil (:project-dir (:config ctx)) (:agent-dir (:config ctx))))
        ctx (with-loop-hash ctx tree)]
    ;; the words the turn is given, where a project changed them (byj-8wu):
    ;; in its record, so its raw trace says what the model was told; and
    ;; what changes nothing — a path or key with no bundled counterpart — as
    ;; a problem, since otherwise it is silently not there
    (when-let [ov (seq (words/overlays (:project-dir (:config ctx))))]
      (when-let [read (seq (remove :problem ov))]
        (emit! ctx :agent.words/overlaid {:overlays (vec read)}))
      (doseq [{:keys [path problem]} (filter :problem ov)]
        (emit! ctx :agent.words/not-read {:path path :problem problem}))
      (doseq [{:keys [path unknown-keys]} (filter :unknown-keys ov)]
        (emit! ctx :agent.words/not-read {:path path :problem (str "changes nothing, no word the bundled file has: " (str/join ", " (map pr-str unknown-keys)))})))
    (when-let [problem (bt/validate tree (:registry ctx))]
      (throw (ex-info (str "invalid loop tree: " problem) {})))
    (m/sp
     (let [status (m/? (bt/tick-task ctx tree))]
       (cond-> (assoc (turn-result @st-memory) :result status)
         ;; the last step that failed, when the turn did: a step that failed
         ;; and was routed around is no reason (byj-payl.5)
         (and (= :failure status) @failure) (assoc :failure @failure))))))

(defn ask
  "Run one agent turn.

  opts:
    :lm        LM config (see brainyard.llm)      — required
    :config    overrides of `default-config`
    :tools     tool maps (default brainyard.tools/builtin-tools)
    :tree      behavior tree data (default the bundled loops/react.edn)
    :registry  extra/overriding leaf fns
    :zones     {zone-keyword text} extra/overriding system-prompt zones
    :params    {predictor-id params} — the dynamic params layer
    :history-context  prior-conversation text for the system prompt
    :on-event  (fn [event data]) trace hook

  Returns {:answer :result :terminated-by :goal-achieved :next-user-prompt
           :iterations :trajectory :usage}, and for a turn whose tree failed
  `:failure {:node :message}`: the last of its own steps that failed."
  [question opts]
  (if (:task-registry opts)
    ;; the caller owns the registry — a session's tasks outlive its turns
    (fx/run-value!! (ask-task question opts))
    ;; a one-shot question owns whatever it detached, and nothing may outlive
    ;; it: there is no session left to cancel it, and no shutdown hook (RFC-019)
    (let [reg (tasks/registry)]
      (try (fx/run-value!! (ask-task question (assoc opts :task-registry reg)))
           (finally (tasks/cancel-all! reg))))))
