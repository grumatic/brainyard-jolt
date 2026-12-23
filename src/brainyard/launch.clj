;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.launch
  "What a run is assembled from, before any session starts: the environment
  with its `.env`, the provider and model it asks, the LM made from them, and
  the event bus every viewer shares. The CLI (`brainyard.main`) and the SDK
  (`brainyard.sdk`, RFC-053) both assemble a session's base from these, so a
  session opened by an application is built as one a person starts
  (byj-g5n.3). Mechanism only: nothing here decides what a turn does."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.json :as json]
            [brainyard.env-files :as env-files]
            [brainyard.eventlog :as eventlog]
            [brainyard.llm :as llm]
            [brainyard.predictions :as predictions]
            [brainyard.provider-ready :as provider-ready]))

;; --- the environment -------------------------------------------------------------

(def parse-dotenv env-files/parse)

(defn env-fn
  "How a run in `dir` reads a name: the process's own value, else what its
  `.env` files say — the person's `~/.brainyard/.env` under the project's,
  and with `session-file` the session's own over both (`env-files`,
  RFC-013). Carries its box: `env-files/refresh!` reads the files again,
  `env-files/process-env` gives a child what they say."
  ([dir] (env-fn dir nil))
  ([dir session-file]
   (env-files/env-fn (env-files/box dir session-file))))

;; --- the model -------------------------------------------------------------------

(def fallback-lm
  "The model a run asks when neither the command line nor `:default-lm` says:
  claude-code's sonnet, which needs no API key of its own (byj-gly.366;
  haiku before) — the same as `:default-lm`'s own default."
  "claude-code/sonnet")

(defn unknown-provider
  "What is said of a provider name byj does not have: the name, and those it
  has (byj-c4j3)."
  [provider]
  (str "unknown provider " (pr-str (name provider)) " — one of: "
       (str/join ", " (sort (map name (keys llm/providers))))))

(defn lm-choice
  "Which provider and model a run asks, as `[provider model]`: `provider`,
  with `model` or that provider's own default; else `:default-lm`
  (\"provider/model\"), `model` replacing its model when given; else
  `fallback-lm`. An API key in the environment no longer chooses the model by
  being there — it had made `openai/gpt-4.1-mini` every new session's model
  for anyone with an OpenAI key in a `.env`. A `:default-lm` that names no
  provider is told to `problem!` and the fallback used."
  [provider model config problem!]
  (if provider
    [provider model]
    (let [label (:default-lm config)
          named (llm/split-lm-label label)
          known? (contains? llm/providers (some-> named first keyword))
          parsed (if known?
                   named
                   (do (when-not (str/blank? (str label))
                         (problem! (str "config: :default-lm " (pr-str label)
                                        (if named
                                          (str ": " (unknown-provider (first named)))
                                          " is not provider/model")
                                        " — using " fallback-lm)))
                       (llm/split-lm-label fallback-lm)))
          [p m] parsed]
      [(keyword p) (or model m)])))

(def providers-assumed-ready?
  "`provider-ready/assumed-ready?`: the test runner's every provider ready."
  provider-ready/assumed-ready?)

(defn fallback-reason
  "Why a run that names no provider, asking `provider`, answers with the mock
  instead, or nil (`provider-ready/fallback-reason`, read quickly from `env`):
  nil too when this process takes every provider for ready. A test rebinds it."
  [provider env]
  (when-not (providers-assumed-ready?)
    (provider-ready/fallback-reason provider {:env env})))

(defn no-provider-fallback
  "With no model provider ready, the mock for a run that names none (byj-1uqz):
  `[provider model why]` — `:mock` and `\"mock\"` and why, when `named?` is
  false (no -p/-m, no provider or model from a client), `:mock-when-no-provider?`
  is on and `fallback-reason` gives one; else `provider` and `model` as chosen,
  `why` nil. Nothing is kept of it: the next run asks again."
  [[provider model] {:keys [named? config env]}]
  (let [why (when (and (not named?) (not= :mock provider) (:mock-when-no-provider? config true))
              (fallback-reason provider env))]
    (if why [:mock "mock" why] [provider model nil])))

(defn on-fallback
  "`lm` marked as the mock a run fell back to, `why` and the provider it would
  have asked (`from`) on it: what a session says each turn, and an ACP client
  is told (`:fallback {:reason :from}`). `lm` as it is with no `why`."
  [lm why from]
  (cond-> lm why (assoc :fallback {:reason why :from from})))

(defn scripted-lm
  "An offline LM that answers with `replies` in turn, and echoes the question
  once they run out: a map is written as JSON, its `:usage`, if it has one,
  the call's tokens; a string is the reply as it is, so one that is no JSON
  is a reply the loop has to repair (RFC-078 \"S1\")."
  [model replies]
  (let [left (atom (vec replies))]
    {:provider :mock :format :mock :model model
     :responses (fn [msgs]
                  (let [[r] (first (swap-vals! left #(vec (rest %))))]
                    (cond
                      (string? r) r
                      ;; a reply's :usage is the call's, as a provider says it
                      ;; (`{:input-tokens :output-tokens :cache {:read-tokens}}`):
                      ;; how a test sees what a turn counted (byj-ahz.2)
                      (:usage r) {:content (json/write-str (dissoc r :usage)) :usage (:usage r)}
                      r (json/write-str r)
                      :else (llm/mock-echo msgs))))}))

(defn mock-lm
  "An offline LM that answers every call, echoing the question and how much
  session history reached the prompt — enough to see the loops nest
  (`llm/mock-echo`, which a mock named by label answers with too).

  With `model` `script:FILE`, it answers with FILE's replies in turn — an EDN
  vector of reply maps (`{:reasoning :tool-calls :answer …}`, written as
  JSON; a reply's `:usage`, if it has one, is the call's tokens) — and
  echoes once they run out: how a test of a process that is not
  this one (`byj acp` driven by an SDK, RFC-053) scripts tool calls and
  permission prompts without a model."
  ([] (mock-lm nil))
  ([model]
   (if-let [[_ path] (some->> model (re-matches #"script:(.+)"))]
     (scripted-lm model (edn/read-string (slurp path)))
     {:provider :mock :format :mock :model "mock" :responses llm/mock-echo})))

(defn make-lm
  "The LM for `provider` and `model`: the mock offline, else the provider's,
  with the cache keys and streaming from `config` (RFC-013), so config.edn
  and BY_* set them as well as the flags."
  [provider model config env]
  (if (= :mock provider)
    (mock-lm model)
    (llm/create-lm provider env
                   (into {:model model}
                         (remove (comp nil? val)
                                 (assoc (select-keys config [:prompt-cache? :cache-ttl :prompt-cache-key
                                                             ;; how hard the model thinks (byj-zpx9)
                                                             :effort
                                                             ;; on where someone watches the reply
                                                             ;; (config/stream-where-watched)
                                                             :stream?])
                                        ;; the reply's most, when the person set one;
                                        ;; else the model's own (byj-3dr)
                                        :max-tokens (:max-output-tokens config)))))))

;; --- the event bus ---------------------------------------------------------------

(defn event-bus
  "One stream, three consumers: `viewer` shows the turn as it happens, the event
  log writes it down so a later run can ask (RFC-026) and `replay.clj` can re-run
  a call, and the prediction notice says when a predictor's pool is big enough
  to compile from (RFC-021).

  The viewer is a parameter because there are several, and only one may run:
  the inline tracer, the full-screen renderer's handler, or an SDK client's
  stream. The full-screen session used to REPLACE this bus with the renderer's
  handler, and so wrote no event log at all (byj-gly.141).

  The prediction sink also PRODUCES one derived event (:programs/dataset-ready),
  so it needs the bus it is part of — hence the forward reference. It cannot
  loop: it reacts to :predictor/call alone and emits something else."
  [config viewer]
  (let [!bus (atom nil)
        fs (into (if viewer [viewer] [])
                 (remove nil? [(eventlog/sink config)
                               ;; AFTER eventlog/sink on purpose: it counts the
                               ;; pool out of the file the sink just wrote
                               (predictions/notice-sink
                                config
                                (fn [e d] (when-let [b @!bus] (b e d))))]))
        bus (fn [e d] (doseq [f fs] (f e d)))]
    (reset! !bus bus)
    bus))
