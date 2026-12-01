;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.effort-test
  "Effort as a setting (byj-zpx9): the `:effort` key, from config.edn, BY_EFFORT
  or a session's `_meta.brainyard.config`, carried into the LM and sent as each
  provider takes it; a provider that takes none drops it, said; and the levels
  a provider and a model take, which `byj config --json`'s choices give."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [brainyard.config :as config]
            [brainyard.launch :as launch]
            [brainyard.llm :as llm]
            [brainyard.main :as main]))

(def ^:private no-env (constantly nil))

(deftest effort-is-a-config-key-of-five-levels
  (is (= {:effort :xhigh} (config/from-json {"effort" "xhigh"})) "a client's JSON, as the key's keyword")
  (is (m/validate (config/key-schema :effort) :max))
  (is (not (m/validate (config/key-schema :effort) :huge)) "a level no provider takes is refused")
  (is (config/applies-next-session? :effort) "read when the LM is made, as the cache keys are"))

(deftest make-lm-carries-effort-and-a-provider-that-takes-none-drops-it
  (is (= :high (:effort (launch/make-lm :anthropic "claude-opus-5-5" {:effort :high} no-env))))
  (is (= :low (:effort (launch/make-lm :claude-code "opus" {:effort :low} no-env))))
  (is (nil? (:effort (launch/make-lm :anthropic "claude-opus-5-5" {} no-env))) "unset: the model's default")
  (let [lm (launch/make-lm :ollama "gemma4:12b" {:effort :high} no-env)]
    (is (nil? (:effort lm)) "ollama takes none")
    (is (= {:effort :high} (:ignored-params lm)) "and the call can say it was dropped")))

(deftest each-provider-is-sent-effort-in-its-own-words
  (testing "claude -p: --effort"
    (let [args (llm/claude-cli-args {:model "opus" :effort :xhigh} "sys" nil)]
      (is (= "xhigh" (second (drop-while #(not= "--effort" %) args)))))
    (is (not-any? #{"--effort"} (llm/claude-cli-args {:model "opus"} "sys" nil))))
  (testing "Anthropic: output_config.effort, and Bedrock's Anthropic models the same body"
    (let [msgs [{:role "user" :content "hi"}]]
      (is (= {:effort "max"} (:output_config (llm/anthropic-body {:model "claude-opus-5-5" :effort :max} msgs))))
      (is (nil? (:output_config (llm/anthropic-body {:model "claude-opus-5-5"} msgs))))
      (is (= {:effort "low"} (:output_config (llm/bedrock-body {:model "global.anthropic.claude-opus-5-5" :effort :low} msgs))))))
  (testing "OpenAI: reasoning_effort; OpenRouter: reasoning.effort"
    (let [msgs [{:role "user" :content "hi"}]]
      (is (= "medium" (:reasoning_effort (llm/openai-body {:provider :openai :model "gpt-5.5" :effort :medium} msgs))))
      (is (= {:effort "high"} (:reasoning (llm/openai-body {:provider :openrouter :model "x/y" :effort :high} msgs))))
      (is (not-any? #{:reasoning_effort :reasoning} (keys (llm/openai-body {:provider :openai :model "gpt-5.5"} msgs))))))
  (testing "codex: model_reasoning_effort"
    (is (some #{"model_reasoning_effort=\"low\""} (llm/codex-cli-args {:effort :low} "sys" nil)))))

(deftest the-levels-a-provider-and-a-model-take
  (is (= [:low :medium :high :xhigh :max] (llm/model-efforts :claude-code "opus")))
  (is (= [:low :medium :high :xhigh :max] (llm/model-efforts "anthropic" "claude-opus-5-5")))
  (is (= [] (llm/model-efforts :anthropic "claude-haiku-4-5")) "effort errors on Haiku 4.5")
  (is (= [:low :medium :high :max] (llm/model-efforts :anthropic "claude-sonnet-4-6")) "no xhigh before Opus 4.7")
  (is (= [:low :medium :high] (llm/model-efforts :bedrock "global.anthropic.claude-opus-4-5")))
  (is (= [] (llm/model-efforts :openrouter "anthropic/claude-sonnet-4.5")) "OpenRouter's dotted id")
  (is (= [] (llm/model-efforts :openai "gpt-4.1-mini")))
  (is (= [:low :medium :high] (llm/model-efforts :openai "o4-mini")))
  (is (= [:low :medium :high :xhigh] (llm/model-efforts :openai "gpt-5.6-sol")))
  (is (= [] (llm/model-efforts :ollama "gemma4:12b")) "a provider that takes none")
  (testing "config --json's choices give them"
    (let [{:keys [providers models]} (main/config-choices)]
      (is (= ["low" "medium" "high" "xhigh" "max"] (:efforts (first (filter #(= "claude-code" (:id %)) providers)))))
      (is (= [] (:efforts (first (filter #(= "ollama" (:id %)) providers)))))
      (is (= [] (:efforts (first (filter #(= "claude-haiku-4-5" (:model %)) models)))))
      (is (every? #(vector? (:efforts %)) models))
      (is (not (str/blank? (str (:efforts (first models)))))))))
