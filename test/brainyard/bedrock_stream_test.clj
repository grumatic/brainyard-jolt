;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.bedrock-stream-test
  "Bedrock's replies streamed (byj-2m9.4): a call signed here with SigV4 and
  made through curl, its event stream read as bytes as it arrives, against a
  Bedrock of the test's own on 127.0.0.1 (`test/fixtures/web/bedrock.py`),
  which checks every signature with its own implementation — no test
  reaches AWS or a model."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.aws :as aws]
            [brainyard.effect :as fx]
            [brainyard.json :as json]
            [brainyard.llm :as llm]
            [jolt.http-client :as http]
            [jolt.process :as p]))

(def ^:private secret "test-secret/with+symbols")

(def ^:private creds {:access-key-id "AKIDTEST" :secret-access-key secret :session-token "session-token-test"})

(defn- with-bedrock
  "Start the fixture Bedrock, run `(f base-url)` with the test's credentials
  exported, always stop it."
  [f]
  (let [port-file (io/file "target/bedrock-stream-test" (str (random-uuid) ".port"))
        _ (io/make-parents port-file)
        proc (fx/start {:out :inherit :err :inherit} "python3" "test/fixtures/web/bedrock.py" (str port-file) secret)]
    (try
      (let [port (loop [i 0]
                   (let [s (when (.exists port-file) (str/trim (slurp port-file)))]
                     (cond (not (str/blank? s)) s
                           (> i 600) (throw (ex-info "the fixture Bedrock did not start" {}))
                           :else (do (Thread/sleep 50) (recur (inc i))))))]
        (with-redefs [aws/export-credentials (fn [_] creds)]
          (f (str "http://127.0.0.1:" port))))
      (finally (try (p/destroy-tree proc) (catch Throwable _ nil))
               (.delete port-file)))))

(defn- last-request [base] (json/read-str (:body (http/get (str base "/last")))))

(def ^:private msgs [{:role "system" :content "sys"} {:role "user" :content "hi"}])

(defn- lm [base model & {:as more}]
  (merge {:provider :bedrock :format :bedrock :base-url base :region "us-east-1" :model model
          :stream? true :timeout-ms 30000 :max-retries 0}
         more))

(defn- chat [lm]
  (let [chunks (atom []) events (atom []) t0 (System/currentTimeMillis)
        r (llm/chat lm msgs {:on-chunk #(swap! chunks conj [% (- (System/currentTimeMillis) t0)])
                             :on-event (fn [e d] (swap! events conj [e d]))})]
    {:r r :chunks @chunks :events @events}))

(deftest sigv4-is-signed-as-aws-signs-it
  (testing "AWS's own test suite, get-vanilla"
    (is (= (str "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/service/aws4_request, "
                "SignedHeaders=host;x-amz-date, Signature=5fa00fa31553b73ebf1942676e86291e8372ff2a2260956d9b8aae1d763fbf31")
           (get (aws/sign {:access-key-id "AKIDEXAMPLE" :secret-access-key "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"}
                          {:method "GET" :host "example.amazonaws.com" :path "/" :region "us-east-1" :service "service"
                           :headers {} :body (byte-array 0) :now 1440938160000})
                "authorization"))))
  (testing "a model id's colon, sent once encoded, is signed twice encoded — what curl's --aws-sigv4 got wrong"
    (is (= "/model/us.anthropic.claude-haiku-4-5-20251001-v1%253A0/invoke-with-response-stream"
           (aws/canonical-path (str "/model/" (aws/uri-encode "us.anthropic.claude-haiku-4-5-20251001-v1:0")
                                    "/invoke-with-response-stream"))))))

(deftest the-event-stream-is-read-whatever-its-pieces
  (let [m1 (aws/event-stream-message {":event-type" "chunk" ":message-type" "event"} (.getBytes "{\"a\":1}" "UTF-8"))
        m2 (aws/event-stream-message {":event-type" "metadata"} (.getBytes "wörld" "UTF-8"))
        whole (byte-array (concat m1 m2))]
    (doseq [size [1 5 13 (alength whole)]]
      (let [got (atom []) d (aws/event-stream-decoder #(swap! got conj [(:headers %) (String. ^bytes (:payload %) "UTF-8")]))]
        (doseq [piece (partition-all size whole)] (d (byte-array piece)))
        (is (= [[{":event-type" "chunk" ":message-type" "event"} "{\"a\":1}"] [{":event-type" "metadata"} "wörld"]] @got)
            (str "fed " size " bytes at a time"))))
    (testing "a corrupted message is refused, not misread"
      (let [bad (aclone ^bytes m1)]
        (aset-byte bad 20 (unchecked-byte (inc (aget bad 20))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"CRC" ((aws/event-stream-decoder identity) bad)))))))

(deftest an-anthropic-models-reply-streams-from-bedrock
  (with-bedrock
    (fn [base]
      (let [{:keys [r chunks events]} (chat (lm base "us.anthropic.claude-x-v1:0"))
            req (last-request base)]
        (is (= "Hello, wörld" (:content r)) "the reply whole, UTF-8 intact")
        (is (= ["Hel" "lo, wörld"] (map first chunks)))
        (is (> (- (second (second chunks)) (second (first chunks))) 300) "the second after the pause, not batched with the first")
        (is (= {:input-tokens 10 :output-tokens 4 :cache {:read-tokens 7 :write-tokens 0}} (:usage r)))
        (testing "the request: invoke-with-response-stream, the native body, signed — the fixture checked the signature"
          (is (= "/model/us.anthropic.claude-x-v1%3A0/invoke-with-response-stream" (:path req)))
          (is (= "bedrock-2023-05-31" (get-in req [:body :anthropic_version])))
          (is (str/starts-with? (get-in req [:headers :authorization]) "AWS4-HMAC-SHA256 Credential=AKIDTEST/"))
          (is (= "session-token-test" (get-in req [:headers :x-amz-security-token]))))
        (testing "the wire event: credentials redacted"
          (let [[_ q] (first (filter #(= :llm.wire/request (first %)) events))]
            (is (true? (:stream q)))
            (is (= "[redacted]" (get-in q [:headers "authorization"])))
            (is (= "[redacted]" (get-in q [:headers "x-amz-security-token"])))
            (is (not (str/includes? (pr-str events) secret)))))))))

(deftest nova-and-converse-stream-too
  (with-bedrock
    (fn [base]
      (testing "Nova: invoke-with-response-stream, its chunks Converse-shaped"
        (let [{:keys [r chunks]} (chat (lm base "us.amazon.nova-micro-v1:0"))]
          (is (= "Hello, wörld" (:content r)))
          (is (= ["Hel" "lo, wörld"] (map first chunks)))
          (is (= {:input-tokens 9 :output-tokens 4 :cache {:read-tokens 6 :write-tokens 0}} (:usage r)))))
      (testing "the rest: converse-stream, the model in the path and not the body"
        (let [{:keys [r chunks]} (chat (lm base "openai.gpt-oss-20b-1:0"))
              req (last-request base)]
          (is (= "Hello, wörld" (:content r)))
          (is (= ["Hel" "lo, wörld"] (map first chunks)))
          (is (= {:input-tokens 9 :output-tokens 4} (:usage r)))
          (is (= "/model/openai.gpt-oss-20b-1%3A0/converse-stream" (:path req)))
          (is (nil? (get-in req [:body :modelId]))))))))

(deftest a-refusal-is-an-error-streamed-or-not
  (with-bedrock
    (fn [base]
      (let [e (try (chat (lm base "us.anthropic.busy-v1:0")) nil (catch clojure.lang.ExceptionInfo e e))]
        (is (= 429 (:status (ex-data e))))
        (is (true? (:retryable? (ex-data e))))
        (is (str/includes? (ex-message e) "Too many requests")))
      (testing "an exception mid-stream is an error, retryable when throttled"
        (let [e (try (chat (lm base "us.anthropic.throttled-v1:0")) nil (catch clojure.lang.ExceptionInfo e e))]
          (is (str/includes? (ex-message e) "throttlingException"))
          (is (true? (:retryable? (ex-data e))))))
      (testing "a signature Bedrock does not accept is its 403"
        (with-redefs [aws/export-credentials (fn [_] (assoc creds :secret-access-key "wrong"))]
          (let [e (try (chat (lm base "us.anthropic.claude-x-v1:0")) nil (catch clojure.lang.ExceptionInfo e e))]
            (is (= 403 (:status (ex-data e))))
            (is (false? (:retryable? (ex-data e))))))))))

(deftest without-credentials-to-export-the-cli-is-asked
  (let [asked (atom nil)]
    (with-redefs [aws/export-credentials (fn [_] nil)
                  llm/bedrock-args (fn [& args]
                                     (reset! asked args)
                                     ["sh" "-c" "printf '%s' '{\"output\":{\"message\":{\"content\":[{\"text\":\"by the CLI\"}]}},\"usage\":{\"inputTokens\":1,\"outputTokens\":1,\"totalTokens\":2}}'"])]
      (is (= "by the CLI" (:content (:r (chat (lm "http://127.0.0.1:1" "openai.gpt-oss-20b-1:0"))))))
      (is (some? @asked)))))

(deftest the-secret-never-reaches-curls-argv
  (let [h (aws/sign creds {:method "POST" :host "h" :path "/model/m/converse-stream" :region "us-east-1"
                           :service "bedrock" :headers {} :body (byte-array 0) :now 0})]
    (is (not (str/includes? (pr-str h) secret)) "the signature is derived from the secret, which it does not hold")
    (is (not-any? #(str/includes? % secret) llm/curl-sse-args))))
