;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.catalog-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.catalog :as catalog]
            [brainyard.json :as json]
            [brainyard.main :as main]))

(defn- fresh-dir [prefix]
  (.getPath (doto (io/file (System/getProperty "java.io.tmpdir") (str prefix "-" (System/nanoTime))) .mkdirs)))

(defn- put [dir rel text]
  (let [f (io/file dir rel)]
    (io/make-parents f)
    (spit f text)))

(defn- project []
  (let [dir (fresh-dir "by-catalog")]
    (put dir ".brainyard/skills/tidy/SKILL.md"
         "---\nname: tidy\ndescription: Tidy the desk before work.\n---\n# Tidy\n\nPut every paper away.\n")
    (put dir ".brainyard/predictors/user/sort.edn"
         (pr-str {:id "user/sort" :strategy :predict :description "Sort a pile."
                  :instructions "Sort the pile."
                  :inputs [[:pile {:desc "the pile"} :string]]
                  :outputs [[:order :string]]}))
    dir))

(defn- config [dir]
  {:project-dir dir :working-dir dir
   :skill-roots [(str dir "/.brainyard/skills")]
   :agent-roots [(str dir "/.brainyard/agents")]
   :default-lm "claude-code/sonnet"})

(deftest each-is-said-to-be-the-projects-the-persons-or-byjs
  ;; byj-2ijm: a program read skills and tools through byj agent try, and
  ;; predictors with no scope at all
  (let [dir (project)
        c (config dir)]
    (testing "skills: the project's and byj's own"
      (let [by-id (into {} (map (juxt :id identity)) (catalog/rows :skill c))]
        (is (= "project" (:scope (get by-id "skill$tidy"))))
        (is (= "Tidy the desk before work." (:description (get by-id "skill$tidy"))))
        (is (every? #(contains? (set catalog/scopes) (:scope %)) (vals by-id)))))
    (testing "one skill in full, by its name or its id, its body too"
      (is (str/includes? (:content (catalog/one :skill c "tidy")) "Put every paper away."))
      (is (= "skill$tidy" (:id (catalog/one :skill c "skill$tidy"))))
      (is (nil? (catalog/one :skill c "no-such"))))
    (testing "tools: a turn's registry, a primitive byj's, a project skill's tool the project's"
      (let [by-id (into {} (map (juxt :id identity)) (catalog/rows :tool c))]
        (is (= "builtin" (:scope (get by-id "read-file"))))
        (is (= "project" (:scope (get by-id "skill$tidy"))))
        (is (not-any? #(str/starts-with? (:id %) "mcp$") (filter #(= "mcp" (:family %)) (vals by-id)))
            "no MCP server is started")))
    (testing "one tool in full: its schema and effects"
      (let [t (catalog/one :tool c "read-file")]
        (is (some? (:input-schema t)))
        (is (some #{"fs/read"} (:effects t)))))
    (testing "an agent's tool is where its agent is defined; a user tool the project's"
      (is (= "project" (catalog/tool-scope "user$tool$x" {})))
      (is (= "user" (catalog/tool-scope "agent$mine" {"mine" "user"})))
      (is (= "project" (catalog/tool-scope "agent$ours" {"ours" "project"})))
      (is (= "builtin" (catalog/tool-scope "agent$explore" {"explore" "builtin"}))))
    (testing "predictors: every bundled one byj's, a user/ one its file's"
      (let [by-id (into {} (map (juxt :id identity)) (catalog/rows :predictor c))]
        (is (= "builtin" (:scope (get by-id "drive/judge"))))
        (is (= "project" (:scope (get by-id "user/sort"))))
        (is (str/ends-with? (:file (get by-id "user/sort")) ".brainyard/predictors/user/sort.edn"))))
    (testing "one predictor in full: instructions and fields"
      (let [p (catalog/one :predictor c "user/sort")]
        (is (= "Sort the pile." (:instructions p)))
        (is (= [{:name "pile" :type "string" :desc "the pile"}] (:inputs p)))
        (is (= "Sort a pile." (:description p)))))))

(deftest byj-skill-tool-and-predictor-on-the-command-line
  (let [dir (project)
        c (config dir)
        run (fn [& args]
              (let [err (java.io.StringWriter.)
                    code (atom nil)
                    opts (main/parse-args (vec args))
                    out (binding [*err* err]
                          (with-out-str (reset! code (#'main/catalog-command (:command opts) opts c))))]
                {:code @code :out out :err (str err)}))]
    (testing "the words are commands, the plurals too"
      (is (= :skill (:command (main/parse-args ["skill"]))))
      (is (= :tool (:command (main/parse-args ["tools"]))))
      (is (= :predictor (:command (main/parse-args ["predictors"])))))
    (testing "--json lists every one; --scope keeps one scope's"
      (let [{:keys [code out]} (run "skill" "--scope" "project" "--json")
            rows (:skills (json/read-str out))]
        (is (= 0 code))
        (is (= ["skill$tidy"] (mapv :id rows)))))
    (testing "--name gives the one"
      (let [{:keys [code out]} (run "predictor" "--name" "user/sort" "--json")]
        (is (= 0 code))
        (is (= "project" (:scope (json/read-str out))))))
    (testing "refused: a bare word, a scope that is not one, one there is not"
      (let [{:keys [code err out]} (run "skill" "tidy")]
        (is (= 2 code))
        (is (str/includes? err "byj skill --name tidy"))
        (is (str/blank? out)))
      (is (= 2 (:code (run "tool" "--scope" "nope"))))
      (is (= 1 (:code (run "tool" "--name" "no-such")))))))
