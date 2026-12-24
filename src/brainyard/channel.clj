;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.channel
  "The session channel (RFC-031): how one live session is asked something by
  another, or by a script — brainyard's `ask.sock` (`components/ask-channel`,
  `bases/agent-tui` `ask-handle-fn`).

  A live session listens at `<session-dir>/ask.sock` (`brainyard.unix-socket`,
  `0600`). A request that would change the session — `:ask`, `:inject :as
  :turn` — is never an interruption: it joins the session's own queue (at most
  10) and becomes an ordinary turn when the session is next waiting for input,
  handed over through the same seam as a background task's wakeup (RFC-019).
  When that turn ends, its answer goes back on the connection that asked.

  This namespace knows the requests and the queue. It does not know what a turn
  is: the session tells it when one starts (`turn-started!`), ends
  (`turn-ended!`), or never came (`settle-unanswered!`), and a front end takes
  the next request from it (`next-turn!`).

  brainyard's ops, replies and error strings are kept; what is added is the
  port's, and named as such:

    :ask     {:question :timeout-ms}   → {:status :ok :answer :usage :provider :model :agent}
             {… :lm :effort}           — the port's (byj-1wp1): the model, as provider/model,
                                         and the effort the turn asks, each blank for the
                                         session's own, applied as the turn is taken
                                         (`open!`'s `:ask-lm!`)
             {… :stage}                — the port's (byj-it5v): a workflow's stage, asked
                                         by its run, waits its own :timeout-ms over the
                                         session's :ask-timeout-ms
             {… :assignment true}      — the port's (byj-tsd3): a team's assignment, asked
                                         by its leader, waits its own :timeout-ms so too
             {… :handover true}        — the port's (byj-ell5): a task session$send handed
                                         over, waits its own :timeout-ms so too
    :withdraw {}                       → {:status :ok :withdrawn :cancelled} — the port's
                                         (byj-ohyx): the sender's queued requests taken back,
                                         its running one cancelled
    :inject  {:as :turn :text :await?} → {:status :ok :injected :turn :answer} or, with
                                         :await? false, {:status :ok :injected :turn :queued true}
    :status                            → {:status :ok :state :idle|:running :pending-turns
                                          :session-id :pid :frame-version :provider :model :agent}
    :cancel                            → {:status :ok :cancelled bool}
    :inject  {:as :note :text :from}   → {:status :ok :injected :note} (RFC-043)

  A request may carry `:from`, the asking session's id (the port's): the turn
  it becomes is shown with it. An injected turn's `:from` may instead be a
  person, `{:user :name :role}`, and it may need its owner's `:approval`
  (`:owner`, or `:consent` — no prompt, still marked): RFC-043, the share
  sidecar's."
  (:require [brainyard.tool-words :as tool-words]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [brainyard.claude-reach :as claude-reach]
            [brainyard.clock :as clock]
            [brainyard.codex-reach :as codex-reach]
            [brainyard.effect :as fx]
            [brainyard.events :as events]
            [brainyard.history :as history]
            [brainyard.persist :as persist]
            [brainyard.profile :as profile]
            [brainyard.projects :as projects]
            [brainyard.sandbox :as sandbox]
            [brainyard.tasks :as tasks]
            [brainyard.unix-socket :as us]
            [brainyard.worktree :as worktree]))

(def ops
  "What this channel answers, advertised in `meta.edn`."
  [:ask :inject :status :cancel :withdraw :subscribe :config :emit :mcp :rename-session])

(def not-ported
  "brainyard's ops that have no counterpart here, each with why — asked for,
  they say so rather than `unknown op`."
  {:fsm-status "not ported: this port has no finite-state machines, a session is a behaviour tree (RFC-002)"
   :a2a "not ported: A2A peers are not part of this port (RFC-018)"
   :new-session "not ported: a session here is its own process — start one with `jolt run:byj --serve` or team$spawn"
   :resume-session "not ported: a session here is its own process — resume one with `jolt run:byj --serve --resume ID`"
   :switch-session "not ported: switching sessions is the full-screen renderer's session list, not a request"})

(def frame-version
  "The version of this socket's frames — the requests, replies and `:subscribe`
  frames above. The port's, for a client outside this repository (the share
  sidecar, RFC-043), which reads it from `:status` or `meta.edn` and refuses a
  version it does not know rather than misreading one. Bumped when a frame's
  shape changes; a key added to a reply is not a change. 2: `:inject :as :note`,
  an injected turn's `:from` map and `:approval`, and the permission gate's
  `:permission/asked` and `:permission/decided` on `:subscribe` (RFC-043)."
  2)

(def max-subscriber-queue
  "brainyard's subscriber queue: past this many unsent events, more are
  dropped, so a slow subscriber never stalls the session."
  512)

(def max-queue
  "brainyard's `input queue` bound."
  10)

(def no-answer "no answer (turn cancelled or failed)")
(def closed "target session closed")

;; --- where -----------------------------------------------------------------------------

(defn- sha256-hex [^String s]
  (apply str (map #(format "%02x" (bit-and 0xff %))
                  (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8")))))

(defn socket-path
  "`<session-dir>/ask.sock`, or — when that is longer than `sun_path` holds —
  `<tmpdir>/by-<first 16 hex of sha256(session-id)>.sock`, brainyard's
  fallback. Deterministic, but a client reads the path from `meta.edn` rather
  than working it out."
  [config session-id]
  (let [p (.getPath (io/file (persist/session-dir config session-id) "ask.sock"))]
    (if (<= (count (.getBytes p "UTF-8")) (us/max-path-bytes))
      p
      (.getPath (io/file (or (System/getenv "TMPDIR") "/tmp")
                         (str "by-" (subs (sha256-hex (str session-id)) 0 16) ".sock"))))))

(defn meta-file [config session-id]
  (io/file (persist/session-dir config session-id) "meta.edn"))

(defn read-meta
  "A session's `meta.edn`, or {}."
  [config session-id]
  (let [f (meta-file config session-id)]
    (or (when (.isFile f) (try (edn/read-string (slurp f)) (catch Throwable _ nil))) {})))

(defn- write-meta! [config session-id m]
  (let [f (meta-file config session-id)]
    (.mkdirs (.getParentFile f))
    (spit f (pr-str (merge (read-meta config session-id) m)))))

;; --- the queue -------------------------------------------------------------------------

(defn- enqueue!
  "Add a request to the queue, or say why not."
  [{:keys [queue closed?]} entry]
  (cond
    @closed? {:status :error :error closed}
    :else (let [[before] (swap-vals! queue #(if (< (count %) max-queue) (conj % entry) %))]
            (if (< (count before) max-queue)
              nil
              {:status :error :error (str "input queue is full (max " max-queue ")")}))))

(defn- wait-reply
  "The reply to a queued request, or a timeout. A request that timed out is
  NOT withdrawn: its turn still runs later, as brainyard's does."
  [reply timeout-ms]
  (let [r (deref reply timeout-ms ::timeout)]
    (if (= ::timeout r)
      {:status :error :error (str "timed out after " timeout-ms "ms")}
      r)))

(defn- ask!
  [{:keys [config] :as ch} text timeout-ms from & [entry]]
  (if (str/blank? (str text))
    {:status :error :error "empty question"}
    (let [reply (promise)
          cap (:ask-timeout-ms config 300000)
          ;; a workflow's stage waits as long as its run says (byj-it5v): the
          ;; session may be held by a process that never raised its cap to the
          ;; stage's, as an ACP server holds a stage session the person opened;
          ;; so does a team's assignment, as long as its leader says (byj-tsd3),
          ;; and a task session$send handed over, as long as its sender says (byj-ell5)
          timeout (if (and (or (:stage entry) (:assignment entry) (:handover entry)) timeout-ms)
                    timeout-ms
                    (min cap (or timeout-ms cap)))]
      (or (enqueue! ch (merge {:op :ask} entry {:text (str text) :from from :reply reply}))
          (wait-reply reply timeout)))))

(defn sender-label
  "Who a request's `:from` names, for a person to read: a session's id as it
  is, a person (`{:user :name :role}`, RFC-043) as `Kim (coach)`; nil for none."
  [from]
  (cond
    (map? from) (let [who (or (not-empty (str (:name from))) (not-empty (str (:user from))) "someone")
                      role (:role from)]
                  (str who (when (and role (not= "" (str role))) (str " (" (name role) ")"))))
    (some? from) (str from)
    :else nil))

(def approval-ms
  "How long an injected turn's owner has to answer, by default — RFC-043's
  two minutes; `:share-inject-approval-ms` sets it."
  120000)

(def no-approver "this session has no one to approve an injected turn")

(defn- approve
  "nil when the injected turn `msg` may be queued, else the reply refusing it.
  `:approval :owner` asks the session's person through the `:approve!` it
  lent (`attach!`): `(approve! {:text :from :who :timeout-ms})` answers
  `:approved`, `:rejected`, `:expired`, or nil when no one is there to ask.
  `:consent` asks no one — a class's consent stands for it — but the turn is
  still marked (RFC-043)."
  [{:keys [config hooks]} msg]
  (case (some-> (:approval msg) keyword)
    nil nil
    :consent nil
    :owner (if-let [f (:approve! @hooks)]
             (let [ms (:share-inject-approval-ms config approval-ms)
                   r (try (f {:text (str (:text msg)) :from (:from msg) :who (sender-label (:from msg))
                              :timeout-ms ms})
                          (catch Throwable _ :rejected))]
               (case r
                 :approved nil
                 :expired {:status :error :error "approval expired"}
                 nil {:status :error :error no-approver}
                 {:status :error :error "rejected by the owner"}))
             {:status :error :error no-approver})
    {:status :error :error (str "unknown :approval " (pr-str (:approval msg)) " (:owner or :consent)")}))

(defn never-judged?
  "Is a forwarded prompt one only the person answers, whatever judges the
  leader's members' prompts (byj-go3k)? A profile write asked every time
  (`:every-time?`, byj-8b3), and an action the project's profile holds for the
  person (`:profile/axis`, `:held`): a model does not answer for the person
  what the person kept for themselves."
  [request]
  (boolean (or (:every-time? request) (:profile/axis request) (:held request))))

(defn judged-summary
  "What a judged prompt is about, in a line, for `:permission/judged`: its
  display, and a command it runs when the display does not say it — an
  approval pattern's display is the tool's name alone (`bash`)."
  [{:keys [display args]}]
  (let [d (str/trim (str display))
        c (some-> (:command args) str str/trim (str/replace #"\s+" " ") not-empty)
        c (when c (if (> (count c) 200) (str (subs c 0 200) "…") c))]
    (if (and c (not (str/includes? d c))) (str/trim (str d " " c)) d)))

(defn- judged
  "A member's forwarded prompt `request`, judged by the session on channel
  `ch` where it judges them (its `:judge-permission` hook, byj-go3k):
  `{:verdict :allow|:ask|:block :reason :question? :risk?}`, or nil — no
  judge, the config off, a prompt only the person answers, a judge that
  failed — and the person is asked as before."
  [ch request from member]
  (when-let [f (and (not (never-judged? request)) (:judge-permission @(:hooks ch)))]
    (let [v (try (f request {:from (some-> from str) :member member}) (catch Throwable _ nil))]
      (when (#{:allow :ask :block} (:verdict v)) v))))

(def ^:private judged-kept
  "How many verdicts a leader's model has not yet been told `judged-for`
  keeps, the newest: a member that floods its leader with prompts does not
  grow the leader's next notice without end."
  50)

(defonce ^:private judged-for
  ;; the verdicts each session of this process judged in its person's place
  ;; and its model has not yet been told, keyed by that session's id (byj-1z13)
  (atom {}))

(defn- keep-judged!
  [session-id v]
  (swap! judged-for update (str session-id)
         #(let [kept (conj (vec %) v)]
            (if (> (count kept) judged-kept) (subvec kept (- (count kept) judged-kept)) kept))))

(defn judged-told!
  "The verdicts session `config` names judged in its person's place since its
  model was last told — `{:member :summary :verdict :reason :decision :at}`,
  oldest first — and forgotten, so each is told once (byj-1z13). The judge
  runs in the session's channel handler, outside its turn: the turn takes
  these at its next step, as it takes a background task that landed."
  [config]
  (let [k (str (:session-id config))
        [before] (swap-vals! judged-for dissoc k)]
    (get before k)))

(defn handle
  "The reply to one request — `ask-handle-fn`. Blocks, for `:ask` and an
  awaited `:inject`, until the turn it became has ended or the timeout."
  [{:keys [queue running? session-id describe cancel!] :as ch} {:keys [op] :as msg}]
  (case op
    :ask (ask! ch (:question msg) (:timeout-ms msg) (:from msg) (select-keys msg [:lm :effort :stage :assignment :handover]))

    :inject
    (case (:as msg)
      :memory (let [f (:remember! @(:hooks ch))]
                (cond
                  (nil? f) {:status :error :error "this session keeps no memory store"}
                  (str/blank? (str (:content msg))) {:status :error :error "empty memory"}
                  :else (let [r (f (:slug msg) (:content msg))]
                          (if (:error r)
                            (assoc r :status :error)
                            {:status :ok :injected :memory :slug (:slug msg) :stored (:stored r)}))))
      :artifact {:status :error :error "not ported: :inject :as :artifact — this port has no live artifacts (RFC-017)"}
      ;; for people only (RFC-043): shown, recorded and published by the
      ;; session, and never a turn — nothing of it reaches the model
      :note (let [f (:note! @(:hooks ch))]
              (cond
                (str/blank? (str (:text msg))) {:status :error :error "empty note"}
                (nil? f) {:status :error :error "no session to note on yet"}
                :else (do (f (str (:text msg)) (:from msg))
                          {:status :ok :injected :note})))
      :turn (let [entry (cond-> {:op :inject} (:approval msg) (assoc :approval (keyword (:approval msg))))]
              (cond
                (str/blank? (str (:text msg))) {:status :error :error "empty question"}
                ;; the owner says yes before anything is queued
                :else
                (or (approve ch msg)
                    (if (false? (:await? msg))
                      (or (enqueue! ch (assoc entry :text (str (:text msg)) :from (:from msg)))
                          {:status :ok :injected :turn :queued true})
                      (let [r (ask! ch (:text msg) (:timeout-ms msg) (:from msg) entry)]
                        (if (= :ok (:status r))
                          {:status :ok :injected :turn :answer (:answer r)}
                          r))))))
      {:status :error :error (str "unsupported :inject :as " (pr-str (:as msg)) " (:turn, :note or :memory)")})

    :status (merge {:status :ok
                    :state (if @running? :running :idle)
                    :pending-turns (count @queue)
                    :session-id session-id
                    :pid (persist/own-pid)
                    :frame-version frame-version}
                   (when describe (describe)))

    :cancel {:status :ok :cancelled (boolean (when cancel! (cancel!)))}

    ;; the port's (byj-ohyx): what the sender queued, taken back — each asker
    ;; still waiting told so — and the running turn cancelled when it is the
    ;; sender's request; nothing of anyone else's. A workflow run that ends
    ;; sends it to its stage sessions, which an ACP server may hold
    :withdraw (let [from (:from msg)
                    mine? (fn [e] (and (some? from) (= from (:from e))))
                    [before] (swap-vals! queue #(vec (remove mine? %)))
                    gone (filter mine? before)]
                (doseq [e gone]
                  (when-let [r (:reply e)] (deliver r {:status :error :error "withdrawn by its sender"})))
                {:status :ok :withdrawn (count gone)
                 :cancelled (boolean (and @running? (mine? @(:in-flight ch)) cancel! (cancel!)))})

    ;; the session's effective config, secrets redacted: brainyard's read-only
    ;; `:config`, with each key's layer as this port records it (RFC-013)
    :config (if-let [f (:config-rows @(:hooks ch))]
              (let [rows (f)
                    q (some-> (:query msg) str str/lower-case not-empty)]
                (if q
                  {:status :ok :matches (vec (filter #(str/includes? (str (:key %)) q) rows))}
                  {:status :ok
                   :overrides (into (sorted-map) (for [{:keys [key value source]} rows :when (not= :default source)]
                                                   [key {:value value :source source}]))
                   :total (count rows)}))
              {:status :error :error "no session to read the config of yet"})

    ;; an event of the caller's, emitted on this session's bus: its hooks, its
    ;; subscribers and its event log see it
    :emit (let [f (:emit! @(:hooks ch))
                e (some-> (:event msg) keyword)]
            (cond (nil? f) {:status :error :error "no session to emit on yet"}
                  (nil? e) {:status :error :error ":event is required"}
                  :else (do (f e (:payload msg))
                            {:status :ok :emitted e :subscribers (count @(:subscribers ch))})))

    ;; the session's MCP servers, as /mcp shows them — read only
    :mcp (let [f (:mcp-rows @(:hooks ch))]
           (cond (nil? f) {:status :error :error "no session to ask yet"}
                 (not (contains? #{nil :list "list"} (:action msg)))
                 {:status :error :error "only :action :list — /mcp in the session changes servers"}
                 :else {:status :ok :servers (f)}))

    ;; brainyard's `:rename-session`: the session's name (byj-cbu5), changed as
    ;; /rename changes it and said to its front end the same. Its label stays:
    ;; that is the address a program finds it by, a team's TEAM/NAME (byj-7yhe).
    ;; `:label` is brainyard's word for the new name
    :rename-session (let [r (persist/name! (:config ch) session-id (or (:name msg) (:label msg)))]
                      (if (:problem r)
                        {:status :error :error (:problem r)}
                        (do (when-let [f (:emit! @(:hooks ch))] (f :session/renamed {:name (:name r)}))
                            {:status :ok :name (:name r)})))

    ;; brainyard's event stream: an ack, then a frame per event until the
    ;; subscriber goes away or the session closes
    :subscribe
    (let [wanted (some->> (:events msg) (map keyword) set not-empty)
          id (str (gensym "sub"))
          box (atom {:frames [] :dropped 0})]
      (swap! (:subscribers ch) assoc id {:events wanted :box box})
      (us/stream {:status :ok :subscribed (if wanted (vec (sort wanted)) :all)}
                 (fn [write! open?]
                   (try
                     (loop []
                       (when (and (open?) (not @(:closed? ch)))
                         (let [[{:keys [frames]}] (swap-vals! box assoc :frames [])]
                           (doseq [f frames] (write! f))
                           (when (empty? frames) (Thread/sleep 50))
                           (recur))))
                     (finally (swap! (:subscribers ch) dissoc id))))))

    ;; a member's permission prompt, asked of the person at THIS session's gate
    ;; (the port's: a headless member has no one of its own to ask). Where the
    ;; session judges its members' prompts (`:team-permission-judge?`, byj-go3k),
    ;; its judge decides first: allow and block answer the member, ask — or a
    ;; judge that fails — puts it to the person with what the judge wrote
    :permission (if (when-let [f (:bypass? @(:hooks ch))]
                      (try (f (:request msg)) (catch Throwable _ nil)))
                  ;; the leader runs in :bypass: nobody is asked, headless too (byj-br8z)
                  {:status :ok :allowed true}
                  (if-let [pf (:permission-fn ch)]
                    (let [who (or (:from-label msg) (:from msg) "another session")
                          req (:request msg)
                          {:keys [verdict reason question risk]} (judged ch req (:from msg) who)
                          said! (fn [decision]
                                  ;; kept for the leader's model, which the judge
                                  ;; decided for outside its turn (byj-1z13)
                                  (when verdict
                                    (keep-judged! session-id {:member (str who) :summary (judged-summary req)
                                                              :verdict verdict :reason reason :decision decision
                                                              :at (System/currentTimeMillis)}))
                                  ;; the session's bus, which ends in events/emit!
                                  (when-let [emit! (and verdict (:emit! @(:hooks ch)))]
                                    (try (emit! :permission/judged {:from (some-> (:from msg) str) :from-label who
                                                                :tool (some-> (or (:tool req) (some-> (:action req) name)) str)
                                                                :summary (judged-summary req) :verdict verdict
                                                                :reason reason :decision decision})
                                         (catch Throwable _ nil))))]
                      (case verdict
                        :allow (do (said! :allow) {:status :ok :allowed true})
                        :block (do (said! :deny) {:status :ok :denied true :reason (str "refused by the leader: " reason)})
                        (let [r (pf (cond-> (update req :display #(str "⇠ " who ": " %))
                                      (= :ask verdict) (assoc :explain {:question question :reason reason :risk risk})))]
                          (said! (if (:allowed r) :allow :deny))
                          (merge {:status :ok} (select-keys r [:allowed :denied :reason])))))
                    {:status :error :error "this session cannot ask a person for permission"}))

    ;; brainyard's process-level op, here for the one kind of session that
    ;; has no person to quit it: the headless host (`jolt run:byj --serve`)
    :close-session (if-let [close! (:close! ch)]
                     (do (close!) {:status :ok :closing session-id})
                     {:status :error :error "this session is not headless: a person closes it"})

    (if-let [why (not-ported op)]
      {:status :error :error why}
      {:status :error :error (str "unknown op: " (pr-str op))})))

;; --- the session's side ------------------------------------------------------------------

(defn next-turn!
  "The next request, as `{:text :from}`, for a front end to hand the session
  while it waits for input — or nil. From here until the turn ends it is the
  request being answered."
  [{:keys [queue in-flight closed? ask-lm!]}]
  (when-not @closed?
    (let [[before] (swap-vals! queue #(if (seq %) (subvec % 1) %))]
      (when-let [e (first before)]
        (reset! in-flight e)
        ;; an ask that names a model and effort has them put on the session
        ;; for its turn, and for the turns after until another names its own
        ;; (byj-1wp1): a workflow's stages, each asked on their role's
        (when (and ask-lm! (= :ask (:op e)) (or (contains? e :lm) (contains? e :effort)))
          (try (ask-lm! (:lm e) (:effort e)) (catch Throwable _ nil)))
        (select-keys e [:text :from :approval])))))

(defn injected-by
  "Who injected the turn being answered (`:inject :as :turn`), as the
  trajectory records it (RFC-043): a person's `{:user :name :role}`, a
  session's `{:session id}`, `{}` for neither — with the `:approval` it came
  under. nil for a turn nobody injected, an `:ask` included."
  [ch]
  (when-let [{:keys [op from approval]} (some-> ch :in-flight deref)]
    (when (= :inject op)
      (cond-> (cond (map? from) (select-keys from [:user :name :role])
                    (some? from) {:session (str from)}
                    :else {})
        approval (assoc :approval approval)))))

(defn- edn-safe
  "`x` as data any reader can take back: a value that is not — a function, an
  atom, an exception — is written as its string, as brainyard's `edn-safe`."
  [x]
  (walk/postwalk (fn [v]
                   (if (or (nil? v) (string? v) (number? v) (keyword? v) (symbol? v) (boolean? v)
                           (map? v) (vector? v) (set? v) (seq? v) (map-entry? v))
                     v
                     (str v)))
                 x))

(defn publish!
  "Hand event `e` to every subscriber that wants it. A subscriber that has
  fallen `max-subscriber-queue` behind loses the event rather than holding up
  the session that emitted it."
  [{:keys [subscribers session-id]} e data]
  (when (and subscribers (seq @subscribers))
    (let [frame (delay {:event e :sid session-id :payload (edn-safe data)})]
      (doseq [[_ {:keys [events box]}] @subscribers
              :when (or (nil? events) (contains? events e))]
        (swap! box (fn [{:keys [frames] :as b}]
                     (if (< (count frames) max-subscriber-queue)
                       (update b :frames conj @frame)
                       (update b :dropped inc))))))))

(defn attach!
  "The session running on this channel lends it what only a session has:
  `:config-rows` (its config, as `config/describe` rows, redacted), `:emit!`
  (its event bus), `:mcp-rows`, `:remember!` (its memory store), `:note!`
  (a note for people, RFC-043), `:judge-permission` (its members' forwarded
  prompts judged, byj-go3k: `(fn [request {:from :member}])` → a verdict, or
  nil where it does not judge them) and —
  when a person is there to ask — `:approve!` (an injected turn's approval)."
  [ch hooks]
  (when ch (reset! (:hooks ch) hooks))
  ch)

(defn pending?
  "Is a request waiting?"
  [{:keys [queue]}]
  (boolean (seq @queue)))

(defn turn-started! [{:keys [running?]}] (reset! running? true) nil)

(defn from-channel?
  "Is the line the session is handling one this channel handed over — a
  request still being answered? (byj-gly.282)"
  [ch]
  (boolean (some-> ch :in-flight deref)))

(defn- settle! [{:keys [in-flight]} reply]
  (let [[e] (reset-vals! in-flight nil)]
    (when-let [p (:reply e)] (deliver p reply))
    nil))

(defn turn-ended!
  "The turn ended with `result` (`agent/turn-result`'s shape): answer the
  request it came from, if it came from one. A cancelled or failed turn is
  brainyard's `no answer`."
  [{:keys [running? describe] :as ch} {:keys [answer terminated-by usage]}]
  (reset! running? false)
  (settle! ch (if (or (str/blank? (str answer)) (#{:cancelled :loop-error} terminated-by))
                {:status :error :error no-answer}
                (merge {:status :ok :answer answer :usage usage}
                       (when describe (describe))))))

(defn refuse!
  "Answer the request being handled with an error saying why it was not run
  (byj-gly.282)."
  [ch reason]
  (when ch
    (let [[e] (reset-vals! (:in-flight ch) nil)]
      (when-let [p (:reply e)] (deliver p {:status :error :error reason}))
      nil)))

(defn settle-unanswered!
  "The session is waiting for input again, and the request handed to it never
  became a turn — a slash command, an empty line — so it has no answer."
  [ch]
  (settle! ch {:status :error :error no-answer}))

;; --- opening and closing -----------------------------------------------------------------

(defn open!
  "Listen for this session. Returns the channel; one that could not listen —
  another process owns the socket, the platform has no unix sockets — carries
  `:problem` and takes no requests, and the session runs without it, as
  brainyard's does.

  opts: `:cancel!` cancels the running turn and says whether one was running;
  `:describe` returns `{:provider :model :agent}` for replies; `:close!`, a
  headless session's, ends it when asked (`:close-session`); `:label` names
  the session in `sessions`; `:permission-fn`, the session's own gate, answers
  a member's forwarded prompt (`:permission`); `:tmux-pane`, the terminal the
  session draws in as `[SOCKET,]PANE`, lets a share of it show its screen
  (RFC-043); `:ask-lm!`, `(f label effort)`, puts on the session the model
  and effort an `:ask` that names them asks, as `next-turn!` takes it
  (byj-1wp1) — a session without one answers on its own."
  [config session-id {:keys [cancel! describe close! label permission-fn tmux-pane ask-lm!]}]
  (let [ch {:config config :session-id session-id
            :queue (atom []) :in-flight (atom nil) :running? (atom false) :closed? (atom false)
            :cancel! cancel! :describe describe :close! close! :permission-fn permission-fn
            :ask-lm! ask-lm!
            :subscribers (atom {})
            ;; what the session running on this channel lends it (`attach!`)
            :hooks (atom {})
            :server (atom nil)}
        path (socket-path config session-id)]
    (try
      (reset! (:server ch) (us/serve! path #(handle ch %)))
      ;; every key, so a label from an earlier run does not outlive it
      (write-meta! config session-id {:ask-socket-path path
                                      ;; whose session it is, so a list of
                                      ;; them need not be read from one
                                      ;; project's folder (byj-7sp.1)
                                      :project-dir (persist/project-of config)
                                      :frame-version frame-version
                                      :ops (cond-> ops
                                             permission-fn (conj :permission)
                                             close! (conj :close-session))
                                      :label label
                                      :tmux-pane tmux-pane})
      (assoc ch :path path)
      (catch Throwable e
        (reset! (:closed? ch) true)
        (assoc ch :problem (str "no session channel: " (ex-message e)
                                ;; the profile's network rule is the Unix
                                ;; sockets' too (byj-1v78.42)
                                (when (sandbox/network-denied?)
                                  " — --sandbox-no-network denies Unix sockets too, so no other process reaches this session")))))))

(defn close!
  "Stop listening, and answer everything still waiting — queued or handed over
  — with brainyard's `target session closed`."
  [{:keys [closed? queue server] :as ch}]
  (when ch
    (reset! closed? true)
    (when-let [s @server] ((:stop! s)) (reset! server nil))
    (settle! ch {:status :error :error closed})
    (doseq [{:keys [reply]} (first (reset-vals! queue []))]
      (when reply (deliver reply {:status :error :error closed})))
    nil))

(defn request!
  "Ask the live session whose socket is at `path`: brainyard's client."
  [path msg & [timeout-ms]]
  (us/request! path msg timeout-ms))

(defn subscribe!
  "Subscribe to the events of the live session at `path` — all of them, or
  `events` — calling `(on-frame {:event :sid :payload})` for each. Returns
  `{:ack :stop! :done}` (`brainyard.unix-socket/stream!`)."
  [path events on-frame]
  (us/stream! path (cond-> {:op :subscribe} (seq events) (assoc :events (vec events))) on-frame))

;; --- finding a live session ------------------------------------------------------------

(defn- lock-pid [config id]
  (let [f (persist/lock-file config id)]
    (when (.isFile f)
      (some-> (try (edn/read-string (slurp f)) (catch Throwable _ nil)) :pid str))))

(defn- called
  "What a session goes by, from its `meta.edn`'s `label` and name `nm` and its
  snapshot `snap`: the `:label` a person picks it by (a headless member's given
  one, else its name, byj-cbu5, else its topic), and the two that may stand for
  it each on its own — the `:name`, which stays, and the `:topic`, what the last
  recap says the conversation is about — nil while it has none (byj-d7jd)."
  [label nm snap]
  (let [n (persist/clean-name nm)
        topic (:conversation-title snap)]
    {:label (or label n topic) :name n :topic topic}))

(def about-chars
  "The most characters of each text `session$list` says of a session or its
  project (byj-yy5m.1): a list of every project's puts other conversations in
  the asker's prompt, and is cut whole past `:max-output-chars`."
  {:last-question 160 :recap 200 :next-step 100 :goal 240})

(def closed-rows
  "The most rows `session$list :closed` gives, the newest (byj-yy5m.5): with the
  goals they fit `:max-output-chars`, and the rest are counted, `:older`."
  20)

(defn- brief
  "`s` on one line, cut to what `about-chars` gives `k`; nil when blank."
  [k s]
  (let [s (str/trim (str/replace (str s) #"\s+" " "))]
    (when-not (str/blank? s) (history/clip s (about-chars k)))))

(defn- own-question
  "The last question of snapshot `snap` its person asked: a turn someone else
  started says who (`:asked-by`, byj-2sk7), and is passed over."
  [snap]
  (let [turns (vec (:previous-turns snap))]
    (or (when (:asked-by (peek turns))
          (:question (last (remove #(or (:asked-by %) (:compacted %)) turns))))
        (:last-own-question snap)
        (:last-question snap))))

(defn- about
  "What tells the session of snapshot `snap` from others (byj-yy5m.1), read
  from what is on disk, with no model call: its person's last question, and
  its newest recap with the next step it names, each while it has one."
  [snap]
  (let [recaps (:recaps snap)
        ;; by turn: a map read back from EDN keeps no order
        {:keys [recap next-step]} (when (seq recaps) (val (apply max-key key recaps)))
        recap (brief :recap recap)
        next-step (brief :next-step next-step)]
    (cond-> {:last-question (brief :last-question (own-question snap))}
      recap (assoc :recap recap)
      next-step (assoc :next-step next-step))))

(defn sessions
  "Every session under the project that has ever listened, newest first:
  brainyard's `enriched-summaries` row — `:session-id :live? :owner-pid
  :ask-socket-path :ops` — with where it is kept (`:dir :project-dir`,
  `persist/location`), and what a person picks one by: the `:label` (its
  given label, else its name, else its topic), the `:name` and the `:topic`
  (the conversation's title) each on its own, nil while it has none, and the
  `:last-question`. Live means its lock names a running
  process and its socket is there to answer. `{:live-only? true}` leaves the
  others out before reading what they were (byj-cczg): every project's
  sessions are many, its live ones few. `{:about? true}` adds what tells one
  from another (`about`), its `:last-question` then its person's, cut."
  ([config] (sessions config nil))
  ([config {:keys [live-only? about?]}]
  (->> (persist/session-dirs config)
         (keep (fn [d]
                 (let [id (.getName d)
                       {:keys [ask-socket-path ops label] nm :name} (read-meta config id)]
                   (when ask-socket-path
                     (let [pid (lock-pid config id)
                           live? (boolean (and pid (persist/alive? pid) (.exists (io/file ask-socket-path))))
                           snap (when (or live? (not live-only?))
                                  (let [f (io/file d "session.edn")]
                                    (when (.isFile f) (persist/read-session config id))))
                           who (called label nm snap)]
                      (when (or live? (not live-only?))
                       (merge
                       {:session-id id
                        ;; where it is kept, as byj's protocol (byj-7sp.1)
                        :dir (.getCanonicalPath d)
                        :project-dir (persist/project-of config)
                        :live? live?
                        :owner-pid pid
                        :ask-socket-path ask-socket-path
                        :ops ops
                        :label (:label who)
                        :name (:name who)
                        :topic (:topic who)
                        ;; the session leading it, a member's (byj-cm4.13)
                        :leader (:leader snap)
                        :last-question (:last-question snap)
                        :updated-at (or (:updated-at snap) (.lastModified (io/file d "meta.edn")))}
                       (when about? (about snap)))))))))
         (sort-by #(- (or (:updated-at %) 0)))
         vec)))

(defn- self-of
  "`{:self {:session-id :label :name :topic}}`, the session `config` is of as
  `session$list` says it beside the others (byj-9s33): never one of its rows,
  since a session cannot ask itself. nil when `config` is of no session."
  [config]
  (when-let [id (:session-id config)]
    (let [{:keys [label] nm :name} (read-meta config id)]
      {:self (into {:session-id id} (called label nm (persist/read-session config id)))})))

(defn- other-checkouts
  "The other checkouts of the repository `config`'s project is in — a main
  checkout's linked worktrees, a worktree's main checkout and its siblings
  (`worktree/dirs`, read from git's files) — each a project of its own."
  [config]
  (let [p (persist/project-of config)]
    (remove #{p} (try (worktree/dirs p) (catch Throwable _ [])))))

(defn checkout-sessions
  "`sessions` of the repository's other checkouts (`other-checkouts`): a team
  member or a workflow stage working in a worktree has it as its project
  (byj-9f8), so its leader finds it there, and it finds its leader in the
  main checkout. Read only to find one, never listed with the project's own."
  [config]
  (mapcat #(sessions (assoc config :project-dir % :working-dir %)) (other-checkouts config)))

;; --- another project's sessions (byj-cczg) ------------------------------------------------

(def session-id-re
  "A byj session's id: unique across every project, so a full one names one session wherever it is kept."
  #"\d{13}-[0-9a-z]{8}")

(defn- project-of-record
  "What a row says of the project a session is kept for: its slug, name, kind and directory."
  [r]
  {:slug (:slug r) :name (:name r) :kind (name (projects/kind-of r)) :path (:path r)})

(defn- registered
  "The person's registered projects whose directory is there, not deleted (`projects/list-projects`)."
  []
  (remove #(or (:missing? %) (:deleted %)) (projects/list-projects (projects/projects-root))))

(defn projects-named
  "The registered projects `p` names: its slug, its name or its directory; `*`, every one (byj-cczg)."
  [p]
  (let [p (str/trim (str p))
        cp (projects/canonical-path p)]
    (if (= "*" p)
      (registered)
      (filter #(or (= p (:slug %)) (= p (:name %)) (= cp (:path %))) (registered)))))

(defn- own-projects
  "The directories `config`'s sessions are its own in: its project and the repository's other checkouts."
  [config]
  (set (cons (persist/project-of config) (other-checkouts config))))

(defn project-sessions
  "`sessions` (`opts`) of registered project record `r`, each row saying its `:project`, and `:elsewhere` when it is
  none of `config`'s own (`own-projects`): a session there is reached across projects, which asks first
  (`:session/other-project`, byj-cczg)."
  [config r & [opts]]
  (let [mine (own-projects config)]
    (mapv #(cond-> (assoc % :project (project-of-record r))
             (not (mine (:path r))) (assoc :elsewhere true))
          (sessions (assoc config :project-dir (:path r) :working-dir (:path r)) opts))))

(defn- listed
  "A row of `sessions` as `session$list` says it: when it was last at work, and
  the session leading it, a member's or an assistant's, when there is one."
  [row]
  (cond-> (select-keys row [:session-id :live? :label :name :topic :last-question :recap :next-step :project])
    (:updated-at row) (assoc :updated (clock/ago (:updated-at row)))
    (:leader row) (assoc :leader (:leader row))))

(defn- chosen
  "What `session$list` gives of `rows`, newest first and never the asker's own:
  the live ones, with `:all` the others too, with `:closed` only those no
  longer live, at most `closed-rows` of them and `:older` counting the rest
  (byj-yy5m.5). `{:older :count :sessions}`."
  [config {:keys [all closed]} rows]
  (let [rows (->> rows
                  (remove #(= (:session-id config) (:session-id %)))
                  (filter #(cond closed (not (:live? %)) all true :else (:live? %)))
                  (sort-by #(- (or (:updated-at %) 0))))
        ss (mapv listed (if closed (take closed-rows rows) rows))
        older (- (count rows) (count ss))]
    (merge (when (pos? older) {:older older}) {:count (count ss) :sessions ss})))

(defn- goals
  "What each of the registered projects `rs` with a row in `rows` is for, by
  slug: its profile's goal, once rather than on each row. A project with no
  profile has none."
  [rs rows]
  (let [shown (set (map #(get-in % [:project :slug]) rows))]
    (into {} (for [r rs
                   :when (shown (:slug r))
                   :let [g (brief :goal (:goal (try (profile/read-profile (:path r)) (catch Throwable _ nil))))]
                   :when g]
               [(:slug r) g]))))

(defn- elsewhere-sessions
  "The live sessions `target` may name outside `config`'s own projects: for a full session id, the one project whose
  folder of the home keeps it; for `PROJECT/label` (a label, an id or a prefix of one), PROJECT's — its slug, name or
  directory, which may be this one; else none. Each row says its project (`project-sessions`)."
  [config target]
  (cond
    (re-matches session-id-re target)
    (let [mine (own-projects config)]
      (->> (registered)
           (remove #(mine (:path %)))
           (filter #(.isDirectory (io/file (persist/sessions-dir (assoc config :project-dir (:path %) :working-dir (:path %)))
                                           target)))
           (mapcat #(project-sessions config % {:live-only? true}))))
    (str/includes? target "/")
    (let [[p _] (str/split target #"/" 2)]
      (mapcat #(project-sessions config % {:live-only? true}) (projects-named p)))))

(defn find-session
  "The live session `target` names — its id, the label it was given, its name
  (byj-7yhe), its topic while that is all it is listed by, or a prefix of its
  id, the first of these that any answers to — or `{:error}` saying why there
  is none, or which several there are: among the project's, else among
  the repository's other checkouts' (`checkout-sessions`, byj-9f8), else in
  another registered project (byj-cczg) by its full id, or as `PROJECT/label`
  (`elsewhere-sessions`), its row then `:elsewhere`. The session asking is
  never its own target. `hint` ends an error that a list would answer: how
  the asker lists sessions — the model and a person do it differently."
  [config target & [hint]]
  (let [target (str/trim (str target))
        mine (:session-id config)
        pick (fn [ss t]
               (let [live (remove #(= mine (:session-id %)) (filter :live? ss))
                     nm (persist/clean-name t)
                     those (fn [p] (seq (filter p live)))]
                 (or (those #(= t (:session-id %)))
                     ;; a label it was GIVEN, not the name or topic a row's
                     ;; :label stands in with: a program's address for it,
                     ;; which no one's naming of another session takes over
                     (those #(and (= t (:label %)) (not= t (or (:name %) (:topic %)))))
                     (those #(and nm (= nm (:name %))))
                     (those #(= t (:label %)))
                     (those #(str/starts-with? (:session-id %) t)))))
        qualified (second (str/split target #"/" 2))
        hits (or (pick (sessions config) target)
                 (when-not (str/blank? target) (pick (checkout-sessions config) target))
                 (when-not (str/blank? target)
                   (let [ss (elsewhere-sessions config target)]
                     (or (when (re-matches session-id-re target) (pick ss target))
                         (when-not (str/blank? qualified) (pick ss qualified))))))]
    (cond
      (str/blank? target) {:error (str "session is required" hint)}
      (= target mine) {:error "that is this session"}
      (empty? hits) {:error (str "no live session " (pr-str target) hint)}
      (next hits) {:error (str (pr-str target) " names " (count hits) " live sessions: "
                               (str/join ", " (map :session-id hits)))}
      :else (first hits))))

(defn report!
  "Tell live session `to` (an id, a prefix or a label, as `find-session` takes
  one) `text` from session `from` over its channel: a turn of its own, queued
  and its answer not waited for (`:as :turn`), or a note for its people
  (`:as :note`, RFC-043) — a team member's routine reporting to its leader
  (byj-6psj.5). The reply, or `{:status :error :error}` when `to` is not
  live or did not take it."
  [config to {:keys [as text from]}]
  (let [s (find-session config to)]
    (if-let [path (:ask-socket-path s)]
      (try (request! path (cond-> {:op :inject :as as :text (str text) :from from}
                            (= :turn as) (assoc :await? false))
                     10000)
           (catch Throwable e {:status :error :error (ex-message e)}))
      {:status :error :error (or (:error s) (str "no live session " to))})))

;; --- the model's side ------------------------------------------------------------------

(def ^:private tool-hint " — session$list names the live ones, with :project \"*\" every project's")

(defn- find-other
  "`find-session` for the model's session tools: its own id is refused with
  where its own turns and cost are (`session$analytics`), not only that it is
  this session (byj-ai5s)."
  [config target]
  (let [s (find-session config target tool-hint)]
    (if (and (:error s) (= (str/trim (str target)) (:session-id config)))
      {:error (tool-words/says "channel/self" {:session-id (:session-id config)})}
      s)))

(def ^:private usage-keys
  [:input-tokens :output-tokens :llm-calls :cache-read-tokens :cache-write-tokens :cost])

(defn spent!
  "What another session spent answering this one, counted as this session's:
  added to the SESSION's usage — the answer may land after the turn that asked
  has ended — and said as `:session.member/spent` for a front end that totals
  a session's cost. `/usage` and the footer then say what the team cost."
  [ctx session-id {:keys [usage]}]
  (when (seq usage)
    (let [u (select-keys usage usage-keys)]
      (when-let [mem (or (:parent-memory ctx) (:st-memory ctx))]
        (swap! mem update :usage #(merge-with + (or % {}) u)))
      (events/emit! ctx :session.member/spent {:session-id session-id :usage u :cost (:cost u 0.0)}))))

(defonce ^:private asked-of-members
  ;; what each session of this process last asked each other byj session,
  ;; keyed [asker member] — a team's assignment, a workflow's stage brief —
  ;; for the asker to judge that member's prompts by (byj-go3k)
  (atom {}))

(def asked-chars
  "How much of what a leader asked a member its judge is shown: a stage's
  brief is long, and its start says what the stage is for."
  2000)

(def ^:private asked-kept
  "How many asker-and-member pairs `asked-of` keeps, the newest."
  500)

(defn asked-of
  "What session `config` names last asked byj session `member` over its
  channel (`:ask`), as `{:question :at}`, or nil: the work a member's
  forwarded prompt is judged against (byj-go3k)."
  [config member]
  (get @asked-of-members [(str (:session-id config)) (str member)]))

(defn- ask-over
  "One request to the session `target` names, from this one. An `:ask` is
  kept as what this session last asked that one (`asked-of`)."
  [config target msg timeout-ms]
  (let [s (find-other config target)]
    (if (:error s)
      (assoc s :status :error)
      (do (when (and (= :ask (:op msg)) (:session-id s))
            (swap! asked-of-members
                   (fn [m]
                     (let [m (assoc m [(str (:session-id config)) (str (:session-id s))]
                                    {:question (let [q (str (:question msg))]
                                                 (if (> (count q) asked-chars) (str (subs q 0 asked-chars) "…") q))
                                     :at (System/currentTimeMillis)})]
                       ;; a long-lived process (byj acp) asks many stages: the newest kept
                       (if (> (count m) asked-kept)
                         (into {} (take asked-kept (sort-by (comp - :at val) m)))
                         m)))))
          (try (request! (:ask-socket-path s) (assoc msg :from (:session-id config)) timeout-ms)
               (catch Throwable e {:status :error :error (ex-message e)}))))))

(defn crosses-project?
  "Does `session` name a live byj session of another project than `config`'s own (`find-session`'s `:elsewhere`)?
  What `:effects-for` of the tools that hand it work says as `:session/other-project`, which the person's permission
  mode asks about (`:tool-ask-effects`, byj-cczg)."
  [config session]
  (boolean (and (not (str/blank? (str session)))
                (not (claude-reach/claude-target? session))
                (not (codex-reach/codex-target? session))
                (:elsewhere (find-session config session)))))

(defn- other-project-effect
  "A tool's `:effects-for`: `#{:session/other-project}` for a call whose `:session` is another project's."
  [config]
  (fn [{:keys [session]}] (when (crosses-project? config session) #{:session/other-project})))

(defn- session-param []
  [:session [:string {:desc (tool-words/description "session$* :session")}]])

(defn- claude-opts [config] {:home (:claude-home config)})
(defn- codex-opts [config] {:home (:codex-home config)})

(defn- target-of
  "What `session` names among the session tools' targets: `{:byj s}`, a byj
  session reached through its channel; `{:claude s}`, a live Claude Code
  session of this project (`brainyard.claude-reach`, byj-gly.429) — named
  `claude:…`; `{:codex s}`, a live Codex one (`brainyard.codex-reach`,
  byj-gly.430.5) — named `codex:…`; or either by an id or label no byj session
  has; or `{:error}`."
  [config session]
  (cond
    (claude-reach/claude-target? session)
    (let [c (claude-reach/find-session config session (claude-opts config))]
      (if (:error c) c {:claude c}))
    (codex-reach/codex-target? session)
    (let [c (codex-reach/find-session config session (codex-opts config))]
      (if (:error c) c {:codex c}))
    :else
    (let [s (find-other config session)]
      (if-not (:error s)
        {:byj s}
        (let [c (claude-reach/find-session config session (claude-opts config))]
          (if-not (:error c)
            {:claude c}
            (let [x (codex-reach/find-session config session (codex-opts config))]
              (if (:error x) s {:codex x}))))))))

(defn ask-session
  "`session$ask`: `question` asked of `session` — a byj session over its
  channel, or a live Claude Code or Codex one — waited for up to
  `timeout-ms`, what it spent counted as `ctx`'s session's. `:lm` and
  `:effort` (byj-1wp1), a workflow's: the model and effort a byj session
  asks for the turn, each blank for its own (`open!`'s `:ask-lm!`); a Claude
  Code or Codex session answers on its own. `:stage` (byj-it5v), a workflow's
  stage: a byj session waits `timeout-ms` whatever its own cap."
  [config ctx {:keys [session question timeout-ms] :as args}]
  (let [timeout (:ask-timeout-ms config 300000)
        t (target-of config session)]
    (cond
      (:error t) (assoc t :status :error)
      (:claude t) (fx/run-value!! (claude-reach/ask-task config (:claude t) question (or timeout-ms timeout)
                                                         (claude-opts config)))
      (:codex t) (fx/run-value!! (codex-reach/ask-task config (:codex t) question (or timeout-ms timeout)
                                                       (codex-opts config)))
      :else (let [r (ask-over config session (merge {:op :ask :question question :timeout-ms (or timeout-ms timeout)}
                                                    (select-keys args [:lm :effort :stage]))
                              (+ 5000 (or timeout-ms timeout)))]
              (spent! ctx session r)
              r))))

(defn ask-task!
  "`question` asked of byj session `session-id` over its channel as a
  background task of `ctx`'s, waited for up to `timeout-ms`, what it spent
  counted as `ctx`'s session's: `{:task-id :session-id :note}`. `extra` goes
  with the ask (`:assignment`, a team's, byj-tsd3; `:handover`,
  `session$send`'s, byj-ell5)."
  [config ctx session-id question timeout-ms & [extra]]
  (let [id (tasks/start!
            ctx {:name (str "ask " session-id ": " (subs (str question) 0 (min 60 (count (str question)))))
                 :job-type :session-ask
                 :task (fx/task-of
                        (fn [] (let [r (ask-over config session-id
                                                 (merge {:op :ask :question question :timeout-ms timeout-ms} extra)
                                                 (+ 5000 timeout-ms))]
                                 (spent! ctx session-id r)
                                 r)))})]
    {:task-id id :session-id session-id
     :note "its answer is this task's result: task$wakeup to be resumed when it lands"}))

(defn assign-task!
  "A team's assignment: `task` handed to byj session `session` (a member's
  id) as `ask-task!` does, waited for `:team-assign-timeout-ms` — a member's
  work takes minutes, past the channel's `:ask-timeout-ms` — and marked
  `:assignment`, so the member's channel waits it so long too (byj-tsd3).
  `{:error}` when `session` is no byj session here."
  [config ctx session task]
  (let [t (target-of config session)]
    (cond (:error t) t
          (not (:byj t)) {:error (str session " is no byj session: a team's member is one")}
          (nil? (:task-registry ctx)) {:error "no task registry here"}
          :else (ask-task! config ctx (:session-id (:byj t)) task
                           (:team-assign-timeout-ms config 3600000) {:assignment true}))))

(defn cancel-turn
  "The turn byj session `session` runs, cancelled over its channel:
  `{:status :ok :cancelled}`, or `{:status :error :error}`."
  [config session]
  (ask-over config session {:op :cancel} 10000))

(defn withdraw
  "What this session (`config`'s) asked of byj session `session` and is
  still queued there, taken back, and the turn it runs cancelled when it is
  this session's request (`:withdraw`, byj-ohyx): `{:status :ok :withdrawn
  :cancelled}`, or `{:status :error :error}`."
  [config session]
  (ask-over config session {:op :withdraw} 10000))

(defn commands
  "The session tools (the port's; brainyard's senders are its CLI and scripts):
  find the live sessions of this project, and ask one — waiting for the
  answer, or not. `session$send` does not wait: the reply is a background task
  of this session's (RFC-019), so `task$wakeup` resumes this session when it
  lands, and a leader hands work to several sessions at once.

  `session$start` is offered only with `start-session`, a front end's way to
  start a session beside this one (byj-gly.386): `(fn [{:keys [task]}])` →
  `{:session-id}` or `{:error}`. The full screen has one; a single inline or
  headless session has none, and then there is no such tool."
  ([config] (commands config nil))
  ([config {:keys [start-session]}]
  (let [timeout (:ask-timeout-ms config 300000)]
    (into
    [{:name "session$list" :kind :command
      :description (tool-words/description "session$list")
      :input-schema [:map [:all {:optional true} [:boolean {:desc (tool-words/description "session$list :all")}]]
                     [:closed {:optional true} [:boolean {:desc (tool-words/description "session$list :closed")}]]
                     [:project {:optional true} [:string {:desc (tool-words/description "session$list :project")}]]]
      :output-schema [:map [:self {:optional true} :any] [:sessions [:vector :any]] [:count :int] [:goals {:optional true} :any]
                      [:older {:optional true} :int]]
      :effects #{:fs/read}
      :fn (fn [{:keys [all closed project] :as args} _]
            (let [opts {:about? true :live-only? (not (or all closed))}]
              (if-not (str/blank? (str project))
                ;; another project's, or every one's (byj-cczg): byj sessions, each saying its project
                (let [rs (projects-named project)
                      found (chosen config args (mapcat #(project-sessions config % opts) rs))
                      gs (goals rs (:sessions found))]
                  (if (empty? rs)
                    {:sessions [] :count 0 :error (str "no registered project " (pr-str project) ": its slug, its name or its directory, or \"*\" every one")}
                    ;; the rows last, newest first across projects: past
                    ;; :max-output-chars it is the oldest that are cut, not
                    ;; the goals they are judged by (byj-yy5m.2)
                    (merge (self-of config) (when (seq gs) {:goals gs}) found)))
                (let [found (chosen config args (sessions config opts))
                      ;; only the live ones of these are known
                      others (when-not closed
                               (concat (claude-reach/sessions config (claude-opts config))
                                       (codex-reach/sessions config (codex-opts config))))
                      ss (into (:sessions found) others)]
                  (merge (self-of config) found {:count (count ss) :sessions ss})))))}
     {:name "session$status" :kind :command
      :description (tool-words/description "session$status")
      :input-schema [:map (session-param)]
      :output-schema [:map [:status :keyword]]
      :effects #{:fs/read}
      :fn (fn [{:keys [session]} _]
            (let [t (target-of config session)]
              (cond (:error t) (assoc t :status :error)
                    (:claude t) (claude-reach/status (:claude t) (claude-opts config))
                    (:codex t) (codex-reach/status (:codex t) (codex-opts config))
                    :else (ask-over config session {:op :status} 10000))))}
     {:name "session$ask" :kind :command
      :description (tool-words/description "session$ask" {:timeout timeout})
      :input-schema [:map (session-param)
                     [:question [:string {:desc (tool-words/description "session$ask :question")}]]
                     [:timeout-ms {:optional true} [:int {:desc (tool-words/description "session$ask :timeout-ms")}]]]
      :output-schema [:or [:map [:status :keyword] [:answer :string]] [:map [:status :keyword] [:error :string]]]
      :effects #{:session/send}
      :effects-for (other-project-effect config)
      :fn (fn [args ctx] (ask-session config ctx (select-keys args [:session :question :timeout-ms])))}
     {:name "session$send" :kind :command
      :description (tool-words/description "session$send")
      :input-schema [:map (session-param)
                     [:question [:string {:desc (tool-words/description "session$send :question")}]]]
      :output-schema [:or [:map [:task-id :string] [:session-id :string]] [:map [:error :string]]]
      :effects #{:session/send}
      :effects-for (other-project-effect config)
      :fn (fn [{:keys [session question]} ctx]
            (let [t (target-of config session)
                  s (or (:byj t) (:claude t) (:codex t) t)]
              (cond
                (:error s) s
                (str/blank? (str question)) {:error "question is required"}
                (nil? (:task-registry ctx)) {:error "no task registry here — session$ask waits instead"}
                ;; a Claude Code session's turn, typed into its terminal; refused
                ;; at once when nothing can reach it, not as a task that fails
                (and (:claude t) (not (:reachable? s)))
                {:error (tool-words/says "channel/commands" {:session-id (:session-id s) :why (:why s)})}
                (:claude t)
                (let [timeout (:claude-handover-timeout-ms config 1800000)
                      id (tasks/start!
                          ctx {:name (str "hand " (:session-id s) ": " (subs (str question) 0 (min 60 (count (str question)))))
                               :job-type :session-ask
                               :task (claude-reach/ask-task config s question timeout (claude-opts config))})]
                  {:task-id id :session-id (:session-id s)
                   :note "typed into that Claude Code session's terminal; its answer is this task's result: task$wakeup to be resumed when it lands"})
                ;; a Codex session's turn, typed into its tmux or queued (byj-gly.430.5)
                (:codex t)
                (let [timeout (:codex-handover-timeout-ms config 1800000)
                      id (tasks/start!
                          ctx {:name (str "hand " (:session-id s) ": " (subs (str question) 0 (min 60 (count (str question)))))
                               :job-type :session-ask
                               :task (codex-reach/ask-task config s question timeout (codex-opts config))})]
                  {:task-id id :session-id (:session-id s)
                   :note (str (if (= :tmux (:via s)) "typed into that Codex session's terminal" "queued to that Codex session")
                              "; its answer is this task's result: task$wakeup to be resumed when it lands")})
                ;; a byj session's turn: a task handed off takes minutes, past
                ;; the channel's :ask-timeout-ms, so it waits
                ;; :send-timeout-ms, marked so the receiver waits it too (byj-ell5)
                :else (ask-task! config ctx (:session-id s) question
                                 (:send-timeout-ms config 1800000) {:handover true}))))}
     {:name "session$cancel" :kind :command
      :description (tool-words/description "session$cancel")
      :input-schema [:map (session-param)]
      :output-schema [:map [:status :keyword]]
      :effects #{:session/send}
      :effects-for (other-project-effect config)
      :fn (fn [{:keys [session]} _]
            (let [t (target-of config session)]
              (cond (:error t) (assoc t :status :error)
                    (:claude t) {:status :error :error (str (:session-id (:claude t)) " is a Claude Code session: its turn is cancelled with Esc in its own terminal")}
                    (:codex t) {:status :error :error (str (:session-id (:codex t)) " is a Codex session: its turn is cancelled with Esc in its own terminal")}
                    :else (ask-over config session {:op :cancel} 10000))))}]
     (when start-session
       [{:name "session$start" :kind :command
         :description (tool-words/description "session$start")
         :input-schema [:map [:question [:string {:desc (tool-words/description "session$start :question")}]]]
         :output-schema [:or [:map [:session-id :string]] [:map [:error :string]]]
         :effects #{:session/send}
         :fn (fn [{:keys [question]} _]
               (if (str/blank? (str question))
                 {:error "question is required: the new session's first turn"}
                 (try (or (not-empty (start-session {:task (str question)}))
                          {:error "the session did not start"})
                      (catch Throwable e {:error (str "the session did not start: " (ex-message e))}))))}])))))

;; --- a member asks its leader --------------------------------------------------------

(def ^:private forwarded-keys
  ;; :every-time?, so the leader's gate does not answer a profile write from
  ;; an always given before (byj-8b3); :profile/axis and :held, so a leader
  ;; that judges its members' prompts leaves the profile's holds to the person
  ;; (byj-go3k), and :why, why the member's gate asked
  [:type :tool :display :pattern :args :effects :action :path :paths :every-time? :profile/axis :held :why :agent-mode])

(defn forwarding-permission-fn
  "A headless member's `:permission-fn`: each prompt goes to the session
  `leader` names, whose person answers it at their own gate (`:permission`).
  A leader that is gone, cannot ask, or does not answer within
  `:team-permission-timeout-ms` (five minutes) is a refusal, never a hang."
  [config leader label]
  (let [timeout (:team-permission-timeout-ms config 300000)]
    (fn [req]
      (let [s (find-session (dissoc config :session-id) leader)]
        (if (:error s)
          {:denied true :reason (str "no leader to ask: " (:error s))}
          (let [r (try (request! (:ask-socket-path s)
                                 {:op :permission :from (:session-id config) :from-label label
                                  :request (select-keys req forwarded-keys)}
                                 (+ timeout 5000))
                       (catch Throwable e {:status :error :error (ex-message e)}))]
            (if (:allowed r)
              {:allowed true}
              {:denied true :reason (or (:reason r) (some->> (:error r) (str "the leader could not be asked: "))
                                        "denied by the leader")})))))))

