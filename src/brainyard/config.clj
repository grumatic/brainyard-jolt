;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.config
  "Layered configuration (RFC-013) — brainyard's `agent/core/config.clj` in the
  small: a declared schema of the keys this port has, and one resolver over the
  layers, lowest first:

      schema default  <  ~/.brainyard/config.edn  <  <project-dir>/.brainyard/config.edn
      <  caller (CLI flags, or opts passed to `agent/ask`)  <  BY_* environment

  The project dir is brainyard's: BY_PROJECT_DIR, else the git root above the
  working dir, else the working dir.

  brainyard reads ONE file — the project's if it exists, else the user's; here
  the user's is the floor and the project's is layered over it (divergence
  `config-files-merge`).

  The file is brainyard's shape: keys live under `[:agent :config]`, with
  `[:permissions :mode]` and `[:permissions :allowed-dirs]` bridged onto flat
  keys. Unknown keys, schema keys at the top level and an unreadable file are
  reported as problems and skipped, never thrown (divergence
  `config-file-never-throws`)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [malli.core :as m]
            [brainyard.projects :as projects]
            [brainyard.schema :as schema]
            [brainyard.version :as version]))

;; ============================================================================
;; The schema
;; ============================================================================

(defn env-name
  "The BY_* variable a key reads, derived from its name: brainyard writes one
  `:env-fn` per key by hand, but its convention is exactly this."
  [k]
  (str "BY_" (-> (name k) (str/replace #"\?$" "") (str/replace #"[-/]" "_") str/upper-case)))

(def config-items
  "key → {:type :default|:default-fn :doc :family}. `:type` drives coercion of
  strings from the environment and validation of values read from a file."
  {:max-iterations {:family :loop :type "integer" :min 1 :default 100 :doc "Iteration ceiling for one turn."}
   ;; tier 0 (RFC-014): 64000 chars is ~16k tokens for ONE result — a sixth of a
   ;; small window; measured, a whole source file is ~28000 chars
   :max-output-chars {:family :context :type "integer" :default 16000 :doc "Cap on a tool result in the prompt."}
   :max-turn-images {:family :context :type "integer" :default 4
                     :doc "How many images a turn goes back to showing the model once it holds more than twice as many — those read-file read and the prompt held, the latest kept. Every call of the turn sends them again, so each costs its tokens on every iteration (byj-6xl.3); letting one go has the rest of the turn written to the prompt cache again, so they go several at once (byj-vo71)."}
   :max-image-bytes {:family :context :type "integer" :default 3750000
                     :doc "The largest image file read-file shows the model: Anthropic takes 5 MB of base64 an image, which is 3.75 MB of file (byj-6xl.3)."}
   :max-thought-chars {:family :context :type "integer" :default 2000 :doc "Cap on a recorded reasoning field."}
   :max-history-iterations {:family :context :type "integer" :default 20 :doc "Iteration records kept in the prompt, those before them summarized (:summarize-window?). 20, not brainyard's 10: measured on 568 turns, 20 records are at most 64K tokens and 2.7 times fewer summaries (byj-9i40)."}
   ;; context budget and compaction (RFC-014)
   :max-context-tokens {:family :context :type "integer" :default nil
                        :doc "The context window the prompt budget is reckoned from, for every model. Unset, each model's own (resources/brainyard/sampling.edn), else 200000."}
   :max-output-tokens {:family :context :type "integer" :default nil
                       :doc "The most a reply may be: every model's max_tokens, and the room the prompt budget keeps for it. Unset, each model's own: 32000 for Claude 4.5 and later, else 8192 (resources/brainyard/sampling.edn)."}
   :max-prompt-tokens {:family :context :type "integer" :default 400000
                       :doc "The most the prompt budget may be, whatever the window: a 1M window budgets 892,627 tokens, and a prompt that size is resent every iteration — about $1.80 a call on Sonnet 5.5 and $3.60 on Opus 5.5 when the cache misses — and is read less well. Unset, the budget is the window's (byj-19c6)."}
   :context-budget-safety-ratio {:family :context :type "number" :default 0.10 :doc "Margin held back, since tokens are estimated as chars/4."}
   :context-budget-target-ratio {:family :context :type "number" :default 0.8
                                 :doc "Over the budget, eliding and summarizing go on to this fraction of it, so the prompt is not over again at the next measurement and compacted again; dropping stops at the budget (byj-vigs). 1.0 stops at the budget, as brainyard's does."}
   :enable-context-budget {:type "boolean" :default true :family :context
                           :doc "Measure the prompt and compact the history when it exceeds the budget."}
   :rebudget-every-n-iter {:family :context :type "integer" :default 4 :doc "Measure again every nth iteration."}
   :keep-verbatim-iterations {:family :context :type "integer" :default 3 :doc "Most recent iteration records never elided or dropped."}
   :stream? {:type "boolean" :default false :family :provider
             :doc "Read the reply as it is generated, emitting :agent.llm/chunk. Unset, it is on where someone watches — a session, an ACP client, a one-shot run under -v — and off elsewhere; set, it is obeyed (byj-2m9.5). Streams: the claude CLI's stream-json, and Anthropic's and the OpenAI format's server-sent events through curl (byj-2m9.2), and Bedrock's event stream, signed here, through curl (byj-2m9.4). Codex waits for the whole reply (RFC-006)."}
   :default-lm {:type "string" :default "claude-code/sonnet" :family :provider
                :doc "The model a run asks unless -p/-m say otherwise, as provider/model (e.g. claude-code/haiku, anthropic/claude-sonnet-5, openai/gpt-4.1-mini). Sonnet through the Claude Code CLI unless set (byj-gly.366; haiku before). An API key in the environment does not choose it."}
   :mock-when-no-provider? {:type "boolean" :default true :family :provider
                            :doc "With no model provider ready, a run that names none (no -p/-m, no provider or model from an ACP client) answers with the mock and says each turn what to set up, rather than failing at its first turn: the default provider's need read quickly, then the others (byj doctor's Model providers say each). Off, the run asks :default-lm whatever its state (byj-1uqz)."}
   :effort {:family :provider :type "keyword" :default nil
            :enum [:low :medium :high :xhigh :max]
            :doc "How hard the model thinks, for the providers that take it: low, medium, high, xhigh or max. Unset, the model's own default. Sent as `claude -p --effort`, Anthropic's and Bedrock's output_config.effort, OpenAI's reasoning_effort, OpenRouter's reasoning.effort and Codex's model_reasoning_effort; ollama and freellm take none and drop it. Which levels a provider and a model take is `byj config --json`'s choices (byj-zpx9)."}
   :prompt-cache? {:type "boolean" :default true :family :provider
                   :doc "Mark the stable prompt zones for provider caching (anthropic; RFC-015)."}
   :cache-ttl {:family :provider :type "string" :default "5m" :doc "Cache lifetime for the marked zones: 5m, or 1h (a 2x write premium)."}
   :prompt-cache-key {:family :provider :type "string" :default nil :doc "Routing key for OpenAI's automatic prefix cache."}
   :persist-session? {:type "boolean" :default true :family :session
                      :doc "Save the session after every turn, in ~/.brainyard/sessions/<project>/ (RFC-016)."}
   :prune-sessions? {:type "boolean" :default true :family :session
                     :doc "At startup, remove session and transcript directories past the keep/TTL limits (RFC-016)."}
   :register-project? {:type "boolean" :default true :family :session
                       :doc "As a session or a question starts, record the project in ~/.brainyard/projects, the registry by keeps too (RFC-074); a loop evaluation's clones are not recorded."}
   ;; the session channel (RFC-031): brainyard's keys and defaults
   :ask-channel-enabled? {:type "boolean" :default true :family :session
                          :doc "Listen at <session-dir>/ask.sock (0600) so another session or a script can ask this one something; a request becomes a turn when the session is waiting for input."}
   :session-tools? {:type "boolean" :default true :family :session
                    :doc "Offer session$list, session$status, session$ask, session$send and session$cancel: this project's other live sessions, asked over their session channel (RFC-031)."}
   :team-tools? {:type "boolean" :default true :family :session
                 :doc "Offer team$create, team$spawn, team$assign, team$status and team$close: a team of live member sessions this one leads (RFC-032). A member is started with it off."}
   :max-team-members {:type "integer" :default 4 :family :session
                      :doc "The most members a team runs at once. Each costs model turns of its own."}
   :team-member-command {:type "string" :default nil :family :session
                         :doc "The command that starts a member session (--serve and its flags are appended). Default: `jolt run:byj` from a checkout, else the running binary's `run` (`byj run` when it cannot be found)."}
   :team-spawn-timeout-ms {:type "integer" :default 60000 :family :session
                           :doc "How long team$spawn waits for a member to come up."}
   :team-assign-timeout-ms {:type "integer" :default 3600000 :family :session
                            :doc "How long a team's assignment waits for its member's turn to end, over the member's :ask-timeout-ms; past it the leader's task fails and the member's turn still runs."}
   :team-permission-timeout-ms {:type "integer" :default 300000 :family :session
                                :doc "How long a member waits for its leader's person to answer a forwarded permission prompt before it counts as a refusal."}
   :team-permission-judge? {:type "boolean" :default false :family :session
                            :doc "A session that leads a team or runs a workflow judges its members' forwarded permission prompts before its person is asked: the predictor team/judge-permission, on this session's model, shown what its person asked for and what it asked the member to do, allows, refuses or puts the prompt to the person. A profile write asked every time and an action the profile holds are always the person's. Off: every forwarded prompt is the person's, as brainyard's (byj-go3k)."}
   :team-close-grace-ms {:type "integer" :default 10000 :family :session
                         :doc "How long team$close waits for a member to close itself before stopping its process."}
   ;; the share sidecar (RFC-043): the port's
   :share-sidecar {:type "string" :default "byj-share" :family :session
                   :doc "The share sidecar a session started with --share runs: a command found on PATH, or a path to one (RFC-043)."}
   :share-relay-url {:type "string" :default nil :family :session
                     :doc "The relay the share sidecar connects out to, handed to it as its relay (RFC-043); unset, the one byj-share is logged in to, else the sidecar's own default."}
   :share-inject-approval-ms {:type "integer" :default 120000 :family :session
                              :doc "How long the person has to allow a turn a coach injected into a shared session; no answer is a refusal (RFC-043)."}
   :share-record? {:type "boolean" :default false :family :session
                   :doc "A session started with --share link is recorded: what it shares is kept and uploaded for review when the share ends, and everyone watching is told. Never a class share (RFC-043)."}
   :permission-ask-timeout-ms {:type "integer" :default 300000 :family :session
                               :doc "How long a permission ask in the full-screen terminal waits for the person before it is refused and the model is told no one answered; 0 waits for ever (RFC-012)."}
   :ask-timeout-ms {:type "integer" :default 300000 :family :session
                    :doc "The longest a request over the session channel waits for its turn to end; a request that times out still runs. Five minutes, where brainyard's is two (divergence ask-timeout-is-five-minutes)."}
   :send-timeout-ms {:type "integer" :default 1800000 :family :session
                             :doc "How long session$send waits for a byj session to take a task handed to it and answer, over that session's :ask-timeout-ms; past it the sender's task fails and the turn still runs (byj-ell5). session$ask waits :ask-timeout-ms."}
   :command-rephrase? {:type "boolean" :default true :family :session
                       :doc "A slash command a file defines (/init, /share WORDS, .brainyard/commands/) becomes a turn whose request is rephrased for this session's agent in the light of the turns so far (the session/rephrase-command predictor); off, its fixed template is used. With no turns yet the template is used either way."}
   :terminal-tools? {:type "boolean" :default true :family :session
                     :doc "The session's agent works the Terminal view's programs: terminal$list, terminal$start, terminal$stop, terminal$send and terminal$capture (byj-gly.417), and terminal$context, what the person is looking at in a running editor (byj-gly.453). Offered where tmux is; this project's programs alone. terminal$send types into one, so :tool-ask-effects asks before it by default. Never a subagent's."}
   :emacs-tools? {:type "boolean" :default true :family :session
                  :doc "The session's agent works with Emacs (RFC-067, byj-gly.459): emacs$status where emacsclient is, and while the Emacs :emacs-server names is up emacs$context, emacs$read (a buffer as Emacs has it, unsaved edits included), emacs$show, emacs$eval, emacs$note (notes on lines, listed for next-error), emacs$edit (a change in a buffer, one undo step, unsaved) and the org tools emacs$org-outline, emacs$org-tangle and emacs$org-execute. emacs$eval and emacs$org-execute run code as the person, so :tool-ask-effects asks before them by default (:editor/eval, :editor/execute). Never a subagent's."}
   :emacs-server {:type "string" :default "project" :family :session
                  :doc "Which Emacs byj reaches — the tools, @here, a clicked file, the revert after the agent's tools (RFC-067): \"project\", the project's own daemon that the Terminal view's emacs starts (byj-<tag>); or a server name or socket path, as emacsclient -s takes — \"server\" is your own Emacs's default server (M-x server-start). Yours is never reached unless named here."}
   :coach? {:type "boolean" :default true :family :session
            :doc "The session's agent can coach the person toward a goal (/emacs coach, RFC-067): coach$set keeps the goal in the session's directory, and while it is set every turn is told it and how to coach — they write the code, the agent hints by degrees and checks. Never a subagent's."}
   :emacs-execute-timeout-ms {:type "integer" :default 60000 :family :session
                              :doc "The longest emacs$org-execute waits for a block to run in the person's Emacs (RFC-067). Emacs waits while it runs, and stopping at the bound does not stop it there."}
   :literate-guard? {:type "boolean" :default true :family :tools
                     :doc "Refuse write-file and update-file on a file org-babel tangled with link comments (:comments link), naming the org file to edit instead: in a literate project the org file is the source (RFC-067, the tangled-file-guard hook). Off, such a file is written like any other, and the next tangle overwrites it."}
   :changes? {:type "boolean" :default true :family :session
              :doc "Keep each turn's change as git keeps things: the project's work tree snapshotted as the turn begins and ends (commit objects, through an index of byj's own: HEAD, the index, the stash and the work tree untouched), every turn kept as refs/byj/turns/<session>/<turn> whose parent is its start — what a write-file, a bash command or a tangle changed alike. byj turns lists and diffs them, byj-review shows one in magit or vc (RFC-069). Nothing outside a git work tree."}
   :changes-turns {:type "integer" :default 200 :family :session
                   :doc "How many turn refs (:changes?) are kept: the repository's newest, by commit time, across its sessions, and besides them each session's own newest while it was used within :changes-days, so a long session keeps its first turns however many other sessions run. An older one is deleted as a turn ends, and git's gc takes what only it held; a rewind's refs are kept alike. A turn that changed nothing shares its trees with the turn before, so its ref costs a commit object (RFC-069)."}
   :changes-days {:type "integer" :default 30 :family :session
                  :doc "How long after its last turn or rewind a session keeps its own newest :changes-turns turn refs (RFC-069, byj-ayk); past it, only what the repository's newest :changes-turns hold."}
   :share-tools? {:type "boolean" :default true :family :session
                  :doc "The session's agent can share: share$status, share$ls, share$start and share$control, the operations /share runs (RFC-043, byj-gly.362.2). share$start publishes what it shares, so :tool-ask-effects asks before it by default. Never a subagent's."}
   :show-recap? {:type "boolean" :default true :family :session
                 :doc "After a long turn, write a two-line recap of where the work stands and what is next (the session/recap predictor). /show recap turns it on and off in the window."}
   :recap-after-ms {:family :session :type "integer" :default 60000
                    :doc "How long a turn must run before it earns a recap. A short turn is its own recap; 0 recaps every turn."}
   :recap-every-nth-turns {:family :session :type "integer" :default 3
                           :doc "Recap every Nth turn of the session (turn N, 2N, …) however short it was, as well as any turn longer than :recap-after-ms; 0 turns it off."}
   :show-next-user-prompt? {:type "boolean" :default true :family :session
                            :doc "Offer the model's suggested next question (next-user-prompt) in the empty input line; → takes it. /show next-user-prompt turns it on and off in the window (brainyard's :enable-input-suggestions)."}
   :enable-console-activity {:type "boolean" :default true :family :session
                             :doc "Tell the next turn about each tool you call directly (`:<tool> …`): the line and the start of its result, so the model knows what you just looked at (brainyard's console activity)."}
   :console-activity-max-entries {:type "integer" :default 10 :family :session
                                  :doc "How many direct calls the next turn is told about, newest kept."}
   :console-activity-result-chars {:type "integer" :default 200 :family :session
                                   :doc "How long each direct call's line and result may be, as the next turn reads it."}
   :update-check? {:type "boolean" :default false :family :session
                   :doc "Once a day, look for a newer release of :update-source in the background and say so as a run ends; nothing is installed (byj update does that). Kept in ~/.brainyard/update-check.edn (RFC-029)."}
   :update-source {:type "string" :default "grumatic/homebrew-tap" :family :session
                   :doc "The GitHub repo (owner/name) whose newest release `byj update` installs: the public tap's copy of each release, read with no token (byj-gly.181.10). A private repo needs one: GH_TOKEN, GITHUB_TOKEN, or `gh auth token` (RFC-029)."}
   :enable-mouse {:type "boolean" :default true :family :session
                  :doc "Mouse reporting in the full-screen renderer: the wheel scrolls and a click opens a fold or a subagent. Off keeps the terminal's own click-drag text selection."}
   :keep-rails? {:type "boolean" :default true :family :session
                 :doc "The full-screen renderer keeps its rails across restarts, per project, in ~/.brainyard/projects/<slug>/rails.edn: each rail's open or closed, its view and width, and what its sections fold (byj-gly.457). Never in a run that saves no session (:persist-session? false)."}
   :attention-signal {:family :session :type "keyword" :default :bell
                      :enum [:bell :osc9 :both :off]
                      :doc "What the full-screen renderer writes to the terminal when a session turns to Needs input (a permission ask opens), once per ask: bell (BEL, which a terminal or tmux marks on a background tab or window), osc9 (a desktop notification naming the session — iTerm2, WezTerm, kitty, Ghostty, Windows Terminal), both, or off (byj-gly.328)."}
   :output-style {:family :session :type "keyword" :default :default
                  :enum [:default :concise :explanatory]
                  :doc "How much of a turn is shown: default (the answer and the tools it called), concise (the answer, no tool block), explanatory (everything, each event's payload included). -v still shows the turn narrating itself."}
   :show-usage? {:type "boolean" :default false :family :session
                 :doc "The full-screen renderer shows what the session has done and spent: turns, calls, tokens and cost above the input, the predictor and tokens of a running turn, the size of each result. Off, a subscription window near its limit is still said, and /usage tells the rest. /show usage turns it on or off in this window alone."}
   :show-tips? {:type "boolean" :default false :family :session
                :doc "The full-screen renderer's footer turns through tips, the keys and commands there are, and says the keys beside the permission mode. /help lists them all; /show tips turns this on or off in this window alone."}
   :transcript-max-lines {:family :session :type "integer" :default 10000
                          :doc "Lines of the session's own transcript kept — what /capture writes and a resumed session draws again. The oldest go first; the turns themselves are in the snapshot and the trajectory."}
   :scrollback-max-entries {:family :session :type "integer" :default 2500
                            :doc "Entries the full-screen renderer keeps to scroll back through, per transcript (the root's and each subagent's). The oldest fall off the top."}
   :tool-result-rows {:family :session :type "integer" :default 10
                      :doc "How many lines of a tool call output the full-screen renderer shows under the call, and of a multi-line argument; the rest is folded into a count and the whole stays in the trajectory. Read when a run starts."}
   :keep-sessions {:family :session :type "integer" :default 20 :doc "Most recent sessions always kept, whatever their age."}
   :session-ttl-days {:family :session :type "integer" :default 14 :doc "Sessions older than this may be pruned once beyond the keep count."}
   :keep-ask-records {:family :logs :type "integer" :default 200
                      :doc "Records of finished one-shot runs kept with the project's sessions — bounded by count alone, since a run that ended cannot be resumed and the TTL is what lets them pile up (RFC-016)."}
   :resume {:family :session :type "string" :default nil :doc "Session id to continue; the CLI sets it from --resume."}
   :session-id {:family :session :type "string" :default nil
                :doc "Names this run's spill directory under .brainyard/transcripts. Generated per run when unset; two runs in one project must not share it."}
   :min-elide-chars {:family :context :type "integer" :default 2000 :doc "Tool results smaller than this are left alone: the stub would cost as much."}
   :elide-superseded-reads? {:type "boolean" :default true :family :context
                             :doc "Elide a file read whose path a later read supersedes."}
   :summarize-window? {:type "boolean" :default true :family :context
                       :doc "An iteration record the prompt's window (:max-history-iterations) lets go is folded into tier 2's summary at its head at the next measurement (every :rebudget-every-n-iter), not dropped: a model call each time, on :compaction-summary?'s predictor. Off, or with that off, the window drops it, as brainyard's does (byj-jl43)."}
   :compaction-summary? {:type "boolean" :default true :family :context
                         :doc "Tier 2 (RFC-014): when eliding is not enough, summarize the iterations older than the verbatim floor into one record (the react/compact predictor) before dropping any. A model call, made only where records would otherwise be dropped."}
   :max-tool-calls {:family :loop :type "integer" :default 30 :doc "Tool calls dispatched per iteration."}
   :loop-guard-answer {:family :loop :type "string" :default nil
                       :doc "What a turn answers when the loop guard stops it (three identical tool calls in a row). Unset: brainyard's report, its words and the latest tool result, for the person at the terminal. An agent whose answer goes to someone else sets it in its :config, so no internal wording or raw record reaches them."}
   :check-command {:family :loop :type "string" :default nil
                   :doc "The project's own check — its test or build command, run with sh -c in a task's tree — that a loop's task set takes as its machine check when it is built with no --check or --plan and holds none (RFC-071, byj-ng7.9), and that agent$claude and agent$codex run, by bash, on work a session did on a branch before they call it done, when the task names no check of its own (RFC-039, byj-3ob8)."}
   :max-retries-on-llm-failure {:family :loop :type "integer" :default 3 :doc "Consecutive provider failures before the turn aborts."}
   :max-retries-on-llm-no-action {:family :loop :type "integer" :default 3 :doc "Consecutive no-action replies before the turn aborts."}
   ;; a session's own shape. These are read from a tree as `:config/…` like any
   ;; other key (`resources/brainyard/loops/session.edn` reads :config/max-turns),
   ;; so they belong here and not in a second map (byj-gly.64).
   :max-turns {:type "integer" :default 1000000 :family :session
               :doc "Turns a session will run before it stops."}
   :max-previous-turns {:type "integer" :default 10 :family :session
                        :doc "Turns of history the session keeps (by run)."}
   :full-depth {:type "integer" :default 3 :family :session
                :doc "Newest N turns keep their full tool trail; older ones are summarised."}
   :max-question-chars {:type "integer" :default 500 :family :session
                        :doc "Cap on a remembered turn's question."}
   :max-answer-chars {:type "integer" :default 1000 :family :session
                      :doc "Cap on a remembered turn's answer, past the newest :full-depth turns."}
   :full-answer-chars {:type "integer" :default 4000 :family :session
                       :doc "Cap on the answer of a turn among the newest :full-depth but the last, whose answer goes whole: the next turn mostly replies to it (byj-koqx)."}
   :parallel-tools? {:type "boolean" :default false :family :tools
                     :doc "Run an iteration's tool calls concurrently; ordered batches race (provenance P-2)."}
   :tool-lisp-output-chars {:family :tools :type "integer" :default 1000000 :doc "Cap on a tool result inside a Tool Lisp body, which no model reads: :max-output-chars is for the prompt."}
   :tool-lisp-budget {:family :tools :type "object" :default nil :doc "Overrides for Tool Lisp's {:steps :tool-calls} budget."}
   :user-tools? {:type "boolean" :default true :family :tools :doc "Load user tools from .brainyard/tools."}
   :tool-authoring? {:type "boolean" :default true :family :tools :doc "Offer the tool$* commands."}
   :tool-run? {:type "boolean" :default true :family :tools :doc "Offer tool$run, one-off Tool Lisp composition."}
   :compact-saved-tool-args? {:type "boolean" :default false :family :tools :doc "In the compact tool listing, a user tool's line carries its arguments (byj-gly.251)."}
   :composition-saved-tools? {:type "boolean" :default false :family :tools :doc "Composing Tools names the project's user tools, with their arguments, as the thing to call before writing a tool$run body (byj-gly.251)."}
   :tool-lisp-repair? {:type "boolean" :default true :family :tools :doc "tool$create and tool$validate rebuild the closers of a body that does not balance from its indentation, when that reads, and say so (byj-gly.260). Off: such a body is refused."}
   :tool-lisp-extensions {:type "vector" :default [:vocabulary :forms :control] :family :tools
                          :doc "Tool Lisp extensions in force (byj-gly.258, RFC-010): vocabulary (fnil, compare, key/val, clojure.set/walk/edn, data/diff …), forms (for, doseq, case, cond-> …), control (loop/recur, try/catch/throw, letfn). All three by default; [] is the base language. reach (bounded pmap, now/now-ms, and the store$get/put/keys tools for state between calls — byj-gly.261) is off by default: measured to help where it is wanted (byj-gly.278), and to cost haiku creates and time on the tasks that do not want it (byj-gly.279, byj-gly.293). Add :reach to take it."}
   :tool-discovery? {:type "boolean" :default true :family :tools :doc "Offer list-tools, get-tool-info and search."}
   :tool-listing-by-family? {:type "boolean" :default true :family :tools
                             :doc "In the prompt, list the primitives and your own tools a line each and every other family (config$, task$, each MCP server …) as one line of names; get-tool-info and list-tools :family give the rest. Off: a line per tool. Needs :compact-agent-tools."}
   :compact-agent-tools {:type "boolean" :default true :family :tools
                         :doc "Render the bound tools as one line each, with get-tool-info for arguments. Ignored when :tool-discovery? is false."}
   :skill-roots {:family :paths :type "vector" :default nil
                 :doc "Directories to load skills from, replacing the defaults (project, ~/.brainyard, ~/.claude, ~/.agents)."}
   :max-listed-skills {:family :tools :type "integer" :default 40 :doc "Skills named in the prompt; the rest are found with skills$find."}
   :skill-line-chars {:family :tools :type "integer" :default 80 :doc "How much of a skill's description its one line in the prompt carries, when its title is only its name — the first sentence, clipped (byj-gly.336)."}
   :skills? {:type "boolean" :default true :family :tools
             :doc "Load SKILL.md procedures from .brainyard/skills, ~/.claude/skills and friends (RFC-017)."}
   :builtin-skills? {:type "boolean" :default true :family :tools
                     :doc "Include the skills shipped in resources, last in precedence: a project or user skill of the same name shadows one (RFC-017)."}
   :skill-authoring? {:type "boolean" :default true :family :tools
                      :doc "Offer skills$write and skills$reload (RFC-017)."}
   ;; self-improvement (RFC-017): brainyard's keys and defaults, off until asked for
   :enable-skill-distillation {:type "boolean" :default false :family :skills
                               :doc "After successful multi-step turns, have a model propose a new skill from what the agent did; proposals are staged under .brainyard/skills/proposals for a person to accept."}
   :skill-distill-judge-window {:type "integer" :default 12 :family :skills
                                :doc "The most turns a distillation window waits: it is judged as soon as it shows a procedure (a tool sequence repeated, or one long one), and at the latest every N turns; 1 judges each candidate turn as it ends. Whatever is left is judged when the session ends."}
   :skill-distill-threshold {:type "number" :default 0.7 :family :skills
                             :doc "The score (0..1) a distilled skill must reach to be staged."}
   :self-improve-drain-ms {:type "integer" :default 3000 :family :skills
                           :doc "How long the session's end waits for self-improvement judges still running before it cancels them — brainyard's await-background-jobs! grace. The call is paid for; its result is worth a short wait."}
   :enable-skill-refinement {:type "boolean" :default false :family :skills
                             :doc "When a turn that loaded a skill fails, or a skill that runs itself fails, have a model judge whether the SKILL.md was at fault and stage a revision."}
   ;; tool distillation (RFC-010, byj-gly.249): the port's own, off until asked for
   :enable-tool-distillation {:type "boolean" :default false :family :tools
                              :doc "When a tool$run body repeats or composes tools in turns that answered, have a model generalise it into a user tool, prove it by replaying what it did, and stage it at /proposals for a person to accept."}
   :tool-distill-threshold {:type "number" :default 0.7 :family :tools
                            :doc "The score (0..1) a distilled tool must reach to be proved and staged."}
   ;; config suggestions (byj-kre5): the port's own, off until asked for
   :enable-config-suggestions {:type "boolean" :default false :family :session
                               :doc "After a turn, count what this session's own record shows a setting would have spared it (tools a setting leaves unregistered, results the prompt cut, procedures or tool$run bodies repeated while distillation is off), and when one passes its threshold have a model stage at most one setting a session at /proposals for a person to accept (byj-kre5)."}
   ;; memory suggestions (byj-4t3l): the port's own, off until asked for
   :enable-memory-suggestions {:type "boolean" :default false :family :memory
                               :doc "Every so many turns (the session tree's :session/memory-suggest node says how many), have a light model name what the session learned that a later one would need — a rule the person stated, a decision's reason, a fact that took work to find — and stage at most three at /proposals for a person to accept into the project's memory store (byj-4t3l). Needs a store."}
   ;; command suggestions (byj-z5z8): the port's own, off until asked for
   :enable-command-suggestions {:type "boolean" :default false :family :session
                                :doc "Let the model suggest, with an answer, one slash command that would help at that moment and why, shown under the answer; you type it or not. No extra model call: the session's command list is added to each turn's prompt."}
   ;; which model a predictor or a tier runs on (RFC-005)
   :agent-lm-tiers {:family :agents :type "object"
                    :default {:light nil :standard nil :deep nil}
                    :doc "Work tier → \"provider/model\" label. Ships all-nil: :standard and :deep are inert until configured, but that the auto-mode classifier asks the session provider's standard model with :standard unset; an unset :light runs side tasks (recap, command rephrasing) on the session provider's light model."}
   :agent-tier-map {:family :agents :type "object" :default {}
                    :doc "Agent name → {:default :min :max} work tier, over what the agent declares."}
   ;; subagents (RFC-018)
   :subagents? {:type "boolean" :default true :family :agents
                :doc "Offer the agent roster from .brainyard/agents and the built-in one."}
   ;; brainyard's own gate key; the feature above is its `:agents/subagents`
   :enable-subagent-calls {:family :agents :type "boolean" :default true
                           :doc "Kill switch for agent-to-agent invocation: no agent$* tool is registered."}
   :max-agent-call-depth {:family :agents :type "integer" :default 3 :doc "Max nesting depth for subagent (agent-call) recursion."}
   :max-subagents-per-session {:family :agents :type "integer" :default 8 :doc "Live subagent instances; at the cap, the least recently asked idle one is evicted."}
   :subagent-max-turns {:family :agents :type "integer" :default 32 :doc "Child turns (dispatches and follow-up asks) one session may spend."}
   :subagent-max-iterations {:family :agents :type "integer" :default 100 :doc "Iteration ceiling for a child turn, unless its agent sets one."}
   :agent-roots {:family :paths :type "vector" :default nil
                 :doc "Directories to load agents from, replacing the defaults (project, ~/.brainyard)."}
   :builtin-agents? {:family :agents :type "boolean" :default true :doc "Include the agent roster shipped in resources."}
   :command-roots {:family :paths :type "vector" :default nil
                   :doc "Directories to load the slash commands that stand for an agent from, replacing the defaults (.brainyard/commands in the project, ~/.brainyard/commands)."}
   :max-listed-agents {:family :agents :type "integer" :default 20 :doc "Agents named in the prompt."}
   :agent-authoring? {:type "boolean" :default false :family :agents
                      :doc "Offer the meta-agent$* commands, so the model can define an agent. Off by default: they cost ~710 tokens of prompt that most sessions never use."}
   ;; set by the kernel on a child turn, never by a person
   :agent-depth {:family :agents :type "integer" :default 0 :doc "How many agents deep this turn is (set by a dispatch)."}
   :agent-chain {:family :agents :type "vector" :default [] :doc "The agents dispatched above this turn (set by a dispatch)."}
   :agent-permission-mode {:family :agents :type "keyword" :default nil :doc "The agent's own :permission-mode, which narrows the mode in force for its turns and never widens it (set by a dispatch, byj-yctd)."}
   :agent-instruction {:family :agents :type "string" :default nil :doc "Replaces the ReAct instruction block for a subagent's turn."}
   :agent-instance-id {:family :agents :type "string" :default nil :doc "The instance this turn IS, when it is a subagent (set by a dispatch)."}
   :session-turn {:family :agents :type "integer" :default nil :doc "The session turn a subagent was dispatched in (set by a dispatch; recorded in its trajectory as :turn, byj-pzb)."}
   :agent-owner {:family :agents :type "string" :default nil :doc "Who dispatched this subagent turn: another instance's id, or \"root\" (set by a dispatch; recorded in its trajectory, byj-gly.298.1)."}
   :visible-tools {:family :tools :type "vector" :default [] :doc "Tool-name globs a turn may see. Empty means everything."}
   :mcp-registry? {:family :tools :type "boolean" :default true
                   :doc "Let /mcp find also search the MCP Registry (network); what it lists is third-party code, so /mcp add adds one from there disabled."}
   :mcp-registry-url {:family :tools :type "string" :default "https://registry.modelcontextprotocol.io"
                      :doc "The MCP Registry /mcp find searches — the official one, or a mirror or subregistry speaking its API."}
   :hidden-tools {:family :tools :type "vector" :default [] :doc "Tool-name globs hidden from a turn, and from every turn below it."}
   ;; durable memory, held outside the port (RFC-020)
   :memory? {:type "boolean" :default true :family :memory
             :doc "Offer memory$* when the store's command is on PATH. Nothing is ever injected into the prompt."}
   :memory-recall-cmd {:family :memory :type "vector" :default ["bd" "memories"] :doc "Command that searches memory: it is given the query."}
   :memory-read-cmd {:family :memory :type "vector" :default ["bd" "recall"] :doc "Command that reads one memory: it is given the key."}
   :memory-store-cmd {:family :memory :type "vector" :default ["bd" "remember"] :doc "Command that writes a memory: it is given the content."}
   :memory-hint? {:family :memory :type "boolean" :default true
                  :doc "Tell each turn which of the project's memories its question is about: their keys and first lines, matched on words with no model call, in the turn's own section of the prompt — never their contents, which stay memory$read's. When none matches, the names alone of a small store, for a question in other words or another language. The thresholds are the session tree's :session/memory-hint node (byj-gly.335, RFC-042)."}
   :memory-list-cmd {:family :memory :type "vector" :default ["bd" "memories" "--json"] :doc "Command that lists every memory for /memory, printing JSON: an object of key to content, or an array of {key, value} (byj-gly.327)."}
   :memory-forget-cmd {:family :memory :type "vector" :default ["bd" "forget"] :doc "Command that deletes one memory for /memory: it is given the key (byj-gly.327)."}
   :memory-max-chars {:family :memory :type "integer" :default 4000 :doc "Cap on what a memory command returns to the model."}
   :memory-snippet-chars {:family :memory :type "integer" :default 1000 :doc "Cap on the memory half of `search`."}
   :memory-timeout-ms {:family :memory :type "integer" :default 15000 :doc "Deadline for a memory command."}
   ;; the answer gate (RFC-003, byj-gly.12). OFF, as brainyard ships it: off,
   ;; the gate costs no model call and the answer path is unchanged.
   :enable-loop-refinements {:type "boolean" :default false :family :loop
                             :doc "Review a turn before its answer is final: does it cover the question, does its reasoning hold, were the right tools called and their results used, is the answer what they show? What is missing goes back to the model, which goes on in the same turn. One more model call for each answer reviewed (RFC-003)."}
   :max-loop-refinements {:type "integer" :default 2 :family :loop
                          :doc "With :enable-loop-refinements, how many times a turn may be sent back before its answer is taken as it is. A file's :max-refinements, its name before byj-oji7, is read as it, and turns the reviews on when above 0."}
   :min-iterations-for-loop-refinements {:type "integer" :min 1 :default 3 :family :loop
                                         :doc "With :enable-loop-refinements, the iteration a turn has to reach before its answer is reviewed or sent back: one answered sooner is taken as it is. 1 reviews every turn."}
   ;; a project's own answer check, attached to :react/ext-answer-check (RFC-072)
   :max-answer-checks {:type "integer" :default 2 :family :loop
                       :doc "How many times a turn a check attached to the ReAct loop's answer-check slot may refuse its answer (RFC-072). Only its own refusals count, not those of :enable-loop-refinements. Nor does it refuse on the turn's last iteration."}
   ;; MCP servers as tools (RFC-024)
   :mcp? {:type "boolean" :default true :family :tools
          :doc "Offer mcp$servers when any MCP server is connected."}
   :mcp-servers {:family :tools :type "object" :default {} :merge :entries
                 :doc "MCP servers to start, {name {:command :args :env :headers :needs :enabled}}; :only-named? true offers a server's tools only to an agent whose :tools names them; :hide-tools and :ask-tools, globs over its own tools' names, hide one or ask before calling it. :sign-in-tool names a tool of its own `byj mcp tools` (a connector's check) calls once its tools are listed, for a server that signs in through one. stdio only; a remote server is reachable through `npx -y mcp-remote <url>`. Merged per server across the config files: a project entry changes only what it names, e.g. {\"github\" {:enabled false}}."}
   :mcp-wait-ms {:type "integer" :default 30000 :family :tools
                 :doc "How long a turn's start waits for an MCP server still starting when a user tool calls one of its tools; past it, the turn goes on without that user tool."}
   ;; work that outlives the turn (RFC-023)
   :todo-slug {:type "string" :default nil :family :tools
               :doc "The checklist a run continues instead of planning a new one (loops/plan-act-eval.edn)."}
   :todos? {:type "boolean" :default true :family :tools
            :doc "Offer todo$* — a checklist under ~/.brainyard/projects/<slug>/todos that survives the turn that wrote it."}
   ;; checking a loop before running it (RFC-022)
   :loops? {:type "boolean" :default true :family :tools
            :doc "Offer loop$* — check, inspect and edit a behavior-tree loop without running it. A file's :flows?, its name before byj-6b9o, is read as it."}
   ;; measuring and tuning predictors (RFC-021)
   :programs? {:type "boolean" :default true :family :tools
               :doc "Offer program$* — measure a predictor on a dataset and propose demos. Accepting a proposal stays a CLI action."}
   :agent-dir {:type "string" :default nil :family :agents
               :doc "The directory of the agent this turn runs as, its own tools/ and words/ in it (set by its persona)."}
   :parent-trail-k {:type "integer" :default 0 :family :agents
                    :doc "Turns of the CALLER's conversation a subagent is shown. 0 (the default) hands it nothing but its question and :agent-context; an agent that needs the trail asks for it in its own spec (RFC-018)."}
   :task-notify? {:type "boolean" :default true :family :tasks
                  :doc "Park a turn that keeps polling a running task, and tell the agent when a task it left running finishes (RFC-019)."}
   :auto-park-after-polls {:family :tasks :type "integer" :default 2
                           :doc "Polls of one still-running task tolerated in a turn before it is parked. The first is always allowed."}
   :config-write? {:type "boolean" :default true :family :tools
                   :doc "Offer config$set/unset/revert — changing settings from inside a turn. Permission keys are never writable either way (RFC-013)."}
   :event-log? {:type "boolean" :default true :family :logs
                :doc "Append every event to ~/.brainyard/projects/<slug>/logs/events.log — the one record of what happened, written whole: no payload trimmed, no string clipped, so a dataset can be derived from it (RFC-026, RFC-021). Only :agent.llm/chunk is left out, being a second copy of a reply already recorded."}
   :event-log-max-bytes {:family :logs :type "integer" :default 52428800 :doc "Rotate the event log past this size. 50 MiB rather than 10 because the records are now whole prompts and replies — at the old limit a day of real work would roll the log, and with it anything derived from it."}
   :event-log-keep {:family :logs :type "integer" :default 3 :doc "Rotated event logs kept beside the live one."}
   :trajectory-log? {:type "boolean" :default true :family :logs
                     :doc "Append one record per turn to trajectory.edn in the session's folder (byj session path ID): what the turn did, and what it cost (RFC-025)."}
   :prediction-notice-at {:family :loop :type "integer" :default 150 :doc "Say that a predictor has enough prediction records to compile, once per session, when the pool across sessions reaches this. 150 because the split is 60/20/20: brainyard measured its null on TWELVE val examples, 150 is the first pool whose val split (~30) is not the size already known to fail (RFC-021, byj-gly.57)."}
   ;; background tasks (RFC-019)
   :tasks? {:type "boolean" :default true :family :tasks
            :doc "Offer task$* and let a slow tool call detach into a background task."}
   :fast-eval-timeout-ms {:family :tools :type "integer" :default 30000
                          :doc "How long a tool call may run inline before it becomes a background task. 0 disables detaching."}
   :auto-background-timeout-ms {:family :tasks :type "integer" :default 180000
                                :doc "Total time a call may run before the model is handed a marker. Past :fast-eval-timeout-ms it is already a task; this is when the caller stops waiting for it."}
   :task-timeout-ms {:family :tasks :type "integer" :default 600000 :doc "Default deadline for a background job: a task$run job's from its start, and a call that went to the background by itself gets as long past :auto-background-timeout-ms (bash's default kill is that sum, never under 600000), so a job sent to the background on purpose lives as long as one that went there by itself (byj-jyyo; brainyard's is 120000)."}
   :max-wakeups-per-session {:family :tasks :type "integer" :default 20 :doc "Turns one session may park on a task."}
   :max-task-output-chars {:family :tasks :type "integer" :default 30000 :doc "Cap on a task's captured output."}
   :task-retention-count {:family :tasks :type "integer" :default 100 :doc "Task directories kept, whatever their age."}
   :task-retention-days {:family :tasks :type "integer" :default 7 :doc "Task directories older than this may be pruned."}
   :builtin-hooks? {:type "boolean" :default true :family :hooks :doc "Install the built-in hooks, including the loop guard and the permission gates."}
   :hook-authoring? {:type "boolean" :default true :family :hooks :doc "Offer the hook$* commands."}
   :enable-user-hooks {:type "boolean" :default true :family :hooks :doc "Kill-switch for firing user hooks; the files stay on disk."}
   :permission-mode {:type "keyword" :default :auto :family :permissions :loosens [:deny-by-default :ask-each-time :auto :auto-approve :bypass]
                     :enum [:auto :auto-approve :ask-each-time :deny-by-default :bypass]
                     :doc ":auto-approve | :ask-each-time | :deny-by-default | :auto (approve in a container; else, where a gate would ask, the auto-mode classifier decides and asks only where the person's yes is needed) | :bypass (nobody is asked anything, for automation at the person's own risk; what is refused outright still is; a person sets it with --permission-mode, the environment or shift+tab, never a file)."}
   :tool-approval-patterns {:type "vector" :default [] :merge :union :family :permissions :loosens :removed :doc "Tool-name globs needing permission."}
   :claude-command {:type "string" :default "claude" :family :tools
                    :doc "The Claude Code CLI the agent page starts and resumes Claude Code sessions with (byj-gly.287.3, RFC-033)."}
   :codex-command {:type "string" :default "codex" :family :tools
                   :doc "The Codex CLI the agent page starts and resumes Codex sessions with (byj-gly.430.4, RFC-049)."}
   :claude-tools? {:type "boolean" :default false :family :agents
                   :doc "Register the claude$* commands, which drive Claude Code sessions (RFC-039). agent$claude's own config turns them on for its turn; off elsewhere, so no other turn pays for them."}
   :project-instruction-paths {:type "vector" :default ["AGENTS.md" "CLAUDE.md"] :family :context
                               :doc "The project's instruction files put in every turn's prompt under ## Project Instructions, in this order — brainyard's :reference-artifact-paths, renamed to match :user-instruction-paths; AGENTS.md first here, where brainyard lists CLAUDE.md first. Resolved against the project dir then the working dir; one reached two ways (a CLAUDE.md that is @AGENTS.md, a symlink) is shown once. [] turns it off (RFC-040)."}
   :user-instruction-paths {:type "vector" :default ["~/.brainyard/AGENTS.md"] :family :context
                            :doc "The person's own instruction files, for every project, under ## User Instructions after the project's — ~/.brainyard/AGENTS.md, which replaces brainyard's ~/.brainyard/BRAINYARD.md. Add ~/.claude/CLAUDE.md or ~/.codex/AGENTS.md to share another tool's; relative paths are against home. [] turns it off (RFC-040)."}
   :user-instructions-max-chars {:type "integer" :default 8192 :family :context
                                 :doc "How many characters of the person's own instruction files a prompt carries: a budget of their own, so a project's never pushes them out."}
   :project-instructions-max-chars {:type "integer" :default 32768 :family :context
                                    :doc "How many characters of the project's instruction files (:project-instruction-paths) a prompt carries, across all of them, in order — Codex's 32 KiB. A file past what is left is cut at its last heading before the limit, with where the rest is (RFC-040)."}
   :profile-in-prompt? {:type "boolean" :default true :family :context
                        :doc "Put the project's profile (.brainyard/profile.edn) in every turn's prompt as ## This project's profile, after ## Project Instructions, rendered from the data; AGENTS.md's marked profile block is then left out of the quoted file, so it is said once (RFC-073, byj-hui6). false leaves the profile to AGENTS.md's block."}
   :agents-md-profile? {:type "boolean" :default false :family :context
                        :doc "Have /init and profile$edit put brainyard's blocks in AGENTS.md -- the profile's block and Working here with brainyard -- where it has none. Off, AGENTS.md gets only the project's own drafted section, and a block already there is kept current; byj reads the profile from the data (:profile-in-prompt?) and says the rest in its own prompt."}
   :drive-tools? {:type "boolean" :default false :family :agents
                  :doc "Register the drive$* commands, which /drive's loop works a project's goal with (RFC-073). agent$drive's own config turns them on for its turn; off elsewhere."}
   :bd-path {:type "string" :default nil :family :agents
             :doc "The PATH /drive looks bd up on; the process's PATH when unset. A test points it at a stand-in."}
   :gh-path {:type "string" :default nil :family :agents
             :doc "The PATH /drive looks gh up on, for a profile that keeps its issues in GitHub; the process's PATH when unset. A test points it at a stand-in."}
   :drive-max-steps {:type "integer" :default 20 :family :agents
                     :doc "How many steps — a bead's turn, or a retry of one — one /drive run takes at most, whatever the profile's own limits (RFC-073)."}
   :drive-bead-attempts {:type "integer" :default 3 :family :agents
                         :doc "How many turns one bead gets in a /drive run: one judged unfinished after its last is set aside for the person — its claim released, labelled human, which /drive passes over — and the run goes on to the next ready bead (RFC-073, byj-dw0)."}
   :workflow-tools? {:type "boolean" :default false :family :agents
                     :doc "Register the workflow$* commands, which keep and run the project's workflows (.brainyard/deps.edn's :workflows, RFC-076). agent$workflow's own config turns them on for its turn; off elsewhere."}
   :workflow-max-steps {:type "integer" :default 30 :family :agents
                        :doc "How many stage turns — a stage, or another go at one — one /workflow run takes at most, whatever the profile's own limits (RFC-076)."}
   :workflow-stage-attempts {:type "integer" :default 3 :family :agents
                             :doc "How many turns one stage of a /workflow run gets: one its master judges unfinished after its last ends the run, for the person (RFC-076)."}
   :workflow-leader-answers? {:type "boolean" :default false :family :agents
                              :doc "A session that runs a /workflow answers its judge's ask in its person's place — a stage the judge, by the workflow's master role, decided needs the person: the predictor workflow/answer-ask, on this session's model, shown what its person asked for, the stage's brief and what the profile holds for the person, answers the question — the stage goes again on the answer, kept in the run — or leaves it to the person. Only while the stage has a turn left and the run's budget holds. Off: an ask ends the run with its question, as before (RFC-076, byj-xxsu)."}
   :workflow-check-timeout-ms {:type "integer" :default 1800000 :family :agents
                               :doc "How long a /workflow stage's own check — the command its workflow names as the stage's :check — runs after the stage's turn before it is stopped and taken as failed (RFC-076, byj-ijm7); and a delegation's check too (RFC-039, byj-3ob8)."}
   :workflow-stage-timeout-ms {:type "integer" :default 3600000 :family :agents
                               :doc "How long a /workflow run waits for a stage worked in a session of its own — a run in a worktree, or a role whose :session is :own — to answer (RFC-076)."}
   :workflow-master-tell {:type "keyword" :default :end :family :agents
                          :enum [:end :note :turn]
                          :doc "How the session playing a /workflow run's master role — the master's session, which is told and never judges; the run's judge decides each stage — is told how the run goes (RFC-076, byj-cm4.8): :end, its start and handoffs as notes for people only and its end as a turn of its own; :note, all as notes, never a turn; :turn, each a turn of its own."}
   :init-tools? {:type "boolean" :default false :family :agents
                 :doc "Register the init$* commands, which check and prepare a project for brainyard (RFC-040). agent$init's own config turns them on for its turn; off elsewhere."}
   :profile-tools? {:type "boolean" :default true :family :agents
                    :doc "Register profile$edit, which changes the project's profile (.brainyard/profile.edn) as the person asks, on their yes, asked every time (RFC-073, byj-8b3). false leaves the profile to /init and the person."}
   :claude-home {:type "string" :default nil :family :agents
                 :doc "Where Claude Code keeps its sessions; ~/.claude when unset. A test points it at a fixture."}
   :claude-handover-timeout-ms {:type "integer" :default 1800000 :family :agents
                                :doc "How long session$send waits for a live Claude Code session to take a task handed to it and answer — idle first, then its turn (byj-gly.429). session$ask waits :ask-timeout-ms."}
   :codex-tools? {:type "boolean" :default false :family :agents
                  :doc "Register the codex$* commands, which drive Codex sessions (RFC-049). agent$codex's own config turns them on for its turn; off elsewhere."}
   :codex-model {:type "string" :default nil :family :agents
                 :doc "The model agent$codex starts a Codex session with when its plan names none; Codex's own default when unset."}
   :codex-require-sandbox? {:type "boolean" :default false :family :agents
                            :doc "Refuse to delegate to Codex (agent$codex) where Codex's own sandbox cannot start — Linux without unprivileged user namespaces, a container such as a Share machine — rather than run the session unsandboxed with the publish guard alone between it and a push, which it does by default and says (RFC-049 decision 7, byj-1wv.62.12)."}
   :codex-max-rounds {:type "integer" :default 8 :family :agents
                      :doc "How many of a Codex session's turns agent$codex waits out and judges before it stops (byj-gly.430.6)."}
   :codex-max-cost-usd {:type "number" :default 5.0 :family :agents
                        :doc "What one agent$codex delegation may spend, priced from prices.edn's :openai rates, before it stops to ask a person; a model the table does not price is never over (byj-gly.430.7)."}
   :codex-turn-timeout-ms {:type "integer" :default 1800000 :family :agents
                           :doc "How long agent$codex waits for one of a Codex session's turns to end."}
   :codex-settle-ms {:type "integer" :default 1500 :family :agents
                     :doc "How long a Codex session agent$codex waits on must stay idle before its turn counts as over."}
   :codex-home {:type "string" :default nil :family :agents
                :doc "Where Codex keeps its state; $CODEX_HOME, else ~/.codex, when unset (RFC-049). A test points it at a fixture."}
   :codex-handover-timeout-ms {:type "integer" :default 1800000 :family :agents
                               :doc "How long session$send waits for a live Codex session to take a task handed to it and answer — idle first, then its turn (byj-gly.430.5)."}
   :claude-permission-mode {:type "string" :default "auto" :family :agents
                            :doc "The --permission-mode agent$claude starts a Claude Code session with (RFC-039). auto, so its classifier passes routine commands that acceptEdits sent to the person one dialog at a time (byj-gly.290.9); pushing stays out of the session either way, by its deny rules and publish guard, unless the task tells it to publish (byj-gly.307). On a model with no auto mode, accept edits. bypassPermissions asks nothing and refuses nothing but the push: for a sandboxed machine; Claude Code's warning on starting in it is the person's to accept."}
   :claude-usage {:type "string" :default "auto" :family :agents
                  :doc "Whether /usage and the status line show the Claude Code subscription's windows (session, weekly, per model), read from Claude Code's own OAuth token, read-only, at api.anthropic.com/api/oauth/usage — not a public interface, so any failure reads as unknown (byj-gly.324). auto: when the session runs on the claude-code provider; on; off. /doctor shows them whatever this says."}
   :claude-model {:type "string" :default nil :family :agents
                  :doc "The model a Claude Code session agent$claude starts is given when its plan names none (claude/plan's :model), e.g. \"sonnet\". Unset: Claude Code's own default, which is the account's (byj-gly.320)."}
   :claude-settings {:type "string" :default nil :family :agents
                     :doc "A --settings file or JSON agent$claude starts a Claude Code session with, e.g. one that sets byj's gates as its PreToolUse hook (byj hook claude-settings, RFC-012)."}
   :claude-max-rounds {:type "integer" :default 8 :family :agents
                       :doc "How many of a Claude Code session's turns agent$claude watches and guides before it reports back (RFC-039)."}
   :claude-turn-timeout-ms {:type "integer" :default 1800000 :family :agents
                            :doc "How long agent$claude waits for one turn of a Claude Code session before it reports it still running."}
   :claude-settle-ms {:type "integer" :default 1500 :family :agents
                      :doc "How long a Claude Code session agent$claude waits on must stay idle before its turn counts as over."}
   :claude-allow {:type "vector" :default [] :family :agents
                  :doc "More commands a delegated Claude Code session may run without asking, as Claude Code permission rules — the project's test command, say: [\"Bash(python3 -m unittest:*)\"] (byj-gly.292, RFC-039)."}
   :claude-allow-defaults? {:type "boolean" :default true :family :agents
                            :doc "Allow a delegated session the shipped read-only and local commands (resources/brainyard/claude/allow.edn). Off: only :claude-allow."}
   :claude-attribution? {:type "boolean" :default false :family :agents
                         :doc "Let a delegated Claude Code session add its own attribution to commits and pull requests (a Co-Authored-By trailer, a generated-with line). Off: its settings hide it (claude-agent/no-attribution, byj-gly.308), unless :claude-settings sets attribution itself."}
   :claude-git-remote {:type "string" :default "origin" :family :agents
                       :doc "The remote a finished delegation's branch is pushed to: in the commands claude$handoff gives its caller, and the remote-tracking ref it checks when the session published (RFC-039, byj-gly.307)."}
   :claude-gh-command {:type "string" :default "gh" :family :agents
                       :doc "The GitHub CLI claude$handoff finds a delegation's pull request with, and names in the command that opens it."}
   :claude-bd-command {:type "string" :default "bd" :family :agents
                       :doc "The beads CLI a delegation's outcome is noted on its bead with (claude$finish)."}
   :claude-max-cost-usd {:type "number" :default 5.0 :family :agents
                         :doc "What a delegation to Claude Code may cost, priced from its transcript, before agent$claude stops guiding it and asks."}
   :auto-mode-classifier? {:type "boolean" :default true :family :permissions :loosens :on
                           :doc "In :auto outside a container, where a gate would ask, a classifier (predictor permission/classify) decides first: allow runs the call, block refuses it with a reason, ask puts it to the person. Off: :auto asks, as brainyard's does."}
   :auto-mode-classifier-lm {:type "string" :default nil :family :permissions :loosens :never
                             :doc "The model the auto-mode classifier asks, as provider/model. Unset: the session's standard-tier model — what :agent-lm-tiers names for :standard, else the standard model of the session's own provider (claude-code's sonnet, codex's gpt-5.6-terra) — and the session's own model where there is none or it fails (byj-2l3b). One named here is the only one asked."}
   :auto-mode-classifier-timeout-ms {:type "integer" :default 20000 :family :permissions :loosens :never
                                     :doc "How long the auto-mode classifier may take over one call, its retries included, before the call is put to the person as one it could not check; never allowed for it. 0 waits as long as the model's own call does (byj-2l3b)."}
   :auto-mode-classify-every-command? {:type "boolean" :default true :family :permissions :loosens :off
                                       :doc "In :auto, classify every command a tool runs, not only those :bash-ask-commands names — measured: the list missed every dangerous command it does not name (python -c, : > file, curl | sh, npm publish), the classifier none (byj-gly.285.3). Costs a classifier call per new command line in a request. Off: only the list's commands."}
   :auto-mode-held-by-request? {:type "boolean" :default true :family :permissions :loosens :on
                                :doc "In :auto and :auto-approve, a call the project's profile holds for the person (:ask) runs unasked when the person's own words asked for this very action — a push after 'push the commits' — as the auto-mode classifier judges; anything else is asked as before. Off: a held call is always asked (byj-jnnb, byj-69hc). :ask-each-time asks it every time."}
   :auto-mode-on-unsure {:type "keyword" :default :ask :family :permissions :loosens [:deny :ask] :enum [:ask :deny]
                         :doc "What :auto does when the classifier leaves a call to the person, or fails: :ask the person (headless: refuse), or :deny."}
   :tool-allow-tools {:type "vector" :default [] :family :permissions :loosens :added :doc "Tool-name globs exempt from the approval patterns."}
   :tool-deny-tools {:type "vector" :default [] :merge :union :family :permissions :loosens :removed :doc "Tool-name globs always refused."}
   :tool-ask-effects {:type "set" :merge :union :default #{:share/publish :terminal/input :editor/eval :editor/execute :mcp/write :session/other-project :team/routine} :family :permissions :loosens :removed
                      :doc "Effects needing permission, e.g. #{:process}. The default asks before a share is started (:share/publish: share$start, byj-gly.362.2), before typing into a terminal program (:terminal/input: terminal$send, byj-gly.417, which in a shell runs commands), before code is run in the person's Emacs (:editor/eval: emacs$eval; :editor/execute: emacs$org-execute, RFC-067) before an MCP tool its server does not say is read-only is called (:mcp/write, as brainyard's MCP gate asks; byj-n3nj) before a session's work is handed to, asked of or cancelled in a session of another project (:session/other-project: session$send, session$ask, session$cancel, byj-cczg) and before a leader sets or changes an assistant's routine (:team/routine: schedule$* with :member, byj-p5x0) — :tool-allow-tools [\"mcp$<server>$<tool>\"] lets one through, as brainyard's :mcp-allow-tools does; a set given here replaces it, so keep those in it to go on being asked."}
   :bash-ask-commands {:type "vector" :family :permissions :loosens :removed
                       :default ["rm *" "rmdir *" "unlink *" "mv *" "dd *" "shred *" "truncate *" "mkfs*"
                                 "find * -delete*" "find * -exec rm *" "xargs rm*"
                                 "git push*" "git reset --hard*" "git clean *" "git checkout -- *" "git restore *"
                                 "git branch -D *" "git stash drop*" "git stash clear*"
                                 "chmod *" "chown *" "sudo *" "kill *" "killall *" "pkill *"
                                 "byj-share start*" "byj-share exec*" "byj-share record*" "byj-share run*"]
                       :doc "Command shapes that could destroy or change things, as globs over one command of a line (its words, past VAR=value): a matching command is asked about even inside the allowed directories — in :auto, the classifier decides (byj-gly.285.4). [] asks about none."}
   :bash-allow-commands {:type "vector" :default [] :family :permissions :loosens :only
                         :doc "Programs a command line may run, as globs over each command's program; an entry of several words names a program's subcommands (\"git diff\" allows git diff and its arguments). Empty means anything. Not a sandbox: a line that cannot be segmented is refused."}
   :bash-deny-commands {:type "vector" :default [] :family :permissions :loosens :removed
                        :doc "Globs refused anywhere in a command line, whatever the mode."}
   :tool-deny-effects {:type "set" :merge :union :default #{} :family :permissions :loosens :removed :doc "Effects always refused."}
   :working-dir {:family :paths :type "string" :default "." :doc "Directory tools resolve relative paths against."}
   :project-dir {:family :paths :type "string" :default nil
                 :doc "Root of the project: where .brainyard/ lives. Unset means the git root above the working dir, else the working dir (BY_PROJECT_DIR overrides)."}
   :allowed-dirs {:type "vector" :default nil :family :permissions :loosens :added
                  :doc "Directories a tool may read and write, beyond the working dir. Unset means /tmp, the system temp dir, the working dir and ~/.brainyard. The system temp dir is $TMPDIR — on macOS a per-user /var/folders/…/T/, where programs put temporary files rather than /tmp."}
   :denied-paths {:type "vector" :merge :union :family :permissions :loosens :removed
                  :default ["~/.brainyard/share/credentials" "~/.brainyard/.env" "~/.claude/.credentials.json" "~/.claude/settings.json"
                            "~/.claude/settings.local.json" "~/.codex/auth.json" "~/.config/byj-exam" "~/.ssh" "~/.aws"
                            "~/.netrc" "~/.config/gh/hosts.yml" "~/.docker/config.json"
                            "~/.google_workspace_mcp" "~/Library/Application Support/ms-365-mcp-server"
                            "~/.config/ms-365-mcp-server"]
                  :doc "Files and directories no path tool reads or writes, in any mode, nor names a directory holding while one is there: a person's logins and keys (byj-1wv.115.40), the connections the agent builder keeps among them (byj-1wv.115.44). ~ is the home. A shell's arguments are not paths the gate sees."}
   :project-homes-shared? {:type "boolean" :default false :family :permissions :loosens :on
                           :doc "Another project's folder in ~/.brainyard/projects — its sessions, transcripts, tasks, logs, delegations' records, workflow runs and worktrees — is open to this project's tools, but for its .env, .secrets.env and sessions.env/, which no tool reaches. Off, a tool reaches its own project's folder only (and a main checkout's, its worktrees'): a path in another's, or one holding them all, is refused; the registry's records of where each project is stay readable (RFC-016)."}
   :path-permission? {:type "boolean" :default true :family :permissions :loosens :off
                      :doc "Check the paths a tool is given against :allowed-dirs, asking or refusing when they fall outside."}
   :predictor-roots {:family :paths :type "vector" :default nil :doc "Directories searched for predictor specs; derived from the working dir when unset."}
   :params-roots {:family :paths :type "vector" :default nil :doc "Directories searched for predictor params; derived from the working dir when unset."}})

(def config-keys (set (keys config-items)))

(def defaults
  "Every key's declared default — what `agent/default-config` used to hold."
  (into {} (for [[k {:keys [default]}] config-items] [k default])))

;; ============================================================================
;; Coercion and validation
;; ============================================================================

(defn coerce
  "A string (from the environment) as the declared type; the string itself when
  it will not parse, as brainyard's `coerce-value` does."
  [type v]
  (if-not (string? v)
    v
    (let [s (str/trim v)]
      (case type
        "integer" (or (parse-long s) v)
        "number" (or (parse-double s) v)
        "boolean" (cond (contains? #{"true" "yes" "1"} (str/lower-case s)) true
                        (contains? #{"false" "no" "0"} (str/lower-case s)) false
                        :else v)
        "keyword" (keyword (str/replace s #"^:" ""))
        ;; `a,b,c`, or one vector written out as /config's editor puts it in
        ;; the line (its :edit is pr-str): `["a" "b"]`, `[:forms]`, `[]` the
        ;; empty one. A bare symbol is its name. Anything else is split on
        ;; commas, as before (byj-ukr3).
        "vector" (let [forms (when (str/starts-with? s "[")
                               (try (edn/read-string (str "[" s "\n]")) (catch Throwable _ nil)))]
                   (if (and (= 1 (count forms)) (vector? (first forms)))
                     (mapv #(if (symbol? %) (str %) %) (first forms))
                     (vec (remove str/blank? (map str/trim (str/split s #","))))))
        ;; `a,b,c`, or the set written out: `#{}` (or `[]`) is the empty set,
        ;; which a blank value cannot say — `/config KEY` with nothing after
        ;; it reports the key (byj-vnec)
        "set" (if (re-find #"^(#\{|\[)" s)
                (let [form (try (edn/read-string s) (catch Throwable _ nil))]
                  (if (coll? form)
                    (set (map #(if (keyword? %) % (keyword (str/replace (str %) #"^:" ""))) form))
                    v))
                (set (map #(keyword (str/replace % #"^:" ""))
                          (remove str/blank? (map str/trim (str/split s #","))))))
        ;; one map, read whole, or the string itself: read alone, the first
        ;; form of `just a string` was the symbol `just`, and the refusal
        ;; said "got just" of a value nobody gave (byj-ob0)
        "object" (let [forms (try (edn/read-string (str "[" s "\n]")) (catch Throwable _ nil))]
                   (if (and (= 1 (count forms)) (or (map? (first forms)) (nil? (first forms))))
                     (first forms)
                     v))
        v))))

(defn from-json
  "Overrides that arrived as JSON — an SDK client's (RFC-053) — as the
  declared types: a keyword key's string a keyword, a set key's array a set
  of keywords, a string where a number or a boolean is declared coerced as
  the environment's is. A key nobody declares is kept, for `load-config` to
  drop as it drops any."
  [m]
  (into {} (for [[k v] m
                 :let [k (keyword (str/replace (name k) #"^:" ""))
                       type (get-in config-items [k :type])]]
             [k (cond
                  (and (= "set" type) (sequential? v)) (set (map #(if (string? %) (keyword (str/replace % #"^:" "")) %) v))
                  (and (= "keyword" type) (string? v)) (keyword (str/replace v #"^:" ""))
                  :else (coerce type v))])))

(defn key-schema
  "The malli schema a key's value is held to, from its declared `:type` and,
  for a key that names its values, its `:enum` (byj-gly.204). An unknown type
  accepts anything, as brainyard's `valid-config-value?` does."
  [k]
  (let [{:keys [type enum] low :min} (get config-items k)]
    (if enum
      (into [:enum] enum)
      (case type
        "integer" (if low [:int {:min low}] :int)
        "number" number?
        "boolean" :boolean
        "keyword" :keyword
        "string" :string
        "vector" [:maybe [:sequential :any]]
        "set" [:or [:set :any] [:sequential :any]]
        "object" [:maybe :map]
        :any))))

(def ^:private validator
  (memoize (fn [k] (m/validator (key-schema k)))))

(defn valid?
  "Is `v` a value the key's schema accepts?"
  [k v]
  ((validator k) v))

(defn value-problem
  "What is wrong with `v` for key `k`, as one line — `:output-style should be
  either :default, :concise or :explanatory` — or nil when it is right."
  [k v]
  (when-let [ps (schema/explain-problems [:map [k (key-schema k)]] {k v})]
    (str/replace (first ps) (str "`" (name k) "`") (str k))))

(def output-styles
  "What each `:output-style` shows, as the display level every viewer reads
  (`:display-box`, RFC-004): default the answer and its tool calls, concise the
  answer alone, explanatory every event's payload too."
  {:default :normal :concise :quiet :explanatory :debug})

(def shown-keys
  "The config keys that put more on the full-screen renderer's screen, each
  with what it shows (`:shown-box`, RFC-028). `:show-recap?` is also whether a
  recap is asked for at all (`:session/recap?`, byj-cbxo)."
  {:show-usage? :usage :show-tips? :tips :show-recap? :recap
   :show-next-user-prompt? :next-user-prompt})

(defn shown
  "What `config` puts on the screen beside the conversation: a set of
  `shown-keys`' values."
  [config]
  (set (for [[k what] shown-keys :when (true? (get config k))] what)))

(defn stream-where-watched
  "`config` with `:stream?` on when no layer set it and someone watches the
  run's replies being written — a session, an ACP client, a one-shot run
  under -v — `watched?` (byj-2m9.5). Streaming changes what is shown, never
  the reply, so it is worth a curl per call only there. Set in a file, by
  the caller or in the environment (`sources`, `load-config`'s), it is
  obeyed as set, -v or not."
  [config sources watched?]
  (cond-> config
    (and watched? (contains? #{nil :default} (get sources :stream?))) (assoc :stream? true)))

(defn display-level
  "The display level a run starts at: `-v`'s narrating turn when asked for,
  else what `:output-style` names."
  [config verbose?]
  (if verbose? :verbose (get output-styles (:output-style config) :normal)))

;; ============================================================================
;; Files
;; ============================================================================

(defn find-git-root
  "The nearest directory at or above `dir` holding `.git` — brainyard's
  `find-git-root`, which requires a `.git` DIRECTORY; a worktree's `.git` file
  counts here too (divergence `project-root-git-walk`)."
  [dir]
  (loop [d (.getAbsoluteFile (io/file (or dir ".")))]
    (when d
      (if (.exists (io/file d ".git")) (.getPath d) (recur (.getParentFile d))))))

(defn canonical-dir
  "A directory as an absolute, canonical path — no `.`, no `..`, no symlink.

  Every directory this layer hands on is one of these, because they are
  compared and they are STORED. A session snapshot that said `:working-dir \".\"`
  restored to wherever the next process happened to be started (RFC-016), and a
  path ending `/.` defeats the prefix tests the permission gate and the pruner
  do (`under?`, `delete-tree!`). Nil stays nil; a path that cannot be
  canonicalised — a directory that does not exist yet — falls back to absolute,
  which is still restorable."
  [d]
  (when (and d (not (str/blank? (str d))))
    (let [f (io/file (str d))]
      (try (.getCanonicalPath f) (catch Throwable _ (.getAbsolutePath f))))))

(def project-shared-entries
  "What a project's `.brainyard/` holds that its repository shares (RFC-016's
  second revision): what a person or `/init` writes there, never what a run
  leaves, which is kept in the project's folder of the registry."
  #{"config.edn" "profile.edn" "deps.edn" "AGENTS.md" "BRAINYARD.md" ".env"
    "agents" "commands" "skills" "hooks" "tools" "programs" "predictors"
    "loops" "mcp" "analytics.edn" "prices.edn" "terminal.edn" "emacs"})

(declare user-home)

(defn- byj-homes
  "The directories whose `.brainyard/` is byj's home, not a project's: the
  person's, and one the registry was given (a test run's)."
  []
  (set (keep #(some-> % str not-empty io/file .getCanonicalPath)
             [(System/getenv "HOME") (System/getProperty "brainyard.projects-home")
              (System/getenv "BY_PROJECTS_HOME") (user-home)])))

(defn find-brainyard-root
  "The nearest directory at or above `dir` whose `.brainyard/` holds
  something a repository shares (`project-shared-entries`), or nil: a
  project outside git, run from a subdirectory of it, is one project
  (RFC-016's second revision, S2; divergence `project-root-brainyard-walk`).
  A `.brainyard/` holding only what an older byj's run left there
  (`sessions/`, `logs/`) marks nothing, nor byj's own home's."
  [dir]
  (let [homes (byj-homes)]
    (loop [d (some-> (io/file (or dir ".")) .getAbsoluteFile)]
      (when d
        (let [b (io/file d ".brainyard")]
          (if (and (.isDirectory b)
                   (not (homes (.getCanonicalPath d)))
                   (some #(project-shared-entries (.getName ^java.io.File %)) (or (.listFiles b) [])))
            (.getPath d)
            (recur (.getParentFile d))))))))

(defn resolve-project-dir
  "brainyard's `resolve-project-dir`: an explicit project dir, else the git root
  above the working dir, else — byj's (S2) — the nearest directory above it
  whose `.brainyard/` the project shares (`find-brainyard-root`), else the
  working dir itself. Always canonical."
  [working-dir explicit]
  (canonical-dir (or explicit (find-git-root working-dir) (find-brainyard-root working-dir)
                     (or working-dir "."))))

(defn default-allowed-dirs
  "brainyard's `default-allowed-dirs`: /tmp, the system temp dir, the project
  dir and the user's ~/.brainyard."
  [project-dir]
  (->> ["/tmp" (System/getProperty "java.io.tmpdir") (or project-dir ".")
        (some-> (System/getenv "HOME") (str "/.brainyard"))]
       (remove nil?) distinct vec))

(defn config-file [dir] (io/file dir ".brainyard" "config.edn"))

(defn user-home
  "The folder whose `.brainyard/config.edn` is the person's own config: the
  `brainyard.user-home` property, else — in a process a test started — the
  environment's `BY_USER_HOME`, both a test run's empty home, so no test reads
  the person's servers, hooks or model (byj-tazd: a byj a test started
  launched the person's MCP servers, whose output hid its prompt), as
  `projects/projects-root` keeps the registry; else $HOME."
  []
  (or (not-empty (System/getProperty "brainyard.user-home"))
      (not-empty (System/getenv "BY_USER_HOME"))
      (System/getenv "HOME")))

(defn local-config-file
  "The person's own config for `project-dir`'s project, beside what else is
  theirs alone in its folder of the home: `<project-home>/config.edn`, a
  linked worktree's its main checkout's (`projects/own-home`). Over the
  project's `.brainyard/config.edn`, which the repository shares, and never
  committed: a connector of the person's own (byj-1yz3). nil with no
  registry."
  [project-dir]
  (some-> (projects/own-home project-dir) (io/file "config.edn")))

(defn- bridge
  "brainyard's `bridge-permissions-section`: the file's `[:permissions …]`
  section onto flat schema keys."
  [m]
  (cond-> (get-in m [:agent :config] {})
    (contains? (:permissions m) :mode) (assoc :permission-mode (get-in m [:permissions :mode]))
    (contains? (:permissions m) :allowed-dirs) (assoc :allowed-dirs (get-in m [:permissions :allowed-dirs]))))

(defn- misplaced-below
  "The schema keys of the file's map `m` kept in a section that is not theirs,
  as `[[path keys] …]`: beside `[:agent :config]` or a level below it, and in
  another section's `:config`, which is `:agent` misspelled. Such a file ran on
  the defaults and nothing said so (byj-1v78.79). A section byj does not know
  is not named itself: it may be another program's."
  [m]
  (let [known (fn [at x] (when-let [ks (and (map? x) (seq (sort (filter config-keys (keys x)))))] [at (vec ks)]))
        agent (when (map? (:agent m)) (dissoc (:agent m) :config))]
    (vec (keep identity
               (concat [(known [:agent] agent)]
                       (for [[k x] agent] (known [:agent k] x))
                       (for [[k x] (dissoc m :agent) :when (and (map? x) (not (config-keys k)))]
                         (known [k :config] (:config x))))))))

(def renamed-keys
  "Keys byj renamed, old to new: a config file that still says the old one
  is read as the new one, which wins when both are there, and told so
  (`:renamed`). `:flows?` became `:loops?` when flow$* became loop$*
  (byj-6b9o); `:enable-input-suggestions` and `:recap?` are named as the
  rest of what /show shows (byj-cjoy, byj-y9wn); `:max-refinements`,
  brainyard's, also turned the refinements on (`rename-old-keys`, byj-oji7)."
  {:flows? :loops?
   :max-refinements :max-loop-refinements
   :enable-input-suggestions :show-next-user-prompt?
   :recap? :show-recap?})

(defn- renamed-to
  "What an old key is now, in words: `:max-refinements` was a switch too."
  [k]
  (str (renamed-keys k) (when (= :max-refinements k) ", with :enable-loop-refinements to turn it on")))

(defn- rename-old-keys
  "`m` with its old keys under their new names. An old `:max-refinements` was
  the switch as well as the count, so it says `:enable-loop-refinements` too,
  above 0 or not, unless the file says that itself: a file that had turned
  the refinements on, or a layer's off, still does."
  [m]
  (reduce-kv (fn [m old new]
               (if (contains? m old)
                 (cond-> (dissoc m old) (not (contains? m new)) (assoc new (get m old)))
                 m))
             (let [n (:max-refinements m)]
               (cond-> m
                 (and (integer? n) (not (contains? m :enable-loop-refinements)))
                 (assoc :enable-loop-refinements (pos? n))))
             renamed-keys))

(defn declared-keys
  "The keys other programs say they keep in config.edn's `[:agent :config]`
  (byj-ahf.21): each `<user-dir>/.brainyard/config-keys/<program>.edn`, a map
  whose `:keys` names them, as a program that reads the same files installs
  it (Share's `byj-share setup`). byj neither reads nor checks those keys; it
  only stops calling them unknown. An unreadable declaration declares nothing."
  [user-dir]
  (let [d (when user-dir (io/file (str user-dir) ".brainyard" "config-keys"))]
    (into #{} (for [f (sort-by #(.getName ^java.io.File %) (or (some-> d .listFiles) []))
                    :when (str/ends-with? (.getName ^java.io.File f) ".edn")
                    :let [m (try (edn/read-string (slurp f)) (catch Throwable _ nil))]
                    k (when (map? m) (:keys m))
                    :when (keyword? k)]
                k))))

(defn file-problem
  "What keeps value `v` of key `k` out of a config file, as one line, or nil:
  a value of the wrong type, or `:permission-mode :bypass`, which a person
  chooses for a run (a flag, the process's environment, an SDK client) and no
  file does: a repository shares its config, and an agent's tools can write
  the person's own (byj-br8z)."
  [k v]
  (cond (and (= :permission-mode k) (= :bypass v))
        (str ":permission-mode :bypass is chosen for a run, with --permission-mode bypass or " (env-name k)
             " in the environment, never in a file")
        (not (valid? k v)) (or (value-problem k v) (str k " has a wrong value"))))

(defn read-file
  "One config.edn as {:config {k v} :problems [...] :issues [...]} — never
  throws. Unknown keys, schema keys at the top level (brainyard's
  `::misplaced-config-keys`) and values of the wrong type are reported and
  dropped; a key another program declares (`others`, `declared-keys`) is
  dropped unreported; a key byj renamed (`renamed-keys`) is read under its
  new name, and reported. `:problems` says each in words; `:issues` says the same
  as data, a key at a time — `{:file :kind :key :message}`, `:kind` one of
  `:unreadable`, `:not-a-map`, `:misplaced`, `:renamed`, `:unknown`, `:wrong-value` and
  `:key` nil for a file that does not read — for `byj config --json`
  (byj-d9q)."
  [^java.io.File f & [others]]
  (if-not (.isFile f)
    {:config {} :problems [] :issues []}
    (let [path (.getPath f)
          m (try (edn/read-string (slurp f)) (catch Throwable e {::unreadable (ex-message e)}))
          issue (fn [kind k message] {:file path :kind kind :key k :message message})]
      (cond
        (::unreadable m) {:config {} :problems [(str path ": unreadable EDN — " (::unreadable m))]
                          :issues [(issue :unreadable nil (str "unreadable EDN — " (::unreadable m)))]}
        (not (map? m)) {:config {} :problems [(str path ": expected a map")]
                        :issues [(issue :not-a-map nil "expected a map")]}
        :else
        (let [said (bridge m)
              renamed (sort (filter #(contains? said %) (keys renamed-keys)))
              declared (rename-old-keys said)
              misplaced (sort (filter config-keys (keys m)))
              elsewhere (misplaced-below m)
              unknown (sort (remove #(or (config-keys %) (contains? others %)) (keys declared)))
              bad (sort (for [[k v] declared :when (and (config-keys k) (file-problem k v))] k))]
          {:config (into {} (for [[k v] declared :when (and (config-keys k) (not (file-problem k v)))] [k v]))
           :problems (cond-> []
                       (seq misplaced) (conj (str path ": " (str/join ", " misplaced)
                                                  (if (next misplaced) " belong" " belongs")
                                                  " under [:agent :config] — ignored"))
                       (seq elsewhere) (into (for [[at ks] elsewhere]
                                               (str path ": " (str/join ", " ks)
                                                    (if (next ks) " belong" " belongs")
                                                    " under [:agent :config], not " at " — ignored")))
                       (seq renamed) (conj (str path ": " (str/join ", " (for [k renamed] (str k " is now " (renamed-to k))))
                                                " — read as it"))
                       (seq unknown) (conj (str path ": unknown keys ignored: " (str/join ", " unknown)))
                       (seq bad) (conj (str path ": wrong value, ignored: "
                                            (str/join "; " (for [k bad] (file-problem k (get declared k)))))))
           :issues (vec (concat
                         (for [k misplaced] (issue :misplaced k "belongs under [:agent :config] — ignored"))
                         (for [[at ks] elsewhere k ks]
                           (issue :misplaced k (str "belongs under [:agent :config], not " at " — ignored")))
                         (for [k renamed] (issue :renamed k (str "now " (renamed-to k) ", read as it")))
                         (for [k unknown] (issue :unknown k "unknown key, ignored"))
                         (for [k bad] (issue :wrong-value k (str "wrong value, ignored: " (file-problem k (get declared k)))))))})))))

;; ============================================================================
;; Resolution
;; ============================================================================

(defn env-layer
  "Schema keys set in the environment, coerced by their declared type.
  `env-fn` is (fn [name]) → string or nil — the CLI's, so a .env value counts."
  [env-fn]
  (into {} (for [k (sort config-keys)
                 :let [v (some-> (env-fn (env-name k)) str/trim not-empty)]
                 :when v]
             [k (coerce (get-in config-items [k :type]) v)])))

(defn env-problems
  "What is wrong with the values `env-layer` read, as `{k line}`: one that is
  not its key's kind is dropped and said, as a file's is (byj-1v78.60)."
  [env]
  (into {} (for [[k v] env :when (not (valid? k v))]
             [k (str (env-name k) " in the environment: wrong value, ignored: "
                     (or (value-problem k v) (str k " has a wrong value")))])))

(def next-session-keys
  "Keys only read when a run STARTS, so a change to one waits for the next
  session: what the front end, the event bus, startup pruning, the model's cache settings and the session loop's own bounds were
  built from, and what names the run itself. Every other key is read as a turn
  goes, and a change applies from the next turn (RFC-013)."
  #{:working-dir :project-dir :session-id :resume
    :enable-mouse :keep-rails?
    :event-log? :event-log-keep :event-log-max-bytes
    :prune-sessions? :keep-sessions :session-ttl-days :keep-ask-records
    :scrollback-max-entries
    :tool-result-rows
    :prompt-cache? :prompt-cache-key :cache-ttl :max-output-tokens
    ;; which model a run asks is settled as it starts (byj-1uqz)
    :mock-when-no-provider?
    ;; not :effort, which is put on the LM in force from the next turn, as a
    ;; /model switch is (byj-fzrc)
    :max-turns})

(defn applies-next-session?
  "Does an edit to `k` in a config file wait for the next session? A key read
  only when a run starts (`next-session-keys`) — and every key of the
  permissions family: `config.edn` sits in the working directory, a file tool
  can write it, and a mode or an allow-list the agent wrote must not govern the
  run that wrote it (byj-gly.226). A person changes the mode mid-run with
  shift+tab."
  [k]
  (boolean (or (contains? next-session-keys k)
               (= :permissions (get-in config-items [k :family])))))

(defn- entries
  "A map-valued key's value with its entry names as strings: one file may
  write {\"github\" …} and another {:github …}, and they name one server."
  [m]
  (into {} (for [[k v] m] [(if (keyword? k) (name k) (str k)) v])))

(defn merge-layer
  "`m` layered over `acc`: a key replaces the one below it, except a key
  whose item says `:merge :entries`, which merges entry by entry and each
  entry's own keys over the one below — and a `:merge :union` key, which
  `load-config` combines across every layer afterwards (`union-keys`). `:mcp-servers` is one: a project that
  adds a server, or disables one, must not have to restate — and copy into a
  committed file — every server, token and all, the user file holds
  (byj-gly.220)."
  [acc m]
  (reduce-kv (fn [acc k v]
               (if (and (= :entries (get-in config-items [k :merge])) (map? v) (map? (get acc k)))
                 (assoc acc k (merge-with (fn [a b] (if (and (map? a) (map? b)) (merge a b) b))
                                          (entries (get acc k)) (entries v)))
                 (assoc acc k v)))
             acc m))

(def union-keys
  "The permission keys that guard: each one the union of every layer that
  sets it, so a later layer — the person's own for a project, a flag, the
  environment — adds a refusal or a question and never takes an earlier
  one's away (byj-4t9n). The default holds only when no layer sets it."
  (set (for [[k {:keys [merge]}] config-items :when (= :union merge)] k)))

(defn- union-of
  "The values `layers` ([label m] pairs, the default's first) give union key
  `k`: every one but the default's that sets it, combined in order, the
  default's when none does; nil when not even it does."
  [layers k]
  (let [set-by (keep (fn [[label m]] (when (and (not= :default label) (contains? m k)) (get m k))) layers)]
    (if (seq set-by)
      (let [d (get-in config-items [k :default])]
        (if (set? d)
          (reduce into #{} (map set set-by))
          (vec (distinct (mapcat seq set-by)))))
      (get (second (first layers)) k))))

(defn value-in-files
  "What config files saying `files` — each one's map, in `load-config`'s order —
  give key `k` in the project at `project-dir`: the union of a guard's
  (`union-keys`), else the last one's, else the default. A flag's and the
  environment's values are the run's, not here."
  [files k project-dir]
  (let [layers (into [[:default defaults]] (map (fn [m] [:file m])) files)
        v (if (contains? union-keys k)
            (union-of layers k)
            (get (reduce merge-layer {} (map second layers)) k))]
    (if (and (= :allowed-dirs k) (nil? v)) (default-allowed-dirs project-dir) v)))

(defn loosens?
  "Does key `k` going from `now` to `then` let the permission gate pass what it
  held? The key's item says which way does (`:loosens`, byj-36u3): `:on` or
  `:off`, a switch turned so; `:added`, an entry a list gains; `:removed`, one
  it loses; `:only`, a list of all that may run, which empty is anything; a
  vector, its values from the strictest; `:never`, neither way."
  [k now then]
  (let [how (get-in config-items [k :loosens])
        gains? (boolean (seq (when (coll? then) (remove (set (when (coll? now) now)) then))))
        loses? (boolean (seq (when (coll? now) (remove (set (when (coll? then) then)) now))))]
    (boolean
     (if (vector? how)
       (let [rank (zipmap how (range))]
         (> (get rank then 0) (get rank now 0)))
       (case how
         :on (and then (not now))
         :off (and now (not then))
         :added gains?
         :removed loses?
         :only (and (seq now) (or (empty? then) gains?))
         nil)))))

(defn load-config
  "The effective config, and where each key came from.

  opts: :working-dir, :overrides (the caller's — CLI flags), :env-fn,
        :user-dir (default `user-home`: $HOME outside a test), :project-dir (default: the git root above
        the working dir, else the working dir).

  → {:config {k v} :sources {k :default|:user|:project|:local|:caller|:env}
     :problems [string] :issues [{:file :kind :key :message}] :files [path]
     :layers {:user {k v} :project {k v} :local {k v}}}

  `:local` is the person's own file for the project, in its folder of the
  home (`local-config-file`, byj-1yz3), over the project's."
  [{:keys [working-dir overrides env-fn user-dir project-dir]
    :or {working-dir "." env-fn (fn [_] nil)}}]
  (let [user-dir (or user-dir (user-home))
        user-file (when user-dir (config-file user-dir))
        project-dir (resolve-project-dir working-dir (or (:project-dir overrides) project-dir))
        project-file (config-file project-dir)
        others (declared-keys user-dir)
        user (if user-file (read-file user-file others) {:config {} :problems [] :issues []})
        ;; the project's own file is not read twice when it is the user's
        project (if (and user-file (= (.getCanonicalPath user-file) (.getCanonicalPath project-file)))
                  {:config {} :problems [] :issues []}
                  (read-file project-file others))
        local-file (try (local-config-file project-dir) (catch Throwable _ nil))
        local (if (and local-file (.isFile local-file)) (read-file local-file others) {:config {} :problems [] :issues []})
        env (env-layer env-fn)
        env-bad (env-problems env)
        env (apply dissoc env (keys env-bad))
        overrides (select-keys overrides config-keys)
        ;; the run's working dir IS the default for the key, so :allowed-dirs
        ;; and the tools resolve against the directory the caller meant
        layers [[:default (assoc defaults
                                 :working-dir (canonical-dir working-dir)
                                 :project-dir project-dir)]
                [:user (:config user)] [:project (:config project)] [:local (:config local)]
                [:caller overrides] [:env env]]]
    {:config (let [c (reduce merge-layer {} (map second layers))
                   ;; a guard combines across the layers (byj-4t9n)
                   c (reduce (fn [c k] (let [v (union-of layers k)] (if (some? v) (assoc c k v) c))) c union-keys)
                   ;; lazy defaults, as brainyard's :default-fn keys are
                   c (assoc c :project-dir (resolve-project-dir (:working-dir c) (:project-dir c)))]
               (cond-> c (nil? (:allowed-dirs c))
                       (assoc :allowed-dirs (default-allowed-dirs (:project-dir c)))))
     :sources (reduce (fn [acc [label m]] (into acc (for [k (keys m)] [k label]))) {} layers)
     :problems (vec (concat (:problems user) (:problems project) (:problems local) (map env-bad (sort (keys env-bad)))))
     ;; the same as data, a key at a time (`read-file`)
     :issues (vec (concat (:issues user) (:issues project) (:issues local)))
     :files (vec (keep (fn [[f r]] (when (and f (.isFile f) (seq (:config r))) (.getPath f)))
                       [[user-file user] [project-file project] [local-file local]]))
     ;; each file's own, for a client that writes one of them whole (byj-1yz3)
     :layers {:user (:config user) :project (:config project) :local (:config local)}}))

;; ============================================================================
;; Features — brainyard's `feature.clj` in the small
;; ============================================================================

(def families
  "Every key's family, in the order `/config` shows them: what the agent does
  first, then what it reaches, then where and how it keeps things."
  [:loop :context :provider :session :tools :skills :tasks :agents :memory :hooks
   :permissions :logs :paths])

(def features
  "A feature is a named capability with a boolean gate key, grouped by family —
  brainyard's `/feature` view. Each is a view over the schema, never a second
  store (brainyard's rule); a family's other keys are its knobs."
  (into {} (for [[k {:keys [family doc type]}] config-items :when (and family (= "boolean" type))]
             [(keyword (name family) (str/replace (name k) #"\?$" "")) {:gate k :family family :doc doc}])))

(defn feature-on?
  "Is the feature on in this config? An unknown feature is off."
  [config id]
  (boolean (when-let [gate (get-in features [id :gate])]
             (let [v (get config gate)]
               (if (number? v) (pos? v) (boolean v))))))

(defn describe
  "Every key with its value and the layer it came from, for `--print-config`."
  [{:keys [config sources]}]
  (vec (for [k (sort config-keys)]
         {:key k :value (get config k) :source (get sources k :default)
          :doc (get-in config-items [k :doc])})))

(defn jolt-version
  "The jolt this process is running on, or nil when the property is absent.

  One reader, because two things record it and a second copy would drift: the
  trajectory (RFC-025), so a turn says which runtime produced it, and the test
  runner, which warns when the runtime is not the one the suite was last
  verified against (`byj-gly.118`).

  `deps.edn` declares `:jolt/min-version`, which is a FLOOR and not a pin, and
  `ebb` — the effect substrate — declares no floor at all and pins jolt 0.8.2 in
  its own CI. So the runtime can move under this repository with nothing to
  notice: a `brew upgrade` from 0.8.8 to 0.8.10 silently stopped `via` conveying
  dynamic bindings, and it was caught by luck rather than by a mechanism
  (`byj-gly.117`)."
  []
  (let [v (System/getProperty "jolt.version")]
    ;; a built binary's property says "dev": the build stamp has the jolt
    ;; that built it (byj-1v78.4)
    (if (contains? #{nil "dev"} v)
      (or (:jolt @version/build-info) v)
      v)))
