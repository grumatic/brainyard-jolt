;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.images-test
  "Images reach the model (byj-6xl.3): read-file shows a PNG, JPEG, GIF or
  WebP beside the turn's question rather than reading it as text; each
  provider's request carries the turn's images its own way; an event records
  an image by its length, never its bytes; and an ACP prompt's image is
  shown as read-file's is. brainyard sends no images (divergence
  `images-reach-the-model`)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.acp :as acp]
            [brainyard.agent :as agent]
            [brainyard.base64 :as base64]
            [brainyard.json :as json]
            [brainyard.llm :as llm]
            [brainyard.main]
            [brainyard.sdk :as sdk]
            [brainyard.signature :as sig]
            [brainyard.tools :as tools]
            [jolt.process :as p]))

(def ^:private png
  "A 1×1 PNG."
  (let [hex "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c4890000000d49444154789c6360f80f0000010101005d0bc5d50000000049454e44ae426082"]
    (byte-array (map (fn [[a b]] (unchecked-byte (Integer/parseInt (str a b) 16))) (partition 2 hex)))))

(def ^:private png-b64 (.encodeToString (java.util.Base64/getEncoder) png))

(defn- fresh-dir [n]
  (let [d (io/file "target/images-test" n)]
    (doseq [f (reverse (file-seq d))] (.delete f))
    (.mkdirs d)
    (.getCanonicalPath d)))

(defn- write-png [dir n]
  (with-open [o (io/output-stream (io/file dir n))] (.write o ^bytes png))
  n)

(defn- reply [m] (json/write-str (merge {:reasoning "r" :tool-calls [] :answer ""} m)))

(def ^:private img {:media-type "image/png" :data png-b64})
(def ^:private msgs [{:role "system" :content "sys"} {:role "user" :content "what is this?" :images [img]}])

;; --- read-file -------------------------------------------------------------------

(deftest read-file-shows-an-image-beside-the-question
  (let [dir (fresh-dir "read")
        _ (write-png dir "dot.png")
        st (atom {})
        ctx {:config {:working-dir dir} :st-memory st}
        r (tools/read-file {:path "dot.png"} ctx)]
    (is (= {:path "dot.png" :size (count png) :media-type "image/png"} (dissoc r :note)))
    (is (= [{:media-type "image/png" :data png-b64 :source "dot.png"}] (:turn-images @st)) "attached to the turn")
    (testing "past twice :max-turn-images, the latest :max-turn-images are kept"
      ;; byj-vo71: one let go at each read had the turn written to the cache
      ;; again at each
      (let [ctx (assoc-in ctx [:config :max-turn-images] 2)
            held (mapv (fn [n]
                         (write-png dir n)
                         (tools/read-file {:path n} ctx)
                         (mapv :source (:turn-images @st)))
                       ["a.png" "b.png" "c.png" "d.png" "e.png"])]
        (is (= [["dot.png" "a.png"] ["dot.png" "a.png" "b.png"] ["dot.png" "a.png" "b.png" "c.png"]
                ["c.png" "d.png"] ["c.png" "d.png" "e.png"]]
               held))))
    (testing "too large to show says how to make it smaller"
      (is (str/includes? (:error (tools/read-file {:path "dot.png"} (assoc-in ctx [:config :max-image-bytes] 10)))
                         "image too large to show")))
    (testing "outside a turn there is nowhere to show it"
      (is (str/includes? (:error (tools/read-file {:path "dot.png"} {:config {:working-dir dir}}))
                         "only inside a turn")))
    (testing "a missing image is a missing file"
      (is (= "file not found: none.png" (:error (tools/read-file {:path "none.png"} ctx)))))))

(deftest a-turn-sends-what-read-file-read
  (let [dir (fresh-dir "turn")
        _ (write-png dir "dot.png")
        seen (atom nil)
        lm {:provider :mock :format :mock
            :responses (atom [(reply {:tool-calls [{:tool-name "read-file" :tool-args {:path "dot.png"}}]})
                              (fn [messages] (reset! seen messages) (reply {:answer "a dot"}))])}
        events (atom [])
        r (agent/ask "what is in dot.png?" {:lm lm :config {:working-dir dir :project-dir dir :max-iterations 3}
                                            :on-event (fn [e d] (swap! events conj [e d]))})]
    (is (= "a dot" (:answer r)))
    (is (= [{:media-type "image/png" :data png-b64 :source "dot.png" :iteration 1}] (:images (second @seen)))
        "the next call's user message carries it, with the iteration that read it")
    (is (nil? (:images (first @seen))) "the system message carries none")
    (testing "the request event names it by its size, not its bytes"
      (let [[_ d] (last (filter #(= :agent.llm/request (first %)) @events))]
        (is (= [{:media-type "image/png" :chars (count png-b64)}] (:images (second (:messages d)))))))))

;; --- the providers ------------------------------------------------------------------

(deftest each-provider-carries-the-images-its-way
  (testing "Anthropic: image blocks, then the text"
    (is (= [{:type "image" :source {:type "base64" :media_type "image/png" :data png-b64}}
            {:type "text" :text "what is this?"}]
           (:content (first (:messages (llm/anthropic-body {:model "m"} msgs)))))))
  (testing "Bedrock's Anthropic models: the same blocks"
    (is (= "image" (:type (first (:content (first (:messages (llm/bedrock-body {:model "us.anthropic.claude-x"} msgs)))))))))
  (testing "Bedrock's Converse and Nova: an image block with its format"
    (doseq [model ["meta.llama3" "us.amazon.nova-pro-v1:0"]]
      (is (= [{:image {:format "png" :source {:bytes png-b64}}} {:text "what is this?"}]
             (:content (first (:messages (llm/bedrock-body {:model model} msgs))))))))
  (testing "OpenAI's format: the text, then a data: URL"
    (is (= [{:type "text" :text "what is this?"}
            {:type "image_url" :image_url {:url (str "data:image/png;base64," png-b64)}}]
           (:content (second (:messages (llm/openai-body {:model "m"} msgs)))))))
  (testing "without images, every body is as it was"
    (let [plain [{:role "system" :content "sys"} {:role "user" :content "q"}]]
      (is (= "q" (:content (first (:messages (llm/anthropic-body {:model "m"} plain))))))
      (is (= {:role "user" :content "q"} (second (:messages (llm/openai-body {:model "m"} plain))))))))

(deftest claude-p-is-sent-an-image-as-a-stream-json-message
  (let [dir (fresh-dir "cli")
        script (io/file dir "fake-claude")
        _ (spit script (str "#!/bin/bash\nprintf '%s\\n' \"$@\" > '" dir "/args'\ncat > '" dir "/stdin'\n"
                            "printf '{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"{\\\\\"reasoning\\\\\":\\\\\"r\\\\\",\\\\\"tool-calls\\\\\":[],\\\\\"answer\\\\\":\\\\\"ok\\\\\"}\"}\\n'\n"))
        _ (p/sh "chmod" "+x" (.getPath script))
        events (atom [])
        r (llm/chat {:provider :claude-code :format :claude-code :cli-command (.getAbsolutePath script) :timeout-ms 30000}
                    msgs {:on-event (fn [e d] (swap! events conj [e d]))})
        args (str/split-lines (slurp (io/file dir "args")))
        stdin (json/read-str (slurp (io/file dir "stdin")))]
    (is (str/includes? (:content r) "ok"))
    (is (some #{"--input-format"} args))
    (is (= "stream-json" (second (drop-while #(not= "--input-format" %) args))))
    (is (= "stream-json" (second (drop-while #(not= "--output-format" %) args))) "which the CLI reads only with stream-json out")
    (is (= "user" (:type stdin)))
    (is (= [{:type "image" :source {:type "base64" :media_type "image/png" :data png-b64}}
            {:type "text" :text "what is this?"}]
           (get-in stdin [:message :content])))
    (testing "the call is recorded with the image's length, not its bytes"
      (let [[_ d] (first (filter #(= :llm.cli/call (first %)) @events))]
        (is (not (str/includes? (:stdin d) png-b64)))
        (is (str/includes? (:stdin d) (str "<" (count png-b64) " base64 chars>")))))))

(deftest a-claude-calls-stdin-only-grows-within-a-turn
  ;; byj-0p58: the API reuses a prompt up to a block an earlier call ended at,
  ;; so each call of a turn begins with every block of the one before it
  (let [dir (fresh-dir "append")
        _ (write-png dir "dot.png")
        _ (spit (io/file dir "a.txt") "alpha")
        bin (fresh-dir "append-bin")
        call (fn [path] (reply {:tool-calls [{:name "read-file" :args {:path path}}]}))
        _ (doseq [[i r] (map-indexed vector [(call "a.txt") (call "dot.png") (call "a.txt") (reply {:answer "done" :goal-achieved true})])]
            (spit (io/file bin (str "out" (inc i)))
                  (str (json/write-str {:type "result" :subtype "success" :is_error false :result r}) "\n")))
        script (io/file bin "fake-claude")
        _ (spit script (str "#!/bin/bash\ncd '" bin "'\nn=$(( $(ls | grep -c '^in') + 1 ))\ncat > in$n\n"
                            "printf '%s\\n' \"$@\" > args$n\ncat out$n\n"))
        _ (p/sh "chmod" "+x" (.getPath script))
        r (agent/ask "what is there?" {:lm {:provider :claude-code :format :claude-code
                                            :cli-command (.getAbsolutePath script) :timeout-ms 30000}
                                       :config {:working-dir dir :project-dir dir :max-iterations 6}})
        sent (fn [n] (get-in (json/read-str (slurp (io/file bin (str "in" n)))) [:message :content]))
        calls (mapv sent (range 1 5))]
    (is (= "done" (:answer r)))
    (testing "every call begins with the one before it, whole"
      (doseq [[a b] (partition 2 1 calls)]
        (is (= a (vec (take (count a) b))))
        (is (< (count a) (count b)))))
    (testing "the head ends at the history's name; then a block an iteration"
      (is (str/ends-with? (:text (peek (first calls))) "question: what is there?\niterations:"))
      (is (str/starts-with? (:text (peek (second calls))) "\n{:iteration 1,")))
    (testing "an image follows the record of the iteration that read it"
      (is (= ["text" "text" "image" "text"] (map :type (take-last 4 (peek calls)))))
      (is (str/starts-with? (:text (nth (peek calls) (- (count (peek calls)) 3))) "\n{:iteration 2,")))
    (testing "the closing line is the system prompt's, the same in each call"
      (is (not-any? #(str/includes? (str (:text %)) "Respond with a JSON object containing the output fields, starting") (peek calls)))
      (is (str/includes? (slurp (io/file bin "args1")) "Respond with a JSON object containing the output fields, starting"))
      (is (= (slurp (io/file bin "args1")) (slurp (io/file bin "args4")))))))

(deftest an-image-with-no-record-of-its-own-comes-first
  ;; the prompt's own images, and one whose iteration was summarized away
  (let [sig {:inputs [[:question {} :string] [:iterations {} :any]] :outputs [[:answer {} :string]]}
        blocks (fn [images records]
                 (:blocks (sig/append-blocks sig {:question "q" :iterations "x"} {:iterations records} images)))
        kinds (fn [bs] (mapv #(or (:text %) (:source (:image %))) bs))]
    (is (= ["prompt" "gone" "question: q\niterations:" "\nr3" "three" "\nr3b"]
           (kinds (blocks [{:source "prompt"} {:source "gone" :iteration 1} {:source "three" :iteration 3}]
                          [{:iteration 3 :text "r3"} {:iteration 3 :text "r3b"}]))))
    (testing "an input that something follows is not sent so"
      (is (nil? (sig/append-blocks sig {:question "q" :iterations "x"} {:question [{:text "q"}]} []))))))

(deftest a-provider-that-takes-no-images-is-sent-the-text-and-says-so
  ;; a format with no method throws once asked, which shows it was asked
  (let [events (atom [])
        asked (try (llm/chat {:provider :x :format :no-such-format} msgs
                             {:on-event (fn [e d] (swap! events conj [e d]))})
                   (catch IllegalArgumentException _ :asked))]
    (is (= :asked asked) "the provider is still asked")
    (is (= [[:llm/images-not-sent {:provider :x :count 1}]] (filter #(= :llm/images-not-sent (first %)) @events)))))

(deftest an-event-never-holds-an-images-bytes
  (let [body (llm/anthropic-body {:model "m"} msgs)
        s (pr-str (llm/without-image-data [body (llm/openai-body {:model "m"} msgs) (llm/bedrock-body {:model "meta.x"} msgs)]))]
    (is (not (str/includes? s png-b64)))
    (is (str/includes? s "base64 chars>"))))

(deftest a-large-image-is-decoded-in-time-linear-in-its-size
  ;; jolt's own Base64 decoder is quadratic: a screenshot's 1 MB of base64 took
  ;; it 90 s, and a turn's record waited on it (byj-p2dy)
  (let [enc #(.encodeToString (java.util.Base64/getEncoder) ^bytes %)
        bytes-of (fn [n] (byte-array (map #(unchecked-byte (* 31 %)) (range n))))]
    (testing "the bytes, on either side of a piece's edge and with MIME's line breaks"
      (doseq [n [0 1 2 3 383 384 385 1000 4099]]
        (let [b (bytes-of n)
              s (enc b)]
          (is (= (vec b) (vec (base64/decode s))) (str n " bytes"))
          (is (= (vec b) (vec (base64/decode (str/join "\r\n" (map #(apply str %) (partition-all 76 s))))))
              (str n " bytes, MIME lines")))))
    (testing "500 KB of base64 in well under the seconds the JDK's decoder takes jolt"
      (let [b (bytes-of 375000)
            s (enc b)
            t0 (System/currentTimeMillis)
            out (base64/decode s)]
        (is (< (- (System/currentTimeMillis) t0) 5000))
        (is (java.util.Arrays/equals ^bytes b ^bytes out))))))

;; --- ACP --------------------------------------------------------------------------

(deftest an-acp-prompts-image-is-shown
  (is (= {:images [{:media-type "image/png" :data png-b64 :source "prompt"}]}
         (acp/prompt-images [{:type "text" :text "what is this?"} {:type "image" :mimeType "image/png" :data png-b64}])))
  (is (str/includes? (:error (acp/prompt-images [{:type "image" :mimeType "image/tiff" :data "x"}])) "image/tiff"))
  (is (str/includes? (:error (acp/prompt-images [{:type "image" :mimeType "image/png" :uri "file:///x.png"}])) "without data")))

(deftest a-prompts-images-reach-that-turn-and-no-other
  (let [dir (fresh-dir "sdk")
        seen (atom [])
        lm {:provider :mock :format :mock :model "mock"
            :responses (fn [msgs] (swap! seen conj msgs) (reply {:answer "ok" :goal-achieved true}))}
        s (sdk/open-session {:project-dir dir :lm lm :config {:builtin-agents? false :mcp-servers {}}})]
    (try
      (is (= "ok" (get-in (deref (sdk/submit! s "what is this?" {:images [img]}) 20000 ::timeout) [:result :answer])))
      (is (= [img] (mapv #(select-keys % [:media-type :data]) (:images (second (last @seen)))))
          "the turn's call carries the prompt's image")
      (deref (sdk/submit! s "and now?") 20000 ::timeout)
      (is (nil? (:images (second (last @seen)))) "the next prompt's turn does not")
      (finally (sdk/close! s)))))
