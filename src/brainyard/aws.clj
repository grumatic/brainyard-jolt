;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.aws
  "What reaching AWS without its CLI takes, for Bedrock's streamed replies
  (byj-2m9.4): the credentials the CLI resolves, a Signature Version 4 over
  a request, and the event-stream framing a streamed reply comes in.

  The aws CLI (2.25.1, measured) has no streaming Bedrock command, so a
  streamed call is made with curl; the CLI still resolves the credentials —
  a profile, SSO, a role — with `aws configure export-credentials`. curl's
  own `--aws-sigv4` cannot sign a Bedrock call: a model id holds a `:`, which
  SigV4 wants encoded twice in the canonical path (`%253A`), and curl 8.7.1
  signed it once or not at all — both 403 InvalidSignatureException,
  measured. So the signature is made here and handed to curl as headers."
  (:require [clojure.string :as str]
            [brainyard.clock :as clock]
            [brainyard.effect :as fx]
            [brainyard.json :as json]))

;; --- credentials ---------------------------------------------------------------------

(def credentials-ttl-ms
  "How long credentials the CLI exported are reused. The CLI refreshes
  credentials that expire within its own window (10–15 min) before it
  exports them, so five minutes never outlives them; and one export is
  ~0.3 s, not paid per call."
  (* 5 60 1000))

(defonce ^:private credentials-cache (atom {}))

(defn export-credentials
  "The credentials `profile` (nil: the CLI's default, AWS_PROFILE and the
  rest) resolves to, as `{:access-key-id :secret-access-key :session-token}`,
  from `aws configure export-credentials`; reused for `credentials-ttl-ms`.
  nil when the CLI cannot export them — no CLI, one older than the command,
  no credentials — for the caller to go the CLI's way instead."
  [profile]
  (let [now (System/currentTimeMillis)
        {:keys [at creds]} (get @credentials-cache profile)]
    (if (and at (< (- now at) credentials-ttl-ms))
      creds
      (let [r (try (apply fx/sh {:out :string :err :string}
                          (cond-> ["aws" "configure" "export-credentials" "--format" "process"]
                            profile (into ["--profile" profile])))
                   (catch Throwable _ nil))
            d (when (and r (zero? (:exit r))) (try (json/read-str (:out r)) (catch Throwable _ nil)))
            creds (when (and (:AccessKeyId d) (:SecretAccessKey d))
                    (cond-> {:access-key-id (:AccessKeyId d) :secret-access-key (:SecretAccessKey d)}
                      (:SessionToken d) (assoc :session-token (:SessionToken d))))]
        (when creds (swap! credentials-cache assoc profile {:at now :creds creds}))
        creds))))

(defn forget-credentials!
  "Drop what was exported for `profile`: an expired token is asked for anew."
  [profile]
  (swap! credentials-cache dissoc profile))

;; --- Signature Version 4 ----------------------------------------------------------------

(defn- hex [^bytes bs]
  (apply str (map #(let [s (Integer/toHexString (bit-and (int %) 0xff))]
                     (if (= 1 (count s)) (str "0" s) s))
                  bs)))

(defn- utf8 ^bytes [s] (.getBytes (str s) "UTF-8"))

(defn sha256-hex [^bytes bs]
  (hex (.digest (java.security.MessageDigest/getInstance "SHA-256") bs)))

(defn- hmac ^bytes [^bytes k s]
  (let [mac (javax.crypto.Mac/getInstance "HmacSHA256")]
    (.init mac (javax.crypto.spec.SecretKeySpec. k "HmacSHA256"))
    (.doFinal mac (utf8 s))))

(defn uri-encode
  "`s` percent-encoded as SigV4 asks: every byte but A–Z a–z 0–9 `-_.~`, in
  upper-case hex."
  [s]
  (apply str (map (fn [b]
                    (let [c (bit-and (int b) 0xff)]
                      (if (or (<= 65 c 90) (<= 97 c 122) (<= 48 c 57) (#{45 95 46 126} c))
                        (str (char c))
                        (str "%" (str/upper-case (let [h (Integer/toHexString c)] (if (= 1 (count h)) (str "0" h) h)))))))
                  (utf8 s))))

(defn canonical-path
  "The canonical URI of a request whose path, as sent, is `path`: each
  segment encoded once more, as every service but S3 wants it — a model id's
  `:` is sent as `%3A` and signed as `%253A`."
  [path]
  (str/join "/" (map uri-encode (str/split path #"/" -1))))

(defn amz-date
  "`20261129T092037Z`, `epoch-ms` in UTC."
  [epoch-ms]
  (let [{:keys [year month day hour minute second]} (clock/civil epoch-ms 0)
        two #(if (< % 10) (str "0" %) (str %))]
    (str year (two month) (two day) "T" (two hour) (two minute) (two second) "Z")))

(defn sign
  "The headers that sign a request — `x-amz-date`, `x-amz-security-token`
  with a session's credentials, and `authorization` — given `creds`
  (`export-credentials`), and the request: `:method`, `:host`, `:path` as
  sent, `:region`, `:service`, the `:headers` to sign besides host and the
  date, `:body` (bytes) and `:now` (epoch ms). The query string is empty: no
  Bedrock call here has one."
  [{:keys [access-key-id secret-access-key session-token]}
   {:keys [method host path region service headers ^bytes body now]}]
  (let [date-time (amz-date now)
        date (subs date-time 0 8)
        added (cond-> {"x-amz-date" date-time}
                session-token (assoc "x-amz-security-token" session-token))
        signed (into (sorted-map)
                     (map (fn [[k v]] [(str/lower-case (str/trim (name k))) (str/replace (str/trim (str v)) #"\s+" " ")]))
                     (concat headers added {"host" host}))
        signed-names (str/join ";" (keys signed))
        canonical (str/join "\n" [method (canonical-path path) ""
                                  (apply str (for [[k v] signed] (str k ":" v "\n")))
                                  signed-names
                                  (sha256-hex body)])
        scope (str date "/" region "/" service "/aws4_request")
        to-sign (str/join "\n" ["AWS4-HMAC-SHA256" date-time scope (sha256-hex (utf8 canonical))])
        k (reduce hmac (utf8 (str "AWS4" secret-access-key)) [date region service "aws4_request"])]
    (assoc added "authorization"
           (str "AWS4-HMAC-SHA256 Credential=" access-key-id "/" scope
                ", SignedHeaders=" signed-names ", Signature=" (hex (hmac k to-sign))))))

;; --- the event stream ----------------------------------------------------------------------

(defn- u32 [^bytes bs i]
  (bit-or (bit-shift-left (bit-and (int (aget bs i)) 0xff) 24)
          (bit-shift-left (bit-and (int (aget bs (+ i 1))) 0xff) 16)
          (bit-shift-left (bit-and (int (aget bs (+ i 2))) 0xff) 8)
          (bit-and (int (aget bs (+ i 3))) 0xff)))

(defn- u16 [^bytes bs i]
  (bit-or (bit-shift-left (bit-and (int (aget bs i)) 0xff) 8)
          (bit-and (int (aget bs (inc i))) 0xff)))

(defn- crc32 [^bytes bs off len]
  (let [c (java.util.zip.CRC32.)] (.update c bs (int off) (int len)) (.getValue c)))

(defn- header-values
  "An event-stream message's headers, `{name value}`: strings as strings,
  the rest — which Bedrock does not send — skipped by their size."
  [^bytes bs start end]
  (loop [i start acc {}]
    (if (>= i end)
      acc
      (let [nlen (bit-and (int (aget bs i)) 0xff)
            name (String. bs (int (inc i)) (int nlen) "UTF-8")
            t (bit-and (int (aget bs (+ i 1 nlen))) 0xff)
            v (+ i 2 nlen)]
        (case t
          (0 1) (recur v (assoc acc name (= t 0)))
          2 (recur (+ v 1) acc)
          3 (recur (+ v 2) acc)
          4 (recur (+ v 4) acc)
          (5 8) (recur (+ v 8) acc)
          9 (recur (+ v 16) acc)
          (6 7) (let [len (u16 bs v)]
                  (recur (+ v 2 len) (cond-> acc (= t 7) (assoc name (String. bs (int (+ v 2)) (int len) "UTF-8")))))
          (throw (ex-info (str "event stream: unknown header type " t) {})))))))

(defn event-stream-decoder
  "A stateful `(fn [bytes])` fed a body in `application/vnd.amazon.eventstream`
  as it arrives, calling `on-message` with each whole message,
  `{:headers {name value} :payload bytes}`. A message is a prelude (its
  length, its headers' length, the prelude's CRC32), the headers, the
  payload and the message's CRC32 (AWS's eventstream framing); one whose
  CRC does not match throws."
  [on-message]
  (let [buf (java.io.ByteArrayOutputStream.)]
    (fn [^bytes chunk]
      (.write buf chunk 0 (alength chunk))
      (loop []
        (let [bs (.toByteArray buf)
              n (alength bs)]
          (when (>= n 12)
            (let [total (u32 bs 0)
                  hlen (u32 bs 4)]
              (when (not= (u32 bs 8) (crc32 bs 0 8))
                (throw (ex-info "event stream: the prelude's CRC does not match" {})))
              (when (>= n total)
                (when (not= (u32 bs (- total 4)) (crc32 bs 0 (- total 4)))
                  (throw (ex-info "event stream: the message's CRC does not match" {})))
                (let [headers (header-values bs 12 (+ 12 hlen))
                      plen (- total hlen 16)
                      payload (byte-array plen)]
                  (System/arraycopy bs (+ 12 hlen) payload 0 plen)
                  (.reset buf)
                  (.write buf bs (int total) (int (- n total)))
                  (on-message {:headers headers :payload payload})
                  (recur))))))))))

(defn event-stream-message
  "One message in the framing `event-stream-decoder` reads: string headers,
  `payload` bytes — what a test serves."
  ^bytes [headers ^bytes payload]
  (let [hs (java.io.ByteArrayOutputStream.)
        _ (doseq [[k v] headers]
            (let [kb (utf8 k) vb (utf8 v)]
              (.write hs (count kb))
              (.write hs kb 0 (alength kb))
              (.write hs 7)
              (.write hs (bit-and (bit-shift-right (alength vb) 8) 0xff))
              (.write hs (bit-and (alength vb) 0xff))
              (.write hs vb 0 (alength vb))))
        hb (.toByteArray hs)
        total (+ 16 (alength hb) (alength payload))
        out (java.io.ByteArrayOutputStream.)
        be (fn [n] (doseq [s [24 16 8 0]] (.write out (bit-and (bit-shift-right n s) 0xff))))]
    (be total)
    (be (alength hb))
    (be (crc32 (.toByteArray out) 0 8))
    (.write out hb 0 (alength hb))
    (.write out payload 0 (alength payload))
    (be (crc32 (.toByteArray out) 0 (- total 4)))
    (.toByteArray out)))
