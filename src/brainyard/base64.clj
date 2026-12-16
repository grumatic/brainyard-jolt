;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.base64
  "Base64 decoded in time linear in its length (byj-p2dy).

  jolt's `java.util.Base64` decoder takes time quadratic in its input: under
  jolt 0.8.34, 100 KB of base64 took 1.2 s and the 987 KB of a 740 KB
  screenshot 90 s, while encoding the same bytes took 27 ms. A turn whose
  prompt held that screenshot ended 93 s after its answer, its record waiting
  on `trajectory/keep-images!`. Decoding a few hundred characters at a time
  keeps each call short: the same image in under 0.2 s, its bytes the same.
  Use this, not the JDK's decoder, for anything that can be large."
  (:require [clojure.string :as str]))

(def ^:private chunk-chars
  "The characters decoded at once: a multiple of 4, so each piece is whole
  base64 (padding only at the end), and short enough that jolt's decoder
  stays fast on it."
  512)

(defn decode
  "The bytes base64 `s` holds, line breaks and other whitespace in it
  ignored (MIME's 76-character lines). Throws as the JDK's decoder does on
  what is not base64."
  ^bytes [s]
  (let [s (str/replace (str s) #"\s+" "")
        d (java.util.Base64/getDecoder)
        out (java.io.ByteArrayOutputStream.)
        len (count s)]
    (loop [at 0]
      (when (< at len)
        (let [end (min len (+ at chunk-chars))
              b (.decode d ^String (subs s at end))]
          (.write out ^bytes b 0 (alength ^bytes b))
          (recur end))))
    (.toByteArray out)))
