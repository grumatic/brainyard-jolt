;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.agent-reach
  "What an agent can make happen when shared (byj-1wv.47): the agent as the
  headless session a share starts would run it. Its own namespace because
  both `byj agent` (main) and a session's `/share agent:NAME` (share-tools,
  which agent loads) ask it, and it builds a ctx through agent."
  (:require [clojure.string :as str]
            [brainyard.tool-words :as tool-words]
            [brainyard.agent :as agent]
            [brainyard.agents :as agents]
            [brainyard.llm :as llm]
            [brainyard.mcp :as mcp]
            [brainyard.permission :as permission]
            [brainyard.toolbox :as toolbox]))

(defn- unseen-mcp-tools
  "The tools config `c` lets an agent call of each enabled MCP server that
  is not running here — which tools a server has is known only once it
  runs — as stand-ins that may change something there: a tool the agent's
  `:tools` names is itself, a glob reaching the server's tools is the glob
  (the server's every tool for a wider one, `*` among them), each still
  hidden by what hides it (byj-1wv.115.42). A tool named that its server's
  spec says only reads (`:read-only-tools`) reads, as it will when the
  server runs (byj-1wv.115.44)."
  [c running]
  (for [[s spec] (mcp/enabled-specs c)
        :when (not (contains? running s))
        :let [prefix (str "mcp$" s "$")
              lit #(first (str/split % #"\*" 2))
              reaching (fn [g] (let [p (lit g)]
                                 (cond (not (str/includes? g "*")) (when (str/starts-with? g prefix) g)
                                       (str/starts-with? p prefix) g
                                       (str/starts-with? prefix p) (str prefix "*"))))
              stand-ins (if (empty? (:visible-tools c))
                          [(str prefix "*")]
                          (distinct (keep reaching (:visible-tools c))))]
        n stand-ins
        :when (agents/visible? c n)]
    {:name n
     :effects (if (contains? (set (map #(str prefix %) (:read-only-tools spec))) n) #{:mcp/call} #{:mcp/call :mcp/write})
     :mcp {:server s :unseen? true}}))

(defn spec-reach
  "Agent spec `a` — one the roster defines or one not yet written — as a
  headless session started as it would run: its tools resolved as that
  session resolves them (the persona's config, then the registry `make-ctx`
  builds, filtered), their reach (`agents/tool-reach`), and the names of
  those tools, `:tool-names` (byj-cdj9). nil `a` is byj's main agent, no
  persona."
  [config a {:keys [mcp-box seen memo] :or {seen #{}}}]
  (let [memo (or memo (atom {}))
        c (if a (agents/persona-config a config) config)
        ctx (agent/make-ctx {:config c :lm {:provider :mock :format :mock :model "mock"} :mcp-box mcp-box})
        running (set (keys (some-> mcp-box mcp/box-clients)))
        ;; a user tool does what its body's calls do — those it was
        ;; delegated past the allow list included — not only what its body
        ;; does itself, which is nothing: write-file in issue-refund's body
        ;; had left the agent granted it reading only (byj-payl.6)
        reachable (merge (:delegated-tools ctx) @(:tools ctx))
        ;; and the tools its body reaches, by name: one that runs bash is a
        ;; shell, as bash itself is — a diff reviewer whose git tool ran git
        ;; through bash checked as only reading (byj-z1s3)
        calls (fn calls [n seen]
                (let [t (get reachable n)]
                  (if (or (nil? t) (seen n) (not= :composite (:kind t)))
                    #{}
                    (reduce (fn [acc c] (into (conj acc c) (calls c (conj seen n)))) #{} (:calls t)))))
        whole (fn [t] (if (= :composite (:kind t))
                        (assoc t :effects (toolbox/effects reachable (:name t) #{})
                                 :reaches (calls (:name t) #{}))
                        t))
        tools (map whole (concat (vals @(:tools ctx)) (unseen-mcp-tools c running)))
        own (agents/tool-reach tools {:bash-allow-commands (:bash-allow-commands c)
                                       :bash-deny-commands (:bash-deny-commands c)
                                       :every-tool? (nil? a)})
        ;; the agents it hands work to that write: a specialist may be given
        ;; what its caller was not (RFC-018), so a desk that hands refunds on
        ;; writes them (byj-payl.6). Each agent's reach once a report, and an
        ;; agent already on the way is not asked again. byj's main agent
        ;; reaches every tool already.
        roster (delay (:agents (agents/load-agents config)))
        child (fn [cn ca]
                (or (get @memo cn)
                    (let [r (spec-reach config ca {:mcp-box mcp-box :seen (conj seen (:name a)) :memo memo})]
                      (swap! memo assoc cn r)
                      r)))
        through (when a
                  (vec (sort (for [n (:hands-off own)
                                   :let [[_ cn] (re-matches #"agent\$(.+)" n)]
                                   :when (and cn (not= cn (:name a)) (not (seen cn)))
                                   :let [ca (first (filter #(= cn (:name %)) @roster))]
                                   :when (and ca (= :writes (:level (child cn ca))))]
                               n))))]
    (cond-> (assoc own :writes-through (vec through)
                   :tool-names (vec (sort (distinct (map :name tools)))))
      (and (seq through) (not (#{:every-tool :writes} (:level own)))) (assoc :level :writes))))

(defn agent-reach
  "Agent `nm` as a headless session started as it would run — what a shared
  agent's callers reach (byj-1wv.47): `spec-reach` of its spec, the
  permission mode in force, the model and the project. \"default\" is byj's
  main agent, no persona. nil for an agent this project does not have.

  The MCP servers its session would start count too (byj-1wv.115.42): the
  tools of those running in `mcp-box`, a session's own, as they are, and
  those of any other as `unseen-mcp-tools` — never left out because no
  server runs where the reach is asked."
  ([config nm] (agent-reach config nm nil))
  ([config nm {:keys [mcp-box]}]
   (let [default? (= "default" nm)
         a (when-not default? (first (filter #(= nm (:name %)) (:agents (agents/load-agents config)))))]
     (when (or default? a)
       (let [mode (or (:permission-mode config) :auto)]
         (merge (dissoc (spec-reach config a {:mcp-box mcp-box}) :tool-names)
                {:name nm
                 :description (if default? "byj's main agent: every tool, no persona" (str (:description a)))
                 :permission-mode mode
                 :resolved-mode (permission/resolve-mode mode)
                 :model (str (or (some-> (:lm a) (#(if (map? %) (llm/lm-label %) %))) (:default-lm config)))
                 :project-dir (str (or (:project-dir config) (:working-dir config)))}))))))

(defn spec-of
  "An agent spec as a program writes it in JSON (byj-cdj9) — `name`,
  `description`, `instruction`, `tool-context`, `tools`, `deny-tools`,
  `max-iterations`, `config` — as the map `agent.edn` and its sidecars make:
  keys as keywords, `config`'s too, nothing else changed."
  [m]
  (let [kw (fn [x] (if (map? x) (into {} (map (fn [[k v]] [(keyword (name k)) v])) x) x))
        a (kw m)]
    (cond-> a (map? (:config a)) (update :config kw))))

(defn- reaching?
  "Does glob `g` of an agent's `:tools` reach something: a tool of the
  registry `names` holds, or an enabled MCP server's tools, which are known
  only once it runs — a glob under `mcp$<server>$`, or one wider than it."
  [g names servers]
  (let [lit (first (str/split g #"\*" 2))]
    (boolean (or (some #(permission/glob-match? g %) names)
                 (some (fn [s] (let [prefix (str "mcp$" s "$")]
                                 (or (str/starts-with? g prefix)
                                     (and (str/includes? g "*") (str/starts-with? prefix lit)))))
                       servers)))))

(defn blocked-calls
  "Each user tool agent `a` may call whose body — or a user tool it calls in
  turn — calls a tool `a` cannot reach even by delegation: one its
  `:deny-tools`, a caller's hidden set or an MCP server's `:hide-tools` hides
  (`agents/delegable?`), or none there is. The call would fail at run time
  with 'no tool named …', and nothing had said so before (byj-payl.4).
  `[{:tool :calls}]`, sorted."
  [config a]
  (let [c (agents/persona-config a config)
        ctx (agent/make-ctx {:config c :lm {:provider :mock :format :mock :model "mock"}})
        visible @(:tools ctx)
        reachable (merge (:delegated-tools ctx) visible)
        closure (fn closure [n seen]
                  (let [t (get reachable n)]
                    (if (or (nil? t) (seen n) (not= :composite (:kind t)))
                      #{}
                      (reduce (fn [acc callee]
                                (into (conj acc callee) (closure callee (conj seen n))))
                              #{} (:calls t)))))]
    (vec (sort-by :tool
                  (for [[n t] visible
                        :when (= :composite (:kind t))
                        :let [missing (sort (remove #(contains? reachable %) (closure n #{})))]
                        :when (seq missing)]
                    {:tool n :calls (vec missing)})))))

(defn check
  "An agent spec checked before anyone writes it (byj-cdj9), as `byj agent
  check` says it: `:valid` and its `:errors` (what loading it would report),
  whether an agent of its name is already defined here (`:exists`, and
  where: `:defined-in`), its reach and the tools it resolves to as a session
  started as it would run them (`spec-reach`), and `:unmatched` — each glob
  of its `:tools` that reaches no tool, skill or enabled MCP server here, a
  connector not set up or a skill not installed, which would otherwise be
  silently nothing. `:tool-names` and `:unmatched` are empty for an invalid
  spec. A spec that names its directory (`:dir`, a saved agent's or a
  draft's scratch copy) has its own tools there loaded, matched and reached,
  as its turns load them (byj-z1s3)."
  [config spec & [{:keys [mcp-box]}]]
  (let [nm (str (:name spec))
        parsed (agents/parse-agent nm spec)
        a (:agent parsed)
        defined (first (filter #(= nm (:name %)) (:agents (agents/load-agents config))))
        base {:name nm
              :valid (some? a)
              :errors (vec (:problems parsed))
              :exists (some? defined)}
        base (cond-> base defined (assoc :defined-in (str (or (:dir defined) (:source defined)))))]
    (if-not a
      (assoc base :tool-names [] :unmatched [])
      (let [whole (spec-reach config nil {:mcp-box mcp-box})
            servers (map first (mcp/enabled-specs config))
            reach (spec-reach config a {:mcp-box mcp-box})]
        (merge base reach
               ;; its own tools are its own reach's, loaded from its directory
               ;; when the spec names one (:dir), not the session's (byj-z1s3)
               {:unmatched (vec (remove #(reaching? % (concat (:tool-names whole) (:tool-names reach)) servers)
                                        (map str (:tools a))))
                :blocked-calls (blocked-calls config a)})))))

(defn summary
  "What callers of a shared agent can make it do, in a line a person is
  asked over: what it can do, and what asks first."
  [{:keys [level writes shell network hands-off services service-writes permission-mode reads-anywhere] nm :name}]
  (str "share agent:" nm " — callers can make it "
       (if (= :every-tool level)
         "use every tool byj has"
         (str/join ", " (remove nil? [(cond (= :none level) "answer from what it is told, with no tool"
                                             reads-anywhere "read any file on this machine"
                                             :else "read files")
                                      (when (seq writes) (str "write files (" (str/join ", " writes) ")"))
                                      (when shell (if (:any shell) "run any command" (str "run only " (str/join ", " (:programs shell)))))
                                      (when (seq network) (str "reach the network (" (str/join ", " network) ")"))
                                      (when (seq hands-off) (str "hand work on (" (str/join ", " hands-off) ")"))
                                      (when (seq services)
                                        (str "use " (str/join ", " services) " with the connection you gave it"
                                             (when (seq service-writes) (str " and change things there (" (str/join ", " service-writes) ")"))))])))
       (if (#{:auto-approve :bypass} permission-mode)
         (str "; nothing asks first: this project runs " (name permission-mode))
         (tool-words/says "agent-reach/summary"))))
