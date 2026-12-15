;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.clipboard-test
  "Copying to the user's clipboard — brainyard's clipboard.clj, ported."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.clipboard :as clipboard]))

(deftest osc52-carries-utf8-as-base64
  (is (= "\u001b]52;c;aMOpIPCfmIA=\u0007" (clipboard/osc52 "hé 😀")))
  (testing "the source limit is whole base64 groups inside xterm's 74994"
    (is (<= (* 4 (/ clipboard/osc52-max-source-bytes 3)) 74994))))

(deftest a-copy-that-cannot-happen-says-why
  (is (= {:ok? false :via nil :bytes 0 :verified? false :detail "nothing to copy"} (clipboard/copy! "  ")))
  (let [big (apply str (repeat (inc clipboard/osc52-max-source-bytes) "x"))
        piped (atom [])]
    (with-redefs [clipboard/tmux? (constantly false)
                  clipboard/remote? (constantly false)
                  clipboard/native-argv (constantly ["pbcopy"])
                  clipboard/pipe! (fn [argv _] (swap! piped conj argv) true)]
      (testing "the size limit is OSC 52's: a native copy takes any size (byj-gly.213)"
        (is (= {:ok? true :via :pbcopy :bytes (count big) :verified? true} (clipboard/copy! big)))))
    (with-redefs [clipboard/tmux? (constantly false)
                  clipboard/remote? (constantly true)]
      (let [r (clipboard/copy! big)]
        (is (false? (:ok? r)))
        (is (str/starts-with? (:detail r) "too large for the terminal's clipboard"))))
    (testing "a tmux without -w fills its own buffer, and does not say copied"
      (with-redefs [clipboard/tmux? (constantly true)
                    clipboard/pipe! (fn [argv _] (not (some #{"-w"} argv)))]
        (let [r (clipboard/copy! "hi")]
          (is (= :tmux-buffer (:via r)))
          (is (false? (:verified? r)))
          (is (not (str/starts-with? (clipboard/describe r) "copied"))))))))

(deftest describe-says-copied-only-when-it-knows
  (is (= "copied 5 bytes · pbcopy" (clipboard/describe {:ok? true :via :pbcopy :bytes 5 :verified? true})))
  (is (= "sent 5 bytes to the terminal's clipboard · osc52"
         (clipboard/describe {:ok? true :via :osc52 :bytes 5 :verified? false})))
  (is (= "not copied: nothing to copy" (clipboard/describe {:ok? false :detail "nothing to copy"}))))

(deftest a-pasted-path-to-an-image-file-is-that-image
  (let [dir (doto (java.io.File/createTempFile "byj clip" "") (.delete) (.mkdirs))
        f (java.io.File. dir "화면 1.png")
        txt (java.io.File. dir "notes.txt")
        png (.decode (java.util.Base64/getDecoder) "iVBORw0KGgoAAAANSUhEUg==")]
    (try
      (with-open [o (clojure.java.io/output-stream f)] (.write o png))
      (spit txt "not an image")
      (testing "as terminals paste a dropped file: escaped, quoted, or a file:// URL"
        (doseq [pasted [(str/replace (str f) " " "\\ ")
                        (str "'" f "'")
                        (str "\"" f "\"  ")
                        (str "file://" (str/replace (str/replace (str f) " " "%20") "화면" "%ED%99%94%EB%A9%B4"))]]
          (is (= (str f) (str (clipboard/pasted-image-path pasted))) pasted)))
      (testing "and nothing else is"
        (is (nil? (clipboard/pasted-image-path (str txt))) "not an image's extension")
        (is (nil? (clipboard/pasted-image-path (str dir "/gone.png"))) "not there")
        (is (nil? (clipboard/pasted-image-path "화면 1.png")) "not absolute")
        (is (nil? (clipboard/pasted-image-path (str f "\n" f))) "more than one line"))
      (testing "the file read is the image, its type from its bytes"
        (is (= {:media-type "image/png" :bytes 16 :data "iVBORw0KGgoAAAANSUhEUg=="}
               (clipboard/read-image-file f))))
      (testing "a file named as an image that is not one is no image"
        (spit f "plain text")
        (is (= {:none? true} (clipboard/read-image-file f))))
      (finally (doseq [x [f txt dir]] (.delete x))))))

(deftest an-images-type-is-read-from-its-first-bytes
  (let [b64 #(.decode (java.util.Base64/getDecoder) %)]
    (is (= "image/png" (clipboard/image-media-type (b64 "iVBORw0KGgo="))))
    (is (= "image/jpeg" (clipboard/image-media-type (b64 "/9j/4AAQ"))))
    (is (= "image/gif" (clipboard/image-media-type (.getBytes "GIF89a" "UTF-8"))))
    (is (= "image/webp" (clipboard/image-media-type (.getBytes "RIFF0000WEBPVP8 " "UTF-8"))))
    (is (nil? (clipboard/image-media-type (.getBytes "%PDF-1.4" "UTF-8"))))
    (is (nil? (clipboard/image-media-type (byte-array 0))))))
