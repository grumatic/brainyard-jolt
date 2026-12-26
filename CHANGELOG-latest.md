**byj v0.3.26** — a smaller, faster binary; Claude sign-in expiry is handled; invalid inputs are caught clearly; Linux ctrl-c and terminal rendering work correctly; permissions and file handling are safer. Full notes in `CHANGELOG.md`.

- **The binary is 62 MB, not 215 MB** (arm64 macOS), starts sooner and takes
  about half the memory. An error report now names the line a function starts
  on, not the exact line inside it.

- **`/login claude` signs in again when the sign-in has expired.** It said
  "Already signed in", as `claude auth status` does; the date is now read too.
  `byj doctor` and the choice of a default provider no longer take such a
  sign-in for ready.

- **What is typed wrong is said, not run with.** A permission mode byj does
  not have is refused as a flag, and dropped with a warning in a config file
  or the environment, where any variable of the wrong kind now is too. A
  missing `--params` or `--agent-spec` file is one line, not a stack trace;
  `byj ask` refuses a blank question; `--web-port` needs a number;
  `--allow-path`, `--deny-effects`, `--ask-effects` and `--todo` warn when they
  do nothing; `/loop 0m …` and a `/loop` with no prompt show the usage.
  `byj --sessions` lists only sessions that can be resumed.

- **ctrl-c in a program byj hands the terminal to no longer ends byj on
  Linux.** `/login codex` and the like: the earlier fix held on macOS only.

- **A line on the screen keeps its end.** ✅, ❌ and other emoji, tabs and
  colour codes were measured narrower than a terminal draws them, and each
  took characters off the end of its line. A program's colour codes and
  redrawn progress lines are shown as its terminal would have left them, and
  a permission ask shows every control character.

- **A permission ask about a path shows the command** a yes would run, and its
  buttons wrap on a narrow screen instead of being cut off.

- **`update-file` refuses an empty pattern**, which hung the turn for good,
  **and a file that is not UTF-8**, as `write-file` with `:append` does:
  changing one word of an EUC-KR file damaged every Korean character in it.

- **`--permission-mode bypass` runs without asking anything**, for automation
  at your own risk. `auto-approve` still stops for what the project's profile
  holds for you, such as publishing; `bypass` does not, and calls no
  classifier. Your deny lists, `:denied-paths` and a profile's `:never` still
  refuse. Give it as the flag or as `BY_PERMISSION_MODE=bypass` in the
  environment, or choose it in an open session: with shift+tab, after
  `ask-each-time`, or from an ACP client's mode picker. byj ignores it in a
  `config.edn` or a `.env`, and says so. An agent cannot turn it on for a byj
  its shell starts, `byj acp` included.

- **A run's output names its permission mode**: in the first line `-v`
  prints, and as `permission-mode` in `byj ask --json`.

- **No project's environment files are open to an agent's tools.** With
  `:project-homes-shared?` on, an agent could read and write another
  project's `.env`, `.secrets.env` and its sessions' own. They are now
  refused in every mode, as the current project's are, and an Org file is not
  tangled over one.

- **A turn that stops on replies byj could not read shows the last one.**
  "Agent stopped: LLM response was plain text with no JSON object." is now
  followed by the start of what the model said.

- **A Codex model is told that its read-only sandbox is not the work's limit.**
  It could answer that the file system was read-only and nothing could be
  done, where byj's own tools do the work. Codex's own instructions, which
  said so after byj's and listed your Codex skills, are left out of the call.

- **A handover can find its own target.** Ask to hand work over, in plain words
  or with `/handover`, without saying where, and the session proposes up to
  three of your open sessions, of any project, with the reason for each, and
  sends nothing until you pick. When no open session fits it may propose one you
  have closed, saying so, for you to open first. `/handover` used to start a
  new session then; say "to a new session" for that.

- **A session can tell your other open sessions apart.** `session$list` now
  gives each byj session's latest recap and next step, the last question you
  asked it rather than a routine's report, when it was last at work and who
  leads it, and across projects what each project is for. It costs no model
  call.

- **An application over ACP can offer byj's slash commands as they are typed.**
  A session opened with `commands: true` sends ACP's
  `available_commands_update`: the commands `/help` lists, a project's own
  among them, and again when a command file is added, edited or removed.

- **Auto mode checks calls with your session's own provider.** It asked
  claude-code's sonnet whatever the session ran on, so a Codex session stopped
  at Claude's limit. It now asks the session's standard-tier model (the one
  `:agent-lm-tiers` names, else Sonnet for Claude and gpt-5.6-terra for OpenAI
  and Codex), then the session's own model. `:auto-mode-classifier-lm` still
  names one, and is then the only one asked. A check that takes over 20 s
  (`:auto-mode-classifier-timeout-ms`) is given up and you are asked, and the
  prompt says which model could not answer and why.

- **`-p` with a provider byj does not have says so**, with the ones it has, and
  exits 2, where it ended in a stack trace. A `:default-lm` naming one is
  reported and the default used.

- **`byj programs compile --optimizer instruction-propose` rewrites a
  predictor's instructions.** The teacher model is shown train examples the
  instructions fail and writes them again; a rewrite that does better there and
  on the rest of train is compared with the instructions in force on the val
  split, and one that wins waits for you as a proposal. Demos and the model in
  force stay as they are. `--trials N` says how many rewrites it makes (4), and
  how many candidates `bootstrap-random-search` does. What decides permissions is
  never rewritten. It has not been measured on a live model yet.

- **`byj improve run` has a model propose the changes to a loop.** It reads the
  raw traces of the loop's runs on the train tasks, makes one change at a time
  with a prediction of what it will do, and sees what became of each before the
  next; or it says nothing is worth a change, and the run ends. It is never
  shown a val or test task, and its tools reach only a directory made for it.
  Its turns count towards `--max-usd`. Everything after the proposal is as
  with `--mechanical`, below: measured in stages, at most one staged, and only
  you accept it. `improve/proposer.edn` in the project's folder of the home
  says how many candidates a run makes. It has not been measured on a live
  model yet.

- **`byj improve run --mechanical` tries a sweep of changes to a loop, and
  stages at most one.** Each candidate is the loop in force with one option
  changed: its iteration bound, when its prompt is compacted, the order of its
  prompt's zones, or what a project's own `improve/sweep.edn` says. A value
  that would change nothing on the run's model is skipped, and named. It goes
  through static checks, a smoke run on a scripted model, a few train tasks
  and all of val, and the best through the held-out test split, asked once a
  run. What wins there is run again on each task set an earlier accepted loop
  was proven on, and is dropped when it is worse on one. The winner waits at
  `/proposals` for you to accept. A live model needs
  `--max-usd`, the most the whole run may spend. `byj improve status` says
  what a run is doing or why it is over, and `byj improve archive` what became
  of each candidate. A run cut off goes on with `byj improve run --resume RUN`,
  without paying again for the stages behind it. You start a run, in a terminal: from an agent's shell or
  a schedule it is refused. The task set needs a scored task in each of train,
  val and test, which `byj loops tasks build` does not yet promise.

- **A loop can say when its prompt is compacted.** `:max-prompt-tokens` on a
  `:context/enforce` node is that node's ceiling, in place of the config's.

- **What an agent's shell runs can tell that it is one**: `BYJ_TOOL_SHELL=1`
  is set for the bash tool, background commands, schedule watches, workflow
  checks and the Claude Code and Codex sessions byj drives.

- **`byj loops eval --split train|val|test` measures a loop on one split of
  a task set**, so one can be tried on some tasks and confirmed on others it
  was never tried on. Only that split's tasks run, and every canary; the
  report says which split and how many of the set's tasks it had, and a split
  with no task to score is an error before anything runs. `loops propose` and
  `loops attach` take it too, and a proposal staged on one split says so.

- **`byj loops eval` says when a candidate quotes the tasks it is measured
  on**: five words of a question in a row, a task's id, or a name only that
  task uses. It says so before the first run and in the report, and what
  `loops propose` or `loops attach` stages carries it. The verdict does not
  change: you may have reason to name a file that a task names.

- **`byj programs eval` and `compile` take `--max-usd`**, a cap in dollars
  beside `--max-calls` and `--max-tokens`, and their reports say what was
  spent. A call whose price nobody knows ends a run capped in dollars, rather
  than counting as free.

- **`byj loops eval --words` refuses a wording that changes what a permission
  gate decides by**: `prompts/permission.edn`, the permission classifier's
  words, or those of the judge a team's leader answers its members with. A
  candidate loop that names a permissions key was refused already. A project
  with words of its own there keeps them, unchanged, in the directory it
  tries.

- **`byj skill`, `byj tool` and `byj predictor` list what a session here is
  offered.** Each item is marked `builtin` (byj's own), `user` (the person's,
  in every project) or `project` (this project's), the way `byj agent` lists
  agents. `--scope` keeps one scope's items, `--name` shows one in full (a
  skill's SKILL.md body, a tool's schemas and effects, a predictor's
  instructions and fields), and `--json` is for a program. A program used to
  call `skills$list` and `list-tools` through `byj agent try` to learn this,
  and `byj programs list` gave no scope. All three only read; the tools are a
  turn's registry built with no model and no MCP server started.

- **A skill's long description is read whole.** A SKILL.md whose
  frontmatter writes its description as a block, `description: >-` with the
  text on the indented lines under it, as many published skills do, was
  listed with the description `>-`; the lines under it were dropped, and one
  reading `Word: …` could even become a key of its own. `>` and `|` blocks,
  a value wrapped onto the next line, and quoted values are now read as YAML
  reads them, so `skills$list`, the Discovery prompt and `skills$import` see
  the description the skill wrote.

- **Every built-in predictor is listed.** `byj programs list` and
  `program$list` showed four built-in predictors, `react/think-act`,
  `react/evaluate-answer`, `todo/from-plan` and `todo/eval`, while byj ships
  twenty-five and its loops call them all: `session/compact`,
  `workflow/judge`, `init/plan` and the rest were there to measure but listed
  nowhere. All twenty-five are listed now, and a test keeps the list equal to
  what byj ships.

- **The agent can patch a loop.** `loop$patch` found no node when the agent
  named one, since its calls carry ids as text and the loop holds keywords;
  every such edit was refused. Ids and keys now work with or without the
  colon, and a new node is given as EDN text. Adding a node after one that is
  not there is now refused, in `byj loops patch` too, where it was put last
  without a word (byj-iiut).

- **A live session is found by its name.** `session$ask`, `session$send`,
  `/handover` and `byj ask --attach` take the name you gave a session with
  `/rename`, as well as its id or label; a name two live sessions have is
  refused with their ids. For a program on the session channel:
  `:rename-session` now changes the name alone and answers `:name`, where it
  changed the label too and answered `:label` (byj-7yhe).

- **Paste an image into the line.** In the full-screen view, ctrl+v with a
  screenshot or a copied image on the clipboard puts `[image #1]` in the
  line, and the model sees the image with the line you send; dropping an
  image file on the terminal does the same with that file. Delete the marker
  and the image is not sent. With no image on the clipboard, ctrl+v pastes
  text as before. An image over 3.75 MB is scaled down on macOS (byj-t75f).

- **Sign in to an MCP server again.** `/mcp NAME auth` makes a server
  reached through `mcp-remote` (Linear, Notion, and the other hosted ones)
  forget its sign-in and start again, so you sign in anew — to another
  account or workspace, too. Asked in a conversation, the agent does the
  same with `mcp$auth`. Before, a server signed in to the wrong workspace
  stayed so, since a restart reused the stored sign-in (byj-5oe3).

- **Asked in a conversation, the agent restarts an MCP server.** Asking the
  agent to restart a server (`mcp$restart`) always answered that there was
  no such server, whichever one you named; `/mcp NAME restart` was not
  affected (byj-tr0i).

- **Work handed to another byj session is waited for.** A task the agent
  hands another session with `session$send` failed on the sender's side
  after two minutes, though the other session went on with it. It now waits
  up to 30 minutes, `:send-timeout-ms` (byj-ell5). A question asked of
  another session (`session$ask`, `byj ask --attach`) now waits five minutes
  rather than two, `:ask-timeout-ms`.

- **Every write keeps its own snapshot.** Two `byj deps write`s of one file
  within a second, or two settings changed within a second for the same
  reason, kept one snapshot between them, so what the first had replaced
  could not be put back. Each now has a name of its own, with milliseconds
  in it, and settings snapshots list in the order they were made
  (byj-5ykw).

- **The oldest settings snapshot can be put back.** With 20 kept, the most
  there are, `config$revert` to the oldest deleted it before reading it: the
  revert failed and that snapshot was gone (byj-wdyd).

- **A settings revert that cannot save the current file stops.**
  `config$revert` keeps a copy of config.edn before it replaces it. When that
  copy could not be written it went on, and what the file had held was lost;
  now it says why and changes nothing (byj-gwdg).

- **A scheduled job you remove stays removed.** A watch removed just as it was
  looking could come back and keep running. Two changes to one job at the same
  moment, from a session and from `byj schedule`, are now both kept as well
  (byj-r0ke).
