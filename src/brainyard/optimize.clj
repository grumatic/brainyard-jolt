;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.optimize
  "Choosing demos, or writing instructions, for a predictor (RFC-021) —
  brainyard's `clj-llm/core/optimize.clj`, and `instruction-propose`, which its
  design names and leaves unbuilt.

  Every optimizer has one shape:

      (optimizer …) → {:params {predictor-id params …} :report {…}}

  (a search gives `:candidates`, each with its `:params`, in place of one)

  and **applies nothing**. What to do with a proposal is `brainyard.programs`'s
  business, and accepting one is a person's (RFC-021 'Accept is not a tool').

  `ensemble` and `knn-few-shot` are not here (`byj-gly.121`). brainyard built
  `bootstrap-random-search` and measured it: on its one real dataset the teacher scored BELOW the student
  (0.427 vs ~0.58), bootstrapped demos lost to no demos (0.476 vs 0.605), and
  every difference sat inside a ±0.05 noise band. A search over candidates buys
  nothing until an evaluation can separate them, so the evaluator got the work
  instead (`evaluate/compare-scores`)."
  (:require [brainyard.evaluate :as ev]
            [clojure.string :as str]))

;; --- seeded shuffle ------------------------------------------------------------------

(defn shuffle-seeded
  "A deterministic shuffle. brainyard uses `java.util.Collections/shuffle`,
  which jolt does not provide, so this is the Fisher-Yates that method
  describes, over `java.util.Random` — same algorithm, same seed discipline,
  and reproducible here (divergence `seeded-shuffle-is-fisher-yates`)."
  [coll seed]
  (let [a (object-array coll)
        rng (java.util.Random. (long seed))]
    (doseq [i (range (dec (alength a)) 0 -1)]
      (let [j (.nextInt rng (inc i))
            tmp (aget a i)]
        (aset a i (aget a j))
        (aset a j tmp)))
    (vec a)))

;; --- labeled-few-shot ------------------------------------------------------------------

(defn labeled-few-shot
  "k labelled examples as demos, straight from the dataset — brainyard's
  `labeled-few-shot`. No model is called, so this is the floor a bootstrap has
  to beat as well as the cheapest thing worth trying.

  opts: `:k` (4), `:seed` (0)."
  [predictor-id trainset & {:keys [k seed] :or {k 4 seed 0}}]
  (let [labelled (keep-indexed (fn [i ex] (when (seq (:labels ex)) [i ex])) trainset)
        picked (take k (shuffle-seeded labelled seed))
        demos (mapv (fn [[i ex]] {:inputs (:inputs ex)
                                  :outputs (:labels ex)
                                  :source {:kind :labeled :example i}})
                    picked)]
    {:params {predictor-id {:demos demos}}
     :report {:optimizer :labeled-few-shot
              :k k :seed seed
              :available (count labelled)
              :demos (count demos)}}))

;; --- bootstrap ---------------------------------------------------------------------

(defn bootstrap-pool
  "Run the teacher over the trainset and keep the traces that PASSED the metric,
  as demos — brainyard's `bootstrap-pool`.

  The teacher runs ONCE over each example and candidates are drawn from the
  resulting pool, rather than being re-run per trial as the paper does: the
  teacher is the expensive tier, and re-running it mostly reproduces the same
  trace. The cost is candidate diversity, which only a search would spend.

  opts: `:threshold` (1.0), `:max-per-predictor` (16), `:max-calls`,
  `:max-tokens`, `:max-usd` (`evaluate/over-budget`).

  Returns `{:pool {predictor-id [demo …]} :report {…}}`; `:scores` holds every
  teacher score in trainset order, `nil` where the example errored — the row
  that tells you whether the teacher is worth learning from at all."
  [teacher trainset metric & {:keys [threshold max-per-predictor]
                              :or {threshold 1.0 max-per-predictor 16}
                              :as opts}]
  (let [calls (atom 0) tokens (atom {:in 0 :out 0}) cost (atom {:cost 0.0 :unpriced 0})
        over (fn [] (ev/over-budget (merge {:calls @calls :tokens @tokens} @cost) opts))]
    (loop [[[i ex] & more] (map-indexed vector trainset)
           pool {} scores [] attempted 0 passed 0 errors 0 stopped nil]
      (cond
        (or (nil? i) stopped)
        {:pool pool
         :report {:optimizer :bootstrap-pool
                  :attempted attempted :passed passed :errors errors
                  :threshold threshold
                  :calls @calls :tokens @tokens
                  :cost (:cost @cost) :unpriced (:unpriced @cost)
                  :scores scores :stopped stopped}}

        (and (seq pool) (every? #(>= (count %) max-per-predictor) (vals pool)))
        (recur nil pool scores attempted passed errors :full)

        (over) (recur nil pool scores attempted passed errors (over))

        :else
        (let [{:keys [result trace error fatal?]}
              (try (let [r (teacher (:inputs ex))] (assoc r :error nil))
                   (catch Throwable e
                     {:error (ex-message e) :fatal? (:fatal? (ex-data e)) :trace (:trace (ex-data e))}))]
          (swap! calls + (max 1 (count trace)))
          (swap! cost #(merge-with + % (if (and error (nil? trace)) {:cost 0.0 :unpriced 1} (ev/trace-cost trace))))
          (swap! tokens #(reduce (fn [acc t]
                                   (-> acc (update :in + (or (get-in t [:usage :input-tokens]) 0))
                                       (update :out + (or (get-in t [:usage :output-tokens]) 0))))
                                 % trace))
          (cond
            fatal? (recur nil pool (conj scores nil) (inc attempted) passed (inc errors) :fatal)
            error (recur more pool (conj scores nil) (inc attempted) passed (inc errors) nil)
            :else
            (let [score (try (ev/score->double (metric ex result trace)) (catch Throwable _ 0.0))
                  pass? (>= score (double threshold))
                  pool' (if-not pass?
                          pool
                          (reduce (fn [p entry]
                                    (if (or (nil? (:predictor-id entry)) (:error entry))
                                      p
                                      (update p (:predictor-id entry) (fnil conj [])
                                              (cond-> {:inputs (:inputs entry)
                                                       :outputs (:outputs entry)
                                                       :source {:kind :bootstrap :example i}}
                                                (:reasoning entry) (assoc :reasoning (:reasoning entry))))))
                                  pool trace))]
              (recur more pool' (conj scores score) (inc attempted)
                     (if pass? (inc passed) passed) errors nil))))))))

(defn bootstrap-few-shot
  "Demos harvested from the teacher's own successful traces — brainyard's
  `bootstrap-few-shot`.

  opts: `:max-bootstrapped` (4), `:max-labeled` (0), `:predictor-id`, plus
  `bootstrap-pool`'s. Labelled top-ups only reach the NAMED predictor: labels
  describe the final outputs, so they say nothing about an intermediate step."
  [teacher trainset metric & {:keys [max-bootstrapped max-labeled predictor-id]
                              :or {max-bootstrapped 4 max-labeled 0}
                              :as opts}]
  (let [{:keys [pool report]} (apply bootstrap-pool teacher trainset metric
                                     (mapcat identity (assoc opts :max-per-predictor max-bootstrapped)))
        params (update-vals pool #(hash-map :demos (vec (take max-bootstrapped %))))
        used (set (keep #(get-in % [:source :example]) (get-in params [predictor-id :demos])))
        params (if (and predictor-id (pos? max-labeled))
                 (update-in params [predictor-id :demos]
                            (fn [demos]
                              (into (vec demos)
                                    (->> (map-indexed vector trainset)
                                         (remove (fn [[i _]] (contains? used i)))
                                         (filter (fn [[_ ex]] (seq (:labels ex))))
                                         (take max-labeled)
                                         (mapv (fn [[i ex]] {:inputs (:inputs ex)
                                                             :outputs (:labels ex)
                                                             :source {:kind :labeled :example i}}))))))
                 params)]
    {:params params
     :report (merge report {:optimizer :bootstrap-few-shot
                            :max-bootstrapped max-bootstrapped
                            :max-labeled max-labeled
                            :demos (update-vals params #(count (:demos %)))})}))

;; --- bootstrap-random-search -----------------------------------------------------------

(defn bootstrap-random-search
  "N seeded subsets of ONE bootstrap pool — brainyard's `bootstrap-random-search`
  (`byj-gly.57`).

  `bootstrap-few-shot` builds a pool and takes the first `max-bootstrapped`
  demos from it. Its own docstring names what that leaves behind: \"The cost is
  candidate diversity, which only a search would spend.\" This spends it.

  **The pool is built ONCE and shared across trials.** That is the budget
  decision, and it is the same one `bootstrap-pool` already makes: the teacher
  is the expensive tier, and re-running it per trial mostly reproduces the same
  traces. What varies between trials is WHICH demos are drawn, not which traces
  exist.

  **Trial 0 is the unshuffled head**, so the search always contains exactly the
  candidate `bootstrap-few-shot` would have produced. With `select-best` keeping
  the earlier row on a tie, a search can therefore never select something worse
  than the optimizer it generalises.

  **Selection is NOT here.** Every candidate becomes a leaderboard row and
  `evaluate/select-best` decides: it already refuses a winner whose evaluation
  did not complete, requires a tested margin over zero-shot, and keeps the
  earlier row on a tie. Re-implementing any of that here would be a second
  answer to a question already answered.

  opts: `:trials` (4), `:seed` (0), plus `bootstrap-few-shot`'s.

  Returns `{:candidates [{:trial :seed :params}] :report {…}}`."
  [teacher trainset metric & {:keys [trials max-bootstrapped predictor-id seed]
                              :or {trials 4 max-bootstrapped 4 seed 0}
                              :as opts}]
  (let [;; the pool is the whole budget; draw from more than one subset's worth
        ;; or every trial sees the same demos in a different order
        per-predictor (max (* trials max-bootstrapped) max-bootstrapped)
        {:keys [pool report]} (apply bootstrap-pool teacher trainset metric
                                     (mapcat identity (assoc opts :max-per-predictor per-predictor)))
        candidates
        (vec (for [t (range trials)]
               (let [trial-seed (+ (long seed) t)
                     params (update-vals pool
                                         (fn [demos]
                                           {:demos (vec (take max-bootstrapped
                                                              (if (zero? t)
                                                                demos
                                                                (shuffle-seeded demos trial-seed))))}))]
                 {:trial t :seed trial-seed :params params})))
        ;; two trials drawing the same demo set are one candidate: the pool can
        ;; be smaller than a subset, and evaluating the same thing twice spends
        ;; the shared budget to learn nothing
        distinct-candidates (vec (map first (vals (group-by #(get-in % [:params predictor-id :demos])
                                                            candidates))))]
    {:candidates distinct-candidates
     :report (merge report {:optimizer :bootstrap-random-search
                            :trials trials
                            :evaluated (count distinct-candidates)
                            :collapsed (- (count candidates) (count distinct-candidates))
                            :seed seed
                            :max-bootstrapped max-bootstrapped
                            :pool (update-vals pool count)})}))

;; --- instruction-propose ---------------------------------------------------------------

(defn- mean [xs] (if (seq xs) (/ (reduce + 0.0 xs) (count xs)) 0.0))

(defn front
  "The Pareto front of `pool` by example: each entry whose `:scores`, one an
  example, no other entry equals everywhere and beats somewhere. Instructions
  that alone answer one example stay, though their mean is lower. Equal scores
  keep both. (`improve/front` is the same choice over a run's archive.)"
  [pool]
  (let [beats? (fn [a b] (and (every? true? (map >= a b)) (boolean (some true? (map > a b)))))]
    (filterv (fn [m] (not-any? #(beats? (:scores %) (:scores m)) pool)) pool)))

(defn instruction-propose
  "Instructions rewritten from the examples they fail (byj-60wn.23) — the
  `instruction-propose` of brainyard's design, which it never built, in GEPA's
  shape: reflect on failures, keep a Pareto front by example.

  `student` is `(fn [instructions]) → program`. `propose` is asked once a
  trial with `{:instructions :failures :tried}` and answers as a program does,
  its outputs `:instructions` (blank: nothing to change) and `:cause`. Both are
  the caller's, so this knows no prompt and no model.

  The instructions in force are scored on the whole of `trainset`. Then each
  trial takes a parent from the front — the fewest children, then the higher
  mean, then the older — shows `propose` some of what it fails, and scores what
  comes back on those first: only a rewrite that does better there is run on
  the rest of train. A failure is an example with a label scored under
  `:threshold`, or a reply that could not be used; a call the provider failed
  says nothing of the instructions and is not shown.

  **Selection is NOT here**, as in `bootstrap-random-search`: train scores
  choose what is worth a val row, and `evaluate/select-best` decides on val.
  `:candidates` are those of the front whose mean on train is over that of the
  instructions in force, the best first. None is a normal end.

  opts: `:trials` (4), `:failures` shown a trial (3), `:max-candidates` (2),
  `:threshold` (1.0), `:seed` (0), `:parallel` (1), and `:max-calls`,
  `:max-tokens`, `:max-usd` (`evaluate/over-budget`), which hold all of it, the
  proposer's calls included.

  Returns `{:candidates [{:trial :params}] :report {…}}`; the report's `:tried`
  has a row a trial with its `:outcome`: `:measured` on all of train,
  `:no-better` on what it was shown, `:repeated`, `:none`, `:error` or
  `:cut-off`. `:stopped` is why it ended before its last trial, or nil."
  [student propose predictor-id instructions trainset metric
   & {:keys [trials failures max-candidates threshold seed parallel]
      :or {trials 4 failures 3 max-candidates 2 threshold 1.0 seed 0 parallel 1}
      :as opts}]
  (let [train (vec trainset)
        {:keys [max-calls max-tokens max-usd] :as caps} (select-keys opts [:max-calls :max-tokens :max-usd])
        pay (fn [spent {:keys [calls tokens cost unpriced]}]
              (-> spent
                  (update :calls + calls)
                  (update :tokens #(merge-with + % tokens))
                  (update :cost + cost)
                  (update :unpriced + unpriced)))
        left (fn [{:keys [calls tokens cost unpriced]}]
               (cond-> {:unpriced-before unpriced}
                 max-calls (assoc :max-calls (- max-calls calls))
                 max-tokens (assoc :max-tokens (- max-tokens (:in tokens) (:out tokens)))
                 max-usd (assoc :max-usd (- max-usd cost))))
        ;; `text` on the examples at `idxs`, each row with its place in train
        measure (fn [spent text idxs]
                  (if (empty? idxs)
                    {:spent spent :rows []}
                    (let [r (apply ev/evaluate (student text) (mapv train idxs) metric
                                   (mapcat identity (assoc (left spent) :parallel parallel)))]
                      {:spent (pay spent r) :stopped (:stopped r)
                       :rows (mapv #(assoc %1 :index %2) (:per-example r) idxs)})))
        entry (fn [trial text rows]
                (let [rows (vec (sort-by :index rows)) scores (mapv :score rows)]
                  {:trial trial :instructions text :rows rows :scores scores :score (mean scores)}))
        failing (fn [{:keys [rows]}]
                  (filterv (fn [{:keys [index score error error-class]}]
                             (and (< score (double threshold))
                                  (if error (= :malformed error-class) (seq (:labels (train index))))))
                           rows))
        next-parent (fn [pool tried]
                      (let [children (frequencies (map :parent tried))]
                        (first (sort-by (fn [{:keys [trial score]}] [(get children trial 0) (- score) trial])
                                        (filter (comp seq failing) (front pool))))))
        ask (fn [parent shown tried]
              (try (propose {:instructions (:instructions parent)
                             :failures (mapv (fn [{:keys [index score outputs error]}]
                                               (let [{:keys [inputs labels]} (train index)]
                                                 (cond-> {:inputs inputs :score score}
                                                   (seq labels) (assoc :expected labels)
                                                   outputs (assoc :got outputs)
                                                   error (assoc :error error))))
                                             shown)
                             :tried (vec (for [r tried :when (and (= (:trial parent) (:parent r)) (:after r))]
                                           (select-keys r [:instructions :before :after])))})
                   (catch Throwable e
                     {:error (or (ex-message e) (str e)) :fatal? (:fatal? (ex-data e)) :trace (:trace (ex-data e))})))
        ;; one trial: {:spent :row}, with :stopped, and :kept when it was scored on all of train
        try-one (fn [t pool tried spent parent]
                  (let [shown (vec (take failures (shuffle-seeded (failing parent) (+ (long seed) t))))
                        {:keys [result trace error fatal?]} (ask parent shown tried)
                        spent (pay spent (merge {:calls (max 1 (count trace)) :tokens (ev/trace-usage trace)}
                                                (if trace (ev/trace-cost trace) {:cost 0.0 :unpriced 1})))
                        text (str/trim (str (get-in result [:outputs :instructions])))
                        row {:trial t :parent (:trial parent) :shown (mapv :index shown)
                             :cause (get-in result [:outputs :cause])}]
                    (cond
                      error {:spent spent :stopped (when fatal? :fatal) :row (assoc row :outcome :error :why error)}
                      (str/blank? text) {:spent spent :row (assoc row :outcome :none)}
                      (some #(= text (:instructions %)) (concat pool tried)) {:spent spent :row (assoc row :outcome :repeated)}
                      :else
                      (let [before (mean (map :score shown))
                            row (assoc row :instructions text :before before)
                            {:keys [spent stopped rows]} (measure spent text (mapv :index shown))
                            after (mean (map :score rows))]
                        (cond
                          stopped {:spent spent :stopped stopped :row (assoc row :outcome :cut-off)}
                          (<= after before) {:spent spent :row (assoc row :after after :outcome :no-better)}
                          :else
                          (let [row (assoc row :after after)
                                more (measure spent text (vec (remove (set (map :index shown)) (range (count train)))))]
                            (if (:stopped more)
                              {:spent (:spent more) :stopped (:stopped more) :row (assoc row :outcome :cut-off)}
                              (let [e (entry t text (into rows (:rows more)))]
                                {:spent (:spent more) :kept e :row (assoc row :outcome :measured :score (:score e))}))))))))
        start (measure {:calls 0 :tokens {:in 0 :out 0} :cost 0.0 :unpriced 0} instructions (vec (range (count train))))
        base (entry 0 instructions (:rows start))]
    (loop [t 1, pool [base], tried [], spent (:spent start), stopped (:stopped start)]
      (let [parent (when-not stopped (next-parent pool tried))
            end (cond stopped stopped
                      (> t trials) :through
                      (nil? parent) :no-failures
                      :else (ev/over-budget spent caps))]
        (if end
          {:candidates (->> (front pool)
                            (filter #(> (:score %) (:score base)))
                            (sort-by (juxt (comp - :score) :trial))
                            (take max-candidates)
                            (mapv (fn [e] {:trial (:trial e) :params {predictor-id {:instructions (:instructions e)}}})))
           :report (merge spent {:optimizer :instruction-propose
                                 :train (count train)
                                 ;; cut short, what never ran is no failure
                                 :train-score (when-not (:stopped start) (:score base))
                                 :failing (when-not (:stopped start) (count (failing base)))
                                 :trials trials :failures failures :seed seed
                                 :tried tried
                                 :stopped (when-not (= :through end) end)})}
          (let [{:keys [row kept stopped] paid :spent} (try-one t pool tried spent parent)]
            (recur (inc t) (cond-> pool kept (conj kept)) (conj tried row) paid stopped)))))))
