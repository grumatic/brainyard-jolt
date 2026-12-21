;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.proposals-test
  "One review gate for every self-improvement kind (byj-gly.249.1)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.config-proposals :as cp]
            [brainyard.configbox :as configbox]
            [brainyard.programs :as programs]
            [brainyard.proposals :as proposals]
            [brainyard.self-improve :as si]
            [brainyard.tool-distill :as td]
            [brainyard.toolbox :as toolbox]
            [brainyard.tools :as tools]))

(defn- fresh-dir [name]
  (let [d (io/file "target/proposals-test" name)]
    (doseq [f (reverse (file-seq d))] (.delete f))
    (.mkdirs d)
    (.getCanonicalPath d)))

(defn- stage-program! [config id pid]
  (let [dir (io/file (programs/proposals-dir config id) pid)]
    (.mkdirs dir)
    (spit (io/file dir "report.edn") (pr-str {:meta {:optimizer "labeled-few-shot"} :best :c1 :best-score 0.8 :zero-shot-score 0.5}))
    (spit (io/file dir "params.edn") (pr-str {:instructions "Answer in one line."}))
    (spit (io/file dir "REVIEW.md") "# Review\nbetter by 0.3")
    (spit (io/file dir "status.edn") (pr-str {:status :pending :staged-hashes (programs/evidence-hashes dir)}))))

(deftest every-kind-waits-in-one-list
  (let [dir (fresh-dir "one-list")
        config {:working-dir dir :project-dir dir}]
    (si/write-proposal! config {:name "list-twice" :skill-md "---\nname: list-twice\n---\n# List twice" :score 0.9
                                :rationale "listed twice"})
    (stage-program! config "react/think-act" "1790000000000")
    (let [ps (proposals/list-all config)]
      (testing "each by KIND/NAME, a program's by its predictor id and proposal"
        (is (= #{"skill/list-twice" "program/react/think-act/1790000000000"} (set (map :id ps))))
        (is (str/includes? (:summary (first (filter #(= :program (:kind %)) ps))) "labeled-few-shot")))
      (testing "and one kind alone"
        (is (= ["skill/list-twice"] (map :id (proposals/list-all config "skill"))))))
    (testing "show reads the draft as it would go live"
      (is (str/includes? (:body (proposals/read-one config "skill/list-twice")) "# List twice"))
      (is (str/includes? (:body (proposals/read-one config "program/react/think-act/1790000000000")) "better by 0.3")))
    (testing "accepting a program's params installs them, by the same path `by programs accept` takes"
      (let [r (proposals/accept! config "program/react/think-act/1790000000000" {})]
        (is (nil? (:error r)) (pr-str r))
        (is (= {:instructions "Answer in one line."} (edn/read-string (slurp (programs/params-file-for config "react/think-act")))))
        (is (empty? (proposals/list-all config "program")) "and it is no longer pending")))
    (testing "rejecting drops a skill proposal"
      (is (= "skill/list-twice" (:id (proposals/reject! config "skill/list-twice"))))
      (is (empty? (proposals/list-all config))))))

(deftest an-id-says-which
  (let [dir (fresh-dir "ids")
        config {:working-dir dir :project-dir dir}]
    (si/write-proposal! config {:name "dup" :skill-md "# dup" :score 0.9})
    (stage-program! config "dup" "1")
    (testing "KIND/NAME, or a bare name one kind has"
      (is (= [:skill "dup"] (proposals/resolve-id config "skill/dup")))
      (is (= [:skill "dup"] (proposals/resolve-id config "dup")))
      (is (= [:program "dup/1"] (proposals/resolve-id config "program/dup/1")))
      (is (= [:program "dup/1"] (proposals/resolve-id config "dup/1"))))
    (testing "nothing, or nothing by that name, is an error that says where to look"
      (is (str/includes? (:error (proposals/resolve-id config "")) "/proposals lists them"))
      (is (str/includes? (:error (proposals/accept! config "nope" {})) "no proposal named 'nope'")))))

(deftest a-proposed-setting-goes-live-through-config-set-and-reverts
  (let [dir (fresh-dir "config")
        config {:working-dir dir :project-dir dir}
        cfg-file (io/file dir ".brainyard" "config.edn")
        written #(get-in (edn/read-string (slurp cfg-file)) [:agent :config :claude-tools?])]
    (io/make-parents cfg-file)
    (spit cfg-file (pr-str {:agent {:config {}}}))
    (testing "a permission key, an undeclared key, a value of the wrong type and the value in force are not staged"
      (is (:error (cp/stage! config {:key :permission-mode :value :auto})))
      (is (:error (cp/stage! config {:key :no-such-key :value true})))
      (is (:error (cp/stage! config {:key :claude-tools? :value "yes"})))
      (is (:error (cp/stage! (assoc config :claude-tools? true) {:key :claude-tools? :value true}))))
    (let [r (cp/stage! config {:key :claude-tools? :value true :signal :unbound-tool :count 2
                               :evidence ["claude$open" "claude$send"]})]
      (is (= "config/claude-tools?" (:id r)) (pr-str r)))
    (testing "it waits in the one list, and shows what the record showed"
      (is (= ["config/claude-tools?"] (map :id (proposals/list-all config "config"))))
      (is (str/includes? (:body (proposals/read-one config "config/claude-tools?")) "claude$open")))
    (testing "a key has one proposal waiting"
      (is (:error (cp/stage! config {:key :claude-tools? :value true}))))
    (testing "accepting writes the project's config.edn through set-key!, a snapshot first"
      (let [r (proposals/accept! config "config/claude-tools?" {})]
        (is (nil? (:error r)) (pr-str r))
        (is (true? (written)))
        (is (string? (:snapshot r)))
        (is (empty? (proposals/list-all config "config")) "and it is no longer pending")))
    (testing "and config$revert puts it back"
      (is (:ok? (configbox/revert! config :project {:steps 1})))
      (is (nil? (written))))))

(deftest a-rejected-setting-is-not-proposed-again
  (let [dir (fresh-dir "config-reject")
        config {:working-dir dir :project-dir dir}]
    (is (:id (cp/stage! config {:key :enable-tool-distillation :value true :signal :repeated-body :count 2})))
    (is (= "config/enable-tool-distillation" (:id (proposals/reject! config "config/enable-tool-distillation"))))
    (is (empty? (proposals/list-all config "config")))
    (testing "the same value for the same key is refused from then on"
      (is (:rejected? (cp/stage! config {:key :enable-tool-distillation :value true}))))
    (testing "and nothing was written"
      (is (not (.exists (io/file dir ".brainyard" "config.edn")))))))

(deftest the-model-sees-and-cannot-decide
  (let [dir (fresh-dir "model")
        config {:working-dir dir :project-dir dir}
        cmds (proposals/commands config)]
    (si/write-proposal! config {:name "list-twice" :skill-md "# List twice" :score 0.9})
    (is (= #{"proposal$list" "proposal$read"} (set (map :name cmds))))
    (is (every? #(= #{:fs/read} (:effects %)) cmds) "reading only")
    (is (= ["skill/list-twice"] (map :id (:proposals ((:fn (first cmds)) {} nil)))))))

;; --- what a person accepts is the evidence that staged it (byj-60wn.5) ------------------

(defn- edit-edn! [f g] (spit f (pr-str (g (edn/read-string (slurp f))))))

(deftest a-program-proposal-is-accepted-with-its-evidence-and-valid-params
  (let [dir (fresh-dir "evidence-program")
        config {:working-dir dir :project-dir dir}
        pdir #(io/file (programs/proposals-dir config "react/think-act") %)
        accept #(proposals/accept! config (str "program/react/think-act/" %) {})]
    (testing "a person's edit of params.edn is what is installed"
      (stage-program! config "react/think-act" "1")
      (spit (io/file (pdir "1") "params.edn") (pr-str {:instructions "Answer in two lines."}))
      (is (nil? (:error (accept "1"))))
      (is (= {:instructions "Answer in two lines."}
             (edn/read-string (slurp (programs/params-file-for config "react/think-act"))))))
    (testing "params edited into no params are refused"
      (stage-program! config "react/think-act" "2")
      (spit (io/file (pdir "2") "params.edn") (pr-str {:demos "not a vector"}))
      (is (str/includes? (:error (accept "2")) "invalid")))
    (testing "a changed report or review, or one added, is refused, and says why"
      (stage-program! config "react/think-act" "3")
      (spit (io/file (pdir "3") "REVIEW.md") "# Review\nbetter by 0.9")
      (let [e (:error (accept "3"))]
        (is (str/includes? e "REVIEW.md has changed since it was staged"))
        (is (str/includes? e "reject it and compile it again")))
      (stage-program! config "react/think-act" "4")
      (spit (io/file (pdir "4") "candidate.edn") (pr-str {:instructions "x"}))
      (is (str/includes? (:error (accept "4")) "candidate.edn was added")))
    (testing "one staged before its evidence was hashed is refused, to be staged again"
      (stage-program! config "react/think-act" "5")
      (edit-edn! (io/file (pdir "5") "status.edn") #(dissoc % :staged-hashes))
      (let [e (:error (accept "5"))]
        (is (str/includes? e "records no hashes of its evidence"))
        (is (str/includes? e "compile it again"))))))

(deftest a-skill-proposal-is-accepted-with-its-evidence-and-an-edited-draft
  (let [dir (fresh-dir "evidence-skill")
        config {:working-dir dir :project-dir dir}
        md "---\nname: list-twice\ndescription: List twice.\n---\n# List twice\n"
        stage! #(si/write-proposal! config {:name % :skill-md md :score 0.9 :rationale "listed twice"})
        meta-f #(io/file (si/proposals-dir config) % "proposal.edn")]
    (testing "staging hashes proposal.edn's fields under a key of their own, :evidence left as it was"
      (si/write-proposal! config {:name "why" :skill-md md :kind :refinement :evidence "it missed a step"})
      (let [m (edn/read-string (slurp (meta-f "why")))]
        (is (= "it missed a step" (:evidence m)))
        (is (= #{:name :kind :evidence :created-ts} (set (keys (:staged-hashes m)))))))
    (testing "a person's edit of SKILL.md is what goes live"
      (stage! "list-twice")
      (spit (io/file (si/proposals-dir config) "list-twice" "SKILL.md") (str md "1. and once more\n"))
      (is (nil? (:error (proposals/accept! config "skill/list-twice" {}))))
      (is (str/includes? (slurp (io/file dir ".brainyard" "skills" "list-twice" "SKILL.md")) "once more")))
    (testing "a SKILL.md edited empty is refused"
      (stage! "empty")
      (spit (io/file (si/proposals-dir config) "empty" "SKILL.md") "")
      (is (str/includes? (:error (proposals/accept! config "skill/empty" {})) "no SKILL.md content")))
    (testing "a changed score or rationale is refused, and says why"
      (stage! "moved")
      (edit-edn! (meta-f "moved") #(assoc % :score 1.0))
      (let [e (:error (proposals/accept! config "skill/moved" {}))]
        (is (str/includes? e "proposal.edn's :score has changed since it was staged"))
        (is (str/includes? e "reject it and propose it again"))))
    (testing "one staged before its evidence was hashed is refused, to be staged again"
      (stage! "old")
      (edit-edn! (meta-f "old") #(dissoc % :staged-hashes))
      (is (str/includes? (:error (proposals/accept! config "skill/old" {})) "records no hashes of its evidence")))))

(deftest a-tool-proposal-is-accepted-with-its-evidence-and-a-draft-that-compiles
  (let [dir (fresh-dir "evidence-tool")
        config {:working-dir dir :project-dir dir}
        reg (toolbox/registry tools/builtin-tools)
        stage! (fn [nm] (td/write-proposal! config {:record {:name nm :description "How many entries a directory has."
                                                             :input-schema [:map [:dir :string]] :output-schema :int
                                                             :body "(fn [{:keys [dir]}] (count (:entries (list-dir {:path dir}))))"}
                                                    :score 0.9 :rationale "counted twice"
                                                    :proof {:status :verified :runs [{:run 1 :matched? true}]}}))
        file #(io/file (td/proposals-dir config) %1 %2)
        accept #(proposals/accept! config (str "tool/" %) {:tools reg})]
    (testing "a person's edit of body.clj is what is written"
      (stage! "count-entries")
      (spit (file "count-entries" "body.clj") "(fn [{:keys [dir]}] (inc (count (:entries (list-dir {:path dir})))))")
      (is (nil? (:error (accept "count-entries"))))
      (is (str/includes? (slurp (io/file dir ".brainyard" "tools" "count-entries.clj")) "(inc")))
    (testing "a body edited into one that does not compile is refused"
      (stage! "broken")
      (spit (file "broken" "body.clj") "(fn [{:keys [dir]}] (no-such-tool {:path dir}))")
      (is (str/includes? (:error (accept "broken")) "does not compile")))
    (testing "and with no tools to compile it against, it is not accepted"
      (stage! "unbound")
      (is (str/includes? (:error (proposals/accept! config "tool/unbound" {})) "accepted in a session")))
    (testing "a changed proof is refused, and says why"
      (stage! "moved")
      (edit-edn! (file "moved" "proposal.edn") #(assoc % :proof {:status :verified :runs []}))
      (let [e (:error (accept "moved"))]
        (is (str/includes? e "proposal.edn's :proof has changed since it was staged"))
        (is (str/includes? e "reject it and propose it again"))))
    (testing "one staged before its evidence was hashed is refused, to be staged again"
      (stage! "old")
      (edit-edn! (file "old" "proposal.edn") #(dissoc % :staged-hashes))
      (is (str/includes? (:error (accept "old")) "records no hashes of its evidence")))))

(deftest a-config-proposal-is-accepted-with-its-evidence-and-a-value-it-may-write
  (let [dir (fresh-dir "evidence-config")
        config {:working-dir dir :project-dir dir}
        cfg-file (io/file dir ".brainyard" "config.edn")
        f (io/file (cp/proposals-dir config) "claude-tools?.edn")
        stage! #(cp/stage! config {:key :claude-tools? :value true :signal :unbound-tool :count 2
                                   :evidence ["claude$open"] :why "it called claude$open"})
        restage! #(do (when (.isFile f) (.delete f)) (stage!))
        accept #(proposals/accept! config "config/claude-tools?" {})]
    (io/make-parents cfg-file)
    (spit cfg-file (pr-str {:agent {:config {}}}))
    (testing "what the record showed is hashed; the value is the draft"
      (restage!)
      (is (= [:count :evidence :signal :why] (sort (keys (:staged-hashes (edn/read-string (slurp f))))))))
    (testing "a value edited into one of the wrong type is refused"
      (edit-edn! f #(assoc % :value "yes"))
      (is (str/includes? (:error (accept)) "not written")))
    (testing "changed evidence is refused, and says why"
      (restage!)
      (edit-edn! f #(assoc % :count 9))
      (let [e (:error (accept))]
        (is (str/includes? e "its :count has changed since it was staged"))
        (is (str/includes? e "must be staged again"))))
    (testing "one staged before its evidence was hashed is refused, to be staged again"
      (restage!)
      (edit-edn! f #(dissoc % :staged-hashes))
      (is (str/includes? (:error (accept)) "records no hashes of its evidence")))
    (testing "a person's edit of the value is what is written"
      (restage!)
      (edit-edn! f #(assoc % :value false))
      (is (nil? (:error (accept))))
      (is (false? (get-in (edn/read-string (slurp cfg-file)) [:agent :config :claude-tools?]))))))
