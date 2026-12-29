;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.workflow-test
  "/workflow (RFC-076): a project's workflows listed, shown, added, changed
  and removed on the person's yes; and run, stage by stage, judged by the
  master, on a bd stand-in and the mock model."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agent :as agent]
            [brainyard.channel :as channel]
            [brainyard.deps :as deps]
            [brainyard.effect :as fx]
            [brainyard.loop-author :as loop-author]
            [brainyard.json :as json]
            [brainyard.llm :as llm]
            [brainyard.persist :as persist]
            [brainyard.tasks :as tasks]
            [brainyard.teams :as teams]
            [brainyard.workflow :as workflow]
            [brainyard.worktree :as worktree]))

(defn- fresh-dir [name]
  (let [d (io/file "target/workflow-test" name)]
    (fx/sh {:out :string :err :string} "rm" "-rf" (.getPath d))
    (.mkdirs d)
    (.getCanonicalPath d)))

(def spec
  {:schema-version 1
   :roles {:ci {:title "CI" :does "Supervises runs."}
           :design {:title "Design" :does "Decides scope and design."}
           :implement {:title "Implement" :does "Implements it and commits."}
           :review {:title "Review" :does "Reviews the branch."}}
   :workflows {:feature {:title "Feature" :does "A feature from design to review." :master :ci
                         :stages {:design {} :implement {} :review {}}
                         :links [{:from :design :to :implement
                                  :gives [{:kind :file :paths ["docs/decisions/*.md"]} {:kind :note}]}
                                 {:from :implement :to :review :gives [{:kind :note}]}]}
               :fix {:title "Fix" :master :ci
                     :stages {:implement {} :review {}}
                     :links [{:from :implement :to :review :gives [{:kind :branch} {:kind :note}]}]}}})

(defn- project [name & [m]]
  (let [dir (fresh-dir name)]
    (when-not (= :none m)
      (let [f (deps/spec-file dir)]
        (io/make-parents f)
        (spit f (pr-str (or m spec)))))
    dir))

(defn- read-back [dir] (edn/read-string (slurp (deps/spec-file dir))))

(defn- person
  "A permission-fn that answers `yes?` and keeps what it was asked."
  [asked yes?]
  (fn [req] (swap! asked conj req) (if yes? {:allowed true} {:denied true :reason "the person said no"})))

(deftest two-writers-of-one-run-do-not-trip-on-each-other
  ;; byj-5oy: the stage's session and the runner both wrote run 1 through
  ;; .1.edn.tmp, and the second's rename found it gone
  (let [dir (fresh-dir "two-writers")
        write! #'workflow/write-run!
        r (fx/run!! (fx/all (for [i (range 16)]
                              (fx/task-of #(do (write! dir {:n 1 :writer i}) i))))
                    20000)]
    (is (= {:ok (vec (range 16))} r) "no write threw")
    (is (contains? (set (range 16)) (:writer (workflow/read-run dir 1))) "the run is one writer's whole write")
    (is (= ["1.edn"] (vec (.list (workflow/runs-dir dir)))) "and no temp file is left")))

(deftest stages-are-worked-in-link-order
  (is (= [:design :implement :review] (workflow/order (get-in spec [:workflows :feature]))))
  (is (= [:b :c :a] (workflow/order {:stages {:a {} :b {} :c {}} :links [{:from :c :to :a}]}))
      "each after what links to it, ties by name"))

(deftest workflows-are-listed-and-shown
  (let [dir (project "list")
        cfg {:project-dir dir}
        text (:text (workflow/list-workflows cfg {}))]
    (is (str/includes? text "feature — Feature: A feature from design to review.\n  design → implement → review; master ci"))
    (is (str/includes? text "fix — Fix\n  implement → review; master ci"))
    (is (str/includes? text "Roles: ci (CI) — Supervises runs.; design (Design)"))
    (let [{:keys [text found?]} (workflow/show-workflow cfg {:id "feature"})]
      (is found?)
      (is (str/includes? text "  stage design: role design (Design) — Decides scope and design."))
      (is (str/includes? text "  link design → implement: gives files docs/decisions/*.md, a note: the stage's answer"))
      (is (str/includes? text "  master: ci (CI) — Supervises runs.")))
    (is (str/includes? (:text (workflow/show-workflow cfg {:id "nope"})) "No workflow nope in .brainyard/deps.edn. It has: feature, fix."))
    (testing "a project without one is told how to add one"
      (is (str/includes? (:text (workflow/list-workflows {:project-dir (project "list-none" :none)} {}))
                         "This project has no workflows")))))

(deftest a-workflow-is-added-on-the-persons-yes
  (let [dir (project "add")
        asked (atom [])
        r (workflow/save-workflow {:project-dir dir} {:permission-fn (person asked true)}
                                  {:id "hotfix" :title "Hotfix" :master "ci"
                                   :stages "{:implement {} :check {:role :verify}}"
                                   :links "[{\"from\": \"implement\", \"to\": \"check\", \"gives\": [{\"kind\": \"branch\"}]}]"
                                   :roles "{:verify {:title \"Verify\" :does \"Runs the tests on the branch.\"}}"})
        after (read-back dir)]
    (is (:written? r))
    (is (= 1 (count @asked)))
    (is (= "workflow$save" (:tool (first @asked))))
    (is (str/includes? (:display (first @asked)) "/workflow: add workflow hotfix to .brainyard/deps.edn?"))
    (is (str/includes? (:display (first @asked)) "  runs: implement → check"))
    (is (str/includes? (:display (first @asked)) "  new role verify (Verify) — Runs the tests on the branch."))
    (is (= {:title "Hotfix" :master :ci :stages {:implement {} :check {:role :verify}}
            :links [{:from :implement :to :check :gives [{:kind :branch}]}]}
           (get-in after [:workflows :hotfix])))
    (is (= {:title "Verify" :does "Runs the tests on the branch."} (get-in after [:roles :verify])))
    (is (= (:feature (:workflows spec)) (get-in after [:workflows :feature])) "the others are kept")
    (testing "a role a stage names that the project has not is added bare"
      (workflow/save-workflow {:project-dir dir} {:permission-fn (person (atom []) true)}
                              {:id "docs" :stages {:write {}}})
      (is (= {} (get-in (read-back dir) [:roles :write]))))))

(deftest a-workflow-hands-on-an-issue-never-a-bead
  ;; a bead is an issue: :kind :bead is deprecated (byj-5q4)
  (let [dir (project "bead-give" (assoc-in spec [:workflows :fix :links]
                                           [{:from :implement :to :review :gives [{:kind :bead :parent "x"} {:kind :note}]}]))
        asked (atom [])
        yes {:permission-fn (person asked true)}
        cfg {:project-dir dir}]
    (testing "a :bead give already there is shown as the issue it is"
      (is (str/includes? (:text (workflow/show-workflow cfg {:id "fix"}))
                         "  link implement → review: gives the issues under x, a note: the stage's answer")))
    (testing "a workflow saved is written with :issue gives in beads for its :bead ones, and the person is told"
      (is (:written? (workflow/save-workflow cfg yes {:id "fix" :title "Small fix"})))
      (is (str/includes? (:display (last @asked)) ":bead is deprecated"))
      (is (= [{:kind :issue :parent "x" :tracker :beads} {:kind :note}]
             (:gives (first (get-in (read-back dir) [:workflows :fix :links]))))))
    (testing "as are those it is handed"
      (is (:written? (workflow/save-workflow cfg yes {:id "docs" :stages "{:write {} :review {}}"
                                                     :links "[{:from :write :to :review :gives [{:kind :bead :id \"x-1\"}]}]"})))
      (is (= [{:kind :issue :id "x-1" :tracker :beads}]
             (:gives (first (get-in (read-back dir) [:workflows :docs :links]))))))
    (testing "the workflow tools offer no :bead kind"
      (let [save (some #(when (= "workflow$save" (:name %)) %) (workflow/commands {}))]
        (is (not (re-find #":kind :bead\b" (pr-str (:input-schema save)))))
        (is (re-find #":kind :issue :tracker :beads" (pr-str (:input-schema save))))))))

(deftest a-workflow-is-changed-and-removed-on-the-persons-yes
  (let [dir (project "change")
        asked (atom [])
        yes {:permission-fn (person asked true)}]
    (testing "only what is given changes, shown as what goes and what comes"
      (is (:written? (workflow/save-workflow {:project-dir dir} yes {:id "fix" :title "Small fix" :master "none"})))
      (is (str/includes? (:display (last @asked)) "/workflow: change workflow fix in .brainyard/deps.edn?"))
      (is (str/includes? (:display (last @asked)) "- fix — Fix\n- master: ci (CI) — Supervises runs.\n+ fix — Small fix\n+ master: none"))
      (let [fix (get-in (read-back dir) [:workflows :fix])]
        (is (= "Small fix" (:title fix)))
        (is (nil? (:master fix)))
        (is (= {:implement {} :review {}} (:stages fix)))))
    (testing "the person's no writes nothing"
      (let [before (slurp (deps/spec-file dir))
            r (workflow/save-workflow {:project-dir dir} {:permission-fn (person (atom []) false)} {:id "fix" :title "Other"})]
        (is (not (:written? r)))
        (is (str/includes? (:text r) "Nothing was written (the person said no)"))
        (is (= before (slurp (deps/spec-file dir))))))
    (testing "with no person to ask, nothing is written"
      (is (not (:written? (workflow/save-workflow {:project-dir dir} {} {:id "fix" :title "Other"})))))
    (testing "what byj deps write would refuse is refused before the person is asked"
      (let [n (count @asked)]
        (is (str/includes? (:text (workflow/save-workflow {:project-dir dir} yes
                                                          {:id "fix" :links [{:from :review :to :implement} {:from :implement :to :review}]}))
                           "workflow fix's links go round"))
        (is (str/includes? (:text (workflow/save-workflow {:project-dir dir} yes {:id "fix" :links "[{:from :review :to :nowhere}]"}))
                           "names nowhere, which is not a stage"))
        (is (str/includes? (:text (workflow/save-workflow {:project-dir dir} yes {:id ".x" :stages {:a {}}})) "is not an id"))
        (is (str/includes? (:text (workflow/save-workflow {:project-dir dir} yes {:id "empty"})) "needs at least one stage"))
        (is (str/includes? (:text (workflow/save-workflow {:project-dir dir} yes {:id "fix" :title "Small fix"}))
                           "what was asked is what it says already"))
        (is (str/includes? (:text (workflow/save-workflow {:project-dir dir} yes {:id "fix" :links "design →"}))
                           "The workflow was not saved"))
        (is (= n (count @asked)) "none of them was put to the person")))
    (testing "removing one leaves its roles"
      (is (:written? (workflow/remove-workflow {:project-dir dir} yes {:id "feature"})))
      (is (str/includes? (:display (last @asked)) "/workflow: remove workflow feature from .brainyard/deps.edn? Its runs are kept."))
      (is (= #{:fix} (set (keys (:workflows (read-back dir))))))
      (is (contains? (:roles (read-back dir)) :design))
      (is (str/includes? (:text (workflow/remove-workflow {:project-dir dir} yes {:id "feature"})) "No workflow feature")))))

;; --- runs (byj-edw.2) ------------------------------------------------------------

(defn- fake-bd
  "A bd in `bin` keeping beads as files under `bin`/b/<id> (status, type,
  title, and a description as JSON escapes it, a line each): show, update --claim, unclaim and close, as a run
  calls them, every call logged to `bin`/bd.log."
  [bin]
  (let [f (io/file bin "bd")]
    (spit f (str "#!/bin/bash\nd='" bin "'; echo \"$*\" >> \"$d/bd.log\"\n"
                 "field() { sed -n \"${2}p\" \"$d/b/$1\"; }\n"
                 "case \"$1\" in\n"
                 "  update) sed -i.bak '1s/.*/in_progress/' \"$d/b/$2\";;\n"
                 "  unclaim) sed -i.bak '1s/.*/open/' \"$d/b/$2\";;\n"
                 "  close) sed -i.bak '1s/.*/closed/' \"$d/b/$2\";;\n"
                 "  show) [ -f \"$d/b/$2\" ] || exit 1; printf '[{\"id\":\"%s\",\"status\":\"%s\",\"issue_type\":\"%s\",\"title\":\"%s\",\"description\":\"%s\"}]\\n' \"$2\" \"$(field $2 1)\" \"$(field $2 2)\" \"$(field $2 3)\" \"$(d4=$(field $2 4); echo ${d4:-what it asks})\";;\n"
                 "esac\n"))
    (.setExecutable f true)
    (.mkdirs (io/file bin "b"))))

(defn- bd-calls [bin] (let [f (io/file bin "bd.log")] (if (.isFile f) (str/split-lines (slurp f)) [])))

(defn- git! [dir & args] (apply fx/sh {:dir dir :out :string :err :string} "git" "-c" "user.name=t" "-c" "user.email=t@x.invalid" args))

(def run-spec
  (-> spec
      (assoc-in [:workflows :fix :links] [{:from :implement :to :review :gives [{:kind :note}]}])
      (assoc-in [:workflows :docs] {:title "Docs" :stages {:write {:role :design}}})))

(defn- run-setup
  "A git repository with beads, the workflows above and, given `profile`, a
  profile; a bd stand-in holding bead t-2."
  [name profile]
  (let [bin (fresh-dir (str name "-bin"))
        dir (project name run-spec)]
    (spit (io/file dir "README.md") "x\n")
    (spit (io/file dir ".gitignore") ".brainyard/workflow-runs/\n")
    (git! dir "init" "-q")
    (git! dir "add" "-A")
    (git! dir "commit" "-qm" "start")
    (.mkdirs (io/file dir ".beads"))
    (when profile
      (spit (io/file dir ".brainyard" "profile.edn")
            (pr-str (merge {:profile/version 1 :goal "A parser that parses." :scope {:in ["the parser"] :out ["the UI"]}} profile))))
    (fake-bd bin)
    (spit (io/file bin "b" "t-2") "open\ntask\nthe parser\n")
    {:bin bin :dir dir :cfg {:project-dir dir :working-dir dir :bd-path bin :gh-path bin}}))

(deftest runs-opened-at-once-each-take-a-number-of-their-own
  ;; byj-zgjx.2: four starts at once all answered run 1, and one record was kept
  (let [{:keys [dir cfg]} (run-setup "opened-at-once" {:preset :collaborator})
        r (fx/run!! (fx/all (for [i (range 4)]
                              (fx/task-of #(workflow/start-run (assoc cfg :session-id (str "s-" i)) {}
                                                               {:workflow "docs" :work (str "work " i)}))))
                    60000)]
    (is (= #{1 2 3 4} (set (map :run (:ok r)))) (pr-str r))
    (is (= #{"work 0" "work 1" "work 2" "work 3"} (set (map :work (workflow/runs dir)))) "each run's record is kept")
    (testing "a branch left under a number holds up one start, not every one after"
      (git! dir "branch" "workflow/docs-5")
      (let [open #(workflow/start-run cfg {} {:workflow "docs" :work "x" :worktree "yes"})]
        (is (str/includes? (:stopped (open)) "workflow/docs-5"))
        (is (= 6 (:run (open))))))))

(deftest the-workflow-loop-is-sound
  (is (nil? (:problems (loop-author/check-tree-name "brainyard/loops/workflow.edn"
                                             (loop-author/ctx-opts (agent/make-ctx {:config {:workflow-tools? true}})))))))

(deftest a-run-opens-or-says-why-not
  (let [{:keys [dir cfg]} (run-setup "start" {:preset :collaborator :issues [{:tracker :beads}]})]
    (is (str/includes? (:stopped (workflow/start-run (assoc cfg :project-dir (:dir (run-setup "start-np" nil))) {} {:workflow "fix" :work "x"}))
                       "This project has no profile"))
    (is (= "No workflow nope in .brainyard/deps.edn; it has docs, feature, fix." (:stopped (workflow/start-run cfg {} {:workflow "nope" :work "x"}))))
    (is (str/includes? (:stopped (workflow/start-run cfg {} {:workflow "fix" :work " "})) "Say what the run is to work on"))
    (let [r (workflow/start-run cfg {} {:workflow "fix" :work "make the parser fast"})
          kept (workflow/read-run dir (:run r))]
      (workflow/start-run (assoc cfg :session-id "s-1") {} {:workflow "docs" :work "the first run of s-1"})
      (is (false? (:stop r)))
      (is (= 1 (:run r)))
      (is (str/includes? (:brief r) "Run #1 of workflow fix (Fix): make the parser fast"))
      (is (str/includes? (:brief r) "This project's goal: A parser that parses.\nIn scope: the parser\nOut of scope: the UI"))
      (is (str/includes? (:brief r) "The run goes implement → review"))
      (is (str/includes? (:brief r) "You play stage implement now, as implement (Implement) — Implements it and commits."))
      (is (str/includes? (:brief r) "When your part is done, it is handed to stage review with a note: the stage's answer."))
      (is (= "ci (CI) — Supervises runs." (:master r)))
      (is (= :running (:status kept)))
      (is (= [:working :pending] (map :status (:stages kept))))
      (testing "the last stage is told it is"
        (is (str/includes? (:brief (workflow/start-run cfg {} {:workflow "docs" :work "the README"}))
                           "This is the run's last stage: nothing is handed on.")))
      (testing "a run left running by this session is stopped at the next start; another live one's is left"
        (workflow/start-run (assoc cfg :session-id "s-1") {} {:workflow "docs" :work "again"})
        (is (= :running (:status (workflow/read-run dir 1))))
        (is (= :stopped (:status (workflow/read-run dir 2))))
        (is (str/includes? (:stopped (workflow/read-run dir 2)) "ended without its report"))))))

(deftest the-check-says-what-a-stage-hands-on
  (let [{:keys [dir cfg]} (run-setup "check" {:preset :collaborator :issues [{:tracker :beads}]})
        _ (workflow/save-workflow cfg {:permission-fn (fn [_] {:allowed true})}
                                  {:id "fix" :links [{:from :implement :to :review
                                                      :gives [{:kind :file :paths ["src/**"]} {:kind :branch} {:kind :note}]}]})
        _ (git! dir "add" "-A") _ (git! dir "commit" "-qm" "the new link")
        {:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "x"})
        before (:text (workflow/check-stage cfg {:run run :answer ""}))]
    (is (str/includes? before "Stage implement (implement) of run #1, turn 1 of 3."))
    (is (str/includes? before "Hands to stage review: files src/** — not ready (no file matching src/** changed in this stage); the branch's commits — not ready (no commit in this stage); a note: the stage's answer — not ready (the stage gave no answer)"))
    (is (str/includes? before "Expected: the profile has an agent commit its own work"))
    (.mkdirs (io/file dir "src"))
    (spit (io/file dir "src" "p.clj") "(ns p)\n")
    (git! dir "add" "-A") (git! dir "commit" "-qm" "the parser")
    (let [after (:text (workflow/check-stage cfg {:run run :answer "Done."}))]
      (is (str/includes? after "files src/** — ready (changed in this stage: src/p.clj)"))
      (is (str/includes? after "the branch's commits — ready (1 commit(s) in this stage)"))
      (is (str/includes? after "a note: the stage's answer — ready"))
      (is (true? (get-in (workflow/read-run dir run) [:stages 0 :gives 0 :ready])) "kept with the stage"))))

(defn- ask-loop
  "The workflow loop on the mock model: route answers `route`, the judge
  `judge` (a fn of the messages), a stage's turn `answer` (a fn of its
  brief); every stage brief kept in `briefs`. `opts`: `:leader`, the run's
  leader's answer to the judge's ask (a fn of the messages, byj-xxsu),
  `:on-event`, and `:person-requests`, what agent$workflow is handed of its
  person's words (byj-ed7k)."
  [cfg route judge answer briefs & [{:keys [leader on-event person-requests]}]]
  (agent/ask "Run the fix workflow on t-2."
             (cond-> {:lm {:provider :mock :format :mock
                           :responses (fn [messages]
                                        (let [sys (str (:content (first messages)))
                                              user (str (:content (second messages)))]
                                          (cond
                                            (str/includes? sys "A person asked /workflow for something")
                                            (json/write-str (merge {:reasoning "r" :intent "manage" :workflow "" :work ""} route))
                                            (str/includes? sys "You judge a run of a workflow")
                                            (json/write-str (merge {:reasoning "r" :question ""} (judge messages)))
                                            (str/includes? sys "You lead a run of a workflow for a person")
                                            (json/write-str (merge {:answer "" :reason ""} (leader messages)))
                                            :else (do (swap! briefs conj user)
                                                      (json/write-str {:reasoning "r" :tool-calls [] :answer (answer user)})))))}
                      :tree (agent/load-tree "brainyard/loops/workflow.edn")
                      :config (assoc cfg :workflow-tools? true)}
               on-event (assoc :on-event on-event)
               person-requests (assoc :person-requests person-requests))))

(deftest a-workflow-that-did-not-read-is-not-called-missing
  ;; byj-1v78.98: a deps.edn with a bracket missing said "/workflow adds one"
  (let [{:keys [dir cfg]} (run-setup "unread" {:preset :collaborator})
        _ (spit (io/file dir ".brainyard" "deps.edn") "{:schema-version 1 :workflows {:fix {")
        stopped (:stopped (workflow/start-run cfg {} {:workflow "fix" :work "x"}))]
    (doseq [t [stopped (:text (workflow/show-workflow cfg {:id "fix"})) (:text (workflow/remove-workflow cfg {} {:id "fix"}))]]
      (is (str/includes? t "No workflow fix in .brainyard/deps.edn — the file has problems") t)
      (is (str/includes? t "unreadable EDN") t)
      (is (not (str/includes? t "adds one")) t))))

(deftest a-run-whose-process-is-gone-is-not-shown-running
  ;; byj-1v78.99
  (let [{:keys [dir cfg]} (run-setup "cut-off" {:preset :collaborator})
        line (fn [pid] (#'workflow/write-run! dir {:n 1 :workflow :fix :status :running :work "w" :pid pid :stages [] :log []})
               (:text (workflow/list-runs cfg {})))]
    (is (= "#1 fix — cut off (its session is over; /workflow resume 1 goes on with it) — w" (line 999999)))
    (is (= "#1 fix — running — w" (line (parse-long (str (persist/own-pid))))))))

(deftest a-run-works-each-stage-and-hands-on
  (let [{:keys [bin dir cfg]} (run-setup "loop" {:preset :collaborator :issues [{:tracker :beads}]})
        briefs (atom [])
        r (ask-loop cfg {:intent "run" :workflow "fix" :work "t-2 keep it small"}
                    (fn [_] {:status "done" :summary "did its part"})
                    (fn [b] (if (str/includes? b "stage implement now") "Implemented the parser; tests pass. Review the parser." "Reviewed: it passes."))
                    briefs)
        kept (workflow/read-run dir 1)]
    (is (= 2 (count @briefs)) "a turn a stage")
    (is (str/includes? (first @briefs) "Run #1 of workflow fix (Fix): Bead t-2: the parser\n\nwhat it asks\n\nkeep it small"))
    (is (str/includes? (second @briefs) "Handed to you from stage implement (implement): a note: the stage's answer. It ended saying:\n\nImplemented the parser; tests pass. Review the parser."))
    (is (str/includes? (second @briefs) "This is the run's last stage"))
    (is (some #(= "update t-2 --claim" %) (bd-calls bin)) "the bead is claimed")
    (is (some #(str/starts-with? % "close t-2 --reason /workflow run #1 of fix: did its part") (bd-calls bin)) "and closed, as collaborator allows")
    (is (str/includes? (:answer r) "/workflow run #1 — fix (Fix): t-2 keep it small\n✓ implement — did its part\n✓ review — did its part\n✓ t-2 closed\n\nEnded: Every stage is done."))
    (is (= :done (:status kept)))
    (is (= [:done :done] (map :status (:stages kept))))
    (is (true? (:goal-achieved r)) "a finished run's turn says so (byj-zgjx.4)")
    (testing "the run is listed, and the person's verdict kept with it"
      (is (str/includes? (:text (workflow/list-runs cfg {})) "#1 fix — done — t-2 keep it small"))
      (is (= "Kept with run #1: pass — fine." (:text (workflow/record-verdict cfg {:run "1" :verdict "pass" :note "fine"}))))
      (is (str/includes? (:text (workflow/list-workflows cfg {})) "last run #1 fix — done, pass — t-2 keep it small"))
      (is (= "A verdict is pass, changes or fail." (:text (workflow/record-verdict cfg {:run 1 :verdict "meh"})))))))

(deftest what-a-stage-said-is-handed-on-whole
  ;; byj-3jhe: an answer was kept at its first 4000 characters, and its end,
  ;; where a stage says what the next one should do, was lost
  (let [{:keys [dir cfg]} (run-setup "whole-answer" {:preset :collaborator :issues [{:tracker :beads}]})
        said (str "Found the cause.\n\n" (apply str (repeat 1200 "evidence, ")) "\n\nThe next stage: raise the limit.")
        briefs (atom [])
        judged (atom 0)]
    (ask-loop cfg {:intent "run" :workflow "fix" :work "make it fast"}
              (fn [_] (if (= 1 (swap! judged inc)) {:status "retry" :summary "not yet"} {:status "done" :summary "ok"}))
              (fn [_] said) briefs)
    (is (= 3 (count @briefs)) "implement twice, then review")
    (is (str/includes? (str (second @briefs)) said) "the stage going again is told all it said")
    (is (str/includes? (str (get @briefs 2)) said) "and the next stage is handed all of it")
    (is (= [said said] (map :answer (:stages (workflow/read-run dir 1)))) "kept whole with the run")))

(deftest an-issue-id-closed-by-punctuation-is-the-issue
  ;; workflow/route writes the work as `ID: the rest`: `t-2:` is bead t-2,
  ;; its description told to every stage (byj-kh8n.1)
  (let [{:keys [bin dir cfg]} (run-setup "punct" {:preset :collaborator :issues [{:tracker :beads}]})
        briefs (atom [])]
    (ask-loop cfg {:intent "run" :workflow "docs" :work "t-2: the parser, as its brief says"}
              (fn [_] {:status "done" :summary "did its part"})
              (fn [_] "Wrote it.")
              briefs)
    (is (str/includes? (first @briefs) "Run #1 of workflow docs (Docs): Bead t-2: the parser\n\nwhat it asks\n\nthe parser, as its brief says"))
    (is (= "t-2" (:item (workflow/read-run dir 1))))
    (is (some #(= "update t-2 --claim" %) (bd-calls bin)) "the bead is claimed")))

(def ^:private done-when
  "A description with done checks, as JSON escapes it: a line of fake-bd's bead."
  "what it asks\\n\\n## Done when\\n- D1: `sh x.sh` prints 1\\n- D2: the README\\n  says y\\n\\n## Open\\nNothing.")

(deftest done-checks-are-read-from-an-issues-description
  (is (= [{:id "D1" :text "`sh x.sh` prints 1"} {:id "D2" :text "the README says y"}]
         (workflow/done-checks "what it asks\n\n## Done when\n- D1: `sh x.sh` prints 1\n- D2: the README\n  says y\n\n## Open\nNothing.")))
  (is (= [{:id "D1" :text "one"}] (workflow/done-checks "Done when:\n* **D1** — one\n")))
  (is (= [] (workflow/done-checks "what it asks")))
  (let [w (workflow/words)
        cs (workflow/checks-said w [{:id "D1" :text "a"} {:id "D2" :text "b"} {:id "D3" :text "c"}]
                                 "D1: met — printed 1\n- **D2**: not met — printed 2\nAgain: fix it")]
    (is (= [true false false] (map :met cs)))
    (is (= ["printed 1" "printed 2" "the check's turn did not say"] (map :evidence cs)))
    (is (= "`sh x.sh` printed 1" (:evidence (first (workflow/checks-said w [{:id "D1"}] "D1: met — `sh x.sh` printed 1"))))
        "evidence keeps the backtick it starts with")))

(deftest a-run-is-held-to-its-issues-done-checks
  ;; a stage's word that it checked is not a check: after the last stage, a
  ;; turn runs the issue's done checks where the work is (byj-kh8n.2)
  (let [{:keys [bin dir cfg]} (run-setup "checks" {:preset :collaborator :issues [{:tracker :beads}]})
        _ (spit (io/file bin "b" "t-3") (str "open\ntask\nthe greeting\n" done-when "\n"))
        briefs (atom [])
        r (ask-loop cfg {:intent "run" :workflow "docs" :work "t-3"}
                    (fn [_] {:status "done" :summary "wrote it"})
                    (fn [b] (if (str/includes? b "done checks") "D1: met — printed 1\nD2: not met — the README says z\nRun again: write y." "Wrote it; checked it."))
                    briefs)
        kept (workflow/read-run dir 1)]
    (is (= 2 (count @briefs)) "the stage, then the checks")
    (is (str/includes? (second @briefs) (str "in " dir ", where the run's work is")))
    (is (str/includes? (second @briefs) "D1: `sh x.sh` prints 1\nD2: the README says y"))
    (is (= :stopped (:status kept)))
    (is (= "Done checks not met: D2. /workflow again 1, told what to change, runs it again." (:stopped kept)))
    (is (= [{:id "D1" :text "`sh x.sh` prints 1" :met true :evidence "printed 1"}
            {:id "D2" :text "the README says y" :met false :evidence "the README says z"}]
           (:checks kept)))
    (is (not (some #(str/starts-with? % "close t-3") (bd-calls bin))) "the bead is left open")
    (is (some #(str/starts-with? % "unclaim t-3") (bd-calls bin)) "and its claim released")
    (is (str/includes? (:answer r) "✓ D1 — printed 1\n✗ D2 — the README says z"))
    (testing "every check met: the run is done and its bead closed"
      (spit (io/file bin "b" "t-3") (str "open\ntask\nthe greeting\n" done-when "\n"))
      (ask-loop cfg {:intent "run" :workflow "docs" :work "t-3"}
                (fn [_] {:status "done" :summary "wrote it"})
                (fn [b] (if (str/includes? b "done checks") "D1: met — printed 1\nD2: met — it says y" "Wrote it."))
                (atom []))
      (let [kept (workflow/read-run dir 2)]
        (is (= :done (:status kept)))
        (is (= [true true] (map :met (:checks kept))))
        (is (some #(str/starts-with? % "close t-3") (bd-calls bin)))))
    (testing "an issue with no done checks ends as before"
      (ask-loop cfg {:intent "run" :workflow "docs" :work "t-2"}
                (fn [_] {:status "done" :summary "wrote it"}) (fn [_] "Wrote it.") briefs)
      (is (nil? (:checks (workflow/read-run dir 3))))
      (is (= :done (:status (workflow/read-run dir 3)))))))

(deftest a-run-is-prepared-with-the-person-and-reviewed
  ;; /workflow prepare keeps a run's brief as an issue, settled or asked;
  ;; /workflow review N judges an ended run against it (byj-kh8n.3)
  (let [{:keys [bin dir cfg]} (run-setup "prep" {:preset :collaborator :issues [{:tracker :beads}]})
        briefs (atom [])
        r (ask-loop cfg {:intent "prepare" :workflow "fix" :work "make the parser fast"}
                    (fn [_] {:status "done" :summary "-"})
                    (fn [_] "Kept as t-9. Open: 1. How fast? I recommend 2x.")
                    briefs)]
    (is (= 1 (count @briefs)) "one turn, no run")
    (is (empty? (workflow/runs dir)))
    (is (str/includes? (first @briefs) "/workflow prepare: settle with the person what a run of workflow fix must know"))
    (is (str/includes? (first @briefs) "The work: make the parser fast"))
    (is (str/includes? (first @briefs) "This project's goal: A parser that parses."))
    (is (str/includes? (first @briefs) "bd create --type task --labels run-brief --title \"fix: the work in a line\" --body-file FILE,"))
    (is (str/includes? (first @briefs) "## Work\nWorkflow: fix\n"))
    (is (str/includes? (first @briefs) "## Stage: <stage> (<role>)"))
    (is (= "Kept as t-9. Open: 1. How fast? I recommend 2x." (:answer r)) "the turn's answer, its questions as it put them")
    (testing "the person's answers go into a brief kept before"
      (spit (io/file bin "b" "t-4") "open\ntask\ndocs: the README\n## Work\\nWorkflow: docs\\nthe README\\n\\n## Done when\\n- D1: it says y\\n\\n## Stage: write (design)\\n- Decides: <?>\\n\\n## Open\\n1. Which tone?\n")
      (reset! briefs [])
      (ask-loop cfg {:intent "prepare" :workflow "" :work "t-4 1: plain"}
                (fn [_] {:status "done" :summary "-"}) (fn [_] "Ready.") briefs)
      (is (str/includes? (first @briefs) "run of workflow docs must know"))
      (is (str/includes? (first @briefs) "The work is run brief t-4, kept before"))
      (is (str/includes? (first @briefs) "bd update t-4 --body-file FILE"))
      (is (str/includes? (first @briefs) "## Open\n1. Which tone?")))
    (testing "an ended run reviewed against its brief, changing nothing"
      (ask-loop cfg {:intent "run" :workflow "docs" :work "t-2"}
                (fn [_] {:status "done" :summary "wrote it"}) (fn [_] "Wrote it.") (atom []))
      (reset! briefs [])
      (let [r (ask-loop cfg {:intent "review" :of "1"}
                        (fn [_] {:status "done" :summary "-"}) (fn [_] "D1 met. I recommend pass.") briefs)]
        (is (str/includes? (first @briefs) "/workflow review 1: review run #1 of workflow docs"))
        (is (str/includes? (first @briefs) "status: done — Every stage is done."))
        (is (str/includes? (first @briefs) "brief: t-2"))
        (is (str/includes? (first @briefs) "done checks: not run"))
        (is (str/includes? (first @briefs) "Change nothing: no file, no issue, no verdict."))
        (is (= "D1 met. I recommend pass." (:answer r)))
        (is (nil? (:verdict (workflow/read-run dir 1))))))
    (testing "what cannot be prepared or reviewed says why, and no turn is asked"
      (reset! briefs [])
      (is (= "/workflow: No run 9." (:answer (ask-loop cfg {:intent "review" :of "9"} (fn [_] {}) (fn [_] "x") briefs))))
      (let [{cfg2 :cfg} (run-setup "prep-nt" {:preset :collaborator})]
        (is (str/includes? (:answer (ask-loop cfg2 {:intent "prepare" :workflow "fix" :work "x"} (fn [_] {}) (fn [_] "x") briefs))
                           "the profile's :issues names no tracker")))
      (is (empty? @briefs)))))

(defn- with-models
  "`dir`'s deps.edn with role `:implement` asking model mock/coder at :high,
  stage `:review` mock/reviewer, and master `:ci` mock/judge (byj-1wp1)."
  [dir]
  (spit (deps/spec-file dir)
        (pr-str (-> run-spec
                    (assoc-in [:roles :implement :lm] "mock/coder")
                    (assoc-in [:roles :implement :effort] :high)
                    (assoc-in [:workflows :fix :stages :review :lm] "mock/reviewer")
                    (assoc-in [:roles :ci :lm] "mock/judge")))))

(deftest each-stage-and-the-masters-judgement-run-on-the-model-their-role-asks
  ;; byj-1wp1: a stage worked in this turn runs its scope on its role's model,
  ;; its stage's own over it, and the master judges on its role's; the rest of
  ;; the turn on the session's
  (let [{:keys [dir cfg]} (run-setup "loop-models" {:preset :collaborator :issues [{:tracker :beads}]})
        _ (with-models dir)
        calls (atom [])
        chat llm/chat]
    (with-redefs [llm/chat (fn [lm messages & more]
                             (let [sys (str (:content (first messages)))]
                               (swap! calls conj [(cond (str/includes? sys "A person asked /workflow") :route
                                                        (str/includes? sys "You judge a run") :judge
                                                        :else :turn)
                                                  ;; the mock takes no level: said dropped
                                                  (:model lm) (or (:effort lm) (get-in lm [:ignored-params :effort]))]))
                             (apply chat lm messages more))]
      (ask-loop cfg {:intent "run" :workflow "fix" :work "x"} (fn [_] {:status "done" :summary "ok"}) (fn [_] "Done.") (atom [])))
    (is (= [[:route nil nil] [:turn "coder" :high] [:judge "judge" nil] [:turn "reviewer" nil] [:judge "judge" nil]]
           (mapv (fn [[k m e]] [k m (when (not= :judge k) e)]) @calls))
        "implement on its role's, review on its stage's, each judgement on the master's")
    (is (= [{:lm "mock/coder" :effort :high} {:lm "mock/reviewer"}]
           (mapv #(select-keys % [:lm :effort]) (:stages (workflow/read-run dir 1))))
        "the run keeps what each stage asked")))

(defn- owned
  "A task registry in which the headless task a run started for its stage
  session, `t-stage`, still runs: that session is the run's (byj-ilrq)."
  []
  (doto (tasks/registry) (swap! assoc "t-stage" {:id "t-stage" :status :running})))

(deftest a-stage-worked-elsewhere-is-asked-on-its-roles-model
  ;; byj-1wp1: its session started on it, and each ask naming it, as one
  ;; session works every stage keyed alike
  (let [{:keys [dir cfg]} (run-setup "delegate-models" {:preset :collaborator :issues [{:tracker :beads}]})
        _ (with-models dir)
        {:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "x"})
        _ (#'workflow/write-run! dir (assoc (workflow/read-run dir run) :sessions {:here {:session-id "1790000000800-wfstage3" :task-id "t-stage"}}))
        asked (atom nil)]
    (with-redefs [channel/find-session (fn [_ sid & _] {:session-id sid})
                  channel/ask-session (fn [_ _ args] (reset! asked args) {:status :ok :answer "fixed"})]
      (workflow/delegate-stage cfg {:task-registry (owned) :lm {:provider :mock :format :mock :model "lead"}} {:run run :brief "fix it"})
      (is (= {:lm "mock/coder" :effort "high"} (select-keys @asked [:lm :effort])))
      (#'workflow/write-run! dir (let [r (workflow/read-run dir run)]
                                  (-> r (assoc :at 1) (assoc-in [:stages 1 :place] (get-in r [:stages 0 :place])))))
      (workflow/delegate-stage cfg {:task-registry (owned) :lm {:provider :mock :format :mock :model "lead"}} {:run run :brief "review it"})
      (is (= {:lm "mock/reviewer" :effort nil} (select-keys @asked [:lm :effort])) "review's role asks no level")))
  (testing "a stage that names none is asked on the leader's, not the last stage's"
    (let [{:keys [dir cfg]} (run-setup "delegate-models-none" {:preset :collaborator :issues [{:tracker :beads}]})
          {:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "x"})
          _ (#'workflow/write-run! dir (assoc (workflow/read-run dir run) :sessions {:here {:session-id "1790000000801-wfstage4" :task-id "t-stage"}}))
          asked (atom nil)]
      (with-redefs [channel/find-session (fn [_ sid & _] {:session-id sid})
                    channel/ask-session (fn [_ _ args] (reset! asked args) {:status :ok :answer "fixed"})]
        (workflow/delegate-stage cfg {:task-registry (owned) :lm {:provider :mock :format :mock :model "lead"}} {:run run :brief "fix it"})
        (is (= {:lm "mock/lead" :effort nil} (select-keys @asked [:lm :effort])))))))

(deftest a-run-command-says-what-the-next-turn-asks
  (let [{:keys [dir cfg]} (run-setup "asks-out" {:preset :collaborator :issues [{:tracker :beads}]})
        _ (with-models dir)
        start (some #(when (= "workflow$start" (:name %)) %) (workflow/commands cfg))
        r ((:fn start) {:workflow "fix" :work "x"} {})]
    (is (= {:lm "mock/coder" :effort "high" :master-lm "mock/judge" :master-effort ""}
           (select-keys r [:lm :effort :master-lm :master-effort])))
    (is (= {:lm "" :effort "" :master-lm "" :master-effort ""}
           (select-keys ((:fn start) {:workflow "nope" :work "x"} {}) [:lm :effort :master-lm :master-effort]))
        "an answer that stops asks nothing")))

(deftest a-stage-goes-again-until-its-turns-are-spent
  (let [{:keys [bin dir cfg]} (run-setup "loop-retry" {:preset :collaborator :issues [{:tracker :beads}]})
        briefs (atom [])
        r (ask-loop cfg {:intent "run" :workflow "fix" :work "t-2"}
                    (fn [_] {:status "retry" :summary "tests still fail"})
                    (fn [_] (str "Turn " (count @briefs) " got to step " (count @briefs) "."))
                    briefs)]
    (is (= 3 (count @briefs)) "three turns on implement, none on review")
    (is (str/includes? (second @briefs) "Stage implement of run #1 is not finished: tests still fail\n\nThis is turn 2 of the 3 a stage gets. The last turn ended saying:\n\nTurn 1 got to step 1."))
    (is (str/includes? (second @briefs) "The stage, as it was given:\n\nRun #1 of workflow fix"))
    (is (str/includes? (:answer r) "↻ implement — tests still fail\n↻ implement — tests still fail\n↻ implement — tests still fail\n↺ t-2 released: the run did not finish it"))
    (is (str/includes? (:answer r) "Ended: Stage implement was not finished in 3 turns: tests still fail"))
    (is (some #(= "unclaim t-2" %) (bd-calls bin)))
    (is (= :stopped (:status (workflow/read-run dir 1))))))

(defn- with-check
  "Run-setup's project, its fix workflow's implement stage held to `cmd`."
  [{:keys [dir] :as setup} cmd]
  (spit (deps/spec-file dir) (pr-str (assoc-in run-spec [:workflows :fix :stages :implement :check] cmd)))
  setup)

(deftest a-stage-whose-check-fails-goes-again-until-it-passes
  (let [{:keys [dir cfg]} (with-check (run-setup "loop-check" {:preset :collaborator :issues [{:tracker :beads}]})
                                      "echo checking; test -f ok || { echo ok is missing; exit 3; }")
        briefs (atom [])
        r (ask-loop cfg {:intent "run" :workflow "fix" :work "t-2"}
                    ;; the master calls every turn done: the check holds the stage
                    (fn [_] {:status "done" :summary "did its part"})
                    (fn [b]
                      ;; the second turn of implement makes what the check looks for
                      (when (str/includes? b "Its check") (spit (io/file dir "ok") "yes\n"))
                      "Did it.")
                    briefs)
        kept (workflow/read-run dir 1)]
    (is (= 3 (count @briefs)) "implement twice, its check failing the first time; then review")
    (is (str/includes? (first @briefs) "After your turn `echo checking; test -f ok || { echo ok is missing; exit 3; }` is run where you worked, and must pass") "told of it before its first turn (byj-zgjx.7)")
    (is (not (str/includes? (last @briefs) "After your turn")) "a stage with no check is told of none")
    (is (str/includes? (second @briefs) "Stage implement of run #1 is not finished: its check echo checking; test -f ok || { echo ok is missing; exit 3; } failed (exit 3)"))
    (is (str/includes? (second @briefs) "make it pass. The last lines it printed:\n\nchecking\nok is missing"))
    (is (str/includes? (:answer r) "↻ implement — its check echo checking; test -f ok || { echo ok is missing; exit 3; } failed (exit 3)\n✓ implement — did its part\n✓ review — did its part"))
    (is (= :done (:status kept)))
    (is (= {:exit 0 :attempt 1} (select-keys (get-in kept [:stages 0 :check]) [:exit :attempt])) "kept with the stage, marked with the turn it checked")
    (is (nil? (get-in kept [:stages 1 :check])) "a stage its workflow names no check for runs none")))

(deftest a-stage-whose-check-may-not-run-is-not-done
  (let [{:keys [dir cfg]} (with-check (run-setup "loop-check-refused" {:preset :collaborator :issues [{:tracker :beads}]})
                                      "rm -rf build")
        cfg (assoc cfg :bash-deny-commands ["*rm -rf*"])
        r (ask-loop cfg {:intent "run" :workflow "fix" :work "t-2"}
                    (fn [_] {:status "done" :summary "did its part"})
                    (fn [_] "Did it.")
                    (atom []))
        kept (workflow/read-run dir 1)]
    (is (str/includes? (:answer r) "Ended: Stage implement cannot go on: its check rm -rf build was not run: "))
    (is (= :stopped (:status kept)))
    (is (string? (get-in kept [:stages 0 :check :refused])))
    (is (str/includes? (:text (workflow/check-stage cfg {:run 1})) "Its check `rm -rf build` was not run: ")
        "the check says why")))

(deftest a-stage-whose-role-builds-nothing-is-not-handed-on-for-changing-the-work-tree
  (testing "a role's :builds is a boolean, kept as written"
    (is (= {:roles {:design {:builds false}}} (:value (deps/clean-spec {:roles {:design {:builds false}}}))))
    (is (seq (:problems (deps/clean-spec {:roles {:design {:builds "no"}}})))))
  (let [{:keys [dir cfg]} (run-setup "loop-builds-nothing" {:preset :collaborator :issues [{:tracker :beads}]})
        _ (spit (deps/spec-file dir) (pr-str (assoc-in run-spec [:roles :implement :builds] false)))
        f (io/file dir "scaffold.txt")
        briefs (atom [])
        r (ask-loop cfg {:intent "run" :workflow "fix" :work "t-2"}
                    ;; the master calls every turn done: the work tree holds the stage
                    (fn [_] {:status "done" :summary "did its part"})
                    (fn [b]
                      (cond
                        ;; the second turn puts the tree back
                        (str/includes? b "Your role builds nothing, and your turn") (do (.delete f) "Put it back.")
                        (str/includes? b "stage implement now") (do (spit f "x\n") "Built it anyway.")
                        :else "Reviewed."))
                    briefs)
        kept (workflow/read-run dir 1)]
    (is (= 3 (count @briefs)) "implement twice, its tree changed the first time; then review")
    (is (str/includes? (first @briefs) "Your role builds nothing: leave the work tree as it is") "told so before its first turn (byj-zgjx.7)")
    (is (not (str/includes? (last @briefs) "Your role builds nothing")) "a role that builds is not")
    (is (str/includes? (second @briefs) "Stage implement of run #1 is not finished: stage implement's role builds nothing, yet its turn changed the work tree: scaffold.txt"))
    (is (str/includes? (second @briefs) "Your role builds nothing, and your turn changed the work tree (scaffold.txt)"))
    (is (str/includes? (:answer r) "↻ implement — stage implement's role builds nothing, yet its turn changed the work tree: scaffold.txt\n✓ implement — did its part\n✓ review — did its part"))
    (is (= :done (:status kept)))
    (is (= {:attempt 1 :paths []} (get-in kept [:stages 0 :tree-changed])) "kept with the stage, marked with the turn it checked")
    (is (nil? (get-in kept [:stages 1 :tree])) "a role that builds is not checked")))

(deftest a-role-that-builds-nothing-may-change-the-paths-it-names
  (testing "a role's :may-change is a vector of strings, and needs :builds false"
    (is (= {:roles {:design {:builds false :may-change ["docs"]}}}
           (:value (deps/clean-spec {:roles {:design {:builds false :may-change ["docs"]}}}))))
    (let [{:keys [value problems]} (deps/clean-spec {:roles {:design {:may-change ["docs"]}}})]
      (is (nil? (get-in value [:roles :design :may-change])) "left out without :builds false")
      (is (seq problems) "and said"))
    (is (seq (:problems (deps/clean-spec {:roles {:design {:builds false :may-change "docs"}}})))))
  (testing "a stage that changes only an allowed path is handed on"
    (let [{:keys [dir cfg]} (run-setup "loop-may-change" {:preset :collaborator :issues [{:tracker :beads}]})
          _ (spit (deps/spec-file dir) (pr-str (update-in run-spec [:roles :implement] assoc :builds false :may-change ["docs"])))
          f (io/file dir "docs" "note.md")
          briefs (atom [])
          r (ask-loop cfg {:intent "run" :workflow "fix" :work "t-2"}
                      (fn [_] {:status "done" :summary "did its part"})
                      (fn [b]
                        (if (str/includes? b "stage implement now")
                          (do (.mkdirs (.getParentFile f)) (spit f "x\n") "Wrote the note.")
                          "Reviewed."))
                      briefs)
          kept (workflow/read-run dir 1)]
      (is (= 2 (count @briefs)) "implement once, then review")
      (is (= :done (:status kept)))
      (is (= [] (get-in kept [:stages 0 :tree-changed :paths])))
      (is (not (str/includes? (:answer r) "↻")))))
  (testing "one that changes another path is not"
    (let [{:keys [dir cfg]} (run-setup "loop-may-change-other" {:preset :collaborator :issues [{:tracker :beads}]})
          _ (spit (deps/spec-file dir) (pr-str (update-in run-spec [:roles :implement] assoc :builds false :may-change ["docs"])))
          f (io/file dir "docs" "note.md")
          g (io/file dir "scaffold.txt")
          briefs (atom [])
          r (ask-loop cfg {:intent "run" :workflow "fix" :work "t-2"}
                      (fn [_] {:status "done" :summary "did its part"})
                      (fn [b]
                        (cond
                          (str/includes? b "Your role builds nothing, and your turn") (do (.delete g) "Put it back.")
                          (str/includes? b "stage implement now") (do (.mkdirs (.getParentFile f)) (spit f "x\n") (spit g "x\n") "Wrote both.")
                          :else "Reviewed."))
                      briefs)
          kept (workflow/read-run dir 1)]
      (is (= 3 (count @briefs)) "implement twice, then review")
      (is (str/includes? (second @briefs) "your turn changed the work tree (scaffold.txt)") "the allowed path is not named")
      (is (str/includes? (first @briefs) "Your role builds nothing: you may change docs and nothing else") "told which before its first turn")
      (is (str/includes? (second @briefs) "You may change docs"))
      (is (not (str/includes? (second @briefs) "note.md")))
      (is (= :done (:status kept))))))

(deftest a-stage-that-needs-the-person-ends-the-run-with-the-question
  (let [{:keys [dir cfg]} (run-setup "loop-ask" {:preset :collaborator :issues [{:tracker :beads}]})
        r (ask-loop cfg {:intent "run" :workflow "fix" :work "make it fast"}
                    (fn [_] {:status "ask" :question "May the parser drop Python 2?" :summary "needs a decision"})
                    (fn [_] "Should we drop Python 2?")
                    (atom []))]
    (is (str/includes? (:answer r) "? implement — needs a decision"))
    (is (str/includes? (:answer r) "Ended: Stage implement needs you: May the parser drop Python 2?"))
    (is (false? (:goal-achieved r)) "a run that stopped is not taken for done")
    (is (= "May the parser drop Python 2?" (get-in (workflow/read-run dir 1) [:stages 0 :question])))))

(deftest the-runs-leader-answers-its-masters-ask-in-its-persons-place
  (let [asked-leader (atom [])
        leader (fn [verdict] (fn [messages] (swap! asked-leader conj (str (:content (second messages)))) verdict))
        ;; the master asks after implement's first turn, then is content
        judge (fn [] (let [n (atom 0)]
                       (fn [_] (if (= 1 (swap! n inc))
                                 {:status "ask" :question "May the parser drop Python 2?" :summary "needs a decision"}
                                 {:status "done" :summary "did its part"}))))]
    (testing "answered: the stage goes again on the answer, kept in the run and told as an event"
      (let [{:keys [dir cfg]} (run-setup "loop-answer" {:preset :collaborator :issues [{:tracker :beads}]})
            briefs (atom [])
            events (atom [])
            r (ask-loop (assoc cfg :workflow-leader-answers? true) {:intent "run" :workflow "fix" :work "make it fast"}
                        (judge) (fn [_] "Should we drop Python 2?") briefs
                        {:leader (leader {:verdict "answer" :answer "Drop Python 2: the person asked for a fast parser."
                                          :reason "The request asks for speed and names no old Pythons."})
                         :on-event (fn [e d] (when (= :workflow/answered e) (swap! events conj d)))})
            kept (workflow/read-run dir 1)]
        (is (= 3 (count @briefs)) "implement twice, then review")
        (is (str/includes? (second @briefs) "Stage implement of run #1 put a question to the person, and the run's leader answered it in their place.\n\nThe question: May the parser drop Python 2?\n\nThe answer: Drop Python 2: the person asked for a fast parser."))
        (is (str/includes? (second @briefs) "This is turn 2 of the 3 a stage gets. The last turn ended saying:\n\nShould we drop Python 2?"))
        (is (str/includes? (second @briefs) "The stage, as it was given:\n\nRun #1 of workflow fix"))
        (is (str/includes? (:answer r) "↪ implement — the leader answered May the parser drop Python 2? → Drop Python 2: the person asked for a fast parser."))
        (is (str/includes? (:answer r) "Ended: Every stage is done."))
        (is (= :done (:status kept)))
        (is (= [{:question "May the parser drop Python 2?" :answer "Drop Python 2: the person asked for a fast parser."
                 :reason "The request asks for speed and names no old Pythons." :attempt 1}]
               (map #(dissoc % :at) (get-in kept [:stages 0 :answered]))))
        (is (= [{:run 1 :stage "implement" :question "May the parser drop Python 2?"
                 :answer "Drop Python 2: the person asked for a fast parser." :reason "The request asks for speed and names no old Pythons."}]
               @events))
        (testing "the leader is shown its person's request, the brief, what the stage said and what the profile holds"
          (let [shown (first @asked-leader)]
            (is (str/includes? shown "Run the fix workflow on t-2."))
            (is (str/includes? shown "Run #1 of workflow fix"))
            (is (str/includes? shown "Should we drop Python 2?"))
            (is (str/includes? shown "anything that changes the goal, the scope") "every preset holds the scope for the person")
            (is (not (str/includes? shown "committing a bead's work")) "collaborator lets the agent commit")))))
    (testing "a run inside agent$workflow: the leader is shown its person's words it was handed, not the task the session's model wrote (byj-ed7k)"
      (reset! asked-leader [])
      (let [{:keys [cfg]} (run-setup "loop-answer-handed" {:preset :collaborator :issues [{:tracker :beads}]})
            r (ask-loop (assoc cfg :workflow-leader-answers? true) {:intent "run" :workflow "fix" :work "make it fast"}
                        (judge) (fn [_] "Should we drop Python 2?") (atom [])
                        {:leader (fn [messages]
                                   (let [shown (str (:content (second messages)))]
                                     (swap! asked-leader conj shown)
                                     (if (str/includes? shown "Python 2 can go")
                                       {:verdict "answer" :answer "Drop Python 2." :reason "The person said earlier that Python 2 can go."}
                                       {:verdict "ask" :reason "Nothing the person said settles it."})))
                         :person-requests {:now "/workflow run fix on t-2"
                                           :earlier ["For the parser, Python 2 can go; speed is what matters."]}})
            shown (first @asked-leader)]
        (is (str/includes? shown "This request: /workflow run fix on t-2"))
        (is (str/includes? shown "1. For the parser, Python 2 can go; speed is what matters."))
        (is (not (str/includes? shown "Run the fix workflow on t-2.")) "the task the session's model wrote is not the person's")
        (is (str/includes? (:answer r) "↪ implement — the leader answered May the parser drop Python 2? → Drop Python 2."))
        (is (str/includes? (:answer r) "Ended: Every stage is done."))))
    (testing "left to the person: the run ends with the question, as before, saying why"
      (reset! asked-leader [])
      (let [{:keys [dir cfg]} (run-setup "loop-answer-left" {:preset :collaborator :issues [{:tracker :beads}]})
            r (ask-loop (assoc cfg :workflow-leader-answers? true) {:intent "run" :workflow "fix" :work "make it fast"}
                        (judge) (fn [_] "Should we drop Python 2?") (atom [])
                        {:leader (leader {:verdict "ask" :reason "Dropping a Python changes who the parser serves: the scope."})})]
        (is (= 1 (count @asked-leader)))
        (is (str/includes? (:answer r) "? implement — needs a decision\n? implement — the leader left it to the person: Dropping a Python changes who the parser serves: the scope."))
        (is (str/includes? (:answer r) "Ended: Stage implement needs you: May the parser drop Python 2?"))
        (is (nil? (get-in (workflow/read-run dir 1) [:stages 0 :answered])))))
    (testing "an answer is never asked for once the stage's turns are spent, nor where the key is off"
      (reset! asked-leader [])
      (let [{:keys [cfg]} (run-setup "loop-answer-spent" {:preset :collaborator :issues [{:tracker :beads}]})
            r (ask-loop (assoc cfg :workflow-leader-answers? true :workflow-stage-attempts 1) {:intent "run" :workflow "fix" :work "x"}
                        (judge) (fn [_] "?") (atom []) {:leader (leader {:verdict "answer" :answer "yes"})})]
        (is (empty? @asked-leader))
        (is (str/includes? (:answer r) "Ended: Stage implement needs you")))
      (let [{:keys [cfg]} (run-setup "loop-answer-off" {:preset :collaborator :issues [{:tracker :beads}]})
            r (ask-loop cfg {:intent "run" :workflow "fix" :work "x"}
                        (judge) (fn [_] "?") (atom []) {:leader (leader {:verdict "answer" :answer "yes"})})]
        (is (empty? @asked-leader))
        (is (str/includes? (:answer r) "Ended: Stage implement needs you"))))
    (testing "a verdict it cannot give, or a leader with no model, leaves it to the person"
      (let [{:keys [dir cfg]} (run-setup "loop-answer-bad" {:preset :collaborator :issues [{:tracker :beads}]})
            r (ask-loop (assoc cfg :workflow-leader-answers? true) {:intent "run" :workflow "fix" :work "x"}
                        (judge) (fn [_] "?") (atom []) {:leader (leader {:verdict "maybe" :answer "yes"})})]
        (is (str/includes? (:answer r) "Ended: Stage implement needs you"))
        (is (nil? (get-in (workflow/read-run dir 1) [:stages 0 :answered]))))
      (let [{:keys [dir cfg]} (run-setup "loop-answer-nolm" {:preset :collaborator :issues [{:tracker :beads}]})
            {:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "x"})
            out (workflow/settle-stage (assoc cfg :workflow-leader-answers? true
                                              :brainyard.workflow/answer-ask (agent/leader-answer cfg))
                                       {} {:run run :status "ask" :question "Q?" :summary "s" :answer "a"})]
        (is (true? (:stop out)))
        (is (= "Stage implement needs you: Q?" (:stopped out)))
        (is (= :stopped (:status (workflow/read-run dir run))))))))

(deftest any-other-request-is-a-turn-over-the-workflow-commands
  (let [{:keys [dir cfg]} (run-setup "loop-manage" {:preset :collaborator})
        briefs (atom [])
        r (ask-loop cfg {:intent "manage"} (fn [_] {}) (fn [_] "There are three workflows.") briefs)]
    (is (= 1 (count @briefs)) "one turn")
    (is (str/starts-with? (first @briefs) "question: Run the fix workflow on t-2.\n") "asked the request, as asked")
    (is (= "There are three workflows." (:answer r)))
    (is (empty? (workflow/runs dir)))))

(deftest the-profiles-limits-end-a-run
  (let [{:keys [dir cfg]} (run-setup "limits" {:preset :collaborator :stop {:usd 1 :failures 2}})]
    (testing "spend: a stage's turn is counted as the run's, and the limit stops it before the next stage"
      (let [{:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "x"})
            r (workflow/settle-stage cfg {} {:run run :status "done" :summary "s" :answer "a"
                                             :usage {:cost 0.6} :stage-usage {:cost 0.5 :llm-calls 2}})]
        (is (true? (:stop r)))
        (is (= "$1 spent: the profile's limit." (:stopped r)))
        (is (= 0.5 (:usage-cost-usd r)) "said as the tool's spend")
        (is (= {:llm-calls 2} (:usage-counts r)) "with its calls (byj-1v78.54)")
        (is (= [:done :pending] (map :status (:stages (workflow/read-run dir run)))))))
    (testing "failures in a row"
      (let [{:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "y"})
            r1 (workflow/settle-stage cfg {} {:run run :status "retry" :summary "not yet"})
            r2 (workflow/settle-stage cfg {} {:run run :status "retry" :summary "not yet"})]
        (is (false? (:stop r1)))
        (is (= "2 turns in a row did not finish a stage: the profile's limit." (:stopped r2)))))))

;; --- where a stage works (byj-edw.3) ------------------------------------------------

(deftest a-stage-works-where-its-role-says-and-is-bound-to-it
  (let [{:keys [dir cfg]} (run-setup "places" {:preset :collaborator :issues [{:tracker :beads}]})
        cfg (assoc cfg :session-id "1790000000300-wfhere01")
        yes {:permission-fn (fn [_] {:allowed true})}]
    (workflow/save-workflow cfg yes {:id "fix" :roles {:review {:session :own :worktree true}}})
    (let [{:keys [run elsewhere]} (workflow/start-run cfg {} {:workflow "fix" :work "x"})]
      (is (false? elsewhere) "implement is :upstream, and the run is not in a worktree: this turn")
      (is (= {:key :here} (get-in (workflow/read-run dir run) [:stages 0 :place])))
      (is (= {:implement ["1790000000300-wfhere01"]} (:bindings (:value (deps/read-local dir))))
          "bound to its role, as byj deps reads it")
      (let [r (workflow/settle-stage cfg {} {:run run :status "done" :summary "s" :answer "a"})
            place (get-in (workflow/read-run dir run) [:stages 1 :place])]
        (is (true? (:elsewhere r)) "review's role is :own")
        (is (= :review (:key place)))
        (is (= "workflow/fix-1-review" (:branch place)) "in a worktree of its own, made when its turn begins")
        (is (= dir (:from place)) "branched from where implement worked")))
    (testing "a run in a worktree works there, every stage in its session"
      (let [{:keys [run elsewhere stopped]} (workflow/start-run cfg {} {:workflow "docs" :work "y" :worktree "yes"})
            place (get-in (workflow/read-run dir run) [:stages 0 :place])]
        (is (true? elsewhere) stopped)
        (is (= :root (:key place)))
        (is (.isDirectory (io/file (:dir place))))
        (is (str/includes? (:out (fx/sh {:dir dir :out :string} "git" "branch" "--list" "workflow/*")) (str "workflow/docs-" run)))))))

(deftest a-stage-is-told-what-is-handed-to-it-outside-its-work-tree
  ;; byj-zgjx.1: two stages in worktrees of their own hand to a third, which
  ;; works where the last of them did, so the other's branch is not there
  (let [{:keys [dir cfg]} (run-setup "fan-in" {:preset :autopilot :issues [{:tracker :beads}]})
        cfg (assoc cfg :session-id "1790000000310-wffanin1")
        commit! (fn [d f] (spit (io/file d f) "x\n") (git! d "add" "-A") (git! d "commit" "-qm" f))
        settle (fn [] (workflow/settle-stage cfg {} {:run 1 :status "done" :summary "s" :answer "a"}))
        ;; what workflow$delegate does first for a stage in a new worktree
        work (fn [f]
               (let [run (workflow/read-run dir 1)
                     {:keys [place head]} (nth (:stages run) (:at run))
                     d (:dir (worktree/add! dir (io/file (workflow/runs-dir dir) "1" (name (:key place))) (:branch place) head))]
                 (commit! d f)
                 (#'workflow/write-run! dir (assoc-in run [:stages (:at run) :place :dir] d))
                 d))]
    (spit (deps/spec-file dir)
          (pr-str {:schema-version 1
                   :roles {:plan {} :join {}
                           :code {:session :own :worktree true} :docs {:session :own :worktree true}}
                   :workflows {:feature {:stages {:plan {} :code {} :docs {} :join {}}
                                         :links [{:from :plan :to :code :gives [{:kind :note}]}
                                                 {:from :plan :to :docs :gives [{:kind :note}]}
                                                 {:from :code :to :join :gives [{:kind :branch}]}
                                                 {:from :docs :to :join :gives [{:kind :branch}]}]}}}))
    (git! dir "add" "-A")
    (git! dir "commit" "-qm" "spec")
    (let [{:keys [brief]} (workflow/start-run cfg {} {:workflow "feature" :work "x"})]
      (is (str/includes? brief "What is expected when your turn ends: the profile has an agent commit its own work") "told what it is held to"))
    (spit (io/file dir "plan.md") "left uncommitted\n")
    (testing "files left uncommitted where the stage before worked are not in a new worktree"
      (let [{:keys [brief]} (settle)]
        (is (str/includes? brief (str "Uncommitted where stage plan worked, so not in your work tree: plan.md, in " dir)))
        (is (not (str/includes? brief "The work of stage plan is not in your work tree")) "its commits are")))
    (work "code.txt")
    (settle)
    (work "docs.txt")
    (let [{:keys [brief]} (settle)
          run (workflow/read-run dir 1)
          at (get-in run [:stages 3 :place :dir])
          check #(:text (workflow/check-stage cfg {} {:run 1 :answer "a"}))]
      (is (= :docs (get-in run [:stages 3 :place :key])) "join works where the last stage handing to it did")
      (testing "the other's branch is named in the brief"
        (is (str/includes? brief "The work of stage code is not in your work tree: its 1 commit(s) are on branch workflow/feature-1-code"))
        (is (not (str/includes? brief "The work of stage docs is not"))))
      (testing "and said by the check until the stage has it"
        (is (str/includes? (check) "Not in its work tree: 1 commit(s) of stage code, on branch workflow/feature-1-code."))
        (git! at "merge" "-q" "--no-edit" "workflow/feature-1-code")
        (is (.isFile (io/file at "code.txt")))
        (is (not (str/includes? (check) "Not in its work tree"))))
      (testing "the handoff from each is kept for byj deps"
        (#'workflow/note-begun! dir run 3 "s-join")
        (is (= #{:code :docs} (set (keep #(when (= :join (:to %)) (:from %)) (:handed (:value (deps/read-local dir))))))))
      (testing "the report says which worktree is wholly in another (byj-zgjx.5)"
        (let [{:keys [text done]} (do (settle) (workflow/report-run cfg {} {:run 1}))]
          (is (true? done))
          (is (str/includes? text "(workflow/feature-1-code) — all of it is in workflow/feature-1-docs already"))
          (is (not (str/includes? text "(workflow/feature-1-docs) — all"))))))))

(deftest a-stage-in-a-session-of-its-own-is-asked-there
  ;; a real `jolt run:byj --serve` on the mock model, as teams-test's members
  (let [{:keys [dir cfg]} (run-setup "delegate" {:preset :collaborator :issues [{:tracker :beads}]})
        cfg (assoc cfg :session-id "1790000000400-wfleader" :ask-timeout-ms 60000 :team-spawn-timeout-ms 90000
                   :workflow-stage-timeout-ms 60000)
        ctx {:config cfg :task-registry (tasks/registry) :lm {:provider :mock}}]
    (try
      (let [{:keys [run elsewhere]} (workflow/start-run cfg ctx {:workflow "docs" :work "the README" :worktree "yes"})
            r (workflow/delegate-stage cfg ctx {:run run :brief "count the files"})
            kept (workflow/read-run dir run)
            sid (get-in kept [:sessions :root :session-id])]
        (is elsewhere)
        (is (str/includes? (:answer r) "count the files") (pr-str r))
        (is (re-matches #"\d{13}-[0-9a-f]{8}" (str sid)) (pr-str (:sessions kept)))
        (is (= "workflow-1/root" (get-in kept [:sessions :root :label])))
        (let [wt (get-in kept [:sessions :root :dir])]
          (is (= "1790000000400-wfleader" (:leader (persist/read-session {:project-dir wt} sid))) "it keeps its leader (byj-cm4.13)")
          (testing "its project is its worktree, not the leader's (byj-9f8)"
            (is (= (.getCanonicalPath (io/file wt)) (:project-dir (persist/read-session {:project-dir wt} sid))))
            (is (:problem (persist/read-session {:project-dir dir} sid)) "nothing of it in the leader's folder")))
        (is (= [sid] (get-in (:value (deps/read-local dir)) [:bindings :design])) "the session is bound to the stage's role")
        (testing "what it did is kept with the stage, watched in its session (byj-cm4.7)"
          (let [p (get-in kept [:stages 0 :progress])]
            (is (map? p) (pr-str (get-in kept [:stages 0])))
            (is (contains? p :steps))
            (is (string? (:at p)))))
        (testing "asked again, the same session answers"
          (workflow/delegate-stage cfg ctx {:run run :brief "and again"})
          (is (= sid (get-in (workflow/read-run dir run) [:sessions :root :session-id]))))
        (testing "the report closes the run's sessions and says where its work is"
          (let [text (:text (workflow/report-run cfg ctx {:run run :stopped "done here"}))]
            (is (str/includes? text "Worktrees, kept for you to merge or remove:"))
            (is (str/includes? text (str "(workflow/docs-" run ")")))
            (is (str/includes? text "workflow-1/root — closed"))))
        (testing "a run that goes on after that works on in the same session, its turns kept (byj-6q15)"
          (let [wt (get-in (workflow/read-run dir run) [:sessions :root :dir])
                turns (:turn-count (persist/read-session {:project-dir wt} sid))]
            (#'workflow/write-run! dir (assoc (workflow/read-run dir run) :status :running))
            (let [r (workflow/delegate-stage cfg ctx {:run run :brief "go on"})
                  kept (workflow/read-run dir run)]
              (is (str/includes? (:answer r) "go on") (pr-str r))
              (is (= sid (get-in kept [:sessions :root :session-id])) (pr-str (:sessions kept)))
              (is (nil? (get-in kept [:sessions :root :earlier])))
              (is (< turns (:turn-count (persist/read-session {:project-dir wt} sid))) "its history goes on")))))
      (finally
        (tasks/cancel-all! (:task-registry ctx))))))

(deftest a-stage-session-that-is-gone-is-started-anew-and-kept-as-earlier
  ;; byj-6q15: continued when it is kept, a new one when it is not, the record saying both
  (let [{:keys [dir cfg]} (run-setup "delegate-gone" {:preset :collaborator :issues [{:tracker :beads}]})
        cfg (assoc cfg :session-id "1790000000702-wfleadr2")
        {:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "x"})
        kept-id "1790000000700-wfkept01"
        _ (#'workflow/write-run! dir (assoc (workflow/read-run dir run) :sessions {:here {:session-id kept-id :label "workflow-1/here"}}))
        _ (persist/save! cfg kept-id {:turn-count 1})
        started (atom [])
        stub {:name "session$ask" :fn (fn [_ _] {:status :ok :answer "fixed" :usage {}})}]
    (with-redefs [channel/find-session (fn [_ sid & _] {:error (str "no live session " sid)})
                  channel/commands (fn [_] [stub])
                  teams/start-session! (fn [_ opts]
                                         (swap! started conj opts)
                                         {:session-id (or (:resume opts) "1790000000701-wfnew001") :task-id "t" :label (:label opts)})]
      (testing "kept, it is continued"
        (workflow/delegate-stage cfg {} {:run run :brief "fix it"})
        (is (= kept-id (:resume (last @started))))
        (is (= {:session-id kept-id :task-id "t" :label "workflow-1/here"}
               (select-keys (get-in (workflow/read-run dir run) [:sessions :here]) [:session-id :task-id :label :earlier]))))
      (testing "gone, a new one, the record keeping the one before"
        (persist/delete! cfg kept-id)
        (workflow/delegate-stage cfg {} {:run run :brief "fix it"})
        (is (nil? (:resume (last @started))))
        (let [s (get-in (workflow/read-run dir run) [:sessions :here])]
          (is (= "1790000000701-wfnew001" (:session-id s)))
          (is (= [kept-id] (:earlier s))))
        (is (= ["1790000000701-wfnew001" kept-id] (workflow/stage-sessions-of dir (:session-id cfg)))
            "a leader deleted with its members takes the earlier too")))))

(deftest a-stage-session-another-process-holds-is-left-to-it
  ;; byj-ilrq: live in the task the run started, it is asked; live in another
  ;; process (an ACP server took it over), a session of the stage's own is
  ;; started, the other kept under :earlier and the log saying so
  (let [{:keys [dir cfg]} (run-setup "delegate-held" {:preset :collaborator :issues [{:tracker :beads}]})
        cfg (assoc cfg :session-id "1790000000722-wfleadr3")
        {:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "x"})
        kept-id "1790000000720-wfkept02"
        _ (#'workflow/write-run! dir (assoc (workflow/read-run dir run) :sessions {:here {:session-id kept-id :task-id "t-run" :label "workflow-1/here"}}))
        reg (tasks/registry)
        started (atom [])
        asked (atom [])
        stub {:name "session$ask" :fn (fn [_ _] {:status :ok :answer "fixed" :usage {}})}]
    (with-redefs [channel/find-session (fn [_ sid & _] (if (= sid kept-id)
                                                         {:session-id kept-id :live? true :owner-pid "4242"}
                                                         {:error (str "no live session " sid)}))
                  channel/ask-session (fn [_ _ a] (swap! asked conj (:session a)) {:status :ok :answer "fixed" :usage {}})
                  channel/commands (fn [_] [stub])
                  teams/start-session! (fn [_ opts]
                                         (swap! started conj opts)
                                         {:session-id "1790000000721-wfnew002" :task-id "t-new" :label (:label opts)})]
      (testing "live in the task the run started, it is asked there"
        (swap! reg assoc "t-run" {:id "t-run" :status :running})
        (workflow/delegate-stage cfg {:task-registry reg} {:run run :brief "fix it"})
        (is (empty? @started))
        (is (= [kept-id] @asked)))
      (testing "held by another process, the stage works in a session of its own"
        (swap! reg dissoc "t-run")
        (workflow/delegate-stage cfg {:task-registry reg} {:run run :brief "fix it"})
        (is (= 1 (count @started)))
        (is (nil? (:resume (first @started))) "it cannot be continued while another holds it")
        (is (= "1790000000721-wfnew002" (last @asked)))
        (let [kept (workflow/read-run dir run)]
          (is (= [kept-id] (get-in kept [:sessions :here :earlier])))
          (is (some #(and (str/includes? % kept-id) (str/includes? % "pid 4242")) (:log kept)) (pr-str (:log kept))))))))

(deftest a-stage-session-a-stopped-run-left-running-is-closed-and-continued
  ;; byj-27kl: held by a headless session under the stage's own label — the
  ;; run's, from before it was stopped — it is closed and continued, not left
  ;; beside a second one; one an ACP server holds (no :close-session) is left
  (let [{:keys [dir cfg]} (run-setup "delegate-left" {:preset :collaborator :issues [{:tracker :beads}]})
        cfg (assoc cfg :session-id "1790000000732-wfleadr4" :team-close-grace-ms 2000)
        {:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "x"})
        kept-id "1790000000730-wfleft01"
        _ (#'workflow/write-run! dir (assoc (workflow/read-run dir run) :sessions {:here {:session-id kept-id :task-id "t-old" :label (str "workflow-" run "/here")}}))
        live (atom true)
        closed (atom [])
        withdrawn (atom [])
        started (atom [])
        stub {:name "session$ask" :fn (fn [_ _] {:status :ok :answer "fixed" :usage {}})}]
    (with-redefs [channel/find-session (fn [_ sid & _] (if (and (= sid kept-id) @live)
                                                         {:session-id kept-id :live? true :owner-pid "4343"
                                                          :label (str "workflow-" run "/here") :ops [:ask :close-session]}
                                                         {:error (str "no live session " sid)}))
                  channel/withdraw (fn [_ sid] (swap! withdrawn conj sid))
                  teams/close-sessions! (fn [_ ms] (swap! closed into (map :session-id ms)) (reset! live false))
                  persist/resumable? (fn [d] (str/ends-with? (str d) kept-id))
                  channel/ask-session (fn [_ _ a] {:status :ok :answer "fixed" :usage {}})
                  channel/commands (fn [_] [stub])
                  teams/start-session! (fn [_ opts]
                                         (swap! started conj opts)
                                         {:session-id (or (:resume opts) "1790000000731-wfnew003") :task-id "t-new" :label (:label opts)})]
      (workflow/delegate-stage cfg {:task-registry (tasks/registry)} {:run run :brief "fix it"})
      (is (= [kept-id] @withdrawn) "what the run asked of it taken back")
      (is (= [kept-id] @closed) "closed over its channel")
      (is (= [kept-id] (map :resume @started)) "continued, history and all: one session, not two")
      (let [kept (workflow/read-run dir run)]
        (is (= kept-id (get-in kept [:sessions :here :session-id])))
        (is (nil? (get-in kept [:sessions :here :earlier])))
        (is (some #(and (str/includes? % kept-id) (str/includes? % "pid 4343") (str/includes? % "left running")) (:log kept))
            (pr-str (:log kept)))))))

(deftest a-run-stopped-from-outside-closes-its-headless-stage-sessions
  ;; byj-27kl: byj workflow stop closes the run's live headless stage sessions
  ;; at once, as its report would; one an ACP server holds is the person's
  (let [{:keys [dir cfg]} (run-setup "stop-close" {:preset :collaborator :issues [{:tracker :beads}]})
        {:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "x"})
        headless "1790000000740-wfhead01"
        opened "1790000000741-wfopen01"
        gone "1790000000742-wfgone01"
        _ (#'workflow/write-run! dir (assoc (workflow/read-run dir run)
                                            :sessions {:here {:session-id headless}
                                                       :there {:session-id opened}
                                                       :more {:session-id gone}}))
        closed (atom [])
        rows {headless {:session-id headless :live? true :label (str "workflow-" run "/here") :ops [:ask :close-session]}
              opened {:session-id opened :live? true :label (str "workflow-" run "/there") :ops [:ask :permission]}}]
    (with-redefs [channel/find-session (fn [_ sid & _] (or (rows sid) {:error (str "no live session " sid)}))
                  channel/withdraw (fn [_ _] nil)
                  teams/close-sessions! (fn [_ ms] (swap! closed into (map :session-id ms)))]
      (let [r (workflow/stop-run cfg {:run run})]
        (is (:ok r))
        (is (= [headless] @closed) "the headless one; not the one the person opened, nor one ended")
        (is (str/includes? (:text r) headless) (:text r))))))

(deftest a-run-gone-on-in-another-session-leaves-the-earlier-leader-its-members
  ;; byj-7wlv: resumed in session B, the run is B's, but the stage sessions A
  ;; started, which their snapshots say A leads, stay A's when a leader is
  ;; deleted with its members; one whose snapshot names none goes with the run
  (let [{:keys [dir cfg]} (run-setup "leader-moved" {:preset :collaborator :issues [{:tracker :beads}]})
        a "1790000000710-wflead0a"
        b "1790000000711-wflead0b"
        {:keys [run]} (workflow/start-run (assoc cfg :session-id a) {} {:workflow "fix" :work "x"})
        s0 "1790000000712-wfmemb00"
        s1 "1790000000713-wfmemb01"
        s2 "1790000000714-wfmemb02"
        s3 "1790000000715-wfmemb03"]
    (persist/save! (assoc cfg :session-leader a) s0 {:turn-count 1})
    (persist/save! (assoc cfg :session-leader a) s1 {:turn-count 1})
    (persist/save! (assoc cfg :session-leader b) s3 {:turn-count 1})
    (persist/save! cfg s2 {:turn-count 1})
    (#'workflow/write-run! dir (assoc (workflow/read-run dir run)
                                      :session b
                                      :sessions {:here {:session-id s1 :earlier [s0]}
                                                 :there {:session-id s2}
                                                 :more {:session-id s3}}))
    (is (= [s1 s0] (workflow/stage-sessions-of dir a)) "the ones A started, though the run is B's now")
    (is (= [s2 s3] (workflow/stage-sessions-of dir b)) "B's own, and one no snapshot says the leader of")))

(deftest a-stage-worked-elsewhere-spends-the-runs-budget
  ;; what the stage's session spent comes back on session$ask's reply; the
  ;; run's :usd takes it, or the profile's :usd limit would never stop a run
  ;; whose stages work elsewhere — found by a live run (byj-edw)
  (let [{:keys [dir cfg]} (run-setup "delegate-usd" {:preset :collaborator :issues [{:tracker :beads}]})
        {:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "x"})
        _ (#'workflow/write-run! dir (assoc (workflow/read-run dir run) :sessions {:here {:session-id "1790000000500-wfstage1" :task-id "t-stage"}}))
        stub {:name "session$ask" :fn (fn [_ _] {:status :ok :answer "fixed" :usage {:cost 0.25}})}]
    (with-redefs [channel/find-session (fn [_ sid & _] {:session-id sid})
                  channel/ask-session (fn [_ ctx args] ((:fn stub) args ctx))]
      (let [r (workflow/delegate-stage cfg {:task-registry (owned)} {:run run :brief "fix it"})]
        (is (= "fixed" (:answer r)))
        (is (= {} (:usage r)) "not said as this tool's spend: session$ask counted it already")
        (is (= 0.25 (:usd (workflow/read-run dir run))))))))

(deftest a-stage-worked-elsewhere-says-what-it-spent-as-it-works
  ;; byj-cm4.11: each model call's spend as it comes, the turn's own at the end
  (let [{:keys [dir cfg]} (run-setup "delegate-progress" {:preset :collaborator :issues [{:tracker :beads}]})
        {:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "x"})
        _ (#'workflow/write-run! dir (assoc (workflow/read-run dir run) :sessions {:here {:session-id "1790000000600-wfstage2" :task-id "t-stage"}}))
        frame (atom nil)
        mid (atom nil)
        stub {:name "session$ask"
              :fn (fn [_ _]
                    (@frame {:event :agent.llm/response :payload {:usage {:cost 0.1}}})
                    (@frame {:event :agent.tools/calls :payload {:tool-calls [{:tool-name "bash" :tool-args {:command "ls"}}]}})
                    (reset! mid (get-in (workflow/read-run dir run) [:stages 0 :progress]))
                    {:status :ok :answer "fixed" :usage {:cost 0.25}})}]
    (with-redefs [channel/find-session (fn [_ sid & _] {:session-id sid :ask-socket-path "/nowhere/stage.sock"})
                  channel/subscribe! (fn [_ _ on-frame] (reset! frame on-frame) {:stop! (fn [] nil)})
                  channel/ask-session (fn [_ ctx args] ((:fn stub) args ctx))]
      (let [said (atom [])]
        (workflow/delegate-stage cfg {:task-registry (owned) :on-event (fn [e d] (when (= :agent.tree/step-progress e) (swap! said conj (:line d))))}
                                 {:run run :brief "fix it"})
        (is (= ["→ bash {:command \"ls\"}"] @said) "each call said as the step's progress while it works (byj-hzfq)"))
      (is (= 0.1 (:usd @mid)) "what the model calls spent, while it works")
      (is (= 1 (:steps @mid)))
      (is (= 0.25 (get-in (workflow/read-run dir run) [:stages 0 :progress :usd])) "the turn's own at the end"))))

(deftest a-run-stopped-from-outside-ends-at-its-next-step
  ;; byj-cm4.4: byj workflow stop marks it; its own session ends it there
  (let [{:keys [bin dir cfg]} (run-setup "stop" {:preset :collaborator :issues [{:tracker :beads}]})
        {:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "t-2 keep it small"})]
    (is (some #(= "update t-2 --claim" %) (bd-calls bin)))
    (is (:ok (workflow/stop-run cfg {:run run})))
    (let [kept (workflow/read-run dir run)]
      (is (= :stopped (:status kept)))
      (is (= "Stopped by the person." (:stopped kept)))
      (is (= ["■ Stopped by the person." "↺ t-2 released: the run did not finish it"] (:log kept))))
    (is (some #(= "unclaim t-2" %) (bd-calls bin)) "its claim released")
    (testing "the session running it ends there, writing nothing"
      (let [before (slurp (workflow/run-file dir run))
            r (workflow/settle-stage cfg {} {:run run :status "done" :summary "did it" :answer "Done."})]
        (is (true? (:stop r)))
        (is (= "Stopped by the person." (:stopped r)))
        (is (= before (slurp (workflow/run-file dir run))))
        (is (str/includes? (:answer (workflow/delegate-stage cfg {} {:run run :brief "b"})) "the run was stopped"))))
    (is (false? (:ok (workflow/stop-run cfg {:run run}))) "a run not running")
    (is (false? (:ok (workflow/stop-run cfg {:run 9}))) "a run not there")))

(deftest an-ended-run-is-removed-and-its-number-never-given-again
  ;; byj-frz: byj workflow remove; refused while it runs
  (let [{:keys [dir cfg]} (run-setup "remove" {:preset :collaborator :issues [{:tracker :beads}]})
        {:keys [run]} (workflow/start-run cfg {} {:workflow "fix" :work "t-2 keep it small"})]
    (is (false? (:ok (workflow/remove-run cfg {:run run}))) "a running run is not removed")
    (is (some? (workflow/read-run dir run)))
    (workflow/stop-run cfg {:run run})
    (let [r (workflow/remove-run cfg {:run run})]
      (is (:ok r))
      (is (str/includes? (:text r) (str "Run #" run " removed"))))
    (is (nil? (workflow/read-run dir run)))
    (is (not (some #(= run (:n %)) (workflow/runs dir))))
    (is (false? (:ok (workflow/remove-run cfg {:run run}))) "a run not there")
    (testing "the next run takes the number after it, not its"
      (let [{n :run} (workflow/start-run cfg {} {:workflow "fix" :work "t-3 another"})]
        (is (= (inc run) n))))))

(deftest a-run-in-a-worktree-builds-on-a-branch
  ;; byj-cm4.3: its worktree starts from the branch named, not HEAD
  (let [{:keys [dir cfg]} (run-setup "from" {:preset :collaborator :issues [{:tracker :beads}]})]
    (git! dir "checkout" "-qb" "unmerged")
    (spit (io/file dir "fix.txt") "the unmerged fix\n")
    (git! dir "add" "fix.txt") (git! dir "commit" "-qm" "unmerged work")
    (git! dir "checkout" "-q" "-")
    (let [{:keys [run stopped elsewhere brief]} (workflow/start-run cfg {} {:workflow "docs" :work "y" :from "unmerged"})
          kept (workflow/read-run dir run)
          wt (get-in kept [:root :dir])]
      (is (true? elsewhere) (str "a branch to build on asks for a worktree of its own: " stopped))
      (is (= "unmerged" (:from kept)))
      (is (= (str/trim (:out (fx/sh {:dir dir :out :string} "git" "rev-parse" "unmerged"))) (:base kept)))
      (is (.isFile (io/file wt "fix.txt")) "the worktree starts where the branch is")
      (is (str/includes? brief "It builds on unmerged, which the project's main line may not have yet")))
    (testing "one not there is refused before the run opens"
      (is (= "nope is no branch or commit here: a run builds on one that is."
             (:stopped (workflow/start-run cfg {} {:workflow "docs" :work "y" :from "nope"})))))
    (testing "a run with none names none"
      (let [{:keys [run]} (workflow/start-run cfg {} {:workflow "docs" :work "z"})]
        (is (not (contains? (workflow/read-run dir run) :from)))))))

(deftest a-run-handed-on-by-hand-waits-and-is-resumed
  ;; byj-cm4.1: it waits after each stage judged done; /workflow resume hands it on
  (let [{:keys [bin dir cfg]} (run-setup "by-hand" {:preset :collaborator :issues [{:tracker :beads}]})
        briefs (atom [])
        judge (fn [_] {:status "done" :summary "did its part"})
        answer (fn [b] (if (str/includes? b "stage implement now") "Implemented." "Reviewed: it passes."))
        r (ask-loop cfg {:intent "run" :workflow "fix" :work "t-2 keep it small" :by-hand "yes"} judge answer briefs)
        kept (workflow/read-run dir 1)]
    (is (= 1 (count @briefs)) "implement's turn, and no more")
    (is (= :paused (:status kept)))
    (is (= 1 (:at kept)))
    (is (= [:done :pending] (map :status (:stages kept))))
    (is (str/includes? (get-in kept [:stages 1 :brief]) "Handed to you from stage implement") "the next brief is kept")
    (is (str/includes? (:answer r) "‖ Run #1 waits for you before stage review: /workflow resume 1 hands it on."))
    (is (str/includes? (:answer r) "/workflow resume 1 hands it on to the next stage"))
    (is (not (some #(= "unclaim t-2" %) (bd-calls bin))) "a waiting run keeps its claim")
    (testing "a waiting run is not stopped by the next run's start"
      (workflow/start-run (assoc cfg :session-id "s-9") {} {:workflow "docs" :work "other"})
      (is (= :paused (:status (workflow/read-run dir 1)))))
    (testing "resumed, it goes on from the stage it waits at, with what the person adds"
      (let [r2 (ask-loop cfg {:intent "resume" :of "#1" :note "look at the parser's edge cases"} judge answer briefs)
            kept (workflow/read-run dir 1)]
        (is (= 2 (count @briefs)))
        (is (str/includes? (second @briefs) "adds this about your stage only — an answer to its question, or what to change in it: look at the parser's edge cases\n\n") "the note is framed as about this stage")
        (is (str/includes? (second @briefs) "The stages after yours are worked in their own turns") "the later stages are said to be worked in their own turns")
        (is (str/includes? (second @briefs) "what your role does not do, you do not do") "a note does not change the role")
        (is (str/includes? (second @briefs) "Run #1 of workflow fix") "the stage's own brief follows the note")
        (is (str/includes? (second @briefs) "Do your part, and only yours"))
        (is (= :done (:status kept)))
        (is (= [:done :done] (map :status (:stages kept))))
        (is (some #(= "▶ review — handed on: look at the parser's edge cases" %) (:log kept)))
        (is (str/includes? (:answer r2) "Ended: Every stage is done."))))
    (testing "a run that is done is not resumed, but run again"
      (is (= "Run #1 is done: /workflow again 1 runs it again."
             (:stopped (workflow/resume-run cfg {} {:run 1})))))
    (testing "nor one another live session runs"
      (let [{:keys [run]} (workflow/start-run (assoc cfg :session-id "s-live") {} {:workflow "fix" :work "x"})]
        (is (str/includes? (:stopped (workflow/resume-run (assoc cfg :session-id "s-other") {} {:run run}))
                           (str "Run #" run " is running in session s-live")))))
    (testing "a stopped one with a stage left goes on"
      (let [{:keys [run]} (workflow/start-run (assoc cfg :session-id "s-1") {} {:workflow "fix" :work "y"})]
        (workflow/stop-run cfg {:run run})
        (let [r (workflow/resume-run (assoc cfg :session-id "s-2") {} {:run run})]
          (is (false? (:stop r)))
          (is (= :running (:status (workflow/read-run dir run))))
          (is (not (contains? (workflow/read-run dir run) :stopped)))
          (testing "in another session, which the run's log says (byj-7wlv)"
            (is (= "s-2" (:session (workflow/read-run dir run))))
            (is (some #(= "↪ run by session s-2 now, not s-1" %) (:log (workflow/read-run dir run))))))))))

(deftest an-ended-run-is-run-again-where-it-worked
  ;; byj-cm4.2: the same work, told its verdict and what to change
  (let [{:keys [bin dir cfg]} (run-setup "again" {:preset :collaborator :issues [{:tracker :beads}]})
        briefs (atom [])
        judge (fn [_] {:status "done" :summary "did its part"})
        _ (ask-loop cfg {:intent "run" :workflow "fix" :work "t-2 keep it small"} judge (fn [_] "Did it.") briefs)
        _ (workflow/record-verdict cfg {:run 1 :verdict "changes" :note "the parser drops a token"})
        r (ask-loop cfg {:intent "again" :of "1" :note ""} judge (fn [_] "Did it again.") briefs)
        kept (workflow/read-run dir 2)]
    (is (= :done (:status kept)))
    (is (= 1 (:again kept)))
    (is (= "t-2 keep it small" (:work kept)) "the same work")
    (is (= :fix (:workflow kept)))
    (is (str/includes? (nth @briefs 2) "This run is run #1 again, which the person judged changes. What to change: the parser drops a token\n\nThis project's goal"))
    (is (str/includes? (nth @briefs 3) "This run is run #1 again") "every stage is told")
    (is (= 1 (count (filter #(= "update t-2 --claim" %) (bd-calls bin)))) "the run before closed it: a closed issue is not claimed again")
    (is (str/includes? (:answer r) "/workflow run #2 — fix (Fix): t-2 keep it small"))
    (testing "what the person says now wins over the verdict's note"
      (let [{:keys [brief]} (workflow/again-run cfg {} {:run 1 :note "keep the old API"})]
        (is (str/includes? brief "What to change: keep the old API"))))
    (testing "a run that worked in its own worktree runs again there"
      (let [{:keys [run]} (workflow/start-run cfg {} {:workflow "docs" :work "w" :worktree "yes"})
            wt (get-in (workflow/read-run dir run) [:root :dir])]
        (workflow/stop-run cfg {:run run})
        (let [r (workflow/again-run cfg {} {:run run})]
          (is (true? (:elsewhere r)))
          (is (= wt (get-in (workflow/read-run dir (:run r)) [:root :dir])) "the same worktree")
          (is (str/includes? (:brief r) "What to change: the person said nothing more; see how run #")))))
    (testing "a run not ended is not"
      (let [{:keys [run]} (workflow/start-run (assoc cfg :session-id "s-live") {} {:workflow "fix" :work "x"})]
        (is (str/includes? (:stopped (workflow/again-run cfg {} {:run run})) "has not ended"))))))

(deftest an-ended-run-is-run-again-from-a-named-stage
  ;; byj-1eou: the stages before it kept as done, not worked again; that stage
  ;; told what to change and what the kept ones handed it
  (let [{:keys [dir cfg]} (run-setup "again-from" {:preset :collaborator :issues [{:tracker :beads}]})
        briefs (atom [])
        n (atom 0)
        ;; run 1: design and implement done, review needs the person
        judge (fn [_] (if (< (swap! n inc) 3) {:status "done" :summary "did its part"} {:status "ask" :question "Is the API right?" :summary "unsure"}))
        answer (fn [b] (cond (str/includes? b "stage design now") "Decided: one parser, no plugins."
                             (str/includes? b "stage implement now") "Built the parser."
                             :else "Reviewed it."))
        _ (ask-loop cfg {:intent "run" :workflow "feature" :work "t-2 a parser"} judge answer briefs)
        one (workflow/read-run dir 1)
        _ (is (= [:done :done :working] (map :status (:stages one))))
        _ (reset! briefs [])
        r (ask-loop cfg {:intent "again" :of "1" :from "implement" :note "keep the old API"}
                    (fn [_] {:status "done" :summary "did its part"}) answer briefs)
        two (workflow/read-run dir 2)]
    (is (= :done (:status two)))
    (is (= :implement (:again-stage two)))
    (is (= 2 (count @briefs)) "design is not worked again: implement and review are")
    (is (str/includes? (first @briefs) "stage implement now"))
    (is (str/includes? (first @briefs) "This run is run #1 again. What to change: keep the old API It begins again at stage implement: design, done in run #1, are kept as they were"))
    (is (str/includes? (first @briefs) "Handed to you from stage design (design)") "what the kept stage handed on")
    (is (str/includes? (first @briefs) "Decided: one parser, no plugins."))
    (let [d (first (:stages two))]
      (is (= [:design :done 1] [(:stage d) (:status d) (:kept d)]))
      (is (= (dissoc (first (:stages one)) :kept) (dissoc d :kept)) "kept as run 1 did it"))
    (is (some #{"↩ again of #1 from implement: design kept as done there"} (:log two)))
    (is (str/includes? (:answer r) "/workflow run #2"))
    (testing "a stage the workflow does not have"
      (is (= "Workflow feature has no stage nowhere: its stages are design, implement, review."
             (:stopped (workflow/again-run cfg {} {:run 1 :stage "nowhere"})))))
    (testing "a stage the run did not get to"
      (let [{:keys [run]} (workflow/start-run cfg {} {:workflow "feature" :work "w"})]
        (workflow/stop-run cfg {:run run})
        (is (= (str "Run #" run " did not get to stage review: design was not done there. /workflow again " run " runs it again from the start.")
               (:stopped (workflow/again-run cfg {} {:run run :stage ":review"}))))))
    (testing "the kept stages' work no longer where it was"
      (let [{:keys [run]} (workflow/start-run cfg {} {:workflow "feature" :work "w" :worktree "yes"})
            rec (workflow/read-run dir run)]
        (spit (workflow/run-file dir run)
              (pr-str (-> rec
                          (assoc :status :stopped)
                          (assoc-in [:stages 0 :status] :done)
                          (assoc-in [:stages 1 :status] :working)
                          (assoc-in [:root :dir] "/nowhere/gone"))))
        (is (str/includes? (:stopped (workflow/again-run cfg {} {:run run :stage "implement"}))
                           "work for stage implement is no longer where it was (/nowhere/gone)"))))
    (testing "the first stage named is a run again from the start"
      (let [{:keys [run brief]} (workflow/again-run cfg {} {:run 1 :stage "design"})]
        (is (nil? (:again-stage (workflow/read-run dir run))))
        (is (not (str/includes? brief "It begins again")))))))

(deftest the-masters-session-is-told-how-the-run-goes
  ;; byj-cm4.5: beside the judge, the session bound to the master role is
  ;; told the start, each handoff and the end, each a turn not waited for
  (let [{:keys [dir cfg]} (run-setup "master" {:preset :collaborator :issues [{:tracker :beads}]})
        told (atom [])
        live {"s-master" {:session-id "s-master" :label "lead" :ask-socket-path "/nowhere/s-master.sock"}}]
    (with-redefs [channel/find-session (fn [_ id & _] (or (live id) {:error "no live session"}))
                  channel/request! (fn [path msg & _] (swap! told conj [path msg]) {:status :ok :injected :turn :queued true})]
      (testing "no session plays the master: no one is told"
        (ask-loop cfg {:intent "run" :workflow "fix" :work "t-2"} (fn [_] {:status "done" :summary "ok"}) (fn [_] "Done.") (atom []))
        (is (empty? @told)))
      (deps/write! dir :local {:bindings {:ci ["s-gone" "s-master"]}})
      (let [r (ask-loop (assoc cfg :workflow-master-tell :turn) {:intent "run" :workflow "fix" :work "make it fast"}
                        (fn [_] {:status "done" :summary "did its part"}) (fn [_] "Done it.") (atom []))
            msgs (map second @told)]
        (is (= 3 (count @told)) "the start, the one handoff, the end")
        (is (every? #(= "/nowhere/s-master.sock" (first %)) @told))
        (is (every? #(and (= :inject (:op %)) (= :turn (:as %)) (false? (:await? %))) msgs) "queued, not waited for")
        (is (str/includes? (:text (first msgs)) "Run #2 of workflow fix (Fix) has started, on: make it fast"))
        (is (str/includes? (:text (first msgs)) "You play its master role, ci (CI) — Supervises runs.: you are told as each stage is handed on, and how the run ends; the run's judge decides each stage, not you."))
        (is (str/includes? (:text (second msgs)) "Run #2: stage implement is done (did its part) and handed on to stage review. It ended saying:\n\nDone it."))
        (is (str/includes? (:text (nth msgs 2)) "Run #2 of workflow fix has ended: Every stage is done."))
        (is (= 3 (count (filter #(= "→ lead (the master) told" %) (:log (workflow/read-run dir 2))))))
        (is (str/includes? (:answer r) "→ lead (the master) told"))))))

(deftest the-masters-session-is-told-in-notes-but-the-end
  ;; byj-cm4.8: by default the start and the handoffs are notes, never a turn;
  ;; the end is a turn of its own; :note makes every one a note
  (let [{:keys [dir cfg]} (run-setup "master-notes" {:preset :collaborator :issues [{:tracker :beads}]})
        told (atom [])
        live {"s-master" {:session-id "s-master" :label "lead" :ask-socket-path "/nowhere/s-master.sock"}}]
    (with-redefs [channel/find-session (fn [_ id & _] (or (live id) {:error "no live session"}))
                  channel/request! (fn [_ msg & _] (swap! told conj msg) {:status :ok})]
      (deps/write! dir :local {:bindings {:ci ["s-master"]}})
      (ask-loop cfg {:intent "run" :workflow "fix" :work "w"} (fn [_] {:status "done" :summary "ok"}) (fn [_] "Done.") (atom []))
      (is (= [:note :note :turn] (map :as @told)) "the start and the handoff in notes, the end a turn")
      (is (= 2 (count (filter #(= "→ lead (the master) told in a note" %) (:log (workflow/read-run dir 1))))))
      (reset! told [])
      (ask-loop (assoc cfg :workflow-master-tell :note) {:intent "run" :workflow "fix" :work "w2"} (fn [_] {:status "done" :summary "ok"}) (fn [_] "Done.") (atom []))
      (is (= [:note :note :note] (map :as @told)) ":note: never a turn"))))
