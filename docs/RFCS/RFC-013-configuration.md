# RFC-013 — Configuration

**Status:** implemented (`byj-gly.6`; project root `byj-gly.25`).

## Purpose

Specifies where a run's settings come from: one declared schema of the keys the
kernel reads, and one resolver over the layers that can set them — so a project
can fix a policy once instead of repeating flags, and every key can say where
its value came from. brainyard sources: `agent/core/config.clj` (schema,
`resolve-config`, `get-config`), `core/feature.clj` (features as a view over
the schema), `core/env_files.clj` and the dotenv loader; docs `core/config.md`,
`specs/configuration.md`.

## Scope

**This layer decides** what a key means, what it defaults to, and which layer
wins.

**It must not know** what any key does — the kernel reads the map it produces.

**It hands** `{:config :sources :problems :files}` to the CLI, which passes
`:config` to `agent/ask` (RFC-003) unchanged.

## Model

### The schema

`brainyard.config/config-items` is a flat map, `key → {:type :default :doc :family?}`,
covering every key the kernel reads (227 on 2026-11-29). `config/defaults` is what
`agent/default-config` now *is*, so a key cannot be read without being
declared. `:type` is one of `integer number boolean keyword string vector set
object`; it drives coercion of strings and validation of file values, as
brainyard's does. brainyard's schema is ~190 keys; the shape is the same.

### The layers

```
schema default  <  ~/.brainyard/config.edn  <  <project-dir>/.brainyard/config.edn
                <  <project-home>/config.edn  <  caller (CLI flags, or :config passed to agent/ask)
                <  BY_* environment
```

**The person's own for a project** (`:local`, `byj-1yz3`) is
`<project-home>/config.edn`, in the project's folder of the home — a linked
worktree's, its main checkout's (`projects/own-home`) — over the project's
`.brainyard/config.edn`, which the repository shares, and never committed:
what one person wants of a project that is not the team's, a connector of
theirs above all. It is written only when asked for by name (`byj config set
--scope local`, `configbox/scope-file`), its snapshots kept apart from the
project's. `load-config` says each file's own (`:layers`), and `byj config
--json` each scope's `:mcp-servers` (`layers.mcpServers`, an `:env` value
masked), for a client that writes one server into one scope (`byj mcp set`,
RFC-024). `project-connectors-test/the-persons-own-config-for-a-project-is-a-layer-over-the-projects`.

`load-config` returns the merged map, and `:sources` naming the layer each key
came from (`--print-config` prints both). Environment beats everything, as in
brainyard: a set variable wins over any persisted or in-memory layer.

brainyard reads **one** file — the project's if it exists, else the user's.
Here the user's file is the floor and the project's is merged over it
(divergence `config-files-merge`), so a machine-wide default survives a project
that sets one key.

An empty or blank environment variable is not a layer: it falls through, as
brainyard's `resolve-var` does with `:blank-as-unset?`.

**The person's file** is `~/.brainyard/config.edn` from `config/user-home`:
$HOME, unless the `brainyard.user-home` property or, in a process a test
started, `BY_USER_HOME` names another home (`fx/carried-env` carries the one
to the other, as the project registry's). A test run sets it to its own empty
home, the one its registry is kept in, so no test reads the person's servers,
hooks or model: a byj that sim-test started launched the person's MCP
servers, whose output hid the prompt it waited for (`byj-tazd`).

### The project root

`:project-dir` is where `.brainyard/` lives — config.edn, tools, hooks,
predictors and programs — and the default `:allowed-dirs` root. Unset, it is
brainyard's walk: `BY_PROJECT_DIR`, else the nearest directory at or above the
working directory holding `.git`, else the working directory. So an agent
started in `src/deep/` still uses the project's settings and may read the whole
project. A worktree's `.git` file counts as a root here, where brainyard
requires a directory (divergence `project-root-git-walk`).

Outside git, byj looks once more before the working directory (`byj-84c.2`,
RFC-016's second revision): the nearest directory above it whose
`.brainyard/` holds something the project shares
(`config/project-shared-entries`: `config.edn`, `profile.edn`, `agents/` and
the rest — `config/find-brainyard-root`). One holding only what an older byj's
run left there, `sessions/` or `logs/`, marks nothing; nor does byj's own home
(`$HOME`, or the registry's home a test run is given). A project outside git
is one project from any of its subdirectories, as its sessions are kept by
the project's path (divergence `project-root-brainyard-walk`).

### The file

brainyard's shape, so the same file serves both:

```clojure
{:agent {:config {:max-iterations 8 :tool-run? false}}
 :permissions {:mode :ask-each-time}}
```

Keys live under `[:agent :config]`; `[:permissions :mode]` and
`[:permissions :allowed-dirs]` are bridged onto the flat `:permission-mode` and
`:allowed-dirs` keys. A persisted `false` shadows a `true` default, because the
layers merge on key presence, not truthiness.

**A bad file never stops a run** (divergence `config-file-never-throws`).
Unreadable EDN, a schema key at the top level (brainyard's
`::misplaced-config-keys`) or in a section that is not its own
(`[:agent :memory]`, a misspelled `[:agnt :config]`; `byj-1v78.79`), an unknown
key and a value of the wrong type are
each reported as a problem — printed by the CLI, returned by `load-config` —
and skipped. brainyard throws on unreadable EDN. `:permission-mode :bypass` is
reported and skipped too, here and in a `.env`: a person chooses it for a run,
and no file does (RFC-012 "Bypass asks nobody", byj-br8z).

**Another program's keys are not unknown** (`byj-ahf.21`, divergence
`other-programs-declare-config-keys`). A program that keeps its own keys in the
same `[:agent :config]` declares them in
`~/.brainyard/config-keys/<program>.edn`, `{:program "…" :keys [:k …]}`, and
byj stops calling them unknown (`declared-keys`); it neither reads nor checks
them, and an unreadable declaration declares nothing. A program installs its
own declaration when it is set up, so the keys a person sets for it draw no
warning; byj names none of them.

### The environment

A key's variable is derived from its name: `BY_` + `SCREAMING_SNAKE`, with a
trailing `?` dropped — `:tool-run?` → `BY_TOOL_RUN`,
`:tool-deny-effects` → `BY_TOOL_DENY_EFFECTS`. Values are coerced by the
declared type (`"process,fs/write"` → `#{:process :fs/write}`). brainyard
writes one `:env-fn` per key by hand and derives nothing; the convention it
follows is exactly this rule (divergence `config-env-from-type`).

A run's `env-fn` reads its environment's files too (`brainyard.env-files`,
`byj-tbku`, `byj-o2mg`), so they set config keys as well as provider
credentials. They are kept in the person's home, never in a work tree, two
of each layer — a `.env` and a `.secrets.env` — merged, each filling what
the one below it left unset:

```
~/.brainyard/          <  <project-home>/         <  <project-home>/sessions.env/<id>/
  .env  .secrets.env        .env  .secrets.env          .env  .secrets.env
                                                  <  the process's own environment
```

- **What a `.env` gives** reaches what the session starts (below), the bash
  tool among them, where the model can read it: what a command line tool
  needs. **What a `.secrets.env` gives** reaches byj itself (a provider's
  key, a config key), an MCP server whose spec names it (`:needs`, `${VAR}`
  in its `:env` or `:args`), and a model run as a process the keys its
  provider reads (`llm/process-secrets`: Claude Code's token or key,
  Codex's) — never the bash tool, a task or a child's environment, so the
  model is not shown it by asking for the environment. A `${VAR}` of a
  secret in a server's `:args` is left as written and the variable passed in
  its environment, for a server that reads it there: an argument is what any
  process sees (`ps`). A hosted server's token header goes in the spec's
  `:headers`, given to mcp-remote as a file (RFC-024, `byj-59pf`).
  A `.env`'s value of the same name wins over a secret's
  (`env-files/secret?`). This keeps a secret out of the model's sight; it
  does not stop a process of the person's from reading another's
  environment or the file itself — the bash tool under no sandbox of its own
  can (RFC-012 "Paths", decided in `byj-o2mg.6`).
- **The project's files** are in its folder of the home
  (`env-files/project-file`); a linked worktree with none reads its main
  checkout's (`env-files/project-target` is where both are written); else the
  nearest folder up's home's. `byj project path --json` names them (`env`,
  `secrets`).
- **The work tree's own `.env`** is the application's, which the application
  reads itself. byj read it as the project's until `byj-o2mg`, and reads it
  for one more release as `:tree`, below the home's, saying so once a session
  (`session/refresh-env!`); `byj doctor` names the keys in it that look
  byj's. The person's file is never it: a folder under `~/.brainyard` (a
  chat's home) walks past it.
- **A session's own files** (`persist/session-env-file`) are kept beside its
  folder in the home, not in it, so nothing that copies, shares or exports a
  session's folder carries them. A fork **reads its parent's, never a copy**:
  it names the session it came from (`persist/env-parent-file`), in the same
  project only, and its parents' files are read below its own as `:parent`
  (`persist/session-env-chain`). Deleting a session removes its files unless
  a fork still reads them, which a later delete or `prune!` removes once none
  does. Neither sets a `:permissions` key's variable nor a `BY_SANDBOX*` one
  (`:refused`): they are the files an agent could reach, and what it wrote
  would loosen its own permissions from its next turn. A project's files set
  them as its config.edn does.
- **Never copied.** `env-files/env-file?` names an environment's file; a new
  worktree's is linked to the checkout's (`worktree/include!`), one file to
  change or revoke.
- **Its owner's alone.** byj writes each with mode 600, a folder made for it
  700 (`env-files/write!`, `set-value!`). A `.secrets.env` anyone else can
  read is not read, a `.env` so is, and either is said (`:problems`), since a
  copy made by `cp`, `tar` or a sync loosens it. Each is in every call's
  `:denied-paths` (`permission/denied-list`), whatever the config says, and
  so is every other project's (`permission/held-entry`, `byj-1h5k`).
- **The process's own variables win**, a blank one falling through, as before.
- **Read again at each turn's start**, with the config (`session/refresh-env!`
  before `refresh-config!` reloads): the names that changed are said, never
  their values, and an MCP server whose spec names one (`${VAR}`, `:needs`)
  is started again (`mcp/spec-vars`, `mcp/reconcile!`). A key a provider takes
  from the environment is read again at each call (`llm/with-env-creds`), so a
  key written after the session opened reaches its next call; one the caller
  gave explicitly stays.
- **What a session starts gets what the `.env` files give**
  (`env-files/process-env`): the bash tool, a task, a team member or a
  workflow stage, an MCP server, a model run as a process (claude, codex).
  The keys that came from the person's, the work tree's or the project's
  file are named in the child's `BY_ENV_FILE_KEYS`, which a byj child reads as
  unset and takes from its own files — a byj started for another project gets
  that project's values, and its own secrets. The session's own keys, and a
  fork's parents', are not named: they reach a child byj as its environment
  and win there as in the parent.

An env-fn made by `launch/env-fn` carries its box as metadata
(`env-files/box-of`), so whatever holds it — a ctx, a subagent's, an MCP box —
reads the files as they stand. **byj writes them, so no program has to**:
`byj env [--session ID] --json` says each key with its kind, its layer, its
value masked and the MCP servers that need it; `byj env set NAME [--secret]
[--scope user|project|session]` takes the value on stdin, never as an
argument; `byj env unset NAME [--secret]`, refused when only the other file sets
NAME (`byj-1v78.19`, `main-test/an-env-unset-that-would-leave-the-secret-is-refused`). `_byj/session/env` (RFC-053) does the same for
an open session.

### Keys that guard combine

A permission key that guards — `:tool-deny-tools`, `:tool-deny-effects`,
`:denied-paths`, `:tool-approval-patterns`, `:tool-ask-effects`, each
`:merge :union` (`config/union-keys`, `byj-4t9n`) — is the union of every
layer that sets it, in layer order, distinct: a later layer adds a refusal or
a question and never takes an earlier one's away. A person's own config for a
project cannot drop the team's denies by setting `[]`, nor a flag the
user's. As Claude Code merges permission rules across its scopes, a deny
anywhere wins. The default holds only when no layer sets the key, as before;
a mode (`:permission-mode`) and an allow list still replace. `byj config
--json` says each scope's own value of a key (`items[].scopes`) and that a
guard combines (`combines`)
(`project-connectors-test/a-guard-combines-across-the-layers-and-is-never-taken-away`).

### Per-entry keys

A key whose item says `:merge :entries` is merged entry by entry across the
layers, each entry's own keys over the one below (`config/merge-layer`).
Entry names are strings, whichever form a file wrote them in. `:mcp-servers`
is the one such key (byj-gly.220). A project file's entry changes only what it
names. The `/mcp` commands edit only the project's own entries
(`session/own-servers`): add, enable/disable (just `:enabled`), and remove. A
server that lives in the user file is removed with `--user`, or disabled for
the project (`mcp-test/slash-mcp-edits-only-the-projects-own-servers`).
`:hidden-tools` stays a flat list: `/mcp hide|show` starts from the project's
own list, else the user's, and never from a flag or the environment.

### Showing a value

A config value is only ever shown through `configbox/shown`: an MCP server's
`:env` values are `••••` whatever they look like, and any other secret-shaped
string is redacted. That covers the "config changed" notice (which, for
`:mcp-servers`, names the servers added, removed or changed — `+a −b ~c` —
rather than printing their specs), `config$read`'s `:value`/`:default`,
`config$reload`'s `:from`/`:to`, and `config$set`'s `:was`/`:now`. The notice
printed a user file's token into the transcript and the session snapshot, and
the commands handed it to the model (byj-gly.235,
`configbox-test/a-config-value-is-shown-masked`).

### Named values

A key may name the values it takes (`:enum` in its schema entry, e.g.
`:output-style` → `[:default :concise :explanatory]`); `valid?` refuses any
other, so a write of one is refused at the schema step, and `/config`'s editor
lists them on Enter, the one in force marked, rather than opening the value for
editing (RFC-028, byj-vnec).

A `set` key (`:tool-ask-effects`, `:tool-deny-effects`) takes `a,b,c` from a
string, or the set written out: `#{:process :fs/write}`, and `#{}` or `[]`
for the empty set, which a blank value cannot say — `/config KEY` with nothing
after it reports the key (byj-vnec, `config-test/strings-are-coerced-by-type`).
A `vector` key likewise takes `a,b,c`, or one vector written out —
`["a" "b"]`, `[:forms :control]`, `[]` the empty one, a bare symbol read as
its name — which is what `/config`'s editor puts in the line for it (its
`:edit` is the value's `pr-str`), so sending that line unchanged writes the
value back as it was (byj-ukr3, `config-test/strings-are-coerced-by-type`).
Text that is not one vector, `[ab]*, c` among it, is split on commas.
`/config`'s rows give a set key `:choices`, what an editor offers to put in it:
its value, its default and the effects the session's tools declare
(`session-test/the-config-editor-and-the-model-picker-are-handed-their-rows`).
Both are permission keys, which a `/config` line the person typed writes ("What
may not be written is the point").

A key's `:type`, `:enum` and, for an integer, `:min` are compiled to a malli schema (`key-schema`,
byj-gly.204). `valid?` checks against it, and `value-problem` says what is
wrong in one line, e.g. `:output-style should be either :default, :concise or
:explanatory`. A config file's bad value is reported that way and so is a
refused `config$set`, where each used to report only the type it wanted
(`config-test/the-file-is-brainyards-shape`).

### Features

**Every key has a family** — `config/families`, in the order `/config` shows
them: loop, context, provider, session, tools, tasks, agents, memory, hooks,
permissions, logs, paths. `config/features` is a view over the schema, never a
second store: every boolean key is a feature, `family/name` → `{:gate :family
:doc}`, and a family's other keys are its knobs, as brainyard's `/feature`
detail lists them. `feature-on?` reads a gate from a config map (a number gates
on `pos?`, as brainyard's numeric gates do). brainyard adds family master
switches, lifecycles (`:startup`/`:live`), `:requires`/`:implies` closure and
profiles; none of that is ported. `/config` is where a person sees and flips
them (RFC-004), brainyard's `/config` and `/feature` in one.

## Writing it

`brainyard.config` reads; `brainyard.configbox` writes one key at a time —
brainyard's `agent/common/config.clj` in the small. A write is a transaction, in
brainyard's order:

    writable? → schema → secret scan → mtime → readable? → snapshot → write → re-read → revert on failure

### What may not be written is the point

| refused | why |
|---|---|
| anything in `:family :permissions` | A config file outlives the session. An agent that can widen its own gate widens it for every later run. |
| `:builtin-hooks?` | It installs the gates; turning it off uninstalls them. |
| `:working-dir`, `:project-dir`, `:session-id`, `:resume` | They describe one run. Persisting one gives two answers to where this run is. |
| an undeclared key | `config$read` lists what is. |

**No tool can write a permission key.** brainyard's allowlist *includes*
`[:permissions :mode]` and `[:permissions :allowed-dirs]` and merely stops them
self-confirming under `--auto` (divergence `config-never-writes-permissions`).
`config$read` says which keys those are and why, so the agent can explain a
change rather than make it.

Two routes persist a permission key, and neither is a tool. A `/config` line
the person typed writes `configbox/typed-keys`, every key of the family
(`byj-e4my`, `byj-36u3`): the refusal keeps the agent from widening its own
gate, not the person from it. The session passes `:by :typed` for such a line
(`session/typed-by`), and not for one from the session channel, a schedule, a
finished task (`session/turn-asked-by`) or a pipe (`:piped?`). `config$set` and
`byj config set`, which a tool can reach, are refused. A line an application
sends to a session it opened with `commands: true` (RFC-053) is its person's.
What is written waits for the next session, as every permission key does.

**A line that loosens the gate is confirmed first.** Each key's item says which
way loosens it (`:loosens`): a switch turned on or off, an entry a list gains or
loses, a value later in a list from the strictest. `configbox/change` works out
what the config files together would give the next session, and where that
loosens (`config/loosens?`) the person is asked through the gate's own ask
(`permission/loosening-request`), every time and in every mode: what goes out
of a list and what comes in, or the value before and after, and the file. A
list set by `/config` replaces the default, so its entries going is what the
ask is there to show. A no writes nothing, and with no one to ask it is
refused. What tightens the gate is written unasked. A flag's or the
environment's value is the run's and is not compared.

What the write does not reach is said: the entries another file keeps in a
guard, whose files are combined, and another file whose value is the one in
force. `:permission-mode :bypass` is still refused, being kept in no file, and
`:builtin-hooks?` is no permission key and stays closed.

This tells a person from a tool by where the line came from. A program that
types into the person's own terminal, or drives `byj acp` as a client and
answers its asks, is not told apart, as one that edits the file is not; nothing
enforces it beyond what a tool's own gate refuses.

The other route is `configbox/grant!`, called only by the terminal prompt's `r`
answer (RFC-012, `byj-gly.83`). It takes `:by :person`, accepts only
`#{:tool-allow-tools :allowed-dirs :permission-mode}`, and appends to the
allowlists rather than replacing them. `configbox-test/no-command-can-ask-as-a-person`
reads the command table and fails if a command mentions `:person` or calls
`grant!` — the distinction between a person answering and the agent asking on
a person's behalf is only worth anything while nothing else can claim it.

Beyond the refusals: the value is coerced by its declared type and validated;
a secret-shaped value is refused with the match **masked to 8 characters**,
because echoing it would put it in the transcript and the event log; an
`:expected-mtime` that no longer matches refuses rather than clobbering another
process's write; the one value is changed in the file's own text, so its
comments and layout stay (`brainyard.edn-text`; divergence
`a-config-write-keeps-the-files-text`); a snapshot is taken first (retention 20) and the file is
re-read after, and a write that does not read back as written is put straight
back. A snapshot of the person's own file is kept beside it,
`~/.brainyard/config-snapshots/`, as brainyard keeps it; a project's in its
folder of the home, `~/.brainyard/projects/<slug>/config-snapshots/`
(`projects/runtime-path`, RFC-016's second revision), not in the project's
`.brainyard/`, which its repository shares; one an older byj left there is
moved the first time it is asked for (byj-kt49,
`configbox-test/a-projects-snapshots-are-kept-in-its-folder-of-the-home`).
It is named `<yyyyMMdd-HHmmss-mmm>-<reason>.edn` by `projects/snapshot-dest`
(RFC-074), which never gives a name already taken, so writes within one second
each keep theirs and are listed in the order they were made (divergence
`snapshot-names-carry-milliseconds`). A revert takes a snapshot too, and reads
the one it puts back first, since the retention may delete that one (byj-wdyd,
divergence `a-revert-reads-its-snapshot-first`). When its own cannot be taken
the revert stops with the file as it was, as a write does (byj-gwdg,
`configbox-test/a-revert-that-cannot-save-the-current-file-changes-nothing`).

### Scope

`:project` is `<project-dir>/.brainyard/config.edn`, `:user` is
`~/.brainyard/config.edn`, and **`:auto` is the project whenever there is one**.
The user's file is written only when named, because a project write affects this
repository and a user write affects every project on the machine
(divergence `config-auto-scope-is-the-project` — this is where the port had a
real defect, found by it happening).

### From outside a session: `byj config` (`byj-d9q`)

A client's settings page — brainyard-apps' workbench — reads and writes the
settings through the CLI, so it never writes config.edn itself and drifts
from the rules above:

- **`byj config [-C DIR] --json`** prints `{files, items, problems,
  choices}`: `files` the user's and the project's config.edn, each `{path,
  exists}`; `items` every key as `config$read` reports it — `key` (as
  config.edn writes it), `family`, `type`, `enum` when the key names its
  values, `default`, `value` (both as `shown` says them), `source`
  (`default`, `user`, `project`, `caller`, `env`), `doc`, `writable` and
  `whyNot`, `changed`, `nextSession` (a change waits for the next session);
  `problems` what `load-config` dropped from either file, a key at a time,
  `{file, kind, key, message}` (`read-file`'s `:issues`); `choices` the
  providers with their default models, the models `/model` lists, each with
  the effort levels it takes (`efforts`, lowest first; `[]` none, RFC-006
  "Effort", byj-zpx9), and the permission modes (`main/config-choices`). Values in JSON's words: a
  keyword as its name, a set as an array (`configbox/json-value`). Without
  `--json`, as `--print-config`.
- A `-C` that names no directory is refused by every command but `init`, and
  nothing is made (`byj-1v78.26`,
  `main-test/no-command-makes-the-directory-c-names`).
- **`byj config set KEY VALUE [--scope project|user] [--json]`** writes
  through `set-key!`, every check a session's `/config` makes: writable
  (never a permission key, `:builtin-hooks?` or a per-run key), schema,
  secret scan, snapshot, re-read. VALUE is JSON — `true`, `200`,
  `'["a","b"]'`, `'"concise"'` — coerced by the key's type as
  `config/from-json` takes an SDK client's; text that is not JSON is coerced
  as `config$set` coerces it (`configbox/json-input`). **`byj config unset
  KEY`** removes it from that file. `:auto`, the project, is the scope unless
  one is named. `--json` answers `{ok, key, value, was, unset, scope, file,
  snapshot}`, or `{error, stage}` and exit 1.

The object's shape is byj's contract, `contract/config/config.json`
(RFC-070). Not over ACP, by the request that asked for it.

### An edit is in force from the next turn

There is no cached global to swap: `make-ctx` builds the registry, zones and
hooks from config. So `session/refresh-config!` reloads the layers (main's
`:reload-config`) at the start of every turn and every slash command, compares
the load with the previous LOAD — never with the ctx's config, whose derived
keys (`:allowed-dirs`, `:predictor-roots`) would read as changed every time.
What a load could not read or ignored (`:problems`) is said once, and again when
it changes (byj-1v78.35) —
and, for the keys that changed:

- a key in `config/next-session-keys` (read only while the session is put
  together: identity, mouse and suggestions, the event log, pruning, the
  scrollback window, prompt caching, `:max-turns`) is reported once per value
  as applying from the next session. So is every key of the **permissions
  family** (`config/applies-next-session?`). `config.edn` sits in the working
  directory and a file tool can write it, so a mode or an allow-list the agent
  wrote must not govern the run that wrote it. A person changes the mode mid-run
  with shift+tab (byj-gly.226,
  `session-test/an-edited-permission-key-waits-for-the-next-session`).
  Until then `/config` shows the value in force and, on its row, the one
  waiting (`:pending`): what the latest load says where it is not what the
  session started from, load against load again — the editor had said only
  the value in force, as if a write had not landed (byj-byjs,
  `session-test/the-config-editor-says-what-waits-for-the-next-session`);
- `:mcp-servers` is applied to the run's servers first by `mcp/reconcile!`,
  which compares the config with what the box runs, not with what this session
  last saw. Sessions sharing the box do not each restart what another just
  started, and a server that failed is tried again once its spec changes
  (RFC-024, byj-gly.223/.224). The tools built next are the ones running;
- any other key is applied: `make-ctx` runs again on the merged config, keeping
  the session-lived registries (tasks, subagents, wakeups, MCP clients), and
  its `:config :tools :hooks :zones :base-tools` go into the ctx-box that every
  leaf reads through (RFC-002). One info line names what changed, with the old
  and new value; `:config/applied` is logged.

A turn that is running keeps the config it started with. `config$reload`
still returns the diagnostic — `:changed` against `:shadowed`, the latter being
keys edited in the file that a flag or the environment still outranks
(divergence `config-reload-reports-rather-than-applies`).

Enforced by `session-test/an-edited-config-applies-from-the-next-turn` and
`session-test/a-config-edit-rebuilds-what-the-next-turn-is-shown`.

### Proposed settings (`byj-kre5.2`)

A setting a session's own record shows it lacks (`brainyard.config-hints`,
byj-kre5.1) waits for a person in `/proposals` as `config/<key>`, beside
skills, tools, predictor params and loops (divergence `one-proposals-gate`).
`brainyard.config-proposals` keeps one file per key in the project's folder
of the home, `config/proposals/<key>.edn`: the value, the signal, how often
it was seen and the evidence a person is shown.

- **Staging refuses what no write may do.** A key `configbox/unwritable`
  refuses — the permissions family, `:builtin-hooks?`, a per-run key, an
  undeclared one — is never proposed; nor a value the schema refuses or that
  looks like a secret, nor the value already in force.
- **A person writes it, by `config$set`'s path.** `/proposals accept
  config/<key>` calls `configbox/set-key!` at the project's scope (`user`
  for the person's own file): snapshot first, read back, so `config$revert`
  puts it back. In force from the next turn, or the next session for a key
  of `config/next-session-keys`. No tool accepts (RFC-017's rule).
- **A rejection is kept.** `/proposals reject config/<key>` records the
  value as rejected for the key, and staging that value again is refused.
- **What the record showed is what is accepted** (`byj-60wn.5`, RFC-017).
  Staging hashes `:signal :count :evidence :why` (`evidence-keys`) into the
  file's `:staged-hashes`; accept refuses a proposal whose evidence changed
  since, or that hashed none, saying it must be staged again — and, since a
  value rejected is not staged again, that a person who wants it sets it
  in `.brainyard/config.edn`. `:value` is the draft a person may edit,
  checked again by `value-refusal`, staging's checks of the value.

Enforced by `proposals-test/a-proposed-setting-goes-live-through-config-set-and-reverts`
and `proposals-test/a-rejected-setting-is-not-proposed-again`. What stages
one, and when, is the session tree's (`byj-kre5.3`, RFC-004): with
`:enable-config-suggestions` on, after a turn whose trajectory shows a
candidate past its threshold, a judge picks at most one a session, and the
next turn's user-context names it once. A number is proposed as the value in
force times its signal's `:grow` (`config-hints/proposed-value`). Enforced by
`config-hints-test/a-session-stages-one-setting-its-record-shows-it-lacks` and
`config-hints-test/config-suggestions-are-off-until-asked-for`.

#### Measured: the thresholds (`byj-kre5.4`)

The four signals were replayed, at no model cost, over the trajectories
already on disk: 97 sessions of 95 past simulation runs
(`~/Projects/byj-sim`, every plan of RFC-041, RFC-072 and RFC-073), and this
repository's own 15 sessions. `dev/brainyard/dev/config_hints_spike.clj`
reproduces it (`jolt -A:dev -m brainyard.dev.config-hints-spike DIR …`). It
counts each signal per session, and the first record after which the session
tree would have judged.

| Signal | Sim sessions passing, as built (`byj-kre5.3`) | Now | This repository's sessions, as built | Now |
|---|---|---|---|---|
| `:unbound-tool` | 0 | 0 | 0 | 0 |
| `:cut-result` | 0 | 0 | 2 | 0 |
| `:repeated-procedure` | 32 | 3 | 2 | 2 |
| `:repeated-body` | 0 | 0 | 0 | 0 |

- **A repeated edit cycle is no procedure.** All 32 sim sessions that passed
  did so on shapes of the tools every turn uses: `bash → write-file →
  update-file → bash` in 15 of them, `bash → write-file → bash` in 8. A
  shape made only of the signal's `:plain-tools` (bash, the file tools,
  grep, discovery) is no longer counted. The three sim sessions still
  passing repeated `bash → agent$claude → … → bash`. This repository's two
  repeated `get-tool-info → read-file → profile$edit` and `task$detail →
  bash`.
- **A cut is evidence only when it was read back.** The sims never had a
  result over `:max-output-chars` (16,000). This repository had 30, in two
  sessions (3 and 27). Each was spilled, and no later call of the model
  named its spill: a cap twice as large would have spared no call. So
  `:cut-result` counts a cut only when a later model call names its spill
  (`:read-back?`, `config-hints/read-back?`).
- **The counts are kept.** At two repeats or three read-back cuts, a
  session passes only where the signal is real. `:unbound-tool` and
  `:repeated-body` were never seen, so nothing measured moves theirs.

An on/off pair of live simulation runs was not made. The signals as they are
now pass in none of the existing plans' stages but the three agent$claude
sessions, so such a pair would differ only by those sessions' judge calls.
A plan that provokes a signal is what would measure what a proposal spares.
`:enable-config-suggestions` stays off by default. Enforced by
`config-hints-test/results-the-prompt-cut-and-the-model-read-back-point-at-the-cap`
and `config-hints-test/turns-that-answered-by-one-procedure-point-at-skill-distillation`.

## API

`brainyard.config`: `config-items`, `config-keys`, `next-session-keys`, `defaults`, `coerce`, `valid?`,
`config-file`, `read-file` (`:issues` beside `:problems`), `env-layer`, `load-config`, `describe`, `features`,
`feature-on?`.

`brainyard.configbox`: `unwritable`, `writable?`, `writable-keys`, `grantable`,
`grant!`,
`secret-patterns`, `secrets-in`, `scope-file`, `read-scope`, `snapshots`,
`take-snapshot!`, `set-key!`, `revert!`, `reload-report`, `commands`, and for
`byj config`, `report`, `json-value`, `json-input`.

`config$read` reports each key's **effective value, its `:default`, and
`:changed?`** — the effective value alone is not enough to advise an undo. A run
launched with `-n 12` read the flag's value as the default and told the person
so (`byj-gly.86`, found by running this agent on this repository).

Commands: `config$read`, `config$reload`, `config$snapshots` always;
`config$set`, `config$unset`, `config$revert` when `:config-write?` (default
true). The writes carry `:effects #{:fs/write :config/write}`, so
`--ask-effects config/write` puts a person in front of them through the gate
that already exists (RFC-012) rather than a second confirm parameter.

CLI: `--print-config` prints every key, its value and its layer, then exits;
`byj config` (above) gives them as data and writes one.
Flags that set config keys (`-C`, `-n`, `--ask`, `--allow`, `--deny`,
`--ask-effects`, `--deny-effects`, `--permission-mode`) are the caller layer.

### Directories are absolute

`:working-dir` and `:project-dir` are canonical absolute paths from the moment
config is resolved — `config/canonical-dir`. They are not only compared (the
permission gate's `under?`, the pruner's `delete-tree!`, both of which a `/.`
tail defeats); they are **stored**, and a session snapshot that said
`:working-dir "."` restored to wherever the next process happened to start
(RFC-016). A directory that does not exist yet falls back to absolute-but-not-
canonical, which is still restorable.

`brainyard.persist` canonicalises again as it writes, so a caller that assembles
a config map by hand cannot store a relative path either.

## Invariants

| invariant | enforced by |
|---|---|
| A config proposal is accepted only with the evidence it was staged with, and refused, to be staged again, when it hashed none; a value a person edited is what is written, and one `value-refusal` refuses is not (byj-60wn.5) | `proposals-test/a-config-proposal-is-accepted-with-its-evidence-and-a-value-it-may-write` |
| A test reads no config of the person's: the user layer is the run's own home's, carried to what it starts. | `config-test/a-test-reads-no-config-of-the-persons`, `effect-test/a-process-started-keeps-off-the-persons-stores-as-this-one-does` |
| A key another program declares under `~/.brainyard/config-keys` draws no "unknown" problem and is not read; an unreadable declaration declares nothing | `config-test/a-key-another-program-declares-is-not-called-unknown` |
| `:working-dir` and `:project-dir` are absolute and canonical wherever config is resolved, and whatever is written to a snapshot is absolute. | `persist-test/a-stored-directory-is-absolute` |
| Every key the kernel reads is declared with a type and a doc; `agent/default-config` is the schema's defaults; values are validated against their type. | `config-test/the-schema-declares-what-the-kernel-reads` |
| Strings are coerced by declared type, and an unparseable value is left alone; an object is one map (or nil) read whole, so anything else is refused as the text it was, not as its first form (`byj-ob0`). | `config-test/strings-are-coerced-by-type`, `main-test/byj-config-gives-the-settings-as-data-and-writes-as-config-set-does` |
| default < user < project < local (the person's own, in the project's folder of the home) < caller < env, and a blank variable is not a layer; a guard combines across them, never replaced. | `config-test/layers`, `project-connectors-test/the-persons-own-config-for-a-project-is-a-layer-over-the-projects`, `project-connectors-test/a-guard-combines-across-the-layers-and-is-never-taken-away` |
| The file is brainyard's shape, permissions are bridged, a persisted `false` shadows a `true` default; misplaced, unknown, wrong-typed and unreadable files are problems, not exceptions. | `config-test/the-file-is-brainyards-shape` |
| A key's variable is `BY_` + its name, coerced by type. | `config-test/environment` |
| A variable whose value is not its key's kind, or not one of the values the key names, is dropped and said, as a file's is. | `config-test/a-wrong-value-in-the-environment-is-dropped-and-said` |
| A run's environment files are the person's, the project's (in its home) and the session's own, merged in that order, the process's variables winning; the work tree's `.env` read below the home's for one release; a session's file sets no permission or sandbox key; read again, the names that changed are said. | `env-files-test/the-files-are-layered-and-the-process-wins`, `env-files-test/the-work-trees-env-is-read-below-the-homes-for-one-more-release` |
| What a session starts runs with what its `.env` files give: the bash tool, an MCP server (started again when a variable its spec names changes), a byj child (told which keys to read from its own files); a provider's key is read again at each call, one given explicitly kept. | `env-files-test/the-bash-tool-runs-with-what-the-files-give`, `env-files-test/a-server-starts-with-the-files-and-again-when-a-variable-it-names-changes`, `env-files-test/a-childs-environment-says-which-keys-came-from-the-shared-files`, `env-files-test/a-key-the-environment-gave-is-read-again-one-given-is-kept` |
| What a `.secrets.env` gives reaches byj, a server that names it (in its environment, never its arguments) and a model process its provider's key, never the bash tool or a child. | `env-files-test/a-secrets-file-reaches-byj-and-a-server-that-names-it-never-the-shell` |
| An environment's file is its owner's alone (600), one others can read said and, a secrets file, not read; a fork reads its parent's, never a copy, kept while read; a worktree links the checkout's; all out of its tools' reach. | `env-files-test/a-session-env-file-is-written-for-its-owner-alone`, `env-files-test/a-file-others-can-read-is-said-and-a-secrets-file-so-is-not-read`, `env-files-test/a-fork-reads-its-parents-env-never-a-copy-and-it-is-kept-while-read`, `worktree-test/a-new-worktree-is-given-the-ignored-files-it-needs-and-says-what-it-lacks`, `env-files-test/a-sessions-tools-cannot-reach-the-sessions-own-env-files` |
| `_byj/session/env` writes a session's `.env`, answers its keys masked (its text only when asked), and its next turn runs with it. | `acp-test/a-sessions-own-env-is-written-read-and-in-force-from-its-next-turn` |
| The project root is the git root above the working dir (a worktree file counts), else outside git the nearest directory whose `.brainyard/` the project shares (never one only a run left, nor byj's home), an explicit dir wins, and the config file, `.brainyard` roots and allowed dirs follow it. | `config-test/the-project-root-is-the-git-root` |
| Features are a view over the schema; an unknown feature is off; every key has a family, the families listed are the ones used, and every switch is a feature. | `config-test/features-are-a-view-over-the-schema` |
| A project's config.edn reaches a turn: it can switch a command off and set the iteration ceiling. | `config-test/a-project-config-file-reaches-the-loop` |
| A config file's problem is said once, and again when it changes, not at every turn and command; in a dialog where the front end has one, else in the transcript, and a refused `/config` write the same way. | `session-test/a-config-problem-is-said-once-until-it-changes`, `session-test/a-config-problem-is-a-dialog-where-there-is-one` |
| A `/config` line the person typed writes any permission key; no tool, and no line from the session channel or a pipe, does. | `configbox-test/a-typed-line-may-write-every-permission-key`, `session-test/a-typed-config-line-opens-the-other-projects-homes` |
| A typed line that loosens the gate is written only on the person's yes, shown what goes and what comes; one that tightens it is not asked about, nor one that would be refused; every permission key says which way loosens it. | `session-test/a-config-line-that-loosens-the-gate-is-confirmed-first`, `configbox-test/which-way-a-permission-key-loosens-the-gate`, `configbox-test/what-a-permission-change-does-is-told-before-it-is-written` |
| **No tool writes a permission key**, and neither is `:builtin-hooks?` or a per-run key written. | `configbox-test/a-permission-key-is-never-written-whoever-asks`, `configbox-test/the-hooks-that-install-the-gates-are-not-writable-either`, `configbox-test/a-key-that-describes-this-run-is-not-a-setting` |
| `config$read` reports the default beside the effective value, and marks what differs. | `configbox-test/the-commands-say-where-a-setting-came-from` |
| The prompt's `r` grants three keys and no more, and no command may ask as a person. | `configbox-test/a-person-at-the-prompt-may-grant-what-the-agent-may-not`, `configbox-test/no-command-can-ask-as-a-person` |
| **`:auto` writes the project; the user's file only when named.** | `configbox-test/auto-is-the-project-never-the-users-own-config` |
| A wrong type, an unknown key and a secret-shaped value are refused, the secret masked. | `configbox-test/a-value-of-the-wrong-type-is-refused`, `configbox-test/an-unknown-key-is-refused-rather-than-written`, `configbox-test/a-secret-shaped-value-is-refused-and-not-echoed` |
| A write preserves the rest of the file, leaves no temp file, and can be undone. | `configbox-test/the-rest-of-the-file-survives-a-write`, `configbox-test/a-write-leaves-no-half-written-file`, `configbox-test/a-write-can-be-undone` |
| Writes in quick succession each keep their own snapshot, listed newest first whatever their reasons. | `configbox-test/writes-in-quick-succession-each-keep-their-own-snapshot` |
| A write keeps the file's comments and layout, a new key under the last in its column, one cut with the comment beside it; a text that cannot be followed is written whole. | `configbox-test/a-write-keeps-the-files-comments`, `edn-text-test/a-value-changes-and-the-rest-stays`, `edn-text-test/a-key-goes-with-the-comment-beside-it`, `edn-text-test/what-cannot-be-followed-is-nil` |
| A file that cannot be read, or holds no map, is refused and left as it is, by a tool, a typed line and a grant alike; an empty one is written (`byj-1v78.75`). | `configbox-test/a-file-that-cannot-be-read-is-not-written-over` |
| A file changed underneath is not clobbered. | `configbox-test/a-file-that-changed-underneath-is-not-overwritten` |
| `byj config --json` gives every key with its type, enum, default, value, source, doc and whether it may be written and why not, what a file held that was dropped a key at a time, and the providers, models (each with the effort levels it takes) and permission modes to choose from; `byj config set` writes a JSON value as the key's type through every check `config$set` makes, a permission key, a wrong type and an unknown key refused with the stage, and `unset` puts the default back. Its shape is `contract/config/config.json`. | `main-test/byj-config-gives-the-settings-as-data-and-writes-as-config-set-does`, `contract-test/the-settings-are-byjs-contract` |
| Writing can be switched off without losing reading. | `configbox-test/writing-can-be-switched-off-without-losing-reading` |

## One schema, not several

Every key the kernel reads is declared here — **including a loop's own**. A tree
reads config as `:config/<key>` from the merged map
(`resources/brainyard/loops/session.edn` reads `:config/max-turns`), so a key a
loop introduces is a config key by this RFC's definition and belongs in the
schema.

It was not always so, and what a second map cost is worth recording, because
every one of these failures was silent (`byj-gly.64`, found by RFC-022's
checker):

- `:max-turns`, `:full-depth`, `:max-question-chars` and `:max-answer-chars`
  lived in `session/default-config`. They had **no `BY_*` name**, **no
  `--print-config` row**, and a `config.edn` that set one was told the key was
  **unknown** — while the session ran on a value from the other map.
- `:max-previous-turns` was in both, with **different defaults** (10 and 100),
  so the effective value depended on how the caller got there.
- A static checker could not tell such a key from a typo, which is what
  surfaced it.

`session/default-config` is now `(select-keys config/defaults …)` — the schema's
view of those keys, not a second source. `agent/default-config` has always been
`config/defaults`.

## Known gaps

- **No per-agent `.env`, and deliberately so**: decided, and to be recorded
  as a divergence (`byj-xhyx`).
  brainyard's `core/env_files.clj` has two consumers and this port has neither:
  `env-policy`, which merges an agent's file into the environment of child
  PROCESSES it spawns — there is no `:env-vars`/`:env-allow`/`:env-deny` here;
  what a session's children get is its `.env` files' ("The environment",
  divergence `session-env-file`) — and `resolve-for`, whose only callers
  there are a telegram token and some email commands.

  It is also not what it looks like: a per-agent `.env` does **not** supply an
  agent's API key even in brainyard, whose design rejects the overlay because
  it would let an agent's file outrank that same agent's config, inverting the
  precedence documented here. An agent overrides any config key and its `:lm`
  (RFC-018); carrying its own *credential* is answered by resolving one **by
  provider, from this run's environment** — an
  agent needs no file of its own to use a provider its caller is not using, and
  cannot hold a key nobody else on the machine has.
- No feature profiles (`:minimal`, `:full`), family master switches,
  lifecycles or `requires`/`implies` closure; the port's features are flat
  (`byj-dqz`).
- No session layer of the config, as brainyard has: a session has one agent
  and one config, re-read at each turn's start rather than swapped mid-turn.
  Its environment has one, its own `.env` ("The environment"), whose `BY_*`
  keys it may set but the permission and sandbox ones. A difference to
  record as a divergence — `byj-xhyx`.
