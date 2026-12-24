;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.mcp
  "MCP servers as tools (RFC-024) — brainyard's `agent/mcp/{client,integration,
  permission}.clj`, stdio only.

  An MCP server is a subprocess speaking newline-delimited JSON-RPC 2.0 on its
  stdin and stdout. Its tools become ours, named `mcp$<server>$<tool>`, and from
  the loop's point of view they are tools like any other: listed, gated, traced.

  Three things about the transport are not optional, and each cost a probe to
  learn:

  - **Reads are raw bytes.** `clojure.java.io/reader` over a subprocess stream
    delivers nothing until the process exits (`fx/streaming-process`), so
    `.readLine` on a long-lived server blocks forever. brainyard uses a
    `BufferedReader` and is fine on the JVM; here it hangs (divergence
    `mcp-reads-raw-bytes`).
  - **Responses are matched by `:id`.** A server may interleave notifications
    with replies — the reference server sends `notifications/tools/list_changed`
    before answering `tools/list` — so reading the next line and calling it the
    answer is wrong.
  - **One request at a time, per server.** brainyard has the calling thread
    drain the pipe until it sees its own id, which works only while calls never
    overlap. A lock per client costs three lines and removes the hazard.

  Only stdio is ported. A remote server is still reachable by spawning
  `npx -y mcp-remote <url>`, which is what brainyard's own HTTP seeds do
  (divergence `mcp-is-stdio-only`)."
  (:require [brainyard.user-home :as user-home]
            [brainyard.permission :as permission]
            [brainyard.tool-words :as tool-words]
            [brainyard.base64 :as base64]
            [brainyard.context :as context]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.effect :as fx]
            [brainyard.env-files :as env-files]
            [brainyard.sandbox :as sandbox]
            [brainyard.version :as version]
            [brainyard.json :as json]
            [jolt.process :as p]))

(def protocol-version "2024-11-05")

;; --- the wire ------------------------------------------------------------------

(defn- send!
  "One JSON-RPC message, newline-terminated, UTF-8. brainyard wraps its streams
  without naming a charset and gets the platform default; jolt's strings are
  codepoint-indexed, so it is named here."
  [client msg]
  (let [os (:out-stream client)]
    (.write os (.getBytes (str (json/write-str msg) "\n") "UTF-8"))
    (.flush os)))

(defn- read-message
  "One line from the server, decoded, or `:timeout`/`:eof`.

  Raw bytes split on the byte `0x0A`, as `fx/streaming-process` does and for the
  same reason: a reader over this stream would buffer until the process exits.
  `0x0A` cannot appear inside a UTF-8 sequence, so a line is never cut through a
  character."
  [client deadline]
  (let [is (:in-stream client)
        buf (byte-array 1)
        baos (java.io.ByteArrayOutputStream.)]
    (loop []
      (cond
        (> (System/currentTimeMillis) deadline) :timeout
        :else (let [n (try (.read is buf) (catch Throwable _ -1))]
                (cond
                  (neg? n) :eof
                  (= 10 (aget buf 0)) (let [s (String. (.toByteArray baos) "UTF-8")]
                                        (try (json/read-str s)
                                             (catch Throwable _ {::unparseable s})))
                  :else (do (.write baos (int (aget buf 0))) (recur))))))))

(def stderr-grace-ms
  "How long a death may take to become one. A server that has broken the pipe
  is on its way out, but writing its reason and exiting races the client's next
  request — so the reason arrives a moment after the failure does."
  250)

(def stderr-lines-kept
  "How many of its latest stderr lines a server's client keeps."
  50)

(defn- read-stderr!
  "Read a server's stderr AS IT ARRIVES, raw bytes split on 0x0A as
  `read-message` reads stdout: each line into `lines`, the latest
  `stderr-lines-kept`, and to `on-line`; `eof` delivered when the stream
  ends. Read only once the server had died, its stderr was seen by no one
  while it ran — mcp-remote's sign-in URL above all, printed where it could
  not open a browser (byj-6xl.6)."
  [^java.io.InputStream is lines on-line eof]
  (let [buf (byte-array 1)
        baos (java.io.ByteArrayOutputStream.)
        line! (fn []
                (let [l (str/replace (String. (.toByteArray baos) "UTF-8") #"\r$" "")]
                  (.reset baos)
                  (swap! lines #(vec (take-last stderr-lines-kept (conj % l))))
                  (when on-line (try (on-line l) (catch Throwable _ nil)))))]
    (try
      (loop []
        (let [n (try (.read is buf) (catch Throwable _ -1))]
          (when-not (neg? n)
            (if (= 10 (aget buf 0)) (line!) (.write baos (int (aget buf 0))))
            (recur))))
      (when (pos? (.size baos)) (line!))
      (finally (deliver eof true)))))

(defn stderr-lines
  "What a server's client has read of its stderr, the latest lines."
  [client]
  (some-> (:stderr-lines client) deref))

(defn- stderr-tail
  "The last few lines the server wrote to stderr, or nil.

  They are read as they arrive (`read-stderr!`). A death reported without
  them says only that the server stopped, never why (`byj-gly.72`).

  **Every caller is already reporting a death**, which is what makes a bounded
  wait right here and nowhere else. Without one the diagnostic is a race: the
  server writes `FATAL: missing API key …` and exits while the client is
  failing its next request, so on an idle machine the reason arrives and on a
  busy one it does not — silently, and exactly when it is most wanted
  (`byj-gly.92`, caught by `dev/flake-hunt.sh`)."
  [client]
  (try
    ;; a death's reason is written as it exits: give the reader its moment
    ;; to reach the end, as the stream used to be waited for
    (when-not (= ::running (deref (:proc client) stderr-grace-ms ::running))
      (some-> (:stderr-eof client) (deref stderr-grace-ms nil)))
    (let [ls (remove str/blank? (stderr-lines client))]
      (when (seq ls) (str/join "\n" (take-last 5 ls))))
    (catch Throwable _ nil)))

(defn- with-stderr [client msg]
  (if-let [tail (stderr-tail client)] (str msg " — stderr: " tail) msg))

(defn- stopped
  "The reply a dead server produces, in the shape a live one's error has."
  [client]
  {:error {:code -1 :message (with-stderr client "the server stopped")}})

(defn- answer-request!
  "Answer a request the server makes of us while we wait (byj-ahf.20):
  `elicitation/create` by `ask` — `(ask params)` → the result, `{:action
  \"accept\"|\"decline\"|\"cancel\" :content {}}` — declined where there is
  none; `ping` with nothing; anything else as not found. A server left
  without an answer would wait on us as we wait on it."
  [client {:keys [id method params]} ask]
  (let [result (case method
                 "elicitation/create" {:result (if ask
                                                 (try (ask params) (catch Throwable _ {:action "cancel"}))
                                                 {:action "decline"})}
                 "ping" {:result {}}
                 {:error {:code -32601 :message (str "byj answers no " method)}})]
    (try (send! client (merge {:jsonrpc "2.0" :id id} result))
         (catch Throwable _ nil))))

(defn- await-id
  "Read until the reply carrying `id`. Notifications and stray replies are
  skipped — a server interleaves them with answers — and a request the
  server makes meanwhile is answered (`answer-request!`), by `ask` when it
  is an elicitation."
  [client id timeout-ms & [ask]]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [m (read-message client deadline)]
        (cond
          ;; the stream ended or the deadline passed — say which, in words a
          ;; model can act on rather than a code it cannot
          (= :eof m) (stopped client)
          (= :timeout m) {:error {:code -1 :message (str "no reply within " timeout-ms "ms")}}
          (keyword? m) {:error {:code -1 :message (name m)}}
          (::unparseable m) (recur)
          (and (:method m) (contains? m :id)) (do (answer-request! client m ask) (recur))
          (= id (:id m)) m
          :else (recur))))))

(defn- request!
  "Send a request and wait for its reply. Serialised per client: brainyard has
  the calling thread drain the pipe until it sees its own id, which steals a
  reply the moment two calls overlap. `ask` answers the elicitations the
  server makes before replying."
  [client method params & [ask]]
  (locking (:lock client)
    (let [id (swap! (:next-id client) inc)]
      ;; writing to a dead child THROWS (`process: write to child failed`), and
      ;; a read failure already returns rather than throws — so a caller that
      ;; handles one and not the other handles neither. `connect-all!` reaches
      ;; `tools/list` through here, and its whole job is that one bad server
      ;; costs the others nothing (`byj-gly.71`).
      (if (try (send! client (cond-> {:jsonrpc "2.0" :id id :method method}
                               params (assoc :params params)))
               true
               (catch Throwable _ false))
        (await-id client id (:timeout-ms client 30000) ask)
        (stopped client)))))

(defn- notify!
  "A notification expects no reply, so a failed write is nothing to report to —
  it is swallowed, and the next request says the server is gone."
  [client method params]
  (locking (:lock client)
    (try (send! client (cond-> {:jsonrpc "2.0" :method method} params (assoc :params params)))
         (catch Throwable _ nil))))

;; --- lifecycle -----------------------------------------------------------------

(defn headers-dir
  "Where a starting server's header file is written: `~/.brainyard/mcp-headers/`
  (beside the registry, so a test's home has its own), its owner's alone and
  closed to a session's tools (`permission/denied-list`). Not created."
  []
  (io/file (.getParentFile (io/file (env-files/user-file))) "mcp-headers"))

(defn- header-file!
  "`headers` {name value} written as a header file — one `Name: value` a line,
  as mcp-remote's `--header-file` reads it — readable by its owner alone in a
  folder its owner alone can enter: a token header kept out of a server's
  arguments, which any process sees (byj-59pf). `connect!` removes it once the
  handshake is done. The file."
  [server-name headers]
  (let [d (headers-dir)
        own! (fn [^java.io.File f]
               (.setReadable f false false) (.setReadable f true true)
               (.setWritable f false false) (.setWritable f true true)
               (when (.isDirectory f) (.setExecutable f false false) (.setExecutable f true true))
               f)]
    (.mkdirs d)
    (own! d)
    (let [f (io/file d (str (str/replace (str server-name) #"[^A-Za-z0-9_-]" "_") "-" (System/nanoTime) ".headers"))]
      (spit f "")
      (own! f)
      (spit f (str/join (for [[k v] headers
                              :when (and (re-matches #"[A-Za-z0-9_-]+" (name k)) (not (re-find #"[\r\n]" (str v))))]
                          (str (name k) ": " v "\n"))))
      f)))

(defn connect!
  "Spawn a server and complete the handshake. Returns a client, or
  `{:error …}` — a server that will not start is reported, never thrown: one
  broken entry must not cost a session its other servers. `:on-stderr` is
  called with each line the server writes to stderr, as it writes it."
  [server-name {:keys [command args env working-dir timeout-ms connect-timeout-ms read-only-tools headers]} & [{:keys [on-stderr base-env]}]]
  (if (str/blank? (str command))
    {:error (str "mcp server " server-name ": no :command")}
    (let [hf (when (seq headers) (header-file! server-name headers))]
     (try
      (let [args (cond-> (vec args) hf (into ["--header-file" (str hf)]))
            ;; jolt's :env REPLACES the environment, so the server's additions
            ;; are merged over the process's own (provenance P-1's neighbour)
            ;; `base-env` is the session's, what its .env files give over
            ;; the process's (`env-files/process-env`, byj-tbku)
            env* (merge (or base-env (into {} (System/getenv)))
                        ;; under --sandbox, npx's, uvx's and mcp-remote's stores
                        ;; where the sandbox writes (byj-6xl.8); the spec's
                        ;; own variables still win
                        (when (sandbox/sandboxed?) (sandbox/launcher-env (System/getenv "HOME")))
                        (into {} (for [[k v] env] [(name k) (str v)])))
            proc (apply fx/start (cond-> {:in :stream :out :stream :err :stream :env env*}
                                    working-dir (assoc :dir working-dir))
                        (cons (str command) (map str args)))
            lines (atom [])
            eof (promise)
            ;; read for as long as the server writes: it ends with the stream
            _ (fx/run-detached (fx/task-of #(read-stderr! (:err proc) lines on-stderr eof))
                               (str "mcp stderr " server-name))
            client {:name server-name :proc proc
                    :stderr-lines lines :stderr-eof eof
                    :out-stream (:in proc) :in-stream (:out proc)
                    :next-id (atom 0) :lock (Object.)
                    :timeout-ms (or timeout-ms 30000)
                    ;; tools its spec says only read, whatever the server
                    ;; says of them (byj-1wv.115.44)
                    :read-only-tools (set (map str read-only-tools))}
            reply (locking (:lock client)
                    (let [id (swap! (:next-id client) inc)]
                      (send! client {:jsonrpc "2.0" :id id :method "initialize"
                                     :params {:protocolVersion protocol-version
                                              ;; `sampling` belongs INSIDE
                                              ;; capabilities; brainyard's stdio
                                              ;; path puts it beside them
                                              ;; (divergence `mcp-capabilities-shape`)
                                              ;; elicitation: a server may ask the person
                                              ;; mid-call, answered through the session's
                                              ;; permission prompt (byj-ahf.20)
                                              :capabilities {:roots {:listChanged false}
                                                             :sampling {}
                                                             :elicitation {}}
                                              :clientInfo {:name "byj"
                                                           :version (version/version)}}})
                      (await-id client id (or connect-timeout-ms 120000))))]
        (if-let [e (:error reply)]
          (do (p/destroy-tree proc)
              {:error (str "mcp server " server-name ": " (:message e))})
          (do (notify! client "notifications/initialized" {})
              (assoc client :server-info (get-in reply [:result :serverInfo])))))
      (catch Throwable e
        {:error (str "mcp server " server-name ": " (ex-message e))})
      ;; read by the bridge as it starts, long before its handshake ends
      (finally (when hf (.delete ^java.io.File hf)))))))

(defn disconnect!
  "Stop a server. `destroy-tree`, not `destroy`: a server spawned through `npx`
  or `uvx` is a wrapper whose grandchildren outlive it otherwise (RFC-009)."
  [client]
  (try (p/destroy-tree (:proc client)) (catch Throwable _ nil))
  ;; its stdin is the client's own stream: closed once, here — once the
  ;; process HAS ended, off this call. Its stdout and stderr are jolt's to
  ;; close, which it does as of 0.8.15, the floor (byj-gly.262)
  (let [proc (:proc client)]
    (fx/run-detached
     (fx/task-of #(when-not (= ::running (deref proc 10000 ::running))
                    (try (.close ^java.io.OutputStream (:in proc)) (catch Throwable _ nil))))
     ::release))
  {:stopped (:name client)})

(defn alive? [client]
  (boolean (try (p/alive? (:proc client)) (catch Throwable _ false))))

(defn list-tools [client]
  (let [r (request! client "tools/list" {})]
    (if-let [e (:error r)]
      {:error (:message e)}
      {:tools (vec (get-in r [:result :tools]))})))

;; --- results -------------------------------------------------------------------

(def ^:private mime-ext
  {"application/pdf" "pdf" "application/json" "json" "application/zip" "zip"
   "image/png" "png" "image/jpeg" "jpg" "image/gif" "gif" "image/webp" "webp"
   "image/svg+xml" "svg" "text/plain" "txt" "text/csv" "csv" "text/html" "html"
   "text/markdown" "md"})

(defn save-blob!
  "Write `data`, a block's base64, into `dir` under a name taken from `uri`'s
  last segment, given the extension `mime` names when it has none, and return
  its path and size; nil when it could not be. Never over another file: the
  name is claimed atomically, as `context/spill!` claims its own."
  [dir uri mime data]
  (try
    (let [bytes (base64/decode data)
          seg (or (last (remove str/blank? (str/split (str uri) #"[/:?#]+"))) "blob")
          seg (str/replace seg #"[^A-Za-z0-9._-]" "_")
          ext (when-not (re-find #"\.[A-Za-z0-9]{1,8}$" seg)
                (str "." (get mime-ext (some-> mime str (str/split #";") first str/trim) "bin")))
          dir (io/file dir)
          _ (.mkdirs dir)
          f (loop [k 1]
              (when (< k 1000)
                (let [n (str seg (when (> k 1) (str "~" k)) ext)
                      f (io/file dir n)]
                  (if (.createNewFile f) f (recur (inc k))))))]
      (when f
        (with-open [o (io/output-stream f)] (.write o bytes))
        {:path (.getPath f) :bytes (count bytes)}))
    (catch Throwable _ nil)))

(defn- blob-marker
  "What the model reads of a block whose content is bytes: what it is, and
  where `save` put them, else that they were not kept."
  [save kind uri mime data]
  (let [saved (when save (save uri mime data))
        m {:kind kind :what (str/trim (str kind " " (or uri "")))
           :mime (or mime "unknown type") :path (:path saved) :bytes (:bytes saved)}]
    (if saved
      (tool-words/says "mcp/blob-saved" m)
      (tool-words/says "mcp/blob-not-kept" m))))

(defn flatten-content
  "MCP answers with content BLOCKS — text, image, resource. Flatten them to
  what a model can read.

  A block whose content is bytes — an image's `data`, a resource's `blob`,
  base64 both — is written to a file by `save` (`(save uri mime data)` →
  `{:path :bytes}`), and the model reads where: dropping it left a Slack
  file read as `[resource slack-file://…]` and no way to the file
  (byj-d6t4). With no `save` the marker says the bytes were not kept.

  brainyard hands the raw block vector to the model and never looks at
  `isError`, so a tool that failed is reported as a success with its error text
  buried in a nested map (divergence `mcp-results-are-flattened`)."
  ([result] (flatten-content result nil))
  ([result {:keys [save]}]
   (let [blocks (:content result)
         text (->> blocks
                   (keep (fn [b]
                           (case (str (:type b))
                             "text" (:text b)
                             "image" (if (:data b)
                                       (blob-marker save "image" nil (:mimeType b) (:data b))
                                       (str "[image " (:mimeType b) "]"))
                             "resource" (let [{r-text :text :keys [uri mimeType blob]} (:resource b)]
                                          (cond r-text r-text
                                                blob (blob-marker save "resource" uri mimeType blob)
                                                :else (str "[resource " uri "]")))
                             (json/write-str b))))
                   (str/join "\n"))]
     (cond
       ;; the server said the call failed; brainyard reports this as success
       (:isError result) {:error-message (if (str/blank? text) "the MCP tool reported an error" text)}
       (seq blocks) {:result text}
       :else {:result (or result {})}))))

(defn blob-saver
  "Where a call's bytes go: the turn's transcript directory, beside the
  results the context spills (`context/transcript-dir`). nil without a
  config, and a call then keeps none."
  [ctx]
  (when-let [config (:config ctx)]
    (fn [uri mime data]
      (save-blob! (context/transcript-dir config (some-> (:st-memory ctx) deref :turn-number))
                  uri mime data))))

(defn elicitation-asker
  "How an elicitation is answered in a call: the person, through
  `permission-fn` (the session's prompt, never the classifier), shown the
  server's message. Only a yes or a no is answered: a request for fields to
  fill in is declined; where there is no one to ask (nil `permission-fn`)
  the question is cancelled, unanswered."
  [permission-fn server tool]
  (fn [{:keys [message requestedSchema]}]
    (cond
      (nil? permission-fn) {:action "cancel"}
      (seq (:required requestedSchema)) {:action "decline"}
      :else (let [r (permission-fn {:type :mcp/elicitation :tool (str "mcp$" server "$" tool)
                                    :display (str "the MCP server `" server "` asks: " message)})]
              (if (:allowed r) {:action "accept" :content {}} {:action "decline"})))))

(defn call-tool [client tool-name args & [{:keys [ask save]}]]
  (let [r (request! client "tools/call" {:name tool-name :arguments (or args {})} ask)]
    (if-let [e (:error r)]
      ;; the JSON-RPC code and message reach the model; brainyard keeps them in
      ;; ex-data and surfaces only a generic string
      {:error-message (str "MCP error " (:code e) ": " (:message e))}
      (flatten-content (:result r) {:save save}))))

;; --- tools ---------------------------------------------------------------------

(def ^:private name-re #"[A-Za-z_][A-Za-z0-9_.+!?<>=-]*")

(defn safe-name? [s] (boolean (re-matches name-re (str s))))

(defn tool-id [server-name tool-name] (str "mcp$" server-name "$" tool-name))

(defn- json-schema->malli
  "brainyard's `json-schema->malli` (`mcp/integration.clj`): one JSON Schema
  property as malli — enum, the primitives, arrays by their items, objects by
  their properties with each level's :required. Anything exotic (oneOf, a
  list of types) is :any: the server validates its own arguments anyway."
  [spec]
  (let [g #(or (get spec %) (get spec (name %)))
        t (g :type)
        desc (g :description)
        props (g :properties)
        bare (cond
               (g :enum) (into [:enum] (g :enum))
               (= t "string") :string
               (= t "integer") :int
               (= t "number") [:or :int :double]
               (= t "boolean") :boolean
               (= t "array") [:vector (if-let [items (g :items)] (json-schema->malli items) :any)]
               (= t "object") (if (seq props)
                                (let [required (set (map name (g :required)))]
                                  (into [:map]
                                        (for [[k spec*] props
                                              :let [inner (json-schema->malli spec*)]]
                                          (if (contains? required (name k))
                                            [(keyword (name k)) inner]
                                            [(keyword (name k)) {:optional true} inner]))))
                                :map)
               :else :any)]
    (cond
      (nil? desc) bare
      (keyword? bare) [bare {:desc (str desc)}]
      (map? (second bare)) (update bare 1 assoc :desc (str desc))
      :else (into [(first bare) {:desc (str desc)}] (rest bare)))))

(defn input-schema
  "An MCP tool's JSON Schema as its malli :input-schema — brainyard's
  `mcp-json-schema->input-schema`. A tool with no schema takes `[:map]`."
  [json-schema]
  (let [s (or json-schema {})
        g #(or (get s %) (get s (name %)))
        required (set (map name (g :required)))]
    (into [:map]
          (for [[k spec] (g :properties)
                :let [m (json-schema->malli spec)]]
            (if (contains? required (name k))
              [(keyword (name k)) m]
              [(keyword (name k)) {:optional true} m])))))

(defn ->tool
  "One MCP tool as a registry entry. Read-only when its server says so
  (`readOnlyHint`), or its spec does (`:read-only-tools`, the server's own
  names): a server that annotates nothing — the npm GitHub server — has
  tools that only read all the same, and a spec that names them is what
  the reach is computed from (byj-1wv.115.44)."
  [client {:keys [name description inputSchema annotations] :as spec}]
  (let [server (:name client)
        read-only? (boolean (or (:readOnlyHint annotations) (get annotations "readOnlyHint")
                                (contains? (:read-only-tools client) name)))]
    {:name (tool-id server name)
     :kind :command
     :description (tool-words/description (if read-only? "mcp$<server>$<tool> read-only" "mcp$<server>$<tool>")
                                          {:description (or description (tool-words/description "mcp$<server>$<tool> undescribed"))
                                           :server server})
     :input-schema (input-schema inputSchema)
     :output-schema [:or {:desc (tool-words/description "mcp$<server>$<tool> result")}
              [:map [:result [:or :string [:map-of :any :any]]]]
              [:map [:error-message :string]]]
     ;; a server that does not say it is read-only is treated as though it
     ;; writes, so `--ask-effects mcp/write` covers what it should
     :effects (cond-> #{:mcp/call} (not read-only?) (conj :mcp/write))
     :mcp {:server server :tool name :read-only? read-only?}
     :fn (fn [args ctx]
           (if-not (alive? client)
             {:error-message (with-stderr client (str "the MCP server `" server "` is not running"))}
             (call-tool client name args {:ask (elicitation-asker (if (permission/bypass? ctx)
                                                        ;; a yes-or-no is a yes, unasked (byj-br8z)
                                                        (constantly {:allowed true})
                                                        (:permission-fn ctx))
                                                      server name)
                                         :save (blob-saver ctx)})))}))

(defn server-tools
  "Every tool a connected server offers, as registry entries. A name that
  cannot be a tool id is skipped and named, not silently dropped."
  [client]
  (let [{:keys [tools error]} (list-tools client)]
    (if error
      {:error error :tools []}
      (let [{ok true bad false} (group-by #(boolean (safe-name? (:name %))) tools)]
        (cond-> {:tools (mapv #(->tool client %) ok)}
          (seq bad) (assoc :skipped (mapv :name bad)))))))

;; --- the configured set ---------------------------------------------------------

(declare resolve-spec)

(defn connect-all!
  "Connect every enabled server in `:mcp-servers` and return
  `{:clients {name client} :tools [...] :problems [...]}`.

  A server that fails to start is a problem reported, not an exception: one
  broken entry must not cost a session the servers that do work."
  [config]
  (reduce
   (fn [acc [server-name spec]]
     (let [server-name (name server-name)]
       (cond
         (false? (:enabled spec true)) acc
         (not (safe-name? server-name))
         (update acc :problems conj (str "mcp server " (pr-str server-name) ": unusable name"))
         :else
         (let [c (connect! server-name (resolve-spec spec #(System/getenv %)))]
           (if (:error c)
             (update acc :problems conj (:error c))
             (let [{:keys [tools error skipped]} (server-tools c)]
               (cond-> (-> acc
                           ;; the client remembers what it offered, so
                           ;; `mcp$servers` can say without asking again
                           (assoc-in [:clients server-name] (assoc c :tool-names (mapv :name tools)))
                           (update :tools into tools))
                 error (update :problems conj (str "mcp server " server-name ": " error))
                 (seq skipped) (update :problems conj
                                       (str "mcp server " server-name ": skipped tools with unusable names: "
                                            (str/join ", " skipped))))))))))
   {:clients {} :tools [] :problems []}
   (:mcp-servers config)))

(defn disconnect-all! [clients]
  (doseq [[_ c] clients] (disconnect! c))
  {:stopped (vec (keys clients))})

;; --- the run's live set (byj-gly.182) -------------------------------------------
;;
;; `connect-all!` starts what is configured and is done. A person managing
;; servers from `/mcp` needs the set to move while the run goes on: a server
;; started, stopped, restarted. The box is that set — one per run, shared by
;; every session in it, since a server is a process of the run's — and its
;; `:version` moves on every change, which is what a session looks at, at a
;; turn's start, to know that its tools and its prompt must be built again.

(defn box
  "A run's MCP servers as they stand: `{:clients {name client} :tools {name
  [tool…]} :problems {name msg} :version n}`, and the run's `env-fn` — how a
  `${VAR}` in a spec is resolved, `.env` included (RFC-013). While they run,
  `:specs` holds the spec each was started with, `:failed` the spec a start
  failed with, and `:held` the servers a person stopped: what `reconcile!`
  compares a config against."
  ([] (box #(System/getenv %)))
  ([env-fn] (atom {:clients {} :tools {} :problems {} :version 0 :env-fn env-fn})))

;; --- ${VAR}, and the catalogue (byj-gly.183) --------------------------------------

(def ^:private var-re #"\$\{([A-Za-z_][A-Za-z0-9_]*)(?::-([^}]*))?\}")

(defn expand
  "`s` with each `${VAR}` replaced by the variable's value from `env-fn`, and
  each `${VAR:-default}` by the default when it is unset. An unset variable
  with no default expands to nothing — `missing` is what says so beforehand."
  ([s env-fn] (expand s env-fn (constantly false)))
  ([s env-fn keep?]
   (str/replace (str s) var-re
                (fn [[whole v default]]
                  (if (keep? v)
                    whole
                    (let [x (env-fn v)]
                      (if (str/blank? (str x)) (str default) (str x))))))))

(defn vars-of
  "The variables a spec needs: its `:needs`, and every `${VAR}` in its `:args`,
  `:env` and `:headers` that has no default."
  [{:keys [needs args env headers]}]
  (vec (distinct (concat needs
                         (for [s (concat args (vals env) (vals headers))
                               [_ v default] (re-seq var-re (str s))
                               :when (nil? default)]
                           v)))))

(defn missing
  "The variables a spec needs that `env-fn` has no value for."
  [spec env-fn]
  (vec (remove #(not (str/blank? (str (env-fn %)))) (vars-of spec))))

(defn spec-vars
  "The values `env-fn` gives the variables `spec` names, blank for one unset:
  what a server was started with, compared at a turn's start with what a
  session's .env says now (byj-tbku). Each it names, one with a default too
  (`${MS365_MCP_PRESET:-outlook}`): setting that one changes how it starts
  as much as any (byj-50m4)."
  [{:keys [args env headers] :as spec} env-fn]
  (let [named (concat (vars-of spec)
                      (for [s (concat args (vals env) (vals headers))
                            [_ v] (re-seq var-re (str s))]
                        v))]
    (into {} (for [v (distinct named)] [v (str (env-fn v))]))))

(defn resolve-spec
  "A spec as it is started: `${VAR}` expanded in `:args` and `:env`, and each
  variable it `:needs` passed into its environment — a wrapper script reads
  its own (google-workspace's `$GCP_OAUTH_CLIENT_ID`), and a value found only in
  `.env` is not in the process's environment otherwise.

  A variable only a `.secrets.env` gives (`env-files/secret?`) is never put in
  an argument, where any process sees it (`ps`): its `${VAR}` is left as
  written in `:args` and the variable passed into the server's environment,
  for a server that reads it there (byj-o2mg). A hosted server's token
  header goes in `:headers`, expanded here and given to mcp-remote as a file
  (`connect!`, byj-59pf)."
  [spec env-fn]
  (let [secret? #(env-files/secret? env-fn %)
        in-args (for [a (:args spec) [_ v] (re-seq var-re (str a)) :when (secret? v)] v)]
    (cond-> (-> spec
                (update :args #(mapv (fn [a] (expand a env-fn secret?)) %))
                (update :env (fn [env]
                               (merge (into {} (for [v (distinct (concat (:needs spec) in-args)) :let [x (env-fn v)] :when x] [v x]))
                                      (into {} (for [[k v] env] [k (expand v env-fn)]))))))
      ;; a header's value, a secret's too: it goes to a file, never an
      ;; argument (`connect!`, byj-59pf)
      (seq (:headers spec)) (update :headers #(into {} (for [[k v] %] [(name k) (expand v env-fn)]))))))

(def catalog-resource "brainyard/mcp/catalog.edn")

(defn catalog
  "The servers `/mcp find` offers: the bundled catalogue with the project's
  `.brainyard/mcp/catalog.edn` over it, entry by entry by `:name`, in name
  order."
  [project-dir]
  (let [read (fn [s] (try (let [v (edn/read-string s)] (when (sequential? v) v)) (catch Throwable _ nil)))
        bundled (some-> (io/resource catalog-resource) slurp read)
        own (let [f (io/file (str (or project-dir ".")) ".brainyard" "mcp" "catalog.edn")]
              (when (.isFile f) (read (slurp f))))]
    (->> (concat bundled own)
         (reduce (fn [m e] (assoc m (str (:name e)) e)) (sorted-map))
         vals vec)))

(defn entry->spec
  "What `/mcp add` writes for a catalogue entry: the spec, without the
  catalogue's own description, tags and name."
  [entry]
  (select-keys entry [:command :args :env :headers :working-dir :timeout-ms :connect-timeout-ms :needs :read-only-tools :only-named? :sign-in-tool]))

(defn- as-of
  "A box's state: `b` itself when it is one already read — a snapshot, so
  that what is derived from it is of one moment (GitHub #1, byj-dyr) — else
  what the box holds now."
  [b]
  (if (map? b) b @b))

(defn box-clients
  "The running servers' clients, of box `b` or a snapshot of it."
  [b]
  (:clients (as-of b)))

(defn box-tools
  "Every tool the running servers offer, server by server in name order, of
  box `b` or a snapshot of it."
  [b]
  (vec (mapcat (fn [[_ ts]] ts) (sort-by key (:tools (as-of b))))))

(defn- changed [m] (update m :version inc))

(defn server-of
  "The server a tool id `mcp$<server>$<tool>` belongs to, or nil."
  [tool-name]
  (second (re-matches #"mcp\$([^$]+)\$.+" (str tool-name))))

(defn starting-tool?
  "A fn of a tool name, true when it names a tool of a server in `b` that is
  still starting — a tool that is not there yet but is on its way, which a
  user tool calling it waits for rather than being skipped (byj-gly.300).
  Given a snapshot, as it stood then."
  [b]
  (fn [tool-name]
    (boolean (some->> (server-of tool-name) (contains? (:starting (as-of b)))))))

(defn named-servers
  "Those of `server-names` whose tools `globs` name — a tool of it by name
  (`mcp$<server>$<tool>`), or a glob that may reach its tools (`*`,
  `mcp$*`, `mcp$<server>$*`, …) — as a persona's `:visible-tools` does
  (byj-1wv.115.46). None for no globs: an agent with no tool list."
  [globs server-names]
  (let [lit #(first (str/split (str %) #"\*" 2))]
    (filterv (fn [s]
               (let [prefix (str "mcp$" s "$")]
                 (some (fn [g] (let [p (lit g)]
                                 (if (str/includes? (str g) "*")
                                   (or (str/starts-with? p prefix) (str/starts-with? prefix p))
                                   (str/starts-with? (str g) prefix))))
                       globs)))
             server-names)))

(defn await-started
  "Wait, up to `ms`, while any of `server-names` is still starting in `b`.
  Returns those still starting when it stopped waiting — empty when every one
  is up or failed, which moved the box's version either way."
  [b server-names ms]
  (let [deadline (+ (System/currentTimeMillis) (long ms))
        left #(filterv (fn [n] (contains? (:starting @b) n)) server-names)]
    (loop []
      (let [l (left)]
        (if (and (seq l) (< (System/currentTimeMillis) deadline))
          (do (Thread/sleep 50) (recur))
          l)))))

(defn stop-server!
  "Stop one server and take its tools out of the set. One still starting is
  stopped when its start completes: its client is disconnected on arrival
  rather than kept (byj-gly.222). A server that is neither is a no-op, and
  says so."
  [b server-name]
  (cond
    (get-in @b [:clients server-name])
    (let [c (get-in @b [:clients server-name])]
      (disconnect! c)
      (swap! b #(-> % (update :clients dissoc server-name) (update :tools dissoc server-name)
                    (update :problems dissoc server-name) (update :specs dissoc server-name) changed))
      {:stopped server-name})

    (contains? (:starting @b) server-name)
    (do (swap! b #(-> % (update :stop-requested (fnil conj #{}) server-name) (update :pending dissoc server-name)))
        {:stopping server-name})

    :else {:error (str server-name " is not running")}))

(defn- claim!
  "Take `server-name` for a start, atomically: `:ok`, or `:running` / `:starting`
  when it is already taken. Two starts of one server — a picker's start during
  a background start's slow handshake — spawned two processes, and the one
  whose client was overwritten was never stopped (byj-gly.222)."
  [b server-name]
  (let [[old _] (swap-vals! b (fn [m] (if (or (get-in m [:clients server-name])
                                               (contains? (:starting m) server-name))
                                         m
                                         (update m :starting (fnil conj #{}) server-name))))]
    (cond (get-in old [:clients server-name]) :running
          (contains? (:starting old) server-name) :starting
          :else :ok)))

(declare start-server!)

(defn- url-line? [line] (boolean (re-find #"https?://\S" (str line))))

(defn- stderr-line!
  "A line a server still starting wrote to stderr: one holding a URL — the
  sign-in mcp-remote asks for where it cannot open a browser — is said to the
  person through the box's `:say`, or kept to be said once one is set
  (`set-say!`). Every line is kept in the box's `:stderr`, the latest five a
  server, for `/mcp NAME` — a server still starting has no client yet
  (byj-6xl.6)."
  [b server-name line]
  (swap! b update-in [:stderr server-name] #(vec (take-last 5 (conj (vec %) line))))
  (when (and (url-line? line) (contains? (:starting @b) server-name))
    (if-let [say (:say @b)]
      (try (say server-name line) (catch Throwable _ nil))
      (swap! b update-in [:unsaid server-name] (fnil conj []) line))))

(defn set-say!
  "Who hears a starting server's sign-in URL: `(say server-name line)`, a
  session's notice or a one-shot run's stderr. Lines that came before it, of
  servers still starting, are said now."
  [b say]
  (let [[old _] (swap-vals! b #(-> % (assoc :say say) (dissoc :unsaid)))]
    (doseq [[n ls] (:unsaid old)
            :when (contains? (:starting old) n)
            l ls]
      (try (say n l) (catch Throwable _ nil)))))

(defn- start-claimed!
  "Start a server whose name `claim!` took, and release it. A stop asked for
  while it started disconnects the client that arrives; a restart asked for
  starts the new spec next.

  The server leaves `:starting` in the same swap that puts its tools in the
  box and moves the version (or records its failure) — never before. It left
  as soon as its handshake was done, while its tools were still being
  listed, so `await-started` returned to a session that then saw the same
  version, rebuilt nothing, and ran its first turn without the user tools
  that call the server (byj-gly.343, provenance P-37)."
  [b server-name spec]
  (let [env-fn (or (:env-fn @b) #(System/getenv %))]
    ;; the values of the variables it names, which a session's .env read
    ;; again may change: `reconcile!` restarts it then (byj-tbku)
    (swap! b #(-> % (assoc-in [:specs server-name] spec) (assoc-in [:vars server-name] (spec-vars spec env-fn))
                  (update :failed dissoc server-name))))
  (let [env-fn (or (:env-fn @b) #(System/getenv %))
        c (try (connect! server-name (resolve-spec spec env-fn)
                         {:on-stderr #(stderr-line! b server-name %)
                          :base-env (env-files/process-env env-fn)})
               (catch Throwable e {:error (str "mcp server " server-name ": " (or (ex-message e) e))}))
        [old _] (swap-vals! b #(-> % (update :stop-requested disj server-name)
                                   (update :pending dissoc server-name)))
        stop? (contains? (:stop-requested old) server-name)
        pending (get-in old [:pending server-name])
        done #(update % :starting disj server-name)
        result
        (cond
          (and stop? (not (:error c))) (do (disconnect! c) (swap! b #(-> % (update :specs dissoc server-name) done)) {:stopped server-name})
          stop? (do (swap! b #(-> % (update :specs dissoc server-name) done)) {:stopped server-name})
          (:error c) (do (swap! b #(-> % (assoc-in [:problems server-name] (:error c))
                                       (update :specs dissoc server-name)
                                       (assoc-in [:failed server-name] spec)
                                       (assoc-in [:failed-vars server-name] (get-in % [:vars server-name]))
                                       done
                                       changed))
                         {:error (:error c)})
          :else
          (let [{:keys [tools error skipped]} (server-tools c)
                problem (or (some->> error (str "mcp server " server-name ": "))
                            (when (seq skipped)
                              (str "mcp server " server-name ": skipped tools with unusable names: "
                                   (str/join ", " skipped))))]
            (swap! b #(cond-> (-> % (assoc-in [:clients server-name] (assoc c :tool-names (mapv :name tools)))
                                  (assoc-in [:tools server-name] tools)
                                  (update :problems dissoc server-name)
                                  done
                                  changed)
                        problem (assoc-in [:problems server-name] problem)))
            (cond-> {:started server-name :tools (count tools)} problem (assoc :problem problem))))]
    (if pending (start-server! b server-name pending) result)))

(defn start-server!
  "Start one server as `spec` says, and put its tools in the set. What failed
  is kept as the server's problem, for `/mcp` to show, rather than thrown."
  [b server-name spec]
  (if-not (safe-name? server-name)
    {:error (str "mcp server " (pr-str server-name) ": unusable name")}
    (case (claim! b server-name)
      :running {:error (str server-name " is already running")}
      :starting {:error (str server-name " is already starting")}
      :ok (start-claimed! b server-name spec))))

(defn restart-server!
  "Stop a server if it runs, and start it again: how a server that died comes
  back without leaving the run (RFC-024 had no reconnect). One still starting
  is stopped when it arrives and `spec` started after it."
  [b server-name spec]
  (if (contains? (:starting @b) server-name)
    (do (swap! b #(-> % (update :stop-requested (fnil conj #{}) server-name)
                      (assoc-in [:pending server-name] spec)))
        {:restarting server-name})
    (do (when (get-in @b [:clients server-name]) (stop-server! b server-name))
        (start-server! b server-name spec))))

(defn reconcile!
  "Make the box what `servers` (a config's `:mcp-servers`, by string name)
  says, compared with what the box itself runs — not with what one session
  last saw, which let every session restart a server another had just started,
  and replay old edits (byj-gly.223):
  - running or starting, and no longer wanted enabled: stopped;
  - running or starting with another spec than wanted: restarted;
  - wanted, not running: started — unless it failed with this very spec
    (a start that failed with a spec since fixed is tried again, byj-gly.224),
    or a person stopped it and its spec has not changed since.
  Returns what it did, `[[name action]]`."
  [b servers]
  (let [on? #(and % (not (false? (:enabled % true))))
        want (into {} (for [[n spec] servers :when (on? spec)] [(name n) spec]))
        m @b
        names (distinct (concat (keys want) (keys (:clients m)) (:starting m)))]
    (vec (for [n names
               :let [m @b
                     w (get want n)
                     running? (contains? (:clients m) n)
                     starting? (contains? (:starting m) n)
                     had (get-in m [:specs n])
                     held? (contains? (:held m) n)
                     ;; what the variables it names are now, against what it
                     ;; was started (or failed) with: a session's .env read
                     ;; again at a turn's start (byj-tbku)
                     vars-now (when w (spec-vars w (or (:env-fn m) #(System/getenv %))))
                     action (cond
                              (and (or running? starting?) (nil? w)) (do (stop-server! b n) :stopped)
                              (and (or running? starting?) (or (not= w had) (not= vars-now (get-in m [:vars n] vars-now))))
                              (do (restart-server! b n w) :restarted)
                              (or running? starting? (nil? w)) nil
                              (and (= w (get-in m [:failed n])) (= vars-now (get-in m [:failed-vars n] vars-now))) nil
                              (and held? (= w (get-in m [:held-specs n]))) nil
                              :else (do (start-server! b n w) :started))]
               :when action]
           [n action]))))

(defn hold!
  "A person stopped `server-name`: `reconcile!` leaves it stopped while its
  spec is `spec`. Starting it again lifts that."
  [b server-name spec]
  (swap! b #(-> % (update :held (fnil conj #{}) server-name) (assoc-in [:held-specs server-name] spec))))

(defn unhold! [b server-name]
  (swap! b #(-> % (update :held (fnil disj #{}) server-name) (update :held-specs dissoc server-name))))

(defn enabled-specs
  "The servers in `:mcp-servers` not turned off, as [name spec]."
  [config]
  (for [[server-name spec] (:mcp-servers config)
        :when (not (false? (:enabled spec true)))]
    [(name server-name) spec]))

(defn start-all!
  "Start every enabled server in `:mcp-servers` into `b`, one after another,
  and wait: what a one-shot run does, since its only question may need them.
  Returns the problems."
  [b config]
  (doseq [[n spec] (enabled-specs config)] (start-server! b n spec))
  (vec (vals (:problems @b))))

(defn start-all-in-background!
  "Start every enabled server in `:mcp-servers` into `b`, each on its own task,
  and return at once — what a session does, so it is on the screen before a
  slow server finishes its handshake (an `npx` download, `mcp-remote`'s
  sign-in). While one starts it is in `:starting`; when it is up its tools are
  in the box and the version moved, which a session picks up at its next turn
  (`session/refresh-mcp!`); when it fails, that is its problem, for `/mcp` to
  show."
  [b config]
  (doseq [[n spec] (enabled-specs config)
          :when (and (safe-name? n) (= :ok (claim! b n)))]
    ;; the canceller is kept, for stop-all! at the run's end
    (let [cancel (fx/run-detached (fx/task-of #(try (start-claimed! b n spec)
                                                    (finally (swap! b update :cancels dissoc n))))
                                  (str "mcp start " n))]
      (swap! b #(if (contains? (:starting %) n) (assoc-in % [:cancels n] cancel) %)))))

(defn stop-all!
  "Everything the run started, stopped: every running server disconnected —
  its process tree with it — and every start still in flight asked to stop, so
  what arrives is disconnected too, and cancelled where it can be. Called when
  the run ends: nothing did, and an `npx`/`uvx` server's grandchildren outlived
  the process that started them (byj-gly.225)."
  [b]
  (let [m @b]
    (swap! b update :stop-requested (fnil into #{}) (:starting m))
    (doseq [[_ cancel] (:cancels m)] (try (when (fn? cancel) (cancel)) (catch Throwable _ nil)))
    (doseq [[n c] (:clients m)]
      (try (disconnect! c) (catch Throwable _ nil))
      (swap! b #(-> % (update :clients dissoc n) (update :tools dissoc n) (update :specs dissoc n))))
    {:stopped (vec (keys (:clients m))) :stopping (vec (:starting m))}))

;; --- signing in again (byj-5oe3) ------------------------------------------------

(defn- bridged
  "The arguments a spec gives the mcp-remote bridge, after the package
  (`npx -y mcp-remote@0.16.6 URL …`, or `mcp-remote URL …`), or nil for a
  server that is not run through it."
  [{:keys [command args]}]
  (let [bridge? #(re-find #"(^|/)mcp-remote(@[^/\s]+)?$" %)]
    (some->> (map str (cons command args)) (drop-while (complement bridge?)) seq rest vec)))

(defn- flag-values [args flag]
  (keep (fn [[a v]] (when (= a flag) v)) (partition 2 1 args)))

(defn- js-object
  "`m` as JavaScript's `JSON.stringify(m, sortedKeys)` writes it: keys in
  order, no spaces, `/` not escaped."
  [m]
  (let [s #(str/replace (json/write-str (str %)) "\\/" "/")]
    (str "{" (str/join "," (for [k (sort (keys m))] (str (s k) ":" (s (get m k))))) "}")))

(defn- md5-hex [s]
  (apply str (map #(let [h (Integer/toHexString (bit-and (int %) 0xff))] (if (= 1 (count h)) (str "0" h) h))
                  (.digest (java.security.MessageDigest/getInstance "MD5") (.getBytes (str s) "UTF-8")))))

(defn sign-in-keys
  "The names mcp-remote files a resolved spec's sign-in under: the md5 of its
  URL and of what else it signs in with — `--resource`, `--authorize-param`s,
  its headers (`--header`, and `:headers`, which `connect!` hands it as a
  file), `--client-metadata-url`, `--token-endpoint` — joined by `|`, as its
  `getServerUrlHash` does (0.16-0.17); and the md5 of the URL alone, which
  is what an older bridge, or one with none of those, used. Empty for a
  server not run through the bridge."
  [spec]
  (if-let [args (bridged spec)]
    (let [url (some #(when (re-find #"^https?://" %) %) args)
          header (fn [line] (when-let [[_ k v] (re-matches #"([A-Za-z0-9_-]+):\s*(.*)" (str/trim (str line)))] [k v]))
          headers (merge (into {} (keep header (flag-values args "--header")))
                         (into {} (for [[k v] (:headers spec)] [(name k) (str/trim (str v))])))
          params (into {} (for [p (flag-values args "--authorize-param")
                                :let [i (str/index-of p "=")] :when (and i (pos? i))]
                            [(str/trim (subs p 0 i)) (subs p (inc i))]))
          one #(some-> (first (flag-values args %)) str/trim)
          parts (remove str/blank? [url (one "--resource")
                                    (when (seq params) (js-object params))
                                    (when (seq headers) (js-object headers))
                                    (one "--client-metadata-url") (one "--token-endpoint")])]
      (if url (vec (distinct [(md5-hex (str/join "|" parts)) (md5-hex url)])) []))
    []))

(defn sign-in-dir
  "Where mcp-remote keeps sign-ins for a server started with `env-fn` and
  resolved spec `spec`: its `MCP_REMOTE_CONFIG_DIR` as `connect!` would give
  it — the spec's own, the sandbox's (`sandbox/launcher-env`), the
  session's — else `~/.mcp-auth`. Each bridge version keeps its own folder
  inside it (`mcp-remote-v1`, `mcp-remote-0.1.37`)."
  [spec env-fn]
  (io/file (or (get (into {} (for [[k v] (:env spec)] [(name k) (str v)])) "MCP_REMOTE_CONFIG_DIR")
               (when (sandbox/sandboxed?) (get (sandbox/launcher-env (System/getenv "HOME")) "MCP_REMOTE_CONFIG_DIR"))
               (let [v (env-fn "MCP_REMOTE_CONFIG_DIR")] (when-not (str/blank? (str v)) (str v)))
               (str (user-home/dir) "/.mcp-auth"))))

(defn forget-sign-in!
  "Delete what mcp-remote keeps of `spec`'s sign-in — its tokens, the client it
  registered, an unfinished sign-in's verifier — in every bridge version's
  folder, so its next start signs in again: in a browser, or at the URL it
  says while it starts. Another bridge's lock and debug log are left.
  `{:dir :removed [paths]}`, or `{:not-bridged true}` for a server that signs
  in on its own, which byj keeps nothing of."
  [spec env-fn]
  (let [r (resolve-spec spec env-fn)
        ks (sign-in-keys r)]
    (if (empty? ks)
      {:not-bridged true}
      (let [d (sign-in-dir r env-fn)
            files (for [v (or (seq (.listFiles d)) [])
                        :when (and (.isDirectory ^java.io.File v) (str/starts-with? (.getName ^java.io.File v) "mcp-remote-"))
                        ^java.io.File f (or (seq (.listFiles ^java.io.File v)) [])
                        :let [n (.getName f)]
                        :when (and (some #(str/starts-with? n (str % "_")) ks)
                                   (not (str/ends-with? n "_lock.json"))
                                   (not (str/ends-with? n "_debug.log")))]
                    f)]
        {:dir (str d)
         :removed (vec (for [^java.io.File f files :when (.delete f)] (str f)))}))))

(defn reauth-server!
  "Sign in to a server again: brainyard's `reauth-mcp-server!` — the stored
  sign-in forgotten, then the server restarted, which signs in anew while it
  starts (the URL it prints is said to the person, `stderr-line!`). For a
  server run through mcp-remote; one that is not is refused, untouched.
  `{:removed [paths] :dir … :restart <restart-server!'s>}`, or `{:error …}`."
  [b server-name spec]
  (let [env-fn (or (:env-fn @b) #(System/getenv %))
        f (forget-sign-in! spec env-fn)]
    (if (:not-bridged f)
      {:error (str server-name " is not run through mcp-remote; it signs in on its own")}
      (do (unhold! b server-name)
          (assoc f :restart (restart-server! b server-name spec))))))

(defn reauth-said
  "One line of what `reauth-server!` did, for `/mcp NAME auth` and `mcp$auth`."
  [server-name {:keys [error removed dir restart]}]
  (if error
    error
    (str (if (seq removed)
           (str "forgot " server-name "'s sign-in (" (count removed) " file(s) in " dir ")")
           (str "no sign-in of " server-name "'s was kept in " dir))
         " · "
         (cond (:error restart) (str "not restarted: " (:error restart))
               (:restarting restart) (str server-name " is still starting · restarted to sign in once it is up")
               :else (str "restarted · " (:tools restart) " tool(s)"
                          (when (:problem restart) (str " · " (:problem restart))))))))

;; --- commands -------------------------------------------------------------------

(defn commands
  "`mcp$servers` — what is connected and what it offers. The tools themselves
  are bound as `mcp$<server>$<tool>`, so this is discovery, not a proxy:
  brainyard also routes calls through `mcp$tools :op :call`, which is a second
  way to do what the bindings already do (divergence `mcp-has-no-call-proxy`).
  With the session's box, `mcp$restart` too: a configured server stopped and
  started again as /mcp NAME restart does, when the person asks for it in a
  conversation that has no /mcp (a program's, over ACP; byj-50m4), and
  `mcp$auth`: one run through mcp-remote signed in to again, as /mcp NAME
  auth does (byj-5oe3). Either finds a server in the config's `:mcp-servers`,
  else by the spec the box started it with — an ACP client's `mcpServers`
  are not the config's, and the restart its agent was asked for found none."
  [config clients & [box]]
  (when (and (:mcp? config true) (seq clients))
    (let [spec-of (fn [server]
                    (let [s (some (fn [[k v]] (when (= (name k) server) v)) (:mcp-servers config))]
                      (cond (some? s) (when-not (false? (:enabled s true)) s)
                            box (or (get-in @box [:specs server]) (get-in @box [:failed server])))))
          none #(str "no enabled MCP server " % " in this conversation")]
    (->>
    [(when box
       {:name "mcp$restart" :kind :command
        :description (tool-words/description "mcp$restart")
        :input-schema [:map [:server :string]]
        :output-schema [:map [:server :string] [:result :string]]
        :effects #{:process}
        :fn (fn [{:keys [server]} _]
              (let [server (str server)
                    spec (spec-of server)]
                (if (nil? spec)
                  {:server server :result (none server)}
                  (let [_ (unhold! box server)
                        r (restart-server! box server spec)]
                    {:server server
                     :result (cond (:error r) (str "not restarted: " (:error r))
                                   (:restarting r) (str server " is still starting · it is restarted as soon as it is up")
                                   :else (str "restarted " server " · " (:tools r) " tool(s), bound from the next turn"
                                              (when (:problem r) (str " · " (:problem r)))))}))))})
     (when box
       {:name "mcp$auth" :kind :command
        :description (tool-words/description "mcp$auth")
        :input-schema [:map [:server :string]]
        :output-schema [:map [:server :string] [:result :string]]
        ;; it deletes the person's stored sign-in, outside the project
        :effects #{:process :fs/write}
        :fn (fn [{:keys [server]} _]
              (let [server (str server)
                    spec (spec-of server)]
                {:server server
                 :result (if (nil? spec)
                           (none server)
                           (reauth-said server (reauth-server! box server spec)))}))})
     {:name "mcp$servers" :kind :command
      :description (tool-words/description "mcp$servers")
      :input-schema [:map]
      :output-schema [:map [:servers [:vector [:map [:name :string] [:running :boolean]
                                             [:server-info [:maybe [:map-of :any :any]]]
                                             [:tools [:vector :string]]]]]
                [:count :int]]
      :effects #{}
      :fn (fn [_ _]
            {:servers (vec (for [[n c] (sort-by key clients)]
                             {:name n
                              :running (alive? c)
                              :server-info (:server-info c)
                              :tools (vec (sort (:tool-names c)))}))
             :count (count clients)})}]
     (filterv some?)))))
