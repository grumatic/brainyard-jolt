;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.llm
  "Chat completion over jolt.http-client (and the `claude` CLI), ported from
  brainyard's `clj-llm.core.llm` / `providers`. Under `:stream?` the claude
  CLI streams, and Anthropic and the OpenAI format stream through curl
  (`post-sse`, divergence `http-streams-through-curl`), and Bedrock's event
  stream too (`bedrock-stream`, byj-2m9.4); codex waits for the whole reply
  (divergence `no-streaming`).

  An LM config is a map:
    {:provider :openai|:anthropic|:bedrock|:claude-code|:codex|:ollama|:freellm|:mock
     :model \"...\" :base-url \"...\" :api-key \"...\" :auth-token \"...\"
     :temperature 0.0 :max-tokens 4096 :timeout-ms 300000}

  `chat` takes that config and [{:role \"system\"} {:role \"user\"}] messages and
  returns {:content string :usage {:input-tokens n :output-tokens n}}."
  (:require [brainyard.user-home :as user-home]
            [clojure.edn :as edn]
            [brainyard.aws :as aws]
            [brainyard.words :as words]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [brainyard.effect :as fx]
            [brainyard.events :as events]
            [brainyard.json :as json]
            [brainyard.sandbox :as sandbox]
            [brainyard.signature :as sig]
            [jolt.http-client :as http]
            [jolt.process :as p]))

(def providers
  "Provider registry: format, defaults and where credentials come from."
  ;; :supports-json-schema? is brainyard's flag, with brainyard's values. The
  ;; OpenAI body builder is shared by every OpenAI-compatible provider, and a
  ;; server that does not know `response_format` 400s on it — freellm is a
  ;; conservative false because the backend behind it is arbitrary.
  {:openai      {:format :openai :base-url "https://api.openai.com/v1"
                 :base-url-env "OPENAI_BASE_URL" :api-key-env "OPENAI_API_KEY"
                 :model "gpt-4.1-mini" :supports-json-schema? true}
   :freellm     {:format :openai :base-url-env "FREELLM_BASE_URL"
                 :api-key-env "FREELLM_API_KEY" :model "gpt-4.1-mini"
                 :unsupported-params #{:effort}}
   :openrouter  {:format :openai :base-url "https://openrouter.ai/api/v1"
                 :api-key-env "OPENROUTER_API_KEY" :model "anthropic/claude-sonnet-4.5"
                 :supports-json-schema? true}
   :ollama      {:format :openai :base-url "http://localhost:11434/v1"
                 :model "gemma4:12b" :unsupported-params #{:effort}}
   :anthropic   {:format :anthropic :base-url "https://api.anthropic.com/v1"
                 :base-url-env "ANTHROPIC_BASE_URL" :api-key-env "ANTHROPIC_API_KEY"
                 :auth-token-env "ANTHROPIC_AUTH_TOKEN" :model "claude-sonnet-5"
                 ;; brainyard defaults :prompt-cache true on anthropic only
                 :prompt-cache? true}
   ;; `claude -p` takes no sampling parameters: `--temperature` and
   ;; `--max-tokens` are both "unknown option" on the current CLI (verified
   ;; 2026-09-24), so a temperature or a token cap on this LM is a value
   ;; nothing sends. It used to sit in the map anyway, which made every
   ;; measurement through the default provider look reproducible when the
   ;; sampler was free to move: two runs of one arm over the same 26 examples
   ;; came back 0.731 and 0.962 (`byj-gly.126`). brainyard has the same hole
   ;; and additionally passes `--max-tokens`, which this CLI now rejects — so
   ;; omitting it here is right, not a gap to close.
   :claude-code {:format :claude-code :model "opus"
                 :unsupported-params #{:temperature :max-tokens}}
   ;; `codex exec` on the person's Codex sign-in (byj-gly.430.9, RFC-049): a
   ;; ChatGPT plan, not an API key. No :model — Codex's own default unless one
   ;; is named — and, as `claude -p`, no sampling parameters
   :codex       {:format :codex :model nil
                 :unsupported-params #{:temperature :max-tokens}}
   ;; Bedrock speaks through the aws CLI (divergence `bedrock-via-cli`), which
   ;; already resolves profiles, SSO and regions; a streamed call is signed
   ;; here and sent through curl, the CLI exporting its credentials (byj-2m9.4).
   :bedrock     {:format :bedrock :model "us.anthropic.claude-haiku-4-5-20251001-v1:0"
                 :region-env "AWS_REGION" :region "us-east-1" :prompt-cache? true}
   :mock        {:format :mock :model "mock"}})

(def process-secrets
  "The variables a model run as a process reads its sign-in or key from: what
  a session's `.secrets.env` gives that process, and no other (byj-o2mg).
  Claude Code's token or key, Codex's key."
  {:claude-code ["CLAUDE_CODE_OAUTH_TOKEN" "ANTHROPIC_API_KEY" "ANTHROPIC_AUTH_TOKEN" "ANTHROPIC_BASE_URL"]
   :codex ["OPENAI_API_KEY" "CODEX_API_KEY" "OPENAI_BASE_URL"]})

(def provider-efforts
  "The effort levels each provider takes (the `:effort` key, byj-zpx9), lowest
  first: what `claude -p --effort` accepts, Anthropic's `output_config.effort`
  (Bedrock's Anthropic models the same body), OpenAI's `reasoning_effort` and
  Codex's `model_reasoning_effort` (no `max`), OpenRouter's `reasoning.effort`.
  A provider not here takes none. A model narrower than its provider is
  named in `resources/brainyard/sampling.edn`'s `:efforts`: `model-efforts`."
  {:claude-code [:low :medium :high :xhigh :max]
   :anthropic   [:low :medium :high :xhigh :max]
   :bedrock     [:low :medium :high :xhigh :max]
   :openai      [:low :medium :high :xhigh]
   :codex       [:low :medium :high :xhigh]
   :openrouter  [:low :medium :high]})

(def ^:private no-temperature
  "The model-id patterns that refuse a temperature: `resources/brainyard/sampling.edn`."
  (delay (mapv re-pattern (:no-temperature (edn/read-string (slurp (io/resource "brainyard/sampling.edn")))))))

(def ^:private max-tokens-by-model
  "`resources/brainyard/sampling.edn`'s `:max-tokens`, each pattern compiled."
  (delay (mapv (fn [[re n]] [(re-pattern re) n])
               (:max-tokens (edn/read-string (slurp (io/resource "brainyard/sampling.edn")))))))

(defn default-max-tokens
  "The reply room `model` gets when nothing asks for another: the first of
  `sampling.edn`'s `:max-tokens` whose pattern is in its id, else 8192 (byj-hzp)."
  [model]
  (or (some (fn [[re n]] (when (re-find re (str model)) n)) @max-tokens-by-model)
      8192))

(def ^:private context-tokens-by-model
  "`resources/brainyard/sampling.edn`'s `:context-tokens`, each pattern compiled."
  (delay (mapv (fn [[re n]] [(re-pattern re) n])
               (:context-tokens (edn/read-string (slurp (io/resource "brainyard/sampling.edn")))))))

(defonce ^{:doc "The context window a provider REPORTED for a model it ran, by the model as
  byj asked for it and as the provider named it: `{model tokens}` (byj-19c6).
  The claude CLI says it in each result's `modelUsage` — `contextWindow`, for
  the model an alias resolved to — so `sonnet`, which names no version, is
  known once a call has run."}
  reported-context-tokens
  (atom {}))

(defn note-cli-window!
  "Keep the context window the claude CLI's `result` reports for the call that
  asked for `model`: the `modelUsage` entry that read the most input — the
  call's own model, not one the CLI asked on the side — under `model` and under
  the id it resolved to. Nothing when it reports none (byj-19c6)."
  [model result]
  (when-let [[id u] (->> (:modelUsage result)
                         (filter (fn [[_ u]] (pos-int? (:contextWindow u))))
                         (sort-by (fn [[_ u]] (- (+ (or (:inputTokens u) 0) (or (:cacheReadInputTokens u) 0)
                                                    (or (:cacheCreationInputTokens u) 0)))))
                         first)]
    (let [n (:contextWindow u)]
      (swap! reported-context-tokens assoc (name id) n)
      (when-not (str/blank? (str model))
        (swap! reported-context-tokens assoc (str model) n))
      n)))

(defn model-context-tokens
  "`model`'s context window: what its provider reported for it
  (`reported-context-tokens`, byj-19c6), else the first of `sampling.edn`'s
  `:context-tokens` whose pattern is in its id, else nil (byj-gm6m)."
  [model]
  (or (get @reported-context-tokens (str model))
      (some (fn [[re n]] (when (re-find re (str model)) n)) @context-tokens-by-model)))

(defn with-max-tokens
  "`lm` asking at most `n` tokens a reply — the person's `:max-output-tokens` —
  or, `n` nil, its model's own (`default-max-tokens`); `lm` as it is when its
  provider sends no max-tokens (claude -p, codex) (byj-3dr)."
  [lm n]
  (if (contains? (:unsupported-params lm) :max-tokens)
    (dissoc lm :max-tokens)
    (assoc lm :max-tokens (or n (default-max-tokens (:model lm))))))

(defn takes-temperature?
  "Does `model` accept a temperature? Not the models `sampling.edn` names:
  Claude Opus 4.7 and later, and GPT-5.6, answer any temperature with a
  validation error, so every call failed until a request to one left it out
  (byj-gly.369)."
  [model]
  (not-any? #(re-find % (str model)) @no-temperature))

(defn samples-freely?
  "Can this LM's randomness NOT be pinned? True when the provider takes no
  temperature, or the model takes none (`takes-temperature?`), so two
  identical calls may differ and a single evaluation pass measures the
  sampler as much as the change (`byj-gly.126`).

  `brainyard.programs` stamps an evaluation with it; `evaluate` itself cannot,
  because it is handed a program and never learns what is behind it (RFC-021)."
  [lm]
  (or (contains? (:unsupported-params lm) :temperature)
      (not (takes-temperature? (:model lm)))))

(defn merge-base-url-path
  "brainyard's `providers/merge-base-url-path`: a `:base-url-env` override
  against the provider's static base URL. A gateway is given as its origin
  (`ANTHROPIC_BASE_URL=http://litellm:4000`, as Claude Code takes it), while
  the static URL carries the API's version path (`…/v1`) and a call appends
  only the endpoint (`/messages`) — taken verbatim, the override is called at
  `/messages` and 404s (byj-gly.446). An override with no path inherits the
  static URL's; one with a path (`https://gw/anthropic/v1`) is kept as it is."
  [override static-url]
  (let [trimmed (str/replace (str/trim override) #"/+$" "")
        path-of (fn [u] (when u (second (re-matches #"(?:[A-Za-z][A-Za-z0-9+.-]*://)?[^/]*(/.*)?" u))))]
    (if (str/blank? (path-of trimmed))
      (str trimmed (path-of static-url))
      trimmed)))

(declare model-efforts)

(defn- env-creds
  "What a provider `spec` takes from the environment `env` (a fn of a
  name): its base URL, key, token, region and AWS profile, those `env` has."
  [spec env]
  (let [blank->nil #(when-not (str/blank? %) %)
        {:keys [base-url-env api-key-env auth-token-env region-env]} spec]
    (into {} (remove (comp nil? val)
                     {:base-url (some-> base-url-env env blank->nil (merge-base-url-path (:base-url spec)))
                      :api-key (some-> api-key-env env blank->nil)
                      :auth-token (some-> auth-token-env env blank->nil)
                      :region (some-> region-env env blank->nil)
                      :profile (some-> (env "AWS_PROFILE") blank->nil)}))))

(defn with-env-creds
  "`lm` with what its provider takes from the environment read again from
  `env`: each such value `create-lm` took from the environment, or that
  `lm` lacks, set to what `env` says now; one given explicitly is kept. A
  session's own `.env` is read again at each turn's start, so a key written
  there after the session opened reaches its next call (byj-tbku). `lm`
  as it is for a provider not in the registry (the mock, a test's)."
  [lm env]
  (if-let [spec (and env (get providers (:provider lm)))]
    (let [owned (:env-creds lm #{})
          now (env-creds spec env)
          take (into {} (filter (fn [[k _]] (or (contains? owned k) (nil? (get lm k)))) now))]
      (cond-> (merge lm take)
        (seq take) (assoc :env-creds (into owned (keys take)))))
    lm))

(defn create-lm
  "Resolve an LM config for provider from the registry and `env` (a fn of a var
  name), with explicit overrides winning.

  A parameter the provider cannot convey is REMOVED rather than carried: an LM
  map must not report a temperature that no request will contain. What a caller
  asked for explicitly is kept under `:ignored-params` so the call can say it
  was dropped — a hint that cannot be honoured degrades and announces itself,
  as an unresolvable `:lm` or `:tier` does (RFC-005). An `:effort` the model
  does not take (`model-efforts`) goes the same way: a project's default
  level meets every model its sessions pick (byj-225h)."
  [provider env overrides]
  (let [{:keys [base-url-env api-key-env auth-token-env] :as spec}
        (or (get providers provider)
            (throw (ex-info (str "unknown provider " provider
                                 " (known: " (str/join ", " (map name (keys providers))) ")")
                            {:provider provider})))
        model (or (:model overrides) (:model spec))
        from-env (env-creds spec env)
        given (into {} (remove (comp nil? val) overrides))
        owned (set (remove #(contains? given %) (keys from-env)))
        lm (cond-> (merge {:provider provider :temperature 0.0 :max-tokens (default-max-tokens model) :timeout-ms 300000}
                          (dissoc spec :base-url-env :api-key-env :auth-token-env :region-env)
                          from-env
                          given)
             ;; which of them the environment gave, so a session's .env read
             ;; again at a turn's start can give them again
             ;; (`with-env-creds`, byj-tbku)
             (seq owned) (assoc :env-creds owned))
        unsupported (:unsupported-params lm)
        ;; only what the CALLER asked for is worth reporting; the defaults
        ;; above were never honoured on such a provider and never could be
        asked (select-keys (into {} (remove (comp nil? val) overrides)) (vec unsupported))
        kept (apply dissoc lm unsupported)
        effort (some-> (:effort kept) name keyword)
        untaken? (and effort (not (some #{effort} (model-efforts provider (:model kept)))))
        asked (cond-> asked untaken? (assoc :effort effort))]
    (cond-> kept
      untaken? (dissoc :effort)
      (seq asked) (assoc :ignored-params asked))))

(defn split-lm-label
  "brainyard's `split-lm-str`: `\"provider/model\"`, or the legacy
  `\"provider:model\"`. The FIRST separator wins, so an openrouter id that
  itself contains a slash (`openrouter/anthropic/claude-sonnet-4.5`) survives."
  [s]
  (let [s (str/trim (str s))]
    (when-not (str/blank? s)
      (let [i (or (str/index-of s "/") (str/index-of s ":"))]
        (when (and i (pos? i) (< (inc i) (count s)))
          [(subs s 0 i) (subs s (inc i))])))))

(defn lm-label
  "`provider/model`, or just the provider when a run named no model — a label
  reads back as the thing you would type to ask for it (`parse-lm-label`)."
  [lm]
  (str (some-> (:provider lm) name)
       (when-not (str/blank? (str (:model lm))) (str "/" (:model lm)))))

(defn parse-lm-label
  "The LM a `\"provider/model\"` label names, or **nil** when it names no known
  provider — brainyard's `parse-lm-str`, which swallows the error on purpose: a
  label that cannot be honoured must not fail a call that already had a working
  LM. Credentials still come from the environment, never from the label, so a
  params file can choose a model without carrying a key — pass the RUN's env fn
  where there is one, or a key found only in a `.env` is invisible here."
  ([label] (parse-lm-label label #(System/getenv %)))
  ([label env]
   (try
     (when-let [[provider model] (split-lm-label label)]
       (create-lm (keyword provider) env {:model model}))
     (catch Throwable _ nil))))

(def curated-models
  "The models `/model` offers, most useful first: `[{:provider :model
  :description}]` from `resources/brainyard/models.edn` — brainyard's
  `get-popular-models`, for the providers this port reaches."
  (delay (edn/read-string (slurp (io/resource "brainyard/models.edn")))))

(def ^:private efforts-by-model
  "`resources/brainyard/sampling.edn`'s `:efforts`, each pattern compiled."
  (delay (mapv (fn [[re levels]] [(re-pattern re) (set levels)])
               (:efforts (edn/read-string (slurp (io/resource "brainyard/sampling.edn")))))))

(defn model-efforts
  "The effort levels `provider`'s `model` takes, lowest first: its provider's
  (`provider-efforts`), narrowed by the first `sampling.edn` `:efforts`
  pattern its id matches (an older model takes fewer, or none). Empty: it
  takes none (byj-zpx9)."
  [provider model]
  (let [all (get provider-efforts (keyword (name provider)) [])
        narrow (some (fn [[re levels]] (when (re-find re (str model)) levels)) @efforts-by-model)]
    (if narrow (filterv narrow all) all)))

(defn with-effort
  "`lm` asking `effort` — a level name, or nil for the model's own default —
  as `create-lm` would have built it: a level the model does not take
  (`model-efforts`) is left off and named under `:ignored-params`, so the
  call says it was dropped (byj-225h). What `lm` asked before is replaced, so
  an edit or a `/model` switch mid-session gives the level in force to the LM
  in force (byj-fzrc)."
  [lm effort]
  (let [effort (some-> effort name keyword)
        ignored (dissoc (:ignored-params lm) :effort)
        base (cond-> (dissoc lm :effort :ignored-params) (seq ignored) (assoc :ignored-params ignored))]
    (cond
      (nil? effort) base
      (some #{effort} (model-efforts (:provider lm) (:model lm))) (assoc base :effort effort)
      :else (assoc-in base [:ignored-params :effort] effort))))

(defn asked-lm
  "The LM a turn runs on when it asks for model `label` (`provider/model`)
  and `effort` (a level name), each blank for what is in force (byj-1wp1): a
  workflow stage or its master asking their role's. On top of `base`, the LM
  in force: `label`'s model, else `base`'s; `effort`, else what `base` asks
  (or asked and its model dropped), put on that model as `with-effort` puts
  it, a level it does not take said dropped. A label naming no provider byj
  knows leaves `base`'s model. A stand-in `base` (the mock, or a CLI a test
  swapped in) is kept for any label but one of its own provider, whose model
  it takes, so no test or offline run reaches a live model. `env` gives the
  credentials, never the label."
  [base label effort env]
  (let [label (some-> label str str/trim not-empty)
        effort (some-> effort name str/trim not-empty keyword)
        stand-in? (or (= :mock (:provider base)) (:cli-command base))
        named (when label (parse-lm-label label env))
        lm (cond
             (nil? named) base
             (not stand-in?) named
             (= (:provider named) (:provider base)) (assoc base :model (:model named))
             :else base)]
    (with-effort lm (or effort (:effort base) (get-in base [:ignored-params :effort])))))

(defn lm-status
  "An LM as the footer shows it: its label, then the effort it asks when it
  asks one — `claude-code/opus · high` (byj-fzrc)."
  [lm]
  (when-let [label (not-empty (lm-label lm))]
    (str label (some->> (:effort lm) name (str " · ")))))

(defn model-label
  "What `/model` switches to for `s`: `provider/model` as written, or a bare
  model id (`sonnet`) as the first curated entry of that id — brainyard's
  `/model haiku`. nil when a bare id names nothing curated."
  [s]
  (let [s (str/trim (str s))]
    (when-not (str/blank? s)
      ;; the curated ids first: `gemma4:12b` is an ollama model, and the legacy
      ;; `provider:model` form would read it as a provider named gemma4
      (or (some (fn [{:keys [provider model]}]
                  (when (= s model) (str (name provider) "/" model)))
                @curated-models)
          (when (split-lm-label s) s)))))

(def tiers
  "brainyard's work tiers, cheapest first. The vector IS the ordering used by
  `clamp-tier`; there is no separate rank table to drift from it."
  [:light :standard :deep])

(def tier-rank (into {} (map-indexed (fn [i t] [t i])) tiers))

(defn coerce-tier
  "A tier from a keyword, a string, or a string with a leading colon — nil when
  it names none. brainyard returns nil rather than a default here on purpose,
  so a caller can tell \"not specified\" from \"specified as :light\"."
  [tier]
  (let [t (cond (keyword? tier) tier
                (string? tier) (keyword (str/replace (str/trim tier) #"^:" ""))
                :else nil)]
    (when (contains? tier-rank t) t)))

(defn tier-lm
  "The LM a work tier names, or nil when the table has no entry for it —
  brainyard's `resolve-tier-lm`. The table ships all-nil, so tiers are INERT
  until someone configures them: nil means \"no override\", which leaves the
  call on the LM it already had.

  An unparseable label is nil too, not a fallback to the ambient LM: letting a
  typo silently pin every call to the session model would hide the typo."
  ([table tier] (tier-lm table tier #(System/getenv %)))
  ([table tier env]
   (let [label (get table (coerce-tier tier))]
     (when (and (string? label) (not (str/blank? label)))
       (parse-lm-label label env)))))

(defn- marked-lm
  "The curated model of `lm`'s own provider that carries `mark` (`:light?`,
  `:standard?`), resolved as `/model` resolves a label, or nil."
  [lm mark env]
  (when-let [{:keys [provider model]} (some #(when (and (mark %) (= (:provider lm) (:provider %))) %)
                                            @curated-models)]
    (parse-lm-label (str (name provider) "/" model) env)))

(defn light-lm
  "The light model of `lm`'s own provider, or nil when it names none: the
  curated entry marked `:light? true` in `resources/brainyard/models.edn`
  (byj-gly.367). A light-tier call with no tier table entry runs here, on the
  session's provider — never another one, which would bill a different account
  or need a login this run does not have. Resolved as `/model` resolves a
  label, so credentials come from `env`."
  ([lm] (light-lm lm #(System/getenv %)))
  ([lm env]
   (marked-lm lm :light? env)))

(defn standard-lm
  "The standard-tier model of a session on `lm`: what `table`
  (`:agent-lm-tiers`) names for `:standard`, else the curated entry of `lm`'s
  own provider marked `:standard? true`, or nil when there is neither. What
  the auto-mode classifier asks (byj-2l3b); a predictor's `:standard` tier
  reads the table alone (RFC-005)."
  [lm table env]
  (or (tier-lm table :standard env)
      (marked-lm lm :standard? env)))

;; --- errors & retry ---------------------------------------------------------

(defn- retryable-status? [s] (or (= 429 s) (= 408 s) (<= 500 s 599)))

(defn usage-cap?
  "A 429 saying the account has no credit left: no wait makes it pass, so a
  retry only wastes time (as samizdat's adapter/usage-cap?; provenance P-4)."
  [status decoded msg]
  (and (= 429 status)
       (or (= "insufficient_quota" (get-in decoded [:error :code]))
           (boolean (re-find #"(?i)no credits|insufficient.quota|credit balance|billing" (str msg))))))

(def max-retry-wait-ms
  "The longest wait a provider may ask for before a retry is still worth
  making within the call: one asking for more fails now, saying how long it
  asked, rather than holding the turn for it."
  120000)

(defn retry-after-ms
  "The wait a response's headers ask for before a retry, in ms, or nil:
  `retry-after-ms` (OpenAI's), else `retry-after` in seconds (Anthropic's,
  and HTTP's; the HTTP-date form is not read). Header names are matched
  whatever their case."
  [headers]
  (let [h (into {} (map (fn [[k v]] [(str/lower-case (name k)) (str/trim (str v))])) headers)
        num (fn [s] (try (Double/parseDouble s) (catch Throwable _ nil)))]
    (some-> (or (some-> (h "retry-after-ms") num)
                (some-> (h "retry-after") num (* 1000)))
            long
            (max 0))))

(defn- api-error [provider status body headers]
  (let [decoded (try (json/read-str body) (catch Throwable _ nil))
        msg (or (get-in decoded [:error :message]) (:message decoded)
                (subs (str body) 0 (min 300 (count (str body)))))
        wait (retry-after-ms headers)
        too-long? (and wait (> wait max-retry-wait-ms))]
    (ex-info (cond-> (str (name provider) " API error " status ": " msg)
               too-long? (str " (it asks to wait " (quot wait 1000) " s before trying again)"))
             (cond-> {:status status
                      :retryable? (and (retryable-status? status) (not (usage-cap? status decoded msg)) (not too-long?))
                      :fatal? (usage-cap? status decoded msg)}
               wait (assoc :retry-after-ms wait)))))

(defn with-retry
  "Call f, retrying on ex-data :retryable? with exponential backoff and jitter.
  brainyard's `retry-with-backoff`: the policy is `fx/retry-backoff` over
  `fx/task-of f`, so the backoff sleep is cancellable and a cancelled turn
  reaching this call ends it with InterruptedException instead of waiting out
  the backoff. A cancellation is never retried.

  opts: :max-retries (3), :base-delay-ms (1000), :on-retry
  (fn [{:attempt :max :delay-ms :error}]), fired before each wait. An
  error's `:retry-after-ms` — what the provider's Retry-After asked for — is
  the least the wait may be."
  [{:keys [max-retries base-delay-ms on-retry] :or {max-retries 3 base-delay-ms 1000}} f]
  (fx/run-value!!
   (fx/retry-backoff {:max-retries max-retries
                      :base-delay-ms base-delay-ms
                      :retryable? #(boolean (:retryable? (ex-data %)))
                      ;; the provider's Retry-After floors the wait (byj-ku1.5)
                      :retry-after-ms #(:retry-after-ms (ex-data %))
                      :on-retry on-retry}
                     (fx/task-of f))))

(def ^:private credential-headers
  "Header names whose value never reaches a log."
  #{"authorization" "x-api-key" "api-key" "cookie" "proxy-authorization" "x-amz-security-token"})

(defn- redact
  "Headers with credentials replaced, the rest kept.

  brainyard logs no headers at all and pays for it: a logged call is replayable
  in body and URL only, leaving auth, `anthropic-version` and the beta headers
  to be reconstructed by hand. Those decide how a provider answers, so dropping
  them all to protect one is the wrong trade (divergence `wire-headers-redacted`)."
  [headers]
  (into {} (map (fn [[k v]]
                  [k (if (credential-headers (str/lower-case (name k))) "[redacted]" v)])
                headers)))

(declare without-image-data)

(defn- refuse-denied!
  "Throw, not to be retried, when this run is denied the network (byj-1v78.43)."
  []
  (when (sandbox/network-denied?)
    (throw (ex-info (str "network error: " sandbox/network-denied-words) {:retryable? false}))))

(defn- post-json [lm url headers body on-event]
  (refuse-denied!)
  (let [t0 (System/currentTimeMillis)
        _ (events/emit! on-event :llm.wire/request
                        {:provider (:provider lm) :model (:model lm) :url url
                         :body (without-image-data body) :headers (redact headers)})
        resp (try
               (http/post url {:headers (merge {"Content-Type" "application/json"} headers)
                               :body (json/write-str body)
                               :socket-timeout (:timeout-ms lm)
                               :conn-timeout 15000
                               :throw-exceptions false})
               (catch Throwable e
                 ;; a cancelled turn interrupts the read (http-client reads in
                 ;; 250 ms slices); wrapped as a retryable network error it
                 ;; would read as a provider failure and enter the retry path
                 ;; instead of ending the call as a cancellation
                 (if (fx/cancelled? e)
                   (throw e)
                   (do (events/emit! on-event :llm.wire/failed
                                     {:duration-ms (- (System/currentTimeMillis) t0)
                                      :error (ex-message e) :retryable? true})
                       (throw (ex-info (str "network error: " (ex-message e)) {:retryable? true}))))))]
    (if (<= 200 (:status resp) 299)
      (do (events/emit! on-event :llm.wire/response
                        {:status (:status resp)
                         :duration-ms (- (System/currentTimeMillis) t0)
                         :body (:body resp)})
          (json/read-str (:body resp)))
      (let [e (api-error (:provider lm) (:status resp) (:body resp) (:headers resp))]
        (events/emit! on-event :llm.wire/failed
                      {:status (:status resp)
                       :duration-ms (- (System/currentTimeMillis) t0)
                       :error (:body resp)
                       :retryable? (boolean (:retryable? (ex-data e)))})
        (throw e)))))

;; --- providers ---------------------------------------------------------------

(defmulti chat*
  "Provider call. `opts` may carry :json-schema, the reply's schema, for
  providers with a structured-output path (claude-code)."
  (fn [lm _messages _opts] (:format lm)))

(defn json-schema-strict?
  "OpenAI's `strict` flag for a `json_schema` response format, as brainyard's
  `json-schema-strict?` resolves it: an explicit `:json-schema-strict?` on the
  LM config wins, else strict exactly when the schema is strict-eligible.

  Auto-detection is the point. Strict mode forbids an optional property, so a
  schema with one 400s the whole request — and `strict:false` still sends the
  schema, which is API-level guidance rather than enforcement. Either way the
  reply is parsed and normalised downstream (`sig/normalize-outputs`), so the
  guarantee never rested on the flag."
  [lm json-schema]
  (if (contains? lm :json-schema-strict?)
    (boolean (:json-schema-strict? lm))
    (sig/strict-eligible? json-schema)))

;; --- images (byj-6xl.3) ---------------------------------------------------------
;; A message may carry `:images`, `[{:media-type "image/png" :data base64} …]`:
;; what read-file read this turn and what the person's prompt held. Each body
;; builder writes them its provider's way, before the message's text, as
;; Anthropic advises; brainyard sends no images (divergence
;; `images-reach-the-model`).

(def image-formats
  "The provider formats whose requests carry a message's `:images`; any other
  provider is sent the text alone, and `chat` says so."
  #{:anthropic :openai :bedrock :claude-code :mock})

(defn- anthropic-image [{:keys [media-type data]}]
  {:type "image" :source {:type "base64" :media_type media-type :data data}})

(defn stable-blocks
  "Message `m`'s text as two Messages API blocks, its `:stable-head`
  (`signature/stable-head`) marked for the cache and then the rest, or nil
  when it has none. `before` is text sent ahead of it."
  [{:keys [content stable-head]} & [before]]
  (when (and (not (str/blank? stable-head)) (str/starts-with? (str content) stable-head))
    [{:type "text" :text (str before stable-head) :cache_control {:type "ephemeral"}}
     {:type "text" :text (subs content (count stable-head))}]))

(defn anthropic-message
  "`m` as a Messages API message: with `:images`, its content is their blocks
  then its text. With `append?` and an `:append` (`signature/append-blocks`),
  its content is those blocks, the last marked for the cache, then the closing
  line: the turn's next call only adds blocks, and reads this one up to its
  mark (RFC-015, byj-mprr). With a `:stable-head`, its text is two blocks, the
  first, that head, marked (`stable-blocks`)."
  ([m] (anthropic-message m false))
  ([m append?]
   (let [{:keys [blocks closing]} (when append? (:append m))
         halves (when append? (stable-blocks m))
         m (dissoc m :parts :append :stable-head)]
     (cond
       halves (-> m (dissoc :images) (assoc :content halves))

       (seq blocks)
       (-> m (dissoc :images)
           (assoc :content (-> (mapv (fn [{:keys [text image]}]
                                       (if image (anthropic-image image) {:type "text" :text text}))
                                     blocks)
                               (update (dec (count blocks)) assoc :cache_control {:type "ephemeral"})
                               (conj {:type "text" :text (str "\n\n" closing)}))))

       (seq (:images m))
       (-> m (dissoc :images)
           (assoc :content (conj (mapv anthropic-image (:images m)) {:type "text" :text (str (:content m))})))

       :else (dissoc m :images)))))

(defn openai-message
  "`m` as a chat-completions message: with `:images`, its content is its text
  then each image as a `data:` URL."
  [m]
  (let [m (dissoc m :parts :append :stable-head)]
    (if (seq (:images m))
      (-> m (dissoc :images)
          (assoc :content (into [{:type "text" :text (str (:content m))}]
                                (for [{:keys [media-type data]} (:images m)]
                                  {:type "image_url" :image_url {:url (str "data:" media-type ";base64," data)}}))))
      (dissoc m :images))))

(defn- bedrock-image [{:keys [media-type data]}]
  {:image {:format (last (str/split (str media-type) #"/")) :source {:bytes data}}})

(defn- bedrock-content
  "A message's content as Converse's and Nova's blocks: its images, then its
  text."
  [m]
  (conj (mapv bedrock-image (:images m)) {:text (:content m)}))

(defn- nova-append-content
  "A Nova message's content from its `:append` blocks, then the closing line.
  A `cachePoint` on the last two text blocks: Nova reads the cache only at a
  point the request names again, where Anthropic looks back for one, so the
  point of the call before has to be there still (measured, RFC-015)."
  [{:keys [blocks closing]}]
  (let [points (set (take-last 2 (keep-indexed (fn [i b] (when (:text b) i)) blocks)))]
    (conj (vec (map-indexed (fn [i {:keys [text image]}]
                              (cond-> (if image (bedrock-image image) {:text text})
                                (contains? points i) (assoc :cachePoint {:type "default"})))
                            blocks))
          {:text (str "\n\n" closing)})))

(defn without-image-data
  "`x` — a body, a message list, a stdin line — with each image's base64
  replaced by its length: what an event records, since a log line per call
  holding megabytes of image would be the log (RFC-026)."
  [x]
  (walk/postwalk
   (fn [v]
     (cond
       (not (map? v)) v
       (and (= "base64" (:type v)) (string? (:data v))) (assoc v :data (str "<" (count (:data v)) " base64 chars>"))
       (and (string? (:url v)) (str/starts-with? (:url v) "data:image/"))
       (assoc v :url (str (first (str/split (:url v) #"," 2)) ",<" (count (:url v)) " chars>"))
       (string? (:bytes v)) (assoc v :bytes (str "<" (count (:bytes v)) " base64 chars>"))
       (and (:media-type v) (string? (:data v))) (assoc v :data (str "<" (count (:data v)) " base64 chars>"))
       :else v))
   x))

(defn message-images
  "Every image the messages carry."
  [messages]
  (vec (mapcat :images messages)))

;; --- streaming over curl (byj-2m9.2) ---------------------------------------------
;; jolt.http-client reads a whole response before it hands any of it over
;; (its `recv-all`), so a reply cannot stream through it. curl can, and
;; `fx/streaming-process` already reads a child's stdout line by line as it
;; arrives — the claude CLI's stream — and destroys its tree on a cancel or a
;; timeout. The credentials go on curl's stdin as its config (`--config -`),
;; never on its argv, which any process on the machine can read; the body
;; goes in a file of a private folder, gone when the call settles, since a
;; config line holds ~10 MB and a body with images can hold more.

(def curl-available?
  "Is there a curl on PATH to stream through? Without one a call waits for
  the whole reply, as before."
  (delay (boolean (some #(.canExecute (io/file % "curl"))
                        (str/split (or (System/getenv "PATH") "") #":")))))

(defn- curl-quote
  "`s` as a double-quoted curl config value: curl unescapes `\\\\`, `\\\"`,
  `\\n`, `\\r` and `\\t` inside one."
  [s]
  (str "\"" (-> (str s)
                (str/replace "\\" "\\\\")
                (str/replace "\"" "\\\"")
                (str/replace "\n" "\\n")
                (str/replace "\r" "\\r")
                (str/replace "\t" "\\t"))
       "\""))

(defn curl-config
  "The config a streaming POST is given on curl's stdin: the URL, each header
  — the credential among them — and the body file."
  [url headers body-file]
  (str (str/join "\n" (concat [(str "url = " (curl-quote url))]
                              (for [[k v] headers] (str "header = " (curl-quote (str k ": " v))))
                              [(str "data-binary = " (curl-quote (str "@" body-file)))]))
       "\n"))

(def curl-sse-args
  "curl for a streamed reply: the status and headers first (`--include`, for
  an error's status and a Retry-After), nothing buffered, http(s) only, the
  rest from the config on stdin."
  ["curl" "--silent" "--show-error" "--include" "--no-buffer"
   "--proto" "=https,http" "--connect-timeout" "15" "--config" "-"])

(defn sse-lines
  "A stateful `(fn [line])` over `curl --include`'s output: the head — the
  status and the headers, a proxy's or a 100's skipped — then, on a 2xx, each
  `data:` line's payload to `on-data`, else the body kept for the error.
  `(deref state)` is `{:status :headers :body [lines] :data? bool}`."
  [on-data]
  (let [state (atom {:phase :head :headers {} :body []})]
    {:state state
     :on-line
     (fn [raw]
       (let [line (str/replace (str raw) #"\r$" "")
             {:keys [phase status data?]} @state
             status-line (re-find #"^HTTP/\S+ (\d{3})" line)]
         (cond
           ;; a new head: the first, or the real one after a proxy's CONNECT
           ;; or a 100 Continue, before any data came
           (and status-line (not data?))
           (swap! state assoc :phase :head :status (parse-long (second status-line)) :headers {})
           (= :head phase)
           (if (str/blank? line)
             (swap! state assoc :phase :body)
             (when-let [i (str/index-of line ":")]
               (swap! state assoc-in [:headers (str/lower-case (str/trim (subs line 0 i)))] (str/trim (subs line (inc i))))))
           (and (<= 200 (or status 0) 299) (str/starts-with? line "data:"))
           (do (swap! state assoc :data? true)
               (on-data (str/trim (subs line 5))))
           (not (<= 200 (or status 0) 299))
           (swap! state update :body conj line)
           :else nil)))}))

(defn- post-sse
  "POST `body` to `url` with `stream: true` and read the reply as it streams:
  each `data:` payload, decoded, to `on-event` — the provider's own fold —
  until curl ends. Returns `{:status}`; throws as `post-json` does, an error
  status through `api-error`, a curl that reached nothing as a retryable
  network error."
  [lm url headers body on-wire on-data]
  (refuse-denied!)
  (let [t0 (System/currentTimeMillis)
        dir (io/file (System/getProperty "java.io.tmpdir") (str "byj-sse-" (random-uuid)))
        body-file (io/file dir "body.json")]
    (events/emit! on-wire :llm.wire/request
                  {:provider (:provider lm) :model (:model lm) :url url :stream true
                   :body (without-image-data body) :headers (redact headers)})
    (try
      (.mkdirs dir)
      ;; the folder its owner's alone, where the temporary directory is shared
      (try (doseq [[set-fn] [[#(.setReadable ^java.io.File dir %1 %2)] [#(.setWritable ^java.io.File dir %1 %2)] [#(.setExecutable ^java.io.File dir %1 %2)]]]
             (set-fn false false) (set-fn true true))
           (catch Throwable _ nil))
      (spit body-file (json/write-str body))
      (let [{:keys [state on-line]} (sse-lines (fn [payload]
                                                 (when-not (= "[DONE]" payload)
                                                   (when-let [e (try (json/read-str payload) (catch Throwable _ nil))]
                                                     (on-data e)))))
            r (try
                (fx/run-value!! (fx/timeout (apply fx/streaming-process {:in (curl-config url headers (.getPath body-file))
                                                                         :out :string :err :string}
                                                   on-line curl-sse-args)
                                            (or (:timeout-ms lm) 300000) ::timeout))
                (catch Throwable e
                  (if (fx/cancelled? e) (throw e)
                      (throw (ex-info (str "network error: " (ex-message e)) {:retryable? true})))))
            {:keys [status headers body]} @state
            fail! (fn [ex retryable?]
                    (events/emit! on-wire :llm.wire/failed {:status status :duration-ms (- (System/currentTimeMillis) t0)
                                                            :error (ex-message ex) :retryable? retryable?})
                    (throw ex))]
        (cond
          (= ::timeout r) (fail! (ex-info (str (name (:provider lm)) " stream timed out") {:retryable? true}) true)
          (nil? status) (fail! (ex-info (str "network error: curl exit " (:exit r) ": " (str/trim (str (:err r)))) {:retryable? true}) true)
          (not (<= 200 status 299)) (let [e (api-error (:provider lm) status (str/join "\n" body) headers)]
                                      (fail! e (boolean (:retryable? (ex-data e)))))
          :else {:status status :duration-ms (- (System/currentTimeMillis) t0)}))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f))))))

(defn anthropic-stream-fold
  "Anthropic's events folded into the reply: each `text_delta` to `on-chunk`
  as it comes, the usage from `message_start` and `message_delta`, an `error`
  event kept. `(deref acc)` is `{:text :usage :error}`."
  [on-chunk]
  (let [acc (atom {:text (StringBuilder.) :usage {}})]
    {:acc acc
     :on-data
     (fn [{:keys [type] :as e}]
       (case type
         "message_start" (swap! acc update :usage merge (get-in e [:message :usage]))
         "content_block_delta" (when (= "text_delta" (get-in e [:delta :type]))
                                 (let [t (str (get-in e [:delta :text]))]
                                   (.append ^StringBuilder (:text @acc) t)
                                   (when on-chunk (on-chunk t))))
         "message_delta" (swap! acc update :usage merge (:usage e))
         "error" (swap! acc assoc :error (:error e))
         nil))}))

(defn openai-stream-fold
  "OpenAI's chunks folded into the reply: each `delta.content` to `on-chunk`,
  the usage from the chunk that carries it (`stream_options.include_usage`)."
  [on-chunk]
  (let [acc (atom {:text (StringBuilder.) :usage nil})]
    {:acc acc
     :on-data
     (fn [e]
       (when-let [t (get-in e [:choices 0 :delta :content])]
         (.append ^StringBuilder (:text @acc) (str t))
         (when on-chunk (on-chunk (str t))))
       (when-let [u (:usage e)] (swap! acc assoc :usage u))
       (when-let [err (:error e)] (swap! acc assoc :error err)))}))

(defn- stream-error [provider err]
  (ex-info (str (name provider) " API error in stream: " (or (:message err) (pr-str err)))
           {:retryable? (contains? #{"overloaded_error" "api_error" "rate_limit_error"} (:type err))}))

(def openai-stream-usage-providers
  "The OpenAI-format providers asked for the usage in their stream
  (`stream_options`); a stricter server 400s on a field it does not know, so
  the others stream without it and their calls go unpriced."
  #{:openai :openrouter :ollama})

(defn- stream?
  "Is this call streamed through curl? Under `:stream?`, with curl on PATH,
  and only when an `:on-chunk` is there to be handed the reply: a call no
  one shows — the classifier's, a compaction's — waits for it whole rather
  than start a process for nothing (byj-2m9.5)."
  [lm opts]
  (boolean (and (:stream? lm) (:on-chunk opts) @curl-available?)))

(defn openai-body
  "The request body. OpenAI caches long prefixes by itself, so the zone
  ordering IS the optimization (RFC-015); the two cache keys only steer routing
  and retention, and are gated to OpenAI because a strict server may 400 on an
  unknown parameter.

  `response_format` carries the reply's JSON Schema where the provider takes
  one (`:supports-json-schema?`), which is brainyard's `build-openai-body`. The
  schema is already in the system prompt (`sig/json-schema-instruction`); this
  is the same thing again as API-level enforcement, and the two must not
  disagree, so both come from `sig/output-json-schema`."
  ([lm messages] (openai-body lm messages nil))
  ([{:keys [model temperature max-tokens supports-json-schema? prompt-cache-key
            cache-ttl provider effort] :as lm}
    messages json-schema]
   (let [schema? (boolean (and json-schema supports-json-schema?))]
     ;; a system message's :parts are its zones for Anthropic's cache blocks:
     ;; sent here, the prompt went twice, in a field the API does not name (byj-tky)
     (cond-> {:model model :messages (mapv openai-message messages)}
       (and temperature (takes-temperature? model)) (assoc :temperature temperature)
       max-tokens (assoc :max_tokens max-tokens)
       schema? (assoc :response_format
                      {:type "json_schema"
                       :json_schema {:name "response"
                                     :strict (json-schema-strict? lm json-schema)
                                     :schema json-schema}})
       ;; how hard it thinks (byj-zpx9), in each server's words
       (and effort (= :openai provider)) (assoc :reasoning_effort (name effort))
       (and effort (= :openrouter provider)) (assoc :reasoning {:effort (name effort)})
       (and (= :openai provider) prompt-cache-key) (assoc :prompt_cache_key prompt-cache-key)
       (and (= :openai provider) cache-ttl (not= "5m" cache-ttl)) (assoc :prompt_cache_retention "24h")))))

(defmethod chat* :openai [{:keys [base-url api-key] :as lm} messages {:keys [json-schema on-event on-chunk]}]
  (when (str/blank? base-url)
    (throw (ex-info (str (name (:provider lm)) ": no base URL configured") {})))
  (let [url (str base-url "/chat/completions")
        headers (when api-key {"Authorization" (str "Bearer " api-key)})
        body (openai-body lm messages json-schema)]
    (if (stream? lm {:on-chunk on-chunk})
      ;; the reply as it is written (byj-2m9.2)
      (let [{:keys [acc on-data]} (openai-stream-fold on-chunk)
            body (cond-> (assoc body :stream true)
                   (openai-stream-usage-providers (:provider lm)) (assoc :stream_options {:include_usage true}))
            {:keys [status duration-ms]} (post-sse lm url headers body on-event on-data)
            {:keys [text usage error]} @acc]
        (when error (throw (stream-error (:provider lm) error)))
        (events/emit! on-event :llm.wire/response {:status status :duration-ms duration-ms
                                                   :body {:stream true :content (str text) :usage usage}})
        {:content (str text)
         :usage {:input-tokens (:prompt_tokens usage) :output-tokens (:completion_tokens usage)}})
      (let [resp (post-json lm url headers body on-event)]
        {:content (get-in resp [:choices 0 :message :content])
         :usage {:input-tokens (get-in resp [:usage :prompt_tokens])
                 :output-tokens (get-in resp [:usage :completion_tokens])}}))))

(defn anthropic-headers
  "Exactly one auth header, as in brainyard's build-anthropic-headers, plus the
  beta flag a 1h cache TTL needs."
  [{:keys [api-key auth-token cache-ttl]}]
  (cond-> {"anthropic-version" "2023-06-01"}
    api-key (assoc "x-api-key" api-key)
    (and (nil? api-key) auth-token) (assoc "Authorization" (str "Bearer " auth-token))
    (= "1h" cache-ttl) (assoc "anthropic-beta" "extended-cache-ttl-2025-04-11")))

(def min-cache-prefix-chars
  "A breakpoint below the provider's minimum cacheable prefix (~1024 tokens,
  model-dependent) caches nothing and still spends one of the four slots —
  brainyard's `min-user-cache-prefix-chars`, applied to every boundary here."
  4000)

(def volatile-zones
  "Zones that change every turn: a breakpoint after them would be rewritten as
  often as it is read. brainyard's `:no-zone-keys`."
  #{"user-context"})

(def claude-cli-turn-zones
  "The system zones that change from turn to turn — the session's history,
  the turn's own context with its clock — which a `claude -p` call sends at the
  head of stdin rather than in `--system-prompt` (byj-2ez). The CLI caches the
  system prompt whole, with no breakpoint byj can place (RFC-015), so a zone
  that changes anywhere in it is the whole ~21 k tokens written again: in the
  person's sessions, 93 % of a new turn's first calls and 40 % of the calls
  inside a turn did, about 83 % of what input cost. Kept out of it, the system
  prompt is the same for every call of a session."
  #{"history-context" "user-context"})

(defn system-blocks
  "The system message as Anthropic content blocks, with `cache_control` at the
  end of each stable zone (RFC-015).

  A boundary is taken only when everything before it is at least
  `min-cache-prefix-chars`, and never after a volatile zone or the last part —
  the tail changes every call, so marking it buys a write and no read. With a
  1h `ttl` every mark but the last carries it: Anthropic requires the longer
  TTLs first, and the last mark is the one that churns.

  `message-marks` is how many marks the message after it carries
  (`:append`): a request has four, so the system keeps the last that are
  left; none goes on a zone that changes each turn (`claude-cli-turn-zones`),
  which the message's own mark covers within the turn; and each of them may
  carry the 1h, the message's being the one that churns."
  [parts {:keys [ttl message-marks] :or {message-marks 0}}]
  (let [n (count parts)
        cumulative (reductions + (map (comp count second) parts))
        boundary? (fn [i [label _]]
                    (and (< i (dec n))
                         (not (contains? volatile-zones label))
                         (not (and (pos? message-marks) (contains? claude-cli-turn-zones label)))
                         (>= (nth cumulative i) min-cache-prefix-chars)))
        marks (cond->> (keep-indexed (fn [i p] (when (boundary? i p) i)) parts)
                (pos? message-marks) (take-last (- 4 message-marks)))
        last-mark (when (zero? message-marks) (last marks))]
    (vec (map-indexed
          (fn [i [_ text]]
            (cond-> {:type "text" :text text}
              (contains? (set marks) i)
              (assoc :cache_control (if (and (= "1h" ttl) (not= i last-mark))
                                      {:type "ephemeral" :ttl "1h"}
                                      {:type "ephemeral"}))))
          parts))))

(defn anthropic-body
  "The request body. `:prompt-cache?` (default true here) turns the system
  string into cache-marked blocks when the caller carried its parts along;
  without parts it stays a plain string, as before."
  [{:keys [model temperature max-tokens prompt-cache? cache-ttl effort]} messages]
  (let [system-messages (filter #(= "system" (:role %)) messages)
        system (str/join "\n\n" (keep :content system-messages))
        parts (mapcat :parts system-messages)
        cache? (not (false? prompt-cache?))]
    (cond-> {:model model
             :max_tokens (or max-tokens 4096)
             :messages (vec (for [m messages :when (not= "system" (:role m))] (anthropic-message m cache?)))}
      (not (str/blank? system)) (assoc :system system)
      (and cache? (seq parts))
      (assoc :system (system-blocks (vec parts) {:ttl cache-ttl :message-marks (if (some (some-fn :append :stable-head) messages) 1 0)}))
      (and temperature (takes-temperature? model)) (assoc :temperature temperature)
      ;; how hard it thinks (byj-zpx9); unset, the model's default
      effort (assoc :output_config {:effort (name effort)}))))

(defn anthropic-usage
  "brainyard's `extract-anthropic-usage`: the three input categories do not
  overlap, so :input-tokens is their sum and the split is kept under :cache."
  [usage]
  (let [fresh (or (:input_tokens usage) 0)
        read (or (:cache_read_input_tokens usage) 0)
        write (or (:cache_creation_input_tokens usage) 0)]
    (cond-> {:input-tokens (+ fresh read write)
             :output-tokens (:output_tokens usage)}
      (pos? (+ read write)) (assoc :cache {:read-tokens read :write-tokens write}))))

(defmethod chat* :anthropic [{:keys [base-url] :as lm} messages {:keys [on-event on-chunk]}]
  (if (stream? lm {:on-chunk on-chunk})
    ;; the reply as it is written (byj-2m9.2)
    (let [{:keys [acc on-data]} (anthropic-stream-fold on-chunk)
          {:keys [status duration-ms]} (post-sse lm (str base-url "/messages") (anthropic-headers lm)
                                                 (assoc (anthropic-body lm messages) :stream true) on-event on-data)
          {:keys [text usage error]} @acc]
      (when error (throw (stream-error (:provider lm) error)))
      (events/emit! on-event :llm.wire/response {:status status :duration-ms duration-ms
                                                 :body {:stream true :content (str text) :usage usage}})
      {:content (str text) :usage (anthropic-usage usage)})
    (let [resp (post-json lm (str base-url "/messages") (anthropic-headers lm) (anthropic-body lm messages) on-event)]
      {:content (some #(when (= "text" (:type %)) (:text %)) (:content resp))
       :usage (anthropic-usage (:usage resp))})))

;; --- bedrock ----------------------------------------------------------------------

(def bedrock-anthropic-version "bedrock-2023-05-31")

(defn bedrock-anthropic?
  "An Anthropic model on Bedrock, whatever inference profile carries it
  (`us.anthropic.…`, `global.anthropic.…`). Those take the native Messages body,
  which is the only shape that carries `cache_control` through the CLI."
  [model]
  (boolean (re-find #"(^|\.)anthropic\." (str model))))

(defn bedrock-nova?
  "An Amazon Nova model on Bedrock, whatever inference profile carries it.
  Nova takes cache points (explicit prompt caching: up to four, a 1K-token
  minimum, five minutes), and through invoke-model, which passes the body
  through unvalidated — Converse's `cachePoint` is refused by an aws CLI older
  than its model (byj-gly.37)."
  [model]
  (boolean (re-find #"(^|\.)amazon\.nova-" (str model))))

(defn bedrock-native?
  "Does `model` take its own body through invoke-model rather than Converse?
  The families whose cache markers only reach the model that way."
  [model]
  (or (bedrock-anthropic? model) (bedrock-nova? model)))

(defn- nova-system
  "The system message as Nova's blocks: a `cachePoint` on each block where
  `system-blocks` would put Anthropic's `cache_control` — the same stable-zone
  boundaries (RFC-015) — and never a `ttl`, which Nova refuses (it caches for
  five minutes only). Without parts, or with `:prompt-cache? false`, one block."
  [{:keys [prompt-cache?]} system parts message-marks]
  (if (and (not (false? prompt-cache?)) (seq parts))
    (mapv (fn [{:keys [text cache_control]}]
            (cond-> {:text text} cache_control (assoc :cachePoint {:type "default"})))
          (system-blocks (vec parts) {:message-marks message-marks}))
    [{:text system}]))

(defn bedrock-body
  "The request body: the native Anthropic Messages shape for an Anthropic model
  — the same blocks `anthropic-body` builds, minus `model`, plus
  `anthropic_version`; Nova's own messages-v1 body for a Nova model, with
  cache points (`nova-system`); else a Converse request, which every Bedrock
  model understands. The rest — OpenAI's on Bedrock — have no explicit caching
  through Converse at all, so the Converse path carries no markers."
  [{:keys [model max-tokens temperature prompt-cache?] :as lm} messages]
  (cond
    (bedrock-anthropic? model)
    (-> (anthropic-body lm messages)
        (dissoc :model)
        (assoc :anthropic_version bedrock-anthropic-version))

    (bedrock-nova? model)
    (let [system-messages (filter #(= "system" (:role %)) messages)
          system (str/join "\n\n" (keep :content system-messages))
          append? (and (not (false? prompt-cache?)) (some :append messages))]
      (cond-> {:schemaVersion "messages-v1"
               :messages (vec (for [m messages :when (not= "system" (:role m))]
                                {:role (:role m) :content (if (and append? (:append m))
                                                            (nova-append-content (:append m))
                                                            (bedrock-content m))}))
               :inferenceConfig (cond-> {:maxTokens (or max-tokens 4096)}
                                  (and temperature (takes-temperature? model)) (assoc :temperature temperature))}
        (not (str/blank? system)) (assoc :system (nova-system lm system (mapcat :parts system-messages) (if append? 2 0)))))

    :else
    (let [system (str/join "\n\n" (keep #(when (= "system" (:role %)) (:content %)) messages))]
      (cond-> {:modelId model
               :messages (vec (for [m messages :when (not= "system" (:role m))]
                                {:role (:role m) :content (bedrock-content m)}))
               :inferenceConfig (cond-> {:maxTokens (or max-tokens 4096)}
                                  (and temperature (takes-temperature? model)) (assoc :temperature temperature))}
        (not (str/blank? system)) (assoc :system [{:text system}])))))

(defn bedrock-converse-usage
  "Converse's usage, and Nova's own (its cache keys end in `Count`). With
  caching on, `inputTokens` is only what was neither read nor written, so the
  input is the three summed — as `anthropic-usage` sums them; reporting
  `inputTokens` alone showed a cached call as a 4-token one (byj-gly.37).

  An aws CLI older than Converse's cache fields drops them as it parses the
  reply, so a call Bedrock cached by itself came back as `inputTokens` 2 of a
  9,118-token `totalTokens` (aws-cli 2.25.1 on GPT-5.6 Sol, whose raw reply
  said `cacheReadInputTokens` 9,111; byj-gly.372). `totalTokens` is kept, so
  what it counts beyond the named parts is input the CLI did not say the kind
  of: counted as input, priced at the input rate — an upper bound, where a
  cache read is cheaper — and said as `:unreported-input-tokens`. A current
  CLI names them."
  [usage]
  (let [fresh (or (:inputTokens usage) 0)
        read (or (:cacheReadInputTokens usage) (:cacheReadInputTokenCount usage) 0)
        write (or (:cacheWriteInputTokens usage) (:cacheWriteInputTokenCount usage) 0)
        unreported (max 0 (- (or (:totalTokens usage) 0) fresh read write (or (:outputTokens usage) 0)))]
    (cond-> {:input-tokens (+ fresh read write unreported) :output-tokens (:outputTokens usage)}
      (pos? (+ read write)) (assoc :cache {:read-tokens read :write-tokens write})
      (pos? unreported) (assoc :unreported-input-tokens unreported))))

(def ^:private bedrock-hints
  "`resources/brainyard/bedrock-hints.edn`, its patterns compiled."
  (delay (mapv #(update % :match re-pattern)
               (edn/read-string (slurp (io/resource "brainyard/bedrock-hints.edn"))))))

(defn bedrock-hint
  "What a Bedrock error means, or nil: the first of `bedrock-hints.edn` whose
  pattern is in `err`. Claude Fable's 'data retention mode default is not
  available' is an account setting only its owner can change, and said
  nothing of that (byj-gly.370)."
  [err]
  (some #(when (re-find (:match %) (str err)) (:hint %)) @bedrock-hints))

(defn bedrock-args
  "The aws CLI invocation. `invoke-model` passes the body through unvalidated,
  which is how `cache_control` reaches an Anthropic model and `cachePoint` a
  Nova one (`native?`); `converse` is the uniform path for the rest.
  `--cli-read-timeout` is the call's own `timeout-ms`, in whole seconds: the
  CLI's default of 60 s failed a reply that took longer to write — a turn
  writing several files — as a read timeout, retried twice by the CLI and
  given up at 184 s, inside byj's 300 (byj-nml)."
  [{:keys [model region profile timeout-ms]} native? body-file out-file]
  (cond-> ["aws" "bedrock-runtime"]
    native? (into ["invoke-model" "--model-id" model
                   "--body" (str "fileb://" body-file)
                   "--cli-binary-format" "raw-in-base64-out" out-file])
    (not native?) (into ["converse" "--cli-input-json" (str "file://" body-file)
                         "--output" "json"])
    true (into ["--region" (or region "us-east-1")
                "--cli-read-timeout" (str (quot (+ (or timeout-ms 300000) 999) 1000))])
    profile (into ["--profile" profile])))

(defn bedrock-converse-reply
  "A Converse reply as `{:content :usage}`: its text block. A reasoning model
  may end its turn having only reasoned — gpt-oss did, 2 of 6 replays of one
  request (byj-gly.371) — and no text was then read as prose with no JSON
  object; it is a reply that did not happen, retryable, since another sample
  may answer."
  [resp]
  (let [blocks (get-in resp [:output :message :content])
        text (some :text blocks)]
    (when (and (nil? text) (some :reasoningContent blocks))
      (throw (ex-info "bedrock reply had reasoning but no text" {:retryable? true})))
    {:content text
     :usage (bedrock-converse-usage (:usage resp))}))

(defn- bedrock-cli
  "A Bedrock call through the aws CLI, the reply waited for whole."
  [{:keys [model timeout-ms] :as lm} messages]
  (let [anthropic? (bedrock-anthropic? model)
        native? (bedrock-native? model)
        dir (io/file (System/getProperty "java.io.tmpdir") (str "by-bedrock-" (random-uuid)))
        _ (.mkdirs dir)
        body-file (.getPath (io/file dir "body.json"))
        out-file (.getPath (io/file dir "out.json"))]
    ;; the folder holds the whole request and its reply: gone when the call
    ;; settles, however it settles (byj-nxn)
    (try
      (spit body-file (json/write-str (bedrock-body lm messages)))
      (let [cmd (bedrock-args lm native? body-file out-file)
            r (try
                (fx/run-value!! (fx/timeout (apply fx/process-task {:out :string :err :string} cmd)
                                            (or timeout-ms 300000) ::timeout))
                (catch Throwable e
                  (if (fx/cancelled? e) (throw e)
                      (throw (ex-info (str "cannot run aws CLI: " (ex-message e)) {:fatal? true})))))]
        (when (= ::timeout r) (throw (ex-info "bedrock call timed out" {:retryable? true})))
        (when-not (zero? (:exit r))
          (throw (ex-info (str "bedrock call failed (exit " (:exit r) "): " (str/trim (str (:err r)))
                               (some->> (bedrock-hint (:err r)) (str "\n")))
                          {:retryable? (boolean (re-find #"Throttling|TooManyRequests|ServiceUnavailable"
                                                         (str (:err r))))})))
        (let [resp (json/read-str (if native? (slurp out-file) (:out r)))]
          (if anthropic?
            {:content (some #(when (= "text" (:type %)) (:text %)) (:content resp))
             :usage (anthropic-usage (:usage resp))}
            (bedrock-converse-reply resp))))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f))))))

;; --- Bedrock, streamed (byj-2m9.4) -----------------------------------------------------
;; The aws CLI has no streaming command, so a streamed Bedrock call is made
;; with curl, signed here (brainyard.aws), its credentials exported by the CLI
;; and handed to curl on its stdin with the rest of its config, as an API key
;; is; the reply is AWS's binary event stream, read as bytes as it arrives.

(defn bedrock-endpoint
  "Where Bedrock's runtime answers for `lm`: its `:base-url`, else
  AWS_ENDPOINT_URL_BEDROCK_RUNTIME or AWS_ENDPOINT_URL when set, as the CLI
  honours them, else its region's own (China's under amazonaws.com.cn)."
  [{:keys [base-url region]}]
  (or base-url
      (System/getenv "AWS_ENDPOINT_URL_BEDROCK_RUNTIME")
      (System/getenv "AWS_ENDPOINT_URL")
      (let [region (or region "us-east-1")]
        (str "https://bedrock-runtime." region ".amazonaws.com" (when (str/starts-with? region "cn-") ".cn")))))

(defn http-bytes
  "A stateful reader of `curl --include`'s output as bytes: the head — the
  status and the headers, a 1xx's or a proxy's skipped — then the body, each
  piece to `on-body` on a 2xx, else kept for the error. Returns
  `{:on-bytes :finish :state}`; `(deref state)` is `{:status :headers
  :error-body}` once `finish` is called at the end of the output."
  [on-body]
  (let [state (atom {:phase :head :headers {}})
        pending (java.io.ByteArrayOutputStream.)
        err (java.io.ByteArrayOutputStream.)
        body! (fn [^bytes bs]
                (when (pos? (alength bs))
                  (if (<= 200 (or (:status @state) 0) 299)
                    (on-body bs)
                    (.write err bs 0 (alength bs)))))
        head-end (fn [^bytes h]
                   (loop [i 0]
                     (cond (> (+ i 4) (alength h)) nil
                           (and (== 13 (aget h i)) (== 10 (aget h (+ i 1))) (== 13 (aget h (+ i 2))) (== 10 (aget h (+ i 3)))) i
                           :else (recur (inc i)))))
        rest-of (fn [^bytes h from]
                  (let [out (byte-array (- (alength h) from))]
                    (System/arraycopy h from out 0 (alength out))
                    out))]
    {:state state
     :on-bytes
     (fn on-bytes [^bytes bs]
       (case (:phase @state)
         :body (body! bs)
         :head (do (.write pending bs 0 (alength bs))
                   (let [h (.toByteArray pending)]
                     (when-let [i (head-end h)]
                       (let [[status-line & lines] (str/split-lines (String. h 0 (int i) "UTF-8"))]
                         (.reset pending)
                         (swap! state assoc :phase :peek
                                :status (some-> (re-find #"^HTTP/\S+ (\d{3})" (str status-line)) second parse-long)
                                :headers (into {} (keep (fn [l] (when-let [j (str/index-of l ":")]
                                                                  [(str/lower-case (str/trim (subs l 0 j))) (str/trim (subs l (inc j)))])))
                                               lines))
                         (on-bytes (rest-of h (+ i 4)))))))
         ;; a head is followed by the real one after a 100 Continue or a
         ;; proxy's CONNECT: `HTTP/` where a body would begin
         :peek (do (.write pending bs 0 (alength bs))
                   (let [h (.toByteArray pending)]
                     (when (>= (alength h) 5)
                       (.reset pending)
                       (swap! state assoc :phase (if (= "HTTP/" (String. h 0 5 "UTF-8")) :head :body))
                       (on-bytes h))))))
     :finish (fn []
               (let [h (.toByteArray pending)]
                 (.reset pending)
                 (when (= :peek (:phase @state)) (body! h)))
               (swap! state assoc :error-body (String. (.toByteArray err) "UTF-8")))}))

(defn- bedrock-api-error
  "An error status of a streamed Bedrock call as the error the CLI's would
  be, its hint added: retryable on 429 and 5xx, and on an expired token,
  whose credentials are then exported anew."
  [lm status body headers]
  (let [e (api-error :bedrock status body headers)
        expired? (re-find #"ExpiredToken" (str (get headers "x-amzn-errortype") body))]
    (when expired? (aws/forget-credentials! (:profile lm)))
    (ex-info (str (ex-message e) (some->> (bedrock-hint (str (ex-message e) " " body)) (str "\n")))
             (cond-> (ex-data e) expired? (assoc :retryable? true)))))

(defn- post-event-stream
  "POST `body` (bytes) to Bedrock's `url`, signed with `creds`, and read the
  reply's event stream as it arrives: each message to `on-message`. Returns
  `{:status :duration-ms}`; throws as `post-sse` does."
  [lm url creds ^bytes body wire-body on-wire on-message]
  (let [t0 (System/currentTimeMillis)
        region (or (:region lm) "us-east-1")
        host (second (re-find #"^https?://([^/]+)" url))
        path (str/replace url #"^https?://[^/]+" "")
        base {"content-type" "application/json" "accept" "application/vnd.amazon.eventstream"}
        headers (merge base (aws/sign creds {:method "POST" :host host :path path :region region :service "bedrock"
                                             :headers base :body body :now t0}))
        dir (io/file (System/getProperty "java.io.tmpdir") (str "byj-bedrock-" (random-uuid)))
        body-file (io/file dir "body.json")]
    (events/emit! on-wire :llm.wire/request
                  {:provider (:provider lm) :model (:model lm) :url url :stream true
                   :body (without-image-data wire-body) :headers (redact headers)})
    (try
      (.mkdirs dir)
      (.setReadable dir false false) (.setReadable dir true true)
      (.setWritable dir false false) (.setWritable dir true true)
      (.setExecutable dir false false) (.setExecutable dir true true)
      (with-open [o (io/output-stream body-file)] (.write o body))
      (let [{:keys [state on-bytes finish]} (http-bytes (aws/event-stream-decoder on-message))
            ;; the secret is the signature's, never curl's: what goes on its
            ;; stdin is the URL, the signed headers and the body file
            r (try
                (fx/run-value!! (fx/timeout (apply fx/streaming-bytes {:in (curl-config url headers (.getPath body-file))
                                                                       :err :string}
                                                   on-bytes curl-sse-args)
                                            (or (:timeout-ms lm) 300000) ::timeout))
                (catch Throwable e
                  (if (fx/cancelled? e) (throw e)
                      (throw (ex-info (str "network error: " (ex-message e)) {:retryable? true})))))
            _ (finish)
            {:keys [status headers error-body]} @state
            fail! (fn [ex]
                    (events/emit! on-wire :llm.wire/failed {:status status :duration-ms (- (System/currentTimeMillis) t0)
                                                            :error (ex-message ex) :retryable? (boolean (:retryable? (ex-data ex)))})
                    (throw ex))]
        (cond
          (= ::timeout r) (fail! (ex-info "bedrock stream timed out" {:retryable? true}))
          (nil? status) (fail! (ex-info (str "network error: curl exit " (:exit r) ": " (str/trim (str (:err r)))) {:retryable? true}))
          (not (<= 200 status 299)) (fail! (bedrock-api-error lm status error-body headers))
          :else {:status status :duration-ms (- (System/currentTimeMillis) t0)}))
      (finally
        (doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f))))))

(defn bedrock-stream-fold
  "Bedrock's event-stream messages folded into the reply, each text delta to
  `on-chunk` as it comes. invoke-with-response-stream's `chunk` events carry
  the model's own events base64-encoded — an Anthropic model's are
  Anthropic's (`anthropic-stream-fold`), Nova's are Converse-shaped;
  converse-stream's events are Converse's, named by `:event-type`. An
  exception message is kept as the error. `(result)` is `{:text :usage
  :error :reasoning?}`, the usage in the model's own keys."
  [model on-chunk]
  (let [anthropic? (bedrock-anthropic? model)
        acc (atom {:text (StringBuilder.) :usage {}})
        text! (fn [t] (when (seq (str t))
                        (.append ^StringBuilder (:text @acc) (str t))
                        (when on-chunk (on-chunk (str t)))))
        {anthropic-acc :acc anthropic-data :on-data} (anthropic-stream-fold text!)
        converse! (fn [kind e]
                    (case kind
                      "contentBlockDelta" (do (some-> (get-in e [:delta :text]) text!)
                                              (when (get-in e [:delta :reasoningContent]) (swap! acc assoc :reasoning? true)))
                      "metadata" (swap! acc update :usage merge (:usage e))
                      nil))]
    {:result (fn [] (if anthropic?
                      (let [{:keys [usage error]} @anthropic-acc]
                        (assoc @acc :usage usage :error (or (:error @acc) error)))
                      @acc))
     :on-message
     (fn [{:keys [headers payload]}]
       (let [e (try (json/read-str (String. ^bytes payload "UTF-8")) (catch Throwable _ nil))]
         (case (get headers ":message-type")
           "exception" (swap! acc assoc :error {:type (get headers ":exception-type") :message (or (:message e) (:Message e))})
           "error" (swap! acc assoc :error {:type (get headers ":error-code") :message (get headers ":error-message")})
           (if (= "chunk" (get headers ":event-type"))
             (let [inner (try (json/read-str (String. (.decode (java.util.Base64/getDecoder) (str (:bytes e))) "UTF-8"))
                              (catch Throwable _ nil))]
               (if anthropic?
                 (anthropic-data inner)
                 ;; Nova's: one Converse event per chunk, under its name
                 (doseq [[k v] inner] (converse! (name k) v))))
             (converse! (get headers ":event-type") e)))))}))

(defn- bedrock-stream-error
  "An exception a stream ended with, as an error: retryable when Bedrock
  was throttled or failed in itself."
  [{:keys [type message]}]
  (ex-info (str "bedrock error in stream: " (or type "error") ": " message
                (some->> (bedrock-hint (str type " " message)) (str "\n")))
           {:retryable? (boolean (re-find #"(?i)throttling|serviceUnavailable|internalServer|modelStreamError|overloaded|api_error|rate_limit"
                                          (str type)))}))

(defn- bedrock-stream
  "A Bedrock call streamed: invoke-with-response-stream for the models whose
  own body carries their cache markers, converse-stream for the rest."
  [{:keys [model] :as lm} messages {:keys [on-event on-chunk]} creds]
  (let [native? (bedrock-native? model)
        body (cond-> (bedrock-body lm messages) (not native?) (dissoc :modelId))
        url (str (bedrock-endpoint lm) "/model/" (aws/uri-encode model)
                 (if native? "/invoke-with-response-stream" "/converse-stream"))
        {:keys [result on-message]} (bedrock-stream-fold model on-chunk)
        {:keys [status duration-ms]} (post-event-stream lm url creds (.getBytes (json/write-str body) "UTF-8")
                                                        body on-event on-message)
        {:keys [text usage error reasoning?]} (result)]
    (when error (throw (bedrock-stream-error error)))
    (when (and (zero? (.length ^StringBuilder text)) reasoning?)
      (throw (ex-info "bedrock reply had reasoning but no text" {:retryable? true})))
    (events/emit! on-event :llm.wire/response {:status status :duration-ms duration-ms
                                               :body {:stream true :content (str text) :usage usage}})
    {:content (str text)
     :usage (if (bedrock-anthropic? model) (anthropic-usage usage) (bedrock-converse-usage usage))}))

(defmethod chat* :bedrock [lm messages opts]
  (refuse-denied!)
  ;; streamed when asked and curl and the credentials are there; otherwise —
  ;; no curl, a CLI that cannot export them — the CLI's way, whole
  (if-let [creds (and (stream? lm opts) (aws/export-credentials (:profile lm)))]
    (bedrock-stream lm messages opts creds)
    (bedrock-cli lm messages)))

;; --- claude-code: brainyard's clj-llm.core.claude-code, invocation for invocation --

(defn structured-output-directive
  "brainyard's `structured-output-directive`, appended to the system prompt when
  --json-schema is in force: the StructuredOutput tool is optional
  (tool_choice=auto), so without this the model may answer in prose. The
  code-blocks sentence is dropped — this port has no code channel, and the
  no-tools sentence says the prompt's tools exist (divergence
  `native-tool-calls-recovered`): brainyard's \"You have NO tools\" was quoted
  back by haiku as the reason a listed tool was unavailable. The words are
  `prompts/structured-output.md`'s (byj-2e8.4), set off from the prompt by a
  blank line, as the project's overlay has them (byj-8wu)."
  []
  (str "\n\n" (str/trim-newline (words/text "prompts/structured-output.md"))))

(def claude-code-max-turns
  "brainyard's default-max-turns. Must be > 1: the CLI spends the model's first
  assistant turn on text and the StructuredOutput call comes on the second."
  4)

(defn claude-cli-args
  "The CLI invocation. With `stream?` the output format is NDJSON and partial
  messages are included, so text arrives as it is generated rather than in one
  block at the end (RFC-006); `--verbose` is what the CLI requires to emit it."
  [{:keys [model max-turns effort]} system json-schema & [stream?]]
  (cond-> ["claude" "-p"
           "--no-session-persistence"
           "--output-format" (if stream? "stream-json" "json")
           "--tools" ""
           "--setting-sources" ""
           "--strict-mcp-config"
           "--disable-slash-commands"
           "--max-turns" (str (or max-turns claude-code-max-turns))]
    stream? (into ["--include-partial-messages" "--verbose"])
    model (into ["--model" model])
    effort (into ["--effort" (name effort)])
    true (into ["--system-prompt" system])
    json-schema (into ["--json-schema" (json/write-str json-schema)])))

(defn claude-stream-reader
  "A stateful `(fn [line]) → text or nil` over `claude -p`'s stream-json: the
  reply as it is written, whichever way the model gives it — text
  (`{:type \"stream_event\" :event {:type \"content_block_delta\" :delta
  {:type \"text_delta\" :text \"…\"}}}`), or the CLI's StructuredOutput tool, which
  `--json-schema` offers and the model mostly calls: its input arrives as
  `input_json_delta` fragments of the same JSON object (byj-mtf7). Another
  tool's input — a call of a tool from our prompt the model made natively,
  which the CLI refuses (`rejected-tool-calls`) — is not the reply. Content
  blocks are numbered per message, so which index is StructuredOutput's is
  read from its `content_block_start` and forgotten at the next
  `message_start`.

  `structured?` — the call was given `--json-schema` — streams the
  StructuredOutput call alone. The reply is that call's whenever there is
  one (`claude-cli-content`), and the model may write before it: prose
  (\"I'll read both in one step.\"), or the reply as text and then again
  through the tool (measured on haiku, 2 of 9 calls). Streamed, the prose
  ran into the tool's JSON on the screen, and the text's version, which a
  client of ACP cannot be told to take back, reached it beside the tool's
  (byj-6ski, byj-0oes). A call that ends with no StructuredOutput is
  answered whole, as one that did not stream.

  A StructuredOutput call that starts after an earlier one streamed — the
  CLI refused the first — calls `on-restart` with `:structured-output`,
  `chat`'s `:on-stream-restart`, so the viewer starts the reply afresh."
  ([] (claude-stream-reader {}))
  ([{:keys [structured? on-restart]}]
   (let [structured (atom #{})
         said? (atom false)
         said #(do (when % (reset! said? true)) %)]
     (fn [line]
       (when-let [e (try (json/read-str (str line)) (catch Throwable _ nil))]
         (when (and (map? e) (= "stream_event" (:type e)))
           (let [ev (:event e)]
             (case (:type ev)
               "message_start" (do (reset! structured #{}) nil)
               "content_block_start"
               (let [b (:content_block ev)]
                 (when (and (= "tool_use" (:type b)) (= "StructuredOutput" (:name b)))
                   (when (and @said? on-restart)
                     (reset! said? false)
                     (on-restart :structured-output))
                   (swap! structured conj (:index ev)))
                 nil)
               "content_block_delta"
               (let [d (:delta ev)]
                 (said (case (:type d)
                         "text_delta" (when-not structured? (:text d))
                         "input_json_delta" (when (contains? @structured (:index ev)) (not-empty (str (:partial_json d))))
                         nil)))
               nil))))))))

(defn partial-string-field
  "The value of top-level string field `k` in JSON that may still be ARRIVING,
  decoded as far as it has come, or nil before the field starts.

  A reply streams as the raw structured JSON, so a viewer watching it sees
  `{\"reasoning\":\"…` character by character rather than prose. This reads one
  field out of that, mid-flight, escapes and all — `\\n` is a newline even when
  the `n` has not arrived yet, in which case the trailing backslash is held
  back rather than shown."
  [raw k]
  (let [raw (str raw)
        needle (str "\"" (name k) "\"")
        i (str/index-of raw needle)]
    (when i
      ;; past the key, its colon and the opening quote of the value
      (let [after (subs raw (+ i (count needle)))
            j (str/index-of after "\"")]
        (when (and j (str/includes? (subs after 0 j) ":"))
          (loop [cs (seq (subs after (inc j))), out (StringBuilder.)]
            (if-not cs
              (str out)
              (let [c (first cs)]
                (cond
                  ;; an unescaped quote ends the value
                  (= \" c) (str out)
                  (not= \\ c) (recur (next cs) (.append out c))
                  ;; an escape whose second character has not arrived: hold it
                  (nil? (next cs)) (str out)
                  :else
                  (let [e (second cs)]
                    (case e
                      \n (recur (nnext cs) (.append out \newline))
                      \t (recur (nnext cs) (.append out \tab))
                      \r (recur (nnext cs) (.append out \return))
                      \u (if (>= (count (take 6 cs)) 6)
                           (recur (drop 6 cs)
                                  (.append out (char (Integer/parseInt (apply str (take 4 (drop 2 cs))) 16))))
                           (str out))
                      (recur (nnext cs) (.append out e)))))))))))))

(defn field-streamer
  "A stateful `(fn [fragment]) → [{:field :text} …]`, turning the raw fragments
  of a structured reply into the prose of the fields it carries.

  `fields` is the order they are watched in. Each call returns only what is NEW
  for each field, so a caller can print it directly.

  It labels rather than chooses: **what to show is the viewer's** — reasoning is
  what there is to show while a turn is still working and the answer is empty,
  and the answer is what matters once it starts (`byj-gly.56`).

  A reply fenced as a code block (```` ```json ````, then the object) is the
  object: the fence's line is skipped, and nothing is said while it is still
  arriving. Haiku on Bedrock fenced every reply, and a small model on ollama
  too; taken for prose, the whole of its JSON was on the screen while it
  streamed (byj-lyva)."
  [fields]
  (let [raw (StringBuilder.)
        sent (atom {})]
    (fn [fragment]
      (.append raw (str fragment))
      (let [text (str raw)
            t (str/triml text)
            fenced? (str/starts-with? t "```")
            ;; what follows a fence's line, nil while that line is arriving
            body (if fenced? (some->> (str/index-of t "\n") inc (subs t)) t)]
        (cond
          ;; the start of a fence, or its line, not yet whole: nothing to say
          (and (seq t) (str/starts-with? "```" t)) []
          (and fenced? (str/blank? body)) []
          (str/starts-with? (str/triml body) "{")
          (vec (for [k fields
                     :let [v (partial-string-field body k)
                           have (count (get @sent k ""))]
                     :when (and v (> (count v) have))]
                 (do (swap! sent assoc k v)
                     {:field k :text (subs v have)})))
          ;; not a structured reply at all — a provider streaming plain prose,
          ;; or a fence around something else. Label it and pass it through
          ;; rather than show nothing, which is what dropping an unrecognised
          ;; shape would do.
          :else
          (let [have (count (get @sent :raw ""))]
            (when (> (count text) have)
              (swap! sent assoc :raw text)
              [{:field :raw :text (subs text have)}])))))))

(defn- cli-events
  "The CLI's stdout as events: a JSON array, one object, or NDJSON
  (provenance P-3).

  NDJSON is tried FIRST when more than one line parses. Reading the whole
  string first looks more natural and is wrong: given NDJSON, `read-str`
  succeeds on the leading object and stops, so a four-event stream arrived as
  its first event and the reply looked empty (provenance P-14). A
  pretty-printed object or array has no line that parses alone, so it still
  falls through to the whole-string read."
  [stdout]
  (let [trimmed (str/trim (str stdout))
        per-line (vec (keep #(when-not (str/blank? %)
                               (try (json/read-str %) (catch Throwable _ nil)))
                            (str/split-lines trimmed)))]
    (if (> (count per-line) 1)
      per-line
      (let [all (try (json/read-str trimmed) (catch Throwable _ nil))]
        (cond (sequential? all) (vec all)
              (map? all) [all]
              :else per-line)))))

(defn- unwrap-structured
  "Tool input as a JSON string, collapsing the {\"value\": \"<json>\"} envelope
  some models emit (brainyard's unwrap-structured-input)."
  [input]
  (if (and (map? input) (= [:value] (keys input)) (string? (:value input)))
    (:value input)
    (json/write-str input)))

(defn claude-cli-content
  "The reply text from CLI events, most reliable source first, as brainyard's
  normalize-response and salvage path do: the result event's
  :structured_output, a StructuredOutput tool_use block, the result string,
  then any assistant text."
  [events]
  (let [result (last (filter #(= "result" (:type %)) events))
        so (:structured_output result)
        tool-input (some (fn [e]
                           (when (= "assistant" (:type e))
                             (some #(when (and (= "tool_use" (:type %))
                                               (= "StructuredOutput" (:name %)))
                                      (:input %))
                                   (get-in e [:message :content]))))
                         events)
        text (->> events
                  (filter #(= "assistant" (:type %)))
                  (mapcat #(get-in % [:message :content]))
                  (keep #(when (= "text" (:type %)) (:text %)))
                  (str/join "\n"))]
    (cond
      (or (map? so) (sequential? so)) {:content (unwrap-structured so) :source :structured-output}
      tool-input {:content (unwrap-structured tool-input) :source :tool-use}
      ;; An errored result (refusal, api_error) carries its message as
      ;; assistant text; salvaging that as a reply would report a refusal as
      ;; "plain text with no JSON object" and hide the real error (provenance P-7).
      (:is_error result) nil
      (not (str/blank? (:result result))) {:content (:result result) :source :result}
      (not (str/blank? text)) {:content text :source :assistant-text}
      :else nil)))

(defn- cli-usage
  "What a call's `result` event says it used. The CLI caches on its own, but
  it reports what that cost and saved, and `total_cost_usd` is what it
  ACTUALLY billed, which no price table can improve on (RFC-025, brainyard's
  :cli-cost)."
  [result]
  (cond-> (anthropic-usage (:usage result))
    (number? (:total_cost_usd result)) (assoc :cost-usd (:total_cost_usd result))))

(defn rejected-tool-calls
  "Tool calls the model made natively inside the CLI's own agent loop — a
  tool_use naming a tool from our prompt, which the CLI (run with --tools \"\")
  answered \"No such tool available\" — as [{:tool-name :tool-args}], in order.
  Only the provider sees these; after one, the model may answer that the tool
  does not exist, and the loop would stop on that answer (provenance P-12)."
  [events]
  (let [blocks (fn [type] (for [e events
                                b (get-in e [:message :content])
                                :when (= type (:type b))]
                            b))
        rejected (set (for [b (blocks "tool_result")
                            :when (and (:is_error b)
                                       (str/includes? (str (:content b)) "No such tool available"))]
                        (:tool_use_id b)))]
    (vec (distinct (for [b (blocks "tool_use")
                         :when (and (not= "StructuredOutput" (:name b)) (contains? rejected (:id b)))]
                     {:tool-name (:name b) :tool-args (or (:input b) {})})))))

(defn cli-failure
  "A `claude -p` call that gave no reply to use, as the ex-info thrown for it.
  Its message is the CLI's own reason — the result's text, else its `errors`,
  else what stderr said — and never the event stream, which holds session
  ids and paths and once became a turn's answer (byj-776e). Its data has what
  the call cost, when a result says, and, for one that ran out of turns on
  tools it called natively, those attempts as `:attempted-tool-calls`: the
  caller may run them. Not for any other failure: a refusal's are not wanted."
  [{:keys [exit out err]} events]
  (let [result (last (filter #(= "result" (:type %)) events))
        said (fn [& xs] (some #(not-empty (str/trim (str %))) xs))
        attempted (when (= "error_max_turns" (:subtype result)) (rejected-tool-calls events))]
    (ex-info (str "claude CLI failed (exit " exit "): "
                  (said (:result result) (str/join "; " (:errors result)) (:subtype result) err
                        (when (empty? events) out) "it ended without a result"))
             (cond-> {:retryable? false}
               (:usage result) (assoc :usage (cli-usage result))
               (seq attempted) (assoc :attempted-tool-calls attempted)))))

(defn cli-call-record
  "What a `claude -p` call did inside the CLI's own loop, for its record
  (`:llm.cli/result`, byj-xqe): `:requests`, the model requests it made (the
  result's `num_turns`); `:native-attempts`, the tools it called natively and
  the CLI refused (\"No such tool available\"), each attempt in order; and
  `:text-replies`, the replies it wrote as text rather than through
  StructuredOutput. Each is a request the call paid for and byj otherwise never
  sees: the first wording evaluation inferred them from input tokens being a
  multiple of the prompt (RFC-071). Keys with nothing to say are left out."
  [events]
  (let [result (last (filter #(= "result" (:type %)) events))
        blocks (fn [type] (for [e events
                                b (get-in e [:message :content])
                                :when (= type (:type b))]
                            b))
        refused (set (for [b (blocks "tool_result")
                           :when (and (:is_error b) (str/includes? (str (:content b)) "No such tool available"))]
                       (:tool_use_id b)))
        native (vec (for [b (blocks "tool_use")
                          :when (and (not= "StructuredOutput" (:name b)) (contains? refused (:id b)))]
                      (:name b)))
        texts (count (for [e events
                           :when (= "assistant" (:type e))
                           b (get-in e [:message :content])
                           :when (and (= "text" (:type b)) (not (str/blank? (str (:text b)))))]
                       b))]
    (cond-> {}
      (number? (:num_turns result)) (assoc :requests (:num_turns result))
      (seq native) (assoc :native-attempts native)
      (pos? texts) (assoc :text-replies texts))))

(def claude-credential-keys
  "What of Claude Code's settings' `env` says how it signs in."
  ["ANTHROPIC_API_KEY" "ANTHROPIC_AUTH_TOKEN" "CLAUDE_CODE_OAUTH_TOKEN" "ANTHROPIC_BASE_URL"])

(defn claude-settings-credentials
  "The credential a person kept in Claude Code's own settings (`env` in
  `<dir>/settings.json`, `dir` CLAUDE_CONFIG_DIR's or `~/.claude`): `claude -p`
  runs here with `--setting-sources \"\"`, which reads none of its settings, so
  a key another program kept there for the person would not reach
  it. Only `claude-credential-keys`, nothing else of them."
  [dir]
  (let [f (java.io.File. (str dir) "settings.json")
        m (when (.isFile f) (try (json/read-str (slurp f)) (catch Throwable _ nil)))
        env (when (map? m) (:env m))]
    (into {} (for [k claude-credential-keys
                   :let [v (when (map? env) (get env (keyword k)))]
                   :when (and (string? v) (not (str/blank? v)))]
               [k v]))))

;; Why the invocation matches brainyard's to the flag: provenance P-6.
(defn claude-cli-prompt
  "`[system user]` for a `claude -p` call: the system messages as
  `--system-prompt`, but for their `claude-cli-turn-zones` parts, which head
  the user's text on stdin; a system message without `:parts` is sent whole,
  as before. The closing line of a message sent as blocks
  (`claude-cli-append-stdin`) ends the system prompt."
  [messages]
  (let [system-messages (filter #(= "system" (:role %)) messages)
        moved (for [m system-messages, [label text] (:parts m)
                    :when (contains? claude-cli-turn-zones label)]
                text)
        system (str/join "\n\n" (concat (for [m system-messages]
                                           (if (seq (:parts m))
                                             (str/join "\n\n" (for [[label text] (:parts m)
                                                                     :when (not (contains? claude-cli-turn-zones label))]
                                                                 text))
                                             (:content m)))
                                         (keep #(get-in % [:append :closing]) messages)))
        user (str/join "\n\n" (concat moved (keep #(when (not= "system" (:role %)) (:content %)) messages)))]
    [system user]))

(defn claude-cli-image-stdin
  "The stdin of a `claude -p` call whose prompt holds images: one
  `--input-format stream-json` user message, its images as Messages API
  blocks before `user`'s text. The CLI takes images no other way."
  [user images]
  (json/write-str {:type "user"
                   :message {:role "user"
                             :content (conj (mapv anthropic-image images) {:type "text" :text user})}}))

(defn claude-cli-append-stdin
  "The stdin of a `claude -p` call one of whose messages carries `:append`
  (`signature/append-blocks`), or nil when none does: one stream-json user
  message whose content is the turn's zones, then its blocks as they are.

  The CLI marks the last block for the cache, and the API reuses a prompt up
  to a block an earlier call marked. So the next call of the turn, which only
  adds blocks, reads all of this one; as one text it read none of it, 69 % of
  what a session wrote being what its last call had sent (byj-0p58). No
  `cache_control` of our own: its ttl has to agree with the CLI's, which
  changes with the person's plan, and one that does not is a 400."
  [messages]
  (when-let [{:keys [blocks]} (some :append messages)]
    (let [zones (for [m messages :when (= "system" (:role m))
                      [label text] (:parts m)
                      :when (contains? claude-cli-turn-zones label)]
                  text)]
      (json/write-str
       {:type "user"
        :message {:role "user"
                  :content (into (if (seq zones) [{:type "text" :text (str (str/join "\n\n" zones) "\n\n")}] [])
                                 (map (fn [{:keys [text image]}]
                                        (if image (anthropic-image image) {:type "text" :text text})))
                                 blocks)}}))))

(defn claude-cli-stable-stdin
  "The stdin of a `claude -p` call whose message has a `:stable-head`, or nil:
  one stream-json user message of `stable-blocks`, `user` (what the call sends
  on stdin) to the letter. The mark is byj's own, so the call must run with
  `FORCE_PROMPT_CACHING_5M`: a five-minute mark before an hour's one, which
  the CLI makes on a plan, is a 400 (byj-0p58). Five minutes is also the
  cheaper write, and what is written here is read again within a turn or
  not at all (byj-xve3)."
  [messages user]
  (when-let [{:keys [content] :as m} (some #(when (:stable-head %) %) messages)]
    (when (str/ends-with? user content)
      (when-let [blocks (stable-blocks m (subs user 0 (- (count user) (count content))))]
        (json/write-str {:type "user" :message {:role "user" :content blocks}})))))

(defmethod chat* :claude-code [{:keys [timeout-ms] :as lm} messages {:keys [json-schema on-chunk on-event on-stream-restart] :as opts0}]
  (let [;; a sampling parameter the caller asked for that no flag can carry.
        ;; Said once per call rather than swallowed: a measurement that ran at
        ;; an unknown temperature must not look like one that ran at 0
        ;; (`byj-gly.126`).
        _ (when-let [ignored (:ignored-params lm)]
            (events/emit! on-event :llm.cli/params-ignored
                          {:ignored ignored :model (:model lm)
                           :why "claude -p takes no sampling parameters"}))
        [system user] (claude-cli-prompt messages)
        ;; images, and a turn's blocks, go as a stream-json message, which the
        ;; CLI reads only with stream-json out (byj-6xl.3)
        images (message-images messages)
        stable-stdin (when-not (false? (:prompt-cache? lm)) (claude-cli-stable-stdin messages user))
        json-stdin (or stable-stdin
                       (claude-cli-append-stdin messages)
                       (when (seq images) (claude-cli-image-stdin user images)))
        stream? (or (:stream? lm) (boolean json-stdin))
        stdin (or json-stdin user)
        system (cond-> system json-schema (str (structured-output-directive)))
        cmd (cond-> (claude-cli-args lm system json-schema stream?)
              json-stdin (into ["--input-format" "stream-json"])
              ;; :cli-command swaps the executable (tests stand a script in)
              (:cli-command lm) (assoc 0 (:cli-command lm)))
        ;; brainyard strips CLAUDECODE from the child: set when the host itself
        ;; runs under Claude Code, and it changes how the nested CLI behaves.
        ;; a credential in Claude Code's settings, which the flags make it
        ;; skip, given as its environment — what the environment already
        ;; says winning (byj-1wv.115.20)
        ;; what the session's .env files give, when its call carries them
        ;; (:proc-env, `env-files/process-env`, byj-tbku)
        env (merge (claude-settings-credentials (or (not-empty (System/getenv "CLAUDE_CONFIG_DIR"))
                                                    (str (user-home/dir) "/.claude")))
                   (dissoc (or (:proc-env lm) (into {} (System/getenv))) "CLAUDECODE")
                   ;; Claude Code reads a file an `@path` in the prompt names,
                   ;; one a tool's result holds too, past every gate byj has
                   {"CLAUDE_CODE_DISABLE_ATTACHMENTS" "1"}
                   (when stable-stdin {"FORCE_PROMPT_CACHING_5M" "1"}))
        ;; jolt's process shim does not flatten a command vector the way
        ;; babashka.process does — spread it (provenance P-1).
        ;; a process-task, so a cancelled turn or the timeout kills the CLI and
        ;; its children rather than leaving them running (RFC-009 rule 1)
        opts (cond-> {:in stdin :out :string :err :string :env env}
               ;; the session's project: Claude Code tells the model its cwd,
               ;; and this process's may be another repository (byj-gly.338)
               (and (:dir lm) (.isDirectory (java.io.File. (str (:dir lm))))) (assoc :dir (str (:dir lm))))
        ;; streaming reads the same events, one line at a time, so the parsing
        ;; below is unchanged — only the arrival is different (RFC-006)
        t0 (System/currentTimeMillis)
        ;; argv AND stdin: the pair that makes a call replayable. brainyard logs
        ;; the same (::cli-call, :args + :prompt), which is why its calls can be
        ;; replayed and this port's could not (byj-gly.119, provenance P-6)
        _ (events/emit! on-event :llm.cli/call
                        {:provider (:provider lm) :model (:model lm) :args cmd
                         ;; an image's bytes are not kept: their length is
                         :stdin (if (seq images) (json/write-str (without-image-data (json/read-str stdin))) stdin)})
        task (if stream?
               (let [delta (claude-stream-reader {:structured? (boolean json-schema)
                                                  :on-restart on-stream-restart})]
                 (apply fx/streaming-process opts
                        (fn [line] (when-let [t (delta line)]
                                     (when on-chunk (on-chunk t))))
                        cmd))
               (apply fx/process-task opts cmd))
        r (try
            (fx/run-value!! (fx/timeout task (or timeout-ms 300000) ::timeout))
            (catch Throwable e
              (if (fx/cancelled? e)
                (throw e)
                (throw (ex-info (str "cannot run claude CLI: " (ex-message e)) {:fatal? true})))))]
    (when (= ::timeout r)
      (throw (ex-info "claude CLI timed out" {:retryable? true})))
    (let [events (cli-events (:out r))
          result (last (filter #(= "result" (:type %)) events))
          got (claude-cli-content events)
          attempted (rejected-tool-calls events)]
      (if (and stable-stdin (not got) (re-find #"cache_control" (str (:result result))))
        ;; a CLI that does not know FORCE_PROMPT_CACHING_5M: its mark and
        ;; byj's disagree, so the call is made again without byj's
        (chat* lm (mapv #(dissoc % :stable-head) messages) opts0)
        (do
          ;; A nonzero exit or :is_error is fatal only when nothing is recoverable.
          (when-not got
            (throw (cli-failure r events)))
          ;; the window the model it ran has, which an alias does not say (byj-19c6)
          (note-cli-window! (:model lm) result)
          (events/emit! on-event :llm.cli/result
                        (cond-> (merge {:duration-ms (- (System/currentTimeMillis) t0)
                                        :usage (anthropic-usage (:usage result))
                                        :response (:result result)}
                                       (cli-call-record events))
                          ;; a stream callback (the front end's on-chunk) that
                          ;; threw: the reply is whole, the live view was not
                          (:on-line-error r) (assoc :on-line-error (:on-line-error r))))
          (cond-> {:content (:content got)
                   :source (:source got)
                   :usage (cli-usage result)}
            (seq attempted) (assoc :attempted-tool-calls attempted)))))))

;; --- codex: the claude-code provider for Codex (byj-gly.430.9, RFC-049) --------------------

(defn- toml-basic-string
  "`s` as a TOML basic string: JSON's escapes are TOML's, but for `\\/`, which
  data.json writes and TOML has not."
  [s]
  (str/replace (json/write-str (str s)) "\\/" "/"))

(defn codex-output-directive
  "What a codex call that wants a JSON reply is told after its system prompt,
  as `structured-output-directive` tells claude-code: the reply is the object
  alone, and the read-only sandbox codex runs in is not the limit of the work.
  Without it gpt-6-luna answered in prose that the file system was read-only,
  and most reply schemas are not strict-eligible, so nothing else held the
  shape (byj-9q8a). The words are `prompts/structured-output-codex.md`'s."
  []
  (str "\n\n" (str/trim-newline (words/text "prompts/structured-output-codex.md"))))

(def codex-own-words-off
  "The settings that keep Codex's own instructions out of a call: its
  sandbox and approvals, apps, collaboration mode, environment, the person's
  skills and its sub-agents. They came after byj's system prompt and spoke
  of a read-only file system and of tools byj has not, and the model
  followed them (byj-9q8a, measured on 0.163)."
  (into [] (mapcat #(vector "-c" (str % "=false")))
        ["include_permissions_instructions" "include_apps_instructions"
         "include_collaboration_mode_instructions" "include_environment_context"
         "skills.include_instructions" "agents.enabled"]))

(defn codex-cli-args
  "`codex exec` as a model, not an agent (measured, RFC-049): JSON events on
  stdout; nothing persisted (`--ephemeral`); the person's config, rules and
  hooks not loaded (`--ignore-user-config`, `--ignore-rules`; auth still comes
  from `CODEX_HOME`); the project's AGENTS.md not read
  (`project_doc_max_bytes=0`); Codex's own instructions left out
  (`codex-own-words-off`); the shell tools off and the sandbox read-only,
  so it answers rather than acts; the system messages as
  `developer_instructions`; the reply's shape from `schema-file`
  (`--output-schema`); the conversation from stdin (`-`)."
  [{:keys [model effort]} system schema-file]
  (cond-> ["codex" "exec" "--json" "--ephemeral" "--skip-git-repo-check"
           "--ignore-user-config" "--ignore-rules" "-s" "read-only"
           "--disable" "shell_tool" "--disable" "unified_exec"
           "-c" "project_doc_max_bytes=0"]
    true (into codex-own-words-off)
    (not (str/blank? (str model))) (into ["-m" (str model)])
    effort (into ["-c" (str "model_reasoning_effort=" (toml-basic-string (name effort)))])
    (not (str/blank? system)) (into ["-c" (str "developer_instructions=" (toml-basic-string system))])
    schema-file (into ["--output-schema" (str schema-file)])
    true (conj "-")))

(defn codex-usage
  "`turn.completed`'s usage in the provider layer's shape: `input_tokens`
  already includes `cached_input_tokens` (the adapter rule an evaluator's run records follow), and
  `output_tokens` its `reasoning_output_tokens`."
  [u]
  (let [cached (or (:cached_input_tokens u) 0)]
    (cond-> {:input-tokens (or (:input_tokens u) 0)
             :output-tokens (or (:output_tokens u) 0)}
      (pos? cached) (assoc :cache {:read-tokens cached :write-tokens 0}))))

(defmethod chat* :codex [{:keys [timeout-ms] :as lm} messages {:keys [json-schema on-event]}]
  (let [_ (when-let [ignored (:ignored-params lm)]
            (events/emit! on-event :llm.cli/params-ignored
                          {:ignored ignored :model (:model lm)
                           :why "codex exec takes no sampling parameters"}))
        system (cond-> (str/join "\n\n" (keep #(when (= "system" (:role %)) (:content %)) messages))
                 json-schema (str (codex-output-directive)))
        user (str/join "\n\n" (keep #(when (not= "system" (:role %)) (:content %)) messages))
        ;; Codex sends --output-schema as a STRICT response format, and the API
        ;; refuses a schema with an optional or open property (measured, 0.163:
        ;; "'…args.properties' is required for object schemas"). Such a schema
        ;; is left to the system prompt, where it already is.
        schema-file (when (and json-schema (json-schema-strict? lm json-schema))
                      (doto (java.io.File/createTempFile "byj-codex-schema-" ".json")
                        (spit (json/write-str json-schema))
                        (.deleteOnExit)))
        cmd (cond-> (codex-cli-args lm system schema-file)
              ;; :cli-command swaps the executable (tests stand a script in)
              (:cli-command lm) (assoc 0 (:cli-command lm)))
        opts (cond-> {:in user :out :string :err :string}
               (and (:dir lm) (.isDirectory (java.io.File. (str (:dir lm))))) (assoc :dir (str (:dir lm)))
               ;; what the session's .env files give (byj-tbku)
               (:proc-env lm) (assoc :env (:proc-env lm)))
        t0 (System/currentTimeMillis)
        _ (events/emit! on-event :llm.cli/call {:provider (:provider lm) :model (:model lm) :args cmd :stdin user})
        r (try
            (fx/run-value!! (fx/timeout (apply fx/process-task opts cmd) (or timeout-ms 300000) ::timeout))
            (catch Throwable e
              (if (fx/cancelled? e)
                (throw e)
                (throw (ex-info (str "cannot run codex CLI: " (ex-message e)) {:fatal? true}))))
            (finally (some-> schema-file .delete)))]
    (when (= ::timeout r)
      (throw (ex-info "codex CLI timed out" {:retryable? true})))
    (let [events (cli-events (:out r))
          answer (some->> events (filter #(= "agent_message" (get-in % [:item :type]))) last :item :text)
          done (last (filter #(= "turn.completed" (:type %)) events))
          ;; an API error arrives as an `error` event whose message is the
          ;; API's JSON body; what it says is that body's error message
          failed (some #(when (#{"turn.failed" "error"} (:type %))
                          (let [m (or (get-in % [:error :message]) (:message %))]
                            (or (some-> (try (json/read-str m) (catch Throwable _ nil)) :error :message) m)))
                       events)
          usage (codex-usage (:usage done))]
      (when (str/blank? answer)
        (throw (ex-info (str "codex CLI failed (exit " (:exit r) "): "
                             (or failed (str/trim (str (:err r) (:out r)))))
                        {:retryable? false})))
      (events/emit! on-event :llm.cli/result
                    {:duration-ms (- (System/currentTimeMillis) t0) :usage usage :response answer})
      {:content answer :source :agent-message :usage usage})))

(defn mock-echo
  "What a mock LM with nothing scripted answers every call: the question
  echoed, and how much session history reached the prompt — enough to see the
  loops nest. `--provider mock`'s, and a mock named by label's (`mock/m`), which
  once had no replies at all and failed its first call (byj-gly.439)."
  [[system user]]
  (let [q (second (re-find #"(?m)^question: (.*)$" (str (:content user))))
        turns (count (re-seq #"\[Turn \d+" (str (:content system))))]
    (json/write-str {:reasoning "Mock provider: answering directly."
                     :tool-calls []
                     :answer (str "(mock) " q " — " turns " previous turn(s) in context")})))

(defmethod chat* :mock [{:keys [responses script]} messages opts]
  ;; :responses is an atom of queued replies — each a string or a
  ;; (fn [messages]) → string — or a single fn answering every call; none
  ;; at all is `mock-echo`. Used by tests and `--provider mock`. :script,
  ;; (fn [predictor-id messages]), answers by which predictor is asking —
  ;; `byj agent test`'s replies per predictor (byj-payl.9).
  (let [responses (or responses mock-echo)
        r (cond
            script #(script (:predictor-id opts) %)
            (fn? responses) responses
            :else (let [[queued] (swap-vals! responses #(vec (rest %)))] (first queued)))]
    (when (nil? r) (throw (ex-info "mock LM: no scripted responses left" {})))
    ;; a map reply is the whole provider result, e.g. {:content … :attempted-tool-calls […]}
    (let [r (if (fn? r) (r messages) r)]
      (if (map? r)
        (merge {:usage {:input-tokens 0 :output-tokens 0}} r)
        {:content r :usage {:input-tokens 0 :output-tokens 0}}))))

(defn chat
  "Run one chat completion with retry on transient failures.
  opts: :json-schema — the reply schema, for structured-output providers;
  :on-chunk (fn [text]), each fragment as the provider streams it; and
  :on-stream-restart (fn [why]), called with `:retry` before an attempt that
  follows one which had streamed — its fragments were the start of a reply
  that will not come, and the next attempt's begin again from nothing
  (byj-ti2y) — and with `:structured-output` by a provider whose call gives
  its reply again, within itself, after streaming something else (byj-6ski)."
  ([lm messages] (chat lm messages {}))
  ([lm messages {:keys [on-chunk on-stream-restart] :as opts}]
   ;; a provider whose requests carry no images is sent the text, and the
   ;; bus is told, rather than the call failing (byj-6xl.3)
   (when-let [imgs (and (not (image-formats (:format lm))) (seq (message-images messages)))]
     (events/emit! (:on-event opts) :llm/images-not-sent {:provider (:provider lm) :count (count imgs)}))
   (let [streamed? (atom false)
         opts (cond-> opts on-chunk (assoc :on-chunk (fn [t] (reset! streamed? true) (on-chunk t))))]
     (with-retry (assoc (select-keys lm [:max-retries :base-delay-ms])
                        :on-retry (fn [_] (when (and (compare-and-set! streamed? true false) on-stream-restart)
                                            (on-stream-restart :retry))))
       #(chat* lm messages opts)))))
