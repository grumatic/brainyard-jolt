# RFC-001 — Kernel and userspace

**Status:** implemented.

## Purpose

Specifies the one seam everything else hangs from: `src/` provides mechanism,
and everything about *what the agent does* is data that can change without a
rebuild — loop trees, predictor specs, prompts, and per-project params.

This is samizdat's standing rule, applied to brainyard. brainyard expresses its
loop as a behavior tree built by Clojure functions (`coact-behavior-tree`); here
the same tree is an EDN resource, and the functions it names are the only code.

## Scope

**This layer decides** where behaviour lives and how it is found at runtime.

**It must not know** what any particular loop, predictor or prompt says.

**It hands** resource names and file roots to the tree loader (RFC-002) and the
predictor loader (RFC-005).

### The two halves

| kernel — `src/brainyard/` | userspace — data |
|---|---|
| `effect` — tasks, policy, supervision on ebb (RFC-009) | |
| `bt` — tree interpreter | `resources/brainyard/loops/*.edn` |
| `agent`, `session` — leaf fns | the trees that wire them |
| `predictor`, `signature` — prompt assembly | `resources/brainyard/predictors/**.edn` |
| `llm` — providers; `words` — which project's words (byj-8wu) | `resources/brainyard/prompts/*`, `resources/brainyard/tools/descriptions/*`; a project's `.brainyard/words/` over them |
| `config` — the key schema and its layers (RFC-013) | `~/.brainyard/config.edn`, `<working-dir>/.brainyard/config.edn`, `BY_*` |
| `permission`, `sandbox` — the tool gate and seatbelt (RFC-012) | `resources/brainyard/hooks/tool-*-gate.edn`; `--ask`/`--allow`/`--deny` globs and effect sets |
| `hooks`, `hookbox` — the hook bus (RFC-011) | `resources/brainyard/hooks/*.edn` built-in hooks; `.brainyard/hooks/<id>.edn` + `.clj` user hooks |
| `tools`, `discovery` — primitive capabilities | `resources/brainyard/tools/*.edn` primitive specs |
| `tool-lisp`, `toolbox` — user tools (RFC-010) | `.brainyard/tools/<name>.edn` + `.clj` user tools; `.brainyard/programs/<id>.edn` params, `.brainyard/predictors/user/*.edn` |
| `main` — CLI; `cli-help` lays out its help | a `--loop FILE` tree, a `--params FILE` record; `resources/brainyard/cli/help.edn`, the help's words in brainyard `by`'s layout: the commands, a command's subcommands or options, one subcommand |

**The test for which half a change belongs in:** *could the agent's behaviour
change this way without a rebuild?* If it is behaviour and the answer is no, it
is in the wrong place. A leaf fn is mechanism — it does one named step — and a
decision about *when* that step runs belongs in the tree.

## Model

```
resources/ (classpath; baked into the binary by :jolt/build :embed)
   brainyard/loops/*.edn ───────── agent/load-tree ─ bt/expand ─ bt/validate ─ bt/tick
   brainyard/predictors/<id>.edn ─ predictor/load-predictor ─ predictor/run
   brainyard/prompts/*.md ──────── the words a predictor or an agent reads
   brainyard/tools/descriptions/ ─ tool-words/description, tool-words/says
<agent-dir>/words/<the same path> ──────── an agent's own, for its turns alone (byj-g6eq)
<project>/.brainyard/words/<the same path> ── words/text, words/edn-map: before the bundled file
<working-dir>/.brainyard/ then ~/.brainyard/
   predictors/user/<name>.edn ──── user predictors (user/ ids only)
   programs/<id>.edn ───────────── params (first layer with a record wins whole)
```

**A project's own words** (byj-8wu). The words in `prompts/` and
`tools/descriptions/` are read through `brainyard.words`, which finds the
project's file at the same path under `.brainyard/words/` first, as
`resolve-tree` finds `.brainyard/loops/<name>.edn` before the bundled loop: a
text file whole, an EDN map key by key, merged onto the bundled one. So a
built `byj` says something else to the model in one project with no rebuild,
which is what moving the words out of `src/` was for (byj-2e8). The project is
the turn's: `make-ctx` makes its tools and zones under
`words/*project-dir*`, and its `:bindings` carry the same into every leaf
(`bt`) and tool call (`tools/call-tool`). A turn's record says what it was
given — `:agent.words/overlaid`, and `:agent.words/not-read` for a file or key
no bundled words have, which would otherwise change nothing silently. The
directory is the person's, as a loop is: no tool writes it (RFC-012).

A primitive tool's spec (`tools/<name>.edn`) and a built-in predictor's
(`predictors/<id>.edn`) say what they do as well as what the model reads, so
an overlay of one changes its words and nothing else (byj-8wu.1): a tool's
`{:description …, :desc {arg … :result …}}`, a predictor's fields'
`{:desc {field …}}` — `words/spec-words`, applied by `tools/worded` to the
turn's primitives and by `predictor/load-predictor` to a built-in predictor;
the predictor's instructions are a `prompts/` file already. Any other key —
`:effects`, `:impl`, `:path-params` — is named as changing nothing.

Not overlaid: `prompts/schemas.edn`, the shared schemas' descriptions, which
reach no request (RFC-030); and what a gate decides by,
`permission/read-only.edn`, which is behaviour, not words. And nothing read
once at load: a `def` that read words would hold the bundled ones whatever
project runs (`words-test/no-word-is-read-once-at-load`).

A candidate wording is measured as a candidate loop is: `byj loops eval
--words DIR` runs the loop in force with the project's words against it with
DIR's, each in its own clones (RFC-071 "A candidate wording", `byj-8wu.2`);
the person copies a winner in.

**Resolution order for a tree name**: a classpath resource first, then a file
path (`agent/resolve-tree`). For a predictor id: the bundled resource, and only
for `user/` ids a file under the predictor roots. For params: dynamic, then the
params roots in order, then the spec default (RFC-005).

**Why resources are embedded.** `jolt build` links code, not data; without
`:jolt/build {:embed ["resources"]}` a built `byj` resolved its trees
relative to the working directory and failed anywhere else (samizdat hit the
same wall). The binary built by `jolt build:byj` runs from any cwd.

**Why some namespaces are named in `:include`.** `jolt build -m brainyard.main`
bakes only the namespaces `brainyard.main` reaches by `:require`; one reached
only by `requiring-resolve` — as a namespace is when a static require would
be a cycle — is left out, and
the binary's lookup dies with "Could not locate … on the source roots" while
`jolt run` and the suite, which load from source, never see it (provenance
P-43). `:jolt/build {:include […]}` names each such namespace; none needs naming
today.

## API

| fn | contract |
|---|---|
| `(agent/resolve-tree name)` | Tree data for a resource name or file path. Throws naming both places when neither exists. |
| `(agent/load-tree name)` | `resolve-tree` then `bt/expand` with `resolve-tree` as the include loader. `nil` is the bundled ReAct loop. |
| `(agent/make-ctx opts)` | The tick context: `:config :lm :registry :tools :zones :params :on-event`. Fills `:predictor-roots` and `:params-roots` from `:working-dir` when absent. |
| `(words/text path [project-dir])`, `(words/edn-map path [project-dir])` | The words at `path` under `resources/brainyard/` (`"prompts/answer-format.md"`), as `project-dir` (default `words/*project-dir*`) has them: its `.brainyard/words/` file whole, or an EDN map's keys merged on. With no project or no overlay, the bundled words, byte for byte. Read again once the overlay changes (a listing at most a second old). |
| `(words/overlays project-dir)` | What the project overlays, `[{:path :keys?}]`, with `:problem` or `:unknown-keys` for what changes nothing. |
| `(predictor/default-roots dir sub)` | `[<dir>/.brainyard/<sub> ~/.brainyard/<sub>]`, project scope first. |

## Invariants

| invariant | enforced by |
|---|---|
| A tree is validated against the registry before it runs; an unregistered fn fails fast, naming every missing fn. | `agent/run-tree!`; `agent-test/bt-semantics`. |
| Replacing the tree and registry changes the loop with no change to `src/`. | `agent-test/loop-is-data`. |
| The bundled trees and predictors resolve from a built binary run outside the repo. | Not enforced by a test. Checked by hand: `target/byj --print-predictor react/think-act` from `/tmp`. |
| Every namespace `src` reaches by `requiring-resolve` is in the built binary: `brainyard.main` reaches it by `:require`, or `:jolt/build :include` names it. | `release-test/every-lazily-resolved-namespace-is-in-the-binary`. |
| A built-in predictor is never redefined from disk. | `predictor-test/loading`. |
| Moving words the model reads from `src/` into resources (byj-2e8) changes no byte it is sent unless the commit says so by re-recording the held prompts (RFC-005). | `prompt-golden-test/a-react-turn` and the six cases beside it. |
| A project's `.brainyard/words/` file is what the model is sent where the bundled one would be — a prompt's zone, a predictor's instructions and fields, a primitive tool's words, a tool's description and what a tool or a gate says, a leaf's notice — and with none the bundled words are sent byte for byte; a turn's events name the overlays it read and those that change nothing. An evaluator predictor (RFC-005, `loops/judge`) is the exception: it is read and run with the bundled words alone (byj-60wn.3). | `prompt-golden-test/a-turn-in-a-project-with-its-own-words`, the seven cases beside it, `words-test`, `words-test/an-evaluator-predictor-reads-no-overlay` |
| An agent's own `words/` (`<agent-dir>/words/`, bound as `words/*agent-dir*` from the run's `:agent-dir`) is read before its project's for that agent's turns alone: a text whole, an EDN map's keys over the project's over the bundled; its caller and every other agent read the project's. | `words-test/an-agents-own-words-overlay-its-projects`, `agents-test/an-agents-own-words-reach-its-prompt-and-no-one-elses` |
| `src/` holds no sentence of more than a dozen words, docstrings aside, but those in `test/fixtures/src-prose.edn`, each with why: a person reads it (`:cli`, `:doc`). One the model reads goes in `resources/brainyard/prompts`, or a tool's — its arguments', its result's and what it says back — in `resources/brainyard/tools/descriptions` (byj-2e8.9). | `src-prose-test/src-keeps-no-prose-the-model-reads`. |
| The CLI's help names every subcommand `main` dispatches, and no other. | `cli-help-test/every-dispatched-subcommand-has-help`. |
| Every flag a usage line or an option in the help names is one `parse-args` accepts. | `cli-help-test/every-flag-the-help-names-is-parsed`. |
| `-h` shows the page of the command it names, by its name or an old one, wherever options stand before it: the help reads the command `parse-args` parsed, not the raw words. | `main-test/the-help-is-the-commands-wherever-the-options-stand`. |
| An option `parse-args` does not know stops every command before it runs, with exit 2 and that command's help; only `-h` comes first. | `main-test/an-unknown-option-stops-every-command`. |
| No command named is `run`, whose first questions are `-q TEXT`'s, a turn each in order (byj-gxh; bare words were one until then, byj-4dx); `byj run WORD…` is refused, saying so; `--prompt TEXT` makes `run` `ask`, one question answered and done (`-p` stays `--provider`); `--attach` with no command is `ask` (byj-4dx). | `main-test/run-is-the-default-and-prompt-asks-one-question`. |
| A first bare word that names no command is refused before any turn or saved session — `unknown command WORD` on stderr with how to ask instead, exit 2; with `--json`, `{"error": "unknown command WORD"}` on stdout, exit 1, so a client probing for a command this byj does not have gets an answer it can read (byj-tyz, byj-gxh). | `main-test/a-command-byj-does-not-have-asked-for-as-data-is-refused-not-asked`, `main-test/options-stand-before-the-command-as-after-it`. |
| `programs eval` and `compile` say a model, tier, dataset or split they cannot have in one line and exit 1, never as an unhandled exception. | `main-test/a-measurement-that-cannot-be-had-is-said-in-a-line`. |

## Known gaps

None known.
