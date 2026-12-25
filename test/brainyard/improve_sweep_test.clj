;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.improve-sweep-test
  "`byj improve run --mechanical` takes a sweep over loop options from
  candidate to staged proposal, and `status` and `archive` say what a run did
  (RFC-078, byj-60wn.16). Every run goes through the command, on a scripted
  mock: a turn looks about twice, writes the file its check asks for, and
  answers, so a loop does the task when its bound lets it get to the third
  iteration. Projects are temporary directories."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agent :as agent]
            [brainyard.effect :as fx]
            [brainyard.improve :as improve]
            [brainyard.improve-run :as improve-run]
            [brainyard.improve-run-test]
            [brainyard.improve-sweep :as sweep]
            [brainyard.json :as json]
            [brainyard.loop-eval :as loop-eval]
            [brainyard.loop-proposals :as loop-proposals]
            [brainyard.loop-tasks :as loop-tasks]
            [brainyard.main :as main]
            [brainyard.persist :as persist]
            [brainyard.project-loops :as project-loops]
            [brainyard.schedule :as schedule]
            [brainyard.tasks :as tasks]
            [brainyard.tools :as tools]
            [brainyard.workflow]))

(def ^:private fixture @#'brainyard.improve-run-test/fixture)
(def ^:private bounded @#'brainyard.improve-run-test/bounded)
(def ^:private quickly
  "Each run of a task in a bare directory, not a clone: every test here but
  `a-sweep-stages-the-one-value-that-wins`, whose runs are the command's own.
  In clones one test took 17 s with nothing else running, and on a loaded
  machine went past the suite's watchdog (byj-rs4q)."
  @#'brainyard.improve-run-test/quickly)

(defn byj
  "`byj args…` in this process, from a person's terminal unless `env` says
  otherwise: `{:exit :out :err}`."
  [env & args]
  (let [err (java.io.StringWriter.)
        code (atom nil)
        out (with-out-str
              (binding [*err* err
                        sweep/*getenv* (or env {})
                        main/*exit* (fn [c] (throw (ex-info "exit" {::exit c})))]
                (try (apply #'main/main* args)
                     (catch clojure.lang.ExceptionInfo e
                       (if-let [c (::exit (ex-data e))] (reset! code c) (throw e))))))]
    {:exit @code :out out :err (str err)}))

(defn- bound-to [& ns]
  {:nodes [:react/iterate] :opt :max-n
   :values (vec (for [n ns] {:to n :metric :score :direction :up}))})

(defn- project
  "A project whose loop has room for two iterations, the turn's script, and
  `axes` its sweep: `{:config :dir :script}`."
  [axes & [{:keys [counts] :or {counts [[:train 1] [:val 6] [:test 6]]}}]]
  (let [config (fixture {:in-force (bounded 2) :counts counts})
        dir (:project-dir config)
        script (str (io/file dir ".brainyard" "script.edn"))
        call (fn [tool args] {:reasoning "r" :tool-calls [{:name tool :args args}] :answer ""})]
    (spit script (pr-str [(call "list-dir" {:path "."}) (call "list-dir" {:path ".git"})
                          (call "write-file" {:path "out" :content "yes\n"})
                          {:reasoning "r" :tool-calls [] :answer "Done."}]))
    (when axes (spit (io/file (improve/improve-dir config) "sweep.edn") (pr-str {:axes axes})))
    {:config config :dir dir :script script}))

(defn- run-in-clones [{:keys [dir script]} & args]
  (apply byj nil "-C" dir "-p" "mock" "-m" (str "script:" script) "improve" "run" "--mechanical" "--in-process" args))

(defn- run [p & args]
  (quickly #(apply run-in-clones p args)))

(defn- reports
  "Every evaluation's report of the project."
  [config]
  (for [f (.listFiles (loop-eval/evals-dir config)) :when (str/ends-with? (.getName f) ".edn")] (edn/read-string (slurp f))))

(defn- files-of
  "Every file of the project's runs with what it holds: to see that a reader
  writes nothing."
  [config]
  (into {} (for [f (file-seq (improve/improve-dir config)) :when (.isFile f)] [(str f) (slurp f)])))

;; --- from candidate to proposal ---------------------------------------------------------

(deftest a-sweep-stages-the-one-value-that-wins
  (let [{:keys [config dir] :as p} (project [(bound-to 1 2 3 5)
                                             {:nodes [:react/none] :opt :max-n :values [{:to 1 :metric :score :direction :up}]}
                                             {:nodes [:react/think-act] :opt :no-such :values [{:to 1 :metric :score :direction :up}]}])
        {:keys [exit out]} (run-in-clones p)
        [r & others] (improve/runs config)
        entries (improve/read-archive config r)
        proposals (loop-proposals/list-proposals config)]
    (is (= [0 nil] [exit others]) out)
    (testing "each value but the one in force is a candidate, made from what is in force, stopped where it fails"
      (is (= [[1 :s1] [3 :s4] [5 :s2]] (map (juxt (comp :to :change) :stage-reached) entries)))
      (is (= [nil nil nil] (map :parent entries))))
    (testing "what the loop does not have, or has already, is named and skipped"
      (is (str/includes? out "skipped: :max-n of :react/none: the react loop in force has no such node"))
      (is (str/includes? out "skipped: :no-such of :react/think-act: the node does not say the option"))
      (is (str/includes? out "skipped: :max-n of :react/iterate → 2: it is what is in force")))
    (testing "exactly that candidate is staged, its why naming the one change, and nothing is in force"
      (is (= 1 (count proposals)))
      (let [{:keys [tree why report status]} (loop-proposals/read-proposal config (:name (first proposals)))]
        (is (= (bounded 3) (update tree 1 dissoc :based-on)))
        (is (str/includes? (str why) "One change: :max-n of :react/iterate, 2 → 3."))
        (is (= [:better :test] [(:verdict report) (get-in report [:split :name])]))
        (is (= "pending" status)))
      (is (= (bounded 2) (update (agent/resolve-tree "react" dir) 1 dissoc :based-on))))
    (testing "the held-out split was asked once, for it"
      (is (= 1 (count (filter #(= :test (get-in % [:split :name])) (reports config)))))
      (is (= ["c02"] (get-in (improve/read-run config r) [:final :asked]))))
    (testing "status and archive say so, and write nothing"
      (let [before (files-of config)
            {:keys [exit out]} (byj nil "-C" dir "improve" "status")
            a (:out (byj nil "-C" dir "improve" "archive" r))]
        (is (= 0 exit))
        (doseq [s [(str r ": finished") "spent $0.0000, with no ceiling" "3 of 3 candidate(s) tried; held-out split asked, about c02"
                   (str "staged loop/" (:name (first proposals)) " from c02")]]
          (is (str/includes? out s)))
        (doseq [s ["c01  :max-n of :react/iterate, 2 → 1" "stopped at s1: a turn did not end in an answer"
                   "predicted score up; on test it went 0.000 → 1.000, as predicted" "passed every stage"
                   "stopped at s2: a guard regressed: iterations"]]
          (is (str/includes? a s)))
        (let [j (json/read-str (:out (byj nil "-C" dir "improve" "status" "--json")))]
          (is (= [r "finished" 3 (:name (first proposals))] ((juxt :run :phase :candidates :staged) j))))
        (is (= 3 (count (:entries (json/read-str (:out (byj nil "-C" dir "improve" "archive" "--json")))))))
        (is (= before (files-of config)))))))

;; byj-60wn.20: what the accepted loops are, and the verdict there, are stood in for
(deftest a-sweep-says-what-came-of-earlier-wins
  (let [go (fn [worse?]
             (let [{:keys [config] :as p} (project [(bound-to 3)] {:counts [[:train 1] [:val 6] [:test 6]]})
                   {:keys [hash tasks]} (loop-tasks/read-set config "default")]
               (@#'brainyard.improve-run-test/write-set! config (vec (take 1 tasks)) "old")
               (with-redefs [loop-proposals/accepted (fn [& _] [{:id "react-1" :report {:set "old" :set-hash (loop-tasks/set-hash (take 1 tasks))}}
                                                                {:id "react-2" :report {:set "lost" :set-hash hash}}])
                             loop-eval/outdone? (constantly worse?)]
                 (assoc (run p) :config config :proposals (loop-proposals/list-proposals config)))))]
    (testing "staged, its why naming each set"
      (let [{:keys [exit out config proposals]} (go false)
            why (:why (loop-proposals/read-proposal config (:name (first proposals))))]
        (is (= [0 1] [exit (count proposals)]) out)
        (is (str/includes? (str why) "- task set old, which loop/react-1 was proven on: not worse"))
        (is (str/includes? (str why) "- task set lost, which loop/react-2 was proven on: not run, it is gone"))))
    (testing "not staged, and said"
      (let [{:keys [exit out proposals]} (go true)]
        (is (= [0 0] [exit (count proposals)]) out)
        (is (str/includes? out "nothing staged: c01 won the held-out split and lost an earlier win: task set old"))))))

(deftest a-sweep-with-nothing-better-stages-nothing
  (let [{:keys [config] :as p} (project [(bound-to 1)
                                         {:nodes [:react/think-act] :opt :zones
                                          :values [{:to [:agent-core :session-context :user-context :history-context] :metric :score :direction :up}]}])
        {:keys [exit out]} (run p)]
    (is (= 0 exit))
    (is (str/includes? out "nothing staged: no candidate passed every stage before the held-out split, which was not asked"))
    (is (= [:s1 :s3] (map :stage-reached (improve/read-archive config (first (improve/runs config))))))
    (is (empty? (loop-proposals/list-proposals config)))
    (is (not-any? #(= :test (get-in % [:split :name])) (reports config)))))

(deftest a-run-stopped-by-an-error-does-not-read-as-finished
  (let [says (fn [{:keys [config dir]} {:keys [exit out]} why]
               (let [r (first (improve/runs config))
                     read-back #(json/read-str (:out (byj nil "-C" dir "improve" % "--json")))]
                 (is (= 1 exit) out)
                 (doseq [o [out (:out (byj nil "-C" dir "improve" "status"))]]
                   (is (str/includes? o (str r ": ended before it was done: " why)))
                   (is (str/includes? o "\nnothing staged\n"))
                   (is (not (str/includes? o (str r ": finished")))))
                 (is (= ["ended" why nil] ((juxt :phase :why :staged) (read-back "status"))))
                 (is (= "ended" (:phase (read-back "archive"))))
                 (is (empty? (loop-proposals/list-proposals config)))))]
    (testing "a winner that cannot be staged"
      (let [p (project [(bound-to 3)])]
        (says p (with-redefs [loop-eval/stage-evaluated! (fn [& _] {:error "no room to keep it"})] (run p))
              "c01 won the held-out split and could not be staged: no room to keep it")))
    (testing "a candidate whose stages cannot be run"
      (let [p (project [(bound-to 3)])]
        (says p (with-redefs [improve-run/evaluate! (fn [& _] {:error "no such candidate"})] (run p))
              "no such candidate")))
    (testing "a held-out split that cannot be asked"
      (let [p (project [(bound-to 3)])]
        (says p (with-redefs [improve-run/finish! (fn [& _] {:error "another model"})] (run p))
              "another model")))))

;; --- what is swept is data ------------------------------------------------------------------

(defn- nodes-of [tree]
  (into {} (for [x (tree-seq coll? seq tree) :when (and (vector? x) (map? (second x)))] [(:id (second x)) (second x)])))

(deftest a-candidate-is-one-change
  (let [config (assoc (fixture {:in-force nil}) :max-iterations 100 :max-prompt-tokens 400000)
        base (nodes-of (project-loops/bundled-tree "react"))
        {:keys [candidates skipped]} (sweep/candidates config "react" (sweep/sweep config))]
    (testing "the bundled sweep is all of it on the bundled loop"
      (is (= [[:max-n 100 50] [:max-n 100 200] [:max-prompt-tokens 400000 200000] [:max-prompt-tokens 400000 100000]]
             (take 4 (map (juxt :opt :from :to) candidates))))
      (is (= :zones (:opt (last candidates))))
      (is (= [] skipped)))
    (doseq [{:keys [nodes opt to tree prediction]} candidates]
      (let [now (nodes-of tree)]
        (is (= (set nodes) (set (for [[id o] now :when (not= o (base id))] id))) "no other node")
        (is (every? #(= (assoc (base %) opt to) (now %)) nodes) "and no other option")
        (is (= (set (keys base)) (set (keys now))))
        (is (= #{:metric :direction} (set (keys prediction))) "each says what it expects")
        (is (nil? (loop-proposals/problems config tree nil)))))
    (testing "a value in force through the config is no candidate"
      (is (= [200] (map :to (:candidates (sweep/candidates (assoc config :max-iterations 50) "react" {:axes [(bound-to 50 200)]}))))))))

(deftest a-value-that-changes-nothing-on-the-runs-model-is-skipped
  ;; byj-60wn.27: a 200K window is compacted at 172,627 tokens whether the
  ;; ceiling is 400000 or 200000, and a live run paid to compare the two
  (let [config (assoc (fixture {:in-force nil}) :max-iterations 100 :max-prompt-tokens 400000)
        axis {:nodes [:react/budget :react/rebudget] :opt :max-prompt-tokens :default :config/max-prompt-tokens
              :values [{:to 200000 :metric :tokens :direction :down} {:to 100000 :metric :tokens :direction :down}]}
        on (fn [config model]
             (let [{:keys [candidates skipped]} (sweep/candidates config "react" {:axes [axis]} {:model model})]
               [(mapv :to candidates) (mapv (juxt :to :why) skipped)]))
        nothing [200000 "it changes nothing on this run's model: it comes to 172627, as what is in force does"]]
    (is (= [[100000] [nothing]] (on config "claude-haiku-4-5")) "a 200K window")
    (is (= [[200000 100000] []] (on config "claude-opus-4-7")) "a 1M window")
    (is (= [[200000 100000] []] (on config (str "alias-" (System/nanoTime)))) "a window nobody has said yet: tried")
    (is (= [[100000] [nothing]] (on (assoc config :max-context-tokens 200000) "claude-opus-4-7")) "the person's own window")
    (is (= [] (first (on (assoc config :enable-context-budget false) "claude-opus-4-7"))) "nothing is compacted at all")
    (testing "with nothing else to try no run is started, and it says what was skipped"
      (let [f (io/file (improve/improve-dir config) "sweep.edn")]
        (io/make-parents f)
        (spit f (pr-str {:axes [(update axis :values subvec 0 1)]}))
        (let [r (binding [sweep/*getenv* {}] (sweep/run! config {:lm {:provider :anthropic :model "claude-haiku-4-5"} :max-usd 1}))]
          (is (= "the sweep has nothing to try on the loop in force" (:error r)))
          (is (= [(str "skipped: :max-prompt-tokens of :react/budget and :react/rebudget → 200000: " (second nothing))]
                 (sweep/skipped-lines r)))
          (is (= [] (improve/runs config))))))))

(deftest a-sweep-is-data-a-project-replaces-and-bad-data-starts-no-run
  (let [{:keys [config] :as p} (project [(bound-to 7)])
        f (io/file (improve/improve-dir config) "sweep.edn")]
    (is (= [7] (map :to (:candidates (sweep/candidates config "react" (sweep/sweep config))))))
    (doseq [[text why] {"{:axes" "does not read"
                        "[]" "is no map"
                        "{:axes []}" ":axes is a vector of maps"
                        (pr-str {:axes [(assoc (bound-to 1) :opt :fn)]}) "not its :id or :fn"
                        (pr-str {:axes [(bound-to 1 1)]}) "there twice"
                        (pr-str {:axes [(bound-to)]}) ":values"
                        (pr-str {:axes [(assoc (bound-to) :values [{:to 1 :direction :up}])]}) "predicts a :metric"
                        (pr-str {:axes [(assoc (bound-to) :values [{:to 1 :metric :score}])]}) "predicts a :direction"
                        (pr-str {:axes [(bound-to 2)]}) "nothing to try"}]
      (spit f text)
      (let [{:keys [exit err]} (run p)]
        (is (= 1 exit) text)
        (is (str/includes? err why) text)))
    (is (= [] (improve/runs config)))
    (is (empty? (reports config)))))

;; --- who may start one, and on what ------------------------------------------------------------

(deftest a-run-is-started-by-a-person
  (let [{:keys [config dir script]} (project [(bound-to 3)])
        from-tool {"BYJ_TOOL_SHELL" "1"}
        {:keys [exit err]} (byj from-tool "-C" dir "-p" "mock" "-m" (str "script:" script) "improve" "run" "--mechanical" "--in-process")]
    (is (= 1 exit))
    (is (str/includes? err "started by a person"))
    (is (= [[] []] [(improve/runs config) (vec (reports config))]) "no run is there, and nothing was run")
    (is (:error (binding [sweep/*getenv* from-tool] (sweep/run! config {}))) "whoever calls")
    (testing "status and archive only read, and answer from there too"
      (doseq [sub ["status" "archive"]]
        (is (= [0 "no improvement run in this project yet\n"] ((juxt :exit :out) (byj from-tool "-C" dir "improve" sub))))))
    (testing "an agent's shell, a background one, a schedule's watch and a workflow's check are marked"
      (let [echo "echo mark=$BYJ_TOOL_SHELL"]
        (is (str/includes? (:output (tools/bash {:command echo} {:config {:working-dir dir}})) "mark=1"))
        (is (str/includes? (:output (fx/run-value!! (tasks/bash-task {:command echo :working-dir dir}))) "mark=1"))
        (is (= "mark=1" (:value (schedule/probe! dir {:type :shell :cmd echo}))))
        (is (str/includes? (:tail (#'brainyard.workflow/run-check echo dir 20000)) "mark=1"))))))

(deftest a-run-that-may-not-start-says-why
  (let [{:keys [config dir script] :as p} (project [(bound-to 3)])
        no-run? (fn [{:keys [exit out err]} code part]
                  (is (= code exit) part)
                  (is (not (str/includes? (str out err) "measured against its own copy")) part)
                  (is (str/includes? err part))
                  (is (= [] (improve/runs config)) part))]
    (no-run? (with-redefs [brainyard.launch/make-lm (fn [& _] {:provider :anthropic :model "claude-sonnet-5"})]
               (byj nil "-C" dir "improve" "run" "--mechanical" "--in-process"))
             1 "needs a cap of its own, in USD: give --max-usd")
    (no-run? (run p "--max-usd" "lots") 2 "--max-usd needs dollars above 0")
    (no-run? (run p "--tasks" "none") 1 "no task set none")
    (no-run? (run p "surprise") 2 "usage: byj improve run")
    (let [{:keys [config] :as p} (project [(bound-to 3)] {:counts [[:train 1] [:val 1]]})
          {:keys [exit err]} (run p)]
      (is (= [1 []] [exit (improve/runs config)]))
      (is (str/includes? err "the test split of task set default has no task to score")))
    (is (= 1 (:exit (byj nil "-C" dir "improve" "status" "run-0"))) "a run that is not there")))

;; --- a run that did not come to its end -----------------------------------------------------------

(deftest an-ended-run-says-why
  (let [{:keys [config dir] :as p} (project [(bound-to 3 5)] {:counts [[:train 1] [:val 2] [:test 1]]})
        n (atom 0)
        ;; the A/A's four turns cost nothing; the fifth, with no cap, does
        {:keys [exit out]} (with-redefs [loop-eval/default-run-turn
                                         (let [real loop-eval/default-run-turn]
                                           (fn [m] (cond-> (real m)
                                                     (not= "scripted" (get-in m [:lm :model]))
                                                     (assoc :usage {:cost (if (< 4 (swap! n inc)) 0.25 0.0)}))))]
                             (run p))
        status (:out (byj nil "-C" dir "improve" "status"))]
    (is (= 1 exit))
    (is (str/includes? out "ended before it was done: it spent money and has no cap"))
    (is (str/includes? status "spent $0.2500, with no ceiling"))
    (is (str/includes? status "1 of 2 candidate(s) tried; held-out split not asked"))
    (is (str/includes? status "nothing staged"))
    (is (str/includes? (:out (byj nil "-C" dir "improve" "archive")) "stopped at s2: it spent money and has no cap"))
    (is (empty? (loop-proposals/list-proposals config)))))

(defn run-and-die!
  "What the other process of a test does: the command, killed (`kill -9`) in
  its turn `at` on the run's own model, 5 when none."
  [dir script & [at]]
  (let [n (atom 0) real loop-eval/default-run-turn]
    (with-redefs [loop-eval/default-run-turn
                  (fn [m]
                    (when (and (not= "scripted" (get-in m [:lm :model])) (= (or at 5) (swap! n inc)))
                      (spit (io/file dir "at-work") (:out (byj nil "-C" dir "improve" "status")))
                      (fx/sh {} "kill" "-9" (str (persist/own-pid))))
                    (real m))]
      (run {:dir dir :script script}))
    (println "survived")))

(deftest an-interrupted-run-is-read-and-explained
  (let [{:keys [dir script]} (project [(bound-to 3)] {:counts [[:train 1] [:val 2] [:test 1]]})
        {:keys [out err]} (fx/sh {:out :string :err :string} "jolt" "-A:test" "-e"
                                 (str "(require 'brainyard.improve-sweep-test) "
                                      (pr-str (list 'brainyard.improve-sweep-test/run-and-die! dir script))))
        status (byj nil "-C" dir "improve" "status")]
    (is (str/includes? (slurp (io/file dir "at-work")) "running, taking c01 through s2, candidate 1 of 1") err)
    (is (not (str/includes? out "survived")))
    (is (= 0 (:exit status)))
    (is (str/includes? (:out status) "interrupted: its process is gone. It was taking c01 through s2, candidate 1 of 1"))
    (is (str/includes? (:out (byj nil "-C" dir "improve" "archive")) "not finished: the run stopped with s1 passed"))))

;; byj-60wn.26
(deftest an-interrupted-run-is-taken-up-after-the-last-stage-that-ended
  (let [{:keys [config dir script]} (project [(bound-to 1 3)])
        ;; twelve turns of A/A, two of S2, and the sixth of S3's twelve
        {:keys [err]} (fx/sh {:out :string :err :string} "jolt" "-A:test" "-e"
                             (str "(require 'brainyard.improve-sweep-test) "
                                  (pr-str (list 'brainyard.improve-sweep-test/run-and-die! dir script 20))))
        r (first (improve/runs config))
        before (improve/read-run config r)
        turns (atom 0)
        resume (fn [env & args]
                 (let [real loop-eval/default-run-turn]
                   (with-redefs [loop-eval/default-run-turn
                                 (fn [m] (when (not= "scripted" (get-in m [:lm :model])) (swap! turns inc)) (real m))]
                     (quickly #(apply byj env "-C" dir (concat args ["improve" "run" "--resume" r "--in-process"]))))))
        refused (fn [res code part]
                  (is (= code (:exit res)) part)
                  (is (str/includes? (:err res) part)))]
    (is (= [:s2 nil] (let [e (peek (improve/read-archive config r))] [(:passed e) (:why e)])) err)
    (is (str/includes? (:out (byj nil "-C" dir "improve" "status")) (str "byj improve run --resume " r " goes on with it")))
    (testing "what may not be is refused, and the run left as it was"
      (refused (resume {"BYJ_TOOL_SHELL" "1"}) 1 "started by a person")
      (refused (resume nil "-p" "mock" "-m" "another") 1 "the run's model is")
      (refused (resume nil "--max-usd" "3") 2 "the run has its own")
      (refused (byj nil "-C" dir "improve" "run" "--resume" "run-0") 1 "there is no such file")
      (is (= [before 0] [(improve/read-run config r) @turns])))
    (testing "on its own model and its own plan, whatever the sweep says by now"
      (spit (io/file (improve/improve-dir config) "sweep.edn") (pr-str {:axes [(bound-to 9)]}))
      (let [{:keys [exit out err]} (resume nil)]
        (is (= 0 exit) (str out err))
        (is (= 24 @turns) "S3 from its start, and S4: neither the A/A nor S2 again")
        (is (= [[1 :s1] [3 :s4]] (map (juxt (comp :to :change) :stage-reached) (improve/read-archive config r))))
        (is (= (:aa before) (:aa (improve/read-run config r))))
        (is (= [[r] 1] [(improve/runs config) (count (loop-proposals/list-proposals config))]))))
    (refused (resume nil) 1 (str r " is finished"))))
