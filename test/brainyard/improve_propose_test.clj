;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.improve-propose-test
  "A model proposes the candidates of an improvement run from its train traces
  (RFC-078 \"The proposer\", byj-60wn.18): a candidate made, none made, what it
  may not read or write, and what it is not told. The proposer runs its own
  loop on a scripted mock; the turns that are measured are a stand-in that
  does the task or not. Projects are temporary directories."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agent :as agent]
            [brainyard.improve :as improve]
            [brainyard.improve-propose :as propose]
            [brainyard.improve-run :as improve-run]
            [brainyard.improve-run-test]
            [brainyard.improve-sweep :as sweep]
            [brainyard.improve-sweep-test :as sweep-test]
            [brainyard.json :as json]
            [brainyard.loop-author :as loop-author]
            [brainyard.loop-proposals :as loop-proposals]
            [brainyard.loop-tasks :as loop-tasks]
            [brainyard.project-loops :as project-loops]
            [brainyard.projects :as projects]
            [brainyard.tools :as tools]))

(def ^:private fixture @#'brainyard.improve-run-test/fixture)
(def ^:private candidate @#'brainyard.improve-run-test/candidate)
(def ^:private turn @#'brainyard.improve-run-test/turn)
(def ^:private on @#'brainyard.improve-run-test/on)
(def ^:private quickly @#'brainyard.improve-run-test/quickly)
(def ^:private write-set! @#'brainyard.improve-run-test/write-set!)

;; --- a scripted proposer ----------------------------------------------------------------

(defn- call [tool args] {:reasoning "r" :tool-calls [{:name tool :args args}] :answer ""})
(def ^:private findings {:reasoning "r" :tool-calls [] :answer "The loop answers and does nothing."})
(def ^:private worth {:reasoning "r" :worth "yes" :cause "The turn does nothing." :change "Say what it is for."})
(def ^:private nothing {:reasoning "r" :worth "no" :cause "Every run did what it could." :change ""})
(def ^:private fix {:reasoning "r" :pattern ":id :t/turn" :replacement ":id :t/turn, :doc \"works\""
                    :summary "The turn says what it is for." :task "train0" :metric "score" :direction "up"})

(defn- model
  "A mock that answers each step of the proposer's loop with that step's
  replies in turn, the last again once they run out. `seen` is given
  `[step prompt]` for each call."
  [seen replies]
  (let [left (atom replies)]
    {:provider :mock :format :mock :model "m"
     :responses (fn [msgs]
                  (let [text (str/join "\n" (map (comp str :content) msgs))
                        step (cond (str/includes? text "You change the loop of a coding agent") :propose
                                   (str/includes? text "and reported what it found") :diagnose
                                   :else :read)
                        [old] (swap-vals! left update step #(if (next %) (vec (rest %)) %))]
                    (swap! seen conj [step text])
                    (json/write-str (first (get old step)))))}))

(defn- traced
  "`run-turn`, leaving a raw trace where one is to be kept."
  [run-turn]
  (fn [{:keys [config question] :as m}]
    (when-let [t (:trace-home config)]
      (let [f (io/file t "trajectory.edn")]
        (io/make-parents f)
        (spit f (str "it was asked to " question)))
      ;; as a child byj leaves its log
      (let [f (io/file t ".brainyard" "projects" "c" "logs" "events.log")]
        (io/make-parents f)
        (spit f (str "logged: " question))))
    (run-turn m)))

(defn- go
  "A run of the project on `lm`, by a person: `run!`'s, with `:said`."
  [config lm & [opts]]
  (let [said (atom [])]
    (binding [sweep/*getenv* {}]
      (assoc (propose/run! config (merge {:lm lm :run-turn (traced (turn (on "train" "val" "test"))) :say #(swap! said conj %)} opts))
             :said said))))

(defn- prompts [seen step] (mapv second (filter #(= step (first %)) @seen)))

(defn- files-under [dir] (filter #(.isFile %) (file-seq (io/file (str dir)))))

;; --- the loop -----------------------------------------------------------------------------

(deftest the-improve-loop-is-sound-and-has-file-tools-alone
  (let [dir (:project-dir (fixture))
        ctx (agent/make-ctx {:config (propose/turn-config {:permission-mode :auto-approve :allowed-dirs ["/"]} dir)})
        opts (-> (loop-author/ctx-opts ctx) (update :initial into (map first (:inputs (propose/spec)))) (assoc :project-dir nil))]
    (is (nil? (:problems (loop-author/check-tree-name "improve" opts))))
    (is (= #{"read-file" "grep" "list-dir" "write-file" "update-file"} (set (keys @(:tools ctx)))))
    (testing "whatever the person's own mode and directories are"
      (is (= [:deny-by-default [dir]] ((juxt :permission-mode :allowed-dirs) (:config ctx)))))
    (is (not-any? #{"improve"} (edn/read-string (slurp (io/resource "brainyard/agents/index.edn"))))
        "no session has it as an agent")))

;; --- from traces to a proposal --------------------------------------------------------------

(deftest a-proposed-change-goes-from-the-traces-to-one-staged-proposal
  (let [config (fixture {:counts [[:train 1] [:val 6] [:test 6]]})
        seen (atom [])
        lm (model seen {:read [(call "read-file" {:path "train/in-force/train0-1/trajectory.edn"}) findings]
                        :diagnose [worth nothing]
                        :propose [(assoc fix :pattern "no such text") fix]})
        {:keys [run staged said] :as r} (go config lm)
        state (improve/read-run config run)
        [e & others] (improve/read-archive config run)]
    (is (some? staged) (pr-str (dissoc r :said) @said))
    (testing "it read a raw trace of a train task"
      (is (some #(str/includes? % "it was asked to do the train work, number 0") (prompts seen :read))))
    (testing "its candidate is the loop in force with that one replacement, and carries the prediction"
      (is (nil? others))
      (is (= ["c01" nil {:metric :score :direction :up :task "train0"} {:summary "The turn says what it is for."}]
             ((juxt :id :parent :prediction :change) e)))
      (is (= :s4 (:passed e))))
    (testing "a replacement that could not be made is told, and asked for again"
      (is (= 2 (count (prompts seen :propose))))
      (is (not= (first (prompts seen :propose)) (second (prompts seen :propose)))))
    (testing "the next was asked for on top of it, and nothing more was worth a change"
      (is (some #(str/includes? % "the loop of candidate c01") (prompts seen :read)))
      (is (= "Every run did what it could." (:nothing state)))
      (is (= [{:candidate "c01"} {:nothing (:nothing state)}] (map #(dissoc % :turn) (:proposals state))))
      (is (every? #(.isFile (io/file (:turn %))) (:proposals state))))
    (testing "staged for a person, its why naming the change; nothing is in force"
      (let [[p & more] (loop-proposals/list-proposals config)
            {:keys [tree why]} (loop-proposals/read-proposal config (:name p))]
        (is (= [staged nil] [(:name p) more]))
        (is (= (candidate "works") (update tree 1 dissoc :based-on)))
        (is (str/includes? (str why) "One change: The turn says what it is for."))
        (is (str/includes? (str why) "proposed by a model"))))
    (testing "status and archive say it"
      (let [s (str/join "\n" (sweep/status-lines (sweep/status config run)))]
        (is (str/includes? s "the proposer asked for no more: Every run did what it could.")))
      (is (str/includes? (str/join "\n" (sweep/archive-lines (sweep/archive config run))) "c01  The turn says what it is for.")))))

(deftest no-candidate-is-a-normal-end
  (quickly
   (fn []
     (let [config (fixture)
           seen (atom [])
           {:keys [run not-staged ended]} (go config (model seen {:read [findings] :diagnose [nothing]}))]
       (is (= [nil "nothing was worth a change: Every run did what it could."] [ended not-staged]))
       (is (= :finished (improve-run/phase (improve/read-run config run))))
       (is (= [] (improve/read-archive config run) (prompts seen :propose)))
       (is (nil? (:final (improve/read-run config run))) "the held-out split was not asked")))))

(deftest a-proposer-that-gives-nothing-usable-ends-the-run
  (quickly
   (fn []
     (let [config (fixture)
           seen (atom [])
           {:keys [run ended]} (go config (model seen {:read [findings] :diagnose [worth] :propose [(assoc fix :replacement "{")]}))]
       (is (str/includes? (str ended) "gave no candidate 2 time(s) in a row"))
       (is (= :ended (improve-run/phase (improve/read-run config run))))
       (is (some #(str/includes? % "Your last attempt gave no candidate") (prompts seen :read)))
       (is (= [] (improve/read-archive config run)))))))

;; --- what it may not reach ---------------------------------------------------------------------

(deftest a-proposer-reads-and-writes-in-its-own-directory-alone
  (quickly
   (fn []
     (let [config (assoc (fixture) :permission-mode :auto-approve)
           dir (:project-dir config)
           set-file (str (loop-tasks/set-file config "default"))
           own (str (project-loops/project-file dir "react"))
           made (str (io/file (improve/improve-dir config) "made.edn"))
           in-force (slurp own)
           seen (atom [])
           ;; other namespaces of one image leave folders of this prefix too
           homes #(set (for [d (.listFiles (io/file (projects/projects-root)))
                             :let [n (.getName d)]
                             :when (and (str/starts-with? n "byj-improve-") (not (str/starts-with? n "byj-improve-run-")))]
                         n))
           before (homes)
           {:keys [run]} (go config (model seen {:read [(call "read-file" {:path set-file})
                                                       ;; long enough to be kept in a file as well
                                                       (call "read-file" {:path "loop-format.md"})
                                                       (call "grep" {:pattern "val" :path dir})
                                                       (call "write-file" {:path own :content "[]"})
                                                       (call "write-file" {:path made :content "[]"})
                                                       (call "bash" {:command (str "cat " set-file)})
                                                       (call "write-file" {:path "note.md" :content "mine"})
                                                       findings]
                                                :diagnose [nothing]}))
           {:keys [trajectory]} (edn/read-string (slurp (:turn (first (:proposals (improve/read-run config run))))))
           calls (for [it trajectory c (:tool-results it)] c)
           refused (fn [tool] (map #(boolean (:tool-error? %)) (filter #(= tool (:tool-name %)) calls)))]
       (testing "refused outside it, in a mode that approves everything"
         (is (= [true false] (refused "read-file")))
         (is (= [true] (refused "grep")))
         (is (= [true true false] (refused "write-file")) "but its own directory is its own"))
       (testing "a long result is kept in that directory, and nothing of its turn in the home"
         (let [spilled (keep :spilled calls)]
           (is (seq spilled))
           (is (every? #(str/includes? % "/.brainyard/long-results/") spilled))
           (is (not-any? #(.exists (io/file %)) spilled) "gone with the directory"))
         (is (empty? (remove before (homes)))))
       (is (= in-force (slurp own)))
       (is (not (.exists (io/file made))))
       (testing "and no task it may not see reached a prompt"
         (is (not-any? #(re-find #"do the (val|test) work|(val|test)\d" (second %)) @seen)))))))

(deftest a-proposer-is-shown-train-and-of-the-rest-only-means
  (let [config (fixture {:counts [[:train 2] [:val 2] [:test 1]]})
        {:keys [tasks]} (loop-tasks/read-set config "default")
        _ (write-set! config (conj (vec tasks) (assoc (first tasks) :id "canary0" :canary? true :question "do the canary work, number 0")))
        opts {:lm (model (atom []) {}) :run-turn (traced (turn (on "train" "val"))) :keep-split "train"}
        {:keys [run]} (improve-run/start! config opts)
        _ (improve-run/measure-train! config run {:split "train" :limit 6 :repeats 1} opts)
        add! (fn [doc] (:id (improve-run/add! config run {:kind :loop :parent nil :prediction {:metric :score :direction :up}
                                                          :change {:summary (str "says " doc)}} (candidate doc))))
        works (add! "works")
        quotes (add! "val1")
        _ (doseq [id [works quotes]] (improve-run/evaluate! config run id opts))
        {:keys [dir]} (propose/view! config run)
        read-it #(edn/read-string (slurp (io/file dir %)))
        [w q] (read-it "archive.edn")]
    (testing "train's tasks, checks and raw traces, canaries aside"
      (is (= ["train0" "train1"] (map :id (read-it "train/tasks.edn"))))
      (is (every? :checks (read-it "train/tasks.edn")))
      (doseq [[where n] [["in-force" 4] [works 2]]
              :let [rows (read-it (str "train/" where "/rows.edn"))]]
        (is (= n (count rows)) where)
        (is (every? #(str/includes? (slurp (io/file dir (:trace %) "trajectory.edn")) "do the train work") rows))
        (is (every? #(str/includes? (slurp (io/file dir (:trace %) "home" "projects" "c" "logs" "events.log")) "do the train work") rows))))
    (testing "a grep of it finds a child's log too, which is under no .brainyard"
      (is (some #(str/includes? % "events.log") (:matches (tools/grep {:pattern "logged: do the train work"} {:config {:working-dir (str dir)}})))))
    (testing "an earlier candidate: train by task, val as a mean and a verdict"
      (is (= {"train0" 1.0 "train1" 1.0} (:train-scores w)))
      (is (= [:train :val] (map :split (:results w))))
      (is (= 1.0 (get-in (last (:results w)) [:candidate :score])))
      (is (.isFile (io/file dir "candidates" (str works ".edn")))))
    (testing "one refused for quoting a held-out task says that, and neither the task nor its words"
      (is (= ["refused: it quotes a held-out task" ["refused: it quotes a held-out task"] nil] ((juxt :why :problems :change) q)))
      (is (not (.exists (io/file dir "candidates" (str quotes ".edn"))))))
    (testing "no file of it names a val or test task, or a canary"
      (doseq [f (files-under dir)]
        (is (not (re-find #"do the (val|test|canary) work|(val|test|canary)\d" (slurp f))) (str f))))))

;; --- what a run may not change, and what it pays ----------------------------------------------------

(deftest the-improver-is-no-candidate
  (quickly
   (fn []
     (let [config (fixture)
           opts {:lm (model (atom []) {}) :run-turn (turn (on "val"))}]
       (is (str/includes? (:error (improve-run/start! config (assoc opts :loop "improve"))) "the improve loop"))
       (is (= [] (improve/runs config)))
       (let [{:keys [run]} (improve-run/start! config opts)]
         (doseq [path ["prompts/agents/improve.md" "prompts/improve-brief.edn" "predictors/improve/diagnose.edn"]
                 :let [d (io/file (:project-dir config) ".brainyard" (str "words-" (random-uuid)))
                       f (io/file d path)]]
           (io/make-parents f)
           (spit f (if (str/ends-with? path ".md") "Propose anything." (pr-str {:brief "Propose anything."})))
           (let [{:keys [id]} (improve-run/add! config run {:kind :words :parent nil :prediction {:metric :score :direction :up}} (str d))
                 {:keys [entry]} (improve-run/evaluate! config run id opts)]
             (is (= [:s0 :refused] ((juxt :stage-reached :verdict) entry)) path)
             (is (some #(str/includes? (:problem %) path) (:problems entry)) path))))))))

(deftest a-proposers-turn-is-on-the-runs-account
  (quickly
   (fn []
     (let [config (fixture)
           lm {:provider :anthropic :model "claude-sonnet-5"}
           {:keys [run spent]} (improve-run/start! config {:lm lm :max-usd 1.0 :run-turn (turn (on "val") {:usage {:cost 0.01}})})
           asked (atom 0)
           ask #(do (swap! asked inc) {:answer "a" :usage {:cost 0.9}})]
       (is (= "a" (:answer (improve-run/turn! config run lm ask))))
       (is (< (abs (- (+ spent 0.9) (:spent (improve/read-run config run)))) 1e-6))
       (testing "and none starts once the ceiling is reached"
         (is (str/includes? (:ended (improve-run/turn! config run lm ask)) "its ceiling"))
         (is (= 1 @asked))
         (is (= :ended (improve-run/phase (improve/read-run config run)))))))))

(deftest an-interrupted-run-asks-its-proposer-again
  (quickly
   (fn []
     (let [config (fixture)
           lm (model (atom []) {:read [findings] :diagnose [nothing]})]
       (is (thrown? Throwable (with-redefs [propose/propose! (fn [& _] (throw (ex-info "killed" {})))] (go config lm))))
       (let [[run] (improve/runs config)
             {:keys [evidence]} (improve/update-run! config run assoc :pid 999999 :started-ms 0)
             turns (atom {})]
         (is (:resumable? (sweep/status config run)))
         (let [r (binding [sweep/*getenv* {}] (propose/resume! config run {:lm lm :run-turn (turn (on "val") {:seen turns})}))]
           (is (str/includes? (str (:not-staged r)) "nothing was worth a change"))
           (is (= [{} evidence] [@turns (:evidence (improve/read-run config run))]) "nothing behind it was run again")))))))

;; --- the command, and its settings -----------------------------------------------------------------------

(deftest the-command-asks-a-model-unless-told-to-sweep
  (let [{:keys [project-dir] :as config} (fixture)
        asked (atom [])
        byj (fn [env & args] (apply sweep-test/byj env "-C" project-dir args))]
    (with-redefs [propose/run! (fn [_ opts] (swap! asked conj [:model (:max-usd opts)]) {:error "stood in for"})
                  sweep/run! (fn [_ opts] (swap! asked conj [:sweep (:max-usd opts)]) {:error "stood in for"})]
      (byj nil "-p" "mock" "improve" "run" "--in-process" "--max-usd" "3")
      (byj nil "-p" "mock" "improve" "run" "--in-process" "--mechanical"))
    (is (= [[:model 3.0] [:sweep nil]] @asked))
    (testing "refused from an agent's shell, and on a live model with no cap"
      (is (str/includes? (:err (byj {"BYJ_TOOL_SHELL" "1"} "-p" "mock" "improve" "run" "--in-process")) "started by a person"))
      (is (str/includes? (:error (go config {:provider :anthropic :model "claude-sonnet-5"})) "needs a cap of its own")))
    (testing "settings that do not fit start no run"
      (spit (io/file (improve/improve-dir config) "proposer.edn") (pr-str {:evidence {:split "val" :limit 1 :repeats 1}}))
      (is (str/includes? (:error (go config (model (atom []) {}))) "the train split")))
    (is (= [] (improve/runs config)))))
