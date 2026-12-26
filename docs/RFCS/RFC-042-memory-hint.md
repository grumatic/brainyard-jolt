# RFC-042 — The memory hint

**Status:** decided and built, 2026-10-10. Decision bead `byj-gly.335`.
Spike: `dev/brainyard/dev/memory_hint_spike.clj` (`report` offline, `live`
against a model). Gates measured again on people's own questions, 2026-12-27
(`byj-slyo`): `dev/brainyard/dev/memory_hint_replay_spike.clj`. The names, when
no word matches, the same day (`byj-tj23`):
`dev/brainyard/dev/memory_synonyms_spike.clj` and `memory_hint_spike`'s
`names-live`.

## Purpose

Decides how what the project remembers reaches a turn. RFC-020 made memory a
pull: the model sees one line naming `memory$…` and must guess that something
was stored before it calls `memory$recall`. Pushing it all — an index of every
key, `bd prime`'s 14 KB, brainyard's `## Recalled Memory` every turn — spends
tokens on memories the question has nothing to do with.

The decision: **each turn is told, by key and first line, the few memories
its question shares rare words with, or, when it shares none, the names alone
of a small store; the contents stay a pull.** Measured
below, it turns a weaker model that never pulled into one that reads the
right memory in one call, and costs a stronger model that already pulls
nothing it notices.

## Scope

**This layer decides** which memories a question is about, how many and in
what words a turn is told of them, and when the store is listed.

**It must not know** what a memory says beyond its words, how the store
keeps them, or whether the model will use a hint. The match is lexical and
local: no model call, no embedding.

**It hands** the turn a few lines in its `user-context` zone; when nothing
matches, the names of a store of up to `:names-max`, and of a larger one
nothing.

## Model

1. **The store is listed once a session** (`session/store-memories`) through
   `:memory-list-cmd` — about 0.2 s for `bd`, 0.05 s where there is none — and
   kept for `:refresh-ms` (5 minutes), or until something here changes it:
   `memory$remember`, `/memory edit`, `/memory delete` (`memory-changed!`).
2. **A question's words** (`memory/keywords`): lower-case, three letters or
   more, stopwords and possessives dropped, crudely stemmed (`retries` and
   `retry` meet). In Korean, two syllables or more, without the particles and
   verb endings a word carries (`세션이` and `세션에서는` are `세션`); a word in
   two scripts is two (`byj-hot8`: before it a Korean question had no words,
   and so never a hint).
3. **A memory's score** (`memory/rank`) is the sum, over the question's words
   it holds in its key or content, of their rarity across the store — inverse
   document frequency, reckoned as if the store held `:prior` (16) more
   memories without the word, so a store of three scores as a larger one
   would. A memory of more words than the store's average scores less, one of
   fewer more, by `:length` (0.25): one that tells a long story holds a word
   of everything.
4. **The gates**, all from the session tree's `:session/memory-hint` node:
   `:min-terms` 1 word in common, `:min-score` 4.25 in all (about two rare
   words — one ordinary word is not relevance), `:min-cover` 0.25 of what all
   the question's words would score (a long question passes `:min-score` by
   its ordinary words alone), `:min-share` 0.5 of the best
   match's score (a word the best match shares does not drag in every memory
   that mentions it), `:max` 3.
5. **The hint** (`prompts/memory-hint.edn`): a heading, then each memory's key
   and first line clipped to `:line-chars` (120), and how to read one whole —
   `memory$read` with the name as `:key`. It goes in the turn's
   `user-context` zone, the volatile tail after every cache breakpoint
   (RFC-015), so the cached prefix is untouched. A memory is as findable as
   its words, so `memory$remember` asks for a key naming the topic and a
   first line that says it, because the hint shows those two
   (`tools/descriptions/memory.edn`).
6. **When no memory passes the gates**, the names alone of all the store
   holds, if it holds no more than `:names-max` (40): the prompt's `:names`,
   with the word to read one that bears on the question and none otherwise. A
   match on words cannot tell that "커밋해줘" needs a memory in English on how
   commits are written, or that a picker "on a real terminal" is the one about
   tmux; the turn's own model can, from a name, at no call of its own. Thirty
   names are about 700 characters.
7. **Every turn, not once a session.** The zone is not carried into the next
   turn's history, so a hint given once is not there to be seen again.

`:memory-hint?` (default on) turns it off; so does `:memory? false`. A tree
given with `--loop` that drops the node has no hint.

## Measurements

### Offline: does the match find the memory a question needs?

25 questions against this project's own store of 17 memories, written the way
a person asks rather than in the memory's words: 17 each needing one memory,
8 needing none. The labels are a reader's judgement, made once.

| setting | found | first | precise | noise | chars |
|---|---|---|---|---|---|
| `min-terms 1` | 16/17 | 12/17 | 16/50 | 12 over 8 | ~416 |
| `min-terms 1, min-share 0.5` | 16/17 | 12/17 | 16/36 | 10 over 8 | ~308 |
| `min-terms 2` | 13/17 | 12/17 | 13/32 | 3 over 8 | ~304 |
| `min-terms 1, max 1` | 12/17 | 12/17 | 12/17 | 5 over 8 | ~146 |
| **`min-terms 1, min-score 4.5, min-share 0.5`** (the tree's until `byj-slyo`) | **13/17** | 12/17 | 13/24 | **1 over 8** | ~232 |

*found*: questions whose memory was hinted; *first*: hinted first; *precise*:
hinted memories that were the one needed; *noise*: memories hinted for
questions needing none; *chars*: the hint's size where there was one.

The four misses are vocabulary, not thresholds: "verify the picker on a real
terminal" shares no word with a memory about tmux. Loosening `min-score`
finds three of them back and hints 7 memories over the 8 questions that need
none. Weighting a key's words more found nothing more and was dropped.

### On people's own questions: is a hint about the question? (`byj-slyo`, 2026-12-27)

The 25 questions above are short, each written about a memory or about
nothing. The ones people asked are not: replayed over 713 recorded questions
of four repositories, more than eight hints in ten named a memory the question
had no need of. Three things did it: a project's everyday words (its name,
*workflow*, *run*) are rare in a store of a few memories; a long question
holds enough of them to pass any fixed score; and one long memory, which holds
them all, took most of the hints.

What each question needs was labelled once by a model (Sonnet, 25 calls, $0.70),
told that a shared subject is not enough, and skimmed by an agent; no person
checked it. *Stored* is the memories two of the repositories had (31);
*proposed*, those RFC-020's judge named (24, in stores of 5 to 8).

| gates | stored: right of hinted | proposed: right of hinted | together |
|---|---|---|---|
| `min-score 4.5, min-share 0.5` (before) | 24 of 200 | 47 of 195 | 18% |
| and `length 0.25` | 24 of 179 | 50 of 203 | 19% |
| and `min-cover 0.25` | 14 of 77 | 33 of 61 | 34% |
| and both | 16 of 54 | 34 of 62 | 43% |
| **both, and `min-score 4.25`** (the tree's) | **16 of 55** | **35 of 66** | **42%** |
| `min-cover 0.35`, `length 0.25` | 14 of 37 | 17 of 24 | 51% |
| `min-cover 0.45` | 12 of 30 | 12 of 15 | 53% |

Nearly four wrong hints in five are gone (324 to 70), and three right ones in
ten with them (71 to 51). The lower `min-score` costs nothing here and keeps
a memory a little longer than its one neighbour in reach of two rare words,
which in a store of two score 4.5 exactly. On
the 25 questions the tree's gates still find 13 of 17, with 2 memories
hinted over the 8 that need none, not 1. Stricter gates are a little more
often right and lose half the right hints. Weighing words by the project's
past questions as well, or a memory's first line over the rest, was
no better than these two and needs more read or more said.

Of the 194 needs the labels name, 51 are hinted. With next to no gate
(`min-score 2`) 117 would be, among 1,159 hints; the other 77 share no
word that counts: "커밋해줘" needs the memory that says, in English, how commits
are written. No threshold reaches those; the names do (below).

### Live: does a hint change what a model does?

A scratch project whose store holds three facts a model cannot derive — a
deploy freeze, a non-default database port, a rounding rule — among eight;
each asked once in a fresh session, pull only and hinted, through
`claude -p`. The live set is ROT13 in the spike: in plain text, a model found
this repository, which `claude -p` runs in, grepped it and read the answers
there, and pull-only looked as good as a hint for a reason that had nothing
to do with memory. The store's files are outside the scratch project for the
same reason.

| model | mode | memory calls | right | model calls | input tokens |
|---|---|---|---|---|---|
| Haiku | pull only | none, 3 of 3 runs | 0/3 | 3–4 | 85K–123K |
| Haiku | hinted | one `memory$read` each | 3/3 | 2 | 23K–35K |
| Sonnet | pull only | `memory$recall`, 3 of 3 | 3/3 | 2 | 23K–34K |
| Sonnet | hinted | one `memory$read` each | 3/3 | 2 | 23K–34K |

Haiku never pulled: it searched the project's files, found nothing, and said
so, using three to four times the tokens. Told the key, it read it in one call
and answered. Sonnet pulled on its own and the hint changed nothing it needed.
Before the hint named `:key`, every hinted run's first `memory$read` passed
`:name` and spent a call on the error.

Six runs a model, once: a direction, not a rate.

### In other words, or another language: who reads the question? (`byj-tj23`, 2026-12-27)

Over the same 713 questions and labels, with Haiku, thirty questions to a
call: a model that gives the question more words to match on, one that picks
from the memories' names and first lines, and one that gives each *memory*, once,
the words people would ask for it in. Right of hinted, stored and proposed
together, each used only when the words match found nothing:

| way | calls | right of hinted |
|---|---|---|
| the words match alone | none | 51 of 121 (42%) |
| more words for the question | one a turn | 72 of 194 (37%) |
| more words for the memory | one a memory | 51 of 137 (37%) |
| a pick from names and first lines | one a turn | 109 of 210 (51%) |

Words written beforehand found nothing new. More words for the question
found 21 more needs and 52 more wrong hints. The pick was best, though its task is
the labels' own, which favours it; one question to a call, as a session
would send it, it did less well. Every 6th question, 119, with 29 needs:

| way | right of hinted | a call |
|---|---|---|
| the words match | 9 of 27 | none |
| and a pick, when it finds nothing | 19 of 70 | 4.4 s (median), $0.0007 |
| and a pick from the names alone | 17 of 87 | the same |

Six turns in seven would wait those four seconds, for a right hint in about
one of ten. So no model is called before the turn. But a name was nearly
enough to pick by, and the turn's own model reads the question anyway: it is
given the names.

Live, in the scratch project below: its three facts asked for in Korean, which
shares no word with the store, four times by Haiku and twice by Sonnet; then
six questions that need no memory, three on other things and three beside a
memory's subject, twice and once.

| model | told | found the memory it needed | median model calls | median input tokens |
|---|---|---|---|---|
| Haiku | nothing | 6 of 12 | 4 | 73K |
| Haiku | the names | 12 of 12 | 2 | 42K |
| Sonnet | nothing | 6 of 6, by `memory$recall` | 2 | 28K |
| Sonnet | the names | 6 of 6, by `memory$read` | 2 | 28K |

Told nothing, Haiku never looked for a memory before saying whether to deploy
on a Friday, and twice looked for the rounding rule in words that missed it.
Told the names, no model read a memory for the questions on other things (0 of 9
runs) or for two of the three beside a subject (0 of 6); asked to convert a logo,
both read the logo's colours, each time: a call wasted. Eight names cost
about 170 tokens a call. A first round, in which the names did not reach the
prompt for a reason not found, is not counted; the spike now says of each run
what it was told.

A few runs, eight names, one language: a direction, not a rate. How often a
model reads needlessly among thirty names, on a project's own questions, is
not measured live; asked only to pick, Haiku named one for 45 of the 119.

### Offline: would a hint of past turns do the same? No (`byj-nc3z`, 2026-12-26)

A turn is not told of the earlier turns its question resembles;
`memory$history` stays a pull (RFC-020). Measured before building:
`dev/brainyard/dev/history_hint_spike.clj` replays, in time order, 336
questions people asked in 5 repositories against the turns other sessions
had finished by then, 97 on average. A hinted turn is *related* when both
turns touched a file few turns touch.

| told | turns given a hint | hints related |
|---|---|---|
| 3 turns at random | 100% | 3% of 1008 |
| the 3 newest | 100% | 3% of 1008 |
| shared rarity 4.5 (this RFC's gate) | 57% | 8% of 415 |
| 8, and 0.3 of the question's own | 11% | 18% of 45 |
| 12, and 0.3 of the question's own | 4% | 26% of 19 |
| 8, 0.3, matching past answers too | 21% | 11% of 105 |
| cosine 0.3 of the two questions | 13% | 10% of 61 |
| cosine 0.5 | 3% | 18% of 17 |
| a session's first question, 8 and 0.3 | 32% of 34 | 25% of 16 |

Better than chance and not good enough: at the best setting about three
hints in four pointed at unrelated work, on one turn in 25. Read by eye they
were worse than the count: "commit" matched every other "commit", and a long
past prompt matched whatever shared its words. A memory is written to be
found, a key and a first line naming its topic; a question is not. Touching
the same file is a strict test and misses a related turn that touched none,
so the rates are low estimates, but the reading agrees with them. Three of
1,629 questions spoke of an earlier time, so waiting for one that does would
rarely fire either.

The live half was not run: it asks what a hint changes when it is right, and
these are seldom right. A `/loop`'s repeated prompt, matched with itself,
first made the strictest setting look 82% related; the spike counts each
question once.

## API

`brainyard.memory`: `keywords`, `rank` (opts `:min-terms :min-score
:min-cover :min-share :length :max :exclude :prior`).

`brainyard.session`: the leaf `:session/memory-hint` (node opts above, plus
`:line-chars :names-max :refresh-ms`), `memory-changed!`. The session ctx keeps the
listing in `:memory-cache`. The hint reaches the turn through the react
scope's `:in` as `:memory-hint`, which `react/init` appends to `user-context`.

Events (`:trace`): `:session.memory/hinted` `{:keys :matched}`;
`:session.memory/listed` `{:count}`, when the names were given instead.

Config: `:memory-hint?` (true).

## Invariants

| invariant | enforced by |
|---|---|
| A question's words are lower-case, three letters or more, without stopwords or possessives, stemmed; a memory is kept only past every gate, best first, and a question with nothing to match matches nothing. | `memory-test/a-question-finds-the-memories-it-shares-rare-words-with` |
| A long question's ordinary words reach no memory; a memory longer than the others scores less; a question about a memory still finds it, past the session tree's own gates. | `memory-test/a-hint-is-about-the-question-not-about-the-project` |
| A Korean question's words are matched without their particles, past the same gates. | `memory-test/a-korean-question-finds-its-memories` |
| A matching question gets the memory's key and first line in the turn's `user-context`, never the rest of it; a question that matches none gets the store's names alone, and nothing from an empty store or one past `:names-max`; every turn its own; the store listed once a session; on by default, off with `:memory-hint? false`. | `session-test/a-turn-is-told-the-memories-its-question-is-about` |
| A listing's non-text values are not memories (bd's `schema_version`). | `memory-test/a-person-lists-rewrites-and-deletes-through-the-store` |
| The hint sits after every cache breakpoint. | `user-context` is in `llm/volatile-zones` (RFC-015); nothing tests the hint's place in it beyond the session test reading it there |
| No turn is told of past turns. | nothing tests it: there is no such leaf |
| What the thresholds buy is what this RFC says. | `dev/brainyard/dev/memory_hint_spike.clj` and `memory_hint_replay_spike.clj`, `report` — spikes, run by hand |

## Known gaps

- **Other words, past the names' reach.** A store of more than `:names-max`
  memories names none; 40 was chosen, not measured (`byj-svr7`). And a
  question whose words match the wrong memory is told of that one and not of
  the names.
- **`min-score` is absolute**, and was tuned on 17 memories. The prior steadies
  a small store; a store of hundreds may want it raised. The spikes are how
  to tell (`byj-svr7`).
- **More than half the hints are still wrong**, by the labels above. A wrong
  one costs a line and its reading; what it does to an answer is not
  measured.
