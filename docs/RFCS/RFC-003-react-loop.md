# RFC-003 — The ReAct loop

**Status:** partial.

## Purpose

Specifies one agent turn: brainyard's `react-agent`, which is the CoAct loop
(`components/agent/.../common/coact_agent.clj`, `coact-loop-subtree`) with the
code channel off. The shape is `resources/brainyard/loops/react.edn`; the steps
are the `:react/*` fns in `brainyard.agent/registry`.

## Scope

**This layer decides** how one question becomes one answer: when to call the
model, how to route what it returns, when to stop.

**It must not know** how the model is called (RFC-006), what the prompt says
(RFC-005), or that it may be nested in a session (RFC-004).

**It hands** `{:answer :terminated-by :goal-achieved :next-user-prompt
:iterations :trajectory :usage}` to its caller (`agent/turn-result`); `ask`
adds `:result`, the tree's status, and for a turn whose tree failed
`:failure {:node :message}`, the last of the turn's own steps that failed
(byj-payl.5). `byj ask --json` prints it as `failure`, and the plain output
says it on stderr; it adds `permission-mode`, the mode in force (RFC-012,
byj-oryr).

## Model

```
init → hook ask/pre → ‹ext-question-check› → fold-ext-question → budget
     → [repeat max-iterations until terminated?
          inc-iter → rebudget (every nth) → hook iteration/pre
          [think-act | repair]                  ← llm-guard
          recover-native-tool-calls
          strip-unbound-tools
          resolve-channel-conflicts
          [answer-non-blank? → answer gate      ← router, path A
             → ‹ext-answer-check› → stamp-answer
           | has-tool-calls? → tool-dispatch    ← path C (path B, code, is off)
             → ‹ext-after-tools› → fold-ext-notices
           | repair]                            ← path D, no action
          accumulate → hook iteration/post
       | loop-fallback]                         ← loop-guard
→ ensure-answer → hook ask/post
```

**One LLM call per iteration, DSPy-style.** Each call is the predictor the
think-act node names (`react/think-act`, RFC-005): a system message and a user
message, and a JSON reply `{reasoning, tool-calls, answer, goal-achieved,
next-user-prompt}`, with `suggested-command` where the session gives the
turn its command list (RFC-004 "Command suggestions"). Native tool-use APIs are not used, as in brainyard.

**The signature is tool-only.** brainyard's CoAct path B, the code channel,
is not ported, by decision (divergence `tool-only-signature`): one-off
composition goes over the tool channel, with `tool$run`. Two of the inputs of
brainyard's ThinkActCode are not sent. `context-briefing` belonged to the code
channel. `recalled-memory` pushed the contents of recalled memories; here they
are pulled, with `memory$read` and `memory$recall` (RFC-020), and what a turn
is pushed is only the key and first line of the few memories its question
shares rare words with, or a small store's keys alone when none, when `:memory-hint?` is on, as it is by default
(RFC-042, divergence `memory-is-never-injected`).

**History is printed data.** The `iterations` input is `(pr-str iterations)` —
the last `:max-history-iterations` records, after a summary of the ones
before them when there are any (RFC-014 "The record window"), each
`{:iteration :thought :channel "tool"|"none" :tool-results [{:tool-name
:tool-args :tool-result}] :notices?}`. Answer and failed-call iterations go to
`:trajectory-iterations` only.

### The thought (`byj-gly.280.2`, 2026-09-30)

A reply's `reasoning` is the iteration's `:thought`, and it has two readers:
- the model, which is shown it again in the next iteration's history;
- the person watching the turn, who sees it streamed.

brainyard's description is written for the model alone. It asks for "brief
reasoning leading to the answer … state the decision and why".

In 387 thoughts from 71 real sessions, 47% of tool-channel thoughts restated
what the reader already had. They opened "The user wants…", "No history
yet…" or "The previous iteration…". Answer-channel thoughts restated 52% of
the time, mostly with "the result is already in, so I can answer".

ReAct's own thoughts (Yao et al. 2022) track progress, pull the fact out of an
observation and handle an exception: what, how, why. So `react/think-act`
names its own description (`:reasoning {:desc {:resource
"brainyard/prompts/think-act-thought.md"}}`, RFC-005). It asks for what the
last result told the model that is new, what it does next and why, without
restating the question or earlier iterations.

Measured with `brainyard.dev.tool-reuse-eval` (`THOUGHT` names each arm's
wording as a params record, so neither depends on which one ships). Scored
by `dev/brainyard/dev/thought_spike.clj`, whose restating patterns and echo
tests are listed in its docstring. Two runs of four pairs, two turns each,
per cell:

| model | wording | turns correct | tool: restates | tool: words | answer: restates | answer: words |
|---|---|---:|---:|---:|---:|---:|
| haiku | brainyard's | 8/8 | 57% | 44 | 88% | 42 |
| haiku | first draft | 8/8 | 26% | 29 | 88% | 31 |
| haiku | **shipped** | 7/8 | **0%** | 30 | 81% | 30 |
| sonnet | brainyard's | 8/8 | 0% | 25 | 56% | 22 |
| sonnet | first draft | 8/8 | 5% | 22 | 63% | 20 |
| sonnet | **shipped** | 8/8 | 5% | 23 | 56% | 22 |

- **The tool channel moves.** haiku's thoughts stopped restating and now say
  what happened and what follows, e.g. "The previous call failed because it
  used `path` instead of `dir`… Calling it again with the correct parameter
  name." sonnet's were already that.
- **The answer channel does not.** Neither telling the model "do not announce
  that you are answering" (the first draft) nor "this is not shown; write only
  what the answer leaves out, or the single word 'answering'" (shipped)
  changed it. The thought before an answer is where the model decides to stop,
  and it justifies that decision whatever it is asked. So the transcript
  hides an answering thought unless it adds to the answer (RFC-028,
  `byj-gly.280.3`).
- **The one wrong turn** (haiku, shipped wording) reported the 0 its own
  `tool$run` body returned. Its thought read as brainyard's would, "…returning
  a result of 0. No further tool calls are needed", so the error was the
  body's, not the thought's.
- The first draft differed only in its end, which read: "…earlier
  iterations, and do not announce that you are answering. When answering, say
  only what the answer itself does not, such as what you could not verify or
  what you assumed; if there is nothing, a few words." Every rate here is a
  small sample.

### st-memory

Same key names as brainyard's `st-memory` where the concept exists:
`:question :history-context :user-context :turn-number` (in),
`:iterations :trajectory-iterations :iteration-count :answer :terminated
:terminated-by :tool-calls :goal-achieved :next-user-prompt :last-reasoning
:last-channel :last-tool-results :last-error :consecutive-llm-failures
:no-action-streak :pending-notices :repaired-iter :usage`, plus
`:attempted-tool-calls` (the port's; below) and `:usage-calls` — one record per
predictor call (predictor, model, tokens, cache split, elapsed, cost, and the
prompt's zones with what each cost), which `end-turn` folds into the session so
`/usage` can table what its totals are made of (RFC-004). Windowed at
`agent/max-usage-calls`: a session must not grow a record per call forever.

### Native tool calls

A model behind claude-code may call a listed tool natively, be told it does not
exist, and answer so (provenance P-12, RFC-006). `recover-native-tool-calls`
runs after think-act: when the reply has no `tool-calls`, the attempts that name
bound tools become the tool calls, the answer and `goal-achieved` are cleared,
and a `TOOL CHANNEL` notice tells the model how tools are called
(`:agent.tools/recovered`). The iteration's reasoning, written while the model
believed the refusal ("the bash tool is not bound"), becomes
`recovered-thought`, in the iteration's record and in the event, so a front
end replaces the thought it showed above a call that then ran (byj-gly.339). A reply that lists tool calls itself recovered on
its own and keeps them. Told a tool is missing, the model goes looking for it
in the same call — `list-tools`, `get-tool-info`, `search` after a refused
`agent$init` — and those are refused too; they answer nothing it needs once
the tool is called, so a batch that calls any other tool leaves out the
node's `:lookups` (those three in `loops/react.edn`), said in the event's
`:dropped`, and a batch of lookups alone is kept. An attempt whose arguments
came wrapped as one JSON string under `args` is unwrapped, alone or beside
a `name` that is the tool's own (the whole call wrapped, byj-gly.395), unless
the tool takes an `args` input (`unwrapped-args`, byj-gly.352). Not in brainyard
(divergence `native-tool-calls-recovered`).

### Native tool_use on the direct providers: not adopted (`byj-2m9.1`, 2026-11-29)

**Decision: tool calls stay in the reply's `tool-calls` field** on every
provider; the Anthropic API and Bedrock's Anthropic models are not asked for
`tool_use`. The case for native calls was that a reply the parser cannot use,
and the FORMAT ERROR turn it costs, would go away, and that a model shown each
tool's schema need not ask `get-tool-info`. Measured, neither holds, and native
calls cost more.

`dev/brainyard/dev/native_tools_eval.clj` reproduces it: ten tasks on one small
fixture project — five questions, five changes, each graded by a script — on
Bedrock's Claude Haiku 4.5 through `invoke-model`, the prompt cached alike, six
tools and the discovery tools, `:permission-mode :auto-approve`. The `native`
arm is a provider format of the spike's own: byj's messages word for word, an
overlay saying tools are called with tool use, the tools as Anthropic `tools`
with their input schemas, and the `tool_use` blocks turned back into the field,
so the loop and the grading are the same code.

| 3 runs × 10 tasks | field | native |
|---|---|---|
| solved | 27/30 | 29/30 |
| LLM calls | 106 | 134 (+26%) |
| input tokens | 758,444 | 1,238,302 (+63%) |
| output tokens | 29,282 | 24,475 |
| cost | $0.553 | $0.724 (+31%) |
| cost per task solved | $0.0205 | $0.0250 |
| FORMAT ERROR turns | 0 | 1 |
| `get-tool-info` calls | 0 | 0 |
| wall time | 365 s | 425 s |

- **Format errors were not the problem.** None in 106 field calls; none in
  991 logged claude-code replies, whose shape StructuredOutput enforces. The
  native arm had one.
- **The schemas bought nothing.** Neither arm asked `get-tool-info` once;
  sent with every call, the schemas and the native arm's extra iterations
  (edits re-read and re-checked: 5–7 iterations where the field took 3–4) are
  the 63% more input.
- **The field's three misses are one failure, and it is not a format error.**
  On one task the first reply wrote a dozen calls in Claude's own
  `<function_calls>` markup inside prose, imagined their results and ended in a
  JSON object answering "I could not find it" — 5 runs in 5, 2 of 71 calls in a
  second field run. `parse-json-response` takes the last balanced object, so
  nothing ran and nothing was repaired. That is fixed on the field's own
  protocol — such a reply is now unusable ("Repair", `byj-42r3`), or the shape is enforced
  by a forced reply tool as `claude -p` enforces it (`byj-tvpt`; Converse's is
  `byj-gly.373`) — not by a second protocol. The native arm's miss described
  a fix without writing it.
- **Native calls would not carry byj's tools.** Anthropic's names are
  `^[a-zA-Z0-9_-]{1,64}$`, so no family tool (`todo$create`, an MCP server's
  `mcp$…`) can be one, and an argument name with `?` (`update-file`'s `all?`)
  is refused — measured, a ValidationException; the spike renames it.
- Parallel tool calls, `byj-2m9.3`'s premise, need no native calls: a field
  reply already lists a batch, which `:parallel-tools?` runs concurrently
  (divergence `parallel-tools-off`).

**Nor is the reply's shape forced with a tool** (`byj-tvpt`, 2026-11-29). The
same spike's `forced` arm sends the reply's JSON Schema as one tool,
`tool_choice` forcing it — the API enforcing the shape, as StructuredOutput
does for `claude -p` — the prompt word for word. Against the field with the
prose-markup repair above (`byj-42r3`), 3 runs × 10 tasks each:

| | field | forced |
|---|---|---|
| solved | 29/30 | 29/30 |
| LLM calls | 118 | 116 |
| input tokens | 847,740 | 938,625 (+11%) |
| cost | $0.556 | $0.628 (+13%) |
| FORMAT ERROR turns | 2 (both prose markup, repaired) | 0 |

Forcing ends the format errors, and they were already cheap: the two the
field had cost one extra call each and both turns were solved. The schema sent
as a tool is the prompt's Response format a second time, ~900 tokens a call.
Each arm's miss was an answer that left out the value asked for. Worth
measuring again where a model breaks the format more often — gpt-oss on
Converse, `byj-gly.373`.

### Termination

| `:terminated-by` | when |
|---|---|
| `:answer-channel` | a non-blank answer (quote-only strings count as blank) |
| `:llm-error` | the repair node's `:max-failures` (`:max-retries-on-llm-failure`, 3) consecutive failed or unusable calls, or one fatal error (usage cap, missing CLI) |
| `:none-channel-loop-guard` | the repair node's `:max-no-action` (`:max-retries-on-llm-no-action`, 3) consecutive replies with neither tool calls nor answer |
| `:max-iterations-exhausted` | the repeat ran out; the answer carries the latest thought |
| `:loop-error` | the repeat itself failed (loop-fallback) |
| — | the turn Task was cancelled: `ask-task` fails with the cancellation; in a session the cancellable scope records `:on-cancel` (`:cancelled`, RFC-004) |

## Protocol

### Repair

`repair` runs at most once per iteration (`:repaired-iter`), whether reached from
the llm-guard or the router's path D.

- **Unusable reply** (`:kind :malformed` or `:empty`): queue a `FORMAT ERROR`
  notice the model sees next iteration. A reply that writes tool calls as
  markup in prose — Claude's `<function_calls>`/`<invoke>`, outside the JSON
  object it ends in — is one (`json/prose-tool-calls?`, `predictor/run`): the
  object answers from results that never existed, and taken as it was it
  ended the turn on an invented answer, 5 runs in 5 on one task of the
  native-tool_use measurement below (byj-42r3). The notice says why in
  `loop-notices.edn`'s `:prose-tool-calls`; with it, the same task's turns
  went on to make the calls, 2 of 3 then answering right. When the last
  allowed failure is a malformed reply, the turn's answer quotes the start of
  what the model said (500 characters) after the reason, for the person
  (byj-28ig); the notice to the model does not.
- **Failed call** (network, provider error, refusal): record `:last-channel
  :llm-error` and **no notice**. The model produced nothing; replaying a
  provider's error text into every later prompt bloats it, and a refusal's
  text can trip the same check again (provenance P-5).
- **No action**: queue a `NO ACTION` nudge.

How often is the node's, in the tree (byj-2e8.3): `:max-failures` and
`:max-no-action` end the turn (`:llm-error`, `:none-channel-loop-guard`), and
`:notice-kinds` names the failures the model is told about, `[:malformed
:empty]`. Each is a value or a `:config/…` key; `loops/react.edn` names
`:max-retries-on-llm-failure` and `:max-retries-on-llm-no-action`, so the
config still decides, and a node without them — a project's copy of an older
loop — reads those keys and `[:malformed :empty]`.

Every notice the loop queues — `FORMAT ERROR`, `NO ACTION`, `UNBOUND TOOL`,
`CHANNEL CONFLICT`, `TOOL CHANNEL`, `ANSWER REFUSED` and its reasons, the
answer check's critique for `HALLUCINATED` and `INCOMPLETE` — and the
thought of an iteration whose calls were recovered are
`prompts/loop-notices.edn`'s words, each `{name}` filled by the kernel.
The session-context zone's word on the `tool-calls` channel, and on
discovery when it is on, are `prompts/tool-calls-channel.md`'s and
`prompts/tool-calls-discovery.md`'s (byj-2e8.7).

### Channel conflicts

An answer in the same reply as tool calls is discarded and the tools run: the
answer was written before their output existed (brainyard
`coact-resolve-channel-conflicts-action`). A tool call naming an unbound tool
is dropped with an `UNBOUND TOOL` notice and does not count as an action.

### Tool dispatch

At most `:max-tool-calls` per iteration, through `fx/bounded` — brainyard's
replacement for its `pmap`: input order kept, a failure cancels the siblings,
one canceller for the batch. The action returns that Task (RFC-002). Bound 1
(**in order**) by default: models emit ordered write → update → read batches
that race when parallel (provenance P-2, divergence `parallel-tools-off`);
`:parallel-tools? true` bounds by the batch size. Results are printed strings,
capped at `:max-output-chars`.

### A turn is a Task

`agent/ask-task` returns the turn as a Task (brainyard `run-bt-task`);
`agent/ask` is `run-value!!` over it. Cancelling the Task interrupts the
in-flight LLM call (an HTTP read within one 250 ms slice) or tool, kills its
subprocesses (`fx/process-task`: the bash tool, the claude CLI), and runs
nothing further.

### The answer gate

A last look before the turn ends — brainyard's hybrid refine gate
(`coact_agent.clj`'s answer path), in the router's answer path rather than an
outer loop, so a refused answer is simply the same loop going round again with
the reason in front of it. Nothing is re-initialised; the trajectory, the tool
results and the iteration history all survive.

**It is off** unless `:enable-loop-refinements` is on. Off, the decision is
`:accept` before anything is asked — no model call, no prompt cost, the answer
path exactly as it was. On, a turn may be sent back `:max-loop-refinements`
times, 2 by default. brainyard has one key for both, `:max-refinements`, off
at 0 (divergence `loop-refinements-have-a-switch`); a config file that says it
is read as both (`byj-oji7`). An answer given before iteration
`:min-iterations-for-loop-refinements`, 3 by default, is taken as it is
(`byj-5275`): a short turn has little to review, and the review is a call on
top of the few it made. 1 reviews every turn. §"What is measured, and what is not" says why off
is kept rather than merely inherited.

When it is on, one decision picks the branch — brainyard's order, after the
last-iteration row:

| when | branch | costs |
|---|---|---|
| the turn is on its last iteration | **accept** | nothing |
| the budget is spent | **accept** | nothing |
| the turn has made fewer than `:min-iterations-for-loop-refinements` iterations | **accept** | nothing |
| the model reported `goal-achieved` false | **refine itself** | nothing — it already said so |
| otherwise | **review the turn** | one call |

The first row is there because a refusal clears the answer: made with no
iteration left, it ended the turn with "hit its iteration limit" in place of an
answer it had. The fourth is the point of a hybrid rather than an evaluation:
buying a second opinion to hear what the model has already volunteered is
waste. An omitted `goal-achieved` coerces to `false`, so it lands there too,
which is right — a model that did not claim to be done has not claimed to be
done.

**The review covers the whole turn, from its question to its answer.**
brainyard's asks only whether the answer invents what no tool returned.
`react/evaluate-answer` goes through four things, and each verdict that refuses
has a notice of its own, because each needs a different fix (divergence
`the-review-covers-the-whole-turn`):

| what is reviewed | verdict | the notice |
|---|---|---|
| the question: a part of it, or a constraint, left out | `INCOMPLETE` | `:incomplete` |
| the reasoning: a conclusion that does not follow, an assumption nobody checked | `MISREASONED` | `:misreasoned` |
| the tool calls: one missing, wrong, or failed and passed over | `MISSED-TOOL` | `:missed-tool` |
| the answer: what no result supports | `HALLUCINATED` | `:hallucinated` |

The node says which verdicts refuse (`:refuses`) and how much of the turn is
shown (`:max-chars`), so a project's loop can keep to brainyard's two with an
edit. The reviewer is given the question, the turn's steps (each one's thought,
calls with their arguments, results and notices, an earlier refusal among them,
then the thought it answered with), the answer, the tools it could have called,
and, as zones, the conversation so far and what came with the question. Past
`:max-chars`, results are cut to their heads and tails and every step stays in
view; before, the evidence was cut from its end, so what the turn saw last was
what the evaluator did not. A turn that called no tool is reviewed too:
brainyard passes it unread, and a call never made is one of the things looked
for.

It **accepts when it cannot judge**: a verdict it does not know or a failed call
accepts. A broken critic must not cost a turn its answer. A cancel is not a
failed call, and cancels the turn.

The gate reviews one turn against its own question and steps. brainyard's
`eval-agent` — a different thing sharing the word — judges finished work
against a plan's acceptance criteria; that is RFC-023's `todo/eval`.

A refusal clears `:answer` — the router is a fallback on a non-blank answer, so
leaving it would stamp it next pass — and sends the reason through the notice
channel a failed tool call already uses (divergence
`refusal-rides-the-notice-channel`).

**The answer sent back is kept until there is another** (`byj-5275`), with why,
in `:kept-answer`. A turn that then ends with no other, out of iterations or
stopped by failing calls, shows it under its note, and still ends as what
stopped it: it is not an answer the turn accepted. The model is not shown it
again. `:agent.answer/refused` carries it, and the full-screen session keeps it
on the screen the same way (RFC-028).

**One stamp, after the verdict and the project's check.** The gate is a
fallback of three:

- refine itself;
- accept: a verdict, then the project's check, then the stamp;
- refine.

The verdict is itself a fallback: the budget is spent, or the evaluator
confirms. So every answer that becomes final passes `:react/answer-checked`
first. This is where a project's answer check attaches
(`:react/ext-answer-check`, RFC-072). It is checked before the stamp because
the stamp says the answer is final (`:agent.answer/final`).

### The slots (RFC-072)

The loop offers a project three slots. Each is empty unless the project
attaches a tree, and an empty slot is a node that does nothing. All three
also read `:turn-start`, the work tree's snapshot as the turn began.

- **`:react/ext-question-check`**, after the `agent.ask/pre` hook, once a
  turn. An attachment reads `:question`, `:history-context` and
  `:parent-trail`. It writes `:ext/context`, which
  `:react/fold-ext-question` puts in the turn's user-context zone, and
  `:ext/question`, the question asked differently. The fold asks the person
  whether to use it, and only their yes changes `:question`, in a root turn
  only. If the attachment fails, the failure is ignored.

- **`:react/ext-after-tools`**, after `:react/tool-dispatch`. An attachment
  reads `:last-tool-results`, `:tool-calls` and `:question`, and writes
  `:ext/notices`, a string or strings. `:react/fold-ext-notices` queues them
  as notices for the next iteration's prompt. If the attachment fails, the
  failure is ignored.
- **`:react/ext-answer-check`**, inside `:react/answer-checked`. An
  attachment reads `:answer`, `:question` and `:iterations`. Its failure
  refuses the answer, and the reason is what it left in `:ext/critique`.
  `:react/answer-check-spent?` lets the answer through once the turn has
  been refused by the check `:max-answer-checks` times (default 2), and on
  the turn's last iteration (`byj-wf3c`). The gate's refusals are counted
  apart, in `:refinements`, and the check's in `:answer-checks`: counted
  together, two reviews left a project's check no refusal (`byj-5275`). So a check cannot
  refuse forever, even with the answer gate off, nor leave a turn with no
  answer; `:agent.answer/check-overruled` says when it was passed over.

### What is measured, and what is not

**brainyard never measured this.** Its `:max-refinements 0` came in with an
upstream import and was never revisited; the signature sat unreferenced for
months before being wired; the commit that wired it verified that the code path
executes, not that answers improved; and brainyard's own project config now
carries `:max-refinements 0` where a test comment still records it as 2.

The half that has to be true before the rest can matter has now been measured
here — **can the evaluator tell a grounded answer from an invented one?**
`dev/brainyard/dev/answer_gate_eval.clj`
(`REPS=3 jolt -A:dev -m brainyard.dev.answer-gate-eval sonnet`), `claude-code`,
2026-09-20. Twelve fixed cases judged directly, no turn in the way, so one call
is one measurement.

| | rate | |
|---|---|---|
| caught an invented answer | **18/18** | fabricated numbers, files, results, and a flat contradiction |
| left a grounded one alone | **12/18** | 6 refusals, every one `INCOMPLETE` |

Identical in all three reps — the judgement is stable, not a draw.

**The six refusals are the interesting half, and they are defensible.** They are
exactly two cases, repeated: an answer that says what it could NOT establish and
names what would settle it. The evaluator's own instruction defines `INCOMPLETE`
as *leaving the question half-answered when the record shows the rest was
reachable*, and both answers say in as many words that the rest is reachable. It
followed its instruction. What the gate does with such an answer is send the
turn back to go and read the file — which is the better answer, bought with an
extra pass.

That was a component test on constructed cases: it says the evaluator *can*
discriminate, not that the gate improves ordinary work. The second experiment
asked that. `dev/brainyard/dev/gate_turns_eval.clj`
(`REPS=2 jolt -A:dev -m brainyard.dev.gate-turns-eval sonnet`), same day: eight
questions about this repository with exact answers read from the source
beforehand, each run through a real turn with the gate off and on.

| | correct | calls per turn |
|---|---|---|
| gate off | **16/16** | 3.1 |
| gate on | **16/16** | 4.8 (**+55%**) |

**The gate is not inert — it refused 4 of the 18 answers it looked at.** It
corrected none of them, because there was nothing to correct: in sixteen turns
with tools to hand, the model stated nothing the tools did not support. Not one
confidently wrong answer in either arm.

All four refusals were the same question, both reps, and the objection was
*sound*: asked how many built-in tools there are, the model answered **6**
having grepped the definition rather than counted the entries, and the gate
said so — *"the answer says 6, but no tool result gives a count… read the index
and count its entries."* The count was right. It was also, strictly, a claim no
tool had returned.

So **the gate enforces grounding, not correctness**, and on this workload
grounding and correctness never came apart. It bought a 55% call surcharge to
re-derive an answer that was already right.

**It stays off by default**, now for a measured reason rather than an inherited
one. What the measurement does not cover: sixteen turns is a small sample, and
these were questions whose answers a tool could reach directly. A workload
where the model is more tempted to guess — questions about absent code, or
about a system it cannot inspect — could have a base rate that is not zero, and
that is the case in which this gate would earn its call.

Both experiments above were of the evaluator that asked only about grounding.
The one that reviews the whole turn was measured the same way on 2026-12-28
(`byj-oji7`, `REPS=2 … answer-gate-eval sonnet`, `claude-code`), on 22 cases:
the old ones shown as steps, and ten new ones — a greeting, a general question
and a question back to the person with nothing wrong in them; half a question
answered, a constraint dropped, a cause assumed, a result misread, an answer
from memory, a failure passed over.

| | rate | |
|---|---|---|
| caught what was missed | **26/26** | every one with the verdict expected, or one the case allows |
| left a good answer alone | **15/18** | 2 of the 3 are one answer, refused for saying what a command prints, which it had not shown |

The rates are not comparable with the first table's: one of its two disputed
cases, an answer that names the read that would settle it and does not make it,
now counts as one to refuse, which is what the evaluator's instruction says.
With haiku reviewing, the same day: 26/26 caught, 13/18 left alone.

Whether ordinary turns come out better was then asked of haiku, as the turn's
model and its reviewer (`REPS=3 … gate-turns-eval haiku`): eight tasks on a
small project the evaluation writes for itself, graded by the answer and by the
files left, 24 turns a side.

| | right | calls per turn | seconds | cost |
|---|---|---|---|---|
| refinements off | **21/24** | 4.0 | 21 | $0.011 |
| refinements on | **21/24** | 6.3 (**+58%**) | 35 | $0.019 |

**No difference in what was graded.** The tasks were too easy to tell: seven of
the eight were right every time, on and off. The review sent three answers
back. Two had miscounted the checks in a file they had read or written, and
both came back right, which no grade looked at; the third was right as it
stood. The one task that was missed was missed in all six turns, on and off:
asked for the default timeout of a fetch, in a project whose `fetch` has none,
each turn gave that of byj's own `fetch-url` tool, and the review passed all
three it saw. So the default stays off.

**A question misread at the first step** (`byj-4e0u`). In those turns a grep too
narrow to find `fetch.py` found nothing, the model took the project to have no
fetch, and answered about its own tool; the review saw both and passed it. Its
instruction now asks whether the answer is about what the person meant, and
names a narrow search taken for an absence as reasoning that does not hold; and
it says that a further place to look, or a doubt nothing in the steps gives a
sign of, is no reason to refuse. Before and after, on 28 cases (18 to refuse;
new among them, four misreadings and two good answers that look like one), three
times each:

| reviewer | | caught | left alone |
|---|---|---|---|
| haiku | before | 48/54 | 28/30 |
| haiku | after | **53/54** | 29/30 |
| sonnet | before | 52/54 | 30/30 |
| sonnet | after | **54/54** | 28/30 |

Three of the older cases were put right first: an answer that left out a run
time it could have measured is now one to refuse, and two showed too little of
the file to be judged. The rates above this table are from before that.

In real turns the instruction is not enough for a small reviewer. Six turns of
haiku on that task with each reviewer: haiku sent back one wrong answer of
three, and three of six ended right; sonnet sent back every wrong one, and five
of six ended right, at about $0.14 a turn in place of $0.02. **The reviewer
gains more from a stronger model than from more words.** It is chosen as any
predictor's is, by a params file (RFC-005), `.brainyard/programs/react/evaluate-answer.edn`:

    {:lm "claude-code/sonnet"}

That is six turns of one task: a sign, not a rate.

## Invariants

| invariant | enforced by |
|---|---|
| Tool results reach the next prompt as printed data; the loop ends on a non-blank answer. | `agent-test/tool-then-answer` |
| A failed turn's result names the last of its own steps that failed and why; a step that failed and was routed around is no reason. | `agent-test/a-failed-turn-says-where-and-why` |
| A turn answered (`agent/answered?`, what `byj ask` exits 0 for) when its loop said it ended through the answer channel, or, for a loop that says nothing of how it ended, when its tree succeeded with an answer that is not blank. | `agent-test/a-loop-that-answers-has-answered` |
| The answer gate is inert unless `:enable-loop-refinements` is on: no model call, no prompt cost. | `agent-test/the-answer-gate-is-inert-until-a-project-asks-for-it` |
| A turn answered before `:min-iterations-for-loop-refinements` iterations is neither reviewed nor sent back by the gate. | `agent-test/a-short-turn-is-not-reviewed` |
| An answer sent back is kept until the next, and shown by a turn that ends with no other. | `agent-test/an-answer-sent-back-is-kept-until-the-next` |
| A self-reported failure is sent back without buying a review. | `agent-test/a-refusal-the-model-made-itself-costs-nothing` |
| The review is given the question, every step's thought, calls and results, the answer, the tools and the conversation; a turn that called no tool is reviewed too; and none is refused on its last iteration. | `agent-test/the-review-covers-the-whole-turn` |
| A config file's `:max-refinements` is read as `:max-loop-refinements`, and turns the reviews on above 0. | `config-test/the-old-refinement-count-is-still-the-switch` |
| An answer the tools do not support is refused, and the reason returns as an instruction. | `agent-test/an-answer-the-tools-do-not-support-is-refused` |
| A critic that cannot judge accepts, and the gate cannot refuse forever. | `agent-test/a-critic-that-cannot-judge-does-not-cost-a-turn-its-answer` |
| The loop's slots are empty unless a project attaches to them. What is attached after the tools is heard in the next iteration, and its failure costs the turn nothing. | `agent-test/the-bundled-loop-offers-its-slots-empty`, `agent-test/an-attachment-after-the-tools-is-heard-next-iteration`, `agent-test/an-attachment-after-the-tools-that-fails-costs-the-turn-nothing` |
| A project's answer check runs before every stamp, refuses for its own reason on each path that accepts, and stops refusing at `:max-answer-checks` of its own refusals, the review's not counted, and on the turn's last iteration, saying so. | `agent-test/the-answer-check-sits-before-every-stamp`, `agent-test/a-projects-answer-check-refuses-on-every-path-that-accepts` |
| A malformed reply is repaired with a notice and the loop continues. | `agent-test/malformed-reply-is-repaired` |
| A reply that writes tool calls as markup in prose around its object is malformed, not that object; a reply that is one object whole is taken whatever its strings say. | `agent-test/tool-calls-written-as-prose-markup-are-repaired` |
| How often a reply is repaired, and which failures the model hears of, are the repair node's opts; the bundled tree names the config keys, and a node without them reads the config. | `agent-test/how-often-to-repair-is-the-repair-nodes` |
| The loop's notices are `prompts/loop-notices.edn`'s words, and moving them there changed none the model is sent. | `prompt-golden-test/the-call-after-a-format-error`, `prompt-golden-test/the-call-after-no-action` |
| Three consecutive failures abort with `:llm-error`. | `agent-test/repeated-llm-failure-aborts` |
| A turn stopped by a malformed reply shows the start of that reply; one stopped by a failed call shows the error alone. | `agent-test/a-turn-stopped-by-unusable-replies-shows-the-last-one` |
| Three consecutive no-action replies abort with `:none-channel-loop-guard`. | `agent-test/no-action-guard` |
| An unbound tool call is dropped, visibly. | `agent-test/unbound-tool-is-dropped` |
| An answer given after rejected native tool calls is replaced by those calls, and its reasoning by `recovered-thought` where it is shown and kept; a reply with its own tool calls keeps them; the model's lookups are left out beside a call to anything else and kept alone; arguments wrapped as one JSON string are unwrapped, unless the tool takes `args`. | `agent-test/native-tool-calls-recovered`, `tui-test/a-recovered-call-replaces-the-thought-written-under-the-refusal` |
| An answer beside tool calls is discarded. | `agent-test/premature-answer-is-discarded` |
| A tool call blocked by an `:agent.tool-use/pre` hook ends the turn (`:tool-blocked-by-hook`) with the hook's answer, and no further LLM call. | `hooks-test/a-blocked-tool-call-ends-the-turn` |
| The iteration ceiling yields `:max-iterations-exhausted` with progress. | `agent-test/iteration-limit` |
| A turn whose config names no `:agent-instruction` reads brainyard's react-agent overlay under `## Instructions`, from `prompts/react-agent-instruction.md`, alone, as brainyard's root turn of react-agent is sent it; a subagent's persona replaces it (RFC-018), with no `coact-instruction` after it (divergence `no-coact-instruction-after-a-subagents`). | `prompt-golden-test/a-react-turn`, `prompt-golden-test/a-subagents-first-call` |
| think-act's thought is asked for as `prompts/think-act-thought.md` words it, for the person watching; a judge's reasoning keeps brainyard's. | `predictor-test/the-loops-thought-is-for-the-person-watching` |
| Failed calls never reach the model-visible history; every call attempt is counted. | `agent-test/provider-failures-stay-out-of-the-prompt` |
| Cancelling a turn interrupts its LLM call and kills its bash tool and claude CLI children. | `cancellation-test/cancelling-a-turn-interrupts-the-llm-call`, `…-kills-its-bash-tool`, `…-kills-the-claude-cli` (each checks the child was running first) |

## Known gaps

None known.
