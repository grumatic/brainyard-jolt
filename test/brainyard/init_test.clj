;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.init-test
  "/init (RFC-040): the check of a machine and a project, on stand-in tools on
  a PATH of the test's own and projects of the test's own."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agent :as agent]
            [brainyard.config :as config]
            [brainyard.effect :as fx]
            [brainyard.loop-author :as loop-author]
            [brainyard.init :as init]
            [brainyard.trajectory :as trajectory]
            [brainyard.version :as version]
            [brainyard.json :as json]))

(defn- fresh-dir [name]
  (let [d (io/file "target/init-test" name)]
    ;; rm, not File.delete over file-seq: that walks into a symlinked
    ;; directory and leaves the link behind
    (fx/sh {:out :string :err :string} "rm" "-rf" (.getPath d))
    (.mkdirs d)
    (.getCanonicalPath d)))

(defn- tool!
  "An executable `name` in `bin` that runs `script` (bash)."
  [bin name script]
  (let [f (io/file bin name)]
    (spit f (str "#!/bin/bash\n" script "\n"))
    (.setExecutable f true)
    (.getCanonicalPath f)))

(defn- listing [dir]
  ;; a turn's own trajectory under .brainyard/sessions is not a write of /init's
  (into (sorted-map) (for [f (file-seq (io/file dir))
                           :when (and (.isFile f) (not (str/includes? (.getPath f) "/.brainyard/sessions/")))]
                       [(.getPath f) (slurp f)])))

(defn- version-of
  "`init/version-of` with a bound six suites' load does not outrun: a stand-in
  script once took longer than its 5 s to start (byj-gly.432). Each one here
  answers at once, so the bound costs nothing."
  [exe argv]
  (init/version-of exe argv {:timeout-ms 60000}))

(def ^:private agents-md-on
  "The config that has /init, profile$edit and byj profile write put
  brainyard's blocks in AGENTS.md, as they did before :agents-md-profile?
  (byj-2x32)."
  {:agents-md-profile? true})

(deftest a-tool-is-found-with-its-version-or-said-how-to-install
  (let [bin (fresh-dir "bin")]
    (tool! bin "tmux" "[ \"$1\" = -V ] && echo 'tmux 3.6a' || exit 1")
    (tool! bin "bd" "echo 'bd version 1.3.0 (Homebrew)'")
    (tool! bin "jolt" "echo 'jolt v0.8.15'")
    (tool! bin "quiet" "true")
    (testing "found on the PATH given, by a scan"
      (is (= (str bin "/tmux") (init/on-path "tmux" bin)))
      (is (nil? (init/on-path "nope" bin))))
    (testing "the version is the first version-like token, read with the tool's own flag"
      (is (= "3.6a" (version-of (str bin "/tmux") ["-V"])))
      (is (= "1.3.0" (version-of (str bin "/bd") ["--version"])))
      (is (= "0.8.15" (version-of (str bin "/jolt") ["--version"])))
      (is (nil? (version-of (str bin "/quiet") ["--version"])) "one that says nothing has none"))
    (testing "a missing tool is reported with the install hints for the platform, and nothing more"
      (let [t (init/tool-status {:name "codex" :command "codex" :need :optional :for "x"
                                 :install {:macos ["brew install --cask codex"] :linux ["npm i -g @openai/codex"]}}
                                {:path bin :plat :linux})]
        (is (= {:name "codex" :command "codex" :need :optional :for "x" :available? false
                :install ["npm i -g @openai/codex"]}
               t))))
    (testing "a found one carries its path and version"
      (is (= [true "3.6a"] ((juxt :available? :version)
                            (init/tool-status {:name "tmux" :command "tmux" :version ["-V"]} {:path bin})))))
    (testing "every requirement names its command, need, purpose, and a hint for macOS"
      (doseq [r @init/requirements]
        (is (every? r [:name :command :version :need :for]) (:name r))
        (is (#{:required :feature :optional} (:need r)) (:name r))
        (is (seq (get-in r [:install :macos])) (:name r))))))

(deftest a-tool-that-says-how-to-ask-is-checked-signed-in
  ;; a requirement's :signed-in is how to ask the tool: exit 0 is signed in
  ;; (RFC-040); none of byj's own requirements names another program's
  ;; binary (byj-ahf.7)
  (let [bin (fresh-dir "bin-signed")
        req {:name "probe" :command "probe" :version ["version"] :need :optional :for "x" :signed-in ["whoami"]}]
    (tool! bin "probe" "case \"$1\" in version) echo 'probe 0.1.0';; whoami) exit 0;; esac")
    (let [s (init/tool-status req {:path bin})]
      (is (= [true "0.1.0" true] ((juxt :available? :version :signed-in?) s)))
      (is (str/includes? (init/report-text {:tools [s] :project {}}) "probe 0.1.0, signed in")))
    (tool! bin "probe" "case \"$1\" in version) echo 'probe 0.1.0';; whoami) exit 1;; esac")
    (let [s (init/tool-status req {:path bin})]
      (is (false? (:signed-in? s)))
      (is (str/includes? (init/report-text {:tools [s] :project {}}) "not signed in — probe login")))
    (testing "missing, an optional one is never a failure, and nothing is asked"
      (let [s (init/tool-status req {:path (fresh-dir "bin-none")})]
        (is (false? (:available? s)))
        (is (not (contains? s :signed-in?)))))
    (testing "byj's requirements name no program built on byj"
      (is (empty? (filter #(re-find #"^byj-" (:name %)) @init/requirements))))))

(deftest a-version-is-asked-once-per-file
  (let [bin (fresh-dir "bin-counted")
        runs (io/file bin "runs")
        script #(str "echo x >> " (.getPath runs) "\necho 'counted " % "'")
        exe (tool! bin "counted" (script "1.0.0"))
        ran #(count (str/split-lines (slurp runs)))]
    (is (= "1.0.0" (version-of exe ["--version"])))
    (is (= "1.0.0" (version-of exe ["--version"])))
    (is (= 1 (ran)) "the second ask is answered from the first (byj-gly.382)")
    (testing "an upgrade replaces the file, and the new one is asked"
      (Thread/sleep 5)
      (tool! bin "counted" (script "2.0.0"))
      (.setLastModified (io/file exe) (+ 2000 (.lastModified (io/file exe))))
      (is (= "2.0.0" (version-of exe ["--version"])))
      (is (= 2 (ran))))))

(deftest the-check-only-reads
  (let [bin (fresh-dir "bin-check")
        project (fresh-dir "project")
        bd-log (str bin "/bd.log")]
    (tool! bin "git" "exec /usr/bin/git \"$@\"")
    (tool! bin "bd" (str "echo \"$*\" >> " bd-log "\n"
                         "case \"$1 $2\" in\n"
                         "  'setup claude') echo '✓ Project hooks installed'; echo '⚠ Claude Code integration installed but stale: AGENTS.md';;\n"
                         "  'setup codex') echo '✓ ok';;\n"
                         "  *) echo 'bd version 1.3.0';;\n"
                         "esac"))
    (tool! bin "codex" "echo 'codex-cli 0.159.2'")
    (spit (io/file project "AGENTS.md") "# Agent Instructions\n")
    (spit (io/file project "CLAUDE.md") "# Project instructions\n\n@AGENTS.md\n")
    (spit (io/file project ".gitignore") "target/\n")
    (spit (doto (io/file project ".brainyard" ".gitignore") io/make-parents) ".env\nsessions/\n")
    (.mkdirs (io/file project ".beads"))
    (doseq [[root skill] [[".agents/skills" "beads"] [".claude/skills" "mine"]]]
      (.mkdirs (io/file project root skill))
      (spit (io/file project root skill "SKILL.md") (str "---\nname: " skill "\n---\n")))
    (.mkdirs (io/file project ".agents/skills/not-a-skill"))
    (let [before (listing project)
          r (init/check {} {:dir project :path bin})
          p (:project r)]
      (testing "the project: its instruction files, beads with bd's own word on it, its skills, .gitignore"
        (is (= [true true true true] ((juxt :agents-md? :claude-md? :claude-imports? :beads?) p)))
        (is (true? (:git? p)) "inside this repository, as git says, though it has no .git of its own")
        (is (true? (:gitignored? p)))
        (is (= {:claude false :codex true} (update-vals (:bd-setup p) :ok?)) "stale is not ok")
        (is (str/includes? (get-in p [:bd-setup :claude :said]) "installed but stale"))
        (is (= [".claude/mine" ".agents/beads"] (:skills p))))
      (testing "the tools: found, or missing with how to install — required ones listed apart"
        (is (= ["tmux" "ttyd" "claude" "gh"] (map :name (remove :available? (:tools r)))))
        (is (= [] (:missing-required r)))
        (is (str/includes? (:text r) "✗ tmux — missing"))
        (is (str/includes? (:text r) "nothing is installed by this check"))
        (is (str/includes? (:text r) "bd setup claude: needs attention")))
      (testing "and nothing was written: not a file in the project, and bd asked only to check"
        (is (= before (listing project)))
        (is (every? #(or (str/ends-with? % "--check") (= "--version" %)) (str/split-lines (slurp bd-log))))))
    (testing "a CLAUDE.md that does not import AGENTS.md; a .gitignore that keeps .brainyard/ from git"
      (is (false? (init/imports-agents-md? "see AGENTS.md")))
      (is (true? (init/imports-agents-md? "x\n@./AGENTS.md\n")))
      (is (nil? (init/ignores-brainyard ".brainyard-old/\n")))
      (is (nil? (init/ignores-brainyard "target/\n.brainyard/.env\n")))
      (doseq [t ["/.brainyard\n" ".brainyard/\n" ".brainyard/*\n!.brainyard/profile.edn\n!.brainyard/deps.edn\n"]]
        (is (= :ignored (init/ignores-brainyard t)) t)))
    (testing "a required tool missing is said so"
      (is (= ["git" "bd"] (:missing-required (init/check {} {:dir project :path (fresh-dir "empty-bin")})))))))

;; --- writing the starting files (byj-gly.309.3) ------------------------------------------

(deftest brainyard-is-the-repositorys-but-for-what-is-not
  ;; byj-84c.6: what byj's runs leave is kept in the project's folder of the
  ;; home (RFC-016's second revision), so .brainyard/ holds what the
  ;; repository shares; .brainyard/.gitignore names what is not
  (let [git #(fx/sh {:dir %1 :out :string :err :string} "git" "check-ignore" "-q" %2)
        ignored? #(zero? (:exit (git %1 %2)))]
    (testing "a new project: .brainyard/ is the repository's, but for its secrets and an older byj's leavings"
      (let [project (fresh-dir "gitignore-new")]
        (fx/sh {:dir project :out :string :err :string} "git" "init" "-q")
        (init/scaffold {} {:dir project})
        (is (= "# this machine's secrets, never the repository's: byj keeps its own in ~/.brainyard (byj env)\n.env\n"
               (slurp (io/file project ".gitignore")))
            "made to name the project's .env, the application's (byj-o2mg)")
        (is (ignored? project ".env"))
        (doseq [f [".brainyard/config.edn" ".brainyard/profile.edn" ".brainyard/deps.edn" ".brainyard/loops/react.edn"
                   ".brainyard/agents/a.edn" ".brainyard/programs/p.edn" ".brainyard/programs/react/think-act.edn"
                   ".brainyard/tools/t.edn" ".brainyard/skills/s/SKILL.md" ".brainyard/loops/tasks/s.cases.edn"]]
          (is (not (ignored? project f)) f))
        (doseq [f [".brainyard/.env" ".brainyard/handovers/h.md" ".brainyard/sessions/x/session.edn"
                   ".brainyard/deps-local.edn" ".brainyard/logs/events.log" ".brainyard/loops/proposals/p.edn"
                   ".brainyard/worktrees/bd-x/a.txt" ".brainyard/loops/tasks/s.edn"
                   ".brainyard/programs/react/think-act/proposals/1/REVIEW.md" ".brainyard/programs/p/datasets/d.edn"
                   ".brainyard/tools/proposals/x/tool.edn" ".brainyard/skills/proposals/x/SKILL.md"
                   ".brainyard/exam-kits/k/hidden/brief.md"]]
          (is (ignored? project f) f))
        (is (= :current (init/gitignore-state project)))))
    (testing "an earlier /init's lines are taken out of .gitignore, the person's kept"
      (doseq [[old after] [["target/\n# brainyard's per-project state (sessions, logs, config), but for its profile and dependencies\n.brainyard/*\n!.brainyard/profile.edn\n!.brainyard/deps.edn\n\n*.log\n"
                            "target/\n\n*.log\n\n# this machine's secrets, never the repository's: byj keeps its own in ~/.brainyard (byj env)\n.env\n"]
                           ["target/\n# brainyard's per-project state (sessions, logs, config)\n.brainyard/\n\n*.log\n"
                            "target/\n\n*.log\n\n# this machine's secrets, never the repository's: byj keeps its own in ~/.brainyard (byj env)\n.env\n"]]]
        (let [project (fresh-dir "gitignore-old")]
          (fx/sh {:dir project :out :string :err :string} "git" "init" "-q")
          (spit (io/file project ".gitignore") old)
          (is (= :ignored (init/gitignore-state project)))
          (let [l (some #(when (= :gitignore (:id %)) %) (init/project-checks (init/project-status project)))]
            (is (= [false ".gitignore keeps it from git: /init takes .brainyard/* out and names .env in .brainyard/.gitignore"]
                   ((juxt :ok :detail) l))))
          (init/scaffold {} {:dir project})
          (is (= after (slurp (io/file project ".gitignore"))))
          (is (not (ignored? project ".brainyard/profile.edn")))
          (is (= :current (init/gitignore-state project)))
          (is (every? #{:unchanged} (map :action (filter #(#{".gitignore" ".brainyard/.gitignore"} (:path %)) (init/plan-writes project))))
              "a second run writes nothing"))))))

(deftest a-second-run-changes-nothing
  (let [project (fresh-dir "fresh")]
    (testing "a dry run says what it would write, and writes nothing"
      (let [r (init/scaffold agents-md-on {:dir project :dry-run true})]
        (is (= [:create :create :create :create] (map :action (:writes r))) "a .gitignore made to name .env (byj-o2mg)")
        (is (str/includes? (:text r) "AGENTS.md: would be created"))
        (is (empty? (listing project)))))
    (testing "a new project gets every file, from the templates"
      (let [r (init/scaffold agents-md-on {:dir project})]
        (is (= [["AGENTS.md" :create] ["CLAUDE.md" :create] [".brainyard/.gitignore" :create] [".gitignore" :create]]
               (map (juxt :path :action) (:writes r))))
        (is (nil? (:snapshot r)) "nothing was there to keep"))
      (is (init/imports-agents-md? (slurp (io/file project "CLAUDE.md"))))
      (is (init/gitignore-ok? project))
      (is (= ["BRAINYARD:project" "BRAINYARD"] (map first (init/marked-blocks (slurp (io/file project "AGENTS.md")))))
          "the project's section a placeholder until a draft replaces it"))
    (testing "run again, it writes nothing"
      (let [before (listing project)
            r (init/scaffold agents-md-on {:dir project})]
        (is (every? #{:unchanged} (map :action (:writes r))))
        (is (nil? (:snapshot r)))
        (is (= before (listing project)))))))

(deftest skills-are-linked-for-claude-code
  (let [project (fresh-dir "skills-links")]
    (doseq [n ["a" "b" "c"]]
      (.mkdirs (io/file project ".agents/skills" n))
      (when-not (= n "c") (spit (io/file project ".agents/skills" n "SKILL.md") "---\n")))
    (.mkdirs (io/file project ".claude/skills/b"))
    (testing "each skill under .agents/skills without one of its name under .claude/skills is linked; a real one is left"
      (is (= [".claude/skills/a"] (map :path (init/skill-links project))) "c has no SKILL.md, b is there already")
      (let [r (init/scaffold {} {:dir project})]
        (is (str/includes? (:text r) ".claude/skills/a: created — a link to ../../.agents/skills/a, for Claude Code"))
        (is (.isFile (io/file project ".claude/skills/a/SKILL.md")))
        (is (.isDirectory (io/file project ".claude/skills/b")))))
    (testing "and again: nothing more to link"
      (is (empty? (init/skill-links project))))))

(deftest only-the-brainyard-block-is-written
  (let [project (fresh-dir "existing")
        mine "# Our rules\n\nNever deploy on Fridays.\n\n<!-- BEGIN BEADS INTEGRATION v:1 -->\nbd's own\n<!-- END BEADS INTEGRATION -->\n"
        agents #(slurp (io/file project "AGENTS.md"))]
    (spit (io/file project "AGENTS.md") mine)
    (spit (io/file project "CLAUDE.md") "Read the docs.\n")
    (spit (io/file project ".gitignore") "target/\n")
    (let [r (init/scaffold agents-md-on {:dir project})]
      (testing "the person's text and bd's block are kept as they were; brainyard's block is added"
        (is (str/starts-with? (agents) (str/trimr mine)))
        (is (= ["BRAINYARD"] (map first (init/marked-blocks (agents))))))
      (testing "the import added to a CLAUDE.md without it, and .env named in .brainyard/.gitignore"
        (is (= "Read the docs.\n\n@AGENTS.md\n" (slurp (io/file project "CLAUDE.md"))))
        (is (= "target/\n\n# this machine's secrets, never the repository's: byj keeps its own in ~/.brainyard (byj env)\n.env\n"
               (slurp (io/file project ".gitignore")))
            "the person's own kept, the project's .env named after it (byj-o2mg)")
        (is (init/gitignore-ok? project)))
      (testing "what was there is kept in a snapshot first"
        (is (= mine (slurp (io/file (:snapshot r) "AGENTS.md"))))
        (is (= "Read the docs.\n" (slurp (io/file (:snapshot r) "CLAUDE.md"))))))
    (testing "an edit inside brainyard's block is rewritten; one outside it stays"
      (spit (io/file project "AGENTS.md")
            (-> (agents) (str/replace "Never deploy on Fridays." "Never deploy on Mondays.")
                (str/replace "## Working here with brainyard" "## Edited by hand")))
      (init/scaffold agents-md-on {:dir project})
      (is (str/includes? (agents) "Never deploy on Mondays."))
      (is (str/includes? (agents) "## Working here with brainyard"))
      (is (not (str/includes? (agents) "## Edited by hand"))))
    (testing "the project's own section, agent$init's draft, in a block of its own before brainyard's"
      (init/scaffold agents-md-on {:dir project :notes "## This project\n\nBuild with make."})
      (is (= ["BRAINYARD:project" "BRAINYARD"] (map first (init/marked-blocks (agents)))))
      (init/scaffold agents-md-on {:dir project :notes "## This project\n\nBuild with just."})
      (is (str/includes? (agents) "Build with just."))
      (is (not (str/includes? (agents) "Build with make.")) "replaced, not added again")
      (is (str/includes? (agents) "bd's own"))
      (testing "and a run with no draft leaves the draft, never the placeholder over it"
        (init/scaffold agents-md-on {:dir project})
        (is (str/includes? (agents) "Build with just."))
        (is (not (str/includes? (agents) "drafts this block from the repository")))))))

;; --- a block a newer byj wrote (byj-y3s) -----------------------------------------------------

(deftest a-block-a-newer-byj-wrote-is-left
  (let [project (fresh-dir "newer-byj")
        agents #(slurp (io/file project "AGENTS.md"))
        older-words #(str/replace % "is the repository's, shared and committed" "holds brainyard's state")]
    (testing "a block is written naming the byj that wrote it"
      (binding [init/*byj-version* "v0.3.22"]
        (init/scaffold agents-md-on {:dir project}))
      (is (= "v0.3.22" (init/block-writer (second (second (init/marked-blocks (agents)))))))
      (is (nil? (init/block-writer (second (first (init/marked-blocks (agents)))))) "the project's block is the draft's"))
    (testing "a later byj with the same words leaves the block, its line too"
      (binding [init/*byj-version* "v0.3.23-4-gabc1234"]
        (is (every? #{:unchanged} (map :action (:writes (init/scaffold agents-md-on {:dir project}))))))
      (is (= "v0.3.22" (init/block-writer (agents)))))
    (testing "a block with other words, by a newer byj, is left, and the run says so"
      (spit (io/file project "AGENTS.md") (str/replace (older-words (agents)) "v0.3.22" "v0.3.25"))
      (let [before (agents)
            r (binding [init/*byj-version* "v0.3.24-9-gf79010e"] (init/scaffold agents-md-on {:dir project}))]
        (is (= before (agents)))
        (is (= [{:block "BRAINYARD" :by "v0.3.25"}] (:kept (first (:writes r)))))
        (is (str/includes? (:text r) "its BRAINYARD block left as byj v0.3.25 wrote it: this byj (v0.3.24-9-gf79010e) is older"))))
    (testing "by an older byj, or with no line (a byj before this one, a person), it is written again, naming this byj"
      (doseq [[was v] [["<!-- byj v0.3.25 wrote" "<!-- byj v0.3.21 wrote"] [#"<!-- byj v0.3.25 wrote[^\n]*\n" ""]]]
        (spit (io/file project "AGENTS.md") (str/replace (agents) was v))
        (binding [init/*byj-version* "v0.3.24"] (init/scaffold agents-md-on {:dir project}))
        (is (str/includes? (agents) "is the repository's, shared and committed"))
        (is (= "v0.3.24" (init/block-writer (agents))))
        (spit (io/file project "AGENTS.md") (str/replace (older-words (agents)) "v0.3.24" "v0.3.25"))))
    (testing "a byj that is no tag's (dev) writes it with no line, as before"
      (binding [init/*byj-version* nil]
        (with-redefs [version/version (constantly "dev")]
          (init/scaffold agents-md-on {:dir project})))
      (is (str/includes? (agents) "is the repository's, shared and committed"))
      (is (nil? (init/block-writer (agents)))))
    (testing "versions: a tag's numbers, then the commits past it"
      (is (init/later? "v0.3.21-9-gf79010e" "v0.3.21"))
      (is (init/later? "v0.3.22" "v0.3.21-9-gf79010e"))
      (is (not (init/later? "v0.3.21" "v0.3.21")))
      (is (not (init/later? "dev" "v0.3.21")))
      (is (not (init/later? "v0.3.21" nil))))))

;; --- beads, by bd (byj-gly.309.4) --------------------------------------------------------

(defn- fake-bd
  "A stand-in for bd: `init` makes .beads/, puts its block in CLAUDE.md as bd
  does in one that does not import AGENTS.md (and here, in one that does, to
  see it removed), and commits its own files; `setup R --check` says stale
  until `setup R` has run. Every call logged."
  [bin log]
  (tool! bin "bd" (str "echo \"$*\" >> " log "\n"
                       "case \"$1\" in\n"
                       "  init) mkdir -p .beads .agents/skills/beads && echo db > .beads/metadata.json && echo '---' > .agents/skills/beads/SKILL.md\n"
                       "        printf '\\n<!-- BEGIN BEADS INTEGRATION v:1 -->\\n## Beads\\n<!-- END BEADS INTEGRATION -->\\n' >> CLAUDE.md\n"
                       "        git add .beads CLAUDE.md && git -c user.name=t -c user.email=t@x.invalid commit -qm 'bd init: initialize beads issue tracking'; echo initialized;;\n"
                       "  setup) if [ \"$3\" = --check ]; then [ -f .beads/setup-$2 ] && echo '✓ installed' || echo '⚠ installed but stale'\n"
                       "         else touch .beads/setup-$2; echo \"✓ $2 integration installed\"; fi;;\n"
                       "esac")))

(deftest beads-is-set-up-by-bd
  (let [bin (fresh-dir "bin-bd")
        log (str bin "/bd.log")
        project (fresh-dir "beads-project")
        calls #(vec (str/split-lines (slurp log)))]
    (tool! bin "git" "exec /usr/bin/git \"$@\"")
    (fake-bd bin log)
    (spit (io/file project "CLAUDE.md") "@AGENTS.md\n")
    (fx/sh {:dir project :out :string :err :string} "git" "init" "-q")
    (fx/sh {:dir project :out :string :err :string} "git" "-c" "user.name=t" "-c" "user.email=t@x.invalid" "commit" "-q" "--allow-empty" "-m" "start")
    (testing "no bd: nothing is run, and it says why"
      (is (= {:skipped "bd is not installed" :done false}
             (select-keys (init/beads {} {:dir project :path (fresh-dir "no-bd")}) [:skipped :done])))
      (is (not (.exists (io/file project ".beads")))))
    (let [r (init/beads {} {:dir project :path bin :prefix "demo" :codex? false})]
      (testing "bd init, non-interactive, with the prefix; then bd's Claude Code setup, as its check asked"
        (is (= [{:argv "bd init --non-interactive --init-if-missing --prefix demo" :ok? true}
                {:argv "bd setup claude" :ok? true}]
               (:ran r)))
        (is (true? (:done r)) "all of it went through (byj-zgjx.6)")
        (is (= ["init --non-interactive --init-if-missing --prefix demo" "setup claude --check" "setup claude"] (calls))))
      (testing "the block bd put in a CLAUDE.md that imports AGENTS.md is removed"
        (is (= "@AGENTS.md\n" (slurp (io/file project "CLAUDE.md"))))
        (is (str/includes? (:text r) "bd's block removed from CLAUDE.md")))
      (testing "bd's skill linked where Claude Code reads skills (byj-gly.309.9)"
        (is (= [".claude/skills/beads"] (:links r)))
        (is (= "../../.agents/skills/beads"
               (str (java.nio.file.Files/readSymbolicLink (.toPath (io/file project ".claude/skills/beads"))))))
        (is (.isFile (io/file project ".claude/skills/beads/SKILL.md"))))
      (testing "the commit bd made of its own files is said"
        (is (= 1 (count (:commits r))))
        (is (str/includes? (:text r) "bd committed its own files"))))
    (testing "run again: bd is only asked to check — init is not run over .beads/"
      (spit log "")
      (let [r (init/beads {} {:dir project :path bin :codex? true})]
        (is (= [{:argv "bd setup codex" :ok? true}] (:ran r)) "codex installed now: its setup, which was missing")
        (is (= ["setup claude --check" "setup codex --check" "setup codex"] (calls)))
        (is (empty? (:commits r))))
      (spit log "")
      (is (str/includes? (:text (init/beads {} {:dir project :path bin :codex? true})) "already in place"))
      (is (every? #(str/ends-with? % "--check") (calls))))
    (testing "a bd command that fails leaves it not done (byj-zgjx.6)"
      (let [bad (fresh-dir "bin-bd-bad")]
        (tool! bad "git" "exec /usr/bin/git \"$@\"")
        (tool! bad "bd" "echo 'database is locked' >&2; exit 1")
        (is (false? (:done (init/beads {} {:dir project :path bad :codex? false}))))))
    (testing "bd's blocks removed, and only those"
      (is (= "a\n\nc\n" (init/remove-beads-blocks "a\n\n<!-- BEGIN BEADS INTEGRATION v:1 -->\nb\n<!-- END BEADS INTEGRATION -->\n\nc\n"))))))

;; byj-7k4n: brainyard-apps' onboarding lets the person keep a project's issues
;; in GitHub, Linear or Jira; /init then added beads all the same
(deftest no-beads-where-the-profile-keeps-its-issues-elsewhere
  (let [bin (fresh-dir "bin-bd-elsewhere")
        log (str bin "/bd.log")
        project (fresh-dir "beads-elsewhere")
        profile! #(do (.mkdirs (io/file project ".brainyard"))
                      (spit (io/file project ".brainyard" "profile.edn") (pr-str (merge {:profile/version 1 :preset :collaborator} %))))
        agents #(slurp (io/file project "AGENTS.md"))
        beads-line #(some (fn [l] (when (= :beads (:id l)) l)) (init/project-checks (init/project-status project)))]
    (tool! bin "git" "exec /usr/bin/git \"$@\"")
    (fake-bd bin log)
    (fx/sh {:dir project :out :string :err :string} "git" "init" "-q")
    (profile! {:issues [{:tracker :github :github-repo "o/r"} {:tracker :linear}]})
    (testing "bd is not run: no .beads/, and it says why"
      (let [r (init/beads {} {:dir project :path bin :prefix "demo" :codex? false})]
        (is (= "the profile keeps its issues in GitHub Issues, Linear" (:skipped r)))
        (is (str/includes? (:text r) "Beads not set up: the profile keeps its issues in GitHub Issues, Linear"))
        (is (not (.exists (io/file log))))
        (is (not (.exists (io/file project ".beads"))))))
    (testing "AGENTS.md, its profile block too, says nothing of beads or bd"
      (init/scaffold agents-md-on {:dir project})
      (is (not (re-find #"(?i)\bbeads?\b|\bbd\b" (agents))) (agents))
      (is (str/includes? (agents) "- New here? `/help` lists the session's commands"))
      (is (str/includes? (agents) "Issues are tracked in GitHub Issues (o/r) and Linear."))
      (is (str/includes? (agents) "- filing issues for work inside the scope"))
      (is (= :current (get-in (init/project-status project) [:profile :block])) "the check holds the block to the profile"))
    (testing "the check says beads is not used, a note, not a ✗"
      (is (= {:ok nil :text "beads: not used — the profile keeps its issues in GitHub Issues, Linear"}
             (select-keys (beads-line) [:ok :text]))))
    (testing "a profile naming no tracker at all keeps beads out too"
      (profile! {:issues []})
      (is (= {:skipped "the profile names no issue tracker" :done true}
             (select-keys (init/beads {} {:dir project :path bin :codex? false}) [:skipped :done]))
          "nothing to set up is nothing left undone")
      (is (not (.exists (io/file log)))))
    (testing "a draft of the profile again keeps where it says the issues are kept"
      (profile! {:issues [{:tracker :linear}]})
      (init/write-profile agents-md-on {:permission-fn (constantly {:allowed true})}
                          {:dir project :path bin :goal "A web workspace." :preset "collaborator" :issues "server shell"})
      (is (= [{:tracker :linear}] (:issues (edn/read-string (slurp (io/file project ".brainyard" "profile.edn"))))))
      (is (not (.exists (io/file log))) "no bead filed"))
    (testing "a profile that names beads, or none that says, keeps beads as before"
      (profile! {:issues [{:tracker :beads} {:tracker :github}]})
      (is (nil? (init/beads-elsewhere project)))
      (profile! {})
      (is (nil? (init/beads-elsewhere project)))
      (init/scaffold agents-md-on {:dir project})
      (is (str/includes? (agents) "New here? `bd ready` lists what to start on"))
      (is (= ["init --non-interactive --init-if-missing"] (take 1 (str/split-lines (do (init/beads {} {:dir project :path bin :codex? false}) (slurp log))))))
      (is (.isDirectory (io/file project ".beads"))))
    (testing "a .beads/ already there is kept as it is, whatever the profile says"
      (profile! {:issues [{:tracker :github}]})
      (is (nil? (init/beads-elsewhere project))))))

;; --- agent$init: the loop, and installing (byj-gly.309.5) --------------------------------

(deftest installing-asks
  (let [bin (fresh-dir "bin-install")
        log (str bin "/brew.log")
        asked (atom [])
        ask (fn [answer] {:permission-fn (fn [req] (swap! asked conj (:display req)) answer)})
        ;; brew's hints, on any platform: Linux's are apt's, which only a
        ;; person runs (byj-ahf.29); the version asked with the bound the
        ;; suite's load does not outrun, as `version-of` above (byj-s4qc)
        install #(with-redefs [init/platform (constantly :macos)
                               init/version-timeout-ms 60000]
                   (init/install {} %1 {:tools %2 :path bin}))]
    (tool! bin "brew" (str "echo \"$*\" >> " log "; [ \"$HOMEBREW_NO_AUTO_UPDATE\" = 1 ] || exit 9"))
    (tool! bin "git" "echo 'git version 2.50.1'")
    (testing "headless: nothing is run, and the command is given"
      (let [r (install {} "tmux")]
        (is (str/includes? (:text r) "tmux: not installed (there is no person to ask in this run) — to install it: brew install tmux"))
        (is (not (.exists (io/file log))))))
    (testing "a no: nothing is run"
      (install (ask {:denied true :reason "not now"}) "tmux")
      (is (= ["install tmux with `brew install tmux`"] @asked))
      (is (not (.exists (io/file log)))))
    (testing "a yes: installed with the package manager, asking nothing of its own"
      (let [r (install (ask {:allowed true}) ["tmux"])]
        (is (= ["tmux"] (:installed r)))
        (is (true? (:done r)))
        (is (= "install tmux\n" (slurp log)))))
    (testing "one installed already, one unknown, and one only the person can run, are only said"
      (reset! asked [])
      (let [r (install (ask {:allowed true}) "git, nope claude")]
        (is (empty? @asked))
        (is (str/includes? (:text r) "git: already installed (2.50.1)"))
        (is (empty? (:installed r)) "one there before is not said installed")
        (is (false? (:done r)))
        (is (true? (:done (install {} "git"))) "there already is as asked")
        (is (str/includes? (:text r) "nope: not one of the tools /init knows"))
        (is (str/includes? (:text r) "claude: run it yourself — curl -fsSL https://claude.ai/install.sh | bash"))))))

(defn- init-mock
  "init/plan answered by `plan`; the draft by a fixed section."
  [plan seen]
  (fn [messages]
    (let [sys (str (:content (first messages)))]
      (json/write-str
       (cond
         (str/includes? sys "You prepare a project directory for brainyard")
         (do (swap! seen conj :plan) (merge {:reasoning "r" :install "" :prefix "" :onboard false} plan))
         (str/includes? sys "Draft this project's profile")
         (do (swap! seen conj :profile) {:reasoning "r" :goal "A small web workspace." :in "- server shell\n- terminal"
                                           :out "" :done "npm test passes" :preset "collaborator" :autonomy ""
                                           :issues "1. server shell\n2. terminal"})
         (str/includes? sys "Write the section of AGENTS.md")
         (do (swap! seen conj :draft) {:reasoning "r" :notes "## This project\n\nA demo. Test with `make test`."
                                         :examples "run make test and fix what fails\nexplain the Makefile\nadd a lint target"})
         :else {:reasoning "r" :answer "?"})))))

(defn- run-init [project question plan seen & [permission-fn]]
  (let [steps (atom [])]
    [(agent/ask question
                (cond-> {:lm {:provider :mock :format :mock :responses (init-mock plan seen)}
                         :tree (agent/load-tree "brainyard/loops/init.edn")
                         :on-event (fn [e d] (when (= e :agent.tree/step-start) (swap! steps conj (:name d))))
                         :config {:project-dir project :working-dir project :init-tools? true :agents-md-profile? true}}
                  permission-fn (assoc :permission-fn permission-fn)))
     @steps]))

(deftest init-sets-up-a-project-and-reports-what-it-did
  (let [project (fresh-dir "agent-init")
        seen (atom [])]
    (spit (io/file project "Makefile") "test:\n\techo ok\n")
    (testing "set up: the draft from the survey, the files written with it, then the check again"
      (let [[r steps] (run-init project "Prepare this project for brainyard." {:scaffold true :beads false :draft true} seen)]
        (is (= ["init$check" "init/plan" "init$survey" "init/agents-md" "init$scaffold" "init$check" "init$next"] steps))
        (is (= [:plan :draft] @seen))
        (is (true? (:goal-achieved r)) "each step it chose was done (byj-zgjx.6)")
        (is (str/includes? (slurp (io/file project "AGENTS.md")) "A demo. Test with `make test`."))
        (is (= 1 (count (re-seq #"## This project" (slurp (io/file project "AGENTS.md"))))) "the draft in place of the placeholder")
        (is (str/starts-with? (:answer r) "Wrote, in "))
        (is (str/includes? (:answer r) "AGENTS.md: created"))
        (is (str/includes? (:answer r) "Tools:\n") "and where things stand now")
        (is (str/includes? (:answer r) "✓ AGENTS.md"))
        (is (str/includes? (:answer r) "\n\nNext:\n- Ask about the code") "then what to do next")
        (is (str/includes? (:answer r) "  - \"explain the Makefile\"") "with the draft's examples for this project")
        (is (= "run make test and fix what fails" (:next-user-prompt r))
            "the first of them offered as the next prompt")))
    (testing "only a check: nothing written, the report is the answer"
      (reset! seen [])
      (let [before (listing project)
            [r steps] (run-init project "check" {:scaffold false :beads false :draft false} seen)]
        (is (= ["init$check" "init/plan" "init$check" "init$next"] steps))
        (is (str/starts-with? (:answer r) "Tools:\n"))
        (is (true? (:goal-achieved r)) "a check asked for is done once said")
        (is (str/includes? (:answer r) "\n\nNext:\n") "the check, then what to do next")
        (testing "its commands are in the turn's record, not only its answer (byj-gly.322)"
          ;; this run's record: the last written (the set-up above wrote one too)
          (let [rec (last (sort-by :ts (for [sid (trajectory/sessions {:project-dir project})
                                             rec (trajectory/read-trajectories {:project-dir project} sid)]
                                         rec)))]
            (is (= [["tool" ["init$check"]] ["tool" ["init$check"]] ["tool" ["init$next"]] ["answer" []]]
                   (for [it (:iterations rec)] [(:channel it) (mapv :name (:tools it))])))))
        (is (= before (listing project)))))))

(deftest the-loop-files-starter-issues-when-the-plan-says
  (let [project (fresh-dir "agent-init-onboard")
        [r steps] (run-init project "Prepare this project for brainyard." {:scaffold false :beads false :draft false :onboard true} (atom []))]
    (is (= ["init$check" "init/plan" "init$onboard" "init$check" "init$next"] steps))
    ;; why, whichever comes first here: no bd on a machine without it (a CI
    ;; runner), else no .beads in the project (byj-ahf.29)
    (is (re-find #"^Starter issues not filed: (bd is not installed|beads is not set up here)\." (:answer r))
        "what it did, said first")
    (is (false? (:goal-achieved r)) "a step chosen and skipped is not done (byj-zgjx.6)")))

(deftest the-init-loop-is-sound
  (is (nil? (:problems (loop-author/check-tree-name "brainyard/loops/init.edn"
                                             (loop-author/ctx-opts (agent/make-ctx {:config {:init-tools? true}})))))))

(deftest the-check-says-what-the-planner-decides-from
  ;; byj-gly.315.8, .10: whether there is code to describe, whether the
  ;; project section was drafted, and what /init left uncommitted
  (let [project (fresh-dir "check-facts")
        status #(init/project-status project)]
    (fx/sh {:dir project :out :string :err :string} "git" "init" "-q")
    (testing "an empty repository: no build files, no section"
      (is (= [] (:build-files (status))))
      (is (nil? (:project-section (status)))))
    (init/scaffold {} {:dir project})
    (testing "after the scaffold: the section is the placeholder, and /init's files are uncommitted"
      (is (= :placeholder (:project-section (status))))
      (is (= #{"AGENTS.md" "CLAUDE.md" ".brainyard/.gitignore" ".gitignore"}
             (set (map #(str/replace % #"^\S+\s+" "") (:uncommitted (status))))))
      (is (str/includes? (init/report-text {:tools [] :project (status)}) "not drafted yet")))
    (testing "code appears; a draft replaces the placeholder; a commit leaves nothing uncommitted"
      (spit (io/file project "package.json") "{}")
      (is (= ["package.json"] (:build-files (status))))
      (is (str/includes? (init/report-text {:tools [] :project (status)}) "not drafted yet — /init drafts it from the code")
          "said for what is there: the screen pass found 'once it has code' under a code line naming package.json")
      (init/scaffold {} {:dir project :notes "## This project\n\nA demo."})
      (is (= :drafted (:project-section (status))))
      (fx/sh {:dir project :out :string :err :string} "git" "add" "-A")
      (fx/sh {:dir project :out :string :err :string} "git" "-c" "user.name=t" "-c" "user.email=t@x.invalid" "commit" "-qm" "x")
      (is (= [] (:uncommitted (status))))
      (is (not (str/includes? (init/report-text {:tools [] :project (status)}) "left uncommitted"))))))

(deftest next-steps-follow-what-the-project-has
  ;; byj-gly.337.1: /init's answer ends with what to do next, chosen by what
  ;; the project has after /init, the first suggestion offered as the next prompt
  (let [project (fresh-dir "next-steps")
        next! #(init/next-text (init/project-status project))
        ids #(set (for [s @init/next-steps :when (every? (init/next-facts (init/project-status project)) (:when s))] (:id s)))]
    (fx/sh {:dir project :out :string :err :string} "git" "init" "-q")
    (init/scaffold {} {:dir project})
    (testing "an empty repository just set up: commit /init's files, say what to build"
      (is (= #{:commit :start-empty :help} (ids)))
      (is (str/starts-with? (:text (next!)) "Next:\n- Commit what /init wrote"))
      (is (str/includes? (:text (next!)) "`git add -- .brainyard/.gitignore .gitignore AGENTS.md CLAUDE.md && git commit -m \"Set up brainyard\"`")
          "naming the files git has not got")
      (is (str/includes? (:text (next!)) "\n  - \"I want to build <what>.") "example prompts under it")
      (is (= "I want to build" (:prompt (next!)))))
    (testing "code under a placeholder section: /init again first"
      (spit (io/file project "package.json") "{}")
      (is (= #{:commit :draft :start-code :help} (ids)))
      (is (= "/init" (:prompt (next!)))))
    (testing "drafted, committed, beads: the code's examples and beads, nothing to commit"
      (init/scaffold {} {:dir project :notes "## This project\n\nA demo."})
      (.mkdirs (io/file project ".beads"))
      (fx/sh {:dir project :out :string :err :string} "git" "add" "AGENTS.md" "CLAUDE.md" ".brainyard/.gitignore" ".gitignore" "package.json")
      (fx/sh {:dir project :out :string :err :string} "git" "-c" "user.name=t" "-c" "user.email=t@x.invalid" "commit" "-qm" "x")
      (is (= #{:start-code :beads :help} (ids)))
      (is (str/includes? (:text (next!)) "\"bd ready\" lists what is ready"))
      (is (= "explain how this project is organized, and how to build and test it" (:prompt (next!)))))
    (testing "the draft's examples for this project replace the generic ones, the first suggested (byj-gly.337.3)"
      (let [n (init/next-text (init/project-status project)
                              {:examples "1. explain how src/server.js routes requests\n- \"run npm test and fix what fails\"\n\nadd a README section on DB_FILE\nand a fourth"})]
        (is (str/includes? (:text n) "  - \"explain how src/server.js routes requests\"\n  - \"run npm test and fix what fails\"\n  - \"add a README section on DB_FILE\""))
        (is (not (str/includes? (:text n) "a fourth")) "three at most")
        (is (not (str/includes? (:text n) "review my uncommitted changes")))
        (is (= "explain how src/server.js routes requests" (:prompt n)))))
    (testing "/drive is offered where the profile keeps the issues where it works them: beads here, or GitHub (byj-y0u, byj-m6f)"
      (let [f (io/file project ".brainyard" "profile.edn")
            profile! #(spit f (pr-str (merge {:profile/version 1 :preset :collaborator :goal "A demo."} %)))]
        (io/make-parents f)
        (profile! {})
        (is (contains? (ids) :drive) "no tracker named: beads, as before :issues")
        (profile! {:issues [{:tracker :beads} {:tracker :github}]})
        (is (contains? (ids) :drive))
        (is (str/includes? (:text (next!)) "/drive works through the project's ready issues") "no epic: the goal has none")
        (profile! {:issues [{:tracker :github}]})
        (is (contains? (ids) :drive) "the issues are kept in GitHub: /drive works them through gh (byj-m6f)")
        (profile! {:issues [{:tracker :linear}]})
        (is (not (contains? (ids) :drive)) "in Linear: /drive would not work them")
        (.delete f)))
    (testing "an entry is shown only when every fact it names holds; none shown is no text"
      (is (= {:prompt "" :text ""} (init/next-text {} {:steps [{:id :x :when #{:beads} :text "x"}]}))))))

(defn- stateful-bd
  "A bd in `bin` that keeps the issues it creates, one id a line, in
  `bin`/issues: `create` prints the next id, `list` the kept ones as JSON
  (`[]` before any), every call logged to `bin`/bd.log."
  [bin]
  (tool! bin "bd" (str "d='" bin "'; echo \"$*\" >> \"$d/bd.log\"; touch \"$d/issues\"\n"
                       "case \"$1\" in\n"
                       "  create) n=$(( $(wc -l < \"$d/issues\") + 1 )); echo \"t-$n\" >> \"$d/issues\"; echo \"t-$n\";;\n"
                       "  list) printf '['; sep=''; while read -r id; do printf '%s{\"id\":\"%s\",\"status\":\"open\"}' \"$sep\" \"$id\"; sep=','; done < \"$d/issues\"; echo ']';;\n"
                       "esac")))

(deftest starter-issues-are-filed-once
  ;; byj-gly.337.2: bd ready in a project /init just set up showed nothing to do
  (let [bin (fresh-dir "bin-onboard")
        project (fresh-dir "onboard")
        calls #(vec (str/split-lines (slurp (io/file bin "bd.log"))))
        missing [{:name "codex" :for "Codex sessions" :install "`brew install --cask codex`"}]]
    (stateful-bd bin)
    (fx/sh {:dir project :out :string :err :string} "git" "init" "-q")
    (init/scaffold {} {:dir project})
    (testing "no beads: nothing filed"
      (is (= {:skipped "beads is not set up here" :done false}
             (select-keys (init/onboard {} {:dir project :path bin :missing missing}) [:skipped :done]))))
    (.mkdirs (io/file project ".beads"))
    (let [r (init/onboard {} {:dir project :path bin :missing missing})
          creates (filter #(str/starts-with? % "create") (calls))]
      (testing "an empty repository: the epic, then what to do first, the draft after the goal, a missing tool"
        (is (= ["t-1" "t-2" "t-3" "t-4" "t-5" "t-6"] (:filed r)))
        (is (= 6 (count creates)))
        (is (true? (:done r)))
        (is (every? #(str/includes? % "--labels brainyard-onboarding") creates) "each labelled, so a second run can tell")
        (is (str/includes? (first creates) "--title Get started with brainyard --type epic"))
        (is (every? #(str/includes? % "--parent t-1") (rest creates)) "the rest are its children")
        (is (some #(str/includes? % "--title Commit the files /init wrote") creates) "/init's files are uncommitted")
        (is (some #(str/includes? % "--title Run /init again once there is code") creates) "no code yet")
        (is (some #(str/includes? % "--title Install codex (optional) — Codex sessions") creates))
        (is (some #(str/includes? % "--title Say what this project is for") creates))
        (is (not-any? #(str/includes? % "byj run") creates)
            "the person is already in a session: the goal issue does not send them to start one")
        (is (some #{"dep add t-5 t-4"} (calls)) "the draft waits on the goal")
        (is (str/includes? (:text r) "`bd ready` shows the ones ready to start")))
      (testing "the next steps point at them, and suggest bd ready"
        (let [n (init/next-step {} {:dir project :path bin})]
          (is (str/includes? (:text n) "Start with the starter issues /init filed"))
          (is (= "run bd ready and show me the starter issues" (:prompt n))))))
    (testing "a second run files nothing"
      (spit (io/file bin "bd.log") "")
      (let [r (init/onboard {} {:dir project :path bin :missing missing})]
        (is (= "already filed" (:skipped r)))
        (is (true? (:done r)) "filed before is as asked")
        (is (not-any? #(str/starts-with? % "create") (calls)))))
    (testing "a project with code: no draft issue, since /init drafted it"
      (let [bin2 (fresh-dir "bin-onboard-code")
            p2 (fresh-dir "onboard-code")]
        (stateful-bd bin2)
        (fx/sh {:dir p2 :out :string :err :string} "git" "init" "-q")
        (spit (io/file p2 "package.json") "{}")
        (.mkdirs (io/file p2 ".beads"))
        (init/onboard {} {:dir p2 :path bin2 :missing []})
        (is (not (str/includes? (slurp (io/file bin2 "bd.log")) "Run /init again")))))))

(def ^:private bd-block
  ;; bd 1.3's AGENTS.md block, the lines that set its git default
  (str "<!-- BEGIN BEADS INTEGRATION v:1 profile:minimal hash:0 -->\n## Agent Context Profiles\n\n"
       "- **Conservative (default)**: Use `bd` for task tracking. Do not run git commits, git pushes, or Dolt remote sync unless explicitly asked.\n"
       "- **Team-maintainer**: Only when the repository explicitly opts in, agents may close beads, run quality gates, commit, and push as part of session close.\n"
       "<!-- END BEADS INTEGRATION -->\n"))

(deftest the-git-default-bds-block-sets-is-the-persons-to-state
  ;; byj-aww: bd's block lets agents commit only when asked, and in
  ;; simulation every run kept to it over a rule said only in the session
  ;; (RFC-040 "The Beads block's git default")
  (testing "unstated while only bd's block names a profile"
    (is (nil? (init/git-profile "# Agent Instructions\n")) "no bd block: nothing to say")
    (is (nil? (init/git-profile "- **Conservative (default)**: mine, not bd's\n")) "not in bd's block: not bd's default")
    (is (= :unstated (init/git-profile (str "# Agent Instructions\n\n" bd-block))))
    (is (= :stated (init/git-profile (str "# Agent Instructions\n\nThis project opts in to bd's Team-maintainer profile.\n\n" bd-block))))
    (is (= :stated (init/git-profile (str bd-block "\nAgents here keep the conservative profile.\n"))) "after the block counts too"))
  (let [bin (fresh-dir "bin-git-profile")
        project (fresh-dir "git-profile")]
    (stateful-bd bin)
    (fx/sh {:dir project :out :string :err :string} "git" "init" "-q")
    (init/scaffold {} {:dir project})
    (.mkdirs (io/file project ".beads"))
    (spit (io/file project "AGENTS.md") (str (slurp (io/file project "AGENTS.md")) "\n" bd-block))
    (testing "the next steps say so, with prompts that write the answer, and suggest nothing of their own"
      (let [p (init/project-status project)
            n (init/next-text p)]
        (is (= :unstated (:git-profile p)))
        (is (contains? (init/next-facts p) :git-unstated))
        (is (str/includes? (:text n) "Say whether agents here commit their own work"))
        (is (str/includes? (:text n) "opts in to bd's Team-maintainer profile"))
        (is (not (str/starts-with? (:prompt n) "write in AGENTS.md")))))
    (testing "a starter issue asks the person, once"
      (init/onboard {} {:dir project :path bin :missing []})
      (is (str/includes? (slurp (io/file bin "bd.log")) "--title Say whether agents here commit their own work --type task --priority 2")))
    (testing "stated outside the blocks: neither"
      (spit (io/file project "AGENTS.md")
            (str "# Agent Instructions\n\nThis project keeps bd's Conservative profile.\n\n" bd-block))
      (let [p (init/project-status project)]
        (is (= :stated (:git-profile p)))
        (is (not (str/includes? (:text (init/next-text p)) "Say whether agents here commit")))))))

(deftest the-check-says-a-tracker-the-profile-names-and-the-project-has-not
  ;; byj-5im: a profile naming beads where there is no .beads/, or GitHub
  ;; with no :github-repo and no github.com remote, was marked ✓
  (let [project (fresh-dir "tracker-check")
        f (io/file project ".brainyard" "profile.edn")
        profile! #(spit f (pr-str {:profile/version 1 :preset :collaborator :goal "A demo." :issues %}))
        status #(:profile (init/project-status project))
        line #(some (fn [c] (when (= :profile (:id c)) c)) (init/project-checks (init/project-status project)))]
    (fx/sh {:dir project :out :string :err :string} "git" "init" "-q")
    (io/make-parents f)
    (profile! [{:tracker :beads} {:tracker :github} {:tracker :linear :linear-team "ENG"}])
    (init/scaffold {} {:dir project})
    (is (= ["it keeps the issues in beads, and beads is not set up here (no .beads/): /init sets it up"
            "it keeps the issues in GitHub, and names no :github-repo with no github.com remote here"]
           (:problems (status)))
        "Linear is not looked for: what reaches it is a credential")
    (is (false? (:ok (line))))
    (is (str/includes? (:text (line)) "— it keeps the issues in beads, and beads is not set up here"))
    (testing "set up: beads there, and GitHub's repository named or the origin github.com's"
      (.mkdirs (io/file project ".beads"))
      (fx/sh {:dir project :out :string :err :string} "git" "remote" "add" "origin" "git@github.com:o/demo.git")
      (is (nil? (:problems (status))))
      (is (true? (:ok (line))))
      (fx/sh {:dir project :out :string :err :string} "git" "remote" "remove" "origin")
      (is (= 1 (count (:problems (status)))))
      (profile! [{:tracker :beads} {:tracker :github :github-repo "o/demo"}])
      (init/scaffold {} {:dir project})
      (is (nil? (:problems (status)))))))

(deftest the-check-says-the-dependencies-trouble
  ;; byj-g6o: a deps.edn's problems and its projects' trouble are said with
  ;; the rest of the project's setup, in /init's check and byj doctor
  (let [project (fresh-dir "deps-check")
        f (io/file project ".brainyard" "deps.edn")
        check #(some (fn [c] (when (= :deps (:id c)) c)) (init/project-checks (init/project-status project)))]
    (init/scaffold {} {:dir project})
    (is (nil? (check)) "no deps.edn, no line")
    (io/make-parents f)
    (spit f (pr-str {:schema-version 1 :projects {:core {:path "../no-such-core" :kind :upstream :bogus 1}}}))
    (let [c (check)]
      (is (false? (:ok c)))
      (is (= "✗ dependencies (.brainyard/deps.edn) — deps.edn projects.core.bogus: unknown key; core is not on this machine: no directory ../no-such-core (byj deps says more)"
             (:text c)))
      (is (str/includes? (init/report-text {:tools [] :project (init/project-status project)}) (:text c))))
    (spit f (pr-str {:schema-version 1}))
    (is (= {:ok true :text "✓ dependencies (.brainyard/deps.edn): 0 projects"} (select-keys (check) [:ok :text])))))

(deftest init-writes-the-profiles-block-and-the-check-holds-it-to-the-data
  ;; byj-71w.3: the block is a rendering of .brainyard/profile.edn, never
  ;; its source; a block that differs is said, and /init writes it again
  (let [project (fresh-dir "profile-block")
        f (io/file project ".brainyard" "profile.edn")
        agents #(slurp (io/file project "AGENTS.md"))
        status #(:profile (init/project-status project))]
    (init/scaffold agents-md-on {:dir project})
    (is (nil? (status)) "no profile, no block: nothing to say")
    (is (not (str/includes? (agents) "BRAINYARD:profile")))
    (io/make-parents f)
    (spit f (pr-str {:profile/version 1 :preset :collaborator :goal "A workspace."}))
    (is (= {:block :missing :preset :collaborator :trackers []} (status)))
    (is (str/includes? (init/report-text {:tools [] :project (init/project-status project)})
                       "✓ profile: collaborator (.brainyard/profile.edn); byj's prompt shows it, AGENTS.md has no block of it"))
    (init/scaffold agents-md-on {:dir project})
    (is (= ["BRAINYARD:project" "BRAINYARD:profile" "BRAINYARD"] (map first (init/marked-blocks (agents)))) "after the project's own section, before brainyard's")
    (is (= :current (:block (status))))
    (is (str/includes? (init/report-text {:tools [] :project (init/project-status project)})
                       "✓ profile: collaborator (.brainyard/profile.edn); AGENTS.md shows it"))
    (is (= :stated (init/git-profile (str (agents) "\n" bd-block))) "it names bd's profile, so bd's default no longer stands")
    (testing "an edit to the block is said, and rewritten from the data"
      (spit (io/file project "AGENTS.md") (str/replace (agents) "It never pushes on its own" "It pushes"))
      (is (= :stale (:block (status))))
      (init/scaffold agents-md-on {:dir project})
      (is (= :current (:block (status))))
      (is (not (str/includes? (agents) "It pushes"))))
    (testing "a change to the data is a change to the block"
      (spit f (pr-str {:profile/version 1 :preset :conservative}))
      (is (= :stale (:block (status))))
      (init/scaffold agents-md-on {:dir project})
      (is (str/includes? (agents) "keeps the Conservative profile")))
    (testing "a profile with problems is said with them"
      (spit f (pr-str {:profile/version 1 :autonomy {:git/push :act}}))
      (is (some #(str/includes? % "above its ceiling") (:problems (status)))))))

(deftest byj-profile-write-holds-the-json-to-the-schema-and-writes-the-file-and-the-block
  ;; byj-ph3: what a client's onboarding writes, the person having confirmed it
  (let [project (fresh-dir "profile-write")
        f (io/file project ".brainyard" "profile.edn")
        agents #(slurp (io/file project "AGENTS.md"))
        in (fn [s] (json/read-str s))]
    (init/scaffold agents-md-on {:dir project})
    (testing "JSON's strings become the file's keywords"
      (is (= {:profile/version 1 :preset :autopilot :goal "A RAG service." :scope {:in ["api" "index"] :out ["UI"]}
              :done ["npm test passes"] :issues [{:tracker :beads} {:tracker :github :github-repo "o/r"}]
              :autonomy {:decision/local :ask}}
             (init/profile-from-json (in "{\"preset\":\"autopilot\",\"goal\":\"A RAG service.\",\"scope\":{\"in\":[\"api\",\"index\"],\"out\":[\"UI\"]},\"done\":[\"npm test passes\"],\"issues\":[{\"tracker\":\"beads\"},{\"tracker\":\"github\",\"github-repo\":\"o/r\"}],\"autonomy\":{\"decision/local\":\"ask\"}}")))))
    (testing "written: the file, and AGENTS.md's block from it"
      (let [r (init/profile-write project (in "{\"preset\":\"collaborator\",\"goal\":\"A RAG service.\",\"issues\":[{\"tracker\":\"beads\"}]}") {:agents-md? true})]
        (is (:ok r))
        (is (= {:profile/version 1 :preset :collaborator :goal "A RAG service." :issues [{:tracker :beads}]}
               (edn/read-string (slurp f))))
        (is (str/includes? (agents) "Goal: A RAG service."))
        (is (str/includes? (agents) "Issues are tracked in beads."))
        (is (= :current (:block (:profile (init/project-status project)))))))
    (testing "refused whole, nothing written, when anything is wrong with it"
      (let [before (slurp f)]
        (doseq [bad ["{\"preset\":\"maximal\"}" "{\"goal\":\"g\",\"wings\":1}" "{\"autonomy\":{\"git/push\":\"act\"}}"
                     "{\"issues\":[{\"tracker\":\"trello\"}]}"
                     ;; byj-1v78.94: these were written as an empty profile
                     "null" "[]" "5" "\"g\""]]
          (let [r (init/profile-write project (in bad) {:agents-md? true})]
            (is (= :schema (:stage r)) bad)
            (is (seq (:problems r)) bad)))
        (is (= before (slurp f)))))))

(deftest a-drafted-profile-is-what-the-draft-says-and-no-more
  ;; byj-71w.4
  (is (= {:profile/version 1 :preset :collaborator :goal "g" :scope {:in ["a" "b"]} :done ["npm test passes"]
          :autonomy {:decision/local :act}}
         (init/draft-profile {:goal " g " :in "- a\n2. b\n" :out "" :done "npm test passes" :preset "Collaborator"
                              :autonomy "decision/local act\ngit/push sometimes\nwings act"})))
  (is (= {:profile/version 1} (init/draft-profile {:preset "maximal"})) "a preset it does not know: the default's"))

(deftest init-writes-the-profile-only-on-the-persons-yes
  ;; byj-71w.4: drafted, shown, and written with its first issues only on a yes
  (let [bin (fresh-dir "bin-profile")
        project (fresh-dir "profile-yes")
        f (io/file project ".brainyard" "profile.edn")
        asked (atom nil)
        draft {:dir project :path bin :goal "A small web workspace." :in "server shell" :done "npm test passes"
               :preset "collaborator" :issues "server shell — a page, and GET /api/health answering ok\nterminal"}
        ctx (fn [answer] {:permission-fn (fn [req] (reset! asked req) answer)})]
    (stateful-bd bin)
    (fx/sh {:dir project :out :string :err :string} "git" "init" "-q")
    (init/scaffold agents-md-on {:dir project})
    (.mkdirs (io/file project ".beads"))
    (testing "a no, or nobody to ask: nothing written, the draft shown"
      (let [r (init/write-profile agents-md-on (ctx {:denied true :reason "not yet"}) draft)]
        (is (false? (:written? r)))
        (is (str/includes? (:text r) "not yet"))
        (is (str/includes? (:text r) "Preset: collaborator.")))
      (is (str/includes? (:display @asked) "Goal: A small web workspace.") "the person sees the block")
      (is (str/includes? (:display @asked) "Issues are tracked in beads.") "and that the issues are kept in beads")
      (is (str/includes? (:display @asked) "and file its first issues in beads, in order:\n- server shell\n- terminal"))
      (is (not (re-find #"file the epic|under the epic" (:display @asked))) "the goal has no epic (byj-yq9)")
      (is (false? (:written? (init/write-profile agents-md-on {} draft))))
      (is (not (.exists f)))
      (is (not (.exists (io/file bin "bd.log"))) "nor any bead filed"))
    (testing "a yes: the profile, its block, and its first issues in order"
      (let [r (init/write-profile agents-md-on (ctx {:allowed true}) draft)
            calls (str/split-lines (slurp (io/file bin "bd.log")))
            p (init/project-status project)]
        (is (:written? r))
        (is (true? (:done r)) "written, and each first issue filed")
        (is (= [{:tracker :beads}] (:issues (edn/read-string (slurp f))))
            "the issues are kept in beads, and no epic is named (byj-yq9)")
        (is (= :collaborator (get-in p [:profile :preset])))
        (is (= :current (get-in p [:profile :block])) "AGENTS.md shows it")
        (is (not-any? #(str/includes? % "--type epic") calls) "no epic is filed")
        (is (not-any? #(str/includes? % "--parent") calls) "nor anything under one")
        (is (some #(str/starts-with? % "create --silent --title terminal --type task --priority 1") calls))
        (is (some #(= "dep add t-2 t-1" %) calls) "each after the one before")
        (is (some #(str/includes? % "--title server shell --type task --priority 1 --description a page, and GET /api/health answering ok") calls)
            "what the person said of a part is its bead's description")
        (is (str/includes? (:text r) "Its first issues, filed in beads:\n  t-1 server shell\n  t-2 terminal"))
        (is (str/includes? (:out (fx/sh {:dir project :out :string :err :string} "git" "status" "--porcelain"))
                           "A  .brainyard/profile.edn")
            "added to git: the .gitignore /init writes excepts it")
        (is (contains? (init/next-facts p) :profile))))
    (testing "with a profile, the starter issues do not ask what the project is for"
      (spit (io/file bin "issues") "")
      (spit (io/file bin "bd.log") "")
      (init/onboard {} {:dir project :path bin :missing []})
      (let [log (slurp (io/file bin "bd.log"))]
        (is (str/includes? log "Get started with brainyard"))
        (is (not (str/includes? log "Say what this project is for")))))))

;; byj-8b3: the person says what should change, the model writes the EDN,
;; and nothing is written but on the person's yes, asked every time
(deftest the-profile-changes-as-the-person-asks-only-on-their-yes
  (let [project (fresh-dir "profile-edit")
        f (io/file project ".brainyard" "profile.edn")
        before {:profile/version 1 :preset :collaborator :goal "A web workspace."
                :scope {:in ["a workspace"]} :done ["it runs"] :goal-epic "w-1"}
        asked (atom [])
        ctx (fn [answer] {:permission-fn (fn [req] (swap! asked conj req) answer)})
        edit #(init/edit-profile agents-md-on %1 (assoc %2 :dir project))]
    (testing "no profile: /init makes one, and nobody is asked"
      (is (str/includes? (:text (edit (ctx {:allowed true}) {:goal "x"})) "/init drafts one"))
      (is (empty? @asked)))
    (fx/sh {:dir project :out :string :err :string} "git" "init" "-q")
    (init/scaffold agents-md-on {:dir project})
    (io/make-parents f)
    (spit f (pr-str before))
    (let [ask {:goal "Brainyard Apps: web apps on byj, the workbench first."
               :done "the workbench runs on byj acp\nnpm run typecheck passes"
               :out "" :autonomy ""}]
      (testing "a no, or nobody to ask: the file as it was, and the change said"
        (let [r (edit (ctx {:denied true :reason "not yet"}) ask)]
          (is (false? (:written? r)))
          (is (str/includes? (:text r) "not yet")))
        (is (false? (:written? (edit {} ask))) "headless")
        (is (= before (edn/read-string (slurp f)))))
      (let [{:keys [display every-time? tool]} (first @asked)]
        (is (= "profile$edit" tool))
        (is (true? every-time?) "asked every time, never answered from an always")
        (is (str/includes? display "Goal:\n  was: A web workspace.\n  now: Brainyard Apps"))
        (is (str/includes? display "The goal's epic (deprecated, ignored): w-1 is dropped")
            "a profile written here loses a deprecated :goal-epic (byj-yq9)")
        (is (not (str/includes? display "In scope")) "what is not given is kept, and not shown"))
      (testing "a yes: what was asked, the rest kept, and AGENTS.md's block with it"
        (let [r (edit (ctx {:allowed true}) ask)
              data (edn/read-string (slurp f))]
          (is (:written? r))
          (is (= (-> before (dissoc :goal-epic)
                     (assoc :goal (:goal ask) :done ["the workbench runs on byj acp" "npm run typecheck passes"]))
                 data))
          (is (= :current (get-in (init/project-status project) [:profile :block])))
          (is (not (str/includes? (slurp (io/file project "AGENTS.md")) "under the epic")))
          (is (str/includes? (:out (fx/sh {:dir project :out :string :err :string} "git" "status" "--porcelain"))
                             "A  .brainyard/profile.edn")))))
    (testing "the preset and an axis: each axis that moves is said, and which way"
      (reset! asked [])
      (edit (ctx {:denied true}) {:preset "autopilot" :autonomy "git/commit ask"})
      (let [d (:display (first @asked))]
        (is (str/includes? d "Preset:\n  was: collaborator\n  now: autopilot"))
        (is (str/includes? d "decision/local: ask -> act  (more on its own)"))
        (is (str/includes? d "git/commit: act -> ask  (less on its own)"))))
    (testing "what cannot be is refused before anyone is asked"
      (reset! asked [])
      (is (str/includes? (:text (edit (ctx {:allowed true}) {:preset "yolo"})) "no preset yolo"))
      (is (str/includes? (:text (edit (ctx {:allowed true}) {:autonomy "git/push act"})) "ceiling")
          "push is never the agent's, whoever asks")
      (is (str/includes? (:text (edit (ctx {:allowed true}) {:autonomy "deploy act"})) "is not `axis level`"))
      (is (str/includes? (:text (edit (ctx {:allowed true}) {:goal (:goal (edn/read-string (slurp f)))})) "what it says already"))
      (is (empty? @asked)))
    (testing "the issue trackers (byj-yq9): the whole list replaced, each said on its own line, a :goal-epic dropped"
      (spit f (pr-str before))
      (reset! asked [])
      (edit (ctx {:allowed true}) {:issues "[{:tracker :beads} {:tracker :github :github-repo \"acme/web\"}]"})
      (let [data (edn/read-string (slurp f))
            d (:display (first @asked))]
        (is (= [{:tracker :beads} {:tracker :github :github-repo "acme/web"}] (:issues data)))
        (is (not (contains? data :goal-epic)))
        (is (str/includes? d "Issue trackers:\n  was: (none)\n  now:\n    beads\n    github github-repo acme/web"))
        (is (str/includes? d "The goal's epic (deprecated, ignored): w-1 is dropped"))
        (is (str/includes? (slurp (io/file project "AGENTS.md")) "Issues are tracked in beads and GitHub Issues (acme/web).")))
      (reset! asked [])
      (edit (ctx {:allowed true}) {:issues "[{:tracker :jira :name \"ops\" :jira-site \"acme.atlassian.net\" :jira-project \"ABC\"}]"})
      (is (= [{:tracker :jira :name "ops" :jira-site "acme.atlassian.net" :jira-project "ABC"}] (:issues (edn/read-string (slurp f)))))
      (is (str/includes? (:display (first @asked)) "now:\n    jira name ops jira-site acme.atlassian.net jira-project ABC"))
      (edit (ctx {:allowed true}) {:issues "[]"})
      (is (not (contains? (edn/read-string (slurp f)) :issues)) "[] drops them"))
    (testing "issue trackers that cannot be are refused before anyone is asked"
      (spit f (pr-str before))
      (reset! asked [])
      (is (str/includes? (:text (edit (ctx {:allowed true}) {:issues "[{:tracker :trello}]"})) "no tracker :trello; the trackers are beads, github, linear, jira"))
      (is (str/includes? (:text (edit (ctx {:allowed true}) {:issues "[{:linear-team \"ENG\"}]"})) "names its :tracker"))
      (is (str/includes? (:text (edit (ctx {:allowed true}) {:issues "{:tracker :beads}"})) "not a vector of trackers"))
      (is (str/includes? (:text (edit (ctx {:allowed true}) {:issues "[{:tracker :beads"})) "issues is not EDN"))
      (is (str/includes? (:text (edit (ctx {:allowed true}) {:issues "[{:tracker :beads :epic \"w-1\"}]"})) "would not hold")
          "the goal has no epic: the schema refuses it")
      (is (empty? @asked)))
    (testing "`axis preset` drops the profile's own level"
      (spit f (pr-str (assoc before :autonomy {:git/commit :ask})))
      (edit (ctx {:allowed true}) {:autonomy "git/commit preset"})
      (is (not (contains? (edn/read-string (slurp f)) :autonomy))))))

(deftest every-session-has-profile-edit
  (is (= ["profile$edit"] (mapv :name (init/profile-commands {}))))
  (is (true? (get-in config/config-items [:profile-tools? :default]))))

(deftest the-init-loop-drafts-the-profile-when-the-person-says-what-the-project-is-for
  (let [project (fresh-dir "agent-init-profile")
        seen (atom [])
        [r steps] (run-init project "/init A small web workspace; commit as you go."
                            {:scaffold true :beads false :draft false :profile true} seen
                            (fn [_] {:allowed true}))]
    (is (= ["init$check" "init/plan" "init$scaffold" "init/profile" "init$profile" "init$check" "init$next"] steps))
    (is (= [:plan :profile] @seen))
    (is (str/includes? (:answer r) "so the profile is written as they confirmed it: .brainyard/profile.edn (collaborator)"))
    (is (str/includes? (slurp (io/file project "AGENTS.md")) "<!-- BEGIN BRAINYARD:profile -->"))
    (is (str/includes? (:answer r) "✓ profile: collaborator") "and the check after says so")
    (is (true? (:goal-achieved r))))
  (testing "a no to the profile leaves /init's goal unachieved (byj-zgjx.6)"
    (let [[r _] (run-init (fresh-dir "agent-init-profile-no") "/init A small web workspace."
                          {:scaffold true :beads false :draft false :profile true} (atom [])
                          (fn [_] {:denied true :reason "not yet"}))]
      (is (str/includes? (:answer r) "The profile was not written (not yet)"))
      (is (false? (:goal-achieved r))))))

(deftest init-plan-reads-the-line-the-person-typed
  ;; byj-u8mk: the session's agent called agent$init with "/init" alone;
  ;; init/plan read only that, drafted no profile, and /drive stopped on
  ;; "the project has no profile" though the person's line described it
  (let [run (fn [person-words]
              (let [project (fresh-dir "agent-init-typed")
                    plan-saw (atom nil)
                    steps (atom [])
                    r (agent/ask "/init"
                                 (cond-> {:lm {:provider :mock :format :mock
                                               :responses (fn [messages]
                                                            (let [sys (str (:content (first messages)))
                                                                  all (str/join "\n" (map (comp str :content) messages))]
                                                              (json/write-str
                                                               (cond
                                                                 (str/includes? sys "You prepare a project directory for brainyard")
                                                                 (do (reset! plan-saw all)
                                                                     {:reasoning "r" :install "" :prefix "" :onboard false
                                                                      :scaffold true :beads false :draft false
                                                                      :profile (str/includes? all "A small web workspace")})
                                                                 (str/includes? sys "Draft this project's profile")
                                                                 {:reasoning "r" :goal "A small web workspace." :in "server shell" :out ""
                                                                  :done "npm test passes" :preset "collaborator" :autonomy ""
                                                                  :issues "server shell — a page"}
                                                                 :else {:reasoning "r" :answer "?"}))))}
                                          :tree (agent/load-tree "brainyard/loops/init.edn")
                                          :on-event (fn [e d] (when (= e :agent.tree/step-start) (swap! steps conj (:name d))))
                                          :permission-fn (fn [_] {:allowed true})
                                          :config {:project-dir project :working-dir project :init-tools? true}}
                                   person-words (assoc :person-words person-words)))]
                {:r r :steps @steps :plan-saw @plan-saw}))]
    (testing "a bare request, the person's line describing the project: init/plan reads the line and the profile is drafted"
      (let [{:keys [r steps plan-saw]} (run "/init A small web workspace; commit as you go.")]
        (is (str/includes? plan-saw "/init A small web workspace; commit as you go.")
            "init/plan is given the person's line word for word")
        (is (= ["init$check" "init/plan" "init$scaffold" "init/profile" "init$profile" "init$check" "init$next"] steps))
        (is (str/includes? (:answer r) ".brainyard/profile.edn (collaborator)"))))
    (testing "a bare request and no typed line: no profile, as before"
      (let [{:keys [steps]} (run nil)]
        (is (= ["init$check" "init/plan" "init$scaffold" "init$check" "init$next"] steps))))))

(deftest a-draft-missing-its-preset-or-issues-is-drafted-again-and-said
  ;; byj-8ap, byj-kti: haiku's draft once came back with no preset or
  ;; issues, and was written so on the person's yes
  (testing "the loop drafts once more when the draft has no preset or issues"
    (let [project (fresh-dir "agent-init-redraft")
          drafts (atom [{:reasoning "r" :goal "A small web workspace." :in "server shell"}
                        {:reasoning "r" :goal "A small web workspace." :in "server shell" :done "npm test passes"
                         :preset "autopilot" :issues "server shell — a page"}])
          steps (atom [])
          r (agent/ask "/init A small web workspace; decide the small things."
                       {:lm {:provider :mock :format :mock
                             :responses (fn [messages]
                                          (let [sys (str (:content (first messages)))]
                                            (json/write-str
                                             (cond
                                               (str/includes? sys "You prepare a project directory for brainyard")
                                               {:reasoning "r" :install "" :prefix "" :onboard false
                                                :scaffold true :beads false :draft false :profile true}
                                               (str/includes? sys "Draft this project's profile")
                                               (let [d (first @drafts)] (swap! drafts #(if (next %) (rest %) %)) d)
                                               :else {:reasoning "r" :answer "?"}))))}
                        :tree (agent/load-tree "brainyard/loops/init.edn")
                        :on-event (fn [e d] (when (= e :agent.tree/step-start) (swap! steps conj (:name d))))
                        :permission-fn (fn [_] {:allowed true})
                        :config {:project-dir project :working-dir project :init-tools? true}})]
      (is (= ["init$check" "init/plan" "init$scaffold" "init/profile" "init/profile" "init$profile" "init$check" "init$next"] @steps))
      (is (str/includes? (:answer r) "so the profile is written as they confirmed it: .brainyard/profile.edn (autopilot)"))))
  (testing "what is still missing, the person is told before their yes"
    (let [bin (fresh-dir "bin-profile-missing")
          project (fresh-dir "profile-missing")
          asked (atom nil)]
      (stateful-bd bin)
      (init/scaffold {} {:dir project})
      (.mkdirs (io/file project ".beads"))
      (let [r (init/write-profile {} {:permission-fn (fn [req] (reset! asked (:display req)) {:allowed true})}
                                  {:dir project :path bin :goal "A small web workspace." :in "server shell"})]
        (is (str/includes? @asked "The draft has no preset: the default, conservative, stands; no first issues: none are filed, and /drive has nothing to work on. To change that, say no and run /init again saying it."))
        (is (str/includes? (:text r) "The draft had no preset")))
      (is (= [] (init/draft-missing {:preset "collaborator" :issues "a — b"} true)))
      (is (= ["no first issues: none are filed, and /drive has nothing to work on"]
             (init/draft-missing {:preset "collaborator" :issues ""} true)))
      (is (= [] (init/draft-missing {:preset "autopilot"} false)) "no beads: no issues to file"))))

(deftest byj-init-says-what-to-do-next
  ;; byj-gly.337.4: the model-free entry point ends as /init does
  (let [project (fresh-dir "byj-init-next")
        init-command (requiring-resolve 'brainyard.main/init-command)
        out (with-out-str (init-command {:check true :questions [project]} {}))]
    (is (str/includes? out "Project "))
    (is (str/includes? out "\n\nNext:\n") "after the check")
    (is (str/includes? out "Say what you want to build") "an empty directory's steps"))
  (testing "the template's brainyard block tells a newcomer where to start"
    (is (str/includes? (:text (first (filter #(= "AGENTS.md" (:path %)) @init/templates)))
                       "New here? `bd ready` lists what to start on"))))

;; byj-b0uj: the profile is staged as a person's `git add` would, never
;; with -f, so a profile kept on this machine stays out of the index
(deftest a-profile-git-ignores-is-not-added-to-git
  (let [project (fresh-dir "profile-excluded")
        f (io/file project ".brainyard" "profile.edn")
        staged? #(str/includes? (:out (fx/sh {:dir project :out :string :err :string} "git" "ls-files" "--" ".brainyard/profile.edn"))
                                ".brainyard/profile.edn")]
    (fx/sh {:dir project :out :string :err :string} "git" "init" "-q")
    (init/scaffold {} {:dir project})
    (spit (doto (io/file project ".git" "info" "exclude") io/make-parents) "/.brainyard/profile.edn\n")
    (io/make-parents f)
    (spit f (pr-str {:profile/version 1 :preset :collaborator :goal "A web workspace."
                     :scope {:in ["a workspace"]} :done ["it runs"]}))
    (testing "profile$edit on a yes: written, not added to git, and said so"
      (let [r (init/edit-profile {} {:permission-fn (constantly {:allowed true})} {:dir project :goal "Another workspace."})]
        (is (:written? r))
        (is (= "Another workspace." (:goal (edn/read-string (slurp f)))))
        (is (str/includes? (:text r) "git ignores it here, so it is not added to git"))
        (is (not (str/includes? (:text r) "added to git, not committed"))))
      (is (not (staged?))))
    (testing "byj profile write's writer too"
      (is (= :ignored (:git (init/put-profile! project {:profile/version 1 :preset :collaborator}))))
      (is (not (staged?))))
    (testing "where git does not ignore it, it is added as before"
      (spit (io/file project ".git" "info" "exclude") "")
      (is (= :staged (:git (init/put-profile! project {:profile/version 1 :preset :collaborator}))))
      (is (staged?)))))

(deftest agents-md-gets-no-brainyard-block-by-default
  ;; byj-2x32: brainyard's blocks go in AGENTS.md only with
  ;; :agents-md-profile?; byj's prompt shows the profile
  (let [project (fresh-dir "agents-md-default")
        f (io/file project ".brainyard" "profile.edn")
        agents #(slurp (io/file project "AGENTS.md"))]
    (testing "a new AGENTS.md has the project's section alone"
      (init/scaffold {} {:dir project})
      (is (= ["BRAINYARD:project"] (map first (init/marked-blocks (agents)))))
      (is (not (str/includes? (agents) "## Working here with brainyard")))
      (is (every? #{:unchanged} (map :action (:writes (init/scaffold {} {:dir project}))))
          "and a second run writes nothing"))
    (testing "a profile is not written into it, and the check says where it is shown"
      (io/make-parents f)
      (spit f (pr-str {:profile/version 1 :preset :collaborator :goal "A workspace."}))
      (init/scaffold {} {:dir project})
      (is (not (str/includes? (agents) "BRAINYARD:profile")))
      (is (= :missing (get-in (init/project-status project) [:profile :block])))
      (is (str/includes? (init/report-text {:tools [] :project (init/project-status project)})
                         "✓ profile: collaborator (.brainyard/profile.edn); byj's prompt shows it, AGENTS.md has no block of it")))
    (testing "byj profile write leaves an AGENTS.md without the block as it is"
      (let [before (agents)]
        (is (:ok (init/profile-write project (json/read-str "{\"preset\":\"collaborator\",\"goal\":\"A RAG service.\"}"))))
        (is (= before (agents)))))
    (testing "blocks AGENTS.md has already are kept current"
      (init/scaffold agents-md-on {:dir project})
      (is (str/includes? (agents) "BRAINYARD:profile"))
      (is (str/includes? (agents) "## Working here with brainyard"))
      (spit f (pr-str {:profile/version 1 :preset :conservative}))
      (init/scaffold {} {:dir project})
      (is (str/includes? (agents) "keeps the Conservative profile")))))

;; byj-ax9l: profile$edit shows the person why, beside the change, and writes it nowhere (RFC-073)
(deftest the-profile-edit-shows-its-why-and-asks-every-time
  (let [project (fresh-dir "profile-why")
        f (io/file project ".brainyard" "profile.edn")
        before {:profile/version 1 :preset :collaborator :goal "A web workspace."
                :scope {:in ["a workspace"]} :done ["it runs"]}
        asked (atom [])
        ctx (fn [answer] {:permission-fn (fn [req] (swap! asked conj req) answer)})
        edit #(init/edit-profile agents-md-on %1 (assoc %2 :dir project))
        ask {:goal "Brainyard Apps: the workbench first." :why "the work moved to the SDK"}]
    (fx/sh {:dir project :out :string :err :string} "git" "init" "-q")
    (init/scaffold agents-md-on {:dir project})
    (io/make-parents f)
    (spit f (pr-str before))
    (testing "a no: the why is shown beside the change, every time, and the file is as it was"
      (let [r (edit (ctx {:denied true :reason "not yet"}) ask)
            {:keys [display every-time?]} (first @asked)]
        (is (false? (:written? r)))
        (is (true? every-time?))
        (is (str/includes? display "Goal:\n  was: A web workspace."))
        (is (str/includes? display "Why: the work moved to the SDK"))
        (is (= before (edn/read-string (slurp f))))))
    (testing "a yes writes the change, and the why nowhere"
      (reset! asked [])
      (is (:written? (edit (ctx {:allowed true}) ask)))
      (is (= "Brainyard Apps: the workbench first." (:goal (edn/read-string (slurp f)))))
      (is (not (str/includes? (slurp f) "SDK")))
      (is (not (str/includes? (slurp (io/file project "AGENTS.md")) "moved to the SDK"))))
    (testing "without a why, none is said"
      (reset! asked [])
      (edit (ctx {:denied true}) {:goal "Another goal."})
      (is (not (str/includes? (:display (first @asked)) "Why:"))))
    (testing "the tool offers :why, and its words tell a model to propose first"
      (let [cmd (first (init/profile-commands agents-md-on))]
        (is (some #(= :why (first %)) (rest (:input-schema cmd))))
        (is (str/includes? (:description cmd) "propose the change in words"))))))
