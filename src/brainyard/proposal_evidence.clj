;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.proposal-evidence
  "What a staged proposal argues with, by its SHA-256 as it was staged, so
  that what a person accepts is the evidence that staged it (byj-60wn.2,
  byj-60wn.5). The evidence is what a machine made: an evaluation's report,
  a score, a rationale, a proof. The draft a person may edit before
  accepting — a skill's `SKILL.md`, a tool's body, a program's params, a
  setting's value — is not evidence: each kind checks it again at accept.

  A file is hashed by its text; a field of a proposal's record by its value,
  printed with every map's keys in order, so a record written again in
  another order is the same evidence."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn sha256-hex
  "The SHA-256 of string `s`, as 64 hex characters."
  [s]
  (let [d (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes (str s) "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) d))))

(defn file-hash
  "The SHA-256 of file `f`'s text, or nil when it is not there."
  [f]
  (when (.isFile (io/file f))
    (sha256-hex (slurp f))))

(defn- by-print [a b] (compare (pr-str a) (pr-str b)))

(defn- canonical [x]
  (cond (map? x) (into (sorted-map-by by-print) (for [[k v] x] [(canonical k) (canonical v)]))
        (set? x) (vec (sort-by pr-str (map canonical x)))
        (sequential? x) (mapv canonical x)
        :else x))

(defn value-hash
  "The SHA-256 of value `v` as printed with its maps' keys in order, or nil
  for nil."
  [v]
  (when (some? v)
    (sha256-hex (pr-str (canonical v)))))

(defn file-hashes
  "`{k sha}` for each `[k file-name]` of `files` in directory `dir`, nil for
  one that is not there."
  [dir files]
  (into {} (for [[k n] files] [k (file-hash (io/file dir n))])))

(defn value-hashes
  "`{k sha}` for each key `ks` of record `m`, nil for one it lacks."
  [m ks]
  (into {} (for [k ks] [k (value-hash (get m k))])))

(defn problems
  "Why the evidence hashed `now` is not what was recorded `then`, as
  `[string]`, or nil: a part changed, gone or added since, each named by
  `(name-of k)`; or, when `then` is no map, that `where` records no hashes —
  staged before byj kept them, or not by byj. A part is compared over the
  keys of both."
  [then now name-of where]
  (if-not (map? then)
    [(str where " records no hashes of its evidence: it was staged before byj kept them, or not by byj")]
    (seq (for [k (sort-by pr-str (distinct (concat (keys then) (keys now))))
               :let [a (get then k) b (get now k)]
               :when (not= a b)]
           (str (name-of k) (cond (nil? b) " is gone" (nil? a) " was added" :else " has changed")
                " since it was staged")))))

(defn record-problems
  "`problems` for an edn record whose own `:staged-hashes` hash each of its
  other fields (a skill's or a tool's `proposal.edn`), named as `file`'s."
  [record file]
  (let [fields (remove #{:staged-hashes} (keys record))]
    (problems (:staged-hashes record) (value-hashes record fields)
              #(str file "'s " %) file)))

(defn with-record-hashes
  "Record `m` with `:staged-hashes` of each of its fields, as it reads back
  from edn, so what is hashed is what a later read sees."
  [m]
  (let [m (dissoc m :staged-hashes)
        back (edn/read-string (pr-str m))]
    (assoc m :staged-hashes (value-hashes back (keys back)))))

(defn restage
  "The words an accept refused for moved evidence ends with."
  [what]
  (str " — its evidence is what a person accepts; reject it and " what " again"))

(defn joined [ps] (str/join "; " ps))
