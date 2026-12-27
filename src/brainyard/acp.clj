;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.acp
  "`byj acp`: byj as an Agent Client Protocol v1 agent on its own stdio
  (RFC-053, byj-g5n.4) — the front end an application's SDK and an ACP editor
  both drive. JSON-RPC 2.0, one object per line. A thin front end over
  `brainyard.sdk`: it turns requests into its calls and the session's events
  into `session/update`s, and nothing here decides what the agent does.

  The wire, as `dev/brainyard/dev/sdk_stdio_spike.clj` measured it: fd 0 read
  through libc `read(2)` on the blocking pool, `read` returning 0 the end of
  input — the client gone, so every session closes and the process exits. The
  protocol is written to a private copy of fd 1, and fd 1 itself is pointed at
  stderr (`dup2`), so a line anything else prints — a library, a child
  process, which inherits fd 1 — can never reach the protocol stream.

  brainyard has ACP as a client of other agents (`components/acp`); none of
  its code is an agent, so the server side here is the port's own (divergence
  `an-agent-sdk`)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.changes :as changes]
            [brainyard.channel :as channel]
            [brainyard.config :as config]
            [brainyard.context :as context]
            [brainyard.delegates :as delegates]
            [brainyard.effect :as fx]
            [brainyard.session-history :as session-history]
            [brainyard.trajectory :as trajectory]
            [brainyard.hooks :as hooks]
            [brainyard.json :as json]
            [brainyard.llm :as llm]
            [brainyard.permission :as permission]
            [brainyard.env-files :as env-files]
            [brainyard.persist :as persist]
            [brainyard.schema :as schema]
            [brainyard.sdk :as sdk]
            [brainyard.teams :as teams]
            [brainyard.tools :as tools]
            [brainyard.version :as version]
            [brainyard.workflow :as workflow]
            [jolt.ffi :as ffi]))

(def protocol-version
  "ACP's: v1 is stable; v2 is labelled draft (2026-10) and not spoken."
  1)

(def extensions
  "byj's extensions (RFC-053 'byj's extensions'), advertised at `initialize`
  and used only with a client that asked for them there."
  ["tools" "hooks" "events" "predict" "live" "turns" "share" "history" "undelete" "env" "team" "output" "rename" "close"])

(def default-hook-timeout-ms
  "How long a client's hook is waited for before its entry's failure rule
  applies: the hook fails open unless it said `failClosed`."
  30000)

(def extensions-version
  "byj's extensions' own version (`_meta.brainyard.protocol`), bumped when an
  extension's shape changes; a key added is not a change (RFC-053)."
  1)

;; --- JSON-RPC over two line fns ----------------------------------------------------

(defn- rpc-error [code message & [data]]
  (ex-info message {::code code ::data data}))

(defn connection
  "A JSON-RPC connection writing each message with `send-line!` (a fn of one
  JSON string). Feed it the lines read with `receive!`. `handlers` maps a
  method to `(fn [conn params] result)` for requests — run off the reader, so
  one may block — and `notifications` to `(fn [conn params])`, run on it."
  [send-line! handlers notifications]
  {:send-line! send-line!
   :handlers handlers
   :notifications notifications
   :pending (atom {})                     ; our request id → promise of its answer
   :next-id (atom 0)
   :closed? (atom false)
   :in-flight (atom 0)                    ; requests of the client's still being answered
   :state (atom {})})

(defn send!
  "Write one message."
  [{:keys [send-line!]} msg]
  (send-line! (json/write-str (assoc msg :jsonrpc "2.0"))))

(defn notify! [conn method params] (send! conn {:method method :params params}))

(defn request!
  "Send a request to the client and return a promise of its answer:
  `{:result …}` or `{:error …}`; `{:closed true}` once the connection ends."
  [{:keys [pending next-id closed?] :as conn} method params]
  (let [id (str "byj-" (swap! next-id inc))
        p (promise)]
    (if @closed?
      (deliver p {:closed true})
      (do (swap! pending assoc id p)
          (send! conn {:id id :method method :params params})))
    p))

(defn cancel-request!
  "Withdraw a request of ours whose promise `p` the client has not answered:
  forget it, and tell the client with `$/cancel_request` so it takes its
  dialog down (byj-fyuj). An answer that comes late finds nothing waiting."
  [conn p]
  (when-let [id (some (fn [[id q]] (when (identical? q p) id)) (some-> (:pending conn) deref))]
    (swap! (:pending conn) dissoc id)
    (notify! conn "$/cancel_request" {:requestId id})))

(defn- answer-request
  "Answer one request of the client's. A result whose metadata has `::answered`,
  a fn, has it called once the answer is written: what a client can read only
  after it, as a new session's updates before it knows the session's id."
  [conn id method params]
  (try
    (if-let [h (get (:handlers conn) method)]
      (let [result (h conn params)]
        (send! conn {:id id :result result})
        ;; answered already: a failure here is no second answer
        (when-let [then (::answered (meta result))]
          (try (then) (catch Throwable _ nil))))
      (throw (rpc-error -32601 (str "Method not found: " method))))
    (catch Throwable t
      (let [{::keys [code data]} (ex-data t)]
        (send! conn {:id id :error (cond-> {:code (or code -32603) :message (or (ex-message t) (str t))}
                                     data (assoc :data data))})))))

(defn receive!
  "Handle one line from the client."
  [conn line]
  (when-not (str/blank? line)
    (let [msg (try (json/read-str line) (catch Throwable _ ::unparseable))
          {:keys [id method params]} (when (map? msg) msg)]
      (cond
        (not (map? msg))
        (send! conn {:id nil :error {:code -32700 :message "Parse error"}})
        ;; an answer to one of ours
        (and (some? id) (nil? method))
        (when-let [p (get @(:pending conn) id)]
          (swap! (:pending conn) dissoc id)
          (deliver p (select-keys msg [:result :error])))
        (some? id)
        (do (swap! (:in-flight conn) inc)
            (fx/run-detached (fx/task-of #(try (answer-request conn id method params)
                                               (finally (swap! (:in-flight conn) dec))))
                             (str "acp " method)))
        :else
        (when-let [h (get (:notifications conn) method)]
          (try (h conn params) (catch Throwable _ nil)))))))

(defn close-connection!
  "The client is gone: every request of ours still waiting is answered
  `{:closed true}`."
  [{:keys [closed? pending]}]
  (reset! closed? true)
  (doseq [[_ p] (first (reset-vals! pending {}))] (deliver p {:closed true})))

;; --- sessions --------------------------------------------------------------------

(def modes
  "The permission modes (RFC-012) as ACP session modes: `permission/modes`."
  permission/modes)

(defn- ext? [conn] (boolean (:extensions? @(:state conn))))

(defn- update! [conn sid u] (notify! conn "session/update" {:sessionId sid :update u}))

(defn- text-block [t] {:type "text" :text (str t)})

(def ^:private registry-lookups
  "The tools that look things up in byj's own tool registry, with no effect
  of their own to name a kind by: ACP's `search` (byj-sff)."
  #{"list-tools" "get-tool-info"})

(defn tool-kind
  "ACP's kind of a tool call, from the tool's effects (RFC-007); a lookup in
  byj's tool registry, which has none, is a `search` (`tool-name`)."
  ([effects] (tool-kind effects nil))
  ([effects tool-name]
   (let [e (set effects)]
     (cond
       (:process e) "execute"
       (:fs/write e) "edit"
       (:fs/read e) "read"
       (some #(= "net" (namespace %)) (filter keyword? e)) "fetch"
       (contains? registry-lookups (str tool-name)) "search"
       :else "other"))))

(defn- clip [s n] (let [s (str s)] (if (> (count s) n) (str (subs s 0 n) "…") s)))

;; --- a call's result, as a client is sent it (byj-5bgr) -------------------------------

(def ^:private shown-chars
  "How much of a call's result a client is sent: the trajectory's own cut, so a
  call shows the same live and replayed."
  trajectory/max-field-chars)

(def ^:private kept-outputs
  "How many cut results byj acp keeps whole, a session's latest, for
  `_byj/tool/output`."
  200)

(defn- keep-output!
  "Keep `v` — `{:text}`, the whole of a result cut live, or `{:path}`, the
  record's spill of one replayed — as call `id`'s of session `sid`, its
  latest `kept-outputs` only."
  [st sid id v]
  (swap! st update-in [:outputs sid]
         (fn [{:keys [order by]}]
           (let [order (conj (vec (remove #{id} order)) id)
                 drop-n (max 0 (- (count order) kept-outputs))]
             {:order (subvec order drop-n)
              :by (apply dissoc (assoc by id v) (take drop-n order))}))))

(defn- result-update
  "A call's result as its `tool_call_update` says it: whole up to `shown-chars`;
  past it, its head with the trajectory's marker (`…[truncated N chars]`) and
  `_meta.brainyard.output {shownChars fullChars}`, its whole kept for
  `_byj/tool/output` (byj-5bgr). Where a client was sent `clip`'s bare `…`,
  saying neither how much was cut nor where the rest was."
  [st sid id result]
  (let [s (str result)
        n (count s)]
    (if (<= n shown-chars)
      {:content [{:type "content" :content (text-block s)}]}
      (do (keep-output! st sid id {:text s})
          {:content [{:type "content" :content (text-block (trajectory/trunc s shown-chars))}]
           :_meta {:brainyard {:output {:shownChars shown-chars :fullChars n}}}}))))

(defn- call-title [tool-name args]
  (let [a (cond (map? args) (some (fn [k] (get args k)) [:command :path :pattern :query :url])
                :else nil)]
    (str tool-name (when a (str " " (clip a 80))))))

(defn- call-timing
  "`meta` with when a call began (`startedAt`, epoch ms) and how long it ran
  (`durationMs`), which ACP has no field for (byj-53r); a call recorded
  before calls were timed has neither, and a client shows no time."
  [meta started-at duration-ms]
  (cond-> meta
    started-at (assoc :startedAt started-at)
    duration-ms (assoc :durationMs duration-ms)))

(defn- checkpoint-meta
  "A turn's checkpoint (`session-history/checkpoint`) as `_meta` says it."
  [{:keys [ref before after files-changed]}]
  {:ref ref :before before :after after :filesChanged files-changed})

(defn- replay-call!
  "One recorded call `t` replayed as a completed or failed `tool_call` with
  id `id`, its `_meta.brainyard` `(brainyard-meta)`; then the calls of the
  subagents it ran (`:children`, session-history's), each marked as a live
  one is — `subagent {id name}`, `parentToolCallId` this call's id — and
  theirs under them (byj-cux)."
  [conn sid effects-of turn id {:keys [name args result error? failed? children spilled full-chars]} brainyard-meta]
  ;; the record cut its result already, with its marker (trajectory's `trunc`);
  ;; where it kept the whole (`:spilled`, byj-5bgr) a client can read it
  (let [cut? (and full-chars (> full-chars shown-chars))]
    (when (and cut? spilled) (keep-output! (:state conn) sid id {:path spilled}))
    (update! conn sid {:sessionUpdate "tool_call" :toolCallId id
                       :title (call-title name args)
                       :kind (tool-kind (effects-of name) name)
                       :status (if (or error? failed?) "failed" "completed")
                       :rawInput (if (map? args) args {})
                       :content [{:type "content" :content (text-block (clip result (* 2 shown-chars)))}]
                       :_meta {:brainyard (cond-> (brainyard-meta)
                                            cut? (assoc :output (cond-> {:shownChars shown-chars :fullChars full-chars}
                                                                  (not spilled) (assoc :kept false))))}}))
  (doseq [{:keys [agent steps]} children
          [k step] (map-indexed vector steps)
          [i t] (map-indexed vector (:tools step))]
    (replay-call! conn sid effects-of turn (str id "/" agent "-" k "-" i) t
                  #(cond-> {:turn turn
                            :subagent {:id agent :name (first (str/split (str agent) #"/" 2))}
                            :parentToolCallId id}
                     (:started-at t) (call-timing (:started-at t) (:duration-ms t))))))

(defn- recap-update
  "Turn `turn`'s recap as a client is told it (byj-s5h): an
  `agent_message_chunk` of the words the full-screen UI shows under the
  turn, marked `_meta.brainyard.notice` `recap`, with the recap itself in
  `_meta.brainyard.recap {recap nextStep}`."
  [turn {:keys [recap next-step]}]
  {:sessionUpdate "agent_message_chunk"
   :content (text-block (str "recap: " recap (when (seq next-step) (str " " next-step))))
   :_meta {:brainyard (cond-> {:notice "recap"
                               :recap (cond-> {:recap recap} (seq next-step) (assoc :nextStep next-step))}
                        turn (assoc :turn turn))}})

(declare json-safe)

(defn- note-update
  "A note for people (`:inject :as :note`, RFC-043) as a client is told it
  (byj-cm4.10): an `agent_message_chunk` marked `_meta.brainyard.notice`
  `note`, with who put it in (`from`), never part of an answer."
  [text from]
  {:sessionUpdate "agent_message_chunk" :content (text-block text)
   :_meta {:brainyard (cond-> {:notice "note"} (some? from) (assoc :from (json-safe from)))}})

(defn- notes-after
  "Session `sid`'s notes for people, by how many of its turn records came
  before each in its trajectory: what a replay puts it after (byj-cm4.10)."
  [config sid]
  (let [n (atom 0)]
    (reduce (fn [m rec] (if (trajectory/note? rec) (update m @n (fnil conj []) rec) (do (swap! n inc) m)))
            {} (try (trajectory/read-entries config sid) (catch Throwable _ [])))))

(defn- replay-turns!
  "A loaded session's history (`session-history/turns`) as `session/update`s, every
  turn from its first, each update naming its turn in `_meta.brainyard.turn`
  as `byj turns list` numbers it: the question as the user's message, each
  thought, each tool call with its result — one `tool_call`, already
  completed or failed, its id `turn-N-S-I`, with its `startedAt` and
  `durationMs` when the record kept them (byj-53r) — and the answer
  (byj-lie), then, to a client that asked for byj's extensions, its recap
  (byj-s5h). A turn byj keeps a checkpoint of says it on its first update,
  `_meta.brainyard.checkpoint {ref before after filesChanged}`: what a
  rewind of it goes back to (byj-d8c.1); one with none can be taken back
  to no more. A turn someone put in over the channel says who on its
  question, `_meta.brainyard.injectedBy`, as it did live (byj-6psj.16). The
  images its question came with follow it, each a `user_message_chunk` of an
  `image` block, in the order they were sent, read from the session's folder
  `dir` where the turn's record keeps them; one whose file is gone is left
  out (byj-vtzk)."
  [conn sid effects-of turns & [notes dir]]
  ;; a client that asked for byj's extensions is told the notes for people too,
  ;; each after the turns before it (byj-cm4.10)
  (let [notes (when (ext? conn) notes)
        say-notes! (fn [k] (doseq [r (get notes k)] (update! conn sid (note-update (:text r) (:from r)))))]
  (say-notes! 0)
  (doseq [[k {:keys [turn question answer steps checkpoint recap injected-by images]}] (map-indexed vector turns)]
    (let [first? (atom true)
          ;; the turn's first update, whatever it is, carries its checkpoint
          meta #(cond-> %
                  (and checkpoint (compare-and-set! first? true false))
                  (assoc :checkpoint (checkpoint-meta checkpoint)))
          up! #(update! conn sid (assoc % :_meta {:brainyard (meta {:turn turn})}))]
      (when-not (str/blank? (str question))
        (update! conn sid {:sessionUpdate "user_message_chunk" :content (text-block question)
                           :_meta {:brainyard (cond-> (meta {:turn turn})
                                                injected-by (assoc :injectedBy (json-safe injected-by)))}}))
      (when dir
        (doseq [{:keys [media-type file]} images
                :let [data (trajectory/image-data dir file)]
                :when data]
          (up! {:sessionUpdate "user_message_chunk" :content {:type "image" :mimeType media-type :data data}})))
      (doseq [[k step] (map-indexed vector steps)]
        (when-let [t (not-empty (str (:thought step)))]
          (up! {:sessionUpdate "agent_thought_chunk" :content (text-block t)}))
        (doseq [[i t] (map-indexed vector (:tools step))]
          (replay-call! conn sid effects-of turn (str "turn-" turn "-" k "-" i) t
                        #(meta (call-timing {:turn turn} (:started-at t) (:duration-ms t))))))
      (when-not (str/blank? (str answer))
        (up! {:sessionUpdate "agent_message_chunk" :content (text-block answer)}))
      ;; and its recap, after its answer as it came live (byj-s5h)
      (when (and recap (ext? conn))
        (update! conn sid (recap-update turn recap)))
      (say-notes! (inc k))))))

(defn- in-turn
  "Update `u` naming the turn session `sid` is in, from the connection's
  state `st`, beside whatever `_meta.brainyard` it says already."
  [st sid u]
  (if-let [t (get-in st [:turn sid])] (assoc-in u [:_meta :brainyard :turn] t) u))

(defn- lm-json
  "An LM as a client is told it: `{provider model label effort}`, the model
  null when the provider's own default is asked, `label` as `/model` takes it,
  `effort` the level it runs at, from whichever layer set it, absent at the
  model's own default (byj-225h); `fallback` true, and `fallbackReason` and
  `fallbackFrom` (the provider it would have asked), when it is the mock a
  session that named none fell back to, no provider being ready (byj-1uqz)."
  [lm]
  (cond-> {:provider (some-> (:provider lm) name) :model (not-empty (str (:model lm))) :label (llm/lm-label lm)}
    (:effort lm) (assoc :effort (name (:effort lm)))
    (:fallback lm) (assoc :fallback true
                          :fallbackReason (get-in lm [:fallback :reason])
                          :fallbackFrom (some-> (get-in lm [:fallback :from]) name))))

(defn- notice
  "What session `sid` said beside its answer, `kind` `:info` or `:error`, as
  an `agent_message_chunk` marked `_meta.brainyard.notice` with the kind, so
  a client can show it apart from the answer (byj-tc7)."
  [st sid kind text]
  (in-turn st sid {:sessionUpdate "agent_message_chunk" :content (text-block text)
                   :_meta {:brainyard {:notice (name kind)}}}))

(declare json-safe)

(defn- injected?
  "Is the turn session `sid` runs one the client sent no prompt for: one its
  session channel put in (byj-p2q), or one byj started on its own — a parked
  task's wakeup, a due scheduled prompt (byj-5rx)?"
  [st sid]
  (boolean (some-> (get-in st [:sessions sid]) :state deref :current ((some-fn :channel? :woken?)))))

(defn- approve-fn
  "A session's `:approve` (RFC-043 :approval :owner) as ACP's
  `session/request_permission`: a share's viewer asks to put in a turn, and the
  client allows it once or rejects it; unanswered in the time the channel
  gives, it has expired (byj-p2q), and is withdrawn with `$/cancel_request`
  so the client takes its card down, as a permission ask is (byj-fxeo)."
  [conn sid-box]
  (fn [{:keys [text who timeout-ms]}]
    (let [sid @sid-box
          p (request! conn "session/request_permission"
                      {:sessionId sid
                       :toolCall {:toolCallId (str "inject-" (System/currentTimeMillis))
                                  :title (str (or who "someone") " asks to run a turn: " (clip text 200))
                                  :kind "other" :status "pending"
                                  :rawInput {:text (str text) :from (str who)}
                                  :_meta {:brainyard {:injected true}}}
                       :options [{:optionId "allow-once" :name "Allow" :kind "allow_once"}
                                 {:optionId "reject-once" :name "Reject" :kind "reject_once"}]})
          answer (deref p (or timeout-ms 120000) ::expired)
          _ (when (= ::expired answer) (cancel-request! conn p))
          outcome (when (map? answer) (get-in answer [:result :outcome]))]
      (cond
        (= ::expired answer) :expired
        (:closed answer) nil
        (= "allow-once" (when (= "selected" (:outcome outcome)) (:optionId outcome))) :approved
        :else :rejected))))

(defn- acp-usage
  "A turn's tokens as ACP's own `Usage`, which `session/prompt` answers with
  to every client — where one that does not ask for byj's extensions, such as
  Harbor's ACP agent, reads them (RFC-077, byj-ahz.2). byj's `:input-tokens`
  is the whole input, read from the cache or not (`cost/of`)."
  [{:keys [input-tokens output-tokens cache-read-tokens cache-write-tokens]}]
  (let [in (or input-tokens 0) out (or output-tokens 0)]
    {:inputTokens in :outputTokens out :totalTokens (+ in out)
     :cachedReadTokens (or cache-read-tokens 0) :cachedWriteTokens (or cache-write-tokens 0)}))

(defn- usage-update
  "ACP's `usage_update` for session `sid` as a turn ends: `used` the tokens
  the session's last call sent (its context now), `size` the window byj
  budgets for (`context/window`: `:max-context-tokens`, else the model's own,
  RFC-014, byj-gm6m), and `cost` the dollars its
  turns on this connection have cost — absent while no call was priced, as
  an absent cost says unknown where 0 would say free (`cost/summary`), and
  `_meta.brainyard.unpriced` counting the calls it leaves out (RFC-077,
  byj-ahz.2)."
  [st sid]
  (let [{:keys [cost unpriced]} (get-in st [:spent sid])]
    (cond-> {:sessionUpdate "usage_update"
             :used (or (get-in st [:context sid]) 0)
             :size (let [s (get-in st [:sessions sid])]
                     (context/window (:config s) (:model (some-> s sdk/current-lm))))}
      cost (assoc :cost {:amount cost :currency "USD"})
      (pos? (or unpriced 0)) (assoc-in [:_meta :brainyard :unpriced] unpriced))))

(def ^:private child-ignored
  "A subagent's events that are not the session's to send: its turn's start
  and end (the session's turn goes on), and what it streams — its answer is
  its agent$ call's result, and its thoughts, streamed beside the session's,
  would read as the session's own in a client that shows one thought (byj-wmm)."
  #{:session.turn/start :session.turn/end :session/rewind :session/resumed :agent.llm/chunk
    :agent.llm/stream-restarted})

(defn- as-child
  "Update `u`, one of subagent `data`'s calls, marked as its own:
  `_meta.brainyard.subagent` `{id name}`, and `parentToolCallId` the id of the
  call that started it, when it is known (byj-wmm)."
  [st sid data u]
  (let [parent (get-in st [:parents sid (:subagent-id data)])]
    (cond-> (assoc-in u [:_meta :brainyard :subagent] {:id (:subagent-id data) :name (:subagent data)})
      parent (assoc-in [:_meta :brainyard :parentToolCallId] parent))))

(def ^:private no-thought
  "What the model writes as an answer step's reasoning when the answer leaves
  nothing out (prompts/think-act-thought.md): no thought, so not shown — a
  replay leaves answer steps' thoughts out (`session-history`)."
  "answering")

(defn- held-thought?
  "Could reasoning `s`, streamed so far, still be `no-thought`?"
  [s]
  (str/starts-with? no-thought (str/lower-case (str/triml (str s)))))

(def ^:private step-lines
  "How many of the last lines a running step said its call shows (byj-hzfq)."
  20)

(defn- on-event
  "The session's events as `session/update`s: the answer field's chunks as
  the agent's message, the reasoning as its thoughts, a batch of tool calls
  as `tool_call`s and their results as `tool_call_update`s, each naming
  its turn in `_meta.brainyard.turn` as a replayed one does (byj-d8c.2). A
  subagent's calls are its own: their own ids, marked
  `_meta.brainyard.subagent` `{id name}` with the `parentToolCallId` of the
  agent$ call that started it, and its answer and thoughts are not streamed
  as the session's (byj-wmm). A reply's reasoning that may yet be the word
  `no-thought` is held: sent once it is something else or the reply calls
  tools, dropped when it answers, so live shows what a replay does
  (byj-l1nf). A
  loaded session's history is replayed from its first turn
  (`replay-turns!`), or, where it left nothing to read it from, from its
  snapshot's transcript."
  [conn sid-box effects-of replay? project-dir]
  (fn [event data]
    (when-let [sid @sid-box]
      (let [st (:state conn)
            ;; a subagent's event (RFC-018, its :subagent-id): its calls are
            ;; kept apart from the session's and marked as its own (byj-wmm)
            who (when (map? data) (:subagent-id data))
            live! #(update! conn sid (in-turn @st sid (cond->> % who (as-child @st sid data))))
            thought! #(live! {:sessionUpdate "agent_thought_chunk" :content (text-block %)})
            ;; the reasoning held back while it may be no-thought (byj-l1nf):
            ;; a string held, :open once sent
            held (get-in @st [:held sid])
            flush! #(do (when (and (string? held) (not (str/blank? held))) (thought! held))
                        (swap! st assoc-in [:held sid] :open))]
        (case (if (and who (child-ignored event)) ::ignored event)
          ::ignored nil
          :agent.subagent/dispatch
          ;; the caller's call that started it: the first of its pending
          ;; agent$<name> calls no child has claimed yet
          (let [want (str "agent$" (:agent data))
                claimed (set (vals (get-in @st [:parents sid])))
                id (some (fn [[id t]] (when (and (= t want) (not (claimed id))) id)) (get-in @st [:calls sid who]))]
            (when id (swap! st assoc-in [:parents sid (:id data)] id)))
          :session.turn/start
          (do (swap! st assoc-in [:turn sid] (:turn data))
              ;; a turn the session channel put in (another session, a script,
              ;; a share's viewer): the client sent no prompt for it, so it is
              ;; told the question, who put it in, and when it ends (byj-p2q)
              (when (injected? @st sid)
                (swap! st assoc-in [:streamed sid] false)
                (live! (cond-> {:sessionUpdate "user_message_chunk" :content (text-block (:question data))}
                         (:injected-by data) (assoc-in [:_meta :brainyard :injectedBy] (json-safe (:injected-by data)))))
                (when (ext? conn)
                  (notify! conn "_byj/turn" (cond-> {:sessionId sid :turn (:turn data) :state "started"}
                                              (:injected-by data) (assoc :injectedBy (json-safe (:injected-by data))))))))
          :session.share/note
          ;; a note for people (RFC-043): told when it comes, a turn running
          ;; or not, marked a note with who put it in (byj-cm4.10)
          (when (and (not who) (ext? conn) (seq (str (:text data))))
            (update! conn sid (note-update (:text data) (:from data))))
          :session.turn/recap
          ;; after the prompt was answered (byj-2pr), so told on its own,
          ;; naming its turn (byj-s5h)
          (when (and (not who) (ext? conn))
            (update! conn sid (recap-update (:turn data) data)))
          :session/suggestion
          ;; what a command run between turns (/init) thinks is asked next:
          ;; its prompt's answer says it (byj-s5h)
          (when-not who
            (swap! st assoc-in [:suggestion sid] (not-empty (str/trim (str (:next-user-prompt data))))))
          :session/rewind
          ;; what a _byj/turns method answers with (byj-d8c.3)
          (swap! st assoc-in [:rewound sid] data)
          :session.turn/end
          ;; what session/prompt answers with: the turn, and what it changed
          ;; and no turn is running: what comes next is no turn's
          (let [turn (get-in @st [:turn sid])
                {:keys [cost unpriced]} (:usage data)]
            (swap! st #(-> % (assoc-in [:ended sid] {:turn (get-in % [:turn sid]) :files-changed (:files-changed data)})
                           (update :turn dissoc sid)
                           (update :held dissoc sid)
                           ;; what the session's turns have cost, for its usage_update
                           (cond-> cost (update-in [:spent sid :cost] (fnil + 0.0) cost))
                           (cond-> (pos? (or unpriced 0)) (update-in [:spent sid :unpriced] (fnil + 0) unpriced))))
            ;; before session/prompt answers, so a client has it with the answer
            (update! conn sid (cond-> (usage-update @st sid)
                                turn (assoc-in [:_meta :brainyard :turn] turn)))
            ;; its answer, when it was not streamed as it was written: no
            ;; session/prompt answers this turn to carry it
            (when (and (injected? @st sid) (seq (str (:answer data))) (not (get-in @st [:streamed sid])))
              (update! conn sid (cond-> {:sessionUpdate "agent_message_chunk" :content (text-block (:answer data))}
                                  turn (assoc-in [:_meta :brainyard :turn] turn))))
            (when (and (injected? @st sid) (ext? conn))
              (notify! conn "_byj/turn" (cond-> {:sessionId sid :turn turn :state "ended"
                                                 :terminatedBy (some-> (:terminated-by data) name)}
                                          (some? (:files-changed data)) (assoc :filesChanged (:files-changed data))))))
          :agent.llm/response
          ;; the session's own call, not a subagent's: what it sent is the
          ;; context the session now holds (usage-update's `used`)
          (when-let [n (and (not who) (get-in data [:usage :input-tokens]))]
            (swap! st assoc-in [:context sid] n))
          :agent.iteration/start
          ;; a new reply: what the last held is no thought of this one's
          (when-not who (swap! st update :held dissoc sid))
          :agent.llm/chunk
          (case (some-> (:field data) name)
            "answer" (do (swap! st #(-> % (assoc-in [:streamed sid] true) (assoc-in [:streaming sid] "answer")
                                        ;; the reply answers: a reasoning held was no thought
                                        (cond-> (string? held) (update :held dissoc sid))))
                         (live! {:sessionUpdate "agent_message_chunk" :content (text-block (:text data))}))
            "reasoning" (let [h (str (when (string? held) held) (:text data))]
                          (swap! st assoc-in [:streaming sid] "reasoning")
                          (cond (= :open held) (thought! (:text data))
                                (held-thought? h) (swap! st assoc-in [:held sid] h)
                                :else (do (swap! st assoc-in [:held sid] :open) (thought! h))))
            nil)
          ;; a call that streamed is tried again (byj-ti2y). ACP has no way to
          ;; take a chunk back, so what was sent stays and the retry's text
          ;; starts a paragraph of its own rather than running on from the
          ;; middle of a word
          :agent.llm/stream-restarted
          (let [field (get-in @st [:streaming sid])]
            (swap! st #(-> % (update :streaming dissoc sid) (update :held dissoc sid)))
            (case field
              "answer" (live! {:sessionUpdate "agent_message_chunk" :content (text-block "\n\n")})
              ;; only when some of it was sent: a held one is simply dropped
              "reasoning" (when (= :open held) (thought! "\n\n"))
              nil))
          ;; a loop's own step, a :tool/run or :predictor/run node (agent$workflow's
          ;; workflow$start, $delegate and $settle, its route and judge): a call,
          ;; as the TUI draws one (byj-gly.299), a subagent's under its agent$
          ;; call as its calls are; what it says while it works is the call's
          ;; content, its last lines, and its end the call's result (byj-hzfq)
          :agent.tree/step-start
          (let [_ (when-not who (flush!))
                n (get-in (swap! st update-in [:steps sid] (fnil inc 0)) [:steps sid])
                id (str (if who (str "step-" who "-") "step-") n)
                nm (str (:name data))
                tool? (= :tool (:kind data))]
            (swap! st assoc-in [:step sid who] {:id id :lines []})
            (live! {:sessionUpdate "tool_call" :toolCallId id
                    :title (if tool? (call-title nm (:args data)) nm)
                    :kind (if tool? (tool-kind (effects-of nm) nm) "think")
                    :status "in_progress"
                    :rawInput (or (json-safe (:args data)) {})}))
          :agent.tree/step-progress
          (when-let [{:keys [id lines]} (get-in @st [:step sid who])]
            (let [lines (vec (take-last step-lines (conj lines (clip (:line data) 300))))]
              (swap! st assoc-in [:step sid who :lines] lines)
              (live! {:sessionUpdate "tool_call_update" :toolCallId id :status "in_progress"
                      :content [{:type "content" :content (text-block (str/join "\n" lines))}]})))
          :agent.tree/step-end
          (when-let [{:keys [id]} (get-in @st [:step sid who])]
            (swap! st update-in [:step sid] dissoc who)
            (live! (merge {:sessionUpdate "tool_call_update" :toolCallId id
                           :status (if (:error data) "failed" "completed")}
                          (result-update st sid id (:result data)))))
          :agent.tools/calls
          (let [_ (when-not who (flush!))
                n (get-in (swap! st update-in [:batches sid] (fnil inc 0)) [:batches sid])
                prefix (if who (str "call-" who "-") "call-")
                ids (vec (for [[i {:keys [tool-name tool-args]}] (map-indexed vector (:tool-calls data))]
                           (let [id (str prefix n "-" i)]
                             (live! {:sessionUpdate "tool_call" :toolCallId id
                                                :title (call-title tool-name tool-args)
                                                :kind (tool-kind (effects-of tool-name) tool-name)
                                                :status "pending"
                                                :rawInput (or tool-args {})})
                             [id tool-name])))]
            (swap! st assoc-in [:calls sid who] ids))
          :agent.tools/results
          (let [ids (get-in @st [:calls sid who])]
            (doseq [[[id _] r] (map vector ids (:results data))]
              (live! (let [{:keys [content _meta]} (result-update st sid id (:tool-result r))]
                       (cond-> {:sessionUpdate "tool_call_update" :toolCallId id
                                ;; failed too when its result says so (a bash timeout, a non-zero exit), byj-odtu
                                :status (if (or (:tool-error? r) (:call-failed? r)) "failed" "completed")
                                :content content}
                         _meta (assoc :_meta _meta)
                         ;; byj's own time for the call, so a client
                         ;; need not keep one (byj-53r)
                         (:started-at r) (update-in [:_meta :brainyard] call-timing (:started-at r) (:elapsed-ms r)))))))
          :session/resumed
          (when replay?
            (let [turns (try (session-history/turns {:project-dir project-dir :working-dir project-dir} (or (:id data) sid))
                             (catch Throwable _ nil))]
              (if (seq turns)
                (replay-turns! conn sid effects-of turns
                               (notes-after {:project-dir project-dir :working-dir project-dir} (or (:id data) sid))
                               (persist/session-dir {:project-dir project-dir :working-dir project-dir} (or (:id data) sid)))
                (doseq [[kind x] (:transcript data)]
                  (case kind
                    :you (update! conn sid {:sessionUpdate "user_message_chunk" :content (text-block x)})
                    :answer (update! conn sid {:sessionUpdate "agent_message_chunk" :content (text-block x)})
                    :thought (update! conn sid {:sessionUpdate "agent_thought_chunk" :content (text-block x)})
                    nil)))))
          nil)))))

(defn- pending-call-id
  "The id of the newest pending call of `tool`, to name in a permission
  request; a fresh one when the gate asks before any call was announced."
  [conn sid tool]
  (or (some (fn [[id t]] (when (= t tool) id)) (reverse (apply concat (vals (get-in @(:state conn) [:calls sid])))))
      (str "ask-" (System/currentTimeMillis))))

(defn permission-fn
  "A session's `:permission-fn` (RFC-012) as ACP's `session/request_permission`:
  the client chooses allow once, allow always, reject once or reject always;
  an always is remembered for the session by the pattern that matched, as the
  terminal remembers one. It waits `:permission-ask-timeout-ms` (the gate's
  `:timeout-ms`, `0` for ever): then it withdraws the request with
  `$/cancel_request` and refuses, saying no one answered, as the TUI's ask does
  (RFC-012, byj-fyuj); the client closing its end answers it sooner. The
  content is the described question — what runs, its arguments, why it is asked
  (`permission/ask-description`) — not the display alone. A
  request asked every time (`:every-time?`, a profile write) offers allow
  once and reject alone, and nothing is remembered of it (byj-8b3). What the
  person is asked about — the request's `:display`, a drafted profile and
  what it lacks for init$profile — goes as the tool call's content, as the
  terminal shows it, so a client's yes is never given to a bare title
  (byj-ci6)."
  [conn sid-box effects-of]
  (let [remembered (atom {})
        key-of (fn [{:keys [display pattern type action path]}]
                 (if (= :file-access type) (str (some-> action name) " " path) (or pattern display)))]
    ;; what it keeps, readable without asking: the gate consults it before
    ;; the auto-mode classifier (`permission/remembered-answer`, byj-w1xl)
    (with-meta
     (fn [{:keys [tool display pattern args type action path every-time? timeout-ms] :as req}]
      (let [key (key-of req)]
        (or (when-not every-time? (get @remembered key))
            (let [sid @sid-box
                  title (if (= :file-access type)
                          (str (some-> action name) " " path)
                          (call-title (or tool display) args))
                  p (request! conn "session/request_permission"
                                    {:sessionId sid
                                     :toolCall {:toolCallId (pending-call-id conn sid tool)
                                                :title title
                                                :content (let [text (permission/ask-description req)]
                                                           (if (str/blank? text)
                                                             []
                                                             [{:type "content" :content {:type "text" :text text}}]))
                                                :kind (if (= :file-access type)
                                                        (if (= :write action) "edit" "read")
                                                        (tool-kind (effects-of tool) tool))
                                                :status "pending"
                                                :rawInput (or args {})}
                                     :options (if every-time?
                                                [{:optionId "allow-once" :name "Allow once" :kind "allow_once"}
                                                 {:optionId "reject-once" :name "Reject" :kind "reject_once"}]
                                                [{:optionId "allow-once" :name "Allow once" :kind "allow_once"}
                                                 {:optionId "allow-always" :name "Always allow" :kind "allow_always"}
                                                 {:optionId "reject-once" :name "Reject" :kind "reject_once"}
                                                 {:optionId "reject-always" :name "Always reject" :kind "reject_always"}])})
                  ;; no one answered within :permission-ask-timeout-ms (the
                  ;; gate's `:timeout-ms`, 0 for ever): the request is
                  ;; withdrawn and the call refused, as the TUI's ask is
                  ms (if (and (integer? timeout-ms) (pos? timeout-ms)) timeout-ms 0)
                  answer (if (pos? ms) (deref p ms ::expired) @p)
                  expired? (= ::expired answer)
                  _ (when expired? (cancel-request! conn p))
                  outcome (get-in answer [:result :outcome])
                  chosen (when (= "selected" (:outcome outcome)) (:optionId outcome))
                  allow {:allowed true}
                  deny {:denied true :reason "denied by the client"}]
              (case (if (and every-time? (not= "allow-once" chosen) (some? chosen)) "reject-once" chosen)
                "allow-once" allow
                "allow-always" (do (swap! remembered assoc key allow) allow)
                "reject-always" (do (swap! remembered assoc key deny) deny)
                "reject-once" deny
                (if expired?
                  (permission/ask-expired-refusal (or display tool) (quot ms 1000))
                  {:denied true :reason (if (:closed answer) "the client is gone" "the request was cancelled")}))))))
     {:brainyard.permission/remembered (fn [req] (when-not (:every-time? req) (get @remembered (key-of req))))})))

(defn- mcp-servers
  "ACP's stdio MCP servers as byj's `:mcp-servers` (RFC-024)."
  [servers]
  (into {} (for [{:keys [name command args env]} servers
                 :when (and name command)]
             [(keyword name) {:command command :args (vec args)
                              :env (into {} (for [{n :name v :value} env] [n v]))}])))

(defn- session-of [conn sid]
  (or (get-in @(:state conn) [:sessions sid])
      (throw (rpc-error -32602 (str "no session " sid)))))

;; --- a session's turns, as data (RFC-069 over ACP, byj-d8c.3) ---------------------

(defn- row-json [{:keys [turn ref before after files subject at]}]
  {:turn turn :ref ref :before before :after after :files files :question subject :endedAt at})

(defn- session-history
  "`_byj/session/history {sessionId cwd}` (byj-cm4.9): a saved session's
  finished turns, read only — sent as `session/update`s, as `session/load`
  replays them (`replay-turns!`) — without opening it: no lock taken or
  minded, nothing written, no channel, no prompt. So a client can show a
  session another process holds, as a workflow stage's headless session is
  held by its own byj (RFC-076): what it has done so far, its running turn not
  yet in the record (`byj session watch` follows that). The files are read as
  any reader may: each written whole and renamed, the trajectory appended a
  line at a time, a torn last line skipped. Answers `{turnCount heldBy?}`."
  [conn {:keys [sessionId cwd]}]
  (when-not (and (string? sessionId) (re-matches #"[A-Za-z0-9-]+" sessionId))
    (throw (rpc-error -32602 "sessionId is required")))
  (let [cwd (if (str/blank? (str cwd)) (System/getProperty "user.dir") (str cwd))
        config {:project-dir cwd :working-dir cwd}
        snap (persist/read-session config sessionId)]
    (when (:problem snap) (throw (rpc-error -32602 (:problem snap))))
    (let [turns (try (session-history/turns config sessionId) (catch Throwable _ []))
          tool-effects (into {} (for [t tools/builtin-tools] [(:name t) (:effects t)]))
          held (persist/holder config sessionId)]
      (replay-turns! conn sessionId #(get tool-effects % #{}) turns (notes-after config sessionId) (persist/session-dir config sessionId))
      (cond-> {:turnCount (count turns)} held (assoc :heldBy (str held))))))

(defn- turns-list
  "`_byj/turns/list {sessionId}`: the turns byj keeps of an open session,
  ascending, each as `byj turns list` shows it — what a rewind can go back
  to."
  [conn {:keys [sessionId]}]
  (let [s (session-of conn sessionId)]
    {:turns (mapv row-json (changes/rows (:config s) sessionId))}))

(defn- turns-diff
  "`_byj/turns/diff {sessionId turn?}`: git's diff of a turn, the last that
  changed files when none is named."
  [conn {:keys [sessionId turn]}]
  (let [s (session-of conn sessionId)
        {:keys [error] :as r} (changes/diff (:config s) sessionId turn)]
    (when error (throw (rpc-error -32602 error)))
    (select-keys r [:turn :ref :before :after :files :diff])))

(defn- run-turns-command!
  "Run `cmd` (`/rewind 3`) in open session `sid` as its own command runs —
  between its turns, refused while background work writes, the next turn
  told and :session/rewind on its bus — and answer with what it did, as
  data: `{kind turn end files conflicts saved}`. Refused while the session's
  turn runs, rather than run after it: a rewind decided before the turn
  ended would undo what it did."
  [conn sid cmd]
  (let [s (session-of conn sid)]
    (when (sdk/running? s)
      (throw (rpc-error -32602 (str "session " sid " is in the middle of a turn: its files may be being written — try again when it ends"))))
    (swap! (:state conn) update :rewound dissoc sid)
    (let [r (deref (sdk/command! s cmd))
          done (get-in @(:state conn) [:rewound sid])
          said (str/join "\n" (keep (fn [[_ t]] (not-empty (str t))) (:said r)))]
      (cond
        (:refused r) (throw (rpc-error -32602 (:refused r)))
        (:closed r) (throw (rpc-error -32602 (str "session " sid " closed")))
        done (let [{:keys [kind turn end? files conflicts saved]} done]
               ;; a conflict that kept the turn's change from being taken back
               ;; at all is an answer, not an error: what it is, and why
               ;; nothing was written, in the command's words (byj-v55)
               (cond-> {:kind (name kind) :files (vec files) :conflicts (vec conflicts) :saved saved}
                 turn (assoc :turn turn)
                 (some? end?) (assoc :end end?)
                 (empty? files) (assoc :message said)))
        ;; nothing changed on disk: the files were already so — or it was
        ;; refused, in the words the command said it in
        (some (fn [[k _]] (= :error k)) (:said r)) (throw (rpc-error -32602 said))
        :else {:files [] :conflicts [] :message said}))))

(defn json-safe
  "`x` as data JSON can carry: a keyword as its name with its namespace
  (`agent.tool-use/pre`), a set or seq as an array, a map's keys as strings,
  anything else — a fn, a record, a file — as its string."
  [x]
  (cond
    (or (nil? x) (string? x) (number? x) (boolean? x)) x
    (keyword? x) (subs (str x) 1)
    (map? x) (into {} (for [[k v] x] [(if (keyword? k) (subs (str k) 1) (str k)) (json-safe v)]))
    (coll? x) (mapv json-safe x)
    :else (str x)))

(defn- client-tool
  "A tool the client declared (`_meta.brainyard.tools`), as a tool map
  (RFC-007) whose call is a `_byj/tool/call` request to the client: its
  answer's `content` is the result, an error the tool's failure. Its
  arguments are described by its JSON Schema, read as malli
  (`schema/from-json-schema`); its effects are what it declares, `sdk/call`
  when it declares none, so the gate and `--deny-effects` see it."
  [conn sid-box {:keys [name description inputSchema effects]}]
  (when (str/blank? (str name)) (throw (rpc-error -32602 "a client tool needs a name")))
  (let [input (try (schema/from-json-schema (or inputSchema {:type "object"}))
                   (catch clojure.lang.ExceptionInfo e
                     (throw (rpc-error -32602 (str "tool " name ": " (ex-message e))))))]
    {:name name
     :description (str description)
     :input-schema input
     :effects (if (seq effects) (set (map #(keyword (str/replace (str %) #"^:" "")) effects)) #{:sdk/call})
     :fn (fn [args _ctx]
           (let [sid @sid-box
                 answer @(request! conn "_byj/tool/call"
                                   {:sessionId sid
                                    :toolCallId (pending-call-id conn sid name)
                                    :tool name
                                    :args (json-safe args)})]
             (cond
               (:closed answer) {:error "the client is gone"}
               (:error answer) {:error (str (get-in answer [:error :message] "the client's tool failed"))}
               (get-in answer [:result :isError]) {:error (str (get-in answer [:result :content]))}
               :else (get-in answer [:result :content]))))}))

(defn- client-hook
  "A hook the client declared (`_meta.brainyard.hooks`), as an entry on the
  hook bus (RFC-011) whose handler is a `_byj/hook` request: the answer's
  `decision` — `block` with a `reason`, `replace` with a `replacement`,
  `modifyArgs` with `args`, or none — is the entry's. Waited for at most
  `timeoutMs` (`default-hook-timeout-ms`); past it, or with the client gone,
  it allows, unless it said `failClosed`. `match.tool` is a glob on the
  payload's `:tool-name`."
  [conn sid-box {:keys [id event match timeoutMs failClosed]}]
  (let [ev (keyword (str/replace (str event) #"^:" ""))]
    (when-not (contains? hooks/event-catalog ev)
      (throw (rpc-error -32602 (str "no hook event " event " — one of "
                                    (str/join ", " (sort (map #(subs (str %) 1) (keys hooks/event-catalog))))))))
    {:id (keyword "sdk" (str (or id event)))
     :event ev
     :source :sdk
     :priority 0
     :match (when-let [t (:tool match)] (fn [p] (permission/glob-match? t (:tool-name p))))
     :handler (fn [payload _ctx]
                (let [p (request! conn "_byj/hook" {:sessionId @sid-box :id (str (or id event))
                                                    :event (subs (str ev) 1) :payload (json-safe payload)})
                      answer (deref p (or timeoutMs default-hook-timeout-ms) ::timeout)
                      {:keys [decision reason replacement args]} (:result answer)]
                  (cond
                    (or (= ::timeout answer) (:closed answer) (:error answer))
                    (when failClosed
                      {:result :block :reason (str "the client's hook " (or id event)
                                                   (if (= ::timeout answer) " did not answer in time" " could not be asked"))})
                    (= "block" decision) {:result :block :reason (str (or reason "blocked by the client's hook"))}
                    (= "replace" decision) {:result :replace :replacement replacement}
                    (= "modifyArgs" decision) {:result :modify-args :args args}
                    :else nil)))}))

(def client-fs-timeout-ms
  "How long a read or write through the client's editor may take."
  30000)

(defn client-fs
  "The file tools' fs (`tools/disk-fs`'s shape) for a client that advertised
  `clientCapabilities.fs` (RFC-053, RFC-067 §8, byj-gly.464): a file under the
  session's `cwd` is read with `fs/read_text_file` when it said
  `readTextFile`, and written with `fs/write_text_file` when it said
  `writeTextFile` — an editor answers from its buffer, unsaved edits
  included, and writes into it. Any other file, and a read the client cannot
  answer (no such file, or gone), is the disk's; a write it refuses is that
  error, never written behind it."
  [conn sid-box cwd {:keys [readTextFile writeTextFile]}]
  (let [disk tools/disk-fs
        inside? (fn [^java.io.File f] (permission/under? cwd (.getPath f)))
        root (.getCanonicalPath (io/file cwd))
        ;; the path in the client's own words, under the cwd as it gave it: an
        ;; editor finds its buffer by the name it knows, and byj's may be the
        ;; canonical one (/private/var/… where the client said /var/…)
        client-path (fn [^java.io.File f]
                      (let [c (.getCanonicalPath f)]
                        (if (str/starts-with? c (str root "/"))
                          (str (str/replace (str cwd) #"/+$" "") (subs c (count root)))
                          (.getAbsolutePath f))))
        ask (fn [method params]
              (deref (request! conn method (assoc params :sessionId @sid-box)) client-fs-timeout-ms ::timeout))]
    {:read (fn [^java.io.File f]
             (or (when (and readTextFile (inside? f))
                   (let [a (ask "fs/read_text_file" {:path (client-path f)})]
                     (when (and (map? a) (contains? a :result) (string? (get-in a [:result :content])))
                       (get-in a [:result :content]))))
                 ((:read disk) f)))
     :write (fn [^java.io.File f text]
              (if (and writeTextFile (inside? f))
                (let [a (ask "fs/write_text_file" {:path (client-path f) :content text})]
                  (cond (= ::timeout a) "the editor did not answer the write in time; nothing was written"
                        (:closed a) "the client is gone; nothing was written"
                        (:error a) (str "the editor refused the write: " (get-in a [:error :message] "no reason given"))
                        :else nil))
                ((:write disk) f text)))}))

(defn- event-filter
  "Which of a session's events go to the client as `_byj/event`: `all`, a
  list of names, or none."
  [events]
  (cond
    (= "all" events) (constantly true)
    (seq events) (let [want (set (map #(keyword (str/replace (str %) #"^:" "")) events))] #(contains? want %))
    :else (constantly false)))

(defn- saved-id!
  "`id`, a saved session's, when it can name one folder; refused when it
  cannot: `..`, a `/` or nothing at all named a place outside the session's
  own folder, and a session was opened and written there (byj-1v78.104)."
  [id]
  (if (and (string? id) (re-matches #"[A-Za-z0-9_-][A-Za-z0-9_.-]*" id))
    id
    (throw (rpc-error -32602 (str "not a session id: " (pr-str id))))))

(defn- open!
  "Open a session for `session/new`, or a saved one (`resume`) for
  `session/load` and `session/resume` — the last without its history
  replayed (`replay?` false)."
  [conn {:keys [cwd mcpServers] :as params} {:keys [resume replay?] :or {replay? true}}]
  (when (str/blank? (str cwd)) (throw (rpc-error -32602 "cwd is required")))
  ;; a new session's only: a saved one is read where it was kept
  (when-not (or resume (.isDirectory (java.io.File. (str cwd))))
    (throw (rpc-error -32602 (str "no such directory: " cwd))))
  (let [o (get-in params [:_meta :brainyard])
        _ (when (some? (:forkFrom o)) (saved-id! (:forkFrom o)))
        _ (when-let [k (:forkBeforeTurn o)]
            (when-not (and (:forkFrom o) (pos-int? k))
              (throw (rpc-error -32602 "forkBeforeTurn is a turn of the session forkFrom names")))
            ;; its files put back under a turn running in this process: no
            ;; (another process's is refused by changes/rewind!)
            (when-let [src (get-in @(:state conn) [:sessions (:forkFrom o)])]
              (when (and (not (:keepFiles o)) (not (:worktree o)) (sdk/running? src))
                (throw (rpc-error -32602 (str "session " (:forkFrom o) " is in the middle of a turn: its files may be being written — fork when it ends, or with keepFiles"))))))
        defaults (:defaults @(:state conn))
        ;; the id chosen here — or by the client, in context/session-id's shape,
        ;; so a fork's history replayed before session/new answers reaches it —
        ;; so a hook firing as the session starts names it
        chosen (:sessionId o)
        _ (when (and chosen (not (re-matches #"\d{13}-[0-9a-f]{8}" (str chosen))))
            (throw (rpc-error -32602 (str "a session id is <millis>-<8 hex>, not " chosen))))
        sid-box (atom (or resume chosen (context/session-id)))
        ;; a worktree of its own — a fork's (byj-8yt), or a new session's on
        ;; a checkout (byj-z0z): made first, since the session works there —
        ;; its files, its tools' fs, its history
        _ (when-let [w (:worktree o)]
            (cond
              resume (throw (rpc-error -32602 "worktree is for session/new: a saved session is loaded where it was made"))
              (not (or (true? w) (map? w))) (throw (rpc-error -32602 "worktree is true or {branch? path? from?}"))))
        wt (when-let [w (:worktree o)]
             (let [w (when (map? w) (select-keys w [:branch :path :from]))
                   opts {:project-dir cwd :worktree w :session-id @sid-box}]
               (try (if (:forkFrom o)
                      (sdk/fork-worktree! (assoc opts :fork-from (:forkFrom o) :fork-before-turn (:forkBeforeTurn o)
                                                 :keep-files? (boolean (:keepFiles o))))
                      (sdk/new-worktree! opts))
                    (catch clojure.lang.ExceptionInfo e (throw (rpc-error -32602 (ex-message e)))))))
        cwd (if wt (:project-dir wt) cwd)
        ;; the client's editor as the file tools' fs, when it offers one
        fs-cap (get-in @(:state conn) [:client :clientCapabilities :fs])
        fs-tools (when (or (:readTextFile fs-cap) (:writeTextFile fs-cap))
                   (tools/file-tools (client-fs conn sid-box cwd fs-cap)))
        client-tools (into (mapv #(client-tool conn sid-box %) (:tools o)) fs-tools)
        client-hooks (mapv #(client-hook conn sid-box %) (:hooks o))
        wanted? (event-filter (:events o))
        tool-effects (into {} (for [t (concat tools/builtin-tools client-tools)] [(:name t) (:effects t)]))
        effects-of #(get tool-effects % #{})
        translate (on-event conn sid-box effects-of replay? cwd)
        s (try
            (sdk/open-session
             (cond-> {:project-dir cwd
                      ;; an editor shows the thought and the answer as they
                      ;; are written (byj-2m9.5)
                      :watched? true
                      :provider (or (:provider o) (:provider defaults))
                      :model (or (:model o) (:model defaults))
                      :agent (or (:agent o) (:agent defaults))
                      :loop (:loop o)
                      :config (config/from-json (:config o))
                      :label (:label o)
                      :fork-from (:forkFrom o)
                      :fork-before-turn (:forkBeforeTurn o)
                      :keep-files? (boolean (:keepFiles o))
                      :worktree wt
                      :commands? (boolean (:commands o))
                      :mcp-servers (mcp-servers mcpServers)
                      :permission-mode (some-> (or (:permissionMode o) (:permission-mode defaults)) keyword)
                      :permission-fn (permission-fn conn sid-box effects-of)
                      ;; the session channel (RFC-031), when the client asks
                      ;; for it: a share's sidecar, another session or a
                      ;; script puts turns in, which the client is told of
                      ;; (byj-p2q)
                      :channel? (boolean (:channel o))
                      :approve (approve-fn conn sid-box)
                      :tools client-tools
                      :hooks client-hooks
                      :session-id @sid-box
                      :on-event (fn [e d]
                                  (translate e d)
                                  (when (and (ext? conn) (wanted? e))
                                    (notify! conn "_byj/event" {:sessionId @sid-box :event (subs (str e) 1)
                                                                :payload (json-safe d)})))
                      :on-problem (fn [msg] (binding [*out* *err*] (println msg)))
                      ;; what the session says while it answers a prompt — a
                      ;; turn's start waiting for an MCP server, the servers
                      ;; changed, a command's words — as it says it, marked as
                      ;; a notice, not the answer (byj-tc7): a client could
                      ;; not tell a session that had its MCP tools from one
                      ;; that did not (GitHub #1). The answer is sent as it is
                      ;; streamed; what a _byj/turns method runs, and a resume's
                      ;; notes, are not a prompt's
                      :on-said (fn [kind text]
                                 (let [sid @sid-box st @(:state conn)]
                                   (when (and sid (#{:info :error} kind) (seq (str text))
                                              (get-in st [:prompting sid]))
                                     (update! conn sid (notice st sid kind text)))))}
               resume (assoc :resume resume)))
            (catch clojure.lang.ExceptionInfo e
              (throw (rpc-error -32602 (ex-message e)))))
        sid (:id s)]
    (swap! (:state conn) assoc-in [:sessions sid] s)
    ;; up and waiting — a resumed one has replayed its history as updates
    (when-not (deref (:ready s) 60000 false)
      (swap! (:state conn) update :sessions dissoc sid)
      (throw (rpc-error -32603 (str "session " sid " did not start"))))
    (cond-> {:sessionId sid
             :modes {:currentModeId (name (or (some-> (:permission-mode-box s) deref) :auto))
                     :availableModes modes}
             ;; the provider and model it runs on, as opening settled them —
             ;; its own saved model, the one asked for, byj acp's -p/-m, or
             ;; :default-lm — read once it is up, a resume having chosen
             ;; (byj-66y)
             :_meta {:brainyard (cond-> {:lm (lm-json (sdk/current-lm s))}
                                  ;; what the model thought would be asked next,
                                  ;; which a resume offers again (byj-s5h)
                                  resume (as-> m (if-let [p (some-> (persist/read-session (:config s) sid) :next-user-prompt str/trim not-empty)]
                                                   (assoc m :nextUserPrompt p)
                                                   m)))}}
      ;; the worktree it was opened in (byj-z0z): `cwd` is where it is
      ;; loaded and listed from
      (:worktree s) (assoc-in [:_meta :brainyard :worktree]
                              (let [{:keys [dir project-dir branch base created files]} (:worktree s)]
                                (cond-> {:path dir :cwd project-dir :branch branch :base base}
                                  (some? created) (assoc :created created)
                                  files (assoc :files files))))
      ;; what a fork did: where from, before which turn, the files it put
      ;; back in the session forked from (byj-d8c.3), or the worktree it
      ;; was made in (byj-8yt): `cwd` is where it is loaded and listed from
      (:fork s) (assoc-in [:_meta :brainyard :fork]
                          (let [{:keys [from before-turn files saved error worktree]} (:fork s)]
                            (cond-> {:from from}
                              before-turn (assoc :beforeTurn before-turn)
                              files (assoc :files files)
                              saved (assoc :saved saved)
                              error (assoc :error error)
                              worktree (assoc :worktree {:path (:dir worktree) :cwd (:project-dir worktree)
                                                         :branch (:branch worktree) :base (:base worktree)
                                                         :files (:files worktree)})))))))

(defn- prompt-text
  "A prompt's content blocks as the line a session takes: text as it is, a
  resource's text after its URI."
  [blocks]
  (str/join "\n\n"
            (for [{:keys [type text resource uri]} blocks
                  :let [t (case type
                            "text" text
                            "resource" (str (:uri resource) "\n" (:text resource))
                            "resource_link" (str uri)
                            nil)]
                  :when (seq t)]
              t)))

(def prompt-image-types
  "The image types a prompt may carry: those read-file shows, which every
  provider that takes images takes (byj-6xl.3)."
  #{"image/png" "image/jpeg" "image/gif" "image/webp"})

(defn prompt-images
  "A prompt's image blocks as the images a turn shows its model, or an error
  naming the first one this cannot show."
  [blocks]
  (reduce (fn [acc {:keys [type data mimeType]}]
            (cond
              (not= "image" type) acc
              (not (prompt-image-types mimeType)) (reduced {:error (str "an image of type " mimeType " cannot be shown; send PNG, JPEG, GIF or WebP")})
              (str/blank? (str data)) (reduced {:error "an image block without data: send it as base64 :data, not only a uri"})
              :else (update acc :images conj {:media-type mimeType :data data :source "prompt"})))
          {:images []}
          blocks))

(defn- stop-reason [{:keys [terminated-by]}]
  (case terminated-by
    :cancelled "cancelled"
    :max-iterations "max_turn_requests"
    "end_turn"))

(defn- prompt! [conn {:keys [sessionId prompt] :as params}]
  (let [s (session-of conn sessionId)
        ;; an answer wanted as data (byj-g5n.10): its schema read before the
        ;; turn runs, so one this cannot read costs nothing
        out-schema (get-in params [:_meta :brainyard :outputSchema])
        _ (when out-schema
            (try (#'sdk/schema-fields out-schema)
                 (catch clojure.lang.ExceptionInfo e (throw (rpc-error -32602 (str "outputSchema: " (ex-message e)))))))
        {:keys [images error]} (prompt-images prompt)
        _ (when error (throw (rpc-error -32602 error)))
        ;; a prompt that is only images still asks something: the line names them
        text (let [t (prompt-text prompt)]
               (if (and (str/blank? t) (seq images))
                 (str "[" (count images) (if (= 1 (count images)) " image]" " images]"))
                 t))
        _ (swap! (:state conn) #(-> % (assoc-in [:streamed sessionId] false) (update :ended dissoc sessionId)
                                    (update :suggestion dissoc sessionId)
                                    (assoc-in [:prompting sessionId] true)))
        r (try (deref (sdk/submit! s text {:images images}))
               (finally (swap! (:state conn) update :prompting dissoc sessionId)))
        ;; the turn this ran, and what it changed (byj-d8c.2)
        {:keys [turn files-changed]} (get-in @(:state conn) [:ended sessionId])
        in-it #(cond-> % turn (assoc-in [:_meta :brainyard :turn] turn))]
    (cond
      (:refused r) (throw (rpc-error -32602 (:refused r)))
      (:closed r) {:stopReason "cancelled"}
      (:no-turn r)
      ;; its notices went out as it said them; anything else it said, now
      (do (doseq [[k t] (:said r) :when (and (not (#{:info :error} k)) (seq (str t)))]
            (update! conn sessionId {:sessionUpdate "agent_message_chunk" :content (text-block t)}))
          ;; the model it runs on now: a command (/model NAME) may have
          ;; switched it (byj-11o)
          (cond-> {:stopReason "end_turn"}
            (ext? conn) (assoc :_meta {:brainyard (cond-> {:lm (lm-json (sdk/current-lm s))}
                                                    ;; what a command thinks is asked next (/init's)
                                                    (get-in @(:state conn) [:suggestion sessionId])
                                                    (assoc :nextUserPrompt (get-in @(:state conn) [:suggestion sessionId])))})))
      :else
      (let [{:keys [answer terminated-by usage] :as result} (:result r)]
        (when (= :loop-error terminated-by)
          (throw (rpc-error -32603 "the turn failed" {:detail (str answer)})))
        ;; the answer, when it was not streamed as it was written
        (when (and (seq (str answer)) (not (get-in @(:state conn) [:streamed sessionId])))
          (update! conn sessionId (in-it {:sessionUpdate "agent_message_chunk" :content (text-block answer)})))
        (let [structured (when (and out-schema (not= :cancelled terminated-by))
                           (try (sdk/structure-answer s text answer out-schema)
                                (catch Throwable e {:error (or (ex-message e) (str e))})))
              cost (let [cs (remove nil? [(:cost usage) (:cost structured)])] (when (seq cs) (reduce + cs)))
              ;; what a rewind of it goes back to, as a loaded turn says it
              ;; (byj-d8c.1): byj kept it before it said the turn ended
              checkpoint (when (and turn (ext? conn))
                           (some-> (try (changes/row (:config s) sessionId turn) (catch Throwable _ nil))
                                   session-history/checkpoint checkpoint-meta))]
          (cond-> {:stopReason (stop-reason result)}
            ;; ACP's own, to every client (byj-ahz.2); _meta.brainyard keeps byj's
            usage (assoc :usage (acp-usage usage))
            (ext? conn)
            (assoc :_meta {:brainyard (cond-> {:answer answer
                                               :lm (lm-json (sdk/current-lm s))
                                               :terminatedBy (some-> terminated-by name)
                                               :iterations (:iterations result)
                                               :goalAchieved (:goal-achieved result)
                                               :nextUserPrompt (:next-user-prompt result)
                                               :elapsedMs (:elapsed-ms result)
                                               :usage (dissoc usage :cost :unpriced)
                                               :costUsd cost}
                                        turn (assoc :turn turn)
                                        (some? files-changed) (assoc :filesChanged files-changed)
                                        checkpoint (assoc :checkpoint checkpoint)
                                        (contains? structured :value) (assoc :structuredOutput (json-safe (:value structured)))
                                        (:error structured) (assoc :structuredOutputError (:error structured)))})))))))

;; --- saved sessions, for an editor's import (byj-g5n.14) --------------------------

(def list-page
  "How many sessions one `session/list` answer holds; past it, `nextCursor`."
  50)

(defn- session-info
  "A saved session as ACP's `SessionInfo`: its title the session's name (the
  first title its recap gave it, or what a person renamed it: byj-cbu5), else
  the conversation's title, else the last question no other session put in
  (a team member's report is not its leader's title, byj-6psj.14), else its
  last question. The conversation's title as it stands, which each recap
  rewrites, is `_meta.brainyard.topic`, and the name `name` when it has one."
  [cwd {:keys [id updated-at conversation-title last-own-question last-question turn-count created-at model working-dir leader deleted-at]
        nm :name}]
  (let [held (persist/holder {:project-dir cwd} id)
        ;; where it worked, when not where it is kept: a workflow stage or a
        ;; team member in a worktree of the project (byj-cm4.6); :cwd stays
        ;; the project's, which a session/load finds it in
        elsewhere (when (and (string? working-dir) (not (str/blank? working-dir))
                             (not= (config/canonical-dir working-dir) (config/canonical-dir cwd)))
                    working-dir)]
    {:sessionId id
     :cwd cwd
     :title (some-> (or nm conversation-title last-own-question last-question) str/trim (str/replace #"\s+" " ") (clip 80))
     :updatedAt (some-> updated-at java.time.Instant/ofEpochMilli str)
     :_meta {:brainyard (cond-> {:turnCount (or turn-count 0)}
                          created-at (assoc :createdAt (str (java.time.Instant/ofEpochMilli created-at)))
                          ;; the model it last asked when it chose one of its
                          ;; own (`/model`), as a label; else it asks whatever
                          ;; opens it (byj-66y)
                          model (assoc :model model)
                          held (assoc :heldBy (str held))
                          elsewhere (assoc :workingDir elsewhere)
                          ;; deleted softly, listed for a client that asked (byj-djq)
                          deleted-at (assoc :deleted true :deletedAt deleted-at)
                          ;; the session leading it, a member's (byj-cm4.13)
                          leader (assoc :leader leader)
                          ;; its name, and what the conversation is about now (byj-cbu5)
                          nm (assoc :name nm)
                          (seq conversation-title) (assoc :topic conversation-title))}}))

(defn- delete-one!
  "Session `id` of the project at `cwd` deleted, as `session/delete` deletes
  one: closed first when this connection has it open, its rewind refs and the
  Claude Code and Codex sessions it delegated to with it. nil, or why not
  (another live process holds it, there is no such session)."
  [conn cwd id & [soft?]]
  (let [open (get-in @(:state conn) [:sessions id])]
    (when open
      (swap! (:state conn) update :sessions dissoc id)
      (sdk/close! open))
    (let [r (if soft?
              ;; deleted softly (byj-djq): marked, kept, nothing else touched
              (persist/soft-delete! {:project-dir cwd} id)
              (persist/delete! {:project-dir cwd} id))
          ;; one open here that never ran a turn is gone once closed
          ;; (`persist/prune-empty!`): deleted, as asked (byj-wb6)
          gone? (and open (:problem r) (not (.exists (persist/session-dir {:project-dir cwd} id))))]
      (cond
        (and (:problem r) (not gone?)) (:problem r)
        soft? nil
        :else
        (do
          ;; and what it kept to rewind: nothing goes back to a session there
          ;; is no more (RFC-069, byj-ayk)
          (changes/forget! {:project-dir cwd :working-dir cwd} id)
          ;; and the Claude Code and Codex sessions it delegated to: none left
          ;; orphaned, one running ended (byj-wb6)
          (delegates/forget-session! {:project-dir cwd :working-dir cwd} id)
          (swap! (:state conn) update :listed dissoc id)
          nil)))))

(defn- delete-session
  "ACP's `session/delete`: a saved session deleted, closed first when this
  connection has it open; refused while another live process holds it. The
  request names no project, so it is the one `session/list` listed the session
  in on this connection, else `_meta.brainyard.cwd`, else the directory byj
  runs in. With `_meta.brainyard.members` true, a leader's members go after it
  (byj-a9d): the sessions whose snapshot names it their leader and the stage
  sessions of the runs it ran, each deleted as it is, one another live process
  holds left; the answer's `_meta.brainyard.members` says `{deleted skipped}`.
  The run records, branches and worktrees are left. With
  `_meta.brainyard.soft` true it, and its members when asked, are deleted
  softly instead (byj-djq): marked in their `meta.edn`, kept, out of every
  list until undeleted (`_byj/session/undelete`) or deleted without it."
  [conn {:keys [sessionId] :as params}]
  (when-not (re-matches #"\d{13}-[0-9a-f]{8}" (str sessionId))
    (throw (rpc-error -32602 (str "a session id is <millis>-<8 hex>, not " sessionId))))
  (let [st @(:state conn)
        cwd (or (some-> (get-in st [:sessions sessionId]) :config :project-dir)
                (get-in st [:listed sessionId])
                (get-in params [:_meta :brainyard :cwd])
                (System/getProperty "user.dir"))
        soft? (true? (get-in params [:_meta :brainyard :soft]))
        members (when (true? (get-in params [:_meta :brainyard :members]))
                  (->> (concat (persist/members-of {:project-dir cwd} sessionId)
                               (workflow/stage-sessions-of cwd sessionId))
                       (remove #{(str sessionId)})
                       distinct vec))]
    (when-let [why (delete-one! conn cwd sessionId soft?)]
      (throw (rpc-error -32602 why)))
    (if (nil? members)
      {}
      (let [done (mapv (fn [id] [id (when (.exists (persist/session-dir {:project-dir cwd} id))
                                      (or (delete-one! conn cwd id soft?) :deleted))])
                       members)]
        {:_meta {:brainyard {:members {:deleted (vec (keep (fn [[id r]] (when (= :deleted r) id)) done))
                                       :skipped (vec (keep (fn [[id r]] (when (string? r) {:id id :why r})) done))}}}}))))

(defn- list-sessions
  "ACP's `session/list`: the project's saved sessions, newest first, less a
  snapshot that cannot be read. A session is saved when it starts, so one
  that has not run a turn yet is listed too (byj-y6a); one that never did and
  that no process has held for a day is removed first (`persist/prune-empty!`).
  byj keeps sessions per project, so the list is `cwd`'s, or the directory
  byj runs in. The cursor is the next page's offset. A session deleted softly
  (byj-djq) is left out, but with `_meta.brainyard.deleted` true, which lists
  it too, its row's `_meta.brainyard.deleted` true."
  [conn {:keys [cwd cursor] :as params}]
  (let [cwd (if (str/blank? (str cwd)) (System/getProperty "user.dir") cwd)
        from (if (str/blank? (str cursor))
               0
               (or (some-> (re-matches #"\d+" (str cursor)) parse-long)
                   (throw (rpc-error -32602 (str "not a cursor this agent gave: " cursor)))))
        _ (persist/prune-empty! {:project-dir cwd})
        all (->> (persist/summaries {:project-dir cwd} {:deleted? (true? (get-in params [:_meta :brainyard :deleted]))})
                 (remove :problem))
        page (->> all (drop from) (take list-page))]
    ;; session/delete names a session alone; the project is the one it was listed in
    (swap! (:state conn) update :listed merge (zipmap (map :id page) (repeat cwd)))
    (cond-> {:sessions (mapv #(session-info cwd %) page)}
      (< (+ from list-page) (count all)) (assoc :nextCursor (str (+ from list-page))))))

;; --- live sessions this process did not start (byj-g5n.11) -------------------------

(defn- project-config
  "The config of the project at `cwd`, for finding its sessions where its
  config keeps them."
  [cwd]
  (when (str/blank? (str cwd)) (throw (rpc-error -32602 "cwd is required")))
  (:config (config/load-config {:working-dir cwd :overrides {:project-dir cwd :working-dir cwd}})))

(defn- live-session
  "The live session `target` names in the project — id, prefix, label or name — or
  an error saying why there is none (`channel/find-session`)."
  [cwd target]
  (let [config (project-config cwd)
        found (channel/find-session config target)]
    (if (:error found)
      (throw (rpc-error -32602 (:error found)))
      [config found])))

(defn- live-row [{:keys [session-id live? label last-question ops owner-pid]}]
  {:sessionId session-id :live (boolean live?) :label label :lastQuestion last-question
   :pid (some-> owner-pid str) :ops (json-safe ops)})

(defn- live-handlers []
  {"_byj/live/list"
   (fn [_ {:keys [cwd all]}]
     {:sessions (mapv live-row (cond->> (channel/sessions (project-config cwd)) (not all) (filter :live?)))})
   "_byj/live/ask"
   (fn [_ {:keys [cwd sessionId question timeoutMs]}]
     (when (str/blank? (str question)) (throw (rpc-error -32602 "empty question")))
     (let [[_ s] (live-session cwd sessionId)
           ;; unset, the channel's own cap, :ask-timeout-ms (byj-ell5)
           wait (or timeoutMs (:ask-timeout-ms (project-config cwd) 300000))
           r (channel/request! (:ask-socket-path s) {:op :ask :question question :timeout-ms wait}
                               (+ 5000 wait))]
       (if (= :ok (:status r))
         {:sessionId (:session-id s) :answer (:answer r) :usage (json-safe (:usage r))
          :provider (some-> (:provider r) name) :model (some-> (:model r) str)}
         (throw (rpc-error -32603 (str (or (:error r) "no answer")))))))
   "_byj/live/send"
   ;; a turn put into it without waiting for its answer (byj-6psj.3): the
   ;; channel's `:inject :as :turn :await? false`, its sender a person — `from`'s
   ;; `user`, `name` and `role`, else the client that sent it — whom the session
   ;; names on the turn (RFC-043); a client follows the answer by `_byj/live/attach`
   (fn [conn {:keys [cwd sessionId text from]}]
     (when (str/blank? (str text)) (throw (rpc-error -32602 "empty text")))
     (let [[_ s] (live-session cwd sessionId)
           said (into {} (keep (fn [k] (when-let [v (not-empty (str (when (map? from) (get from k))))] [k v]))) [:user :name :role])
           who (or (not-empty said)
                   {:name (or (not-empty (str (get-in @(:state conn) [:client :clientInfo :name]))) "an ACP client")})
           r (channel/request! (:ask-socket-path s) {:op :inject :as :turn :text (str text) :await? false :from who} 15000)]
       (if (= :ok (:status r))
         {:sessionId (:session-id s) :queued true}
         (throw (rpc-error -32603 (str (or (:error r) "not queued")))))))
   "_byj/live/attach"
   (fn [conn {:keys [cwd sessionId events]}]
     (let [[_ s] (live-session cwd sessionId)
           id (str "attach-" (swap! (:next-id conn) inc))
           sid (:session-id s)
           {:keys [ack stop!]} (try (channel/subscribe! (:ask-socket-path s) (seq events)
                                                       (fn [{:keys [event payload]}]
                                                         (notify! conn "_byj/live/event"
                                                                  {:attachId id :sessionId sid
                                                                   :event (if (keyword? event) (subs (str event) 1) (str event))
                                                                   :payload (json-safe payload)})))
                                    (catch clojure.lang.ExceptionInfo e (throw (rpc-error -32603 (ex-message e)))))]
       (when-not (= :ok (:status ack)) (throw (rpc-error -32603 (str (or (:error ack) "could not subscribe")))))
       (swap! (:state conn) assoc-in [:attached id] stop!)
       ;; whether it is in a turn now, read after subscribing so a turn begun
       ;; between the two is told either way (byj-321x): its start went by
       ;; before the client attached; left out when the channel does not say
       (let [st (try (channel/request! (:ask-socket-path s) {:op :status} 5000) (catch Throwable _ nil))]
         (cond-> {:attachId id :sessionId sid}
           (= :ok (:status st)) (assoc :running (= :running (:state st)))))))
   "_byj/live/detach"
   (fn [conn {:keys [attachId]}]
     (when-let [stop! (get-in @(:state conn) [:attached attachId])]
       (stop!)
       (swap! (:state conn) update :attached dissoc attachId))
     {})})

;; --- a leader's team, driven by its client (byj-6psj.1) ------------------------------------

(def team-call-timeout-ms
  "How long a team call is waited for: a member started is waited for until it
  listens (`:team-spawn-timeout-ms`, 60 s), and one closed is given its grace."
  120000)

(defn- team-call
  "Team tool `tool` run with `args` in open session `sid` as the person's own
  `:<tool>` line (RFC-004): between its turns, through its gates, kept in its
  transcript and told its next turn, as a typed one is — so the members it
  starts are the session's background tasks, as when its model starts them,
  and no model turn runs. Refused while a turn runs, which it would wait on.
  The tool's result, or an error in its words."
  [conn sid tool args]
  (let [s (session-of conn sid)]
    (when (sdk/running? s)
      (throw (rpc-error -32602 (str "session " sid " is in the middle of a turn: ask again when it ends"))))
    (let [line (str ":" tool " " (pr-str (into {} (remove (comp nil? val)) args)))
          r (deref (sdk/submit! (assoc s :commands? true) line) team-call-timeout-ms ::late)
          said (str/join "\n" (keep (fn [[_ t]] (not-empty (str t))) (when (map? r) (:said r))))
          res (when (map? r) (get-in r [:direct :result]))]
      (cond
        (= ::late r) (throw (rpc-error -32603 (str tool " gave no answer in " (quot team-call-timeout-ms 1000) " s")))
        (:refused r) (throw (rpc-error -32602 (:refused r)))
        (:closed r) (throw (rpc-error -32602 (str "session " sid " closed")))
        (nil? (:direct r)) (throw (rpc-error -32602 (if (str/blank? said) (str tool " did not run") said)))
        (or (:error res) (:error-message res) (:hook-blocked res))
        (throw (rpc-error -32602 (str (or (:error res) (:error-message res) (str tool " was refused")))))
        :else res))))

(defn- team-handlers
  "`_byj/team/*` (RFC-032, RFC-053): a client's buttons on a session it holds —
  a team opened, a member started, work handed, a member or the team closed,
  the team brought back — each the `team$*` tool run as the person's own
  line, and where the team stands read from the roster and the session's
  tasks, so a client that asks often writes nothing in its transcript."
  []
  {"_byj/team/create"
   (fn [conn {:keys [sessionId name]}]
     (select-keys (team-call conn sessionId "team$create" {:name (not-empty (str name))}) [:team]))
   "_byj/team/spawn"
   (fn [conn {:keys [sessionId name agent provider model worktree]}]
     (json-safe (team-call conn sessionId "team$spawn" {:name (str name) :agent agent :provider provider :model model
                                                       :worktree (when (true? worktree) true)})))
   "_byj/team/assign"
   (fn [conn {:keys [sessionId member task]}]
     (json-safe (team-call conn sessionId "team$assign" {:member (not-empty (str member)) :task (str task)})))
   "_byj/team/close"
   (fn [conn {:keys [sessionId member]}]
     (json-safe (team-call conn sessionId "team$close" {:member (not-empty (str member))})))
   "_byj/team/resume"
   (fn [conn {:keys [sessionId member]}]
     (json-safe (team-call conn sessionId "team$resume" {:member (not-empty (str member))})))
   "_byj/team/status"
   (fn [conn {:keys [sessionId]}]
     (let [s (session-of conn sessionId)
           r (teams/status {:config (:config s) :task-registry (:task-registry s)})]
       (when (:error r) (throw (rpc-error -32602 (:error r))))
       (json-safe r)))})

(defn- open-saved!
  "`session/load` (`replay?`, its history sent first as updates) or
  `session/resume` (not): a saved session opened; one already open here is
  refused."
  [conn {:keys [sessionId] :as params} replay?]
  (saved-id! sessionId)
  (when (get-in @(:state conn) [:sessions sessionId])
    (throw (rpc-error -32602 (str "session " sessionId " is already open"))))
  (open! conn params {:resume sessionId :replay? replay?}))

(defn- with-its-commands
  "`answer`, that of a session just opened, followed by ACP's
  `available_commands_update`: the slash commands the session takes
  (`sdk/client-commands`), for the client to offer as they are typed, and one
  more each time they change. None for a session opened without `commands`,
  which refuses every command (byj-t0sf)."
  [conn sid answer]
  (with-meta answer
    {::answered
     (fn []
       (when-let [s (get-in @(:state conn) [:sessions sid])]
         (sdk/watch-commands!
          s
          (fn [commands]
            (update! conn sid {:sessionUpdate "available_commands_update"
                               :availableCommands (vec (for [{:keys [name description hint]} commands]
                                                         (cond-> {:name name :description description}
                                                           hint (assoc :input {:hint hint}))))})))))}))

(defn- acp-handlers
  []
  {"initialize"
   (fn [conn {:keys [protocolVersion] :as params}]
     (swap! (:state conn) assoc
            :extensions? (some? (get-in params [:_meta :brainyard]))
            :client (select-keys params [:clientInfo :clientCapabilities]))
     {:protocolVersion (min protocol-version (or protocolVersion protocol-version))
      :agentCapabilities {:loadSession true
                          :sessionCapabilities {:close {} :list {} :resume {} :delete {}}
                          :promptCapabilities {:image true :audio false :embeddedContext true}
                          :mcpCapabilities {:http false :sse false}
                          :_meta {:brainyard {:protocol extensions-version
                                              :extensions extensions}}}
      :agentInfo {:name "byj" :title "brainyard" :version (version/version)}
      :authMethods []})
   "authenticate" (fn [_ _] {})
   "session/new" (fn [conn params]
                   (let [r (open! conn params {})]
                     (with-its-commands conn (:sessionId r) r)))
   "session/load" (fn [conn params]
                    (with-its-commands conn (:sessionId params) (dissoc (open-saved! conn params true) :sessionId)))
   "session/resume" (fn [conn params]
                      (with-its-commands conn (:sessionId params) (dissoc (open-saved! conn params false) :sessionId)))
   "session/delete" delete-session
   ;; a session deleted softly listed again (byj-djq); `{sessionId cwd?}`, the
   ;; project the one session/list listed it in, else cwd
   "_byj/session/undelete"
   (fn [conn {:keys [sessionId cwd]}]
     (when-not (re-matches #"\d{13}-[0-9a-f]{8}" (str sessionId))
       (throw (rpc-error -32602 (str "a session id is <millis>-<8 hex>, not " sessionId))))
     (let [cwd (or (get-in @(:state conn) [:listed sessionId]) cwd (System/getProperty "user.dir"))
           r (persist/undelete! {:project-dir cwd} sessionId)]
       (when (:problem r) (throw (rpc-error -32602 (:problem r))))
       {}))
   ;; a session renamed (byj-cbu5): `{sessionId cwd? name}` — the name lists
   ;; show it by from now on, its recaps no longer changing it; answered
   ;; `{name}` as kept (trimmed, its spaces one, at most 80 characters). The
   ;; session may be open anywhere: its name is in its meta.edn, which a live
   ;; process holding it leaves alone
   "_byj/session/rename"
   (fn [conn {:keys [sessionId cwd] nm :name}]
     (when-not (re-matches #"\d{13}-[0-9a-f]{8}" (str sessionId))
       (throw (rpc-error -32602 (str "a session id is <millis>-<8 hex>, not " sessionId))))
     (let [cwd (or (get-in @(:state conn) [:listed sessionId]) cwd (System/getProperty "user.dir"))
           config (or (some-> (get-in @(:state conn) [:sessions sessionId]) :config) {:project-dir cwd})
           r (persist/name! config sessionId nm)]
       (when (:problem r) (throw (rpc-error -32602 (:problem r))))
       {:name (:name r)}))
   ;; a headless session another process holds closed (byj-ijad): `{sessionId
   ;; cwd?}` — a team's member or a workflow run's stage session, one a run left
   ;; running; its turn cancelled, then it is asked to close over its channel
   ;; and waited for, up to `:team-close-grace-ms`. Answered `{closed}`, false
   ;; while it is still ending. Refused for one held here (session/close is
   ;; that), one not live, and one that offers no `:close-session`: an ACP
   ;; server's or the person's own byj, which a person closes
   "_byj/session/close"
   (fn [conn {:keys [sessionId cwd]}]
     (when-not (re-matches #"\d{13}-[0-9a-f]{8}" (str sessionId))
       (throw (rpc-error -32602 (str "a session id is <millis>-<8 hex>, not " sessionId))))
     (when (get-in @(:state conn) [:sessions sessionId])
       (throw (rpc-error -32602 (str "session " sessionId " is held here: close it with session/close"))))
     (let [cwd (or (get-in @(:state conn) [:listed sessionId]) cwd (System/getProperty "user.dir"))
           config {:project-dir cwd}
           live #(let [s (channel/find-session config sessionId)] (when-not (:error s) s))
           row (live)]
       (cond
         (nil? row) (throw (rpc-error -32602 (str "session " sessionId " is not live: no process holds it")))
         (not (some #{:close-session} (:ops row)))
         (throw (rpc-error -32602 (str "session " sessionId " is not headless: whoever holds it (pid " (or (:owner-pid row) "?") ") closes it"))))
       (try (channel/cancel-turn config sessionId) (catch Throwable _ nil))
       (teams/close-sessions! {:config config} [{:session-id sessionId}])
       (let [deadline (+ (System/currentTimeMillis) (:team-close-grace-ms config 10000))]
         (loop []
           (cond (not (live)) {:closed true}
                 (> (System/currentTimeMillis) deadline) {:closed false}
                 :else (do (Thread/sleep 200) (recur)))))))
   ;; a session's environment (RFC-013, byj-tbku, byj-o2mg): `{sessionId
   ;; cwd? text? set? secret? reveal?}` — `text` writes the session's own
   ;; .env whole (empty removes it); `set` {name value-or-null} sets or
   ;; removes keys one by one, in its .secrets.env when `secret`; read at its
   ;; next turn's start. Answered with each key its files give (a fork's
   ;; parents' below its own), its kind, its layer and its value masked, the
   ;; problems they have, and the session's own .env's text when `reveal`
   ;; asks for it — a .secrets.env's text never
   "_byj/session/env"
   (fn [conn {:keys [sessionId cwd text reveal secret] :as params}]
     (when-not (re-matches #"\d{13}-[0-9a-f]{8}" (str sessionId))
       (throw (rpc-error -32602 (str "a session id is <millis>-<8 hex>, not " sessionId))))
     (let [cwd (or (get-in @(:state conn) [:listed sessionId]) cwd (System/getProperty "user.dir"))
           ;; an open session's own config: a worktree session keeps its
           ;; records, and its .env, in the worktree's folder of the home
           config (or (some-> (get-in @(:state conn) [:sessions sessionId]) :config)
                      {:project-dir cwd :working-dir cwd})
           f (persist/session-env-file config sessionId)
           sets (:set params)]
       (when (some? text)
         (when (str/includes? (str text) "\u0000") (throw (rpc-error -32602 "the text has a NUL")))
         (env-files/write! (if secret (env-files/secrets-beside f) f) text))
       (when (map? sets)
         (let [g (env-files/guarded)]
           (doseq [[k v] sets :let [k (name k)]]
             (when (contains? g k)
               (throw (rpc-error -32602 (str "a session's file cannot set " k))))
             (try (env-files/set-value! (if secret (env-files/secrets-beside f) f) k (when (some? v) (str v)))
                  (catch clojure.lang.ExceptionInfo e (throw (rpc-error -32602 (ex-message e))))))))
       (let [chain (persist/session-env-chain config sessionId)]
         (cond-> {:path (str f)
                  :secretsPath (str (env-files/secrets-beside f))
                  :keys (env-files/describe (:project-dir config) chain env-files/mask)
                  :problems (:problems (env-files/snapshot (:project-dir config) chain))}
           reveal (assoc :text (if (.isFile f) (slurp f) ""))))))
   "session/prompt" prompt!
   "session/list" list-sessions
   "_byj/turns/list" turns-list
   "_byj/session/history" session-history
   ;; the whole of a call's result its update cut (byj-5bgr): one sent live
   ;; this byj acp keeps, one replayed is read from the record's spill
   "_byj/tool/output"
   (fn [conn {:keys [sessionId toolCallId]}]
     (when-not (and (string? sessionId) (string? toolCallId))
       (throw (rpc-error -32602 "sessionId and toolCallId are required")))
     (let [{:keys [text path]} (get-in @(:state conn) [:outputs sessionId :by toolCallId])
           whole (or text
                     (when path (try (slurp path) (catch Throwable _ nil))))]
       (when-not whole
         (throw (rpc-error -32602 (str "no whole result is kept for call " toolCallId))))
       {:text whole :fullChars (count whole)}))
   ;; a share of the session (RFC-043, byj-p2q): `/share ARGS` run between its
   ;; turns — start [--target T] [--record], stop, pause, resume, kick USER,
   ;; record on|off, or none for who watches — answered with what it said. Its
   ;; sidecar is a background task of the session; the session must listen on
   ;; its channel (session/new's _meta.brainyard.channel)
   "_byj/share"
   (fn [conn {:keys [sessionId args]}]
     (let [s (session-of conn sessionId)
           args (str/trim (str args))]
       (when-not (:channel s)
         (throw (rpc-error -32602 (str "session " sessionId " does not listen on its channel: open it with _meta.brainyard.channel true"))))
       (when-not (re-matches #"[A-Za-z0-9:/_.,@ -]*" args)
         (throw (rpc-error -32602 "args: /share's own words")))
       ;; a turn the channel put in is answered there as it ends, a moment
       ;; before the session waits again: that moment is waited out
       (when (loop [n 0] (cond (not (sdk/running? s)) false (> n 40) true :else (do (Thread/sleep 50) (recur (inc n)))))
         (throw (rpc-error -32602 (str "session " sessionId " is in the middle of a turn: try again when it ends"))))
       (let [r (deref (sdk/command! s (str/trim (str "/share " args))) 60000 {:timeout true})
             said (str/join "\n" (keep (fn [[_ t]] (not-empty (str t))) (:said r)))]
         (cond
           (:timeout r) (throw (rpc-error -32603 "/share did not answer in a minute"))
           (:refused r) (throw (rpc-error -32602 (:refused r)))
           (:closed r) (throw (rpc-error -32602 (str "session " sessionId " closed")))
           :else {:message said}))))
   "_byj/turns/diff" turns-diff
   "_byj/turns/rewind"
   (fn [conn {:keys [sessionId turn end]}]
     (when-not (pos-int? turn) (throw (rpc-error -32602 "turn is a turn byj keeps: _byj/turns/list says which")))
     (run-turns-command! conn sessionId (str "/rewind " turn (when end " end"))))
   "_byj/turns/undoTurn"
   (fn [conn {:keys [sessionId turn]}]
     (when-not (pos-int? turn) (throw (rpc-error -32602 "turn is a turn byj keeps: _byj/turns/list says which")))
     (run-turns-command! conn sessionId (str "/undo-turn " turn)))
   "_byj/turns/undoRewind"
   (fn [conn {:keys [sessionId n]}]
     (when (and (some? n) (not (pos-int? n))) (throw (rpc-error -32602 "n is a rewind's number")))
     (run-turns-command! conn sessionId (str "/rewind undo" (when n (str " " n)))))
   "_byj/predict"
   (fn [conn {:keys [predictor signature inputs provider model cwd config]}]
     (let [field (fn [{:keys [name description schema]}]
                   (when (str/blank? (str name)) (throw (rpc-error -32602 "a signature field needs a name")))
                   [(keyword name) (cond-> {} description (assoc :desc description))
                    (try (schema/from-json-schema (or schema {:type "string"}))
                         (catch clojure.lang.ExceptionInfo e (throw (rpc-error -32602 (str name ": " (ex-message e))))))])
           defaults (:defaults @(:state conn))
           sig (when signature
                 (cond-> {:instructions (str (:instructions signature))
                          :inputs (mapv field (:inputs signature))
                          :outputs (mapv field (:outputs signature))}
                   (:strategy signature) (assoc :strategy (keyword (:strategy signature)))))
           r (try (sdk/predict {:project-dir (or cwd (System/getProperty "user.dir"))
                                :predictor predictor :signature sig
                                :inputs (into {} (for [[k v] inputs] [(keyword (name k)) v]))
                                :provider (or provider (:provider defaults))
                                :model (or model (:model defaults))
                                :config (config/from-json config)})
                  (catch clojure.lang.ExceptionInfo e
                    (throw (rpc-error -32602 (ex-message e)))))]
       {:predictorId (:predictor-id r)
        :paramsSource (json-safe (:params-source r))
        :outputs (json-safe (:outputs r))
        :reasoning (:reasoning r)
        :usage (json-safe (dissoc (:usage r) :cost :unpriced))
        :costUsd (:cost r)}))
   "session/close" (fn [conn {:keys [sessionId]}]
                     ;; ACP's sessionCapabilities.close: the session ended — its
                     ;; turn cancelled, its lock released, its MCP stopped
                     (let [s (session-of conn sessionId)]
                       (swap! (:state conn) update :sessions dissoc sessionId)
                       (sdk/close! s)
                       {}))
   "session/set_mode" (fn [conn {:keys [sessionId modeId]}]
                        (when-not (some #(= modeId (:id %)) modes)
                          (throw (rpc-error -32602 (str "unknown mode " modeId))))
                        (let [s (session-of conn sessionId)]
                          (try (sdk/set-mode! s modeId)
                               (catch clojure.lang.ExceptionInfo e
                                 (throw (rpc-error -32602 (ex-message e))))))
                        {})})

(defn handlers
  "ACP's methods, as byj answers them (RFC-053 'ACP's methods'), and byj's
  extensions."
  []
  (merge (acp-handlers) (live-handlers) (team-handlers)))

(defn notification-handlers []
  {"session/cancel" (fn [conn {:keys [sessionId]}]
                      (some-> (get-in @(:state conn) [:sessions sessionId]) sdk/cancel!))})

(defn close-sessions!
  "Every session closed: each turn cancelled, locks released, MCP stopped."
  [conn]
  (let [ss (vals (:sessions @(:state conn)))]
    (doseq [s ss] (swap! (:state s) assoc :closed? true) (sdk/cancel! s))
    (doseq [s ss] (sdk/close! s 10000))))

(defn end!
  "The client closed its end: our requests answered `{:closed true}`, every
  session closed — which answers the prompts waiting on them — and then, for
  up to `ms` (5 s), the client's requests still in flight are let finish, so
  a client that wrote its last request and closed still reads the answers."
  ([conn] (end! conn 5000))
  ([conn ms]
   (close-connection! conn)
   (doseq [[_ stop!] (:attached @(:state conn))] (try (stop!) (catch Throwable _ nil)))
   (close-sessions! conn)
   (let [until (+ (System/currentTimeMillis) ms)]
     (loop []
       (when (and (pos? @(:in-flight conn)) (< (System/currentTimeMillis) until))
         (Thread/sleep 10)
         (recur))))))

;; --- the process's stdio ---------------------------------------------------------

(ffi/defcfn ^:private c-read "read" [:int :pointer :int] :int :blocking)
(ffi/defcfn ^:private c-write "write" [:int :pointer :int] :int :blocking)
(ffi/defcfn ^:private c-dup "dup" [:int] :int)
(ffi/defcfn ^:private c-dup2 "dup2" [:int :int] :int)

(defn- write-fd!
  "Write all of `bytes` to `fd`."
  [fd ^bytes bytes]
  (let [n (alength bytes)
        buf (ffi/alloc (max 1 n))]
    (try
      (dotimes [i n] (ffi/write buf :uint8 (bit-and (aget bytes i) 0xff) i))
      (loop [off 0]
        (when (< off n)
          (let [w (c-write fd (if (zero? off) buf (ffi/slice buf off)) (- n off))]
            (when (pos? w) (recur (+ off w))))))
      (finally (ffi/free buf)))))

(defn- read-lines!
  "Read fd 0 until its end, calling `on-line` with each line (UTF-8, the
  newline dropped). Blocks; returns at EOF."
  [on-line]
  (let [cap 65536
        buf (ffi/alloc cap)
        pending (java.io.ByteArrayOutputStream.)]
    (try
      (loop []
        (let [n (c-read 0 buf cap)]
          (when (pos? n)
            (dotimes [i n]
              (let [b (ffi/read buf :uint8 i)]
                (if (= b 10)
                  (let [s (String. (.toByteArray pending) "UTF-8")]
                    (.reset pending)
                    (on-line s))
                  (.write pending (int b)))))
            (recur))))
      (when (pos? (.size pending)) (on-line (String. (.toByteArray pending) "UTF-8")))
      (finally (ffi/free buf)))))

(defn serve!
  "Serve ACP on this process's stdio until the client closes its end; then
  close every session and return. `defaults`: `:provider` `:model` `:agent`
  `:permission-mode` for a session that names none (`byj acp -p … -m …`)."
  [defaults]
  (let [out (c-dup 1)
        _ (c-dup2 2 1)                   ; fd 1 is stderr from here on
        lock (Object.)
        conn (connection (fn [line]
                           (locking lock
                             (write-fd! out (.getBytes (str line "\n") "UTF-8"))))
                         (handlers)
                         (notification-handlers))]
    (swap! (:state conn) assoc :defaults defaults)
    (read-lines! #(receive! conn %))
    (end! conn)))
