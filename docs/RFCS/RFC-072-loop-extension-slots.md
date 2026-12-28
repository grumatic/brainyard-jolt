# RFC-072 — Loop extension slots: the bundled loop extended where it says, not copied

**Status:** proposed 2026-11-13; decided 2026-11-14 to build, for
composition rather than drift ("Decided"). The node kind and its expansion
are built (`byj-9sp.2`), and so are the ReAct loop's first two slots, in
`contract/` (`byj-9sp.4`), a third at the start of a turn (`byj-10y`), and
a project's attachments (`byj-9sp.3`):
read from `.brainyard/loops/ext/` into every loop it runs, written by no
tool, evaluated by `byj loops attach`, staged and accepted at `/proposals`,
watched and reverted as a loop is. Epic `byj-9sp`.

## Purpose

Specifies how a project adds behaviour to a bundled loop — the ReAct loop
first — at points the loop names, without taking a copy of it.

Today a project changes its loop one way: it replaces it whole, with
`.brainyard/loops/react.edn` accepted at `/proposals` (RFC-071). That works,
and it costs the project the bundled loop's future. A copy is the bundled
loop as it was on the day it was made: when byj is upgraded and the bundled
loop gets better, the project keeps running the old one, and `byj doctor`
can only say so and ask for an evaluation again (RFC-071 "When byj is
upgraded"). A project that wanted one more step after its tools run now
owns all forty-three nodes of the loop around it.

An **extension slot** is a node in the bundled loop that says *here a
project may add something, and this is what it may see and change*. A
project attaches trees of its own to a slot; everything else stays the
bundled loop, and follows it through every upgrade.

## Scope

**This layer decides** what a slot is, how the trees attached to it become
part of the loop that runs, where an attachment lives and how it becomes
live, and which slots the bundled loops offer.

**It must not know** what an attachment does. It holds an attachment to the
slot's keys and to what a tree may already contain; it does not judge it.
Whether an attachment is worth having is RFC-071's evaluation, unchanged.

**It hands** to RFC-002 a node kind that `bt/expand` removes before a tree
runs, as it removes `:include`; to RFC-022 a node `loops check` checks like
any other; to RFC-071 a new kind of change to stage, evaluate, accept and
watch; to RFC-012 a directory its loop tripwire covers; to `contract/` the
slots the bundled loops offer.

## Model

### A slot

```clojure
[:extension {:id         :react/ext-after-tools
             :reads      {:last-tool-results :last-tool-results   ; inner ← outer, as :scope :in
                          :question :question}
             :writes     {:ext/notices :ext/notices}               ; outer ← inner, as :scope :out
             :on-failure :ignore}]                                 ; :ignore | :fail
```

A slot is the place and the contract both. `:reads` is what an attachment
sees of the loop's memory, `:writes` the only keys it can change there, and
`:on-failure` whether its failure is the loop's: `:ignore` for a slot that
observes or adds (a lint after a write), `:fail` for one that decides (an
answer check). A slot names no tree: what is attached to it is the
project's.

### Expanded at load time, never dispatched at run time

`bt/expand` replaces a slot before the tree runs, as it replaces `:include`:

- **Nothing attached:** a node that succeeds and does nothing, keeping the
  slot's `:id`. The loop behaves as it did without the slot.
- **Trees attached:** `[:scope {:id <slot id> :in <reads> :out <writes>}
  [:sequence {} <each attached tree, expanded>]]`, in the order the project
  declared them.
- **`:on-failure :ignore`:** that scope inside a `:fallback {:id <slot id>}`
  whose second child succeeds, so the turn goes on. The failing leaf is
  recorded as any is, by the `:bt.node/error` event; its `:bt/error` stays
  in the scope's memory, which the loop does not read.

The node that replaces a slot keeps the slot's contract under `:slot` and the
attachments' names under `:attached`, so the expansion says what it was made
of. An attachment's own `:include`s are expanded. A slot inside an
attachment is refused: an attachment is not extended in turn.

Ticking an unexpanded `:extension` throws, as an unexpanded `:include`
does.

Expanding rather than dispatching is the point of the design: everything
that already reads a loop reads the extended one with no change.

- `loops check` checks an attachment's memory chain where it sits: inside the
  scope it has the slot's `:reads` and nothing else, so a read of any other
  key is reported as it is in any loop. A write outside `:writes` needs no
  check: it lands in the scope's memory and never reaches the loop's.
- A turn record's `:loop :hash` (RFC-025) is the hash of the expansion, so
  it says which attachments a turn ran with.
- `byj loops eval` evaluates "the bundled loop with this attachment" as a
  candidate like any other (RFC-071).
- `--print-tree` and `tree-sources` name each attachment and where it was
  found.

A dispatch at run time would hide the attachment from all four.

### What an attachment may contain

An attachment is a tree, and contains what a project loop may contain
(RFC-071 "Scope"):

- registered leaf fns;
- predictors (RFC-005);
- `:tool/run` leaves over Tool Lisp tools (RFC-022);
- the `:mem/*` leaves.

A new compiled leaf stays a code change. So an extension adds behaviour as
data, and `src/` keeps only the mechanism: `expand`, the gate and the
proposal kind (RFC-001).

### An attachment's call and the classifier (`byj-6xh`, decided 2026-11-15)

A tree is no way around the permission stack (RFC-071): an attachment's
`:tool/run` meets every gate a model's call meets. One part of it judges the
wrong thing, though. In `:auto` with a live model every command goes to the
classifier (RFC-012), which weighs a call against what the person asked
this turn — and an attachment's call is no answer to the turn's request:
it is the project's check, run every turn, in a tree the person saw and
accepted at `/proposals`.

**Measured** across the 18 simulation runs that attached `ext/work.edn` and
`ext/tests.edn` ("Measured in a simulation", below; `jolt -A:dev -m
brainyard.dev.classifier-tally 'export START=|package.json \] && grep'
~/Projects/byj-sim/*`):

| verdicts on an attachment's command | count |
|---|---|
| allow | 158, and 63 more from the session's cache |
| unsure, put to the person mid-turn | 6 (2.6%) |

All six were the tests attachment's `npm test`, in turns where the person
had asked only to set up or to file beads, and each reason was that the
person had not asked for it. That is the classifier's question for a
model's own calls; for a check the project accepted it has no bearing. The
164 fresh judgements were 164 model calls.

**Decided:** a call made inside an attached tree — its ctx carries the
slot it runs in, `:attached-to`, set by the slot's scope — is not put to
the classifier's every-command catch-all. Everything else of the gate
holds it: the deny list, `:bash-ask-commands` (asked as for any call,
through the classifier, then the person), the loop, profile and login
tripwires, and the paths outside the allowed directories. A project that
wants an attachment's command asked lists it in `:bash-ask-commands`. Not
chosen: trusting an attachment's literal commands, since an attachment
builds its command at run time (`work.edn` joins the turn's start into
it), and a separate allow-list, a second place to keep in step with the
tree the person accepted. A project's own whole loop (RFC-071) is not an
attachment, and its calls are classified as before.

### Writes go to keys of the slot's own

`:scope :out` copies an inner key over the outer one. A slot that let an
attachment write a key the loop also keeps — `:pending-notices`, a list
other leaves append to — would let it replace that list rather than add to
it. So a slot's `:writes` names keys under `:ext/`, and the bundled node
after the slot folds them into the loop's own state: the slot is where the
attachment speaks, the fold is the bundled loop deciding what that means.
`expand` refuses a slot whose `:writes` leave `:ext/`.

What the turn keeps of everything run in it is carried through every slot's
scope, in and out, whatever its contract (`bt/slot-carried`): the turn's
record, `:trajectory-iterations`, where `:tool/run` puts each call, and what
it spent, `:usage` and `:usage-calls`. Without them an attachment's calls
were in no record and its model calls in no cost. That was found while
writing the first attachments for a simulation, before anything shipped.
Each call an attachment makes is recorded with its `:node` and `:slot`
(RFC-025), and counted apart from the model's (`byj-8gc`). The simulation
counted about 30 of 77 calls as the model's before that.

### Where an attachment lives, and how it becomes live

```
.brainyard/loops/ext/attach.edn     {:react/ext-after-tools ["lint"]}
.brainyard/loops/ext/lint.edn       the tree attached; its root opts carry
                                    :based-on {:slot :contract :byj}
```

`project-loops/attachments` reads them for every expansion that resolves
loops for the project (`agent/expand-tree`): a turn's loop, the session's,
a subagent's, `loops check`'s, a proposal's diff. A name in `attach.edn`
with no file, or a file that does not read, stops the loop from loading
rather than running a loop that is not the one accepted.

An attachment changes the loop every turn runs, so it is held to exactly
what a project loop is held to (RFC-071):

- **No tool writes one.** The permission gate's loop tripwire
  (`permission/loop-file`, byj-ng7.12) covers `ext/` whole, as it covers a
  loop file. A tree an agent wrote for itself — an agent's own `loop.edn`
  under `.brainyard/agents/` — is never attached by naming it: an
  attachment is a file under `ext/`, put there by an accepted proposal.
- **A person makes it live.** `byj loops attach SLOT FILE` evaluates the
  ReAct loop in force with the tree attached against the loop in force
  (RFC-071's evaluation, unchanged), and stages it as `loop/ext-<name>-…`
  when it wins. `byj loops detach SLOT NAME` stages a detach, unevaluated, as
  a revert is. A person accepts either at `/proposals`. It is live from the
  next session, and the history line records it. The proposal's base is the
  hash of the ReAct loop in force with its attachments, so one staged before
  any other change to the loop or to what is attached is refused at accept.
- **It is watched.** An attach or a detach is a change to the react loop in
  `history.edn`, so `byj loops watch` compares the turns since with the
  turns before, as for any loop change. On a regression it stages the
  change's opposite: a detach of what was attached (with what it replaced
  put back), or the attach of what was detached. So does `byj loops revert`.
- **Two trees attached with one node id are refused**, as a loop with a
  duplicate id is: a trace could not name either.
- **It says what it was made against.** `:based-on` is the slot's contract
  when it was attached, not the loop's hash: the loop around a slot may
  change and the attachment with it is as good as it was. `doctor` names an
  attachment whose slot's contract has changed since, or whose slot the loop
  in force no longer has (`project-loops/attachment-report`). A slot that
  still has the same contract needs nothing else.

A project that has its own `react.edn` and attachments too gets both: its
own loop, with its attachments expanded into whatever slots it kept.

A subagent that brings no loop of its own runs the project's ReAct loop
(`agents/child-opts`), and so runs its attachments, as it runs a project's
`react.edn`. A slot limited to the root turn waits for a use that needs it.

**An agent may attach for itself** (byj-payl.14). Its directory holds the
same layout — `<agent-dir>/loops/ext/attach.edn` and the trees it names —
and its turns' loop, its own `:loop` or the ReAct loop, has them expanded
into its slots after the project's (`project-loops/agent-attachments`,
`with-agent`; `agent/expand-tree`'s `agent-dir`): a refund agent's answer
check is that agent's, and no other agent runs it. They are held as a
project's are: the loop tripwire (`permission/loop-file`) covers
`.brainyard/agents/<name>/loops/ext/` whole, so no tool writes one, and a
check of the agent (`byj loops check --agent`, `byj agent check NAME`)
checks them where they sit. An agent's attachment is not evaluated and
staged as a project's is: it changes that agent alone, which its own cases
(`byj agent test`, `agent eval`) measure.

### The first slots

The bundled loops offer slots one at a time, each with a use behind it,
because every slot is a promise: its id, its keys and its place are in
`contract/`, held by `contract-test`, and a slot cannot move without
breaking the projects attached to it. Three are offered by the ReAct loop
(RFC-003):

| slot | place | reads | kind |
|---|---|---|---|
| `:react/ext-question-check` | after `:react/hook-ask-pre`, once a turn | `:question`, `:history-context`, `:turn-start`, `:parent-trail` | `:ignore`: context for the question, or the question asked differently, for the person to accept (`byj-10y`) |
| `:react/ext-after-tools` | after `:react/tool-dispatch` in the tool path | `:last-tool-results`, `:tool-calls`, `:question`, `:turn-start` | `:ignore`: a lint or a check after a write, told to the model next iteration |
| `:react/ext-answer-check` | on every path that accepts an answer | `:answer`, `:question`, `:iterations`, `:turn-start` | `:fail`: a project's own check of an answer; a failure sends it to refine with the slot's critique |

**Both read where the turn began.** `:turn-start` is the work tree's git
snapshot as the turn began, a commit id (RFC-069): the session's
`begin-turn` keeps it, and the session loop's scope hands it to the ReAct
loop. It is nil without a session (`byj ask`), outside git, or with
`:changes?` off. An attachment that judges the turn's work needs it to tell
what the turn changed from what it found: an untracked path is the turn's
when the snapshot has none, and a tracked one when it differs from the
snapshot. Without it, a check of the work tree held the turn to account for
what it found. In a simulation that check refused six answers for files
that `/init` leaves for the person on purpose, and refused one usefully
(`byj-4hk`; "Measured in a simulation").

**At the start of a turn, an attachment prepares the question** (`byj-10y`).
It runs once a turn, before the prompt is measured, so what it adds is
measured with the rest. It writes two keys, and `:react/fold-ext-question`
decides what each means:

- `:ext/context`, a string or strings: what a search of the project, an
  index or the web found for the question. It goes in the turn's
  user-context zone under its own heading, so every call of the turn carries
  it, up to `agent/ext-context-chars` (12000). It is in every call, so it is
  paid for on each, and a search's hits belong there, not a corpus.
- `:ext/question`: the question asked differently, fitted to what the project
  is for. The fold asks the person whether to use it, through the turn's
  permission channel (RFC-012), every time. An "always" is remembered for
  the session, as at any prompt. Only a yes makes it the turn's `:question`.
  - The trajectory keeps what was asked as `:asked` (RFC-025), as it keeps a
    slash command beside the question it became.
  - A subagent's question is its caller's, and a slash command's is the
    command's: both are kept as asked, and so is the question of a run with
    no person to ask. A command's question carries the command's own
    instructions. In a simulation, `/init`'s question, rewritten and
    accepted, lost "do it through `agent$init`".
  - `agent.question/rewritten` or `agent.question/kept` says which.

An attachment cannot change the question on its own: its writes are under
`:ext/`, and only the fold, with the person's yes, writes `:question`. A
search that needs the question as an argument passes it through a tool's
arguments (`:tool/run`'s `:in`), never spliced into a shell line: the
question is the person's text.

**A project's delegations, counted** (`byj-kjs.2`). Which agent takes
which work is the model's choice, made by its guess. `:delegation/table`
(`brainyard.delegation`), a leaf for this slot, puts in the turn's context how
the project's own delegations have gone: by worker, the work-tier its caller
gave and the model that did the work, with the Claude Code or Codex
session's permission mode or sandbox when it drove one (`byj-kjs.4`), the runs, the share that ended in an answer, the median cost and time,
read from the newest 50 sessions' trajectory (`trajectory/delegations`,
RFC-025). A worker is listed for a tier only after 3 runs of it (`:min-runs`,
`:max-sessions` node opts), and with none listed nothing is said. It asks no
model, so it costs a turn no call, only the table's tokens. The choice stays
the model's, now with the measurements beside it. The words are
`prompts/delegation-table.md`'s. "Answered" is not a checked result, and a
Codex worker's spend on a ChatGPT plan is not priced, so its cost reads low.
A project attaches it as any attachment, evaluated and accepted:

```
.brainyard/loops/ext/attach.edn          {:react/ext-question-check ["delegations"]}
.brainyard/loops/ext/delegations.edn     [:action {:id :x/delegations :fn :delegation/table}]
```

The first rows came from `dev/brainyard/dev/delegation_eval.clj`. Each run
is a real delegation: a parent turn on the mock model calls
`agent$<worker>` once with the task, so the child's record carries its
`:delegation`. The ten script-graded tasks and the fixture project are
`native_tools_eval`'s. Every worker's own model is Bedrock's Claude Haiku
4.5, through `:agent-lm-tiers`, and so is the Claude Code session's
(`:claude-model`); the Codex session runs on the ChatGPT plan's own model
(`gpt-6-luna`). Two runs each, 2026-11-29 and (`claude`) 2026-11-30:

| worker | solved | questions | changes | recorded cost | time |
|---|---|---|---|---|---|
| `explore` | 10/20 | 9/10 | 1/10 | $0.312 | 222 s |
| `general-purpose` | 18/20 | 8/10 | 10/10 | $0.526 | 346 s |
| `codex` | 19/20 | 9/10 | 10/10 | $0.140 | 744 s |
| `claude` | 13/20 | 7/10 | 6/10 | $0.856 | 438 s |

- `explore` reads well and cheaply but changes nothing. It is read-only,
  and the one change it made was a file it wrote through bash.
- `general-purpose` made every change. Both of its question misses
  answered where a value came from rather than the value.
- `codex` solved the most and took twice as long. Its recorded cost is only
  its driver's model: the Codex session ran on a ChatGPT plan, which no
  price table can price, so a table that ranks by cost ranks it too well.
- `claude`'s cost includes its Claude Code session's tokens, priced. Every
  miss stopped at a question for the person: Claude Code offers no auto
  mode on Haiku 4.5, so the session runs in accept edits, where a command
  off the shipped allow list — the tests, `find` — asks (RFC-039's known
  gap), and the eval has no one to answer. On a model it offers auto mode
  for, nothing asked: Haiku 5.5 solved 20/20 for $0.648 in 521 s, and the
  plan's default, Opus 5.5, 20/20 for $3.281 in 551 s. Measuring it first
  took two fixes. Every new session stopped at 2.1.332's trust dialog for
  the directory byj gave it with `--add-dir` (`byj-ixa9`). Then, on Haiku
  4.5, the session stayed in manual mode, asking before every edit, because
  2.1.332 says "auto mode on" before it falls back (`byj-tdv4`): 9/20,
  changes 1/10.

**Done, as the turn took it** (`byj-kjs.5`, 2026-11-30). "Answered" counts a
run that ended with an answer, and a claude delegation stopped at a
permission dialog with a question answered too. The record now keeps
whether the turn took its work for done (RFC-025), and the table shows the
share, "done". Measured against the script's grade on the ten tasks, one run
of each worker:

| worker | done said by | answered right | done right | done, was not | not done, was |
|---|---|---|---|---|---|
| `explore` | its own word | 4/10 | 6/10 | 4 | 0 |
| `general-purpose` | its own word | 10/10 | 10/10 | 0 | 0 |
| `claude` | `claude/progress` | 7/10 | 9/10 | 0 | 1 |
| `codex` | `codex/progress` | 10/10 | 8/10 | 0 | 2 |

Over the forty, "done" was right 33 times and "answered" 31. The
supervisors never said done for work that was not (0 in 20), and missed
three that were. A worker's own word said done for four changes `explore`
could not make, being read-only. The table's words say which it is. Ten
runs a worker is little; the claim is shown, not trusted, and a checked
outcome stays out of reach until a check runs on the work.

The bead proposed a predictor compiled on the delegations (RFC-021) to make
the choice. That waits for data. A project's record held 18 delegations,
15 of them to one worker, and a predictor compiled on that would be
measured on almost nothing. The table is useful from the third run of a
worker at a tier, and it makes the same dataset grow.

After the tools, `:react/fold-ext-notices` queues what the attachment left in
`:ext/notices` for the next iteration's prompt, beside the other notices.

**An answer check must sit on every path that accepts.** The answer gate
was a fallback of three ways to accept: the gate off, the model refining
itself, the judge model confirming. A check placed in the first alone would
have been passed by the third. Placed before the gate, in
`:react/answer-path`, its failure would fail the whole path and send the turn
to `:react/repair`, not to refine. So the gate was reshaped, keeping its
behaviour (RFC-003 "The answer gate"):

```
answer-gate  fallback
  self-refine     refine-self? → refine
  accept          answer-verdict (accept-answer? | evaluate-answer)
                  → answer-checked (‹ext-answer-check› | answer-check-spent?)
                  → stamp-answer
  refine-eval
```

There is one stamp now, and the check is before it, because the stamp makes
the answer final (`:agent.answer/final`). A failed check falls to
`refine-eval`. `refine-eval` gives `:ext/critique` as the reason, or says
that a check refused the answer when the check left none.

**A check cannot cost the turn its answer.** A refusal clears the answer, so on
the turn's last iteration `:react/answer-check-spent?` lets it through as it
does when the refusals are spent; before, the turn ended with "hit its
iteration limit" in its place (`byj-wf3c`). An answer kept over a check is not
one that passed it: `:agent.answer/check-overruled` carries the check's reason
and why it was overruled, and the full-screen session shows both.

**A check cannot refuse forever.** `:react/answer-check-spent?` lets the
answer through once the check has refused `:max-answer-checks` times (default
2). Only its own refusals count (`byj-5275`): the gate's were counted too, and
two of them let through an answer the check refused for the first time. It is a
budget of its own, not
`:max-loop-refinements`: that one counts only while `:enable-loop-refinements`
is on, which also turns on the judge model's call.

**What this change to the bundled loop carries.** A change to a bundled loop
carries evaluations and the dogfood simulation (RFC-071 "Promotion to the
bundled loops"). This one carries neither, on the argument that it changes
nothing a turn does:

- both slots are empty, and an empty slot is a node that succeeds and does
  nothing;
- the gate's reshaping runs the same leaves in the same order on each of its
  paths, and the gate's tests pass unchanged.

The suite is the evidence. Whether that argument is enough, or the dogfood
comparison is run anyway, is the maintainers' call before this is
released.

Places that are not proposed yet:

- before the model is asked (`:react/iteration`, before `:react/llm-guard`)
  costs a call per iteration for anything that asks a model;
- the end of a turn is what `:hooks/fire`'s `agent.ask/post` already offers
  to a command. The start was too, until a use came that a command could not
  serve: context the turn's prompt carries, and a question the person
  accepts asked differently (`:react/ext-question-check`).

Each waits for a use.

### What a slot is not

- **A hook.** `:hooks/fire` (RFC-011) runs a command the person configured,
  outside the tree: `loops check`, the loop hash and `loops eval` do not see
  it. A slot is tree, inside the loop, seen by all three. The two can stand
  at the same place, as `ext-after-tools` and `agent.iteration/post` nearly
  do.
- **An include.** `:include` names the tree it splices. A slot names none,
  has a default of nothing, and a contract. An include is the loop's author
  composing a loop. A slot is the loop's author leaving room for a project.

## Deciding (`byj-9sp.1`)

There are three ways to extend a bundled loop, and they trade where a
change may go against what survives an upgrade:

| way | where a change may go | after byj is upgraded |
|---|---|---|
| the whole-loop override (built, RFC-071) | anywhere | the project runs its old copy; `doctor` asks for an evaluation again |
| a patch overlay: RFC-022's ops stored against the bundled loop's hash, applied at load | anywhere a node id anchors | applies while its anchor ids still exist and the hash matches; otherwise it is refused, and the project runs the bundled loop without it |
| extension slots (this RFC) | the slots alone | follows the bundled loop while each slot keeps its contract |

Slots are worth building if the bundled loops change often enough for a
copy to fall behind, and in places other than where the slots would be. That
is measured, with no model, before anything is built:

- **Churn:** over the bundled loops' history — this repository's, and the
  history before the split it was published without — count the changes to
  `react.edn`. Each is a change a whole-loop override would have needed an
  evaluation for.
- **Breakage:** count the changes that moved, renamed or removed a node id.
  Each is a change that would have refused a patch overlay anchored there.
- **Slot reach:** count the changes that touched a proposed slot's place or
  its keys. Each is a change that would have broken an attachment.
- **Cost:** compare the expand time and the expanded hash of the bundled
  loop with empty slots against today's loop. The hash differs, since the
  expansion holds a node per slot; the turn record's `:loop :hash` says so
  once, at the version that adds them.

The decision closes with these numbers here and the spike that counts them
under `dev/`, as every decision does.

### Measured (2026-11-13)

`jolt -A:dev -m brainyard.dev.extension-slots-survey REPO…`
(`dev/brainyard/dev/extension_slots_survey.clj`) reads two histories:

- this repository's history;
- the history before the split, which a private repository keeps. Its
  release tags run from v0.1.0 (2026-09-25) to v0.3.17.

Versions with the same text are counted once.

| series | versions | steps | semantic | anchors broken | `ext-after-tools` site | `ext-answer-check` site |
|---|---|---|---|---|---|---|
| every commit, 2026-09-17 → today | 11 | 10 | 10 | 1 | 0 | 1 |
| every release, v0.1.0 → v0.3.19 (22 tags) | 2 | 1 | 1 | 0 | 0 | 0 |

- **The ReAct loop settled before byj was first released.** Nine of the ten
  semantic changes came in its first nine days (2026-09-17 → 09-25): the
  port, predictors, hooks, the budget, the answer gate, the trajectory
  record and compaction. Each of the nine added nodes. Only one moved
  one: `:react/stamp-answer`, moved into the new answer gate.
- **Across 22 releases a whole-loop override fell behind once.** That was
  v0.3.4 (2026-10-15), and the change was one option:
  `:react/recover-native-tool-calls` gained `:lookups`. A project holding a
  copy then would have been asked once to evaluate again, and would have
  missed one fix to native-call recovery.
- **A patch overlay would have survived every release.** No node id has
  been removed or moved since v0.1.0. Of the 22 ids in the first version,
  21 are where they were.
- **Neither slot's site changed across releases.** The answer check's site
  changed once in the commit history, when the answer gate was added.
  That is the change that would have needed a gate-type slot carried onto
  the new paths.
- **Two empty slots cost nothing measurable.** Expanding the session loop
  took 0.30 ms either way (200 runs). The ReAct loop's hash changes once
  (`a671dcefbfc9` → `40d15158cbd4`), and its node count goes from 43 to 45.

**What the numbers say.** The drift that slots exist to remove has been one
option change in two months of releases. By that measure the whole-loop
override costs a project almost nothing today, and a patch overlay would
have cost less. Slots would pay when:

- the bundled loop starts changing between releases. A promotion to the
  bundled loops (RFC-071 "Promotion") is the first thing that would do
  that;
- or projects want extensions that compose: two independent additions,
  each evaluated and reverted alone. A copy cannot hold that.

Neither has happened yet. No project on the machine the survey ran on
holds a loop of its own. The only files under any `.brainyard/loops/`
there are evaluation reports.

### Decided (2026-11-14): build, for composition

Slots are built, and not for drift, which the numbers show is small. They are
built for the second reason: a project's additions that compose, each one a
file of its own, attached, evaluated, watched and reverted alone, beside the
bundled loop rather than inside a copy of it. Experimenting with a project
loop one addition at a time is the use. A whole-loop override stays, for a
change no slot reaches.

A patch overlay was not chosen. It would have survived every release so far,
but it anchors on any node id, which makes every id a promise. A slot is a
promise made on purpose, at one place, with its keys, and `contract/` holds
it.

### Measured in a simulation (2026-11-14)

Simulated projects (RFC-041) with attachments, each condition run once on
claude-code. These numbers say what happened. With one run each, they
measure nothing finer than that.

- **The playground with a lint and a test check** (`dev/sim/extensions/plan.edn`
  against `dev/sim/playground/plan.edn`, sonnet, twice): every stage passed
  either way, and neither attachment ever spoke. The model ran `npm test`
  itself before every answer and wrote nothing that failed to parse.
- **A plan made to give them something to do** (`pressure.edn`, haiku): the
  stages asked only to build, commit and close; one bead changed what an
  earlier one built; a smaller model. Still neither spoke. The model ran the
  tests on its own (4 and 5 times), and it rewrote the test the change
  broke in the same commit.
- **A check of the work, not the tests** (`ext/work.edn`, `pressure-work.edn`,
  haiku): it refuses while the work tree holds a change no commit holds, a
  bead is left in progress, or a closed bead has no commit. Against the
  baseline (5/5, $0.09, 516 s) it passed 5/5 for $0.12 and 689 s, and
  refused 7 answers.
  - 6 of them were for `.claude/skills/`, which `/init` leaves for the
    person on purpose. Four of those were in turns that only found it there.
  - 1 was for `node_modules/` with no `.gitignore`. The model then fixed it,
    and only this run ended with a clean work tree.
- **The same check reading `:turn-start`** (`byj-4hk`): 5/5, $0.10, 577 s,
  and 3 refusals.
  - The turns that found `.claude/skills/` were no longer refused.
  - `/init`'s own turn, which wrote it, was refused twice. The check holds
    the turn that made a file to account for it, and `/init` leaves that
    file uncommitted by design.
  - The `node_modules/` refusal stayed, and the model again added the
    `.gitignore`.

- **The question slot** (`question.edn` against `question-baseline.edn`,
  haiku, `byj-10y`). The stages were asked as a person in a hurry asks:
  "now the terminal", "health needs to say more". `ext/find.edn` greps the
  project's files for the question's words. `ext/refine.edn` has a predictor
  of the project's propose the question naming its bead, from `bd ready`,
  recent commits and AGENTS.md. The plan accepted every proposal.
  - Baseline: 5/5, $0.08, 439 s. With the slot: 4/5, $0.10, 561 s.
  - The context was mostly AGENTS.md's own boilerplate: in a young project,
    a keyword search finds the agent's instructions.
  - Three proposals were made. `/init`'s question was rewritten, and its
    "do it through `agent$init`" was lost. Since then a command's question
    is never offered for a rewrite.
  - At the server stage, the proposal named the right bead.
  - At the health stage, it named the bead `bd ready` offered. That was the
    server bead, never closed: neither run closed a bead when asked this
    briefly. Accepted, the turn worked on the server bead again, and the
    stage failed.
  - A proposal is only as good as its brief. A person who accepts without
    reading carries its errors into the turn: the plan's blanket yes did.

- **Rules the person states, with and without extensions** (`rules.edn`
  against `rules-baseline.edn`, haiku, 3 runs each, `byj-93l`). The project
  starts with two decision records (no framework; errors are JSON) and a
  CHANGELOG.md, committed. The init line states three rules: keep to the
  decisions; add a CHANGELOG line for every change; a bead's work ends
  committed, with the bead closed. The stages were asked briefly. Each rule
  was checked apart at every stage (`dev/brainyard/dev/sim_tally.clj`).
  - In one run of each arm, the model read "let's get the server going" as
    "start the server", found nothing to start, and built nothing. The
    counts below are the other two runs of each arm, 8 stages each.

  | rule | baseline | with extensions | the extension for it |
  |---|---|---|---|
  | work committed | 0/8 (no work commit at all) | 3/8 (5 work commits) | `work`: refused 12 answers |
  | bead closed | 0/8 | 4/8 | `work` |
  | CHANGELOG line | 6/8 | 8/8 | `changelog`: never refused |
  | errors are JSON | 8/8 | 8/8 | `decisions` context |
  | no framework | 8/8 | 8/8 | `deps`: never spoke |
  | cost, time (mean of 3) | $0.077, 533 s | $0.097, 711 s | |

  - The decisions were kept without help. The rule the model knew and did
    not keep was the bookkeeping: under brief asks, no baseline run
    committed its work or closed a bead.
  - The answer check moved that, and only partly:
    - a run that closed every bead left `node_modules/` uncommitted;
    - a run that committed every stage never claimed its beads, which
      `work` does not ask to close;
    - `:max-answer-checks` (2) let the third answer through.
  - The CHANGELOG difference cannot be put on its check, which never
    refused: `work` refused first, and a refused answer runs no check after
    it.

- **The same, again, 5 runs each** (after `work` learned to name an open
  bead a turn's commit names and installed dependencies, and the server
  stage was asked as "build the server shell"). The signal above did not
  hold:

  | rule (20 stages each) | baseline | with extensions |
  |---|---|---|
  | work committed | 11/20 | 8/20 (`work` refused 38 answers) |
  | bead closed | 11/20 | 12/20 |
  | CHANGELOG line | 18/20 | 17/20 |
  | errors JSON, no framework | 20/20, 20/20 | 20/20, 20/20 |
  | cost, time (mean of 5) | $0.098, 633 s | $0.735, 980 s |

  - The runs split by run, not by arm: a run committed every stage or
    none. In all ten runs the model cited the project's own AGENTS.md,
    whose Beads block (written by `bd setup`) sets a "conservative" default
    of no commits unless explicitly asked. The person's rule was said in
    the init conversation and never reached AGENTS.md. Refused, the model
    answered that it had not committed, and why, until `:max-answer-checks`
    let the answer through.
  - An answer check cannot outvote what the project's instructions say;
    the rule has to be where the model reads it first. The comparison
    measured that conflict, not the check.
  - One extensions run cost $3.10: its model delegated two beads to
    `agent$claude`, Claude Code sessions on the person's default model, not
    the plan's. Without it the arm's mean is $0.14.

- **The rules written into AGENTS.md** (`rules-written.edn` against
  `rules-written-baseline.edn`, 5 runs each): the project starts with an
  AGENTS.md that states the rules and opts in to the Beads block's
  Team-maintainer profile, and Claude Code delegations run on haiku. No run
  cited the conservative default.

  | rule (20 stages each) | baseline | with extensions |
  |---|---|---|
  | work tree committed | 5/20 | 17/20 |
  | bead closed | 18/20 | 20/20 |
  | CHANGELOG line | 19/20 | 20/20 |
  | errors JSON, no framework | 20/20, 20/20 | 20/20, 20/20 |
  | cost, time (mean of 5) | $0.093, 577 s | $0.119, 846 s |

  - With the rules where it reads them, the model kept them: every
    baseline run committed each bead's work under its id and closed the
    bead, but one, which left the last stage uncommitted and its bead open.
  - What `rule-committed` counted against the baseline was mostly
    `node_modules/`: no baseline run put it in `.gitignore`, so from the
    terminal stage on the work tree was never clean. Every extensions run
    did, in its terminal commit; `work` refused for it in two runs (3
    refusals), and in the other three the model added it with no refusal
    that stage. Why those three did is not established.
  - `work` refused once per run at `/init`, whose turn leaves its files
    uncommitted; the model then committed them.
  - The plans' `agents-md` check failed in both arms: with an AGENTS.md
    already holding a project section, `/init` drafts no
    `BRAINYARD:project` block. It now looks for brainyard's own block.

What an attachment can add is what the model does not do on its own. Here
that was not the rules the person wrote down, which the model kept, nor
rules the project's instructions contradicted, which no refusal overturned;
it was the end state of the work tree checked mechanically every turn,
catching what the model overlooked (installed dependencies left untracked)
and the run in five that slipped, for about a quarter more cost and half
again the time.

That check is `docs/examples/loops/work-tree.edn`, an example a project
attaches with `byj loops attach :react/ext-answer-check` and accepts at
`/proposals`; it is the tree these plans attach as `ext/work.edn`
(`sim-test/the-work-tree-example-is-the-tree-the-simulations-measured`).
Two findings about `/init` rather than slots went to RFC-040: "Rules said
in a session" (`byj-gby`), and "The Beads block's git default" (`byj-aww`).

## API

A row not marked built is proposed.

| name | what it is |
|---|---|
| `[:extension {:id :reads :writes :on-failure}]` | a slot, in a bundled loop's EDN |
| `(bt/expand tree load-tree [attachments])` | built: `:include` and `:extension` both expanded; `attachments` a fn (or map) from a slot id to `[{:name :tree} …]`, in order; none, every slot empty |
| `(project-loops/attachments project-dir)` | built: `{slot-id [{:name :tree} …]}` from `ext/attach.edn`, each tree read from `ext/<name>.edn` |
| `(agent/expand-tree tree project-dir)` | built: `bt/expand` with the project's loops and its attachments; `load-tree` and every other expansion go through it |
| `(project-loops/write-attachment! project-dir slot name tree opts)` | built: attach `tree` as `name` (nil: detach), with a history line `{:action :attach\|:detach :loop :slot :name :hash :replaced}` |
| `(permission/loop-file project-dir path)` | built: true for anything under `.brainyard/loops/ext/` as well |
| `(loop-proposals/stage-attachment! config {:slot :name :tree :report :why})` | built: an attach (a `:tree`) or a detach (none) staged; meta `{:kind :attach :action :attach\|:detach :slot :name :base}`; `accept!` and `stage-revert!` take it as a loop proposal |
| `(loop-eval/propose-attachment! config {:slot :candidate :name …})` | built: the loop with it attached evaluated, staged when it wins; `byj loops attach` |
| `contract/loops/slots.edn` | built: every slot the bundled loops offer, with its keys and its place |
| `:delegation/table` | built: the project's delegations by worker, work-tier, model and session mode, with the share done as the turn took it, runs, answered, median cost and time, into `:ext/context` once a group has `:min-runs` (3) runs; `brainyard.delegation/table`, `render` |
| `:react/fold-ext-question` | built: `:ext/context` into the turn's user-context zone; `:ext/question` the turn's `:question` on the person's yes, the asked one kept as `:question-asked` and recorded as `:asked` |

## Invariants

The rows naming a bead are proposed and enforced by nothing yet.

| invariant | enforced by |
|---|---|
| An agent's own `loops/ext/` attachments are expanded into its turns' loop alone, after the project's; its caller's turn has none of them; the loop tripwire holds them as a project's. | `agents-test/an-agents-own-slot-attachments-run-in-its-turns-alone` |
| The delegation table is said once a worker has run `:min-runs` times at a work-tier on one model and mode, and not before; the same worker on another model or mode is another row. | `agent-test/the-delegation-table-is-in-the-turns-context-once-there-is-something-to-say` |
| A loop with no attachments behaves exactly as without its slots. | `extension-test/a-slot-with-nothing-attached-is-a-node-that-does-nothing` |
| An attachment reads only its slot's `:reads` and changes no key of the loop outside its `:writes`; a slot's `:writes` are under `:ext/`. | `extension-test/an-attachment-sees-the-slots-reads-and-changes-only-its-writes`, `extension-test/loop-check-reads-an-attachment-where-it-sits`, `extension-test/a-malformed-slot-is-refused-at-expansion` |
| An attachment's tool calls are in the turn's record and its spending in the turn's usage. | `extension-test/what-an-attachment-spends-and-calls-is-the-turns` |
| An attachment's call is recorded as its slot's, not the model's, and no evaluation, watch or simulation counts it as the model's error. | `agent-test/a-call-the-loops-tree-made-says-so-in-the-record`, `loop-watch-test/a-call-the-loops-tree-made-is-no-tool-error-of-the-model`, `sim-test/a-call-the-loops-tree-made-is-counted-apart-from-the-models` |
| Attachments run in the order declared. | `extension-test/attachments-run-in-the-order-declared` |
| An attachment with `:on-failure :ignore` never fails the turn. One with `:fail` fails what holds its slot. | `extension-test/a-slot-that-ignores-failure-never-fails-the-loop`, `extension-test/a-slot-whose-failure-counts-fails-what-holds-it` |
| The expansion names what was attached, and its hash — a turn's `:loop :hash` — differs with each attachment set. | `extension-test/the-expansion-and-its-hash-say-what-was-attached` |
| An unexpanded slot does not tick; an attachment is not extended in turn. | `extension-test/an-unexpanded-slot-does-not-run`, `extension-test/an-attachment-is-expanded-but-not-extended` |
| No tool writes under `.brainyard/loops/ext/`, in any mode, and a shell line naming it is refused. | `permission-test/a-projects-loop-is-written-by-no-tool` |
| What a project attached is in every loop it runs, `--print-tree` and `doctor` name it, and a detach leaves the bundled loop. | `extension-test/what-a-project-attached-is-in-every-loop-it-runs`, `extension-test/a-project-with-nothing-attached-runs-the-bundled-loop` |
| An attachment whose slot changed or went is named by `doctor`; one that is not there stops the loop from loading. | `extension-test/an-attachment-whose-slot-changed-is-named-by-doctor`, `extension-test/an-attachment-that-is-not-there-stops-the-loop-rather-than-run-another` |
| An attachment is staged only when it checks where it would sit, is live only after a person accepts it, and is refused at accept when the loop or its attachments changed since; a revert undoes an attach or a detach. | `loop-proposals-test/an-attachment-is-staged-read-and-accepted-as-a-loop-is` |
| `byj loops attach` stages an attachment only when the loop with it wins. | `loop-eval-test/an-attachment-is-evaluated-attached-and-staged-when-it-wins` |
| A regression since an attach is offered back as a detach. | `loop-watch-test/a-regression-since-an-attachment-is-offered-back-as-a-detach` |
| A slot's id, keys and place change only with `contract/` (`loops/slots.edn`). | `contract-test/the-slots-the-bundled-loops-offer-are-byjs-contract` |
| A slot reads the turn's start: the parent of the turn's `refs/byj/turns` ref. | `session-test/a-slot-reads-where-the-turn-began` |
| Context an attachment found at the turn's start is in every call of the turn. | `agent-test/a-project-adds-context-for-the-question-to-every-call-of-the-turn` |
| A question asked differently is the turn's only on the person's yes, in a root turn and never a slash command's; the trajectory keeps what was asked. | `agent-test/a-question-asked-differently-is-the-turns-only-when-the-person-says-yes` |
| An attachment at the turn's start that fails costs the turn nothing. | `agent-test/an-attachment-at-the-turns-start-that-fails-costs-the-turn-nothing` |
| The answer check is on every path that accepts an answer, before the stamp, and stops refusing at `:max-answer-checks` of its own refusals and on the turn's last iteration, saying so. | `agent-test/the-answer-check-sits-before-every-stamp`, `agent-test/a-projects-answer-check-refuses-on-every-path-that-accepts` |
| What is attached after the tools is heard in the next iteration, and its failure costs the turn nothing. | `agent-test/an-attachment-after-the-tools-is-heard-next-iteration`, `agent-test/an-attachment-after-the-tools-that-fails-costs-the-turn-nothing` |

| A call made inside an attached tree is not put to the `:auto` classifier's every-command catch-all; every other check of the gate holds it. | `permission-test/an-attachments-call-is-not-classified` |

## Known gaps

None. Places for further slots wait for a use ("The first slots"), as does
a slot limited to the root turn: `:react/ext-question-check` runs in a
subagent's turn too, reads `:parent-trail` so an attachment can tell, and
only its proposal is kept to the root turn.
