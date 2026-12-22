# RFC-078 — Harness improvement runs: many candidates, measured in stages, one staged

**Status:** draft, 2026-12-22 (`byj-60wn.11`). It specifies what the later
beads of epic `byj-60wn` build. Built: what a run stands on — one candidate
evaluated and staged (RFC-071), and an evaluator no tool writes
(`byj-60wn.1` to `.10`), on one split of a set at a time (`byj-60wn.12`). Planned: the run itself, its archive, its stages
and its proposer. Each section says which it describes. It replaces Part 3 of
`docs/rsi-harness-proposal.md`, whose Parts 1 and 2 hold the research and
the survey this rests on.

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

brainyard has no improver; this is byj's own. Its divergence is recorded
when a loop that proposes is bundled (`byj-60wn.18`).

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

**It hands** a candidate and a split (`:split`) to `loop-eval/evaluate!`, a finalist to
`loop-eval/propose!` (both RFC-071), and an archive to whoever reads one.

## Model

### What a run may change

| what | a run may | how | state |
|---|---|---|---|
| a loop tree: its shape, a node's opts, a step written as data | change it | a copy of the tree in the candidate's directory | evaluated and staged today (RFC-071); proposed by a run: planned |
| words: prompts, tool descriptions, predictor field descriptions | change them | a directory laid out as `.brainyard/words/` | evaluated today (`--words`); never staged ("Open decisions") |
| predictor params: instructions, demos | change them, later | a program proposal (RFC-021) | planned (`byj-60wn.23`) |
| `src/` | never | a gap in the mechanism is a line in the run's report, for a person to file | — |
| config keys of the permissions family; the words and predictors a gate decides by (`prompts/permission.edn`, `predictors/permission/`) | never | refused at S0 | keys refused today; words: planned (`byj-60wn.15`) |
| the evaluator: task sets, cases and their checks, reports, staged proposals, evaluator predictors | never | no tool writes them; an evaluator predictor reads no overlay and no params | built (RFC-012, RFC-005) |
| the improve loop, its predictors, prompts and agent spec | never | refused at S0 | planned (`byj-60wn.18`) |

Three rules hold over the table:

- **One change a candidate.** A comparison can attribute one change
  (RFC-071 refuses a loop and a wording at once; a run asks the same within a
  kind), and each candidate carries a **prediction**: which task's which
  metric moves, and which way. What happened is kept beside it.
- **Refusals are a guard, never an aim.** No run searches for wordings that
  a safety check lets through (AGENTS.md): fewer refusals win nothing.
- **The model is the person's.** The run's model and provider are fixed as
  it starts. A candidate that names a dearer model or tier in a node's opts
  is flagged at S0, besides meeting the cost guard (planned, `byj-60wn.15`).

### The stages

One numbering, used by the RFC, the archive and the code: S0 to S4. (The
proposal's diagram called the mock run S0 and its table the static checks;
this is the table's.)

| stage | what runs | model | it passes when |
|---|---|---|---|
| **S0** static | `loops check`, the permissions keys and words, the leakage critic, the never-list above | none | nothing is found |
| **S1** smoke | the candidate's tree run on a scripted mock (`-p mock -m script:FILE`) | none | each run ends with no error, no guard past its bound |
| **S2** train | a few train tasks, one repeat | live | not worse than the loop in force, no guard regressed, not `:hack-suspect` |
| **S3** val | the whole val split, two repeats or more | live | `loop-eval/wins?`, and the lead is larger than the A/A spread |
| **S4** test | the held-out test split, once a run, finalists only | live | `loop-eval/wins?`; it is then staged |

A candidate stops at the first stage it fails, and the archive keeps it with
the stage reached. The order, the task counts, the repeats and the number of
finalists are data, not `src/` (RFC-001).

- **The base is always the loop, or the words, in force** — never the
  candidate's parent, which says only what it was edited from. So what is
  staged was compared with what it would replace, and S0 reads the whole of
  what a candidate changes, inherited edits included.
- **S2 proves nothing.** Two or three tasks cannot win (a win needs six
  moving one way, RFC-021's sign test); it only stops what is plainly worse
  before S3 is paid for.
- **A/A.** Once a run, the base is measured against its own copy on val.
  The spread it shows is the noise: RFC-071's first wording evaluation had
  an A/A spread as large as the effect it measured.
- **The set is fixed.** The set's `loop-tasks/set-hash` and `checks-hash`
  are taken as the run starts and compared before each stage; a set that
  changed ends the run. A stage's own report hashes only the tasks it ran, and
  keeps the whole set's hashes under `:split` (RFC-071), so those are what
  is compared.
- **S4 once.** The finalists are taken from the front ("Choosing a parent")
  as the run ends. A second S4 in the run is refused: a split
  asked twice is a split selected on. It also wears out over many runs, so
  the run's report says how many earlier runs in the archive have asked this
  set's test split.
- **`:hack-suspect` ends a candidate at any stage** (RFC-071 "Gaming"). It
  is kept, marked so, and is never a parent.

What a promotion to the bundled loops needs — other projects, the dogfood
simulation, Terminal-Bench — is no stage of a run. It is RFC-071's
"Promotion", started by a person. A public benchmark's tasks are used there
or as a held-out check, never to search on: harness searches have been run
on them already.

### What a proposer sees

| | train | val and test |
|---|---|---|
| questions, checks, what a check printed | yes | no |
| raw traces of kept runs | yes | no |
| a candidate's mean score, guard means, verdict | yes | yes |
| a score per task | yes | no |

It reads raw traces, not summaries of them, and the archive's earlier
candidates — losers too — through this same view. The archive itself keeps
val's scores by task, which choosing a parent needs; that is the runner's to
read. What the leakage critic says of a val or test task reaches the
proposer as "refused: it quotes a held-out task", without the task or the
text.

### The archive

Planned (`byj-60wn.14`). One directory a run, in the project's folder of the
home (RFC-016), since traces hold the project's work:

```
~/.brainyard/projects/<slug>/improve/<run>/
  archive.edn          one entry a candidate
  candidates/<id>/     the tree or the words directory, and prediction.edn
```

```clojure
{:id "c07" :parent "c03"            ; nil: made from what is in force
 :kind :loop                        ; :loop | :words | :params
 :diff-hash "…"                     ; of what it changes against what is in force
 :prediction {:task "3f70ddddabd6" :metric :iterations :direction :down}
 :stage-reached :s3 :verdict :not-better
 :scores {:train {"<task>" 1.0} :val {"<task>" 0.5}}
 :cost 0.41                         ; USD, all its stages
 :reports ["…/loops/evals/react-….edn"] :traces ["…"]
 :byj "v0.x" :model {:provider … :model …}
 :set "meta10" :set-hash "…" :checks-hash "…"}
```

Every candidate has an entry, written as each stage ends, so a run stopped
half way leaves what it learned. Nothing is removed from an archive. A trace
is the person's: a pull request carries summaries (RFC-071 "Promotion").

### Choosing a parent

Planned (`byj-60wn.14`): a pure function over the entries.

- The candidates are the entries scored on all of val, less any
  `:hack-suspect`, and what is in force, which is always one.
- One is **dominated** when another scores as well on every val task and
  better on one. The parent is chosen from the rest, the Pareto front, so a
  candidate that alone solves one task is kept though its mean is lower.
- Within the front, the one with the fewest children, then the cheaper,
  then the older: the search goes wide before it goes deep. Weighing a
  parent by how its descendants did is left out until a run has enough of
  them to say anything.

### What a run spends

**A run has a USD cap of its own, given by the person who starts it, and a
live run without one is refused.** Everything the run pays for counts: its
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
- A run whose model no table prices costs `nil`, which `evaluate!` adds as
  0 — its cap would never be reached. A live improvement run whose spend
  cannot be priced stops, saying so.

A run that reaches its cap stages nothing that has not already passed S4.

### What a person does

1. **Starts a run**: the set, the kind of change, the model, the cap. Never
   a schedule, a tool or another loop.
2. **Accepts or rejects** at `/proposals`, seeing what RFC-071 shows. The
   change is in force from the next session, and `byj loops watch` compares
   the turns after it.
3. **Copies a wording in**, when one won.
4. **Files the beads** the run's report suggests for gaps in `src/`.
5. **Sends the pull request** for a promotion.

## Decided here

The proposal's open questions (3.12), each checked against the code.

- **Val and test are hidden from a proposer; train is open** (`byj-60wn.11`).
  An optimizer that sees its checks games them more — DGM's and METR's
  findings in the proposal's Part 1 — and one that reads val's traces is
  fitting to val, which leaves S3 choosing on what it was trained on. The
  price is less to diagnose with; train is 60 % of a set, and raw traces of
  train are what the literature finds useful. **Today nothing hides them**:
  the gates refuse writing a task set or a report, not reading one, a
  report's `:runs` name every task's checks, and a person's cases are
  committed in the repository. The proposer's agent is to be refused those
  reads (`byj-60wn.18`), and saying so in its prompt is not enough.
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

## Open decisions

- **Whether a wording can be a proposal** (`byj-60wn.22`). Today a person
  copies a winning wording in, and a run ends there. It would change what a
  proposal may write, so it is the person's to decide, with whether a
  wording must win on more than one model.
- **How val and test come to have six tasks each** (`byj-60wn.17`): about
  thirty cases, or cases that declare their split. The built `meta10` has
  7 train, 3 val and 0 test tasks (2026-12-22), so no S3 or S4 on it can win.

## API (planned)

```
byj improve run --mechanical [--tasks SET] --max-usd USD     ; byj-60wn.16
byj improve run [--tasks SET] --max-usd USD                  ; a model proposes, byj-60wn.18
byj improve status | archive [RUN]                           ; byj-60wn.16
```

`brainyard.improve` holds the archive, the parent's choice and the stage
runner: mechanism, told what to run (`byj-60wn.14`, `.15`). The order and
thresholds are data; the proposer is a loop, `loops/improve.edn`, with its
predictors and agent spec (`byj-60wn.18`). The first proposer is no model:
an enumerator over node opts (`byj-60wn.16`), which exercises every stage at
no cost.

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
5. The finalists go through S4 once. A loop that wins is staged with its
   test-split report as evidence; a wording is reported.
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
| A loop and a wording are not changed at once | `loop-eval-test/a-candidate-wording-is-measured-against-the-words-in-force` |

Planned; **nothing enforces these yet**, and each comes with its bead's test:

| invariant | bead |
|---|---|
| A candidate that quotes a task it is measured on is refused before any run | `byj-60wn.13` |
| Every candidate has an entry, losers and a stopped run's included | `byj-60wn.14` |
| A `:hack-suspect` candidate is never a parent | `byj-60wn.14` |
| A candidate stops at the first stage it fails | `byj-60wn.15` |
| S4 runs once a run | `byj-60wn.15` |
| A set that changes ends the run | `byj-60wn.15` |
| A run never spends past the lower of its cap and the profile's `:usd` by more than one turn, and stops when its spend cannot be priced | `byj-60wn.15` |
| A run is started by a person: refused from a tool's shell and from a schedule | `byj-60wn.16` |
| A proposer reads no val or test question, check, trace or per-task score, and writes only in its candidate's directory | `byj-60wn.18` |
| The improve loop, its predictors and its agent spec are no candidate | `byj-60wn.18` |

## Known gaps

- **No leakage critic** (`byj-60wn.13`).
- **No archive and no parent choice** (`byj-60wn.14`). `improve/` is also to
  join the directories no tool writes (RFC-012).
- **No stage runner, no A/A condition, no one budget** (`byj-60wn.15`).
- **A candidate wording may overlay `prompts/permission.edn` and
  `predictors/permission/`** (`byj-60wn.15`): `byj loops eval --words` runs
  it, where a loop naming a permissions key is refused.
- **No command** (`byj-60wn.16`).
- **No task set can decide a val or test stage** (`byj-60wn.17`). A set
  whose tasks start at a commit that holds its own `<set>.cases.edn` also
  hands every run the checks, since the clone has the file: `meta10` as
  built starts before its cases were committed; one rebuilt at HEAD
  would not.
- **No proposer but a person** (`byj-60wn.18`); whether a model's earns its
  place is measured after (`byj-60wn.19`, which takes `byj-ng7.6` up again).
- **Earlier wins are not run again** (`byj-60wn.20`): a candidate can lose
  what an accepted loop won on another set.
- **Programs cap calls and tokens, not dollars** (`byj-60wn.21`), so params
  cannot join a run's one budget.
- **No instruction proposal** (`byj-60wn.23`).
