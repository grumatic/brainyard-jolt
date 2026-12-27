;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.main
  "The `byj` CLI: `run`, the default, is brainyard's multi-turn session, an
  outer loop nesting the ReAct loop; `ask` (or `--prompt`) runs the ReAct
  loop on one or more questions and exits.

    jolt run:byj [options] [\"question\"]   jolt ask:byj [options] \"question\"
    target/byj [run] [options] [question…]   target/byj --prompt \"question\""
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [brainyard.agent :as agent]
            [brainyard.effect :as fx]
            [brainyard.env-files :as env-files]
            [brainyard.json :as json]
            [brainyard.llm :as llm]
            [brainyard.mcp :as mcp]
            [brainyard.tools :as tools]
            [brainyard.config :as config]
            [brainyard.configbox :as configbox]
            [brainyard.delegates :as delegates]
            [brainyard.deps :as deps]
            [brainyard.events :as events]
            [brainyard.launch :as launch]
            [brainyard.mcp-registry :as mcp-registry]
            [brainyard.acp :as acp]
            [brainyard.context :as context]
            [brainyard.permission :as permission]
            [brainyard.persist :as persist]
            [brainyard.profile :as profile]
            [brainyard.schedule :as schedule]
            [brainyard.teams :as teams]
            [brainyard.web-share :as web-share]
            [brainyard.share :as share]
            [brainyard.workflow :as workflow]
            [brainyard.worktree :as worktree]
            [brainyard.children :as children]
            [brainyard.trajectory :as trajectory]
            [brainyard.claude-agent :as claude-agent]
            [brainyard.init :as init]
            [brainyard.line-input :as line-input]
            [brainyard.claude-host :as claude-host]
            [brainyard.claude-sessions :as claude-sessions]
            [brainyard.codex-host :as codex-host]
            [brainyard.codex-sessions :as codex-sessions]
            [brainyard.sandbox :as sandbox]
            [brainyard.bt :as bt]
            [brainyard.agents :as agents]
            [brainyard.toolbox :as toolbox]
            [brainyard.words :as words]
            [brainyard.agent-cases :as agent-cases]
            [brainyard.agent-pack :as agent-pack]
            [brainyard.agent-parts :as agent-parts]
            [brainyard.agent-reach :as agent-reach]
            [brainyard.project-loops :as project-loops]
            [brainyard.project-views :as project-views]
            [brainyard.rail-state :as rail-state]
            [brainyard.project-overview :as project-overview]
            [brainyard.issues :as issues]
            [brainyard.memory-rail :as memory-rail]
            [brainyard.self-improve-rail :as self-improve-rail]
            [brainyard.activity :as activity]
            [brainyard.emacs :as emacs]
            [brainyard.json :as json]
            [brainyard.hook-serve :as hook-serve]
            [brainyard.unix-socket :as us]
            [brainyard.tool-hook :as tool-hook]
            [brainyard.changes :as changes]
            [brainyard.terminal :as terminal]
            [brainyard.links :as links]
            [brainyard.tui-frame :as frame]
            [brainyard.channel :as channel]
            [brainyard.cli-help :as cli-help]
            [brainyard.catalog :as catalog]
            [jolt.ffi :as ffi]
            [brainyard.loop-author :as loop-author]
            [brainyard.predictor :as predictor]
            [brainyard.programs :as programs]
            [brainyard.projects :as projects]
            [brainyard.improve-propose :as improve-propose]
            [brainyard.improve-sweep :as improve-sweep]
            [brainyard.loop-tasks :as loop-tasks]
            [brainyard.loop-eval :as loop-eval]
            [brainyard.loop-proposals :as loop-proposals]
            [brainyard.loop-watch :as loop-watch]
            [brainyard.session :as session]
            [brainyard.tasks :as tasks]
            [brainyard.tui :as tui]
            [brainyard.version :as version]
            [brainyard.update :as update]
            [jolt.http-client :as http]))

(defn- globs [s] (vec (remove str/blank? (map str/trim (str/split (str s) #",")))))
(defn- effects [s] (set (map keyword (globs s))))

(def ^:private command-names
  #{"ask" "run" "programs" "session" "update" "init" "doctor" "agent" "acp" "emacs" "turns" "hook" "loops" "improve" "project" "config" "deps" "profile" "workflow" "env" "mcp" "schedule" "skill" "tool" "predictor"})

(def ^:private command-aliases
  "Old names a command still answers to: `sessions` (brainyard's `by
  sessions`) and `agents`, singular since byj-gly.435 — `session list`,
  `agent NAME` — and `projects` (brainyard's `by projects`), one with `project`
  since byj-84c, kept for scripts and the programs that ask by the old one —
  and `flow`, whose subcommands are `loops`' since byj-6b9o: a loop checked,
  inspected and edited is the loop measured, and a workflow (RFC-076) is
  another thing."
  {"sessions" "session" "agents" "agent" "projects" "project" "flow" "loops" "skills" "skill" "tools" "tool" "predictors" "predictor"})

(def ^:private loop-author-subs
  "`byj loops`' subcommands that check, inspect and edit a loop without
  running it (RFC-022), `loop-author-command`'s; the rest are
  `loops-command`'s (RFC-071)."
  #{"check" "status" "brief" "probe" "patch" "format"})

(defn- settle-command
  "The command the parsed words come to. None named is `run`, a session,
  whose first questions are `-q`'s, a turn each (byj-gxh); `--prompt` makes
  `run` (named or not) `ask`, one question answered and done, as `claude -p`
  — whose `-p` is byj's, and brainyard's, `--provider`. `--attach` with no
  command named is `ask` too, the one command it means anything to, as when
  `ask` was the default.

  A first bare word that names no command is a command this byj does not
  have — a typo, or a client probing for one an older byj lacks — never a
  question: `:unknown-command`, refused before a turn could start and a
  session be saved (byj-tyz). Bare words were once a session's first turn
  (byj-4dx), which made every such word a model's turn. `run` named takes
  none either."
  [{:keys [command command-named? prompt attach first-word words] :as opts}]
  (cond
    (and prompt (contains? #{nil :run :ask} command)) (assoc opts :command :ask)
    prompt (update opts :errors (fnil conj [])
                   (str "--prompt asks one question, not `" (name command) "`: byj --prompt TEXT"))
    (and attach (not command-named?)) (assoc opts :command :ask)
    (and first-word (not command-named?)) (assoc opts :command :run :unknown-command first-word)
    (and (= :run command) (seq words))
    (update opts :errors (fnil conj [])
            (str "byj run takes its first question by -q, not as words: byj run -q "
                 (pr-str (str/join " " words))))
    :else (update opts :command #(or % :run))))

(defn- positive-long
  "`s` as a whole number above 0, or nil."
  [s]
  (when-let [n (parse-long s)]
    (when (pos? n) n)))

(defn- number-opt
  "`opts` with `k` as `parse` reads the value `v` of `flag`, or an error
  saying what it needs: a value that is no number was once dropped, and the
  run went on with the default (byj-1v78.1)."
  [opts flag k v parse what]
  (if-let [n (some-> v parse)]
    (assoc opts k n)
    (update opts :errors (fnil conj []) (str flag " needs " what ", not " (pr-str v)))))

(defn- subcommand-error
  "What `command` says of a subcommand it does not have, or of none given,
  with those it has."
  [command sub subcommands]
  (str command ": " (if (str/blank? (str sub)) "needs a subcommand" (str "unknown subcommand " (pr-str sub)))
       " — " subcommands))

(def ^:private value-flags
  "The options that mean nothing without the value after them. One the command
  line ends on was once dropped without a word, and a trailing `-p` undid the
  `-p` before it, so the default model was asked (byj-1v78.46). The options
  `number-opt` reads and `-r`, `--prompt` say their own; `--share` and
  `--report` stand alone."
  #{"-p" "--provider" "-m" "--model" "-C" "--working-dir" "-l" "--loop" "-q" "--question" "--params" "--print-predictor"
    "--web-port" "--web-bind" "--web-user" "--web-pass" "--web-max-clients" "--abilities" "--procedures" "--example" "-A" "--attach"
    "--kind" "--project" "--by" "--judge" "--tasks" "--against" "--aim" "--copy" "--words" "--why" "--scope" "--session" "--plan" "--stage"
    "--rubric" "--id" "--events" "--agent" "--agent-spec" "--label" "--leader" "--permission-mode" "--skills" "--sandbox-profile"
    "--sandbox-allow-write" "--ask" "--allow" "--deny" "--ask-effects" "--deny-effects" "--allow-path" "--metric" "--split"
    "--optimizer" "--lm" "--teacher-lm" "--name" "--teacher-tier" "--tier" "--candidate" "--from" "--reason" "--answer" "--seed"
    "--paper" "--bank" "--exposure" "--statuses" "--out" "--class" "--title" "--note" "--workspace" "--grade-out" "--grades" "--prefix"
    "--log" "--socket" "--todo" "--expect-hash"})

(defn parse-args
  "The command line as opts. The command is the first word that is neither an
  option nor an option's value, when it names one; any other first word is
  a command byj does not have (`settle-command`). So
  options stand before the command as well as after it — `byj -C DIR eval
  exam`, as `git -C DIR status` — where once only the first argument was
  read for it, and `byj -C DIR eval exam` asked the default model \"eval
  exam\" (byj-gly.420)."
  [args]
  (settle-command
    (loop [[a & more :as args] args, opts {:command nil :questions []}]
      (cond
        (empty? args) opts
        (and (empty? more) (or (value-flags a) (and (= "--check" a) (= :loops (:command opts)))))
        (recur more (update opts :errors (fnil conj []) (str a " needs a value")))
        :else
        (case a
          ("-p" "--provider") (recur (rest more) (assoc opts :provider (keyword (first more))))
          ("-m" "--model") (recur (rest more) (assoc opts :model (first more)))
          ("-C" "--working-dir") (recur (rest more) (assoc opts :working-dir (first more)))
          ("-n" "--max-iterations") (recur (rest more) (number-opt opts a :max-iterations (first more) positive-long "a whole number above 0"))
          ("-l" "--loop") (recur (rest more) (assoc opts :loop (first more)))
          ;; a question, each its own turn in order: a session's first ones
          ;; (byj-gxh), bare words being a command byj does not have
          ("-q" "--question") (recur (rest more) (update opts :questions conj (first more)))
          ;; one question, answered and done: run becomes ask (byj-4dx)
          "--prompt" (if (and (seq more) (not (str/blank? (first more))))
                       (recur (rest more) (-> opts (assoc :prompt true) (update :questions conj (first more))))
                       (recur (rest more) (update opts :errors (fnil conj []) "--prompt needs the question: --prompt TEXT")))
          "--print-tree" (recur more (assoc opts :print-tree true))
          "--print-config" (recur more (assoc opts :print-config true))
          ("-r" "--resume") (recur (rest more)
                                   (if (str/blank? (first more))
                                     (update opts :errors (fnil conj []) (str a " needs a session id"))
                                     (assoc opts :resume (first more))))
          "--resume-latest" (recur more (assoc opts :resume-latest true))
          "--resume-run" (recur more (assoc opts :resume-run true))
          "--sessions" (recur more (assoc opts :sessions true))
          "--no-persist" (recur more (assoc opts :persist-session? false))
          "--params" (recur (rest more) (assoc opts :params-file (first more)))
          "--print-predictor" (recur (rest more) (assoc opts :print-predictor (first more)))
          ("-v" "--verbose") (recur more (assoc opts :verbose true))
          "--tui" (recur more (assoc opts :tui true))
          ("-i" "--inline") (recur more (assoc opts :inline true))
          ;; sharing the session in the browser through ttyd (byj-gly.22): brainyard's flags
          ("--web" "--web-tmux" "--web-readonly" "--web-once")
          (recur more (assoc opts (first (web-share/flags a)) true))
          ("--web-port" "--web-max-clients")
          (recur (rest more) (number-opt opts a (first (web-share/flags a)) (first more)
                                         #(let [n (parse-long %)] (when (and n (<= 0 n 65535)) n))
                                         "a whole number from 0"))
          ("--web-bind" "--web-user" "--web-pass")
          (recur (rest more) (assoc opts (first (web-share/flags a)) (first more)))
          ;; the session shared through the byj-share sidecar (RFC-043): link, class:CODE,
          ;; or an ended share's id to reopen with -r (shr_…)
          "--share" (recur (rest more) (assoc opts :share (or (first more) "")))
          "--trace-prompts" (recur more (assoc opts :verbose true :trace-prompts true))
          "--json" (recur more (assoc opts :json true))
          "--abilities" (recur (rest more) (assoc opts :abilities (vec (remove str/blank? (str/split (str (first more)) #",")))))
          "--procedures" (recur (rest more) (assoc opts :procedures (vec (remove str/blank? (str/split (str (first more)) #",")))))
          "--example" (recur (rest more) (assoc opts :example (first more)))
          "--test" (recur more (assoc opts :test true))
          ("-A" "--attach") (recur (rest more) (assoc opts :attach (first more)))
          ("-t" "--timeout") (recur (rest more) (number-opt opts a :timeout-secs (first more) parse-long "a whole number"))
          "--live" (recur more (assoc opts :live true))
          "--all" (recur more (assoc opts :all true))
          ;; `project add|list`: a project's kind, default or chats (byj-vpaj)
          "--kind" (recur (rest more) (assoc opts :kind (str (first more))))
          ;; `session list`: another registered project's sessions, or every one's (byj-cczg)
          "--project" (recur (rest more) (assoc opts :project (str (first more))))
          "--projects" (recur more (assoc opts :project "*"))
          "--force" (recur more (assoc opts :force true))
          "--by" (recur (rest more) (assoc opts :by (mapv keyword (globs (first more)))))
          "--judge" (recur (rest more) (assoc opts :judge (first more)))
          "--turn" (recur (rest more) (number-opt opts a :turn (first more) parse-long "a whole number"))
          "--sample" (recur (rest more) (number-opt opts a :sample (first more) parse-long "a whole number"))
          "--top" (recur (rest more) (number-opt opts a :top (first more) parse-long "a whole number"))
          "--k" (recur (rest more) (number-opt opts a :k (first more) parse-long "a whole number"))
          "--tasks" (recur (rest more) (assoc opts :tasks (first more)))
          ;; `loops eval` (RFC-071): the evaluation's spend cap, in USD, and
          ;; what the candidate is meant to improve
          "--max-cost" (recur (rest more) (number-opt opts a :max-cost (first more) parse-double "a number of dollars"))
          ;; `improve run`: the proposer that is no model, and the run's ceiling (byj-60wn.16)
          "--mechanical" (recur more (assoc opts :mechanical true))
          "--max-usd" (let [v (first more) n (when v (parse-double v))]
                        (if (and n (pos? n))
                          (recur (rest more) (assoc opts :max-usd n))
                          (recur (rest more) (update opts :errors (fnil conj []) (str "--max-usd needs dollars above 0, not " (pr-str v))))))
          "--against" (recur (rest more) (assoc opts :against (first more)))
          "--aim" (recur (rest more) (assoc opts :aim (keyword (first more))))
          "--keep" (recur more (assoc opts :keep true))
          ;; `agent try`: a project path the scratch copy takes, again for more
          "--copy" (recur (rest more) (update opts :copy (fnil conj []) (first more)))
          ;; `loops eval`: a candidate wording, laid out as .brainyard/words/ (byj-8wu.2)
          "--words" (recur (rest more) (assoc opts :words-dir (first more)))
          ;; `loops propose`: why, in words; the bundled loop as the candidate
          "--why" (recur (rest more) (assoc opts :why (first more)))
          "--scope" (recur (rest more) (assoc opts :scope (first more)))
          ;; `env set|unset`: a .secrets.env's key, and the session whose own (byj-o2mg)
          "--secret" (recur more (assoc opts :secret true))
          ;; `mcp catalog`: the MCP Registry searched too (byj-59pf)
          "--registry" (recur more (assoc opts :registry true))
          "--session" (recur (rest more) (assoc opts :session (first more)))
          ;; `deps write`: the local file, not the spec (byj-9dv)
          "--local" (recur more (assoc opts :local true))
          "--bundled" (recur more (assoc opts :bundled true))
          ;; `loops eval|propose`: each turn in this byj, not a sandboxed child
          "--in-process" (recur more (assoc opts :in-process true))
          ;; `loops tasks build`: a dogfood plan's stage checks as the set's
          "--plan" (recur (rest more) (assoc opts :plan (first more)))
          "--stage" (recur (rest more) (assoc opts :stage (first more)))
          "--rubric" (recur (rest more) (assoc opts :rubric (first more)))
          "--id" (recur (rest more) (assoc opts :experiment-id (first more)))
          "--port" (recur (rest more) (number-opt opts a :port (first more) parse-long "a whole number"))
          "--settings" (recur more (assoc opts :settings true))
          "--events" (recur (rest more) (assoc opts :events (globs (first more))))
          "--serve" (recur more (assoc opts :serve true))
          "--agent" (recur (rest more) (assoc opts :agent (first more)))
          "--agent-spec" (recur (rest more) (assoc opts :agent-spec (first more)))
          "--label" (recur (rest more) (assoc opts :label (first more)))
          "--leader" (recur (rest more) (assoc opts :leader (first more)))
          "--permission-mode" (recur (rest more)
                                     (let [m (keyword (first more))]
                                       (if-let [why (when-not (= :bypass m) (permission/mode-refused m))]
                                         (update opts :errors (fnil conj []) (str "--" why))
                                         (assoc opts :permission-mode m))))
          "--sandbox" (recur more (assoc opts :sandbox true))
          "--container" (recur more (assoc opts :container true))
          ;; eval bench's skill axis (byj-gly.288.34): skills roots, or none at all
          "--skills" (recur (rest more) (assoc opts :skills (vec (remove str/blank? (str/split (str (first more)) #",")))))
          "--no-skills" (recur more (assoc opts :skills :none))
          "--sandbox-profile" (recur (rest more) (assoc opts :sandbox-profile (first more)))
          "--sandbox-allow-write" (recur (rest more) (update opts :sandbox-allow-write (fnil conj []) (first more)))
          "--sandbox-no-network" (recur more (assoc opts :sandbox-no-network true))
          "--ask" (recur (rest more) (assoc opts :tool-approval-patterns (globs (first more))))
          "--allow" (recur (rest more) (assoc opts :tool-allow-tools (globs (first more))))
          "--deny" (recur (rest more) (assoc opts :tool-deny-tools (globs (first more))))
          "--ask-effects" (recur (rest more) (assoc opts :tool-ask-effects (effects (first more))))
          "--deny-effects" (recur (rest more) (assoc opts :tool-deny-effects (effects (first more))))
          "--allow-path" (recur (rest more) (update opts :allowed-dirs (fnil into []) (globs (first more))))
          "--no-path-permission" (recur more (assoc opts :path-permission? false))
          ("-h" "--help") (recur more (assoc opts :help true))
          ("-V" "--version") (recur more (assoc opts :version true))
          "--metric" (recur (rest more) (assoc opts :metric (first more)))
          ;; an analytics report on a session (byj-gly.288.39): its instruction, "" the default
          "--report" (recur (rest more) (assoc opts :report (or (first more) "")))
          "--reports" (recur more (assoc opts :reports true))
          "--pdf" (recur more (assoc opts :pdf true))
          "--split" (recur (rest more) (assoc opts :split (first more)))
          "--repeats" (recur (rest more) (number-opt opts a :repeats (first more) parse-long "a whole number"))
          "--parallel" (recur (rest more) (number-opt opts a :parallel (first more) parse-long "a whole number"))
          "--max-calls" (recur (rest more) (number-opt opts a :max-calls (first more) parse-long "a whole number"))
          "--max-tokens" (recur (rest more) (number-opt opts a :max-tokens (first more) parse-long "a whole number"))
          "--optimizer" (recur (rest more) (assoc opts :optimizer (first more)))
          ;; how many candidates a search of `programs compile` makes (byj-60wn.23)
          "--trials" (let [v (first more) n (when v (parse-long v))]
                       (if (and n (pos? n))
                         (recur (rest more) (assoc opts :trials n))
                         (recur (rest more) (update opts :errors (fnil conj []) (str "--trials needs a whole number above 0, not " (pr-str v))))))
          ;; programs eval|compile's model, provider/model (brainyard's --lm);
          ;; programs/resolve-eval-lm reads the label (byj-gly.438)
          "--lm" (recur (rest more) (assoc opts :lm (first more)))
          "--teacher-lm" (recur (rest more) (assoc opts :teacher-lm (first more)))
          ;; what a command names: byj agent's one agent (byj-gly.441)
          "--name" (recur (rest more) (assoc opts :name (first more)))
          "--teacher-tier" (recur (rest more) (assoc opts :teacher-tier (first more)))
          "--max-bootstrapped" (recur (rest more) (number-opt opts a :max-bootstrapped (first more) parse-long "a whole number"))
          ;; `programs build-dataset`: at most N examples (byj-pqln)
          "--max-examples" (recur (rest more) (number-opt opts a :max-examples (first more) parse-long "a whole number"))
          "--tier" (recur (rest more) (assoc opts :tier (first more)))
          "--yes" (recur more (assoc opts :yes true))
          "--sure" (recur more (assoc opts :sure true))
          "--candidate" (recur (rest more) (assoc opts :candidate (first more)))
          ;; `loops tasks build --check CMD` (RFC-071) takes a command;
          ;; everywhere else --check is a flag (update, init)
          "--check" (if (= :loops (:command opts))
                      (recur (rest more) (assoc opts :check-cmd (first more)))
                      (recur more (assoc opts :check true)))
          "--from" (recur (rest more) (assoc opts :from (globs (first more))))
          "--rollback" (recur more (assoc opts :rollback true))
          "--install" (recur more (assoc opts :install true))
          "--no-guide" (recur more (assoc opts :no-guide true))
          "--no-open" (recur more (assoc opts :no-open true))
          "--no-process" (recur more (assoc opts :no-process true))
          "--no-prompts" (recur more (assoc opts :no-prompts true))
          "--reason" (recur (rest more) (assoc opts :reason (first more)))
          "--answer" (recur (rest more) (assoc opts :answer (first more)))
          "--seed" (recur (rest more) (assoc opts :seed (first more)))
          "--accept" (recur more (assoc opts :accept true))
          "--paper" (recur (rest more) (assoc opts :paper (first more)))
          "--bank" (recur (rest more) (assoc opts :bank (first more)))
          "--exposure" (recur (rest more) (assoc opts :exposure (first more)))
          "--statuses" (recur (rest more) (assoc opts :statuses (first more)))
          "--out" (recur (rest more) (assoc opts :out (first more)))
          "--watch" (recur more (assoc opts :watch true))
          "--relay" (recur more (assoc opts :relay true))
          "--no-record" (recur more (assoc opts :no-record true))
          "--finish" (recur more (assoc opts :finish true))
          "--no-share" (recur more (assoc opts :no-share true))
          "--publish" (recur more (assoc opts :publish true))
          "--class" (recur (rest more) (assoc opts :class (first more)))
          "--title" (recur (rest more) (assoc opts :title (first more)))
          "--note" (recur (rest more) (assoc opts :note (first more)))
          "--workspace" (recur (rest more) (assoc opts :workspace (first more)))
          "--grade-out" (recur (rest more) (assoc opts :grade-out (first more)))
          "--grades" (recur (rest more) (assoc opts :grades (first more)))
          "--prefix" (recur (rest more) (assoc opts :prefix (first more)))
          "--log" (recur (rest more) (assoc opts :log (first more)))
          "--socket" (recur (rest more) (assoc opts :socket (first more)))
          "--idle" (let [v (first more) n (when v (parse-long v))]
                     (if (and n (pos? n))
                       (recur (rest more) (assoc opts :idle n))
                       (recur (rest more) (update opts :errors (fnil conj []) (str "--idle needs a number of seconds, not " (pr-str v))))))
          "--todo" (recur (rest more) (assoc opts :todo-slug (first more)))
          "--expect-hash" (recur (rest more) (assoc opts :expect-hash (first more)))
          (cond
            ;; a negative number is a value: `config set KEY -5`
            (and (str/starts-with? a "-") (not (re-matches #"-\d+(\.\d+)?" a)))
            (recur more (update opts :errors (fnil conj []) (str "unknown option " a)))
            ;; the first bare word: the command, when it names one
            (and (nil? (:command opts)) (command-names (command-aliases a a)))
            (recur more (assoc opts :command (keyword (command-aliases a a)) :command-named? true))
            :else
            (recur more (cond-> (-> opts (update :command #(or % :run)) (update :questions conj a)
                                    (update :words (fnil conj []) a))
                          ;; the word a command would have been (byj-tyz)
                          (nil? (:command opts)) (assoc :first-word a)))))))))

(defn- help-words
  "The words the help is asked by: the command, when one was named, and the
  words after it — read off the parsed opts, so an option before the command
  and its value are passed over as `parse-args` passes them over. From the
  raw args, `byj -p mock session -h` read no command past `-p` and printed
  the top page (byj-gly.436)."
  [{:keys [command command-named? questions]}]
  (if command-named? (cons (name command) questions) []))

;; --- .env ----------------------------------------------------------------------

(def parse-dotenv launch/parse-dotenv)
(def env-fn launch/env-fn)

(declare err-println)

(def fallback-lm launch/fallback-lm)

(defn run-lm-choice
  "Which provider and model a run asks (`launch/lm-choice`), a bad
  `:default-lm` said on stderr."
  [provider model config]
  (launch/lm-choice provider model config err-println))

;; --- tracing -------------------------------------------------------------------

(def ^:dynamic *restart*
  "Where a run's /restart asks `-main` to run byj again (byj-8uy0): an atom
  `-main` binds around each run, which the run's front end sets to
  `{:resume id}` or `{:resume-run true}`. Unbound — a test calling `main*` —
  there is no `:restart!` seam, and /restart says it is not offered."
  nil)

(defn restart-args
  "The command line /restart runs again (byj-8uy0): this one, less its
  questions, already asked, and what it resumed, with what brings back what
  was open: `--resume-run` for the full-screen renderer's window, `-r ID`
  for an inline session."
  [args {:keys [resume resume-run]}]
  (loop [[a & more :as as] args, out []]
    (cond
      (empty? as) (into out (if resume-run ["--resume-run"] ["-r" resume]))
      (#{"-q" "--question" "-r" "--resume"} a) (recur (rest more) out)
      (#{"--resume-latest" "--resume-run"} a) (recur more out)
      :else (recur more (conj out a)))))

(def ^:dynamic *exit*
  "How the CLI ends with a code where a test would rather see it: the
  unknown-option and `programs` paths, which tests bind to throw the code
  instead (byj-gly.442) — they ran byj as a process for it, seven seconds of
  the serial suite. Nothing in `src` binds it."
  (fn [code] (System/exit code)))

(defn- err-println [& xs]
  (binding [*out* *err*] (apply println xs) (flush)))

(defn- clip [s n]
  (let [s (str s)] (if (> (count s) n) (str (subs s 0 n) " …") s)))

(defn tracer
  "The CLI's viewer over the event stream (RFC-026).

  Installed ALWAYS, not only under `-v`: `brainyard.events` says which events
  report a problem someone has to see, and those are shown whether or not
  anyone asked to watch. `-v` adds the rest — the turn narrating itself."
  [{:keys [trace-prompts display-box] :as opts}]
  ;; which reply fields the LLM call in flight has already streamed. The events
  ;; only say what a fragment IS; deciding what to put in front of a person is
  ;; this viewer's job, and this is the state that decision needs (byj-gly.56).
  (let [shown (atom {})
        stream (fn [field text]
                 (binding [*out* *err*]
                   (when-not (= field (:at @shown))
                     (when (:at @shown) (println))
                     (print (if (= :reasoning field) "💭 " "")))
                   (print text)
                   (flush))
                 (swap! shown assoc :at field field true))]
    (fn [event data]
      ;; how much to show is read per event, so an :output-style edit takes
      ;; effect at the next one rather than at the next run (byj-gly.112)
      (let [verbose (if display-box
                      (contains? #{:verbose :debug} @display-box)
                      (:verbose opts))]
      (case event
        :agent.iteration/start (when verbose
                                 (reset! shown {})
                                 (err-println (str "\n── iteration " (:iteration data) " ──")))
        :agent.llm/request (when trace-prompts
                             (doseq [{:keys [role content]} (:messages data)]
                               (err-println (str "[" role "]\n" content))))
        :agent.llm/response (when trace-prompts (err-println "[response]\n" (:content data)))
        ;; a fragment as the provider produces it (RFC-006): written without a
        ;; newline, so a reply appears the way it is generated. Reasoning prose
        ;; is worth watching precisely while the answer is still empty, so it
        ;; is shown as it arrives and the answer takes over when it begins.
        :agent.llm/chunk (when verbose (stream (:field data) (:text data)))
        ;; what streamed was the start of a reply that will not come: the
        ;; line it is on is closed and marked, and the reply starts afresh
        ;; (byj-ti2y). Printed text cannot be taken back. A retry is not the
        ;; only cause: a call may give its reply again itself (byj-6ski)
        :agent.llm/stream-restarted (when verbose
                                      (when (:at @shown) (binding [*out* *err*] (println) (flush)))
                                      (err-println (if (= :structured-output (:why data))
                                                     "↻ the reply is given again, as structured output; reading that instead"
                                                     "↻ the call failed while streaming; trying it again"))
                                      (reset! shown {}))
        :agent.think/reasoning (when verbose
                                 ;; close the streamed line before the parsed reply
                                 (when (:at @shown) (binding [*out* *err*] (println) (flush)))
                                 ;; …and do not say it twice: if the reasoning
                                 ;; was streamed, the person has already read it
                                 (when (and (not (:reasoning @shown))
                                            (not (str/blank? (:reasoning data))))
                                   (err-println "💭" (:reasoning data)))
                                 (reset! shown {}))
        ;; the reasoning just printed was written under the CLI's refusal of
        ;; calls that now run (byj-gly.339)
        :agent.tools/recovered (when verbose (err-println "💭" (:thought data)))
        :agent.tools/calls (when verbose
                             (doseq [{:keys [tool-name tool-args]} (:tool-calls data)]
                               (err-println "🔧" tool-name (clip (pr-str tool-args) 300))))
        ;; what a running tool prints, as it prints it (byj-gly.364)
        :agent.tool/output (when verbose (err-println "  │" (clip (str (:line data)) 300)))
        :agent.tools/results (when verbose
                               (doseq [{:keys [tool-name tool-result]} (:results data)]
                                 (err-println "  ↳" tool-name (clip tool-result 400))))
        :agent.repair/llm-error (when verbose
                                  (err-println "⚠️  LLM error (attempt" (str (:attempt data) "):")
                                               (:message data)))
        ;; an LLM failure is reported once, by the repair line above
        :predictor/call (when-let [src (and verbose (:params-source data))]
                          (err-println "📐" (:predictor-id data) "params:"
                                       (if (keyword? src) (name src) src)
                                       (if-let [v (:params-version data)] (str "(version " v ")") "")))
        :predictor/params-skipped (doseq [{:keys [file problems]} (:skipped data)]
                                    ;; a problem: always, even without -v
                                    (err-println "⚠️  invalid params file skipped:" file "—"
                                                 (str/join "; " problems)))
        :bt.node/error (when-not (or (not verbose) (= :react/think-act (:node data)))
                         (err-println "✖ node" (:node data) "failed:" (:message data)))
        :agent.repair/no-action (when verbose
                                  (err-println "⚠️  no action (streak" (str (:streak data) ")")))
        :bt.scope/cancelled (when verbose (err-println "⏹  turn cancelled"))
        ;; a :notice, so it shows without -v — and it has to say what to DO,
        ;; because "enough predictions to compile" on its own tells someone a
        ;; fact and leaves them to go and find the command
        :programs/dataset-ready
        (err-println "💡" (:records data) "prediction records for" (:predictor-id data)
                     (str "— program$build-dataset can build a dataset from them"
                          " (:prediction-notice-at " (:threshold data) ")"))
        ;; a note for people (RFC-043), said whoever is watching: a person at
        ;; this terminal is who it was written for
        :session.share/note (err-println (str "✎ note from " (or (channel/sender-label (:from data)) "someone") ":")
                                         (clip (str (:text data)) 2000))
        :session.turn/end (when verbose
                            (err-println (str "[turn · " (name (or (:terminated-by data) :unknown))
                                              " · " (:iterations data) " iteration(s) · "
                                              (get-in data [:usage :llm-calls]) " LLM call(s)]")))

        ;; everything the branches above do not render: the catalogue decides.
        ;; A problem is shown whether or not anyone asked to watch; a trace only
        ;; under -v; a :quiet event is a drop someone chose, and stays dropped.
        (case (events/level event)
          :problem (err-println "⚠️ " (str (events/label event) ":")
                                (clip (events/detail data) 300))
          ;; shown unasked like a problem, marked differently because nothing
          ;; is wrong — see `events/levels`
          :notice (err-println "💡" (str (events/label event) ":")
                               (clip (events/detail data) 300))
          :trace (when verbose
                   ;; not-empty, not or: detail returns "" for a payload with no
                   ;; sentence of its own, and "" is truthy — which printed a
                   ;; label with nothing after it
                   (err-println "·" (events/label event)
                                (clip (or (not-empty (events/detail data)) (pr-str data)) 200)))
          nil))))))

;; --- main ------------------------------------------------------------------------

(def mock-lm launch/mock-lm)

(defn- stdin-reader [prompt]
  (print prompt)
  (flush)
  (read-line))

(ffi/defcfn ^:private c-isatty "isatty" [:int] :int)

(defn- stdin-tty?
  "Is standard input a terminal? A session reading a pipe must see the pipe
  end, which a reader that polls `.ready` cannot tell from a pause."
  []
  (try (= 1 (c-isatty 0)) (catch Throwable _ false)))

(defn- channel-turn!
  "The next request waiting on the session channel as a turn, said as it is
  taken — the injected turn names where it came from (RFC-031)."
  [ch say]
  (when ch
    (when-let [{:keys [text from approval]} (channel/next-turn! ch)]
      ;; a person's turn, put in by the share sidecar (RFC-043), says who
      ;; and under what; another session's, as it always has
      (say (if (map? from)
             (str "⇠ injected by " (channel/sender-label from)
                  (case approval :owner " · you allowed it" :consent " · under the class's consent" nil))
             (str "⇠ asked over the session channel" (when from (str " by " from)))))
      text)))

(defn tmux-pane
  "The tmux pane this process draws in, as `[SOCKET,]PANE` — from `$TMUX`
  and `$TMUX_PANE` — or nil outside tmux."
  [getenv]
  (let [t (not-empty (str (getenv "TMUX"))) p (not-empty (str (getenv "TMUX_PANE")))]
    (when (and t p)
      (str (first (str/split t #",")) "," p))))

(defn- open-channel
  "The session channel of a live session (RFC-031), or nil when
  `:ask-channel-enabled?` is off. One that could not listen says why through
  `say` and is still returned, taking no requests. `:terminal?` records the
  tmux pane the session draws in, for a share of it (RFC-043)."
  [base cancellers lm-box say & [{:keys [close! label permission-fn terminal?]}]]
  (let [config (:config base)]
    (when (:ask-channel-enabled? config true)
      (let [ch (channel/open! config (:session-id config)
                              {:close! close! :label label :permission-fn permission-fn
                               ;; an ask naming a model and effort has them put
                               ;; on this session, as /model and /effort would
                               ;; (byj-1wp1): a workflow's stage asked on its
                               ;; role's; both blank, its own again
                               :ask-lm! (when lm-box
                                          (fn [label effort]
                                            (reset! lm-box
                                                    (when (or (seq (str/trim (str label))) (seq (str/trim (str (some-> effort name)))))
                                                      (llm/asked-lm (:lm base) label effort
                                                                    (or (:env-fn base) #(System/getenv %)))))))
                               :tmux-pane (when terminal? (tmux-pane #(System/getenv %)))
                               :cancel! #(session/cancel-turn! cancellers)
                               :describe (fn []
                                           (let [lm (or (some-> lm-box deref) (:lm base))]
                                             {:provider (some-> (:provider lm) name) :model (:model lm)}))})]
        (if-let [p (:problem ch)]
          (say p)
          ;; the person's Emacs told which session to ask (RFC-067 phase 4)
          (emacs/register! config))
        ch))))

(defn- saved-rows
  "The project's saved sessions that never listened on the session channel —
  an SDK's, `byj acp`'s (a machine's workbench), a headless run's — as `session
  list` rows marked `:saved?`, newest first: divergence
  `session-list-shows-saved-sessions`. One that never ran a turn has nothing
  to show, and is left out, as `session/list` leaves it (RFC-053)."
  [config listened]
  (let [seen (set listened)]
    (for [{:keys [id problem turn-count conversation-title last-question] nm :name} (persist/summaries config)
          :when (and (not problem) (pos? (or turn-count 0)) (not (seen id)))]
      (merge (select-keys (persist/location config id) [:session-id :dir :project-dir])
             {:live? false :saved? true :label (or nm conversation-title) :name nm :topic conversation-title
              :last-question last-question}))))

(defn- session-rows
  "`byj session list`'s rows: the sessions that listened, then — unless
  `live` — the saved ones that never did; each saying where it is kept."
  [config live]
  (let [listened (channel/sessions config)]
    (if live
      (filter :live? listened)
      (concat listened (saved-rows config (map :session-id listened))))))

(defn- unread-lines
  "A line for each session folder `session list` could not read, none of whose
  ids is in `rows`: left out unsaid, a person's session was simply gone
  (byj-1v78.96)."
  [config rows]
  (let [seen (set (map :session-id rows))]
    (for [{:keys [id problem]} (persist/summaries config) :when (and problem (not (seen id)))]
      (str "not read: " id " — " problem))))

(defn- session-path
  "`byj session path [ID] [--json]` (byj-7sp.1): where session ID of this
  project is kept — its directory, or `--json` `{session-id dir project-dir
  exists}` — so a program finds it through byj rather than building the
  path; exit 1 when there is no such session. With no ID, the folder that
  holds the project's sessions (`--json` `{dir project-dir}`), for a script
  that reads them all."
  [id json config]
  (let [loc (when-not (str/blank? (str id)) (persist/location config (str/trim (str id))))]
    (cond
      (nil? loc) (let [d (.getCanonicalPath (persist/sessions-dir config))]
                   (println (if json (json/write-str {:dir d :project-dir (persist/project-of config)}) d))
                   0)
      json (do (println (json/write-str loc)) (if (:exists loc) 0 1))
      (:exists loc) (do (println (:dir loc)) 0)
      :else (do (err-println (str "no session " (:session-id loc) " in " (:project-dir loc))) 1))))

(def ^:private home-kinds
  "Every kind of what a project's runs leave that byj keeps in its folder of
  the registry, as `byj project path KIND` names them."
  (-> (vec persist/kinds) (into projects/runtime-kinds) (into (keys projects/partial-kinds))))

(defn- project-path
  "`byj project path [KIND] [--json]` (RFC-016's second revision, byj-84c):
  where this project keeps what its runs leave — its folder in the registry,
  or one KIND of it (`sessions`, `logs`, `workflow-runs`, `todos` …) — so a
  program, an editor or a script reads it through byj and never builds the
  path or works out a slug (S3). `--json` gives `{project-dir dir kinds}`, or
  `{project-dir kind path exists}` for one. The exit code."
  [kind json config]
  (let [pd (persist/project-of config)]
    (if (str/blank? (str kind))
      (let [d (.getCanonicalPath (persist/project-home config))]
        (println (if json
                   (json/write-str {:project-dir pd :dir d
                                    :kinds (into (sorted-map) (for [k home-kinds] [k (str d "/" k)]))
                                    ;; the project's environment files, a
                                    ;; worktree's its main checkout's (byj-o2mg)
                                    :env (some-> (env-files/project-target pd) str)
                                    :secrets (some-> (env-files/project-target pd env-files/secrets-name) str)})
                   d))
        0)
      (let [f (if (some #{kind} persist/kinds) (persist/state-dir config kind) (projects/runtime-path pd kind))
            path (.getCanonicalPath f)]
        (println (if json (json/write-str {:project-dir pd :kind kind :path path :exists (.exists f)}) path))
        0))))

(defn- one-row
  "`s` on one line, for a listing's row: a question of several lines would
  break the table (brainyard's `one-line`, byj-1v78.55)."
  [s]
  (str/trim (str/replace (str s) #"\s+" " ")))

(defn- session-command
  "`byj session list [--live] [--project P | --projects [--kind K]] [--json]` — brainyard's `cmd-sessions-list`,
  another registered project's or every one's with `--project`/`--projects` (byj-cczg),
  `rename ID NAME [--json]`, a session's name (byj-cbu5),
  `teams [--json]`, the project's teams (byj-6psj.4),
  and `delegates [--json]` and `attach ID [--json]`, a project's delegated
  Claude Code and Codex sessions (`brainyard.delegates`, byj-oer) —
  its `by sessions` singular here (divergence `session-and-agent-are-singular`),
  with the saved sessions that never listened after those that did (divergence
  `session-list-shows-saved-sessions`)."
  [{:keys [questions live json] :as opts} config]
  (let [sub (or (first questions) "list")]
    (case sub
      "list" nil
      ;; a project's delegated Claude Code and Codex sessions, for a program (byj-oer)
      "delegates" (if (= "forget" (second questions))
                    ;; one forgotten: ended if it runs, its record removed (byj-wb6)
                    (let [id (nth questions 2 nil)
                          r (if (str/blank? (str id))
                              {:error "forget: give the id of a delegated session (byj session delegates)"}
                              (delegates/forget! config id))]
                      (cond
                        json (println (json/write-str r))
                        (:error r) (err-println (str "error: " (:error r)))
                        :else (println (str "forgot " (:agent r) " session " (:id r) (when (:stopped? r) ", ended on byj's tmux server"))))
                      (System/exit (if (:error r) 1 0)))
                    (let [rows (delegates/rows config)]
                    (if json
                      (println (json/write-str rows))
                      (if (empty? rows)
                        (println "no delegated Claude Code or Codex sessions here")
                        (doseq [{:keys [agent id live? dir-exists? state parent-session task]} rows]
                          (println (format "%-6s %-36s %-7s %-12s %-24s %s" agent id
                                           (cond live? "live" (not dir-exists?) "gone" :else "saved")
                                           (or state "") (or parent-session "")
                                           (let [t (one-row task)] (subs t 0 (min 60 (count t)))))))))
                    (System/exit 0)))
      "attach" (let [id (second questions)
                     r (if (str/blank? (str id))
                         {:error "attach: give the id of a delegated session (byj session delegates)"}
                         (delegates/attach config id))]
                 (cond
                   json (println (json/write-str r))
                   (:error r) (err-println (str "error: " (:error r)))
                   :else (println (str/join " " (:attach r))))
                 (System/exit (if (:error r) 1 0)))
      "path" (System/exit (session-path (second questions) json config))
      ;; a session named by a person (byj-cbu5): what lists show it by from
      ;; now on, which its recaps no longer change
      "rename" (let [[_ id & words] questions
                     r (if (str/blank? (str id))
                         {:problem "rename: give a session's id and its new name (byj session list names them)"}
                         (persist/name! config id (str/join " " words)))]
                 (cond
                   json (println (json/write-str (if (:problem r) {:error (:problem r)} (assoc r :session-id id))))
                   (:problem r) (err-println (str "error: " (:problem r)))
                   :else (println (str "renamed " id ": " (:name r))))
                 (System/exit (if (:problem r) 1 0)))
      ;; the project's teams, for a program that starts again (byj-6psj.4)
      "teams" (let [{:keys [teams] :as r} (teams/list-teams config)]
                (if json
                  (println (json/write-str r))
                  (if (empty? teams)
                    (println "no teams here")
                    (doseq [{:keys [id leader closed-at members queued]} teams]
                      (println (str id "  led by " leader (when closed-at "  (closed)")
                                    (when (seq queued) (str "  · " (count queued) " on its board"))))
                      (doseq [{:keys [name session-id live? closed?]} members]
                        (println (format "    %-16s %-24s %s" name (or session-id "") (cond closed? "closed" live? "live" :else "down"))))))))
      ;; the project's sessions moved from where they were kept before RFC-016's
      ;; revision; --all every registered project's (byj-7sp.4)
      "migrate" (let [all? (:all opts)
                      dirs (if all?
                             (keep #(when-not (:missing? %) (:path %)) (projects/list-projects (projects/projects-root)))
                             [(persist/project-of config)])
                      rs (vec (for [d dirs] (assoc (persist/migrate! (assoc config :project-dir d :working-dir d)) :project-dir d)))]
                  (if json
                    (println (json/write-str rs))
                    (doseq [{:keys [project-dir moved left]} rs
                            :when (or (pos? moved) (seq left) (not all?))]
                      (println (str project-dir ": " moved " moved"
                                    (when (seq left) (str "; left, in use or already there: " (str/join ", " left)))))))
                  (System/exit 0))
      "watch" (let [target (second questions)
                    s (channel/find-session (dissoc config :session-id) target
                                            " — `session list --live` names the live ones")]
                (if (:error s)
                  (do (err-println (str "error: " (:error s))) (System/exit 1))
                  (let [{:keys [ack done]} (channel/subscribe! (:ask-socket-path s) (:events opts)
                                                               (fn [f] (println (pr-str f)) (flush)))]
                    (err-println (str "watching " (:session-id s) " — " (pr-str ack) " (ctrl-c stops)"))
                    @done
                    (System/exit 0))))
      (do (err-println (subcommand-error "session" sub "list | path ID | rename ID NAME | teams | migrate [--all] | watch SESSION | delegates | attach ID")) (System/exit 2)))
    (if (not= "list" sub)
      nil
      ;; --project P, or --projects: another registered project's, or every one's, one kind with --kind (byj-cczg)
      (let [across (not (str/blank? (str (:project opts))))
            kind (some-> (:kind opts) keyword)
            recs (when across
                   (cond->> (channel/projects-named (:project opts))
                     kind (filter #(= kind (projects/kind-of %)))))
            rows (if across
                   (vec (for [r recs
                              row (session-rows (assoc config :project-dir (:path r) :working-dir (:path r)) live)]
                          (assoc row :project {:slug (:slug r) :name (:name r) :kind (name (projects/kind-of r)) :path (:path r)})))
                   (session-rows config live))
            pw (reduce max 7 (map #(count (str (get-in % [:project :name]))) rows))]
        (when-not (or live across)
          (doseq [l (unread-lines config rows)] (err-println l)))
        (cond
          (and kind (not (projects/kinds kind)))
          (do (err-println (str "--kind is one of " (str/join ", " (sort (map name projects/kinds))))) (System/exit 2))
          (and across (empty? recs))
          (do (err-println (str "no registered project " (pr-str (:project opts)) " — byj project list names them")) (System/exit 1))
          json (println (json/write-str (mapv #(update % :ops (fn [ops] (mapv name ops))) rows)))
          (empty? rows) (println (if live "no live sessions" "no sessions here"))
          :else
          (doseq [{:keys [session-id live? saved? owner-pid label last-question project]} rows]
            (println (str (when across (format (str "%-" pw "s  ") (:name project)))
                          (format "%-24s %-5s %-7s %s" session-id (cond live? "live" saved? "saved" :else "-") (or (when live? owner-pid) "")
                                  (let [q (one-row (or label last-question))]
                                    (if label q (subs q 0 (min 60 (count q))))))))))))))

(defn- turns-diff
  "What turn TURN of a session changed (`more` is `[SESSION TURN?]`), git's
  diff between its snapshots, the last turn that changed files unless TURN
  is given; `json` for `{:turn :ref :before :after :root :files :diff}`
  (RFC-069): the exit code."
  [what more json config]
  (let [[id turn] more
        turn (some-> turn parse-long)]
    (if (str/blank? (str id))
      (do (err-println (str what ": give the session's id (byj session list), and a turn if not its last that changed files")) 2)
      (let [r (changes/diff config id turn)]
        (cond
          json (do (println (json/write-str r)) (if (:error r) 1 0))
          (:error r) (do (err-println (:error r)) 1)
          :else (do (print (:diff r)) (flush) 0))))))

(defn- turns-list
  "A session's kept turns, a line each — its number, how many files it
  changed, when it ended and its question — or `--json` rows (RFC-069): the
  exit code."
  [more json config]
  (let [[id] more]
    (cond
      (str/blank? (str id))
      (do (err-println "turns list: give the session's id (byj session list)") 2)
      (nil? (changes/root config))
      (do (err-println (:error (changes/diff config id))) 1)
      :else
      (let [rows (changes/rows config id)]
        (if json
          (println (json/write-str (mapv #(select-keys % [:turn :ref :before :after :files :subject :at]) rows)))
          (if (empty? rows)
            (println (str "no turns kept for " id))
            (doseq [row rows] (println (changes/row-line row)))))
        0))))

(defn- turns-back
  "`byj turns rewind SESSION TURN [end]`, `undo-turn SESSION TURN` and
  `undo SESSION [N]`: the files put back, as /rewind and /undo-turn put them
  (RFC-069), and the session told at its next turn — live in another
  process or resumed later — by a note left with it (byj-gly.488). The exit
  code."
  [sub more json config]
  (let [[id a b] more
        n (some-> a parse-long)
        r (cond
            (str/blank? (str id)) {:usage true}
            (= sub "undo") (if (or (nil? a) n) (changes/undo-rewind! config id n) {:usage true})
            (nil? n) {:usage true}
            (= sub "undo-turn") (changes/undo-turn! config id n)
            (or (nil? b) (= b "end")) (changes/rewind! config id n (= b "end"))
            :else {:usage true})]
    (when (seq (:files r))
      (persist/note! config id (session/outside-line (session/rewind-line ({"rewind" :rewind "undo-turn" :undo-turn "undo" :undo-rewind} sub) r) sub)))
    (cond
      (:usage r) (do (err-println (str "usage: byj turns " (case sub "undo" "undo SESSION [N]" "undo-turn" "undo-turn SESSION TURN" "rewind SESSION TURN [end]")
                                       " — byj turns list SESSION names the turns")) 2)
      json (do (println (json/write-str r)) (if (:error r) 1 0))
      (:error r) (do (err-println (:error r)) 1)
      (and (empty? (:files r)) (seq (:conflicts r)))
      (do (err-println (str "turn " a "'s change was not taken back: what came after it changed " (str/join ", " (:conflicts r))
                            " too — nothing was changed; byj turns rewind " id " " a " puts every file back as it began"))
          1)
      (empty? (:files r)) (do (println "the files are already as they were then: nothing changed") 0)
      :else (do (println (str (count (:files r)) " file" (when (not= 1 (count (:files r))) "s") " put back: " (str/join ", " (:files r))))
                (when (seq (:conflicts r)) (println (str "conflict markers left in " (str/join ", " (:conflicts r)))))
                (println (str "what was there is kept as " (:saved r) " — byj turns undo " id " puts it back"))
                0))))

(defn- turns-fork
  "`byj turns fork SESSION [TURN [keep-files]]`: a new saved session, the
  conversation cut before TURN, the files put back to its start unless
  keep-files — what /fork does (RFC-069). The exit code."
  [more json config]
  (let [[id a b] more
        k (some-> a parse-long)
        keep-files? (= "keep-files" (if k b a))]
    (if (or (str/blank? (str id)) (and a (not k) (not keep-files?)) (and b (not= b "keep-files")))
      (do (err-println "usage: byj turns fork SESSION [TURN [keep-files]]") 2)
      (let [nid (context/session-id)
            r (persist/fork! config id nid (when k {:before-turn k}))
            files (when (and k (not keep-files?) (not (:problem r))) (changes/rewind! config id k))
            ;; told at their next turns (byj-gly.488): the session whose
            ;; files went back under it, and a fork whose files hold turns
            ;; its conversation does not
            _ (when (seq (:files files))
                (persist/note! config id (session/outside-line (session/rewind-line :forked-away files {:session nid}) "fork")))
            _ (when (and k keep-files? (not (:problem r)))
                (persist/note! config nid (session/rewind-line :fork-kept {:turn k} {:from id})))
            out (cond-> {:session-id nid :forked-from id}
                  k (assoc :before-turn k)
                  files (assoc :files (:files files) :saved (:saved files) :error (:error files)))]
        (cond
          (:problem r) (do (if json (println (json/write-str {:error (:problem r)})) (err-println (str "could not fork: " (:problem r)))) 1)
          json (do (println (json/write-str out)) 0)
          :else (do (println (str "forked as " nid (when k (str ", its conversation before turn " k))))
                    (cond (:error files) (println (str "the files were not put back: " (:error files)))
                          (seq (:files files)) (println (str "the files put back: " (str/join ", " (:files files))
                                                             " — what was there is kept as " (:saved files))))
                    (println (str "byj run --resume " nid " continues it"))
                    0))))))

(defn- turns-command
  "`byj turns list|diff|rewind|undo-turn|undo …` — a session's turns, kept
  as git snapshots of the work tree as each began and ended, and the files
  put back to one (RFC-069): the exit code."
  [{:keys [questions json]} config]
  (let [[sub & more] questions]
    (case sub
      "list" (turns-list more json config)
      "diff" (turns-diff "turns diff" more json config)
      ("rewind" "undo-turn" "undo") (turns-back sub more json config)
      "fork" (turns-fork more json config)
      (do (err-println (subcommand-error "turns" sub "list, diff, rewind, undo-turn, undo, fork")) 2))))

(defn- projects-json
  "A record as JSON gives it: its instants as ISO-8601 (divergence
  `projects-json-gives-iso-instants`)."
  [r]
  (into {} (map (fn [[k v]] [k (if (inst? v) (subs (pr-str v) 7 36) v)])) r))

(defn- project-command
  "`byj project list|path|add|prune|remove|move` — brainyard's `by projects`
  (`cmd-projects-*`), over the registry both keep, `~/.brainyard/projects`
  (RFC-074), singular here and answering to `projects` (divergence
  `session-and-agent-are-singular`); and where this project keeps what its
  runs leave, `path [KIND]` (`project-path`). `path` takes a KIND byj keeps,
  or a registered project's slug — `<name>-<8 hex>`, which no KIND is — and
  says that project's directory. prune and remove ask first, as brainyard's
  do, and `--yes` answers for a script; with no terminal to answer, nothing
  is removed. The exit code."
  [{:keys [questions json yes working-dir] :as opts} config]
  (let [[named arg] questions
        sub (or named "list")
        root (projects/projects-root)
        out (fn [x] (println (json/write-str (if (map? x) (projects-json x) (mapv projects-json x)))))
        confirm (fn [question]
                  (or yes
                      (do (print (str question " [y/N] ")) (flush)
                          (boolean (#{"y" "yes"} (some-> (read-line) str/trim str/lower-case))))))
        never "This drops the project's folder in the registry, with what byj keeps there of its runs, never the project itself."
        ttl (:session-ttl-days config 14)
        folder #(io/file root (str (:slug %)))]
    (case sub
      "list" (let [kind (some-> (:kind opts) keyword)]
               (if (and kind (not (projects/kinds kind)))
                 (do (err-println (str "--kind is one of " (str/join ", " (sort (map name projects/kinds))))) 2)
                 (let [rows (cond->> (projects/list-projects root {:unlisted? (:all opts)})
                              ;; a worktree is a project of its own (S4), listed
                              ;; with its main checkout's only when asked
                              (not (:all opts)) (remove :worktree-of)
                              ;; one kind only: chats, or projects of work (byj-vpaj)
                              kind (filter #(= kind (:kind %))))]
                   (cond json (out rows)
                         (empty? rows) (println "No registered projects.")
                         :else (doseq [l (projects/table rows)] (println l)))
                   0)))
      "path" (cond
               ;; this project's folder in the home, or one kind of it
               (or (str/blank? (str arg)) (some #{arg} home-kinds)) (project-path arg json config)
               :else (if-let [p (projects/project-path-for-slug root arg)]
                       (do (println p) 0)
                       (do (err-println (str "Neither a kind byj keeps (" (str/join ", " home-kinds)
                                             ") nor a registered project slug: " arg))
                           1)))
      "add" (let [raw (or arg working-dir ".")
                  kind (some-> (:kind opts) keyword)
                  dir (io/file (or (projects/canonical-path raw) raw))
                  ;; a folder of another project is not one of its own: a
                  ;; session started in it works in that one (byj-661)
                  in (when (.isDirectory dir)
                       (projects/inside-of root (str dir) (config/resolve-project-dir (str dir) nil)))]
              (cond
                (and kind (not (projects/kinds kind)))
                (do (err-println (str "--kind is one of " (str/join ", " (sort (map name projects/kinds))))) 2)
                (not (.isDirectory dir)) (do (err-println (str "Not a directory: " dir)) 1)
                in (let [why (str dir " is a folder of " (:path in)
                                  (cond (:listed? in) (str ", the registered project " (:slug in))
                                        (:registered? in) (str ", the project " (:slug in) ", not listed now")
                                        :else ", a project not registered")
                                  ": a session started in it works in that project, so it is no project of its own."
                                  " Add " (:path in) " instead.")]
                     (if json
                       (println (json/write-str {:error why :inside in}))
                       (err-println why))
                     1)
                ;; a chat's home is added --kind chats; without --kind, the kind it had (byj-vpaj)
                :else (if-let [rec (projects/register-project! root (str dir) {:kind kind})]
                        (let [holds (projects/contained-in root (str dir))]
                          (if json
                            (out (cond-> rec (seq holds) (assoc :contains holds)))
                            (do (println (:slug rec) (:path rec))
                                (when (seq holds)
                                  (err-println (str "Note: " dir " holds registered projects of its own: "
                                                    (str/join ", " (map :slug holds)))))))
                          0)
                        (do (err-println (str "Could not register " dir " (is ~/.brainyard writable?)")) 1))))
      "prune" (let [gone (filterv :missing? (projects/list-projects root {:unlisted? true}))
                    keep? #(persist/keeps-folder? ttl (folder %))
                    kept (filterv keep? gone)
                    gone (filterv (complement keep?) gone)
                    n (count gone)
                    say-kept #(when (and (seq kept) (not json))
                                (println (str "Kept " (count kept) ", whose sessions are younger than "
                                              ttl " days or open: " (str/join ", " (map :slug kept)))))]
                (cond
                  (empty? gone) (do (if json (out []) (do (println "Nothing to prune — every registered project still exists, or keeps sessions.") (say-kept))) 0)
                  (not (confirm (str "Remove " n " registry entr" (if (= 1 n) "y" "ies") " for missing project(s), and the "
                                     (reduce + (map #(persist/session-count (folder %)) gone)) " session(s) kept for them?\n  "
                                     (str/join "\n  " (map :path gone)) "\n" never)))
                  (do (println "Cancelled.") 0)
                  :else (let [pruned (projects/prune-projects! root keep?)
                              k (count pruned)]
                          (if json
                            (out pruned)
                            (do (doseq [r pruned] (println "removed" (:slug r) (:path r)))
                                (println (str "Pruned " k " entr" (if (= 1 k) "y" "ies") "."))
                                (say-kept)))
                          0)))
      ;; a project deleted softly, undeleted, or taken off the list with its
      ;; folder of the home kept (byj-djq); add lists it again
      ("delete" "undelete" "unlist")
      (let [slug (some-> arg str str/trim not-empty)
            mark ({"delete" {:deleted true :deleted-at (str (java.time.Instant/now))}
                   "undelete" {:deleted nil :deleted-at nil}
                   ;; :unlisted-at: the person took it off the list, not byj
                   ;; recording a folder of its own (ensure-record!, byj-dgw)
                   "unlist" {:listed? false :unlisted-at (str (java.time.Instant/now)) :deleted nil :deleted-at nil}} sub)
            rec (when slug (projects/update-record! root slug mark))]
        (cond
          (nil? slug) (do (err-println (str "usage: byj project " sub " SLUG  (byj project list names them)")) 1)
          (nil? rec) (do (err-println (str "No such registered project: " slug)) 1)
          json (do (out rec) 0)
          :else (do (println (str ({"delete" "Deleted (undelete brings it back): "
                                    "undelete" "Undeleted: "
                                    "unlist" "Taken off the list, its sessions kept (byj project add lists it again): "} sub)
                                  (:slug rec) " " (:path rec)))
                    0)))
      "remove" (let [slug (some-> arg str str/trim not-empty)
                     rec (when slug (first (filter #(= slug (:slug %)) (projects/list-projects root {:unlisted? true}))))]
                 (cond
                   (nil? slug) (do (err-println "usage: byj project remove SLUG  (byj project list names them)") 1)
                   (nil? rec) (do (err-println (str "No such registered project: " slug)) 1)
                   (persist/held-in? (folder rec)) (do (err-println (str slug " has a session open in a live byj; close it first")) 1)
                   (not (confirm (str "Forget \"" (:name rec) "\" (" (:path rec) ") and the "
                                      (persist/session-count (folder rec)) " session(s) kept for it?\n" never)))
                   (do (println "Cancelled.") 0)
                   :else (if-let [removed (projects/remove-project! root slug)]
                           (do (if json (out removed) (println "Removed:" (:slug removed) (:path removed))) 0)
                           (do (err-println (str "Could not remove " slug " (is ~/.brainyard writable?)")) 1))))
      "move" (let [slug (some-> arg str str/trim not-empty)
                   dir (or (second (rest questions)) working-dir ".")
                   rec (when slug (first (filter #(= slug (:slug %)) (projects/list-projects root {:unlisted? true}))))]
               (cond
                 (nil? slug) (do (err-println "usage: byj project move OLD-SLUG [DIR]  (DIR: the working directory)") 1)
                 (and rec (persist/held-in? (folder rec))) (do (err-println (str slug " has a session open in a live byj; close it first")) 1)
                 :else (let [{:keys [record error]} (projects/move-project! root slug dir)]
                         (if error
                           (do (err-println error) 1)
                           (let [n (persist/rehome! (folder record) (:path rec) (:path record))]
                             (if json
                               (out (assoc record :moved-from (:path rec) :sessions n))
                               (println (str "Moved " slug " -> " (:slug record) " (" (:path record) "), "
                                             n " session(s) told their new place.")))
                             0)))))
      (do (err-println (subcommand-error "project" sub "list, path, add, prune, remove, move")) 2))))

(defn- contained
  "An evaluation's turns: each a byj of its own under the seatbelt where it
  can be, else in this one (RFC-071, byj-ng7.14), as `loop-eval/evaluate!`
  takes it."
  [in-process]
  (let [self (when-not in-process
               (or (some-> (System/getProperty "jolt.launcher") vector)
                   (sandbox/self-argv #(System/getenv %)
                                      (update/executable-path (persist/own-pid) update/shell))))
        {:keys [run-turn sandbox error]} (loop-eval/containment self)]
    ;; a child of another version is refused, said in the report's place
    {:run-turn run-turn :containment (if error {:error error} sandbox)}))

(defn- loops-command
  "`byj loops tasks build [--name SET] [--from SESSIONS] [--check CMD]`: a
  task set rebuilt from the project's past turns, written to
  .brainyard/loops/tasks/SET.edn (RFC-071, byj-ng7.3); `byj loops revert
  [LOOP]`: the loop before its last change, staged as a proposal
  (byj-ng7.2); `byj loops eval CANDIDATE`: the candidate against the loop in
  force on a task set, each run in a clone (byj-ng7.4), or `--words DIR`: a
  candidate wording against the words in force (byj-8wu.2); `byj loops propose
  CANDIDATE | --bundled [LOOP]`: that evaluation, staged as a proposal when
  it wins (byj-ng7.5); `byj loops watch [LOOP]`: the turns since the loop's
  last change against those before, a regression staged as a revert
  (byj-ng7.16); `byj loops attach SLOT FILE [--name NAME]`: the tree in FILE
  attached to a slot of the ReAct loop, evaluated, and staged when it wins;
  `byj loops detach SLOT NAME`: a detach staged (RFC-072); `json` for what
  each returns. The exit code."
  [{:keys [questions json name from check-cmd plan stage judge tasks split repeats max-cost aim keep why bundled in-process words-dir]} lm config]
  (let [[sub & more] questions
        contained #(contained in-process)]
    (case sub
      "tasks" (if (= "retire" (first more))
                (let [r (loop-tasks/retire! config name (rest more))
                      ;; every id named was unknown: nothing asked for was done
                      none? (and (not (:error r)) (empty? (:retired r)))]
                  (cond
                    json (do (println (json/write-str r)) (if (or (:error r) none?) 1 0))
                    (:error r) (do (err-println (:error r)) 1)
                    :else (do (println (str "retired " (count (:retired r)) " task(s) from " (:file r) ", "
                                            (:tasks r) " left" (when-not none? "; their pins released")
                                            (when (seq (:unknown r)) (str " — not in the set: " (str/join ", " (:unknown r))))))
                              (if none? 1 0))))
              (if (not= ["build"] (vec more))
                (do (err-println "usage: byj loops tasks build [--name SET] [--from SESSIONS] [--check CMD | --plan FILE [--stage ID]] [--judge LM [--max-cost USD]] [--json]") 2)
                (let [pc (when plan (loop-tasks/plan-checks plan stage))
                      r (if (:error pc) pc (loop-tasks/build! config {:name name :sessions from :check check-cmd :plan pc
                                                                      :judge (when judge (loop-tasks/judge-fn config lm judge max-cost))}))]
                  (cond
                    json (do (println (json/write-str r)) (if (:error r) 1 0))
                    (:error r) (do (err-println (:error r)) 1)
                    :else (do (doseq [l (loop-tasks/summary-lines r)] (println l)) 0)))))
      "eval" (if (and (str/blank? (str (first more))) (str/blank? (str words-dir)))
               (do (err-println "usage: byj loops eval CANDIDATE | --words DIR [--tasks SET] [--split S] [--repeats N] [--max-cost USD] [--aim cost] [--in-process] [--keep] [--json]") 2)
               (let [r (loop-eval/evaluate! config (merge {:lm lm :candidate (first more) :words words-dir
                                                            :loop (if (first more) (loop-eval/loop-of (first more)) "react")
                                                            :tasks tasks :split split :repeats repeats :max-cost max-cost
                                                            :aim aim :keep? keep :say err-println}
                                                           (contained)))]
                 (cond
                   json (do (println (json/write-str (if (:error r) r {:file (:file r) :report (dissoc (:report r) :runs)})))
                            (if (:error r) 1 0))
                   (:error r) (do (err-println (:error r))
                                  (doseq [{:keys [node problem]} (rest (:problems r))]
                                    (err-println (str "  " node " " problem)))
                                  1)
                   :else (do (doseq [l (loop-eval/summary-lines r)] (println l)) 0))))
      "propose" (cond
                  ;; a wording is the person's to put in place: the gates
                  ;; refuse a tool writing .brainyard/words, and no proposal
                  ;; writes it either (byj-8wu.2)
                  words-dir (do (err-println "a wording is not staged: byj loops eval --words DIR measures it, and a person copies DIR into .brainyard/words/") 2)
                  :else
                  (if (and (not bundled) (str/blank? (str (first more))))
                  (do (err-println "usage: byj loops propose CANDIDATE | --bundled [LOOP]  [--tasks SET] [--split S] [--repeats N] [--max-cost USD] [--aim cost] [--why TEXT] [--json]") 2)
                  (let [r (loop-eval/propose! config (merge {:lm lm :candidate (when-not bundled (first more))
                                                             :loop (if bundled (or (first more) "react") (loop-eval/loop-of (first more)))
                                                             :remove? (boolean bundled) :why why
                                                             :tasks tasks :split split :repeats repeats :max-cost max-cost :aim aim :keep? keep :say err-println}
                                                            (contained)))]
                    (cond
                      json (do (println (json/write-str (if (:error r) r (-> r (update :report dissoc :runs)))))
                               (if (:error r) 1 0))
                      (:error r) (do (err-println (:error r)) 1)
                      :else (do (doseq [l (loop-eval/summary-lines r)] (println l))
                                (println (if-let [{:keys [id]} (:staged r)]
                                           (str "staged loop/" id " — /proposals show loop/" id
                                                " to read it; a person's accept makes it the project's loop from the next session")
                                           (str "not staged: " (:not-staged r))))
                                0)))))
      "watch" (let [r (loop-watch/watch! config {:loop (first more)})]
                (if json
                  (do (println (json/write-str r)) 0)
                  (do (doseq [l (loop-watch/summary-lines r)] (println l)) 0)))
      "attach" (let [[slot file] more
                     sid (loop-eval/slot-id slot)]
                 (if (or (nil? sid) (str/blank? (str file)))
                   (do (err-println "usage: byj loops attach SLOT FILE [--name NAME] [--tasks SET] [--split S] [--repeats N] [--max-cost USD] [--aim cost] [--why TEXT] [--json]") 2)
                   (let [r (loop-eval/propose-attachment! config (merge {:lm lm :slot sid :candidate file :name name :why why
                                                                         :tasks tasks :split split :repeats repeats :max-cost max-cost :aim aim :keep? keep :say err-println}
                                                                        (contained)))]
                     (cond
                       json (do (println (json/write-str (if (:error r) r (-> r (update :report dissoc :runs)))))
                                (if (:error r) 1 0))
                       (:error r) (do (err-println (:error r))
                                      (doseq [{:keys [node problem]} (rest (:problems r))]
                                        (err-println (str "  " node " " problem)))
                                      1)
                       :else (do (doseq [l (loop-eval/summary-lines r)] (println l))
                                 (println (if-let [{:keys [id]} (:staged r)]
                                            (str "staged loop/" id " — /proposals show loop/" id
                                                 " to read it; a person's accept attaches it from the next session")
                                            (str "not staged: " (:not-staged r))))
                                 0)))))
      "detach" (let [[slot nm] more
                     sid (loop-eval/slot-id slot)]
                 (if (or (nil? sid) (str/blank? (str nm)))
                   (do (err-println "usage: byj loops detach SLOT NAME [--why TEXT] [--json]") 2)
                   (let [r (loop-proposals/stage-attachment! config {:slot sid :name nm :why why})]
                     (cond
                       json (do (println (json/write-str r)) (if (:error r) 1 0))
                       (:error r) (do (err-println (:error r)) 1)
                       :else (do (println (str "staged loop/" (:id r) " — /proposals show loop/" (:id r)
                                               " to read it, accept to detach " nm " from the next session"))
                                 0)))))
      "revert" (let [r (loop-proposals/stage-revert! config (first more))]
                 (cond
                   json (do (println (json/write-str r)) (if (:error r) 1 0))
                   (:error r) (do (err-println (:error r)) 1)
                   :else (do (println (str "staged loop/" (:id r) " — /proposals show loop/" (:id r)
                                           " to read it, accept to make it the project's loop from the next session"))
                             0)))
      (do (err-println (subcommand-error "loops" sub "check, status, brief, probe, patch, format, tasks build, eval, propose, attach, detach, watch, revert")) 2))))

(defn- improve-command
  "`byj improve run`: an improvement run whose candidates a model proposes from
  the train traces (RFC-078, byj-60wn.18), or with `--mechanical` a sweep over
  loop options (byj-60wn.16) — what it says as it goes on
  stdout, or stderr with `json`; `status [RUN]` and `archive [RUN]`: a run read
  back, the latest when none is named. `run --resume RUN` goes on with one whose
  process is gone (byj-60wn.26). `lm-fn` makes the run's model, given the one
  a run taken up was started on, for when no other is named; called
  only when a run is to start, and again for each turn run in this process: a
  mock's script is used up by its turn, as it is in a child's. The exit code:
  1 when no run started or it could not come to its end, 0 when it did,
  staged or not."
  [{:keys [questions json mechanical resume tasks max-usd aim keep in-process] ln :loop :as opts} lm-fn config]
  (let [[sub run & more] questions
        out #(println (json/write-str %))
        failed (fn [r] (if json (out r) (err-println (str "improve: " (:error r)))) 1)
        read-back (fn [r lines]
                    (cond (:error r) (failed r)
                          json (do (out r) 0)
                          :else (do (doseq [l (lines r)] (println l)) 0)))]
    (case sub
      "run" (cond
              (improve-sweep/refused) (failed {:error (improve-sweep/refused)})
              (or run (seq more) (and (contains? opts :resume) (str/blank? (str resume))))
              (do (err-println "usage: byj improve run [--mechanical] [--tasks SET] [--max-usd USD] [--loop NAME] [--aim cost] [--in-process] [--keep] [--json]\n       byj improve run --resume RUN [--in-process] [--keep] [--json]") 2)
              (and resume (or tasks max-usd ln aim))
              (do (err-println "--resume takes no --tasks, --max-usd, --loop or --aim: the run has its own") 2)
              (and resume (:error (improve-sweep/status config resume))) (failed (improve-sweep/status config resume))
              :else
              (let [c (contained in-process)
                    lm-fn (let [own (when resume (:model (improve-sweep/status config resume)))] #(lm-fn own))
                    model? (if resume (= :model (:proposer (improve-sweep/status config resume))) (not mechanical))
                    r ((cond (and resume model?) #(improve-propose/resume! config resume %)
                             resume #(improve-sweep/resume! config resume %)
                             model? #(improve-propose/run! config %)
                             :else #(improve-sweep/run! config %))
                       (merge {:lm (lm-fn) :tasks tasks :max-usd max-usd :loop ln :aim aim :keep? keep
                               :say (if json err-println #(do (println %) (flush)))}
                              c
                              (when-not (:run-turn c)
                                {:run-turn #(loop-eval/default-run-turn (assoc % :lm (lm-fn)))})))
                    s (when (:run r) (improve-sweep/status config (:run r)))]
                (cond
                  (:error r) (do (when-not json (doseq [l (improve-sweep/skipped-lines r)] (println l)))
                                 (failed r))
                  json (do (out s) (if (:ended r) 1 0))
                  :else (do (doseq [l (improve-sweep/status-lines s)] (println l))
                            (if (:ended r) 1 0)))))
      "status" (read-back (improve-sweep/status config run) improve-sweep/status-lines)
      "archive" (read-back (improve-sweep/archive config run) improve-sweep/archive-lines)
      (do (err-println (subcommand-error "improve" sub "run, status, archive")) 2))))

(defn- hook-answer
  "What `byj hook pretooluse` prints for the payload `json`, its decision
  logged in `log` (`~/.brainyard/permissions` when nil): the gates under the
  config of the payload's `cwd`, nil for no opinion. The one answer, given by
  the hook as a process and by `byj hook serve` alike (RFC-012)."
  [json log overrides working-dir]
  (let [payload (try (json/read-str (str json)) (catch Throwable _ nil))]
    (when (map? payload)
      (let [wd (or (not-empty (str (:cwd payload))) working-dir (System/getProperty "user.dir") ".")
            config (try (:config (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)}))
                        (catch Throwable _ {:working-dir wd}))]
        (tool-hook/hook! config payload (tool-hook/log-dir log (System/getenv "HOME")))))))

(defn- hook-command
  "`byj hook pretooluse [--log DIR] [--socket SOCK]` — a Claude Code or Codex
  `PreToolUse` payload on stdin through byj's gates under its project's
  config, the decision logged and the agent's answer printed (nothing for no
  opinion), then, with `--socket`, the resident server started there for the
  next call; `byj hook serve [--socket SOCK] [--idle SECONDS]` — that server,
  answering the same way until it is idle or its byj is upgraded
  (`brainyard.hook-serve`, byj-ywp); `byj hook claude-settings` — the Claude
  Code settings that install it, named as `byj hook codex-flags` is, a codex
  command line that carries it (RFC-012, byj-ahf.24); each installs the
  command that asks the server first. `settings`, `claude-settings`'s name in
  v0.3.18 and v0.3.19, still answers: the exit code. A payload that cannot be
  read has no opinion: the hook must never stop the person's work."
  [{:keys [questions log socket idle working-dir]} overrides]
  (let [overrides (dissoc overrides :working-dir)
        self (or (System/getProperty "jolt.launcher") "byj")
        named-socket (not-empty socket)
        socket (or named-socket (hook-serve/default-socket (System/getenv "HOME")))
        command (if (us/supported?)
                  (hook-serve/client-command self log socket)
                  (tool-hook/hook-command self log))]
    (case (first questions)
      "pretooluse"
      (do (when-let [out (hook-answer (slurp *in*) log overrides working-dir)]
            (println out))
          (flush)
          ;; the next call is the server's: started only when the command
          ;; that ran this one names a socket, as the installed one does
          (when named-socket (hook-serve/start! self socket))
          0)
      "serve"
      (do (hook-serve/detach-session!)
          (try
            (let [{:keys [done]} (hook-serve/serve! {:socket socket
                                                     :answer #(hook-answer %1 (or (not-empty %2) log) overrides nil)
                                                     :idle-ms (some-> idle (* 1000))
                                                     :self self
                                                     :path-env (System/getenv "PATH")})]
              @done)
            ;; another server answers there already: it serves
            (catch clojure.lang.ExceptionInfo e
              (when-not (= :live-owner (:reason (ex-data e))) (throw e))))
          0)
      ("claude-settings" "settings") (do (println (json/write-str (tool-hook/claude-settings command))) 0)
      "codex-flags" (do (println (tool-hook/codex-line command)) 0)
      (do (err-println (subcommand-error "hook" (first questions) "pretooluse, serve, claude-settings, codex-flags")) 2))))

(defn- emacs-command
  "`byj emacs install-el` — byj.el where the person's init can require it,
  and the lines that do (RFC-067 phase 4); `byj emacs changes SESSION
  [TURN]` — what a turn of the session changed, git's diff between the
  turn's snapshots, the last turn that changed files unless TURN is given,
  `--json` for `{:turn :ref :before :after :root :files :diff}` (phase 8,
  what byj-review opens in magit or vc): the exit code."
  [{:keys [questions json]} config]
  (let [[sub & more] questions]
    (case sub
      "install-el" (do (println (emacs/install-el-text (emacs/install-el! config))) 0)
      ;; what byj turns diff says, under the name byj-review has asked by
      ;; since phase 8 (RFC-069)
      "changes" (turns-diff "emacs changes" more json config)
      (do (err-println (subcommand-error "emacs" sub "install-el, changes")) 2))))

(defn- attach-command
  "`by ask --attach SESSION [-t SECS] [--json] QUESTION…` — brainyard's
  `cmd-ask-attach`: each question to the live session in turn, stopping at the
  first that fails. Exit 0 when every one was answered."
  [{:keys [attach questions json timeout-secs provider model]} config]
  (when (or provider model)
    (err-println "warning: -p/-m are ignored with --attach: the session answers with its own model"))
  (let [s (channel/find-session (dissoc config :session-id) attach " — `session list --live` names the live ones")
        ;; unset, the channel's own cap, :ask-timeout-ms (byj-ell5)
        timeout-ms (if timeout-secs (* 1000 timeout-secs) (:ask-timeout-ms config 300000))]
    (if (:error s)
      (do (if json
            (println (json/write-str {:success false :session-id attach :error (:error s)}))
            (err-println (str "error: " (:error s))))
          (System/exit 1))
      (let [turns (reduce (fn [acc q]
                            (let [r (try (channel/request! (:ask-socket-path s) {:op :ask :question q :timeout-ms timeout-ms}
                                                           (+ timeout-ms 5000))
                                         (catch Throwable e {:status :error :error (ex-message e)}))
                                  t (cond-> {:question q :success (= :ok (:status r))}
                                      (:answer r) (assoc :answer (:answer r))
                                      (:error r) (assoc :error (:error r))
                                      (:usage r) (assoc :usage (:usage r))
                                      true (assoc ::reply r))]
                              (if (:success t) (conj acc t) (reduced (conj acc t)))))
                          [] questions)
            last-reply (::reply (peek turns))
            ok? (every? :success turns)]
        (if json
          (println (json/write-str (cond-> {:success ok? :session-id (:session-id s)
                                            :provider (:provider last-reply) :model (:model last-reply)
                                            :answer (:answer (peek turns))
                                            :turns (mapv #(dissoc % ::reply) turns)}
                                     (not ok?) (assoc :error (:error (peek turns))))))
          (doseq [{:keys [answer error]} turns]
            (if error (err-println (str "error: " error)) (println answer))))
        (when-not ok? (System/exit 1))))))

(defn- ready-turn
  "What runs next when nobody has typed: a parked turn whose task finished
  (RFC-019), else a prompt of this session set to a time that is due
  (byj-gly.325), else a turn handed over the session channel (RFC-031)."
  [wakeups task-registry ch say config]
  (or (tasks/ready-wakeup! wakeups task-registry)
      (when config
        (try (schedule/ready-turn! (or (:project-dir config) (:working-dir config) ".") (some-> (:session-id config) str))
             (catch Throwable _ nil)))
      (channel-turn! ch say)))

(defn- waiting-reader
  "Read a line, or a parked turn — whichever arrives first (RFC-019).

  A wakeup fires because something ELSE finished, so it cannot wait for the
  person to press return. `read-line` would block until they did, so stdin is
  POLLED instead: `.ready` is true once a whole line has been typed, and
  between looks the wakeup list is checked. 60 ms of sleep costs nothing at a
  prompt and is the difference between a parked turn resuming and a parked turn
  waiting for company."
  [wakeups task-registry & [ch config]]
  (let [in (java.io.BufferedReader. (java.io.InputStreamReader. System/in "UTF-8"))
        ;; a terminal: the line is read and edited here, out of canonical
        ;; mode, where a line past MAX_CANON (1024 on macOS) was lost
        ;; (byj-gly.315.12); a pipe is read as it always was
        tty? (stdin-tty?)
        out (java.io.OutputStreamWriter. System/out "UTF-8")]
    (fn [prompt & [{:keys [timeout-ms]}]]
      (flush)
      (if tty?
        ;; fd 0 itself, so that whether a key is waiting can be known and a
        ;; parked turn run meanwhile (byj-gly.315.15: through a reader,
        ;; .ready said true before anything was typed, and the prompt never
        ;; polled — a timer wakeup waited for the person's next line). The
        ;; prompt is written by the reader, once the terminal is ready for a
        ;; long line (byj-98m)
        (let [r (line-input/read-terminal-line out
                                               {:prompt prompt
                                                :timeout-ms timeout-ms
                                                :poll #(ready-turn wakeups task-registry ch println config)})]
          (cond
            ;; a permission ask nobody answered in `timeout-ms` (byj-hph6,
            ;; RFC-012): the prompt line is left, and the gate refuses
            (and (map? r) (:expired r)) (do (println) {:permission/expired (:expired r)})
            (map? r) (do (println (:polled r)) (:polled r))
            :else r))
      (do
        (print prompt)
        (flush)
        (if (and (empty? @wakeups) (nil? ch))
          ;; nothing parked and no channel: block as always, so end of input is
          ;; still nil. A wakeup can only be parked BY a turn, and no turn runs
          ;; while we wait. A channel is opened only on a terminal (`stdin-tty?`),
          ;; where polling cannot miss the end of a pipe
          (.readLine in)
          (loop []
            (if (.ready in)
              (.readLine in)
              (if-let [turn (ready-turn wakeups task-registry ch println config)]
                (do (println turn) turn)
                (do (Thread/sleep 60) (recur)))))))))))

(defn- emit-to-terminal [kind text]
  (case kind
    :answer (println (str "\n" text "\n"))
    :error (err-println text)
    (println text)))

(defn- ask-cancellably
  "One `ask` whose turn Ctrl-C cancels: the turn stops structurally, and its
  in-flight call and subprocesses die with it."
  [q base]
  (let [!cancel (promise)
        asked? (atom false)
        done (promise)
        cancel! #(when (and @asked? (realized? !cancel)) (@!cancel))]
    (fx/on-interrupt (fn []
                       (err-println "\n⏹  cancelling…")
                       (reset! asked? true)
                       (cancel!))
      (fn []
        (deliver !cancel (fx/run (agent/ask-task q base)
                                 #(deliver done {:ok %})
                                 #(deliver done {:err %})))
        ;; one that came while the turn was still being put together, before
        ;; there was anything to cancel, was lost and the answer waited for
        (cancel!)
        (let [{:keys [ok err]} @done]
          (cond
            ok ok
            (fx/cancelled? err) {:error "cancelled" :terminated-by :cancelled}
            :else (throw err)))))))

(defn- run-ask [{:keys [questions json verbose] :as opts} base]
  (let [failed? (atom false)]
    (doseq [q questions]
      (let [result (try (ask-cancellably q base)
                        (catch Throwable e {:error (or (ex-message e) (str e))}))]
        (when-not (agent/answered? result)
          (reset! failed? true))
        (cond
          json (println (json/write-str (-> result
                                            (update :terminated-by #(some-> % name))
                                            ;; what the run was let do unasked (byj-oryr)
                                            (assoc :permission-mode (name (permission/mode base))))))
          (:error result) (err-println "error:" (:error result))
          :else (do (println (:answer result))
                    ;; answered by the mock a run fell back to: why, on
                    ;; stderr, so the answer on stdout stays the answer (byj-1uqz)
                    (when-let [f (:fallback (:lm base))]
                      (err-println (session/fallback-line f)))
                    ;; a turn that failed says where and why, on stderr too:
                    ;; --json carries it as `failure` (byj-payl.5)
                    (when-let [{:keys [node message]} (:failure result)]
                      (err-println (str (if node (str "failed at " (if (keyword? node) (subs (str node) 1) node)) "failed")
                                        ": " message)))
                    (when verbose
                      (err-println (str "\n[" (name (or (:terminated-by result) :unknown))
                                        " · " (:iterations result) " iteration(s) · "
                                        (get-in result [:usage :llm-calls]) " LLM call(s) · tokens in/out "
                                        (get-in result [:usage :input-tokens]) "/"
                                        (get-in result [:usage :output-tokens]) "]")))))))
    (when @failed? (System/exit 1))))

(defn- resume-id
  "The id of the session this run continues, or nil to start fresh.

  Resolved BEFORE the config is handed to anything (`byj-gly.76`): a session's
  id is its snapshot's name (RFC-016), so resuming reuses the id and the turn
  transcripts (RFC-014) land beside it — and every sink built from the config
  has to name the same run."
  [{:keys [resume resume-latest]} config]
  (let [id (or resume (when resume-latest (persist/latest-id config)))]
    ;; asked to continue and there was nothing to continue. The named
    ;; --resume path says so when its id is unknown; saying nothing here
    ;; leaves someone who meant to carry on wondering (`byj-gly.75`)
    (when (and (nil? id) resume-latest)
      (err-println "no saved session to resume — starting fresh"))
    id))

(defn run-config
  "The config a run actually uses, with its session id settled.

  The id has to be fixed HERE, before anything captures the config: the event
  sinks, the agent and the transcript directory all have to name the same run,
  and only this layer knows whether this run continues another one. It was
  generated further down instead, inside `agent/ask`, so every sink built in
  `-main` closed over a nil id and silently wrote nothing — and a `--resume`
  rebound the id after those sinks had already been built (`byj-gly.76`)."
  [opts config command]
  (let [rid (when (= :run command) (resume-id opts config))
        ;; resumed where it is kept, it goes on where it worked (byj-cm4.12)
        rwd (when rid (persist/resume-working-dir config rid))]
    (cond-> (assoc config :session-id (or rid
                                          (:session-id config)
                                          (context/session-id)))
      rid (assoc :resume rid)
      rwd (assoc :working-dir rwd))))

(defn- resumed-base
  "The base, once its session is locked to this process, or nil when another
  live process holds it. Every live session is locked, a fresh one as well as
  a resumed one: the lock is what says a session is live (RFC-031)."
  [base]
  (let [config (:config base)
        id (or (:resume config) (:session-id config))
        locked (when id (try (persist/lock! config id) (catch java.io.IOException _ ::unwritable)))]
    (cond
      (nil? id) base
      ;; a home that cannot be written ended in a stack trace (byj-1v78.76)
      (= ::unwritable locked)
      (do (err-println (str "error: a session is kept in " (.getPath (persist/sessions-dir config))
                            ", which cannot be written — byj ask answers one question without it"))
          nil)
      (not locked)
      (do (err-println (str "error: session " id " is open in another running process (pid "
                            (persist/holder config id) ")"))
          nil)
      :else base)))

(def ^:private max-path-matches 40)

(defn path-completions
  "Files a half-typed `@token` could name. `@` is how a question names a file —
  brainyard's `extract-at-token` / `list-path-matches` — and the renderer knows
  nothing about a filesystem, so the walk is here (RFC-001).

  Bounded on purpose: hidden directories and build output are skipped, and the
  list stops at `max-path-matches`, because a completion menu is a glance and a
  repository is not."
  [dir draft]
  (let [at (str/last-index-of (str draft) "@")]
    (when at
      (let [token (subs (str draft) (inc at))]
        (when-not (str/includes? token " ")
          (let [root (io/file (or dir "."))
                skip? (fn [^java.io.File f]
                        (let [n (.getName f)]
                          (or (str/starts-with? n ".") (= "target" n))))
                walk (fn walk [^java.io.File f depth]
                       (cond
                         ;; the root is not judged by its own name: a project
                         ;; opened as "." is not a hidden directory
                         (and (pos? depth) (skip? f)) nil
                         (.isDirectory f) (when (< depth 6)
                                            (mapcat #(walk % (inc depth)) (.listFiles f)))
                         :else [(str/replace (.getPath f) (str (.getPath root) "/") "")]))
                matches (->> (walk root 0)
                             (filter #(str/starts-with? % token))
                             sort
                             (take max-path-matches))
                ;; @here: what the person is looking at in their editor,
                ;; read as the turn begins (session/editor-context, byj-gly.453)
                here (when (str/starts-with? "here" token) [["@here" "what you are looking at in emacs"]])
                items (into (vec here) (for [m matches] [(str "@" m) ""]))]
            (when (seq items)
              {:items items :from at})))))))

(defn model-completions
  "Models `/model ` could be asking for: the curated ones first, as `/model`'s
  picker lists them (`llm/curated-models`), then every provider the registry
  knows with the model it defaults to. The labels are what
  `llm/parse-lm-label` reads back."
  [draft]
  (let [d (str draft)]
    (when (str/starts-with? d "/model ")
      (let [typed (str/trim (subs d (count "/model ")))
            curated (for [{:keys [provider model description]} @llm/curated-models]
                      [(str (name provider) "/" model) (or description (name provider))])
            defaults (for [[provider {:keys [model]}] (sort-by key llm/providers)]
                       [(str (name provider) "/" model) (name provider)])
            labels (->> (concat curated defaults)
                        (filter #(str/starts-with? (first %) typed))
                        (reduce (fn [acc [l :as item]] (if (some #(= l (first %)) acc) acc (conj acc item))) []))]
        ;; nothing once the line names one exactly, as for commands: Enter
        ;; then sends it, instead of taking the completion it already is
        (when (and (seq labels) (not-any? #(= typed (first %)) labels))
          {:items (vec labels) :from (count "/model ")})))))

(defn- tui-completions
  "What the input line offers, in the order a line is most likely to mean:
  a command, then a model for `/model`, then a path for an `@token`."
  [config commands]
  (fn [draft]
    (or (tui/command-completions commands draft)
        (model-completions draft)
        (path-completions (or (:project-dir config) (:working-dir config)) draft))))

(defn- session-summary
  "The closing line. Without a final memory there is nothing to count — a
  session quit out from under a running turn ends that way — and a line of
  empty numbers reads like a bug in the counting."
  [{:keys [turn-count usage] :as final}]
  (if (nil? final)
    "\nsession closed"
    (str "\nsession closed · " turn-count " turn(s) · "
         (:llm-calls usage) " LLM call(s) · tokens in/out "
         (:input-tokens usage) "/" (:output-tokens usage))))

(defn resume-hint
  "The parting lines naming what was saved and how to get it back —
  brainyard's `format-resume-hint` (agent/tui/format.clj): `Session saved.`,
  or `N sessions saved.`, and a `byj run --resume <id>` line for each session
  worth reopening — one written to disk that holds a turn — beside the first
  thing asked in it, which is what a person recognises. Every session is
  listed, not only the one in front: closing the run closes them all, and an
  id is not guessable. nil when there is none, so a run that said nothing
  exits as quietly as ever."
  [finals]
  (let [saved (for [{:keys [session-id persisted? turn-count previous-turns]} finals
                    :when (and session-id persisted? (pos? (or turn-count 0)))]
                {:id session-id
                 :label (let [q (str/replace (str (:question (first previous-turns))) #"\s+" " ")]
                          (if (> (count q) 40) (str (subs q 0 39) "…") q))})
        width (apply max 0 (map #(count (:label %)) saved))]
    (when (seq saved)
      (str (if (= 1 (count saved)) "Session saved." (str (count saved) " sessions saved.")) "\n"
           (str/join "\n" (for [{:keys [id label]} saved]
                            (str "  " (when (seq label) (str label (apply str (repeat (- width (count label)) " ")) "  "))
                                 "byj run --resume " id)))
           ;; several: they come back together too (byj-gly.178)
           (when (> (count saved) 1)
             (str "\n  all of them, as they were: byj run --resume-run"))))))

(defn- tui-session
  "One session for the full-screen renderer: its renderer, the thunk that runs
  it, and the poll that resumes a parked turn — what `tui/run-many!` spawns.

  The first session is the run's own: it reads `-q` questions and resumes what
  `--resume` named. Every later one, started from the session list with a
  `task`, is a new session of its own: a new id, so it persists beside the
  others rather than over them, and the task as its first question. What they
  share is the run's — the config, the model, the permission mode a person
  cycles — and nothing a session owns: its tasks, wakeups, cancellers and the
  model /model switches it to are its own.

  The gate's ask channel is the renderer's overlay rather than the reader, and
  everything it decides still belongs to `brainyard.permission`: this hands it
  somewhere to ask and somewhere to report what it wrote (RFC-012)."
  [{:keys [questions verbose share rails-store]} base mode-box first? {:keys [task on-agents resume rails start-session]}]
  (let [persist? (:persist-session? (:config base))
        ;; a saved session to reopen (byj-gly.178) — unless another process
        ;; has it open, when a new one starts in its place and says why
        held-by (when (and resume persist?) (persist/holder (:config base) resume))
        base (cond
               (and resume (not held-by))
               (update base :config #(assoc % :session-id resume :resume resume))
               (and first? (not resume)) base
               :else (update base :config #(-> % (assoc :session-id (context/session-id)) (dissoc :resume))))
        ;; every session but the run's own first one is locked here, as that
        ;; one was before the run began (RFC-031)
        _ (when (and persist? (or resume (not first?)))
            (persist/lock! (:config base) (:session-id (:config base))))
        queued (atom (vec (if first? questions (when task [task]))))
        wakeups (tasks/wakeups)
        task-registry (tasks/registry)
        cancellers (atom {})
        ;; the model /model switches to: the session writes it, the footer's
        ;; rule shows it
        lm-box (atom nil)
        ;; the right rail: the project's files, changes and commits, read
        ;; when it comes into sight, at a turn's end and after a tool batch
        ;; while it is open — never polled (byj-gly.380)
        ;; what a row does lands in this session's renderer, made just below
        ;; (byj-gly.381): a file opens as a clicked path does, a diff is shown
        ;; in the transcript and never said to the model
        made (promise)
        ;; the rails as a restart left them, and each view's folds kept in
        ;; the run's store (byj-gly.457); nil keeps nothing
        kept (some-> rails-store (rail-state/keeper tui/cell tui/on-change!))
        ;; a clicked target, and a file a rail opens: a file goes to the
        ;; Emacs :emacs-server names when it is up (RFC-067), else to a
        ;; Terminal program that runs and opens files without the terminal
        ;; (`terminal/open-file!`, byj-gly.451), else as tui opens it
        project-dir (or (:project-dir (:config base)) (:working-dir (:config base)) ".")
        open-link (fn [{:keys [kind path line col] :as target} base-dir]
                    (or (when (= :file kind)
                          (when-let [f (links/resolve-file path base-dir)]
                            (or (emacs/open-file! (:config base) (str f) line col)
                                (terminal/open-file! project-dir (str f) line col))))
                        (tui/open-link! target base-dir)))
        open-file (fn [path]
                    (let [c (:cells @made)]
                      (reset! (:flash c) (or (open-link {:kind :file :path path} (:working-dir (:config base)))
                                             (str "could not open " path)))))
        project (project-views/views (or (:project-dir (:config base)) (:working-dir (:config base)) ".")
                                     {:cell tui/cell :kept kept
                                      :open open-file
                                      :show (fn [title text] (tui/show-block! (:cells @made) title text))})
        ;; the left rail: the project's own agents, skills, tools and the
        ;; rest, then the window's sessions, as sections (byj-gly.384)
        overview (project-overview/views (:config base) {:cell tui/cell :kept kept :open open-file})
        ;; and last, after the sessions, the project's open issues (byj-gly.402);
        ;; with no tracker, that beads are not available and /init sets them
        ;; up (byj-gly.458)
        issue-views (issues/views (or (:project-dir (:config base)) (:working-dir (:config base)) ".")
                                  {:cell tui/cell :kept kept
                                   :show (fn [title text] (tui/show-block! (:cells @made) title text))})
        ;; last of all, what the project remembers, when it keeps memory
        ;; (byj-gly.421)
        memory-views (memory-rail/views (:config base)
                                        {:cell tui/cell :kept kept
                                         :show (fn [title text] (tui/show-block! (:cells @made) title text))})
        ;; and after it, self-improvement: distillation's toggles and the
        ;; proposals waiting for a person (byj-gly.425)
        improve-views (self-improve-rail/views (:config base)
                                               {:cell tui/cell :kept kept
                                                :send! (fn [line quiet?] ((:send! @made) line quiet?))
                                                :show (fn [title text] (tui/show-block! (:cells @made) title text))})
        ;; the right rail's Activity: what the session does, as its events
        ;; arrive (byj-gly.411)
        activity (activity/views {:cell tui/cell
                                  :show (fn [title text] (tui/show-block! (:cells @made) title text))})
        ;; and Terminal: programs beside the session, each in a tmux session
        ;; that outlives this one (byj-gly.412)
        terminal-views (terminal/views (or (:project-dir (:config base)) (:working-dir (:config base)) ".")
                                       {:cell tui/cell
                                        :hand! tui/hand-over!
                                        :say! (fn [s] (reset! (:flash (:cells @made)) s))})
        ;; the calls a turn waits on, for ctrl+g (byj-gly.391): the
        ;; renderer's and the session's, as cancellers are
        backgrounders (atom {})
        r (tui/make {:verbose verbose :cancellers cancellers :backgrounders backgrounders :display-box (:display-box base) :shown-box (:shown-box base)
                     ;; a clicked relative path resolves here; marks only with the mouse on
                     :working-dir (:working-dir (:config base))
                     :open-link open-link
                     :mouse? (not (false? (:enable-mouse (:config base))))
                     ;; a permission ask rings the terminal (byj-gly.328)
                     :attention (:attention-signal (:config base))
                     ;; how long a permission ask waits before it is refused (byj-e4fx)
                     :permission-ask-timeout-ms (:permission-ask-timeout-ms (:config base) 300000)
                     :max-lines (:scrollback-max-entries (:config base) 2500)
                     :result-rows (:tool-result-rows (:config base) 10)
                     :permission-mode-box mode-box
                     :lm (:lm base) :lm-box lm-box
                     :rails-saved (some-> rails-store rail-state/frame)
                     :on-rails (when rails-store #(rail-state/save-frame! rails-store %))
                     :on-agents on-agents
                     ;; the frame's rails: the window's sessions, from run-many!
                     ;; (byj-gly.379)
                     :rails {:left [(frame/stack (.getName (.getCanonicalFile (io/file (or (:project-dir (:config base)) "."))))
                                                 (cond-> (into [(:view overview)] (:left rails))
                                                   issue-views (conj (:view issue-views))
                                                   memory-views (conj (:view memory-views))
                                                   true (conj (:view improve-views)))
                                                 {:cell tui/cell :kept kept})]
                             :right (conj (:views project) (:view activity) (:view terminal-views))}
                     :suggestions-box (:suggestions-box base)
                     ;; a project's own commands too (byj-gly.351), as they are at the start
                     :commands (session/commands-for (:config base))
                     :completions (tui-completions (:config base) (session/commands-for (:config base)))})
        _ (deliver made r)
        read-input (fn [prompt]
                     (if-let [q (first @queued)]
                       (do (swap! queued #(vec (rest %)))
                           ((:say! r) :you q)
                           q)
                       ((:read-input r) prompt)))
        base (assoc base :permission-fn
                    (permission/asking-permission-fn (:ask r) (:config base)
                                                     #((:emit r) :info %)))
        ;; the session channel: another session, or a script, may ask this one
        ;; something; it becomes a turn when this one is waiting (RFC-031)
        say #((:emit r) :info %)
        ;; the gate that asks this session's person also answers its team
        ;; members' prompts (RFC-032)
        ch (open-channel base cancellers lm-box say {:permission-fn (:permission-fn base) :terminal? true})]
    (when held-by
      (say (str "session " resume " is open in another running process (pid " held-by ") — this is a new one")))
    {:renderer r
     :session-id (:session-id (:config base))
     :ready-turn #(ready-turn wakeups task-registry ch say (:config base))
     :session-fn #(try
                    (session/run (assoc base
                                      :read-input read-input
                                      ;; the images pasted into the line it gave
                                      :take-images (:take-images r)
                                      :emit (:emit r)
                                      ;; the renderer in the tracer's place,
                                      ;; in front of the same sinks
                                      :on-event (let [on-event (fn [e d]
                                                                 (events/emit! (:on-event r) e d)
                                                                 ((:record! activity) e d)
                                                                 ;; the files the tools wrote, reverted in a
                                                                 ;; running editor's buffers (byj-gly.453), and
                                                                 ;; in the Emacs :emacs-server names (RFC-067)
                                                                 (when (= :agent.tools/results e)
                                                                   (terminal/after-tools! project-dir)
                                                                   (emacs/after-tools! (:config base)))
                                                                 ;; the session's state in Emacs's mode line (RFC-067 phase 7)
                                                                 (emacs/turn! (:config base) e d)
                                                                 (when (#{:session.turn/end :agent.tools/results} e)
                                                                   (when (tui/rail-open? (:cells r) :right)
                                                                     ((:refresh! project))
                                                                     ;; a program the agent started or stopped
                                                                     ((:refresh! terminal-views)))
                                                                   (when (tui/rail-open? (:cells r) :left)
                                                                     ((:refresh! overview))
                                                                     (some-> (:refresh! issue-views) (apply []))
                                                                     ;; memory$remember may have written
                                                                     (when (= :session.turn/end e)
                                                                       (some-> (:refresh! memory-views) (apply []))
                                                                       ;; a turn may have staged a proposal
                                                                       ((:refresh! improve-views))))))]
                                                  ;; built from THIS session's config: the
                                                  ;; run's names the first session, and every
                                                  ;; session after it was logged as that one
                                                  ;; (byj-gly.387)
                                                  (if-let [f (:event-bus-for base)]
                                                    (f (:config base) on-event)
                                                    on-event))
                                      :wakeups wakeups
                                      :task-registry task-registry
                                      :permission-mode-box mode-box
                                      :lm-box lm-box
                                      ;; the editor and the picker
                                      :present (:present r)
                                      ;; a CLI's own login run with the
                                      ;; terminal, and the screen taken back
                                      ;; after (/login, RFC-027)
                                      :hand-terminal tui/hand-over!
                                      :channel ch
                                      ;; an injected turn's approval, asked in
                                      ;; the gate's overlay (RFC-043)
                                      :approve (:approve r)
                                      ;; --share is the run's own session's
                                      :share (when first? share)
                                      :cancellers cancellers
                                      :backgrounders backgrounders
                                      ;; another session in this window, for
                                      ;; session$start (byj-gly.386)
                                      :start-session start-session))
                    (finally (channel/close! ch)))}))

(defn list-sources
  "What the session list reads (`tui/run-many!`'s sources), each read off the
  loop thread and kept (`tui/kept-fresh`, byj-2cgo): the list is drawn eight
  times a second, and each of these answers from memory. `{:saved :claude-now
  :claude-stale! :records-now :codex-now :codex-stale! :children-saved}`:

  - `saved` — the saved sessions the list offers to resume, twelve, read every
    3 s: reading them parses every snapshot.
  - `claude-now` — this project's Claude Code sessions, which of them
    agent$claude drives, and which run in this run's tmux sessions
    (byj-gly.287.2, .3), every 2 s; `records-now` the delegation records alone,
    for the agent$claude children (byj-gly.298.3).
  - `codex-now` — this project's Codex sessions (byj-gly.430.4), every 2 s, a
    session opened here under a pending name first renamed for its thread.
  - `children-saved` — `(f session-id)` → a saved session's children
    (`children/saved`), every 2 s.

  `claude-stale!` and `codex-stale!` have the next call read again: what
  opening one just changed. Until a first read lands each answers nil, and
  `children-saved` []."
  [config]
  (let [saved (tui/kept-fresh
               (fn []
                 (vec (take 12 (for [{:keys [id problem updated-at turn-count last-question conversation-title] nm :name}
                                     (persist/summaries config)
                                     :when (and (not problem) (pos? (or turn-count 0))
                                                (nil? (persist/holder config id)))]
                                 {:session-id id :updated-at updated-at
                                  ;; its name, its topic beside it (byj-fq01)
                                  :topic (when nm conversation-title)
                                  :title (or nm conversation-title
                                             (let [q (str/replace (str last-question) #"\s+" " ")]
                                               (if (> (count q) 60) (str (subs q 0 59) "…") (not-empty q))))
                                  :last (str turn-count " turn(s)")}))))
               3000 :label :list-saved)
        claude (tui/kept-fresh
                (fn []
                  (let [running (claude-host/running)]
                    (assoc (claude-agent/with-delegations
                            (claude-host/with-running (claude-sessions/sessions (:project-dir config))
                                                      (claude-host/running-in (:project-dir config)))
                            ;; which of them agent$claude drives, and how far it got
                            (claude-agent/records config))
                           :running running)))
                2000 :label :list-claude)
        records (tui/kept-fresh #(claude-agent/records config) 2000 :label :list-records)
        codex (tui/kept-fresh
               (fn []
                 (codex-host/claim-pending!)
                 (codex-host/with-running (codex-sessions/sessions (:project-dir config))
                                          (codex-host/running-in (:project-dir config))))
               2000 :label :list-codex)
        children-saved (tui/kept-fresh #(children/saved config %) 2000 :init [] :label :list-children)]
    {:saved (:get saved)
     :claude-now (:get claude) :claude-stale! (:stale! claude)
     :records-now (:get records)
     :codex-now (:get codex) :codex-stale! (:stale! codex)
     :children-saved (:get children-saved)}))

(defn- run-session-tui
  "The sessions under the full-screen renderer (RFC-028): the run's own, and
  any started from the session list (← on an empty line). The renderer supplies
  RFC-027's seams and the loop owns this thread, so each session runs on one of
  its own — `tui/run-many!` is the edge that arranges it."
  [opts base]
  (let [config (:config base)
        persist? (:persist-session? config)
        ;; --resume-run: the set the last run had open (byj-gly.178). The fresh
        ;; id this run was given, and locked, goes unused then
        last-run (when (and (:resume-run opts) persist?) (persist/read-last-run config))
        _ (when (:resume-run opts)
            (if last-run
              (persist/unlock! config (:session-id config))
              (err-println "no earlier full-screen run to resume — starting a new session")))
        ;; the permission mode, which a person cycles with shift+tab: the
        ;; renderer writes it, every gate reads it (`permission/mode`) — one
        ;; for the run, so a session started later is as trusted as the first
        mode-box (atom (:permission-mode config :auto))
        first? (atom true)
        ;; the rails as the last run left them, one store for every session
        ;; in the window (byj-gly.457). A run that saves no session keeps no
        ;; rails either, so a test leaves nothing in its project
        rails-store (when (and persist? (not (false? (:keep-rails? config))))
                      (rail-state/store (or (:project-dir config) (:working-dir config) ".")))
        ;; what the session list reads, each off the loop thread (byj-2cgo)
        {:keys [saved claude-now claude-stale! records-now codex-now codex-stale! children-saved]}
        (list-sources config)
        claude-open (fn [row]
                      ;; read now: it attaches to what runs, or resumes, and
                      ;; the terminal is about to be handed over anyway
                      (let [p (claude-host/plan row {:tmux? (claude-host/tmux?)
                                                     :running (claude-host/running)
                                                     :project-dir (:project-dir config)
                                                     :claude (:claude-command config "claude")
                                                     :new-id #(str (java.util.UUID/randomUUID))
                                                     ;; nested in tmux: its status line says how to detach it (byj-on2)
                                                     :nested-prefix (claude-host/outer-prefix)})
                            said (claude-host/run-plan! p tui/hand-over!)]
                        ;; what it left behind — a new session, one now running
                        (claude-stale!)
                        said))
        ;; whether the list offers a row that starts a Codex session, asked
        ;; once, before the loop starts
        codex-installed? (delay (try (zero? (:exit (fx/sh {:out :string :err :string} "sh" "-c"
                                                          (str "command -v " (first (str/split (str (:codex-command config "codex")) #"\s+"))))))
                                     (catch Throwable _ false)))
        codex-open (fn [row]
                     (let [p (codex-host/plan row {:tmux? (codex-host/tmux?)
                                                   :running (codex-host/running)
                                                   :project-dir (:project-dir config)
                                                   :codex (:codex-command config "codex")
                                                   :nested-prefix (claude-host/outer-prefix)})
                           said (codex-host/run-plan! p tui/hand-over!)]
                       (codex-stale!)
                       said))
        ;; ctrl+s on a row: its session shared through the relay — an open
        ;; byj session or a live Claude Code one; the sidecars stop when
        ;; this does (RFC-043)
        claude-share (share/process-sharer config)
        results (try
                 (tui/run-many! (fn [spawn-opts]
                                 (tui-session (assoc opts :rails-store rails-store) base mode-box
                                              (let [f @first?] (reset! first? false) f) spawn-opts))
                               :initial (if last-run (mapv #(hash-map :resume %) (:sessions last-run)) [{}])
                               :front (if last-run (max 0 (.indexOf ^java.util.List (:sessions last-run) (:front last-run))) 0)
                               ;; what the next --resume-run brings back
                               :on-change (when persist?
                                            (fn [open front]
                                              (when (seq open)
                                                (persist/write-last-run! config {:sessions open :front front}))))
                               :saved (when persist? saved)
                               ;; this project's Claude Code sessions, beside its
                               ;; own (byj-gly.287.2) — read off the loop thread
                               ;; every 2 s (`list-sources`): the list is drawn
                               ;; eight times a second
                               :claude-sessions claude-now
                               :claude-open claude-open
                               :claude-attachable? #(contains? (:running (claude-now)) %)
                               ;; and its Codex sessions (byj-gly.430.4)
                               :codex-sessions codex-now
                               :codex-open codex-open
                               :codex-attachable? #(contains? (:running (codex-now)) %)
                               :codex-new? @codex-installed?
                               ;; each session's subagents, live or ended, under it
                               ;; (byj-gly.298.3): what its trajectory recorded, with
                               ;; what its renderer shows over it when it is open
                               ;; a subagent's turns, to rebuild its transcript when
                               ;; its session's renderer did not keep it (byj-gly.298.4)
                               :child-records (fn [sid cid]
                                                (filterv #(= cid (:agent %)) (trajectory/read-trajectories config sid)))
                               :children (fn [sid live]
                                           (-> (children/merge-live (children-saved sid) live)
                                               children/tree
                                               (children/with-claude (records-now) (claude-now))))
;; ctrl+g on the agent page: what the marked session changed (byj-gly.326)
                               ;; — in its worktree since it branched, or uncommitted in the
                               ;; main checkout — any session, brainyard's or Claude Code's
                               :session-diff (fn [kind sid dir]
                                               (let [d (worktree/session-diff
                                                        (or dir
                                                            (when (= :codex kind)
                                                              (some #(when (= sid (:id %)) (:dir %))
                                                                    (concat (:live (codex-now)) (:saved (codex-now)))))
                                                            (when (= :brainyard kind)
                                                              (:working-dir (persist/read-session config sid)))
                                                            (:project-dir config)))]
                                                 {:lines (worktree/diff-lines d)
                                                  :pager (when (seq (:stat d)) (worktree/pager-argv d))}))
                               :mouse? (not (false? (:enable-mouse config)))
                               :claude-share claude-share
                               :header {:title "brainyard"
                                        :detail (str (llm/lm-label (:lm base)) " · "
                                                     (or (:project-dir (:config base)) (:working-dir (:config base))))})
                 (finally ((:stop-all! claude-share))))]
    (doseq [{:keys [result thrown]} results]
      (when thrown (throw thrown))
      ;; what the session said as it closed went to a screen that is gone
      ;; now; this terminal is the one a person reads (byj-gly.252)
      (doseq [n (:closing-notices result)] (println n))
      ;; not as it restarts: what was open comes straight back (byj-8uy0), and
      ;; a line for each restart met the person at the end (byj-1v78.78)
      (when-not (some-> *restart* deref) (println (session-summary result))))
    (when-not (some-> *restart* deref)
      (some-> (resume-hint (map :result results)) println))))

(def event-bus launch/event-bus)

(defn replaying-resume
  "`on-event` that also prints a resumed session's history, when `print?`
  says the output is a terminal. brainyard prints its `:resume-tail` inline
  the same way, and on a tty only: a pipe or a CI log wants the new turns, not
  the old ones again (byj-gly.135). The full-screen renderer replays through
  its own handler (RFC-028)."
  [on-event print? out]
  (fn [event data]
    (when (and (= :session/resumed event) print? (seq (:transcript data)))
      (out (session/transcript-text (:transcript data))))
    (when on-event (on-event event data))))

(defn- read-named-file
  "The text of the file `flag` names, or the run ended in one line: a file
  that is not there was a stack trace (byj-1v78.61)."
  [flag file]
  (try (slurp file)
       (catch Throwable e
         (err-println (str "error: " flag " " file ": " (if (.exists (java.io.File. (str file))) (ex-message e) "no such file")))
         (*exit* 2))))

(defn- read-agent-spec
  "The agent spec `--agent-spec FILE` names (byj-cdj9): JSON as `byj agent
  check` reads it, from FILE or, for `-`, stdin; a spec that does not parse,
  or that loading would refuse, ends the run, saying why."
  [file]
  (let [text (if (= "-" file) (slurp *in*) (read-named-file "--agent-spec" file))
        parsed (try {:ok (json/read-str text)} (catch Throwable e {:error (ex-message e)}))
        m (:ok parsed)
        r (when (map? m) (let [spec (agent-reach/spec-of m)] (agents/parse-agent (str (:name spec)) spec)))]
    (or (:agent r)
        (do (err-println (str "error: --agent-spec " file ": "
                              (cond (:error parsed) (str "not JSON: " (:error parsed))
                                    (not (map? m)) "not a JSON object"
                                    :else (str/join "; " (:problems r)))))
            (System/exit 2)))))

(defn- with-persona
  "The base as `--agent` makes it (`session/with-persona`), or as the spec
  `--agent-spec` gives, written nowhere (byj-cdj9), or the base itself when
  no agent is named; an agent nobody defines ends the run, saying so."
  [base {:keys [agent agent-spec] :as opts}]
  (cond
    agent-spec (session/with-persona base (read-agent-spec agent-spec) opts)
    agent (or (session/with-persona base agent opts)
              (do (err-println (str "error: no agent named " (pr-str agent) " — agent$list names them"))
                  (System/exit 2)))
    :else base))

(defn watch-parent
  "Close a headless session once the process that started it is gone
  (byj-1wv.42). An A2A gateway starts one `byj run --serve` per A2A context and
  names itself in `BYJ_PARENT_PID`; a gateway that is SIGKILLed or crashes cannot
  close its sessions, and nothing else would — nine sat idle under init for
  days (provenance P-39). A detached watch asks `alive?` every `ms`, calls
  `on-gone` once and stops, even when `on-gone` throws: a write to the starter's
  broken pipe once did, and the session stayed. nil, and no watch, when `pid`
  is not a pid. An environment
  variable rather than a flag, because an older byj rejects a flag it does not
  know and a newer starter must still start it."
  [pid on-gone & {:keys [alive? ms] :or {alive? persist/alive? ms 2000}}]
  (when-let [n (some-> pid str str/trim parse-long)]
    (when (pos? n)
      (fx/run-detached
       (fx/ticking ms #(or (alive? (str n))
                           (do (try (on-gone) (catch Throwable _ nil))
                               false)))
       ::parent-watch))))

(defn- run-session-serve
  "brainyard's `by run --serve`: a session with no terminal whose only input
  is its session channel (RFC-031). It waits for a request, runs it as a turn,
  and waits again, until SIGINT, a `:close-session` request or the end of the
  process named in `BYJ_PARENT_PID` (`watch-parent`) ends it; a parked turn
  still resumes. It has no one to ask for permission, so a gate
  that would ask refuses instead, as in any headless run (RFC-012)."
  [{:keys [agent label leader] :as opts} base]
  (let [base (with-persona base opts)
        ;; a member asks its leader's person; a session with no leader has no
        ;; one to ask, and a gate that would ask refuses (RFC-012)
        base (cond-> base
               leader (assoc :permission-fn (channel/forwarding-permission-fn (:config base) leader
                                                                              (or label agent)))
               ;; and kept with it, so a client lists it under its leader (byj-cm4.13)
               leader (assoc-in [:config :session-leader] (str leader)))
        wakeups (tasks/wakeups)
        task-registry (tasks/registry)
        cancellers (atom {})
        closing? (atom false)
        ;; what an ask names puts a model on it (byj-1wp1): a workflow's stage
        lm-box (atom nil)
        ch (open-channel (assoc-in base [:config :ask-channel-enabled?] true) cancellers lm-box err-println
                         {:close! #(reset! closing? true) :label (or label agent)})
        _ (when (or (nil? ch) (:problem ch))
            (err-println "error: a headless session needs its channel, and it could not listen")
            (System/exit 1))
        ;; -q's, its first turns, as a session on a terminal runs them (byj-1v78.88)
        queued (atom (vec (:questions opts)))
        read-input (fn [prompt]
                     (loop []
                       (cond
                         @closing? nil
                         (seq @queued)
                         (let [q (first @queued)] (swap! queued #(vec (rest %))) (println (str prompt q)) q)
                         :else
                         (if-let [turn (ready-turn wakeups task-registry ch println (:config base))]
                           (do (println (str prompt turn)) turn)
                           (do (Thread/sleep 50) (recur))))))]
    (println (str "serving session " (:session-id (:config base))
                  (when (or label agent) (str " (" (or label agent) ")"))
                  " at " (:path ch) " — byj ask --attach " (:session-id (:config base)) " \"…\""))
    (let [stop-watch (watch-parent (System/getenv "BYJ_PARENT_PID")
                                   (fn []
                                     (session/cancel-turn! cancellers)
                                     (reset! closing? true)
                                     ;; last, and allowed to fail: the starter's
                                     ;; end usually broke the pipe this writes to
                                     (try (err-println "the process that started this session has gone — closing")
                                          (catch Throwable _ nil))))
          final (fx/on-interrupt (fn []
                                   ;; the running turn is cancelled, and the session
                                   ;; closes once it has settled
                                   (session/cancel-turn! cancellers)
                                   (reset! closing? true))
                  #(try (session/run (assoc base :read-input read-input :emit emit-to-terminal
                                            :wakeups wakeups :task-registry task-registry
                                            ;; headless: no one approves an
                                            ;; injected turn, so none is lent
                                            :share (:share opts)
                                            :lm-box lm-box
                                            :channel ch :cancellers cancellers))
                        (finally (some-> stop-watch (apply []))
                                 (channel/close! ch))))]
      (println (session-summary final)))))

(defn- run-session [{:keys [questions share]} base]
  ;; a piped session has no channel (RFC-031), and a share is reached only
  ;; through one (RFC-043)
  (when (and share (not (stdin-tty?)))
    (err-println "--share needs the session channel, and a session reading a pipe has none (RFC-031) — run it on a terminal, or headless with --serve")
    (System/exit 2))
  (let [;; -q/positional questions are fed first, then stdin takes over
        queued (atom (vec questions))
        ;; the session owns both, so the reader can see a turn park itself
        wakeups (tasks/wakeups)
        task-registry (tasks/registry)
        cancellers (atom {})
        ;; the session channel, on a terminal only: a piped session reads to
        ;; the end of its pipe and must not poll past it (RFC-031)
        ch (when (stdin-tty?) (open-channel base cancellers nil err-println {:terminal? true}))
        wait (waiting-reader wakeups task-registry ch (:config base))
        ;; an injected turn's approval, asked here and answered at the prompt
        ;; with /share allow|refuse (RFC-043, byj-1wv.3.12)
        approver (share/inline-approver println)
        ;; `opts` `{:timeout-ms}` is a permission ask's: a terminal read gives
        ;; up after that long (byj-hph6); a pipe is read as it always was
        read-input (fn [prompt & [opts]]
                     (if-let [q (first @queued)]
                       (do (swap! queued #(vec (rest %)))
                           (println (str prompt q))
                           q)
                       (wait prompt opts)))]
    (println "byj session — /help for commands, Ctrl-C cancels a turn, /quit or Ctrl-D to exit")
    (let [;; the gate's ask channel: the session's own reader, so a prompt
          ;; shares the terminal with the turn (RFC-012)
          ;; …and its `remember` answer writes the grant to config.edn, which is
          ;; the only route by which a permission key is ever persisted, but for
          ;; a /config line the person typed (RFC-012, RFC-013)
          base (assoc base
                      :permission-fn (permission/asking-permission-fn read-input (:config base) err-println
                                                                         (fn [question ms] (read-input question {:timeout-ms ms})))
                      :on-event (replaying-resume (:on-event base) (tui/usable-terminal?) println))
          final (fx/on-interrupt (fn []
                                   (when-not (session/cancel-turn! cancellers)
                                     ;; no turn running: we are at the prompt
                                     (err-println "")
                                     (System/exit 130)))
                  #(try (session/run (assoc base :read-input read-input :emit emit-to-terminal
                                            ;; a pipe is not a person typing (byj-36u3)
                                            :piped? (not (stdin-tty?))
                                            ;; inline, a command a person runs has
                                            ;; the terminal as it is (/login, RFC-027)
                                            :hand-terminal (fn [argv env]
                                                             (apply fx/sh (cond-> {:in :inherit :out :inherit :err :inherit}
                                                                            env (assoc :env env))
                                                                    argv))
                                            :wakeups wakeups :task-registry task-registry
                                            :approve (:approve approver)
                                            :approve-answer (:answer! approver)
                                            :share share
                                            :channel ch :cancellers cancellers))
                        (finally (channel/close! ch))))]
      ;; not as it restarts: it comes straight back (byj-8uy0)
      (when-not (some-> *restart* deref)
        (println (session-summary final))
        (some-> (resume-hint [final]) println)))))

(defn- read-params-file [path]
  (let [text (read-named-file "--params" path)
        m (try (edn/read-string text) (catch Throwable _ nil))]
    (when-not (and (map? m) (every? string? (keys m)))
      (err-println (str "error: --params " path ": expected EDN {\"predictor-id\" params}"))
      (*exit* 2))
    m))

(defn- idle-option-words
  "What of the command line does nothing in this run, a line each: said, not
  refused, since a directory may be made later and a tool of the project's
  bring an effect of its own. An `--allow-path` that is no directory, an
  effect no tool here has — a `--deny-effects` typed wrong denied nothing and
  said nothing (byj-1v78.63) — and `--todo` with a loop that reads no
  checklist (byj-1v78.68)."
  [{:keys [allowed-dirs tool-ask-effects tool-deny-effects todo-slug]} base working-dir]
  (let [asked (into (set tool-ask-effects) tool-deny-effects)
        reg (when (seq asked) (some-> (agent/make-ctx (select-keys base [:lm :config :tools :mcp-box])) :tools))
        known (into #{:session/other-project} (mapcat #(toolbox/effects reg %)) (when reg (keys @reg)))]
    (concat
     (for [d allowed-dirs
           :let [d (str/replace-first (str d) #"^~(?=/|$)" (str (System/getenv "HOME")))
                 f (java.io.File. d)
                 f (if (.isAbsolute f) f (java.io.File. (str working-dir) d))]
           :when (not (.isDirectory f))]
       (str "--allow-path " d ": no such directory"))
     (for [e (sort (remove known asked))]
       (str (if (contains? (set tool-deny-effects) e) "--deny-effects " "--ask-effects ") (subs (str e) 1)
            ": no tool here has this effect"))
     (when (and todo-slug (not-any? #{:config/todo-slug} (tree-seq coll? seq (:tree base))))
       ["--todo does nothing here: this loop reads no checklist, as brainyard/loops/plan-act-eval.edn does"]))))

(defn- show-predictor [id {:keys [working-dir params-file agent]}]
  (let [wd (or working-dir (System/getProperty "user.dir"))
        ;; --agent X: X's own predictors first, as its turns search them; one
        ;; of them was 'not found' here though X ran it (byj-payl.7)
        found (when agent (agents/spec-for (:config (config/load-config {:working-dir wd})) agent nil))
        _ (when-let [e (:error found)]
            (err-println (str "error: " e " — byj agent names them"))
            (*exit* 2))
        roots (cond->> (predictor/default-roots wd "predictors")
                (some-> (:agent found) agents/predictor-dir) (into [(agents/predictor-dir (:agent found))]))
        p (try (predictor/load-predictor id roots)
               (catch Throwable e
                 (err-println (str "error: " (ex-message e)))
                 (*exit* 1)))
        r (predictor/resolve-params p {:params (some-> params-file read-params-file)
                                       :params-roots (predictor/default-roots wd "programs")})]
    (pp/pprint (-> p
                   (update-in [:signature :instructions] #(str (subs % 0 (min 160 (count %))) " …"))
                   (assoc :resolved-params r)))))

(defn- loop-author-command
  "`byj loops check <tree>` (RFC-022) — every problem with a loop, before it
  runs; `status`, `brief`, `probe`, `patch` and `format` beside it.
  The tree is checked against the capabilities it would run with, plus the
  session loop's own defaults, which the session merges later (byj-gly.64)."
  [{:keys [questions json] :as opts-hash} lm config]
  (let [[sub tree node] questions
        ;; `--agent X brief NODE`: the tree is the agent's, the one word left the node
        [tree node] (if (and (:agent opts-hash) (#{"brief" "probe"} (str sub)) (nil? node))
                      [nil tree]
                      [tree node])
        ;; the agent the tree is about — named, or the one whose own :loop
        ;; this file is — so the check sees its predictors, tools and config,
        ;; as its turns do; its loop when no tree is given (byj-payl.7)
        found (agents/spec-for config (:agent opts-hash) tree)
        _ (when-let [e (:error found)]
            (err-println (str "loops: " e " — byj agent names them"))
            (*exit* 1))
        a (:agent found)
        config (if a (agents/persona-config a config) config)
        tree (or tree (some-> a agents/loop-path))
        out (fn [x] (if json (println (json/write-str x)) (pp/pprint x)))]
    (case (str sub)
      "check"
      (let [ctx (agent/make-ctx {:lm lm :config config})
            opts (cond-> (-> (loop-author/ctx-opts ctx) (update :registry merge session/registry))
                   ;; what its caller hands it is on its blackboard from the start (byj-tfc4)
                   a (update :initial into (agents/input-keys a)))
            {:keys [tree problems hash expanded-hash]} (loop-author/check-tree-name (or tree agent/react-loop) opts)
            out (cond-> {:ok (empty? problems) :problems (vec problems)
                         :nodes (count (bt/nodes (or tree []))) :hash hash}
                  expanded-hash (assoc :expanded-hash expanded-hash))]
        (if json
          (println (json/write-str out))
          (if (empty? problems)
            (println (str "ok — " (:nodes out) " nodes, no problems · " hash))
            (do (doseq [{:keys [node problem]} problems]
                  (err-println (format "%-34s %s" (str node) problem)))
                (err-println (str (count problems) " problem(s)"))
                (*exit* 1)))))
      "status"
      (let [ctx (agent/make-ctx {:lm lm :config config})
            opts (cond-> (-> (loop-author/ctx-opts ctx) (update :registry merge session/registry))
                   ;; what its caller hands it is on its blackboard from the start (byj-tfc4)
                   a (update :initial into (agents/input-keys a)))
            {:keys [tree problems]} (loop-author/check-tree-name (or tree agent/react-loop) opts)]
        (if-not tree
          (do (err-println (:problem (first problems))) (*exit* 1))
          (let [st (loop-author/status tree opts)]
            (if json
              (println (json/write-str st))
              (do (doseq [{:keys [node kind implements status problems]} (:detail st)]
                    (println (format "%-36s %-10s %-9s %s" (str node) (name kind) status
                                     (or (first problems) implements))))
                  (println (format "%d nodes · %d ready · %d missing · %d failing"
                                   (:nodes st) (:ready st) (:missing st) (:failing st))))))))

      ("brief" "probe")
      (let [ctx (agent/make-ctx {:lm lm :config config})
            opts (cond-> (-> (loop-author/ctx-opts ctx) (update :registry merge session/registry))
                   ;; what its caller hands it is on its blackboard from the start (byj-tfc4)
                   a (update :initial into (agents/input-keys a)))
            {:keys [tree problems]} (loop-author/check-tree-name (or tree agent/react-loop) opts)]
        (cond
          (not tree) (do (err-println (:problem (first problems))) (*exit* 1))
          (str/blank? (str node)) (do (err-println (str "loops " sub ": a node id is required"))
                                      (*exit* 1))
          :else (let [id (keyword (str/replace (str node) #"^:" ""))]
                  (out (if (= "brief" (str sub))
                         (loop-author/brief tree id opts)
                         (loop-author/probe tree id {} ctx))))))

      ;; the loop format a person can read, as loop$format gives it to a
      ;; model — a project's words overlay included (byj-payl.8)
      "format"
      (binding [words/*project-dir* (:project-dir config)]
        (println (words/text "prompts/loop-format.md")))

      "patch"
      (let [ctx (agent/make-ctx {:lm lm :config config})
            opts (cond-> (-> (loop-author/ctx-opts ctx) (update :registry merge session/registry))
                   ;; what its caller hands it is on its blackboard from the start (byj-tfc4)
                   a (update :initial into (agents/input-keys a)))
            ops (try (edn/read-string (or node "[]")) (catch Throwable _ ::bad))]
        (cond
          (str/blank? (str tree)) (do (err-println "loops patch: a tree file path is required")
                                      (*exit* 1))
          (or (= ::bad ops) (not (sequential? ops)))
          (do (err-println "loops patch: OPS must be an EDN vector of ops") (*exit* 1))
          :else (let [r (loop-author/patch tree (:expect-hash opts-hash) ops opts)]
                  (out r)
                  (when (:error r) (*exit* 1)))))

      (do (err-println (subcommand-error "loops" sub "check|status|brief|probe|patch|format"))
          (*exit* 1)))))

(defn- programs-command
  "`by programs …` (RFC-021). ACCEPT AND REJECT LIVE ONLY HERE: a params file
  rewrites the system message of every later turn, so installing one is a
  person's decision, and `program$*` deliberately has no tool for it."
  [{:keys [questions working-dir json yes] :as opts} lm config]
  (let [[sub a b] questions
        ;; --agent X: X's own predictors first, as its turns search them, for
        ;; build-dataset, eval and compile alike (byj-payl.7)
        found (agents/spec-for config (:agent opts) nil)
        _ (when-let [e (:error found)]
            (err-println (str "programs: " e " — byj agent names them"))
            (*exit* 1))
        config (if-let [ag (:agent found)] (agents/persona-config ag config) config)
        out (fn [x] (if json (println (json/write-str x)) (pp/pprint x)))
        ;; the words a subcommand needs and was not given (byj-1v78.47)
        [n needs] ({"proposals" [1 "ID"] "build-dataset" [2 "ID NAME"]
                    "eval" [2 "ID DATASET"] "compile" [2 "ID DATASET"]} sub)
        _ (when (and n (< (count (rest questions)) n))
            (err-println (str "programs " sub ": usage: byj programs " sub " " needs))
            (*exit* 1))]
    (case (str sub)
      "list" (out {:predictors (:predictors ((:fn (first (filter #(= "program$list" (:name %))
                                                                 (programs/commands config))))
                                             {} {:config config}))})
      "proposals" (out {:proposals (programs/list-proposals config a)})
      ;; program$build-dataset's CLI side, which brainyard's `by programs` lacks
      ;; (divergence programs-build-dataset-on-the-cli, byj-pqln); a log with
      ;; nothing usable is said in a line, as eval's failures are (byj-gly.440)
      "build-dataset" (try (out (programs/build-dataset config a b {:session-id (:session opts)
                                                                    :max-examples (:max-examples opts)}))
                           (catch clojure.lang.ExceptionInfo e
                             (err-println (str "programs build-dataset: " (ex-message e))) (*exit* 1)))
      ;; a model, tier, dataset or split that cannot be had is said in a line,
      ;; as `exam`'s are, not as an unhandled exception and its trace (byj-gly.440)
      "eval" (try (out (programs/eval-predictor config a b (or (:metric opts) "exact-match")
                                                (-> (select-keys opts [:split :repeats :parallel :tier
                                                                       :max-calls :max-tokens :max-usd])
                                                    (assoc :lm (or (:lm opts) lm)))))
                  (catch clojure.lang.ExceptionInfo e (err-println (str "programs eval: " (ex-message e))) (*exit* 1)))
      "compile" (try (out (programs/compile-predictor config a b
                                                      (-> (select-keys opts [:optimizer :repeats :parallel :tier
                                                                             :teacher-lm :teacher-tier
                                                                             :max-bootstrapped :trials :max-calls :max-tokens :max-usd])
                                                          (assoc :metric (or (:metric opts) "exact-match")
                                                                 :lm (or (:lm opts) lm)))))
                     (catch clojure.lang.ExceptionInfo e (err-println (str "programs compile: " (ex-message e))) (*exit* 1)))
      ("accept" "reject")
      ;; asked only of a proposal that is there (byj-1v78.20)
      (let [no (fn [why] (err-println (str "programs " sub ": " why)) (*exit* 1))
            dir (when (and a b) (io/file (programs/proposals-dir config a) (str b)))]
        (cond
          (not dir) (no (str "usage: byj programs " sub " ID PROPOSAL"))
          (not (.isFile (io/file dir "status.edn"))) (no (str "no proposal " b " for " a))
          ;; said before it is asked, not after a yes (byj-1v78.107)
          (when-let [s (programs/settled config a b)] (not= "pending" s))
          (no (str "proposal " b " is " (programs/settled config a b) " already"))
          :else
          (try
            (if (= "reject" sub)
              (out (programs/reject-proposal! config a b))
              (do (println (str "Proposal " b " for " a))
                  (println (str "Review: " (.getPath (io/file dir "REVIEW.md"))))
                  (println "Accepting REPLACES the params every later turn reads.")
                  (if-not (or yes (do (print "Accept? [y/N] ") (flush)
                                      (contains? #{"y" "yes"} (str/lower-case (str/trim (or (read-line) ""))))))
                    (println "not accepted")
                    (out (programs/accept-proposal! config a b)))))
            (catch clojure.lang.ExceptionInfo e (no (ex-message e))))))

      (do (err-println (subcommand-error "programs" sub "list|build-dataset|eval|compile|proposals|accept|reject"))
          (System/exit 1)))))

(defn sandbox-opts
  "The sandbox options a run was given, flag then env (brainyard's precedence)."
  [opts env-fn working-dir]
  {:sandbox? (or (:sandbox opts) (= "1" (env-fn "BY_SANDBOX")))
   :child? (= "1" (env-fn "BY_SANDBOX_CHILD"))
   :profile-file (or (:sandbox-profile opts) (env-fn "BY_SANDBOX_PROFILE"))
   :network? (not (or (:sandbox-no-network opts) (= "1" (env-fn "BY_SANDBOX_NO_NETWORK"))))
   :extra-writes (sandbox/parse-allow-writes (or (:sandbox-allow-write opts) (env-fn "BY_SANDBOX_ALLOW_WRITE") [])
                                             working-dir)
   :home (System/getenv "HOME")
   :cwd working-dir
   :project-dir working-dir
   :tmpdir (or (System/getenv "TMPDIR") (System/getProperty "java.io.tmpdir"))})

(defn- launch-sandbox!
  "Relaunch this command under sandbox-exec and exit with the child's status.
  Returns false when the run should carry on unsandboxed."
  [opts env-fn args]
  (let [{:keys [ok? reason]} (sandbox/available?)]
    (cond
      (not ok?) (do (err-println (str "⚠  " reason " Running unsandboxed.")) false)
      :else
      (if-let [self (sandbox/self-argv env-fn (update/executable-path (persist/own-pid) update/shell))]
        (let [child (vec (concat self (remove #{"--sandbox"} args)))]
          ;; on stderr: stdout is the command's own, --json's a map (byj-zgjx.3)
          (err-println (sandbox/banner opts))
          (System/exit (sandbox/relaunch! opts child)))
        (do (err-println (str "⚠  could not resolve how to relaunch: set BY_SANDBOX_SELF to the command, "
                              "e.g. BY_SANDBOX_SELF=target/byj. Running unsandboxed."))
            false)))))

(defn- unsandboxed-words
  "What to say of sandbox flags that would be dropped (byj-1v78.58):
  `{:refuse msg}` for a command that never reaches the relaunch, `{:warn msg}`
  for its BY_SANDBOX or for a flag that does nothing without `--sandbox`, nil
  where there is nothing to say."
  [{:keys [command] :as opts} env-fn]
  (when-not (= "1" (env-fn "BY_SANDBOX_CHILD"))
    (let [reaches? (or (and (#{:run :ask} command) (not (:attach opts)))
                       (= :programs command)
                       (and (= :loops command) (loop-author-subs (first (:questions opts)))))
          env? (= "1" (env-fn "BY_SANDBOX"))
          extra (some (fn [[k flag]] (when (k opts) flag))
                      [[:sandbox-no-network "--sandbox-no-network"] [:sandbox-profile "--sandbox-profile"]
                       [:sandbox-allow-write "--sandbox-allow-write"]])
          flag (if (:sandbox opts) "--sandbox" extra)]
      (cond
        (and reaches? extra (not (:sandbox opts)) (not env?))
        {:warn (str extra " does nothing without --sandbox")}
        reaches? nil
        flag {:refuse (str "byj " (name command) (when (:attach opts) " --attach") " does not take " flag)}
        env? {:warn (str "BY_SANDBOX does not apply to byj " (name command))}))))

(declare update-command*)

(defn- install-notes
  "The other copies of byj on PATH, shadowed or shadowing this one
  (byj-gly.181.13): `update/install-lines`, with what each says its
  version is."
  []
  (let [checkout (version/source-root)]
    (update/install-lines
     {:running (when-not checkout (update/real-path (update/executable-path (persist/own-pid) update/shell)))
      :path-env (System/getenv "PATH")
      :version-of (fn [cmd p]
                    (some-> (init/version-of p (if (= "byj" cmd) ["--version"] ["version"]))
                            (cond->> (= "byj" cmd) (str "v"))))})))

(defn- update-command
  "`byj update` (RFC-029, byj-gly.181.3): `update-command*`, then, when it
  went well, the other copies of byj on PATH that it did not touch
  (byj-gly.181.13). Returns the exit code."
  [opts config]
  (let [code (update-command* opts config)]
    (when (zero? code)
      (doseq [{:keys [text]} (filter :note? (install-notes))]
        (println (str "note " (subs text 2)))))
    code))

(defn- update-command*
  "`byj update` (RFC-029, byj-gly.181.3): check for, install, or roll back a
  release of byj, by the installer that put it there: a Homebrew install
  through brew (byj-gly.181.12), a binary by its own swap, a checkout by
  git. A program built on byj — the share sidecar among them — updates
  itself (byj-ahf.7). Returns the exit code."
  [{:keys [check rollback yes]} config]
  (let [repo (:update-source config)
        current (version/version)
        checkout (version/source-root)
        sh update/shell
        exe (when-not checkout (update/executable-path (persist/own-pid) sh))
        origin (when-not checkout (update/install-origin exe))
        brew? (= :homebrew (:origin origin))
        confirm (fn [question]
                  (print (str question " [y/N] "))
                  (flush)
                  (or yes (boolean (#{"y" "yes"} (some-> (read-line) str/trim str/lower-case)))))]
    (cond
      (and (not checkout) (nil? exe))
      (do (err-println "update: cannot tell which file this byj runs from") 1)
      rollback
      (cond
        checkout (do (err-println "update --rollback swaps a binary with the one it replaced; a checkout goes back with git checkout") 2)
        ;; brew keeps no previous keg to switch back to (decided 2026-10-14)
        brew? (do (err-println "update --rollback: a Homebrew install has no previous version to go back to") 2)
        :else
        (let [{:keys [error]} (update/rollback! exe)]
          (if error
            (do (err-println (str "update: " error)) 1)
            (do (println (str "rolled back: " exe " is the binary it replaced; --version says which"))
                0))))
      :else
      (let [tok (update/token (into {} (System/getenv)) sh)
            rel (update/latest-release repo tok http/get)]
        (cond
          (:error rel) (do (err-println (str "update: " (:error rel))) 1)
          brew?
          (let [bp (update/brew-plan repo origin)
                stale? (update/newer? (:version rel) current)
                cmds (mapv #(str/join " " %) (update/brew-commands bp))]
            (cond
              (not stale?)
              (do (println (str "byj " current " is up to date (latest release: " (:version rel) "), installed by Homebrew")) 0)
              check
              (do (println (str "latest release: " (:version rel) " — " (:url rel) " (this byj is " current ")"))
                  (println (str "byj update installs it, through " (str/join " && " (rest cmds))))
                  0)
              :else
              (do (println (str "byj " current " was installed by Homebrew; to " (:version rel) " by:"))
                  (doseq [c cmds] (println (str "  " c)))
                  (if-not (confirm "go ahead?")
                    (do (println "not updated") 1)
                    (let [{:keys [error out]} (update/update-homebrew! bp sh)]
                      (doseq [o out :when (not (str/blank? o))] (print o) (flush))
                      (if error
                        (do (err-println (str "update: " error)) 1)
                        (do (println "updated by Homebrew; `byj --version` says what is installed") 0)))))))
          :else
          (let [rows (update/plan {:release rel :current current :checkout checkout :exe exe})
                lines (update/plan-lines rows)]
            (cond
              (update/nothing-to-do? rows)
              (do (println (str "byj " current " is up to date (latest release: " (:version rel) ")"))
                  0)
              check
              (do (println (str "latest release: " (:version rel) " — " (:url rel)))
                  (doseq [l lines] (println l))
                  (println "byj update does it")
                  0)
              :else
              (do (println (str "byj update to " (:version rel) ":"))
                  (doseq [l lines] (println l))
                  (if-not (confirm "go ahead?")
                    (do (println "not updated") 1)
                    (let [r (if checkout
                              (update/update-checkout! checkout (:tag rel) sh)
                              (let [p (update/platform (:out (sh "uname" "-s")) (:out (sh "uname" "-m")))
                                    assets (for [{:keys [component action]} rows :when (= :replace action)]
                                             (let [a (update/asset-name component (:version rel) p)]
                                               (str a (when-let [n (get-in rel [:sizes a])] (format " (%.1f MB)" (/ n 1e6))))))]
                                ;; tens of megabytes, and a minute or more: say so first
                                (println (str "downloading " (str/join " and " assets) " from " repo " …"))
                                (update/update-pair! {:repo repo :tok tok :get http/get :sh sh} rel p rows)))]
                      (cond
                        (:error r) (do (err-println (str "update: " (:error r))) 1)
                        checkout (do (println (str checkout " is at " (:checked-out r) ", detached at the tag (`git switch -` goes back); "
                                                   "run `jolt build:byj` to rebuild the binary"))
                                     0)
                        :else (do (doseq [{:keys [asset installed]} (:installed r)]
                                    (println (str "installed " asset " at " installed " (sha256 checked)")))
                                  ;; the release installed may predate `update --rollback` (v0.2.0
                                  ;; does), so the plain way back is said too (byj-gly.181.3)
                                  (println (str "to go back: byj update --rollback"
                                                (when-let [{:keys [installed previous]} (first (:installed r))]
                                                  (when previous (str ", or mv -f " previous " " installed)))))
                                  0))))))))))))

(defn- init-command
  "`byj init [DIR] [--check | --install] [--prefix P] [--no-guide]` (RFC-040,
  byj-gly.309.6): prepare DIR (made when absent; the project when not given)
  for brainyard without a model — the starting files, beads by bd, the
  starter issues when this run brought beads in (unless `--no-guide`), the
  check, and what to do next (byj-gly.337.4) — or, with `--check`, only
  report, and what to do next. `--install` is the person's yes, given in
  advance, to install every missing tool a package manager can; the AGENTS.md
  draft needs a model, so it is `/init` in a session. The exit code: 1 when a
  required tool is missing, else 0."
  [{:keys [check install prefix no-guide questions]} config]
  (let [at (io/file (or (first questions) (:project-dir config) "."))
        ;; --check only reports: it made DIR (byj-1v78.22)
        _ (when (and check (not (.isDirectory at)))
            (err-println (str "init: no such directory: " at))
            (*exit* 2))
        dir (.getCanonicalPath (doto at .mkdirs))
        before (init/check config {:dir dir})]
    (if check
      (println (str (:text before) "\n\n" (:text (init/next-step config {:dir dir}))))
      (let [wrote (init/scaffold config {:dir dir})
            beads (init/beads config {:dir dir :prefix prefix})
            ;; as /init's plan decides it: on the run that brings beads in
            onboarded (when (and (not no-guide) (not (:beads? (:project before))))
                        (init/onboard config {:dir dir}))
            installed (when install
                        (init/install config {:permission-fn (constantly {:allowed true})}
                                      {:tools (map :name (remove :available? (:tools before)))}))
            after (init/check config {:dir dir})]
        (println (str/join "\n\n" (remove str/blank? [(:text wrote) (:text beads) (:text onboarded) (:text installed) (:text after)
                                                        (:text (init/next-step config {:dir dir}))
                                                        ;; only with code to draft from: an empty one waits (byj-gly.315.10)
                                                        (when (and (seq (get-in after [:project :build-files]))
                                                                   (= :placeholder (get-in after [:project :project-section])))
                                                          "To draft this project's section of AGENTS.md from the repository, run /init in a session here.")])))))
    (if (seq (:missing-required (init/check config {:dir dir}))) 1 0)))

(defn- web-command
  "`byj run --web` (and `--web-tmux`): this session shared in the browser
  through ttyd (brainyard's `--web`, byj-gly.22). The child is this program,
  run again with the same arguments but the `--web*` flags."
  [opts args]
  (let [env #(System/getenv %)
        path (env "PATH")
        o (web-share/options opts env)
        cred (web-share/resolve-credential o)
        exe (update/executable-path (persist/own-pid) (fn [& cmd] (apply fx/sh {:out :string :err :string} cmd)))
        ;; this program again: `run` and what it was given, but the --web flags
        child (vec (concat (:argv (web-share/self-argv env exe)) ["run"]
                           (web-share/strip-flags (if (= "run" (first args)) (rest args) args))))
        ttyd-opts {:bind (:bind o) :port (:port o) :credential (:credential cred) :writable? (:writable? o)
                   :max-clients (:max-clients o) :once? (:once? o)}]
    (cond
      (not (init/on-path "ttyd" path))
      (do (err-println (str "ttyd is not on PATH; install it: " (web-share/ttyd-hint))) 1)

      (and (:tmux? o) (not (init/on-path "tmux" path)))
      (do (err-println "tmux is not on PATH (needed for --web-tmux): brew install tmux · sudo apt-get install -y tmux") 1)

      (:tmux? o)
      (let [r (web-share/serve-tmux! {:child-argv child} ttyd-opts
                                     (fn [attach log] (str (web-share/banner (assoc o :tmux? true) cred {:attach attach})
                                                           "\n   ttyd's log: " log)))]
        (if (:error r) (do (err-println (:error r)) 1) 0))

      :else
      (do (println (web-share/banner o cred))
          (flush)
          (web-share/serve! (web-share/build-ttyd-argv (assoc ttyd-opts :child-argv child)))))))

(defn config-choices
  "What a client's pickers offer beside the settings (byj-d9q): every
  provider with its default model, the models `/model` lists, each with the
  effort levels it takes (byj-zpx9), and the permission modes."
  []
  {:providers (vec (for [[id p] (sort-by key llm/providers)]
                     ;; the effort levels it takes, lowest first; none: [] (byj-zpx9)
                     {:id (name id) :defaultModel (:model p)
                      :efforts (mapv name (get llm/provider-efforts id []))}))
   :models (vec (for [{:keys [provider model description light?]} @llm/curated-models]
                  {:provider (name provider) :model model :description description :light (boolean light?)
                   :efforts (mapv name (llm/model-efforts provider model))}))
   :permissionModes permission/modes})

(defn- config-command
  "`byj config [--json]`, `byj config set KEY VALUE [--scope project|local|user]`
  and `byj config unset KEY [--scope …]` (byj-d9q): the settings as data, for
  a client's settings page, and a key written through `configbox/set-key!`
  with every check a session's /config makes — writable (never a permission
  key), schema, secret scan, snapshot, re-read — so a client never writes
  config.edn itself. VALUE is JSON, coerced by the key's type
  (`configbox/json-input`). Without --json, as --print-config."
  [{:keys [questions json scope]} loaded]
  (let [[sub k-text v-text & more] questions
        out (fn [x] (println (json/write-str x)))
        fail (fn [msg] (if json (out {:error msg}) (err-println (str "config: " msg))) 1)
        scope (some-> scope keyword)]
    (cond
      (and scope (not (#{:project :user :local} scope)))
      (fail (str "--scope is project, local or user, not " (name scope)))

      (nil? sub)
      (if json
        (do (out (merge (configbox/report loaded) {:choices (config-choices)})) 0)
        (let [{:keys [problems files]} loaded]
          (doseq [p problems] (err-println (str "config: " p)))
          (println (str "files: " (if (seq files) (str/join ", " files) "(none)")))
          (doseq [{:keys [key value source]} (config/describe loaded)]
            (println (format "%-30s %-8s %s" key (name source) (pr-str value))))
          0))

      (not (#{"set" "unset"} sub))
      (fail (str "no such config command: " sub " — byj config [set KEY VALUE | unset KEY]"))

      (or (str/blank? (str k-text)) (and (= "set" sub) (nil? v-text)) (seq more))
      (fail (if (= "set" sub) "usage: byj config set KEY VALUE [--scope project|local|user]" "usage: byj config unset KEY [--scope project|local|user]"))

      :else
      (let [k (keyword (str/replace (str k-text) #"^:" ""))
            unset? (= "unset" sub)
            r (configbox/set-key! (:config loaded) scope k (when-not unset? (configbox/json-input k v-text))
                                  {:reason (str "byj config " sub " " (name k)) :unset? unset?})]
        (if (:ok? r)
          (do (if json
                (out {:ok true :key (name k) :value (configbox/json-value (:now r)) :was (configbox/json-value (:was r))
                      :unset (boolean unset?) :scope (some-> (:scope r) name) :file (:path r) :snapshot (:snapshot r)})
                (println (str (configbox/written-line r) " in " (:path r))))
              0)
          (if json
            (do (out (cond-> {:error (:error r) :stage (some-> (:stage r) name)}
                       (:reverted? r) (assoc :reverted true)))
                1)
            (fail (:error r))))))))

(defn- env-command
  "`byj env [--session ID] [--json]`, `byj env set NAME [--secret] [--scope
  user|project|session] [--session ID] [--json]` with the value on stdin, and
  `byj env unset NAME [--secret] [--scope …]` (byj-o2mg, RFC-013 \"The
  environment\"): a session's environment as data — each key, its kind (a
  `.env`'s or a `.secrets.env`'s), its layer, its value masked and the MCP
  servers that need it — and one key written in the person's, the project's
  (in its home; a worktree's, its main checkout's) or a session's file, made
  its owner's alone, so a client never writes the files itself nor puts a
  value on a command line."
  [{:keys [questions json scope secret session]} config]
  (let [[sub k & more] questions
        out (fn [x] (println (json/write-str x)))
        fail (fn [msg] (if json (out {:error msg}) (err-println (str "env: " msg))) 1)
        dir (persist/project-of config)
        scope (or scope (if session "session" "project"))
        sid-ok? (fn [id] (re-matches #"\d{13}-[0-9a-f]{8}" (str id)))
        nm #(if % env-files/secrets-name env-files/env-name)
        target (fn [secret]
                 (case scope
                   "user" (env-files/user-file (nm secret))
                   "project" (env-files/project-target dir (nm secret))
                   "session" (let [f (persist/session-env-file config session)]
                               (if secret (env-files/secrets-beside f) f))))
        pair (fn [f] {:env (some-> f str) :secrets (some-> f env-files/secrets-beside str)})]
    (cond
      (not (#{"user" "project" "session"} scope))
      (fail (str "--scope is user, project or session, not " scope))

      (and (or session (= "session" scope)) (not (sid-ok? session)))
      (fail (str "--session takes a session id, <millis>-<8 hex>: " (or session "none given")))

      (nil? sub)
      (let [chain (when session (persist/session-env-chain config session))
            snap (env-files/snapshot dir chain)
            needed (reduce (fn [m [server spec]]
                             (reduce #(update %1 %2 (fnil conj []) (name server)) m (mcp/vars-of spec)))
                           {} (:mcp-servers config))
            ks (mapv #(cond-> % (needed (:name %)) (assoc :neededBy (needed (:name %))))
                     (env-files/describe dir chain env-files/mask))]
        (if json
          (out {:projectDir dir
                :files (cond-> {:user (pair (env-files/user-file))
                                :project (pair (env-files/project-target dir))}
                         (some-> (env-files/tree-file dir) .isFile) (assoc :tree {:env (str (env-files/tree-file dir))})
                         session (assoc :session (pair (persist/session-env-file config session))))
                :keys ks
                :problems (:problems snap)})
          (do (doseq [{:keys [name kind layer value overridden refused neededBy]} ks]
                (println (format "%-32s %-6s %-8s %s%s%s" name (or kind "") layer (or value "")
                                 (cond overridden "  (the process's own wins)" refused "  (refused: a session's file may not set it)" :else "")
                                 (if neededBy (str "  ← " (str/join ", " neededBy)) ""))))
              (doseq [{:keys [file message]} (:problems snap)] (err-println (str "env: " file ": " message)))))
        0)

      (not (#{"set" "unset"} sub))
      (fail (str "no such env command: " sub " — byj env [set NAME | unset NAME]"))

      (or (str/blank? (str k)) (seq more))
      (fail (str "usage: byj env " sub " NAME [--secret] [--scope user|project|session] [--session ID]"
                 (when (= "set" sub) " < VALUE")))

      (and (= "session" scope) (contains? (env-files/guarded) k))
      (fail (str "a session's file cannot set " k ": permission settings come from the process, the project or ~/.brainyard"))

      (nil? (target secret))
      (fail "this project has no folder in the home to keep it in")

      ;; it would say unset and leave the key in the other file (byj-1v78.19)
      (and (= "unset" sub)
           (not (env-files/sets? (target secret) k))
           (env-files/sets? (target (not secret)) k))
      (fail (str k (if secret
                     " is no secret: leave --secret out to unset it"
                     " is in the secrets file: add --secret to unset it")))

      :else
      (let [v (when (= "set" sub)
                (-> (slurp *in*) (str/replace #"\r?\n$" "")))
            f (target secret)]
        (cond
          (and (= "set" sub) (str/blank? v)) (fail "no value on stdin: give one, or unset the key")
          :else
          (try (env-files/set-value! f k v)
               ;; a project's file is in its folder of the home, which holds
               ;; its record: one written unlisted when there was none, so the
               ;; folder is listed, moved and pruned as any other (RFC-016)
               (when (= "project" scope)
                 (projects/ensure-record! (projects/projects-root)
                                          (or (projects/main-checkout dir) dir)))
               (if json
                 (out {:ok true :name k :kind (if secret "secret" "env") :scope scope :file (str f) :unset (= "unset" sub)})
                 (println (str k (if (= "set" sub) " set in " " unset in ") f)))
               0
               (catch Throwable e (fail (ex-message e)))))))))

(defn- schedule-command
  "`byj schedule [list] [--session ID] [--json]`; `byj schedule add|watch
  --session ID [--json]`, the job as JSON on stdin; and `byj schedule
  remove|enable|disable|run-now JOB [--json]` (byj-6psj.2, RFC-019 \"Prompts
  set to a time\"): the project's prompts set to a time and its watches as
  data, and one made or changed, for a program — a client's assistants and
  their routines — that never writes the store itself. A job is a turn of the
  session it names (`schedule/ready-turn!`), so add and watch take one of the
  project's sessions. One added here is the person's, and lives until it is
  removed unless `expires` (or a watch's `for`) says otherwise: the model's
  own, through schedule$add and schedule$watch, still lives seven days and a
  day."
  [{:keys [questions json session]} config]
  (let [[sub id & more] questions
        sub (or sub "list")
        out (fn [x] (println (json/write-str x)))
        fail (fn [msg] (if json (out {:error msg}) (err-println (str "schedule: " msg))) 1)
        project (or (:project-dir config) (:working-dir config) ".")
        sid-ok? (fn [x] (re-matches #"\d{13}-[0-9a-f]{8}" (str x)))
        ours? (fn [x] (.isDirectory ^java.io.File (persist/session-dir config x)))
        job-in (fn [] (try (let [v (json/read-str (slurp *in*))] (when (map? v) v)) (catch Throwable _ nil)))
        said (fn [r answer line] (if (:error r) (fail (:error r)) (do (if json (out answer) (println line)) 0)))
        ;; a store that cannot be written, or that another process holds, is an answer (byj-r0ke)
        attempt (fn [f & args] (try (apply f args) (catch Throwable e {:error (or (ex-message e) (str e))})))]
    (cond
      (and session (not (sid-ok? session)))
      (fail (str "--session takes a session id, <millis>-<8 hex>: " session))

      (= "list" sub)
      (let [rows (mapv schedule/row (filter #(or (nil? session) (= session (:session %))) (schedule/specs project)))]
        (if json (out {:schedules rows}) (println (schedule/listing project session)))
        0)

      (#{"add" "watch"} sub)
      (let [{:keys [prompt cron in at title expires cmd path every once note re cmp value report
                    max-runs-per-day max-usd-per-day] w :when :as job} (when-not id (job-in))
            ;; what its turn's answer becomes, and its day's caps (byj-6psj.5, .6)
            limits {:report report :max-runs-per-day max-runs-per-day :max-usd-per-day max-usd-per-day}]
        (cond
          (some? id) (fail (str "byj schedule " sub " takes the job as JSON on stdin, not words"))
          (nil? session) (fail (str "byj schedule " sub " needs --session ID: the session whose turn it is"))
          (not (ours? session)) (fail (str "no session " session " in " project))
          (nil? job) (fail "no job on stdin: a JSON object")
          (= "add" sub)
          (let [r (attempt schedule/add! project (merge {:prompt prompt :cron cron :in in :at at :title title :session session
                                                 :expires? (true? expires)}
                                                limits))]
            (said r (schedule/row r) (str "scheduled " (:id r))))
          :else
          (let [r (attempt schedule/add-watch! project (merge {:cmd cmd :path path :every every :cron cron :title title :note note
                                                       :once once :for (:for job) :session session :expires? (true? expires)
                                                       :when (cond-> {:op (keyword (or w "changed"))}
                                                               re (assoc :re re)
                                                               cmp (assoc :cmp (keyword cmp))
                                                               (some? value) (assoc :value (str value)))}
                                                      limits))]
            (said r (schedule/row r) (str "watching " (:id r))))))

      (#{"remove" "enable" "disable" "run-now"} sub)
      (cond
        (or (str/blank? (str id)) (seq more)) (fail (str "usage: byj schedule " sub " JOB [--json]"))
        (or (not (schedule/valid-id? id)) (nil? (schedule/read-spec project id))) (fail (str "no schedule '" id "'"))
        :else
        (case sub
          "remove" (said (attempt schedule/remove! project id) {:removed id} (str "removed " id))
          "enable" (said (attempt schedule/set-enabled! project id true) {:id id :enabled true} (str id " on"))
          "disable" (said (attempt schedule/set-enabled! project id false) {:id id :enabled false} (str id " off"))
          "run-now" (said (attempt schedule/run-now! project id) {:id id :queued true} (str id " runs at its session's next idle moment"))))

      :else (fail (str "no such schedule command: " sub " — list, add, watch, remove, enable, disable, run-now")))))

(defn- mcp-command
  "`byj mcp catalog [WORDS…] [--registry] [--json]` and `byj mcp tools NAME
  [--session ID] [--json]` (byj-59pf, RFC-024): the servers `/mcp find`
  offers — the catalogue, and with `--registry` the MCP Registry's hits for
  WORDS, third-party code — each saying whether the project configures it and
  what it needs that is not set; and one configured server started once with
  the folder's (and a session's) environment, its tools listed and it stopped
  again: a program's check of a connector, which signs a hosted one in."
  [{:keys [questions json registry session scope]} config]
  (let [[sub & words] questions
        out (fn [x] (println (json/write-str x)))
        fail (fn [msg & [more]] (if json (out (merge {:error msg} more)) (err-println (str "mcp: " msg))) 1)
        dir (persist/project-of config)
        chain (when session (persist/session-env-chain config session))
        env (launch/env-fn dir chain)
        configured (into (sorted-map) (for [[k spec] (:mcp-servers config)] [(name k) spec]))
        row (fn [e source]
              (cond-> (merge (select-keys e [:name :description :tags :command :args :env :headers :needs
                                             :timeout-ms :connect-timeout-ms :sign-in-tool :registry-name :version :kind :unsupported])
                             {:source source
                              :configured (contains? configured (str (:name e)))
                              :missing (if (:unsupported e) [] (mcp/missing e env))})
                (:env e) (update :env #(into {} (for [[k v] %] [(name k) v])))))]
    (cond
      (and session (not (re-matches #"\d{13}-[0-9a-f]{8}" (str session))))
      (fail (str "--session takes a session id, <millis>-<8 hex>: " session))

      (= "catalog" sub)
      (let [hit? (fn [e] (let [hay (str/lower-case (str (:name e) " " (:registry-name e) " " (:description e) " " (str/join " " (:tags e))))]
                           (every? #(str/includes? hay (str/lower-case %)) words)))
            local (mapv #(row % "catalog") (filter hit? (mcp/catalog dir)))
            reg (when (and registry (seq words) (:mcp-registry? config true))
                  (let [r (mcp-registry/search (:mcp-registry-url config) (apply max-key count words) 50)]
                    (cond-> r (:entries r) (update :entries #(mapv (fn [e] (row e "registry")) (take 20 (filter hit? %)))))))]
        (if json
          (out (cond-> {:entries (into local (:entries reg))}
                 (:error reg) (assoc :registryError (:error reg))))
          (do (doseq [{:keys [name description source configured missing unsupported]} (into local (:entries reg))]
                (println (format "%-24s %-8s %s%s" name source (first (str/split-lines (str description)))
                                 (cond unsupported (str "  (cannot start here: " unsupported ")")
                                       configured "  (added)"
                                       (seq missing) (str "  (needs " (str/join ", " missing) ")")
                                       :else ""))))
              (when (and (empty? local) (empty? (:entries reg)))
                (println (str "no server matches " (str/join " " words)
                              (when-not registry " in the catalog — --registry looks in the MCP registry too"))))
              (when (:error reg) (err-println (str "mcp: the MCP registry: " (:error reg))))))
        0)

      (= "tools" sub)
      (let [[server & more] words
            spec (get configured (str server))]
        (cond
          (or (str/blank? (str server)) (seq more)) (fail "usage: byj mcp tools NAME [--session ID] [--json]")
          (nil? spec) (fail (str "no server " server " in this project's :mcp-servers"))
          (seq (mcp/missing spec env)) (fail (str server " needs " (str/join ", " (mcp/missing spec env)) ", which is not set")
                                             {:missing (mcp/missing spec env)})
          :else
          (let [lines (atom [])
                c (mcp/connect! (str server) (update (mcp/resolve-spec spec env) :connect-timeout-ms #(or % 120000))
                                {:on-stderr #(swap! lines conj %) :base-env (env-files/process-env env)})
                stderr #(vec (take-last 20 @lines))]
            (if (:error c)
              (fail (:error c) {:stderr (stderr)})
              ;; a server that signs in through a tool of its own, not at its
              ;; start (`:sign-in-tool`): called once its tools are listed, so
              ;; the check is the sign-in, the browser's wait its own (byj-2ztz)
              (let [sign-in (some-> (:sign-in-tool spec) str not-empty)
                    r (try (let [r (mcp/list-tools c)]
                             (cond-> r
                               (and sign-in (not (:error r)))
                               (assoc :sign-in (if (some #(= sign-in (:name %)) (:tools r))
                                                 (mcp/call-tool c sign-in {})
                                                 {:error-message (str server " offers no tool " sign-in)}))))
                           (finally (mcp/disconnect! c)))]
                (if (:error r)
                  (fail (str server ": " (:error r)) {:stderr (stderr)})
                  (let [tools (vec (for [t (:tools r)]
                                     (cond-> {:name (:name t) :description (first (str/split-lines (str (:description t))))}
                                       (get-in t [:annotations :readOnlyHint]) (assoc :readOnly true))))
                        signed (when-let [s (:sign-in r)]
                                 (if (:error-message s)
                                   {:ok false :error (str (:error-message s))}
                                   {:ok true :text (str (:result s))}))]
                    (if json
                      (out (cond-> {:server (str server) :serverInfo (:server-info c) :tools tools}
                             signed (assoc :signIn signed)))
                      (do (doseq [{:keys [name description]} tools] (println (format "%-32s %s" name description)))
                          (when signed
                            (println (str "sign-in (" sign-in "): " (if (:ok signed) (:text signed) (str "failed: " (:error signed))))))))
                    0)))))))

      ;; one server written into, or taken out of, one scope's :mcp-servers,
      ;; the others there kept: a program's connector (byj-1yz3)
      (#{"set" "remove"} sub)
      (let [[server & more] words
            scope (keyword (or scope "project"))]
        (cond
          (or (not (re-matches #"[A-Za-z][A-Za-z0-9_-]{0,39}" (str server))) (seq more))
          (fail (str "usage: byj mcp " sub " NAME [--scope project|local|user]" (when (= "set" sub) " < SPEC.json")))
          (not (#{:project :local :user} scope)) (fail (str "--scope is project, local or user, not " (name scope)))
          ;; it said removed of a name the file never had (byj-1v78.21)
          (and (= "remove" sub)
               (not-any? #(= (str server) (name %))
                         (keys (get-in (configbox/read-scope config scope) [:agent :config :mcp-servers]))))
          (fail (str "no server " server " in the " (name scope) " config"))
          :else
          (let [spec (when (= "set" sub)
                       (try (let [v (json/read-str (slurp *in*))] (when (map? v) v)) (catch Throwable _ nil)))]
            (if (and (= "set" sub) (or (nil? spec) (str/blank? (str (:command spec)))))
              (fail "the spec on stdin is a JSON object with a command")
              (let [servers (into {} (for [[k v] (get-in (configbox/read-scope config scope) [:agent :config :mcp-servers])] [(name k) v]))
                    servers (if spec
                              (assoc servers (str server) (cond-> spec
                                                            (map? (:env spec)) (update :env #(into {} (for [[k v] %] [(name k) v])))
                                                            (map? (:headers spec)) (update :headers #(into {} (for [[k v] %] [(name k) v])))))
                              (dissoc servers (str server)))
                    r (configbox/set-key! config scope :mcp-servers servers
                                          {:reason (str "byj mcp " sub " " server)})]
                (if (:ok? r)
                  (do (if json
                        (out {:ok true :server (str server) :scope (name scope) :file (:path r) :removed (= "remove" sub)})
                        (println (str server (if spec " set in " " removed from ") (:path r))))
                      0)
                  (fail (str (:error r)))))))))

      :else (fail "usage: byj mcp catalog|tools|set|remove — byj mcp -h"))))

(defn- deps-command
  "`byj deps [--json]` and `byj deps write [--local] [--json]` (byj-9dv,
  RFC-075): the project's dependencies — `.brainyard/deps.edn` and
  `deps-local.edn` — as data and checked, for a client's dependencies tab,
  and either file written whole from JSON on stdin through `deps/write!`'s
  checks, so a client never writes the EDN itself."
  [{:keys [questions json local]} dir]
  (let [[sub & more] questions
        out (fn [x] (println (json/write-str x)))]
    (cond
      (nil? sub)
      (let [r (deps/report dir)]
        (if json
          (out r)
          (do (println (str "spec:  " (get-in r [:files :spec :path]) (when-not (get-in r [:files :spec :exists]) " (none)")))
              (println (str "local: " (get-in r [:files :local :path]) (when-not (get-in r [:files :local :exists]) " (none)")))
              (doseq [{:keys [id dir head]} (:projects r)]
                (println (format "project %-20s %s" id (if dir (str dir (when head (str " @ " head))) "not on this machine"))))
              (doseq [{:keys [id sessions]} (:roles r)]
                (println (format "role    %-20s %s" id (if (seq sessions) (str/join ", " (map :id sessions)) "no session bound"))))
              (doseq [{:keys [from to ready handed]} (:handoffs r)]
                (println (format "handoff %-20s %s" (str from " → " to) (cond handed "handed" ready "ready" :else "waiting"))))
              (doseq [{:keys [file key message]} (:problems r)]
                (err-println (str "deps: " file (when key (str " " key)) ": " message)))
              (doseq [{:keys [level kind message]} (:checks r)]
                (println (format "%-5s %-16s %s" level kind message)))))
        0)

      (and (= "write" sub) (empty? more))
      (let [text (slurp *in*)
            parsed (try {:ok (json/read-str text)} (catch Throwable e {:error (ex-message e)}))
            r (if (:error parsed)
                {:error (str "the new file is not JSON: " (:error parsed)) :stage :input}
                (deps/write! dir (if local :local :spec) (:ok parsed)))]
        (cond
          json (out (cond-> r (:stage r) (update :stage name)))
          (:ok r) (do (println (str "wrote " (:file r) (when (:snapshot r) (str "; the old one kept as " (:snapshot r)))))
                      (doseq [w (:warnings r)] (err-println (str "deps: warning: " w))))
          :else (err-println (str "deps: " (:error r))))
        (if (:ok r) 0 1))

      :else
      (do (err-println "usage: byj deps [--json] | byj deps write [--local] [--json] < NEW.json") 2))))

(defn- workflow-command
  "`byj workflow runs [N] [--json]`, `byj workflow verdict N
  pass|changes|fail [NOTE…]`, `byj workflow stop N [WHY…]` and `byj workflow
  remove N` (byj-edw.4, byj-cm4.4, byj-frz, RFC-076): the runs /workflow keeps — `~/.brainyard/projects/<slug>/workflow-runs/`
  — as data for a client, the person's word on one kept with it, and a
  running one stopped from outside its session."
  [{:keys [questions json]} dir]
  (let [[sub & more] questions
        out (fn [x] (println (json/write-str x)))
        n (some-> (first more) str/trim (str/replace #"^#" "") parse-long)]
    (cond
      (and (= "runs" sub) (or (empty? more) (and n (= 1 (count more)))))
      (do (if json
            (out (workflow/runs-report dir n))
            (println (:text (if n
                              (if-let [r (workflow/read-run dir n)]
                                {:text (with-out-str (pp/pprint r))}
                                {:text (str "No run " n ".")})
                              (workflow/list-runs {:project-dir dir} {:limit 50})))))
          (if (and n (nil? (workflow/read-run dir n))) 1 0))

      (and (= "verdict" sub) n (second more))
      (let [{:keys [text]} (workflow/record-verdict {:project-dir dir}
                                                    {:run n :verdict (second more)
                                                     :note (not-empty (str/join " " (drop 2 more)))})
            ok? (str/starts-with? text "Kept")]
        (if json (out (if ok? {:ok true :run n} {:error text})) (println text))
        (if ok? 0 1))

      (and (= "stop" sub) n)
      (let [{:keys [ok text]} (workflow/stop-run {:project-dir dir}
                                                 {:run n :why (not-empty (str/join " " (rest more)))})]
        (if json (out (if ok {:ok true :run n} {:error text})) (println text))
        (if ok 0 1))

      (and (= "remove" sub) n (= 1 (count more)))
      (let [{:keys [ok text]} (workflow/remove-run {:project-dir dir} {:run n})]
        (if json (out (if ok {:ok true :run n} {:error text})) (println text))
        (if ok 0 1))

      :else
      (do (err-println "usage: byj workflow runs [N] [--json] | byj workflow verdict N pass|changes|fail [NOTE] | byj workflow stop N [WHY] | byj workflow remove N") 2))))

(defn- profile-command
  "`byj profile [--json]` and `byj profile write [--json]` (byj-ph3,
  RFC-073): the project's profile as data — resolved, with its problems and
  whether AGENTS.md shows it — and one written whole from JSON on stdin
  through the profile's schema (`init/profile-write`), so a client (the
  workbench's onboarding) never writes the EDN or AGENTS.md's block itself.
  Asks nothing: the person runs it, and the gate asks them about an agent's
  line that runs it, as about any that changes the profile."
  [{:keys [questions json]} dir]
  (let [[sub & more] questions
        out (fn [x] (println (json/write-str x)))]
    (cond
      (nil? sub)
      (let [p (profile/read-profile dir)
            agents (io/file (str dir) "AGENTS.md")
            r {:file (.getPath (profile/profile-file dir))
               :exists (some? p)
               :profile (some-> p (dissoc :file :problems))
               :problems (vec (:problems p))
               :block (some-> (profile/block-state p (when (.isFile agents) (slurp agents))) name)}]
        (if json
          ;; keywords as written, :issue/create as "issue/create" (data.json keeps the name alone)
          (out (walk/postwalk #(if (keyword? %) (subs (str %) 1) %) r))
          (println (if p (profile/render p) (str "no profile: " (:file r)))))
        0)

      (and (= "write" sub) (empty? more))
      (let [text (slurp *in*)
            parsed (try {:ok (json/read-str text)} (catch Throwable e {:error (ex-message e)}))
            r (if (:error parsed)
                {:error (str "the profile is not JSON: " (:error parsed)) :stage :input}
                (init/profile-write dir (:ok parsed)))]
        (cond
          json (out (cond-> r (:stage r) (update :stage name)))
          (:ok r) (println (str "wrote " (:file r)))
          :else (err-println (str "profile: " (:error r))))
        (if (:ok r) 0 1))

      :else
      (do (err-println "usage: byj profile [--json] | byj profile write [--json] < NEW.json") 2))))


(defn- shell-line
  "An agent's shell as its reach line says it: what its allow-list leaves,
  and how many of the deny patterns in force it refuses (byj-xk36)."
  [{:keys [any allow programs deny]}]
  (str (if any "any command" (str "only " (str/join ", " (or (not-empty allow) programs))))
       (when (seq deny) (str "; " (count deny) (if (= 1 (count deny)) " pattern" " patterns") " refused"))))
(defn- agent-check
  "`byj agent check [NAME] [-C DIR] [--json] [< SPEC.json]` (byj-cdj9): an
  agent checked — a saved one by NAME, or a spec not yet written, read as JSON
  from stdin — `agent-reach/check`, in the folder `-C` names, with that
  folder's config and MCP servers: its spec, reach and unmatched globs, a
  user tool whose body calls what it cannot reach (`:blocked-calls`), and,
  for a saved agent with its own loop, that loop checked as its turns run it
  (`:loop`, `:status`), and every part of it — its tools, predictors,
  skills, slot attachments, words and cases — read as its turns read them
  (`:part-problems`, `agent-parts`, byj-zk1i.1). Exit 1 when any of them
  finds a problem (byj-payl.4)."
  [{:keys [json questions]} config & [written]]
  (let [[_ nm] questions
        saved (when nm (agents/spec-for config nm nil))
        text (when-not nm (slurp *in*))
        parsed (when text (try {:ok (json/read-str text)} (catch Throwable e {:error (ex-message e)})))
        r (cond (:error saved) {:valid false :errors [(:error saved)] :unmatched [] :blocked-calls []}
                (:agent saved) (agent-parts/check config (:agent saved))
                (:error parsed) {:valid false :errors [(str "the spec is not JSON: " (:error parsed))] :unmatched [] :blocked-calls []}
                (not (map? (:ok parsed))) {:valid false :errors ["the spec is not a JSON object"] :unmatched [] :blocked-calls []}
                :else (agent-reach/check config (agent-reach/spec-of (:ok parsed))))
        ok? (and (:valid r) (empty? (:unmatched r)) (empty? (:blocked-calls r))
                 (empty? (get-in r [:loop :problems])) (empty? (:part-problems r)))]
    (if json
      (println (json/write-str (cond->> r written (merge {:written written}))))
      (do (println (str (or (not-empty (:name r)) "the spec") " — " (if (:valid r) (name (:level r)) "not valid")))
          (doseq [e (:errors r)] (println (str "  error:   " e)))
          (when (and (:exists r) (not nm)) (println (str "  defined: already, in " (:defined-in r))))
          (doseq [u (:unmatched r)] (println (str "  reaches nothing: " u)))
          (doseq [{:keys [tool calls]} (:blocked-calls r)]
            (println (str "  blocked: " tool " calls " (str/join ", " calls) ", which this agent cannot reach")))
          (when-let [sh (:shell r)]
            (println (str "  shell:   " (shell-line sh))))
          (when (seq (:writes r)) (println (str "  writes:  " (str/join ", " (:writes r)))))
          (when (seq (:writes-through r)) (println (str "  writes through: " (str/join ", " (:writes-through r)))))
          (when (seq (:network r)) (println (str "  network: " (str/join ", " (:network r)))))
          (when (seq (:services r)) (println (str "  services: " (str/join ", " (:services r)))))
          (when (:valid r) (println (str "  tools:   " (count (:tool-names r)))))
          (when-let [{:keys [path problems]} (:loop r)]
            (println (str "  loop:    " path (when (empty? problems) (str " — ok, " (get-in r [:status :nodes]) " nodes"))))
            (doseq [{:keys [node problem]} problems]
              (println (str "  loop problem: " node " " problem))))
          (doseq [{:keys [part file problem]} (:part-problems r)]
            (println (str "  " (format "%-11s" (str (name part) ":")) file " " problem)))))
    (if ok? 0 1)))

(defn- agent-add
  "`byj agent add NAME KIND ID [SLOT] [-C DIR] [--json]` (byj-zk1i.2): part
  KIND named ID written into agent NAME from its template
  (`agent-parts/add!`) — a predictor, tool, skill, case, or a slot
  attachment to SLOT of its loop — then the agent checked as `byj agent
  check NAME` checks it. Nothing is written for an agent not saved, a kind
  or id that is not one, a slot its loop has not, or a file already there:
  exit 1."
  [{:keys [questions json] :as opts} config]
  (let [[_ nm kind id slot] questions
        found (agents/spec-for config nm nil)
        r (cond
            (str/blank? (str nm)) {:error "byj agent add NAME KIND ID [SLOT]"}
            (:error found) {:error (:error found)}
            :else (agent-parts/add! config (:agent found) kind id slot))]
    (if-let [e (:error r)]
      (do (if json (println (json/write-str {:error e})) (err-println (str "agent add: " e)))
          1)
      (do (when-not json
            (println (str "wrote " (:kind r) " " (:id r) " into " nm ":"))
            (doseq [f (:files r)] (println (str "  " f)))
            (println))
          (agent-check (assoc opts :questions ["check" (str nm)]) config (when json r))))))

(defn- agent-try
  "`byj agent try NAME TOOL [ARGS-JSON] [--copy PATH]… [--keep] [-C DIR]
  [--json]` (byj-zk1i.4): tool TOOL of agent NAME called once on ARGS-JSON
  (an object, `{}` without), as the agent's turns would call it, in a
  scratch copy of the project holding what --copy names (`agent-parts/
  try-tool!`); what it returned, and where it differs from its
  :output-schema. Exit 1 when it is not there, does not compile, or failed."
  [{:keys [questions json copy keep]} config]
  (let [[_ nm tool args-text] questions
        args (try {:ok (if (str/blank? (str args-text)) {} (json/read-str args-text))}
                  (catch Throwable e {:error (str "ARGS-JSON is not JSON: " (ex-message e))}))
        r (cond
            (or (str/blank? (str nm)) (str/blank? (str tool))) {:error "byj agent try NAME TOOL [ARGS-JSON]"}
            (:error args) {:error (:error args)}
            (not (map? (:ok args))) {:error "ARGS-JSON is an object of the tool's arguments"}
            :else (agent-parts/try-tool! config nm tool (:ok args) {:copy copy :keep? keep}))
        failed? (or (:error r) (tools/failed? (:result r)) (seq (:output-problems r)))]
    (if json
      (println (json/write-str r))
      (if-let [e (:error r)]
        (err-println (str "agent try: " e))
        (do (println (str (:tool r) " returned:"))
            (pp/pprint (:result r))
            (doseq [p (:output-problems r)] (err-println (str "not its :output-schema: " p)))
            (when-let [d (:dir r)] (println (str "the copy: " d))))))
    (if failed? 1 0)))

(defn- agent-format
  "`byj agent format [KIND] [NAME] [-C DIR]` (byj-zk1i.3): how a part of an
  agent is written, for a person, as `byj loops format` says a loop's — a
  predictor, a tool (with the Tool Lisp its body is written in, as the model
  reads it, the project's words applied), a case, a slot attachment (with
  the slots of agent NAME's loop, the ReAct loop's without NAME, each with
  its contract): `agent-parts/format-text`, which meta-agent$format gives a
  model. With no KIND, the kinds. Exit 1 for one there is not."
  [{:keys [questions]} config]
  (let [[_ kind nm] questions]
    (if (str/blank? (str kind))
      (do (println "byj agent format KIND — how a part of an agent is written:")
          (doseq [k agent-parts/part-formats]
            (println (str "  " k)))
          (println "  (a loop: byj loops format)")
          0)
      (let [{:keys [text error problems]} (agent-parts/format-text config kind nm)]
        (doseq [p problems] (err-println (str "agent format: " p)))
        (if error
          (do (err-println (str "agent format: " error)) 1)
          (do (print text) (flush) 0))))))

(defn- agent-new
  "`byj agent new NAME [TEMPLATE] [--scope user] [-C DIR] [--json]`: agent
  NAME written from a template (`agents/templates`, the ReAct one unless
  TEMPLATE names another) into the project's .brainyard/agents/, or the
  person's with --scope user, then checked as `byj agent check NAME` checks
  it. Nothing is written for a name that is not one, a template there is
  not, or an agent already written there: exit 1."
  [{:keys [questions json scope] :as opts} config]
  (let [[_ nm template] questions
        root (if (= "user" (str scope))
               (io/file (System/getenv "HOME") ".brainyard" "agents")
               (io/file (or (:project-dir config) (:working-dir config) ".") ".brainyard" "agents"))
        r (agents/new-agent! root nm template)]
    (if-let [e (:error r)]
      (do (if json (println (json/write-str {:error e})) (err-println (str "agent new: " e)))
          1)
      (do (when-not json
            (println (str "wrote " (:dir r) " from the " (:template r) " template:"))
            (doseq [f (:files r)] (println (str "  " f)))
            (println))
          (agent-check (assoc opts :questions ["check" (str nm)]) config (when json r))))))

(defn- agent-test
  "`byj agent test NAME [CASE…] [--keep] [-C DIR] [--json]` (byj-payl.9):
  each of agent NAME's cases (.brainyard/agents/NAME/tests/*.edn, or those
  named) run on a scripted model in a scratch copy of the project and held to
  what it expects (`agent-cases`). --keep leaves each scratch copy and says
  where. Exit 1 when a case fails, or there is none to run."
  [{:keys [questions json keep]} config]
  (let [[_ nm & only] questions
        r (agent-cases/run-cases config nm {:only (vec only) :keep? keep})]
    (if json
      (println (json/write-str r))
      (if-let [e (:error r)]
        (err-println (str "agent test: " e))
        (do (doseq [{:keys [id passed? problems llm-calls dir]} (:cases r)]
              (println (str (if passed? "pass  " "FAIL  ") id
                            (when llm-calls (str "  (" llm-calls " model call" (when (not= 1 llm-calls) "s") ")"))))
              (doseq [p problems] (println (str "      " p)))
              (when dir (println (str "      kept: " dir))))
            (println (str (:passed r) " passed, " (:failed r) " failed")))))
    (if (and (not (:error r)) (zero? (:failed r))) 0 1)))

(defn- agent-record
  "`byj agent record NAME CASE [-p P] [-m M] [-C DIR] [--json]` (byj-payl.9):
  case CASE of agent NAME — its :question and what it needs, written by hand
  — run once on the run's live model in a scratch copy, and written back with
  the model's replies to each predictor as its :replies, and an :expect of
  what happened when it had none. It spends a turn of that model."
  [{:keys [questions json lm]} config]
  (let [[_ nm id] questions
        r (if (str/blank? (str id))
            {:error "byj agent record NAME CASE: the case's file names it, tests/CASE.edn"}
            (agent-cases/record-case! config nm id lm))]
    (if json
      (println (json/write-str r))
      (if-let [e (:error r)]
        (err-println (str "agent record: " e))
        (do (println (str "recorded " (:path r)))
            (doseq [[pid rs] (sort (:replies r))]
              (println (str "  " pid ": " (count rs) " repl" (if (= 1 (count rs)) "y" "ies"))))
            (println (str "  answered: " (pr-str (:answer r)))))))
    (if (:error r) 1 0)))

(defn- agent-pack
  "`byj agent pack NAME [--out FILE] [-C DIR] [--json]` (byj-payl.12): agent
  NAME as one file — its directory, the project tools it needs, a manifest —
  written to FILE, NAME.byj-agent.edn in the project when none is given."
  [{:keys [questions json out]} config]
  (let [[_ nm] questions
        p (agent-pack/pack config nm)]
    (if-let [e (:error p)]
      (do (if json (println (json/write-str {:error e})) (err-println (str "agent pack: " e))) 1)
      (let [f (or out (str (io/file (or (:project-dir config) ".") (str (:name p) ".byj-agent.edn"))))
            path (agent-pack/write-pack! p f)
            r {:path path :name (:name p) :files (vec (keys (:files p)))
               :project-tools (vec (keys (:project-tools p))) :requires (:requires p)}]
        (if json
          (println (json/write-str r))
          (do (println (str "packed " (:name p) " into " path))
              (println (str "  files:   " (count (:files r))))
              (when (seq (:project-tools r)) (println (str "  project tools: " (str/join ", " (:project-tools r)))))
              (when (seq (get-in r [:requires :tools])) (println (str "  requires: " (str/join ", " (get-in r [:requires :tools])))))))
        0))))

(defn- agent-install
  "`byj agent install FILE [--scope user] [-C DIR] [--json]` (byj-payl.12):
  the pack in FILE written into the project's .brainyard/agents/ (the
  person's with --scope user) and the project tools it carries into
  .brainyard/tools/, then checked as `byj agent check NAME` checks it.
  Nothing is written for an agent already there or a project tool there
  with other content: exit 1."
  [{:keys [questions json scope] :as opts} config]
  (let [[_ f] questions
        p (if (str/blank? (str f)) {:error "byj agent install FILE: the pack's path"} (agent-pack/read-pack f))
        root (if (= "user" (str scope))
               (io/file (System/getenv "HOME") ".brainyard" "agents")
               (io/file (or (:project-dir config) (:working-dir config) ".") ".brainyard" "agents"))
        r (if (:error p) p (agent-pack/install! p root (:project-dir config)))]
    (if-let [e (:error r)]
      (do (if json (println (json/write-str {:error e})) (err-println (str "agent install: " e))) 1)
      (do (when-not json
            (println (str "installed " (:name p) " in " (:dir r)))
            (when (seq (:tools-written r)) (println (str "  project tools written: " (str/join ", " (:tools-written r)))))
            (when (seq (:tools-kept r)) (println (str "  project tools already here: " (str/join ", " (:tools-kept r)))))
            (println))
          (agent-check (assoc opts :questions ["check" (:name p)]) config
                       (when json (assoc r :requires (:requires p))))))))

(defn- agent-eval
  "`byj agent eval NAME --against OTHER [CASE…] [--repeats N] [--max-cost USD]
  [-p P] [-m M] [-C DIR] [--json]` (byj-payl.13): NAME and OTHER on NAME's
  cases on the run's live model, alternately, N times each, each held to the
  case's :expect, and compared (`agent-cases/eval-agents`). It spends the
  model's turns; --max-cost stops it. Why each agent's runs of a case
  failed is said under the verdict, and --json keeps every run
  (byj-amud). Exit 1 when it could not run."
  [{:keys [questions json against repeats max-cost lm]} config]
  (let [[_ nm & only] questions
        r (if (str/blank? (str against))
            {:error "byj agent eval NAME --against OTHER: the agent to compare it with"}
            (agent-cases/eval-agents config nm against {:only (vec only) :repeats repeats :max-cost max-cost :lm lm}))]
    (if json
      (println (json/write-str r))
      (if-let [e (:error r)]
        (err-println (str "agent eval: " e))
        (do (doseq [[arm {:keys [runs pass-rate llm-calls cost ms]}] (:arms r)]
              (println (format "%-20s %d runs · pass %.2f · %.1f model calls · $%.4f · %d ms a run"
                               arm runs pass-rate llm-calls cost ms)))
            (doseq [c (:cases r)]
              (println (format "  %-28s %s %.2f   %s %.2f" (:case c) nm (double (get c nm)) against (double (get c against)))))
            (when (seq (:failures r)) (println "why runs failed:"))
            (doseq [{:keys [agent case failed runs problems]} (:failures r)]
              (println (format "  %-20s %-28s %d of %d" agent case failed runs))
              (doseq [p problems] (println (str "    " p))))
            (when-let [st (:stopped r)] (println (str "stopped: " st)))
            (println (str "verdict: " (:verdict r))))))
    (if (:error r) 1 0)))

(defn- agent-command
  "`byj agent [--name NAME] [--json]` (byj-1wv.47): every agent with its
  reach, least first, or one in full. The one is named by `--name`; a bare
  word, how it was named until byj-gly.441, is refused with the flag said.
  Share's builder reads an agent with `byj-share agent build` (RFC-070 D4).
  `byj agent check` checks a spec not yet written (`agent-check`)."
  [{:keys [questions json] :as opts} config]
  (case (first questions)
    "check" (agent-check opts config)
    "new" (agent-new opts config)
    "test" (agent-test opts config)
    "record" (agent-record opts config)
    "pack" (agent-pack opts config)
    "install" (agent-install opts config)
    "eval" (agent-eval opts config)
    "format" (agent-format opts config)
    "add" (agent-add opts config)
    "try" (agent-try opts config)
  (let [nm (:name opts)
        all (when-not (or nm (seq questions))
              (->> (cons "default" (map :name (:agents (agents/load-agents config))))
                   (keep #(agent-reach/agent-reach config %))
                   (sort-by (juxt #(.indexOf ^java.util.List agents/reach-order (:level %)) :name))))
        one (when nm (agent-reach/agent-reach config nm))
        out (fn [x] (println (json/write-str x)))]
    (cond
      (seq questions)
      (do (err-println (str "byj agent takes the agent by --name: byj agent --name " (first questions))) 2)
      (and nm (nil? one)) (do (err-println (str "no agent named " (pr-str nm) " — byj agent lists them")) 1)
      json (do (out (or one all)) 0)
      one (do (println (str (:name one) " — " (:description one)))
              (println (str "  reach:   " (name (:level one))))
              (when (seq (:writes one)) (println (str "  writes:  " (str/join ", " (:writes one)))))
              (when-let [sh (:shell one)]
                (println (str "  shell:   " (shell-line sh))))
              (when (seq (:network one)) (println (str "  network: " (str/join ", " (:network one)))))
              (when (seq (:hands-off one)) (println (str "  hands off: " (str/join ", " (:hands-off one)))))
              (when (seq (:writes-through one)) (println (str "  writes through: " (str/join ", " (:writes-through one)))))
              (when (seq (:services one)) (println (str "  services: " (str/join ", " (:services one)))))
              (when (seq (:service-writes one)) (println (str "  changes there: " (str/join ", " (:service-writes one)))))
              (println (str "  permission mode: " (name (:permission-mode one))))
              (println (str "  model:   " (:model one)))
              0)
      :else (do (doseq [r all]
                  (println (format "%-14s %-11s %s" (:name r) (name (:level r)) (:description r))))
                0)))))

(defn- catalog-command
  "`byj skill`, `byj tool` and `byj predictor` (byj-2ijm): what a session
  here is offered — `kind` :skill, :tool or :predictor — each said to be
  byj's own, the person's or the project's (`brainyard.catalog`), as `byj
  agent` lists the agents: every one, `--scope` keeping one scope's; or the
  one `--name` names, in full. Read only: a program (brainyard-apps' Studio)
  had to call skills$list and list-tools through `byj agent try` to know."
  [kind {:keys [questions json scope] :as opts} config]
  (let [word (name kind)
        nm (:name opts)
        out (fn [x] (println (json/write-str x)))
        line1 (fn [s] (first (remove str/blank? (str/split-lines (str s)))))]
    (cond
      (seq questions)
      (do (err-println (str "byj " word " takes the one by --name: byj " word " --name " (first questions))) 2)

      (and scope (not (some #{(str scope)} catalog/scopes)))
      (do (err-println (str word ": --scope is one of " (str/join ", " catalog/scopes) ", not " (pr-str (str scope)))) 2)

      nm
      (if-let [one (catalog/one kind config nm)]
        (do (if json
              (out one)
              (let [body (some one [:content :instructions])]
                (println (str (:id one) " — " (or (line1 (:description one)) "")))
                (doseq [[k v] (sort-by (comp name key) (dissoc one :id :description :content :instructions))
                        :when (some? v)]
                  (println (str "  " (name k) ": " (if (string? v) v (pr-str v)))))
                (when body (println) (println body))))
            (if (:error one) 1 0))
        (do (err-println (str "no " word " " (pr-str (str nm)) " — byj " word " lists them")) 1))

      :else
      (let [rs (cond->> (catalog/rows kind config)
                 scope (filterv #(= (str scope) (:scope %))))]
        (if json
          (out {(keyword (str word "s")) rs})
          (doseq [r rs]
            (println (format "%-8s %-36s %s" (:scope r) (:id r)
                             (or (line1 (:description r)) (some->> (:strategy r) (str "strategy ")) "")))))
        0))))

(declare main*)

(defn broken-pipe?
  "Did `e`, or anything that caused it, come of writing to a pipe whose
  reader has gone — `byj … | head` once head has its lines (byj-gly.368)?"
  [e]
  (boolean (some #(and (instance? java.io.IOException %)
                       (re-find #"(?i)broken pipe" (str (ex-message %))))
                 (take-while some? (iterate ex-cause e)))))

(defn -main
  "The CLI. A pipe closed under it — `byj … | head` — ends it quietly with
  128 + SIGPIPE, as `ls` or `git` would end there, rather than with jolt's
  report of an unhandled IOException and its stack (byj-gly.368).

  Whatever the command, it lets go of the agent and `future` threads once it
  is done: from jolt 0.8.21 an idle one keeps the process alive for its 60 s
  keep-alive, as on the JVM, and `byj --version` printed in 2 s and exited in
  62 (provenance P-41). It is the process's end, so nothing in-process calls
  it — a test calls `main*`, or every later `future` there is refused."
  [& args]
  (try
    ;; /restart (byj-8uy0): the run ended asking to be run again, resuming
    ;; what it had open — the config, the model, the loop read afresh
    (loop [args args]
      (let [box (atom nil)
            r (binding [*restart* box] (apply main* args))]
        (if-let [how @box]
          (recur (restart-args args how))
          r)))
    (catch Throwable e
      (if (broken-pipe? e)
        (System/exit 141)
        (throw e)))
    (finally (shutdown-agents))))

(defn- main* [& args]
  (let [{:keys [command help errors questions provider model working-dir max-iterations
                verbose print-tree print-config print-predictor params-file sessions]
         :as opts} (parse-args args)
        overrides (cond-> (select-keys opts [:permission-mode :tool-approval-patterns :tool-allow-tools
                                             :tool-deny-tools :tool-ask-effects :tool-deny-effects
                                             :allowed-dirs :path-permission? :persist-session?
                                             :todo-slug])
                    working-dir (assoc :working-dir working-dir)
                    max-iterations (assoc :max-iterations max-iterations))
        tree-name (or (:loop opts) (if (= :run command) session/session-loop agent/react-loop))
        unsandboxed (when-not (or help (seq errors) (:version opts) (:unknown-command opts))
                      (unsandboxed-words opts (env-fn (or working-dir (System/getProperty "user.dir") "."))))]
    (some-> (:warn unsandboxed) err-println)
    (cond
      ;; brainyard's layout: the commands, a command's, one subcommand's
      help (print (cli-help/text (help-words opts) (version/version-long)))

      ;; a command this byj does not have, never run as a question (byj-tyz,
      ;; byj-gxh): as data with --json, for a client probing for one
      (:unknown-command opts)
      (let [w (:unknown-command opts)]
        (if (:json opts)
          (do (println (json/write-str {:error (str "unknown command " w)})) (*exit* 1))
          (do (err-println (str "byj: unknown command " (pr-str w) " — byj -h lists the commands.\n"
                                "A session's first question: byj -q " (pr-str (str/join " " (:words opts)))
                                "; one question answered and done: byj --prompt " (pr-str (str/join " " (:words opts)))))
              (*exit* 2))))

      ;; an option no command knows, before any command runs: once checked
      ;; only ahead of ask and run, so `byj --bogus agent` listed the agents
      ;; and said nothing of --bogus (byj-gly.437)
      (seq errors)
      (do (err-println (str/join "\n" errors))
          ;; the help of the command it was given to, not every command's
          (err-println (str "\n" (cli-help/text (help-words opts) nil)))
          ;; again under it: the help is longer than a screen (byj-1v78.84)
          (err-println (str/join "\n" errors))
          (*exit* 2))

      ;; one question answered and done takes up no session and serves none: said,
      ;; since the answer would come without the history asked for (byj-1v78.90)
      (and (= :ask command) (some opts [:resume :resume-latest :resume-run :serve]))
      (let [flag (some (fn [[k f]] (when (k opts) f)) [[:resume "--resume"] [:resume-latest "--resume-latest"]
                                                       [:resume-run "--resume-run"] [:serve "--serve"]])
            why (str "byj ask, or --prompt, does not take " flag ": it answers and is done, with no session. "
                     "byj run " flag (when (= "--resume" flag) " ID") " -q \"question\" asks it in one")]
        (if (:json opts) (println (json/write-str {:error why})) (err-println why))
        (*exit* 2))

      ;; a -C that is not there, before any command makes it (byj-1v78.2,
      ;; byj-1v78.26); init is the one that makes its directory
      (and working-dir (not= :init command) (not (.isDirectory (java.io.File. (str working-dir)))))
      (let [problem (str "no such directory: " working-dir)]
        (if (:json opts)
          (println (json/write-str {:error problem}))
          (err-println (str "byj: " problem)))
        (*exit* 2))

      ;; bypass is the person's to choose, not an agent's for a byj its shell
      ;; starts: a guard, as the improvement run's is (byj-br8z)
      (permission/bypass-refused (:permission-mode opts))
      (let [problem (str "--" (permission/bypass-refused (:permission-mode opts)))]
        (if (:json opts)
          (println (json/write-str {:error problem}))
          (err-println (str "byj: " problem)))
        (*exit* 2))

      ;; a provider byj does not have, before anything runs: it reached
      ;; `llm/create-lm` and ended in a stack trace (byj-c4j3)
      (and provider (not (contains? llm/providers provider)))
      (let [problem (launch/unknown-provider provider)]
        (if (:json opts)
          (println (json/write-str {:error problem}))
          (err-println (str "byj: " problem)))
        (*exit* 2))

      ;; shared in the browser through ttyd (byj-gly.22): a session, run again
      ;; inside it — not here, which only launches
      (and (#{:run :ask} command) (empty? questions) (web-share/wanted? opts #(System/getenv %)))
      (do (System/exit (web-command opts args)))

      ;; --share shares a session, and only to a target it knows (RFC-043)
      (and (contains? opts :share) (not= :run command))
      (do (err-println "--share shares a session: byj run --share link") (System/exit 2))
      (and (contains? opts :share) (share/target-problem (:share opts)))
      (do (err-println (share/target-problem (:share opts))) (System/exit 2))

      (:version opts) (println (str "byj " (version/version-long)))

      ;; a newer release: checked, installed, rolled back (RFC-029)
      ;; an argument none of these reads was dropped unsaid (byj-1v78.23)
      (let [qs (:questions opts)]
        (case command
          (:doctor :acp :update) (seq qs)
          :project (and (= "list" (first qs)) (next qs))
          :turns (and (= "list" (first qs)) (nnext qs))
          :emacs (and (= "install-el" (first qs)) (next qs))
          :loops (and (= "format" (first qs)) (next qs))
          false))
      (do (err-println (str "byj " (name command) ": unexpected argument " (last (:questions opts))))
          (*exit* 2))

      (:refuse unsandboxed)
      (do (if (:json opts)
            (println (json/write-str {:error (:refuse unsandboxed)}))
            (err-println (str "byj: " (:refuse unsandboxed))))
          (*exit* 2))

      ;; its report is words: a program that asked for data was given them
      ;; and not told (byj-1v78.66)
      (and (= :update command) (:json opts))
      (do (println (json/write-str {:error "byj update does not take --json"}))
          (*exit* 2))

      (= :update command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            {:keys [config]} (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)})]
        (System/exit (update-command opts config)))

      ;; byj.el for the person's init (RFC-067 phase 4)
      (= :emacs command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            {:keys [config]} (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)})]
        (*exit* (emacs-command opts config)))

      ;; another agent's tool calls through byj's gates (RFC-012, byj-ahf.24)
      (= :hook command)
      (*exit* (hook-command opts overrides))

      ;; a session's turns, as git snapshots of the work tree (RFC-069)
      (= :turns command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            {:keys [config]} (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)})]
        (*exit* (turns-command opts config)))

      ;; the person's projects, the registry by keeps too (RFC-074), and
      ;; where this one keeps what its runs leave (RFC-016's second revision)
      (= :project command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            {:keys [config]} (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)})]
        (*exit* (project-command opts config)))

      ;; a loop measured on the project's own work (RFC-071)
      ;; check, status, brief, probe, patch and format go on below, with
      ;; the run's tools and MCP servers, as flow's did (byj-6b9o)
      (and (= :loops command) (not (loop-author-subs (first (:questions opts)))))
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            env (env-fn wd)
            {:keys [config]} (config/load-config {:working-dir wd :overrides overrides :env-fn env})
            ;; only an evaluation runs turns, so only it is given a model
            lm (when (or (#{"eval" "propose" "attach"} (first (:questions opts))) (:judge opts))
                 (let [[p m] (run-lm-choice provider model config)] (launch/make-lm p m config env)))]
        (*exit* (loops-command opts lm config)))

      ;; many candidates measured in stages, at most one staged (RFC-078)
      (= :improve command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            env (env-fn wd)
            {:keys [config]} (config/load-config {:working-dir wd :overrides overrides :env-fn env})]
        (*exit* (improve-command opts
                                 (fn [own]
                                   (let [[p m] (if (and own (not provider) (not model))
                                                 [(:provider own) (:model own)]
                                                 (run-lm-choice provider model config))]
                                     (launch/make-lm p m config env)))
                                 config)))

      ;; where this machine stands, as /doctor says it (byj-gly.324); with
      ;; --json, as data for a client's panel (byj-mmd): exit 0 whatever the
      ;; checks say, the data saying what is wrong, non-zero only when there
      ;; is no report
      (= :doctor command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            {:keys [config]} (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)})
            ;; the environment the report reads a provider's key from (byj-t0mz)
            ctx {:config config :env-fn (env-fn wd)}
            code (if (:json opts)
                   (try (println (json/write-str (session/doctor-data ctx))) 0
                        (catch Throwable e
                          (println (json/write-str {:error (str "no doctor report: " (or (ex-message e) (str e)))}))
                          1))
                   (do (println (session/doctor-report ctx)) 0))]
        (*exit* code))

      ;; what each agent can make happen, as a shared session would run it
      ;; (byj-1wv.47): byj-share asks before sharing one that writes
      ;; an ACP agent on stdio, for an application's SDK or an editor
      ;; (RFC-053): every option but the defaults below is the client's
      (= :acp command)
      (do (acp/serve! (select-keys opts [:provider :model :agent :permission-mode]))
          (shutdown-agents)
          (System/exit 0))

      (= :agent command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            env (env-fn wd)
            {:keys [config]} (config/load-config {:working-dir wd :overrides overrides :env-fn env})
            ;; only a recording and an evaluation run turns on a live model
            opts (cond-> opts
                   (#{"record" "eval"} (first (:questions opts)))
                   (assoc :lm (let [[p m] (run-lm-choice provider model config)] (launch/make-lm p m config env))))]
        (*exit* (agent-command opts config)))

      ;; the skills, tools and predictors a session here is offered, each
      ;; with its scope, for a program (byj-2ijm)
      (#{:skill :tool :predictor} command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            {:keys [config]} (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)})]
        (*exit* (catalog-command command opts config)))

      ;; preparing a project, with no model (RFC-040)
      (= :init command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            {:keys [config]} (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)})]
        (*exit* (init-command opts config)))

      ;; the tree as it would run here, and where each of its loops was found:
      ;; the project's own before the bundled one (RFC-071)
      print-tree
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            {:keys [config]} (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)})
            pd (:project-dir config)
            ;; --agent X: what X's turns run, unless --loop names a tree — X's
            ;; own loop for ask, the session loop running it each turn for
            ;; run (session/with-persona); the bundled one was printed
            ;; whatever X ran (byj-payl.7)
            found (when (and (:agent opts) (not (:loop opts))) (agents/spec-for config (:agent opts) nil))
            _ (when-let [e (:error found)]
                (err-println (str "error: " e " — byj agent names them"))
                (*exit* 2))
            own (some-> (:agent found) agents/loop-path)
            react? #(str/ends-with? (str (:name %)) "loops/react.edn")]
        (cond
          (not own)
          (try (doseq [src (agent/tree-sources tree-name pd)]
                 (println (project-loops/source-line src)))
               (pp/pprint (agent/load-tree tree-name pd))
               (catch clojure.lang.ExceptionInfo e
                 (err-println (str "byj: " (ex-message e)))
                 (*exit* 2)))

          (= :run command)
          (do (doseq [src (concat (remove react? (agent/tree-sources session/session-loop pd))
                                  (agent/tree-sources own pd))]
                (println (project-loops/source-line src)))
              (pp/pprint (session/tree-with-turn-loop own pd)))

          :else
          (do (doseq [src (agent/tree-sources own pd)]
                (println (project-loops/source-line src)))
              (pp/pprint (agent/load-tree own pd)))))

      sessions
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            {:keys [config]} (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)})
            ;; what can be resumed, or was and does not read: not the record
            ;; an `ask` leaves (byj-1v78.65)
            rows (filter #(persist/resumable? (persist/session-dir config (:id %))) (persist/summaries config))]
        (if (empty? rows)
          (println "no saved sessions")
          (doseq [{:keys [id turn-count usage updated-at problem]} rows]
            (println (format "%-24s %s" id
                             (or problem
                                 (str (or turn-count 0) " turn(s) · "
                                      (:llm-calls usage 0) " LLM call(s) · "
                                      (when updated-at
                                        (str "updated " (quot (- (System/currentTimeMillis) updated-at) 60000) "m ago")))))))))

      ;; the settings as data, and a key written as /config writes it (byj-d9q)
      ;; the project's dependencies (byj-9dv, RFC-075)
      (= :deps command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")]
        (*exit* (deps-command opts (:project-dir (:config (config/load-config {:working-dir wd :overrides overrides
                                                                                 :env-fn (env-fn wd)}))))))

      ;; the runs /workflow keeps (byj-edw.4, RFC-076)
      (= :workflow command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")]
        (*exit* (workflow-command opts (:project-dir (:config (config/load-config {:working-dir wd :overrides overrides
                                                                                     :env-fn (env-fn wd)}))))))

      ;; the project's profile, read and written whole (byj-ph3, RFC-073)
      (= :profile command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")]
        (*exit* (profile-command opts (:project-dir (:config (config/load-config {:working-dir wd :overrides overrides
                                                                                    :env-fn (env-fn wd)}))))))

      ;; the catalogue, and one server started once, for a program (byj-59pf)
      (= :mcp command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")]
        (*exit* (mcp-command opts (:config (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)})))))

      ;; the project's prompts set to a time and its watches, for a program (byj-6psj.2)
      (= :schedule command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")]
        (*exit* (schedule-command opts (:config (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)})))))

      ;; a session's environment, its files in the home (byj-o2mg)
      (= :env command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")]
        (*exit* (env-command opts (:config (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)})))))

      (= :config command)
      (let [wd (or working-dir (System/getProperty "user.dir") ".")]
        (*exit* (config-command opts (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)}))))

      print-config
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            {:keys [problems files] :as loaded} (config/load-config {:working-dir wd :overrides overrides
                                                                     :env-fn (env-fn wd)})]
        (doseq [p problems] (err-println (str "config: " p)))
        (println (str "files: " (if (seq files) (str/join ", " files) "(none)")))
        (doseq [{:keys [key value source]} (config/describe loaded)]
          (println (format "%-30s %-8s %s" key (name source) (pr-str value)))))

      print-predictor (show-predictor print-predictor opts)

      ;; a question of no words is none, as --prompt "" is (byj-1v78.62)
      (and (= :ask command) (some str/blank? questions))
      (do (err-println "ask: a question is blank")
          (*exit* 2))

      (or (= :session command) (and (= :ask command) (:attach opts)))
      (let [wd (or working-dir (System/getProperty "user.dir") ".")
            {:keys [config]} (config/load-config {:working-dir wd :overrides overrides :env-fn (env-fn wd)})]
        (cond
          (= :session command) (session-command opts config)
          (empty? questions) (do (err-println "no question given for --attach") (System/exit 2))
          :else (attach-command opts config)))

      (and (= :ask command) (empty? questions))
      (do (err-println "no question given (byj alone starts an interactive session)")
          (err-println (str "\n" (cli-help/text (help-words opts) nil)))
          (System/exit 2))

      :else
      (let [working-dir (or working-dir (System/getProperty "user.dir") ".")
            env (env-fn working-dir)
            sandbox (sandbox-opts opts env working-dir)
            _ (when (and (:sandbox? sandbox) (not (:child? sandbox)))
                (launch-sandbox! sandbox env args))
            {:keys [config problems sources]} (config/load-config {:working-dir working-dir :overrides overrides
                                                                   :env-fn env})
            ;; which layer each key came from, carried on the config so a turn
            ;; can say WHY a setting is what it is — a key set in a file and
            ;; outranked by a flag is the whole of "I edited config.edn and
            ;; nothing happened" (RFC-013)
            config (assoc config :config-sources sources)
            ;; a session is watched as it works, and a one-shot run is under
            ;; -v: their replies stream unless a config layer decided
            ;; (RFC-006, byj-2m9.5)
            watched? (or verbose (= :run command))
            config (config/stream-where-watched config sources watched?)
            _ (doseq [p problems] (err-println (str "config: " p)))
            [provider model] (run-lm-choice provider model config)
            ;; no model provider ready: the mock, said each turn (byj-1uqz)
            from provider
            [provider model fallback] (launch/no-provider-fallback
                                       [provider model]
                                       {:named? (boolean (or (:provider opts) (:model opts))) :config config :env env})
            lm (launch/on-fallback (launch/make-lm provider model config env) fallback from)
            ;; before the sinks below capture it (`byj-gly.76`)
            config (run-config opts config command)
            ;; a named session that is not there is not a new one: brainyard's
            ;; run-tui! stops too (byj-1v78.28). A --serve run still starts
            ;; fresh, so a team's member comes up
            _ (when (and (= :run command) (:resume opts) (not (:serve opts))
                         (not (.isFile (persist/session-file config (:resume opts)))))
                (err-println (str "Error: no persisted session named '" (:resume opts) "'."))
                (*exit* 1))
            ;; the project in the person's registry, as brainyard's run-tui! and
            ;; cmd-ask register it: a session or a question, not a loop check or a
            ;; program's evaluation, nor a loop evaluation's clone
            ;; (:register-project? false); a failure is the registry's, never
            ;; the run's
            _ (when (and (#{:run :ask} command) (:register-project? config true))
                (projects/register-project! (projects/projects-root) (:project-dir config)))
            ;; MCP servers start once per run, not once per turn (RFC-024). A
        ;; server that will not start is reported and the run goes on.
        ;; into the run's box, which /mcp starts and stops servers in while
        ;; the run goes on, and every session builds its tools from (byj-gly.182)
        mcp-box (mcp/box env)
        ;; a session is on the screen at once and gets a server's tools from
        ;; the first turn after it is up; a one-shot question waits for them,
        ;; since it may be the only chance to use them
        _ (if (= :run command)
            (mcp/start-all-in-background! mcp-box config)
            ;; a one-shot run waits for its servers, so a sign-in URL one
            ;; prints is said while it waits (byj-6xl.6)
            (do (mcp/set-say! mcp-box (fn [n line] (err-println (str "mcp " n ": " line))))
                (doseq [p (mcp/start-all! mcp-box config)] (err-println (str "mcp: " p)))))
        _ (when (and verbose (seq (mcp/box-tools mcp-box)))
            (err-println (str "mcp: " (count (mcp/box-tools mcp-box)) " tool(s) from "
                              (str/join ", " (sort (keys (mcp/box-clients mcp-box)))))))
        ;; how much of the turn is shown, for every viewer of it at once:
        ;; :output-style sets it, -v overrides it, and the tracer and the
        ;; renderer read it per event
        display-box (atom (config/display-level config verbose))
        opts (assoc opts :display-box display-box)
        base {:lm lm
              :display-box display-box
              :shown-box (atom (config/shown config))
              :suggestions-box (atom (not (false? (:enable-input-suggestions config))))
              ;; the environment this run resolved, .env included, so anything
              ;; that has to find a key later resolves it the same way (RFC-013)
              :env-fn env
              ;; -p or -m on the command line: a resumed session's /model
              ;; choice does not override it (byj-gly.232)
              :lm-flagged? (boolean (or (:provider opts) (:model opts)))
              :tools (vec tools/builtin-tools)
              :mcp-box mcp-box
                  :tree (try (agent/load-tree tree-name (:project-dir config))
                             ;; said in one line, as a bad -p is (byj-1v78.3)
                             (catch clojure.lang.ExceptionInfo e
                               (err-println (str "byj: " (ex-message e)))
                               (*exit* 2)))
                  :params (some-> params-file read-params-file)
                  :config config
                  :on-event (event-bus config (tracer opts))
                  ;; the same load, again: what a session re-reads at each
                  ;; turn's start, so an edit to config.edn applies from the
                  ;; next turn with the flags and the environment still on top
                  :reload-config (fn []
                                   (let [{:keys [config problems sources]}
                                         (config/load-config {:working-dir working-dir :overrides overrides :env-fn env})]
                                     {:config (-> (assoc config :config-sources sources)
                                                  (config/stream-where-watched sources watched?))
                                      :problems problems}))
                  ;; ...and the load this run started from, which the next
                  ;; one is compared to
                  :config-loaded config
                  ;; the same sinks behind another viewer: the full-screen
                  ;; renderer takes the tracer's place, since the tracer writes
                  ;; to stderr and would draw over the screen (byj-gly.141)
                  :event-bus-for (fn [session-config viewer] (event-bus session-config viewer))}
        ;; a question's agent before the header, which names the mode it runs
        ;; in, the agent's own stricter one included (byj-oryr). ask runs
        ;; turns: an agent's own loop is its tree whole (byj-1n6)
        base (if (#{:loops :programs :run} command) base (with-persona base (assoc opts :turn? true)))
        _ (when (#{:ask :run} command)
            (doseq [w (idle-option-words opts base working-dir)] (err-println (str "warning: " w))))]
        (when verbose
          (err-println (str "provider " (name provider) " · model " (:model lm)
                            " · permission mode " (name (permission/mode base))
                            " · working dir " working-dir " · loop " tree-name)))
        ;; one directory listing at startup; never touches a live session
        (when (:prune-sessions? config)
          (let [{:keys [removed]} (persist/prune! config)]
            (when (and verbose (seq removed))
              (err-println (str "pruned " (count removed) " old session/transcript director"
                                (if (= 1 (count removed)) "y" "ies"))))))
        ;; a newer release, said as the run ends: from the last check, so
        ;; startup waits on nothing (RFC-029, byj-gly.181.7)
        (let [update-notice (when (:update-check? config)
                              (try (update/startup-check! config {:home (System/getenv "HOME")
                                                                  :now (System/currentTimeMillis)
                                                                  :current (version/version)
                                                                  :env (into {} (System/getenv))
                                                                  :sh update/shell :get http/get})
                                   (catch Throwable _ nil)))]
        ;; the run's MCP servers end with the run (byj-gly.225)
        (try
        (if (= :loops command)
          (loop-author-command opts lm config)
          (if (= :programs command)
          (programs-command opts lm config)
          (if (= :run command)
          (if-let [base (some-> (if (:persist-session? config false)
                                  (resumed-base base)
                                  base)
                                (with-persona opts))]
            ;; full-screen unless asked otherwise, as brainyard is — and
            ;; inline wherever a full-screen renderer cannot run at all: a pipe,
            ;; a CI log, an editor's terminal without a TERM (RFC-028 rule 4)
            (cond
              (:serve opts) (run-session-serve opts base)
              (and (not (:inline opts)) (tui/usable-terminal?))
              (run-session-tui opts (cond-> base
                                      ;; /restart: every session in the window
                                      ;; ends, as ctrl-q ends them, and comes back
                                      *restart* (assoc :restart! (let [box *restart*]
                                                                   (fn [_]
                                                                     (reset! box {:resume-run true})
                                                                     (tui/quit-all!)
                                                                     true)))))
              :else
              (do (when (:tui opts)
                    (err-println "--tui needs a terminal (no tty, TERM or terminfo entry) — running inline"))
                  (when (:resume-run opts)
                    (err-println "--resume-run reopens a full-screen run's sessions; a session run inline is one — --resume ID continues it"))
                  (run-session opts (cond-> base
                                      ;; /restart: this session ends, and is resumed
                                      *restart* (assoc :restart! (let [box *restart*]
                                                                   (fn [id] (reset! box {:resume id}) false)))))))
            (System/exit 1))
          (run-ask opts base))))
        (finally (some-> update-notice err-println)
                 (mcp/stop-all! mcp-box))))))))
