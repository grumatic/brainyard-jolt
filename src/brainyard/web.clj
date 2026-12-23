;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.web
  "The web tools, brainyard's: `fetch-url` (`common/reference.clj`
  fetch-url, the tool in `common/tools.clj`) and `web-search` over Tavily
  (`reference.clj` tavily-search). Both are in brainyard's `web-tools`
  and its `all-common-tools`, so its main agent has them; so does this
  port's (RFC-007).

  Their requests go through `jolt.http-client`, in this process: under
  `--sandbox-no-network` the whole process is denied the network
  (RFC-012), and a cancelled turn interrupts the read, as a provider
  call's is (RFC-009). Both carry the `:network` effect, so
  `--ask-effects network` and `--deny-effects network` reach them.

  brainyard falls back to `curl` when Java's TLS rejects a server whose
  chain it cannot build from cacerts; here TLS is the system OpenSSL's,
  which trusts what curl trusts, so there is no fallback."
  (:require [clojure.string :as str]
            [brainyard.effect :as fx]
            [brainyard.json :as json]
            [brainyard.sandbox :as sandbox]
            [brainyard.tool-words :as tool-words]
            [jolt.http-client :as http]))

(defn- rethrow-cancel [e] (when (fx/cancelled? e) (throw e)))

;; --- fetch-url -----------------------------------------------------------------

(defn- denied
  "Why no request is made under `--sandbox-no-network`: the profile refuses
  the connect at once, which `jolt.http-client`'s timed connect takes for one
  in progress and waits out (byj-1v78.41)."
  []
  (tool-words/says "web/denied"))

(defn fetch-url
  "GET `url`: `{:url :status :body :content-type :size :truncated}`, the body
  as text, at most `max-chars` of it (default 100000), or `{:error}` — never
  a throw. `timeout` (ms, default 10000) bounds the connect and each read.
  An error status is a result, with its body, as brainyard's is. Only http
  and https: a `file:` URL would read past the path gate."
  [url & {:keys [timeout max-chars headers] :or {timeout 10000 max-chars 100000}}]
  (cond
    (not (re-find #"(?i)^https?://" (str url)))
    {:error (str "fetch-url failed: only http and https URLs are fetched, got: " url)}
    (sandbox/network-denied?) {:error (str "fetch-url failed: " (denied))}
    :else
    (try
      (let [r (http/get url {:headers (or headers {}) :conn-timeout timeout :socket-timeout timeout
                             :throw-exceptions false})
            whole (str (:body r))
            body (if (> (count whole) max-chars) (subs whole 0 max-chars) whole)]
        {:url url
         :status (:status r)
         :body body
         :content-type (or (get-in r [:headers "content-type"]) "unknown")
         :size (count body)
         :truncated (> (count whole) max-chars)})
      (catch Throwable e
        (rethrow-cancel e)
        {:error (str "fetch-url failed: " (ex-message e))}))))

;; --- web-search ----------------------------------------------------------------

(def tavily-endpoint "https://api.tavily.com/search")

(defn tavily-search
  "brainyard's `tavily-search`: POST `query` to Tavily's /search.
  `{:answer :query :results [{:title :url :content :score}]}` or `{:error}`.
  `:endpoint` is Tavily's unless given (a test's server)."
  [query & {:keys [api-key max-results search-depth include-answer? timeout endpoint]
            :or {max-results 5 search-depth "basic" include-answer? true timeout 15000
                 endpoint tavily-endpoint}}]
  (cond
    (str/blank? (str api-key)) {:error "tavily-search: :api-key is required"}
    (str/blank? (str query)) {:error "tavily-search: :query is required"}
    (sandbox/network-denied?) {:error (str "tavily-search failed: " (denied))}
    :else
    (try
      (let [r (http/post endpoint {:headers {"Content-Type" "application/json" "Accept" "application/json"}
                                   :body (json/write-str {:api_key api-key :query query :max_results max-results
                                                          :search_depth search-depth :include_answer include-answer?})
                                   :conn-timeout timeout :socket-timeout timeout
                                   :throw-exceptions false})
            body (try (json/read-str (:body r)) (catch Throwable _ {:raw (:body r)}))]
        (if (>= (:status r) 400)
          {:error (str "tavily-search HTTP " (:status r) ": "
                       (or (:error body) (:message body) (:detail body) (pr-str body)))}
          {:answer (:answer body)
           :query (or (:query body) query)
           :results (mapv (fn [x] {:title (str (:title x)) :url (str (:url x))
                                   :content (str (:content x)) :score (double (or (:score x) 0))})
                          (:results body))}))
      (catch Throwable e
        (rethrow-cancel e)
        {:error (str "tavily-search failed: " (ex-message e))}))))

;; --- the tools' fns (resources/brainyard/tools/{fetch-url,web-search}.edn) -------

(defn fetch-url-tool [{:keys [url timeout max-chars]} _ctx]
  (fetch-url url :timeout (or timeout 10000) :max-chars (or max-chars 100000)))

(def no-key
  "What web-search says without a key, and how to give one."
  "TAVILY_API_KEY not set (in the environment, a .env or a .secrets.env)")

(defn web-search*
  "web-search with `api-key` given: brainyard reads it from `TAVILY_API_KEY`
  and from nowhere else — a secret is no config key, which a committed
  config.edn could carry."
  [{:keys [query max-results search-depth include-answer]} api-key endpoint]
  (if (str/blank? api-key)
    {:error no-key}
    (tavily-search query :api-key api-key :endpoint endpoint
                   :max-results (or max-results 5)
                   :search-depth (or search-depth "basic")
                   :include-answer? (if (some? include-answer) include-answer true))))

(defn api-key
  "The run's `TAVILY_API_KEY`, read as byj reads a provider's key: through
  its env files' reading (`ctx`'s `:env-fn`, RFC-013: the process's value,
  else a `.env`'s, else a `.secrets.env`'s), else the process's own — where
  the process's alone missed a key set as a session's secret (byj-qvh8)."
  [ctx]
  (if-let [env (:env-fn ctx)] (env "TAVILY_API_KEY") (System/getenv "TAVILY_API_KEY")))

(defn web-search-tool [args ctx]
  (web-search* args (api-key ctx) tavily-endpoint))
