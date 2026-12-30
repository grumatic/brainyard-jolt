;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.work-check-test
  "A check run on work somebody else says is done (byj-3ob8, byj-ijm7): what it
  exited with and printed, what may run it, and which command checks a
  delegation."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.work-check :as wc]))

(deftest a-check-is-its-exit-and-last-lines
  (let [ok (wc/run "echo fine" "." 20000)
        bad (wc/run "for i in $(seq 1 100); do echo line $i; done; echo oops >&2; exit 4" "." 20000)
        slow (wc/run "sleep 30" "." 300)]
    (is (= [0 "fine"] ((juxt :exit :tail) ok)))
    (is (= 4 (:exit bad)))
    (is (str/ends-with? (:tail bad) "line 100\noops"))
    (is (= 60 (count (str/split-lines (:tail bad)))))
    (is (:timeout slow))
    (is (= [false true true false false] (map wc/failed? [ok bad slow {:refused "no"} nil])))))

(deftest which-command-checks-a-delegation
  (testing "the task's own, before the project's"
    (is (= {:cmd "a" :from "task"} (wc/delegation-command {:check-command "b"} {:check-command " a " :branch "x"}))))
  (testing "the project's, for work on a branch of its own only"
    (is (= {:cmd "b" :from "project"} (wc/delegation-command {:check-command "b"} {:branch "x"})))
    (is (str/includes? (:why (wc/delegation-command {:check-command "b"} {})) "no branch")))
  (testing "none"
    (is (str/includes? (:why (wc/delegation-command {} {:branch "x"})) "Not checked"))))

(deftest a-delegation-begins-unchecked
  (is (= {:check nil :check-failures 0} (wc/start "") (wc/start nil))
      "a follow-up that names no check keeps the one before")
  (is (= "make t" (:check-command (wc/start " make t ")))))

(deftest a-check-is-asked-for-where-a-command-would-be
  (let [asked (atom [])
        rec (atom {:dir "." :check-command "true"})
        check #(wc/check-delegation {} {:config {:permission-mode :ask-each-time :tool-approval-patterns ["task$run"]}
                                        :permission-fn (fn [q] (swap! asked conj q) {:allowed %})}
                                    "claude$check" @rec (fn [f] (swap! rec f)))]
    (testing "refused by the person: not run, and it says so"
      (is (= "refused" (:result (check false))))
      (is (= ["claude$check"] (map :tool @asked))))
    (testing "allowed: run, and not asked again in the delegation"
      (is (= "passed" (:result (check true))))
      (is (= "passed" (:result (check false))))
      (is (= 2 (count @asked))))))
