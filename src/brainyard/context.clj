;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.context
  "Context budget and compaction, tiers 0 and 1 (RFC-014) — brainyard's
  `agent/core/context_budget.clj` in the small, with the reduction aimed where
  this port's prompt actually grows: tool results.

  Measured here, a result is either navigation (a listing, a `wc -l`: hundreds
  of chars) or content (a file read: 19–28K chars, a wide grep past the cap).
  So tier 1 elides OLD CONTENT results — the text only, never the reasoning,
  the tool name or its arguments, which are the plan — and spills the text to a
  file the model can read back.

  Tiers 0 and 1 are deterministic: no model call. Tier 2 summarizes the old
  span through a predictor the tree names, between elision and dropping — on
  by default since it was measured against dropping (RFC-014, byj-gly.168),
  and off with `:compaction-summary?` false.

  Compaction invalidates the prompt cache from the first changed zone onward
  (RFC-015), which is why `enforce` leaves a turn under budget untouched."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [brainyard.effect :as fx]
            [brainyard.events :as events]
            [brainyard.llm :as llm]
            [brainyard.persist :as persist]))

;; --- measuring --------------------------------------------------------------------

(def ascii-chars-per-token
  "How many ASCII characters a token holds, for the estimate: measured on the
  Claude tokenizer through `claude -p` (haiku, 2026-12-09, byj-qp7p) — 3000
  characters of Clojure 2.71 a token, of EDN 2.56, of Markdown 2.63, of English
  prose 3.35. brainyard's 4 counted the prompt, mostly EDN and code, 30–40%
  short, past the 10% margin. 2.75 is within 7% of the three that make up a
  prompt and over on prose, the safe side."
  2.75)

(def non-ascii-tokens-per-char
  "How many tokens a character outside ASCII takes, for the estimate: measured
  as above, Korean 1.31 a character (1005 characters, 717 of them Hangul, 1045
  tokens), Japanese 0.93, Chinese 1.03 (byj-qp7p). brainyard's chars/4 counted
  each a quarter, four times short. 1.3, Korean's, is over for the others: the
  safe side."
  1.3)

(defn estimate-tokens
  "A token estimate with no tokenizer: ASCII at `ascii-chars-per-token`, the
  rest at `non-ascii-tokens-per-char` — how many are outside ASCII read from the
  UTF-8 length, each taken as the three bytes Hangul and CJK take (byj-qp7p).
  brainyard's is `ceil(chars / 4)`, which counted a prompt in Korean a quarter
  of what it is (divergence `tokens-estimated-by-script`). The safety ratio in
  `budget` covers the rest of the error."
  [text]
  (let [s (str text)
        n (count s)
        extra (- (count (.getBytes s "UTF-8")) n)
        non-ascii (min n (quot (inc extra) 2))]
    (long (Math/ceil (+ (/ (- n non-ascii) ascii-chars-per-token)
                        (* non-ascii non-ascii-tokens-per-char))))))

(defn budget
  "usable = window − reply; budget = usable − margin, and no more than
  `:max-prompt-tokens` when it is set (byj-19c6): a 1M window is room the
  model has, not a prompt worth sending every iteration."
  [{:keys [max-context-tokens max-output-tokens context-budget-safety-ratio max-prompt-tokens]
    :or {max-context-tokens 200000 context-budget-safety-ratio 0.10}}]
  (let [usable (max 0 (- (or max-context-tokens 200000) (max 0 (or max-output-tokens 8192))))
        b (long (- usable (Math/ceil (* usable context-budget-safety-ratio))))]
    (if (pos-int? max-prompt-tokens) (min b max-prompt-tokens) b)))

(defn window
  "The context window the prompt budget is reckoned from: `:max-context-tokens`
  when it is set, for every model; else `model`'s own, from `sampling.edn`'s
  `:context-tokens` (`llm/model-context-tokens`); else 200000 (byj-gm6m)."
  [config model]
  (or (:max-context-tokens config) (llm/model-context-tokens model) 200000))

(defn budget-for
  "`budget` for a turn on `lm`: its model's `window`, and the reply's room,
  which is what the model may write: the max-tokens its LM sends (byj-hzp),
  which is the setting when one is set (byj-3dr); for an LM that sends none
  (claude -p), the setting, else 8192."
  [config lm]
  (budget (assoc config
                 :max-context-tokens (window config (:model lm))
                 :max-output-tokens (or (:max-tokens lm) (:max-output-tokens config)))))

(defn prompt-tokens
  "What the next call will cost: the stable zones, the turn's own text, and the
  printed iteration history — the input the loop builds (RFC-003)."
  [{:keys [zones] :as _ctx} mem]
  (+ (reduce + (map estimate-tokens (vals zones)))
     (estimate-tokens (:question mem))
     (estimate-tokens (:history-context mem))
     (estimate-tokens (:user-context mem))
     (estimate-tokens (pr-str (:iterations mem)))))

;; --- spilling ---------------------------------------------------------------------

(defn session-id
  "A name for this run's spill directory. Sortable, and unique per run: two
  agents in one project share `.brainyard/`, and a shared directory made one
  run's stub point at another run's text — a wrong file the model cannot tell
  from the right one."
  []
  (str (System/currentTimeMillis) "-" (subs (str (random-uuid)) 0 8)))

(defn transcript-dir
  "`<transcripts>/<session-id>/turn-<n>`, under `persist/transcripts-dir`, or
  under the config's `:transcripts-dir` for a turn that may read nothing in
  the home (`improve-propose/turn-config`): it is told to read a long result
  back from there."
  [config turn]
  (io/file (or (:transcripts-dir config) (persist/transcripts-dir config))
           (or (:session-id config) "no-session")
           (str "turn-" (or turn 1))))

(defn spill!
  "Write an elided result to the turn's transcript directory and return its
  path. Nothing evicts these within a session: brainyard's markers once
  promised files that had been evicted, and nothing downstream could tell."
  [config turn iteration tool-name text]
  (try
    (let [dir (transcript-dir config turn)
          base (str "it" iteration "-" (str/replace (str tool-name) #"[^a-zA-Z0-9._-]" "_"))
          _ (.mkdirs dir)
          ;; never over another spill: tier 1 names a result by its tool alone
          ;; and tier 0 suffixes the j-th, so eliding one result could write
          ;; over the file another result's marker points at (byj-gly.219).
          ;; The name is claimed atomically; `~` cannot collide with `-j`.
          ;; a loop, not (first (filter …)) over a range: a chunked lazy seq
          ;; ran createNewFile 32 names at a time and left 31 empty files
          f (loop [k 1]
              (when (< k 1000)
                (let [f (io/file dir (str base (when (> k 1) (str "~" k)) ".txt"))]
                  (if (.createNewFile f) f (recur (inc k))))))]
      (when f
        (spit f text)
        (.getPath f)))
    (catch Throwable _ nil)))

(defn stub
  "What the model reads in place of the text: the size, where it went, and how
  to get it back without re-reading the whole thing (a bare re-read of a
  truncated file re-truncates and loops — brainyard's playbook rule 1)."
  [chars path]
  (str "…[elided " chars " chars"
       (when path (str " — full text at " path "; grep it or read a line range"))
       "]"))

(defn model-view
  "Iteration records as a model reads them: each tool call's keys as the
  reply schema names them — `name`, `args`, `result` — not the loop's own
  `:tool-name`/`:tool-args`/`:tool-result`. A history that said `tool-name`
  beside a schema asking for `name` would teach the model both
  (divergence `a-tool-call-is-name-and-args`)."
  [records]
  (mapv (fn [r]
          (cond-> r
            (seq (:tool-results r))
            (update :tool-results
                    (fn [rs] (mapv #(-> %
                                        (dissoc :tool-name :tool-args :tool-result)
                                        (cond-> (contains? % :tool-name) (assoc :name (:tool-name %))
                                                (contains? % :tool-args) (assoc :args (:tool-args %))
                                                (contains? % :tool-result) (assoc :result (:tool-result %))))
                                   rs)))))
        records))

(defn- by-lines
  "`s` as the spill file holds it: a result that is ONE line of EDN — a map or a
  vector, as the kernel prints every result — pretty-printed, so each entry is
  a line and `read-file`'s offset and limit, and `grep`, work on it. A result
  that is text already, or that does not read back, is kept as it is. A spill
  of one 29,000-character line could only be read whole, and reading it whole
  was cut and spilled again (byj-gly.190)."
  [s]
  (or (when (and (not (str/includes? s "\n")) (#{\{ \[} (first (str/triml s))))
        (try (let [forms (edn/read-string (str "[" s "]"))]
               (when (and (= 1 (count forms)) (coll? (first forms)))
                 (with-out-str (pprint/pprint (first forms)))))
             (catch Throwable _ nil)))
      s))

(defn- whole-lines
  "As many of `lines` from the front as fit in `n` characters."
  [lines n]
  (loop [ls lines used 0 out []]
    (let [l (first ls)]
      (if (and l (<= (+ used (count l) 1) n))
        (recur (rest ls) (+ used (count l) 1) (conj out l))
        out))))

(defn cap-result
  "Tier 0 for one result (byj-gly.189): `text` whole when it fits in `n`
  characters; else its head and its tail around a marker that says how much
  was cut and where the whole of it went — spilled first, so what the model
  cannot see is a `read-file` or `grep` away rather than gone. The tail is kept
  because what ends a result — a count, a summary, a closing error — is often
  what it was run for.

  When the spill has lines, the head and tail are whole lines of it and the
  marker names the lines it hides and the `read-file` call that reads them: a
  marker that said only how many characters were cut had the model page the
  spill from line 1, re-reading what it had just been shown (byj-gly.191).
  One enormous line is cut by characters.

  Returns `{:text}`, with `:spilled` the path when it spilled."
  [config turn iteration tool-name text n]
  (let [s (str text)
        total (count s)]
    (if (<= total n)
      {:text s}
      (let [spilled (by-lines s)
            path (spill! config turn iteration tool-name spilled)
            lines (vec (str/split-lines spilled))
            tail-n (quot n 4)
            head-n (- n tail-n)
            head (whole-lines lines head-n)
            tail (when (seq head)
                   (reverse (whole-lines (rseq (subvec lines (count head))) tail-n)))
            from (inc (count head))
            to (- (count lines) (count tail))
            shown (+ (count (str/join "\n" head)) (count (str/join "\n" tail)))
            ;; whole lines only when they show a fair share of the budget: a
            ;; map whose one long string is a single line of the spill — a
            ;; bash :output, a read-file :content — fits neither head nor
            ;; tail, and the model was shown its short keys and none of it
            ;; (byj-gly.217). Then it is cut by characters, as before.
            by-lines? (and path (seq head) (<= from to) (>= shown (quot n 2)))]
        (cond-> {:text (if by-lines?
                         (str (str/join "\n" head)
                              "\n…[truncated: lines " from "–" to " of " (count lines) " are not shown here ("
                              (- (count spilled) shown) " of " (count spilled) " chars) — the whole of it is " path
                              ". Read them with read-file {:path \"" path "\" :offset " from " :limit 200}"
                              " and on from each page's :next-offset, or grep it]\n"
                              (str/join "\n" tail))
                         (str (subs s 0 head-n)
                              "\n…[truncated " (- total n) " of " total " chars"
                              (when path
                                (str " — the whole of it is " path ", "
                                     (if (= 1 (count lines))
                                       (str "one line of " (count spilled) " chars.")
                                       (str (count lines) " lines."))
                                     " Read it with read-file {:path \"" path "\"}, and on from each page's"
                                     " :next-offset and :next-column, or grep it"))
                              "]\n"
                              (subs s (- total tail-n))))}
          path (assoc :spilled path))))))

;; --- tier 1 -----------------------------------------------------------------------

(def ^:private read-tools #{"read-file"})

(def elided-key
  "The marker on an elided result. A plain keyword, because it is printed into
  the prompt: the model should see which results were shortened."
  :elided)

(defn superseded?
  "Is this call's path read again by a later record? Then its body is dead
  weight — the newer read is the current truth."
  [records i result]
  (and (contains? read-tools (:tool-name result))
       (when-let [path (get-in result [:tool-args :path])]
         (boolean (some (fn [r]
                          (some #(and (contains? read-tools (:tool-name %))
                                      (= path (get-in % [:tool-args :path])))
                                (:tool-results r)))
                        (drop (inc i) records))))))

(defn- elide-result [config turn iteration result]
  (let [text (str (:tool-result result))
        ;; a result tier 0 already spilled points at its WHOLE text; spilling
        ;; again would overwrite it with the cut one
        path (or (:spilled result) (spill! config turn iteration (:tool-name result) text))]
    (assoc result :tool-result (stub (or (:full-chars result) (count text)) path) elided-key true)))

(defn- elidable?
  "A content result that is still verbatim. Navigation results are left alone:
  they are small, and eliding them costs a stub as long as the result."
  [config result]
  (and (not (elided-key result))
       (> (count (str (:tool-result result))) (:min-elide-chars config 2000))))

(defn- elide-records
  "Stub content results in `records`, oldest first, stopping as soon as `under?`
  says the prompt fits. `pick` chooses which results of a record may go."
  [config turn records under? pick]
  (loop [out (vec records), i 0]
    (if (or (>= i (count out)) (under? out))
      out
      (let [record (nth out i)
            results (:tool-results record)
            targets (keep-indexed (fn [j r] (when (pick out i j r) j)) results)]
        (if (empty? targets)
          (recur out (inc i))
          (recur (reduce (fn [acc j]
                           (update-in acc [i :tool-results j]
                                      #(elide-result config turn (:iteration record) %)))
                         out targets)
                 (inc i)))))))

;; --- tier 2 -----------------------------------------------------------------------

(defn summary-record
  "brainyard's synthetic record for a collapsed span (`coact_agent.clj`
  `:collapse-iterations`): iteration 0, channel \"summary\", the text as its
  thought — so the transcript shows where the span went, and anything that
  reads a record's thought reads the summary."
  [text]
  {:iteration 0 :channel "summary" :thought text :tool-results []})

(defn summary?
  "Is `record` a tier-2 summary record?"
  [record]
  (= "summary" (:channel record)))

(defn window-cap
  "How many records past a summary at the head the turn keeps as each one is
  added (`agent/accumulate-action`): `:max-history-iterations`, and — where
  what the window lets go is folded into the summary (`:summarize-window?`,
  with the budget measured) — the records that arrive between two
  measurements (`:rebudget-every-n-iter`), which the next one folds
  (byj-jl43)."
  [config]
  (+ (:max-history-iterations config 20)
     (if (and (:summarize-window? config true) (:compaction-summary? config true)
              (:enable-context-budget config true))
       (max 0 (:rebudget-every-n-iter config 4))
       0)))

(defn keep-window
  "`records` cut to the window as one is added: the last `n` past a summary
  at the head, which stays — the summary is the whole of what went before it,
  and the window let it go with the record it was cut to (byj-jl43)."
  [records n]
  (let [records (vec records)]
    (if (summary? (first records))
      (into [(first records)] (take-last n (subvec records 1)))
      (vec (take-last n records)))))

(defn fold-window
  "The records past `:max-history-iterations` — those older than its last that
  many, a summary at the head among them — as ONE summary record, through
  `summarize` (`(fn [span]) → text or nil`), or, with none, or one that fails or
  is no shorter, dropped as the window drops them, a summary at the head kept
  (byj-jl43: brainyard and this port let a long turn's early iterations go
  with nothing kept of them, while the budget was far from full).

  Returns {:records :step}, `:step` nil when nothing was past the window."
  [config records summarize]
  (let [records (vec records)
        keep-n (:max-history-iterations config 20)
        head? (summary? (first records))
        n (- (count records) keep-n)
        past (- n (if head? 1 0))]
    (if (<= past 0)
      {:records records}
      (let [span (subvec records 0 n)
            text (when summarize (summarize span))
            rec (when-not (str/blank? (str text)) (summary-record (str/trim (str text))))]
        (if (and rec (< (estimate-tokens (pr-str rec)) (estimate-tokens (pr-str span))))
          {:records (into [rec] (subvec records n)) :step {:step :window-summarized :n past}}
          {:records (keep-window records keep-n) :step {:step :window-dropped :n past}})))))

(defn- summarize-span
  "Tier 2: the records older than the verbatim floor as ONE summary record, via
  `summarize` — `(fn [span]) → text or nil`. Taken only when the summary is
  shorter than what it replaces; a lone summary is left as it is, since
  summarizing a summary alone buys nothing. Returns the records, changed or not."
  [records keep-n summarize]
  (let [n (- (count records) keep-n)
        span (when (pos? n) (subvec records 0 n))]
    (if (or (empty? span)
            (and (= 1 (count span)) (= "summary" (:channel (first span)))))
      records
      (let [text (summarize span)
            rec (when-not (str/blank? (str text)) (summary-record (str/trim (str text))))]
        (if (and rec (< (estimate-tokens (pr-str rec)) (estimate-tokens (pr-str span))))
          (into [rec] (subvec records n))
          records)))))

(defn reduce-history
  "The iteration records brought under budget, each step only as far as it
  must go: superseded reads, then old content results (tier 1), then — when
  `summarize` is given — the span older than the verbatim floor as one summary
  record (tier 2), and only then whole oldest records. The last
  `:keep-verbatim-iterations` are never elided, summarized or dropped.

  `under?` is where eliding and summarizing stop; `fits?`, where dropping does
  (byj-vigs): a target under the budget for the first, which lose nothing that
  cannot be read back, and the budget itself for dropping, which loses work. With
  no `fits?` both are `under?`.

  Returns {:records :steps [{:step :superseded|:elided|:summarized|:dropped :n}]}."
  ([config turn records under?] (reduce-history config turn records under? nil under?))
  ([config turn records under? summarize] (reduce-history config turn records under? summarize under?))
  ([config turn records under? summarize fits?]
  (let [keep-n (:keep-verbatim-iterations config 3)
        recent? (fn [rs i] (>= i (- (count rs) keep-n)))
        count-elided (fn [rs] (count (for [r rs, x (:tool-results r) :when (elided-key x)] x)))
        steps (atom [])
        note! (fn [step n] (when (pos? n) (swap! steps conj {:step step :n n})))
        before-elided (count-elided records)
        ;; 1. a read whose path is read again later
        superseded (if (:elide-superseded-reads? config true)
                     (elide-records config turn records under?
                                    (fn [rs i j r] (and (not (recent? rs i))
                                                        (elidable? config r)
                                                        (superseded? rs i r))))
                     (vec records))
        _ (note! :superseded (- (count-elided superseded) before-elided))
        mid (count-elided superseded)
        ;; 2. any old content result
        elided (elide-records config turn superseded under?
                              (fn [rs i _ r] (and (not (recent? rs i)) (elidable? config r))))
        _ (note! :elided (- (count-elided elided) mid))
        ;; tier 2: what is older than the floor, as one record, when a
        ;; summarizer is given and elision was not enough
        summarized (if (and summarize (not (under? elided)))
                     (summarize-span elided keep-n summarize)
                     elided)
        _ (when-not (identical? summarized elided)
            (note! :summarized (- (count elided) (dec (count summarized)))))
        ;; 3. whole records, oldest first, down to the verbatim floor
        dropped (loop [rs summarized]
                  (cond
                    (or (fits? rs) (<= (count rs) keep-n)) rs
                    ;; the summary is the whole of the span it replaced, and
                    ;; small: it goes only when going gets the prompt under —
                    ;; and while it stays, the records after it still go, down
                    ;; to the floor; stopping at it left the prompt over budget
                    ;; whenever the summarizer had failed (byj-gly.227)
                    (and (= "summary" (:channel (first rs))) (not (fits? (vec (rest rs)))))
                    (if (> (count rs) (inc keep-n))
                      (recur (into [(first rs)] (drop 2 rs)))
                      rs)
                    :else (recur (vec (rest rs)))))
        _ (note! :dropped (- (count summarized) (count dropped)))]
    {:records dropped :steps @steps})))

;; --- the leaf ---------------------------------------------------------------------

(defn enforce
  "Bring the prompt under budget — tier 1, then tier 2 when `summarize` is
  given — and report what it took. Over the budget, eliding and summarizing go
  on to `:context-budget-target-ratio` of it, so the prompt is not over again at
  the next measurement, compacted again and its cache spent again; dropping
  stops at the budget (byj-vigs; brainyard's reducer stops at the budget).

  Returns {:before :after :budget :over-budget? :steps :records}. When the
  prompt already fits, `:records` is the input, untouched — a turn under budget
  must build a byte-identical prompt, or prompt caching pays for the
  difference."
  ([ctx mem] (enforce ctx mem nil))
  ([ctx mem summarize]
  (let [config (:config ctx)
        b (budget-for config (:lm ctx))
        fixed (- (prompt-tokens ctx mem) (estimate-tokens (pr-str (:iterations mem))))
        cost (fn [records] (+ fixed (estimate-tokens (pr-str records))))
        before (cost (:iterations mem))]
    (if (<= before b)
      {:before before :after before :budget b :over-budget? false :steps [] :records (:iterations mem)}
      (let [target (long (* b (min 1.0 (max 0.0 (double (:context-budget-target-ratio config 0.8))))))
            {:keys [records steps]} (reduce-history config (:turn-number mem 1) (:iterations mem)
                                                    #(<= (cost %) target) summarize #(<= (cost %) b))
            after (cost records)]
        {:before before :after after :budget b :target target :over-budget? (> after b) :steps steps :records records})))))

(defn summary-text
  "A tier-2 summary's text, from the predictor's outputs: its `:summary`, then
  the identifiers it `:kept` apart from the prose's word cap (byj-gly.383),
  after a blank line. Nil when both are blank."
  [{:keys [summary kept]}]
  (let [s (str/trim (str summary)) k (str/trim (str kept))]
    (not-empty (str/join "\n\n" (remove str/blank? [s k])))))

(defn- node-summarizer
  "Tier 2's summarizer, when the config turns it on and the node names the
  predictor that does it (`:predictor \"react/compact\"`, RFC-005): the span,
  printed as the loop prints it, and the question it was working on, in; one
  summary out. A failed call is no summary — the step after it drops records,
  as it would have without tier 2 — but a cancellation is not a failure."
  [{:keys [config node st-memory] :as ctx}]
  (when (and (:compaction-summary? config) (:predictor node))
    (fn [span]
      (try
        ;; resolved when called: brainyard.agent requires this namespace
        (let [run (requiring-resolve 'brainyard.agent/run-node-predictor)
              {:keys [outputs]} (run ctx {:question (str (:question @st-memory))
                                          :records (pr-str (model-view span))})]
          (summary-text outputs))
        (catch Throwable e
          (when (fx/cancelled? e) (throw e))
          nil)))))

(defn ceiling-comes-to
  "The budget a node's `:max-prompt-tokens` `v` leaves a turn on `lm`: two
  ceilings above what the window leaves are one budget (byj-60wn.27). `:off`
  when nothing is measured, and nil when the model's window is not known: a
  claude-code alias names no version, and says its window only once it has run."
  [config lm v]
  (cond
    (not (:enable-context-budget config true)) :off
    (or (:max-context-tokens config) (llm/model-context-tokens (:model lm)))
    (budget-for (cond-> config v (assoc :max-prompt-tokens v)) lm)))

(defn ^{:reads #{:iterations :iteration-count} :writes #{:iterations}
        :comes-to {:max-prompt-tokens ceiling-comes-to}}
  enforce-action
  "Leaf `:context/enforce` — the tree decides when the prompt is measured:

    [:action {:id :react/budget :fn :context/enforce}]                  ; at init
    [:action {:id :react/rebudget :fn :context/enforce :every-n 4}]     ; per iteration

  `:every-n` runs it on every nth iteration (brainyard's rebudget cadence), as
  a number or a `:config/…` key. `:max-prompt-tokens`, the same way, is this
  node's ceiling on the prompt, past which it is compacted, in place of the
  config's: so a loop can be tried with another threshold (byj-60wn.16).
  `:enable-context-budget` false makes it a no-op.

  First, what the record window let go since the last measurement is folded
  into the summary at the head (`fold-window`, `:summarize-window?`,
  byj-jl43); then the budget."
  [{:keys [st-memory config node on-event] :as ctx}]
  (let [mem @st-memory
        opt (fn [k] (let [v (get node k)]
                      (if (and (keyword? v) (= "config" (namespace v)))
                        (get config (keyword (name v)))
                        v)))
        every-n (opt :every-n)
        ceiling (opt :max-prompt-tokens)
        ctx (cond-> ctx ceiling (assoc-in [:config :max-prompt-tokens] ceiling))
        iter (:iteration-count mem 0)]
    (when (and (:enable-context-budget config true)
               (or (nil? every-n) (zero? (mod (max 1 iter) (max 1 every-n)))))
      (let [summarize (node-summarizer ctx)
            folded (when (and (:summarize-window? config true) summarize)
                     (fold-window config (:iterations mem) summarize))
            mem (cond-> mem folded (assoc :iterations (:records folded)))
            {:keys [records steps before after budget over-budget?] :as report}
            (enforce ctx mem summarize)
            steps (into (if-let [st (:step folded)] [st] []) steps)
            report (assoc report :steps steps :records records)]
        (when (seq steps)
          (swap! st-memory assoc :iterations records))
        (when on-event
          (events/emit! on-event :agent.context/budgeted
                    {:phase (if every-n :rebudget :init) :iteration iter
                     :total-tokens before :after-tokens after :budget budget
                     :compactions steps :over-budget? over-budget?}))
        report))))
