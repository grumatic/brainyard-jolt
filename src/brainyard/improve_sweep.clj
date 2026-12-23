;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.improve-sweep
  "The first proposer of an improvement run, which is no model: every value of
  a few loop options, one change a candidate, taken through the run's stages
  to at most one staged proposal (RFC-078 \"The mechanical sweep\",
  byj-60wn.16); and what `byj improve status` and `archive` say of a run. Not
  in brainyard, which has no improver.

    sweep        what is tried, as data (`improve/sweep.edn`)
    candidates   that data against the loop in force
    run!         start, each candidate through its stages, the held-out split
                 once, the winner staged
    resume!      the same from where a run's process died
    status, archive   a run read back; they write nothing

  Mechanism: which nodes, options and values is the data's, which stages is
  `improve/stages.edn`'s, and whether a candidate is better is `loop-eval`'s.
  It puts nothing in force: a person accepts at /proposals."
  (:refer-clojure :exclude [run!])
  (:require [brainyard.effect :as fx]
            [brainyard.improve :as improve]
            [brainyard.improve-run :as improve-run]
            [brainyard.loop-eval :as loop-eval]
            [brainyard.loop-proposals :as loop-proposals]
            [brainyard.project-loops :as project-loops]
            [brainyard.version :as version]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.walk :as walk]))

;; --- who may start one ------------------------------------------------------------

(def ^:dynamic *getenv*
  "The environment `refused` reads: a test's own, since the suite is itself
  often run from a tool's shell."
  #(System/getenv %))

(defn refused
  "Why this process may not start an improvement run, or nil: it came from an
  agent's shell or a schedule's (`fx/tool-shell?`), whose spend nothing counts."
  []
  (when (fx/tool-shell? *getenv*)
    "an improvement run is started by a person, in a terminal: not from an agent's shell or a schedule"))

;; --- the sweep, as data -------------------------------------------------------------

(def ^:private metrics
  "What a prediction may be about: what an evaluation's report compares."
  (into #{:score} (keys loop-eval/default-guards)))

(defn- sweep-problem
  "Why `data` is no sweep, or nil."
  [{:keys [axes]}]
  (if-not (and (vector? axes) (seq axes) (every? map? axes))
    ":axes is a vector of maps"
    (some (fn [{:keys [nodes opt values] :as axis}]
            (when-let [p (cond
                           (not (and (vector? nodes) (seq nodes) (every? keyword? nodes))) ":nodes is a vector of node ids"
                           (or (not (keyword? opt)) (#{:id :fn} opt)) ":opt is an option of a node, not its :id or :fn"
                           (not (and (vector? values) (seq values) (every? #(and (map? %) (some? (:to %))) values)))
                           ":values is a vector of maps, each with a :to"
                           (not (apply distinct? (map :to values))) "a value is there twice"
                           (not-every? (comp metrics :metric) values)
                           (str "a value predicts a :metric, one of " (str/join " " (sort metrics)))
                           (not-every? (comp #{:up :down} :direction) values) "a value predicts a :direction, :up or :down")]
              (str "axis " (pr-str (select-keys axis [:nodes :opt])) ": " p)))
          axes)))

(defn sweep
  "What a run started now tries: the bundled `improve/sweep.edn`, each key
  replaced by the project's own (`improve/sweep.edn` in its folder of the
  home, where no tool writes). Throws for a file that does not read or is no
  sweep."
  [config]
  (let [f (io/file (improve/improve-dir config) "sweep.edn")
        bad #(ex-info % {:type ::bad-sweep})
        own (when (.isFile f)
              (try (edn/read-string (slurp f))
                   (catch Throwable e (throw (bad (str f " does not read: " (ex-message e)))))))
        _ (when-not (or (nil? own) (map? own)) (throw (bad (str f ": it is no map"))))
        data (merge (edn/read-string (slurp (io/resource "brainyard/improve/sweep.edn"))) own)]
    (when-let [p (sweep-problem data)]
      (throw (bad (str (if own f "improve/sweep.edn") ": " p))))
    data))

(defn- node?
  "Is `x` a node of a tree, `[kind opts & children]`?"
  [x]
  (and (vector? x) (keyword? (first x)) (map? (second x))))

(defn- in-config
  "Option value `v` as the loop reads it: a `:config/…` key is the config's."
  [config v]
  (if (and (keyword? v) (= "config" (namespace v))) (get config (keyword (name v))) v))

(defn- with-opt
  "`tree` with option `opt` of the nodes `ids` made `v`, and nothing else."
  [tree ids opt v]
  (walk/postwalk #(if (and (node? %) (contains? ids (:id (second %)))) (update % 1 assoc opt v) %) tree))

(defn candidates
  "`data` (`sweep`'s) against the loop `ln` in force, for a run on `lm`:
  `{:candidates [{:nodes :opt :from :to :prediction :tree}] :skipped [{:nodes
  :opt :to? :why}]}`.

  Each candidate is the loop in force — its file as written, includes and
  attachments not spliced — with one option changed to one value, on each node
  of its axis. `:from` is what those nodes come to now: one value, or a vector
  of them where they differ. Skipped, and named: a node the tree does not
  have, an option a node does not say and the axis has no `:default` for, a
  value every node has already, and one that comes to what is in force on this
  model: the node's leaf says what, in its metadata's `:comes-to`, `{opt (fn
  [config lm v])}`, nil being that it cannot tell, and then the value is tried
  (byj-60wn.27)."
  [config ln {:keys [axes]} & [lm]]
  (let [tree ((requiring-resolve 'brainyard.agent/resolve-tree) ln (loop-proposals/project-dir config))
        opts (into {} (for [x (tree-seq coll? seq tree) :when (node? x)] [(:id (second x)) (second x)]))
        leaves @(requiring-resolve 'brainyard.agent/registry)
        comes-to (fn [id opt v]
                   (when-let [f (get-in (meta (get leaves (:fn (opts id)))) [:comes-to opt])]
                     (f config lm v)))]
    (reduce
     (fn [acc {:keys [nodes opt default values]}]
       (let [has? #(or (contains? (opts %) opt) (some? default))
             there (filterv #(and (opts %) (has? %)) nodes)
             now (mapv #(in-config config (get (opts %) opt default)) there)
             skip (fn [acc m] (update acc :skipped conj (merge {:nodes nodes :opt opt} m)))
             acc (reduce (fn [acc id]
                           (cond (nil? (opts id)) (skip acc {:nodes [id] :why (str "the " ln " loop in force has no such node")})
                                 (not (has? id)) (skip acc {:nodes [id] :why "the node does not say the option"})
                                 :else acc))
                         acc nodes)]
         (if (empty? there)
           acc
           (reduce (fn [acc {:keys [to] :as v}]
                     (let [v* (in-config config to)
                           ;; per node: [the same value, what it comes to when that is the same]
                           same (mapv (fn [id n]
                                        (let [e (comes-to id opt v*)]
                                          [(= v* n) (when (and (some? e) (= e (comes-to id opt n))) e)]))
                                      there now)]
                       (cond
                         (every? first same) (skip acc {:nodes there :to to :why "it is what is in force"})
                         (every? #(or (first %) (some? (second %))) same)
                         (skip acc {:nodes there :to to
                                    :why (str "it changes nothing on this run's model: it comes to "
                                              (str/join " and " (distinct (keep second same))) ", as what is in force does")})
                         :else
                         (update acc :candidates conj
                                 {:nodes there :opt opt :to to
                                  :from (if (apply = now) (first now) now)
                                  :prediction (dissoc v :to)
                                  :tree (with-opt tree (set there) opt to)}))))
                   acc values))))
     {:candidates [] :skipped []} axes)))

;; --- in words ---------------------------------------------------------------------------

(defn- said-change
  "`:max-n of :react/iterate, 100 → 50`, or the `:summary` of a change that a
  model made."
  [{:keys [nodes opt from to summary]}]
  (or summary (str opt " of " (str/join " and " nodes) ", " (pr-str from) " → " (pr-str to))))

(defn- said-skipped [{:keys [nodes opt why] :as s}]
  (str "skipped: " opt " of " (str/join " and " nodes)
       (when (contains? s :to) (str " → " (pr-str (:to s)))) ": " why))

(defn skipped-lines
  "What of the sweep was skipped, each said."
  [{:keys [skipped]}]
  (map said-skipped skipped))

(defn- usd [x] (if (number? x) (str "$" (format "%.4f" (double x))) "an unknown sum"))

(defn- said-prediction [{:keys [metric direction task]}]
  (str (name (or metric :unknown)) " " (name (or direction :unknown)) (when task (str " on " task))))

;; --- a run -----------------------------------------------------------------------------------

(defn- why-staged
  "What the proposal says: the one change, its prediction and what it won."
  [run proposer {:keys [id change prediction]} {:keys [report]}]
  (let [{:keys [candidate base]} (:primary report)]
    (str "One change: " (said-change change) ".\n\n"
         "Candidate " id " of improvement run " run
         (if (= :model proposer) ", proposed by a model that read its train traces" ", a mechanical sweep") ". Predicted: " (said-prediction prediction)
         ". On the held-out " (name (get-in report [:split :name])) " split: " (name (:verdict report))
         (format ", checks passed %.3f against %.3f in force, over %d task(s) × %d."
                 (double candidate) (double base) (:tasks report) (:repeats report))
         (when-let [es (seq (:earlier report))]
           (str "\n\nEarlier wins:\n" (str/join "\n" (map #(str "- " (improve-run/earlier-line %)) es)))))))

(defn- conclude!
  "Run `run` is over: `m`, `{:staged id}` or `{:not-staged why}`, kept as
  its `:done`."
  [config run m]
  (improve/update-run! config run assoc :done (assoc m :at (str (java.time.Instant/now))))
  (assoc m :run run))

(defn through-stages!
  "Candidate `id` of run `run`, whose one change is `change`, through every
  stage before the held-out one, said as it goes; why the run could not go on,
  or nil."
  [config run id change opts say]
  (say (str id "  " (said-change change)))
  (let [{:keys [error ended entry]} (improve-run/evaluate! config run id opts)]
    (or error ended
        (do (say (str "     " (if-let [why (:why entry)]
                                (str "stopped at " (name (:stage-reached entry)) ": " why)
                                (str "passed " (name (:passed entry))))))
            nil))))

(defn- try-each!
  "Each of `cs` added and taken through its stages; why the run could not go
  on, or nil. The archive's entries are the first of them, in order: one that
  is there goes on after the last stage it passed."
  [config run cs opts say]
  (let [there (improve/read-archive config run)]
    (reduce
     (fn [_ [i {:keys [prediction tree] :as c}]]
       (let [change (select-keys c [:nodes :opt :from :to])
             ;; made from what is in force, each one (RFC-078 "The mechanical sweep")
             {:keys [id]} (or (get there i)
                              (improve-run/add! config run {:kind :loop :parent nil :prediction prediction :change change} tree))]
         (some-> (through-stages! config run id change opts say) reduced)))
     nil (map-indexed vector cs))))

(defn go-on!
  "Run `state`, its A/A behind it, to its end: `try!`, a fn that takes its
  candidates through their stages and gives why the run could not go on, or
  nil; then the held-out split once, the winner staged. What `run!` gives."
  [config {:keys [run ended]} try! skipped opts say]
  (let [done! (fn [m] (assoc (conclude! config run m) :skipped skipped))
        ;; ended in its state too, whoever stopped it: what reads the run
        ;; back must not take an error for an end with no winner (byj-60wn.28)
        stop! (fn [why]
                (improve-run/end! config run why)
                (assoc (done! {:not-staged why}) :ended why))]
    (if-let [stop (if ended (:why ended) (try!))]
      (stop! stop)
      (let [{:keys [error ended winner final]} (improve-run/finish! config run opts)]
        (cond
          error (stop! error)
          winner (let [entry (first (filter #(= (:id winner) (:id %)) (improve/read-archive config run)))
                       {:keys [id error]} (loop-eval/stage-evaluated!
                                           config (:evaluation winner)
                                           (assoc winner :why (why-staged run (get-in (improve/read-run config run) [:about :proposer]) entry (:evaluation winner))
                                                  :check-opts (:check-opts opts)))]
                   (if error
                     (stop! (str (:id winner) " won the held-out split and could not be staged: " error))
                     (done! {:staged id :candidate (:id winner)})))
          ended (stop! (:why ended))
          :else (done! {:not-staged (if final
                                      (or (last (for [{:keys [id why stage-reached]} (improve/read-archive config run)
                                                      :when (and why (= :earlier stage-reached))]
                                                  (str id " won the held-out split and lost an earlier win: " why)))
                                          "no finalist won the held-out split")
                                      (or (when (empty? (improve/read-archive config run))
                                            (some->> (:nothing (improve/read-run config run)) (str "nothing was worth a change: ")))
                                          "no candidate passed every stage before the held-out split, which was not asked"))}))))))

(defn run!
  "A mechanical run, from start to at most one staged proposal: `{:run}` with
  `:staged` (the proposal's id and `:candidate`), or `:not-staged`, why; both
  with `:skipped`, and `:ended`, why, when the run could not come to its end. `{:error}` when none
  was started, and then nothing is spent and no run is there: started from a
  tool's shell or a schedule (`refused`), a sweep that is none or has nothing
  to try, or what `improve-run/start!` refuses.

  `opts` are `improve-run/start!`'s, the same through every stage, and `:say`,
  a fn given a line as each thing happens."
  [config {:keys [say] ln :loop :as opts}]
  (let [say (or say (fn [_]))
        ln (or (project-loops/loop-name (or ln "react")) (str ln))
        opts (dissoc opts :say)
        {:keys [error skipped] cs :candidates}
        (if-let [why (refused)]
          {:error why}
          (try (candidates config ln (sweep config) (:lm opts)) (catch Throwable e {:error (ex-message e)})))]
    (cond
      error {:error error}
      (empty? cs) {:error "the sweep has nothing to try on the loop in force" :skipped skipped}
      :else
      (do
        (let [starting (fn []
                         (doseq [s skipped] (say (said-skipped s)))
                         (say (str (count cs) " candidate(s) to try; first what is in force is measured against its own copy")))
              {:keys [run error ended] :as state}
              (improve-run/start! config (assoc opts :starting starting :about {:proposer :sweep :planned (count cs) :skipped skipped
                                                                                ;; what `resume!` goes on with, whatever sweep.edn says by then
                                                                                :plan (mapv #(dissoc % :tree) cs)}))]
          (if error
            {:error error}
            (do
              (when-not ended (say (str "run " run)))
              (go-on! config state #(try-each! config run cs opts say) skipped opts say))))))))

(defn resume!
  "Go on with run `run`, whose process is gone, after the last stage that
  ended: what `run!` gives, or `{:error}`, nothing spent, when it may not be
  (`refused`, `improve-run/resume!`). It tries what the run meant to try when
  it started, not what `sweep.edn` says now. `opts`: `:lm`, the run's own
  model, and `run!`'s `:run-turn`, `:containment`, `:check-opts`, `:keep?`,
  `:say`."
  [config run {:keys [say] :as opts}]
  (let [say (or say (fn [_]))
        opts (dissoc opts :say)
        found (when-not (refused)
                (try (improve/read-run config run) (catch Throwable e {:unreadable (ex-message e)})))
        {:keys [plan skipped]} (:about found)]
    (cond
      (refused) {:error (refused)}
      (:unreadable found) {:error (:unreadable found)}
      (and (nil? plan) (= :interrupted (improve-run/phase found))) {:error (str run " did not keep what it meant to try")}
      :else
      (let [{:keys [error spent byj] ln :loop :as state} (improve-run/resume! config run opts)]
        (if error
          {:error error}
          (let [tree ((requiring-resolve 'brainyard.agent/resolve-tree) ln (loop-proposals/project-dir config))]
            (say (str run " goes on: " (count (improve/read-archive config run)) " of " (count plan)
                      " candidate(s) begun, " (usd spent) " spent"))
            (when (not= byj (version/version))
              (say (str "it was started by byj " byj "; this is " (version/version))))
            (go-on! config state
                    #(try-each! config run (mapv (fn [{:keys [nodes opt to] :as c}] (assoc c :tree (with-opt tree (set nodes) opt to))) plan)
                                opts say)
                    skipped opts say)))))))

;; --- read back ----------------------------------------------------------------------------------

(defn- latest [config run]
  (or run (peek (improve/runs config))))

(defn- next-stage
  "The stage after the last `entry` passed, of run `state`."
  [state {:keys [passed]}]
  (let [ids (map :id (get-in state [:stages :stages]))]
    (if passed (second (drop-while #(not= passed %) ids)) (first ids))))

(defn- at-work
  "What a run that has not ended was last doing, in words."
  [{:keys [aa final about evidence proposing?] :as state} entries]
  (let [{:keys [id why] :as e} (peek entries)
        before-last (:id (last (butlast (get-in state [:stages :stages]))))]
    (cond
      (nil? aa) "measuring what is in force against its own copy"
      (and (= :model (:proposer about)) (nil? evidence)) "running what is in force on train for the proposer"
      proposing? "asking the proposer for a change"
      final (str "asking the held-out split about " (str/join ", " (:asked final)))
      (nil? e) "about to try its first candidate"
      (or why (= before-last (:passed e))) (str "done with " id)
      :else (str "taking " id " through " (name (next-stage state e))
                 (when-let [n (:planned about)] (str ", candidate " (count entries) " of " n))))))

(defn- metric-of [report arm metric]
  (if (= :score metric) (get-in report [:arms arm :score]) (get-in report [:arms arm :means metric])))

(defn- came-to
  "What `entry`'s prediction came to, on the last split it ran: `{:split :base
  :candidate :held?}`, from its last report on the run's own model; nil with
  none, or one that is gone."
  [{:keys [reports model prediction]}]
  (let [{:keys [metric direction]} prediction
        r (last (for [f reports
                      :let [r (try (edn/read-string (slurp f)) (catch Throwable _ nil))]
                      :when (and r (= model (:model r)))] r))
        b (metric-of r :base metric)
        c (metric-of r :candidate metric)]
    (when (and (number? b) (number? c))
      {:split (get-in r [:split :name]) :base b :candidate c
       :held? (boolean (case direction :up (> c b) :down (< c b) nil))})))

(defn status
  "What run `run` (the latest, when nil) is doing, or why it is over, and what
  it spent: `{:run :phase :doing :why :staged …}`, `{:run nil}` when the
  project has none, or `{:error}`. Writes nothing."
  [config run]
  (if-let [run (latest config run)]
    (try
      (let [s (improve/read-run config run)
            entries (improve/read-archive config run)
            p (improve-run/phase s)]
        (merge (select-keys s [:tasks :loop :model :aim :started :cap :profile-usd :ceiling :spent :assumed :unpriced? :nothing])
               {:run run :phase p :candidates (count entries) :proposer (get-in s [:about :proposer])
                :planned (get-in s [:about :planned]) :skipped (vec (get-in s [:about :skipped]))
                :asked-test (vec (get-in s [:final :asked]))
                :earlier-tests (improve-run/earlier-tests config run (:tasks s) (get-in s [:set :set-hash]))
                :archive (str (improve/archive-file config run))}
               (when (#{:running :interrupted} p) {:doing (at-work s entries)})
               (when (= :interrupted p) {:resumable? (boolean (and (or (get-in s [:about :plan]) (= :model (get-in s [:about :proposer]))) (not (:final s))))})
               (when (= :ended p) {:why (:why (:ended s))})
               (select-keys (:done s) [:staged :candidate :not-staged])))
      (catch Throwable e {:error (ex-message e)}))
    {:run nil}))

(defn archive
  "Each candidate of run `run` (the latest, when nil), the oldest first, as
  its entry with `:came-to`, what its prediction came to: `{:run :phase
  :entries}`, `{:run nil}` or `{:error}`. Writes nothing."
  [config run]
  (if-let [run (latest config run)]
    (try
      (let [s (improve/read-run config run)]
        {:run run :phase (improve-run/phase s) :stages (mapv :id (get-in s [:stages :stages]))
         :entries (mapv #(assoc % :came-to (came-to %)) (improve/read-archive config run))})
      (catch Throwable e {:error (ex-message e)}))
    {:run nil}))

(def ^:private none "no improvement run in this project yet")

(defn status-lines
  "`status`'s answer for a person."
  [{:keys [run phase doing why staged candidate not-staged spent assumed resumable? ceiling cap profile-usd unpriced? candidates planned skipped
           asked-test earlier-tests archive tasks model started nothing] ln :loop}]
  (if (nil? run)
    [none]
    (concat
     [(str run ": "
           (case phase
             :running (str "running, " doing)
             :interrupted (str "interrupted: its process is gone. It was " doing "; "
                               (if resumable? (str "byj improve run --resume " run " goes on with it") "nothing goes on with it"))
             :ended (str "ended before it was done: " why)
             :finished "finished"))
      (str "loop " ln ", task set " tasks ", model " (some-> (:provider model) name) "/" (:model model) ", started " started)
      (str "spent " (usd spent) (if ceiling (str " of its ceiling " (usd ceiling)) ", with no ceiling")
           (when (and ceiling cap profile-usd) (str " (the lower of its own " (usd cap) " and the profile's " (usd profile-usd) ")"))
           (when assumed (str ", " (usd assumed) " of it assumed for a turn cut off"))
           (when unpriced? ", and a sum no table prices"))
      (str candidates (when planned (str " of " planned)) " candidate(s) tried"
           (if (seq asked-test) (str "; held-out split asked, about " (str/join ", " asked-test)) "; held-out split not asked")
           (when (pos? earlier-tests) (str " (" earlier-tests " earlier run(s) asked it)")))]
     (skipped-lines {:skipped skipped})
     (when nothing [(str "the proposer asked for no more: " nothing)])
     (cond
       staged [(str "staged loop/" staged " from " candidate " — /proposals show loop/" staged
                    " to read it; a person's accept puts it in force from the next session")]
       (and not-staged (not= :ended phase)) [(str "nothing staged: " not-staged)]
       (#{:ended :interrupted} phase) ["nothing staged"])
     [(str "archive: " archive)])))

(defn archive-lines
  "`archive`'s answer for a person."
  [{:keys [run phase entries stages]}]
  (cond
    (nil? run) [none]
    (empty? entries) [(str run ": no candidate" (when (= :running phase) " yet"))]
    :else
    (cons
     (str run ": " (count entries) " candidate(s)")
     (mapcat
      (fn [{:keys [id change kind parent prediction came-to stage-reached passed why cost flags earlier]}]
        (concat
         [(str id "  " (if change (said-change change) (str "a change of kind " (name kind)))
               (when parent (str ", made from " parent)))
          (str "     predicted " (said-prediction prediction)
               (when came-to
                 (format "; on %s it went %.3f → %.3f, %s" (name (or (:split came-to) :all)) (double (:base came-to))
                         (double (:candidate came-to)) (if (:held? came-to) "as predicted" "not as predicted"))))
          (str "     "
               (cond why (str "stopped at " (name stage-reached) ": " why)
                     (= passed (peek stages)) "passed every stage, the held-out split's too"
                     (= passed (peek (pop stages))) (str "passed " (name passed) ", the last before the held-out split")
                     (= :running phase) (str "under way" (when passed (str ", passed " (name passed))))
                     :else (str "not finished: the run stopped with " (if passed (str (name passed) " passed") "no stage passed")))
               " · " (usd cost))]
         (for [{:keys [node why]} flags] (str "     flagged " node ": " why))
         ;; one that regressed is the why above
         (for [e earlier :when (not= :regressed (:outcome e))] (str "     " (improve-run/earlier-line e)))))
      entries))))
