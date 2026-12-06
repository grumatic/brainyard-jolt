;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.project-connectors-test
  "A project's connectors, the person's own beside the team's (byj-1yz3,
  RFC-013, RFC-017, RFC-024): a local config layer in the project's folder of
  the home, its skills there, an MCP server's own :ask-tools and :hide-tools,
  and `byj mcp set|remove` writing one server into one scope."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agents :as agents]
            [brainyard.config :as config]
            [brainyard.configbox :as configbox]
            [brainyard.json :as json]
            [brainyard.permission :as permission]
            [brainyard.projects :as projects]
            [brainyard.skills :as skills]))

(defn- fresh-dir [name]
  (let [d (io/file "target/project-connectors-test" name)]
    (doseq [f (reverse (file-seq d))] (.delete f))
    (.mkdirs d)
    (.getCanonicalFile d)))

(deftest the-persons-own-config-for-a-project-is-a-layer-over-the-projects
  (let [dir (fresh-dir "local")
        local (config/local-config-file (str dir))]
    (is (= (io/file (projects/own-home (str dir)) "config.edn") local) "in the project's folder of the home")
    (spit (doto (config/config-file dir) io/make-parents) "{:agent {:config {:default-lm \"mock/one\" :mcp-servers {\"team\" {:command \"a\"}}}}}")
    (spit (doto local io/make-parents) "{:agent {:config {:default-lm \"mock/two\" :mcp-servers {\"mine\" {:command \"b\"}}}}}")
    (let [{c :config sources :sources layers :layers files :files} (config/load-config {:working-dir (str dir) :project-dir (str dir)})]
      (is (= "mock/two" (:default-lm c)) "the person's own over the project's")
      (is (= :local (:default-lm sources)))
      ;; the person's own ~/.brainyard may add servers of its own
      (is (every? (set (keys (:mcp-servers c))) ["team" "mine"]) "servers merged entry by entry")
      (is (= {"mine" {:command "b"}} (:mcp-servers (:local layers))))
      (is (some #{(.getPath local)} files)))
    (testing "written by scope, its own snapshots kept apart"
      (let [cfg (:config (config/load-config {:working-dir (str dir) :project-dir (str dir)}))
            r (configbox/set-key! cfg :local :default-lm "mock/three" {:reason "test"})]
        (is (:ok? r) (pr-str r))
        (is (= :local (:scope r)))
        (is (str/includes? (slurp local) "mock/three"))
        (is (not (str/includes? (slurp (config/config-file dir)) "mock/three")) "the project's untouched")))
    (testing "byj config --json says each scope's servers"
      (let [rep (configbox/report (config/load-config {:working-dir (str dir) :project-dir (str dir)}))]
        (is (:local (:files rep)))
        (is (= ["team"] (keys (get-in rep [:layers :mcpServers :project]))))
        (is (= ["mine"] (keys (get-in rep [:layers :mcpServers :local]))))))))

(deftest a-servers-own-spec-hides-and-asks-about-its-tools-never-allows
  (let [cfg {:mcp-servers {"gh" {:command "x" :ask-tools ["create_*"] :hide-tools ["delete_repo"]}}}]
    (testing "hidden: gone from the listing"
      (is (not (agents/visible? cfg "mcp$gh$delete_repo")))
      (is (agents/visible? cfg "mcp$gh$create_issue"))
      (is (agents/visible? cfg "mcp$other$delete_repo") "another server's tool of the same name"))
    (testing "asked: the gate asks, as for :tool-approval-patterns"
      (let [ctx {:config (assoc cfg :permission-mode :ask-each-time)}]
        (is (= :ask (:verdict (permission/tool-verdict "mcp$gh$create_issue" ctx))))
        (is (str/includes? (:why (permission/tool-verdict "mcp$gh$create_issue" ctx)) "mcp$gh$create_*"))
        (is (= :allow (:verdict (permission/tool-verdict "mcp$gh$list_issues" ctx))))
        (is (= :allow (:verdict (permission/tool-verdict "mcp$gh$create_issue" (assoc-in ctx [:config :tool-allow-tools] ["mcp$gh$*"]))))
            "a grant of the person's still wins, as over :tool-approval-patterns")))))

(deftest the-persons-own-skills-for-a-project-are-read-from-its-folder-of-the-home
  (let [dir (fresh-dir "skills")
        own (io/file (projects/own-home (str dir)) "skills" "connector-gh")]
    (spit (doto (io/file own "SKILL.md") io/make-parents) "---\nname: connector-gh\ndescription: gh\n---\n# gh\n")
    (let [rs (skills/roots {:project-dir (str dir)})]
      (is (some #(and (= :local (:scope %)) (= (.getCanonicalPath (io/file own "..")) (.getCanonicalPath (:dir %)))) rs)
          (pr-str rs)))))

(deftest byj-mcp-set-and-remove-write-one-server-into-one-scope
  (let [dir (fresh-dir "mcp-set")
        cfg {:project-dir (str dir) :working-dir (str dir)}
        _ (spit (doto (config/config-file dir) io/make-parents) "{:agent {:config {:mcp-servers {\"team\" {:command \"a\"}}}}}")
        run (fn [opts input]
              (json/read-str (binding [*in* (java.io.BufferedReader. (java.io.StringReader. input))]
                               (with-out-str ((requiring-resolve 'brainyard.main/mcp-command) (merge {:json true} opts) cfg)))))]
    (is (:ok (run {:questions ["set" "mine"] :scope "local"} "{\"command\":\"npx\",\"args\":[\"-y\",\"x\"],\"needs\":[\"T\"],\"headers\":{\"Authorization\":\"Bearer ${T}\"},\"ask-tools\":[\"*\"]}")))
    (let [{c :config layers :layers} (config/load-config cfg)]
      (is (= {:command "npx" :args ["-y" "x"] :needs ["T"] :headers {"Authorization" "Bearer ${T}"} :ask-tools ["*"]}
             (get-in layers [:local :mcp-servers "mine"])))
      (is (every? (set (keys (:mcp-servers c))) ["team" "mine"])))
    (is (:ok (run {:questions ["set" "team2"]} "{\"command\":\"b\"}")) "the project's by default")
    (is (= #{"team" "team2"} (set (keys (:mcp-servers (:project (:layers (config/load-config cfg))))))) "its other servers kept")
    (is (:ok (run {:questions ["remove" "mine"] :scope "local"} "")))
    (is (empty? (:mcp-servers (:local (:layers (config/load-config cfg))))))
    (is (:error (run {:questions ["set" "bad"]} "{\"args\":[]}")) "a spec with no command")
    (is (:error (run {:questions ["set" "x"] :scope "everywhere"} "{\"command\":\"a\"}")))))

(deftest a-guard-combines-across-the-layers-and-is-never-taken-away
  ;; byj-4t9n: the person's own for a project adds a refusal, never removes the team's
  (let [dir (fresh-dir "union")
        user-dir (str (fresh-dir "union-home"))
        local (config/local-config-file (str dir))]
    (spit (doto (config/config-file user-dir) io/make-parents) "{:agent {:config {:tool-deny-tools [\"rm-*\"]}}}")
    (spit (doto (config/config-file dir) io/make-parents)
          "{:agent {:config {:tool-deny-tools [\"bash\"] :denied-paths [\"secrets/\"] :tool-ask-effects #{:fs/write} :permission-mode :ask-each-time}}}")
    (spit (doto local io/make-parents)
          "{:agent {:config {:tool-deny-tools [] :denied-paths [\"mine/\"] :tool-ask-effects #{:process} :permission-mode :auto-approve}}}")
    (let [{c :config} (config/load-config {:working-dir (str dir) :project-dir (str dir) :user-dir user-dir
                                           :overrides {:tool-deny-tools ["flagged"]}})]
      (is (= ["rm-*" "bash" "flagged"] (:tool-deny-tools c)) "the person's [] takes nothing away; a flag adds")
      (is (= ["secrets/" "mine/"] (:denied-paths c)))
      (is (= #{:fs/write :process} (:tool-ask-effects c)))
      (is (= :auto-approve (:permission-mode c)) "a mode still replaces"))
    (testing "the default holds where no layer sets it"
      (is (= (get-in config/config-items [:tool-approval-patterns :default])
             (:tool-approval-patterns (:config (config/load-config {:working-dir (str dir) :project-dir (str dir) :user-dir user-dir}))))))
    (testing "byj config --json says each scope's own value, and that a guard combines"
      (let [rep (configbox/report (config/load-config {:working-dir (str dir) :project-dir (str dir) :user-dir user-dir}))
            item (first (filter #(= "tool-deny-tools" (:key %)) (:items rep)))]
        (is (:combines item))
        (is (= {:user ["rm-*"] :project ["bash"] :local []} (:scopes item)))))))
