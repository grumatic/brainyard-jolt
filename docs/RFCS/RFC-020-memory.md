# RFC-020 — Memory

**Status:** implemented (`byj-gly.19`, `byj-gly.53`, `byj-a5v6`) as an external store plus
recall over this project's own session history. brainyard's memory subsystem is
deliberately not ported.

## Purpose

Specifies how durable knowledge — what was learned in an earlier session and
written down — reaches a turn. brainyard sources: `components/memory/**`
(the L1/L2/L3 store), `agent/core/memory.clj`, `common/context_actions.clj`
(recall into the prompt); docs `core/memory.md`.

## Scope

**This layer decides** how a store is reached and what a turn may ask it.

**It must not know** what a memory is, how it is indexed, or where it lives.

**It hands** three commands to the tool registry (RFC-007).

## Model

### A store is a command, not a subsystem

brainyard's memory is SQLite with FTS5 and sqlite-vec embeddings, three layers,
a bi-temporal context graph with communities, a procedural graph, an audit
table, six schema migrations to version 2.4.0, a core.async capture sidecar, two
consolidation reducers and about twenty-two `memory$*` commands.

None of that is portable to jolt, and most of it is not this layer's business.
What an agent needs is two verbs, and those are a command away:

| config | default | given | returns |
|---|---|---|---|
| `:memory-recall-cmd` | `["bd" "memories"]` | the query | matches, as text |
| `:memory-read-cmd` | `["bd" "recall"]` | a key | one entry |
| `:memory-store-cmd` | `["bd" "remember"]` | the content (`--key` when given) | confirmation |

`bd` is the default because a project that uses beads already has a store, and
it is already populated — this repository's seven memories were written before
any of this existed. Any program that takes a query and prints text works; a
test points the three at shell scripts.

**A missing store is not an error.** If the recall command's program is not on
PATH the tools are simply not registered, the same rule the agent roster
follows: a project that keeps no memory has no memory tools, rather than tools
that fail when reached for. Each verb can also be switched off on its own with
an empty vector, and `:memory? false` removes the layer.

**What a store does not do, the port does not do either** (divergence
`memory-is-an-external-command`). There are no tiers, no consolidation and no
graph: brainyard reduces batches of L2 episodes into L3 facts on a cadence, so
old turns become summaries; here a turn stays a turn until its session is
pruned (RFC-016: 20 sessions, 14 days), and what becomes durable is whatever
someone writes down. Whatever structure a store has is the store's, and the
port cannot promote, summarise or expire anything. Nor does it rank: how a
query matches is the store's business — `bd memories` is a substring match, so
one distinctive word finds more than a phrase, which the tool's description
says.

### The record was already being kept

brainyard captures a Q&A episode at the end of every turn into L2, and
consolidates L2 into L3 on a cadence. Writing those into an external store would
be the wrong shape twice over: `bd remember` holds seven curated entries for
this whole repository, and a transcript poured into it would drown them — for
the person who shares that store as much as for the agent.

It is also unnecessary, because **the record already exists**. A session
snapshot holds its turns (RFC-016): question, answer, how it ended, and the tool
trail. That is brainyard's L2, written since persistence landed. What was
missing was a way to read it.

`memory$history` searches it: the query's words of 3+ characters — 2+ in Korean, its
particles dropped, stopwords left out — against each turn's question and
answer. It reads what every session left (`session-history/texts`): the
trajectory, which keeps every turn, then the snapshot, whose window
compaction and the turn cap shorten. Reading the snapshot alone missed about
half the turns recorded here (`byj-a5v6`: 1,128 of 2,088, by their
questions). A one-shot `ask`'s turns count; a subagent's, a compacted
summary and a deleted session's do not, and a turn a fork copied is given
once. What was read is kept in the process until the session's files change:
0.4 s for this repository the first time, 0.02 s after.

**The best match is first** (`memory/best-turns`). A turn needs at least half
the words, and by rarity half of what the best-matched turn holds, whatever
its length; the words it lacks are said,
`:missing`, so one word nobody used no longer finds nothing. A word counts
for its rarity over the turns, half as much again in the question, and a turn
longer than the average for a little less. Measured on 163 queries over the
registry's recorded turns — three words of a turn's recap, which another
model call wrote, looking for that turn:

| score | first | in five | MRR |
|---|---|---|---|
| all words, newest first | 44 | 75 | 0.356 |
| rarity | 44 | 75 | 0.354 |
| rarity, question ×0.5 | 47 | 76 | 0.368 |
| rarity, length 0.25 | 48 | 78 | 0.375 |
| **both** | **53** | 77 | 0.392 |

A small gain, on queries whose words all exist; what giving partial matches
buys is not in it.

**A found turn is read whole** with its `:session` and `:turn`:
`{:session :turn :question :answer}`. The id is looked up among the sessions
the search reads, never made a path.

A repository's checkouts are one record: a linked worktree is a project of its
own (RFC-074), so the search also reads its main checkout's sessions and its
other worktrees', and a turn from one says which, `:checkout`
(`byj-hot8`). The
**current session is excluded**, as brainyard's L2 recall excludes it — those
turns are already in the history context the model is looking at.

Except where history cut one short. History gives older answers at
`:max-answer-chars` (RFC-004), and a cut answer says so and where the rest is:
`… [cut at 1000 of 2163 characters: memory$history with turn 30 reads it
whole]`. `memory$history` with `turn` instead of `query` returns that turn of
the **current** session whole — `{:turn :question :answer}` — from the history
the session holds, then from what it left on disk (`session-history/turns`:
the trajectory, then the snapshot). It is brainyard's `trajectory$search`
for this one need, which was never ported: a turn answered "2번" on a guess at
an option list history had cut away, and had no way to read it (byj-9lir).

So capture stays automatic and costs nothing new, and the two verbs stay
separate in a way that is worth keeping straight:

| | holds | written by |
|---|---|---|
| `memory$history` | what was **asked and answered** | the session, every turn, automatically |
| `memory$recall` | what someone decided was **worth writing down** | a person, or the model calling `memory$remember` |

Nothing is captured into the curated store: only `memory$remember` writes
there, deliberately, since a store shared with a person is not a transcript.

`memory$history` needs no store at all — the sessions are ours — so it is
there whenever `:memory?` is on, even where `bd` is not installed.

### Nothing is injected

brainyard renders a `## Recalled Memory` block into **every turn's user
message** — up to `:recall-limit` (10) × `:memory-recall-snippet-chars` (600),
with a `:recall-mode "conditional"` that drops L2/L3 hits failing a keyword
overlap test. Recall there is a push, and the gate exists to claw back what the
push costs.

Here recall is a **pull**: `memory$recall` is a tool, and memory costs the
prompt three lines until the model decides it is worth more. That was the point
of the exercise — the default prompt is the thing being defended, not the
recall.

### What `search` does not do

RFC-007 recorded a gap: brainyard's `search` has a memory section and ours did
not. It stays that way, for a reason found by building it: brainyard's store
returns a **countable list**, so no hits means no section, while an external
store returns **text**. Asked for something it does not have, `bd` prints
`No memories matching "x"` — a perfectly good answer for `memory$recall`, and
noise in a multi-section search result that would appear on every single call.
There is no general way to tell a store's polite miss from its hit, so `search`
does not guess (divergence `search-has-no-memory-section`).

### What a person curates: `/memory` (byj-gly.327)

The model's verbs are recall and remember; a person also needs to see what
was kept and throw out what was wrong. `/memory` lists the store's memories
— `:memory-list-cmd` (`bd memories --json`), whose contract is JSON, an
object of key to content or an array of `{key, value}` — searched on every
word in key or content, the way `/tools` is. `show KEY` says one whole;
`edit KEY` hands the terminal to the person's editor with the memory in a
temporary file and stores what comes back under the same key through
`:memory-store-cmd --key`, as `memory$remember` with a key does; `delete KEY`
runs `:memory-forget-cmd` (`bd forget`). The full-screen renderer shows them
in a picker (RFC-028). Still a command, still the store's: the port never
learns where a memory lives.

### What a turn is told (byj-gly.335)

Each turn is told, by key and first line, the few memories its question
shares rare words with, or the names alone of a small store when it shares
none — the contents stay a pull. RFC-042 decides it and records the
measurements.

### What a session proposes (byj-4t3l)

A memory is found when somebody wrote it, and nobody did: in 2,400 recorded
turns `memory$remember` was called 11 times. With
`:enable-memory-suggestions` on (off by default), and a store to keep one in,
the session tree's `:session/memory-suggest` asks a light model, every
`:every` turns this process ran (15), what the last `:window` turns (15)
taught that a later session would need and could not find for itself
(`predictors/session/suggest-memory.edn`). It reads the turns, secrets
redacted, the project's `AGENTS.md`, since what that says every session is
given already, and the keys stored or proposed before. It runs off the turn.

At most three are staged, each a `memory/<key>` proposal at `/proposals`
(RFC-017) in the project's folder of the home, `memory/proposals/<key>.edn`.
Staging refuses, with no model's word for it, a quote the turns do not hold, a
key that is no slug, is stored, or was proposed before whatever the person
decided, and a text that looks like it holds a secret. Only a person accepts,
and only then does the store's command run. Accepting refuses a key stored
since, as the store would write over it. A store others read, as beads are
once pushed, shows an accepted memory to them too, and the proposal says so.

**Measured** (`dev/brainyard/dev/memory_candidates_spike.clj`), 2026-12-26,
the longest three sessions of each of four repositories, on Haiku:

| judge | candidates | quote in the session | cost a session |
|---|---|---|---|
| 25 turns, no `AGENTS.md` | 27 | 27 | $0.003–0.010 |
| 25 turns, `AGENTS.md`, stricter words | 24 | 24 | $0.005–0.013 |
| as shipped: 15 turns | 24 | 24 | $0.004–0.009 |

Of the 24 as shipped, an agent's one reading, not a person's, took 15 for
worth keeping, 7 for already written in the repository or in another
candidate, and 2 for out of date. No session was ever judged to have nothing,
though the judge is told most have nothing: so a person decides each, and it is
off until asked for.

What is **not** shown is that a later session does better for them. Replayed
as each repository's store, they were hinted on 23 of 310 later questions,
and almost none of those was about the memory; RFC-042's gates were mended for
it (`byj-slyo`), and over all 713 questions 35 of the 66 hints they now get
are right. None was asked of a model with and without them.

### Bounds

A command is run with a deadline (`:memory-timeout-ms`, 15s) and its output is
capped (`:memory-max-chars`, 4000) before the model sees it. A store that fails,
times out or is missing yields `{:error …}` on an explicit call and nothing
anywhere else: a memory lookup failing is not a turn failing.

**Which project a store holds is the store's.** Its command runs in the
session's project (`memory-test/a-store-runs-in-the-sessions-project`), and
`bd` resolves its own workspace from that directory; another store might not,
and the port, which never learns where a memory lives, does not check.

## API

`brainyard.memory`: `default-cmds`, `cmd`, `available?`, `search-history`, `earlier-turn`,
`commands`; for `/memory`, `parse-listing`, `list-memories`, `matching`,
`forget!`, `rewrite!`.

Config (RFC-013): `:memory?` (true), `:memory-recall-cmd`, `:memory-read-cmd`,
`:memory-store-cmd`, `:memory-list-cmd`, `:memory-forget-cmd`, `:memory-hint?` (RFC-042), `:memory-max-chars` (4000), `:memory-timeout-ms` (15000),
`:memory-snippet-chars` (1000, the answer excerpt in a history hit).

## Invariants

| invariant | enforced by |
|---|---|
| Each verb runs its configured command with what the model gave it, and blank input is refused before the command runs. | `memory-test/a-store-is-a-command` |
| A failing store is reported, never thrown, and its output is capped. | `memory-test/a-store-is-a-command` |
| Where the store is bd and there is no beads database, the three tools answer with one line saying so, never bd's usage-metrics notice or its commands (byj-1v78.32). | `memory-test/bd-with-no-database-is-said-in-a-line` |
| A store that is not on PATH, `:memory? false`, or an empty command each leave the corresponding tools unregistered. | `memory-test/a-project-without-a-store-has-no-memory-tools` |
| No memory's content reaches the prompt; the layer's standing cost is three lines while a store exists and nothing when it does not. A matching question's turn is told keys and first lines, another's a small store's names (RFC-042). | `memory-test/memory-is-never-injected`, `session-test/a-turn-is-told-the-memories-its-question-is-about` |
| `search` has no memory section, and `memory$recall` answers either way. | `memory-test/search-has-no-memory-section` |
| The store's command runs in the session's project, not wherever the process started — a team member runs from the checkout (byj-gly.255). | `memory-test/a-store-runs-in-the-sessions-project` |
| `/memory` lists through the store's JSON listing, searches every word in key or content, deletes with the store's forget, and an edit is stored under the same key only when it changed and is not empty; headless, edit says how instead; `:memory? false` turns it off. | `memory-test/a-person-lists-rewrites-and-deletes-through-the-store`, `session-test/memory-lists-searches-edits-and-deletes-the-projects-memories` |
| History is the whole record: turns only the trajectory keeps are found, a deleted session's, a subagent's and a summary are not; the best match is first, and a found turn is read whole by its session and turn, an id that names no session of the project refused. | `memory-test/history-is-the-whole-record-ranked-and-read-whole` |
| Earlier sessions' turns are searchable, of equal matches the newest first, excluding the current one; nothing extra is captured to make it work. | `memory-test/earlier-sessions-are-the-record-that-was-already-being-kept` |
| History is searched in Korean, whatever particles a word carries, and in every checkout of the repository, never another project's. | `memory-test/history-is-searched-in-korean-and-in-every-checkout` |
| An answer history cut says where the rest is, and `memory$history` with `turn` reads that turn of the current session whole; a turn with no session number (an agent instance's) is cut as before. | `memory-test/a-turn-history-cut-short-is-read-whole-by-its-number` |
| A session proposes memories only when asked to and where a store is, once in the node's `:every` turns, from the turns up to the one it was asked after; nothing is stored until a person accepts. | `memory-proposals-test/a-session-proposes-what-it-learned`, `memory-proposals-test/memory-suggestions-are-off-until-asked-for` |
| What is staged is shown by the session's own words, holds no secret, and has a key neither stored nor proposed before. | `memory-proposals-test/a-candidate-is-staged-only-when-the-session-shows-it` |
| Accepting stores the text under its key once, never over a memory stored since, and a store that fails leaves the proposal waiting; a rejected key is not proposed again. | `memory-proposals-test/a-person-decides-what-is-remembered` |

## Known gaps

- Nothing shows that proposed memories help a later session (`byj-tmcy`).
