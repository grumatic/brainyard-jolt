;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.agent-cases
  "An agent's own test cases (`byj agent test`, byj-payl.9): each a turn of
  the agent on a scripted model, in a scratch copy of the project, held to
  what the case expects.

  A case is `.brainyard/agents/<name>/tests/<id>.edn`:

      {:question \"A-1001 환불해 주세요\"
       :copy     [\"data\"]                        ; project paths the turn needs
       :given    {\"data/note.txt\" \"…\"}          ; files written there first
       :config   {:tool-approval-patterns [\"user$tool$issue-refund\"]}
       :replies  {\"user/classify\" [{:category \"refund\"}]        ; per predictor id,
                  \"react/think-act\" [{:tool-calls [{:name \"user$tool$lookup-order\"
                                                     :args {:order_id \"A-1001\"}}]}
                                     {:answer \"접수되었습니다\"}]}   ; in order, the last repeating
       :expect   {:answered true :answer \"접수\" :failure-node nil
                  :called [\"user$tool$issue-refund\"] :not-called [\"write-file\"]
                  :files {\"data/refunds/A-1001.json\" \"189000\"} :no-files []
                  :max-llm-calls 3}}

  A reply is a map, sent as JSON — `react/think-act`'s filled out with what
  that predictor's schema asks and the map leaves out — or a string, sent as
  it is: how a case gives a reply that does not fit. A predictor the case
  scripts no reply for fails its call, saying so.

  The scratch project holds the project's `.brainyard/` (its `.env` and
  `.secrets.env` left out), what `:copy` names and what `:given` writes; the
  turn runs there as a loop evaluation's clone does (`loop-eval/clone-config`:
  that directory alone, nobody to ask, nothing beyond the machine), and
  leaves no session, event log or project record behind.

  Mechanism only (RFC-001): what an agent should do is its cases'."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint]
            [clojure.string :as str]
            [brainyard.agent :as agent]
            [brainyard.agents :as agents]
            [brainyard.config :as config]
            [brainyard.effect :as fx]
            [brainyard.evaluate :as ev]
            [brainyard.json :as json]
            [brainyard.llm :as llm]
            [brainyard.loop-eval :as loop-eval]
            [brainyard.session :as session]))

;; --- the cases ---------------------------------------------------------------------

(defn tests-dir [agent] (io/file (str (:dir agent)) "tests"))

(defn load-cases
  "Agent `agent`'s cases, sorted by id, `[{:id :case}]` or `[{:id :problem}]`
  for one that does not read; `only` keeps the ids it names."
  [agent & [only]]
  (let [d (tests-dir agent)]
    (vec (for [f (sort-by #(.getName %) (or (seq (.listFiles d)) []))
               :let [n (.getName f)]
               :when (str/ends-with? n ".edn")
               :let [id (subs n 0 (- (count n) 4))]
               :when (or (empty? only) (some #{id} only))]
           (try (let [c (edn/read-string (slurp f))]
                  (if (and (map? c) (not (str/blank? (str (:question c)))))
                    {:id id :case c}
                    {:id id :problem "a case is a map with a :question"}))
                (catch Throwable e {:id id :problem (str "does not read: " (ex-message e))}))))))

;; --- the scripted model ------------------------------------------------------------

(defn- think-act-reply
  "A `react/think-act` reply with what its schema asks and `m` leaves out: a
  case writes the tool calls or the answer, not the envelope."
  [m]
  (let [answer (str (:answer m ""))]
    (merge {:reasoning "" :tool-calls [] :answer answer
            :goal-achieved (not (str/blank? answer)) :next-user-prompt ""}
           m)))

(defn scripted-lm
  "A mock model answering each predictor from `replies` ({id [reply …]}), in
  order, the last one repeating; `calls` counts each id's calls."
  [replies calls]
  (assoc (llm/create-lm :mock #(System/getenv %) {})
         :script (fn [id _messages]
                   (let [id (str id)
                         n (get (swap! calls update id (fnil inc 0)) id)
                         rs (get replies id)]
                     (if (empty? rs)
                       (throw (ex-info (str "the case scripts no reply for predictor " id) {:predictor-id id}))
                       (let [r (nth rs (min (dec n) (dec (count rs))))]
                         (if (string? r)
                           r
                           (json/write-str (if (= "react/think-act" id) (think-act-reply r) r)))))))))

;; --- the scratch project -----------------------------------------------------------

(defn- copy-tree! [^java.io.File from ^java.io.File to skip?]
  (cond
    (skip? from) nil
    (.isDirectory from) (doseq [f (.listFiles from)] (copy-tree! f (io/file to (.getName f)) skip?))
    (.isFile from) (do (io/make-parents to) (io/copy from to))))

(defn scratch!
  "A scratch project for case `c` of the project at `project-dir`: its
  `.brainyard/` but secrets, what `:copy` names, what `:given` writes, and a
  git repository, so the scratch is its own project root."
  [project-dir c]
  (let [dir (.getCanonicalFile (doto (io/file (System/getProperty "java.io.tmpdir")
                                              (str "byj-agent-test-" (System/nanoTime)))
                                 .mkdirs))
        secret? #(#{".env" ".secrets.env"} (.getName ^java.io.File %))]
    (copy-tree! (io/file project-dir ".brainyard") (io/file dir ".brainyard") secret?)
    (doseq [p (:copy c)] (copy-tree! (io/file project-dir (str p)) (io/file dir (str p)) secret?))
    (doseq [[p text] (:given c)]
      (let [f (io/file dir (str p))] (io/make-parents f) (spit f (str text))))
    (let [r (fx/sh {:dir (.getPath dir) :out :string :err :string} "git" "init" "-q" ".")]
      (when-not (zero? (:exit r 1))
        (throw (ex-info "the scratch project's git init failed" {:dir (.getPath dir)}))))
    (.getPath dir)))

(defn- delete-tree! [^java.io.File f]
  (when (.isDirectory f) (doseq [c (.listFiles f)] (delete-tree! c)))
  (.delete f))

;; --- one case ----------------------------------------------------------------------

(defn- matches? [pattern text] (boolean (re-find (re-pattern (str pattern)) (str text))))

(defn judge
  "What of `expect` the run fell short of, each as a sentence; empty when the
  case passed. `run` is `{:result :called :llm-calls :dir :last-error}`."
  [expect {:keys [result called llm-calls dir last-error]}]
  (let [file #(io/file dir (str %))
        node (some-> (get-in result [:failure :node]) (#(if (keyword? %) % (keyword (str/replace (str %) #"^:" "")))))]
    (vec
     (concat
      (when (contains? expect :answered)
        (let [a (agent/answered? result)]
          (when (not= (boolean (:answered expect)) a)
            [(str "expected " (if (:answered expect) "an answer" "no answer") ", got "
                  (if a
                    (pr-str (:answer result))
                    ;; why: where the tree failed, or — a loop that absorbs
                    ;; its errors, as ReAct does — how it ended and the last
                    ;; error a step raised
                    (str "none"
                         (when-let [{:keys [node message]} (:failure result)]
                           ;; no node: it failed before its loop ran, as one
                           ;; whose slot attachments do not read does (byj-zk1i.1)
                           (str ", failed" (when node (str " at " node)) ": " message))
                         (when-let [t (:terminated-by result)] (str ", ended " (name t)))
                         (when (and last-error (not (:failure result))) (str ", last error: " last-error)))))])))
      (when-let [p (:answer expect)]
        (when-not (matches? p (:answer result))
          [(str "the answer does not match " (pr-str p) ": " (pr-str (:answer result)))]))
      (when (contains? expect :failure-node)
        (let [want (some-> (:failure-node expect) (#(if (keyword? %) % (keyword (str/replace (str %) #"^:" "")))))]
          (when (not= want node)
            [(str "expected to fail at " (pr-str want) ", failed at " (pr-str node))])))
      (for [t (:called expect) :when (not (some #{t} called))]
        (str "expected a call of " t "; called " (pr-str (vec (distinct called)))))
      (for [t (:not-called expect) :when (some #{t} called)]
        (str t " was called, and the case says it must not be"))
      (for [[p pattern] (:files expect)
            :let [f (file p)]
            :when (not (and (.isFile f) (matches? pattern (slurp f))))]
        (if (.isFile f)
          (str p " does not match " (pr-str pattern) ": " (pr-str (slurp f)))
          (str p " was not written")))
      (for [p (:no-files expect) :when (.exists (file p))]
        (str p " was written, and the case says it must not be"))
      (when-let [m (:max-llm-calls expect)]
        (when (> llm-calls m) [(str llm-calls " model calls, more than " m)]))))))

(defn run-case
  "Case `c` of agent `nm`, in a scratch copy of the project at `config`'s
  project dir: `{:passed? :problems :answer :failure :called :llm-calls
  :calls :result}` and `:dir` when `keep?`. On the case's scripted model, or
  on `lm` — a live one, for `record-case!` — with `listen` given each event."
  [config nm c & [{:keys [keep? lm listen]}]]
  (let [dir (scratch! (:project-dir config) c)
        loaded (config/load-config {:working-dir dir :project-dir dir})
        cfg (merge (loop-eval/clone-config (:config loaded) dir)
                   {:event-log? false}
                   (:config c))
        calls (atom {})
        called (atom [])
        last-error (atom nil)
        on-event (fn [e d]
                   (when listen (listen e d))
                   (case e
                     :agent.tools/results (swap! called into (map :tool-name (:results d)))
                     :agent.tree/step-start (when (= :tool (:kind d)) (swap! called conj (str (:name d))))
                     :bt.node/error (reset! last-error (str (:message d)))
                     :agent.tree/step-end (when (:error d) (reset! last-error (str (:result d))))
                     nil))]
    (try
      (let [lm (or (when lm (assoc lm ::live true)) (scripted-lm (:replies c) calls))
            base (session/with-persona {:config cfg :lm lm} nm {:turn? true})
            result (if-not base
                     {:failure {:node nil :message (str "no agent named " nm)}}
                     (try (agent/ask (str (:question c)) (assoc base :on-event on-event))
                          (catch Throwable t {:result :failure :failure {:node nil :message (ex-message t)}})))
            run {:result result :called @called
                 :llm-calls (if (::live lm) (get-in result [:usage :llm-calls] 0) (reduce + 0 (vals @calls)))
                 :dir dir
                 :last-error @last-error}
            problems (judge (:expect c {:answered true}) run)]
        (cond-> {:passed? (empty? problems) :problems problems
                 :answer (:answer result) :failure (:failure result)
                 :called (vec (distinct @called)) :llm-calls (:llm-calls run) :calls @calls
                 :result result}
          keep? (assoc :dir dir)))
      (finally (when-not keep? (delete-tree! (io/file dir)))))))

(defn run-cases
  "Every case of agent `nm` (those `only` names), `{:agent :cases [{:id
  :passed? …}] :passed :failed}`; a case that does not read fails."
  [config nm & [{:keys [only keep?]}]]
  (let [a (first (filter #(= (str nm) (:name %)) (:agents (agents/load-agents config))))
        cases (when a (load-cases a only))
        rs (vec (for [{:keys [id case problem]} cases]
                  (if problem
                    {:id id :passed? false :problems [problem]}
                    (assoc (run-case config nm case {:keep? keep?}) :id id))))]
    (cond
      (nil? a) {:agent (str nm) :error (str "no agent named " (pr-str (str nm)))}
      (empty? cases) {:agent (str nm) :error (str "no cases in " (.getPath (tests-dir a)) (when (seq only) " by those names"))}
      :else {:agent (str nm) :cases rs
             :passed (count (filter :passed? rs)) :failed (count (remove :passed? rs))})))

;; --- recording a case --------------------------------------------------------------

(defn record-case!
  "Case `id` of agent `nm` run once on `lm`, a live model, in a scratch copy
  as `byj agent test` runs it, and written back with what the model replied
  to each predictor as its `:replies` — so a person writes a case's question
  and what it needs, and the script is the model's own. A case with no
  `:expect` is given one of what happened (answered, the tools called), for
  the person to tighten. `{:path :replies :expect :answer}` or `{:error}`."
  [config nm id lm]
  (let [a (first (filter #(= (str nm) (:name %)) (:agents (agents/load-agents config))))
        f (when a (io/file (tests-dir a) (str id ".edn")))
        c (when (and f (.isFile f)) (try (edn/read-string (slurp f)) (catch Throwable _ nil)))]
    (cond
      (nil? a) {:error (str "no agent named " (pr-str (str nm)))}
      (not (map? c)) {:error (str "no case " (pr-str (str id)) " to record: write " (.getPath f) " with its :question first")}
      :else
      (let [replies (atom {})
            listen (fn [e d]
                     ;; a dispatched agent's predictors too: on replay they
                     ;; ask the same scripted model, in the order they asked
                     (when (and (= :agent.llm/response e) (:predictor-id d))
                       (let [r (try (json/read-str (str (:content d))) (catch Throwable _ (str (:content d))))]
                         (swap! replies update (str (:predictor-id d)) (fnil conj []) r))))
            r (run-case config nm (dissoc c :replies) {:lm lm :listen listen})
            expect (or (:expect c)
                       (cond-> {:answered (agent/answered? (:result r))}
                         (seq (:called r)) (assoc :called (:called r))))
            out (assoc c :replies @replies :expect expect)]
        (spit f (with-out-str (clojure.pprint/pprint out)))
        {:path (.getPath f) :replies @replies :expect expect :answer (:answer r)}))))

;; --- two agents compared -----------------------------------------------------------

(defn- arm-summary [runs]
  (let [n (count runs)]
    {:runs n
     :pass-rate (if (pos? n) (double (/ (count (filter :passed? runs)) n)) 0.0)
     :llm-calls (if (pos? n) (double (/ (reduce + (map :llm-calls runs)) n)) 0.0)
     :cost (reduce + 0.0 (keep :cost runs))
     :ms (if (pos? n) (long (/ (reduce + (map :ms runs)) n)) 0)}))

(defn- failures
  "Why runs failed, per agent and case, in the order they ran: `[{:agent
  :case :failed :runs :problems}]`, `:problems` each distinct one of its
  failed runs (byj-amud)."
  [runs]
  (vec (for [[[arm cid] rs] (group-by (juxt :agent :case) runs)
             :let [bad (remove :passed? rs)]
             :when (seq bad)]
         {:agent arm :case cid :failed (count bad) :runs (count rs)
          :problems (vec (distinct (mapcat :problems bad)))})))

(defn eval-agents
  "Agents `nm` and `other` on `nm`'s cases (those `only` names) on `lm`, a
  live model, `repeats` times each, alternately, each run in a scratch copy
  as `run-case` runs it and held to the case's `:expect` (byj-payl.13). No
  run starts once the runs so far cost `max-cost` dollars. Per agent its pass
  rate, model calls, cost and time; per case each one's pass rate; why
  each agent's runs of a case failed (`:failures`); and
  `evaluate/compare-scores` of `nm` against `other`, paired over the cases
  both finished — a difference within the noise is said as none."
  [config nm other {:keys [only repeats max-cost lm]}]
  (let [roster (:agents (agents/load-agents config))
        a (first (filter #(= (str nm) (:name %)) roster))
        b (first (filter #(= (str other) (:name %)) roster))
        cases (when a (remove :problem (load-cases a only)))
        repeats (max 1 (or repeats 1))
        spent (atom 0.0)
        stopped (atom nil)
        runs (atom [])]
    (cond
      (nil? a) {:error (str "no agent named " (pr-str (str nm)))}
      (nil? b) {:error (str "no agent named " (pr-str (str other)))}
      (empty? cases) {:error (str "no cases in " (.getPath (tests-dir a)))}
      :else
      (do
        (doseq [{:keys [id case]} cases
                r (range repeats)
                arm (if (even? r) [nm other] [other nm])
                :while (not @stopped)]
          (if (and max-cost (>= @spent max-cost))
            (reset! stopped (str "spend cap: $" (format "%.4f" @spent) " of $" max-cost))
            (let [t0 (System/currentTimeMillis)
                  x (run-case config arm case {:lm lm})
                  cost (double (or (get-in x [:result :usage :cost]) 0.0))]
              (swap! spent + cost)
              (swap! runs conj {:case id :agent (str arm) :passed? (:passed? x) :problems (:problems x)
                                :answer (:answer x)
                                :llm-calls (:llm-calls x) :cost cost :ms (- (System/currentTimeMillis) t0)}))))
        (let [by (group-by :agent @runs)
              per-case (fn [arm] (into {} (for [[cid rs] (group-by :case (get by (str arm)))]
                                            [cid (double (/ (count (filter :passed? rs)) (count rs)))])))
              pa (per-case nm) pb (per-case other)
              shared (sort (filter #(and (contains? pa %) (contains? pb %)) (map :id cases)))
              score (fn [m] (if (seq shared) (double (/ (reduce + (map m shared)) (count shared))) 0.0))
              xa {:score (score pa) :example-scores (mapv pa shared)}
              xb {:score (score pb) :example-scores (mapv pb shared)}
              cmp (ev/compare-scores xa xb)
              back (ev/compare-scores xb xa)]
          (cond-> {:agent (str nm) :against (str other) :repeats repeats
                   :arms {(str nm) (arm-summary (get by (str nm))) (str other) (arm-summary (get by (str other)))}
                   :cases (vec (for [cid shared] {:case cid (str nm) (pa cid) (str other) (pb cid)}))
                   ;; a pass rate alone left a person to run the case again
                   ;; by hand to learn why it failed (byj-amud)
                   :failures (failures @runs)
                   :compare cmp
                   ;; a bare comparison is no verdict: said as untested first
                   :verdict (cond (not (:tested? cmp))
                                  (str "untested: too few runs to weigh"
                                       (let [d (:diff cmp 0)]
                                         (cond (pos? d) (str " (" nm " ahead by " (format "%.2f" d) ")")
                                               (neg? d) (str " (" other " ahead by " (format "%.2f" (- d)) ")")
                                               :else "")))
                                  (:better? cmp) (str nm " is better than " other)
                                  (:better? back) (str other " is better than " nm)
                                  :else "no difference beyond the noise")
                   :runs @runs}
            @stopped (assoc :stopped @stopped)))))))
