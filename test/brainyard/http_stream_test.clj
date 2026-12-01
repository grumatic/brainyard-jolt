;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.http-stream-test
  "Replies streamed from the HTTP providers (byj-2m9.2): Anthropic's and the
  OpenAI format's server-sent events read through curl as they arrive,
  against a provider of the test's own on 127.0.0.1
  (`test/fixtures/web/sse.py`) — no test reaches the network or a model."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agent :as agent]
            [brainyard.effect :as fx]
            [brainyard.json :as json]
            [brainyard.llm :as llm]
            [jolt.http-client :as http]
            [jolt.process :as p]))

(defn- with-provider
  "Start the fixture provider, run `(f base-url)`, always stop it."
  [f]
  (let [port-file (io/file "target/http-stream-test" (str (random-uuid) ".port"))
        _ (io/make-parents port-file)
        proc (fx/start {:out :inherit :err :inherit} "python3" "test/fixtures/web/sse.py" (str port-file))]
    (try
      (let [port (loop [i 0]
                   (let [s (when (.exists port-file) (str/trim (slurp port-file)))]
                     (cond (not (str/blank? s)) s
                           (> i 600) (throw (ex-info "the fixture provider did not start" {}))
                           :else (do (Thread/sleep 50) (recur (inc i))))))]
        (f (str "http://127.0.0.1:" port)))
      (finally (try (p/destroy-tree proc) (catch Throwable _ nil))
               (.delete port-file)))))

(defn- last-request [base] (json/read-str (:body (http/get (str base "/last")))))

(def ^:private msgs [{:role "system" :content "sys"} {:role "user" :content "hi"}])

(defn- lm [base fmt & {:as more}]
  (merge {:provider fmt :format fmt :base-url (str base "/v1") :api-key "sk-test-\"quoted\\key"
          :model "m" :stream? true :timeout-ms 30000 :max-retries 0}
         more))

(defn- chat [lm]
  (let [chunks (atom []) events (atom []) t0 (System/currentTimeMillis)
        r (llm/chat lm msgs {:on-chunk #(swap! chunks conj [% (- (System/currentTimeMillis) t0)])
                             :on-event (fn [e d] (swap! events conj [e d]))})]
    {:r r :chunks @chunks :events @events}))

(deftest anthropics-reply-arrives-as-it-is-written
  (with-provider
    (fn [base]
      (let [{:keys [r chunks events]} (chat (lm base :anthropic))
            req (last-request base)]
        (is (= "Hello, wörld" (:content r)) "the reply whole, UTF-8 intact")
        (is (= ["Hel" "lo, wörld"] (map first chunks)) "each delta handed over")
        (is (> (- (second (second chunks)) (second (first chunks))) 300) "the second after the pause, not batched with the first")
        (is (= {:input-tokens 10 :output-tokens 4 :cache {:read-tokens 7 :write-tokens 0}} (:usage r))
            "message_start's input and cache, message_delta's output")
        (testing "the request: stream asked for, the key in its header"
          (is (true? (get-in req [:body :stream])))
          (is (= "sk-test-\"quoted\\key" (get-in req [:headers :x-api-key])) "a key with a quote and a backslash arrives as it was"))
        (testing "the wire events, the key redacted, the reply recorded once"
          (let [[_ q] (first (filter #(= :llm.wire/request (first %)) events))
                [_ a] (first (filter #(= :llm.wire/response (first %)) events))]
            (is (true? (:stream q)))
            (is (= "[redacted]" (get-in q [:headers "x-api-key"])))
            (is (= "Hello, wörld" (get-in a [:body :content])))))))))

(deftest the-openai-format-streams-and-asks-for-its-usage-where-it-may
  (with-provider
    (fn [base]
      (let [{:keys [r chunks]} (chat (lm base :openai))]
        (is (= "Hello, wörld" (:content r)))
        (is (= ["Hel" "lo, wörld"] (map first chunks)))
        (is (= {:input-tokens 9 :output-tokens 4} (:usage r)))
        (is (= {:include_usage true} (:stream_options (:body (last-request base))))))
      (testing "a provider not known to take stream_options is not sent it"
        (let [{:keys [r]} (chat (assoc (lm base :openai) :provider :freellm))]
          (is (= "Hello, wörld" (:content r)))
          (is (nil? (:stream_options (:body (last-request base)))))
          (is (nil? (get-in r [:usage :input-tokens])) "and goes unpriced"))))))

(deftest a-refusal-is-the-same-error-streamed-or-not
  (with-provider
    (fn [base]
      (let [e (try (chat (lm base :anthropic :model "busy")) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= 429 (:status (ex-data e))))
        (is (= 2000 (:retry-after-ms (ex-data e))) "its Retry-After read from the streamed head")
        (is (str/includes? (ex-message e) "slow down")))
      (testing "an error event mid-stream is an error, retryable when the provider was overloaded"
        (let [e (try (chat (lm base :anthropic :model "overloaded")) nil (catch clojure.lang.ExceptionInfo e e))]
          (is (str/includes? (ex-message e) "Overloaded"))
          (is (true? (:retryable? (ex-data e)))))))))

(deftest without-stream-or-curl-the-reply-is-waited-for
  (with-provider
    (fn [base]
      (is (= "whole reply" (:content (:r (chat (lm base :anthropic :stream? false))))))
      (with-redefs [llm/curl-available? (delay false)]
        (let [{:keys [r chunks]} (chat (lm base :openai))]
          (is (= "whole reply" (:content r)) "no curl: waited for, as before")
          (is (empty? chunks)))))))

(deftest nothing-there-is-a-retryable-network-error
  (let [e (try (chat (assoc (lm "http://127.0.0.1:1" :anthropic) :base-url "http://127.0.0.1:1/v1")) nil
               (catch clojure.lang.ExceptionInfo e e))]
    (is (str/starts-with? (ex-message e) "network error: curl exit"))
    (is (true? (:retryable? (ex-data e))))))

(deftest the-key-never-reaches-curls-argv
  (is (not-any? #(str/includes? % "sk-") llm/curl-sse-args))
  (let [c (llm/curl-config "https://x/v1/messages" {"x-api-key" "a\"b\\c"} "/tmp/b.json")]
    (is (str/includes? c "header = \"x-api-key: a\\\"b\\\\c\""))
    (is (str/includes? c "data-binary = \"@/tmp/b.json\""))))

;; --- a retry after streaming (byj-ti2y) -------------------------------------------

(defmethod llm/chat* ::flaky [{:keys [calls]} _ {:keys [on-chunk]}]
  (case (swap! calls inc)
    ;; the first attempt streams half a reply, then fails as a dropped connection does
    1 (do (on-chunk "{\"reasoning\": \"First tho")
          (throw (ex-info "network error: reset" {:retryable? true})))
    (let [whole "{\"reasoning\": \"Second\", \"tool-calls\": [], \"answer\": \"done\"}"]
      (on-chunk whole)
      {:content whole :usage {:input-tokens 1 :output-tokens 1}})))

(deftest a-retried-stream-begins-again
  (testing "llm/chat says so before the attempt after one that streamed, and only then"
    (let [restarts (atom [])
          r (llm/chat {:format ::flaky :calls (atom 0) :base-delay-ms 1} msgs
                      {:on-chunk (fn [_]) :on-stream-restart #(swap! restarts conj %)})]
      (is (= "done" (:answer (json/read-str (:content r)))))
      (is (= [:retry] @restarts) "once, saying why"))
    (let [restarts (atom 0)]
      (is (thrown? clojure.lang.ExceptionInfo
                   (llm/chat {:format ::flaky :calls (atom 0) :base-delay-ms 1 :max-retries 0} msgs
                             {:on-chunk (fn [_]) :on-stream-restart (fn [_] (swap! restarts inc))})))
      (is (zero? @restarts) "no attempt follows: nothing to begin again")))
  (testing "a turn's live view drops the first attempt's fragments and labels the retry's as its own"
    (let [dir (.getCanonicalPath (doto (io/file "target/http-stream-test/turn") .mkdirs))
          events (atom [])
          r (agent/ask "hi" {:lm {:provider :flaky :format ::flaky :model "m" :calls (atom 0) :base-delay-ms 1}
                             :config {:working-dir dir :project-dir dir :max-iterations 2}
                             :on-event (fn [e d] (when (#{:agent.llm/chunk :agent.llm/stream-restarted} e)
                                                   (swap! events conj [e (select-keys d [:field :text :why])])))})]
      (is (= "done" (:answer r)))
      (is (= [[:agent.llm/chunk {:field :reasoning :text "First tho"}]
              [:agent.llm/stream-restarted {:why :retry}]
              [:agent.llm/chunk {:field :reasoning :text "Second"}]
              [:agent.llm/chunk {:field :answer :text "done"}]]
             @events)))))

(deftest a-call-no-one-shows-is-not-streamed
  ;; byj-2m9.5: the classifier's, a compaction's — no :on-chunk, no curl
  (with-provider
    (fn [base]
      (let [r (llm/chat (lm base :anthropic) msgs {})]
        (is (= "whole reply" (:content r)))
        (is (nil? (get-in (last-request base) [:body :stream])))))))
