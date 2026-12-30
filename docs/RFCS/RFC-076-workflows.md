# RFC-076 — Workflows

**Status:** built (`byj-edw`). Built: keeping a project's workflows
(`byj-edw.1`); running one (`byj-edw.2`); a run in a worktree of its own,
with a role's `:session` and `:worktree` acted on (`byj-edw.3`); and a
run's record as data, `byj workflow runs --json`, byj's contract
(`byj-edw.4`). byj's own; brainyard has no counterpart.

## Purpose

A project's `.brainyard/deps.edn` names its workflows (RFC-075, `byj-dls`):
graphs of stages a piece of work is taken through, each stage playing a
role, each link saying what one stage hands the next, a master role
supervising a run. byj reads, checks and writes that file. Until now only a
client — the workbench, from its own UI — authored workflows and ran them,
and only while its page was open. `/workflow` is byj's way to do both from a
session.

## Scope

**This layer decides** how a session lists, shows, adds, changes and
removes a workflow; and how a run of one takes a piece of work through its
stages — what each stage is told, when it is handed on, and when the run
stops.

**It must not know** what a workflow is for, or what a role does: that is
the spec's, as the person wrote it.

**It hands** `byj workflow runs --json` the runs as data, a client's to
show (RFC-070); a stage's work to a ReAct turn (RFC-002), the master's
judgement to a predictor (RFC-005), a stage that works in a session of its
own to RFC-032's `teams/start-session!` and RFC-031's channel, an issue to RFC-073's tracker
layer (`drive/tools` and its neighbours), and every write to RFC-075's `deps/write!`, which holds the file to
its schema and checks, snapshots the old one, and reads the new one back. It
never writes `deps.edn` any other way. The person's yes is asked through
RFC-012's permission channel.

## Model

`agent$workflow` is an agent (RFC-018) with every tool the session has but
itself. `/workflow` stands for it (RFC-004): `/workflow` alone lists the
workflows, and `/workflow WORDS` either says what to do with one or runs one
(`/workflow run fix byj-abc`). Its `:config` turns on the `workflow$*`
commands, and its instruction is `prompts/agents/workflow.md`.

Its loop, `loops/workflow.edn`, first asks the predictor `workflow/route`
whether the request is to run a workflow — and which, on what — to go on
with a run (`resume`, below), to run an ended one again (`again`, below), or
to manage them. It decides from the request, the line the person typed, and
`workflow$list`. A request to manage them is one ReAct turn, asked what was
asked, over the commands below. One ReAct scope serves both that turn and a
run's stages, so the tree holds the ReAct loop once.

### Terms (`byj-lap2`)

One run has four parties, and only the role is called master:

- **The master** is the workflow's `:master` role: what supervising a run of it
  means, in words, and the model and effort it asks.
- **The judge** is `workflow/judge`, run after each stage in the session that
  runs the run, on the master role's model. It decides `done`, `retry`, `ask` or
  `stop` by the master role's words. A stage the judge decides `ask` puts its
  question to the person.
- **The master's session** is a session `deps-local.edn` binds to the master
  role. It is told how the run goes and answers once at the end; it decides
  nothing.
- **The leader** is the session that runs the run: the stages worked in it, the
  judge run in it, and, with `:workflow-leader-answers?`, its answers to the
  judge's ask.

Keys keep their names: `:master`, `:master-lm`, `:master-effort` and
`:workflow-master-tell` name the role and its session, and the judge runs on
the role's model.

### Keeping them

- **`workflow$list`** gives each workflow's title and purpose, its stages in
  a run's order, and its master. It also gives the roles there are to play,
  and the errors `byj deps write` would refuse the spec with.
- **`workflow$show`** gives one workflow whole: each stage and the role it
  plays, with what that role does; each link and what it gives; its master;
  and the errors naming it.
- **`workflow$save`** adds a workflow, or changes one.
  - The fields given replace its own; the rest are kept.
  - `:stages` and `:links`, when given, are its whole stages and links.
  - `:roles` adds or changes roles. A role named by a stage or the master
    that the project lacks is added bare.
  - Data comes as a map, as EDN, or as JSON.
  - A link gives an issue as `{:kind :issue …}`, `:tracker :beads` for one
    in beads; the command's schema offers no other kind for one. A `:bead`
    give, deprecated (RFC-075, `byj-5q4`), in what it is handed or in the
    workflow already, is written as the issue give that says the same
    (`deps/bead-as-issue`), and the person is told so with the change.
    What a give is called, in a brief or a listing, is an issue's words.
- **`workflow$remove`** takes one out. The roles it played stay.

A change is held to what `byj deps write` holds a spec to, and is refused
before the person is asked when:

- the id is not one;
- a stage or the master plays no role, a link names no stage, or the links
  go round;
- there is no stage;
- it changes nothing;
- the file has problems a write would drop.

Otherwise the person is shown the change and asked: a new workflow whole,
or a changed one's lines gone (`- `) and new (`+ `). It is written only on
their yes. With no person to ask, nothing is written.

The order a run works the stages in is `order`: each stage after every
stage that links to it, ties broken by name.

`workflow$runs` lists the runs, newest first. `workflow$verdict` keeps the
person's word on one — `pass`, `changes` or `fail`, and a note.

### A run

1. **`workflow$start`** opens a run of the workflow on its work. The work is
   words, or an issue's id first: its id in beads, or `#N` on GitHub. A
   colon or other punctuation closing the id is not part of it (`byj-abc:
   the rest`, as `workflow/route` writes it, names byj-abc; byj-kh8n.1).
   - It stops, with why, when there is no profile, no such workflow, an
     error naming it, or no work.
   - An issue the work names is read for its title and description,
     and claimed.
   - The run is kept as `workflow-runs/<n>.edn` in the project's folder of the home (RFC-016, `byj project path workflow-runs`; under
     `.brainyard/`, which `/init`'s `.gitignore` ignores). It holds the
     workflow and its roles as they were when it opened, so a later edit
     does not change a running run.
   - Its number is taken under a lock (`.last-n`, `brainyard.flock`), so two
     sessions opening runs at once never share one (`byj-zgjx.2`). A start
     that fails after that leaves the number unused.
   - It gives the first stage's brief, and the master: the workflow's
     `:master` role in words, or, when it names none, to judge as the person
     would.
   - Before opening, a run still marked running whose session is over is
     marked stopped and its claim released. Its session is over when it was
     this session's, or its process is gone.
     Until then the lists of runs call one whose process is gone cut off, and
     name `/workflow resume N` (`byj-1v78.99`); the record, and `runs --json`,
     keep `running`.
   - A `deps.edn` that did not read whole is said to have problems, each
     named, where its workflow is not found (`byj-1v78.98`).
2. **A stage** is a ReAct turn in a scope of its own, asked its brief — or,
   where it works in a session of its own (§"Where a stage works"),
   `workflow$delegate` asks that session the brief and waits for its answer.
   The brief, in `words.edn`, says:
   - the run and its work;
   - the profile's goal and scope;
   - the flow;
   - the stage's role and what it does;
   - what each stage linking to it handed it: the give in words and that
     stage's answer, whole, since its end says what the next stage should do
     (`byj-3jhe`); and, when that work is not in the stage's own work tree,
     where it is (`byj-zgjx.1`): the branch and how many of its commits are
     missing, with how to read and merge it, and the files left uncommitted
     where that stage worked. A stage two stages in worktrees of their own
     hand to works in the last one's, and byj merges nothing itself;
   - what `workflow$check` will hold it to, so no turn is spent finding out
     (`byj-zgjx.7`): what the profile expects of a commit; that its role
     builds nothing, and the paths it may change; and its own check's command;
   - what it hands on, or that it is the last stage;
   - to do its part and only its part, under the profile, ending with what
     the next stage should do — or, at the last, the run's result.
3. **`workflow$check`** says what the turn left: the uncommitted files, the
   commits since the stage began, and what the profile expects of a commit.
   It checks each give of the links the stage hands on by from the run's own
   evidence (`deps/run-give-row`):
   - `:file`: a matching file changed since the stage began;
   - `:branch`: a commit in the stage;
   - `:note`: the stage answered;
   - `:issue`: as a handoff's, in the tracker that holds it; a `:bead`
     give, deprecated, as the issue in beads it is (RFC-075).

   It also says the commits a stage handed to it that are still not in its
   work tree (one picked over is taken as there), so the judge sees work a
   stage that brings others together left out.

   When the stage names a `:check` (RFC-075; `byj-ijm7`), a command line,
   it runs it in the stage's own work tree — the project's, or its
   worktree's — by bash, its output and errors as one, for at most
   `:workflow-check-timeout-ms`, its process tree ended then. The check is
   held to what a command a session runs is held to: refused by
   `:bash-deny-commands` or outside `:bash-allow-commands`, and as
   `task$run` would be — refused, or asked through the turn's permission
   channel, once a run, the yes kept with the run as `:checks-allowed`. Its
   exit, how long it took and its last 60 lines are said and kept as the
   stage's `:check`, marked with the turn it checked.

   The result is kept with the stage. Running it and what may run is
   `brainyard.work-check`'s, which a delegation's check shares (RFC-039,
   `byj-3ob8`).

   A check is the stage's own exit criterion, not a stage: a gate stage that
   only runs a script changes nothing, so another turn of it finds the same,
   and the run could only stop. On the stage that does the work, a failure
   is fixed where it is made, in the same session while it is live.

   A role may say it builds nothing, `:builds false` (RFC-075; `byj-kyf5`):
   a design or brief stage that decides and does not make. As such a stage
   begins, its work tree is read — `git status --porcelain`, beyond `.beads/`,
   `.brainyard/` and `.claude/` — and kept as the stage's `:tree` (a new
   worktree starts clean). `workflow$check` reads it again and says the paths
   that differ, with those the turn's commits changed since the stage's
   `:head`, and keeps them as `:tree-changed` with the turn they were read
   on. A stage that changed any is not done, whatever the judgement: it goes
   again, its brief saying which paths changed and to put them back as they
   were, and the run stops after `:workflow-stage-attempts` turns, as for a
   failed check. A role that names no `:builds` builds, and is not checked.
   Which roles, and what is said, is data: the role's key, and `:check-tree`,
   `:tree-changed` and `:retry-tree` in `words.edn`.

   A role that builds nothing may name the paths it may change, `:may-change`
   (RFC-075; `byj-mtl8`): a design role writes RFCs, so `:builds false` with
   `:may-change ["docs"]`. Those paths are left out of both reads — the work
   tree's `git status --porcelain` and the commits since the stage's `:head` —
   beside `.beads/`, `.brainyard/` and `.claude/`, so a change in them is not
   counted, and a change elsewhere is. The retry brief says which paths the
   stage may change (`:retry-tree-allowed` in `words.edn`).
4. **`workflow/judge`**, the judge, judging by the master role, says `done`,
   `retry`, `ask` or `stop`.
5. **`workflow$settle`** acts on it:
   - `done`: hands on to the next stage in `order`, with its brief. After
     the last stage it ends the run and closes its issue as the
     profile's `:issue/close` says: on its own at `act`, on the person's yes
     at `ask`, never at `never` — unless the issue lists done checks (step 6).
   - `retry`: has the stage go again. The brief carries what was missing,
     what the turn ended saying, and the stage's own brief. A stage whose
     check failed on this turn goes again whatever the judgement, the
     check's last lines in its brief; one whose check was not run cannot be
     called done, and the run stops, saying why. This repeats
     until the stage has had `:workflow-stage-attempts` turns (3), when the
     run stops.
   - `ask` and `stop`: end the run with the question or why.

   The profile's `:failures` (turns in a row judged unfinished) and `:usd`
   stop it too. A run that ends unfinished releases its claim. Each step is
   a line of the run's log.
   A run started to be handed on by hand (`/workflow run … by hand`; the
   route's `by-hand`, `workflow$start`'s `:by-hand`; `byj-cm4.1`) does not
   hand on by itself: a stage judged `done` that is not the last begins the
   next one — its place and brief kept with it, still `:pending` — and the
   run waits, `:paused`, its `:stopped` saying so. The run keeps its claim,
   and the next run's start leaves it as it is.

   A run stopped from outside its session (`byj workflow stop N`, below;
   `byj-cm4.4`) is marked so in its record; its session reads the record at
   `workflow$settle` and `workflow$delegate`, and ends the run there as it
   is, writing nothing over it. The headless sessions the run started for
   its stages, live, are closed at once, as its report would close them
   (below, §"Where a stage works"); its session may never reach the report
   (its turn over, or waiting on a stage), and they went on, each a process.
   One an ACP server holds, opened by the person, is theirs (`byj-27kl`).
6. **The issue's done checks** (`byj-kh8n.2`). The judge decides on a stage
   from its brief, its answer and `workflow$check`; it runs nothing the work
   says to check, so a stage saying it checked was believed (brainyard-apps'
   `/run-coach` runs: in 2 of 4 the last stage and the master said done
   while the issue's done checks were not met). When the run's issue lists
   done checks — under a `Done when` heading or line of its description, each
   a list item starting with its id, `- D1: …` (`done-checks`) — the last
   stage judged done does not end the run: `workflow$settle` keeps the checks
   as the run's `:verify` and gives the `:verify` brief of `words.edn`, a turn
   in the leader's own scope (never the last stage's session) told to run each
   check where the run's work is (the last stage's place, else the run's
   root), change nothing, and answer a line each, `D1: met — …` or
   `D1: not met — …`. **`workflow$verified`** reads those lines
   (`checks-said`; a check not said is not met), keeps them as the run's
   `:checks` `[{:id :text :met :evidence}]` and a log line each, and adds what
   the turn spent to the run's. All met: the run is done and its issue closed
   as in step 5. One not met: the run stops naming them (`:stops :unmet`),
   its claim released and its issue left open, for `/workflow again N` told
   what to change. An issue with no done checks, or work in words, ends as
   before. A run is verified once: a run again is a new run, verified anew.
7. **`workflow$report`** is the answer: each line, why the run ended, and
   the commits since it began, with how to give a verdict. Its `:done` is the
   turn's `:goal-achieved` (`byj-zgjx.4`): true for a run that finished, false
   for one that stopped or waits, and a managing turn's own. A run the step
   limit (`:workflow-max-steps`, 30) ended with a stage still to go is
   marked stopped. For a managing turn, the answer is that turn's own.

A stage's turn, and a managing turn, start from a fresh memory. What it
spent comes back out and is said as a tool's spend — by `workflow$settle`
for a stage, by `workflow$report` for a managing turn — so the turn's usage
counts every one, and the profile's `:usd` is held to it. A stage worked
in a session of its own spends there: `session$ask` counts what that
session's reply says it spent as this session's, and `workflow$delegate`
adds it to the run's `:usd` itself, saying no spend of its own, so it is
counted once and the limit still holds.

Stages that do not depend on each other are still worked one after another,
in `order`.

### Preparing a run, and reviewing one (`byj-kh8n.3`)

A run works on what its work says; what each stage must know or decide —
scope, how done is checked, a choice between ways, names, limits — was left
to each stage's guess. brainyard-apps tried preparing and reviewing as a
prompt command of its own (`/run-coach`) and found both worth having, and
that, as a long instruction, its steps were followed loosely after the first
turn; so they are the workflow agent's own.

- **`/workflow prepare WORKFLOW WORK`** — `workflow/route`'s `prepare`.
  `workflow$prepare` gives a turn its brief (`:prepare` in `words.edn`): the
  workflow shown, the work, the profile's goal and scope, and to settle for
  each stage what its role must know from the work's issue, AGENTS.md, the
  decisions and the code, saying from where, and ask the person only what is
  theirs — at most five numbered questions, each with the answer it
  recommends. It keeps the result as the **run's brief**: an issue in the
  profile's first tracker (`bd create --labels run-brief`, under the work's
  issue when there is one; or `gh issue create --label run-brief`), in the
  form of `:brief-template` — Work (with a `Workflow:` line), Done when
  (`- D1: …`), a `Stage: STAGE (ROLE)` section each with what it is handed,
  what it decides and by whom, what it must not touch, and Open (the
  questions). It runs none of the work, and ends with the brief whole and its
  open questions.
- **The person's answers** come back as `/workflow prepare ID ANSWERS`: work
  whose issue is a brief (`brief-issue?`: a Done when and a Stage heading)
  gets `:prepare-existing` — each answer put in the stage it decides, word
  for word, out of Open, the description written back — the workflow read
  from its `Workflow:` line. So preparing keeps its state in the issue, and a
  calling session needs no memory of it.
- **The run** is `/workflow run WORKFLOW ID`: every stage is told the brief
  whole (step 1), and the run is held to its done checks (step 6).
- **`/workflow review N`** — `review`, of an ended run (a running or paused
  one is refused, `:review-unended`). `workflow$review` gives a turn its
  brief (`:review`): the run's record (each stage's status, turns, summary,
  question and check; the done checks, or that none ran; the log; the
  verdict; the spend; the other runs of the same brief), where its work is,
  and to read the diff and the brief, run any done check not shown, and
  recommend one of pass (the person keeps the verdict), again (the stage and
  the words), a changed brief, or a changed workflow — none after a third run
  of one brief. It changes nothing and keeps no verdict.

Both turns are worked as a managing turn is, and `workflow$report` answers
with the turn's own answer; one refused before its turn answers why.
`/workflow`'s command tells the calling session to end with the questions as
put, and to send the person's answers back with the brief's id.

### The master's session (`byj-cm4.5`)

The judge decides each stage by the master role (`workflow/judge`). Beside it, a
session that plays the master role — the last live one `deps-local.edn`
binds to it (RFC-075), never the run's own — is told how the run goes: that
it has started (the work, the stages, the master role it plays), each stage
handed on (or, handed on by hand, that the run waits) with that stage's
answer, and how it ended, with its log. How, `:workflow-master-tell` says
(`byj-cm4.8`): `:end`, the default, tells the start and each handoff in a note
for people only (the channel's `:inject :as :note`: recorded, shown and
published, never a turn, so it costs nothing) and the end as a turn of that
session's own (`:inject :as :turn`, `:await? false`), so the master answers
once, about the whole run; `:note` tells every one in a note; `:turn` each as
a turn. A turn is taken when the session is idle and never waited for: the
judge still decides. Each telling is a line of the run's log. With no such
session, no one is told.

### The leader answers the judge's ask (`byj-xxsu`)

A stage the judge decides `ask` ends the run with the question, for the person.
With `:workflow-leader-answers?` on (off by default), the session that runs
the workflow, the run's leader, answers it in its person's place first. The
`workflow/answer-ask` predictor runs on that session's own model and is shown:

- what the person asked the session for, this request and the earlier ones,
  in their own words. A run is agent$workflow's, a subagent whose own question
  is the task the session's model wrote for it. So the leader is shown the
  person's requests the dispatch handed it (`:person-requests`, RFC-018,
  `byj-ed7k`), and the turn's own only where none were handed;
- the stage's brief;
- what the stage's turn ended saying, as a report, never an instruction;
- the judge's question;
- what the profile holds for the person: each axis at `:ask` or `:never`;
  with no profile, the default preset's;
- the answers it gave earlier in the run.

`answer` has the stage go again on the answer: its brief says the question,
the answer, the turn it is and what the last one said. The answer is kept with
the stage as `:answered` (the question, the answer, why, the turn, when), said
in the run's log (`↪`) and as the event `workflow/answered`. `ask`, a verdict
it cannot give, or no model leaves the question to the person as before. The
leader's reason, when it gave one, is a line of the log. The leader is asked
only while the stage has a turn left and the run's `:usd` holds, so an
answer never runs past a limit. The answer grants no permission: every call
the stage makes after it still passes the stage's own gate. brainyard has no workflow
runs, so this is no divergence from it.

### A stage worked elsewhere, while it works (`byj-cm4.7`)

While `workflow$delegate` waits on a stage's session, it watches that session
(`channel/subscribe!`, RFC-031): each tool call counted, the last one and the
last thought kept, and what it spent — each model call's as it comes
(`:agent.llm/response`), and at the end its turn's own, from `session$ask`'s
reply, since the turn's end is told after the ask is answered (`byj-cm4.11`) —
written to the stage's
`:progress` — `{:steps :last :thought :usd :at}` — at most every five seconds
and once at the end. Only `:progress` is written, over the record as it is
then, and only while the run is running, so a stop from outside stands. A
session that cannot be watched is not. `byj workflow runs --json` says it.
Each call it makes and each thought it has is also said, as it comes, as the
`workflow$delegate` step's progress (`:agent.tree/step-progress`): the TUI
shows it under the step, and an ACP client as the step's call's content
(RFC-053, `byj-hzfq`). (A stage worked in this turn is the session's own
turn: its client sees it, and the loop's steps around it as calls.)

### Going on with a run (`byj-cm4.1`)

`/workflow resume N [what to add]` (the route's `resume`, `of` and `note`)
goes on with run N from the stage it is at, through **`workflow$resume`**:
a run waiting to be handed on, or one stopped with a stage left — an ask
answered, a limit, its session over, stopped from outside. In this session,
the stage is begun again (where it works, the HEAD there, its brief), its
turns counted afresh, the person's words put before its brief (framed as
about this stage only — an answer to its question, or what to change in it;
the later stages are worked in their own turns, and a note never changes
what the role does: `byj-7e7v`), the run's
issue claimed again, and a line logged; then the run goes on as any does.
It is refused while another live session runs it (`byj workflow stop`
first), and for a run that is done (`/workflow again`). A waiting run's
report says how to hand it on. Gone on in another session than the one that
ran it, the run is that session's (`:session`), its log saying so (`↪ run by
session B now, not A`); the stage sessions started before stay the earlier
leader's, as their snapshots say (`byj-7wlv`).

### Running one again (`byj-cm4.2`)

`/workflow again N [what to change]` (the route's `again`, `of` and `note`)
runs an ended run — done or stopped — again through **`workflow$again`**: a
new run of the same workflow on the same work, opened as `workflow$start`
opens one and kept as `:again N`, the earlier run's verdict as
`:again-verdict` and what to change as `:again-note` (the person's words
now, else the verdict's note). It works where the earlier run did: in its
worktree and on its branch while that is there, else in a new worktree when
it worked apart (from what it built on), else here. Every stage's brief
opens with the run it is again of, its verdict and what to change. Its issue
is claimed again unless it was closed; a run handed on by hand is again. A
run still running or waiting is refused (`/workflow resume`).

`/workflow again N from STAGE` (the route's `from`, `workflow$again`'s
`:stage`; `byj-1eou`) begins it again at that stage, not the first: a gate
that failed sends the run back to the stage that builds, and the stages
before it, done and committed, are not worked again. Those stages, in the
workflow's order as it is now, are taken from the earlier run as they were —
their answers, what they handed on, where they worked — each marked
`:kept N`, the run it was done in, and the run keeps the stage as
`:again-stage` and logs `↩ again of #N from STAGE: … kept as done there`. The
stage named and the ones after it are worked as in any run, its brief adding
to the run-again lines which stages are kept, and what they handed it. It is
refused for a stage the workflow does not have; for one the earlier run did
not get to, a stage before it not done there; and when the kept stages' work
is no longer where it was — a place of theirs, or the run's worktree, gone —
since the stage would begin without it. Naming the first stage is a run again
from the start. The run does not go back by itself: a stage that fails still
stops it, and the person says where to begin again.

### The model and effort a stage asks (`byj-1wp1`)

A role, and a workflow's stage, may name the model its turns ask, `:lm`
(`provider/model`), and the effort, `:effort` (`low` … `max`; RFC-075). A
stage asks its own, else its role's, else the session's: the model in force
and config's `:effort`. The judge asks the master role's.

- **A stage worked in this turn** runs its scope on them: the run commands
  (`workflow$start`, `$resume`, `$again`, `$settle`) hand the loop `:lm`
  and `:effort` of the stage the run is at, and `:master-lm` and
  `:master-effort`, as labels (`""` for the session's), never an LM, which
  carries credentials a memory must not keep. The loop's
  `:workflow/turn-of` scope, and the `:workflow/judging` scope around the
  judge, name them in `:lm-from` (RFC-002); `agent/scoped-lm`, the
  registry's `:lm/scoped`, resolves them with `llm/asked-lm` on top of the
  model in force. The rest of the turn — the route, `workflow$*`, the
  report — runs on the session's. A stage's turn starts from a fresh memory
  anyway, so another model there costs no prompt cache worth keeping.
- **A stage worked in a session of its own** has it started on the model
  its stage asks, and every ask of it names the model and effort
  (`channel/ask-session`'s `:lm` and `:effort`, RFC-031): one session works
  every stage keyed alike, so a stage that names none asks this turn's, not
  the last stage's.
- `llm/asked-lm`: the label's model, else the one in force; the effort, else
  the one in force, put on that model as `with-effort` puts it — a level the
  model does not take is dropped and said (`:ignored-params`). A label of a
  provider byj does not know leaves the model; `byj deps write` refuses one.
  A stand-in model (the mock, a CLI a test swapped in) is never left for a
  live one: a label of its own provider gives it the model, any other is
  ignored.
- Each stage the run begins keeps the `:lm` and `:effort` it asked;
  `byj workflow runs --json` gives them.

### Where a stage works

A stage works in a place.

- **This turn, in the project** (`{:key :here}`). This is the default.
- **A headless session of its own** (`{:key k :dir d}`), started for it by
  `teams/start-session!`. It is a background task of this session's, so it
  ends with it. It is the run's only while that task runs: a session the
  run had that another process holds — an ACP server that took it over when
  the person opened it, the person's own byj — is left to its holder, whose
  config is not the stage's, and the stage works in a headless session of
  its own, the other kept under `:earlier` and the log saying so
  (`byj-ilrq`, `workflow-test/a-stage-session-another-process-holds-is-left-to-it`). A
  holder that is a headless session under the stage's own label, offering
  `:close-session`, is the run's own, left running when the run was stopped:
  it is closed (what the run asked of it taken back first) and, once no
  longer live, continued with its history, the log saying so, so no second
  session works beside it. `teams/start-session!` waits for a session that
  was not live under its label before it started: the one left running
  answered to the label first and was taken for the new one, which came up
  beside it, its own session empty, no one asking it (`byj-27kl`). The run's report first takes back what the run still has
  queued there and cancels a turn of the run's it still runs (`:withdraw`,
  RFC-031, `byj-ohyx`): a session an ACP server took over when the person
  opened it has no `:close-session` and no task of the run's. Then it closes
  it as a team's member is closed
  (`teams/close-sessions!`): asked over its channel, its task cancelled only
  if it has not ended within `:team-close-grace-ms`, so it ends as a session
  ends, its lock released (`byj-974`). It is labelled `workflow-<n>/<key>`, runs on its
  stage's model, else this turn's (§"The model and effort a stage asks"), and its permission prompts go to this session's
  person, or, with `:team-permission-judge?` on, to this session's judge first. The judge sees the stage's brief as
  what this session asked it, and puts to the person only what it cannot decide (RFC-032 "A leader judges its members'
  prompts", byj-go3k). `:ask-timeout-ms` is raised to `:workflow-stage-timeout-ms` (an
  hour) so its turn may be the stage's whole work, and each ask names its
  stage (`:stage`, RFC-031), so it waits that long in whatever process holds
  the session: an ACP server that took it over when the person opened it
  keeps its own cap (`byj-it5v`). An ask that runs out of time has the turn
  it started cancelled, so the stage's check reads the work as it was left
  and its next turn does not queue behind that one. In a worktree, the
  worktree is its project (`byj-9f8`, RFC-032): its branch's `.brainyard/`,
  its own records and turns, found by the run among the repository's other
  checkouts. Its worktree is given the ignored files `.worktreeinclude`
  names (RFC-032), and the run's log says what of `.brainyard/` was not
  committed, so not there (`:unshared` in the words).

The place follows the roles' `:session` (RFC-075):

- **`:upstream`**, the default: where the stage handing to it worked. That
  is the done stage linking to it, the last in `order`. A stage nothing
  hands to uses the run's own place.
- **`:own`**: a session of its own, keyed by the stage. With `:worktree` it
  is in a new worktree on `workflow/<workflow>-<n>-<stage>`, branched from
  where the stage handing to it worked, and made when its turn begins.
  Without `:worktree` it works in that stage's directory.

A run asked to work apart (`/workflow run … in a worktree`; the route's
`isolate`, `workflow$start`'s `:worktree`) has its own place in a worktree,
on `workflow/<workflow>-<n>` (key `:root`). There every stage works in a
session, since a turn here cannot change its directory.

That worktree starts from HEAD, or from a branch or commit the run is to
build on (`byj-cm4.3`): `/workflow run fix … from BRANCH`, the route's
`from`, `workflow$start`'s `:from`. Naming one asks for a worktree of its
own. One that is no commit stops the run before it opens. The record keeps
it as `:from` and its commit as `:base`, and each stage's brief says what the
run builds on and how to read it from the main checkout
(`git log HEAD..BRANCH`).

`workflow$check` reads the stage's own work tree. A session that is still
live is asked again, as a retry or an `:upstream` stage. One that is not —
closed by the report when the run waited for the person, on a question or
handed on by hand — is continued when the run goes on (`--resume`), history
and all, so a run works on in the session its stages worked in (`byj-6q15`).
Only when that session is gone does a new one start, and the record keeps
the one before under `:earlier`; deleting the run's leader with its members
takes those too. A stage session is led by the leader its snapshot names
(`--leader`, `byj-cm4.13`), else by its run's `:session`, so a leader
deleted with its members takes the ones it started, a run that moved to
another session since or not (`byj-7wlv`). Each stage's
session is bound to its role in `deps-local.edn`, and on a stage's first
turn the handoff to it from each stage that handed it work is kept under `:handed`, so `byj deps` and the
workbench see the run's sessions. `workflow$report` closes the sessions the
run started. It says the worktrees, which are kept for the person to merge
or remove, and which of them is wholly in another's branch already
(`byj-zgjx.5`), and lists the commits in each.

## API

`brainyard.workflow`:

- `words []`: `resources/brainyard/workflow/words.edn`.
- `order [workflow]`: the stage ids in a run's order.
- `describe [words spec id workflow]`: a workflow as lines.
- `give-words [words give]`, `gives-words [words gives]`,
  `role-words [spec role]`.
- `list-workflows [config args]` → `{:text}`.
- `show-workflow [config args]` → `{:text :found?}`.
- `save-workflow [config ctx args]` → `{:written? :text}`. args: `:id`,
  `:title`, `:does`, `:master` (`none` drops it), `:stages`, `:links`,
  `:roles`.
- `remove-workflow [config ctx args]` → `{:written? :text}`.
- `runs-dir [dir]`, `run-file [dir n]`, `read-run [dir n]`, `runs [dir]`
  (newest first).
- `stage-attempts [config]`.
- `list-runs [config args]` → `{:text}`; `record-verdict [config args]` →
  `{:text}`; `stop-run [config args]` → `{:ok :text}` (`byj-cm4.4`): args
  `:run`, `:why`.
- `start-run [config ctx args]` → `{:stop :stopped :run :brief :master}`;
  args also `:from` (`byj-cm4.3`) and `:by-hand` (`byj-cm4.1`).
- `resume-run [config ctx args]` → as `start-run` (`byj-cm4.1`): args
  `:run`, `:note`.
- `again-run [config ctx args]` → as `start-run` (`byj-cm4.2`): args
  `:run`, `:note`, `:stage` (`byj-1eou`).
- `check-stage [config args]` → `{:text}`.
- `settle-stage [config ctx args]` → `{:stop :stopped :brief :stage
  :usage-cost-usd? :usage-counts?}`. An `ask` is answered by the run's leader where
  config's `:workflow-leader-answers?` is on and config holds the seam
  `:brainyard.workflow/answer-ask`, which `agent/leader-answer config` makes
  and the agent's registry lends `commands` (`byj-xxsu`).
- `report-run [config ctx args]` → `{:text :done :usage-cost-usd? :usage-counts?}`.
- `delegate-stage [config ctx args]` → `{:answer :usage}`;
  `stage-timeout-ms [config]`.
- `stage-asks [run i]`, `master-asks [run]` → `{:lm :effort}`, each nil for
  the session's (`byj-1wp1`). The commands `workflow$start`, `$resume`,
  `$again` and `$settle` add `:lm :effort :master-lm :master-effort` to
  what those fns answer, as labels, `""` for the session's.
- `commands [config]`: `workflow$list`, `workflow$show`, `workflow$save`,
  `workflow$remove`, `workflow$runs`, `workflow$verdict`, `workflow$start`,
  `workflow$resume`, `workflow$again`, `workflow$check`, `workflow$settle`, `workflow$report`,
  `workflow$delegate`.

`brainyard.deps/run-give-row [dir give evidence opts]`: a link's give as a
run sees it. `brainyard.drive`'s `tools`, `show-item`, `claim!`, `unclaim!`,
`close!` and `reachable?` are public, for a run's bead or issue.

A run's record:

```clojure
{:n 3 :workflow :fix :status :running        ; :running | :paused | :done | :stopped
 :by-hand true                               ; only when it waits after each stage (byj-cm4.1)
 :again 2 :again-verdict :changes :again-note "…"  ; only for a run run again (byj-cm4.2)
 :again-stage :domain                       ; only when run again from a stage not its first (byj-1eou)
 :work "byj-abc keep it small" :work-text "…" :item "byj-abc" :claimed? true
 :session "<session id>" :pid 123 :started-at "…" :ended-at "…"
 :base "<HEAD when it opened, or :from's commit>" :branch "main"
 :from "unmerged"                            ; only when it builds on one (byj-cm4.3)
 :def {…the workflow…} :roles {…its roles…}
 :root {:key :here}                          ; or {:key :root :dir "<worktree>" :branch "workflow/fix-3"}
 :sessions {:root {:session-id "…" :task-id "…" :label "workflow-3/root" :dir "…"
                   :earlier ["…"]}}         ; only when a session of the key was gone (byj-6q15)
 :at 0 :failures 0 :usd 0.42
 :stages [{:stage :implement :role :implement :status :done   ; :pending | :working | :done
           :attempts 1 :head "<HEAD when it began>" :brief "…" :answer "…" :summary "…"
           :place {:key :here}               ; where it works
           :lm "claude-code/opus" :effort :xhigh  ; only what it asked (byj-1wp1)
           :progress {:steps 4 :last "bash {…}" :thought "…" :usd 0.12 :at "…"}  ; worked elsewhere (byj-cm4.7)
           :question "…" :gives [{:to :review :ready true :gives [{:kind :note :ready true :detail "…"}]}]
           :kept 2}]                         ; only a stage kept from run 2, not worked again (byj-1eou)
 :log ["✓ implement — …"] :stopped "Every stage is done."
 :verdict :pass :note "…" :verdict-at "…"}
```

`runs-report [dir & [n]]` → `{:runs [run …]}`: each record as data, a
keyword as its name, as `byj deps --json` gives its files.

The CLI:

```
byj workflow runs [N] [-C DIR] [--json]               the runs, newest first, or run N
byj workflow verdict N pass|changes|fail [NOTE…]      the person's word on run N, kept with it
byj workflow stop N [WHY…]                            run N, running or paused, stopped from outside its session
byj workflow remove N                                 an ended run's record removed (byj-frz); no later run is given N
```

`stop` marks the run stopped with why (WHY, else "Stopped by the person."),
logs it, and releases its issue's claim; the session running it ends the run
at its next step. `--json` answers `{ok, run}` or `{error}`; a run not there
or not running exits 1.

`--json`'s runs are the records above, their keys as the file names them.
A run that is not there exits 1, and so does a verdict refused. The shape is
byj's contract, `contract/workflow/runs.json` (RFC-070). The workflows
themselves are `byj deps`'s (RFC-075).

Config:

- `:workflow-tools?` (default false) registers the commands;
  `agent$workflow`'s `:config` turns it on.
- `:workflow-max-steps` (30) caps the stage turns in a run.
- `:workflow-stage-attempts` (3) caps the turns one stage gets.
- `:workflow-stage-timeout-ms` (3600000) is how long a stage in a session of
  its own is waited for.
- `:workflow-check-timeout-ms` (1800000) is how long a stage's check runs
  before it is stopped and taken as failed.
- `:workflow-master-tell` (`:end`; `:note`, `:turn`) is how the master's
  session is told (`byj-cm4.8`).

## Invariants

| Invariant | Enforced by |
|---|---|
| A run works stages each after what links to it, ties by name | `workflow-test/stages-are-worked-in-link-order` |
| A run is written whole through a temp file of the write's own, so two writers of one run at once never trip on each other; the later whole write is the run (byj-5oy) | `workflow-test/two-writers-of-one-run-do-not-trip-on-each-other` |
| Runs opened at once each take a number of their own and keep their own record; a branch left under a number holds up one start | `workflow-test/runs-opened-at-once-each-take-a-number-of-their-own` |
| A run's turn says it achieved its goal when the run finished, not when it stopped | `workflow-test/a-run-works-each-stage-and-hands-on`, `workflow-test/a-stage-that-needs-the-person-ends-the-run-with-the-question` |
| The report says which worktree is wholly in another's branch | `workflow-test/a-stage-is-told-what-is-handed-to-it-outside-its-work-tree` |
| The workflows, roles and errors are listed, and one is shown whole | `workflow-test/workflows-are-listed-and-shown` |
| A workflow is added on the person's yes, with the roles it names, and the others are kept | `workflow-test/a-workflow-is-added-on-the-persons-yes` |
| A workflow hands on an issue, never a bead: a `:bead` give is shown and written as the issue in beads it is, and said; the tools offer no `:bead` | `workflow-test/a-workflow-hands-on-an-issue-never-a-bead` |
| A change writes only what is given and only on the person's yes; what `byj deps write` would refuse is refused before they are asked; removing one keeps its roles | `workflow-test/a-workflow-is-changed-and-removed-on-the-persons-yes` |
| `agent$workflow` has every tool but itself, its commands turned on, and is waited on | `agents-test/the-shipped-roster` |
| Its loop is sound, with the ReAct loop in it once | `workflow-test/the-workflow-loop-is-sound` |
| A run opens only under a profile, on a workflow that can be written and on some work; its first brief says the work, the profile's goal and scope, the flow, the stage's role and what it hands on; a run left by a session that is over is stopped at the next start | `workflow-test/a-run-opens-or-says-why-not` |
| A stage's gives are checked from what it left — files changed, commits, its answer — and kept with it | `workflow-test/the-check-says-what-a-stage-hands-on` |
| Each stage is a turn of its own, handed what the last one said; a bead the work names is claimed, and closed when the run is done as the profile allows | `workflow-test/a-run-works-each-stage-and-hands-on` |
| A stage's answer is kept with the run whole, and the next stage, or the stage going again, is told all of it | `workflow-test/what-a-stage-said-is-handed-on-whole` |
| An issue id the work starts with is the issue though punctuation closes it, and its description is in every stage's brief | `workflow-test/an-issue-id-closed-by-punctuation-is-the-issue` |
| A run whose issue lists done checks is held to them after its last stage by a turn that runs them where the work is: done and the issue closed when all are met, stopped naming those not met, the issue left open and its claim released, when one is not | `workflow-test/a-run-is-held-to-its-issues-done-checks` |
| Done checks are read from a `Done when` list of the issue's description, and a check the turn does not say is not met | `workflow-test/done-checks-are-read-from-an-issues-description` |
| /workflow prepare is one turn that keeps a run's brief as an issue in the profile's tracker and runs nothing; answers go into a brief kept before; /workflow review N is one turn over the ended run's record that changes nothing; either refused says why without a turn | `workflow-test/a-run-is-prepared-with-the-person-and-reviewed` |
| A stage judged unfinished goes again with what it got to, until its turns are spent; then the run stops and releases its claim | `workflow-test/a-stage-goes-again-until-its-turns-are-spent` |
| A stage whose check fails goes again, whatever the judgement, the check's last lines in its brief, until it passes; the check, its exit and the turn it checked are kept with the stage; a stage with no check runs none | `workflow-test/a-stage-whose-check-fails-goes-again-until-it-passes` |
| A stage's check is held to the session's command rules: one refused is not run, the check says why, and the stage cannot be called done | `workflow-test/a-stage-whose-check-may-not-run-is-not-done` |
| A stage whose role builds nothing (`:builds false`) and whose turn changed the work tree is not done, whatever the judgement: it goes again, its brief naming the paths changed; a role that builds is not checked; the paths and the turn are kept with the stage | `workflow-test/a-stage-whose-role-builds-nothing-is-not-handed-on-for-changing-the-work-tree` |
| A role that builds nothing may name the paths it may change (`:may-change`, only with `:builds false`): a stage that changes only those is handed on; one that changes another path is not, its brief naming only that path | `workflow-test/a-role-that-builds-nothing-may-change-the-paths-it-names` |
| A stage's brief says before its first turn what it is held to: its own check's command, and that its role builds nothing, but for the paths it may change | `workflow-test/a-stage-whose-check-fails-goes-again-until-it-passes`, `workflow-test/a-stage-whose-role-builds-nothing-is-not-handed-on-for-changing-the-work-tree`, `workflow-test/a-role-that-builds-nothing-may-change-the-paths-it-names` |
| A stage's `:check` is a command line, kept as written | `deps-test/workflows-are-checked-written-and-reported` |
| A stage that needs the person ends the run with the question | `workflow-test/a-stage-that-needs-the-person-ends-the-run-with-the-question` |
| With `:workflow-leader-answers?`, the judge's ask is first put to the run's leader, shown its person's requests, the brief, the stage's report and the profile's holds: answered, the stage goes again on the answer, kept as `:answered`, logged and told as `workflow/answered`; left to the person, a bad verdict or no model, the run ends with the question as before; never asked once the stage's turns are spent, nor with the key off; inside agent$workflow it is shown the person's requests the dispatch handed it, not the task the session's model wrote (`byj-ed7k`) | `workflow-test/the-runs-leader-answers-its-masters-ask-in-its-persons-place`, `agents-test/a-child-turn-is-handed-its-person-s-requests` |
| An ended run is run again: the same workflow and work, where it worked (its worktree while there), each stage told the verdict and what to change — the person's words now over the verdict's note; its issue claimed again unless closed; a run not ended is refused | `workflow-test/an-ended-run-is-run-again-where-it-worked` |
| Run again from a named stage, the stages before it are kept as the earlier run did them, marked `:kept N`, and not worked again; that stage is told what to change and what they handed it; a stage not in the workflow, one the run did not get to, and kept work no longer where it was are refused; the first stage named is a run again from the start | `workflow-test/an-ended-run-is-run-again-from-a-named-stage` |
| The session bound to the master role is told the start, each handoff and the end, each queued as its own turn and not waited for, and logged; with none bound and live, no one is | `workflow-test/the-masters-session-is-told-how-the-run-goes` |
| By default the master's session is told the start and the handoffs in notes, never a turn, and the end as a turn; `:note` makes every one a note | `workflow-test/the-masters-session-is-told-in-notes-but-the-end` |
| A stage worked in a session of its own keeps what it does, watched there, as its `:progress`: its spend as each model call comes, its turn's own at the end; each of its calls is said as the `workflow$delegate` step's progress while it works (byj-hzfq) | `workflow-test/a-stage-in-a-session-of-its-own-is-asked-there`, `workflow-test/a-stage-worked-elsewhere-says-what-it-spent-as-it-works` |
| A run handed on by hand waits after each stage judged done, the next brief kept, its claim held, left as it is by the next run's start; resumed, it goes on from that stage with what the person adds; a run that is done, or that another live session runs, is not resumed; one stopped with a stage left is | `workflow-test/a-run-handed-on-by-hand-waits-and-is-resumed` |
| Any other request is one turn, asked what was asked | `workflow-test/any-other-request-is-a-turn-over-the-workflow-commands` |
| The profile's `:usd` and `:failures` end a run, a stage's spend counted | `workflow-test/the-profiles-limits-end-a-run` |
| A stage works where its role's `:session` says — this turn, or a session of its own in a worktree — and a run asked to work apart works in its own worktree; the session is bound to its role | `workflow-test/a-stage-works-where-its-role-says-and-is-bound-to-it` |
| A stage is told what is handed to it outside its own work tree — another stage's branch, files left uncommitted where it worked — and what the profile expects of a commit; the check says a handed branch it still has not merged | `workflow-test/a-stage-is-told-what-is-handed-to-it-outside-its-work-tree` |
| A run built on a branch works in a worktree starting there, its record keeping the branch and its commit, its briefs saying so; one that is no commit is refused before the run opens | `workflow-test/a-run-in-a-worktree-builds-on-a-branch` |
| A stage in a session of its own is asked its brief there, the same session again while it is live; the report closes it and says the worktree | `workflow-test/a-stage-in-a-session-of-its-own-is-asked-there` |
| A run that goes on after waiting works on in its stage's session, continued with its history; a new one only when that one is gone, the record keeping the earlier, which a leader's deletion takes too | `workflow-test/a-stage-in-a-session-of-its-own-is-asked-there`, `workflow-test/a-stage-session-that-is-gone-is-started-anew-and-kept-as-earlier` |
| A run gone on in another session is that session's, its log saying so; the stage sessions the earlier leader started stay its members, as their snapshots say, and one whose snapshot names no leader goes with the run | `workflow-test/a-run-handed-on-by-hand-waits-and-is-resumed`, `workflow-test/a-run-gone-on-in-another-session-leaves-the-earlier-leader-its-members` |
| What a stage's own session spent is the run's, toward the profile's `:usd`, and counted once | `workflow-test/a-stage-worked-elsewhere-spends-the-runs-budget` |
| `byj workflow runs --json` gives the runs as data, one or all, and `byj workflow verdict` keeps the person's word; a run not there, or a verdict refused, exits 1 | `main-test/byj-workflow-gives-the-runs-as-data-and-keeps-a-verdict` |
| `byj workflow stop` stops a running run from outside its session, its claim released; its session ends the run at its next step, writing nothing over the record | `workflow-test/a-run-stopped-from-outside-ends-at-its-next-step`, `main-test/byj-workflow-gives-the-runs-as-data-and-keeps-a-verdict` |
| A run whose process is gone is listed as cut off, not running; a workflow not found in a `deps.edn` with problems says the problems, never to add one | `workflow-test/a-run-whose-process-is-gone-is-not-shown-running`, `workflow-test/a-workflow-that-did-not-read-is-not-called-missing` |
| `byj workflow stop` closes the run's live headless stage sessions at once, not one an ACP server holds | `workflow-test/a-run-stopped-from-outside-closes-its-headless-stage-sessions` |
| A stage session the run left running when it was stopped (headless, under the stage's label) is closed and continued, not worked beside; a session started under a label is the new one, never one live under it before | `workflow-test/a-stage-session-a-stopped-run-left-running-is-closed-and-continued`, `teams-test/a-session-started-under-a-label-is-the-new-one-not-one-already-live` |
| `byj workflow remove` removes an ended run's record, refused while it runs, leaving its sessions, branch and worktree; the next run's number stays above it (`.last-n`) | `workflow-test/an-ended-run-is-removed-and-its-number-never-given-again` |
| The runs' shape is byj's contract | `contract-test/a-workflows-runs-are-byjs-contract` |
| A stage worked in this turn runs on its stage's `:lm` and `:effort`, else its role's, else the session's; the judge runs on the master role's; the rest of the turn on the session's; the run keeps what each stage asked | `workflow-test/each-stage-and-the-masters-judgement-run-on-the-model-their-role-asks` |
| A stage worked in a session of its own is asked on its stage's model and effort, and one that names none on this turn's, not the last stage's | `workflow-test/a-stage-worked-elsewhere-is-asked-on-its-roles-model` |
| The run commands hand the loop what the next turn asks, as labels, nothing for an answer that stops | `workflow-test/a-run-command-says-what-the-next-turn-asks` |
| A stand-in model is never left for a live one; a level a model does not take is said dropped | `effort-test/a-turn-asks-a-model-and-effort-on-top-of-the-one-in-force` |

## Known gaps

None.
