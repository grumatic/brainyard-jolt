;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.drive-test
  "/drive (RFC-073 \"The drive loop\"): the next bead or why to stop, the
  check of what a bead's turn left, settling it as the profile says, and the
  loop over a project's goal, on a bd stand-in and the mock model."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agent :as agent]
            [brainyard.drive :as drive]
            [brainyard.effect :as fx]
            [brainyard.loop-author :as loop-author]
            [brainyard.json :as json]))

(defn- fresh-dir [name]
  (let [d (io/file "target/drive-test" name)]
    (fx/sh {:out :string :err :string} "rm" "-rf" (.getPath d))
    (.mkdirs d)
    (.getCanonicalPath d)))

(defn- fake-bd
  "A bd in `bin` keeping beads as files under `bin`/b/<id> (status, type,
  title, parent, a line each; labels and comments in <id>.labels and
  <id>.comments): ready (--parent, --exclude-label), update --claim,
  unclaim, label add, comments add, show, close and list, as /drive calls
  them, every call logged to `bin`/bd.log."
  [bin]
  (let [f (io/file bin "bd")]
    (spit f (str "#!/bin/bash\nd='" bin "'; echo \"$*\" >> \"$d/bd.log\"\n"
                 "field() { sed -n \"${2}p\" \"$d/b/$1\"; }\n"
                 "row() { printf '{\"id\":\"%s\",\"status\":\"%s\",\"issue_type\":\"%s\",\"title\":\"%s\",\"description\":\"\"}' \"$1\" \"$(field $1 1)\" \"$(field $1 2)\" \"$(field $1 3)\"; }\n"
                 "rows() { printf '['; sep=''; for p in $(ls \"$d/b\" | grep -v '[.]' | sort); do if eval \"$1\"; then printf '%s' \"$sep\"; row $p; sep=','; fi; done; echo ']'; }\n"
                 "parent=''; skip=''; prev=''; for a in \"$@\"; do [ \"$prev\" = --parent ] && parent=$a; [ \"$prev\" = --exclude-label ] && skip=$a; prev=$a; done\n"
                 "labelled() { [ -n \"$skip\" ] && grep -qx \"$skip\" \"$d/b/$1.labels\" 2>/dev/null; }\n"
                 "case \"$1\" in\n"
                 "  ready) rows '[ \"$(field $p 1)\" = open ] && ! labelled $p && { [ -z \"$parent\" ] || [ \"$(field $p 4)\" = \"$parent\" ]; }';;\n"
                 "  update) sed -i.bak '1s/.*/in_progress/' \"$d/b/$2\";;\n"
                 "  unclaim) sed -i.bak '1s/.*/open/' \"$d/b/$2\";;\n"
                 "  label) echo \"$4\" >> \"$d/b/$3.labels\";;\n"
                 "  comments) printf '%s\\n' \"$4\" >> \"$d/b/$3.comments\";;\n"
                 "  close) sed -i.bak '1s/.*/closed/' \"$d/b/$2\";;\n"
                 "  show) printf '['; row $2; echo ']';;\n"
                 "  list) if [ -n \"$parent\" ]; then rows '[ \"$(field $p 4)\" = \"$parent\" ] && [ \"$(field $p 1)\" != closed ]'; else echo '[]'; fi;;\n"
                 "esac\n"))
    (.setExecutable f true)
    (.mkdirs (io/file bin "b"))))

(defn- fake-gh
  "A gh in `bin` keeping issues as files under `bin`/g/<n> (state, title,
  assignee, body, a line each; labels and comments in <n>.labels and
  <n>.comments), the repository's labels in `bin`/labels: issue list, view,
  edit (assignees, a label the repository has), close and comment, and
  label create, as /drive calls them, every call logged to `bin`/gh.log."
  [bin]
  (let [f (io/file bin "gh")]
    (spit f (str "#!/bin/bash\nd='" bin "'; echo \"$*\" >> \"$d/gh.log\"\n"
                 "field() { sed -n \"${2}p\" \"$d/g/$1\"; }\n"
                 "labels() { printf '['; s=''; for l in $(cat \"$d/g/$1.labels\" 2>/dev/null); do printf '%s{\"name\":\"%s\"}' \"$s\" \"$l\"; s=','; done; printf ']'; }\n"
                 "who() { a=$(field $1 3); if [ -n \"$a\" ]; then printf '[{\"login\":\"%s\"}]' \"$a\"; else printf '[]'; fi; }\n"
                 "row() { printf '{\"number\":%s,\"state\":\"%s\",\"title\":\"%s\",\"body\":\"%s\",\"assignees\":%s,\"labels\":%s}' \"$1\" \"$(field $1 1)\" \"$(field $1 2)\" \"$(field $1 4)\" \"$(who $1)\" \"$(labels $1)\"; }\n"
                 "set_line() { sed -i.bak \"${2}s/.*/$3/\" \"$d/g/$1\"; }\n"
                 "case \"$1 $2\" in\n"
                 "  'issue list') if [[ \"$*\" == *--search* ]]; then echo '[]'; else printf '['; s=''; for n in $(ls \"$d/g\" | grep -v '[.]' | sort -n); do if [ \"$(field $n 1)\" = OPEN ]; then printf '%s' \"$s\"; row $n; s=','; fi; done; echo ']'; fi;;\n"
                 "  'issue view') row $3; echo;;\n"
                 "  'issue edit') case \"$4\" in\n"
                 "      --add-assignee) set_line $3 3 me;;\n"
                 "      --remove-assignee) set_line $3 3 '';;\n"
                 "      --add-label) if grep -qx \"$5\" \"$d/labels\" 2>/dev/null; then echo \"$5\" >> \"$d/g/$3.labels\"; else echo \"could not add label: '$5' not found\" >&2; exit 1; fi;;\n"
                 "    esac;;\n"
                 "  'label create') echo \"$3\" >> \"$d/labels\";;\n"
                 "  'issue close') set_line $3 1 CLOSED;;\n"
                 "  'issue comment') printf '%s\\n' \"$5\" >> \"$d/g/$3.comments\";;\n"
                 "esac\n"))
    (.setExecutable f true)
    (.mkdirs (io/file bin "g"))))

(defn- issue! [bin n state title assignee]
  (spit (io/file bin "g" (str n)) (str state "\n" title "\n" assignee "\nwhat it asks\n")))

(defn- gh-calls [bin] (let [f (io/file bin "gh.log")] (if (.isFile f) (str/split-lines (slurp f)) [])))

(defn- bead! [bin id status type title parent]
  (spit (io/file bin "b" id) (str status "\n" type "\n" title "\n" parent "\n")))

(defn- calls [bin] (let [f (io/file bin "bd.log")] (if (.isFile f) (str/split-lines (slurp f)) [])))

(defn- project
  "A git repository with beads (`.beads/`) and, given `profile`, a profile."
  [name profile]
  (let [dir (fresh-dir name)]
    (fx/sh {:dir dir :out :string :err :string} "git" "init" "-q")
    (spit (io/file dir "README.md") "x\n")
    (fx/sh {:dir dir :out :string :err :string} "git" "add" "-A")
    (fx/sh {:dir dir :out :string :err :string} "git" "-c" "user.name=t" "-c" "user.email=t@x.invalid" "commit" "-qm" "start")
    (.mkdirs (io/file dir ".beads"))
    (when profile
      (let [f (io/file dir ".brainyard" "profile.edn")]
        (io/make-parents f)
        (spit f (pr-str (merge {:profile/version 1} profile)))))
    dir))

(defn- setup [name profile]
  (let [bin (fresh-dir (str name "-bin"))
        dir (project name profile)]
    (fake-bd bin)
    (fake-gh bin)
    (bead! bin "t-1" "open" "epic" "Mini playground" "")
    (bead! bin "t-2" "open" "task" "server shell" "t-1")
    (bead! bin "t-3" "open" "task" "terminal" "t-1")
    {:bin bin :dir dir :cfg {:project-dir dir :working-dir dir :bd-path bin :gh-path bin}}))

(deftest the-next-bead-or-why-the-run-stops
  (testing "no profile, or no beads: nothing to drive"
    (let [{:keys [dir cfg]} (setup "no-profile" nil)]
      (is (str/includes? (:stopped (drive/next-bead cfg {} {})) "no profile")))
    (let [dir (fresh-dir "no-beads")
          f (io/file dir ".brainyard" "profile.edn")]
      (io/make-parents f)
      (spit f (pr-str {:profile/version 1}))
      (is (str/includes? (:stopped (drive/next-bead {:project-dir dir :bd-path (fresh-dir "no-beads-bin")} {} {})) "beads"))))
  (testing "a profile that keeps the issues where /drive does not work them is not driven (byj-y0u)"
    (let [{:keys [bin cfg]} (setup "elsewhere" {:preset :collaborator :issues [{:tracker :linear} {:tracker :jira}]})
          r (drive/next-bead cfg {} {})]
      (is (true? (:stop r)))
      (is (= "The profile keeps this project's issues in linear, jira, and /drive works through beads and GitHub issues only so far."
             (:stopped r)))
      (is (empty? (calls bin)) "no bead is asked for, let alone claimed")
      (is (empty? (gh-calls bin))))
    (let [{:keys [cfg]} (setup "no-tracker" {:preset :collaborator})]
      (is (= "t-2" (:bead (drive/next-bead cfg {} {}))) "a profile naming no tracker: beads, as before :issues")))
  (testing "collaborator: the project's first ready bead, claimed, with its brief"
    (let [{:keys [bin cfg]} (setup "next" {:preset :collaborator :goal "A workspace." :issues [{:tracker :beads}]})
          r (drive/next-bead cfg {} {})]
      (is (false? (:stop r)))
      (is (= "t-2" (:bead r)))
      (is (str/starts-with? (:brief r) "Work on bead t-2: server shell"))
      (is (str/includes? (:brief r) "toward this project's goal (A workspace.)"))
      (is (some #(= "update t-2 --claim" %) (calls bin)))
      (is (some #(str/ends-with? % "ready --json --limit 20 --exclude-label human") (calls bin)) "the project's beads, a bead set aside passed over")
      (is (re-find #"^\d{4}-" (:since r)) "the run's start, for counting beads filed")
      (is (re-matches #"[0-9a-f]{40}" (:head r)))
      (testing "the next one, once that is claimed; then nothing ready"
        (is (= "t-3" (:bead (drive/next-bead cfg {} {}))))
        (is (str/includes? (:stopped (drive/next-bead cfg {} {})) "Nothing is ready: every bead of the project")))))
  (testing "the goal has no epic (byj-yq9): an older profile's :goal-epic is ignored, and no tracker narrows the beads"
    (let [{:keys [bin cfg]} (setup "next-old" {:preset :collaborator :issues [{:tracker :beads}]})]
      (is (= "t-2" (:bead (drive/next-bead cfg {} {}))))
      (is (not-any? #(str/includes? % "--parent") (calls bin))))
    (let [{:keys [bin cfg]} (setup "next-linear" {:preset :collaborator :issues [{:tracker :beads} {:tracker :linear :linear-team "ENG"}]})]
      (is (= "t-2" (:bead (drive/next-bead cfg {} {}))))
      (is (not-any? #(str/includes? % "--parent") (calls bin)))))
  (testing "conservative: the person picks the work"
    (let [{:keys [cfg]} (setup "ask-work" {:preset :conservative :issues [{:tracker :beads}]})
          asked (atom nil)]
      (is (str/includes? (:stopped (drive/next-bead cfg {:permission-fn (fn [r] (reset! asked r) {:denied true})} {}))
                         "You did not want t-2 worked on next"))
      (is (= "/drive: work on t-2 (server shell) next?" (:display @asked)))
      (is (= "t-2" (:bead (drive/next-bead cfg {:permission-fn (fn [_] {:allowed true})} {}))))
      (is (str/includes? (:stopped (drive/next-bead cfg {} {})) "You did not want t-3") "nobody to ask: not worked")))
  (testing "the profile's limits"
    (let [{:keys [cfg]} (setup "limits" {:preset :collaborator :issues [{:tracker :beads}] :stop {:failures 2 :usd 1.5}})]
      (is (str/includes? (:stopped (drive/next-bead cfg {} {:failures 2})) "2 attempts in a row"))
      (is (str/includes? (:stopped (drive/next-bead cfg {} {:usage {:cost 1.6}})) "$1.5 spent"))
      (is (false? (:stop (drive/next-bead cfg {} {:failures 1 :usage {:cost 0.2}}))))))
  (testing "a retry works the same bead again, saying what it lacked"
    (let [{:keys [cfg]} (setup "retry" {:preset :collaborator :issues [{:tracker :beads}]})
          r (drive/next-bead cfg {} {:retry "t-3" :retry-note "the work is not committed"})]
      (is (= "t-3" (:bead r)))
      (is (str/starts-with? (:brief r) "Bead t-3 (terminal) is not finished: the work is not committed")))))

;; byj-dw0: four turns each on two beads, every one starting over from the
;; brief, each running out of iterations where the last had
(deftest a-retry-goes-on-from-where-the-last-turn-got-to
  (let [{:keys [bin cfg]} (setup "retry-progress" {:preset :collaborator :issues [{:tracker :beads}]})
        r (drive/next-bead cfg {} {:retry "t-3" :retry-note "the browser check is not finished" :attempts 1
                                   :retry-progress "The reject flow is checked; cleaning up the throwaway session."})]
    (is (str/includes? (:brief r) "This is turn 2 of the 3 /drive gives a bead."))
    (is (str/includes? (:brief r) "The last turn ended saying:\n\nThe reject flow is checked; cleaning up the throwaway session."))
    (is (str/includes? (:brief r) "rather than doing it again"))
    (is (str/includes? (:brief (drive/next-bead (assoc cfg :drive-bead-attempts 5) {} {:retry "t-3" :attempts 3}))
                       "This is turn 4 of the 5 /drive gives a bead. The last turn ended saying:\n\n(nothing)"))
    (testing "a bead set aside for the person is passed over"
      (spit (io/file bin "b" "t-2.labels") "human\n")
      (is (= "t-3" (:bead (drive/next-bead cfg {} {}))))
      (is (some #(str/ends-with? % "ready --json --limit 20 --exclude-label human") (calls bin))))))

(deftest the-check-says-what-the-turn-left
  (let [{:keys [dir cfg]} (setup "check" {:preset :collaborator :issues [{:tracker :beads}]})
        head (str/trim (:out (fx/sh {:dir dir :out :string :err :string} "git" "rev-parse" "HEAD")))
        git #(apply fx/sh {:dir dir :out :string :err :string} "git" "-c" "user.name=t" "-c" "user.email=t@x.invalid" %&)]
    (spit (io/file dir "server.js") "x\n")
    (let [c (drive/check-bead cfg {:bead "t-2" :head head})]
      (is (false? (:clean? c)))
      (is (false? (:committed? c)))
      (is (= "open" (:status c)))
      (is (str/includes? (:text c) "Uncommitted: server.js"))
      (is (str/includes? (:text c) "No commit since the step began names t-2"))
      (is (str/includes? (:text c) "Expected: the profile has an agent commit its own work")))
    (git "add" "-A")
    (git "commit" "-qm" "Server shell (t-2)")
    (let [c (drive/check-bead cfg {:bead "t-2" :head head})]
      (is (:clean? c))
      (is (:committed? c))
      (is (str/includes? (:text c) "Server shell (t-2)")))))

;; byj-ctw: under conservative the judge read "uncommitted work is expected"
;; and called three beads done with their work uncommitted
(deftest under-conservative-a-finished-bead-is-still-committed-with-the-persons-yes
  (let [{:keys [dir cfg]} (setup "check-ask" {:preset :conservative :issues [{:tracker :beads}]})
        head (str/trim (:out (fx/sh {:dir dir :out :string :err :string} "git" "rev-parse" "HEAD")))]
    (spit (io/file dir "server.js") "x\n")
    (let [t (:text (drive/check-bead cfg {:bead "t-2" :head head}))]
      (is (str/includes? t "Expected: the profile has the person decide each commit: a finished bead's turn runs git commit"))
      (is (str/includes? t "left uncommitted only when the person said no"))
      (is (not (str/includes? t "uncommitted work is expected"))))))

;; byj-3py: a conservative run ended with node_modules/ untracked, and the
;; judge called the beads done
(deftest installed-dependencies-are-said-as-such
  (let [{:keys [dir cfg]} (setup "deps" {:preset :collaborator :issues [{:tracker :beads}]})
        head (str/trim (:out (fx/sh {:dir dir :out :string :err :string} "git" "rev-parse" "HEAD")))]
    (.mkdirs (io/file dir "node_modules" "ws"))
    (spit (io/file dir "node_modules" "ws" "index.js") "x")
    (spit (io/file dir "server.js") "x\n")
    (let [c (drive/check-bead cfg {:bead "t-2" :head head})]
      (is (= ["node_modules"] (:dependencies c)))
      (is (str/includes? (:text c) "Installed dependencies, uncommitted: node_modules — a project lists these in .gitignore")))
    (spit (io/file dir ".gitignore") "node_modules/\n")
    (is (empty? (:dependencies (drive/check-bead cfg {:bead "t-2" :head head}))) "listed in .gitignore: nothing to say")))

(deftest settling-a-bead-as-the-profile-says
  (testing "collaborator: done closes it, on its own"
    (let [{:keys [bin cfg]} (setup "settle" {:preset :collaborator :issues [{:tracker :beads}]})
          r (drive/settle cfg {} {:bead "t-2" :title "server shell" :status "done" :summary "built and tested"
                                  :failures 2 :log "" :work-usage {:cost 0.25 :llm-calls 3 :input-tokens 30 :output-tokens 0}})]
      (is (some #(str/starts-with? % "close t-2 --reason /drive: built and tested") (calls bin)))
      (is (= 0 (:failures r)))
      (is (= "✓ t-2 server shell — built and tested (closed)" (:log r)))
      (is (= 0.25 (:usage-cost-usd r)) "the bead's turn's spend, for the run's usage")
      (is (= {:llm-calls 3 :input-tokens 30} (:usage-counts r)) "and its calls and tokens (byj-1v78.54)")
      (is (str/includes? (:log (drive/settle cfg {} {:bead "t-3" :title "terminal" :status "done" :summary "s"
                                                     :bead-status "closed" :log "a"}))
                         "a\n✓ t-3 terminal — s (closed in its turn)"))))
  (testing "conservative: the person is asked before it closes"
    (let [{:keys [bin cfg]} (setup "settle-ask" {:preset :conservative :issues [{:tracker :beads}]})
          r (drive/settle cfg {:permission-fn (fn [_] {:denied true :reason "not yet"})}
                          {:bead "t-2" :title "server shell" :status "done" :summary "s"})]
      (is (not-any? #(str/starts-with? % "close") (calls bin)))
      (is (str/includes? (:log r) "(left open: not yet)"))))
  (testing "retry counts a failure; ask and stop end the run"
    (let [{:keys [cfg]} (setup "settle-more" {:preset :collaborator})]
      (is (= {:failures 2 :retry "t-2" :attempts 1 :progress "Two of five tests fail."}
             (select-keys (drive/settle cfg {} {:bead "t-2" :status "retry" :summary "tests fail" :failures 1
                                                :work "  Two of five tests fail.  "})
                          [:failures :retry :attempts :progress])))
      (let [r (drive/settle cfg {} {:bead "t-2" :status "ask" :question "Add auth to the scope?" :summary "needs auth"})]
        (is (true? (:stop r)))
        (is (= "t-2 needs you: Add auth to the scope?" (:stopped r))))
      (is (str/includes? (:stopped (drive/settle cfg {} {:bead "t-2" :status "stop" :summary "node is missing"}))
                         "t-2 cannot go on: node is missing")))))

(deftest a-bead-whose-turns-are-spent-is-set-aside-for-the-person
  (let [{:keys [bin cfg]} (setup "set-aside" {:preset :collaborator :issues [{:tracker :beads}]})
        _ (drive/next-bead cfg {} {})
        args {:bead "t-2" :title "server shell" :status "retry" :summary "the browser check ran out of steps"
              :failures 4 :log "a" :work "Checked two of three; stopping the dev server."}]
    (is (= 3 (drive/bead-attempts {})) "three turns unless config says otherwise")
    (is (= "t-2" (:retry (drive/settle cfg {} (assoc args :attempts 1)))) "its second turn: another")
    (let [r (drive/settle cfg {} (assoc args :attempts 2))]
      (is (= "" (:retry r)) "its third: no other")
      (is (= {:failures 5 :attempts 0 :progress "" :stop false} (select-keys r [:failures :attempts :progress :stop]))
          "a failure still, and the run goes on")
      (is (= (str "a\n⏸ t-2 server shell — the browser check ran out of steps; set aside after 3 turns, for you"
                  " (bd human list; bd label remove t-2 human to drive it again)")
             (:log r)))
      (is (some #(= "unclaim t-2" %) (calls bin)) "its claim released, not left for the next run to pass over")
      (is (some #(= "label add t-2 human" %) (calls bin)))
      (let [note (slurp (io/file bin "b" "t-2.comments"))]
        (is (str/starts-with? note "/drive set this bead aside after 3 turns that did not finish it. The last was judged: the browser check ran out of steps"))
        (is (str/includes? note "Checked two of three; stopping the dev server."))
        (is (str/includes? note "bd label remove t-2 human")))
      (is (= "t-3" (:bead (drive/next-bead cfg {} {}))) "the next ready bead"))
    (testing "one turn a bead, by config"
      (is (= "" (:retry (drive/settle (assoc cfg :drive-bead-attempts 1) {} (assoc args :bead "t-3" :attempts 0))))))))

;; byj-2pv: a run cancelled in a bead's turn left it claimed, and every
;; later /drive said nothing was ready while it was still open
(deftest a-claim-a-run-never-settled-is-released
  (let [{:keys [bin dir cfg]} (setup "claims" {:preset :collaborator :issues [{:tracker :beads}]})
        cfg (assoc cfg :session-id "s-1")
        claims #(let [f (drive/claims-file dir)] (if (.isFile f) (read-string (slurp f)) {}))
        first-run (drive/next-bead cfg {} {})]
    (is (= "t-2" (:bead first-run)))
    (is (= {:session "s-1" :run (:since first-run)} (dissoc (get (claims) "t-2") :pid)) "the claim is recorded")
    (testing "the run is cancelled in t-2's turn: nothing settles it, and the next run in the session releases it"
      (let [r (drive/next-bead cfg {} {:log ""})]
        (is (some #(= "unclaim t-2" %) (calls bin)))
        (is (= "↺ t-2 server shell — released: claimed by a /drive run that ended in its turn" (:log r)))
        (is (= "t-2" (:bead r)) "ready again, so worked")
        (is (= (:since r) (:run (get (claims) "t-2"))) "now this run's")))
    (testing "a later step of the same run releases nothing"
      (let [n (count (filter #(= "unclaim t-2" %) (calls bin)))]
        (drive/next-bead cfg {} {:since "x" :retry "t-2"})
        (is (= n (count (filter #(= "unclaim t-2" %) (calls bin)))))))
    (testing "another session's claim is left while its process lives, and released once it is gone"
      (drive/settle cfg {} {:bead "t-2" :status "done" :summary "s" :bead-status "closed"})
      (is (nil? (get (claims) "t-2")) "settled: no longer recorded")
      (let [other (drive/next-bead (assoc cfg :session-id "s-2") {} {})]
        (is (= "t-3" (:bead other)))
        (is (= "" (str (:log (drive/next-bead cfg {} {}))))
            "this process is alive: its run may still be working t-3")
        (spit (drive/claims-file dir) (pr-str {"t-3" {:session "s-2" :pid "999999" :run "r"}}))
        (is (str/includes? (:log (drive/next-bead cfg {} {})) "↺ t-3 terminal — released"))))))

(deftest a-run-that-ends-on-a-question-releases-its-bead
  (let [{:keys [bin dir cfg]} (setup "claims-end" {:preset :collaborator :issues [{:tracker :beads}]})
        cfg (assoc cfg :session-id "s-1")
        r (drive/next-bead cfg {} {})
        s (drive/settle cfg {} {:bead "t-2" :title "server shell" :status "ask" :question "Which port?" :summary "needs a port"})
        text (:text (drive/report cfg {:log (:log s) :stopped (:stopped s) :since (:since r)}))]
    (is (some #(= "unclaim t-2" %) (calls bin)))
    (is (str/includes? text "? t-2 server shell — needs a port\n↺ t-2 server shell — released: the run ended before it was finished"))
    (is (not (.isFile (drive/claims-file dir))))
    (is (= "t-2" (:bead (drive/next-bead cfg {} {}))) "the next run finds it ready")))

;; byj-zgjx.6: a run's :goal-achieved was false however it ended
(deftest a-run-is-done-when-nothing-is-ready-and-nothing-it-took-up-is-left
  (testing "only a run nothing was left for is finished"
    (let [{:keys [bin cfg]} (setup "finished" {:preset :collaborator :issues [{:tracker :beads}]})]
      (is (not (:finished (drive/next-bead cfg {} {}))) "work to do")
      (is (not (:finished (drive/next-bead cfg {} {:failures 99 :usage {:cost 1e9}}))))
      (doseq [id ["t-2" "t-3"]] (bead! bin id "closed" "task" "x" "t-1"))
      (is (true? (:finished (drive/next-bead cfg {} {}))))
      (spit (io/file bin "bd") "#!/bin/bash\necho 'database is locked' >&2; exit 1\n")
      (let [r (drive/next-bead cfg {} {})]
        (is (str/includes? (:stopped r) "database is locked"))
        (is (false? (:finished r)) "a tracker that could not be read may have work")))
    (is (not (:finished (drive/next-bead (:cfg (setup "finished-none" nil)) {} {}))) "no profile"))
  (testing "a bead judged done is finished once closed as the profile says"
    (let [settle (fn [preset autonomy ctx args]
                   (let [{:keys [cfg]} (setup "unfinished" (cond-> {:preset preset :issues [{:tracker :beads}]} autonomy (assoc :autonomy autonomy)))]
                     (:unfinished (drive/settle cfg ctx (merge {:bead "t-2" :title "x" :status "done" :summary "s"} args)))))
          no {:permission-fn (fn [_] {:denied true :reason "not yet"})}]
      (is (false? (settle :collaborator nil {} {})))
      (is (true? (settle :collaborator nil {} {:unfinished true})) "one left earlier stays left")
      (is (true? (settle :conservative nil no {})) "the person said no to closing it")
      (is (false? (settle :conservative nil no {:bead-status "closed"})) "closed in its turn")
      (is (false? (settle :collaborator {:issue/close :never} {} {})) "the profile leaves closing to the person")
      (is (false? (settle :collaborator nil {} {:status "retry"})) "worked again next")
      (is (true? (settle :collaborator nil {} {:status "retry" :attempts 2})) "set aside")))
  (testing "the report puts the two together"
    (let [{:keys [cfg]} (setup "done" {:preset :collaborator})
          done #(:done (drive/report cfg %))]
      (is (true? (done {:finished true :unfinished false})))
      (is (false? (done {:finished true :unfinished true})))
      (is (false? (done {:finished false :unfinished false})) "a limit, a question or the step cap ended it"))))

(deftest a-profile-that-keeps-its-issues-in-github-is-driven-through-gh
  ;; byj-m6f: the open issues no one is assigned, oldest first, claimed by
  ;; assigning them to gh's user, checked, closed and set aside through gh
  (let [github (fn [name & [entry more]]
                 (let [{:keys [bin] :as s} (setup name (merge {:preset :collaborator
                                                                :issues [(merge {:tracker :github} entry)]}
                                                               more))]
                   (issue! bin 1 "OPEN" "taken" "someone")
                   (issue! bin 2 "OPEN" "the login page" "")
                   (issue! bin 3 "CLOSED" "done long ago" "")
                   (issue! bin 4 "OPEN" "set aside" "")
                   (spit (io/file bin "g" "4.labels") "human\n")
                   s))]
    (testing "the oldest open issue no one is assigned and no one set aside, claimed, with its brief"
      (let [{:keys [bin cfg]} (github "gh-next")
            r (drive/next-bead cfg {} {})]
        (is (= "#2" (:bead r)))
        (is (str/starts-with? (:brief r) "Work on GitHub issue #2: the login page\n\nwhat it asks"))
        (is (some #{"issue edit 2 --add-assignee @me"} (gh-calls bin)))
        (is (empty? (calls bin)) "bd is not asked: the profile keeps no beads")))
    (testing "the profile's repository, when it names one"
      (let [{:keys [bin cfg]} (github "gh-repo" {:github-repo "o/web"})]
        (is (= "#2" (:bead (drive/next-bead cfg {} {}))))
        (is (every? #(str/ends-with? % "--repo o/web") (gh-calls bin)))))
    (testing "what the turn left, its status as gh says it"
      (let [{:keys [cfg]} (github "gh-check")]
        (drive/next-bead cfg {} {})
        (is (str/starts-with? (:text (drive/check-bead cfg {:bead "#2"})) "GitHub issue #2: in_progress"))))
    (testing "done: closed through gh, with the summary"
      (let [{:keys [bin cfg dir]} (github "gh-done")]
        (drive/next-bead cfg {} {})
        (let [r (drive/settle cfg {} {:bead "#2" :title "the login page" :status "done" :summary "built and tested"})]
          (is (some #{"issue close 2 --comment /drive: built and tested"} (gh-calls bin)))
          (is (str/ends-with? (:log r) "✓ #2 the login page — built and tested (closed)"))
          (is (not (.isFile (drive/claims-file dir)))))))
    (testing "its turns spent: unassigned, labelled human — the label made where the repository has none — and a comment"
      (let [{:keys [bin cfg]} (github "gh-aside")
            _ (drive/next-bead cfg {} {})
            r (drive/settle cfg {} {:bead "#2" :title "the login page" :status "retry" :summary "tests fail"
                                    :attempts 2 :work "Got to the form."})]
        (is (= ["issue edit 2 --remove-assignee @me" "issue edit 2 --add-label human"
                "label create human --description needs a person: /drive set it aside" "issue edit 2 --add-label human"]
               (filterv #(re-find #"remove-assignee|add-label|label create" %) (gh-calls bin))))
        (is (= "human" (str/trim (slurp (io/file bin "g" "2.labels")))))
        (is (str/includes? (slurp (io/file bin "g" "2.comments")) "To have /drive take it up again: gh issue edit 2 --remove-label human"))
        (is (str/includes? (:log r) "⏸ #2 the login page — tests fail; set aside after 3 turns, for you (labelled human; gh issue edit 2 --remove-label human to drive it again)"))
        (is (= "#5" (do (issue! bin 5 "OPEN" "next" "") (:bead (drive/next-bead cfg {} {}))))
            "and the next is worked, the set-aside one passed over")))
    (testing "a claim the run did not settle is released through gh"
      (let [{:keys [bin cfg]} (github "gh-release")
            {:keys [since]} (drive/next-bead cfg {} {})]
        (is (str/includes? (:text (drive/report cfg {:since since :stopped "a question"}))
                           "↺ #2 the login page — released: the run ended before it was finished"))
        (is (some #{"issue edit 2 --remove-assignee @me"} (gh-calls bin)))))
    (testing "the profile's order: beads first where it names them first, GitHub when beads has nothing ready"
      (let [{:keys [bin cfg]} (github "gh-order" nil {:issues [{:tracker :beads} {:tracker :github}]})]
        (is (= "t-2" (:bead (drive/next-bead cfg {} {}))))
        (is (= "t-3" (:bead (drive/next-bead cfg {} {}))))
        (is (= "#2" (:bead (drive/next-bead cfg {} {}))))
        (is (empty? (filter #(str/includes? % "--repo") (gh-calls bin))) "no repository named: gh takes the origin's")))
    (testing "without gh, said"
      (let [{:keys [cfg]} (github "gh-none")]
        (is (= "gh is not installed: /drive works GitHub issues through it."
               (:stopped (drive/next-bead (assoc cfg :gh-path (fresh-dir "gh-none-path")) {} {}))))))))

(deftest the-drive-loop-is-sound
  (is (nil? (:problems (loop-author/check-tree-name "brainyard/loops/drive.edn"
                                             (loop-author/ctx-opts (agent/make-ctx {:config {:drive-tools? true}})))))))

(deftest drive-works-the-goals-beads-until-nothing-is-ready
  ;; each bead a turn of the ReAct loop (the mock answers at once), judged
  ;; done, closed as collaborator allows, until nothing is ready
  (let [{:keys [bin dir]} (setup "loop" {:preset :collaborator :issues [{:tracker :beads}]})
        judged (atom 0)
        r (agent/ask "Work through this project's goal."
                     {:lm {:provider :mock :format :mock
                           :responses (fn [messages]
                                        (let [sys (str (:content (first messages)))]
                                          (if (str/includes? sys "A coding agent just took one turn on a bead")
                                            (do (swap! judged inc)
                                                (json/write-str {:reasoning "r" :status "done" :question "" :summary "done and checked"}))
                                            (json/write-str {:reasoning "r" :tool-calls [] :answer "Done: built it and ran the tests."}))))}
                      :tree (agent/load-tree "brainyard/loops/drive.edn")
                      :config {:project-dir dir :working-dir dir :drive-tools? true :bd-path bin :gh-path bin}})]
    (is (= 2 @judged) "one judgement a bead")
    (is (= 4 (:llm-calls (:usage r))) "each bead's turn and its judgement (byj-1v78.54)")
    (is (some #(str/starts-with? % "close t-2") (calls bin)))
    (is (some #(str/starts-with? % "close t-3") (calls bin)))
    (is (str/includes? (:answer r) "/drive:\n✓ t-2 server shell — done and checked (closed)\n✓ t-3 terminal — done and checked (closed)"))
    (is (str/includes? (:answer r) "Stopped: Nothing is ready: every bead of the project"))
    (is (true? (:goal-achieved r)) "nothing ready is left, and each bead was closed (byj-zgjx.6)")
    (is (not (str/includes? (:answer r) "Still open under")) "the goal has no epic to say what is open under (byj-yq9)")
    (is (not (.isFile (drive/claims-file dir))) "every claim settled")))

(deftest drive-works-a-profiles-github-issues-until-nothing-is-ready
  ;; byj-m6f: the same loop over GitHub issues, each closed through gh
  (let [{:keys [bin dir]} (setup "loop-gh" {:preset :collaborator :issues [{:tracker :github}]})
        _ (do (issue! bin 7 "OPEN" "the login page" "") (issue! bin 9 "OPEN" "the logout link" ""))
        briefs (atom [])
        r (agent/ask "Work through this project's goal."
                     {:lm {:provider :mock :format :mock
                           :responses (fn [messages]
                                        (let [sys (str (:content (first messages)))]
                                          (if (str/includes? sys "A coding agent just took one turn on a bead")
                                            (json/write-str {:reasoning "r" :status "done" :question "" :summary "done and checked"})
                                            (do (swap! briefs conj (str (:content (second messages))))
                                                (json/write-str {:reasoning "r" :tool-calls [] :answer "Done: built it and ran the tests."})))))}
                      :tree (agent/load-tree "brainyard/loops/drive.edn")
                      :config {:project-dir dir :working-dir dir :drive-tools? true :bd-path bin :gh-path bin}})]
    (is (= 2 (count @briefs)))
    (is (str/includes? (first @briefs) "Work on GitHub issue #7: the login page"))
    (is (some #(str/starts-with? % "issue close 7") (gh-calls bin)))
    (is (some #(str/starts-with? % "issue close 9") (gh-calls bin)))
    (is (str/includes? (:answer r) "/drive:\n✓ #7 the login page — done and checked (closed)\n✓ #9 the logout link — done and checked (closed)"))
    (is (str/includes? (:answer r) "Stopped: Nothing is ready: every GitHub issue of the project is done, blocked or claimed."))
    (is (empty? (calls bin)) "bd is never run")))

(deftest drive-sets-aside-a-bead-it-cannot-finish-and-goes-on
  ;; t-2's turns never finish: three turns, each brief after the first
  ;; carrying what the last ended saying, then set aside; t-3 is worked
  (let [{:keys [bin dir]} (setup "loop-aside" {:preset :collaborator :issues [{:tracker :beads}]})
        briefs (atom [])
        r (agent/ask "Work through this project's goal."
                     {:lm {:provider :mock :format :mock
                           :responses (fn [messages]
                                        (let [sys (str (:content (first messages)))
                                              all (str/join "\n" (map (comp str :content) messages))]
                                          (if (str/includes? sys "A coding agent just took one turn on a bead")
                                            (json/write-str {:reasoning "r" :question ""
                                                             :status (if (str/includes? all "t-2") "retry" "done")
                                                             :summary (if (str/includes? all "t-2") "ran out of steps" "done and checked")})
                                            (let [user (str (:content (second messages)))]
                                              (swap! briefs conj user)
                                              (json/write-str {:reasoning "r" :tool-calls []
                                                               :answer (str "Turn " (count @briefs) " got to step " (count @briefs) ".")})))))}
                      :tree (agent/load-tree "brainyard/loops/drive.edn")
                      :config {:project-dir dir :working-dir dir :drive-tools? true :bd-path bin :gh-path bin}})
        t2 (filterv #(str/includes? % "t-2") @briefs)]
    (is (= 3 (count t2)) "three turns on t-2, no more")
    (is (str/includes? (nth t2 1) "This is turn 2 of the 3") )
    (is (str/includes? (nth t2 1) "The last turn ended saying:\n\nTurn 1 got to step 1."))
    (is (str/includes? (nth t2 2) "Turn 2 got to step 2."))
    (is (some #(= "label add t-2 human" %) (calls bin)))
    (is (some #(str/starts-with? % "close t-3") (calls bin)))
    (is (str/includes? (:answer r) "⏸ t-2 server shell — ran out of steps; set aside after 3 turns"))
    (is (str/includes? (:answer r) "✓ t-3 terminal — done and checked (closed)"))
    (is (str/includes? (:answer r) "Stopped: Nothing is ready: every bead of the project"))
    (is (false? (:goal-achieved r)) "a bead set aside is not done, whatever came after it (byj-zgjx.6)")
    (is (not (.isFile (drive/claims-file dir))) "the bead set aside is no longer recorded")))
