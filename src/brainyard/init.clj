;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.init
  "The `init$*` commands: what `/init` calls to make a directory a project
  brainyard works well in (RFC-040, byj-gly.309). Mechanism only. What to set
  up, in what order, and what AGENTS.md says for this project are agent$init's
  tree and predictors (`resources/brainyard/loops/init.edn`,
  `predictors/init/`); the tools brainyard relies on and how each is installed
  are data (`resources/brainyard/init/requirements.edn`).

  `check` only reads — brainyard's \"detection is a pure read\"
  (`docs/design/bootstrapping-design.md` §2.3): it looks on PATH, asks each
  tool found for its version, and looks at the project's files. It installs
  nothing, writes nothing, and needs no network or model. The reference is
  brainyard's `env-detect` `executables.clj` (`detect-executables`)."
  (:require [brainyard.tool-words :as tool-words]
            [brainyard.permission :as permission]
            [brainyard.projects :as projects]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [brainyard.deps :as deps]
            [brainyard.effect :as fx]
            [brainyard.env-files :as env-files]
            [brainyard.json :as json]
            [brainyard.profile :as profile]
            [brainyard.skills :as skills]
            [brainyard.update :as update]
            [brainyard.version :as version]
            [brainyard.which :as which]))

;; --- the machine ---------------------------------------------------------------------------

(def requirements
  "The tools brainyard relies on: `resources/brainyard/init/requirements.edn`."
  (delay (edn/read-string (slurp (io/resource "brainyard/init/requirements.edn")))))

(defn platform
  "`:macos`, `:linux` or `:other` — which install hints apply."
  []
  (let [os (str/lower-case (str (System/getProperty "os.name")))]
    (cond (str/includes? os "mac") :macos
          (str/includes? os "linux") :linux
          :else :other)))

(defn on-path
  "The absolute path of executable `cmd` on `path` (default this process's
  PATH), or nil: `brainyard.which/on-path`."
  ([cmd] (which/on-path cmd))
  ([cmd path] (which/on-path cmd path)))

(def version-timeout-ms
  "How long a tool is given to say its version: one that hangs (asking for a
  login, say) is reported without one rather than holding up the check."
  5000)

(defonce ^:private versions (atom {}))

(defn version-of
  "What `exe` says its version is, run with `argv`: the first version-like
  token of its first line (`2.1.294`, `v0.8.15` → `0.8.15`, `3.6a`), else that
  line; nil when it says nothing in time.

  Asked once per file: kept by the executable, the arguments and the file's
  modification time, so an upgrade — which replaces the file — is asked again.
  /init, /doctor and the update check ask about the same seven tools over and
  over, a process each (byj-gly.382). A tool that said nothing is asked again.
  `timeout-ms` is how long it is given (`version-timeout-ms` unless said)."
  [exe argv & [{:keys [timeout-ms]}]]
  (let [k [exe argv (try (.lastModified (io/file (str exe))) (catch Throwable _ 0))]]
    (or (get @versions k)
        (let [r (fx/run!! (apply fx/process-task {:out :string :err :string} exe argv) (or timeout-ms version-timeout-ms))
              out (when-let [ok (:ok r)] (str (:out ok) "\n" (:err ok)))
              line (some->> (str/split-lines (str out)) (map str/trim) (remove str/blank?) first)
              v (when line
                  (or (second (re-find #"(?:^|[\s(])v?(\d+(?:\.\d+)+[0-9A-Za-z.+-]*)" line)) line))]
          (when v (swap! versions assoc k v))
          v))))

(defn signed-in?
  "Whether `exe` says it is signed in: `argv` (a requirement's `:signed-in`)
  exits 0 in time. A tool that hangs, asking for a login, is not."
  [exe argv]
  (let [r (fx/run!! (apply fx/process-task {:out :string :err :string :in ""} exe argv) version-timeout-ms)]
    (boolean (some-> (:ok r) :exit zero?))))

(defn tool-status
  "Where one requirement stands on this machine: `{:name :command :need :for
  :path :version :available? :install}`, `:install` the hints for `plat`, and
  `:signed-in?` for a tool whose requirement says how to ask (`:signed-in`)."
  [req & [{:keys [path plat]}]]
  (let [exe (on-path (:command req) (or path (System/getenv "PATH")))]
    (cond-> {:name (:name req) :command (:command req) :need (:need req) :for (:for req)
             :available? (boolean exe)
             :install (vec (get (:install req) (or plat (platform))))}
      exe (assoc :path exe :version (version-of exe (:version req)))
      (and exe (:signed-in req)) (assoc :signed-in? (signed-in? exe (:signed-in req)))
      (:url req) (assoc :url (:url req)))))

;; --- the project ---------------------------------------------------------------------------

(defn- slurp-if [f] (when (.isFile (io/file f)) (slurp f)))

(defn imports-agents-md?
  "Does `text`, a CLAUDE.md, import AGENTS.md (`@AGENTS.md` on a line of its own)?"
  [text]
  (boolean (re-find #"(?m)^\s*@\.?/?AGENTS\.md\s*$" (str text))))

(defn ignores-brainyard
  "Does `text`, a project's .gitignore, keep `.brainyard/` from git — whole,
  or `.brainyard/*` with its exceptions, as /init wrote it before RFC-016's
  second revision? `:ignored`, or nil. `.brainyard/` holds what the
  repository shares now, and only what is not the repository's is named in
  its own .gitignore (byj-84c.6)."
  [text]
  (when (re-find #"(?m)^\s*/?\.brainyard(/\*?)?\s*$" (str text)) :ignored))

(defn- keeps-env-from-git?
  "Does git keep project `dir`'s own `.env` — the application's — out
  (byj-o2mg)? Asked of git where `dir` is a repository, so a pattern of the
  person's (`.env*`) or a global exclude counts; else read off its
  .gitignore."
  [dir]
  (let [r (try (fx/sh {:dir (str dir) :out :string :err :string} "git" "check-ignore" "-q" "--no-index" ".env")
               (catch Throwable _ nil))]
    (case (:exit r)
      0 true
      1 false
      (boolean (re-find #"(?m)^\s*/?\.env\*?\s*$" (str (slurp-if (io/file (str dir) ".gitignore"))))))))

(defn gitignore-state
  "How project `dir` stands with git over `.brainyard/` (byj-84c.6) and its
  `.env` (byj-o2mg): `:current` when its .gitignore keeps nothing of
  `.brainyard/` from git, `.brainyard/.gitignore` names `.env` and git keeps
  the project's own `.env` out; `:ignored` when its .gitignore keeps
  `.brainyard/` from git; `:unnamed` when `.brainyard/.gitignore` does not
  name `.env`; `:tree-env` when git would take the project's `.env`."
  [dir]
  (let [own (slurp-if (io/file (str dir) ".brainyard" ".gitignore"))]
    (cond
      (ignores-brainyard (slurp-if (io/file (str dir) ".gitignore"))) :ignored
      (not (re-find #"(?m)^\s*/?\.env\s*$" (str own))) :unnamed
      (not (keeps-env-from-git? dir)) :tree-env
      :else :current)))

(def ^:private byj-key?
  "A key of a work tree's `.env` that looks byj's rather than the
  application's: a setting's, or a model's key (byj-o2mg)."
  #(or (str/starts-with? % "BY_")
       (contains? #{"ANTHROPIC_API_KEY" "ANTHROPIC_AUTH_TOKEN" "OPENAI_API_KEY" "OPENROUTER_API_KEY"
                    "FREELLM_API_KEY" "CLAUDE_CODE_OAUTH_TOKEN" "CODEX_API_KEY"} %)))

(defn env-status
  "What of project `dir`'s environment files is worth a line (byj-o2mg):
  `{:problems [{:file :message}] :tree file :tree-keys [k]}` — a file others
  can read, and the work tree's `.env` with the keys of it byj still reads
  for one more release that look byj's — or nil when there is nothing."
  [dir]
  (let [{:keys [problems]} (env-files/snapshot (str dir) nil)
        tree (env-files/tree-file (str dir))
        tree-keys (when tree (vec (sort (filter byj-key? (keys (env-files/parse (slurp-if tree)))))))]
    (when (or (seq problems) (seq tree-keys))
      (cond-> {:problems (vec problems)}
        (seq tree-keys) (assoc :tree (str tree) :tree-keys tree-keys)))))

(defn gitignore-ok?
  "Does project `dir` stand with git over `.brainyard/` as /init leaves it?"
  [dir]
  (= :current (gitignore-state dir)))

(defn- bd-check
  "What `bd setup <recipe> --check` says in `dir`: `{:ok? :said}`."
  [bd dir recipe]
  (let [r (fx/run!! (fx/process-task {:dir (str dir) :out :string :err :string} bd "setup" recipe "--check")
                    version-timeout-ms)
        ok (:ok r)
        said (some->> (str (:out ok) "\n" (:err ok)) str/split-lines (map str/trim) (remove str/blank?) (str/join " "))]
    {:ok? (boolean (and ok (zero? (:exit ok)) (not (re-find #"(?i)stale|missing|not installed" (str said)))))
     :said (or said (if (:timeout r) "no answer in time" ""))}))

(def build-files
  "The files that say a project has code to describe, and how it is built."
  ["package.json" "deps.edn" "bb.edn" "project.clj" "pyproject.toml" "setup.py" "requirements.txt"
   "Cargo.toml" "go.mod" "Makefile" "justfile" "pom.xml" "build.gradle" "build.gradle.kts" "Gemfile"])

(def ^:private placeholder-mark
  ;; a phrase of the templates' project block, gone once a draft replaces it
  "drafts this block from the repository")

(defn- project-section
  "Where AGENTS.md's project section stands: `:drafted`, `:placeholder` (the
  template's, never drafted), or nil when it has none."
  [agents-md]
  (let [t (str agents-md)
        b (str/index-of t "<!-- BEGIN BRAINYARD:project -->")
        e (when b (str/index-of t "<!-- END BRAINYARD:project -->" b))]
    (when (and b e)
      (if (str/includes? (subs t b e) placeholder-mark) :placeholder :drafted))))

(declare remove-beads-blocks)

(def ^:private bd-default-profile
  ;; the words bd's AGENTS.md block sets its git default with: agents commit
  ;; only when asked (bd 1.3, "Agent Context Profiles")
  "**Conservative (default)**")

(def ^:private profile-names
  ;; a profile of bd's block, named by the project outside it
  #"(?i)\b(team-maintainer|conservative|minimal)\b")

(defn git-profile
  "Whether AGENTS.md text `agents-md` says how its agents treat git (byj-aww):
  `:unstated` when bd's block sets its conservative default (agents commit
  only when asked) and nothing outside bd's blocks names a profile of it;
  `:stated` when something outside does; nil when bd's block sets no default
  this knows. In simulation every run kept the default over a rule the person
  stated in the session, and none did once AGENTS.md named the profile
  (RFC-040 \"The Beads block's git default\")."
  [agents-md]
  (let [t (str agents-md)]
    (when (and (str/includes? t bd-default-profile)
               (not (str/includes? (remove-beads-blocks t) bd-default-profile)))
      (if (re-find profile-names (remove-beads-blocks t)) :stated :unstated))))

(def ^:private init-paths
  ;; what /init writes in a project, for saying which of it is uncommitted
  ["AGENTS.md" "CLAUDE.md" ".gitignore" ".brainyard/.gitignore" ".claude/skills" ".brainyard/profile.edn"])

(declare github-origin?)

(defn- tracker-problems
  "What of profile `p`'s issue trackers is not set up in project `dir`
  (byj-5im): beads with no `.beads/`, GitHub with no `:github-repo` and no
  github.com remote. Linear and Jira are not looked for: what reaches them
  is a credential, and the profile holds none."
  [dir p]
  (vec (for [{:keys [tracker github-repo]} (when (sequential? (:issues p)) (:issues p))
             :let [msg (case tracker
                         :beads (when-not (.isDirectory (io/file dir ".beads"))
                                  (tool-words/says "init/tracker-problems"))
                         :github (when-not (or (not (str/blank? github-repo)) (github-origin? dir))
                                   (tool-words/says "init/tracker-problems 2"))
                         nil)]
             :when msg]
         msg)))

(def ^:private tracker-names
  {:beads "beads" :github "GitHub Issues" :linear "Linear" :jira "Jira"})

(defn beads-elsewhere
  "Why /init sets no beads up in project `dir` (byj-7k4n), or nil when it
  does: its profile says where its issues are kept (`:issues`) and names no
  beads (`profile/beads-elsewhere?`), and there is no `.beads/` yet. Then
  neither bd's files (`.beads/`, its blocks, skill and hooks) nor brainyard's
  words about beads are added. No profile, or one that does not say, keeps
  beads; a `.beads/` already there is kept as it is."
  [dir]
  (let [p (profile/read-profile dir)]
    (when (and p (profile/beads-elsewhere? p) (not (.isDirectory (io/file (str dir) ".beads"))))
      (if-let [ts (seq (profile/trackers p))]
        (str "the profile keeps its issues in " (str/join ", " (map #(tracker-names % (name %)) ts)))
        "the profile names no issue tracker"))))

(defn profile-status
  "Where project `dir`'s profile stands (RFC-073): nil without one or a
  block of one, else `{:preset :trackers :problems :block}`, `:block`
  being `profile/block-state` of AGENTS.md, `:trackers`
  `profile/trackers`, and `:problems` what reading it found and its
  trackers not set up here (`tracker-problems`)."
  [dir]
  (let [p (profile/read-profile dir)
        state (profile/block-state p (slurp-if (io/file dir "AGENTS.md")))
        problems (concat (:problems p) (when p (tracker-problems dir p)))]
    (when state
      (cond-> {:block state}
        p (assoc :preset (:preset p) :trackers (profile/trackers p))
        (seq problems) (assoc :problems (vec problems))))))

(defn project-status
  "What project `dir` has for brainyard: `{:dir :git? :agents-md? :claude-md?
  :claude-imports? :beads? :bd-setup :skills :gitignored? :gitignore}`. `:bd-setup` is
  bd's own word on its Claude Code and Codex setup, when bd and `.beads/` are
  there; `:skills` the project's own (its `.brainyard`, `.claude` and
  `.agents` skills roots); `:build-files` those of `build-files` it has;
  `:project-section` where AGENTS.md's drafted section stands;
  `:beads-elsewhere` why beads is not set up here, when the profile keeps
  its issues elsewhere (`beads-elsewhere`); `:git-profile`
  whether AGENTS.md says how its agents treat git (`git-profile`); `:profile`
  the project's profile and whether AGENTS.md shows it (`profile-status`,
  RFC-073); `:deps` its dependencies' trouble, nil without a `deps.edn`
  (`deps/health`, RFC-075, byj-g6o); `:uncommitted`
  what of /init's files git has not committed (byj-gly.315.8, .10)."
  [dir & [{:keys [bd codex?]}]]
  (let [d (io/file dir)
        claude-md (slurp-if (io/file d "CLAUDE.md"))
        beads? (.isDirectory (io/file d ".beads"))]
    {:dir (.getCanonicalPath d)
     :git? (or (.exists (io/file d ".git"))
               (boolean (some-> (on-path "git")
                                (#(fx/sh {:dir (str d) :out :string :err :string} % "rev-parse" "--git-dir"))
                                :exit zero?)))
     :agents-md? (.isFile (io/file d "AGENTS.md"))
     :claude-md? (some? claude-md)
     :claude-imports? (imports-agents-md? claude-md)
     :beads? beads?
     :beads-elsewhere (beads-elsewhere d)
     :bd-setup (when (and bd beads?)
                 (cond-> {:claude (bd-check bd d "claude")}
                   codex? (assoc :codex (bd-check bd d "codex"))))
     :skills (vec (for [root (skills/roots {:project-dir (.getCanonicalPath d)})
                        :when (= :project (:scope root))
                        s (sort-by #(.getName ^java.io.File %) (or (.listFiles ^java.io.File (:dir root)) []))
                        :when (.isFile (io/file s "SKILL.md"))]
                    (str (.getName (.getParentFile ^java.io.File (:dir root))) "/" (.getName ^java.io.File s))))
     :gitignored? (gitignore-ok? d)
     :gitignore (gitignore-state d)
     :env (env-status d)
     :build-files (vec (filter #(.isFile (io/file d %)) build-files))
     :project-section (project-section (slurp-if (io/file d "AGENTS.md")))
     :git-profile (git-profile (slurp-if (io/file d "AGENTS.md")))
     :profile (profile-status d)
     :deps (deps/health d)
     :uncommitted (let [r (fx/sh {:dir (str d) :out :string :err :string}
                                 "sh" "-c" (str "git status --porcelain -- " (str/join " " init-paths) " 2>/dev/null"))]
                    (vec (remove str/blank? (map #(str/trim (str %)) (str/split-lines (str (:out r)))))))}))

;; --- the report ----------------------------------------------------------------------------

(defn- need-label [need] (case need :required "required" :feature "for a feature" "optional"))

(defn project-checks
  "The project's lines of the check, as data: `[{:id :ok :label :detail
  :text}]`, `:ok` true or false for a line marked ✓ or ✗ and nil for a note,
  `:detail` what follows the label (nil for nothing), `:text` the line as
  `report-text` prints it. `byj doctor --json` gives them (byj-mmd)."
  [p]
  (let [mark #(if % "✓" "✗")
        line (fn [id ok label detail text] {:id id :ok ok :label label :detail detail :text text})]
    (vec
     (remove nil?
             [(line :git (boolean (:git? p)) "a git repository" nil
                    (str (mark (:git? p)) " a git repository"))
              (line :agents-md (boolean (:agents-md? p)) "AGENTS.md" nil
                    (str (mark (:agents-md? p)) " AGENTS.md"))
              (let [ok (boolean (and (:claude-md? p) (:claude-imports? p)))
                    d (cond (not (:claude-md? p)) "missing"
                            (not (:claude-imports? p)) "does not import AGENTS.md (@AGENTS.md)"
                            :else "imports AGENTS.md")]
                (line :claude-md ok "CLAUDE.md" d
                      (str (mark ok) " CLAUDE.md" (if (= "imports AGENTS.md" d) " " " — ") d)))
              (if-let [why (and (not (:beads? p)) (:beads-elsewhere p))]
                ;; a note, not a ✗: nothing is missing (byj-7k4n)
                (line :beads nil "beads (.beads/)" (str "not used — " why) (str "beads: not used — " why))
                (let [parts (for [[k v] (sort-by key (:bd-setup p))]
                              (str "bd setup " (name k) ": " (if (:ok? v) "ok" (str "needs attention — " (:said v)))))]
                  (line :beads (boolean (:beads? p)) "beads (.beads/)" (when (seq parts) (str/join "; " parts))
                        (str (mark (:beads? p)) " beads (.beads/)" (str/join "" (map #(str "; " %) parts))))))
              (let [d (case (:gitignore p)
                        :current "git sees what the repository shares there; .brainyard/.gitignore names .env"
                        :ignored ".gitignore keeps it from git: /init takes .brainyard/* out and names .env in .brainyard/.gitignore"
                        :unnamed "no .brainyard/.gitignore naming .env: /init writes it"
                        :tree-env "git would take the project's .env, the application's: /init names it in .gitignore"
                        nil)]
                (line :gitignore (boolean (:gitignored? p)) ".brainyard/ for git" d
                      (str (mark (:gitignored? p)) " .brainyard/ for git" (when d ", ") d)))
              ;; byj-o2mg: a file of the environment others can read, and
              ;; byj's keys still in the work tree's .env
              (when-let [{:keys [problems tree tree-keys]} (:env p)]
                (let [d (str/join "; " (concat (for [{:keys [file message]} problems] (str file ": " message))
                                               (when (seq tree-keys)
                                                 [(str tree " has " (str/join ", " tree-keys)
                                                       ", which byj reads for one more release: move them to the home with byj env set NAME [--secret]")])))]
                  (line :env (empty? problems) "the environment's files" d
                        (str (mark (empty? problems)) " the environment's files — " d))))
              (let [d (if (seq (:build-files p)) (str/join ", " (:build-files p)) "no build files yet")]
                (line :code nil "code" d (str "code: " d)))
              (let [d (case (:project-section p)
                        :drafted "drafted"
                        ;; said for what is there: under a code line naming
                        ;; package.json, \"once it has code\" contradicted it
                        :placeholder (if (seq (:build-files p))
                                       "not drafted yet — /init drafts it from the code"
                                       "not drafted yet — /init drafts it once the project has code")
                        "none")]
                (line :project-section nil "AGENTS.md's project section" d (str "AGENTS.md's project section: " d)))
              (when-let [{:keys [preset problems block]} (:profile p)]
                (let [ok (boolean (and (#{:current :missing} block) (empty? problems)))
                      more (str (when preset (str ": " (name preset) " (.brainyard/profile.edn)"))
                                (case block
                                  :current "; AGENTS.md shows it"
                                  :stale " — AGENTS.md's profile block differs from it; /init writes it again"
                                  :missing "; byj's prompt shows it, AGENTS.md has no block of it"
                                  :orphan " — AGENTS.md shows a profile block, and there is no .brainyard/profile.edn"
                                  "")
                                (when (seq problems) (str " — " (str/join "; " problems))))]
                  (line :profile ok "profile" (not-empty (str/replace more #"^(: |; | — )" ""))
                        (str (mark ok) " profile" more))))
              ;; byj-g6o: the dependencies' own trouble, said where the
              ;; project's other setup is; `byj deps` says the rest
              (when-let [{:keys [projects problems errors warnings]} (:deps p)]
                (let [ok (empty? (concat problems errors))
                      said (concat problems errors warnings)
                      d (if (seq said)
                          (str (str/join "; " said) " (byj deps says more)")
                          (str projects (if (= 1 projects) " project" " projects")))]
                  (line :deps ok "dependencies (.brainyard/deps.edn)" d
                        (str (mark ok) " dependencies (.brainyard/deps.edn)" (if (seq said) " — " ": ") d))))
              (when (seq (:uncommitted p))
                (let [d (str/join ", " (map #(str/replace % #"^\S+\s+" "") (:uncommitted p)))]
                  (line :uncommitted nil "left uncommitted" d (str "left uncommitted: " d))))
              (let [d (if (seq (:skills p)) (str/join ", " (:skills p)) "none in the project")]
                (line :skills nil "skills" d (str "skills: " d)))]))))

(defn report-text
  "The check in words: the tools, each missing one with how to install it,
  then the project (`project-checks`). A Markdown list, single-spaced, so
  that it reads the same printed and drawn by the full-screen renderer, which
  had dropped its indentation and run its spacing together (the sim's screen
  pass, byj-gly.315.5)."
  [{:keys [tools project]}]
  (let [missing (remove :available? tools)
        mark #(if % "✓" "✗")]
    (str "Tools:\n"
         (str/join "\n" (for [t tools]
                          (str "- " (mark (:available? t)) " " (:name t)
                               (if (:available? t) (str " " (or (:version t) "(version unknown)")) " — missing")
                               (when (contains? t :signed-in?)
                                 (if (:signed-in? t) ", signed in" (str ", not signed in — " (:command t) " login")))
                               " (" (need-label (:need t)) ": " (:for t) ")")))
         (when (seq missing)
           (str "\n\nTo install what is missing (nothing is installed by this check):\n"
                (str/join "\n" (for [t missing]
                                 (str "- " (:name t) ": "
                                      (if (seq (:install t)) (str/join ", or " (map #(str "`" % "`") (:install t))) "no install hint for this platform")
                                      (when (:url t) (str " — " (:url t))))))))
         "\n\nProject " (:dir project) ":\n"
         (str/join "\n" (map #(str "- " (:text %)) (project-checks project))))))

(defn check
  "Where this machine and project `dir` stand for brainyard (`init$check`):
  `{:tools [...] :project {...} :missing-required [...] :text}`. Reads only."
  [config & [{:keys [dir path]}]]
  (let [dir (or (not-empty (str dir)) (:project-dir config) (:working-dir config) ".")
        tools (mapv #(tool-status % {:path path}) @requirements)
        by-name (into {} (map (juxt :name identity)) tools)
        project (project-status dir {:bd (get-in by-name ["bd" :path])
                                     :codex? (get-in by-name ["codex" :available?])})
        r {:tools tools :project project
           :missing-required (vec (keep #(when (and (= :required (:need %)) (not (:available? %))) (:name %)) tools))}]
    (assoc r :text (report-text r))))

;; --- writing: the starting files, never overwriting (byj-gly.309.3) ------------------------

(def templates
  "What /init writes, and how: `resources/brainyard/init/templates/index.edn`,
  each entry with its template's text under `:text`."
  (delay (vec (for [e (edn/read-string (slurp (io/resource "brainyard/init/templates/index.edn")))]
                (cond-> e
                  (:template e) (assoc :text (slurp (io/resource (str "brainyard/init/templates/" (:template e))))))))))

(defn- begin-marker [block-name] (str "<!-- BEGIN " block-name " -->"))
(defn- end-marker [block-name] (str "<!-- END " block-name " -->"))

(defn marked-blocks
  "The blocks `text` marks, in order: `[[name block] …]`, each block from its
  `<!-- BEGIN BRAINYARD… -->` to its `<!-- END … -->` line, both included.
  Only brainyard's: bd's blocks are bd's."
  [text]
  (let [text (str text)]
    (loop [from 0 out []]
      (if-let [i (str/index-of text "<!-- BEGIN BRAINYARD" from)]
        (let [close (str/index-of text " -->" i)
              block-name (subs text (+ i (count "<!-- BEGIN ")) close)
              end (str/index-of text (end-marker block-name) close)]
          (if end
            (let [stop (+ end (count (end-marker block-name)))]
              (recur stop (conj out [block-name (subs text i stop)])))
            out))
        out))))

(defn set-block
  "`text` with block `block-name` replaced by `block`, or added: before
  `before` (a marker) when the text has it, else at the end. Nothing else in
  the text changes."
  [text block-name block & [before]]
  (let [text (str text)
        b (str/index-of text (begin-marker block-name))
        e (when b (str/index-of text (end-marker block-name) b))]
    (cond
      (and b e) (str (subs text 0 b) block (subs text (+ e (count (end-marker block-name)))))
      (and before (str/index-of text before))
      (let [i (str/index-of text before)] (str (subs text 0 i) block "\n\n" (subs text i)))
      :else (str (str/trimr text) (when-not (str/blank? text) "\n\n") block "\n"))))

(def project-block
  "The block agent$init's draft of the project's own section goes in, before
  brainyard's: a later /init can rewrite it, and the person's text is never
  touched (RFC-040)."
  "BRAINYARD:project")

(defn- notes-block [notes]
  (str (begin-marker project-block) "\n" (str/trim (str notes)) "\n" (end-marker project-block)))

;; --- which byj wrote a block (byj-y3s) -------------------------------------------------------
;; A block's words are its byj's template: a byj older than the one that wrote
;; them (a container's release, before the host's build) would put its older
;; words back. Each block of the template is written with a line naming its
;; byj, and /init leaves one a newer byj wrote.

(def ^:dynamic *byj-version*
  "The version /init writes blocks as: this byj's, without -dirty; nil when it
  is no tag's (dev). Bound by the tests."
  nil)

(defn- own-version []
  (or *byj-version*
      (let [v (str/replace (str (version/version)) #"-dirty$" "")]
        (when (update/parse-version v) v))))

(def ^:private stamp-re #"<!-- byj (v[^ ]+) wrote this block[^\n]*-->\n")

(defn block-writer
  "The byj a block's line names (`v0.3.22`), or nil: a block an older byj
  wrote, or a person."
  [block]
  (second (re-find stamp-re (str block))))

(defn- unstamped [block] (str/replace (str block) stamp-re ""))

(defn- stamped
  "`block` with the line naming byj `v` after its BEGIN line; as it is with no
  `v`."
  [block v]
  (if-let [i (when v (str/index-of block "\n"))]
    (str (subs block 0 (inc i)) "<!-- byj " v " wrote this block; an older byj's /init leaves it -->\n" (subs block (inc i)))
    block))

(defn later?
  "Is version `a` after `b`: its tag's numbers, then the commits past it? nil
  when either is no tag's."
  [a b]
  (let [n #(when-let [{:keys [nums past]} (update/parse-version %)] (conj nums past))
        x (n a)
        y (n b)]
    (boolean (and x y (pos? (compare x y))))))

(defn- block-of [text block-name]
  (some (fn [[n b]] (when (= n block-name) b)) (marked-blocks text)))

(defn newer-blocks
  "The blocks of `template` that `current` has from a byj newer than `v` and
  with other words: `[{:block :by}]`, left as they are."
  [template current v]
  (vec (for [[n b] (marked-blocks template)
             :when (not= project-block n)
             :let [have (block-of current n)
                   by (block-writer have)]
             :when (and have (not= b (unstamped have)) (later? by v))]
         {:block n :by by})))

(defn- without-block-named
  "`text` without block `block-name`, marker to marker, and the blank lines
  it leaves; as it is without one (byj-2x32)."
  [text block-name]
  (let [t (str text)
        b (str/index-of t (begin-marker block-name))
        e (when b (str/index-of t (end-marker block-name) b))]
    (if (and b e)
      (let [before (str/trimr (subs t 0 b))
            after (str/replace (subs t (+ e (count (end-marker block-name)))) #"^\s+" "")]
        (cond (str/blank? after) (str before "\n")
              (str/blank? before) after
              :else (str before "\n\n" after)))
      t)))

(defn- with-template-blocks
  "`current` (nil: none) with each block of `template` but the project's: one
  with the template's words is left as it is, its line too, and one a newer byj
  wrote; the others are written, naming this byj. With `only-present?`
  (`:agents-md-profile?` off, byj-2x32) only the blocks `current` already
  has are written, kept current, and a new file is the template without
  them."
  [template current & [only-present?]]
  (let [v (own-version)
        kept (set (map :block (newer-blocks template current v)))
        others (remove #(= project-block (first %)) (marked-blocks template))]
    (reduce (fn [t [n b]]
              (let [have (block-of t n)]
                (cond (kept n) t
                      (and current have (= b (unstamped have))) t
                      :else (set-block t n (stamped b v)))))
            (or current (if only-present? (reduce without-block-named template (map first others)) template))
            (if only-present? (filter #(block-of current (first %)) others) others))))

(defn- without-beads
  "Template `text` with each `[from to]` of `pairs` (its entry's
  `:without-beads`) made: its words about beads taken out, for a project
  whose profile keeps its issues elsewhere (byj-7k4n)."
  [text pairs]
  (reduce (fn [t [from to]] (str/replace t from to)) (str text) pairs))

(defn- has-line? [text line]
  (let [norm #(-> (str/trim %) (str/replace #"^/" "") (str/replace #"/$" ""))]
    (boolean (some #(= (norm line) (norm %)) (str/split-lines (str text))))))

(defn- planned
  "What one manifest entry would make of `current` (nil: no such file)."
  [{:keys [kind text line lines header replaces removes]} current notes & [profile-block agents-md?]]
  (case kind
    :block (let [with-notes #(if (str/blank? (str notes)) %
                                 (set-block % project-block (notes-block notes) (begin-marker "BRAINYARD")))
                 ;; the profile's block, rendered from the data whenever
                 ;; there is a profile: never read back (RFC-073)
                 ;; only with :agents-md-profile?, or where AGENTS.md has
                 ;; the block already, kept current (byj-2x32)
                 with-profile #(if (and profile-block (or agents-md? (profile/shown-block %)))
                                 (set-block % profile/block-name profile-block (begin-marker "BRAINYARD"))
                                 %)]
             ;; the project's block only ever from a draft: the template's
             ;; placeholder never goes over one
             (with-profile (with-notes (with-template-blocks text current (not agents-md?)))))
    :import (cond (nil? current) text
                  (has-line? current line) current
                  :else (str (str/trimr current) "\n\n" line "\n"))
    :lines (let [;; a line an earlier /init wrote, as it writes it now (byj-9ng)
                 current (when current
                           (reduce (fn [t [old new]]
                                     (->> (str/split t #"\n" -1)
                                          (map #(if (has-line? % old) new %))
                                          (str/join "\n")))
                                   current replaces))
                 ;; and one it wrote that it takes out (byj-84c.6), with the
                 ;; blank lines that leaves run together
                 current (if (and current (seq removes))
                           (-> (->> (str/split current #"\n" -1)
                                    (remove (fn [l] (some #(has-line? l %) removes)))
                                    (str/join "\n"))
                               (str/replace #"\n{3,}" "\n\n")
                               (str/replace #"^\n+" ""))
                           current)
                 missing (remove #(has-line? current %) lines)
                 ls (str/split (str current) #"\n" -1)
                 at (when (and current (seq lines)) (first (keep-indexed (fn [i l] (when (has-line? l (first lines)) i)) ls)))]
             (cond
               (empty? missing) current
               (empty? lines) current
               ;; after the entry's first line, where the file has it: a
               ;; `!` exception means nothing before the line it excepts from
               at (str/join "\n" (concat (take (inc at) ls) missing (drop (inc at) ls)))
               :else (str (when-not (str/blank? (str current)) (str (str/trimr current) "\n\n"))
                          (when header (str header "\n"))
                          (str/join "\n" missing) "\n")))))

(defn skill-links
  "The links Claude Code needs to see the project's `.agents/skills`: one
  `{:path \".claude/skills/<name>\" :kind :link :link-to
  \"../../.agents/skills/<name>\" :action :create}` for each skill there with
  no entry of that name under `.claude/skills` — a real directory, a file or a
  link already there is left (byj-gly.309.9). brainyard and Codex read
  `.agents/skills`; Claude Code reads `.claude/skills`, and bd writes its skill
  to the first only."
  [dir]
  (vec (for [s (sort-by #(.getName ^java.io.File %) (or (.listFiles (io/file dir ".agents" "skills")) []))
             :when (.isFile (io/file s "SKILL.md"))
             :let [n (.getName ^java.io.File s)
                   target (io/file dir ".claude" "skills" n)]
             :when (not (or (.exists target)
                            (java.nio.file.Files/isSymbolicLink (.toPath target))))]
         {:path (str ".claude/skills/" n) :kind :link :link-to (str "../../.agents/skills/" n) :action :create})))

(defn- link! [dir {:keys [path link-to]}]
  (let [f (io/file dir path)]
    (io/make-parents f)
    (fx/sh {:dir (str (.getParentFile f)) :out :string :err :string} "ln" "-s" link-to (.getName f))))

(defn plan-writes
  "What /init would write in project `dir`: one `{:path :action :before :after}`
  per manifest entry, `:action` `:create`, `:update` or `:unchanged`. Writes
  nothing. `notes`, agent$init's draft of the project's section of AGENTS.md,
  goes in its own block (`project-block`); the project's profile, when it
  has one, in another, rendered from `.brainyard/profile.edn` (RFC-073) -- brainyard's blocks only with `agents-md?` (config
  `:agents-md-profile?`) or where AGENTS.md has them already (byj-2x32)."
  [dir & [{:keys [notes agents-md?]}]]
  (let [pb (some-> (profile/read-profile dir) profile/render)
        elsewhere? (some? (beads-elsewhere dir))]
    (into (vec (for [e @templates
                     :let [e (cond-> e
                               (and elsewhere? (:text e)) (update :text without-beads (:without-beads e)))
                           f (io/file dir (:path e))
                           current (slurp-if f)
                           agents? (= "AGENTS.md" (:path e))
                           after (planned e current (when agents? notes) (when agents? pb) (and agents? (boolean agents-md?)))]
                     ;; one that only takes lines out, of a file not there
                     :when (or current after)]
                 (cond-> {:path (:path e) :kind (:kind e) :before current :after after
                          :action (cond (nil? current) :create (= current after) :unchanged :else :update)}
                   (= :block (:kind e))
                   (assoc :kept (not-empty (newer-blocks (:text e) current (own-version)))))))
          (skill-links dir))))

(defn apply-writes!
  "Make the writes `plan` lists in `dir`: each file changed is first copied to
  `~/.brainyard/projects/<slug>/init/snapshots/<ms>/`, as brainyard's init-agent snapshots
  before every write. `{:writes [{:path :action}] :snapshot}`."
  [dir plan]
  (let [changes (filter #(#{:create :update} (:action %)) plan)
        snap (projects/runtime-path dir "init/snapshots" (str (System/currentTimeMillis)))]
    (doseq [{:keys [path action before after kind] :as w} changes]
      (if (= :link kind)
        (link! dir w)
        (do (when (= :update action)
              (let [s (io/file snap path)] (io/make-parents s) (spit s before)))
            (let [f (io/file dir path)] (io/make-parents f) (spit f after)))))
    (cond-> {:writes (mapv #(select-keys % [:path :action :link-to :kept]) plan)}
      (some #(= :update (:action %)) changes) (assoc :snapshot (.getCanonicalPath snap)))))

(defn- writes-text [writes dry-run?]
  (str/join "\n" (for [{:keys [path action kept]} writes]
                   (str "  " path ": "
                        (case action
                          :create (str (if dry-run? "would be created" "created")
                                       (when-let [to (some #(when (= path (:path %)) (:link-to %)) writes)]
                                         (str " — a link to " to ", for Claude Code")))
                          :update (if dry-run? "would be updated (only brainyard's part)" "updated (only brainyard's part)")
                          "already in place")
                        ;; byj-y3s: what a newer byj wrote is not put back to this one's words
                        (str/join (for [{:keys [block by]} kept]
                                    (str "\n    its " block " block left as byj " by " wrote it: this byj ("
                                         (own-version) ") is older, and would put back older words. byj update brings this one up to it.")))))))

(defn scaffold
  "Write the starting files into project `dir` (`init$scaffold`): AGENTS.md,
  CLAUDE.md importing it, `.brainyard/.gitignore` naming what is not the
  repository's there, and `.brainyard/` taken out of .gitignore — each created when
  absent; when present, only brainyard's marked blocks, the import line or the
  missing lines are written, after a snapshot. A second run writes nothing.
  `dry-run` plans and writes nothing. `{:writes :snapshot? :done :text}`,
  `:done` unless it was a dry run."
  [config & [{:keys [dir dry-run notes]}]]
  (let [dir (or (not-empty (str dir)) (:project-dir config) (:working-dir config) ".")
        plan (plan-writes dir {:notes notes :agents-md? (:agents-md-profile? config)})
        dry? (contains? #{true "true"} dry-run)
        r (if dry? {:writes (mapv #(select-keys % [:path :action :link-to :kept]) plan)} (apply-writes! dir plan))]
    (assoc r :done (not dry?)
           :text (str (if dry? "Would write, in " "Wrote, in ") (.getCanonicalPath (io/file dir)) ":\n"
                        (writes-text (:writes r) dry?)
                        (when (:snapshot r) (str "\nWhat was there before is in " (:snapshot r) "."))))))

;; --- beads: bd's own setup (byj-gly.309.4) -------------------------------------------------

(def bd-timeout-ms
  "How long one bd command is given: an init creates a Dolt database."
  120000)

(defn- bd! [bd dir & args]
  (let [r (fx/run!! (apply fx/process-task {:dir (str dir) :out :string :err :string} bd args) bd-timeout-ms)
        ok (:ok r)]
    {:argv (str/join " " (cons "bd" args))
     :ok? (boolean (and ok (zero? (:exit ok))))
     :out (str (:out ok))
     :said (str/trim (str (:out ok) (when-not (str/blank? (:err ok)) (str "\n" (:err ok)))
                          (when (:timeout r) "no answer in time")))}))

(defn remove-beads-blocks
  "`text` without bd's marked blocks (`<!-- BEGIN BEADS … -->` to `<!-- END
  BEADS … -->`), and the blank lines they leave."
  [text]
  (loop [t (str text)]
    (if-let [b (str/index-of t "<!-- BEGIN BEADS")]
      (let [e (str/index-of t "<!-- END BEADS" b)
            stop (when e (some-> (str/index-of t "-->" e) (+ 3)))]
        (if stop
          (let [before (str/trimr (subs t 0 b))
                after (str/replace (subs t stop) #"^\s+" "")]
            (recur (cond (str/blank? after) (str before "\n")
                         (str/blank? before) after
                         :else (str before "\n\n" after))))
          t))
      t)))

(defn- head [dir]
  (let [r (fx/sh {:dir (str dir) :out :string :err :string} "git" "rev-parse" "-q" "--verify" "HEAD")]
    (when (zero? (:exit r)) (str/trim (:out r)))))

(defn- commits-since [dir from]
  (let [r (fx/sh {:dir (str dir) :out :string :err :string} "git" "log" "--format=%h %s" (if from (str from "..HEAD") "HEAD"))]
    (if (zero? (:exit r)) (vec (remove str/blank? (str/split-lines (:out r)))) [])))

(defn beads
  "Set up beads in project `dir` with bd itself (`init$beads`): `bd init`
  when there is no `.beads/` (`--non-interactive --init-if-missing`, the
  prefix `prefix` or bd's default, the directory name), then `bd setup
  claude` — and `codex` when codex is installed — each only when its
  `--check` says it is not in place. bd writes its own files (`.beads/`, git
  hooks, its AGENTS.md blocks, the beads skill, `.claude` and `.codex` hooks);
  nothing of bd's is copied here. A CLAUDE.md that imports AGENTS.md is kept
  to the import: any block bd put in it is removed (RFC-040). bd commits its
  own files; the commits it made are listed. `{:ran :commits :done :text}`,
  `:done` when all bd was asked went through or nothing was to do, or
  `{:skipped}` when there is no bd, or when the profile keeps the issues
  elsewhere (`beads-elsewhere`, byj-7k4n): then bd is not run at all."
  [config & [{:keys [dir prefix codex? path]}]]
  (let [dir (or (not-empty (str dir)) (:project-dir config) (:working-dir config) ".")
        path (or path (System/getenv "PATH"))
        bd (on-path "bd" path)
        codex? (if (some? codex?) codex? (boolean (on-path "codex" path)))
        elsewhere (beads-elsewhere dir)]
    (cond
      elsewhere
      {:skipped elsewhere :done true :text (str "Beads not set up: " elsewhere " (.brainyard/profile.edn).")}
      (not bd)
      {:skipped "bd is not installed" :done false :text "Beads not set up: bd is not installed (init$check says how to install it)."}
      :else
      (let [from (head dir)
            init (when-not (.isDirectory (io/file dir ".beads"))
                   (apply bd! bd dir "init" "--non-interactive" "--init-if-missing"
                          (when-not (str/blank? (str prefix)) ["--prefix" (str/trim (str prefix))])))
            setups (when (or (nil? init) (:ok? init))
                     (vec (for [recipe (cond-> ["claude"] codex? (conj "codex"))
                                :when (not (:ok? (bd-check bd dir recipe)))]
                            (bd! bd dir "setup" recipe))))
            claude-md (io/file dir "CLAUDE.md")
            stripped (when-let [t (slurp-if claude-md)]
                       (when (and (imports-agents-md? t) (str/includes? t "<!-- BEGIN BEADS"))
                         (spit claude-md (remove-beads-blocks t))
                         true))
            ran (vec (remove nil? (cons init setups)))
            commits (commits-since dir from)
            ;; bd's skill is written now, after the scaffold's links
            links (skill-links dir)
            _ (doseq [l links] (link! dir l))]
        {:ran (mapv #(select-keys % [:argv :ok?]) ran)
         :commits commits
         :done (every? :ok? ran)
         :links (mapv :path links)
         :text (str "Beads, set up by bd:\n"
                    (if (seq ran)
                      (str/join "\n" (for [r ran] (str "  " (if (:ok? r) "✓ " "✗ ") (:argv r)
                                                       (when-not (:ok? r) (str " — " (:said r))))))
                      "  already in place (.beads/, and bd's setup checks pass)")
                    (when stripped "\n  bd's block removed from CLAUDE.md, which stays the AGENTS.md import")
                    (str/join "" (for [l links] (str "\n  linked " (:path l) " to " (:link-to l) ", for Claude Code")))
                    (when (seq commits)
                      (str "\nbd committed its own files:\n" (str/join "\n" (map #(str "  " %) commits)))))}))))

;; --- what the AGENTS.md draft is written from (byj-gly.309.5) ----------------------------

(def survey-files
  "The files a project's build, test and conventions are read from, when
  present, for agent$init's draft of its AGENTS.md section."
  ["README.md" "README" "AGENTS.md" "CLAUDE.md" "CONTRIBUTING.md"
   "package.json" "deps.edn" "bb.edn" "project.clj" "pyproject.toml" "setup.py" "requirements.txt"
   "Cargo.toml" "go.mod" "Makefile" "justfile" "pom.xml" "build.gradle" "build.gradle.kts" "Gemfile"])

(def survey-chars
  "How much of each surveyed file is kept: enough for its commands and
  conventions, not a whole manual."
  3000)

(defn- clip [s n] (let [s (str s)] (if (> (count s) n) (str (subs s 0 n) "\n…") s)))

(defn survey
  "What a project shows of itself (`init$survey`): its top-level entries, its
  CI workflows, its last commits, and the head of each of `survey-files` it
  has. Reads only. `{:text}`."
  [config & [{:keys [dir]}]]
  (let [dir (io/file (or (not-empty (str dir)) (:project-dir config) (:working-dir config) "."))
        entries (->> (or (.listFiles dir) [])
                     (remove #(#{".git" ".brainyard"} (.getName ^java.io.File %)))
                     (sort-by #(.getName ^java.io.File %))
                     (map #(str (.getName ^java.io.File %) (when (.isDirectory ^java.io.File %) "/")))
                     (take 80))
        workflows (sort (map #(.getName ^java.io.File %) (or (.listFiles (io/file dir ".github" "workflows")) [])))
        log (let [r (fx/sh {:dir (str dir) :out :string :err :string} "git" "log" "-8" "--format=%s")]
              (when (zero? (:exit r)) (str/trim (:out r))))]
    {:text (str "Top level of " (.getCanonicalPath dir) ":\n" (str/join "  " entries)
                (when (seq workflows) (str "\n\nCI workflows (.github/workflows): " (str/join ", " workflows)))
                (when-not (str/blank? log) (str "\n\nRecent commits:\n" log))
                (str/join "" (for [f survey-files
                                   :let [t (slurp-if (io/file dir f))]
                                   :when t]
                               (str "\n\n--- " f " ---\n" (clip t survey-chars)))))}))

;; --- installing: only with a yes (byj-gly.309.5) --------------------------------------------

(def install-timeout-ms
  "How long one install is given."
  600000)

(defn- runnable?
  "Is `cmd`, an install hint, one this process can run unattended — a package
  manager that asks nothing? `sudo`, an installer piped into a shell, or a
  GUI (`xcode-select`) is the person's to run."
  [cmd]
  (boolean (re-matches #"(brew|npm) install [^|;&<>`$]+" (str/trim (str cmd)))))

(defn- ask-person
  "Ask the person through the turn's own channel (RFC-012): nil when they
  allow it, else why not.
  In `:bypass` nobody is asked: nil (byj-br8z)."
  [ctx request]
  (when-not (permission/bypass? ctx)
    (if-let [pf (:permission-fn ctx)]
      (let [r (try (pf (permission/with-agent-mode ctx request)) (catch Throwable e {:denied true :reason (ex-message e)}))]
        (when-not (:allowed r) (or (not-empty (str (:reason r))) "declined")))
      "there is no person to ask in this run")))

(defn install
  "Install the tools named in `tools` (`init$install`) — each only after the
  person says yes, every time: brainyard's \"no surprise installs\"
  (`bootstrapping-design.md` §2.6). The command is the first install hint for
  this platform, and only one a package manager runs unattended
  (`runnable?`); any other is given for the person to run. A tool already
  installed is left. Headless, nothing is run: the commands are listed.
  `{:text :installed :done}`, `:done` when each one named is there now."
  [config ctx & [{:keys [tools path]}]]
  (let [names (->> (if (sequential? tools) tools (str/split (str tools) #"[\s,]+"))
                   (map str/trim) (remove str/blank?) distinct)
        by-name (into {} (map (juxt :name identity)) @requirements)
        lines (for [n names
                    :let [req (by-name n)
                          st (when req (tool-status req {:path path}))
                          cmd (first (:install st))]]
                (cond
                  (nil? req) [n nil (str n ": not one of the tools /init knows")]
                  ;; the version when it said one in time (byj-s4qc)
                  (:available? st) [n :there (str n ": already installed" (some->> (:version st) (format " (%s)")))]
                  (nil? cmd) [n nil (str n ": no install command for this platform" (when (:url req) (str " — see " (:url req))))]
                  (not (runnable? cmd)) [n nil (str n ": run it yourself — " (str/join ", or " (:install st)))]
                  :else
                  (if-let [no (ask-person ctx {:type :tool-use :action :call :tool "init$install" :pattern "init$install"
                                               :display (str "install " n " with `" cmd "`")
                                               :args {:tool n :command cmd} :effects #{:process :network}
                                               :every-time? true})]
                    [n nil (str n ": not installed (" no ") — to install it: " cmd)]
                    (let [r (fx/run!! (fx/process-task {:out :string :err :string
                                                        :env (cond-> (assoc (into {} (System/getenv)) "HOMEBREW_NO_AUTO_UPDATE" "1")
                                                              path (assoc "PATH" path))}
                                                       "/bin/sh" "-c" cmd)
                                      install-timeout-ms)
                          ok (:ok r)]
                      (if (and ok (zero? (:exit ok)))
                        [n true (str n ": installed with `" cmd "`")]
                        [n nil (str n ": `" cmd "` failed — "
                                    (clip (str/trim (str (:err ok) (:out ok) (when (:timeout r) "no answer in time"))) 600))])))))]
    {:installed (vec (keep (fn [[n ok]] (when (true? ok) n)) lines))
     :done (every? second lines)
     :text (if (seq lines)
             (str "Installing:\n" (str/join "\n" (map #(str "  " (nth % 2)) lines)))
             "")}))

;; --- the project's profile: drafted, shown, written on a yes (RFC-073, byj-71w.4) -----------

(defn- draft-lines
  "A predictor's one-a-line output as a vector, each line without the bullet
  or numbering a model may add anyway."
  [s]
  (->> (str/split-lines (str s))
       (map #(-> % str/trim (str/replace #"^(?:[-*•]|\d+[.)])\s*" "") str/trim))
       (remove str/blank?)
       vec))

(defn draft-profile
  "The profile `init/profile`'s draft describes, as `.brainyard/profile.edn`
  holds it: what the draft left blank is left out, a preset it does not know
  is left to the default, and of its autonomy lines only `axis level` pairs
  of known axes and levels are kept. Not yet resolved."
  [{:keys [goal in out done preset autonomy]}]
  (let [spec (profile/presets)
        axes (set (map :id (:axes spec)))
        levels (set (:levels spec))
        preset (keyword (str/lower-case (str/trim (str preset))))
        auto (into {} (for [l (draft-lines autonomy)
                            :let [[a lvl] (str/split (str/replace l #"[:=]" " ") #"\s+")
                                  a (some-> a not-empty keyword)
                                  lvl (some-> lvl not-empty str/lower-case keyword)]
                            :when (and (axes a) (levels lvl))]
                        [a lvl]))
        scope (cond-> {}
                (seq (draft-lines in)) (assoc :in (draft-lines in))
                (seq (draft-lines out)) (assoc :out (draft-lines out)))]
    (cond-> {:profile/version 1}
      (contains? (:presets spec) preset) (assoc :preset preset)
      (not (str/blank? (str goal))) (assoc :goal (str/trim (str goal)))
      (seq scope) (assoc :scope scope)
      (seq (draft-lines done)) (assoc :done (draft-lines done))
      (seq auto) (assoc :autonomy auto))))

(defn draft-missing
  "What a profile draft left out that the person would not mean to: no
  preset it knows (the default's stands), or no first issues (none filed,
  and /drive has nothing to work). The loop drafts once more when any
  is missing (loops/init.edn `:init/draft-whole?`); what is missing still
  is said in the question, so a yes is to what will be written (byj-kti)."
  [{:keys [preset issues]} beads?]
  (cond-> []
    (not (contains? (:presets (profile/presets)) (keyword (str/lower-case (str/trim (str preset))))))
    (conj (str "no preset: the default, " (name (:default-preset (profile/presets))) ", stands"))
    (and beads? (empty? (draft-lines issues)))
    (conj "no first issues: none are filed, and /drive has nothing to work on")))

(defn- profile-question
  "What the person is asked: the block the profile would put in AGENTS.md,
  the first issues it would file, and what the draft left out."
  [block issues missing]
  (str "write this project's profile (.brainyard/profile.edn) and show it in AGENTS.md:\n\n" block
       (when (seq issues)
         (str "\n\nand file its first issues in beads, in order:\n" (str/join "\n" (map #(str "- " (:title %)) issues))))
       (when (seq missing)
         (str "\n\nThe draft has " (str/join "; " missing)
              ". To change that, say no and run /init again saying it."))))

(defn- github-origin?
  "Whether `dir`'s own git config has a github.com remote: its issues are
  GitHub's too (as `brainyard.issues/tracker` reads it, the directory itself
  only)."
  [dir]
  (let [f (io/file (str dir) ".git" "config")]
    (boolean (and (.isFile f) (re-find #"url\s*=\s*\S*github\.com[:/]" (slurp f))))))

(defn- stage-profile!
  "Add project `dir`'s `.brainyard/profile.edn` to git as a person's own
  `git add` would, never with `-f`: an ignore the person chose — a
  `.git/info/exclude` that keeps the profile on this machine — is kept
  (byj-b0uj). A .gitignore an earlier /init wrote, ignoring `.brainyard/`
  whole, `/init check` names and /init rewrites (byj-9ng). `:staged`,
  `:ignored` when git keeps it out, nil outside a repository or when git
  fails."
  [dir]
  (when (.exists (io/file (str dir) ".git"))
    (let [git (fn [& args]
                (try (:exit (apply fx/sh {:dir (str dir) :out :string :err :string} "git" args))
                     (catch Throwable _ nil)))]
      (cond
        (= 0 (git "check-ignore" "-q" "--" ".brainyard/profile.edn")) :ignored
        (= 0 (git "add" "--" ".brainyard/profile.edn")) :staged))))

(defn- staged-words
  "What `stage-profile!`'s answer `state` says to the person; `then`, after
  a staging, what is left to do with it."
  [state then]
  (case state
    :staged (str "; added to git, " then)
    :ignored "; git ignores it here, so it is not added to git"
    ""))

(defn put-profile!
  "Write profile `data` into project `dir` as the person confirmed it:
  `.brainyard/profile.edn` pretty-printed (added to git in a
  repository unless git ignores it there: `stage-profile!`) and, when
  AGENTS.md has its profile block already or `agents-md?` (config
  `:agents-md-profile?`, byj-2x32), that block. Asks nothing: the callers are the
  ones that asked (`write-profile`, and `byj profile write`, which the
  person runs or the gate asks them about). Returns `{:file :git :block}`: its path,
  `stage-profile!`'s answer, and whether AGENTS.md's block was written."
  [dir data & [{:keys [agents-md?]}]]
  (let [f (profile/profile-file dir)
        agents (io/file (str dir) "AGENTS.md")]
    (io/make-parents f)
    (spit f (with-out-str (pp/pprint data)))
    (let [block? (and (.isFile agents) (or (boolean agents-md?) (some? (profile/shown-block (slurp agents)))))]
      (when block?
        (spit agents (set-block (slurp agents) profile/block-name (profile/render (profile/read-profile dir))
                                (begin-marker "BRAINYARD"))))
      {:file (.getPath f) :git (stage-profile! dir) :block block?})))

(defn- keyword-of [v] (when (and (some? v) (not (str/blank? (name v)))) (keyword (name v))))

(defn profile-from-json
  "A profile as `byj profile write` takes it in JSON (`json/read-str`'s
  keyword keys) made the EDN the file holds: `:profile/version` 1, the
  preset, each tracker and each autonomy level a keyword, each axis the
  qualified keyword its name says (`issue/create`)."
  [m]
  (let [m (if (map? m) m {})
        kw-vals (fn [x] (into {} (for [[k v] x] [(keyword (if (keyword? k) (subs (str k) 1) (str k))) (keyword-of v)])))]
    (cond-> (-> (dissoc m :profile/version (keyword "profile/version") :version)
                (assoc :profile/version 1))
      (:preset m) (update :preset keyword-of)
      (sequential? (:issues m)) (update :issues (fn [is] (mapv #(cond-> (into {} %) (:tracker %) (update :tracker keyword-of)) is)))
      (map? (:autonomy m)) (update :autonomy kw-vals))))

(defn profile-write
  "`byj profile write`'s work (byj-ph3): `data`, a profile as JSON reads it,
  held to the schema and, when nothing is wrong with it, written into `dir`
  (`put-profile!`). `{:ok true :file}` or `{:error :problems :stage}`, nothing
  written."
  [dir m & [opts]]
  (let [data (when (map? m) (profile-from-json m))
        problems (if (map? m)
                   (:problems (profile/resolve-profile data))
                   ["it should be a JSON object"])]
    (if (seq problems)
      {:error (str "the profile is not one byj takes: " (str/join "; " problems)) :problems (vec problems) :stage :schema}
      {:ok true :file (:file (put-profile! dir data opts))})))

(defn write-profile
  "Show the drafted profile to the person and write it on their yes
  (`init$profile`): `.brainyard/profile.edn` (added to git unless git ignores it: `stage-profile!`),
  AGENTS.md's profile block, and — with
  beads — its first issues, each after the one before. The profile says
  where the issues are kept: `:issues [{:tracker :beads}]` with beads, and
  `{:tracker :github}` too with a github.com origin remote (its repository
  is the remote's); a profile there that says where they are kept (its
  `:issues`, even `[]`) keeps its word (byj-7k4n). The goal has no epic
  (byj-yq9). Asked every time,
  in every mode, as installing is; headless nothing is written and the draft
  is shown. With `profile$edit` (`edit-profile`), the profile's only
  writer: the profile's tripwire keeps every other tool from it, and each
  writes only what the person said yes to. `{:text :written? :done}`,
  `:done` when it was written and each first issue it was to file was."
  [config ctx & [{:keys [dir issues path] :as args}]]
  (let [dir (or (not-empty (str dir)) (:project-dir config) (:working-dir config) ".")
        bd (on-path "bd" (or path (System/getenv "PATH")))
        beads? (and bd (.isDirectory (io/file dir ".beads")))
        ;; where a profile there says its issues are kept stays so: a draft
        ;; again does not take beads back in, nor drop Linear (byj-7k4n)
        had (:issues (profile/read-profile dir))
        trackers (if (sequential? had)
                   (vec had)
                   (cond-> []
                     beads? (conj {:tracker :beads})
                     (github-origin? dir) (conj {:tracker :github})))
        data (cond-> (draft-profile args) (or (sequential? had) (seq trackers)) (assoc :issues trackers))
        ;; each "title — what it must do": the title and the bead's description
        issues (vec (for [l (take 8 (draft-lines issues))
                          :let [[t d] (map str/trim (str/split l #"\s+[—–-]{1,2}\s+" 2))]]
                      {:title t :description d}))
        resolved (profile/resolve-profile data)
        problems (:problems resolved)
        block (profile/render resolved)
        filing? (and beads? (seq issues))
        missing (draft-missing args beads?)]
    (if-let [no (ask-person ctx {:type :tool-use :action :call :tool "init$profile" :pattern "init$profile"
                                 :display (profile-question block (when filing? issues) missing)
                                 :args (select-keys args [:goal :preset]) :effects #{:fs/write :process}
                                 ;; a yes to one profile is not a yes to the next (byj-8b3)
                                 :every-time? true})]
      {:written? false :done false
       :text (str "The profile was not written (" no "). The draft:\n\n" block
                  "\n\nTo change it, run /init again saying what should differ.")}
      (let [create (fn [& xs]
                     (let [r (apply bd! bd dir "create" "--silent" xs)]
                       (when (:ok? r) (last (remove str/blank? (map str/trim (str/split-lines (:out r))))))))
            ids (when filing?
                  (reduce (fn [acc {t :title d :description}]
                            (if-let [id (create "--title" t "--type" "task" "--priority" "1"
                                                "--description" (str (when-not (str/blank? d) (str d "\n\n"))
                                                                     "Toward the goal of this project's profile (.brainyard/profile.edn)."))]
                              (do (when-let [prev (peek acc)] (bd! bd dir "dep" "add" id prev))
                                  (conj acc id))
                              acc))
                          [] issues))
            agents (io/file dir "AGENTS.md")
            {:keys [git block]} (put-profile! dir data {:agents-md? (:agents-md-profile? config)})]
        {:written? true
         :done (or (not filing?) (= (count ids) (count issues)))
         :text (str (tool-words/says "init/write-profile") (name (:preset resolved)) ")"
                    (when block ", shown in AGENTS.md")
                    (staged-words git "to commit with /init's other files") "."
                    (when (seq ids)
                      (str "\nIts first issues, filed in beads:"
                           (str/join "" (map (fn [id i] (str "\n  " id " " (:title i))) ids issues))))
                    (when (and filing? (empty? ids)) "\nbd could not file its first issues.")
                    (when (seq missing) (str "\nThe draft had " (str/join "; " missing) "."))
                    (when (seq problems) (str "\nHeld back: " (str/join "; " problems))))}))))

;; --- the profile changed on the person's word (byj-8b3) -------------------------------------

(defn- given
  "`s` trimmed, or nil when blank: a field a model leaves empty is one it
  does not change."
  [s]
  (some-> s str str/trim not-empty))

(defn profile-edit
  "What `args` would make of profile `data`, as `.brainyard/profile.edn`
  holds it: `{:data}`, or `{:refused why}`. A field given replaces the
  profile's (`in`, `out` and `done` whole, one a line); a field left blank is
  kept. `autonomy`'s `axis level` lines are set over the profile's own, and
  `axis preset` drops one, so the preset's stands. A preset, axis or level
  this byj does not know is refused, not dropped: the person would be asked
  about a change that is not the one meant.

  The issues: `issues` replaces the profile's `:issues` whole, an EDN
  vector of trackers (`[{:tracker :beads} {:tracker :github :github-repo
  \"o/r\"}]`), checked by the profile's schema; `[]` drops it. A profile
  written here loses a deprecated `:goal-epic` (byj-yq9)."
  [data {:keys [goal in out done preset autonomy issues]}]
  (let [spec (profile/presets)
        axes (set (map :id (:axes spec)))
        levels (set (:levels spec))
        preset-kw (some-> (given preset) str/lower-case keyword)
        lines (for [l (draft-lines autonomy)]
                (let [[a lvl] (str/split (str/trim (str/replace l #"[:=]" " ")) #"\s+")]
                  [l (some-> a not-empty keyword) (some-> lvl not-empty str/lower-case keyword)]))
        bad-axis (first (for [[l a lvl] lines
                              :when (not (and (axes a) (or (levels lvl) (= :preset lvl))))]
                          l))
        issues-src (given issues)
        [issues-v issues-err] (when issues-src
                                (try (let [v (edn/read-string issues-src)]
                                       (if (and (vector? v) (every? map? v))
                                         [v nil]
                                         [nil "issues is not a vector of trackers"]))
                                     (catch Throwable e [nil (str "issues is not EDN (" (or (ex-message e) e) ")")])))
        bad-tracker (first (for [{t :tracker} issues-v
                                 :when (not (some #{t} profile/tracker-kinds))]
                             t))]
    (cond
      issues-err {:refused issues-err}
      (some #(nil? (:tracker %)) issues-v)
      {:refused (str "each of issues names its :tracker; the trackers are "
                     (str/join ", " (map name profile/tracker-kinds)))}
      bad-tracker
      {:refused (str "no tracker " (pr-str bad-tracker) "; the trackers are "
                     (str/join ", " (map name profile/tracker-kinds)))}
      (and preset-kw (not (contains? (:presets spec) preset-kw)))
      {:refused (str "no preset " (given preset) "; the presets are "
                     (str/join ", " (map name (keys (:presets spec)))))}
      bad-axis
      {:refused (str "\"" bad-axis "\" is not `axis level`; the axes are "
                     (str/join ", " (map #(subs (str (:id %)) 1) (:axes spec)))
                     ", the levels " (str/join ", " (map name (:levels spec))) ", or preset to drop one")}
      :else
      {:data (cond-> data
               (given goal) (assoc :goal (given goal))
               (seq (draft-lines in)) (assoc-in [:scope :in] (draft-lines in))
               (seq (draft-lines out)) (assoc-in [:scope :out] (draft-lines out))
               (seq (draft-lines done)) (assoc :done (draft-lines done))
               preset-kw (assoc :preset preset-kw)
               (seq issues-v) (assoc :issues issues-v)
               (and issues-v (empty? issues-v)) (dissoc :issues)
               true (dissoc :goal-epic)
               (seq lines) (as-> d (reduce (fn [d [_ a lvl]]
                                             (if (= :preset lvl)
                                               (update d :autonomy dissoc a)
                                               (assoc-in d [:autonomy a] lvl)))
                                           d lines)
                             (cond-> d (empty? (:autonomy d)) (dissoc :autonomy))))})))

(defn- tracker-shown
  "One tracker of a profile's `:issues` as the person reads it: its kind, its
  `:name`, and its place."
  [{:keys [tracker] :as t}]
  (str/join " " (concat [(name tracker)]
                        (for [k [:name :github-repo :linear-team :jira-site :jira-project]
                              :let [v (get t k)]
                              :when (some? v)]
                          (str (name k) " " v)))))

(defn- issues-field
  "The issue trackers' change, from profile `before` to `after`, each tracker
  on its own line; nil when they are the same. A deprecated `:goal-epic`
  dropped is said too."
  [before after]
  (let [a (vec (:issues before)) b (vec (:issues after))
        lines #(if (seq %) (str/join "" (map (fn [t] (str "\n    " (tracker-shown t))) %)) " (none)")]
    (cond-> nil
      (not= a b) (str "Issue trackers:\n  was:" (lines a) "\n  now:" (lines b))
      (and (:goal-epic before) (not (:goal-epic after)))
      (as-> s (str (when s (str s "\n")) "The goal's epic (deprecated, ignored): " (:goal-epic before) " is dropped")))))

(defn profile-changes
  "What changes from profile `before` to `after`, both as the file holds
  them, as lines the person reads: each field that differs, old then new,
  and — where the preset or an axis changed — each axis whose level differs
  once the presets are merged, saying which way it moves."
  [before after]
  (let [spec (profile/presets)
        rank (zipmap (:levels spec) (range))
        shown (fn [v] (cond (nil? v) "(none)"
                            (sequential? v) (str/join "; " v)
                            (keyword? v) (name v)
                            :else (str v)))
        field (fn [label path]
                (let [a (get-in before path) b (get-in after path)]
                  (when (not= a b)
                    (str label ":\n  was: " (shown a) "\n  now: " (shown b)))))
        ra (:autonomy (profile/resolve-profile spec before))
        rb (:autonomy (profile/resolve-profile spec after))
        axes (for [{:keys [id]} (:axes spec)
                   :let [a (get ra id) b (get rb id)]
                   :when (not= a b)]
               (str "  " (subs (str id) 1) ": " (name a) " -> " (name b)
                    (if (> (rank b) (rank a)) "  (more on its own)" "  (less on its own)")))]
    (vec (concat (keep identity [(field "Goal" [:goal]) (field "In scope" [:scope :in])
                                 (field "Out of scope" [:scope :out]) (field "Done when" [:done])
                                 (issues-field before after) (field "Preset" [:preset])])
                 (when (seq axes) [(str "How far an agent goes on its own:\n" (str/join "\n" axes))])))))

(defn edit-profile
  "Change the project's profile as the person asked (`profile$edit`): the
  fields given (`profile-edit`), shown to the person as what changes, and
  written — `.brainyard/profile.edn`, added to git as /init adds it, and
  AGENTS.md's block — only on their yes. The person's yes is asked every
  time, in every mode, and never remembered (`:every-time?`): how far an
  agent goes on its own is not the agent's to raise, and the tripwire keeps
  every other tool from the file. Headless nothing is written. Creating a
  profile is /init's: a project without one is told so. `{:text :written?}`."
  [config ctx & [{:keys [dir why] :as args}]]
  (let [dir (or (given dir) (:project-dir config) (:working-dir config) ".")
        f (profile/profile-file dir)
        [before err] (when (.isFile f)
                       (try [(edn/read-string (slurp f)) nil]
                            (catch Throwable e [nil (or (ex-message e) (str e))])))
        no (fn [why] {:written? false :text (str "The profile was not changed: " why ".")})]
    (cond
      (not (.isFile f)) (no "this project has no profile (.brainyard/profile.edn); /init drafts one with the person")
      err (no (str "it is not EDN (" err "); the person fixes it, or /init writes it again"))
      (not (map? before)) (no "it is not a map; the person fixes it, or /init writes it again")
      :else
      (let [{:keys [data refused]} (profile-edit before args)
            problems (when data (:problems (profile/resolve-profile data)))
            changes (when data (profile-changes before data))]
        (cond
          refused (no refused)
          (seq problems) (no (str "it would not hold: " (str/join "; " problems)))
          (empty? changes) (no "what was asked is what it says already")
          :else
          (let [shown (str/join "\n" changes)]
            (if-let [why (ask-person ctx {:type :tool-use :action :call :tool "profile$edit" :pattern "profile$edit"
                                          :display (str "change this project's profile (.brainyard/profile.edn), and AGENTS.md's block with it:\n\n" shown
                                                 (when-let [w (given why)] (str "\n\nWhy: " w)))
                                          :args (into {} (keep (fn [[k v]] (when-let [v (given v)] [k v])))
                                                      (dissoc args :dir))
                                          :effects #{:fs/write :process}
                                          :every-time? true})]
              {:written? false
               :text (str "The profile was not changed (" why "). What the person was asked:\n\n" shown)}
              (let [agents (io/file dir "AGENTS.md")
                    block? (and (.isFile agents) (or (:agents-md-profile? config) (some? (profile/shown-block (slurp agents)))))]
                (spit f (with-out-str (pp/pprint data)))
                (when block?
                  (spit agents (set-block (slurp agents) profile/block-name (profile/render (profile/read-profile dir))
                                          (begin-marker "BRAINYARD"))))
                {:written? true
                 :text (str "The person said yes, and the profile is changed: .brainyard/profile.edn"
                            (when block? ", and AGENTS.md's block with it")
                            (staged-words (stage-profile! dir) "not committed")
                            ".\n\n" shown)}))))))))

(defn profile-commands
  "`profile$edit`, in every session: the person says what their profile
  should say, and the model, not the person, writes the EDN (byj-8b3)."
  [config]
  [{:name "profile$edit" :kind :command
    :description (tool-words/description "profile$edit")
    :input-schema [:map
                   [:dir {:optional true} [:string {:desc (tool-words/description "profile$edit :dir")}]]
                   [:why {:optional true} [:string {:desc (tool-words/description "profile$edit :why")}]]
                   [:goal {:optional true} [:string {:desc (tool-words/description "profile$edit :goal")}]]
                   [:in {:optional true} [:string {:desc (tool-words/description "profile$edit :in")}]]
                   [:out {:optional true} [:string {:desc (tool-words/description "profile$edit :out")}]]
                   [:done {:optional true} [:string {:desc (tool-words/description "profile$edit :done")}]]
                   [:preset {:optional true} [:string {:desc (tool-words/description "profile$edit :preset")}]]
                   [:autonomy {:optional true} [:string {:desc (tool-words/description "profile$edit :autonomy")}]]
                   [:issues {:optional true} [:string {:desc (tool-words/description "profile$edit :issues")}]]]
    :output-schema [:map [:text :string] [:written? :any]]
    :effects #{:fs/write :process}
    :fn (fn [args ctx] (edit-profile config ctx args))}])

;; --- what to do next (byj-gly.337.1) --------------------------------------------------------

(def next-steps
  "What /init's answer ends with: `resources/brainyard/init/next-steps.edn`."
  (delay (edn/read-string (slurp (io/resource "brainyard/init/next-steps.edn")))))

(defn next-facts
  "The facts next-steps' `:when` names, of `project-status`'s `p`."
  [p]
  (let [code? (boolean (seq (:build-files p)))]
    (cond-> #{(if (:git? p) :git :no-git) (if code? :code :no-code)}
      (and code? (= :placeholder (:project-section p))) (conj :draft-pending)
      (seq (:uncommitted p)) (conj :uncommitted)
      (:beads? p) (conj :beads)
      ;; /drive works the issues where the profile keeps them, when it
      ;; can: beads that are here, or GitHub (byj-y0u, byj-m6f)
      (let [ts (get-in p [:profile :trackers])]
        (or (and (:beads? p) (or (empty? ts) (some #{:beads} ts))) (some #{:github} ts)))
      (conj :drivable)
      (:onboarding? p) (conj :onboarding)
      (and (= :unstated (:git-profile p))
           ;; a profile names bd's profile in byj's prompt (byj-2x32)
           (not (get-in p [:profile :preset])))
      (conj :git-unstated)
      true (conj (if (get-in p [:profile :preset]) :profile :no-profile)))))

(defn- uncommitted-files [p]
  ;; `git status --porcelain` lines: the path after the status
  (str/join " " (map #(str/replace % #"^\S+\s+" "") (:uncommitted p))))

(defn- example-lines
  "The draft's example prompts (`init/agents-md`'s `examples`), one a line,
  each without the numbering or quotes a model may add anyway."
  [examples]
  (->> (str/split-lines (str examples))
       (map #(-> % str/trim (str/replace #"^(?:[-*•]|\d+[.)])\s*" "") (str/replace #"^[\"“](.*)[\"”]$" "$1") str/trim))
       (remove str/blank?)
       (take 3)
       vec))

(defn next-text
  "What to do next in project status `p`, from `steps` (default `next-steps`):
  `{:text :prompt}` — the entries whose `:when` facts all hold, in order, as a
  single-spaced Markdown list (`report-text`'s reason), and the first `:suggest`
  among them. An entry marked `:examples?` takes `examples`, the draft's
  prompts for this project, in place of its own, the first of them as its
  suggestion (byj-gly.337.3)."
  [p & [{:keys [steps examples]}]]
  (let [facts (next-facts p)
        ex (example-lines examples)
        shown (for [e (or steps @next-steps)
                    :when (every? facts (:when e))]
                (cond-> e
                  (and (:examples? e) (seq ex)) (assoc :prompts ex :suggest (first ex))))]
    {:prompt (or (some :suggest shown) "")
     :text (if (empty? shown)
             ""
             (str "Next:\n"
                  (str/join "\n" (for [{:keys [text command prompts]} shown]
                                   (str "- " text
                                        (when command (str " `" (str/replace command "{files}" (uncommitted-files p)) "`"))
                                        (str/join "" (for [q prompts] (str "\n  - \"" q "\""))))))))}))

;; --- starter issues (byj-gly.337.2) ---------------------------------------------------------

(def onboarding
  "The starter issues /init files: `resources/brainyard/init/onboarding.edn`."
  (delay (edn/read-string (slurp (io/resource "brainyard/init/onboarding.edn")))))

(defn- labelled
  "The issues in project `dir` labelled `label`, `status` a bd status list
  (all of them when nil): `[{:id :status}]`, nil when bd cannot say."
  [bd dir label status]
  (let [r (apply bd! bd dir "list" "--label" label "--json" "--brief"
                 (if status ["--status" status] ["--all"]))]
    (when (:ok? r)
      (try (vec (for [i (json/read-str (str/trim (:out r)))
                      :when (map? i)]
                  (select-keys i [:id :status])))
           (catch Throwable _ nil)))))

(defn- fill [s vars]
  (reduce (fn [s [k v]] (str/replace s (str "{" (name k) "}") (str v))) (str s) vars))

(defn onboard
  "File the starter issues in project `dir` with bd (`init$onboard`), from
  `onboarding` (default the shipped file): its epic, then each issue whose
  `:when` facts hold, as the epic's children, each labelled `:label`, then
  the `:after` dependencies; and one `:tool` issue for each tool `missing`
  names (`{:name :for :install}`, else init$check's missing optional and
  feature tools). Nothing is filed when the project has any issue with that
  label already, closed or not, nor without bd or `.beads/`.
  `{:filed [ids] :done :text}`, or `{:skipped :done :text}`: `:done` when
  each was filed, now or before."
  [config & [{:keys [dir path missing data]}]]
  (let [dir (or (not-empty (str dir)) (:project-dir config) (:working-dir config) ".")
        path (or path (System/getenv "PATH"))
        bd (on-path "bd" path)
        {:keys [label epic issues tool]} (or data @onboarding)
        skip (fn [why] {:skipped why :done false :text (str "Starter issues not filed: " why ".")})]
    (cond
      (not bd) (skip "bd is not installed")
      (not (.isDirectory (io/file dir ".beads"))) (skip "beads is not set up here")
      :else
      (let [there (labelled bd dir label nil)]
        (cond
          (nil? there) (skip "bd could not list this project's issues")
          (seq there) {:skipped "already filed" :done true
                       :text (str "Starter issues: filed before (" (count there) ", label " label "); `bd ready` shows the open ones.")}
          :else
          (let [facts (next-facts (project-status dir))
                missing (or missing
                            (for [t (map #(tool-status % {:path path}) @requirements)
                                  :when (and (not (:available? t)) (#{:optional :feature} (:need t)))]
                              {:name (:name t) :for (:for t)
                               :install (if (seq (:install t)) (str/join ", or " (map #(str "`" % "`") (:install t))) (or (:url t) "see its site"))}))
                create! (fn [{:keys [title type priority description]} & extra]
                          (let [r (apply bd! bd dir "create" "--silent" "--title" title "--type" (or type "task")
                                         "--priority" (str (or priority 2)) "--labels" label
                                         "--description" (str description) extra)]
                            (when (:ok? r) (last (remove str/blank? (map str/trim (str/split-lines (:out r))))))))
                epic-id (create! epic)]
            (if-not epic-id
              (skip "bd create failed")
              (let [shown (filter #(every? facts (:when %)) issues)
                    ids (into {} (for [i shown
                                       :let [id (create! i "--parent" epic-id)]
                                       :when id]
                                   [(:id i) id]))
                    _ (doseq [i shown, a (:after i)
                              :when (and (ids (:id i)) (ids a))]
                        (bd! bd dir "dep" "add" (ids (:id i)) (ids a)))
                    tools (vec (keep #(create! (update-vals (select-keys tool [:title :description]) (fn [s] (fill s %)))
                                               "--type" (or (:type tool) "chore") "--priority" (str (or (:priority tool) 4))
                                               "--parent" epic-id)
                                     missing))
                    filed (into [epic-id] (concat (vals ids) tools))]
                {:filed filed
                 :done (= (count filed) (+ 1 (count shown) (count missing)))
                 :text (str "Starter issues, filed in beads (label " label "):\n  " epic-id " " (:title epic)
                            (str/join "" (for [i shown :when (ids (:id i))] (str "\n  " (ids (:id i)) " " (:title i))))
                            (str/join "" (for [[id t] (map vector tools missing)] (str "\n  " id " " (fill (:title tool) t))))
                            "\n`bd ready` shows the ones ready to start.")}))))))))

(defn onboarding-open?
  "Whether project `dir` has open starter issues (the label `onboarding`
  gives them)."
  [dir & [{:keys [path]}]]
  (let [bd (on-path "bd" (or path (System/getenv "PATH")))]
    (boolean (and bd (.isDirectory (io/file dir ".beads"))
                  (seq (labelled bd dir (:label @onboarding) "open,in_progress"))))))

(defn next-step
  "What to do next in project `dir` as it stands now (`init$next`): with
  `:onboarding` among the facts when it has open starter issues."
  [config & [{:keys [dir path examples]}]]
  (let [dir (or (not-empty (str dir)) (:project-dir config) (:working-dir config) ".")]
    (next-text (cond-> (project-status dir)
                 (onboarding-open? dir {:path path}) (assoc :onboarding? true))
               {:examples examples})))

;; --- the commands --------------------------------------------------------------------------

(defn commands
  "The `init$*` commands (RFC-040)."
  [config]
  [{:name "init$check" :kind :command
    :description (tool-words/description "init$check")
    :input-schema [:map [:dir {:optional true} [:string {:desc (tool-words/description "init$check :dir")}]]]
    :output-schema [:map [:text :string] [:tools :any] [:project :any] [:missing-required :any]]
    :effects #{:fs/read :process}
    :fn (fn [args _] (check config args))}
   {:name "init$scaffold" :kind :command
    :description (tool-words/description "init$scaffold")
    :input-schema [:map
                   [:dir {:optional true} [:string {:desc (tool-words/description "init$scaffold :dir")}]]
                   [:dry-run {:optional true} [:any {:desc (tool-words/description "init$scaffold :dry-run")}]]
                   [:notes {:optional true} [:string {:desc (tool-words/description "init$scaffold :notes")}]]]
    :output-schema [:map [:text :string] [:writes :any] [:snapshot {:optional true} :string] [:done :boolean]]
    :effects #{:fs/read :fs/write}
    :fn (fn [args _] (scaffold config args))}
   {:name "init$beads" :kind :command
    :description (tool-words/description "init$beads")
    :input-schema [:map
                   [:dir {:optional true} [:string {:desc (tool-words/description "init$beads :dir")}]]
                   [:prefix {:optional true} [:string {:desc (tool-words/description "init$beads :prefix")}]]]
    :output-schema [:map [:text :string] [:ran {:optional true} :any] [:commits {:optional true} :any] [:skipped {:optional true} :string] [:done :boolean]]
    :effects #{:fs/write :process}
    :fn (fn [args _] (beads config args))}
   {:name "init$survey" :kind :command
    :description (tool-words/description "init$survey")
    :input-schema [:map [:dir {:optional true} [:string {:desc (tool-words/description "init$survey :dir")}]]]
    :output-schema [:map [:text :string]]
    :effects #{:fs/read :process}
    :fn (fn [args _] (survey config args))}
   {:name "init$next" :kind :command
    :description (tool-words/description "init$next")
    :input-schema [:map
                   [:dir {:optional true} [:string {:desc (tool-words/description "init$next :dir")}]]
                   [:examples {:optional true} [:string {:desc (tool-words/description "init$next :examples")}]]]
    :output-schema [:map [:text :string] [:prompt :string]]
    :effects #{:fs/read :process}
    :fn (fn [args _] (next-step config args))}
   {:name "init$onboard" :kind :command
    :description (tool-words/description "init$onboard")
    :input-schema [:map [:dir {:optional true} [:string {:desc (tool-words/description "init$onboard :dir")}]]]
    :output-schema [:map [:text :string] [:filed {:optional true} :any] [:skipped {:optional true} :string] [:done :boolean]]
    :effects #{:fs/write :process}
    :fn (fn [args _] (onboard config args))}
   {:name "init$profile" :kind :command
    :description (tool-words/description "init$profile")
    :input-schema [:map
                   [:dir {:optional true} [:string {:desc (tool-words/description "init$profile :dir")}]]
                   [:goal {:optional true} [:string {:desc (tool-words/description "init$profile :goal")}]]
                   [:in {:optional true} [:string {:desc (tool-words/description "init$profile :in")}]]
                   [:out {:optional true} [:string {:desc (tool-words/description "init$profile :out")}]]
                   [:done {:optional true} [:string {:desc (tool-words/description "init$profile :done")}]]
                   [:preset {:optional true} [:string {:desc (tool-words/description "init$profile :preset")}]]
                   [:autonomy {:optional true} [:string {:desc (tool-words/description "init$profile :autonomy")}]]
                   [:issues {:optional true} [:string {:desc (tool-words/description "init$profile :issues")}]]]
    :output-schema [:map [:text :string] [:written? :any] [:done :boolean]]
    :effects #{:fs/write :process}
    :fn (fn [args ctx] (write-profile config ctx args))}
   {:name "init$install" :kind :command
    :description (tool-words/description "init$install")
    :input-schema [:map [:tools [:any {:desc (tool-words/description "init$install :tools")}]]]
    :output-schema [:map [:text :string] [:installed :any] [:done :boolean]]
    :effects #{:process :network}
    :fn (fn [args ctx] (install config ctx args))}])
