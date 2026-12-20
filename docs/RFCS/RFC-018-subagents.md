# RFC-018 — Subagents

**Status:** implemented — delegation (`byj-gly.16`), live instances
(`byj-gly.38`), the parent trail (`byj-gly.39`) and work tiers. A root's
dispatch that runs long detaches into a background task (RFC-019).

## Purpose

Specifies what a named specialist agent is, how the loop reaches one, and what
a delegated turn may and may not see. brainyard sources:
`agent/core/tool.clj` (`defagent`, `do-call-tool--agent`, the three guards),
`agent/core/agent.clj` (`setup-agent`, `run-agent`, the instance registry),
`common/agent_roster.clj` (the roster and its prompt block),
`common/user_agents.clj` (declarative user agents), `common/explore_agent.clj`;
doc `design/agent-lifecycle-management.md`.

## Scope

**This layer decides** what an agent is, which of them exist, what a child turn
inherits, and when delegation is refused.

**It must not know** what any agent is for, or how a turn runs — it hands a
question to RFC-004's loop and gets an answer back.

**It hands** registry entries to the tool layer (RFC-007), a listing to the
session-context zone (RFC-003), and a child `ctx` to the loop.

## Model

### An agent is a spec, not a function

brainyard's agents are `defagent` forms compiled into the image, plus
*user agents* that are pure data. This port keeps only the data half: an agent
is a map, so the roster changes without a rebuild (RFC-001).

```clojure
{:name "explore"
 :description "Read-only investigator…"     ; what the PARENT model reads
 :instruction "You are an EXPLORE agent…"   ; what the CHILD model reads
 :tool-context "Prefer grep before read-file."   ; appended to the instruction
 :tools ["read-file" "grep" "list-dir" "search"] ; allow globs; nil = inherit
 :deny-tools ["agent$*"]
 :max-iterations 12

An agent may also name **its own loop** (`:loop`, a tree beside `agent.edn`)
and carry its own `predictors/` directory, in which case the spec is the whole
runnable workflow — RFC-022.
 :config {:tool-authoring? false}           ; config overrides for the child
 :lm {:model "claude-haiku-4-5-20251001"}}  ; a cheaper model for the specialist
```

**What a caller hands it besides the question** is declared too
(`:inputs`, byj-tfc4): fields as a predictor's are, `[[:order-id {:desc "the
order's number"} :string]]`. Each is an argument of its `agent$` tool, so a
tree hands it through a `:tool/run` leaf's `:in` and `check` verifies it
against the tool; the dispatch seeds them on the child's blackboard beside
`:question`, and a child running the ReAct loop, whose model reads the
question and not the blackboard, finds them under `## Inputs from the
caller`. Checking the child's own loop, they are there from the start. A
dispatch had taken strings alone, and a refund agent extracted again the
order number its caller had already read.

**It may carry user tools of its own** (byj-payl.11): a `tools/` directory
beside `agent.edn`, each tool loaded for its turns alone as
`user$tool$<agent>$<name>` (`toolbox/*id-prefix*`, through the kernel-set
`:agent-dir`), granted with whatever its `:tools` name, its body calling the
project's tools as any user tool's does (divergence
`an-agent-carries-its-own-tools`). Its predictors are `user/<agent>/<name>`
(byj-payl.10).

Only `:name` and `:instruction` are required. `:name` matches
`^[a-z][a-z0-9-]*$` — brainyard's regex for user agents, and the same error
string.

### Where agents come from, most local first

| source | shape |
|---|---|
| `<project-dir>/.brainyard/agents/<name>/` | `agent.edn` + `instruction.md` + `tool-context.md` |
| `~/.brainyard/agents/<name>/` | the same |
| the built-in roster (`resources/brainyard/agents/`) | `index.edn` naming `<name>.edn`, whose `:instruction-resource` points at a prompt |

The directory form is brainyard's `user_agents.clj` layout minus its
`user$agent/` level: prose lives in markdown, where it is editable, and
`agent.edn` stays a readable header. A sidecar wins over an inline key, exactly
as a user tool's `.clj` body does (RFC-010).

**A name defined twice keeps the most local.** Unlike a skill, the shadowed one
does not stay reachable under another id: two agents with one name are a
mistake to report, not a pair to disambiguate. `load-agents` returns them under
`:shadowed` and the loop emits `:agents/shadowed`.

A built-in agent is therefore overridable: dropping `.brainyard/agents/explore/`
into a project replaces the shipped one entirely.

### Dispatch is a tool call

An agent registers as `agent$<name>`, `:kind :agent`, so it is listed, gated
and traced like everything else — `list-tools :type "agent"` is the RFC-007 gap
this closes, and the permission gates (RFC-012) already match `agent$*` globs
because a subagent dispatch is an ordinary tool call.

```clojure
{"name" "agent$explore"
 "args" {"question" "where is the retry budget enforced?"
         "agent-context" "the loop lives under src/brainyard/"}}
```

It returns the child's answer, what it cost, and a handle — and, when the
child's tree failed, `:error-message` saying at which of its steps and why
(byj-payl.3), beside whatever it answered:

```clojure
{:agent "explore" :answer "…" :iterations 4 :terminated-by :answer-channel
 :usage {:input-tokens 9182 :output-tokens 412 :llm-calls 4}
 :subagent-id "explore/amber-otter-42" :askable? true :ask-hint "…"}
```

brainyard's ids are the bare `explore-agent` (and `user$agent$<name>`); ours are
`agent$<name>` so that discovery's family split — the segment before the first
`$` — groups the roster (divergence `agent-tool-ids`).

The roster costs the prompt **one line per agent**, as skills do (RFC-017) and
for the same reason: an agent's instruction is written for the agent, not for
its caller. Measured on this repository, the shipped roster of one plus the
substrate text is 3,611 chars (~900 tokens) — 22,048 against 18,437 with
`:enable-subagent-calls false`. Most of that is the substrate, which is paid
once however many agents there are: twelve agents whose instructions total
91,188 characters cost 3,867. Agents are therefore kept out of the
`### Agent Tools` full-spec block, and `question`/`agent-context` are explained
once in the substrate rather than per agent.

An agent's line is its whole description, though some run long (`claude`'s,
`codex`'s, `drive`'s and `init`'s 400 to 900 characters). Cut to the
sentences that fit in 200 characters — 2,500 characters off this
repository's prompt, about 650 tokens — eighteen recorded calls replayed
three times each on sonnet (`byj-5yw`, 2026-11-29) chose as before where
the person named the agent, but asked `get-tool-info` about `init` before
dispatching it in two of three where the whole line had it dispatched in
three of three, and never dispatched `claude` straight from a request that
it work in a worktree of its own (one of three with the whole line). Behind
`claude -p` the system prompt is written once a session and read from the
cache at a tenth of the price after (RFC-015), so those tokens are under 1 %
of a call's cost, and a lookup is an iteration: the lines stay whole.

The layer as a whole costs more than the roster, and it is worth seeing the
split before leaving it all on:

| | session-context |
|---|---:|
| `:enable-subagent-calls false` | 18,437 |
| roster, substrate and the five `agent-registry$*`/lifecycle commands | 22,048 (**+3,611**) |
| plus the five `meta-agent$*` authoring commands (`:agent-authoring? true`) | 24,893 (**+2,845**) |

Authoring is the expensive half — five full tool specs and a page of guidance —
and it is the half a given session is least likely to use, so it is **off by
default** (divergence `authoring-off-by-default`). Delegation, the roster and
the instance commands are on: those are what the layer is for.

### The shipped roster

The binary ships ten agents (`resources/brainyard/agents/index.edn`,
`agents-test/the-shipped-roster`): `explore`, `plan`, `edit`,
`general-purpose`, `claude`, `codex`, `init`, `drive`, `workflow` and
`agent-author`, each costing the prompt one line.
`claude` (RFC-039) and `init` (RFC-040) are loops of their own, whose
`claude$*` and `init$*` commands are registered only for their turns.
`codex` (RFC-049) is one too, and so is `drive` (RFC-073), whose loop
runs each bead as a ReAct turn with every tool but itself, and whose
`drive$*` commands are its own. `workflow` (RFC-076) keeps the project's
workflows with every tool but itself, and its `workflow$*` commands are
its own.
`agent-author` (byj-2jyd, `/agent-author`) builds an agent with the
person, as the `skill-authoring` skill writes a skill (RFC-017): the bundled
ReAct loop with every tool but itself, and a `:config` that turns
`:agent-authoring?` on for its turns alone, so a session pays for the
`meta-agent$*` specs only when it calls it (divergence
`authoring-off-by-default`). Its instruction
(`prompts/agents/agent-author.md`) reads the agents there first, settles
what the agent is for, drafts it, checks it with `meta-agent$validate`,
shows it whole and writes it on the person's yes — its grants asked of them
again by the gate (below) — then gives it tools of its own (`tool$create
:agent`) and test cases, and ends with `byj agent check`, `test` and `eval`.
`meta-agent$validate` checks a valid draft as `byj agent check NAME` checks
a saved agent — `reach`, `writes`, `shell`, `network`, `unmatched`,
`blocked-calls`, and `loop-problems` and `part-problems` — through
`agents/draft-check`, which `brainyard.agent-parts` sets as it loads, since
it requires this namespace: its instruction drafts a granted shell narrowed in `:config` —
`:bash-allow-commands` for the programs, or a program's subcommands where
the work needs only some (`"git diff"`, byj-rckf), `:bash-deny-commands`
for what an allowed one must not do — which `validate`'s `shell` says,
rather than in the instruction alone or with a tool of its own that wraps
`bash` (byj-3xvb). The `shell` of a reach carries the entries as written
(`:allow`) and the deny patterns in force, the agent's added to the
session's (`:deny`), and `byj agent check` and `byj agent show` say how
many are refused (byj-xk36); an entry naming a subcommand of a network
program that stays on the machine — `git diff`, not `git fetch` — reaches no
network (`agents/network-subcommands`;
`agents-test/a-shell-held-to-subcommands-says-so-in-its-reach`). `agent-parts/check-draft` lays the draft over a
scratch copy of the agent's directory as it stands, its own tools,
predictors and cases with it, and checks that whole
(`agents-test/validate-says-what-a-draft-could-reach`). It builds an agent
with **a loop of its own** too (byj-w5sk): where the person asks for a fixed
procedure — an inquiry routed by its kind to a procedure for each — it
drafts the tree, its predictors and the tools of its own the tree calls,
shows them for a yes, and writes them in four steps, since the tree names
parts that must be there to check it: the prose (which makes the
directory), the tools (`tool$create :agent`) and predictors, each tool
tried with `tool$test :agent` on each case its rule decides — a loop's
check sees what its tree names, never what a tool returns (byj-26vq) —
then `meta-agent$create` with `:loop`, after `meta-agent$validate` with the
loop says as `untried-tools` each tool of the agent's own the loop calls
that `tool$test` has not run, in this ctx, as it now stands (the ctx's
`:tool-tries`, byj-i0t8). A tool of its own may call another once that one
is written; one written beside it in the same batch, or one whose creation
failed, is said to be not written yet, to write first — told only what the
agent may call, the model took it that its own tools cannot call each other
(byj-i0t8), the tree's text, written as `loop.edn`
beside `agent.edn` — asked of the person as a grant is, since it decides
what the agent does and in what order. A call that leaves out the
instruction keeps the one written (`with-kept-prose`), so the last step
says only the loop and the tools. A live trial built one with
`byj agent new` and shell heredocs before `meta-agent$create` took a loop,
its `:tools` unasked (`byj-vtbj`). Those trials are kept as a simulation
plan, `dev/sim/agent-authoring/plan.edn` (RFC-041, byj-b6mz), whose
`checks.sh` reads what each scenario wrote with `byj agent check` and
`byj agent test`: a change to agent-author or to what it writes with is
run against it on a live model before it is sent.
`general-purpose` is brainyard's `react-agent`: no loop of its own, the
bundled ReAct loop with every tool its caller has but itself, at the
`:subagent-max-iterations` cap, and an instruction that opens with
`react-agent`'s overlay and adds a discipline — plan the goal into checked
steps, pick a tool per step, and on an error or a surprise find the cause
and revise the plan — for a whole task no specialist fits (`byj-63b`,
divergence `general-purpose-is-brainyards-react-agent`).

What made `plan` and `edit` portable is that each one's VALUE is its
discipline, and the discipline needs no new mechanism: `plan`'s three phases
(can I plan, write it, grade it) and `edit`'s probe → apply once → verify →
roll back. brainyard runs the latter through `edit$apply`, a single atomic
command, but its instruction already carries the inline pipeline for when that
is unbound, and `update-file`'s `:expect-count` preserves the match-count
guard the pipeline rests on. Both drop their dossier machinery, which exists
to feed agents this port does not have (divergences
`edit-agent-has-no-transaction`, `plan-agent-has-no-dossier`).

**`beads` is not shipped** (`byj-gly.316`). The bead-keeper was a
port-only addition — brainyard has no such agent — and served this
repository's workflow: every project's prompt carried its line, and its
"delegate the bookkeeping" invited a call even where there is no Beads
workspace. It is this repository's project agent now,
`.brainyard/agents/beads/` (`agent.edn`, `instruction.md`), kept in git by a
`.gitignore` exception for `.brainyard/agents/`. Any project can keep one
the same way.

**The person's line reaches the agent their command stands for.** In a
turn a typed command became (`/init`, `/drive`), the dispatch of the
agent named for it seeds the child's memory with the line as typed,
`:person-words` (`agents/person-words-for`): the caller's paraphrase of it
had lost what the person listed (RFC-073). Any other dispatch gets nothing.

**A child is handed its person's requests** (`byj-ed7k`). Every dispatch seeds
the child's memory with `:person-requests {:now :earlier}`
(`agents/person-requests-for`). `:now` is the request of the caller's turn: the
line typed when it was a command, else its question. `:earlier` is the
questions of that turn's earlier turns, the newest five, never their answers
nor a compacted turn's summary. Only turns the person started count
(`byj-2sk7`): `:now` is nil in a turn the channel, a wakeup or a routine
started, and such earlier turns are left out. A subagent handed none has
none, never its own task. A subagent hands on what it was handed, so a
child of a child has its person's words, not its caller's task. The child's
prompt does not show them. They are for what acts in the person's place from
inside a child: a `/workflow` run is agent$workflow's, and its leader answers
the judge's ask by them (RFC-076).

### A dispatch leaves the agent alive

brainyard dispatches every subagent with `:auto-close? false`, and the reason is
the whole economics of delegation: the expensive part of a subagent is the
context it built, so throwing it away at the first answer means the next
question pays for it again. The result therefore carries a handle —
`:subagent-id`, `:askable? true` and an `:ask-hint` naming the two commands —
and the instance stays in a registry with its own previous turns.

```
agent$explore          → "…" + :subagent-id "explore/amber-otter-42"
agent-registry$ask     → the SAME instance, which still has its turns
agent-registry$list    → what you have, with :status, :answers, :idle-ms
agent-registry$detail  → the above plus :last-answer and :turns
agent-registry$close   → it, and everything it dispatched, transitively
```

**How long an instance lasts depends on who owns the registry.** A session
builds one ctx and reuses it, so an instance outlives the turn that dispatched
it — brainyard's case, since its agents always run in a session. A one-shot
`ask` builds the registry with the ctx and drops both when it returns, so the
instance is that turn's. The hint says which (`:subagent-scope`,
`:askable-until`): telling a model it can follow up later, in a run where there
is no later, is how a promise like that stops being worth reading. It reached a
user once — a live `ask` ended with "you can ask it a follow-up question" about
an instance that no longer existed (`byj-gly.51`).

An instance id is brainyard's `<agent>/<colour>-<animal>-<n>`, from the same
word lists, and resolves from its bare suffix or with a leading colon, because
a model that carried `amber-otter-42` out of a result should not be punished for
it. The **number is a counter, not a random street number** as brainyard's is:
`rand` cannot promise uniqueness on a jolt worker thread — five freshly created
`blk` threads minted the same colour, animal and number, so two instances shared
one id and an ask meant for an evicted instance reached a live one (provenance
P-13).

**An instance here is data**: the spec, its turns and a few counters. Its `ctx`
is rebuilt per ask from the same config, which costs a roster and tool-registry
re-read — what every turn pays anyway. brainyard retains the live agent object,
with its sandbox, memory manager and BT, which is why its close path has so much
more to do and why its snapshots can embed an unprintable `#object[…]`
(divergence `subagent-instances-are-data`). It also means an instance could be
rebuilt from the session's records, which keep each subagent turn
(`byj-cux`, RFC-016); it is not (see the gaps).

**The cap is on live instances.** At `:max-subagents-per-session` (8), a new
dispatch evicts the least recently asked **idle** instance and names it in
`:evicted-subagents`; a `:running` one is never evicted, so the cap may be
briefly exceeded rather than a turn being pulled out from under itself. That is
brainyard's `evict-subagents-to-cap!` exactly.

**`:keep? false`** runs a child turn and registers nothing — brainyard's
`:auto-close? true`. One caller uses it: a skill whose frontmatter says
`dispatch: agent` (RFC-017), which runs its procedure in an agent built from the
skill itself. The turn is still an instance's, dispatched by its caller: it
carries `:agent-instance-id` and `:agent-owner` as a kept one does, so its
trajectory record is a child's. Without them it was recorded as a top-level
turn, the skill's instruction as if the person had asked it (byj-gly.376).

### Writing one mid-turn

`meta-agent$create` / `$validate` / `$list` / `$read` / `$delete` are
brainyard's `meta-agent$*` with this port's authoring shape (RFC-010, RFC-011).
They are **off by default** — `:agent-authoring? true` offers them — for the
reason the table above gives: they are the layer's expensive half and the half
a session is least likely to use. brainyard registers them always.
A created agent is written as the same three files a hand-written one has, is
**callable in the same turn** — the registry entry is added live, as a user
tool's is — and is named in the roster listing from the next turn, since the
prompt's zones are fixed once a turn starts. Redefining a name bumps `:version`
and keeps `:created`. The live entry goes into its caller's registry, which
under `/agent-author` is the `agent$agent-author` subagent's and ends with it;
the session's own registry, built when it opened, learns of the agent from
disk instead. Its ctx keeps `agent/definitions-stamp`, each file of each agent
directory and of the project's `tools/` with its modified time and length, and
a turn's start (or a command's) builds the ctx again when the stamp moved
(`session/refresh-definitions!`), saying what is new — as it does when the MCP
set moves. So an agent written by a subagent, another session or a shell is
callable, and listed, from the session's next turn, a schedule's turn included
(byj-h77v). `config$reload` says the same: agents and user tools are not
config and need no reload.

**What the model writes beyond prose, the person decides** (byj-yba9).
brainyard's model writes `name`, `description`, `instruction` and
`tool-context` and never binds tools. Here it may also write what the agent
grants (`agents/grant-keys`): `:tools` and `:deny-tools`, `:config` and `:lm`
(`:provider` and `:model`, never a credential). Those are what a fence
withheld until the person decided otherwise: an agent's `:tools` is an allow
list its child inherits *instead of* its caller's, so one could hand a
subagent a palette wider than its caller's, and `:config` and `:lm` choose
its permission mode and its model. So a call that carries any of them —
`meta-agent$create`, or `meta-agent$validate` with a `sample`, which runs the
spec — carries the effect `:agents/grant` (its `:effects-for`), and the
permission gate puts it to the person **every time, in every mode**,
`:auto-approve` and a profile that lets the agent add assistants on its own
included, never remembered (`:every-time?`) and never left to the
classifier; it is refused under `:deny-by-default` and where nobody can be
asked, with a hint to write the prose alone (RFC-012). What it grants is
checked before anything is written: `:config` read as the declared types and
each key one the config declares, `:lm` a known provider. A redraft that says
only prose keeps what the spec grants (divergence
`authored-agents-grant-on-the-persons-yes`). The first one written over a
built-in or the person's own agent of its name starts from that agent's
whole spec (`replaced-agent`, `replaced-spec`): a project `explore` told
to answer in Korean had kept the built-in's prose and tools and lost its
shell's deny patterns, tier and iteration cap, which `meta-agent$read` did
not say and `meta-agent$create` could not write (byj-8569). Nor does a file tool or a
shell line write `agent.edn` around it: the gate asks the person about
every such write (RFC-012, `byj-vtbj`).

`meta-agent$validate` with a `sample` question runs the **unsaved** spec once,
writing nothing and keeping no instance: brainyard's dry run, which forks its
registry and restores it in a `finally`.

**A program checks a spec before it writes one** (byj-cdj9). The workbench
writes an assistant's spec for a person — its instruction, and the tools,
skills and connectors it may use — and a glob of `:tools` that reaches
nothing (`mcp$nosuch$*`, a skill not installed) was silently nothing.
`byj agent check [-C DIR] [--json] < SPEC.json` reads the spec as JSON (the
keys of `agent.edn`, `config` holding its own) and says, with the folder's
config and MCP servers, what writing it would give: `valid` and `errors`
(what loading it would report), `exists` and `defined-in` (an agent of its
name here already), its reach as `byj agent` says one's, `tool-names` (the
tools a session started as it resolves, an MCP server not running as its
glob), and `unmatched` — each glob of its `:tools` that reaches no tool,
skill or enabled MCP server (`agent-reach/check`); exit 1 when it is not
valid or a glob reaches nothing. `byj ask --agent-spec FILE` (`-` for stdin)
runs a turn as that spec, as `--agent` runs a saved one's
(`session/with-persona` takes the spec itself), writing no agent: the
program's dry run, where `meta-agent$validate` is the model's.

**A person writes one from a template** (`byj agent new NAME [react|loop]
[--scope user]`). The templates are resources
(`resources/brainyard/agents/templates/`, an index naming each one's files
and where each is written, `__name__` filled in): `react`, the default, an
instruction and the tools its model picks among each step, with
`:compact-saved-tool-args?` on (`byj-v61p`) and `:loop-guard-answer`
offered in a comment; `loop`, a loop of its own with a predictor named for
the agent and a `:fallback` that answers rather than nothing. The agent is
then checked as `byj agent check NAME` checks it, and nothing is written for
a name already there. `agents/templates`, `agents/new-agent!`.

**What it is made of is checked with it** (byj-zk1i.1). A turn loads an
agent's parts leniently — a tool that does not compile is skipped with an
event, a directory under `skills/` with no SKILL.md is no skill, an overlay
of a word nobody has changes nothing, a slot attachment that does not read
fails the turn before its loop runs — so a fault in one showed later, in
another place, or never. `byj agent check NAME` reads every part as the
turn would and lists what it would not get, `{part file problem}` with the
file under the agent's directory (`agent-parts/problems`): `tool`,
`predictor`, `skill`, `slot`, `words`, `case`.

**How each part is written is there to read** (byj-zk1i.3). `byj loops
format` gives a person the loop format the model reads; `byj agent format
[predictor|tool|case|slot] [NAME]` gives the rest — where the file goes, what
it holds, how it is checked — from `resources/brainyard/agents/formats/`.
A tool's is followed by the Tool Lisp its body is written in, as the model
reads it with the project's words; a slot's by the slots of agent NAME's
loop (the ReAct loop's without NAME), each with its contract. The model
reads the same text with `meta-agent$format {kind agent?}`, a loop's among
them, rather than by a shell line its gate would ask the person about
(byj-54gx); both are `agent-parts/format-text`.

**A part is added from a template, as an agent is** (byj-zk1i.2). `byj agent
add NAME KIND ID [SLOT]` writes a predictor, tool, skill, case or slot
attachment into the agent at the path and id its turns read it by
(`resources/brainyard/agents/parts/`, an index as the agent templates'; a
slot attachment is added to `attach.edn` after what its slot holds, and its
template says the slot's contract), then checks the agent as `byj agent
check NAME` does. Nothing is written for a part already there, an id or kind
that is not one, or a slot the agent's loop has not. `agent-parts/add!`.

**A tool is tried outside a turn** (byj-zk1i.4). `tool$test` is the model's;
`byj agent try NAME TOOL [ARGS-JSON] [--copy PATH]…` is a person's: the
tool called once as the agent's turns would call it — its persona, its own
tools, what it delegates, the gate with nobody to ask — in a scratch copy of
the project (its `.brainyard/` but secrets, and what `--copy` names), so
what it writes lands there. It says what the tool returned and where that
differs from its `:output-schema`, or why an agent's tool does not compile;
exit 1 for either, or a result that failed. `agent-parts/try-tool!`, which
`tool$test` runs too for an agent's own tool — named by `agent`, or by its
id `user$tool$<agent>$<tool>` — with `copy` for `--copy`: such a tool is not
in the session's registry, since it loads in its agent's turns, so the model
could not try one before writing the loop that calls it (byj-2q8t).

**It travels as one file** (`byj agent pack NAME [--out FILE]`, `byj agent
install FILE [--scope user]`, byj-payl.12): an EDN pack of its whole
directory but secrets, the project user tools its `:tools` grant or its tools
call (transitively), and what it requires where it goes — tools it names but
does not carry, MCP servers. Installing writes the agent and the tools it
carries and checks it as `byj agent check` does; it writes nothing for an
agent already there, a project tool there with other content, or a path
outside the agent's directory. `brainyard.agent-pack`.

### How hard the work is

A dispatch may name a **work tier** — brainyard's `:work-tier`, described to the
model as a shape of work and never as a model:

| tier | what it is for |
|---|---|
| `light` | a lookup, a status read, a mechanical transform |
| `standard` | ordinary work with a clear success test — the default |
| `deep` | synthesis across sources, judgement under ambiguity, or prose a person will act on |

The tier is resolved into a model through `:agent-lm-tiers` (RFC-005), clamped
into the agent's own window, and **consumed**: it never reaches the child, because
a specialist that knew its own tier would be invited to hedge.

An agent states its window in its own file — `:tier`, `:min-tier`, `:max-tier` —
and `:agent-tier-map` retunes by name for one you cannot edit. brainyard keeps
this table in config alone, keyed by defagent type, because its specialists are
compiled in (divergence `agent-tier-in-the-spec`). The shipped `explore` agent
declares brainyard's own entry for it: `:light` by default, up to `:deep`.

**A request outside the window is clamped, not refused.** Failing the dispatch
would turn a cost question into an outage; obeying it would make the cap
decorative. An inverted window widens to `:min` rather than pinning everything
to it. An agent that pins its own `:lm` outranks the tier, as an explicit
`:lm-config` does in brainyard.

`:agent.subagent/tier` reports the choice **even when the table is empty** —
`{:agent :requested-tier :tier :clamped :model :applied}` — so "why is this
still on the session model" has an answer rather than a silence.

### Who may drive an instance

You may ask and close only what you dispatched — `:owner` is the caller's own
instance id, or `"root"` — except that the root may ask any subagent of its
session, as brainyard's `authorize-ask` lets a root caller ask its own subtree.
A person's typed call runs as the root, so the subagent whose transcript is on
screen is theirs to ask, whoever dispatched it (`byj-gly.344`, RFC-028).
brainyard's fences are longer because it has several roots and shared
sessions; here they reduce to ownership and that root rule, plus brainyard's
two state rules: you cannot ask yourself, and a `:running` instance is busy
rather than broken — for a model, which is told to poll. A person's typed
ask (`:person-call?`) of a running instance waits for its turn instead: a
child parked as a background task works while the root is idle, so the line
typed in its view would otherwise be refused the moment it was sent
(`byj-gly.345`; `:agent.subagent/waiting` says so, `:subagent-ask-wait-ms`,
600 s, bounds it, and an instance gone meanwhile is said to have ended). Closing
stays the dispatcher's (`agents-test/only-the-dispatcher-may-ask-or-close`,
`agents-test/a-persons-ask-waits-for-a-running-instance`).

```
Not owned by you (owner: root). You may only ask subagents you dispatched.
You cannot ask yourself.
Instance explore/amber-otter-42 is running; cannot ask until idle. Poll agent-registry$detail.
```

There are no cross-root or cross-session asks. brainyard's host holds several
roots and sessions that share an agent, with a fence for each
(`agent-registry$ask` root to root, `:session-id` filtering, A2A peers as
instances). Here a session is its own process with one root (divergence
`one-session-per-process`), and sessions that work together are a team, whose
leader hands its members work with `team$assign` over the session channel
rather than through the registry (divergence `agent-teams`).

An agent's own `:config :permission-mode` narrows the mode its turns run
in and never widens it, as its `:bash-allow-commands` narrows the person's
programs (RFC-012, `byj-yctd`).

### A child inherits nothing it was not handed

This is the whole point of delegating: the parent spends a few hundred tokens
on the answer instead of tens of thousands on the search that produced it.

| | shared with the child |
|---|---|
| the question, `:agent-context` | **yes** — they are the only channel |
| tool registry | a **fresh** one, built from the agent's `:tools` / `:deny-tools` |
| config | the parent's, with the agent's `:config` over it |
| `:session-id`, `:working-dir`, `:project-dir` | yes, so spills and sandboxes stay in one tree (RFC-014, RFC-016) |
| `:permission-fn`, hooks, `:on-event` | yes — a child may not escape the gate that binds its parent |
| st-memory, iterations, trajectory | **no** — fresh per dispatch |
| `:history-context`, the parent's transcript | **no** — the only history a child sees is its OWN previous turns, on a later ask |
| usage | rolled **up**: the child's tokens are added to the parent's `:usage` and counted in `:subagent-calls` |

brainyard additionally hands down the caller's last `:parent-trail-k` (3) turns.
That is ported, off by default — "The parent trail" below.

**An agent's `:config` can hold its shell to a set of programs** —
this repository's `beads` carries `:bash-allow-commands ["bd"]` and the
shipped `edit` its own list. The shipped `explore` carries none — a list of
the programs that read (cd, git, rg, fd, find, tree, ls, wc, curl, bd) was
never complete and refused lines that only read — only
`:bash-deny-commands` refusing curl's sending and writing flags and
`bd create`/`update`/`close` (byj-gly.355, byj-gly.356, divergence
`explore-shell-is-held-to-reading`). An agent's
`:bash-deny-commands` is added to the session's, never in its place, and
its `:bash-allow-commands` narrows the session's, never widens it: with a
session list, only what both allow (`agents/allowed-commands`, an entry on
either side allowing the other's as the gate reads it, so the person's
`git` keeps an agent's `git diff`), and when they have nothing in
common the agent has no shell — `bash` hidden, since an empty list would be
no limit (byj-gly.357; `agents/persona-config`,
`agents-test/the-shipped-roster`); enforced by the command gate
(RFC-012) rather than by its instruction alone. What that cannot do is stop a
listed program's own escapes; the sandbox is the boundary.

### A credential belongs to a provider, not to a conversation

An agent may name its own `:lm`. When it changes only the `:model`, it keeps
its caller's credentials — that is what merging always did and is right.

When it names a different **`:provider`**, it does not. `(merge (:lm ctx)
(:lm agent))` handed a child on `:openai` the caller's Anthropic key *and*
`https://api.anthropic.com/v1`: a failure that reads as a provider outage
rather than a config error, and a credential travelling to whatever endpoint
the agent named (`byj-gly.91`).

So a cross-provider child resolves its own credentials, for its own provider,
from **this run's environment** — `.env` included, through the `:env-fn` the
CLI resolved, by the same `create-lm` the CLI used. What carries over is what
belongs to the conversation rather than the provider: streaming, caching,
temperature. The agent's own `:lm` still wins over all of it, so a spec may pin
a key explicitly.

With no key for that provider anywhere, the child gets **none** — which fails
honestly, where the caller's key fails confusingly.

That is also the answer to whether an agent can carry credentials of its own
(`byj-gly.90`): **by provider, from the environment**. An agent cannot hold a
key nobody else on the machine has, and needs no file of its own to use a
provider its caller is not using. The same threading fixes two quieter cases —
a work tier and a predictor's `:lm` both resolved keys from the bare process
environment, so a key found only in a `.env` was invisible to them.

### The parent trail

A child may be handed the caller's last `:parent-trail-k` turns, rendered into
its `:user-context` after the turn block:

```
## Parent Trail (last 3 turns from caller)
[Turn 1 · summary]
  Q: …
  A: …
```

Three things follow brainyard exactly. The turns are the **newest k, oldest
first** (`take-last`). They are rendered by the **same formatter as a turn's
own history**, because a child that has learned to read `[Turn n]` should not
have to learn a second shape for the same thing. And they are **numbered from 1
within the trail**, not by the caller's real turn numbers — telling a child it
is looking at turns 7 to 9 invites it to ask about turn 6, which it cannot see.

**It is off by default, and the agent is what turns it on**
(divergence `parent-trail-off-by-default`). brainyard shows every child three
turns; here `:parent-trail-k` defaults to 0, because most delegation is a
question that stands on its own and the caller's conversation is a cost paid on
every dispatch to serve the few cases that are not. brainyard's own budget
policy says as much more quietly: the trail is the section it sheds first under
pressure.

`agents/trail-k` therefore reads the **agent's own spec first** —
`:parent-trail-k`, or the same key in its `:config` — then the caller's config,
then 0. brainyard resolves it on the caller alone, which is coherent while
everyone gets a trail and leaves nobody a way to ask for one at 0. So a
specialist that needs three turns asks for them:

```clojure
{:name "reviewer" :instruction "…" :parent-trail-k 3}
```

a project can still turn it on everywhere as brainyard has it, and an agent in
such a project can opt back out with 0.

A caller with no turns behind it contributes no block rather than an empty one.

This is the one place a child deliberately sees the parent's conversation, and
it sits against the section above rather than replacing it: `child-opts` still
withholds the caller's rendered `:history-context`, the trail is a bounded and
labelled quotation of it, and `:agent-context` remains the route for what the
caller means to say on purpose.

The raw turns reach the dispatch because the session tree copies
`:previous-turns` inward beside the rendered `:history-context` — one `:in`
entry in `session.edn`. A dispatch has to cut its own `k`, and cannot re-cut a
string someone else made.

### Three guards, and where they live

brainyard carries depth and the call chain in dynamic vars
(`proto/*call-depth*`, `*call-chain*`). Here they are **config keys on the child
ctx**, because ebb conveys bindings per fiber and at run time (RFC-009), and a
guard that depends on which thread ran a node is not a guard.

| guard | key | default | refusal |
|---|---|---|---|
| kill switch | `:enable-subagent-calls` | `true` | the tools are never registered |
| depth | `:max-agent-call-depth` | 3 | `Agent call depth limit reached (1/1). Cannot call 'agent$explore'.` |
| cycle | — | — | `Circular agent call detected: explore -> plan. Chain: explore -> plan` |
| budget | `:subagent-max-turns` | 32 | `Subagent turn budget exhausted (32/32 child turns this session).` |

Every refusal is an ordinary `{:error-message …}` tool result, so the turn
continues and the model can answer without the specialist.

**The cycle guard pushes the target, not the caller.** brainyard pushes the
*caller's instance id* (`:explore-agent/lime-mole-8966`) and tests the *target's
registry id* (`:explore-agent`), so a cycle is caught only when the chain holds
a bare keyword; `a → b → a` through instances is not detected. Ours pushes the
name it dispatches, so `a → b → a` is refused at the third hop (divergence
`subagent-cycle-guard`).

**The turn budget is this port's own.** `:max-subagents-per-session` is
brainyard's cap on live instances and evicts rather than refuses, so nothing in
brainyard bounds what delegation *spends* — a loop that dispatches, evicts and
dispatches again runs until the iteration ceiling stops it. `:subagent-max-turns`
(32) counts every child turn, dispatch and follow-up ask alike, because both are
a whole turn of a model's time and bounding only the first would bound nothing
(divergence `subagent-turn-budget`). The counter is an atom created once per
session and passed down; a bare `ask` gets a fresh one, so a one-shot question is
bounded too.

### Cancellation

The tool's `:fn` runs on `blk` and waits on the child's `ask-task` with
`fx/run-value!!`, which cancels the task it is waiting on when its thread is
interrupted (RFC-009). So a cancelled parent turn stops the child structurally —
its in-flight LLM call and any subprocess tree it started — and the
`InterruptedException` propagates as a cancellation rather than a tool failure.

**A root's dispatch can detach; a subagent's calls never do.** A root's
dispatch is an ordinary tool call, so past `:fast-eval-timeout-ms` it becomes a
background task and the caller gets the marker (RFC-019); from then on the
task is the session's, and `task$cancel` or the session's close ends it, not
the turn. Inside a subagent nothing detaches, because its turn would end
before it could collect the result — brainyard's rule and ours
(`tasks/detachable?`, `tasks-test/what-never-detaches`). An agent marked
`:attended?` — it asks the person as it works — is waited on and never
detached either.

## Protocol

```
tool-dispatch (RFC-004)
  └─ call-tool "agent$explore"            hooks + permission gate (RFC-011/012)
      └─ agents/dispatch
          ├─ refuse?  depth / cycle / turn budget  → {:error-message …}
          ├─ evict idle instances to the cap       → :evicted-subagents
          ├─ register the instance                 → :agent.instance/created
          └─ run-instance-turn!
              ├─ child ctx: fresh registry, +1 depth, chain+name, its OWN turns
              ├─ fx/run-value!! (agent/ask-task question child-opts)
              └─ append the turn, roll usage up, status back to :idle

  └─ call-tool "agent-registry$ask"       … the same run-instance-turn!, after
                                            the ownership, busy, depth and
                                            budget checks
```

Events: `:agent.instance/created` `{:id :agent :owner}`,
`:agent.instance/closed` `{:id :reason}` (`:closed`, `:evicted` or `:cascade`),
`:agent.subagent/dispatch` `{:agent :id :depth :chain :question}`,
`:agent.subagent/ask` `{:id :agent :question}`,
`:agent.subagent/result` `{:id :agent :answer :iterations :terminated-by :usage}` (the id the dispatch or ask named, so a front end can tell which child ended),
`:agent.subagent/refused` `{:agent :reason}`, `:agents/shadowed` `{:name :kept :dropped}`.

**A child turn's own events say whose they are.** The child runs with its
caller's `:on-event`, wrapped so every map it emits carries `:subagent-id` and
`:subagent` (the agent's name). The innermost child wins: a grandchild's events
pass through its parent's wrapper on the way out and keep the grandchild's id.
The dispatch, ask and result are the CALLER's acts and are not tagged by the
child they concern. This is what lets a front end show a child's work apart
from its caller's (RFC-028) rather than as though the caller had done it.

## API

`brainyard.agents`: `roots`, `parse-agent`, `load-agents`, `builtin-agents`,
`visible?`, `refusal`, `dispatch`, `describe`, `agent-tool`, `commands`,
`agents-and-tools`, `persona-config` (what a spec makes of a config: its
instruction, tool globs, own `:config`, iteration cap and predictors — shared
by a child turn and a headless session started `--agent`, RFC-031),
`loop-path` (where a spec's own `:loop` is), `predictor-dir` (its own
`predictors/`), `spec-for` (the agent a command about loops and predictors
works on: named, or the one whose own `:loop` file a tree is, byj-payl.7), `child-lm`, for tiers `tier-entry`, `clamp-tier`, `resolve-work-tier`,
for instances `instance-id`, `caller-id`, `resolve-id`,
`instance-summary`, `claim!`, `close-instance!`, and for authoring `write-dir`,
`persist!`, `grant-keys`, `asked-keys`, `draft-check`, `authoring-tools`;
`brainyard.agent-parts`: `check` (`byj agent check NAME`), `check-draft`,
`loop-report`.

`brainyard.history` (shared with RFC-004's session loop, which is where it used
to live): `clip`, `turn-summary`, `format-previous-turns`, `append`. A session's
turns and an instance's turns are the same thing at different scopes, and
rendering them differently would mean a model reading two formats for one idea.

Config (RFC-013): `:subagents?` (true — offer the roster at all),
`:enable-subagent-calls` (true), `:max-agent-call-depth` (3),
`:max-subagents-per-session` (8 live instances), `:subagent-max-turns` (32),
`:agent-roots` (nil = the three above), `:builtin-agents?` (true),
`:subagent-max-iterations` (100), `:max-listed-agents` (20),
`:agent-tier-map` ({}), `:agent-lm-tiers` (RFC-005),
`:agent-authoring?` (**false**), and set by the
kernel rather than by a user: `:agent-depth`, `:agent-chain`,
`:agent-instruction`, `:agent-instance-id`, `:agent-owner` (who dispatched the
instance: another instance, or "root" — recorded on each of its turns in the
session's trajectory, so the agent page can rebuild the tree, byj-gly.298.1),
`:agent-delegation` (`agents/delegation`: the worker, the caller's
`work-tier` and the tier run at, on each of its turns' records — the
delegation dataset, RFC-025, byj-kjs.1),
`:visible-tools`, `:hidden-tools`.

## Invariants

| invariant | enforced by |
|---|---|
| A dispatch that keeps nothing (`:keep? false`, a `dispatch: agent` skill) still runs as an instance its caller owns, and leaves nothing to ask. | `agents-test/a-dispatch-that-keeps-nothing-is-still-its-callers-child` |
| A child's turn records who dispatched it — "root", or the instance that did, at any depth — and the root's own turn records none. | `agents-test/a-childs-turn-says-who-dispatched-it` |
| A child's turn records the session turn it was dispatched in (`:session-turn`, its record's `:turn`), at any depth. | `agents-test/a-childs-turn-names-the-session-turn-it-ran-in` |
| **A child on another provider gets that provider's credentials, never its caller's**, and none at all rather than the wrong ones. | `agents-test/an-agent-on-another-provider-does-not-get-the-callers-key`, `agents-test/a-key-for-the-childs-provider-is-taken-from-the-runs-environment` |
| A child that changes only its model keeps the caller's credentials, and may pin one itself. | `agents-test/an-agent-that-only-changes-model-keeps-the-callers-credentials`, `agents-test/an-agent-may-still-pin-a-credential-itself` |
| **A child is shown nothing of the caller unless its own spec asks**; when it does, the newest `k` turns, oldest first. | `agents-test/a-child-is-shown-nothing-of-the-caller-unless-it-asks` |
| Every child turn's `:agent.subagent/result` names the instance its dispatch or ask named. | `agents-test/an-instance-stays-alive-and-remembers` |
| A child turn's own events carry its `:subagent-id`, its caller's do not, and the dispatch and result carry the question and the answer. | `agents-test/delegation-runs-a-child-turn` |
| The trail reads like the history it is, numbered from 1 within itself, and a turn without one says nothing about one. | `agents-test/the-trail-reads-like-the-history-it-is`, `agents-test/the-trail-reaches-the-childs-prompt-and-nothing-elses` |
| A dispatch carries it, while the caller's rendered history is still withheld. | `agents-test/a-dispatch-carries-the-trail-into-the-childs-opts` |
| An agent is `:name` + `:instruction`; sidecar prose wins over an inline key; a bad name or a blank instruction is reported, not thrown. | `agents-test/an-agent-is-a-spec` |
| Roots run most local first and a duplicate name keeps the most local, reporting the one it dropped. | `agents-test/roots-and-precedence` |
| An agent is a `:kind :agent` registry entry that `list-tools :type "agent"` finds and `get-tool-info` describes. | `agents-test/an-agent-is-a-tool` |
| `byj agent check` says of a spec not yet written its problems, whether its name is defined, its reach and tools, and each `:tools` glob reaching nothing (a connector set up here is reached though not running); `byj ask --agent-spec` takes its persona. | `main-test/an-agent-spec-is-checked-before-anyone-writes-it`, `contract-test/an-agent-specs-check-is-byjs-contract` |
| `byj agent new` writes an agent from a template that checks clean as written, and one from the loop template answers on the mock provider; nothing is written for a name already there, a name that is not one or a template there is not. | `main-test/a-new-agent-is-written-from-a-template-and-checks-clean` |
| `byj agent try NAME TOOL` calls the agent's tool, its own by name first, on the files `--copy` names, and what it writes lands in the copy, not the project; a result its `:output-schema` does not describe is said; a tool that does not compile says why, one not there says so. | `agent-parts-test/a-person-tries-an-agents-tool-outside-a-turn` |
| `byj agent add NAME KIND ID` writes each kind at the path and id the agent's turns read it by, and what it writes checks clean; a second attachment to a slot goes after the first; nothing is written for a part already there, a bad id, an unknown kind or a slot the loop has not. | `agent-parts-test/each-part-is-added-from-its-template-and-checks-clean` |
| `byj agent format KIND` says where each part's file goes and what it holds — a tool's with the Tool Lisp its body is written in, a slot's with the loop's slots and their contracts; an unknown kind exits 1. | `main-test/an-agents-part-formats-are-there-for-a-person-to-read` |
| `meta-agent$format` gives the model what `byj agent format` prints, and the loop format `loop$format` gives, with no shell line. | `agent-parts-test/the-model-reads-how-a-part-is-written-without-a-shell` |
| An agent or a project user tool written on disk between two turns of a session — by a subagent, another session or a shell — is listed and callable on the second, and the ctx is built again once, saying what is new. | `session-test/an-agent-written-between-turns-is-callable-on-the-next` |
| `meta-agent$validate` with a loop says as `untried-tools` the tools of the agent's own the loop calls that `tool$test` has not run in the ctx as they now stand; one changed since its try is untried again. | `agent-parts-test/validate-says-which-tools-its-loop-calls-are-untried` |
| A tool of an agent's own whose body calls another of its own not yet written is refused saying that one is not written yet and to write it first; once it is, the call compiles; a call the agent cannot make is said to be one. | `agent-parts-test/a-tool-of-an-agents-own-calls-another-once-that-one-is-written` |
| `tool$test` runs an agent's own tool, named by `agent` or by its id, as `byj agent try` does — in a scratch copy holding what `copy` names, nothing written in the project — and a name not in the session says to name its agent. | `agent-parts-test/the-model-tests-an-agents-own-tool-as-its-turns-run-it` |
| `byj agent check NAME` checks a saved agent whole: what it says of a spec, its reach counting its own tools as its turns are given them, as `byj agent --name` counts them (byj-z1s3), `blocked-calls` (a user tool whose body calls what the agent cannot reach even by delegation), its own loop as its turns run it (`loop`, `status`; the ReAct loop for an agent with no loop of its own that attaches to its slots), and `part-problems`, each of its parts read as its turns read them — a tool that does not compile, a predictor that does not load or that no id reaches, a skill not offered or offered with no description, slot attachments that do not read or go to a slot its loop has not, words that change nothing, a case that does not read; any of them failing exits 1. | `main-test/a-saved-agent-is-checked-whole-by-name`, `agent-parts-test/every-part-of-an-agent-is-read-as-its-turns-read-it`, `agent-parts-test/an-agent-from-either-template-has-no-part-problems` |
| An agent's reach counts what its user tools' bodies call (`toolbox/effects`, delegated tools included), and names under `writes-through` each agent it hands work to that writes, which makes it `:writes`; each agent once a report, a cycle stopped where it closes. | `main-test/an-agents-reach-counts-what-its-user-tools-and-its-agents-do` |
| A dispatch runs a full child turn and returns only its answer, iterations and usage. | `agents-test/delegation-runs-a-child-turn` |
| A pack holds the agent's directory but secrets, the project tools it is granted and those they call but no other, and what it requires; it reads back as written; installed elsewhere it checks clean, its own tools under its prefix; nothing is written for an agent already there, a tool there with other content, or a path outside its directory. | `agent-pack-test/an-agent-travels-as-one-file-with-the-project-tools-it-needs` |
| An agent's own `tools/` loads for its turns alone as `user$tool$<agent>$<name>`, granted with what it names, beside a project tool of the same name, able to call it; another agent, though granted `user$tool$*`, has the project's alone. | `agents-test/an-agent-carries-its-own-tools-for-its-turns-alone` |
| What an agent declares in `:inputs` is an argument of its `agent$` tool, seeded on its blackboard by a dispatch and, for a ReAct child, said in its question; a spec whose inputs are not fields is a problem; checking its loop, they are on its blackboard from the start. | `agents-test/a-caller-hands-an-agent-what-it-declares-besides-the-question`, `main-test/an-agents-declared-inputs-are-on-its-blackboard-when-its-loop-is-checked` |
| A child whose tree failed is a failed dispatch: the result carries `:error-message` naming the child's failing step and why, so a model reads it and a tree leaf calling the agent fails. | `agents-test/a-child-whose-tree-failed-is-a-failed-dispatch` |
| The child sees the agent's tools and no others; `:deny-tools` removes what `:tools` allowed. | `agents-test/an-agent-narrows-its-tools` |
| A user tool the agent was granted reaches what its body calls, for that call, though the agent was not given it; the model cannot call it; what `:deny-tools`, a caller's hidden set or a server's `:hide-tools` hides stays hidden inside the body (divergence `a-user-tool-body-keeps-the-agents-deny`). | `agents-test/a-granted-user-tool-reaches-what-its-body-calls-and-the-model-does-not` |
| The child gets none of the parent's history or st-memory, and the parent gets none of the child's trajectory. | `agents-test/a-child-turn-is-isolated` |
| The child's usage rolls up into the parent's, with a dispatch count. | `agents-test/usage-rolls-up` |
| Depth, cycle and budget each refuse with their message as a tool result, and the turn continues. | `agents-test/the-three-guards` |
| A dispatch is an ordinary tool call, so a `agent$*` deny glob refuses it before any child turn starts. | `agents-test/a-dispatch-is-an-ordinary-tool-call` |
| A tier is clamped into the agent's window, an inverted window widens, an unparseable request is not a request, and config retunes an agent's entry. | `agents-test/a-tier-is-clamped-into-the-agents-window` |
| A dispatch runs at its tier's model, reports the choice even when the table is empty, and never forwards the tier to the child. | `agents-test/a-dispatch-runs-at-its-tier` |
| `:enable-subagent-calls false` registers no `agent$*` tool and puts no roster in the prompt. | `agents-test/the-kill-switch` |
| The roster costs one line per agent in the prompt, whatever the instructions weigh. | `agents-test/the-prompt-cost-is-bounded` |
| The shipped roster is explore, plan, edit, general-purpose, claude, codex, init, drive and workflow — no bead-keeper. This repository's own `beads` is a project agent under `.brainyard/agents/`, with its instruction beside it, holding its shell to `bd` and refusing to invent a tracker. | `agents-test/the-shipped-roster`, `agents-test/this-repositorys-bead-keeper` |
| `general-purpose` runs the ReAct loop with every tool its caller has but itself, under an instruction that opens with brainyard's `react-agent` overlay. | `agents-test/the-general-purpose-agent-has-every-tool-but-itself`, `agents-test/the-shipped-roster` |
| Cancelling the parent turn cancels the child's LLM call. | `cancellation-test/a-cancelled-turn-stops-its-subagent` |
| A dispatch returns a handle; asking it again runs the same instance, which sees its own previous turns and nobody else's. | `agents-test/an-instance-stays-alive-and-remembers` |
| The hint claims the lifetime the run actually has: a session's instance outlives the turn, a one-shot `ask`'s does not, and a child inherits the registry it was handed. | `agents-test/a-hint-does-not-promise-what-the-run-cannot-keep` |
| At the cap a dispatch evicts the least recently used idle instance, names it, and the evicted id stops resolving. | `agents-test/the-cap-evicts-the-least-recently-used` |
| Only the dispatcher may ask or close an instance; a running one is busy; an id resolves from its bare suffix. | `agents-test/only-the-dispatcher-may-ask-or-close` |
| Closing an instance closes what it dispatched, transitively, and nothing else. | `agents-test/closing-an-instance-closes-what-it-dispatched` |
| An agent defined mid-turn is written as three files and is dispatchable in that same turn. | `agents-test/an-agent-can-be-defined-mid-turn` |
| A definition — checked against `agents/agent-schema`, malli, each rule with its own message — reports every problem and writes nothing; a dry run keeps no files and no instance; redefining versions it; delete removes the files and the tool, and refuses a built-in. | `agents-test/defining-an-agent-is-checked-and-versioned` |
| A project agent written by `meta-agent$create` under the name of a built-in or the person's own starts from that agent's whole spec — `:config`, `:tier`, `:max-iterations`, `:deny-tools`, `:attended?`, its description and, when the call gives none, its instruction — and its own loop is copied beside it; `meta-agent$read` says every key; a redraft without a description keeps the one there. | `agents-test/an-agent-written-over-a-built-in-starts-from-its-whole-spec` |
| `byj agent check NAME` and `meta-agent$validate` load an agent's own tools from its directory, as its turns do: one its `:tools` names is matched, never "reaches nothing", and what it does — by its body's calls, delegated ones included — is in the agent's reach, a body that reaches `bash` a shell as `bash` is. | `agent-parts-test/an-agents-own-tools-are-matched-and-reached-by-its-check` |
| `agent$agent-author`'s turns have the `meta-agent$*` and `tool$*` commands and never itself; a session that does not call it has no `meta-agent$*`. | `agents-test/the-agent-author-carries-the-authoring-commands-in-its-turns-alone` |
| An agent with a loop of its own is written by `meta-agent$create` with `:loop`, the tree's text, as `loop.edn` beside its `agent.edn` and read back as text by `meta-agent$read`; a call carrying one is asked of the person as a grant is; a loop that is not one EDN vector is refused with nothing written; `meta-agent$validate` checks the draft's loop against the parts in its directory and writes nothing; a redraft that leaves out the instruction keeps the one written; the agent written runs the branch its predictor chose. | `agents-test/an-agent-with-a-loop-of-its-own-is-written-on-the-persons-yes` |
| **What an agent grants — `:tools`, `:deny-tools`, `:config`, `:lm` — a model writes on the person's yes alone**: a `meta-agent$create` carrying any of them, or a `meta-agent$validate` that runs one, is asked of the person every time in every mode (`:auto-approve`, an autopilot profile included), never remembered; refused headless, under `:deny-by-default` and where the profile has `:team/assistant` at `:never`; checked (`:config` keys and types, `:lm` a known provider and no credential) before anything is written; kept through a redraft of the prose. | `agents-test/a-model-writes-what-an-agent-grants-on-the-persons-yes` |
| Claiming an instance for a turn is atomic, so two parallel tool calls cannot both run one instance. | `agents-test/only-the-dispatcher-may-ask-or-close` |

## Known gaps

- **Instances do not survive the process.** They live in an atom for the life
  of the session; a resumed session (RFC-016) comes back with none, so a handle
  from before the resume no longer resolves. The session's records keep each
  subagent turn (`byj-cux`), but no instance is rebuilt from them
  (`byj-m1i`). brainyard's instances do not survive either.
- **The trail is bounded by construction, not by budget pressure.** brainyard
  drops it first when the prompt is over budget — a named `:bump-parent-trail`
  at priority 55, shedding the oldest turn per pass and re-rendering the header
  with the new count. This port's budget is tier-based elision over iteration
  records (RFC-014); there is no priority list to slot into, and building one
  to hold a single entry would be the wrong shape. So the trail is bounded when
  it is made — `k` turns, each clipped by `:max-question-chars` and
  `:max-answer-chars` — and never shrinks after that. Under real pressure that
  is a weaker guarantee than brainyard's, and it costs less here than it would
  there: the trail is off unless an agent asked for it. A difference to record
  as a divergence — `byj-xhyx`.
- **`eval`, `research` and `router` are not ported** (`byj-05c5`): of
  brainyard's specialists, these three have neither a port nor a divergence.
  `exec` and `todo` have nothing left to be, since the chain they served is a
  workflow tree (RFC-023).
