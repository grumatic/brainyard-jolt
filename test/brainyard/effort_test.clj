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
            [brainyard.acp :as acp]
            [brainyard.agent :as agent]
            [brainyard.bt :as bt]
            [brainyard.config :as config]
            [brainyard.launch :as launch]
            [brainyard.llm :as llm]
            [brainyard.main :as main]))

(def ^:private no-env (constantly nil))

(deftest effort-is-a-config-key-of-five-levels
  (is (= {:effort :xhigh} (config/from-json {"effort" "xhigh"})) "a client's JSON, as the key's keyword")
  (is (m/validate (config/key-schema :effort) :max))
  (is (not (m/validate (config/key-schema :effort) :huge)) "a level no provider takes is refused")
  (is (not (config/applies-next-session? :effort))
      "a model setting, changed within a session as the model is (byj-fzrc)"))

(deftest with-effort-gives-an-lm-the-level-in-force
  ;; byj-fzrc: an edit or a /model switch mid-session puts the level on the
  ;; LM in force, as create-lm would have built it
  (let [opus (launch/make-lm :anthropic "claude-opus-5-5" {:effort :low} no-env)]
    (is (= :high (:effort (llm/with-effort opus :high))))
    (is (= :high (:effort (llm/with-effort opus "high"))) "a name, as a client writes it")
    (is (nil? (:effort (llm/with-effort opus nil))) "nil: the model's own default"))
  (let [old (llm/with-effort (launch/make-lm :anthropic "claude-sonnet-4-5" {} no-env) :high)]
    (is (nil? (:effort old)) "a model that takes none is not sent it")
    (is (= {:effort :high} (:ignored-params old)) "and the call says it was dropped")
    (is (nil? (:ignored-params (llm/with-effort old nil))) "unset, nothing is left to say"))
  (testing "the footer's words"
    (is (= "anthropic/claude-opus-5-5 · high" (llm/lm-status {:provider :anthropic :model "claude-opus-5-5" :effort :high})))
    (is (= "claude-code/opus" (llm/lm-status {:provider :claude-code :model "opus"})))))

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

(deftest a-level-the-model-does-not-take-is-dropped-said
  ;; a project's default level meets every model its sessions pick (byj-225h)
  (let [haiku (launch/make-lm :anthropic "claude-haiku-4-5" {:effort :high} no-env)
        sonnet (launch/make-lm :anthropic "claude-sonnet-4-6" {:effort :xhigh} no-env)]
    (is (nil? (:effort haiku)) "Haiku 4.5 takes none")
    (is (= {:effort :high} (:ignored-params haiku)))
    (is (nil? (:effort sonnet)) "no xhigh on Sonnet 4.6")
    (is (= {:effort :xhigh} (:ignored-params sonnet))))
  (is (= :max (:effort (launch/make-lm :anthropic "claude-sonnet-4-6" {:effort :max} no-env))) "a level it takes is kept")
  (is (nil? (:ignored-params (launch/make-lm :anthropic "claude-opus-5-5" {:effort :xhigh} no-env)))))

(deftest a-client-is-told-the-effort-a-session-runs-at
  (let [lm-json #'acp/lm-json]
    (is (= "high" (:effort (lm-json (launch/make-lm :claude-code "opus" {:effort :high} no-env)))))
    (is (not (contains? (lm-json (launch/make-lm :claude-code "opus" {} no-env)) :effort)) "absent: the model's default")
    (is (not (contains? (lm-json (launch/make-lm :anthropic "claude-haiku-4-5" {:effort :high} no-env)) :effort))
        "a level dropped is not one it runs at")))

(deftest a-turn-asks-a-model-and-effort-on-top-of-the-one-in-force
  ;; byj-1wp1: a workflow stage's role naming them
  (let [base (llm/create-lm :anthropic no-env {:model "claude-sonnet-5" :effort :medium})
        opus (llm/asked-lm base "anthropic/claude-opus-5" "xhigh" no-env)]
    (is (= ["claude-opus-5" :xhigh] [(:model opus) (:effort opus)]) "the label's model, at the level asked")
    (is (= :medium (:effort (llm/asked-lm base "anthropic/claude-opus-5" nil no-env)))
        "no effort asked: the one in force, on the model asked")
    (is (= ["claude-sonnet-5" :high] ((juxt :model :effort) (llm/asked-lm base "" :high no-env)))
        "no model asked: the one in force, at the level asked")
    (is (= "claude-sonnet-5" (:model (llm/asked-lm base "nowhere/x" nil no-env))) "a provider byj does not know leaves the model")
    (is (= {:effort :max} (:ignored-params (llm/asked-lm (llm/create-lm :codex no-env {}) "" :max no-env)))
        "a level the model does not take is said dropped")
    (testing "a stand-in is never left for a live model"
      (let [mock {:provider :mock :format :mock :model "mock" :responses ["x"]}]
        (is (= mock (dissoc (llm/asked-lm mock "anthropic/claude-opus-5" nil no-env) :effort)))
        (is (= ["opus" ["x"]] ((juxt :model :responses) (llm/asked-lm mock "mock/opus" nil no-env)))
            "one of its own provider takes the model, and keeps what it answers")))))

(deftest a-scope-runs-its-child-on-the-model-its-keys-name
  ;; byj-1wp1: bt's :lm-from, resolved by the registry's :lm/scoped
  (let [seen (atom [])
        reg (assoc agent/registry :t/see (fn [ctx] (swap! seen conj (:model (agent/current-lm ctx))) :success))
        mem (atom {:m "mock/opus" :e ""})
        ctx {:registry reg :st-memory mem :lm {:provider :mock :format :mock :model "mock"} :lm-box (atom nil)}
        tree [:sequence {}
              [:scope {:lm-from {:lm :m :effort :e}} [:action {:fn :t/see}]]
              [:action {:fn :t/see}]
              [:scope {:lm-from {:lm :none :effort :e}} [:action {:fn :t/see}]]]]
    (is (= :success (bt/tick ctx tree)))
    (is (= ["opus" "mock" "mock"] @seen) "the scope's model, then what is in force again; blank keys: what is in force")))

