**byj v0.3.27** — a long turn on a Claude model costs much less; memory works in Korean and across languages; a turn can be reviewed before its answer is final; the shell command rules read a line as bash does; ctrl-c cancels the turn again; the full-screen session shows less by default. Full notes in `CHANGELOG.md`.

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
