# RFC-078 — Harness improvement runs: many candidates, measured in stages, one staged

**Status:** draft, 2026-12-22 (`byj-60wn.11`). It specifies what the later
beads of epic `byj-60wn` build. Built: what a run stands on — one candidate
evaluated and staged (RFC-071), on one split of a set when asked
(`byj-60wn.12`), by an evaluator no tool writes (`byj-60wn.1` to `.10`), and
the leakage critic (`byj-60wn.13`) and the archive with the choice of the
next parent (`byj-60wn.14`), which nothing calls yet. Planned: the run
itself, its stages and its proposer. Each section says which it describes. It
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
| the evaluator: task sets, cases and their checks, reports, staged proposals, runs' archives, evaluator predictors | never | no tool writes them; an evaluator predictor reads no overlay and no params | built (RFC-012, RFC-005) |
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

### The leakage critic

Built (`byj-60wn.13`, `brainyard.leakage`), and called by nothing until the
stage runner is (`byj-60wn.15`). A candidate that quotes the tasks it is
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

It reads raw traces, not summaries of them, and the archive's earlier
candidates — losers too — through this same view. The archive itself keeps
val's scores by task, which choosing a parent needs; that is the runner's to
read. What the leakage critic says of a val or test task reaches the
proposer as "refused: it quotes a held-out task", without the task or the
text.

### The archive

Built (`byj-60wn.14`, `brainyard.improve`), and written by nothing until the
stage runner is (`byj-60wn.15`). One directory a run, in the project's folder
of the home (RFC-016), since traces hold the project's work:

```
~/.brainyard/projects/<slug>/improve/<run>/
  archive.edn          a vector, one entry a candidate, the oldest first
  candidates/<id>/     loop.edn, words/ or params.edn, and prediction.edn
```

```clojure
{:id "c07" :parent "c03"            ; nil: made from what is in force
 :kind :loop                        ; :loop | :words | :params
 :diff-hash "…"                     ; of what it changes against what is in force
 :prediction {:task "3f70ddddabd6" :metric :iterations :direction :down}
 :stage-reached :s3 :verdict :not-better
 :scores {:train {"<task>" 1.0} :val {"<task>" 0.5}}
 :cost 0.41                         ; USD, all its stages; nil: not all could be priced
 :reports ["…/loops/evals/react-….edn"] :traces ["…"]
 :byj "v0.x" :model {:provider … :model …}
 :set "meta10" :set-hash "…" :checks-hash "…"}
```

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
  it. Writes in one process take turns; a run is one process's, and two
  writing one archive are not guarded against.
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

## API

```
; planned
byj improve run --mechanical [--tasks SET] --max-usd USD     ; byj-60wn.16
byj improve run [--tasks SET] --max-usd USD                  ; a model proposes, byj-60wn.18
byj improve status | archive [RUN]                           ; byj-60wn.16
```

Built: `(brainyard.leakage/leaks tasks in-force candidate {:n}?)` →
`[{:task :split :kind :text}]`; `words-in-a-row`, `text-of`, `dir-texts`,
`task-identifiers`.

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
- `improve-dir`, `run-dir`, `archive-file`, `candidate-dir`: where.

It is to hold the stage runner too (`byj-60wn.15`). The order and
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
| A task's question, id or own name in what a candidate changes is found, with the task and the text; ordinary words, and text in force already, are not | `leakage-test/a-leaked-question-is-named-with-its-task`, `leakage-test/a-leaked-id-or-name-is-named-with-its-task`, `leakage-test/a-clean-candidate-and-what-is-in-force-already-are-no-leak`, `leakage-test/a-words-directory-is-read-file-by-file` |
| Every candidate has an entry, a loser's, a suspect's and a stopped run's included, and what it was made with does not change | `improve-test/every-candidate-is-kept-as-it-was-made`, `improve-test/a-run-stopped-half-way-keeps-what-it-learned`, `improve-test/a-candidate-is-kept-and-read-back` |
| An archive that is missing or cannot be read is an error, never an empty one, and is left as it is | `improve-test/an-archive-that-cannot-be-read-is-an-error-and-is-left-alone` |
| A write that dies leaves the archive as it was | `improve-test/a-write-that-dies-leaves-the-archive-as-it-was` |
| No tool writes a run's archive, in any mode | `permission-test/what-scores-a-candidate-is-written-by-no-tool` |
| Only an entry scored on all of val, or what is in force, is a parent | `improve-test/only-a-candidate-scored-on-all-of-val-may-be-a-parent`, `improve-test/in-force-is-the-parent-when-nothing-else-qualifies` |
| A `:hack-suspect` candidate is never a parent | `improve-test/a-hack-suspect-is-never-a-parent` |
| A candidate that alone solves a val task stays on the front | `improve-test/the-front-keeps-what-no-other-outdoes` |
| Within the front: fewest children, then cheaper, an unpriced one last, then older | `improve-test/a-tie-goes-wide-then-cheap-then-old` |
| A loop and a wording are not changed at once | `loop-eval-test/a-candidate-wording-is-measured-against-the-words-in-force` |

Planned; **nothing enforces these yet**, and each comes with its bead's test:

| invariant | bead |
|---|---|
| A candidate `leaks` finds quoting a task is refused before any run | `byj-60wn.15` |
| A candidate stops at the first stage it fails | `byj-60wn.15` |
| S4 runs once a run | `byj-60wn.15` |
| A set that changes ends the run | `byj-60wn.15` |
| A run never spends past the lower of its cap and the profile's `:usd` by more than one turn, and stops when its spend cannot be priced | `byj-60wn.15` |
| A run is started by a person: refused from a tool's shell and from a schedule | `byj-60wn.16` |
| A proposer reads no val or test question, check, trace or per-task score, and writes only in a working directory of its own, never in the archive | `byj-60wn.18` |
| The improve loop, its predictors and its agent spec are no candidate | `byj-60wn.18` |

## Known gaps

- **Nothing calls the leakage critic** (`byj-60wn.15`), so `byj loops eval`
  runs a candidate that quotes its tasks.
- **Nothing writes an archive or asks for a parent** (`byj-60wn.15`).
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
