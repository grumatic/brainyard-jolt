**byj v0.3.24** — `/agent-author` builds an agent with you: its instruction and, on your yes, its tools, config, model and a fixed procedure of its own, each tool tried before the loop that calls it; a shell allow-list can name a program's subcommands; a long permission ask scrolls and waits five minutes; auto mode asks less, in your language, and not again for what you asked; the Claude Code models get room past 200K, and the context budget counts Korean and code as the model does. Full notes in `CHANGELOG.md`.

- **`/agent-author` tries an agent's tools before it checks the loop that
  calls them.** `tool$test` looked only in the session's tools, where an
  agent's own tools are not, and said "no tool"; with `agent` (or the
  tool's `user$tool$<agent>$<tool>` id) it now runs the tool as that agent's
  turns would, in a scratch copy of the project holding what `copy` names,
  as `byj agent try` does. Writing an agent with a loop of its own tries
  each of its tools on each case its rule decides, fixing them until the
  results are what the rule says, before the loop is checked;
  `meta-agent$validate` says which tools the loop calls are untried as they
  stand (`untried-tools`), and the report says what each try returned.
- **A tool of an agent's own may call another of its own.** One written
  beside the tool it calls, before that one was there, was told only what
  the agent may call, which read as though an agent's tools could not call
  each other; it now says the other is not written yet, to write it first.
- **`/agent-author` reads how a part is written without the shell.** It ran
  `byj agent format case` and `byj loops format`, which auto mode could not
  tell were only printing and put to the person; `meta-agent$format` gives
  the same text.
- **A long permission ask scrolls, and leads with what it asks.** An ask
  taller than the screen showed its first lines and "… N more lines", with no
  way to see the rest — and an agent's grant listed its instruction before
  the tools and config it asks for, so on a small terminal those were what
  was cut. The ask now says why it is asked and what it grants first, long
  text last, and scrolls inside the dialog with ↑↓, PgUp/PgDn, Home/End and
  the wheel, saying which lines show. Scrolling keeps it open, and an ask
  now waits five minutes, not two, before it is refused
  (`:permission-ask-timeout-ms`).
- **A shell allow-list can name a program's subcommands.** An entry of
  several words in `:bash-allow-commands` allows that subcommand with
  whatever arguments follow: `["git diff" "git log" "git show"]` lets an
  agent read history and changes and run no other git command, where
  `["git"]` and a list of refused subcommands always left some out. A
  one-word entry is a program, as before. `/agent-author` drafts such
  entries where the work needs only some subcommands.
- **`byj agent check` and `byj agent show` say what a shell refuses.** The
  `shell:` line counted only the allow-list, so explore, with 19 refused
  curl and bd patterns, read "any command"; it now ends with how many
  patterns are refused, and `meta-agent$validate` and `byj agent --json`
  carry them as `shell.deny`.
- **An agent's own permission mode can only make it more careful.** An
  agent spec's `permission-mode` was overridden by the session that called
  it, and where the agent was the session (`byj ask --agent`) it replaced
  yours. It now narrows the mode in force and never widens it: an agent set
  to `ask-each-time` still asks when you auto-approve, and one set to
  `auto-approve` asks wherever you would.
- **An agent you change for one project keeps what the built-in had.**
  Asking `/agent-author` to change a built-in agent, such as making
  `explore` answer in Korean, wrote a project agent with the built-in's
  instruction and tools but without its other settings — the limits on its
  shell, its tier, its step cap. It now starts from all of them and changes
  only what you asked.
- **`byj agent check` sees an agent's own tools.** A tool in an agent's
  `tools/` that its `tools` list named was reported as reaching nothing, and
  what it did was left out of what the agent could do: an agent whose tool
  ran git or wrote files checked as only reading. Both `byj agent check` and
  the check `/agent-author` shows you before writing now count them.
- **`/agent-author` builds an agent with a fixed procedure of its own.**
  Where you want one — an inquiry sorted by its kind and each kind handled
  by its own steps — it drafts the steps, the model calls that sort and
  draft, and the tools that hold its rules, shows them to you, and writes
  them once you say yes; the procedure is asked of you before it is
  written, as the agent's tools are. `meta-agent$validate` checks such a
  draft as `byj agent check` checks a saved agent.
- **An agent's `agent.edn` is not changed behind your back.** A model that
  wrote an agent's tools through a file tool or a shell line (`cat >
  agent.edn`, `sed -i`, `byj agent install`) was not asked, though
  `meta-agent$create` would have asked. Every such write now asks you, in
  every permission mode; the agent's other files are written as before.
- **`/agent-author` builds an agent with you.** As the `skill-authoring`
  skill writes a skill, the new built-in `agent-author` agent writes an
  agent: it asks what the agent is for and must not do, drafts its
  instruction and — on your yes — the tools, config and model it may use,
  checks what it could reach and each tool name that reaches nothing,
  writes it to `.brainyard/agents/<name>/` with tools of its own and test
  cases where the work needs them, and ends with how to check, test and
  compare it. A session that does not call it pays nothing for the
  authoring tools.
- **A model that writes an agent can give it its tools, config and model —
  with your yes.** `meta-agent$create` wrote an agent's instruction and
  nothing else, so its tools had to be set by hand. It now also takes
  `tools`, `deny-tools`, `config` and `lm` (a provider and model, never a
  key); a call that sets any of them asks you every time, in every
  permission mode including auto-approve, and is refused where nobody can
  answer. A call that sets only the instruction is asked about as before.
- **`byj flow` is `byj loops` now.** Checking, inspecting and editing a
  loop — `check`, `status`, `brief`, `probe`, `patch`, `format` — joined the
  commands that measure one under `byj loops`, and the model's tools are
  `loop$check` … `loop$patch` (were `flow$*`), so "flow" no longer reads as a
  workflow (`byj workflow`, a project's stages). `byj flow …` still works, and
  a config file's `:flows?` is read as `:loops?`, with a note to rename it. A
  project that overlaid `.brainyard/words/tools/descriptions/flow.edn` moves
  it to `loop-author.edn`, keyed `loop$…`.
- **The permission dialog no longer lists its own buttons again.** It showed
  a typed-answer legend (`y allow once …`, `d deny always …`) under its
  buttons; it now says only what the buttons do not — which calls always and
  deny always cover. The legend stays where an answer is typed.
- **In auto mode, what you asked for is not asked again.** A push, a commit
  or anything else your project's profile leaves to you was asked about even
  when your own request was to do exactly that ("push the commits to
  origin"). Your words now decide it: it runs without asking, and you are
  asked only when your request did not name it or the command does more than
  you asked (a force push, another branch). `:auto-mode-held-by-request?
  false` asks every time.
- **A transcript you scrolled back stays put for the whole turn.** It still
  moved when a subagent or a background task started or finished, and at the
  turn's end, since the rows they take come out of the transcript's; and
  scrolled back a little into a running command's output, the output folding
  into its result sent the view back to following the stream. The view is
  now held by its top row, and only your own move to the bottom follows again.
- **The Claude Code models get room past 200K.** `sonnet`, `opus` and `haiku`
  name no version, so byj gave them a 200K window, though the CLI runs them on
  Claude 5.5 models with 1M. byj now takes the window the CLI reports for the
  model it ran, and caps the prompt at 400K tokens (`:max-prompt-tokens`):
  a prompt near 1M is sent again every step, costs dollars a call when the
  cache misses, and is read less well.
- **The context budget counts Korean, and code, as the model does.** A token
  was taken as four characters, which counted a prompt of code and EDN a third
  short and one in Korean, Japanese or Chinese a quarter of what it is, so such
  a prompt could pass the model's window before byj thought to shorten it.
  Characters are now counted by script, measured against the Claude tokenizer.
- **A compacted prompt has room to grow.** When the agent's prompt passed its
  budget, it was shortened only until it fit, and so was over again a few
  steps later and shortened again. It now goes to 80% of the budget
  (`:context-budget-target-ratio`) by eliding and summarizing; dropping steps
  still stops at the budget.
- **A long turn keeps what it found early on.** The agent's prompt held its
  last 10 steps, and older ones were dropped with nothing kept of them, though
  the context was nowhere near full. It now holds the last 20 word for word
  (`:max-history-iterations`), and what goes past them is summarized into one
  note at the head of the history, so the agent does not redo work from a
  turn's start; `:summarize-window? false` turns the summary off.
- **When auto mode does ask, it asks a question you can answer at a glance,
  in your language.** The prompt opened with the raw command and a config key,
  and the reason came last, in English. It now opens with the question —
  "Stop process 4821? This session did not start it." — then what the call
  does and what could go wrong if you say yes, then the command.
- **In auto mode, an "always" you gave holds.** The classifier was asked again
  before your answer was looked at, so a command you had allowed for the
  session still waited on it each time it repeated, and was refused if it
  answered differently the second time. What you allowed or refused for the
  session now decides first.
- **Auto mode asks you less, and only where your yes is needed.** Its
  classifier asked whenever it could not tell, and most of what it asked about
  was a call within your request it could not check: stopping a dev server the
  session had started itself, or a deletion you had agreed to a turn earlier.
  It now sees your earlier requests in the session and the processes the
  session's commands left running, lets through what you asked for, and asks
  only when a call is consequential and your requests do not settle it —
  spending money, sending something to someone, stopping a process the
  session did not start.
- **A command sent to the background lives as long as one that went there by
  itself.** `task$run`'s default deadline (`:task-timeout-ms`) was 2 minutes,
  while a command the model merely ran went to the background after 3 minutes
  on its own and was stopped only at 10, so a long build or test run (five
  minutes, say) died when sent to the background on purpose. A background job
  now gets 10 minutes however it got there, so bash's own default limit is 13
  minutes (10 for a subagent's command, which never goes to the background);
  give `:timeout` for anything longer.
- **A `bash` call with no `:timeout` is stopped at 600000 ms (10 min) in a
  subagent, and at 13 min in the root agent, whose call can go to the
  background first (above).** A subagent's call was killed at 120000 and
  the root agent's at 300000, so a long build or test run in a workflow stage
  timed out where the same command in the main session did not. A `:timeout`
  the model gives still holds as given.
- **`byj agent --json` says the codex agent hands work on.** Its `hands-off`
  was empty, though it opens, talks to and finishes Codex sessions as the
  claude agent does Claude Code's: only a `claude$` name was counted. Both now
  list the six commands that drive a session (open, await, say, choose,
  handoff, finish); claude's no longer lists `claude$sessions` and
  `claude$worktree`, which hand nothing on.
- **The test suite no longer reads your `~/.brainyard/config.edn`.** A byj
  started by a test launched your own MCP servers, whose sign-in output hid the
  prompt the session simulation waits for, so the suite hung for two minutes
  whenever your config named servers. Tests now read the user config from the
  run's own empty home (`brainyard.user-home`, `BY_USER_HOME`).
- **`byj deps` in a workflow run's worktree finds projects by their `:path`.**
  The worktree shares the committed `.brainyard/deps.edn`, whose paths are
  written from the main checkout (`../core` beside it), so every project
  named by `:path` alone read "Not found" there. A path that names no folder
  from the worktree is now tried from its main checkout.
- **Esc answers at once.** Every Esc in the full-screen session — closing a
  search, a menu, a picker or the session list — waited a second: ncurses'
  default wait for the rest of an arrow key's sequence. It waits 10 ms now,
  and an `ESCDELAY` of your own, for a slow link, still wins. Esc and then
  another key are two keys: within that second they read as alt and the key,
  so Esc then Enter broke the line; alt+enter with Option sent as Meta does.
- **The session list opens without waiting on the disk.** It read the saved
  sessions, Claude Code's and Codex's, and tmux on the screen's own thread as
  it opened and every couple of seconds while it was up — up to 2 s to open
  beside many Claude Code sessions, and keys in it waited behind each read. It
  reads them in the background and opens in about 30 ms, and the marked row
  stays marked when rows arrive or a session moves to another group.
- **No key in the session list freezes the screen.** ctrl+g ran git several
  times before anything was drawn (up to 0.4 s beside a repository), Enter on
  a subagent read its session's whole trajectory, and starting or resuming a
  session asked the shell for byj's own pid twice. The list says what it is
  reading and draws it when it lands; a session starts in about 10 ms.
