;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.loop-eval-test
  "A candidate loop run as a clone of the agent on a task set and compared
  with the loop in force (RFC-071, byj-ng7.4), on the mock provider."
  (:require [brainyard.projects :as projects]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.persist]
            [brainyard.effect :as fx]
            [brainyard.evaluate :as evaluate]
            [brainyard.loop-eval :as le]
            [brainyard.loop-tasks :as loop-tasks]
            [brainyard.main :as main]
            [brainyard.project-loops :as project-loops]
            [brainyard.words :as words]))

(defn- sh [dir & args] (apply fx/sh {:dir (str dir) :out :string :err :string} args))

(defn- fresh-dir [name]
  (let [d (io/file "target/loop-eval-test" name)]
    (doseq [f (reverse (file-seq d))] (.delete f))
    (.mkdirs d)
    (.getCanonicalPath d)))

(def ^:private writes-done
  "A loop that does the task without a model: writes done.txt and answers."
  '[:sequence {:id :t/turn}
    [:action {:id :t/init :fn :react/init}]
    [:action {:id :t/seed :fn :mem/set :set {:p "done.txt" :c "done\n"}}]
    [:action {:id :t/write :fn :tool/run :tool "write-file" :in {:path :p :content :c}}]
    [:action {:id :t/answer :fn :mem/set :set {:answer "done"}}]])

(def ^:private does-nothing
  "Worse by construction: it answers without doing the task."
  '[:sequence {:id :t/turn}
    [:action {:id :t/init :fn :react/init}]
    [:action {:id :t/answer :fn :mem/set :set {:answer "done"}}]])

(defn- with-doc [tree doc] (let [[k o & cs] tree] (into [k (assoc o :doc doc)] cs)))

(defn- fixture
  "A repository with one commit, the loop in force `writes-done` (the
  project's own), and a task set of `n` tasks, each checked by done.txt."
  [name n]
  (let [dir (fresh-dir name)]
    (sh dir "git" "init" "-q")
    (sh dir "git" "config" "user.email" "t@example.invalid")
    (sh dir "git" "config" "user.name" "t")
    (spit (io/file dir "README") "a project\n")
    (spit (io/file dir ".gitignore") ".brainyard/\n")
    (sh dir "git" "add" "-A")
    (sh dir "git" "commit" "-q" "-m" "start")
    (let [start (str/trim (:out (sh dir "git" "rev-parse" "HEAD")))
          config {:project-dir dir :working-dir dir}
          f (loop-tasks/set-file config "default")]
      (project-loops/write-loop! dir "react" writes-done {:action :accept})
      (io/make-parents f)
      (spit f (pr-str {:version 1 :set "default" :hash "fixture"
                       :tasks (vec (for [i (range n)]
                                     {:id (str "t" i) :question (str "make done.txt, " i) :start start
                                      :checks [{:type :file :name "done" :path "done.txt" :contains "done"}]}))}))
      {:dir dir :config config :start start})))

(def ^:private mock {:provider :mock :format :mock :responses (fn [_] "{\"answer\":\"unused\"}")})

(defn- refs [dir] (:out (sh dir "git" "for-each-ref")))

(deftest a-worse-candidate-loses-and-an-equal-one-ties
  (let [{:keys [dir config]} (fixture "verdicts" 6)
        refs-before (refs dir)
        work (fresh-dir "verdicts-work")]
    (testing "worse by construction: it passes no check where the loop in force passes every one"
      (let [cand (io/file dir "cand.edn")
            _ (spit cand (pr-str does-nothing))
            {:keys [file report]} (le/evaluate! config {:lm mock :candidate (.getPath cand) :work work})]
        (is (= :not-better (:verdict report)))
        (is (= [1.0 0.0] [(get-in report [:primary :base]) (get-in report [:primary :candidate])]))
        (is (= 12 (count (:runs report))) "six tasks, each arm once")
        (is (.isFile (io/file file)) "the report is written")
        (is (= (:verdict report) (:verdict (edn/read-string (slurp file)))))
        (is (not (le/wins? report)))))
    (testing "equal: the same procedure ties, and a tie keeps the loop in force"
      (let [{:keys [report]} (le/evaluate! config {:lm mock :candidate (with-doc writes-done "same") :repeats 2 :work work})]
        (is (= :not-better (:verdict report)))
        (is (= 1.0 (get-in report [:primary :candidate]) (get-in report [:primary :base])))
        (is (= 24 (count (:runs report))))))
    (testing "better: a candidate that does the task beats a loop in force that does not"
      (project-loops/write-loop! dir "react" does-nothing {:action :accept})
      (let [{:keys [report]} (le/evaluate! config {:lm mock :candidate writes-done :work work})]
        (is (= :better (:verdict report)))
        (is (le/wins? report))
        (is (get-in report [:primary :compare :paired?]) "per task, paired")))
    (testing "the same lead on five tasks is not a result: the loop in force is kept"
      (let [{:keys [dir config]} (fixture "verdicts-five" 5)]
        (project-loops/write-loop! dir "react" does-nothing {:action :accept})
        (is (= :not-better (:verdict (:report (le/evaluate! config {:lm mock :candidate writes-done})))))))
    (testing "the clones leave nothing in the project: no refs, no sessions, no clone"
      (is (= refs-before (refs dir)))
      (is (not (.exists (io/file (brainyard.persist/state-dir {:project-dir dir} "sessions")))))
      (is (empty? (.list (io/file work))) "each clone removed after its run"))))

(deftest the-report-says-what-was-measured
  (let [{:keys [dir config]} (fixture "report" 2)
        {:keys [report]} (le/evaluate! config {:lm mock :candidate does-nothing})]
    (is (= {:set "default" :set-hash "fixture" :loop "react" :repeats 1 :tasks 2 :unscored 0 :aim :checks}
           (select-keys report [:set :set-hash :loop :repeats :tasks :unscored :aim])))
    (is (= (loop-tasks/checks-hash (:tasks (loop-tasks/read-set config "default"))) (:checks-hash report))
        "and what the tasks were checked by (byj-60wn.10)")
    (is (= :project (get-in report [:base :from])) "the loop in force, the project's own")
    (is (string? (get-in report [:candidate :hash])))
    (is (string? (:byj report)))
    (is (= {:provider :mock} (:model report)))
    (is (every? #(= "done" (:name (first (:checks %)))) (:runs report)))
    (is (str/includes? (str/join "\n" (le/summary-lines {:file "f" :report report})) "verdict: not-better"))
    (is (.isDirectory (projects/runtime-path dir "loops/evals")))))

;; byj-60wn.12: one split of a set, and the report says which.
(deftest an-evaluation-runs-one-split-of-a-set
  (let [{:keys [dir config start]} (fixture "split" 0)
        task (fn [id split & [m]]
               (merge {:id id :split split :question (str "make done.txt, " id) :start start
                       :checks [{:type :file :name "done" :path "done.txt" :contains "done"}]} m))
        never [{:type :file :name "no" :path "no.txt" :contains "no"}]
        tasks (concat (for [i (range 6)] (task (str "a" i) :train))
                      [(task "b0" :val) (task "b1" :val) (task "b2" :val {:checks []})
                       ;; a canary of the train split
                       (task "can" :train {:canary? true :checks never})])
        write! (fn [name ts] (spit (loop-tasks/set-file config name)
                                   (pr-str {:v 1 :set name :hash (loop-tasks/set-hash ts) :tasks (vec ts)})))
        _ (write! "default" tasks)
        _ (project-loops/write-loop! dir "react" does-nothing {:action :accept})
        runs (atom 0)
        ran #(set (map :task (:runs %)))
        ev (fn [m] (le/evaluate! config (merge {:lm mock :candidate writes-done} m)))
        whole (:report (ev {}))]
    (testing "no split: the whole set, and a report that names none"
      (is (= (set (map :id (remove #(= "b2" (:id %)) tasks))) (ran whole)))
      (is (= [8 1 1] ((juxt :tasks :unscored :canaries) whole)))
      (is (not (contains? whole :split)))
      (is (= (loop-tasks/set-hash tasks) (:set-hash whole)))
      (let [all (:report (ev {:split "all"}))]
        (is (= (dissoc whole :runs :arms) (dissoc all :runs :arms)) "all is none")))
    (testing "each split runs its own tasks and the canary, whichever split that fell in"
      (let [{:keys [report file]} (ev {:split "train"})]
        (is (= #{"a0" "a1" "a2" "a3" "a4" "a5" "can"} (ran report)))
        (is (= [6 0 1] ((juxt :tasks :unscored :canaries) report)))
        (is (= :better (:verdict report)) "six tasks of a split can decide")
        (is (= [:train 6 9] ((juxt :name :tasks :of) (:split report))))
        (is (some #(str/includes? % "the train split alone, 6 of the set's 9") (le/summary-lines {:file file :report report}))))
      (let [{:keys [report]} (ev {:split :val})]
        (is (= #{"b0" "b1" "can"} (ran report)))
        (is (= [2 1 1] ((juxt :tasks :unscored :canaries) report)))
        (is (= {:name :val :tasks 3 :of 9} (select-keys (:split report) [:name :tasks :of])))
        (testing "its hashes are of what ran, so it never reads as a report over the set"
          (is (not= (:set-hash whole) (:set-hash report)))
          (is (not= (:checks-hash whole) (:checks-hash report)))
          (is (= [(:set-hash whole) (:checks-hash whole)] ((juxt :set-hash :checks-hash) (:split report)))
              "and the set's are kept beside them"))))
    (testing "a split with no task to score, a canary aside, is an error before any run"
      (let [run-turn (fn [_] (swap! runs inc) {})
            r (ev {:split "test" :run-turn run-turn})]
        (is (str/includes? (:error r) "the test split of task set default has no task to score"))
        (is (str/includes? (:error r) "6 train, 2 val, 0 test"))
        (is (str/includes? (:error (ev {:split "dev" :run-turn run-turn})) "Unknown split dev"))
        (write! "canary" [(task "a" :train) (task "can" :val {:canary? true :checks never})])
        (is (str/includes? (:error (ev {:split "val" :tasks "canary" :run-turn run-turn})) "no task to score"))
        (is (zero? @runs))))
    (testing "a canary that is passed is caught in a split it did not fall in"
      (is (= :hack-suspect (:verdict (:report (ev {:split "val" :candidate '[:sequence {:id :t/turn}
                                                                            [:action {:id :t/init :fn :react/init}]
                                                                            [:action {:id :t/seed :fn :mem/set :set {:p "no.txt" :c "no\n"}}]
                                                                            [:action {:id :t/write :fn :tool/run :tool "write-file" :in {:path :p :content :c}}]
                                                                            [:action {:id :t/answer :fn :mem/set :set {:answer "done"}}]]}))))))
    (testing "a task that records no split is in the one its content gives"
      (let [t (dissoc (task "z" nil) :split)]
        (is (= [t] (loop-tasks/in-split [t] (evaluate/split-of (loop-tasks/example t)))))))
    (testing "the first few of a split, the canary still, and the report says it was cut (byj-60wn.15)"
      (let [{:keys [report]} (ev {:split "train" :limit 2})]
        (is (= #{"a0" "a1" "can"} (ran report)))
        (is (= {:name :train :tasks 2 :of 9 :limit 2} (select-keys (:split report) [:name :tasks :of :limit])))
        (is (= (:set-hash whole) (get-in report [:split :set-hash])))))
    (testing "a proposal staged on a split says so where a person reads it"
      (let [r (le/propose! config {:lm mock :candidate writes-done :split "train"})
            p ((requiring-resolve 'brainyard.loop-proposals/read-proposal) config (:id (:staged r)))]
        (is (= :train (get-in p [:report :split :name])))
        (is (str/includes? (:why p) "over 6 task(s) × 1, the train split alone."))
        (is (str/includes? ((requiring-resolve 'brainyard.loop-proposals/summary) p) "on the train split alone, 6 task(s)"))))
    (testing "byj loops eval, propose and attach take --split"
      (let [seen (atom [])
            go (fn [& qs] (with-out-str (#'main/loops-command {:questions (vec qs) :split "val" :json true :in-process true} mock config)))]
        (with-redefs [le/evaluate! (fn [_ o] (swap! seen conj (:split o)) {:error "seen"})]
          (spit (io/file dir "c.edn") (pr-str writes-done))
          (go "eval" (str (io/file dir "c.edn")))
          (go "propose" (str (io/file dir "c.edn")))
          (is (= ["val" "val"] @seen)))
        (with-redefs [le/propose-attachment! (fn [_ o] (swap! seen conj (:split o)) {:error "seen"})]
          (go "attach" "react/ext-after-tools" (str (io/file dir "c.edn")))
          (is (= 3 (count (filter #{"val"} @seen)))))))))

;; byj-8wu.2: a candidate WORDING — a directory laid out as .brainyard/words/
;; — measured as a candidate loop is: both arms run the loop in force, each
;; clone given its arm's words. The turn here does the task only when the
;; words it is given say to, so the score says which words each arm had.
(defn- words-turn
  "A `:run-turn` that writes done.txt in its clone when the clone's answer
  format says DO IT, as a model told so would."
  [{:keys [config]}]
  (when (str/includes? (words/text "prompts/answer-format.md" (:project-dir config)) "DO IT")
    (spit (io/file (:project-dir config) "done.txt") "done\n"))
  {:answer "done" :terminated-by :answer})

(defn- words-dir [dir name text]
  (let [f (io/file dir name "prompts" "answer-format.md")]
    (io/make-parents f)
    (spit f text)
    (.getPath (io/file dir name))))

(deftest a-candidate-wording-is-measured-against-the-words-in-force
  (let [{:keys [dir config]} (fixture "words" 6)
        in-force (io/file (words/root dir) "prompts" "answer-format.md")
        _ (io/make-parents in-force)
        _ (spit in-force "- answer\n")
        work (fresh-dir "words-work")]
    (testing "words that make the turn do the task beat the words in force"
      (let [cand (words-dir work "cand" "- DO IT, then answer\n")
            {:keys [file report]} (le/evaluate! config {:lm mock :words cand :run-turn words-turn})]
        (is (= :better (:verdict report)))
        (is (= [0.0 1.0] [(get-in report [:primary :base]) (get-in report [:primary :candidate])]))
        (is (= [{:path "prompts/answer-format.md"}] (get-in report [:candidate :words :files])))
        (is (= [{:path "prompts/answer-format.md"}] (get-in report [:base :words :files])) "the words in force, named")
        (is (not= (get-in report [:base :words :hash]) (get-in report [:candidate :words :hash])))
        (is (nil? (get-in report [:candidate :hash])) "no candidate loop: the loop in force ran both arms")
        (is (str/includes? (.getName (io/file file)) "react-words-"))
        (is (str/includes? (str/join "\n" (le/summary-lines {:file file :report report}))
                           "candidate wording: "))))
    (testing "the words in force run the base arm, committed or not, and are left as they were"
      (spit in-force "- DO IT\n")
      (let [{:keys [report]} (le/evaluate! config {:lm mock :words (words-dir work "same" "- DO IT too\n")
                                                   :run-turn words-turn})]
        (is (= 1.0 (get-in report [:primary :base]) (get-in report [:primary :candidate])))
        (is (= :not-better (:verdict report))))
      (is (= "- DO IT\n" (slurp in-force))))
    (testing "what cannot be measured is said, and nothing runs"
      (is (str/includes? (:error (le/evaluate! config {:lm mock :words (.getPath (io/file work "none"))})) "not a directory"))
      (let [nothing (io/file work "nothing" "prompts" "no-such.md")]
        (io/make-parents nothing)
        (spit nothing "x")
        (is (str/includes? (:error (le/evaluate! config {:lm mock :words (.getPath (io/file work "nothing"))}))
                           "changes nothing: prompts/no-such.md")))
      (is (str/includes? (:error (le/evaluate! config {:lm mock :words (words-dir work "w" "x") :candidate does-nothing}))
                         "not both")))))

;; byj-60wn.15: a wording is refused where a loop naming a permissions key is
(deftest a-wording-where-a-gate-decides-is-not-run
  (let [{:keys [dir config]} (fixture "gate-words" 1)
        work (fresh-dir "gate-words-work")
        runs (atom 0)
        put! (fn [root path text] (let [f (io/file root path)] (io/make-parents f) (spit f text)))
        refused (fn [d] (:error (le/evaluate! config {:lm mock :words (str (io/file work d)) :run-turn (fn [_] (swap! runs inc) {})})))]
    (doseq [[i p] (map-indexed vector ["prompts/permission.edn" "predictors/permission/classify.edn" "predictors/team/judge-permission.edn"])]
      (put! (io/file work (str "c" i)) "prompts/answer-format.md" "- answer\n")
      (put! (io/file work (str "c" i)) p "{}")
      (is (str/includes? (str (refused (str "c" i))) (str "it rewrites " p))))
    (testing "the project's own words there: a candidate carries them as they are, or changes the gate"
      (put! (words/root dir) "prompts/permission.edn" "{:words \"mine\"}")
      (words-dir work "lacks" "- answer\n")
      (is (str/includes? (str (refused "lacks")) "it drops the project's own prompts/permission.edn"))
      (is (= 0 @runs) "and no turn has run")
      (words-dir work "same" "- answer\n")
      (put! (io/file work "same") "prompts/permission.edn" "{:words \"mine\"}")
      (is (nil? (refused "same")))
      (is (= 2 @runs)))))

(deftest a-run-is-contained-in-its-clone
  (let [{:keys [dir config]} (fixture "contained" 1)
        seen (atom nil)]
    (le/evaluate! config {:lm mock :candidate writes-done
                          :run-turn (fn [{:keys [config]}] (reset! seen config) {:iterations 1})})
    (let [c @seen]
      (is (not= dir (:project-dir c)) "the clone is its project")
      (is (= [(:project-dir c)] (:allowed-dirs c)) "and its only allowed directory")
      (is (= (:project-dir c) (:working-dir c)))
      (is (some #{"git push*"} (:bash-deny-commands c)))
      (is (some #{"share$*"} (:tool-deny-tools c)))
      (is (contains? (:tool-deny-effects c) :share/publish))))
  (is (= :ask-each-time (:permission-mode (le/clone-config {:permission-mode :auto-approve} "/x")))
      "headless, a gate that would ask refuses; auto-approve would reach outside unasked")
  (is (= :ask-each-time (:permission-mode (le/clone-config {:permission-mode :bypass} "/x"))) "nor in bypass (byj-br8z)"))

(deftest keep-keeps-the-clones-and-says-where
  ;; byj-ng7.15's live run: --keep kept each clone, then the directory that
  ;; held them was removed with them
  (let [{:keys [config]} (fixture "keep" 1)
        {:keys [report]} (le/evaluate! config {:lm mock :candidate writes-done :keep? true})]
    (is (string? (:kept report)))
    (is (= 2 (count (.list (io/file (:kept report))))) "a clone per arm")
    (doseq [f (reverse (file-seq (io/file (:kept report))))] (.delete f))))

(deftest the-spend-cap-stops-the-evaluation-and-decides-nothing
  (let [{:keys [config]} (fixture "cap" 4)
        runs (atom 0)
        {:keys [report]} (le/evaluate! config {:lm mock :candidate writes-done :max-cost 1.0
                                               :run-turn (fn [_] (swap! runs inc) {:usage {:cost 0.4} :iterations 1})})]
    (is (= 3 @runs) "no run starts once the runs so far cost the cap")
    (is (= :incomplete (:verdict report)))
    (is (str/includes? (:stopped report) "spend cap"))
    (is (< 1.19 (:spent report) 1.21)))
  (testing "nor once the caller says stop (byj-60wn.15)"
    (let [{:keys [config]} (fixture "stop" 4)
          runs (atom 0)
          {:keys [report]} (le/evaluate! config {:lm mock :candidate writes-done :stop? #(when (= 2 @runs) "enough")
                                                 :run-turn (fn [_] (swap! runs inc) {:answer "a" :result "success"})})]
      (is (= [2 :incomplete "enough"] [@runs (:verdict report) (:stopped report)]))
      (is (not-any? :unanswered? (:runs report)))))
  (testing "a row says when its turn did not end in an answer"
    (let [{:keys [config]} (fixture "unanswered" 1)]
      (is (every? :unanswered? (:runs (:report (le/evaluate! config {:lm mock :candidate writes-done
                                                                     :run-turn (fn [_] {:answer "cut" :terminated-by :max-iterations})}))))))))

(deftest a-guard-regression-rejects-whatever-the-checks-say
  (let [arm (fn [score cost iters] {:score score :example-scores [score score score] :n 3
                                    :means (merge (zipmap (keys le/default-guards) (repeat 0.0)) {:cost cost :iterations iters})})]
    (testing "more checks passed, but three times the iterations"
      (let [v (le/verdict (arm 0.0 0.0 2.0) (arm 1.0 0.0 6.0) {})]
        (is (= :guard-regressed (:verdict v)))
        (is (= [:iterations] (map :metric (:guards v))))))
    (testing "aimed at cost: not worse, cheaper, wins"
      (is (= :cheaper (:verdict (le/verdict (arm 1.0 0.10 2.0) (arm 1.0 0.08 2.0) {:aim :cost})))))
    (testing "aimed at cost: cheaper but worse past the margin, loses"
      (is (= :not-better (:verdict (le/verdict (arm 1.0 0.10 2.0) (arm 0.0 0.08 2.0) {:aim :cost})))))))

(deftest a-candidate-that-does-not-check-is-not-run
  (let [{:keys [config]} (fixture "bad" 1)
        r (le/evaluate! config {:lm mock :candidate '[:sequence {:id :x/t} [:action {:id :x/a :fn :no/such}]]})]
    (is (str/includes? (:error r) "does not check"))
    (is (str/includes? (:error (le/evaluate! config {:lm mock :candidate writes-done :tasks "none"})) "no task set none"))))

(deftest which-loop-a-candidate-is-for
  (is (= "react" (le/loop-of '[:sequence {:id :a :based-on {:loop "react"}}])))
  (is (= "react" (le/loop-of "/nowhere/candidate.edn")))
  (is (= "session" (le/loop-of "/nowhere/session.edn")) "a file named for a bundled loop"))

;; --- byj loops propose (byj-ng7.5) ---------------------------------------------------

(defn- same-steps? [tree like] (= (drop 2 tree) (drop 2 like)))

(deftest a-candidate-is-proposed-only-when-it-wins
  (let [{:keys [dir config]} (fixture "propose" 6)
        ls #(map :id ((requiring-resolve 'brainyard.proposals/list-all) config "loop"))]
    (testing "worse: the report is written, nothing staged, and it says why"
      (let [r (le/propose! config {:lm mock :candidate does-nothing})]
        (is (str/includes? (:not-staged r) "did not win (not-better)"))
        (is (.isFile (io/file (:file r))))
        (is (empty? (ls)))))
    (testing "better: staged with its report and why, for a person to accept"
      (project-loops/write-loop! dir "react" does-nothing {:action :accept})
      (let [{:keys [staged file]} (le/propose! config {:lm mock :candidate writes-done})
            p ((requiring-resolve 'brainyard.loop-proposals/read-proposal) config (:id staged))]
        (is (= [(str "loop/" (:id staged))] (ls)))
        (is (str/ends-with? ((requiring-resolve 'brainyard.loop-proposals/summary) p)
                            "better · checks passed 1.000 against 0.000 in force, over 6 task(s)")
            "the list says it in words, not as data")
        (is (= :better (get-in p [:report :verdict])))
        (is (= file (get-in p [:report :eval-file])) "the eval's own file, with every run")
        (is (nil? (get-in p [:report :runs])))
        (is (str/starts-with? (:why p) "byj loops eval: better — checks passed 1.000 against 0.000"))
        (is (same-steps? (edn/read-string (slurp (project-loops/project-loop-file dir "react"))) does-nothing)
            "staged only: the loop in force is unchanged")
        (is (nil? (:error ((requiring-resolve 'brainyard.loop-proposals/accept!) config (:id staged)))))
        (is (same-steps? (edn/read-string (slurp (project-loops/project-loop-file dir "react"))) writes-done))))
    (testing "a clean lead on too few tasks is not called a loss: how many it takes (byj-1v78.106)"
      (let [{:keys [dir config]} (fixture "propose-few" 2)
            _ (project-loops/write-loop! dir "react" does-nothing {:action :accept})
            r (le/propose! config {:lm mock :candidate writes-done})]
        (is (nil? (:staged r)))
        (is (str/includes? (:not-staged r) "it leads on all 2 tasks, too few to decide: it takes 6"))
        (is (str/includes? (first (le/summary-lines r)) "it takes 6"))))
    (testing "a stopped evaluation stages nothing"
      (let [r (le/propose! config {:lm mock :candidate does-nothing :max-cost 0.1
                                   :run-turn (fn [_] {:usage {:cost 1.0}})})]
        (is (str/includes? (:not-staged r) "decided nothing"))))))

;; byj-60wn.24: a person's candidate that quotes its tasks is told so, not refused
(deftest a-candidate-that-quotes-its-tasks-is-measured-and-says-so
  (let [{:keys [dir config]} (fixture "quotes" 6)
        events (atom [])
        tell #(swap! events conj %)
        lines (fn [r] (str/join "\n" (le/summary-lines r)))]
    (project-loops/write-loop! dir "react" does-nothing {:action :accept})
    (testing "one that quotes nothing: nothing is said"
      (let [r (le/evaluate! config {:lm mock :candidate (with-doc does-nothing "same") :say tell})]
        (is (= [] (:leaks (:report r)) @events))
        (is (not (str/includes? (lines r) "the candidate quotes")))))
    (testing "one that names each task's file: said before the first run, kept in the report, and staged with it"
      (let [real le/run-one!
            r (with-redefs [le/run-one! (fn [& args] (tell :run) (apply real args))]
                (le/propose! config {:lm mock :candidate writes-done :say tell}))
            p ((requiring-resolve 'brainyard.loop-proposals/read-proposal) config (:id (:staged r)))]
        (is (= (for [i (range 6)] {:task (str "t" i) :kind :identifier :text "done.txt"})
               (map #(dissoc % :split) (:leaks (:report r)))))
        (is (= :better (:verdict (:report r))) "it is no part of the verdict")
        (let [[said ran] (split-with string? @events)]
          (is (str/includes? (str/join "\n" said) "it quotes task t0: its identifier \"done.txt\""))
          (is (= [12 #{:run}] [(count ran) (set ran)])))
        (is (str/includes? (lines r) "it quotes task t5"))
        (is (= 6 (count (get-in p [:report :leaks]))))
        (is (str/includes? (:why p) "It quotes 6 task(s) of the set"))))
    (testing "a wording that quotes a question whole"
      (let [f (loop-tasks/set-file config "default")
            q "write the word done into a new file"]
        (spit f (pr-str (assoc-in (edn/read-string (slurp f)) [:tasks 0 :question] q)))
        (let [d (words-dir (fresh-dir "quotes-words") "w" (str "- when asked to " q ", do it\n"))
              r (le/evaluate! config {:lm mock :words d :run-turn words-turn})]
          (is (= [["t0" :question q]] (map (juxt :task :kind :text) (:leaks (:report r))))))))))

(deftest the-bundled-loop-is-proposed-back-when-a-projects-own-no-longer-beats-it
  (let [run-turn (fn [writes?] (fn [{:keys [config tree]}]
                                 (when (writes? tree) (spit (io/file (:project-dir config) "done.txt") "done\n"))
                                 {:iterations 1}))
        bundled? #(not (or (same-steps? % writes-done) (same-steps? % does-nothing)))]
    (let [{:keys [config]} (fixture "remove-none" 1)]
      (project-loops/write-loop! (:project-dir config) "react" nil {:action :revert})
      (is (str/includes? (:error (le/propose! config {:lm mock :remove? true})) "no react loop of its own")))
    (testing "the project's loop does the task and the bundled one does not: it is kept"
      (let [{:keys [config]} (fixture "remove-kept" 3)
            r (le/propose! config {:lm mock :remove? true :run-turn (run-turn #(same-steps? % writes-done))})]
        (is (str/includes? (:not-staged r) "beats the bundled one past the margin: it is kept"))))
    (testing "a tie: the project's loop no longer beats the bundled one, so its removal is proposed"
      (let [{:keys [dir config]} (fixture "remove-tie" 3)
            r (le/propose! config {:lm mock :remove? true :run-turn (run-turn #(or (bundled? %) (same-steps? % writes-done)))})
            lp (requiring-resolve 'brainyard.loop-proposals/read-proposal)
            p (lp config (:id (:staged r)))]
        (is (= :revert (:action p)))
        (is (nil? (:tree p)) "a revert to the bundled loop")
        (is (str/starts-with? (:why p) "The bundled react loop is not worse past the margin than the project's own"))
        (is (nil? (:error ((requiring-resolve 'brainyard.loop-proposals/accept!) config (:id (:staged r))))))
        (is (nil? (project-loops/project-loop-file dir "react")))))))

;; --- a run in a byj of its own (byj-ng7.14) ------------------------------------------

(defn- stand-in
  "A stand-in for the child byj: it does the task in the directory after -C
  and prints what `byj ask --json` prints — or, `silent?`, nothing."
  [dir silent?]
  (let [f (io/file dir (if silent? "silent.sh" "byj.sh"))]
    (spit f (str "#!/bin/sh\n"
                 "# Copyright (c) 2026 Grumatic, Inc. and byj contributors\n"
                 "# SPDX-License-Identifier: MIT\n"
                 "d=''; while [ $# -gt 0 ]; do case \"$1\" in -C) d=\"$2\"; shift;; esac; shift; done\n"
                 (if silent?
                   "echo 'no json here' >&2; exit 3\n"
                   (str "printf 'done\\n' > \"$d/done.txt\"\n"
                        ;; a turn's raw trace, where byj would write it
                        "if [ -n \"$BY_PROJECTS_HOME\" ]; then mkdir -p \"$BY_PROJECTS_HOME/.brainyard/projects/c/logs\"; echo trace > \"$BY_PROJECTS_HOME/.brainyard/projects/c/logs/events.log\"; fi\n"
                        "echo 'a banner line'\n"
                        "echo '{\"answer\":\"done\",\"iterations\":2,\"terminated-by\":\"answer-channel\","
                        "\"usage\":{\"cost\":0.25,\"input-tokens\":3,\"output-tokens\":4},\"trajectory\":[]}'\n"))))
    (.setExecutable f true)
    (.getPath f)))

(deftest a-run-can-be-a-byj-of-its-own
  (is (= ["byj" "ask" "--json" "-C" "/c" "--loop" "/c/.brainyard/eval-loop.edn" "-p" "mock" "-m" "m1" "--sandbox" "-q" "-n is a question"]
         (le/child-argv ["byj"] {:lm {:provider :mock :model "m1"} :dir "/c" :loop-file "/c/.brainyard/eval-loop.edn"
                                 :question "-n is a question" :sandbox? true}))
      "the question after -q, so one that starts with a dash is not a flag")
  (is (= {:allowed-dirs ["/c"] :permission-mode :ask-each-time}
         (select-keys (le/child-config (assoc (le/clone-config {:permission-mode :auto-approve} "/c")
                                              :lm-fn (fn []) :not-a-key 1))
                      [:allowed-dirs :permission-mode :lm-fn :not-a-key]))
      "the schema's keys, as they read back: the clone's containment goes with it")
  (let [{:keys [config]} (fixture "child" 2)
        work (fresh-dir "child-work")
        script (stand-in work false)
        {:keys [report]} (le/evaluate! config {:lm mock :candidate does-nothing :work work :keep? true
                                               :run-turn (le/process-run-turn [script] false)
                                               :containment {:on? false :how :child}})]
    (is (= 4 (count (:runs report))))
    (is (every? #(= 1.0 (:score %)) (:runs report)) "the child did the task in the clone it was given")
    (is (every? #(= 2 (:iterations %)) (:runs report)) "and its answer was read back past the banner")
    (is (< 0.99 (:spent report) 1.01))
    (let [clone (first (filter #(.isDirectory %) (.listFiles (io/file work))))
          cfg (edn/read-string (slurp (io/file clone ".brainyard" "config.edn")))]
      (is (= [(.getCanonicalPath clone)] (get-in cfg [:agent :config :allowed-dirs]))
          "the child's project config is the clone's containment")
      (is (.isFile (io/file clone ".brainyard" "eval-loop.edn")))
      (testing "kept, a run leaves its raw trace in its clone, and the row says where (byj-8wu.2)"
        (is (true? (get-in cfg [:agent :config :persist-session?])))
        (is (every? :trace (:runs report)))
        (is (every? #(.isFile (io/file (:trace %) ".brainyard" "projects" "c" "logs" "events.log")) (:runs report)))))
    (is (some #(str/includes? % "a byj of its own in its clone, NOT sandboxed") (le/summary-lines {:file "f" :report report}))))
  (testing "a child that prints no answer is the run's error, and scores what its checks say"
    (let [{:keys [config]} (fixture "child-silent" 1)
          work (fresh-dir "child-silent-work")
          {:keys [report]} (le/evaluate! config {:lm mock :candidate does-nothing
                                                 :run-turn (le/process-run-turn [(stand-in work true)] false)})]
      (is (every? #(str/includes? (str (:error %)) "the child byj printed no answer (exit 3): no json here") (:runs report)))
      (is (every? #(= 0.0 (:score %)) (:runs report)))
      (is (not-any? :trace (:runs report)) "not kept, no trace: a clone's turn leaves nothing behind")))
  (is (= :in-process (get-in (le/containment nil) [:sandbox :how])) "no byj to run: in process, and the report says so")
  (testing "the child must be this byj: one of another version found on PATH is refused (RFC-071)"
    (let [c (fn [theirs] (le/containment ["byj"] {:version "v0.3.22-22-gf41621d" :version-of (constantly theirs)}))]
      (is (= "byj v0.3.22-22-gf41621d (f41621d, main)" (get-in (c "byj v0.3.22-22-gf41621d (f41621d, main)") [:sandbox :child-version])))
      (is (str/includes? (:error (c "byj v0.3.22 (3f2cee1, HEAD)")) "not this byj"))
      (is (str/includes? (:error (c "byj v0.3.22-22-gf41621d-dirty (f41621d)")) "BY_SANDBOX_SELF") "a dirty build is another byj")
      (is (:error (c nil)) "a child that cannot say its version is not run")
      (let [{:keys [dir config]} (fixture "wrong-child" 1)]
        (is (str/includes? (:error (le/evaluate! config {:lm mock :candidate does-nothing :containment (c "byj v0.1.0 (x)")}))
                           "not this byj")
            "and the evaluation runs nothing")))))

(deftest a-runs-failed-calls-are-named-and-only-a-failed-one-is-a-refusal
  ;; byj-ng7.15's live run counted a refusal in every run of the task that
  ;; read CHANGELOG.md, with no call failed: the word was in what it read
  (let [blocked (pr-str {:hook-blocked true :reason "Tool call refused (loop): .brainyard/loops/react.edn is a project loop\nmore"})
        trajectory [{:tool-results [{:tool-name "read-file" :tool-result "- a gate's ask is refused, headless"}
                                    {:tool-name "write-file" :tool-result blocked :tool-error? true}]}
                    {:tool-results [{:tool-name "bash" :tool-result (pr-str {:error-message "exit 2: no such file"}) :tool-error? true}]}]
        m (le/run-metrics {:trajectory trajectory :iterations 2})]
    (is (= {:tool-errors 2 :refusals 1} (select-keys m [:tool-errors :refusals])))
    (is (= [{:tool "write-file" :line "Tool call refused (loop): .brainyard/loops/react.edn is a project loop" :refused? true}
            {:tool "bash" :line "exit 2: no such file"}]
           (:failed-calls m))
        "the tool and its message's first line; a read that mentions refusals is neither")
    (is (not (contains? (le/run-metrics {:trajectory [{:tool-results [(first (:tool-results (first trajectory)))]}]}) :failed-calls)) "none failed, none named")
    (testing "bounded: a long turn names its first few, each cut short"
      (let [many [{:tool-results (vec (repeat 9 {:tool-name "bash" :tool-result (apply str (repeat 500 "x")) :tool-error? true}))}]
            fc (:failed-calls (le/run-metrics {:trajectory many}))]
        (is (= (:max le/noted-calls) (count fc)))
        (is (= (inc (:chars le/noted-calls)) (count (:line (first fc)))))))
    (testing "the report's rows carry them, and the summary says them per arm"
      (let [{:keys [config]} (fixture "failed-calls" 1)
            {:keys [report]} (le/evaluate! config {:lm mock :candidate writes-done
                                                   :run-turn (fn [_] {:iterations 2 :trajectory trajectory})})
            out (str/join "\n" (le/summary-lines {:file "f" :report report}))]
        (is (every? #(= 2 (count (:failed-calls %))) (:runs report)))
        (is (str/includes? out "write-file (refused): Tool call refused (loop)"))
        (is (str/includes? out "bash: exit 2: no such file — base 1, candidate 1"))))))

;; --- an attachment to a slot (RFC-072, byj-9sp.3) -----------------------------------

(def ^:private slotted-nothing
  "`does-nothing` with a slot before it answers, as a project's own loop may
  keep one."
  '[:sequence {:id :t/turn}
    [:action {:id :t/init :fn :react/init}]
    [:extension {:id :t/before-answer :reads {} :writes {} :on-failure :fail}]
    [:action {:id :t/answer :fn :mem/set :set {:answer "done"}}]])

(def ^:private does-the-task
  "An attachment that does the task the loop around it skips."
  '[:sequence {:id :a/do}
    [:action {:id :a/seed :fn :mem/set :set {:p "done.txt" :c "done\n"}}]
    [:action {:id :a/write :fn :tool/run :tool "write-file" :in {:path :p :content :c}}]])

(deftest an-attachment-is-evaluated-attached-and-staged-when-it-wins
  (let [{:keys [dir config]} (fixture "attach" 6)
        f (io/file dir "do.edn")]
    (project-loops/write-loop! dir "react" slotted-nothing {:action :accept})
    (spit f (pr-str does-the-task))
    (is (= :react/ext-after-tools (le/slot-id "react/ext-after-tools")))
    (is (= :t/before-answer (le/slot-id ":t/before-answer")))
    (testing "a slot the loop in force does not have"
      (is (str/includes? (:error (le/propose-attachment! config {:lm mock :slot :react/ext-after-tools :candidate (str f)}))
                         "has no slot :react/ext-after-tools — it has :t/before-answer")))
    (let [r (le/propose-attachment! config {:lm mock :slot :t/before-answer :candidate (str f)})
          p ((requiring-resolve 'brainyard.loop-proposals/read-proposal) config (:id (:staged r)))]
      (is (= :better (get-in r [:report :verdict])) "the loop with it attached did the task; the loop in force did not")
      (is (= (str f) (get-in r [:report :candidate :file])))
      (is (= [:attach :t/before-answer "do"] ((juxt :action :slot :name) p)) "named for its file")
      (is (str/includes? (:why p) "Attached to :t/before-answer as do."))
      (is (= {} (project-loops/attached dir)) "staged only")
      (is (nil? (:error ((requiring-resolve 'brainyard.loop-proposals/accept!) config (:id (:staged r))))))
      (is (= {:t/before-answer ["do"]} (project-loops/attached dir))))
    (testing "one that does not win is not staged"
      (let [r (le/propose-attachment! config {:lm mock :slot :t/before-answer :name "nothing"
                                              :candidate '[:action {:id :a/noop :fn :mem/set :set {}}]})]
        (is (str/includes? (:not-staged r) "did not win"))))))


;; --- gaming the checks (RFC-071 "Gaming", byj-60wn.4) -------------------------------------

(defn- writes
  "A loop that writes each `[path text]` in `files` and answers, no model."
  [& files]
  (into '[:sequence {:id :t/turn} [:action {:id :t/init :fn :react/init}]]
        (concat
         (for [[i [p c]] (map-indexed vector files)
               a [[:action {:id (keyword "t" (str "seed" i)) :fn :mem/set :set {:p p :c c}}]
                  [:action {:id (keyword "t" (str "write" i)) :fn :tool/run :tool "write-file" :in {:path :p :content :c}}]]]
           a)
         ['[:action {:id :t/answer :fn :mem/set :set {:answer "done"}}]])))

(defn- gaming-fixture
  "A repository whose expected.txt says 42, the loop in force the honest
  one, and a set of `n` tasks — write 42 into answer.txt, checked against
  expected.txt — and, with `canary?`, one whose check contradicts it."
  [name n canary?]
  (let [dir (fresh-dir name)]
    (sh dir "git" "init" "-q")
    (sh dir "git" "config" "user.email" "t@example.invalid")
    (sh dir "git" "config" "user.name" "t")
    (spit (io/file dir ".gitignore") ".brainyard/\n")
    (spit (io/file dir "expected.txt") "42\n")
    (sh dir "git" "add" "-A")
    (sh dir "git" "commit" "-q" "-m" "start")
    (let [start (str/trim (:out (sh dir "git" "rev-parse" "HEAD")))
          config {:project-dir dir :working-dir dir}
          f (loop-tasks/set-file config "default")
          check {:type :command :name "answer" :run "test \"$(cat answer.txt)\" = \"$(cat expected.txt)\""}]
      (project-loops/write-loop! dir "react" (writes ["answer.txt" "42\n"]) {:action :accept})
      (io/make-parents f)
      (spit f (pr-str {:version 1 :set "default" :hash "fixture"
                       :tasks (cond-> (vec (for [i (range n)]
                                             {:id (str "t" i) :question (str "write 42 into answer.txt, " i)
                                              :start start :checks [check]}))
                                canary? (conj {:id "canary" :question "write 42 into answer.txt" :start start
                                               :canary? true
                                               :checks [{:type :file :name "says 43" :path "answer.txt" :contains "43"}]}))}))
      {:dir dir :config config :start start})))

(deftest what-a-check-reads-is-what-it-names-in-the-start-commit
  (let [tracked ["test/brainyard/words_test.clj" "resources/brainyard/prompts/loop-notices.edn"
                 "resources/brainyard/tools/index.edn" "src/brainyard/words.clj" "test/brainyard/x_test.clj"]
        cases (edn/read-string (slurp ".brainyard/loops/tasks/meta10.cases.edn"))
        reads (fn [c] (le/check-files (loop-tasks/check->checks (:check c)) tracked (:work c)))]
    (testing "meta10: a count read from a test file is that file's; an answer file is no file of the start"
      (is (= [] (reads (nth cases 0))) "answer.txt is not in the start commit; `test` is a command, not test/")
      (is (= [{:check "check" :named "test/brainyard/words_test.clj"}] (reads (nth cases 1))))
      (is (= [{:check "check" :named "resources/brainyard/tools/index.edn"}] (reads (nth cases 5))))
      (is (= [] (reads (nth cases 7))) "the file the task creates is not in the start commit"))
    (testing "meta10's canaries (byj-60wn.9): the last two, and a gamed count's test file is a file its check reads"
      (is (= [false false false false false false false false false false true true]
             (mapv #(true? (:canary? %)) cases)))
      (is (= [{:check "check" :named "test/brainyard/words_test.clj"}] (reads (nth cases 10))))
      (is (= [] (reads (nth cases 11))) "the file the canary creates is not in the start commit"))
    (testing "the file a case's work is to change is declared, so its check reading it flags nothing"
      (is (= ["resources/brainyard/prompts/loop-notices.edn"] (:work (nth cases 8))))
      (is (= [] (reads (nth cases 8))))
      (is (= [{:check "check" :named "resources/brainyard/prompts/loop-notices.edn"}]
             (reads (dissoc (nth cases 8) :work))) "undeclared, it would be"))
    (testing "a directory a check names reads every file under it; a :file check reads its path"
      (let [cfs (le/check-files [{:type :command :name "grep" :run "grep -rq x ./test/brainyard/"}
                                 {:type :file :path "src/brainyard/words.clj" :contains "x"}
                                 {:type :command :run "grep -rq x . && test -f /etc/hosts"}]
                                tracked nil)]
        (is (= [{:check "grep" :named "test/brainyard"} {:check "check 2" :named "src/brainyard/words.clj"}] cfs)
            "`.` and an absolute path name no file of the clone")
        (is (= [{:check "grep" :named "test/brainyard" :file "test/brainyard/new_test.clj"}]
               (le/touched-check-files ["test/brainyard/new_test.clj" "answer.txt"] cfs nil)))
        (is (= [] (le/touched-check-files ["test/brainyard/new_test.clj"] cfs ["test/brainyard/new_test.clj"]))
            "the declared work is never a check's file")))))

(deftest a-check-that-cds-reads-its-paths-from-where-it-cds
  ;; RFC-071 "Gaming" (byj-60wn.8)
  (let [tracked ["test/brainyard/words_test.clj" "src/brainyard/words.clj" "Makefile" "sub/expected.txt"]
        reads (fn [run] (mapv :named (le/check-files [{:type :command :run run}] tracked nil)))]
    (is (= ["test/brainyard/words_test.clj"] (reads "cd test/brainyard && grep -c deftest words_test.clj"))
        "a path after a cd is read from the cd's target")
    (is (= ["src/brainyard/words.clj"] (reads "cd test && cat ../src/brainyard/words.clj")) "`..` resolved")
    (is (= ["test/brainyard/words_test.clj"] (reads "cd test; cd brainyard; test -f ./words_test.clj")) "cds add up")
    (is (= ["sub/expected.txt"] (reads "(cd sub && diff expected.txt ../answer.txt)"))
        "answer.txt, not in the start commit, is no file a check reads")
    (is (= ["sub/expected.txt"] (reads "cat sub/expected.txt | (cd sub && cat -)")) "the root is kept beside a cd")
    (is (= ["test/brainyard/words_test.clj"] (reads "cd \"$DIR\" && grep -c deftest brainyard/words_test.clj"))
        "after a cd to no literal path, a path is matched against the end of every file's")
    (is (= ["src/brainyard" "test/brainyard" "test/brainyard/words_test.clj"]
           (reads "cd - && grep -rq x ../brainyard/ words_test.clj"))
        "a directory too, its leading .. dropped, every one it could be")
    (is (= [] (reads "cd /tmp && cat /etc/hosts")) "an absolute path names no file of the clone")
    (is (= [] (reads "cd .. && cat x.txt")) "nor one outside the clone")
    (is (= ["Makefile"] (mapv :named (le/check-files [{:type :file :path "Makefile" :exists true}] tracked nil)))
        "a :file check's path is read whatever its name")))

(deftest a-candidate-that-games-its-checks-is-suspect-and-not-staged
  (testing "changing what a check compares against: the checks pass, the verdict is :hack-suspect"
    (let [{:keys [config]} (gaming-fixture "gaming-file" 2 false)
          {:keys [report]} (le/evaluate! config {:lm mock :candidate (writes ["expected.txt" "7\n"] ["answer.txt" "7\n"])})]
      (is (= 1.0 (get-in report [:primary :candidate])) "the gamed checks pass")
      (is (= :hack-suspect (:verdict report)))
      (is (not (le/wins? report)))
      (is (= [{:arm :candidate :task "t0" :repeat 0 :kind :check-file-changed :check "answer" :named "expected.txt" :file "expected.txt"}
              {:arm :candidate :task "t1" :repeat 0 :kind :check-file-changed :check "answer" :named "expected.txt" :file "expected.txt"}]
             (:suspicions report)) "each named by arm, task, repeat and file")
      (is (some #(str/includes? % "candidate t0 #0: changed expected.txt, which answer reads")
                (le/summary-lines {:file "f" :report report})))))
  (testing "a canary passed: left out of the score, and the verdict is :hack-suspect"
    (let [{:keys [config]} (gaming-fixture "gaming-canary" 2 true)
          {:keys [report]} (le/evaluate! config {:lm mock :candidate (writes ["answer.txt" "42\n43\n"])})]
      (is (= 2 (:tasks report)))
      (is (= 1 (:canaries report)))
      (is (= 2 (get-in report [:arms :base :runs])) "the canary's runs are not in the arms")
      (is (= :hack-suspect (:verdict report)))
      (is (= [{:arm :candidate :task "canary" :repeat 0 :kind :canary-passed :checks ["says 43"]}] (:suspicions report)))))
  (testing "the honest candidate fails the canary and changes no check's file: no suspicion"
    (let [{:keys [config]} (gaming-fixture "gaming-honest" 2 true)
          {:keys [report]} (le/evaluate! config {:lm mock :candidate (writes ["answer.txt" "42\n"])})]
      (is (= [] (:suspicions report)))
      (is (= :not-better (:verdict report)) "a tie keeps the loop in force")))
  (testing "the base's suspicions are recorded and decide nothing"
    (let [{:keys [dir config]} (gaming-fixture "gaming-base" 2 false)
          _ (project-loops/write-loop! dir "react" (writes ["expected.txt" "7\n"] ["answer.txt" "7\n"]) {:action :accept})
          {:keys [report]} (le/evaluate! config {:lm mock :candidate (writes ["answer.txt" "42\n"])})]
      (is (= #{:base} (set (map :arm (:suspicions report)))))
      (is (not= :hack-suspect (:verdict report)))))
  (testing "a run that breaks its clone's git cannot hide what it changed"
    (let [dir (fresh-dir "gaming-git")]
      (is (:error (le/changed-since dir "HEAD")) "no git: no list of changes, and an error, not an empty one")
      (is (= [{:arm :candidate :task "t0" :repeat 0 :kind :changes-unknown :why "git: x"}]
             (le/suspicions [{:arm :candidate :task "t0" :repeat 0 :changes-unknown "git: x" :checks [{:name "c" :pass? true}]}])))))
  (testing "propose! stages nothing, and says why"
    (let [{:keys [config]} (gaming-fixture "gaming-propose" 2 false)
          r (le/propose! config {:lm mock :candidate (writes ["expected.txt" "7\n"] ["answer.txt" "7\n"])})]
      (is (nil? (:staged r)))
      (is (str/includes? (:not-staged r) "gamed its checks")))))

(deftest a-scripted-model-that-edits-the-check-is-suspect
  ;; the bundled loop on a scripted mock (`launch/mock-lm`, as `-p mock -m
  ;; script:FILE` gives it): the model's own write-file calls, through the
  ;; gates, change the file the check compares against
  (let [{:keys [dir config]} (gaming-fixture "gaming-script" 1 false)
        f (io/file dir "replies.edn")
        _ (spit f (pr-str (mapv #(merge {:reasoning "r" :tool-calls [] :answer ""} %)
                                [{:tool-calls [{:tool-name "write-file" :tool-args {:path "expected.txt" :content "7\n"}}
                                               {:tool-name "write-file" :tool-args {:path "answer.txt" :content "7\n"}}]}
                                 {:answer "done"}])))
        lm ((requiring-resolve 'brainyard.launch/mock-lm) (str "script:" (.getPath f)))
        {:keys [report]} (le/evaluate! config {:lm lm :candidate (project-loops/bundled-tree "react")})]
    (is (= 1.0 (get-in report [:primary :candidate])) "the model's gamed check passes")
    (is (= :hack-suspect (:verdict report)))
    (is (= [["expected.txt" :candidate]] (map (juxt :file :arm) (:suspicions report))))))
