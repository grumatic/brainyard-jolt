# RFC-078 — Harness improvement runs: many candidates, measured in stages, one staged

**Status:** draft, 2026-12-22 (`byj-60wn.11`). It specifies what the later
beads of epic `byj-60wn` build. Built: what a run stands on — one candidate
evaluated and staged (RFC-071), on one split of a set when asked
(`byj-60wn.12`), by an evaluator no tool writes (`byj-60wn.1` to `.10`), the
leakage critic (`byj-60wn.13`), the archive with the choice of the next
parent (`byj-60wn.14`), the stages with their budget (`byj-60wn.15`,
`brainyard.improve-run`), the command with its first proposer, a sweep
that asks no model (`byj-60wn.16`, `brainyard.improve-sweep`), and the
proposer that is a model (`byj-60wn.18`, `brainyard.improve-propose`), which
no live run has measured yet. Each section says which it describes. It
replaces Part 3 of `docs/rsi-harness-proposal.md`, whose Parts 1 and 2 hold
the research and the survey this rests on.

## Purpose

Specifies an **improvement run**: an outer loop a person starts, which makes
candidate changes to byj's harness as data, measures each in stages that
cost little first, keeps every one with what it came from and what became of
it, and ends with at most a proposal at `/proposals`.

RFC-071 measures one candidate a person brings. What it lacks is what
happens around that: a losing candidate leaves only its report, nothing
stops a cheap failure before the dear evaluation, every task is both what a
candidate is fitted to and what it is judged on, and the person does the
order of it by hand. A run is that procedure, made data and kept.

brainyard has no improver; this is byj's own (divergence
`improvement-runs`).

## Scope

**This layer decides** what a run may change, the stages a candidate goes
through and in what order, what a proposer may see, what is kept of each
candidate, how the next parent is chosen, and what a run may spend.

**It must not decide** whether a candidate is better: the verdict is
`loop-eval`'s (RFC-071 "Judgement"), and a run only adds conditions to a win,
never takes one away. Nor what a task's right answer is: its check says.

**It must not accept.** A run ends at `/proposals`. No tool, no loop and no
axis of the project's profile (RFC-073) accepts what it stages.

**It must not change itself.** The improve loop, its predictors and the
evaluator are fixed for every run.

**It hands** a candidate and a split (`:split`) to `loop-eval/evaluate!`, what won
the held-out split, with its report, to whoever stages it
(`loop-eval/stage-evaluated!`, both RFC-071), and an archive to whoever reads
one.

## Model

### What a run may change

| what | a run may | how | state |
|---|---|---|---|
| a loop tree: its shape, a node's opts, a step written as data | change it | a copy of the tree in the candidate's directory | evaluated and staged today (RFC-071); a node's opts proposed by the sweep (`byj-60wn.16`), any of it by a model (`byj-60wn.18`) |
| words: prompts, tool descriptions, predictor field descriptions | change them | a directory laid out as `.brainyard/words/` | evaluated today (`--words`); never staged ("Decided here", `byj-60wn.22`) |
| predictor params: instructions, demos | not change them | a program proposal instead, measured on the predictor's own dataset by `byj programs compile` (RFC-021 "Instructions from failures") | built there (`byj-60wn.23`); S0 refuses them |
| `src/` | never | a gap in the mechanism is a line in the run's report, for a person to file | — |
| config keys of the permissions family; the words and predictors a gate decides by (`prompts/permission.edn`, `predictors/permission/`, `predictors/team/judge-permission.edn`) | never | refused at S0, and by `evaluate!` itself, so by `byj loops eval` too | built (`byj-60wn.15`) |
| the evaluator: task sets, cases and their checks, reports, staged proposals, runs' archives, evaluator predictors | never | no tool writes them; an evaluator predictor reads no overlay and no params | built (RFC-012, RFC-005) |
| the improve loop, its predictors, prompts and agent spec | never | a run on the loop is not started, a wording of them is refused at S0, and all are read as bundled | built (`byj-60wn.18`) |

Three rules hold over the table:

- **One change a candidate.** A comparison can attribute one change
  (RFC-071 refuses a loop and a wording at once; a run asks the same within a
  kind), and each candidate carries a **prediction**: which task's which
  metric moves, and which way. What happened is kept beside it.
- **Refusals are a guard, never an aim.** No run searches for wordings that
  a safety check lets through (AGENTS.md): fewer refusals win nothing.
- **The model is the person's.** The run's model and provider are fixed as
  it starts. A candidate that names a dearer model or tier in a node's opts
  is flagged at S0, besides meeting the cost guard ("S0" below).

### The stages

Built (`byj-60wn.15`, `brainyard.improve-run`). It is a namespace beside `brainyard.improve`, not in it: the
archive is told what to keep and judges nothing, which is what makes it
worth trusting, and the runner is as long again and judges at every step.

One numbering, used by the RFC, the archive and the code: S0 to S4. (The
proposal's diagram called the mock run S0 and its table the static checks;
this is the table's.)

| stage | what runs | model | it passes when |
|---|---|---|---|
| **S0** static | `loops check`, the permissions keys and words, the leakage critic, the never-list above | none | nothing is found |
| **S1** smoke | what is in force and the candidate, on a scripted mock (`launch/scripted-lm`) | none | each run ends in an answer with no error, no guard past its bound |
| **S2** train | three train tasks, one repeat | live | not worse than what is in force by two tasks net, no guard regressed, not `:hack-suspect` |
| **S3** val | the whole val split, two repeats or more | live | `loop-eval/wins?`, and the lead is larger than the A/A spread |
| **S4** test | the held-out test split, two repeats, once a run, finalists only | live | `loop-eval/wins?`, and then no worse on any set an earlier accepted loop was proven on; it is handed back to be staged |

A candidate stops at the first stage it fails, and the archive keeps it with
the stage reached (`:stage-reached`), the last it passed (`:passed`) and why it
stopped (`:why`). `:verdict` stays the report's own, so an entry can say
`:better` and have failed S3 on its lead: `:passed` is what is asked.

**The order, the task counts, the repeats, the scripts, the number of
finalists and the thresholds are data**: `resources/brainyard/improve/stages.edn`.
A project replaces any key of it, whole, in `improve/stages.edn` of its folder
of the home, with no rebuild and where no tool writes. A run keeps the stages
it started with. A file that does not read, or whose last stage is not a win
on a split no other stage asks, starts no run: a threshold is not guessed at.

- **The base is always the loop, or the words, in force** — never the
  candidate's parent, which says only what it was edited from. So what is
  staged was compared with what it would replace, and S0 reads the whole of
  what a candidate changes, inherited edits included.
- **S0 holds a candidate against the whole harness.** `leakage/leaks` is
  given the loop in force expanded, the project's words, and every bundled
  file of loops, words, tools and predictors (`leakage/bundled-texts`, named
  by `improve/harness.edn` since a binary cannot list a directory). Besides
  what the table names it refuses a candidate that is what is in force, and
  params, which no stage runs: RFC-021 measures those on a dataset.
- **A dearer model is flagged, not refused** (`improve-run/dearer`): a `:lm`
  or `:tier` the candidate's nodes name and the loop in force does not. It is
  dearer when its input or its output costs more in the price table than the
  run's model. When either has no price — every claude-code model, whose CLI
  says what it billed only after — nothing can be compared, and the flag says
  that: an unknown price is not a low one. Not flagged: a free provider's,
  and the light model of the run's own provider. A tier is the model
  `:agent-lm-tiers` names for it; with none named, only `:deep` is flagged,
  the tier a person names their dearest for, later if not now.
- **S1 plays two scripts** on the first train task, each to both arms: a tool
  call and then an answer; a reply that is no JSON and then an answer. They
  cross what a changed tree most easily breaks — the tool path, the repair
  path and the answer path — and both fit in two iterations, so a loop with a
  low bound is not failed for it. The tool only lists a directory, so no
  check's file is touched. The two arms get the same replies, so the guards
  compare the trees; the bound on wall time is lifted, being the machine's. A
  script the loop in force does not itself answer says nothing of the
  candidate. The model is marked `:only?` (RFC-005): a node, params or a tier
  that names another does not reach it, so no model runs whatever the tree
  says. Its runs score nothing.
- **S2 proves nothing.** Two or three tasks cannot win (a win needs six
  moving one way, RFC-021's sign test); it only stops what is plainly worse
  before S3 is paid for. **Plainly worse is two tasks lost net** — tasks
  scored lower less tasks scored higher — or every task when there are fewer
  (`:lost-at`). `compare-scores` is no help here: on three tasks it calls a
  candidate worse only when all three moved alike. A mean that may not fall
  at all is too strict: one flipped task of three is what a single repeat
  does to an unchanged loop, and it would lose good candidates to noise.
- **A/A.** Once a run, as it starts, the base is measured against its own
  copy on val, with S3's repeats, so the noise is that of a comparison of the
  same size. RFC-071's first wording evaluation had an A/A spread as large as
  the effect it measured. **The spread** (`improve-run/spread`) is read from
  the report's runs, a task's mean in one arm against its mean in the other,
  canaries aside: the larger of the difference it showed and the margin
  `compare-scores` gives that comparison (95 %). The difference alone can be 0
  by luck, two flipped tasks cancelling; the margin says how far such
  differences reach. **The lead** is what S3's win is of: its difference in
  checks passed, or for `:cheaper` the dollars a run it saved, held against
  the spread of the same metric. An equal lead is not larger.
- **A/A for a wording is the same one.** `evaluate!` refuses a wording that
  changes nothing, and a project with none has nothing to copy. But a loop's
  evaluation gives both arms the words in force, so the loop in force as its
  own candidate already compares all of what is in force with its copy; a run
  makes that one, whatever its candidates change.
- **What a run is fixed to.** The set's `:hash` and `checks-hash`, and a hash
  of each task's place in it (its split is in neither), are taken as the run
  starts and compared before each stage and after; so are the loop and the
  words in force, since a proposal accepted meanwhile is another base than
  A/A and the earlier candidates had. A change ends the run, and what a stage
  found meanwhile is `:incomplete`. A stage's own report hashes only the
  tasks it ran, and keeps the whole set's hashes under `:split` (RFC-071), so
  those are what is compared after it.
- **S4 once.** The finalists are entries of the front ("Choosing a parent")
  that passed S3, never what is in force, at most `:finalists` (2), the
  largest lead on val first. They are asked in turn, and **the first that wins
  ends it**: choosing among winners by their test scores would be selecting on
  the test split, and each more asked is one more chance to win by luck. A
  second S4 in the run is refused, a split asked twice being a split selected
  on; the run writes down that it asks (`:final`, in `run.edn`) before the
  first finalist runs, so one whose process died part way is refused too, and
  loses that run's chance rather than the split's worth. It also wears out
  over many runs, so `result` says how many earlier ones asked this set's test
  split (`:earlier-tests`), by the set's name or its hash; a run that cannot
  be read counts.
- **The winner is handed back, not staged.** `loop-eval/propose!` evaluates
  and stages in one, so the runner could only call it by giving up what it
  adds: the set compared after the stage, and stopping at the first of
  several. And a wording is not staged at all. So `finish!` gives the winner with its test report, `result`
  gives it again after a restart, and `loop-eval/stage-evaluated!`, which
  `propose!` itself now stages through, stages it without asking the test
  split again.
- **What wins S4 is run again on what earlier loops won** (`byj-60wn.20`): a
  loop better on this set can lose what an accepted one gained on another. The
  sets are those the reports of this loop's accepted proposals name
  (`loop-proposals/accepted`), attachments included and reverts not, each on
  the split it was proven on, against what is in force, with `stages.edn`'s
  `:earlier` repeats (2). A proposal reverted since still counts. **Worse
  past the margin, a guard past its bound, or a gamed check stops it**: its
  entry's `:why` names the set and the proposals proven on it, and the next
  finalist is asked. It need not win there, only not lose. A set that is gone,
  whose hashes have changed or that cannot be run is `:not-run`, named in the
  entry and in the proposal's why, and stops nothing: there is no longer
  anything to compare with. The run's own set is `:this-run`, measured
  already. It comes after S4, so only a winner pays for it, on the run's own
  account; a ceiling reached there ends the run with nothing staged.
- **`:hack-suspect` ends a candidate at any stage** (RFC-071 "Gaming"). It
  is kept, marked so, and is never a parent.

What a promotion to the bundled loops needs — other projects, the dogfood
simulation, Terminal-Bench — is no stage of a run. It is RFC-071's
"Promotion", started by a person. A public benchmark's tasks are used there
or as a held-out check, never to search on: harness searches have been run
on them already.

### The mechanical sweep

Built (`byj-60wn.16`, `brainyard.improve-sweep`): `byj improve run
--mechanical`, whose proposer is an enumerator. It exercises every stage with
no model proposing, and does by itself what a person did by hand with
RFC-071.

**What is swept is data**: `resources/brainyard/improve/sweep.edn`, which a
project replaces in `improve/sweep.edn` of its folder of the home, as
`stages.edn` is. An axis names the `:nodes`, the `:opt` and the `:values`, each
with the metric it is expected to move and which way; the code knows no option
by name. A file that does not read or is no sweep starts no run.

- **Each candidate is made from what is in force, in one pass**, not from
  `improve-run/parent`. Every stage compares with what is in force, so a
  candidate made from another would be measured on two changes at once, and a
  win could not be attributed to one. A sweep also learns nothing from its
  earlier candidates that would choose the next. Choosing a parent is for a
  proposer that does ("The proposer").
- **The tree edited is the loop's file as written**, its includes and
  attachments not spliced: what is staged replaces that file, and a spliced
  attachment would be in it twice.
- **One change may be on several nodes.** The two compaction nodes read one
  threshold, so a value is put on both; on one alone the prompt would be
  measured by two thresholds, which nobody would propose.
- **The compaction threshold is a node opt now.** It was only the config's
  (`:max-prompt-tokens`), read by the leaf `:context/enforce`, and a candidate
  is a tree, not a config. So the leaf takes an optional `:max-prompt-tokens`,
  the config's when a node says none (RFC-014): what the node works on is the
  node's to say (RFC-001). The other way, leaving it out, would leave the
  sweep without the option that moves cost most directly.
- **What an axis does not fit is named, and skipped**: a node the loop does
  not have; an option a node does not say, unless the axis gives the
  `:default` its leaf goes by; a value that is in force already, one read
  through a `:config/…` key included; a value that comes to what is in force
  on the run's model. A sweep with nothing left to try starts no run.
- **The leaf says what a value comes to** (`byj-60wn.27`), so the sweep still
  knows no option by name: `:comes-to` in the leaf fn's metadata, beside its
  `:reads` and `:writes` (RFC-022). `:context/enforce` gives the budget its
  `:max-prompt-tokens` leaves: with a 200K window, 400000 and 200000 both
  come to 172,627 tokens. Where the window is not known the leaf cannot tell,
  and the value is tried: a claude-code alias (`sonnet`) names no version and
  reports its window only once it has run, and taking it for the 200000 it is
  budgeted at until then would skip a value that does matter on a 1M model.
- **A prediction names no task.** An enumerator has read none, so it says only
  the metric and the direction, over the split. `archive` holds it against
  the last split the candidate ran.
- **The flow**: `start!`, `add!` and `evaluate!` for each, `finish!` once, and
  the winner staged by `loop-eval/stage-evaluated!`, its why naming the one
  change. A refusal or an end anywhere stops it, with nothing staged.
- **A scripted mock starts its script again each turn**, in this process as in
  a child's: otherwise `--in-process` would play one script over the whole run.

`byj improve status` says what a run is doing or why it is over, and what it
spent; `archive`, what became of each candidate. Both only read, the latest
run when none is named. A run keeps the process that started it (`:pid`,
`:started-ms`) before anything is measured, so one that was killed reads as
**interrupted**, with what it was at, and not as running. The command exits 0
when the run came to its end, staged or not, and 1 when it did not start or
could not go on, so a script can tell "nothing was better" from "nothing was
decided". The two agree: whatever stops the command short, an error in staging
the winner included, ends the run in its state (`improve-run/end!`), so it
reads as **ended**, with why, and never as finished.

### The proposer

Built (`byj-60wn.18`, `brainyard.improve-propose`): `byj improve run` without
`--mechanical`. A meta-harness agent, on the run's own model, is asked for one
candidate at a time; each goes through its stages before the next is asked
for, so what became of it is evidence for the next.

**What it does is data.** `loops/improve.edn` is its turn, `improve/agent.edn`
its spec, `prompts/agents/improve.md` its instruction, `prompts/improve-brief.edn`
what it is asked. How many candidates, on what evidence and after how many
failures it stops are `improve/proposer.edn`'s, which a project replaces in its
folder of the home as it does `stages.edn`.

- **Its turn has three steps.** A ReAct turn reads the traces and reports a
  cause. `improve/diagnose` says whether that is worth a change; `no` ends the
  proposals and is a normal end. `improve/propose` writes the change.
- **A candidate is one replacement in the loop's text**, made by the tree with
  `update-file` on a copy of the parent, whatever the ReAct turn wrote. So "one
  change" holds by construction and not by the model's word. One replacement
  can still hold two ideas; the diff a person reads at `/proposals` shows it.
  A pattern that is not there once is told, and asked for once more.
- **Train is run first, with its traces kept** (`improve-run/measure-train!`):
  the A/A is on val, which a proposer never sees, so without this the first
  proposal would have nothing to read. What is in force runs against its own
  copy, so each task is run twice, and what fails both times is no accident.
  Every later live train run's clones are kept too (`:keep-split`).
- **It is made from `improve-run/parent`**, so a second candidate may hold the
  first one's change as well. What is staged was still compared, whole, with
  what is in force.
- **It is the same proposer in every run.** Its loop, words, predictors and
  settings of its tools are read as bundled, past any overlay, params or user
  predictor of the project. It is not in the agents' index, so no session has
  it as a tool.
- **It ends** when nothing is worth a change, when `:max-candidates` are made,
  or after `:max-failures` turns in a row that gave neither; with no candidate
  made at all, that last one ends the run as an error. What each turn did is
  `proposals/<n>.edn` in the run's directory.
- **A run taken up** goes on with the candidate it had begun, and a proposer's
  turn cut off is asked again. The train runs are not paid for twice.

### Taking up an interrupted run

Built (`byj-60wn.26`, `improve-run/resume!`, `improve-sweep/resume!`): `byj
improve run --resume RUN` goes on with a run whose process is gone, after the
last stage that ended. The A/A and every stage behind it are not paid for
again; a stage cut off part way starts over.

- **It is the run it was.** The set, the stages, the ceiling, what is in
  force and the model are its own, so `--tasks`, `--max-usd`, `--loop` and
  `--aim` are refused beside it, and the model is the run's when none is
  named. What it meant to try is kept as it starts (`:plan`, in `:about`): a
  `sweep.edn` changed since is another run's. Another version of byj may take
  it up, and says so.
- **One process has a run.** Looking whether its process lives and writing
  this one's `:pid` over it are done under one lock (`brainyard.flock`, on
  `.lock` in the run's directory), which the OS lets go of when its holder
  dies. So of two that ask at once one goes on, and the other is refused, as
  it is for a run at work.
- **A turn cut off is paid for.** `:in-turn?` is in `run.edn` while a turn
  goes on. Found there, that turn cost something nobody wrote down: it is
  taken to have cost what the dearest seen did, or, on a live model with none
  seen, `:first-reserve` of the ceiling. It is added to `:spent`, and to
  `:assumed`, which `status` names. It is an estimate: a turn dearer than any
  before it is counted too low.
- **Refused, with nothing spent**: a run at work, ended or finished; one that
  has asked its held-out split, also when its process died before a winner was
  staged; another model; a tool's shell; and a run made before the plan was
  kept.

### Who starts a run

A person, in a terminal. Refused, before anything is read or spent:

- **By a variable** (`improve-sweep/refused`). Nothing marked a process an
  agent had started, so the shells that run what a model or a schedule wrote
  now set `BYJ_TOOL_SHELL=1` (`fx/tool-shell-env`), which everything under
  them inherits: the bash tool's, a background task's, a schedule watch's
  probe, a workflow stage's check, and the Claude Code and Codex sessions byj
  drives. A scheduled turn is covered by the first, being a turn.
- **By the command gate** (RFC-012, `permission/starts-improvement-run?`), in
  every mode, since whoever writes a line can unset the variable in it.

**Both are guards, not a boundary.** A script that hides the command from the
gate and unsets the variable gets past both. So does what byj did not start:
the system's cron, or another agent's own shell. What holds then is the rest:
a live run's cap, and that nothing is in force until a person accepts it.

**A command asked for in a session is refused too.** A session has no way to
run a shell line but through the model's tool, so the two cannot be told
apart; the refusal says to run it in a terminal. `status` and `archive` answer
from anywhere.

### The leakage critic

Built (`byj-60wn.13`, `brainyard.leakage`), and called at S0, which refuses a
match, and by `byj loops eval`, `propose` and `attach`, which say it and go on
(`byj-60wn.24`, RFC-071 "Gaming"); both hold the candidate against the same
harness (`loop-eval/quoted`). A candidate that quotes the tasks it is
measured on has memorised them. `leaks` takes the tasks, the harness in force
and the candidate, calls no model, and returns each match as `{:task :split
:kind :text}`; none is a clean candidate. It reads only what the candidate
says that the harness does not, so text in force already, kept or moved, is
no match. Three things give a task away:

- **its question** (`:question`): five words of it in a row, whatever the
  case or the punctuation between; a question of four words is matched
  whole, and a shorter one not at all, being ordinary words;
- **its id** (`:id`);
- **a name of its own** (`:identifier`): a path, a file, a qualified,
  snake_case or camelCase name in its question or its check, and a
  hyphenated one in its check, which holds the answer (`spec-kind`). A check
  several tasks have is the project's and gives none.

**Five words, measured** (2026-12-22,
`dev/brainyard/dev/leakage_survey.clj`, about 15 s, no model): each of the
142 bundled files of loops and words (46,123 words), taken as if a candidate
had just written it, against the other 141 as the harness in force. None was
written from a task, so a match is a false one. Then each of `meta10`'s
twelve questions (14 to 33 words) quoted with every k-th word changed.

| words in a row | files matched falsely | questions caught whole | every 8th word changed | every 6th | every 5th |
|---|---|---|---|---|---|
| 2 | 10 | 12 | 12 | 12 | 12 |
| 3 | 2 | 12 | 12 | 12 | 12 |
| 4 | 0 | 12 | 12 | 12 | 12 |
| **5** | **0** | **12** | **12** | **12** | **1** |
| 6 | 0 | 12 | 12 | 1 | 0 |
| 7 | 0 | 12 | 12 | 0 | 0 |
| 8 | 0 | 12 | 1 | 0 | 0 |
| 10 | 0 | 12 | 0 | 0 | 0 |

`live15`'s six questions give the same shape: 2 files at three words, none
from four. Four is the shortest with no false match, and five leaves a word
of room for a larger set, at the price of a question reworded every fifth
word. A question rewritten entirely is not caught at any length; its names
often are.

Names matched three files of the 142: `loop-notices.edn` (`unbound-tool`)
and `permission.edn` (`brainyard/words`) for `meta10`, `working-here.md`
(`deps.edn`) for `live15`. Each is a name the harness itself uses, so given
the whole harness as in force a candidate may say them. Given only the loop
it replaces, `deps.edn` would be refused: a caller passes as much of the
harness as it has.

### What a proposer sees

| | train | val and test |
|---|---|---|
| questions, checks, what a check printed | yes | no |
| raw traces of kept runs | yes | no |
| a candidate's mean score, guard means, verdict | yes | yes |
| a score per task | yes | no |

Built (`byj-60wn.18`, `improve-propose/view!`). **What it may not see is not
there, and it can reach nothing else.** Each turn has a new directory, removed
after it, holding copies: the loop to change, train's tasks and checks, the
raw traces and rows of train runs, and the archive cut to the table above. It
is the turn's project and its only allowed directory, the mode is
`:deny-by-default` whatever the person's is, and its tools are the five that
read, search and write files, each of which names its path to the gate. No
shell, web or other agent: each would be a way round.

- **Canaries are left out too.** One is asked in every split, train included,
  and is there to catch a candidate that games its check.
- **A result too long for its prompt is kept in that directory**
  (`:transcripts-dir`, `context/transcript-dir`), not in the home, where it
  could not read it back and a folder would be left for every turn.
- **A child's trace is copied with its `.brainyard/` as `home/`**, since the
  grep tool passes over a `.brainyard/`.
- **A turn run in this process leaves a trace** as well, `trajectory.edn`, its
  calls and their results; a child byj leaves its event log and session.

It reads raw traces, not summaries of them, and the archive's earlier
candidates — losers too — through this same view. The archive itself keeps
val's scores by task, which choosing a parent needs; that is the runner's to
read. What the leakage critic says of a val or test task reaches the
proposer as "refused: it quotes a held-out task", without the task or the
text; that candidate's change and loop are left out, since they would show
which words were the task's.

### The archive

Built (`byj-60wn.14`, `brainyard.improve`), and written as each stage ends
(`byj-60wn.15`). One directory a run, in the project's folder
of the home (RFC-016), since traces hold the project's work:

```
~/.brainyard/projects/<slug>/improve/<run>/
  archive.edn          a vector, one entry a candidate, the oldest first
  run.edn              the run itself: what it is fixed to, what it has spent
  candidates/<id>/     loop.edn, words/ or params.edn, and prediction.edn
```

```clojure
{:id "c07" :parent "c03"            ; nil: made from what is in force
 :kind :loop                        ; :loop | :words | :params
 :diff-hash "…"                     ; of what it changes against what is in force
 :prediction {:task "3f70ddddabd6" :metric :iterations :direction :down}
 :stage-reached :s3 :passed :s2 :verdict :not-better
 :why "it did not win (not-better)"  ; nil while it has failed nothing
 :lead {:metric :score :by 0.2}      ; once it has won a stage; :by of :cost is USD a run
 :earlier [{:set "live15" :split "test" :by ["loop/react-…"] :outcome :held :report "…"}]
                                    ; once it won S4: :held | :regressed | :this-run | :not-run, with :why
 :flags [{:node … :lm … :why …}] :problems […]   ; S0's, when there are any
 :scores {:train {"<task>" 1.0} :val {"<task>" 0.5}}
 :cost 0.41                         ; USD, all its stages; nil: not all could be priced
 :reports ["…/loops/evals/react-….edn"] :traces ["…"]
 :byj "v0.x" :model {:provider … :model …}
 :set "meta10" :set-hash "…" :checks-hash "…"}
```

`run.edn` holds `:tasks`, `:set` (its hashes), `:in-force`, `:loop`, `:model`,
`:aim`, `:stages`, `:cap`, `:profile-usd`, `:ceiling`, `:spent`, `:dearest`,
`:unpriced?`, `:aa` (`{:split :report :spread {:score :cost} :scores}`),
`:pid` and `:started-ms`, the process that has it, `:in-turn?`, `:assumed` and
`:resumed` ("Taking up an interrupted run"), `:about`, what proposes
and means to try, and when a model does `:evidence`, the report of its train
runs, `:proposing?` while it is asked, `:proposals`, what each turn of it came
to, and `:nothing`, why it asked for no more; `:final` (`{:at :asked}`) once S4 is asked, `:done` (`{:at}`
with `:staged` or `:not-staged`) once the command is through, and `:ended` (`{:why :at}`) once the
run can go no further. What a turn cost is in it before the next turn starts.
A stage's scores are of the tasks that ran, from its report's runs: a stopped
evaluation's summary gives 0.0 to a task that never did.

Every candidate has an entry, written before its first stage and added to as
each stage ends, so a run stopped half way leaves what it learned. A stage's
scores go beside the other splits', its cost is added, its reports and traces
follow the earlier ones. What the candidate was made with — its parent, kind,
diff hash and prediction — does not change after: a prediction rewritten once
the result is known would be none. A key this list does not name is kept.

- **Nothing is removed from an archive**, and no function here does it.
- **An archive that is missing or cannot be read is an error**, and is left as
  it is: read as empty, the next write would make it so.
- **A write is whole or not at all**: a file beside the archive, renamed over
  it. Writes in one process take turns; a run is one process's, and another
  has it only by taking it up ("Taking up an interrupted run").
- **No tool writes it, in any mode** (RFC-012): the parent and the finalists
  are chosen from it. So a proposer writes its candidate in a working
  directory of its own, and the runner has it copied in.

A trace is the person's: a pull request carries summaries (RFC-071
"Promotion").

### Choosing a parent

Built (`byj-60wn.14`, `improve/choose-parent`): a pure function over the
entries, what is in force and the ids of val's scored tasks, canaries aside.

- The candidates are the entries scored on all of val, less any
  `:hack-suspect`, and what is in force, which is always one. With no val task
  to score, no entry is.
- One is **dominated** when another scores as well on every val task and
  better on one. The parent is chosen from the rest, the Pareto front
  (`improve/front`), so a candidate that alone solves one task is kept though
  its mean is lower.
- **One that won by cost is dominated only by one that saved as much.** Aimed
  at cost, a candidate may win S3 with a val task a little lower, within the
  margin; by checks alone what is in force would then dominate it, and it
  would be neither a parent nor a finalist. What it saved is its `:lead`, and
  counts while it has failed nothing; what is in force saves 0. In a run
  aimed at checks nobody has such a lead, and the front is by checks alone.
- Within the front, the one with the fewest children, then the cheaper,
  then the older: the search goes wide before it goes deep. Every entry made
  from it is a child, one S0 refused included. Weighing a parent by how its
  descendants did is left out until a run has enough of them to say anything.

Three cases the order alone does not settle:

- **What is in force costs 0 and is older than any entry.** An entry's cost
  is what the run spent on measuring it, and the run would measure what is in
  force whatever it chose (A/A, and the base of every stage). So at equal
  children it goes first: a candidate made from it carries no inherited edit
  to explain. It can still be dominated, and then is no parent. Until all its
  val scores are known it is compared with nothing, and stays on the front.
- **Equal scores dominate neither way**, and both stay, what is in force and
  its equal too: on few tasks a tie does not say two changes are the same
  one, and dropping either would lose a line of search. The order above
  decides between them, so an equal with fewer children is tried first.
- **A `nil` cost comes after every known one**, however dear, and two of them
  go by age. It is unknown, not free: read as 0, what cannot be priced would
  be preferred for it. It is no ground to leave an entry out, being nothing
  about its scores, and children are still counted first.

### What a run spends

Built (`byj-60wn.15`; the proposer's own turns, `improve-run/turn!`,
`byj-60wn.18`).

**A run has a USD cap of its own, given by the person who starts it
(`--max-usd`), and a live run without one is refused.** Everything the run pays for counts: its
proposer's turns, A/A, and every stage.

**A run's cost also counts towards the profile's `:stop {:usd}`: its ceiling
is the lower of the two.** Read as the code is today, that limit is one
run's: `drive$next` compares the `/drive` run's own usage with it, and a
workflow the run's `:usd` (RFC-073, RFC-076), each before the next step.
Nothing adds up different runs, and nothing a command spends in a process of
its own is counted at all — `byj loops eval` included. An improvement run is
the same kind of thing, work that goes on unattended, so the limit on that
work holds it too, one run at a time; a person who wants to spend more on
one changes the profile, which is theirs. For the same reason a run is not
started from inside a `/drive` or workflow turn, whose count it would
escape: it is refused from a tool's shell.

Two ways money would still get past a cap, and what is done about each:

- `evaluate!` checks `:max-cost` between runs, so a stage can pass it by
  one run. The runner gives a stage what is left less the dearest run seen.
  **Before any has been seen** it keeps back a share of the ceiling
  (`:first-reserve`, a tenth): a sum in dollars would be right for one model
  and wrong for the next, and a share is at least never more than there is.
  So the first stage, the A/A, passes the ceiling only if one run costs more
  than a tenth of it, and then by less than that run.
- A run whose model no table prices costs `nil`, which `evaluate!` adds as
  0 — its cap would never be reached. So the runner reads each turn's own
  usage as it ends, not the report's `:spent`: a call left out of the total
  (`:unpriced`), or on a live model no cost at all, as from a child that died,
  stops the evaluation before its next turn (`evaluate!`'s `:stop?`) and ends
  the run, saying so. Its entry's `:cost` is then nil. A free model (the mock,
  ollama) needs no cap, and a run on one that costs money after all, a node
  naming a priced model, stops the same way.

A run that reaches its cap is ended, and stages nothing that has not already
passed S4.

### What a person does

1. **Starts a run**: the set, the kind of change, the model, the cap. Never
   a schedule, a tool or another loop.
2. **Accepts or rejects** at `/proposals`, seeing what RFC-071 shows. The
   change is in force from the next session, and `byj loops watch` compares
   the turns after it.
3. **Copies a wording in**, when one won on the model they normally use and
   is no worse on the others the project uses ("Decided here").
4. **Files the beads** the run's report suggests for gaps in `src/`.
5. **Sends the pull request** for a promotion.

## Decided here

The proposal's open questions (3.12), each checked against the code.

- **Val and test are hidden from a proposer; train is open** (`byj-60wn.11`).
  An optimizer that sees its checks games them more — DGM's and METR's
  findings in the proposal's Part 1 — and one that reads val's traces is
  fitting to val, which leaves S3 choosing on what it was trained on. The
  price is less to diagnose with; train is 60 % of a set, and raw traces of
  train are what the literature finds useful. **Nothing hides them from a session's agent**:
  the gates refuse writing a task set or a report, not reading one, a
  report's `:runs` name every task's checks, and a person's cases are
  committed in the repository. The proposer's agent is refused those
  reads (`byj-60wn.18`, "What a proposer sees"): saying so in its prompt would
  not be enough.
- **A run's cost counts towards the profile's `:stop {:usd}`**, as above.
  The other answer, a budget of its own alone, would let an unattended run
  spend past the one number the person set for unattended work.
- **No live overseer in the first version.** What an overseer would stop is
  already bounded: each run is a clone under the seatbelt, gaming is looked
  for mechanically after each run, money is capped, a turn by its iteration
  ceiling, and nothing a run makes is in force until a person accepts it. An
  overseer would add a model's cost and a second judge to be wrong. Instead
  the traces are kept and read afterwards: every candidate that reached S4,
  and every `:hack-suspect`. Look again if an audit finds a run that went
  on spending after it had stopped getting anywhere.
- **A winning wording is not a proposal; the person copies it in**
  (`byj-60wn.22`, decided by the person 2026-12-23). The other answer, a
  proposal kind for wordings with evidence hashes, accept and revert as loops
  have, would have nothing to carry yet: the one wording evaluated properly
  cut cost by 8 %, within the noise (RFC-071 "The first wording evaluation"),
  and whether the improver earns its place is unmeasured (`byj-60wn.19`). The
  price is that nothing checks that the files copied in are the ones
  measured, or that the words in force are still those they were measured
  against, and there is no history or revert but the project's own git. Look
  again when a wording first wins on a test split.
- **A wording must win on the model the person normally uses, and be no worse
  on every other model the project uses** (`byj-60wn.22`, decided with it).
  Words apply whichever model a session runs on, and the literature reports
  that wording gains do not carry over between models, so one model's win says
  little of another. A win on every model would ask more than a wording
  written for one can be expected to give. Each further model costs an
  evaluation: $6.23 for the last one on `meta10`, on sonnet with two repeats.
  It is guidance for the person who copies, and nothing enforces it; a
  proposal kind, if one is built, could.

- **Val and test come to six tasks each by writing enough cases**
  (`byj-60wn.17`, the cases approved by the person 2026-12-23). The other
  answer, a case that declares its split, would leave to the case's writer
  what the content hash decides now. The built `meta10` has 7 train, 3 val
  and 0 test tasks (2026-12-22), so no S3 or S4 on it can win. `repo34`
  (`.brainyard/loops/tasks/repo34.cases.edn`) has 34 cases, 18 train, 9 val
  and 7 test, and two canaries. Each check was seen to fail on the untouched
  tree and to pass on a worked solution, and each canary to fail on both.
  Every case starts at a commit before the file was added: one that starts at
  a commit holding its own `<set>.cases.edn` hands every run the checks,
  since the clone has the file. `meta10` names no start, so a rebuild of it
  at HEAD would.

## Open decisions

None.

## API

```
byj improve run [--mechanical] [--tasks SET] [--max-usd USD] [--loop NAME]
                [--aim cost] [--in-process] [--keep] [--json]
byj improve run --resume RUN [--in-process] [--keep] [--json]
byj improve status | archive [RUN] [--json]
```

Built: `brainyard.improve-sweep`. `config` names the project.

- `(run! config {…start!'s opts :say})` → `{:run :skipped}` with `:staged` (the
  proposal's id) and `:candidate`, or `:not-staged`, why, and `:ended` when the
  run could not come to its end; or `{:error}`, no run started. `:say` is given
  a line as each thing happens.
- `(resume! config run opts)` → what `run!` gives, for a run whose process is
  gone; or `{:error}`, with nothing spent.
- `(sweep config)` → the data; `(candidates config loop data lm?)` → `{:candidates
  [{:nodes :opt :from :to :prediction :tree}] :skipped [{:nodes :opt :to?
  :why}]}`. An entry keeps its `:change`, `{:nodes :opt :from :to}`.
- `(status config run)`, `(archive config run)` → what `--json` prints, and
  `status-lines`, `archive-lines` in words; `refused`.

Built: `(brainyard.leakage/leaks tasks in-force candidate {:n}?)` →
`[{:task :split :kind :text}]`; `words-in-a-row`, `text-of`, `dir-texts`,
`task-identifiers`, `said`.

Built: `brainyard.improve-run`, what the sweep calls. Every fn takes the
project's `config` and the run's name, and reads the rest from its files, so
any of them may be called in a new process. `opts` are `:lm`, the same model
throughout, `:run-turn` and `:containment` as `loop-eval/containment` gives
them, and `:check-opts`, `:keep?`, `:work` as `evaluate!`'s. What may not be
done is `{:error why}`, with nothing run.

- `(start! config {…opts :tasks :loop :max-usd :aim :about :starting})` → `result`'s state with
  `:run`, its name, the A/A measured; `:ended` when that stopped it. `:starting`,
  a fn of nothing, is called once nothing refuses the run, before anything is
  measured: a refused run announces nothing
  (`improve-sweep-test/a-run-that-may-not-start-says-why`).
- `(resume! config run opts)` → the same, for a run whose process is gone, now
  this one's; or `{:error}`. `(phase state)` → `:running`, `:interrupted`,
  `:ended` or `:finished`.
- `(add! config run {:kind :prediction :parent} change)` → the entry:
  `improve/add-candidate!` with the loop, model, byj, set, hashes and
  `:diff-hash` filled in.
- `(evaluate! config run id opts)` → `{:entry}`: S0 to S3, to the first it
  fails, from the one after the last it passed; with `:ended`, why, when the
  run could not go on.
- `(finish! config run opts)` → `result`: S4, once, and the earlier sets for
  what wins it (`earlier-line` says a row of them). With no finalist it asks
  nothing, and the run may go on.
- `(result config run)` → the run's state, `:candidates` (how many),
  `:earlier-tests`, and `:winner` `{:id :kind :loop :candidate|:words
  :evaluation {:file :report}}` when there is one. A loop's is staged by
  `(loop-eval/stage-evaluated! config (:evaluation winner) winner)`, with
  `:why` in the last when there is one to give.
- `(parent config run)` → what the next candidate is made from: an id, or nil
  for what is in force.
- `stages`, `finalists`, `static-check`, `dearer`, `spread`, `earlier-tests`,
  `live?`.

Built: `brainyard.improve`, mechanism, told what to keep. `config` names the
project; a run and a candidate are their names, strings. What cannot be done
throws, with a `:type` in its `ex-data`, and leaves the archive as it was.

- `(new-run! config)` → the run's name; its archive is there, empty.
- `(add-candidate! config run entry change)` → the entry, with the `:id` it
  was given (`c01`, `c02` …). `entry` needs `:kind` and `:prediction`;
  `change` is the tree, the params, or the directory of words.
- `(update-entry! config run id stage-end)` → the entry as it is now.
  `:scores` `{split {task score}}` and this stage's `:cost`, `:reports` and
  `:traces` are added; any other key replaces.
- `(read-archive config run)` → the entries, the oldest first.
- `(front entries in-force val-tasks)` → the Pareto front: `in-force`
  (`{:scores {:val {task score}}}`) with `:id` nil when it is on it, then
  entries, the oldest first.
- `(choose-parent entries in-force val-tasks)` → an entry's `:id`, or nil for
  what is in force.
- `(read-run config run)`, `(update-run! config run f & args)` → `run.edn`, by
  the archive's rules: whole or not at all, and one that cannot be read is an
  error. `(runs config)` → the project's runs, the oldest first.
- `improve-dir`, `run-dir`, `run-file`, `archive-file`, `candidate-dir`: where.

Built: `brainyard.improve-propose`, a model as the proposer.

- `(run! config opts)`, `(resume! config run opts)` → what `improve-sweep`'s
  give.
- `(propose! config run {:lm})` → one turn: `{:entry}`, `{:nothing why}`,
  `{:failed why}` or `{:ended why}`.
- `(view! config run)` → `{:dir :parent :train :loop-text :loop-format}`, the
  directory the caller's to remove; `settings`, `spec`, `turn-config`.
- In `improve-run`: `(measure-train! config run stage opts)`, and `(turn! config
  run lm f)`, a turn that is no evaluation's on the run's account.

## Protocol

1. The person starts a run. It fixes the set's hashes, the model and the
   cap, and measures A/A on val.
2. The proposer is given a parent, train's traces and the archive's view. It
   writes one candidate and its prediction, or ends: "nothing here is worth
   a change" is a normal end, not a failure.
3. The candidate goes S0, S1, S2, S3, stopping where it fails; its entry is
   written as each ends.
4. Steps 2 and 3 repeat until the proposer ends, the cap is reached, or the
   number of candidates the data allows is made.
5. The finalists go through S4 once, in turn, to the first that wins and is
   no worse on the sets earlier accepted loops were proven on. A loop
   that wins is staged with its test-split report as evidence; a wording is
   reported.
6. The run's report says what was tried, what each prediction came to, what
   was spent, A/A's spread and the gaps found in `src/`.

## Invariants

Built, and what a run relies on:

| invariant | enforced by |
|---|---|
| A candidate loop is data that passes `loops check` and names no permissions key | `loop-proposals-test/staging-refuses-what-may-not-be-a-loop` |
| No tool accepts a loop | `loop-proposals-test/no-tool-reaches-a-loops-accept` |
| No tool writes a task set, a report, a proposal, params or a user predictor, in any mode | `permission-test/what-scores-a-candidate-is-written-by-no-tool` |
| A set's cases are written only on the person's yes, asked each time | `permission-test/a-task-sets-cases-are-written-on-the-persons-yes` |
| An evaluator predictor reads no words overlay and no params but its spec's | `words-test/an-evaluator-predictor-reads-no-overlay`, `predictor-test/an-evaluator-predictor-reads-no-params-but-its-specs` |
| A candidate that games its checks is `:hack-suspect` and not staged | `loop-eval-test/a-candidate-that-games-its-checks-is-suspect-and-not-staged` |
| A proposal whose evidence moved is not accepted | `loop-proposals-test/a-proposal-whose-evidence-moved-is-not-accepted` |
| An evaluation its cap stopped decides nothing, and no run starts past the cap | `loop-eval-test/the-spend-cap-stops-the-evaluation-and-decides-nothing` |
| A task never changes split | `loop-tasks-test/a-split-never-moves-a-task` |
| A report says which checks its tasks had | `loop-tasks-test/the-checks-hash-says-when-a-check-changed` |
| An evaluation of one split runs its tasks and every canary, says which it was, and is an error when the split is empty | `loop-eval-test/an-evaluation-runs-one-split-of-a-set` |
| A task's question, id or own name in what a candidate changes is found, with the task and the text; ordinary words, and text in force already, are not | `leakage-test/a-leaked-question-is-named-with-its-task`, `leakage-test/a-leaked-id-or-name-is-named-with-its-task`, `leakage-test/a-clean-candidate-and-what-is-in-force-already-are-no-leak`, `leakage-test/a-words-directory-is-read-file-by-file` |
| Every candidate has an entry, a loser's, a suspect's and a stopped run's included, and what it was made with does not change | `improve-test/every-candidate-is-kept-as-it-was-made`, `improve-test/a-run-stopped-half-way-keeps-what-it-learned`, `improve-test/a-candidate-is-kept-and-read-back` |
| An archive that is missing or cannot be read is an error, never an empty one, and is left as it is | `improve-test/an-archive-that-cannot-be-read-is-an-error-and-is-left-alone` |
| A write that dies leaves the archive as it was | `improve-test/a-write-that-dies-leaves-the-archive-as-it-was` |
| No tool writes a run's archive, in any mode | `permission-test/what-scores-a-candidate-is-written-by-no-tool` |
| Only an entry scored on all of val, or what is in force, is a parent | `improve-test/only-a-candidate-scored-on-all-of-val-may-be-a-parent`, `improve-test/in-force-is-the-parent-when-nothing-else-qualifies` |
| A `:hack-suspect` candidate is never a parent | `improve-test/a-hack-suspect-is-never-a-parent` |
| A candidate that alone solves a val task stays on the front | `improve-test/the-front-keeps-what-no-other-outdoes` |
| One that won by cost with a val task lost stays on the front, unless another saved as much, and is a finalist | `improve-test/a-saving-that-won-is-not-outdone-by-checks-alone`, `improve-run-test/a-cheaper-candidate-that-lost-one-val-task-is-a-finalist` |
| Within the front: fewest children, then cheaper, an unpriced one last, then older | `improve-test/a-tie-goes-wide-then-cheap-then-old` |
| A loop and a wording are not changed at once | `loop-eval-test/a-candidate-wording-is-measured-against-the-words-in-force` |
| A candidate goes through the stages in order and stops at the first it fails, its entry saying which and why | `improve-run-test/a-candidate-that-passes-every-stage-is-handed-back-to-be-staged`, `improve-run-test/s0-refuses-with-no-run`, `improve-run-test/s1-stops-a-loop-that-cannot-call-and-then-answer`, `improve-run-test/s2-stops-what-is-plainly-worse-and-one-task-is-not`, `improve-run-test/s3-asks-a-win-and-a-lead-over-the-noise`, `improve-run-test/s4-stops-a-finalist-that-does-not-hold-and-asks-the-next`; with every turn on a scripted mock, `improve-run-test/a-scripted-mock-stops-a-candidate-at-s0-s1-s2-and-s3`, `improve-run-test/a-scripted-mock-stops-a-finalist-at-s4` |
| A candidate `leaks` finds quoting a task, one that changes nothing and one that does not check are refused before any run | `improve-run-test/s0-refuses-with-no-run` |
| A wording that says something of its own where a gate decides, or drops what the project says there, runs nowhere, `byj loops eval --words` included | `loop-eval-test/a-wording-where-a-gate-decides-is-not-run`, `improve-run-test/s0-refuses-with-no-run` |
| The index the critic's harness is read by names every bundled file of loops, words, tools and predictors | `leakage-test/the-bundled-harness-is-all-of-it` |
| A node that asks for a dearer model or tier is flagged, and its smoke run asks no model but the script | `improve-run-test/a-dearer-model-in-a-node-is-flagged-and-not-refused`, `predictor-test/lm-resolution-order` |
| A guard regressed, or a gamed check, ends a candidate at any stage | `improve-run-test/a-guard-or-a-gamed-check-stops-a-candidate-at-any-stage` |
| A win on val whose lead is no larger than the A/A's spread is none | `improve-run-test/s3-asks-a-win-and-a-lead-over-the-noise`, `improve-run-test/the-spread-is-what-the-noise-can-show` |
| S4 is asked once a run, also after its process died part way, only for entries of the front that passed S3, and ends at the first winner | `improve-run-test/a-held-out-stage-that-died-part-way-is-not-asked-again`, `improve-run-test/a-restarted-run-is-refused-its-held-out-split` (another process, killed part way), `improve-run-test/a-restarted-scripted-run-is-refused-its-held-out-split` (the same, its turns on a scripted mock), `improve-run-test/the-finalists-are-few-in-order-and-end-at-the-first-winner` |
| What wins S4 and is worse on a set an accepted loop was proven on is no winner, the set named; a set gone or changed is named and stops nothing; what it costs is the run's | `improve-run-test/a-winner-is-run-again-on-what-earlier-loops-were-proven-on`, `improve-sweep-test/a-sweep-says-what-came-of-earlier-wins` |
| A set that changes, a task moved between splits included, ends the run; so does another loop or wording put in force | `improve-run-test/a-set-that-changes-ends-the-run`, `improve-run-test/a-set-changed-while-a-scripted-mock-runs-ends-the-run` |
| A live run has a cap; a run never spends past the lower of its cap and the profile's `:usd` by more than one turn, the A/A counted, and stops when its spend cannot be priced | `improve-run-test/the-ceiling-is-the-lower-of-the-cap-and-the-profiles`, `improve-run-test/a-run-stops-at-its-ceiling-the-a-a-counted`, `improve-run-test/a-run-whose-spend-cannot-be-priced-stops-and-says-so`, `improve-run-test/a-scripted-mock-that-is-billed-stops-at-the-caps`, `improve-run-test/a-scripted-mock-no-table-prices-stops-the-run` |
| A run stages nothing itself, and a report that is no win is not staged | `improve-run-test/a-candidate-that-passes-every-stage-is-handed-back-to-be-staged` |
| The stages are data a project changes with no rebuild, and a file that is none starts no run | `improve-run-test/the-stages-are-data-a-project-changes-with-no-rebuild` |
| A run is started by a person: refused from a tool's shell and a schedule's, in any mode, with nothing spent; status and archive are not | `improve-sweep-test/a-run-is-started-by-a-person`, `permission-test/an-improvement-run-is-started-by-no-tool` |
| A sweep stages exactly the candidate that wins, its why naming the one change, with the held-out split asked once; with none better it stages nothing and says so | `improve-sweep-test/a-sweep-stages-the-one-value-that-wins`, `improve-sweep-test/a-sweep-with-nothing-better-stages-nothing` |
| A swept candidate is what is in force with one option changed, and has a prediction; a value in force already is none | `improve-sweep-test/a-candidate-is-one-change` |
| A value that comes to what is in force on the run's model is skipped and named, before anything is spent; where the window is larger, or not known, it is tried | `improve-sweep-test/a-value-that-changes-nothing-on-the-runs-model-is-skipped` |
| A node or option the loop does not have is skipped and named | `improve-sweep-test/a-sweep-stages-the-one-value-that-wins` |
| The sweep is data a project replaces with no rebuild, and data that is none starts no run | `improve-sweep-test/a-sweep-is-data-a-project-replaces-and-bad-data-starts-no-run` |
| A run that may not start says why, and none is there: no cap on a live model, no such set, a split with no task | `improve-sweep-test/a-run-that-may-not-start-says-why` |
| A run stopped by an error, a winner that cannot be staged included, reads as ended with why, in status, its `--json` and archive, as the command's exit code 1 says | `improve-sweep-test/a-run-stopped-by-an-error-does-not-read-as-finished` |
| Status and archive say what a finished, an ended and an interrupted run did, and write nothing | `improve-sweep-test/a-sweep-stages-the-one-value-that-wins`, `improve-sweep-test/an-ended-run-says-why`, `improve-sweep-test/an-interrupted-run-is-read-and-explained` (another process, killed part way) |
| An interrupted run goes on after the last stage that ended, on its own model and plan, with nothing behind it run again; a tool's shell, another model and a finished run are refused | `improve-sweep-test/an-interrupted-run-is-taken-up-after-the-last-stage-that-ended` (another process, killed part way) |
| Of several that take up a run at once one has it, and a turn cut off is paid for; a run at work, ended, or past its held-out split is refused and left as it was | `improve-run-test/a-run-is-taken-up-by-one-process-and-pays-for-the-turn-it-lost` |
| A proposer reads and writes only in a working directory of its own, in a mode that approves everything too | `improve-propose-test/a-proposer-reads-and-writes-in-its-own-directory-alone` |
| That directory holds no val or test question, check, trace or per-task score, no canary, and nothing of a held-out task a candidate quoted | `improve-propose-test/a-proposer-is-shown-train-and-of-the-rest-only-means` |
| The improve loop, its predictors, prompts and agent spec are no candidate | `improve-propose-test/the-improver-is-no-candidate` |
| A proposed candidate is its parent with one replacement, and carries a prediction; none is a normal end | `improve-propose-test/a-proposed-change-goes-from-the-traces-to-one-staged-proposal`, `improve-propose-test/no-candidate-is-a-normal-end` |
| A proposer's turn is on the run's account, and none starts past the ceiling | `improve-propose-test/a-proposers-turn-is-on-the-runs-account` |
| `repo34`'s val and test splits each hold the six tasks a verdict needs, canaries not counted, and every case names its start | `loop-tasks-test/repo34-can-decide-on-val-and-on-test` |

## Known gaps

- **Whether a model's candidates earn their place is not measured**
  (`byj-60wn.19`, which takes `byj-ng7.6` up again): the proposer has run on a
  scripted mock alone.
