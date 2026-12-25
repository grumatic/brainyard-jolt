;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.provider-ready-test
  "Whether each model provider would answer (byj-t0mz), and the mock a run
  that names none answers with while none would (byj-1uqz): read from an
  environment of the test's own, on stand-in CLIs on a PATH of its own, with
  no network — a local Ollama and the aws CLI's word are given."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.effect :as fx]
            [brainyard.launch :as launch]
            [brainyard.llm :as llm]
            [brainyard.provider-ready :as pr]
            [brainyard.session :as session]
            [brainyard.json :as json]))

(defn- fresh-dir [name]
  (let [d (io/file "target/provider-ready-test" name)]
    (fx/sh {:out :string :err :string} "rm" "-rf" (.getPath d))
    (.mkdirs d)
    (.getCanonicalPath d)))

(defn- tool! [bin name]
  (let [f (io/file bin name)]
    (spit f "#!/bin/bash\nexit 0\n")
    (.setExecutable f true)))

(defn- env-of
  "An environment of the test's own: PATH its bin, Claude Code's and Codex's
  homes empty folders of its own, and `m`."
  [dir m]
  (merge {"PATH" (str dir "/bin") "CLAUDE_CONFIG_DIR" (str dir "/claude") "CODEX_HOME" (str dir "/codex")} m))

(defn- by-id [rs] (into {} (map (juxt :id identity) rs)))

(deftest each-provider-is-read-from-what-it-needs
  (let [dir (fresh-dir "each")
        _ (.mkdirs (io/file dir "bin"))
        none (env-of dir {})
        opts {:env none :claude false :codex {:available? false} :ollama-fn (constantly nil) :aws-fn (constantly :cli-missing)}]
    (testing "with nothing, only the mock is ready, and each other says what it lacks and how to set it up"
      (let [rs (by-id (pr/readiness (assoc opts :default-lm "claude-code/sonnet")))]
        (is (= (set pr/order) (set (keys rs))))
        (is (= {:ready true :via "built-in"} (select-keys (rs :mock) [:ready :via])))
        (is (every? #(false? (:ready (rs %))) (remove #{:mock} pr/order)))
        (is (= "the claude CLI" (:needs (rs :claude-code))))
        (is (str/includes? (first (:setup (rs :claude-code))) "install.sh"))
        (is (= "ANTHROPIC_API_KEY (or ANTHROPIC_AUTH_TOKEN)" (:needs (rs :anthropic))))
        (is (= "a local Ollama answering on localhost:11434" (:needs (rs :ollama))))
        (is (true? (:default? (rs :claude-code))) "the one :default-lm names")
        (is (not-any? :default? (vals (dissoc rs :claude-code))))))
    (testing "an API key, from wherever the environment has it, and never its value"
      (let [rs (by-id (pr/readiness (assoc opts :env (env-of dir {"OPENAI_API_KEY" "sk-x" "ANTHROPIC_AUTH_TOKEN" "t"
                                                                   "FREELLM_BASE_URL" "http://h"}))))]
        (is (= {:id :openai :ready true :via "env" :key "OPENAI_API_KEY"} (rs :openai)))
        (is (= "ANTHROPIC_AUTH_TOKEN" (:key (rs :anthropic))) "a token serves as the key")
        (is (true? (:ready (rs :freellm))))
        (is (not (str/includes? (pr-str rs) "sk-x")))))
    (testing "Claude Code: the CLI and a sign-in, or a token or key given it"
      (tool! (str dir "/bin") "claude")
      (is (= {:ready false :needs "a sign-in to Claude Code"} (select-keys (pr/check :claude-code opts) [:ready :needs])))
      (is (= {:ready true :via "signed-in"} (select-keys (pr/check :claude-code (assoc opts :claude true)) [:ready :via])))
      (is (= "CLAUDE_CODE_OAUTH_TOKEN" (:key (pr/check :claude-code (assoc opts :env (env-of dir {"CLAUDE_CODE_OAUTH_TOKEN" "o"}))))))
      (.mkdirs (io/file dir "claude"))
      (spit (io/file dir "claude" "settings.json") (json/write-str {:env {"ANTHROPIC_API_KEY" "k"}}))
      (is (= {:ready true :via "claude-settings" :key "ANTHROPIC_API_KEY"}
             (select-keys (pr/check :claude-code opts) [:ready :via :key]))
          "a key kept in Claude Code's own settings"))
    (testing "Claude Code: a sign-in past its date is not one (byj-do8e)"
      (let [home (fresh-dir "expired")
            opts (dissoc opts :claude)
            sign-in! (fn [ends] (spit (io/file home "claude" ".credentials.json")
                                      (json/write-str {:claudeAiOauth (cond-> {:accessToken "sk-secret" :expiresAt 1}
                                                                        ends (assoc :refreshTokenExpiresAt (+ (System/currentTimeMillis) ends)))})))
            env #(env-of home (merge {"PATH" (str dir "/bin")} %))
            read #(pr/check :claude-code (assoc opts :env (env %) :quick? true))]
        (.mkdirs (io/file home "claude"))
        (sign-in! -1000)
        (is (= {:ready false :needs "a new sign-in to Claude Code: the last one has expired"} (select-keys (read {}) [:ready :needs])))
        (is (= "no model provider is ready — claude-code needs a new sign-in to Claude Code: the last one has expired"
               (pr/fallback-reason :claude-code (assoc opts :env (env {"PATH" (str dir "/bin")})))) "nor what a run that names none asks")
        (is (= {:ready true :via "env" :key "ANTHROPIC_API_KEY"} (select-keys (read {"ANTHROPIC_API_KEY" "k"}) [:ready :via :key]))
            "a key given it still serves")
        (is (not (str/includes? (pr-str (read {})) "sk-secret")))
        (doseq [ends [60000 nil]]
          (sign-in! ends)
          (is (= {:ready true :via "signed-in"} (select-keys (read {}) [:ready :via])) (str "ends in " ends)))
        (is (false? (:ready (pr/check :claude-code (assoc opts :claude :expired :env (env {}))))) "as doctor, which has read it, says")))
    (testing "Ollama: answering with a model pulled"
      (is (= {:ready false :needs "a model pulled" :models []} (select-keys (pr/check :ollama (assoc opts :ollama-fn (constantly []))) [:ready :needs :models])))
      (is (= {:ready true :via "local" :models ["m:1"]} (select-keys (pr/check :ollama (assoc opts :ollama-fn (constantly ["m:1"]))) [:ready :via :models]))))
    (testing "Bedrock and Codex: their CLI and its word"
      (tool! (str dir "/bin") "aws")
      (tool! (str dir "/bin") "codex")
      (is (true? (:ready (pr/check :bedrock (assoc opts :aws-fn (constantly :signed-in))))))
      (is (= "AWS credentials the aws CLI can use" (:needs (pr/check :bedrock (assoc opts :aws-fn (constantly :not-signed-in))))))
      (is (true? (:ready (pr/check :bedrock (assoc opts :quick? true :env (env-of dir {"AWS_PROFILE" "p"}))))) "read quickly: a profile named")
      (is (true? (:ready (pr/check :codex (assoc opts :codex {:available? true :signed-in? true})))))
      (is (= "a sign-in to Codex" (:needs (pr/check :codex (assoc opts :codex {:available? true :signed-in? false})))))
      (.mkdirs (io/file dir "codex"))
      (spit (io/file dir "codex" "auth.json") "{}")
      (is (true? (:ready (pr/check :codex (assoc opts :quick? true :codex nil)))) "read quickly: its auth.json"))))

(deftest every-provider-has-words-for-a-person
  (doseq [p (keys llm/providers)]
    (is (string? (get-in @pr/setup [p :label])) (str p " has a label"))
    (when-not (= :mock p)
      (is (some? (get-in @pr/setup [p :needs])) (str p " says what it needs"))
      (is (seq (get-in @pr/setup [p :setup])) (str p " says how to set it up"))))
  (is (= (set (keys llm/providers)) (set pr/order)) "each provider is read, in order"))

(deftest a-run-that-names-none-answers-with-the-mock-while-no-provider-is-ready
  (let [dir (fresh-dir "fallback")
        _ (.mkdirs (io/file dir "bin"))
        none (env-of dir {})
        opts {:env none :ollama-fn (constantly nil)}]
    (testing "the reason names the default and what it lacks; one provider ready, and there is none"
      (is (= "no model provider is ready — anthropic needs ANTHROPIC_API_KEY (or ANTHROPIC_AUTH_TOKEN)"
             (pr/fallback-reason :anthropic opts)))
      (is (nil? (pr/fallback-reason :anthropic (assoc opts :env (env-of dir {"OPENROUTER_API_KEY" "k"}))))
          "another is ready: the run asks its default, as it always did")
      (is (nil? (pr/fallback-reason :anthropic (assoc opts :ollama-fn (constantly ["m"])))))
      (is (nil? (pr/fallback-reason :mock opts))))
    (with-redefs [launch/fallback-reason (fn [p _] (pr/fallback-reason p opts))]
      (testing "only for a run that names none, with the key on"
        (let [[p m why] (launch/no-provider-fallback [:anthropic nil] {:named? false :config {} :env none})]
          (is (= [:mock "mock"] [p m]))
          (is (str/starts-with? why "no model provider is ready")))
        (is (= [:anthropic "x" nil] (launch/no-provider-fallback [:anthropic "x"] {:named? true :config {} :env none}))
            "-p, -m or a client's provider is never replaced")
        (is (= [:anthropic nil nil] (launch/no-provider-fallback [:anthropic nil] {:named? false :config {:mock-when-no-provider? false} :env none}))
            ":mock-when-no-provider? false asks the default whatever its state")))
    (testing "the test runner takes every provider for ready"
      (is (launch/providers-assumed-ready?))
      (is (nil? (launch/fallback-reason :anthropic none))))
    (testing "the LM is marked, and the line says why and what to set up"
      (let [lm (launch/on-fallback (launch/mock-lm) "no model provider is ready — anthropic needs X" :anthropic)
            line (session/fallback-line (:fallback lm))]
        (is (= {:reason "no model provider is ready — anthropic needs X" :from :anthropic} (:fallback lm)))
        (is (str/starts-with? line "answered by the mock: no model provider is ready"))
        (is (str/includes? line "byj env set ANTHROPIC_API_KEY"))
        (is (str/includes? line "byj doctor"))
        (is (= (launch/mock-lm) (launch/on-fallback (launch/mock-lm) nil :anthropic)) "no reason: as it was")))))

(deftest a-session-on-the-fallback-says-so-as-it-opens-and-under-each-answer
  (let [out (atom [])
        queue (atom ["hello" "again"])
        lm (launch/on-fallback {:provider :mock :format :mock :model "mock"
                                :responses (fn [_] (json/write-str {:reasoning "r" :tool-calls [] :answer "echo"}))}
                               "no model provider is ready — claude-code needs the claude CLI" :claude-code)]
    (session/run {:lm lm
                  :config {:working-dir "." :max-iterations 2 :persist-session? false
                           :codex-home (.getCanonicalPath (doto (io/file "target/test-codex-home") .mkdirs))}
                  :read-input (fn [_] (let [[l] @queue] (swap! queue #(vec (rest %))) l))
                  :emit (fn [kind text] (swap! out conj [kind text]))})
    (let [said @out
          notes (keep (fn [[k t]] (when (and (= :info k) (str/includes? (str t) "answered by the mock")) t)) said)
          answers (filter #(= :answer (first %)) said)]
      (is (= 2 (count answers)))
      (is (= 3 (count notes)) "once as it opens, then under each of its two answers")
      (is (str/includes? (first notes) "claude-code needs the claude CLI"))
      (is (str/includes? (first notes) "install.sh")))))
