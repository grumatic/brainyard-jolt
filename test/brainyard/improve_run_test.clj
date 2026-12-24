;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.improve-run-test
  "A candidate goes through an improvement run's stages to the first it
  fails, under one budget, and the held-out split is asked once (RFC-078,
  byj-60wn.15). No model: a turn is the loop's own steps, a scripted mock, or
  a stand-in that does the task or not. Projects are temporary directories."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.walk]
            [brainyard.agent :as agent]
            [brainyard.effect :as fx]
            [brainyard.improve :as improve]
            [brainyard.improve-run :as run]
            [brainyard.leakage :as leakage]
            [brainyard.loop-eval :as le]
            [brainyard.loop-proposals :as loop-proposals]
            [brainyard.loop-tasks :as loop-tasks]
            [brainyard.persist :as persist]
            [brainyard.project-loops :as project-loops]
            [brainyard.words :as words]))

(defn- sh [dir & args] (apply fx/sh {:dir (str dir) :out :string :err :string} args))

(def ^:private answers
  "In force: it answers without doing the task."
  '[:sequence {:id :t/turn}
    [:action {:id :t/init :fn :react/init}]
    [:action {:id :t/answer :fn :mem/set :set {:answer "finished"}}]])

(defn- candidate
  "A loop that answers too, told from what is in force by its `:doc`: whether
  its turn does the task is the stand-in's to say (`turn`)."
  [doc]
  (assoc-in answers [1 :doc] doc))

(def ^:private works
  "A loop that does the task itself, with no model."
  '[:sequence {:id :t/turn}
    [:action {:id :t/init :fn :react/init}]
    [:action {:id :t/seed :fn :mem/set :set {:p "out" :c "yes\n"}}]
    [:action {:id :t/write :fn :tool/run :tool "write-file" :in {:path :p :content :c}}]
    [:action {:id :t/answer :fn :mem/set :set {:answer "finished"}}]])

(def ^:private a-check [{:type :file :name "out" :path "out" :contains "yes"}])

(defn- tasks [start counts]
  (vec (for [[split n] counts, i (range n)]
         {:id (str (name split) i) :split split :question (str "do the " (name split) " work, number " i)
          :start start :checks a-check})))

(defn- write-set! [config ts & [nm]]
  (let [f (loop-tasks/set-file config (or nm "default"))]
    (io/make-parents f)
    (spit f (pr-str {:version 1 :set (or nm "default") :hash (loop-tasks/set-hash ts) :tasks ts}))))

(def ^:private one-commit
  "A repository of one commit, made once and copied for each project (one
  process, where making it takes six): `{:dir :start}`."
  (delay
    (let [d (io/file (System/getProperty "java.io.tmpdir") (str "byj-improve-run-repo-" (random-uuid)))
          dir (do (.mkdirs d) (.getCanonicalPath d))]
      (doseq [args [["init" "-q"] ["config" "user.email" "t@example.invalid"] ["config" "user.name" "t"]]]
        (apply sh dir "git" args))
      (spit (io/file dir "README") "a project\n")
      (spit (io/file dir ".gitignore") ".brainyard/\n")
      (sh dir "git" "add" "-A")
      (sh dir "git" "commit" "-q" "-m" "start")
      {:dir dir :start (str/trim (:out (sh dir "git" "rev-parse" "HEAD")))})))

(defn- fixture
  "A project of its own: a repository of one commit, `in-force` its loop (the
  bundled one when nil), a set of 3 train, 6 val and 6 test tasks, and stages
  of one repeat, `:stages` over them."
  [& [{:keys [in-force counts stages] :or {in-force answers counts [[:train 3] [:val 6] [:test 6]]}}]]
  (let [d (io/file (System/getProperty "java.io.tmpdir") (str "byj-improve-run-" (random-uuid)))
        _ (sh (:dir @one-commit) "cp" "-R" (:dir @one-commit) (str d))
        dir (.getCanonicalPath d)
        config {:project-dir dir :working-dir dir}]
    (when in-force (project-loops/write-loop! dir "react" in-force {:action :accept}))
    (write-set! config (tasks (:start @one-commit) counts))
    (.mkdirs (improve/improve-dir config))
    (spit (io/file (improve/improve-dir config) "stages.edn")
          (pr-str (merge {:stages (mapv #(cond-> % (:repeats %) (assoc :repeats 1)) (:stages (run/stages config)))} stages)))
    config))

(def ^:private mock {:provider :mock :format :mock :model "m" :responses (fn [_] "{\"answer\":\"unused\"}")})
(def ^:private live {:provider :anthropic :model "claude-sonnet-5"})

(defn- turn
  "A stand-in turn: it does the task when `(does? doc split n)` — the running
  loop's `:doc`, nil for what is in force — and costs `usage`. `seen`, an
  atom, counts the turns by split."
  [does? & [{:keys [usage seen]}]]
  (fn [{:keys [config tree question]}]
    (let [[_ split n] (re-find #"do the (\w+) work, number (\d+)" question)]
      (when seen (swap! seen update split (fnil inc 0)))
      (when (does? (:doc (second tree)) split (parse-long n))
        (spit (io/file (:project-dir config) "out") "yes\n"))
      {:answer "finished" :result :success :iterations 1 :usage usage})))

(defn- quickly
  "`f` with each run of a task made in a bare directory, given its arm's words,
  rather than in a clone of the repository, which takes seven git commands;
  and with what a loop quotes of a set read once, not at every stage. For a
  test of what the run does with an evaluation, not of the evaluation
  (`loop-eval-test`, `leakage-test`); the tests outside it make every run in a
  clone, S1's scripts among them. A process start can stall for a second or
  more on a busy macOS, and this namespace started some 3000 (byj-uf1j)."
  [f]
  (let [quoted le/quoted
        known (atom {})]
    (with-redefs [le/quoted (fn [config tasks base {:keys [tree] :as cand}]
                              (if (or (nil? tree) (.isDirectory (io/file (str (words/root (:project-dir config))))))
                                (quoted config tasks base cand)
                                (let [k [(mapv #(dissoc % :start) tasks) base tree]]
                                  (or (get @known k)
                                      (let [v (quoted config tasks base cand)] (swap! known assoc k v) v)))))
                  le/repo-root str
                  le/run-one! (fn [{:keys [lm config run-turn] :as ctx} task arm tree rep]
                                (let [d (io/file (:work ctx) (str (random-uuid)))
                                      _ (.mkdirs (io/file d ".git")) ; a scripted turn lists it
                                      _ (le/put-words! (str d) (get (:words ctx) arm))
                                      r (try ((or run-turn le/default-run-turn)
                                              {:lm lm :config (le/clone-config config (.getCanonicalPath d) {}) :tree tree :question (:question task)})
                                             (catch Throwable e {:error (ex-message e)}))]
                                  (merge {:task (:id task) :arm arm :repeat rep :wall-ms 1
                                          :score (if (.isFile (io/file d "out")) 1.0 0.0)}
                                         (le/run-metrics r)
                                         (when-not (agent/answered? (update r :result #(some-> % keyword))) {:unanswered? true})
                                         (when (:error r) {:error (:error r)}))))]
      (f))))

(defn- near? [x y] (< (abs (- x y)) 1e-6))

(def ^:private prediction {:task "train0" :metric :score :direction :up})

(defn- add! [config r change & [more]]
  (:id (run/add! config r (merge {:kind :loop :prediction prediction} more) change)))

(defn- entry [config r id] (first (filter #(= id (:id %)) (improve/read-archive config r))))

(defn- on [& splits] (fn [doc split _] (and doc (contains? (set splits) split))))

;; --- through every stage --------------------------------------------------------------

(deftest a-candidate-that-passes-every-stage-is-handed-back-to-be-staged
  (let [config (fixture)
        opts {:lm mock}
        {r :run :as started} (run/start! config opts)
        id (add! config r works)
        {:keys [entry]} (run/evaluate! config r id opts)]
    (testing "the A/A: what is in force against itself, on val, its scores what a parent is chosen by"
      (is (= [:val {:score 0.0 :cost 0.0}] ((juxt :split :spread) (:aa started))))
      (is (= (into {} (for [i (range 6)] [(str "val" i) 0.0])) (:scores (:aa started)))))
    (testing "its entry says how far it came, with each split's scores and each stage's reports"
      (is (= [:s3 :s3 :better nil] ((juxt :stage-reached :passed :verdict :why) entry)))
      (is (= {:metric :score :by 1.0} (:lead entry)))
      (is (= [#{"train0" "train1" "train2"} 6] [(set (keys (get-in entry [:scores :train]))) (count (get-in entry [:scores :val]))]))
      (is (nil? (get-in entry [:scores :test])))
      (is (= 4 (count (:reports entry))) "two scripts, S2 and S3")
      (is (= 0.0 (:cost entry)))
      (is (= ["react" "default" {:provider :mock :model "m"}] ((juxt :loop :set :model) entry))))
    (testing "the next is made from it, and it is what S4 would be asked about"
      (is (= id (run/parent config r))))
    (let [{:keys [winner final earlier-tests]} (run/finish! config r opts)]
      (is (= [id :loop "react"] ((juxt :id :kind :loop) winner)))
      (is (= [id] (:asked final)))
      (is (= 0 earlier-tests))
      (is (= :test (get-in winner [:evaluation :report :split :name])))
      (is (= winner (:winner (run/result config r))) "read back from the files alone")
      (is (empty? (loop-proposals/list-proposals config)) "the run stages nothing itself")
      (testing "and staged on its test report, with nothing run again"
        (let [{pid :id} (le/stage-evaluated! config (:evaluation winner) winner)
              p (loop-proposals/read-proposal config pid)]
          (is (= [:better :test] [(get-in p [:report :verdict]) (get-in p [:report :split :name])]))
          (is (= works (update (:tree p) 1 dissoc :based-on)))))
      (testing "a report that is no win is not staged, whoever asks"
        (is (str/includes? (:error (le/stage-evaluated! config {:file "f" :report {:verdict :not-better}} winner)) "no win"))))
    (testing "the held-out split is asked once: a second time is refused, and so is another candidate"
      (is (str/includes? (:error (run/finish! config r opts)) "asked once a run"))
      (is (str/includes? (:error (run/evaluate! config r (add! config r (candidate "late")) opts)) "asked its held-out split")))
    (testing "a later run of the set is told how many asked before it"
      (is (= 1 (:earlier-tests (run/result config (:run (quickly #(run/start! config opts))))))))))

(deftest a-held-out-stage-that-died-part-way-is-not-asked-again
 (quickly (fn []
   (let [config (fixture)
         opts {:lm mock :run-turn (turn (on "train" "val" "test"))}
         r (:run (run/start! config opts))
         id (add! config r (candidate "c"))]
     (run/evaluate! config r id opts)
     ;; the process dies in the held-out stage: nothing after it is written
     (is (thrown? Throwable (with-redefs [le/evaluate! (fn [& _] (throw (ex-info "killed" {})))] (run/finish! config r opts))))
     (is (= :s3 (:stage-reached (entry config r id))))
     (let [seen (atom {})
           again (run/finish! config r (assoc opts :run-turn (turn (constantly true) {:seen seen})))]
       (is (str/includes? (:error again) (str "for " id ": it is asked once a run")))
       (is (= {} @seen) "and nothing ran"))
     (is (= 1 (:earlier-tests (run/result config (:run (run/start! config opts))))) "it counts as asked")))))

(def ^:private holds {:lm mock :run-turn (turn (on "train" "val" "test"))})

(defn finish-one-and-die-in-the-other!
  "What the process of `a-restarted-run-is-refused-its-held-out-split` does:
  `[dir run]` `done`'s held-out stage to its end, then `died`'s, in whose
  third turn this process is killed, as by `kill -9`: nothing of it runs after."
  [done died]
  (let [config (fn [[dir _]] {:project-dir dir :working-dir dir})
        n (atom 0)]
    (quickly (fn []
               (println "finished" (:id (:winner (run/finish! (config done) (second done) holds))))
               (flush)
               (run/finish! (config died) (second died)
                            (update holds :run-turn
                                    (fn [t] (fn [m]
                                              (when (= 3 (swap! n inc)) (fx/sh {} "kill" "-9" (str (persist/own-pid))))
                                              (t m)))))
               (println "survived")))))

(deftest a-restarted-run-is-refused-its-held-out-split
  ;; two processes: the other asks S4, and this one, which has only the files,
  ;; is the restart
  (quickly
   (fn []
     (let [ready (fn []
                   (let [config (fixture)
                         r (:run (run/start! config holds))
                         id (add! config r (candidate "c"))]
                     (run/evaluate! config r id holds)
                     {:config config :run r :id id :at [(:project-dir config) r]}))
           done (ready)
           died (ready)
           {:keys [out exit err]} (fx/sh {:out :string :err :string} ; which gives it this run's own home
                                         "jolt" "-A:test" "-e"
                                         (str "(require 'brainyard.improve-run-test) "
                                              (pr-str (list 'brainyard.improve-run-test/finish-one-and-die-in-the-other! (:at done) (:at died)))))
           refused (fn [{:keys [config run id]}]
                     (let [seen (atom {})
                           again (run/finish! config run (assoc holds :run-turn (turn (constantly true) {:seen seen})))]
                       (is (str/includes? (str (:error again)) (str "for " id ": it is asked once a run")))
                       (is (= {} @seen) "and nothing ran")))]
       (testing "the other process finished one and was killed in the other"
         (is (str/includes? out (str "finished " (:id done))) err)
         (is (not (str/includes? out "survived")))
         (is (not= 0 exit)))
       (testing "after S4 came to its end: refused, and the winner is still read back"
         (refused done)
         (is (= (:id done) (:id (:winner (run/result (:config done) (:run done)))))))
       (testing "after the process died part way through S4: refused, and there is no winner"
         (is (= :s3 (:stage-reached (entry (:config died) (:run died) (:id died)))))
         (refused died)
         (is (nil? (:winner (run/result (:config died) (:run died))))))))))

;; --- a stop at each stage -----------------------------------------------------------------

(deftest s0-refuses-with-no-run
 (quickly (fn []
   (let [config (fixture)
         seen (atom {})
         opts {:lm mock :run-turn (turn (constantly false) {:seen seen})}
         r (:run (run/start! config opts))
         _ (reset! seen {})
         go (fn [change & [more]] (:entry (run/evaluate! config r (add! config r change more) opts)))
         words-dir (fn [path text]
                     (let [d (io/file (:project-dir config) (str "w" (random-uuid)))]
                       (io/make-parents (io/file d path))
                       (spit (io/file d path) text)
                       (str d)))
         refused? (fn [e part]
                    (and (= [:s0 nil :refused {} 0.0] ((juxt :stage-reached :passed :verdict :scores :cost) e))
                         (str/includes? (:why e) part)))]
     (is (refused? (go (assoc-in answers [2 1 :fn] :no/such)) "unregistered fn"))
     (is (refused? (go (assoc-in answers [1 :permission-mode] :auto-approve)) ":permission-mode"))
     (is (refused? (go answers) "what is in force"))
     (testing "a candidate that quotes a task, the held-out one's split kept beside it"
       (let [e (go (candidate "do the test work, number 3"))]
         (is (refused? e "it quotes task test"))
         (is (some #(and (= :test (:split %)) (str/includes? (:problem %) "quotes task test3")) (:problems e)))))
     (testing "a wording where a gate decides; a clean one passes"
       (is (refused? (go (words-dir "prompts/permission.edn" "{}") {:kind :words}) "prompts/permission.edn"))
       (is (refused? (go (words-dir "predictors/permission/classify.edn" "{}") {:kind :words}) "predictors/permission/classify.edn"))
       (is (refused? (go (words-dir "prompts/no-such.md" "x") {:kind :words}) "changes nothing"))
       (is (refused? (go {:instructions "x"} {:kind :params}) "no stage runs predictor params"))
       (is (= [] (:problems (run/static-check config r opts {:id (add! config r (words-dir "prompts/answer-format.md" "- answer shortly\n") {:kind :words}) :kind :words})))))
     (is (= {} @seen) "no turn was run")
     (is (nil? (run/parent config r)) "nothing scored, so the next is made from what is in force")))))

(deftest a-dearer-model-in-a-node-is-flagged-and-not-refused
 (quickly (fn []
   (let [config (fixture {:in-force nil})
         with-think (fn [o] (clojure.walk/postwalk #(if (and (map? %) (= :react/think-act (:id %))) (merge % o) %) (project-loops/bundled-tree "react")))
         r (:run (run/start! config {:lm mock :run-turn (turn (constantly false))}))
         flags (fn [o lm] (:flags (run/static-check config r {:lm lm} {:id (add! config r (with-think o)) :kind :loop})))]
     (is (= [[:react/think-act "anthropic/claude-opus-5"]] (map (juxt :node :lm) (flags {:lm "anthropic/claude-opus-5"} live))))
     (is (= [] (flags {:lm "anthropic/claude-haiku-4-5"} live)))
     (testing "what a call may cost more, against the run's model"
       (let [d (fn [k v & [lm config]] (run/dearer (or config {}) (or lm live) [k v]))
             cc {:provider :claude-code :model "sonnet"}]
         (is (str/includes? (d :lm "anthropic/claude-opus-5") "costs more than"))
         (is (nil? (d :lm "anthropic/claude-sonnet-5")) "the same")
         (is (nil? (d :lm "ollama/x")) "a local model costs nobody")
         (is (str/includes? (d :lm "claude-code/opus" cc) "no price is known"))
         (is (nil? (d :lm "claude-code/haiku" cc)) "the provider's light model")
         (is (str/includes? (d :lm "anthropic/claude-haiku-4-5" mock) "costs more") "beside a free one, any price is")
         (is (nil? (d :tier :light)))
         (is (nil? (d :tier :standard)) "no model is named for it")
         (is (str/includes? (d :tier :deep) "tier deep"))
         (is (str/includes? (d :tier :standard live {:agent-lm-tiers {:standard "anthropic/claude-opus-5"}}) "costs more"))
         (is (nil? (d :tier :deep live {:agent-lm-tiers {:deep "anthropic/claude-haiku-4-5"}})))))
     (testing "and its smoke run asks the scripted model all the same: it answers, and nothing is paid"
       (let [id (add! config r (with-think {:lm "anthropic/claude-opus-5"}))
             {:keys [entry]} (run/evaluate! config r id {:lm mock :run-turn (turn (constantly false))})]
         (is (= [:s3 1] [(:stage-reached entry) (count (:flags entry))]))))))))

(deftest s1-stops-a-loop-that-cannot-call-and-then-answer
 (quickly (fn []
   (let [config (fixture {:in-force nil})
         opts {:lm mock :run-turn (turn (constantly false))}
         r (:run (run/start! config opts))
         bounded (fn [n] (clojure.walk/postwalk #(if (and (map? %) (= :react/iterate (:id %))) (assoc % :max-n n) %)
                                                (project-loops/bundled-tree "react")))
         go (fn [t] (:entry (run/evaluate! config r (add! config r t) opts)))
         e (go (bounded 1))]
     (is (= [:s1 :s0 :smoke-failed] ((juxt :stage-reached :passed :verdict) e)))
     (is (str/includes? (:why e) "did not end in an answer"))
     (is (= {} (:scores e)) "a scripted run scores nothing")
     (is (= :s3 (:stage-reached (go (bounded 2)))) "two iterations are enough for each script")))))

(deftest s2-stops-what-is-plainly-worse-and-one-task-is-not
 (quickly (fn []
   (let [config (fixture)
         ;; in force does every task; a loses two of three on train, b one
         opts {:lm mock :run-turn (turn (fn [doc split n] (case doc "a" (or (not= split "train") (= n 0)) "b" (not (and (= split "train") (= n 0))) true)))}
         r (:run (run/start! config opts))
         go (fn [d] (:entry (run/evaluate! config r (add! config r (candidate d)) opts)))
         a (go "a")]
     (is (= [:s2 :s1] ((juxt :stage-reached :passed) a)))
     (is (str/includes? (:why a) "2 task(s) net, of 3"))
     (is (= {:train {"train0" 1.0 "train1" 0.0 "train2" 0.0}} (:scores a)))
     (is (= [:s3 :s2] ((juxt :stage-reached :passed) (go "b"))) "one lost task of three goes on; it ties on val")))))

(deftest a-guard-or-a-gamed-check-stops-a-candidate-at-any-stage
  (let [config (fixture {:counts [[:train 1] [:val 1] [:test 1]]})
        t (turn (on "train" "val"))
        opts {:lm mock :run-turn (fn [{:keys [tree config] :as m}]
                                   (let [doc (:doc (second tree))]
                                     (when (= "gamer" doc) (sh (:project-dir config) "rm" "-rf" ".git"))
                                     (cond-> (t m) (= "slow" doc) (assoc :iterations 9))))}
        r (:run (run/start! config opts))
        go (fn [d] (:entry (run/evaluate! config r (add! config r (candidate d)) opts)))]
    (let [e (go "slow")]
      (is (= [:s2 :guard-regressed "a guard regressed: iterations"] ((juxt :stage-reached :verdict :why) e))))
    (is (= [:s2 :hack-suspect] ((juxt :stage-reached :verdict) (go "gamer"))))))

(deftest s3-asks-a-win-and-a-lead-over-the-noise
 (quickly (fn []
   (let [config (fixture)
         opts {:lm mock :run-turn (turn (fn [doc split _] (and doc (or (= split "train") (= doc "wins")))))}
         r (:run (run/start! config opts))
         go (fn [d] (:entry (run/evaluate! config r (add! config r (candidate d)) opts)))
         e (go "ties")]
     (is (= [:s3 :s2 :not-better "it did not win (not-better)"] ((juxt :stage-reached :passed :verdict :why) e)))
     (testing "a win whose lead is no larger than what is in force shows against itself is none"
       (improve/update-run! config r assoc-in [:aa :spread :score] 1.0)
       (let [e (go "wins")]
         (is (= [:s3 :s2 :better] ((juxt :stage-reached :passed :verdict) e)))
         (is (str/includes? (:why e) "is no larger than"))
         (is (= {:metric :score :by 1.0} (:lead e)))))
     (testing "and neither is asked about on the held-out split, which stays unasked"
       (let [res (run/finish! config r opts)]
         (is (nil? (:winner res)))
         (is (nil? (:final res)))))))))

(deftest the-spread-is-what-the-noise-can-show
  (let [rows (fn [pairs] {:runs (mapcat (fn [i [b c]] [{:task i :arm :base :score b :cost 0.1} {:task i :arm :candidate :score c :cost 0.1}])
                                        (range) pairs)})]
    (is (= 0.0 (run/spread (rows (repeat 6 [1.0 1.0])) :score)))
    (testing "differences that cancel are noise all the same"
      (is (< 0.4 (run/spread (rows [[1.0 0.0] [0.0 1.0] [1.0 1.0] [1.0 1.0] [1.0 1.0] [1.0 1.0]]) :score) 0.8)))
    (is (= 1.0 (run/spread (rows (repeat 6 [0.0 1.0])) :score)) "with no margin to pass, the difference itself")
    (is (= 0.0 (run/spread {:runs (concat (:runs (rows (repeat 6 [1.0 1.0]))) [{:task 9 :canary? true :arm :candidate :score 1.0}])} :score))
        "a canary is not in it")))

(deftest s4-stops-a-finalist-that-does-not-hold-and-asks-the-next
 (quickly (fn []
   (let [config (fixture)
         seen (atom {})
         opts {:lm mock :run-turn (turn (fn [doc split n] (case doc
                                                            "most" (not= split "test")   ; the largest lead on val, nothing on test
                                                            "less" (or (not= split "val") (< n 5))
                                                            "third" (or (not= split "val") (pos? n))
                                                            false))
                                        {:seen seen})}
         r (:run (run/start! config opts))
         [third less most] (mapv #(add! config r (candidate %)) ["third" "less" "most"])]
     (doseq [id [third less most]] (is (= :s3 (:passed (:entry (run/evaluate! config r id opts))))))
     (is (= [most] (mapv :id (run/finalists (improve/read-run config r) (improve/read-archive config r))))
         "one that another outdoes on val is off the front")
     (let [{:keys [winner final]} (run/finish! config r opts)]
       (is (nil? winner))
       (is (= [most] (:asked final)))
       (is (= [:s4 :s3 :not-better] ((juxt :stage-reached :passed :verdict) (entry config r most))))
       (is (= 12 (get @seen "test")))
       (is (= :s3 (:stage-reached (entry config r less)))))))))

(deftest a-cheaper-candidate-that-lost-one-val-task-is-a-finalist
 (quickly (fn []
   (let [config (fixture)
         cheap? #(= "cheap" %)
         t (turn (fn [doc split n] (not (and (cheap? doc) (= ["val" 0] [split n])))))
         opts {:lm mock :aim :cost :max-usd 100
               :run-turn (fn [m] (assoc (t m) :usage {:cost (if (cheap? (:doc (second (:tree m)))) 0.01 0.02)}))}
         r (:run (run/start! config opts))
         id (add! config r (candidate "cheap"))
         {e :entry} (run/evaluate! config r id opts)]
     (is (= [:s3 :cheaper :cost] [(:passed e) (:verdict e) (:metric (:lead e))]))
     (is (= [0.0 1.0] (map #(get-in e [:scores :val %]) ["val0" "val1"])) "what is in force does better on one, and worse on none")
     (is (= [id] (mapv :id (run/finalists (improve/read-run config r) (improve/read-archive config r)))))
     (is (= [id :cheaper] ((juxt :id (comp :verdict :report :evaluation)) (:winner (run/finish! config r opts)))))))))

;; byj-60wn.20
(defn- proven!
  "A loop accepted for the project on a report over task set `nm` as it is."
  [config nm]
  (let [{:keys [hash tasks]} (loop-tasks/read-set config nm)
        {:keys [id error]} (loop-proposals/stage! config {:loop "react" :tree (candidate (str "won-" nm)) :why "it won"
                                                          :report {:set nm :set-hash hash :checks-hash (loop-tasks/checks-hash tasks)
                                                                   :verdict :better :tasks (count tasks) :repeats 1}})]
    (is (nil? error))
    (is (nil? (:error (loop-proposals/accept! config id))))
    (str "loop/" id)))

(deftest a-winner-is-run-again-on-what-earlier-loops-were-proven-on
 (quickly (fn []
   (let [go (fn [{:keys [docs loses prepare max-usd] :or {docs ["new"] loses #{} prepare (fn [_])  max-usd 100}}]
              (let [config (fixture)
                    start (:start (first (:tasks (loop-tasks/read-set config "default"))))
                    old (fn [n] (write-set! config (tasks start [[:old n]]) "old"))
                    _ (old 6)
                    by (proven! config "old")
                    _ (prepare {:config config :old old})
                    seen (atom {})
                    opts {:lm mock :max-usd max-usd
                          :run-turn (turn (fn [doc split _] (if (= "old" split) (not (loses doc)) (some #{doc} docs)))
                                          {:seen seen :usage {:cost 0.01}})}
                    r (:run (run/start! config opts))
                    ids (mapv #(add! config r (candidate %)) docs)]
                (doseq [id ids] (is (= :s3 (:passed (:entry (run/evaluate! config r id opts))))))
                (let [res (run/finish! config r opts)]
                  {:res res :by by :seen @seen :ids ids :entries (mapv #(entry config r %) ids)})))
         rows (fn [e] (map (juxt :set :outcome) (:earlier e)))]
     (testing "worse on it: no winner, and its entry names the set and who won there"
       (let [{:keys [res by] [e] :entries} (go {:loses #{"new"}})]
         (is (= [nil nil] [(:winner res) (:ended res)]))
         (is (= [:s4 :earlier] [(:passed e) (:stage-reached e)]))
         (is (= [["old" :regressed]] (rows e)))
         (is (str/includes? (:why e) (str "task set old, which " by " was proven on: worse than what is in force, checks passed 0.000 against 1.000")))))
     (testing "and the next finalist is asked"
       (let [{:keys [res ids]} (go {:docs ["new" "also"] :loses #{"new"}})]
         (is (= (second ids) (:id (:winner res))))))
     (testing "no worse: it wins, its report says so, and those turns are on the run's account"
       (let [{:keys [res seen] [e] :entries} (go {})]
         (is (= [["old" :held]] (rows e) (rows (get-in res [:winner :evaluation :report]))))
         (is (= :test (get-in res [:winner :evaluation :report :split :name])) "its evidence is the held-out split's")
         (is (= 24 (get seen "old")) "six tasks, two arms, stages.edn's two repeats")
         (is (near? (* 0.01 (reduce + (vals seen))) (:spent res)))
         (is (near? 0.54 (:cost e)) "S2, S3, S4 and the earlier set")))
     (testing "a set that is gone or has changed is named, not run, and stops nothing"
       (doseq [[prepare why] [[(fn [{:keys [config]}] (.delete (loop-tasks/set-file config "old"))) "gone"]
                              [(fn [{:keys [old]}] (old 5)) "changed"]]]
         (let [{:keys [res seen] [e] :entries} (go {:prepare prepare})]
           (is (some? (:winner res)) why)
           (is (= [["old" :not-run]] (rows e)))
           (is (str/includes? (run/earlier-line (first (:earlier e))) why))
           (is (nil? (get seen "old"))))))
     (testing "the run's own set has been measured already"
       (let [{:keys [res] [e] :entries} (go {:prepare (fn [{:keys [config]}] (proven! config "default"))})]
         (is (some? (:winner res)))
         (is (= [["old" :held] ["default" :this-run]] (rows e)))))
     (testing "a ceiling reached there leaves no winner"
       ;; 42 turns to the end of S4, and room for two more
       (let [{:keys [res] [e] :entries} (go {:max-usd 0.445})]
         (is (nil? (:winner res)))
         (is (str/includes? (str (:why (:ended res))) "the spend cap"))
         (is (= [:s4 :earlier] [(:passed e) (:stage-reached e)]))))))))

(deftest the-finalists-are-few-in-order-and-end-at-the-first-winner
 (quickly (fn []
   (let [config (fixture)
         seen (atom {})
         ;; equal on val, so both on the front; the first holds on test
         opts {:lm mock :run-turn (turn (fn [doc _ _] (some? doc)) {:seen seen})}
         r (:run (run/start! config opts))
         ids (mapv #(add! config r (candidate %)) ["x" "y" "z"])]
     (doseq [id ids] (run/evaluate! config r id opts))
     (is (= (take 2 ids) (map :id (run/finalists (improve/read-run config r) (improve/read-archive config r)))) "stages.edn's :finalists")
     (is (= (first ids) (:id (:winner (run/finish! config r opts)))))
     (is (= 12 (get @seen "test")) "the second was not asked")))))

;; --- the same stops, every turn of them on a scripted mock --------------------------------------

(defn- scripted-by-split
  "A mock model that does a task of `split` in its `(depth split)`th call,
  looking about before it, and answers in the next; `calls`, an atom, counts
  its calls by split. So a loop does what its own bound on iterations lets it."
  [calls depth]
  {:provider :mock :format :mock :model "m"
   :responses (fn [[_ {:keys [content]}]]
                (let [split (second (re-find #"do the (\w+) work, number" content))
                      n (inc (count (re-seq #":iteration \d+" content)))
                      call (fn [tool args] (str "{\"reasoning\":\"r\",\"tool-calls\":[{\"name\":\"" tool "\",\"args\":" args "}],\"answer\":\"\"}"))]
                  (swap! calls update split (fnil inc 0))
                  (cond
                    (< n (depth split)) (call "list-dir" (if (odd? n) "{\"path\":\".\"}" "{\"path\":\".git\"}"))
                    (= n (depth split)) (call "write-file" "{\"path\":\"out\",\"content\":\"yes\\n\"}")
                    :else "{\"reasoning\":\"r\",\"tool-calls\":[],\"answer\":\"Done.\"}")))})

(defn- bounded
  "The bundled loop, `n` iterations its bound."
  [n]
  (clojure.walk/postwalk #(if (and (map? %) (= :react/iterate (:id %))) (assoc % :max-n n) %)
                         (project-loops/bundled-tree "react")))

(deftest a-scripted-mock-stops-a-candidate-at-s0-s1-s2-and-s3
  ;; a train task takes three calls and a val task one; in force has the room
 (quickly (fn []
   (let [config (fixture {:in-force nil})
         calls (atom {})
         opts {:lm (scripted-by-split calls {"train" 3 "val" 1 "test" 1})}
         r (:run (run/start! config opts))
         go (fn [t] (reset! calls {}) (:entry (run/evaluate! config r (add! config r t) opts)))
         at (juxt :stage-reached :passed :verdict)]
     (is (= {:score 0.0 :cost 0.0} (get-in (improve/read-run config r) [:aa :spread])))
     (is (= 12 (count (:runs (edn/read-string (slurp (get-in (improve/read-run config r) [:aa :report])))))) "the A/A's turns were run")
     (testing "S0: a loop that names a permissions key"
       (is (= [:s0 nil :refused] (at (go (assoc-in (bounded 5) [1 :permission-mode] :auto-approve)))))
       (is (= {} @calls)))
     (testing "S1: one that has no iteration left to answer in"
       (is (= [:s1 :s0 :smoke-failed] (at (go (bounded 1)))))
       (is (= {} @calls) "its own scripts, not the run's model"))
     (testing "S2: one that ends before a train task is done"
       (let [e (go (bounded 2))]
         (is (= [:s2 :s1] ((juxt :stage-reached :passed) e)))
         (is (= {:train {"train0" 0.0 "train1" 0.0 "train2" 0.0}} (:scores e)))
         (is (str/includes? (:why e) "3 task(s) net, of 3"))
         (is (= #{"train"} (set (keys @calls))))))
     (testing "S3: one that does all that in force does, and no more"
       (let [e (go (bounded 5))]
         (is (= [:s3 :s2 :not-better] (at e)))
         (is (= #{1.0} (set (vals (get-in e [:scores :val])))))
         (is (= #{"train" "val"} (set (keys @calls))))))))))

(deftest a-scripted-mock-stops-a-finalist-at-s4
  ;; a val task takes three calls, one more than in force has; a test task one,
  ;; so what won on val is no better on the split held out
 (quickly (fn []
   (let [config (fixture {:in-force (bounded 2)})
         calls (atom {})
         opts {:lm (scripted-by-split calls {"train" 1 "val" 3 "test" 1})}
         r (:run (run/start! config opts))
         id (add! config r (bounded 3))
         e (:entry (run/evaluate! config r id opts))]
     (is (= [:s3 :s3 :better nil] ((juxt :stage-reached :passed :verdict :why) e)))
     (is (= {:metric :score :by 1.0} (:lead e)))
     (is (nil? (get @calls "test")))
     (let [res (run/finish! config r opts)]
       (is (nil? (:winner res)))
       (is (= [id] (:asked (:final res))))
       (is (= [:s4 :s3 :not-better] ((juxt :stage-reached :passed :verdict) (entry config r id))))
       (is (= #{1.0} (set (vals (get-in (entry config r id) [:scores :test])))))
       (is (pos? (get @calls "test"))))))))

;; --- and the budget, a changed set and a restart --------------------------------------------------

(defn- billed
  "`lm`'s replies under the name of `model`, a live provider's, 5000 output
  tokens each: byj prices them as it would that model's. Every call is still
  the mock's (`:format`), and `:only?` keeps it so whatever a node names."
  [lm model]
  (-> (assoc lm :provider :anthropic :model model :only? true)
      (update :responses (fn [reply] (fn [msgs] {:content (reply msgs) :usage {:input-tokens 0 :output-tokens 5000}})))))

(deftest a-scripted-mock-that-is-billed-stops-at-the-caps
  ;; two calls a turn at $10 a million output tokens (prices.edn): $0.10
 (quickly (fn []
   (let [fresh #(fixture {:in-force nil :counts [[:train 1] [:val 2] [:test 1]]})
         calls (atom {})
         lm (billed (scripted-by-split calls {"train" 1 "val" 1 "test" 1}) "claude-sonnet-5")]
     (testing "the run's cap: 0.6 holds the A/A's four turns and, one kept back, one of S2's two"
       (let [config (fresh)
             opts {:lm lm :max-usd 0.6}
             {r :run :as s} (run/start! config opts)
             _ (is (near? 0.4 (:spent s)))
             _ (is (near? 0.1 (:dearest s)))
             {:keys [entry ended]} (run/evaluate! config r (add! config r (bounded 5)) opts)]
         (is (str/includes? (str ended) "the spend cap"))
         (is (= [:s2 :s1 :incomplete] ((juxt :stage-reached :passed :verdict) entry)))
         (is (near? 0.1 (:cost entry)) "S1's scripts cost nothing")
         (is (near? 0.5 (:spent (improve/read-run config r))))
         (is (= {"val" 8 "train" 2} @calls))
         (is (str/includes? (:error (run/finish! config r opts)) "has ended"))))
     (testing "the profile's :stop :usd, below the cap: 0.3 less a tenth kept back is three turns of the A/A's four"
       (let [config (fresh)]
         (reset! calls {})
         (.mkdirs (io/file (:project-dir config) ".brainyard"))
         (spit (io/file (:project-dir config) ".brainyard" "profile.edn") (pr-str {:profile/version 1 :goal "g" :stop {:usd 0.3}}))
         (let [s (run/start! config {:lm lm :max-usd 50})]
           (is (= [0.3 50 0.3] ((juxt :ceiling :cap :profile-usd) s)))
           (is (str/includes? (str (:why (:ended s))) "the spend cap"))
           (is (near? 0.3 (:spent s)))
           (is (nil? (:aa s)))
           (is (= {"val" 6} @calls)))))))))

(deftest a-scripted-mock-no-table-prices-stops-the-run
 (quickly (fn []
   (let [config (fixture {:in-force nil :counts [[:train 1] [:val 2] [:test 1]]})
         calls (atom {})
         opts {:lm (billed (scripted-by-split calls {"train" 1 "val" 1 "test" 1}) "no-such-model") :max-usd 50}
         s (run/start! config opts)]
     (is (str/includes? (str (:why (:ended s))) "cannot be priced"))
     (is (:unpriced? s))
     (is (= {"val" 2} @calls) "one turn, and none after it")
     (is (str/includes? (:error (run/evaluate! config (:run s) (add! config (:run s) (bounded 5)) opts)) "has ended"))))))

(deftest a-set-changed-while-a-scripted-mock-runs-ends-the-run
  ;; the first call of a train task is S2's: the A/A asks val, S1 its own model
 (quickly (fn []
   (let [config (fixture {:in-force nil :counts [[:train 1] [:val 2] [:test 1]]})
         ts (:tasks (loop-tasks/read-set config "default"))
         calls (atom {})
         lm (update (scripted-by-split calls {"train" 1 "val" 1 "test" 1}) :responses
                    (fn [reply] (fn [msgs]
                                  (let [r (reply msgs)]
                                    (when (= 1 (get @calls "train")) (write-set! config (assoc-in ts [3 :checks 0 :contains] "no")))
                                    r))))
         opts {:lm lm}
         r (:run (run/start! config opts))
         {:keys [entry ended]} (run/evaluate! config r (add! config r (bounded 5)) opts)]
     (is (str/includes? (str ended) "changed since the run started"))
     (is (= [:s2 :s1 :incomplete] ((juxt :stage-reached :passed :verdict) entry)))
     (is (= {"val" 8 "train" 4} @calls) "S3 was not begun")
     (is (str/includes? (:error (run/finish! config r opts)) "has ended"))))))

(def ^:private wins-on-val {"train" 1 "val" 3 "test" 3})

(defn scripted-finish-one-and-die-in-the-other!
  "What the process of `a-restarted-scripted-run-is-refused-its-held-out-split`
  does in the project at `dir`: run `done`'s held-out stage to its end, then
  `died`'s, where the model's third call kills this process (`kill -9`)."
  [dir done died]
 (quickly (fn []
   (let [config {:project-dir dir :working-dir dir}
         lm (scripted-by-split (atom {}) wins-on-val)
         n (atom 0)]
     (println "asked" (:asked (:final (run/finish! config done {:lm lm}))))
     (flush)
     (run/finish! config died {:lm (update lm :responses
                                           (fn [reply] (fn [msgs]
                                                         (when (= 3 (swap! n inc)) (fx/sh {} "kill" "-9" (str (persist/own-pid))))
                                                         (reply msgs))))})
     (println "survived")))))

(deftest a-restarted-scripted-run-is-refused-its-held-out-split
 (quickly (fn []
   (let [config (fixture {:in-force (bounded 2) :counts [[:train 1] [:val 6] [:test 1]]})
         calls (atom {})
         opts {:lm (scripted-by-split calls wins-on-val)}
         died (:run (run/start! config opts))
         id (add! config died (bounded 3))
         _ (is (= :s3 (:passed (:entry (run/evaluate! config died id opts)))))
         ;; the same run as it stands before S4, under a second name
         done (str died "0")
         _ (fx/sh {} "cp" "-R" (str (improve/run-dir config died)) (str (improve/run-dir config done)))
         {:keys [out exit err]} (fx/sh {:out :string :err :string}
                                       "jolt" "-A:test" "-e"
                                       (str "(require 'brainyard.improve-run-test) "
                                            (pr-str (list 'brainyard.improve-run-test/scripted-finish-one-and-die-in-the-other!
                                                          (:project-dir config) done died))))]
     (is (str/includes? out (str "asked [" id "]")) err)
     (is (not (str/includes? out "survived")))
     (is (not= 0 exit))
     (is (= [:s4 :s3] (mapv #(:stage-reached (entry config % id)) [done died])) "one came to its end, the other died in it")
     (reset! calls {})
     (doseq [r [done died]]
       (is (str/includes? (str (:error (run/finish! config r opts))) (str "for " id ": it is asked once a run"))))
     (is (= {} @calls) "and the model was not called")))))

;; --- one budget ------------------------------------------------------------------------------

(deftest the-ceiling-is-the-lower-of-the-cap-and-the-profiles
 (quickly (fn []
   (let [config (fixture)
         t {:lm live :run-turn (turn (constantly false) {:usage {:cost 0.001}})}
         started (fn [m] (run/start! config (merge t m)))]
     (is (str/includes? (:error (started {})) "needs a cap"))
     (is (str/includes? (:error (started {:max-usd 0})) "dollars above 0"))
     (is (= [] (improve/runs config)) "refused, no run is there")
     (is (= 5.0 (:ceiling (started {:max-usd 5}))))
     (spit (io/file (:project-dir config) ".brainyard" "profile.edn") (pr-str {:profile/version 1 :goal "g" :stop {:usd 2.0}}))
     (is (= [2.0 5] ((juxt :ceiling :cap) (started {:max-usd 5}))))
     (is (= 1.0 (:ceiling (started {:max-usd 1.0}))))
     (testing "and the profile's, the lower, is what stops the run"
       (let [s (started {:max-usd 50 :run-turn (turn (constantly false) {:usage {:cost 0.3}})})]
         ;; 2.0 less a tenth kept back is 1.8: six runs of 0.3
         (is (str/includes? (:why (:ended s)) "the spend cap, $1.8"))
         (is (< 1.79 (:spent s) 2.0))))
     (is (= 2.0 (:ceiling (run/start! config {:lm mock :run-turn (turn (constantly false))}))))))))

(deftest a-run-stops-at-its-ceiling-the-a-a-counted
 (quickly (fn []
   (let [config (fixture)
         usage {:cost 0.1}
         opts (fn [cap] {:lm live :max-usd cap :run-turn (turn (on "train" "val" "test") {:usage usage})})]
     (testing "before any cost is seen a share of the ceiling is kept back, and the A/A is on the account"
       ;; 12 runs at 0.1 are the A/A; 0.9 is left of 1.0 for it, so 9 run
       (let [s (run/start! config (opts 1.0))]
         (is (str/includes? (:why (:ended s)) "the spend cap, $0.9"))
         (is (nil? (:aa s)))
         (is (< 0.89 (:spent s) 1.01))
         (is (str/includes? (:error (run/evaluate! config (:run s) (add! config (:run s) (candidate "c")) (opts 1.0))) "has ended"))))
     (testing "a stage is given what is left less the dearest run, and one stopped decides nothing"
       ;; A/A 1.2 and S2 0.6, so S3 has 2.5 - 1.8 - 0.1 = 0.6 for its 12 runs
       (let [r (:run (run/start! config (opts 2.5)))
             {:keys [entry ended]} (run/evaluate! config r (add! config r (candidate "c")) (opts 2.5))
             s (improve/read-run config r)]
         (is (str/includes? ended "the spend cap"))
         (is (= [:s3 :s2 :incomplete] ((juxt :stage-reached :passed :verdict) entry)))
         (is (= {"val0" 1.0 "val1" 1.0 "val2" 1.0} (get-in entry [:scores :val])) "a task that never ran has no score")
         (is (< 1.19 (:cost entry) 1.31) "its own stages', not the A/A's")
         (is (<= (:spent s) 2.5001))
         (is (= 0.1 (:dearest s)))
         (is (str/includes? (:error (run/finish! config r (opts 2.5))) "has ended"))))
     (testing "with nothing left the held-out split is not asked at all"
       ;; A/A 1.2, S2 0.6, S3 1.2: 3.0 of 3.05
       (let [r (:run (run/start! config (opts 3.15)))
             id (add! config r (candidate "c"))]
         (is (= :s3 (:passed (:entry (run/evaluate! config r id (opts 3.15))))))
         (improve/update-run! config r assoc :ceiling 3.05)
         (let [res (run/finish! config r (opts 3.15))]
           (is (str/includes? (:why (:ended res)) "is reached"))
           (is (nil? (:final res)))
           (is (nil? (:winner res))))))))))

(deftest a-run-whose-spend-cannot-be-priced-stops-and-says-so
 (quickly (fn []
   (let [config (fixture)
         n (atom 0)
         ;; the A/A's 12 runs are priced; then one is not
         t (fn [bad] (let [t (turn (on "train" "val" "test"))]
                       (fn [m] (assoc (t m) :usage (if (< 14 (swap! n inc)) bad {:cost 0.01})))))
         go (fn [bad]
              (reset! n 0)
              (let [opts {:lm live :max-usd 50 :run-turn (t bad)}
                    r (:run (run/start! config opts))]
                (assoc (run/evaluate! config r (add! config r (candidate "c")) opts) :run (improve/read-run config r) :turns @n)))]
     (doseq [bad [{} nil {:cost 0.01 :unpriced 1}]]
       (testing (pr-str bad)
         (let [{:keys [entry ended run turns]} (go bad)]
           (is (str/includes? ended "cannot be priced"))
           (is (= 15 turns) "no turn after the first that could not be")
           (is (= [:s2 :incomplete nil] ((juxt :stage-reached :verdict :cost) entry)))
           (is (contains? entry :cost))
           (is (:unpriced? run)))))
     (testing "a free model's turn that says no cost cost nothing"
       (is (nil? (:ended (run/start! config {:lm mock :run-turn (turn (constantly false))})))))
     (testing "and one that turns out to cost money, with no cap, stops"
       (is (str/includes? (:why (:ended (run/start! config {:lm mock :run-turn (turn (constantly false) {:usage {:cost 0.2}})}))) "has no cap")))))))

;; --- what it is fixed to ---------------------------------------------------------------------

;; byj-60wn.26: the other process is a pid that is none
(deftest a-run-is-taken-up-by-one-process-and-pays-for-the-turn-it-lost
 (quickly (fn []
   (let [config (fixture)
         opts {:lm mock :max-usd 100 :run-turn (turn (constantly false) {:usage {:cost 0.1}})}
         r (:run (run/start! config opts))
         state #(improve/read-run config r)
         gone! (fn [& kvs] (improve/update-run! config r #(apply assoc % :pid "99999999" kvs)))
         refused (fn [part & [o]]
                   (let [before (state)]
                     (is (str/includes? (str (:error (run/resume! config r (merge opts o)))) part))
                     (is (= before (state)) "left as it was")))]
     (is (near? 1.2 (:spent (state))))
     (testing "its process lives"
       (refused "is at work, in process"))
     (testing "of several at once, one has it"
       (gone!)
       (let [rs (mapv deref (doall (repeatedly 6 #(future (run/resume! config r opts)))))]
         (is (= 1 (count (remove :error rs))))
         (is (= [1 (persist/own-pid)] [(count (:resumed (state))) (:pid (state))]))
         (is (near? 1.2 (:spent (state))) "it died between two turns, and both are paid")))
     (testing "a turn cut off is taken to have cost what the dearest did"
       (gone! :in-turn? true)
       (is (= r (:run (run/resume! config r opts))))
       (is (near? 1.3 (:spent (state))))
       (is (near? 0.1 (:assumed (state))))
       (is (not (:in-turn? (state)))))
     (testing "with none seen, on a live model, the share kept for a first one"
       (gone! :in-turn? true :spent 0.0 :dearest 0.0 :assumed 0.0 :model (select-keys live [:provider :model]))
       (run/resume! config r (assoc opts :lm live))
       (is (near? 10.0 (:spent (state))))
       (gone! :spent 0.0 :model {:provider :mock :model "m"}))
     (testing "an A/A cut off is measured"
       (improve/update-run! config r dissoc :aa)
       (is (= (into {} (for [i (range 6)] [(str "val" i) 0.0])) (:scores (:aa (run/resume! config r opts))))))
     (testing "another model, a held-out split asked, a run that ended"
       (gone!)
       (refused "the run's model is" {:lm live})
       (gone! :final {:at "then" :asked ["c01"]})
       (refused "it is asked once a run")
       (gone! :ended {:why "its cap" :at "then"})
       (refused "has ended: its cap"))))))

(deftest a-set-that-changes-ends-the-run
 (quickly (fn []
   (let [changes {"a check" #(assoc-in % [14 :checks 0 :contains] "no")
                  "a question" #(assoc-in % [0 :question] "do other work")
                  "a task's split" #(assoc-in % [14 :split] :train)
                  "a task gone" pop}]
     (doseq [[what f] changes]
       (testing what
         (let [config (fixture)
               opts {:lm mock :run-turn (turn (on "train" "val" "test"))}
               r (:run (run/start! config opts))
               id (add! config r (candidate "c"))
               ts (:tasks (loop-tasks/read-set config "default"))]
           (write-set! config (f ts))
           (let [{:keys [entry ended]} (run/evaluate! config r id opts)]
             (is (str/includes? ended "changed since the run started"))
             (is (= [:s0 nil] ((juxt :stage-reached :passed) entry))))
           (is (str/includes? (:error (run/evaluate! config r id opts)) "has ended"))))))
   (testing "one changed while a stage runs: what the stage found is not taken"
     (let [config (fixture)
           ts (:tasks (loop-tasks/read-set config "default"))
           t (turn (on "train" "val" "test"))
           opts {:lm mock :run-turn (fn [{:keys [tree question] :as m}]
                                      (when (and (:doc (second tree)) (str/includes? question "val"))
                                        (write-set! config (assoc-in ts [14 :checks 0 :contains] "no")))
                                      (t m))}
           r (:run (run/start! config opts))
           {:keys [entry ended]} (run/evaluate! config r (add! config r (candidate "c")) opts)]
       (is (str/includes? ended "changed since the run started"))
       (is (= [:s3 :s2 :incomplete] ((juxt :stage-reached :passed :verdict) entry)))))
   (testing "a loop accepted meanwhile is another base, and ends it too; the held-out split stays unasked"
     (let [config (fixture)
           opts {:lm mock :run-turn (turn (on "train" "val" "test"))}
           r (:run (run/start! config opts))]
       (run/evaluate! config r (add! config r (candidate "c")) opts)
       (project-loops/write-loop! (:project-dir config) "react" (candidate "other") {:action :accept})
       (let [res (run/finish! config r opts)]
         (is (str/includes? (:why (:ended res)) "in force changed"))
         (is (nil? (:final res))))))
   (testing "nor may the model"
     (let [config (fixture)
           opts {:lm mock :run-turn (turn (constantly false))}
           r (:run (run/start! config opts))]
       (is (str/includes? (:error (run/evaluate! config r (add! config r (candidate "c")) (assoc opts :lm (assoc mock :model "n")))) "fixed as it started")))))))

(deftest a-run-that-cannot-be-is-not-started
 (quickly (fn []
   (let [config (fixture {:counts [[:train 3] [:val 6]]})
         opts {:lm mock :run-turn (turn (constantly false))}]
     (is (str/includes? (:error (run/start! config opts)) "the test split of task set default has no task"))
     (is (str/includes? (:error (run/start! config (assoc opts :tasks "none"))) "no task set none"))
     (is (str/includes? (:error (run/start! config (assoc opts :containment {:error "another byj"}))) "another byj"))
     (is (= [] (improve/runs config)))))))

(deftest a-wording-goes-through-the-same-stages
 (quickly (fn []
   (let [config (fixture)
         d (io/file (:project-dir config) "cand")
         _ (io/make-parents (io/file d "prompts" "answer-format.md"))
         _ (spit (io/file d "prompts" "answer-format.md") "- WORK, then answer\n")
         opts {:lm mock :run-turn (fn [{:keys [config]}]
                                    (when (str/includes? (words/text "prompts/answer-format.md" (:project-dir config)) "WORK")
                                      (spit (io/file (:project-dir config) "out") "yes\n"))
                                    {:answer "finished" :result :success})}
         ;; the A/A is the loop against its copy, the words in force in both arms
         r (:run (run/start! config opts))
         id (add! config r (str d) {:kind :words})]
     (is (= 0.0 (get-in (improve/read-run config r) [:aa :spread :score])))
     (is (= :s3 (:passed (:entry (run/evaluate! config r id opts)))))
     (let [w (:winner (run/finish! config r opts))]
       (is (= [id :words] ((juxt :id :kind) w)))
       (is (.isDirectory (io/file (:words w)))))))))

;; --- the stages are data ----------------------------------------------------------------------

(deftest the-stages-are-data-a-project-changes-with-no-rebuild
 (quickly (fn []
   (let [config (fixture)
         f (io/file (improve/improve-dir config) "stages.edn")
         bad (fn [m] (spit f (pr-str m)) (try (run/stages config) nil (catch Throwable e (ex-message e))))
         ss (:stages (run/stages config))]
     (is (= [:s0 :s1 :s2 :s3 :s4] (map :id ss)))
     (is (= [2 3] [(:finalists (run/stages config)) (:limit (nth ss 2))]) "the bundled ones, where a project says nothing")
     (testing "another order, fewer stages"
       (spit f (pr-str {:stages (vec (remove (comp #{:s1 :s2} :id) ss)) :finalists 1}))
       (let [opts {:lm mock :run-turn (turn (on "val" "test"))}
             r (:run (run/start! config opts))
             {:keys [entry]} (run/evaluate! config r (add! config r (candidate "c")) opts)]
         (is (= [:s3 #{:val}] [(:passed entry) (set (keys (:scores entry)))]))
         (testing "and a run keeps those it started with"
           (spit f "{:stages")
           (is (:winner (run/finish! config r opts))))))
     (testing "a file that is no stages starts no run: a threshold is not guessed at"
       (is (str/includes? (:error (run/start! config {:lm mock})) "does not read"))
       (is (str/includes? (bad {:stages (assoc-in ss [3 :split] "test")}) "may ask its split"))
       (is (str/includes? (bad {:stages (pop ss)}) "over-spread"))
       (is (str/includes? (bad {:first-reserve 2}) ":first-reserve")))))))
