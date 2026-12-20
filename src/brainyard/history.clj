;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.history
  "What a finished turn leaves behind, and how it is shown to the next one —
  brainyard's `previous-turns/append-turn` and coact `format-previous-turns`.

  Two callers share it, which is why it is its own namespace: a session's turns
  (RFC-004) and a subagent instance's own turns (RFC-018). They are the same
  thing at different scopes — a question, an answer, and how the answer was
  reached — and rendering them differently would mean a model reading two
  formats for one idea.

  Recent turns keep their last tool calls; older ones keep only Q and A."
  (:require [clojure.string :as str]
            [brainyard.tool-words :as tool-words]))

(defn clip [s n]
  (let [s (str s)] (if (> (count s) n) (str (subs s 0 n) "…") s)))

(defn turn-summary
  "What a finished turn contributes to history."
  [{:keys [question answer trajectory-iterations terminated-by asked-by]}]
  (cond-> {:question question
           :answer answer
           :terminated-by terminated-by
           :tool-trail (vec (for [{:keys [tool-results]} trajectory-iterations
                                  {:keys [tool-name tool-args]} tool-results]
                              (str tool-name " " (pr-str tool-args))))}
    ;; who started it, when not the person (byj-2sk7)
    asked-by (assoc :asked-by asked-by)))

(defn- clip-answer
  "`answer` cut at `n`, saying where the rest is when a tool can read it: a
  session's turn, by its number, through memory$history (byj-9lir). Cut with
  nothing said, a model took the cut for the whole, or guessed at the rest."
  [answer n turn note?]
  (let [a (str answer)]
    (if (and note? turn (> (count a) n))
      (str (subs a 0 n) (tool-words/says "history/answer-cut" {:turn turn :chars n :total (count a)}))
      (clip a n))))

(defn format-previous-turns
  "The history-context block, after brainyard's coact format-previous-turns.

  A turn's answer is cut by how far back it is: the newest, when it is a
  full-depth one, goes whole; the other full-depth turns at
  `:full-answer-chars`; older ones at `:max-answer-chars`. brainyard cuts every
  answer at 1000, the newest too, and the next turn is mostly a reply to the
  newest's last lines — the options it closed on: \"2번\" was read as a guess
  when those lines had been cut (byj-koqx, divergence
  `the-newest-answer-reaches-the-next-turn-whole`).

  An entry is shown by its session turn, `:turn`, where it has one, so
  `[Turn 30]` is what the person calls turn 30; one with none (an agent
  instance's own turns, a parent trail) by its place in the block. A session
  turn's answer cut short says how to read it whole (`clip-answer`), unless
  `:answer-cut-note?` is false: for a reader that has no tools."
  [turns {:keys [full-depth max-question-chars max-answer-chars full-answer-chars answer-cut-note?]
          :or {full-depth 3 max-question-chars 500 max-answer-chars 1000 full-answer-chars 4000
               answer-cut-note? true}}]
  (when (seq turns)
    (let [n (count turns)]
      (str/join
       "\n\n"
       (map-indexed
        (fn [i {:keys [question answer tool-trail terminated-by turn]}]
          (let [full? (>= i (- n full-depth))
                cap (cond (not full?) max-answer-chars
                          (= i (dec n)) nil
                          :else (max max-answer-chars full-answer-chars))]
            (cond-> (str "[Turn " (or turn (inc i)) (if full? " · full" " · summary") "]"
                         "\n  Q: " (clip question max-question-chars))
              ;; a compacted summary is the history it replaced, written to
              ;; fit: clipping it like an answer cut it on every later prompt
              ;; (byj-gly.232)
              (not (str/blank? answer)) (str "\n  A: " (if (or (= :compacted terminated-by) (nil? cap))
                                                         answer
                                                         (clip-answer answer cap turn answer-cut-note?)))
              (and full? (seq tool-trail))
              (str "\n  tools: " (str/join "; " (map #(clip % 200) (take-last 5 tool-trail)))))))
        turns)))))

(defn parent-trail
  "The caller's last turns, as the block a subagent reads — brainyard's
  `## Parent Trail` section of `coact-user-context`.

  Rendered by the same formatter as a turn's own history, which is brainyard's
  choice and the right one: a child that has learned to read `[Turn n]` should
  not have to learn a second shape for the same thing. The turns are numbered
  from 1 WITHIN the trail rather than by the caller's real numbers — telling a
  child it is looking at turns 7 to 9 invites it to ask about turn 6, which it
  cannot see."
  [turns config]
  (when (seq turns)
    (str "## Parent Trail (last " (count turns) " turns from caller)\n"
         (format-previous-turns (map #(dissoc % :turn) turns) config))))

(defn append
  "Add a finished turn to `turns`, keeping at most `max-previous-turns`."
  [turns turn config]
  (vec (take-last (:max-previous-turns config 100) (conj (vec turns) (turn-summary turn)))))
