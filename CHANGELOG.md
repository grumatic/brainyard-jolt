# Changelog

What changed for someone running `byj`, release by release. Versions are the
git tags (semver; RFC-029). A release's notes are its section here, copied
into `CHANGELOG-latest.md` when it is published (RFC-029 "Releasing").

## Unreleased

- **Work handed to Claude Code or Codex is checked before it is called done.**
  When the task names a command to check it by, or the project sets
  `:check-command`, byj runs it on what the session did. If it fails, the
  session goes on with what it printed; after three failures it is yours to
  decide. With no command to run, the answer says the work was not checked.

- **Work can be handed to Claude Code in a repository it does not trust yet.**
  Recent versions ask about the repository rather than the folder, which byj
  did not recognise, so the session never started.

- **What a Claude Code delegation cost is right on Haiku 5.5.** It was said as up
  to five times too much, and stopped work at the cost cap too early.

- **byj runs the project's own check before it says a change is done.** After
  changing files it looks for how the project says a change is checked, in its
  README, AGENTS.md or build file, runs that, and fixes what it broke, or says
  that nothing was checked. A turn that changes files takes a little longer.

- **A turn on `claude-code` no longer ends in Claude Code's raw output.** When
  Haiku spent a call trying tools the wrong way, the call failed, its cost was
  not counted, and what it printed could be shown as the answer. byj now runs
  the tools it asked for and goes on.

- **Auto mode's checks cost about a third of what they did on `claude-code`.** Each
  command's check sent your request to the cache again; now a turn's checks
  read it from there. What is checked, and how strictly, is the same.

- **In auto mode a command is judged once.** One that named a path outside the
  project was put to the classifier twice, and could ask you twice; one that
  is refused anyway, such as reading a login file, was judged first. Now it is
  refused at once, and one question covers the command and the paths it names.

## v0.3.27 — 2026-12-29

- **A workflow's stage hands on all it said.** Its answer was cut at 4000
  characters, so a long one lost its end, where it says what the next stage
  should do. The run now keeps the whole answer, and the next stage, or the
  same one going again, is given all of it.

- **Claude Code no longer attaches a file a prompt names.** On a `claude-code`
  model, an `@path` in the prompt, or in what a tool returned, had Claude Code
  read that file itself, past byj's permission rules. A file now reaches the
  model only through a tool.

- **The shell command rules read a line as bash does.** A command after a single
  `&`, or after a quote in a comment or a heredoc, could pass a command allow
  list unseen; it is now checked. A line the list cannot read is refused, saying
  what to change. A login or a key named by way of the `HOME` variable is
  refused, as one named by its full path is. A watch's command runs under
  `bash`, not `sh`.

- **A workflow's stage is told what it will be checked for before it starts**,
  and where the work handed to it is when that is in another worktree. Runs
  started at the same moment no longer take the same number, and the report says
  which worktree's work is already in another's branch.

- **`/workflow`, `/drive` and `/init` say whether they got their work done**: the
  turn's goal counts as achieved only when the run finished, nothing it took up
  was left, or every chosen step was done.

- **A long turn on a `claude-code` model costs much less.** Each call wrote the
  turn's whole history to the prompt cache again; now it writes only what the
  last iteration added, and reads the rest. On a task of six steps half as many
  tokens were written, and a longer turn saves more. On `anthropic` and on
  Bedrock's Claude and Nova models, a turn's earlier iterations are read from
  the cache too, where each call paid for them in full: that task cost about a
  third less. For Nova, use a model id of one region: a cross-region profile
  often misses the cache.

- **A folder that could hold a `.env` or a login, and does not, is no longer
  refused.** A command such as `H=~/.brainyard/projects/<project>; ls $H` was,
  for a `.env` the project never had. A folder that has one is refused as
  before, and so is the file itself.

- **`:max-turn-images` lets images go several at once**, back to the latest 4
  when a turn holds more than 8, rather than one at each image past the fourth.

- **A project's answer check no longer costs a turn its answer** when it refuses
  on the last of `:max-iterations`. The answer is kept, and the full-screen
  session says the check refused it and why.

- **`:enable-loop-refinements` has a turn reviewed before its answer is final.**
  A second model call goes over the whole turn: the question, the reasoning,
  the tool calls and the answer. What was missed goes back to the model, which
  goes on in the same turn, at most `:max-loop-refinements` times (2). Off by
  default, as it costs a call or more a turn. `:max-refinements` was the setting
  before, and checked only that the answer invented nothing: a config file with
  it is still read, and still turns the reviews on when above 0. An answer
  refused on the turn's last iteration is no longer lost. The full-screen
  session keeps an answer that was sent back until the next one, and says why
  as a thought. A turn answered before its third iteration is not reviewed
  (`:min-iterations-for-loop-refinements`; 1 reviews every turn). A params file can give the review a
  stronger model than the turn's:
  `.brainyard/programs/react/evaluate-answer.edn` with
  `{:lm "claude-code/sonnet"}`.

- **`:enable-command-suggestions` has the model suggest a slash command that
  fits the moment**, with its answer: the full-screen session shows it under
  the answer, with why. You type it or not. Off by default; `/config` or the
  left rail's Self-improvement section turns it on. It makes no model call of
  its own, but adds the session's command list to each prompt.

- **`:max-answer-checks` counts only the refusals of a project's own answer
  check.** The turn's reviews counted too, so two of them left the check none.

- **`/help` in the full-screen session keeps its descriptions in one column**:
  the rest of a long one no longer starts under the command names.

- **`/show recap` turns the recap after a long turn on or off** in the window.
  Off, the model is not asked for one. `/config show-recap? false` keeps it off.
  The setting was `:recap?`: a config file with the old name is still read, and
  the environment variable is now `BY_SHOW_RECAP`.

- **`:enable-input-suggestions` is now `:show-next-user-prompt?`**, and `/show
  next-user-prompt` turns the model's next question in the empty input line on
  or off in the window, at once. A config file with the old name is still read;
  the environment variable is now `BY_SHOW_NEXT_USER_PROMPT`.

- **The left rail's Self-improvement section turns config and memory
  suggestions and loop refinements on and off**, beside tool and skill
  distillation.

- **The full-screen session shows less by default.** The turn, token and cost
  counts, the rotating tips and the key hints in the footer are off: `/show
  usage` and `/show tips` turn them on or off in the window, and `/config
  show-usage? true` or `show-tips? true` keeps them. A subscription window near
  its limit is still shown, and `/help` now lists the keys. A call says its time only from a second up, and a
  command that went well shows its output without `status: completed`.

- **Every open session shows the permission mode in force.** With several
  open, only the last one opened followed a change: another could say `auto`
  while `bypass` was on.

- **A `config.edn` that cannot be read is no longer written over.** With a
  bracket missing, `/config KEY VALUE` replaced the whole file with that one
  key; it now says the file cannot be read and leaves it as it is.

- **Ctrl-C cancels the turn again** in an inline session and `byj ask`, where
  it had come to end byj, and `--serve` closes its session on it. The
  full-screen session was not affected. Ending an inline session with it no longer leaves the shell with
  echo off.

- **Writing a setting keeps the comments in `config.edn`**, and its layout:
  `/config KEY VALUE` and `byj config set` change the one value.

- **`byj run --serve -q "…"` runs the question** as its first turn, and
  `byj ask` refuses `--resume` and `--serve`, which it had dropped unsaid.

- **A session that cannot be read is no longer lost.** Resumed by its id, one
  written by a newer byj, or torn, was replaced by the fresh session; its file
  is now kept beside the new one, and `byj session list` names it.

- **A watch that could never fire is refused**, saying why: a bad regular
  expression, an unknown condition, a threshold that is no number.

- **`byj profile write` takes only a JSON object.** `null` or `[]` replaced the
  project's profile with an empty one.

- **`byj loops eval` says when a candidate led on too few tasks to decide**,
  and how many it takes, where it said only that it did not win; `/proposals`
  says the comparison in words.

- **Work handed to Claude Code or Codex by a byj that ended is shown as not
  followed**, not as working for good. The session itself goes on; ask in it
  again to read what it did.

- **`byj acp` refuses a session id that names no single folder**: loading
  `../x` or an empty id opened a session and wrote it outside its own folder.

- **The `emacs$*` tools refuse what they used to get half right**: lines a
  file does not have, notes of which one has no place, code with a `)` too
  many; and `emacs$status` says that a killed Emacs is down.

- **A workflow run whose byj ended is listed as cut off**, with how to go on
  with it, not as running; and a `deps.edn` that cannot be read is said to be
  so, where `/workflow` said to add the workflow.

- **A tool says which arguments it does not have.** A model that asked `grep` to
  ignore case, or `bash` for a `timeout-ms`, had them dropped unsaid; `bash`
  takes `timeout-ms` now.

- **A setting in the wrong section of `config.edn` is told**, where it was
  ignored without a word.

- Smaller: a home that cannot be written is said in a line rather than a stack
  trace; `/restart` no longer leaves a "session closed" line for each one;
  `/memory delete` of a key that is not there says so; `/help` lines up; an
  unknown option is named under the help as well as above it.

- **Memory works in Korean.** A question in Korean is now told the memories it
  is about, and `memory$history` finds two-syllable words (세션, 권한), with
  any particle. It found none before.

- **A turn is told far fewer memories that have nothing to do with it.** A long
  question, or a project's everyday words, no longer bring up a memory:
  measured on recorded questions, nearly four wrong hints in five are gone.

- **A question finds a memory written in other words, or another language.**
  When no memory shares its words, a turn is told the names of up to 40, and
  the model reads the one that bears on it: a Korean question now reaches a
  memory in English. No extra model call; `:memory-hint? false` turns it off.

- **`memory$history` searches a repository's other worktrees too**, and says
  which one a turn came from.

- **`memory$history` searches every turn a project recorded**, not only those
  its sessions still hold after compaction, which was about half. The best
  match comes first, a word nobody used no longer hides the rest, and a turn it
  finds can be read whole.

- **A session can propose what is worth remembering**
  (`:enable-memory-suggestions true`, off by default). Every 15 turns a light
  model names up to three things a later session would need, and
  `/proposals accept memory/KEY` stores one. Nothing is stored unasked.

- **`/config` can set the permission keys**: the mode, the allowed directories,
  the lists of what is asked about and refused, auto mode's settings, and
  `project-homes-shared?`, which opens other projects' folders in
  `~/.brainyard/projects` to this project's tools. Only a line you type sets
  one, never the agent. A change that loosens the gate asks first and shows what
  goes and what comes. They apply from the next session; `bypass` is still never
  kept in a file.

- **Changing a setting twice in `/config`'s editor keeps both changes** when it
  waits for the next session. The second started from the old value.

- **What is wrong with the settings is a dialog** in the full-screen terminal,
  closed with Enter or Esc: a config file's problems, a refused `/config`
  value, and why a setting may not be changed.

- **The screen is no longer garbled after `/restart`**, and quitting after one
  no longer leaves the shell's terminal broken (no echo, no line breaks).

## v0.3.26 — 2026-12-26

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

## v0.3.25 — 2026-12-14

- **Typing Hangul in the full-screen view no longer breaks into Latin
  letters.** In some terminals (Orca's, xterm.js) 안녕하세요 came out part
  Hangul, part the letters of its keys, even with nothing running: the
  footer's tip changed every 10 s and its repaint landed in the middle of a
  syllable the terminal was still composing. The tip and the spinner now
  wait while you type.
- **A file an MCP tool hands back is saved, not dropped.** A server that
  answers with a file's bytes — Slack's `slack_read_file` on a PDF, an image
  from any server — reached the model as `[resource slack-file://…]` and
  nothing more, so a turn asked to save the file had no way to it. The bytes
  are now written to the turn's transcript folder and the model is told the
  path, type and size, from where it can copy the file where you asked.
- **The answer you are replying to reaches the next turn whole.** Every
  earlier answer was cut at 1000 characters, the last one too, so "2번" after
  an answer that closed on its options past that point was answered on a
  guess. The last answer now goes whole, the two before it up to 4000
  characters (`:full-answer-chars`), and history shows turns by the numbers
  you see, not counted from 1 in what it keeps. An answer still cut says
  so, and `memory$history` with that turn's number reads it whole.
- **byj asks which one you mean before deleting on a guess.** A turn that
  could not tell what "2번" or "the old ones" pointed at went ahead on its
  reading and ran `rm -rf`. Where the target is not in front of it and cannot
  be read back, it now asks before deleting, overwriting, pushing or sending.
- **A push you asked for is not asked about again in auto-approve.** Where the
  project's profile has a push, a commit or a bead change ask you first, your
  own words ("push", "run bd dolt push") already answered it in `:auto`, but
  in `:auto-approve` byj asked again. It now runs there too when your request
  asked for that very action; `:ask-each-time` still asks every time.
- **`/restart` ends byj and starts it again, resuming what was open.** A
  setting read only when a run starts (the model, the prompt cache, the event
  log, the permissions) and a loop accepted with `/proposals` waited for you
  to quit and run byj again; `/restart` does that in place, every session in
  the full-screen window coming back. It is yours alone: no tool restarts a
  session, and with background work running it asks for `/restart now`.
- **An agent `/agent-author` writes is callable in the session that asked for
  it.** It was written under the authoring subagent's tools, so the session
  had it only once restarted, and its schedules could not call it either. A
  session now picks up agents and project user tools written on disk — by a
  subagent, another session or a shell — at its next turn, and says what is
  new. `config$reload` says they need no reload.

## v0.3.24 — 2026-12-12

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

## v0.3.23 — 2026-12-04

- **A permission ask says what is asked and why.** The question is several
  lines now: what runs, its arguments, why it asks, and what each answer
  does, with the choices last. With an ask up, ←/→ move between the choices
  as Tab and Shift+Tab do, and a long line wraps under its own text, not
  under the menu marker.
- **A permission ask gives up after a while.** `:permission-ask-timeout-ms`
  (default 120000; 0 waits for ever) counts down in the full-screen
  session, in `byj run`'s terminal line, and for an editor over ACP, whose
  request is withdrawn; each refuses with words that say no one answered.
- **An editor's session answers a member's permission prompt.** A workflow
  stage or team member that an editor's session leads asks that session's
  person, where it was refused with "this session cannot ask a person for
  permission"; a run started in a worktree from an editor could not commit
  under a profile that asks.
- **Workflow roles and stages choose their model and effort.** A role's or
  stage's `:lm` (`provider/model`) and `:effort` in `deps.edn` rule the
  stage's own work, over its role's and over the session's; the master
  judges on its role's. A level a model does not take is said dropped, and
  `byj deps write` refuses a label of no known provider.
- **A workflow stage can name a check.** `:check` in `deps.edn` is a
  command run in the stage's work tree after each turn, held to the
  session's command rules, its exit and last lines kept with the stage. A
  stage whose check failed goes again whatever the judgement, with the
  output in its brief, and one whose check was not run cannot be done.
- **A run gone on in another session leaves its earlier leader its
  members.** Resuming a run in session B took the stage sessions that A
  had started; each stays with the leader its snapshot names.
- **ACP shows a loop's steps as tool calls.** A step's start, progress and
  end, which the full-screen session already drew, reach an editor as a
  tool call in progress, its last 20 progress lines as its content, and a
  delegated stage's own calls and thoughts as it works. An editor saw
  `agent$workflow` pending with nothing in it for as long as a stage ran.
- **ACP no longer shows "Thought: answering" after a turn's last call**,
  and a call that timed out or exited non-zero is sent as failed, live and
  when replayed, where it showed as succeeded.
- **A bash call with no `:timeout` can go to the background.** Its default
  backstop, 120000 ms, ended a slow command (a whole test suite) with every
  process it had started before it could be handed over at 180000 ms. The
  default is now the two thresholds together, and a `:timeout` given holds.
- **A scrolled-back screen offers the bottom.** The rule over the input
  counts the rows below the screen, in yellow, beside a `[ ↓ jump to
  bottom ]` button; a click, or Down, follows the bottom again.
- **`:tool-result-rows` sets how many rows of a tool's result show under
  its call** (default 10, where it was 3).
- **`/config` writes a vector back as it was.** Enter on a writable vector
  key put `["a" "b"]` in the line, and sending it unchanged wrote
  `["[\"a\" \"b\"]"]`; a vector written out is now read as one vector.
- **A session lock whose process number went to another program no longer
  holds the session.** A live process counts as the holder only when it
  started before the lock was taken.
- **An inline session no longer loses a line typed the moment its prompt
  shows.** The prompt is written once the terminal can take a long line,
  where on macOS a line past the terminal driver's limit was dropped with
  its return, and no turn started.
- **A sidecar that ended by itself is not still sharing.** A `/share`
  between its end and its task settling said it was still sharing.
- **`/init` keeps `/exam-kits/` out of the repository.** The exam kits the
  share sidecar's exam-kit agent writes under `.brainyard/` hold hidden
  answers and reference solutions; an existing project gets the line on its
  next `/init`.
- **Effort changes within a session, and the footer shows it.** `/config
  effort high` used to wait for the next session, and a `/model` switch
  dropped the level until then. Now an edit is in force from the next turn,
  a switch keeps the level (where the new model takes one), and the rule
  under the input reads `claude-code/opus · high`.
- **`/effort` sets the effort for this session only.** `/effort high` (or
  `low` … `max`, or `auto` for the model's own default) applies from the
  next turn without touching `config.edn`, and a resumed session keeps it;
  `/effort reset` goes back to the configured level, and `/effort` says
  which level is in use and which levels the model takes.
- **`/config` says what waits for the next session.** A setting read only
  when a session starts — the permission keys, prompt caching, `max-turns`
  and a few more — keeps its value when the file changes, and the editor
  showed only that value, as if the write had not landed. Its row now reads
  `30 → 50 next session`.
- **A project's config snapshots are kept in your home.** `/config` and
  `config$set` copy a project's `config.edn` aside before changing it, into
  `.brainyard/config-snapshots/` beside it, where git saw them as the
  repository's. They are kept in `~/.brainyard/projects/<slug>/` now with
  the rest of what a project's runs leave (`byj project path
  config-snapshots`), and the ones already there move the first time they
  are asked for.
- **Bedrock and OpenAI-format replies stream as prose.** A model that wraps
  its reply in a ```` ```json ```` block — haiku on Bedrock did every time,
  and small local models do — streamed its whole JSON onto the screen, and
  a second call's text appeared under the first's. The fence is now read
  past, and each call's text goes when the next begins.
- **A Claude Code reply no longer streams its JSON raw.** When the model
  wrote a line of prose, or its reply as text, before giving the reply
  through Claude Code's structured output, the screen showed the reply's
  JSON behind the prose, or kept the text's version, sometimes with stray
  markup, until the answer landed; an ACP client could get the answer
  twice. Only the structured reply streams now, once.
- **A streamed reply no longer jumps when it lands.** While a thought or an
  answer streamed, it sat directly under what came before; once said, it
  sits behind a blank row, so everything above moved down a line as each
  one settled. It now streams where it will stay.
- **agent$claude presses Enter once for a short turn.** A line Claude Code
  took too quickly to be seen busy was recognised only after a 2 s wait, by
  then sometimes too late on a busy machine, and Enter was pressed again;
  byj now sees the line in the transcript as soon as it is written.
- **The simulation's tmux server starts with no config file**, as byj's own
  does: your `~/.tmux.conf` plugins no longer run there, nor save its
  sessions into your restore point.
- **A session whose process had just ended is no longer seen as live.**
  byj checks that a session's process is not a zombie (ended, its parent
  not yet waiting for it) with `ps`; a zombie reaped between that and the
  first check left `ps` saying nothing, which counted as alive, so a
  session that had just closed could list as live and hold its lock.
- **The delegation table tells models apart.** A delegation to Claude Code
  or Codex now records the model that did the work and the session's
  permission mode or sandbox, and the table a project can attach (RFC-072)
  lists each worker by them: the same Claude Code worker solved 9 to 20 of
  20 tasks depending on the model and mode behind it. It also shows the
  share of runs the delegation took for done — Claude Code's and Codex's
  supervisor's verdict, the worker's own word for the rest — beside the
  share that merely answered.
- **agent$claude works with Claude Code 2.1.332.** Claude Code began asking,
  on every new session, whether a directory byj gave it with `--add-dir` was
  trusted, and every new delegation waited at that question for 30 s and
  failed ("Claude Code was not up"). byj no longer gives it one: long
  guidance is written in the session's own worktree, under
  `.brainyard/claude-guidance/`, which git ignores. A project whose
  CLAUDE.md imports files from outside it now gets an error saying that
  Claude Code is asking you to allow them, instead of the timeout.
- **agent$claude on Haiku 4.5 no longer asks before every edit.** Claude
  Code offers no auto mode on some models, and byj switches such a session
  to accept edits; but Claude Code 2.1.332 first shows "auto mode on" and
  only then falls back to manual, and byj believed the first. It now waits
  until auto mode holds.
- **agent$claude offers "don't ask again".** When a delegated session stops
  to ask before running a command, the question you get lists the dialog's
  answers, Claude Code's "Yes, and don't ask again for: …" among them; say
  "always" (or 2) and Claude Code keeps the rule for the project, so later
  delegations run the project's tests without asking. On a model with no
  auto mode, such as Haiku 4.5, that was a question every time.
- **agent$claude in bypass permissions mode says when it needs your
  consent.** With `:claude-permission-mode "bypassPermissions"`, Claude
  Code warns before starting unless you have accepted it before; byj now
  says so at once instead of timing out after 30 s. Pushing stays blocked
  in that mode too.
- **Anthropic and OpenAI-compatible replies stream.** With `:stream?` (or
  `-v`), the Anthropic API and OpenAI-format providers — OpenAI,
  OpenRouter, Ollama, freellm — show a reply as it is written, as the claude
  CLI already did. byj asks them through `curl`, the key passed on its
  standard input, never on its command line; without curl the reply is
  waited for as before.
- **A reply that only pretends to call tools is caught.** On the Anthropic
  API and Bedrock, a model sometimes wrote its tool calls as text, imagined
  the results and answered from them; byj took that answer. It is now
  treated as a malformed reply: the model is told none of the calls ran and
  goes on to make them.
- **Sessions and editors stream by default.** The full-screen and inline
  sessions and ACP editors now show a reply as it is written without `-v`;
  `byj ask` still waits unless `-v`. A `:stream?` you set in `config.edn`
  is now obeyed — `-v` used to turn it back on.
- **Bedrock replies stream too.** With `:stream?` (or `-v`), Anthropic,
  Nova and every other Bedrock model show a reply as it is written. byj
  signs the request itself and sends it with `curl`; the aws CLI still
  finds your credentials (profile, SSO, role), and a CLI too old to hand
  them over means the reply is waited for as before.
- **A retried reply no longer runs on from the failed one.** When a call
  that had started streaming failed and was tried again, the new reply was
  shown glued to the end of the old one, garbled; the screen now drops the
  failed attempt's text (with `-v`, it says it is trying again).
- **A remote MCP server's sign-in link is shown.** Where mcp-remote cannot
  open a browser — over SSH, in a container — the URL it prints used to go
  unseen until the server timed out. byj now shows it while the server
  starts, and `/mcp NAME` shows what a server wrote last. mcp-remote is
  also pinned to one version (0.16.6) instead of whatever was newest.
- **MCP servers start under `--sandbox`.** npx, uvx and mcp-remote could not
  write their caches or tokens in the sandbox, so no npm, PyPI or hosted
  server started; they now keep them under `~/.brainyard`. A hosted server
  asks you to sign in once more inside the sandbox.
- **The agent sees images.** `read-file` of a PNG, JPEG, GIF or WebP shows
  it to the model for the rest of the turn instead of reading bytes as text,
  and an editor or SDK application can put an image in its prompt (ACP's
  image capability is on). Anthropic, Bedrock, OpenAI-compatible providers
  and the claude CLI send them; Codex is sent the text and says so.
  `:max-turn-images` (4) and `:max-image-bytes` (3.75 MB) bound them.
- **The agent reads the web.** `fetch-url` gets a page or an API's answer as
  text, and `web-search` searches through Tavily when `TAVILY_API_KEY` is
  set — brainyard's two tools, with its arguments and results. explore has
  them too. Under `--sandbox-no-network` they are refused with the rest, and
  `--deny-effects network` turns them off.
- **`byj acp` reports tokens and cost the standard way.** Each prompt's
  answer now carries the turn's tokens in ACP's own `usage` field, and as
  the turn ends a `usage_update` gives the context in use, the window and
  the session's cost in USD. Any ACP client can read them, not only one
  that asks for byj's extensions; Harbor, which runs byj on Terminal-Bench
  and SWE-bench (`dev/bench.sh`), records them for each trial.
- **An MCP tool that may change something asks first.** A tool whose server
  does not mark it read-only is now asked about before it runs, as in
  brainyard: in the default `:auto` mode the auto-mode classifier judges the
  call first, and if it is unsure you are asked — or, with no one to ask
  (`byj -p`), the call is refused. In a container, or with
  `--permission-mode auto-approve`, it runs as before. To let one through, add `mcp$<server>$<tool>` (a glob) to
  `:tool-allow-tools`, or name the server's read-only tools in its
  `:read-only-tools`.
- **Two processes no longer both take one session.** A session's lock is
  taken by creating its file exclusively. Before, a process checked that
  the session was free and then wrote the lock, so two processes starting
  together could both hold it. A lock file still being written is respected,
  and a stale one is replaced without losing a lock another process took
  meanwhile.
- **A session save that failed says so.** If the snapshot file could not be
  replaced, the save used to count as done, and the session was not saved.
  Now the session reports it ("could not save session") and says why.
- **A rate-limited provider is waited out.** When a provider answers 429 or
  5xx with a `retry-after` or `retry-after-ms` header, the retry waits at
  least that long instead of hitting the limit again. A provider that asks
  for more than two minutes fails at once and says how long it asked for.
- **Notes left for a session from outside are no longer lost.** Two notes
  left at once (from `byj turns rewind`, or a `/fork` that put the files
  back) could lose one. And a notes file that could not be read was deleted
  along with its notes; it is now kept.
- **Moving a project's old session folders says when it fails.** The move
  into the home is no longer recorded as done before it runs. A failed move
  is written to the project's event log and tried again a minute later.

## v0.3.22 — 2026-11-28

- **`/init` no longer puts back an older byj's words.** The block it writes
  in AGENTS.md names the byj that wrote it, and `/init` leaves one a newer
  byj wrote and says so: a container's byj, the release before the one on
  your machine, had rewritten it with its older words. A block with the
  same words is left as it is, so `/init` again changes nothing. A byj
  before this one still rewrites it.
- **AGENTS.md's block says where things are kept now**: `.brainyard/` is the
  repository's, shared and committed, and what a project's runs leave is
  kept in `~/.brainyard/projects/<slug>/` (`byj project path`).
- **`byj project add` refuses a folder inside another project** — in a
  repository whose root is elsewhere, or under a registered project's folder
  — and names the project to add instead. A nested repository, a worktree
  and a submodule are their own projects; a folder holding projects is
  added and says which. A project taken off the list with `byj project
  unlist` is shown as such, and adding it again lists it.
- **A process that has ended holds no session**: a session whose process
  ended without being waited for can be opened again, and a workflow run's
  stage sessions are closed as a team's members are.
- **A Claude 4.5 or later has room to write several files in one reply.**
  It may write 32000 tokens, where every model had 8192: on Bedrock, Opus 5.5
  thinks before it answers even unasked, and a turn writing several files
  stopped with "LLM response was plain text with no JSON object" or was cut
  off. Any other model keeps 8192; the context budget leaves room for the
  longer reply.
- **`:max-output-tokens` sets how long a reply may be.** Set, it is what
  every model is asked for — the session's, after `/model`, and a
  subagent's — and the room the context budget keeps; unset (now the
  default), each model's own. It takes effect from the next session. A
  subagent on another model no longer asks for its caller's size, which a
  model that writes less would refuse.
- **The system prompt is sent once to an OpenAI-format provider** (openai,
  openrouter …): its zones went beside it, the prompt twice. The event log's
  `:agent.llm/request` gives each zone's name and length rather than its
  words again, about halving what a turn writes there.
- **A cancelled command, team member or delegation's process is ended even
  when it does not stop on SIGTERM**: what is left of it 5 s later is
  killed. A team member could outlive its leader's session.
- **A long Bedrock reply no longer fails at 60 s** with "Read timeout on
  endpoint URL": the aws CLI waits as long as the call may take. Each call's
  request and reply, written to a folder in the temporary directory, are
  removed when it ends.

## v0.3.21 — 2026-11-26

- **A session can be deleted softly, and a project too.** An application's
  `session/delete` with `_meta.brainyard.soft` marks the session deleted and
  keeps it: it is out of every list unless asked for
  (`_meta.brainyard.deleted`), and `_byj/session/undelete` lists it again.
  `byj project delete|undelete|unlist` does the same for a project, its
  folder in your home and its sessions kept; `byj project add` lists it
  again.
- **A deleted session takes what it started with it.** Deleting a session
  forgets the Claude Code and Codex sessions it delegated to, ending them on
  byj's tmux server; `byj session delegates forget ID` does it for one left
  behind. With `_meta.brainyard.members`, a leader's members and the stage
  sessions of the workflow runs it ran are deleted after it. Run records,
  branches and worktrees are left. A session that never ran a turn can be
  deleted too.
- **A session is saved when it starts**, not after its first turn, so an
  application lists and opens one that has not run a turn yet. One with
  nothing to bring back is removed when it ends, so a run started and quit
  leaves nothing. A session resumed goes on in the worktree it worked in, and
  a team member keeps its leader (`byj session list`, `session/list`).
- **byj runs its Claude Code and Codex sessions on a tmux server of its
  own** (`tmux -L byj`, without your `~/.tmux.conf`; `BYJ_TMUX_SOCKET` names
  another), and the rail's terminals too. `byj session delegates --json`
  lists a project's delegations with the session that started each and how
  to attach, and `byj session attach ID` resumes a saved one there.
- **More for a workflow run.** `/workflow run … by hand` waits after each
  stage for you to hand it on; `/workflow resume N` goes on with a waiting or
  stopped run; `/workflow again N [what to change]` runs an ended one again
  on the same work; `/workflow run … from BRANCH` builds on another branch
  or commit in its own worktree. `byj workflow stop N [WHY]` stops a run from
  outside the session running it, and `byj workflow remove N` removes an
  ended run's record. A stage in a session of its own writes its progress —
  tool calls, last thought, spend — to the run while it works. The master
  role can be a live session that is told how the run goes
  (`:workflow-master-tell`); the judge still decides.
- **`byj profile [--json]` and `byj profile write`** read the project's
  profile and write a new one through byj's checks, refused whole when
  anything is wrong, as `byj deps write` does. An agent running `byj
  profile write` asks you every time.
- **More for an application on byj's ACP.** `_byj/session/history` replays
  a saved session's turns read-only, a workflow stage's headless session
  included. `session/list` says where a session worked
  (`_meta.brainyard.workingDir`). A subagent's tool calls come as its own,
  under the call that started it, and a loaded session replays them. Notes
  for people reach the client, and so does a turn byj starts on its own (a
  task's wakeup, a scheduled prompt) with its question. `session/prompt` is
  answered once the turn's answer is saved, not after the recap. A
  permission request carries what you are asked about, and a lookup in
  byj's tool registry is a `search` call.
- **A team member or workflow stage in a worktree works there as in any
  project.** Its project is the worktree: it reads the `.brainyard/` its
  branch has, keeps its own sessions and log, cannot reach the main
  checkout, and its turns are the worktree's. A new worktree is given the
  ignored files `.worktreeinclude` names (gitignore syntax, as Claude Code
  reads it) — `.env` and `.brainyard/.env` when there is none — and byj says
  when your `.brainyard/` has uncommitted changes the worktree will not have.
- **`byj project` is one command.** `byj projects list|path|add|prune|remove|move`
  and `byj project path [KIND]` are now `byj project …`; `byj projects` still
  works and reaches the same command. `byj project path` takes a kind
  (`logs`, `sessions` …) for this project's folder in your home, or a slug
  for a registered project's directory.
- **A live Claude Code session is handed work through its inbox.** With
  Claude Code 2.1.224 or later, `session$send`, `session$ask` and `/handover`
  write to the session's own messaging socket instead of typing into its
  tmux pane: a session in a terminal of its own is reachable now, and a long
  brief goes whole, with no file in `.brainyard/handovers/`. It is sent only
  while the session is idle — a message sent during a turn is taken into that
  turn and goes unanswered, and byj says so. An older Claude Code is typed to
  in tmux as before. `agent$claude` keeps typing its sessions'
  guidance into their tmux pane, as your own words, and uses the inbox only
  for one with no pane: Claude Code tells the model an inbox message is a
  teammate's request, which may not have it edit its permission settings,
  CLAUDE.md or config.
- **What byj's runs leave is kept in your home, one folder per project;
  `.brainyard/` is the repository's.** A project's sessions, transcripts,
  tasks, event log, Claude Code and Codex delegation records, workflow runs,
  todos, store, `deps-local.edn` and new git worktrees are kept in
  `~/.brainyard/projects/<project>/` — the folder the project registry
  already keeps for it — so a worktree's sessions outlive the worktree and a
  project made again at its path finds them. What a project's `.brainyard/`
  held of these is moved there the first time byj runs in it, but for a
  session an older byj still holds (read where it is until it is free) and a
  git worktree (left where it is, so git and a delegated session's resume
  still find it). `byj project path [KIND] [--json]` says where (`byj
  project path logs`); `byj session path` and `byj session migrate [--all]`
  as before (RFC-016).
- **What byj makes from your sessions is kept with them, not in the
  repository.** A loop task set (`byj loops tasks build`), tool and skill
  proposals, and a program's datasets, evals and proposals are in
  `~/.brainyard/projects/<project>/`, moved from `.brainyard/` the first time.
  What you write or accept stays in `.brainyard/` and is shared: the cases
  you write for a task set (`<set>.cases.edn`), the tools and skills you
  accept, a program's params.
- **`.brainyard/` is no longer kept from git.** It holds what the project
  shares — config, profile, dependencies' spec, agents, commands, skills,
  tools, programs, loops. `/init` takes the `.brainyard/*` lines an earlier
  `/init` wrote out of `.gitignore` and writes `.brainyard/.gitignore`
  naming what is not the repository's (`.env`, handovers, and what an older
  byj left there); `byj doctor` says where a project stands. An edit a turn
  makes to `.brainyard/config.edn` is now part of the turn's change, and
  rewound with it.
- **`byj project` keeps what it holds.** `prune` keeps a missing project's
  folder while a session in it is younger than `:session-ttl-days` or open,
  and says how many sessions go; `remove` counts them and refuses while one
  is open; new `byj project move OLD-SLUG [DIR]` adopts a moved or renamed
  project's folder and its sessions at DIR. A git worktree is listed as a
  project of its own, with its main checkout's slug (`worktree-of`), and
  `byj project list` shows worktrees and the folders of unregistered runs
  only with `--all`. The sessions of a project that is gone are kept until
  `:session-ttl-days` (14), then pruned.
- **A project outside git is one project from any of its subdirectories**:
  the nearest directory above whose `.brainyard/` holds something the
  project shares (`config.edn`, `agents/` …) is its root.
- **An agent's tools cannot read another project's folder** in
  `~/.brainyard/projects` — its sessions, log, records; `:project-homes-shared?
  true` lets them.
- **A program finds a session where byj says it is.** `byj session list
  --json` gives each session's `dir` and `project-dir`, and the new `byj
  session path ID [--json]` gives one session's folder (exit 1 when there is
  none); a live session's `meta.edn` names its `:project-dir`; `byj project
  path --json` gives the project's folder and each kind's. Read through
  these rather than building `.brainyard/sessions/<id>`.
- **A `:bead` give in `.brainyard/deps.edn` is deprecated: write it as an
  issue.** A bead is an issue, and `{:kind :issue :tracker :beads :id …}`
  (or `:parent`) says the same. A `:bead` give still reads and is checked
  as before, but `byj deps`, `byj doctor` and `byj deps write` warn about
  each one (`deprecated-give`) and say what to write instead. `/workflow`
  offers only `:issue`, and writes a workflow's `:bead` gives as issues
  when it saves one, telling you so.
- **`byj ask --agent` works for an agent with a loop of its own.** `byj ask
  --agent drive`, `init` or `workflow` (and `byj --prompt` with one) had
  failed at once with "invalid loop tree: unregistered fns: :session/…";
  the agent's loop now runs as the turn's tree, as it does for a subagent.
- **`/workflow` keeps a project's workflows.** `agent$workflow` lists the
  workflows `.brainyard/deps.edn` names, shows one whole, and adds, changes
  or removes one as you ask. Each change is shown to you first, and written
  through `byj deps write`'s checks only on your yes (RFC-076).
- **`/workflow run` runs one.** `/workflow run fix byj-abc` takes the work
  — words, or a bead or GitHub issue first — through the workflow's stages,
  each a turn of its own told its role, the project's goal and scope, and
  what the last stage handed it. After each stage, what it hands on is
  checked (files changed, commits, its answer, a bead closed), and the
  workflow's master role judges it: hand on, go again (three turns a stage),
  or stop with a question for you. The profile's `:usd` and `:failures`
  limits hold. A bead or issue the run works is claimed, and closed at the
  end as the profile allows. Runs are kept in your home (`byj project path
  workflow-runs`); `/workflow` lists them and keeps your verdict on one. New config:
  `:workflow-max-steps` (30), `:workflow-stage-attempts` (3).
- **A workflow run can work apart, and a role can have its own session.**
  `/workflow run feature … in a worktree` works on a branch of its own
  (`workflow/<workflow>-<n>`), each stage in a session there. A role whose
  `:session` is `:own` gets a session of its own, in a new worktree when it
  says `:worktree`. Each session's permission prompts come to you. The
  run's sessions are bound to their roles in `deps-local.edn`, so `byj
  deps` sees them. The report closes them and says the worktrees, which are
  kept for you to merge. What those sessions spend counts toward the
  profile's `:usd` limit. New config: `:workflow-stage-timeout-ms` (an
  hour).
- **`byj workflow runs [N] [--json]`** gives the runs `/workflow` keeps, as
  data for a client: byj's contract, `contract/workflow/runs.json`. `byj
  workflow verdict N pass|changes|fail [NOTE]` keeps your word on one.
- **`byj doctor` says byj-share and Codex.** What is installed lists
  byj-share's copies on PATH after byj's, each with its version and how its
  owner updates a shadowed one. When codex is installed, a Codex section says
  its sign-in (`codex login status`: ChatGPT or an API key, never the key) and
  its plan's windows as Codex last reported them, as Claude Code's are said.
  `byj doctor --json` gives both: `installed` names each copy's command, and
  a new `codex` field (byj-rys).
- **An ACP client gets each turn's recap and the next prompt.** The recap
  the full-screen UI shows under a turn (`recap: …`) is sent when it is
  written, as a notice marked `recap` with its turn, and a loaded session
  replays each turn's recap after its answer: the snapshot keeps them by turn
  (`:recaps`, the newest 200). `session/load` answers the next prompt the
  last turn suggested, `_meta.brainyard.nextUserPrompt`, and a direct tool
  call whose result suggests one says it in its prompt's answer (byj-s5h).
- **`/quit` and `/exit` no longer stall an ACP or SDK session.** Typed in a
  session an application opened, they ended it under the application, and
  every prompt sent after waited for ever. The application ends its
  sessions, so they are refused there; and a session that ends any other way
  refuses what is sent after it (byj-6sd).
- **`session/prompt`'s answer says the model the session asks now**
  (`_meta.brainyard.lm`), a command's too: a client shows the model `/model
  NAME` switched to (byj-11o).
- **`/drive` works a profile's GitHub issues as well as its beads.** It
  goes through the trackers in the order the profile's `:issues` lists
  them. From GitHub it takes the oldest open issue that no one is
  assigned and that is not labelled `human`, in the profile's
  `:github-repo` or else the origin's. It claims the issue by assigning it
  to gh's user, works and checks it, and closes it with `gh issue close`
  as the profile allows. After its last turn without finishing, it
  unassigns the issue, labels it `human` and comments on it. Each
  issue's id is `#N`. A profile naming only Linear or Jira still stops
  the run. Set `:gh-path` to look gh up somewhere other than PATH
  (byj-m6f).
- **`/init`'s check marks the profile ✗ when the project has not set up a
  tracker the profile names.** That is beads with no `.beads/`, or GitHub
  with no `:github-repo` and no github.com remote. Linear and Jira are not
  checked, since the profile holds no credential for them (byj-5im).
- **`/init`'s check and `byj doctor` report a project's dependencies.**
  When `.brainyard/deps.edn` is there, a line says what reading it
  dropped and the errors and warnings of its projects: one not on this
  machine, a provide missing or at the wrong version, an origin that
  differs, commits since `:seen`. It is ✗ on a problem or an error. Roles,
  sessions and handoffs stay with `byj deps` (byj-g6o).
- **`/drive` no longer works beads in a project whose profile keeps its
  issues elsewhere.** When the profile's `:issues` name GitHub, Linear or
  Jira and not beads, the run stops and names those trackers. A profile
  that names no tracker is still driven through beads. `/init` offers
  `/drive` only when the profile keeps its issues in beads, and both now
  say "the project's ready beads", since the goal no longer has an epic
  (byj-y0u).
- **A new shipped agent, `agent$general-purpose`**, for a whole task that
  no specialist fits: research, analysis, writing, a change across files, a
  chain of tool calls. It is brainyard's `react-agent` under that name: the
  ReAct loop with every tool its caller has except itself. Its instruction
  tells it to break the goal into ordered steps (a `todo$` checklist for a
  long task) and to pick a tool for each step, whether the shell, files,
  MCP servers, skills or the other agents. It checks every result, and on
  an error or a surprise finds the cause and revises the plan until the
  goal is met. It answers with the outcome, how that was checked, and what
  is left (byj-63b).
- **A handoff or workflow link in `deps.edn` can give an issue**, not only a
  bead: `{:kind :issue :id "#42"}` is ready when the issue is closed in the
  tracker of the profile's `:issues` that holds it — GitHub through `gh` in
  the profile's `:github-repo`, beads through `bd`; a `KEY-123` in Linear or
  Jira is said as not checked yet, and `:tracker` names one outright.
  `{:kind :bead …}` keeps its meaning (byj-ykq, #3).
- **The profile says where the project's issues are kept, and the goal has
  no epic** (RFC-073, byj-yq9): `:issues [{:tracker :beads} {:tracker
  :github :github-repo "owner/name"} …]`, one tracker or several of
  `:beads`, `:github`, `:linear` and `:jira`, each with its place
  (`:github-repo`, `:linear-team`, `:jira-site`, `:jira-project`) and a
  `:name` to tell two of one kind apart. `/init` writes it (beads, and
  GitHub with a github.com remote) and files its first issues under no epic,
  `profile$edit` replaces it whole, and AGENTS.md's block says it in one
  line. `:goal-epic` is deprecated: an older profile still loads, nothing
  reads it, `/drive` works the project's ready beads, and `profile$edit`
  drops it when it writes.
- **The right rail is ctrl+r**, no longer ctrl+t; `/right` still opens and
  closes it (byj-0x0).
- **A session `byj acp` holds can listen, and be shared** (RFC-053,
  byj-p2q): `session/new`/`session/load` with `_meta.brainyard.channel`
  open its session channel, so another session, a script or a share's
  sidecar puts turns in; the client is told each such turn (the question
  with `injectedBy`, its answer, `_byj/turn` started/ended) and asked to
  allow a share viewer's turn that needs the owner (`session/request_permission`).
  `_byj/share {sessionId args}` runs `/share` for it — start, stop, pause,
  record — the sidecar a background task of the session. A workbench shares
  the sessions it runs this way.
- **A turn's iteration ceiling is 100**, brainyard's: `max-iterations` was
  20 and `subagent-max-iterations` 12. A setting, an agent's own
  `:max-iterations` and `-n N` still set it (byj-d8n).
- **`byj deps`** (RFC-075): a project's dependencies — the projects it uses
  or is affected by, and what a session playing one role hands to one
  playing another — kept in `.brainyard/deps.edn` (committed) and
  `deps-local.edn` (this machine's sessions bound to each role, and what was
  handed). `byj deps --json` reads both, finds each project by its path or
  the registry's origin (an SSH host alias, `git@github-work:o/r.git`, as
  the host `ssh -G` resolves it to), checks what it provides (files there, a binary on
  PATH at a version), lists its commits since it was last reviewed, says
  which sessions play each role and whether each handoff's files, beads,
  branch and note are ready, with every check as `{level kind target
  message}`. `byj deps write [--local]` takes the whole new file as JSON on
  stdin, refuses a schema problem, a cycle or a handoff naming no role,
  snapshots the old file and writes the new one in a stable order. Its
  shape is byj's contract, `contract/deps/deps.json`.
- `/init`'s `.gitignore` excepts `.brainyard/deps.edn` beside the profile,
  so the dependencies' spec can be committed; one an earlier `/init` wrote
  gets the line from the next, and `/doctor` and `/init`'s check mark it ✗
  until then.
- **A session's first question is `-q TEXT`**: `byj -q "explain
  deps.edn"` where it was `byj "explain deps.edn"`; each `-q` is a turn of
  its own, in order. A first word that names no command is now refused as an
  unknown command — on stderr with how to ask instead, exit 2; with
  `--json`, `{"error": "unknown command WORD"}`, exit 1 — where it was run
  as a question: a typo, or a client probing a command an older byj lacks,
  became a model's turn and a saved session. `byj run WORD…` is refused
  too. `byj ask QUESTION…`, `--prompt`, `-q` and `--attach` are as they
  were.

## v0.3.20 — 2026-11-18

- **A project's profile** (RFC-073): what the project is for — its goal,
  scope and done criteria — and how far an agent goes on its own: filing,
  working and closing beads, committing, deciding, and pushing, each at
  `:never`, `:ask` or `:act`, a push and a change of scope never past
  `:ask`; from one of three presets (conservative, collaborator, autopilot).
  It is `.brainyard/profile.edn`, committed, and no tool writes it:
  - `/init` drafts it when you say what the project is for, shows it with
    the epic and first issues it would file, and writes it only on your yes;
  - AGENTS.md shows it in a `BRAINYARD:profile` block, which `/init check`
    and `/doctor` keep in step with the file;
  - `profile$edit` changes it as you ask, showing each field old and new,
    and writes only on your yes, asked every time;
  - the permission gate holds it: an axis at `:never` refuses what it
    covers, one at `:ask` asks you in every mode, one at `:act` leaves it to
    the rest of the gate; a command a profile lets the agent run on its own
    is not put to the auto-mode classifier;
  - a shell line that only reads the profile runs, one that may change it
    asks you, and `rm -rf .brainyard` while it holds a profile or a loop is
    refused.
- **`/drive` works through the project's goal under its profile**: it takes
  the next ready bead under the goal's epic, works it in a turn of its own,
  checks the work tree and the bead, and closes it as the profile says —
  asking you where the profile says to ask, and stopping at its limits. A
  bead gets at most `:drive-bead-attempts` turns in a run (3), then is set
  aside for you, labelled `human`; a bead a cancelled run left claimed is
  released by the next run. `/init`'s next steps offer it once there is a
  profile.
- **`/init`'s `.gitignore` keeps the profile**: `.brainyard/*` then
  `!.brainyard/profile.edn`, and an earlier `/init`'s `.brainyard/` is
  turned into that. It names bd's conservative git default (agents commit
  only when asked) as yours to state, with prompts that write either answer.
- **`byj projects`**: the projects byj and brainyard's `by` have run in, one
  registry on a machine that runs both (`~/.brainyard/projects/`). A session
  registers its project as it starts; `byj projects list|path|add|prune|remove`
  inspect it, `prune` and `remove` asking first.
- **For an application on byj's ACP** (RFC-053, RFC-069):
  - `session/load` replays every turn from the first, not only the last 500
    lines of the transcript, each update naming its turn, a turn's first its
    checkpoint (what a rewind of it goes back to), and each tool call its
    start and duration; a live turn's updates and `session/prompt`'s result
    name the turn, the files it changed and its checkpoint;
  - `_byj/turns/list`, `diff`, `rewind`, `undoTurn` and `undoRewind` take a
    session's turns back by method, answering with what changed on disk; a
    turn a later change conflicts with in every file is said to be kept back,
    not already taken back;
  - `session/new` forks before a turn (`forkBeforeTurn`), and opens a fork
    or a new session in a git worktree of its own (`worktree`), the
    project's work tree left as it was;
  - what a session says beside its answer while it answers — a turn waiting
    for an MCP server, the servers changed, a command's words — reaches the
    client as a notice, marked apart from the answer;
  - `session/new`, `load` and `resume` say the provider and model the
    session runs on, and `session/list` the model a session chose.
- **`byj doctor --json`** and **`byj config`**, for a client that shows them
  in parts: the doctor report as data (the tools, the project's checks, what
  is installed, the account and its windows); every setting with its type,
  default, value, source and whether it may be written, and the providers,
  models and permission modes to choose from. `byj config set KEY VALUE
  [--scope project|user]` and `byj config unset KEY` write one as a
  session's `/config` does — never a permission key, the schema and a secret
  scan first, a snapshot kept. Both shapes are byj's contract
  (`contract/doctor/`, `contract/config/`).
- **A session built while one of its MCP servers finishes starting gets the
  server's tools** from its next turn. It could run every turn without them,
  saying nothing, when the server finished in the moment the session's tools
  were read (#1).
- **A session keeps its own turns to take back.** A session used in the last
  `:changes-days` (30) keeps its newest `:changes-turns` turns however many
  other sessions end, so a long session's first turns can still be rewound,
  undone, forked before or diffed while it is open. Deleting a session over
  ACP deletes its turn refs.
- **A trajectory record names the session's turn** (`:turn`), as `byj turns
  list` numbers it, and a subagent's the turn it ran in; each tool call
  keeps its start and duration. `trajectory$export`'s `:turns` range and
  `session$analytics` name turns the same way.
- **Listing a directory that holds a login or a key is no longer refused**:
  `ls ~/.brainyard`, `stat`, `find` with nothing that opens a file, and
  `list-dir`. Reading what is in it still is.
- **One skill ships in byj**, `skill-authoring`, read-only; a project's or
  your own skill of the same name takes its place, and
  `:builtin-skills? false` drops it.
- **Sharing a session with a recording records it**: `/share start --record`
  started the sidecar unrecorded.
- **byj starts faster on macOS** (0.56 s against 0.76 s), built with jolt
  v0.8.27.

- **A project can add to the ReAct loop without copying it** (RFC-072).
  The loop now has slots, each empty unless a project fills it:
  - after the tools run: what it finds reaches the next iteration as a
    notice;
  - before an answer is final: it can refuse the answer, with its reason,
    up to `:max-answer-checks` times in a turn.

  `byj loops attach SLOT FILE` evaluates the loop with the tree attached,
  and stages it at `/proposals` when it wins. `byj loops detach SLOT NAME`
  stages taking one off. A person accepts either. Attachments live under
  `.brainyard/loops/ext/`, which no tool writes. `byj loops watch` and
  `byj loops revert` treat an attach as they do any loop change, and
  `doctor` names an attachment whose slot has changed. Both slots read
  `:turn-start`, the work tree's snapshot as the turn began, so an
  attachment can judge only what the turn changed and not what it found.
- **A third slot, at the start of a turn** (`:react/ext-question-check`).
  An attachment there can add context for the question: what a search of
  the project, an index or the web found, carried in every call of the
  turn. It can also propose the question asked differently. You are asked
  whether to use it, and only a yes changes the question. The trajectory
  keeps what you asked as `:asked`.
- **A call a loop's tree made says so in the turn's record**: `:node`,
  and `:slot` when a slot's attachment made it. `byj loops eval` and
  `byj loops watch` count tool errors and refusals from the model's calls
  only, so an attachment's check that fails on purpose is not a
  regression.

- **A command with `//` in it is no longer refused as naming a login or a
  key.** jq's `a // b` and Python's `7 // 2` were read as the root
  directory, which holds them all. A refusal now says which word in the
  command reached the login or key.
- **A turn's checkpoint keeps a same-size edit made in the second the
  person's index was written.** It could be left out when the turn ended in
  the next second, so a rewind did not put the file back and the turn's
  diff did not show it (RFC-069).
- **A turn's record says which loop it ran**: `:loop {:hash}` in
  `trajectory.edn`, the hash of the tree as it ran, and `byj flow check
  --json` gives a loop file's as `:expanded-hash` — so a harness running
  byj on a loop of its choosing (`byj ask --loop FILE`) can show every
  trial ran it.
- **What a change to a bundled loop must carry** is written down (RFC-071
  "Promotion to the bundled loops", CONTRIBUTING.md): evaluations in three
  projects or more, every one of them, and the dogfood simulation showing no
  harm.
- **A loop evaluation names its failed calls**: each run's row keeps the tool
  and the first line of what each failed call said (the first five), and
  `byj loops eval` prints them with alike ones together, per arm.
- **A refusal is a call that failed and says so**, in `byj loops eval` and
  `byj loops watch`: a read of a file that mentions refusals was counted as
  one, and `loops watch` missed a gate's block.
- **`byj loops eval --keep` keeps the clones**: it kept each, then removed
  the directory that held them. The report says where they are.
- **`byj loops watch`** compares the turns run since a project's loop last
  changed with the turns before, and when they got worse — costlier, longer,
  more errors or refusals, more turns left unfinished — stages the loop
  before as a revert at `/proposals`. It never accepts one.
- **`byj loops tasks build --judge LM`** asks a judge model, on the light
  tier unless one is named, whether each task's turn did what was asked, and
  keeps its verdict beside the task as a second signal — never the only one.
  It spends at most `--max-cost` (0.25 USD).
- **A rewind says the last turn it came after** ("rewind to turn K's start,
  after turn N"), so a loop's task set knows exactly which turns it took
  back, not from commit times to the second.
- **`byj loops tasks retire ID…`** takes tasks out of a set and releases the
  refs that kept their start commits; a rebuild does not bring them back.
- **`byj loops eval` runs each turn in a byj of its own under the macOS
  seatbelt**, its clone the place it may write, so a shell command in a
  candidate's turn cannot reach the project by a path the gates miss;
  unsandboxed off macOS, and in the evaluating byj with `--in-process`. The
  report says which. A lead on too few tasks to test is no longer a win.
- **A loop's task set finds its own check.** `byj loops tasks build` takes,
  when given no `--check`, a dogfood plan's stage checks (`--plan FILE
  [--stage ID]`), else the set's own, else the project's new
  `:check-command` config key, and says which it took.
- **`byj loops propose CANDIDATE`** evaluates a candidate loop and stages it
  at `/proposals` only when it wins; otherwise it says why and stages
  nothing. `byj loops propose --bundled` evaluates byj's own loop against a
  project's: when the project's no longer beats it, its removal is proposed —
  what `byj doctor` now names once an upgrade changed the loop it was made
  from.
- **`byj loops eval CANDIDATE`** runs a candidate loop against the loop in
  force on a task set (`byj loops tasks build`): each run a headless turn in
  a clone of the repository at the task's start, so nothing of the
  project's is touched; scored by the task's checks, compared per task, with
  guards on cost, iterations, time, tool errors and refusals, and a
  `--max-cost` after which no run starts. The report is written under
  `.brainyard/loops/evals/`. A live model costs money: it runs when asked.
- **A better loop is a proposal at `/proposals`** (`loop/…`): staged with its
  evidence and why, shown as a diff of the expanded tree against the loop in
  force, and made the project's loop by a person's accept — from the next
  session, which the session says. A candidate that fails `flow check`, or
  names a permissions setting, is not staged; one proposed against a loop
  that has since changed is not accepted. `byj loops revert [LOOP]` stages
  the loop before the last change as a proposal of its own.
- **No tool writes a project's loop.** A file in `.brainyard/loops/` is the
  project's loop from the next session, so writing one, its `history.edn` or
  the directory is refused for every tool in every mode, `flow$patch`
  included, and for Claude Code and Codex through byj's hook; a shell command
  that names one is refused too. Reading one is not. Write a candidate loop
  to another file and try it with `--loop`.
- **`flow$patch` meets the path gate**: the file it patches is checked
  against the allowed directories, as `write-file`'s is.
- **A workflow's predictor step is drawn behind `◇`**, a tool's behind `⏺`:
  `agent$claude`'s view showed `claude/plan(…)` and `claude$open(…)` alike,
  so its choice of session and brief read as a tool the model had called.
  `claude/plan` is a predictor, a model call the loop makes; `claude$open`
  is a tool.
- **Under Codex, byj's hook refuses what it would ask a person about**,
  where before it answered "ask", which Codex rejects as unsupported, so the
  call ran as if byj had said nothing. Codex's hook cannot ask, and its
  default mode runs a sandboxed command unasked, so byj refuses it and says
  why, for the model to ask you; allow it in byj's config to let it run.
  Claude Code is still asked.
- **byj's hook for Claude Code and Codex answers in tens of milliseconds**:
  the command `byj hook claude-settings` and `byj hook codex-flags` install
  now asks `byj hook serve`, a byj kept up on a unix socket
  (`~/.brainyard/hook.sock`), with curl, so a tool call no longer pays byj's
  start — 36 ms against 0.63 s, measured. The first call finds none,
  is answered as before and starts it; it exits after 20 minutes with no
  call, and when byj is upgraded. A command installed before still works, at
  its old cost: print the settings again to get the new one.
- **`byj hook claude-settings`** is the new name of `byj hook settings`, which
  prints the Claude Code settings that install byj's gates as its PreToolUse
  hook: named for the agent, as `byj hook codex-flags` is. `byj hook
  settings` still answers, for a script written against v0.3.18 or v0.3.19.

## v0.3.19 — 2026-11-12

- **byj for arm64 Linux** (Graviton, Ampere, a Raspberry Pi 4 or 5 on a
  64-bit OS, a Linux container on an Apple-silicon Mac): a release now has
  `byj-<version>-linux-arm64`, and Homebrew on such a machine installs it.
  jolt publishes no arm64 Linux build, so the release builds jolt from its
  source first, as jolt's own release builds its x86_64 one; byj's suite
  runs on it nightly.

## v0.3.18 — 2026-11-12

- **`byj` alone starts a session.** `run` is now the default command:
  `byj` opens one, and `byj "explain deps.edn"` opens one whose first turn
  is that, as `claude "…"` does. One question answered and done is
  `byj --prompt "…"` (or `byj run --prompt`), as `claude -p` is; `-p` is
  still `--provider`. `byj ask "…"` is unchanged, so a script that runs
  `byj "…"` for one answer should say `byj ask` or `--prompt`.
  `byj --attach SESSION "…"` still asks that session.
- **`claude$await` shows a reply that came before the wait began.** A
  delegated Claude Code session that answered between `claude$say` and
  `claude$await` had its reply returned but never streamed as progress;
  each wait now picks up where the last one stopped.
- **Every source file names its licence**: the two-line SPDX header,
  `Copyright (c) 2026 Grumatic, Inc. and byj contributors` and
  `SPDX-License-Identifier: MIT`. `LICENSE` and `NOTICE` name the
  contributors too, since a contribution signed off under the DCO stays its
  author's.

## v0.3.17 — 2026-11-11

- **byj is published**, under the MIT License, from a repository of its
  own. Releases before it were made while byj was developed in a private
  one; their notes were not carried over, and the tap keeps their binaries.
- **byj is released alone** (RFC-029): a release is byj and nothing else,
  and on the tap it is always the latest release, which `byj update` reads,
  so a byj installed before updates as it did.
- **A bash call that leaves something running no longer ends your shell on
  Ubuntu** (provenance P-62): stopping what it left now names the process
  group in a way Ubuntu 22.04's `kill` reads as that group, not its own.
- **What a delegated session leaves running in a worktree that is removed is
  stopped on Linux too**: a deleted directory reads as `<path> (deleted)`
  there, and byj now sees it.
