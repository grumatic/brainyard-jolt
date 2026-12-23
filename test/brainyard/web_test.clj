;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.web-test
  "fetch-url and web-search, brainyard's (byj-6xl.1, byj-6xl.2), against a
  web server of the test's own on 127.0.0.1 (`test/fixtures/web/serve.py`):
  no test reaches the network."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.effect :as fx]
            [brainyard.env-files :as env-files]
            [brainyard.sandbox :as sandbox]
            [brainyard.tools :as tools]
            [brainyard.web :as web]
            [jolt.process :as p]))

(defn- with-server
  "Start the fixture server, run `(f base-url)`, always stop it."
  [f]
  (let [port-file (io/file "target/web-test" (str (random-uuid) ".port"))
        _ (io/make-parents port-file)
        proc (fx/start {:out :inherit :err :inherit} "python3" "test/fixtures/web/serve.py" (str port-file))]
    (try
      (let [port (loop [i 0]
                   (let [s (when (.exists port-file) (str/trim (slurp port-file)))]
                     (cond (not (str/blank? s)) s
                           (> i 600) (throw (ex-info "the fixture server did not start" {}))
                           :else (do (Thread/sleep 50) (recur (inc i))))))]
        (f (str "http://127.0.0.1:" port)))
      (finally (try (p/destroy-tree proc) (catch Throwable _ nil))
               (.delete port-file)))))

(defn- tool [n] (first (filter #(= n (:name %)) tools/builtin-tools)))

(deftest both-are-built-in-and-reach-the-network
  (doseq [n ["fetch-url" "web-search"]]
    (is (= #{:network} (:effects (tool n))) (str n " carries :network, which the effect rules reach"))))

(deftest a-page-is-fetched-as-text
  (with-server
    (fn [base]
      (testing "the body as text, its type, its size"
        (let [r (tools/call-tool (tool "fetch-url") {:url (str base "/page")} {})]
          (is (= 200 (:status r)))
          (is (str/includes? (:body r) "héllo, wörld") "UTF-8 decoded")
          (is (str/starts-with? (:content-type r) "text/html"))
          (is (= (count (:body r)) (:size r)))
          (is (false? (:truncated r)))))
      (testing "a redirect is followed"
        (is (str/includes? (:body (web/fetch-url (str base "/moved"))) "héllo")))
      (testing "at most :max-chars, and it says so"
        (let [r (web/fetch-url (str base "/long") :max-chars 100)]
          (is (= 100 (:size r) (count (:body r))))
          (is (true? (:truncated r)))))
      (testing "an error status is a result, with its body, as brainyard's"
        (let [r (web/fetch-url (str base "/missing"))]
          (is (= 404 (:status r)))
          (is (= "nope" (:body r))))))))

(deftest what-cannot-be-fetched-is-an-error-not-a-throw
  (is (str/includes? (:error (web/fetch-url "file:///etc/passwd")) "only http and https")
      "a file: URL would read past the path gate")
  (is (str/starts-with? (:error (web/fetch-url "http://127.0.0.1:1/x" :timeout 2000)) "fetch-url failed:")))

(deftest a-search-asks-tavily-with-the-persons-key
  (with-server
    (fn [base]
      (let [endpoint (str base "/search")]
        (testing "brainyard's request and its answer's shape"
          (let [r (web/web-search* {:query "jolt" :max-results 2} "k" endpoint)]
            (is (= "jolt" (:query r)))
            (is (= "an answer" (:answer r)) "include-answer defaults on")
            (is (= ["T0" "T1"] (map :title (:results r))))
            (is (= 1.0 (:score (first (:results r)))) "a whole score is a double, as the schema says")))
        (testing "include-answer off"
          (is (nil? (:answer (web/web-search* {:query "jolt" :include-answer false} "k" endpoint)))))
        (testing "a refused key says what Tavily said"
          (is (str/includes? (:error (web/web-search* {:query "jolt"} "wrong" endpoint)) "HTTP 401")))))))

(deftest no-key-says-how-to-give-one
  (is (= "TAVILY_API_KEY not set (in the environment, a .env or a .secrets.env)"
         (:error (web/web-search* {:query "x"} nil web/tavily-endpoint))))
  (is (= web/no-key (:error (web/web-search* {:query "x"} "" web/tavily-endpoint)))))

(deftest the-key-is-read-from-the-runs-env-files-a-sessions-secret-too
  (let [own (System/getenv "TAVILY_API_KEY")
        box (atom {:snapshot {:values {} :secrets {"TAVILY_API_KEY" "from-a-secret"}}})]
    (is (= (or own "from-a-secret") (web/api-key {:env-fn (env-files/env-fn box)}))
        "a .secrets.env's key reaches web-search, as a provider's does (byj-qvh8)")
    (is (= (or own "from-a-dotenv")
           (web/api-key {:env-fn (env-files/env-fn (atom {:snapshot {:values {"TAVILY_API_KEY" "from-a-dotenv"} :secrets {}}}))})))
    (is (= own (web/api-key {})) "a run with no env files: the process's own")
    (when-not own
      (is (= web/no-key (:error (web/web-search-tool {:query "x"} {:env-fn (env-files/env-fn (atom {:snapshot {}}))})))))))

(deftest a-run-denied-the-network-is-told-at-once
  (with-redefs [sandbox/network-denied? (constantly true)]
    (is (str/includes? (:error (web/fetch-url "http://127.0.0.1:9/")) "--sandbox-no-network"))
    (is (str/includes? (:error (web/tavily-search "q" :api-key "k" :endpoint "http://127.0.0.1:9/")) "--sandbox-no-network"))))
