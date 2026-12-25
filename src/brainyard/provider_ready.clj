;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.provider-ready
  "Whether each model provider would answer a turn, read without a model call
  (byj-t0mz): what `byj doctor` says of each, and what a run that names no
  provider asks before it answers with the mock instead (byj-1uqz). brainyard
  reads the same from the environment in env-detect's `providers.clj`
  (`detect-all-providers`: the API keys, a local Ollama, the claude CLI) for its
  first-run ladder; here each provider of `llm/providers` is read from what it
  needs to answer:

    claude-code  the claude CLI on PATH, signed in (its credentials file or
                 keychain item, `claude-usage/read-oauth`, not past its date)
                 or given a token or key (`llm/process-secrets`, Claude Code's
                 own settings)
    anthropic    ANTHROPIC_API_KEY or ANTHROPIC_AUTH_TOKEN  ┐ the run's
    openai       OPENAI_API_KEY                             │ environment:
    openrouter   OPENROUTER_API_KEY                         │ the process's,
    freellm      FREELLM_BASE_URL                           ┘ then the .env files
    ollama       its server answering with a model pulled
    bedrock      the aws CLI on PATH, with credentials (`aws sts
                 get-caller-identity`, `/login`'s check; or, read quickly, a
                 profile, a key or an ~/.aws file)
    codex        the codex CLI on PATH, signed in (`codex login status`, or its
                 auth.json) or given OPENAI_API_KEY or CODEX_API_KEY
    mock         always

  Mechanism only: what each needs and how a person sets it up, in words, is
  data (`resources/brainyard/providers/setup.edn`)."
  (:require [brainyard.user-home :as user-home]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.auth :as auth]
            [brainyard.claude-usage :as claude-usage]
            [brainyard.effect :as fx]
            [brainyard.env-files :as env-files]
            [brainyard.json :as json]
            [brainyard.llm :as llm]
            [brainyard.sandbox :as sandbox]
            [brainyard.which :as which]
            [jolt.http-client :as http]))

(def setup
  "Each provider's words: `{id {:label :needs :setup}}`, `setup.edn`."
  (delay (edn/read-string (slurp (io/resource "brainyard/providers/setup.edn")))))

(def order
  "The providers in the order they are said and read: the subscription
  sign-ins first, then the keys, then this machine's, the mock last."
  [:claude-code :anthropic :openai :openrouter :ollama :bedrock :freellm :codex :mock])

(defn assumed-ready?
  "Whether this process takes every model provider for ready, reading none:
  the test runner sets `brainyard.assume-providers-ready` (carried to a
  process it starts as BY_ASSUME_PROVIDERS_READY), so a test's run asks the
  model it names, and a test's doctor reads no provider, whatever this
  machine has signed in to (byj-1uqz)."
  []
  (boolean (or (not-empty (System/getProperty "brainyard.assume-providers-ready"))
               (not-empty (System/getenv "BY_ASSUME_PROVIDERS_READY")))))

(def ollama-timeout-ms
  "How long a local Ollama is given to list its models."
  1500)

(defn- blank->nil [v] (when-not (str/blank? (str v)) v))

(defn- key-of
  "The first of `names` the environment `env` gives, as `[name via]`, `via`
  where it came from (`env-files/source-of`), else nil."
  [env names]
  (some (fn [k] (when (blank->nil (env k)) [k (env-files/source-of env k)])) names))

(defn ollama-base
  "The Ollama server a run asks: `llm/providers`' address, its `/v1` taken off."
  []
  (str/replace (str (get-in llm/providers [:ollama :base-url])) #"/v1/?$" ""))

(defn ollama-models
  "The models a local Ollama has pulled, as their names, or nil when it does
  not answer in `ollama-timeout-ms`."
  []
  (when-not (sandbox/network-denied?)
    (try
      (let [r (fx/run-value!!
               (fx/timeout
                (fx/task-of #(http/get (str (ollama-base) "/api/tags")
                                       {:socket-timeout ollama-timeout-ms :conn-timeout ollama-timeout-ms
                                        :throw-exceptions false}))
                ollama-timeout-ms ::timeout))]
        (when (and (map? r) (= 200 (:status r)))
          (vec (keep #(blank->nil (:name %)) (:models (json/read-str (str (:body r))))))))
      (catch Throwable _ nil))))

(defn- aws-files? []
  (let [h (user-home/dir)]
    (or (.isFile (io/file h ".aws" "credentials")) (.isFile (io/file h ".aws" "config")))))

(defn- codex-auth? [env]
  (.isFile (io/file (or (blank->nil (env "CODEX_HOME")) (str (user-home/dir) "/.codex")) "auth.json")))

(defn- needs-of
  "What provider `id` lacks, in words: its `:needs`, or the one of them `why` names."
  [id why]
  (let [n (get-in @setup [id :needs])]
    (if (map? n) (get n why) n)))

(defn- state
  "One provider's reading: `{:id :ready :via :key :needs :setup :models}`,
  `:ready` true or false, or nil when it could not be read."
  [id ready & {:keys [via key why models]}]
  (cond-> {:id id :ready ready}
    via (assoc :via via)
    key (assoc :key key)
    (false? ready) (assoc :needs (needs-of id why) :setup (get-in @setup [id :setup]))
    models (assoc :models models)))

(defn check
  "Provider `id`'s reading. `opts`:

    :env      a fn of a name: the run's environment (`launch/env-fn`)
    :path     the PATH a CLI is looked for on (default the process's)
    :quick?   read only what is quick — files, the environment, a local
              socket: what a run asks before its first turn. Without it, as
              `byj doctor` does, a CLI is asked (`aws sts`, `codex login status`)
    :claude   how Claude Code's sign-in stands (`claude-usage/sign-in`), when
              the caller knows (doctor's reading); else its credentials are read
    :codex    doctor's Codex reading, `{:available? :signed-in?}`
    :ollama-fn  → the models a local Ollama has, or nil (`ollama-models`)
    :aws-fn     → `:signed-in`, `:not-signed-in` or `:cli-missing` (`auth/status`)"
  [id {:keys [env path quick? claude codex ollama-fn aws-fn] :as opts}]
  (let [env (or env #(System/getenv %))
        path (or path (env "PATH") (System/getenv "PATH"))
        on-path #(which/on-path % path)]
    (case id
      :mock (state :mock true :via "built-in")
      (:anthropic :openai :openrouter)
      (let [{:keys [api-key-env auth-token-env]} (get llm/providers id)
            [k via] (key-of env (remove nil? [api-key-env auth-token-env]))]
        (if k (state id true :via via :key k) (state id false)))
      :freellm
      (if-let [[k via] (key-of env ["FREELLM_BASE_URL"])]
        (state id true :via via :key k)
        (state id false))
      :claude-code
      (if-not (on-path "claude")
        (state id false :why :cli-missing)
        (let [stands (if (some? claude) claude (claude-usage/sign-in (claude-usage/read-oauth {:env env})))
              signed (true? stands)
              [k via] (when-not signed (key-of env (butlast (:claude-code llm/process-secrets))))
              kept (when-not (or signed k)
                     (first (keys (dissoc (llm/claude-settings-credentials (claude-usage/config-dir env))
                                          "ANTHROPIC_BASE_URL"))))]
          (cond signed (state id true :via "signed-in")
                k (state id true :via via :key k)
                kept (state id true :via "claude-settings" :key kept)
                :else (state id false :why (if (= :expired stands) :sign-in-expired :not-signed-in)))))
      :codex
      (cond
        (not (on-path "codex")) (state id false :why :cli-missing)
        (:signed-in? codex) (state id true :via "signed-in")
        :else (if-let [[k via] (key-of env (butlast (:codex llm/process-secrets)))]
                (state id true :via via :key k)
                (cond (and quick? (codex-auth? env)) (state id true :via "signed-in")
                      (or quick? codex) (state id false :why :not-signed-in)
                      :else (state id nil))))
      :ollama
      (let [models ((or ollama-fn ollama-models))]
        (cond (nil? models) (state id false :why :not-running)
              (empty? models) (state id false :why :no-model :models [])
              :else (state id true :via "local" :models models)))
      :bedrock
      (cond
        (not (on-path "aws")) (state id false :why :cli-missing)
        quick? (if (or (blank->nil (env "AWS_PROFILE")) (blank->nil (env "AWS_ACCESS_KEY_ID")) (aws-files?))
                 (state id true :via "aws")
                 (state id false :why :not-signed-in))
        :else (case ((or aws-fn #(auth/status (auth/find-target "bedrock") {:env env :path path})))
                :signed-in (state id true :via "aws")
                :cli-missing (state id false :why :cli-missing)
                (state id false :why :not-signed-in)))
      (state id nil))))

(defn readiness
  "Every provider's reading (`check`, `opts` as it takes them), in `order`,
  the one `:default-lm` names marked `:default?`."
  [{:keys [default-lm] :as opts}]
  (let [d (some-> (llm/split-lm-label (str default-lm)) first keyword)]
    (mapv #(cond-> (check % opts) (= d %) (assoc :default? true)) order)))

(defn fallback-reason
  "Why a run that names no provider answers with the mock, or nil when some
  provider would answer: the default (`provider`) first, then the others, each
  read quickly (`check`'s `:quick?`), the reading stopping at the first ready.
  The reason names the default and what it lacks."
  [provider opts]
  (let [opts (assoc opts :quick? true)
        ids (cons provider (remove #(or (= provider %) (= :mock %)) order))
        d (check provider opts)]
    (when-not (or (= :mock provider) (:ready d)
                  (loop [[id & more] (rest ids)]
                    (cond (nil? id) false
                          (:ready (check id opts)) true
                          :else (recur more))))
      (str "no model provider is ready — " (name provider)
           (when-let [n (:needs d)] (str " needs " n))))))

(defn setup-line
  "One line on what to set up for `provider`, for a run answering with the mock:
  its steps, in order, and `byj doctor` for the other providers."
  [provider]
  (str "set up " (name provider) ": "
       (or (some->> (seq (get-in @setup [provider :setup])) (str/join "; "))
           (str "see " (name provider) "'s docs"))
       " — byj doctor says what each provider needs"))
