# RFC-015 — Prompt caching

**Status:** implemented and measured live (`byj-gly.5`), through Bedrock
(`byj-gly.21`) — the direct Anthropic path shares the same body builder but has
no key here.

## Purpose

Specifies how the prompt is arranged and marked so a provider can charge the
stable part once instead of every call. brainyard sources:
`clj-llm/core/llm.clj` (`build-anthropic-system-blocks`,
`split-user-message-at-prefix`, `build-anthropic-body`, `build-anthropic-headers`),
`clj-llm/core/prompt.clj` (`user-cache-prefix`, input order),
`common/coact_agent.clj` (`coact-system-zones`),
`common/previous_turns.clj` (batched demotion); doc
`design/prompt-cache-arrangement.md`.

## Scope

**This layer decides** where the cache breakpoints go and what may sit before
them.

**It must not know** what any zone says — only how stable it is.

**It hands** a request body to the provider (RFC-006), and a constraint to
everything upstream: *the cached prefix must be byte-identical call after call*.

## Model

### Ascending volatility

The system message is assembled from ordered parts (`signature/system-parts`),
most stable first:

| part | changes when | measured |
|---|---|---|
| `preamble` | the signature or schema changes | 6,647 chars |
| `agent-core` | the binary or the channel config changes | 1,717 chars |
| `session-context` | tools, working dir, the tool registry or the session changes — it names the session and the agent under `### Session`, brainyard's `session-rows` (byj-gly.193, `agent-test/the-prompt-says-which-session-and-agent-this-is`) | 15,133 chars |
| `command-list` | a command file is added or edited; there only with `:enable-command-suggestions` (RFC-004) | varies |
| `history-context` | a turn ends (sessions only) | varies |
| `user-context` | **every turn** — it carries the timestamp | ~200 chars |

The order is the whole optimization: OpenAI caches long prefixes automatically
with no markers at all, so an unstable part placed early costs money on every
provider, marked or not.

`history-context` changes at every turn's end: its turns are demoted by a
fixed depth and the zone re-rendered, where brainyard demotes in batches of
10 to keep it byte-stable for several turns at a time (divergence
`history-fixed-depth`, RFC-004). On Anthropic and Bedrock the cached prefix
therefore ends at `session-context`, as the breakpoints below place it, and
OpenAI's automatic prefix ends there too. Behind `claude -p` the zone is not
in the cached system prompt at all: it heads stdin (divergence
`claude-cli-turn-zones-on-stdin`, "Other providers").

### Breakpoints

`llm/system-blocks` turns the parts into Anthropic content blocks and marks the
end of each stable zone with `{:cache_control {:type "ephemeral"}}`. Two rules
keep the marks worth having:

- **Never mark a volatile part** (`user-context`) or the last part: the tail
  changes every call, so a mark there buys a write and never a read.
- **Never mark below the minimum cacheable prefix** (`min-cache-prefix-chars`,
  4000 — brainyard's number). A shorter prefix caches nothing and still spends
  one of the four slots.

Measured here, that puts marks after `preamble` (~1,661 tokens), `agent-core`
(~2,091 cumulative) and `session-context` (~5,882 cumulative): three of the four
slots. The fourth is the turn's own, below; a call without it marks
`history-context` too, once there is one.

### The turn's iterations (`byj-mprr`)

brainyard spends its fourth mark on the user message, before its `iterations`
input, so the iterations themselves are fresh input in every call. Here a
think-act message carries them as blocks that only grow
(`signature/append-blocks`), and `anthropic-message` marks the last one, the
closing line after it unmarked. The next call of the turn, whose mark is a
block or two further on, finds that write by the API's own look back, and
reads the whole call before it. The system keeps at most the other three
marks (`system-blocks` `:message-marks`): none on `history-context`, which
the message's mark covers within the turn and the next turn changes. Under a
1h `:cache-ttl` those three all carry it, and the message's mark, the one
that churns, stays at five minutes.

Nova looks back for nothing: it reads only at a point the request names
again. So `nova-append-content` puts a `cachePoint` on the last two text
blocks, the first of them where the call before had its last, and the system
keeps two. With one point a second call read 2,736 tokens, the system's; with
two, 4,240.

Six files read one after another, six calls a run but one of five, every
answer right (us-east-1, 2026-12-29):

| model | | fresh | read | write | at list price |
|---|---|---:|---:|---:|---:|
| claude-haiku-4-5, one run | before | 48,650 | 44,595 | 8,919 | 100 % |
| | now | 276 | 76,927 | 24,892 | 61 % |
| nova-pro in one region, one of three alike | before | 46,144 | 48,209 | 6,311 | 100 % |
| | now | 283 | 78,961 | 21,390 | 71 % |

A longer turn saves more. Through a cross-region profile
(`us.amazon.nova-pro-v1:0`, one run) half the calls read little or nothing of
the one before, and what they wrote costs a quarter more than fresh input:
the profile routes a call to a region that may not hold the cache. Claude
through its `us.` profile read every time.

**The parts are carried, not re-found.** brainyard locates each zone inside the
joined system string with `str/index-of` and warns when it fails; its own design
doc calls that "fragile across recomposition" and says zone texts should be
passed explicitly end-to-end. They are, here: `build-messages` attaches
`:parts`, and `anthropic-body` uses them or falls back to the plain string.
They are the same words as `:content`, so nothing sends both: `openai-body`
drops them, and `:agent.llm/request` says each zone by name and length,
`[["preamble" 2843] …]` (byj-tky).

### TTL

`:cache-ttl "1h"` marks every boundary except the last with
`{:type "ephemeral" :ttl "1h"}` and sends
`anthropic-beta: extended-cache-ttl-2025-04-11`. Anthropic requires longer TTLs
to precede shorter ones, which this layout satisfies by construction: the
earlier zones are the stabler ones, and the last mark is the one that churns.
The default stays `5m`, because a 1h write costs about twice a 5m write and the
trade depends on turn cadence — brainyard reached the same conclusion and left
it opt-in.

### Other providers

- **OpenAI** caches prefixes automatically. `openai-body` adds only
  `prompt_cache_key` (routing) and `prompt_cache_retention "24h"` (when the TTL
  is not `5m`), gated to `:openai` because a strict OpenAI-compatible server may
  reject an unknown parameter.
- **claude-code** takes a flat system prompt on the command line; the CLI caches
  on its own, the system prompt whole, and its reported cache tokens are read
  back. Whole is what made it costly: a zone that changes anywhere in it is
  the whole prompt written again, and the last two zones change every turn
  (`history-context`) and every minute (`user-context`'s clock). In the
  person's sessions (2026-11-28, 1,571 think-act calls on sonnet), cache writes
  were about 83 % of the input cost; 93 % of a new turn's first calls within
  five minutes of the last call, and 40 % of the calls inside a turn, wrote the
  ~21 k-token prompt again. So those two zones head the user's text on stdin
  instead (`llm/claude-cli-turn-zones`, `claude-cli-prompt`, byj-2ez), and the
  system prompt is the same for every call of a session — divergence
  `claude-cli-turn-zones-on-stdin`.

  **Within a turn, stdin only grows** (byj-0p58). The API reuses a prompt up
  to a block an earlier call marked, and the CLI marks the last one alone. As
  one text, whose end is different in every call, stdin was written again
  whole by each: in one long session (191 opus calls, 2026-12-28/29) 21.0 M
  tokens were written, 69 % of them exactly what the call before had sent. So
  a call that gives its input's records (`signature/append-blocks`; think-act's
  `iterations`) goes as one stream-json message of blocks
  (`llm/claude-cli-append-stdin`): the turn's zones, the question, then a
  block an iteration, with nothing after them. The line that closed the user
  message ends the system prompt instead, and an image follows the record of
  the iteration that read it, not the head of the message, where a new one
  moved everything. byj places no `cache_control` of its own: its ttl must
  agree with the CLI's (an hour, or five minutes, by the person's plan), and
  a call where it does not is refused with a 400.

  Measured on one task, six files read one after another (2026-12-29; haiku
  three times each way, sonnet once; every answer right): tokens written went
  from 229 k to 116 k on haiku over the three, in 25 calls and 24, and from
  81 k to 36 k on sonnet, in six calls each. A sonnet call wrote 5.0 k, then
  9.1 k, 13.5 k, 17.5 k and 22.0 k before, and 4.4–4.7 k each now.

  What still writes a turn's text again: a compaction, which rewrites records
  (RFC-014), and images `:max-turn-images` lets go, from the first one's
  place on. Those go several at once, past twice the setting (byj-vo71): one at
  each read, they had 15 calls of one session's 13 turns write the turn again,
  for 47 images.

  **A message whose start repeats is marked where it ends** (byj-xve3). Calls
  that are no turn's iterations, the auto-mode classifier's, repeat a head and
  change the rest. A predictor's `:stable` inputs (RFC-005) make that head
  (`signature/stable-head`), and the message goes as two blocks, the head
  with a mark of byj's own (`llm/claude-cli-stable-stdin`; on the Anthropic
  path `anthropic-message`). The CLI's own mark must then have the same ttl,
  so such a call, and no other, runs with `FORCE_PROMPT_CACHING_5M=1`: the
  cheaper write too, for what is read again within the turn or not at all. A
  CLI that refuses the mark all the same is asked again without it. What it
  saved: RFC-012 "What a verdict costs".
- Everything else ignores `:parts` and sends what it always sent — the
  OpenAI-format body without them: it had sent them beside `content`, the
  prompt twice (byj-tky).

### Accounting

`anthropic-usage` follows brainyard: the three input categories do not overlap,
so `:input-tokens` is `fresh + cache_read + cache_write`, and the split is kept
under `:cache {:read-tokens :write-tokens}`. The same shape is read from the
claude-code CLI.

## Measured live

Through the real loop, `byj ask -p bedrock -m us.anthropic.claude-haiku-4-5-20251001-v1:0`,
in a fresh working directory so the prefix started cold (2026-09-18):

| call | input tokens | cache read | cache write |
|---|---:|---:|---:|
| 1 | 6,647 | 0 | 6,549 |
| 2 | 6,647 | 6,549 | 0 |
| 3 | 6,647 | 6,549 | 0 |

**98.5% of the input is served from cache from the second call on**, which is
the whole arrangement working: the marked prefix — preamble, agent-core,
session-context — is byte-identical across calls, and only the question and the
iteration history are re-billed. Changing the working directory changes
`session-context` and starts a new prefix, which is why call 1 above writes:
the zone boundaries are real, not decorative.

### Amazon Nova on Bedrock (byj-gly.37)

Nova takes explicit cache points too — up to four, a 1K-token minimum, five
minutes, at most 20K tokens cached — but only through its own body: Converse's
`cachePoint` is refused by an aws CLI older than its model, and invoke-model
passes a body through unvalidated, as it does Anthropic's. So a Nova model
gets the messages-v1 body with a `cachePoint` key on each block where
`system-blocks` would put `cache_control`, never with a `ttl` (Nova refuses
one). Measured with `amazon.nova-micro-v1:0` in us-east-1 (2026-10-10):

| probe | input tokens | cache read | cache write |
|---|---:|---:|---:|
| raw body, call 1 | 11,099 | 0 | 11,095 |
| raw body, calls 2 and 3 | 11,099 | 11,095 | 0 |
| a 3-turn session through the port, all calls | 21,035 | 15,842 | 4,911 |

The same raw body through the cross-region profile `us.amazon.nova-micro-v1:0`
wrote both times and read neither — AWS says cross-region inference "may lead
to increased cache writes"; two calls, so a sighting, not a rule. Two
separate `ask`s read only the agent-core zone, since each is a session with its
own `session-context`; turns of one session read it all.

OpenAI's models on Bedrock have no explicit caching through Converse — gpt-oss
not at all, GPT-5.6 and later only through the Responses API — so the Converse
path carries no markers by design, not by omission.

Converse and Nova report `inputTokens` as what was neither read nor written;
`bedrock-converse-usage` sums the three, as `anthropic-usage` does — before,
a cached call was reported as a 4-token one.

## What this asks of everything upstream

A cached prefix pays only while it is byte-identical. That makes three rules
that belong to other layers:

- **No wall clock in a stable zone.** The turn timestamp lives in
  `user-context`, after every breakpoint.
- **Deterministic ordering** of tools, zones and inputs — the tool listing is
  sorted, the zone order is a vector, not a set.
- **Compaction must be inert under budget** (RFC-014): a turn that fits rewrites
  nothing, so the prefix survives. When compaction does fire it invalidates from
  the first changed zone onward, which is the price of fitting in the window at
  all.

## API

`brainyard.signature`: `system-parts` (the parts, in order), `build-messages`
(now attaches `:parts` to the system message).

`brainyard.llm`: `system-blocks`, `anthropic-body`, `anthropic-usage`,
`bedrock-anthropic?`, `bedrock-nova?`, `bedrock-native?`, `bedrock-body`,
`bedrock-converse-usage`,
`openai-body`, `min-cache-prefix-chars`, `volatile-zones`; `anthropic-headers`
adds the beta flag.

Config (RFC-013): `:prompt-cache?` (default true, and on the `:anthropic`
provider spec), `:cache-ttl` (`5m`), `:prompt-cache-key`.

## Invariants

| invariant | enforced by |
|---|---|
| Marks land at stable zone ends, never on a volatile part, the last part, or a prefix below the minimum. | `cache-test/breakpoints-land-on-stable-zone-boundaries` |
| A 1h TTL marks all but the last boundary and sends the beta header. | `cache-test/ttl-marks-all-but-the-last-boundary` |
| Without parts, or with caching off, the body is exactly what it was before. | `cache-test/caching-off-or-unavailable-sends-what-it-always-sent` |
| Cache reads and writes are counted, and a call without them reports none. | `cache-test/cache-tokens-are-accounted` |
| The system prompt goes once: no body but Anthropic's and Nova's reads `:parts`, an OpenAI-format body leaves them out, and the request event gives each zone's name and length. | `cache-test/the-system-prompt-goes-once` |
| A Nova model on Bedrock goes through invoke-model with a `cachePoint` on each block an Anthropic mark would close, never with a ttl; without parts or with caching off, one plain block; OpenAI's on Bedrock go through Converse unmarked. | `cache-test/bedrock-routes-by-model-family`, `cache-test/bedrock-nova-carries-cache-points`, `cache-test/bedrock-converse-for-everything-else` |
| Bedrock's input tokens are fresh + read + write, whichever key names the model uses. | `cache-test/bedrock-invocation-and-usage` |
| Behind `claude -p`, each call of a turn sends every block of the one before it and adds to them; the closing line is the system prompt's; an image follows the record of the iteration that read it, and comes first when it has none. | `images-test/a-claude-calls-stdin-only-grows-within-a-turn`, `images-test/an-image-with-no-record-of-its-own-comes-first` |
| A turn's iterations are marked for the cache on the Anthropic path at the last block and on Nova's at the last two, a request never over four marks, `history-context` unmarked then; with caching off, and through Converse, the message is one text as before. | `cache-test/a-turns-iterations-are-cached-as-they-grow` |
| A message with a `:stable-head` is sent to the letter as two blocks, the head alone marked, with five-minute marks asked of the CLI; refused, it is sent again unmarked; no other provider is sent the key. | `wire-test/what-stays-the-same-is-marked-for-the-cache` |
| OpenAI's parameters are sent only to OpenAI. | `cache-test/openai-takes-its-own-parameters` |
| The zones a breakpoint covers are byte-identical across a turn's iterations, and ordered most-stable first. | `cache-test/the-cached-prefix-is-byte-stable-across-iterations` |

## Known gaps

- **The direct Anthropic path is unexercised.** It builds the same body through
  the same `anthropic-body`; only the transport differs. No key here
  (`byj-62k`).
