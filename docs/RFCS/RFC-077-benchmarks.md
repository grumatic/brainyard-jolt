# RFC-077 — Benchmarks

**Status:** partial (`byj-ahz`). Decided (`byj-ahz.1`, 2026-11-29): the
harness is `dev/bench`, on Harbor, reaching byj only by `byj acp`; it runs
here or by hand in GitHub Actions (`bench.yml`). Its pipeline was run end to
end on the mock provider. Not yet: a turn's usage and cost in ACP's own
fields (`byj-ahz.2`), and benchmark tasks as loop-proposal cases
(`byj-ahz.4`). byj's own; brainyard measures its agent in Share's
`eval bench` instead (Share's RFC-034), which this does not use.

## Purpose

byj's distinct claim is that its loop is data and gets better by
measurement (RFC-021, RFC-071). No number showed it: byj had no result on a
public coding benchmark. This RFC says how one is made — which harness,
which tasks, what byj promises it, where it runs and what a run may cost —
so that byj can be scored, compared with another agent on the same model,
and, later, a proposed loop scored on the same tasks.

## Scope

**This layer decides** where the benchmark harness lives, which runner
grades the work, which tasks a run takes, what byj promises the runner, and
how a run with a live model is started and paid for.

**It must not know** what byj does in a turn. The harness sees a process
that speaks ACP; byj sees a session with a working directory and a prompt,
as an editor's would be. Nothing in `src/` or `resources/` knows it is
being scored.

**It hands** each task's instruction to `byj acp` as one `session/prompt`,
in the task's own container; the grading to the task's own tests, run by
Harbor after byj's turn; the results to a job directory and, in Actions,
to the run's summary and an artifact.

## Decision

**The harness is `dev/bench` in this repository** — the person's choice
(2026-11-29), over a repository of its own, which the epic first proposed.
It is a developer's tool, as `dev/acp-interop.sh` is: nothing builds it
into byj or loads it, and it reaches byj as any program built on byj does,
through a protocol (RFC-070) — here `byj acp` (RFC-053). AGENTS.md's
"evaluations live outside this repository" is about programs that score
byj's runs for someone; this one measures byj for its own development.

**The runner is Harbor** (`harbor==0.27.0`, harborframework), with byj as
a subclass of its generic ACP agent (`dev/bench/byj_agent.py`).
- Harbor is Terminal-Bench 2's official harness: its scores are the
  leaderboard's kind of score. Its registry also holds SWE-bench Verified
  (`swe-bench/swe-bench-verified`, 500 tasks), so both benchmarks run one
  way.
- Each task runs in a container built from its own image, byj installed
  into it, and is graded by the task's own tests after byj's turn, which
  never sees them.
- byj is reached by ACP and nothing else: no wrapper parses its terminal
  output, and what an editor relies on is what the harness relies on.

**Rejected:**
- *Share's runner* (`byj-share eval bench`, Share's RFC-034). It imported
  Terminal-Bench 2.1 from Harbor's format into its own task EDN and runs
  each task in its container; it is a separate, private program. Its work
  is used here for which tasks are valid (below), not as the runner. It
  has not imported SWE-bench (`byj-gly.288.37` there).
- *A runner of byj's own in jolt*: SWE-bench's grading would be written
  again, and its scores would not be Harbor's.
- *A repository of its own*: the person's choice above.

## Which tasks

`dev/bench/subsets/` holds lists of task names, one a line:

| list | tasks | what |
|---|---|---|
| `tb-starter` | 5 | Terminal-Bench 2.1: `fix-git`, `cobol-modernization`, `overfull-hbox`, `prove-plus-comm` (Share's four valid tasks rated easy) and `regex-log` |
| `tb-valid` | 72 | Terminal-Bench 2.1's tasks Share found valid in their containers on 2026-11-09: the reference solution passes, an empty run fails. The other 17 fail their own solution there, and a task its solution cannot pass is never counted against an agent |
| `swe-starter` | 5 | SWE-bench Verified: the first `<15 min fix` of five repositories, in the dataset's order (django, requests, flask, pytest, sympy) |

`all` takes the dataset whole. Which version of each task ran is in the
job's `lock.json`, by digest.

## What byj promises the harness

- `byj acp -p PROVIDER [-m MODEL] --permission-mode auto-approve` speaks
  ACP on stdio: `initialize`, `session/new` with the task's working
  directory, one `session/prompt` that returns when the turn ends, with a
  `stopReason` (RFC-053: `acp-test/initialize-says-what-it-is`,
  `acp-test/a-prompt-streams-its-turn-and-ends`, and `dev/acp-interop.sh`
  with the official client).
- Its Linux x86_64 build runs on a glibc image that has ncurses, libcrypto
  and git, which the adapter installs (`BYJ_LIBS`): without the first two
  it stops at start ("required native library not found").
- **Not yet:** the turn's tokens and cost in ACP's own fields —
  `PromptResponse.usage` and a `usage_update` with `cost` — which is where
  Harbor reads them. byj sends them only under `_meta.brainyard`, to a
  client that asked for its extensions, so a Harbor job records neither
  (`byj-ahz.2`).
- **Not yet:** a session's model chosen over ACP (`session/set_model`,
  `byj-79m`). The adapter gives byj its model at launch (`-m`) and keeps
  Harbor's runner from asking for it.

## Where it runs

- **Here:** `dev/bench.sh BENCH SUBSET` with Docker and Harbor. The tasks'
  images are linux/amd64, emulated on Apple silicon.
- **In GitHub Actions, by hand:** `bench.yml`, `workflow_dispatch` only,
  one run at a time (its `concurrency` group). It builds byj from the
  chosen ref, or takes a release, runs `dev/bench.sh` on an x86_64 runner
  where the images run natively, writes the table to the run's summary and
  uploads the job (30 days). The provider's key is the `bench`
  environment's secret, given only to the step that runs Harbor.
- The adapter reads the key from the environment as each command runs and
  passes it to that command by name; it is never an agent kwarg, so never
  in the job's `config.json`, which the workflow uploads.
- byj runs in the task's container, so a run leaves nothing in the
  person's `~/.brainyard` (what `byj-ahz.3` asked of a batch of runs).
- Terminal-Bench's and SWE-bench's tasks carry canary strings and must
  stay out of training data: a job is uploaded as an artifact of a run,
  never committed.

## Budget

A run with a live model is started by a person. In order:
1. `model: mock` on the starter lists — no model is spent; checks the
   pipeline (Measurements).
2. The two starter lists, one attempt each, on one model
   (`anthropic/claude-sonnet-5-5` by default).
3. Larger lists, and attempts for spread, once a starter run has measured
   what a task costs and the person has set a budget.

The estimate for step 2, from `prices.edn` (Sonnet 5.5: $2 in, $10 out,
$0.10 cache read per million) and an assumed turn of 30–60 calls with
context growing to ~40k tokens (~1–2M input, ~30k output a task): about
$0.8 a task if the prompt cache holds (RFC-015), about $4 if it does not —
**$8–40 for the ten tasks**. It is an estimate: until `byj-ahz.2` a Harbor
job records no cost, and the provider's console is what says what was spent.

## Measurements

The spike is `dev/bench.sh` itself on the mock provider, which answers
without calling a model; run on an Apple silicon Mac (Docker Desktop, the
images emulated), byj `v0.3.22` from its release:

- First run: Harbor's runner failed before byj started — it installs
  `agent-client-protocol` unpinned, and 1.0.0 removed the `text_block` its
  runner imports. The adapter holds it to `>=0.12,<1`.
- Second run: byj started, answered `initialize` and `session/new`, and
  Harbor's runner then stopped: it asks for the requested model over ACP,
  and byj advertises no model selection. The adapter keeps that request
  from the runner.
- Third run, `tb-starter` one trial at a time, 28 min: on four tasks byj
  answered the prompt and its turn ended `end_turn` in 4–6 s, and the
  task's tests ran and gave 0, as they must for an answer that does
  nothing. A trial took 3–7 minutes, nearly all of it the container and
  the agent's setup under emulation. The fifth, `prove-plus-comm`, ran out
  Harbor's 360 s for the agent's setup while another job ran beside it,
  and was not counted; alone, with byj uploaded from a local build
  (`byj_bin`) and its libraries installed, it ran and was graded. On an
  arm64 host `dev/bench.sh` gives setup three times as long.
- No cost or token count reached the job (`byj-ahz.2`).
- On `debian:11-slim` byj stopped at start without ncurses, and on
  `ubuntu:20.04` without libcrypto; with `libncursesw6` and `libssl3` (or
  `libssl1.1`) installed it ran on both, on `ubuntu:22.04` and on
  `python:3.11-slim-bookworm`.

## API

```bash
dev/bench.sh tb tb-starter                    # Terminal-Bench 2.1, the starter list
dev/bench.sh swe starter                      # SWE-bench Verified (<bench>-<list>)
MODEL=mock dev/bench.sh tb tb-starter         # the pipeline, no model spent
BYJ_BIN=target/byj dev/bench.sh tb tb-valid   # a Linux build of this tree
python3 dev/bench/summary.py target/bench/<job>          # the table
python3 dev/bench/summary.py target/bench/<job> --json   # as data
```

`MODEL` (default `anthropic/claude-sonnet-5-5`), `BYJ_BIN` or
`BYJ_RELEASE` (default the latest release), `ATTEMPTS` (1),
`CONCURRENCY` (2), `OUT` (`target/bench`), `JOB`. Options after the list
go to `harbor run`.

The adapter, as Harbor takes it: `-a byj_agent:ByjAgent -m
<provider>/<model>` with `dev/bench` on `PYTHONPATH`, and `--ak
byj_bin=PATH` or `--ak release=TAG`; `--ak permission=MODE` and `--ak
byj_args=…` are byj's.

## Invariants

| Invariant | Enforced by |
|---|---|
| The harness reaches byj only by `byj acp`; nothing in `src/` or `resources/` knows of it. | nothing enforces it |
| A provider's key is never an agent kwarg, so never in a job's `config.json`. | nothing enforces it (`byj_agent.py` reads it per command) |
| A trial that failed before byj ran is not counted for or against byj. | nothing enforces it (`summary.py`'s `INFRA`) |
| A live run is started by a person, one at a time. | `bench.yml`: `workflow_dispatch` only, its `concurrency` group |
| A task whose reference solution fails is not in `tb-valid`. | Share's check of 2026-11-09; nothing here checks it again (`byj-ahz.5`) |

## Known gaps

- A turn's tokens and cost are not in ACP's own fields, so a Harbor job
  records neither — `byj-ahz.2`.
- Benchmark tasks are not loop-proposal cases, so a candidate loop cannot
  yet be scored on them — `byj-ahz.4`.
- The task lists' validity is not checked under Harbor here (its `oracle`
  and `nop` agents), and SWE-bench Verified's not at all — `byj-ahz.5`.
- No run compares byj with another agent on the same model and tasks
  (Harbor's `claude-code` agent) — `byj-ahz.6`.
- byj's model is fixed at launch, not chosen over ACP — `byj-79m`.
- The `agent-client-protocol<1` pin works around Harbor 0.27.0's runner;
  it goes when Harbor's runner imports what 1.x has — `byj-ahz.7`.
