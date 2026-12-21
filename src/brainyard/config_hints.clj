;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.config-hints
  "Config suggestions, the counting half (byj-kre5.1, epic byj-kre5): what a
  session's own trajectory records show a setting would have spared it,
  counted at no model cost. brainyard suggests no settings; this is the
  port's own.

  Four signals, each pointing at one setting:

  - `:unbound-tool` — the model called a tool that a disabled `*-tools?`
    setting leaves unregistered (`claude$open` while `:claude-tools?` is off).
    The call never ran; the record keeps only the loop's notice naming it
    (`prompts/loop-notices.edn`'s `:unbound-tool`).
  - `:cut-result` — a model's call whose result was longer than
    `:max-output-chars`, which the prompt showed cut around a pointer to the
    whole (RFC-014 tier 0).
  - `:repeated-procedure` — turns that answered by one procedure shape of two
    or more tools, while `:enable-skill-distillation` is off.
  - `:repeated-body` — `tool$run` bodies of one shape
    (`tool-distill/body-shape`) in turns that answered, while
    `:enable-tool-distillation` is off.

  Which setting a signal points at, and how often it must be seen, is data:
  `resources/brainyard/config-hints.edn`, which a project overlays. WHEN the
  signals are counted, and whether a model then drafts a proposal, is the
  session tree's (byj-kre5.3); this namespace only counts."
  (:require [clojure.string :as str]
            [brainyard.config :as config]
            [brainyard.tool-distill :as tool-distill]
            [brainyard.trajectory :as trajectory]
            [brainyard.words :as words]))

(def path "config-hints.edn")

(defn hints
  "`config-hints.edn`: the bundled map, with the project's overlay merged on
  key by key."
  ([] (words/edn-map path))
  ([project-dir] (if project-dir (words/edn-map path project-dir) (words/edn-map path))))

(defn- model-calls
  "A record's calls the model made, not its tree's (`trajectory/model-call?`)."
  [record]
  (for [it (:iterations record), c (:tools it) :when (trajectory/model-call? c)] c))

(defn- answered [records] (filter :success records))

(defn- evidence
  "At most five distinct examples, each clipped: what a proposal shows a person."
  [xs]
  (vec (take 5 (distinct (map #(let [s (str %)] (if (> (count s) 200) (str (subs s 0 200) "…") s)) xs)))))

;; --- tools a setting leaves unregistered -------------------------------------------

(defn unbound-calls
  "Every tool name the loop's notices say was called and not bound, as
  `{:tool :turn}`."
  [records {:keys [unbound-notice]}]
  (let [re (re-pattern unbound-notice)]
    (for [r records, it (:iterations r)
          line (str/split-lines (str (:notices it)))
          :let [m (re-find re line)]
          :when m
          t (str/split (second m) #",")
          :let [t (str/trim t)]
          :when (not (str/blank? t))]
      {:tool t :turn (:turn r)})))

(defn setting-of
  "The setting that registers `tool`, by its prefix in `tool-families`, or nil."
  [tool-families tool]
  (some (fn [[prefix k]] (when (str/starts-with? tool prefix) k)) tool-families))

(defn- unbound-candidates [config records hints]
  (let [n (get-in hints [:signals :unbound-tool :at-least] 2)]
    (for [[k calls] (group-by #(setting-of (:tool-families hints) (:tool %)) (unbound-calls records hints))
          :when (and k (not (get config k)) (>= (count calls) n))]
      {:key k :signal :unbound-tool :count (count calls) :evidence (evidence (map :tool calls))})))

;; --- results the prompt cut ---------------------------------------------------------

(defn cut-results
  "The model's calls whose result was longer than `cap`, as
  `{:tool :full-chars :turn}`. A record keeps `:full-chars` for a result it
  or the prompt cut, so one longer than the cap is one the prompt cut."
  [records cap]
  (for [r records, c (model-calls r)
        :when (and (number? (:full-chars c)) (> (:full-chars c) cap))]
    {:tool (:name c) :full-chars (:full-chars c) :turn (:turn r) :spilled (:spilled c)}))

(defn read-back?
  "Does a model call in `records` name `cut`'s spilled whole in its args? That
  call read back what the prompt cut: one a larger cap would have spared.
  Replayed over this repository's sessions, none of 30 cuts was read back
  (byj-kre5.4), so a cut alone is no evidence the cap is too small."
  [records {:keys [spilled]}]
  (boolean (and (string? spilled) (not (str/blank? spilled))
                (some #(str/includes? (pr-str (:args %)) spilled) (mapcat model-calls records)))))

(defn- cut-candidates [config records hints]
  (let [{k :key n :at-least back? :read-back? :or {k :max-output-chars n 3}} (get-in hints [:signals :cut-result])
        cap (get config k)
        cuts (when (number? cap) (cond->> (cut-results records cap) back? (filter #(read-back? records %))))]
    (when (>= (count cuts) n)
      [{:key k :signal :cut-result :count (count cuts)
        :evidence (evidence (map #(str (:tool %) " " (:full-chars %) " chars") cuts))}])))

;; --- procedures and bodies repeated while distillation is off ------------------------

(defn procedure-shape
  "The tools a record's model called, in order, a run of one counted once —
  `self-improve/procedure-shape`, read from a trajectory record."
  [record]
  (vec (dedupe (map :name (model-calls record)))))

(defn- procedure-candidates [config records hints]
  (let [{k :key :keys [repeats min-shape plain-tools] :or {k :enable-skill-distillation repeats 2 min-shape 2}}
        (get-in hints [:signals :repeated-procedure])
        plain? (set plain-tools)]
    (when-not (get config k)
      (let [reps (->> (answered records)
                      (map procedure-shape)
                      (filter #(>= (count %) min-shape))
                      ;; an edit cycle of the tools every turn reaches for is no
                      ;; procedure: 32 of 97 past sim sessions passed on one (byj-kre5.4)
                      (filter #(some (complement plain?) %))
                      frequencies
                      (filter (fn [[_ c]] (>= c repeats))))]
        (when (seq reps)
          [{:key k :signal :repeated-procedure :count (reduce + (map val reps))
            :evidence (evidence (map (fn [[s c]] (str (str/join " → " s) " ×" c)) reps))}])))))

(defn run-bodies
  "The bodies of the `tool$run` calls that worked, in turns that answered."
  [records]
  (for [r (answered records), c (model-calls r)
        :when (and (= "tool$run" (:name c)) (not (:error? c)) (not (:failed? c)))
        :let [a (:args c)
              body (when (map? a) (or (:body a) (get a "body")))]
        :when (string? body)]
    body))

(defn- body-candidates [config records hints]
  (let [{k :key :keys [repeats] :or {k :enable-tool-distillation repeats 2}}
        (get-in hints [:signals :repeated-body])]
    (when-not (get config k)
      (let [reps (filter (fn [[shape bs]] (and shape (>= (count bs) repeats)))
                         (group-by tool-distill/body-shape (run-bodies records)))]
        (when (seq reps)
          [{:key k :signal :repeated-body :count (reduce + (map (comp count val) reps))
            :evidence (evidence (map (comp first val) reps))}])))))

;; --- all of them --------------------------------------------------------------------

(defn candidates
  "The settings `records` (a session's trajectory records, oldest first) show
  it lacks, under `config`: `[{:key :signal :count :evidence}]`. Costs no
  model call; empty when nothing passes its threshold."
  ([config records] (candidates config records (hints (:project-dir config))))
  ([config records hints]
   (vec (concat (unbound-candidates config records hints)
                (cut-candidates config records hints)
                (procedure-candidates config records hints)
                (body-candidates config records hints)))))

(defn proposed-value
  "The value a candidate would set its key to: true for a switch, and for a
  number the value in force times its signal's `:grow` in `hints` (2 when
  none is given). nil for a key of another type, or a number not set
  (byj-kre5.3)."
  [config hints {k :key :keys [signal]}]
  (let [now (get config k)
        grow (get-in hints [:signals signal :grow] 2)]
    (case (get-in config/config-items [k :type])
      "boolean" true
      "integer" (when (number? now) (long (* now grow)))
      "number" (when (number? now) (double (* now grow)))
      nil)))
