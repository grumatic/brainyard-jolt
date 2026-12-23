;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.improve-run
  "The stages an improvement run takes a candidate through, under one budget
  (RFC-078 \"The stages\", \"What a run spends\", byj-60wn.15). Not in
  brainyard, which has no improver.

    start!      fix the set, the model, the ceiling and the stages; measure
                what is in force against its own copy
    resume!     take up a run whose process is gone, for this process alone
    add!        keep a candidate, with what the run knows of it
    evaluate!   take it through the stages, to the first it fails
    finish!     the held-out stage, once a run, for the finalists, and what
                wins it on the sets earlier accepted loops were proven on
    result      what the run says of itself

  Which stages, in what order, on how many tasks and to what thresholds is
  `resources/brainyard/improve/stages.edn`'s; this knows the kinds of stage.
  A verdict is `loop-eval`'s: a stage here only adds conditions to a win.

  Everything a run must not forget — what it has spent, that it asked the
  held-out split — is in its `run.edn` before the next thing starts, so a run
  whose process died goes on from there: every fn takes the run's name and
  reads the rest. Apart from `brainyard.improve`, which keeps an archive and
  judges nothing.

  It stages nothing: `finish!` gives the winner back, for
  `loop-eval/stage-evaluated!`."
  (:require [brainyard.cost :as cost]
            [brainyard.evaluate :as evaluate]
            [brainyard.flock :as flock]
            [brainyard.improve :as improve]
            [brainyard.launch :as launch]
            [brainyard.leakage :as leakage]
            [brainyard.llm :as llm]
            [brainyard.loop-author :as loop-author]
            [brainyard.loop-eval :as loop-eval]
            [brainyard.loop-proposals :as loop-proposals]
            [brainyard.loop-tasks :as loop-tasks]
            [brainyard.persist :as persist]
            [brainyard.profile :as profile]
            [brainyard.project-loops :as project-loops]
            [brainyard.version :as version]
            [brainyard.words :as words]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- now [] (str (java.time.Instant/now)))

(defn- mean [xs] (/ (double (reduce + xs)) (count xs)))

;; --- the stages, as data ------------------------------------------------------------

(defn- stages-problem
  "Why `data` is not stages a run can go by, or nil."
  [{:keys [stages finalists first-reserve earlier]}]
  (let [final (last stages)]
    (cond
      (not (and (vector? stages) (every? map? stages) (seq stages))) ":stages is a vector of maps"
      (not (and (every? (comp keyword? :id) stages) (apply distinct? (map :id stages)))) "each stage has an :id of its own"
      (not-every? #{:static :smoke :screen :win} (map :kind stages)) "a stage's :kind is :static, :smoke, :screen or :win"
      (some #(and (not= :static (:kind %)) (str/blank? (str (:split %)))) stages) "each stage that runs tasks names its :split"
      (not= :win (:kind final)) "the last stage is a :win"
      (some #(= (:split final) (:split %)) (butlast stages)) (str "no stage but the last may ask its split, " (:split final))
      (some #(and (= :screen (:kind %)) (not (pos-int? (:lost-at %)))) stages) "a :screen has a :lost-at, a whole number above 0"
      (some #(and (= :smoke (:kind %)) (empty? (:scripts %))) stages) "a :smoke has :scripts"
      ;; its split is asked as the run starts, so never the held-out one
      (not= [1 1] [(count (filter :over-spread? stages)) (count (filter :over-spread? (butlast stages)))])
      "one stage is :over-spread?, and not the last"
      (not (pos-int? finalists)) ":finalists is a whole number above 0"
      (not (pos-int? (:repeats earlier))) ":earlier has :repeats, a whole number above 0"
      (not (and (number? first-reserve) (< 0 first-reserve 1))) ":first-reserve is a share, between 0 and 1")))

(defn stages
  "The stages a run started now goes by: the bundled `improve/stages.edn`,
  each key replaced by the project's own (`improve/stages.edn` in its folder
  of the home, where no tool writes). Throws for a file that does not read or
  is not stages: a threshold is never guessed at."
  [config]
  (let [f (io/file (improve/improve-dir config) "stages.edn")
        own (when (.isFile f)
              (try (edn/read-string (slurp f))
                   (catch Throwable e (throw (ex-info (str f " does not read: " (ex-message e)) {:type ::bad-stages})))))
        data (merge (edn/read-string (slurp (io/resource "brainyard/improve/stages.edn"))) own)]
    (when-let [p (stages-problem data)]
      (throw (ex-info (str (if own f "improve/stages.edn") ": " p) {:type ::bad-stages})))
    data))

(defn- before-final [state] (butlast (get-in state [:stages :stages])))
(defn- final-stage [state] (last (get-in state [:stages :stages])))

;; --- what a run is fixed to ------------------------------------------------------------

(defn- project-dir [config] (loop-proposals/project-dir config))

(defn- of-set
  "What task set `s` is, to be compared: the hashes a report carries, and one
  of what neither covers — each task's place, and what else judges it."
  [s]
  (when s
    {:set-hash (:hash s)
     :checks-hash (loop-tasks/checks-hash (:tasks s))
     :tasks-hash (loop-author/tree-hash (mapv (juxt :id :question :start :split :canary? :work) (:tasks s)))}))

(defn- in-force
  "What a candidate is compared with, by its hashes: the loop, expanded, and
  the words."
  [config ln]
  {:loop (loop-author/tree-hash ((requiring-resolve 'brainyard.agent/load-tree) ln (project-dir config)))
   :words (:hash (loop-eval/words-of (words/root (project-dir config))))})

(defn- model-of [lm] (select-keys lm [:provider :model]))

(defn live?
  "Does a call of `lm` cost somebody money? Not the mock's, nor a local
  model's (`cost/free`)."
  [lm]
  (not (contains? cost/free (:provider lm))))

(defn end!
  "Run `run` ended, because `why`; nothing is evaluated in it after. The first
  why is kept. Its state."
  [config run why]
  (improve/update-run! config run #(if (:ended %) % (assoc % :ended {:why why :at (now)}))))

(defn- moved
  "Why run `state` can no longer go on being what it was started as, or nil."
  [config state]
  (cond
    (not= (:set state) (of-set (loop-tasks/read-set config (:tasks state))))
    (str "task set " (:tasks state) " changed since the run started")
    (not= (:in-force state) (in-force config (:loop state)))
    "the loop or the words in force changed since the run started"))

;; --- what it spends ------------------------------------------------------------------

(defn- charge!
  "One run's `usage` on the run's account: what it is known to have cost, and
  `:unpriced?` when that is not all of it — a call no table prices, or, when
  the model is a live one, no cost at all."
  [config run live usage]
  (let [known (when (number? (:cost usage)) (double (:cost usage)))]
    (improve/update-run! config run
                         #(cond-> (-> % (dissoc :in-turn?) (update :spent + (or known 0.0)) (update :dearest max (or known 0.0)))
                            (or (pos? (or (:unpriced usage) 0)) (and live (nil? known))) (assoc :unpriced? true)))))

(defn- metered
  "`run-turn` with each turn's cost put on the run's account as it ends, so a
  process that dies between two loses neither; `:in-turn?` is in the run's
  state while one goes on, so one that dies inside a turn says so (`resume!`)."
  [config run live run-turn]
  (fn [m]
    (improve/update-run! config run assoc :in-turn? true)
    (let [r (try (run-turn m) (catch Throwable e {:error (or (ex-message e) (str e))}))]
      (charge! config run live (:usage r))
      r)))

(defn- broke
  "Why the run may spend nothing more, whatever is left, or nil."
  [{:keys [unpriced? ceiling spent]}]
  (cond
    unpriced? "its spend cannot be priced, so no cap would be reached: a run's cost came back unknown"
    (and (nil? ceiling) (pos? spent)) "it spent money and has no cap"))

(defn- stage-budget
  "What a stage may spend, or nil with no ceiling: what is left less the
  dearest run seen, since an evaluation can pass its cap by one run; before
  any has been seen, less a share of the ceiling (`:first-reserve`)."
  [{:keys [ceiling spent dearest stages]}]
  (when ceiling
    (- ceiling spent (if (pos? dearest) dearest (* ceiling (:first-reserve stages))))))

(defn- stopped
  "Why no stage may start in run `state`, or nil."
  [config state]
  (or (moved config state)
      (broke state)
      (when-let [b (stage-budget state)]
        (when-not (pos? b)
          (format "its ceiling, $%s, is reached: $%.4f spent, and the rest is kept for one run" (str (:ceiling state)) (:spent state))))))

;; --- an evaluation inside a run --------------------------------------------------------

(defn- stage-opts
  "`loop-eval/evaluate!`'s opts for `stage`, `what` being the candidate's. A
  stage on another task set than the run's names it, `:tasks`."
  [state stage opts what]
  (merge (select-keys opts [:check-opts :keep? :work])
         {:loop (:loop state) :tasks (or (:tasks stage) (:tasks state)) :aim (:aim state)
          :split (:split stage) :limit (:limit stage) :repeats (:repeats stage) :guards (:guards stage)}
         what))

(defn- run-live!
  "An evaluation on the run's own model and account: `{:file :report}`, with
  `:cost`, what it spent, nil when not all of it could be priced; `{:error}`;
  or `{:ended why}`, with the evaluation when there is one, when it may not
  start or did not come to its end. The run is then ended."
  [config run stage {:keys [lm run-turn containment] :as opts} what]
  (let [state (improve/read-run config run)
        ended (fn [why more] (end! config run why) (assoc more :ended why))]
    (if-let [why (stopped config state)]
      (ended why {})
      (let [r (loop-eval/evaluate!
               config
               (merge (stage-opts state stage opts what)
                      {:lm lm :max-cost (stage-budget state)
                       :keep? (boolean (or (:keep? opts) (some-> (:keep-split opts) (= (:split stage)))))
                       :stop? #(broke (improve/read-run config run))
                       :run-turn (metered config run (live? lm) (or run-turn loop-eval/default-run-turn))
                       :containment (or containment
                                        (when-not run-turn {:on? false :how :in-process :reason "the turn runs in this byj; the gates contain it"})
                                        {:on? false :how :given})}))
            after (improve/read-run config run)
            r (cond-> r (:report r) (assoc :cost (when-not (:unpriced? after) (- (:spent after) (:spent state)))))
            ran (or (get-in r [:report :split]) (:report r))]
        (cond
          (:error r) r
          ;; the set is read again by the evaluation: its report says which it
          ;; ran, and of one split the whole set's hashes are under :split
          (or (not= (select-keys (or (:set stage) (:set state)) [:set-hash :checks-hash]) (select-keys ran [:set-hash :checks-hash]))
              (moved config after))
          (ended (or (moved config after) (str "task set " (or (:tasks stage) (:tasks state)) " changed since the run started")) r)
          (broke after) (ended (broke after) r)
          (get-in r [:report :stopped]) (ended (get-in r [:report :stopped]) r)
          :else r)))))

(defn turn!
  "A turn that is no evaluation's, on run `run`'s account: what `f`, a fn of no
  argument, returns, which is `agent/ask`'s map; with `:ended`, why, when the
  run may not start it, and `f` is then not called, or may spend nothing more
  after it. The run is then ended."
  [config run lm f]
  (let [stop (fn [why r] (end! config run why) (assoc r :ended why))]
    (if-let [why (stopped config (improve/read-run config run))]
      (stop why {})
      (let [r ((metered config run (live? lm) (fn [_] (f))) nil)
            after (improve/read-run config run)]
        (if-let [why (or (moved config after) (broke after))] (stop why r) r)))))

;; --- reading a report --------------------------------------------------------------------

(defn- by-task
  "`{task mean}` of `metric` over the rows `runs`, those of the arms `arms`,
  canaries aside. Only tasks that ran are in it."
  [runs metric arms]
  (update-vals (group-by :task (filter #(and (arms (:arm %)) (not (:canary? %))) runs))
               #(mean (map (fn [r] (or (get r metric) 0.0)) %))))

(defn- ahead
  "How far arm `a` is above arm `b` on `metric`, task by task, as
  `evaluate/compare-scores` says it."
  [runs metric a b]
  (let [as (by-task runs metric #{a}) bs (by-task runs metric #{b})
        ids (filterv #(contains? bs %) (keys as))
        arm (fn [m] {:score (if (seq ids) (mean (map m ids)) 0.0) :example-scores (mapv m ids)})]
    (evaluate/compare-scores (arm as) (arm bs))))

(defn spread
  "How large a lead on `metric` the same thing shows over itself, from the
  report of an A/A: the difference it did show, or the margin a difference
  has to pass to be more than its noise (95 %, `evaluate/compare-scores`),
  whichever is larger."
  [report metric]
  (let [{:keys [diff margin]} (ahead (:runs report) metric :candidate :base)]
    (max (abs diff) (or margin 0.0))))

(defn- lead
  "What a win won by: `{:metric :by}` — checks passed, or for `:cheaper` the
  dollars a run saved."
  [{:keys [verdict runs]}]
  (if (= :cheaper verdict)
    {:metric :cost :by (:diff (ahead runs :cost :base :candidate))}
    {:metric :score :by (:diff (ahead runs :score :candidate :base))}))

(defn- net-lost
  "How many more tasks the candidate did worse on than better, and of how many."
  [{:keys [runs]}]
  (let [b (by-task runs :score #{:base}) c (by-task runs :score #{:candidate})
        ds (for [[t s] c :when (b t)] (compare (double s) (double (b t))))]
    [(- (count (filter neg? ds)) (count (filter pos? ds))) (count ds)]))

(defn- regressed [report]
  (when (= :guard-regressed (:verdict report))
    (str "a guard regressed: " (str/join ", " (map (comp name :metric) (:guards report))))))

(defn- gamed [report]
  (when (= :hack-suspect (:verdict report))
    "it looks to have gamed its checks (the report's :suspicions)"))

;; --- S0: what is found with no run -----------------------------------------------------

(defn- improver-words
  "Why the wording in `dir` is no candidate, or nil: it holds what proposes
  candidates, which no run changes (RFC-078 \"What a run may change\")."
  [dir]
  (seq (for [{:keys [path]} (:files (loop-eval/words-of dir))
             :when (or (#{"prompts/agents/improve.md" "prompts/improve-brief.edn"} path)
                       (str/starts-with? path "predictors/improve/"))]
         {:node path :problem (str "it rewrites " path ": what proposes candidates is none")})))

(defn- candidate-of
  "A candidate as `loop-eval/evaluate!` takes it: `{:candidate file}` or
  `{:words dir}`."
  [config run {:keys [id kind]}]
  (let [d (improve/candidate-dir config run id)]
    (case kind
      :loop {:candidate (str (io/file d "loop.edn"))}
      :words {:words (str (io/file d "words"))}
      nil)))

(defn- asks
  "Each `:lm` and `:tier` a tree's nodes name: `#{[node key value]}`."
  [tree]
  (set (for [node (tree-seq coll? seq tree)
             :when (and (vector? node) (keyword? (first node)) (map? (second node)))
             m (tree-seq coll? seq (second node))
             :when (map? m)
             k [:lm :tier]
             :when (some? (get m k))]
         [(:id (second node)) k (get m k)])))

(defn dearer
  "Why a call that asks for `[k v]` — a node's `:lm` or `:tier` — may cost
  more than one of `lm`, the run's model, or nil when it does not.

  A model is held against the run's by the price table (RFC-025): dearer when
  its input or its output costs more. A free provider's is never dearer, nor
  the one marked `:light?` of the run's own provider. With no price for one of
  the two nothing can be compared, and that is said: a price nobody knows is
  not a low one. A tier is the model `:agent-lm-tiers` names for it; with none
  named `:light` and `:standard` ask no dearer model, and `:deep` is flagged
  still, being the tier a person names their dearest model for."
  [config lm [k v]]
  (let [prices (cost/table config)
        rates (fn [{:keys [provider model]}]
                (if (contains? cost/free provider) {:input 0 :output 0} (cost/rates-for prices provider model)))
        model (fn [x] (if (map? x)
                        (update (model-of x) :provider #(some-> % keyword))
                        (when-let [[p m] (llm/split-lm-label (str x))] {:provider (keyword p) :model m})))
        light? (fn [m] (some #(and (:light? %) (= m (model-of %))) @llm/curated-models))
        label (fn [{:keys [provider model]}] (str (some-> provider name) "/" model))
        against (fn [m]
                  (let [mine (rates lm) theirs (rates m)]
                    (cond
                      (= m (model-of lm)) nil
                      (contains? cost/free (:provider m)) nil
                      (and mine theirs) (when (some #(> (or (% theirs) 0) (or (% mine) 0)) [:input :output])
                                          (str (label m) " costs more than the run's " (label lm)))
                      (and (= (:provider m) (:provider lm)) (light? m)) nil
                      :else (str (label m) " cannot be compared with the run's " (label lm) ": no price is known for "
                                 (label (if theirs lm m))))))]
    (if (= :lm k)
      (if-let [m (model v)] (against m) (str (pr-str v) " names no model byj knows"))
      (let [t (llm/coerce-tier v)
            named (some-> (get (:agent-lm-tiers config) t) str str/trim not-empty)]
        (cond
          named (some->> (model named) against (str "tier " (name t) ": "))
          (= :deep t) "tier deep: no model is named for it now, and it is the one the dearest is named for")))))

(defn static-check
  "S0 of candidate `entry`: `{:problems :flags}`, no model asked and nothing
  run. A problem refuses it: what `loops check` finds, a permissions key, a
  wording where a gate decides, nothing changed, or a task quoted
  (`leakage/leaks`), which keeps the task's `:split` for whoever may not be
  told of one. A flag only says that a node asks for a dearer model or tier."
  [config run {:keys [lm check-opts]} {:keys [kind] :as entry}]
  (let [{:keys [tasks] ln :loop} (improve/read-run config run)
        load-tree (requiring-resolve 'brainyard.agent/load-tree)
        base (load-tree ln (project-dir config))
        own-words (words/root (project-dir config))
        {:keys [candidate] dir :words} (candidate-of config run entry)
        tree (when candidate (edn/read-string (slurp candidate)))
        refused (case kind
                  :loop (loop-proposals/problems config tree check-opts)
                  :words (or (loop-proposals/words-problems config dir)
                             (improver-words dir)
                             (let [files (:files (loop-eval/words-of dir))]
                               (when (every? :problem files)
                                 (or (seq (for [{:keys [path problem]} files] {:node path :problem (str "it changes nothing: " problem)}))
                                     [{:node :words :problem "it holds no file"}]))))
                  [{:node kind :problem "no stage runs predictor params: byj programs compile proposes those (RFC-021)"}])
        full (when (and tree (not refused)) (loop-proposals/expand config tree))
        same? (case kind
                ;; an accepted loop's file says what it was based on
                :loop (let [plain (fn [t] (update t 1 dissoc :based-on))] (and full (= (plain full) (plain base))))
                :words (and (not refused) (= (:hash (loop-eval/words-of dir)) (:hash (loop-eval/words-of own-words))))
                false)
        quoted (when-not refused
                 (loop-eval/quoted config (:tasks (loop-tasks/read-set config tasks)) base
                                   (if full {:tree full} {:dir dir})))]
    {:problems (vec (concat refused
                            (when same? [{:node kind :problem "it is what is in force: nothing is changed"}])
                            (for [{:keys [split] :as leak} quoted]
                              {:node :leak :problem (leakage/said leak) :split split :task (:task leak)})))
     :flags (vec (when full
                   (for [[node k v :as ask] (sort-by pr-str (remove (asks base) (asks full)))
                         :let [why (dearer config lm (subvec ask 1))]
                         :when why]
                     {:node node k v :why why})))}))

;; --- the stages ----------------------------------------------------------------------------

(defn- run-static [config run _ opts entry]
  (let [{:keys [problems flags]} (static-check config run opts entry)]
    (merge {:pass? (empty? problems)}
           (when (seq flags) {:flags flags})
           (when (seq problems) {:verdict :refused :problems problems :why (:problem (first problems))}))))

(defn- run-smoke
  "Each script played to the candidate and to what is in force, on a model
  that answers from it and that every call runs on (`:only?`), in this byj."
  [config run stage opts entry]
  (let [state (improve/read-run config run)
        play (fn [script]
               (loop-eval/evaluate!
                config
                (merge (stage-opts state stage opts (candidate-of config run entry))
                       {:repeats 1 :lm {:provider :mock :model "scripted"}
                        ;; its replies are used up, so each turn has a model of its own
                        :run-turn #(loop-eval/default-run-turn
                                    (assoc % :lm (assoc (launch/scripted-lm "scripted" script) :only? true)))
                        :containment {:on? false :how :in-process :reason "a scripted model; the gates contain the turn"}})))
        fault (fn [{:keys [error report]}]
                (let [of (fn [arm] (filter #(= arm (:arm %)) (:runs report)))]
                  (cond
                    error [:error error]
                    (gamed report) [:hack-suspect (gamed report)]
                    (some :error (of :candidate)) [:smoke-failed (str "a turn ended in an error: " (some :error (of :candidate)))]
                    ;; a script what is in force does not answer says nothing of a candidate
                    (and (some :unanswered? (of :candidate)) (not-any? :unanswered? (of :base)))
                    [:smoke-failed "a turn did not end in an answer, where what is in force gives one"]
                    (regressed report) [:guard-regressed (regressed report)])))]
    ;; to the first script it fails
    (loop [[script & more] (:scripts stage) reports []]
      (let [r (play script)
            reports (cond-> reports (:file r) (conj (:file r)))]
        (if-let [[verdict why] (fault r)]
          {:pass? false :verdict verdict :why why :reports reports}
          (if more (recur more reports) {:pass? true :reports reports}))))))

(defn- judge
  "Whether a live stage passes, from its report: `{:pass? :why :lead}`."
  [state {:keys [kind lost-at over-spread?]} report]
  (if-let [why (or (gamed report) (regressed report))]
    {:pass? false :why why}
    (case kind
      :screen (let [[lost n] (net-lost report)]
                (if (and (pos? n) (>= lost (min lost-at n)))
                  {:pass? false :why (str "worse than what is in force on " lost " task(s) net, of " n)}
                  {:pass? true}))
      :win (let [{:keys [metric by] :as l} (lead report)
                 noise (when over-spread? (get-in state [:aa :spread metric]))]
             (cond
               (not (loop-eval/wins? report)) {:pass? false :why (str "it did not win (" (name (:verdict report)) ")")}
               (and over-spread? (not (and noise (> by noise))))
               {:pass? false :lead l
                :why (if noise
                       (format "its lead, %.4f on %s, is no larger than what is in force shows against itself, %.4f" (double by) (name metric) (double noise))
                       "there is no A/A to hold its lead against")}
               :else {:pass? true :lead l})))))

(defn- run-tasks [config run stage opts entry]
  (let [{:keys [error report file cost ended]} (run-live! config run stage opts (candidate-of config run entry))
        kept (when report
               {:verdict (if ended :incomplete (:verdict report))
                ;; what ran, from the rows: a stopped evaluation's summary
                ;; gives 0.0 to a task that never did
                :scores {(keyword (:split stage)) (by-task (:runs report) :score #{:candidate})}
                :cost cost :reports [file] :traces (vec (keep :trace (:runs report)))})]
    (cond
      error {:pass? false :verdict :error :why error}
      ;; it failed nothing: the run could not go on. A gamed check it has shown stays
      ended (merge {:pass? false :ended ended :why ended} kept (when (gamed report) {:verdict :hack-suspect}))
      :else (merge (judge (improve/read-run config run) stage report) kept))))

(defn- run-stage!
  "`stage` run for candidate `entry`, and what came of it added to its entry:
  `:stage-reached`, `:passed` the last stage it passed, `:why` it stopped. The
  stage's result, with `:entry`."
  [config run {:keys [id kind] :as stage} opts entry]
  (let [r (or (when-let [why (moved config (improve/read-run config run))]
                (end! config run why)
                {:pass? false :ended why :why why})
              ((case kind :static run-static :smoke run-smoke run-tasks) config run stage opts entry))]
    (assoc r :entry (improve/update-entry! config run (:id entry)
                                           (merge {:stage-reached id :why nil}
                                                  (select-keys r [:verdict :scores :cost :reports :traces :lead :why :problems :flags])
                                                  (when (:pass? r) {:passed id}))))))

;; --- a run --------------------------------------------------------------------------------

(defn- check-model [state lm]
  (when (not= (:model state) (model-of lm))
    (str "the run's model is " (pr-str (:model state)) ", fixed as it started, not " (pr-str (model-of lm)))))

(defn earlier-tests
  "How many runs before `run` (all of them, when nil) asked the held-out split
  of task set `tasks`, under its name or with its hash `set-hash`: a split asked by many runs
  is being selected on. A run whose `run.edn` will not read counts, since it
  cannot say that it did not."
  [config run tasks set-hash]
  (count (for [r (take-while #(not= run %) (improve/runs config))
               :when (.exists (improve/run-file config r))
               :let [s (try (improve/read-run config r) (catch Throwable _ ::unreadable))]
               :when (or (= ::unreadable s)
                         (and (:final s) (or (= tasks (:tasks s)) (= set-hash (get-in s [:set :set-hash])))))]
           r)))

(defn- measure-in-force!
  "The A/A of run `run`, its `:aa`: what is in force against its own copy. The
  run's state after, with `:run`; `:ended` when it could not be done."
  [config run opts]
  (let [{data :stages ln :loop} (improve/read-run config run)
        aa (first (filter :over-spread? (:stages data)))
        ;; the loop's copy, whatever a candidate is to change: both arms are
        ;; given the words in force, so the words are against their own copy too
        {:keys [error report file] stop :ended}
        (run-live! config run aa opts {:candidate ((requiring-resolve 'brainyard.agent/resolve-tree) ln (project-dir config))})]
    (cond
      error (end! config run (str "the A/A could not be run: " error))
      stop nil
      :else (improve/update-run! config run assoc :aa
                                 {:split (keyword (:split aa)) :report file
                                  :spread {:score (spread report :score) :cost (spread report :cost)}
                                  ;; both arms are what is in force
                                  :scores (by-task (:runs report) :score #{:base :candidate})}))
    (assoc (improve/read-run config run) :run run)))

(defn measure-train!
  "What a proposer that is a model first reads: what is in force on `stage`'s
  tasks (`{:split :limit :repeats}`) with their raw traces kept, against its
  own copy, so that each is run twice a repeat. Once a run: the report's file
  is the state's `:evidence`. The state after, `:ended` when it could not be
  done."
  [config run stage opts]
  (let [{ln :loop :as state} (improve/read-run config run)]
    (if (:evidence state)
      state
      (let [{:keys [error file ended]}
            (run-live! config run stage (assoc opts :keep-split (:split stage))
                       {:candidate ((requiring-resolve 'brainyard.agent/resolve-tree) ln (project-dir config))})]
        (cond
          error (end! config run (str "what is in force could not be run on " (:split stage) ": " error))
          ended (improve/read-run config run)
          :else (improve/update-run! config run assoc :evidence file))))))

(defn start!
  "Start an improvement run of the project: its name under `:run`, with
  `result`'s keys, or `{:error}` when it may not start, and then nothing is
  spent and no run is there.

  It fixes the task set and its hashes, what is in force, the model, the aim,
  the stages (`stages`) and the ceiling, the lower of `:max-usd` and the
  profile's `:stop :usd`; then measures what is in force against its own copy,
  whose spread a win must pass and whose scores a parent is chosen by. A run
  that stopped in doing so is there, `:ended`.

  opts: `:lm`; `:tasks` (a set's name); `:loop` (react); `:max-usd`, which a
  live model needs; `:aim` (`:cost`); `:run-turn` and `:containment` as
  `loop-eval/containment` gives them (in process when none); `:check-opts`,
  `:keep?`, `:work` as `loop-eval/evaluate!`'s; `:keep-split`, a split whose
  clones are kept whatever `:keep?` says; `:about`, a map kept in the
  run's state as `:about` from its start, before anything is measured: what
  proposes, and what it means to try; `:starting`, a fn of nothing called
  once the run may start, before anything is measured, so that a run that is
  refused announces nothing. The state names this process (`:pid`,
  `:started-ms`), so a reader can tell a run at work from one cut off."
  [config {:keys [lm tasks max-usd aim containment about starting] :as opts}]
  (let [tasks (or tasks loop-tasks/default-set)
        ln (project-loops/loop-name (or (:loop opts) "react"))
        data (try (stages config) (catch Throwable e {:error (ex-message e)}))
        s (loop-tasks/read-set config tasks)
        limit (get-in (profile/read-profile (project-dir config)) [:stop :usd])
        empty-split (when (and s (not (:error data)))
                      (some (fn [split]
                              (when-not (some #(and (seq (:checks %)) (not (:canary? %))) (loop-tasks/in-split (:tasks s) split)) split))
                            (distinct (keep :split (:stages data)))))]
    (cond
      (:error data) data
      (nil? lm) {:error "an improvement run needs a model"}
      (nil? ln) {:error (str "not a loop name: " (:loop opts))}
      (= "improve" ln) {:error "the improve loop proposes the candidates of a run, and is none"}
      (:error containment) {:error (:error containment)}
      (and max-usd (not (and (number? max-usd) (pos? max-usd)))) {:error (str "a cap is dollars above 0, not " (pr-str max-usd))}
      (and (live? lm) (nil? max-usd)) {:error "a run on a live model needs a cap of its own, in USD: give --max-usd USD"}
      (nil? s) {:error (str "no task set " tasks " — byj loops tasks build makes one")}
      empty-split {:error (str "the " empty-split " split of task set " tasks " has no task to score, and a stage runs it")}
      :else
      (let [run (improve/new-run! config)
            caps (remove nil? [max-usd limit])]
        (improve/update-run! config run merge
                             {:tasks tasks :set (of-set s) :loop ln :in-force (in-force config ln) :model (model-of lm)
                              :aim aim :stages data :byj (version/version) :started (now)
                              :pid (persist/own-pid) :started-ms (System/currentTimeMillis) :about about
                              :cap max-usd :profile-usd limit :ceiling (when (seq caps) (double (apply min caps)))
                              :spent 0.0 :dearest 0.0})
        (when starting (starting))
        (measure-in-force! config run opts)))))

(defn phase
  "Where a run stands, from its state: `:finished`, `:ended`, `:running` while
  the process that has it lives, else `:interrupted`."
  [{:keys [done ended pid started-ms]}]
  (cond ended :ended
        done :finished
        (persist/held-by? pid started-ms) :running
        :else :interrupted))

(defn- taken-up
  "Run `state` as this process's. A turn that was going on when its process
  died (`:in-turn?`) cost something nobody wrote down: it is taken to have
  cost what the dearest did, or, on a live model with none seen, the share of
  the ceiling kept for a first one; added to `:spent`, and to `:assumed`."
  [{:keys [in-turn? dearest ceiling stages] :as state} lm]
  (let [lost (cond (not in-turn?) 0.0
                   (pos? dearest) dearest
                   (live? lm) (* (or ceiling 0.0) (:first-reserve stages))
                   :else 0.0)]
    (cond-> (-> (dissoc state :in-turn?)
                (assoc :pid (persist/own-pid) :started-ms (System/currentTimeMillis))
                (update :resumed (fnil conj []) {:at (now)})
                (update :spent + lost))
      (pos? lost) (update :assumed (fnil + 0.0) lost))))

(defn resume!
  "Take up run `run`, whose process is gone, in this one: its state, with
  `:run`, the A/A measured when it had not been; or `{:error}`, nothing spent
  and nothing changed, for a run that is at work, has ended or finished, or
  has asked its held-out split, and for another model. The looking and the
  claim are under one lock, so of two processes one has it. What it is fixed
  to stays as it started: the set, the stages, the ceiling. `opts` as
  `start!`'s."
  [config run {:keys [lm containment] :as opts}]
  (let [why-not (fn [{:keys [ended pid final] :as state}]
                  (case (phase state)
                    :ended (str run " has ended: " (:why ended))
                    :finished (str run " is finished")
                    :running (str run " is at work, in process " pid)
                    (cond final (str run " asked its held-out split at " (:at final) ": it is asked once a run")
                          (check-model state lm) (check-model state lm)
                          :else (:error containment))))
        state (try
                (improve/read-run config run) ; before a lock file is made for one that is not there
                (flock/holding (io/file (improve/run-dir config run) ".lock") 2000
                               (str run " is being taken up by another process")
                               #(if-let [why (why-not (improve/read-run config run))]
                                  {:error why}
                                  (improve/update-run! config run taken-up lm)))
                (catch Throwable e {:error (ex-message e)}))]
    (cond (:error state) state
          (:aa state) (assoc state :run run)
          :else (measure-in-force! config run opts))))

(defn add!
  "Keep a new candidate in run `run`, and return its entry:
  `improve/add-candidate!`, with what the run knows of it filled in — `:loop`,
  `:byj`, `:model`, `:set` and its hashes, and `:diff-hash`, of what it
  changes against what is in force. `entry` gives `:kind`, `:prediction` and
  `:parent`; `change` is the tree, or the directory of words."
  [config run entry change]
  (let [{:keys [tasks set model] base :in-force ln :loop} (improve/read-run config run)
        theirs (if (= :words (:kind entry))
                 [(:words base) (:hash (loop-eval/words-of change))]
                 [(:loop base) (loop-author/tree-hash change)])]
    (improve/add-candidate! config run
                            (merge {:loop ln :byj (version/version) :model model :set tasks
                                    :set-hash (:set-hash set) :checks-hash (:checks-hash set)
                                    :diff-hash (loop-author/tree-hash theirs)}
                                   entry)
                            change)))

(defn evaluate!
  "Take candidate `id` of run `run` through every stage before the held-out
  one, from the one after the last it passed, to the first it fails; each
  stage's end is in its entry before the next begins. `{:entry}`, with
  `:ended`, why, when the run could not go on; or `{:error}`, nothing run: no
  such candidate, another model, or a run that has ended or finished. A
  candidate that failed a stage is given back as it is. `opts` as `start!`'s."
  [config run id {:keys [lm] :as opts}]
  (let [state (improve/read-run config run)
        entry (first (filter #(= id (:id %)) (improve/read-archive config run)))]
    (cond
      (nil? entry) {:error (str "no candidate " (pr-str id) " in " run)}
      (check-model state lm) {:error (check-model state lm)}
      (:ended state) {:error (str run " has ended: " (:why (:ended state)))}
      (:final state) {:error (str run " has asked its held-out split: nothing is evaluated in it after")}
      (:why entry) {:entry entry}
      :else
      (loop [[stage & more] (let [ss (before-final state)]
                              (if (:passed entry) (rest (drop-while #(not= (:passed entry) (:id %)) ss)) ss))
             entry entry]
        (if-not stage
          {:entry entry}
          (let [{:keys [pass? ended entry]} (run-stage! config run stage opts entry)]
            (cond
              ended {:entry entry :ended ended}
              pass? (recur more entry)
              :else {:entry entry})))))))

(defn- val-of [state] {:scores {:val (get-in state [:aa :scores])}})

(defn finalists
  "The entries the held-out stage would be asked about, at most the stages'
  `:finalists`: those on the front (`improve/front`) that passed every stage
  before it, the largest lead first, then the older. What is in force is
  none."
  [state entries]
  (let [ready (:id (last (before-final state)))]
    (->> (improve/front entries (val-of state) (keys (get-in state [:aa :scores])))
         (filter #(and (:id %) (= ready (:passed %))))
         (sort-by #(- (or (get-in % [:lead :by]) 0)))
         (take (get-in state [:stages :finalists]))
         vec)))

(defn parent
  "What the next candidate of run `run` is made from (`improve/choose-parent`):
  an entry's id, or nil for what is in force."
  [config run]
  (let [state (improve/read-run config run)]
    (improve/choose-parent (improve/read-archive config run) (val-of state) (keys (get-in state [:aa :scores])))))

(defn result
  "What run `run` says of itself: its state (`:tasks :set :loop :model :cap
  :ceiling :spent :unpriced? :aa :ended :final`), with `:run`, `:candidates`,
  how many, `:earlier-tests` (`earlier-tests`), and `:winner` when one won the
  held-out stage and was worse on no earlier set: `{:id :kind :loop
  :candidate|:words :evaluation {:file :report}}`, the report's `:earlier`
  what came of those sets, which `loop-eval/stage-evaluated!` stages for a
  loop. One whose earlier sets were not gone through is no winner. Reads
  only, so it says the same after a restart."
  [config run]
  (let [state (improve/read-run config run)
        entries (improve/read-archive config run)
        won (first (filter #(and (= (:id (final-stage state)) (:passed %)) (nil? (:why %)) (:earlier %)) entries))]
    (cond-> (assoc state :run run :candidates (count entries)
                   :earlier-tests (earlier-tests config run (:tasks state) (get-in state [:set :set-hash])))
      won (assoc :winner (let [f (peek (:reports won))]
                           (merge (select-keys won [:id :kind :loop]) (candidate-of config run won)
                                  {:evaluation {:file f :report (cond-> (edn/read-string (slurp f))
                                                                    (seq (:earlier won)) (assoc :earlier (:earlier won)))}}))))))

(defn- earlier-sets
  "What the accepted proposals of loop `ln` were proven on, the oldest first:
  `[{:set :split :hashes :by}]`, one for each set and split, with the hashes
  the latest report gives it and the proposals that name it."
  [config ln]
  (let [rows (for [{:keys [id report]} (loop-proposals/accepted config ln)
                   :let [split (:split report)]]
               {:set (:set report) :split (some-> (:name split) name) :by (str "loop/" id)
                ;; of one split, the whole set's hashes are under it; an older
                ;; report has no :checks-hash
                :hashes (into {} (filter val (select-keys (or split report) [:set-hash :checks-hash])))})
        by-key (group-by (juxt :set :split) rows)]
    (vec (for [k (distinct (map (juxt :set :split) rows)) :let [same (by-key k)]]
           (assoc (last same) :by (mapv :by same))))))

(defn earlier-line
  "One row of an entry's `:earlier`, in words."
  [{:keys [split by outcome why] nm :set}]
  (str "task set " nm (when split (str ", the " split " split")) ", which " (str/join " and " by)
       (if (next by) " were" " was") " proven on: "
       (case outcome
         :held "not worse than what is in force"
         :this-run "the run's own set, measured above"
         :not-run (str "not run, " why)
         why)))

(defn- on-earlier!
  "Candidate `entry`, which won the held-out stage, on every set an accepted
  loop was proven on (`earlier-sets`), against what is in force: `{:pass?
  :entry}`, or with `:ended` when the run could not go on. Each set is a row
  of its entry's `:earlier`, `{:set :split :by :outcome :why :report}`:
  `:held`; `:regressed`, worse past the margin, past a guard's bound, or
  gamed, which stops it; `:this-run`, the run's own set; or `:not-run`, a set
  that is gone, has changed since or could not be run, which is said and
  stops nothing (byj-60wn.20)."
  [config run opts {:keys [id] :as entry}]
  (let [state (improve/read-run config run)
        keep! #(improve/update-entry! config run id %)]
    (loop [[e & more] (earlier-sets config (:loop state)) rows []]
      (if (nil? e)
        {:pass? true :entry (keep! {:earlier rows})}
        (let [{:keys [split hashes] nm :set} e
              row (dissoc e :hashes)
              now-is (of-set (loop-tasks/read-set config nm))
              not-run (cond (nil? now-is) "it is gone"
                            (not= hashes (select-keys now-is (keys hashes))) "it has changed since")]
          (cond
            not-run (recur more (conj rows (assoc row :outcome :not-run :why not-run)))
            (= nm (:tasks state)) (recur more (conj rows (assoc row :outcome :this-run)))
            :else
            (let [{:keys [error report file cost ended]}
                  (run-live! config run (assoc (get-in state [:stages :earlier]) :id :earlier :tasks nm :set now-is :split split)
                             opts (candidate-of config run entry))
                  row (cond-> row file (assoc :report file))
                  why (when report
                        (or (gamed report) (regressed report)
                            (when (loop-eval/outdone? report)
                              (format "worse than what is in force, checks passed %.3f against %.3f"
                                      (double (get-in report [:primary :candidate])) (double (get-in report [:primary :base]))))))]
              (when report (keep! {:cost cost :traces (vec (keep :trace (:runs report)))}))
              (cond
                error (recur more (conj rows (assoc row :outcome :not-run :why error)))
                ended {:pass? false :ended ended :entry (keep! {:stage-reached :earlier :why ended})}
                why (let [row (assoc row :outcome :regressed :why why)]
                      {:pass? false
                       :entry (keep! (merge {:stage-reached :earlier :earlier (conj rows row) :why (earlier-line row)}
                                            (when (gamed report) {:verdict :hack-suspect})))})
                :else (recur more (conj rows (assoc row :outcome :held)))))))))))

(defn finish!
  "End run `run` with its held-out stage, which runs once: the finalists
  (`finalists`) are asked about it in turn, and it stops at the first that
  wins and is worse on no set an earlier accepted loop was proven on
  (`on-earlier!`). `result`, or `{:error}`: another model, a run that ended, or one that
  has asked its held-out split before — which is written down before the first
  finalist runs, so one whose process died part way is refused too. With no
  finalist the split is not asked, and the run may go on; with nothing left
  to spend, or the set changed, the run is `:ended` and the split not asked."
  [config run {:keys [lm] :as opts}]
  (let [state (improve/read-run config run)
        fs (finalists state (improve/read-archive config run))
        stage (final-stage state)
        why (when (seq fs) (stopped config state))]
    (cond
      (:final state) {:error (str run " asked its held-out split at " (:at (:final state)) ", for "
                                  (str/join ", " (:asked (:final state))) ": it is asked once a run")}
      (check-model state lm) {:error (check-model state lm)}
      (:ended state) {:error (str run " has ended: " (:why (:ended state)))}
      why (do (end! config run why) (result config run))
      (empty? fs) (result config run)
      :else
      (do (improve/update-run! config run assoc :final {:at (now) :asked (mapv :id fs)})
          (loop [[e & more] fs]
            (let [{:keys [pass? entry] :as r} (run-stage! config run stage opts e)
                  {:keys [pass? ended]} (if pass? (on-earlier! config run opts entry) r)]
              (when (and more (not pass?) (not ended)) (recur more))))
          (result config run)))))
