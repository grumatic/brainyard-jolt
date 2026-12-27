;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.edn-text
  "One value of an EDN map changed in its text, the rest of the text as it was:
  a config.edn a person wrote keeps its comments and its layout (byj-1v78.85).

  A scanner of where forms begin and end, not a reader: what it cannot follow
  it answers nil for, and the caller, which reads the result back, writes the
  file whole instead."
  (:require [clojure.edn :as edn]
            [clojure.pprint :as pprint]
            [clojure.string :as str]))

(def ^:private blank #{\space \tab \newline \return \, \formfeed})
(def ^:private closers {\( \) \[ \] \{ \}})

(defn- at [s i] (when (< i (count s)) (nth s i)))

(defn- line-end [s i] (or (str/index-of s "\n" i) (count s)))

(declare form-end)

(defn- skip-blank
  "The index of the next form or closer at or after `i`."
  [s i]
  (let [c (at s i)]
    (cond (nil? c) i
          (blank c) (recur s (inc i))
          (= \; c) (recur s (line-end s i))
          (and (= \# c) (= \_ (at s (inc i)))) (recur s (form-end s (skip-blank s (+ i 2))))
          :else i)))

(defn- string-end [s i]
  (case (at s i)
    nil (throw (ex-info "unclosed string" {}))
    \" (inc i)
    \\ (recur s (+ i 2))
    (recur s (inc i))))

(defn- form-end
  "The index after the form that starts at `i`."
  [s i]
  (let [c (at s i)]
    (cond
      (nil? c) (throw (ex-info "no form" {}))
      (= \" c) (string-end s (inc i))
      (closers c) (loop [i (skip-blank s (inc i))]
                    (cond (= (closers c) (at s i)) (inc i)
                          (nil? (at s i)) (throw (ex-info "unclosed" {}))
                          :else (recur (skip-blank s (form-end s i)))))
      (#{\) \] \}} c) (throw (ex-info "a closer with no opener" {}))
      (= \# c) (if (#{\{ \"} (at s (inc i)))
                 (form-end s (inc i))
                 ;; a tag, and the form it is of
                 (form-end s (skip-blank s (form-end s (inc i)))))
      :else (loop [j (if (= \\ c) (+ i 2) (inc i))]
              (let [d (at s j)]
                (if (or (nil? d) (blank d) (closers d) (#{\) \] \} \" \;} d)) j (recur (inc j))))))))

(defn- entries
  "The map that starts at `i`: `{:entries [[k k-start v-start v-end] …] :close i}`."
  [s i]
  (when-not (= \{ (at s i)) (throw (ex-info "not a map" {})))
  (loop [i (skip-blank s (inc i)) out []]
    (if (= \} (at s i))
      {:entries out :close i}
      (let [ke (form-end s i)
            vs (skip-blank s ke)
            ve (form-end s vs)]
        (recur (skip-blank s ve) (conj out [(edn/read-string (subs s i ke)) i vs ve]))))))

(defn- column [s i] (- i (inc (or (str/last-index-of (subs s 0 i) "\n") -1))))

(defn- text-of
  "`v` printed to stand at column `col`."
  [v col]
  (str/replace (str/trim (with-out-str (pprint/pprint v)))
               "\n" (str "\n" (apply str (repeat col " ")))))

(defn- splice [s from to text] (str (subs s 0 from) text (subs s to)))

(defn- comment-end
  "Past the comment that follows `i` on its line, or `i`."
  [s i]
  (let [end (line-end s i)]
    (if (str/starts-with? (str/triml (subs s i end)) ";") end i)))

(defn- put-at [s i [k & more :as path] v]
  (let [{:keys [entries close]} (entries s i)
        [_ _ vs ve] (first (filter #(= k (first %)) entries))]
    (cond
      (and vs more (not= "nil" (subs s vs ve))) (put-at s vs more v)
      vs (splice s vs ve (text-of (if more (assoc-in {} more v) v) (column s vs)))
      :else
      (let [col (if (seq entries) (column s (second (first entries))) (inc (column s i)))
            entry (str (pr-str k) " ")
            text (str entry (text-of (if more (assoc-in {} more v) v) (+ col (count entry))))]
        (if-let [[_ _ _ ve] (peek entries)]
          (let [e (comment-end s ve)]
            (splice s e e (str "\n" (apply str (repeat col " ")) text)))
          ;; an empty map: before its closer, which a comment in it stands above
          (splice s close close (if (str/includes? (subs s i close) "\n")
                                  (str text "\n" (apply str (repeat col " ")))
                                  text)))))))

(defn- cut-at [s i [k & more]]
  (let [es (:entries (entries s i))
        [before [[_ ks vs ve]]] (split-with #(not= k (first %)) es)
        ;; the end of the entry before it, where nothing but blanks is between
        end-before (when-let [e (peek (vec before))]
                     (when (and ks (every? blank (subs s (peek e) ks))) (peek e)))]
    (cond
      (nil? ks) s
      more (cut-at s vs more)
      :else
      (let [e (comment-end s ve)
            from (- ks (column s ks))
            alone? (str/blank? (subs s from ks))
            eol (line-end s e)
            rest-blank? (str/blank? (subs s e eol))]
        (cond
          ;; the whole of its lines
          (and alone? rest-blank? (pos? from)) (splice s (dec from) eol "")
          ;; before another entry on its line, or on the next
          (and (= e ve) (not= \} (at s (skip-blank s ve))))
          (splice s ks (loop [j ve] (if (blank (at s j)) (recur (inc j)) j)) "")
          ;; the last one: the closer keeps its place, on a line of its own
          ;; where a comment stands above it
          :else (splice s (or end-before ks) e ""))))))

(defn- edited [f s path & args]
  (try (apply f s (skip-blank s 0) path args) (catch Throwable _ nil)))

(defn put
  "The text `s`, a map, with `v` at `path`, or nil where it cannot be followed."
  [s path v]
  (edited put-at s path v))

(defn cut
  "The text `s`, a map, without what is at `path` — with the comment beside it
  on its line — or nil where it cannot be followed."
  [s path]
  (edited cut-at s path))
