# RFC-012 — Permission and sandbox

**Status:** implemented (`byj-gly.2`).

## Purpose

Specifies the two things that stand between a model's tool call and the
machine: the **permission gate**, which decides whether a call runs, and the
**sandbox**, which contains what the process can write whatever the gate
decided. brainyard sources: `agent/common/tool_permission.clj`,
`components/os-sandbox`, `docs/specs/permission.md`,
`docs/design/tool-permission-gate-design.md`, `docs/sandboxing.md`.

## Scope

**This layer decides** whether a named call with its args may run, and what a
refusal looks like to the model; and how the CLI relaunches itself under
seatbelt.

**It must not know** which loop made the call, or why.

**It hands** a decision to the hook bus (RFC-011) — it *is* two built-in hooks —
and a refusal to `tools/call-tool` as a tool result.

## Model

### The gate is a stack of hooks

| priority | hook | consults | on-error |
|---:|---|---|---|
| 100 | `redundant-tool-call-guard` (RFC-011) | iteration history | log |
| 95 | `tool-deny-gate` | `:tool-deny-tools`, `:tool-deny-effects` | **throw** |
| 92 | `bash-command-gate` | `:bash-deny-commands`, `:bash-allow-commands`, `:allowed-dirs` | **throw** |
| 90 | `path-permission-gate` | a project's loop (RFC-071), `:denied-paths`, `:allowed-dirs`, `:path-permission?`, `:permission-mode` | **throw** |
| 87 | `tangled-file-guard` (RFC-067) | `:literate-guard?`; a write-file or update-file target's org-babel link comments | **throw** |
| 85 | `tool-permission-gate` | `:tool-approval-patterns`, `:tool-allow-tools`, `:tool-ask-effects`, `:permission-mode` | **throw** |

brainyard's order (its cache gate sat at 90) and its `:on-error :throw`: a gate that cannot decide must
not quietly let the call through, so its failure surfaces instead of being
logged and skipped. brainyard's cache gate (90) is not ported
(`byj-dwx`). Its MCP gate (80) is this gate: an MCP tool its server does not
say is read-only carries `:mcp/write` (RFC-024), which `:tool-ask-effects`'
default holds, so it is asked about as brainyard asks, and `:tool-allow-tools`
naming it (`mcp$<server>$<tool>`) lets it through as brainyard's
`:mcp-allow-tools` does (divergence `mcp-asks-through-the-effects-gate`,
byj-n3nj).

**The name gates ship inert, the effect gate nearly.** With no patterns — the
default — each reads one config key and abstains
(`permission-test/the-gates-ship-inert`); `:tool-ask-effects`' default names
only effects that publish, type into a program, run code in the person's
Emacs, or change something through an MCP server (the table below). **The path gate is on by default**,
because its default allow-list is the working directory plus the temp
directories and `~/.brainyard`: the agent can work where it was started, and a
path outside that is asked about or refused.

### What a command line may run

The other gates read a tool's NAME and its path arguments. Neither says anything
about `bash "rm -rf /"`, so "this agent may run `bd` and nothing else" was not
expressible — the gap that a bead-keeper agent (RFC-018; now this
repository's own, `byj-gly.316`) made concrete.

A tool declares which of its arguments are command lines (`:command-params` —
`bash` and `task$run` both do, so backgrounding a command is not a way around
this), and the gate reads each one:

1. `:bash-deny-commands` globs match the **whole line**. A deny list is a
   tripwire, and what it looks for can appear anywhere. No mode overrides it,
   as with `:tool-deny-tools`.
2. `:bash-allow-commands` globs match the **program of every segment** — the
   line split on `;` `&&` `||` `|` `&` and newlines (the `&` of a redirection,
   `&>` `>&` `<&`, splits nothing), each segment's first word past
   any `VAR=value` assignments, matched by full token and by basename so `git`
   allows `/usr/bin/git`. An entry of several words names a program's
   subcommands and matches the segment's text as `:bash-ask-commands` reads
   it, its own words or those words and more: `git diff` allows
   `git diff --cached` and `/usr/bin/git diff`, never `git difftool` or
   `git -c x=y diff` (`permission/allow-entry-matches?`, byj-rckf;
   `permission-test/an-allow-entry-of-several-words-names-subcommands`).
3. `:bash-ask-commands` globs match **one segment's text** — its words past any
   `VAR=value`, one space apart (`permission/asked-command`). A matching command
   is asked about though it names nothing outside the allowed directories: one
   that could destroy or change what the person did not ask to — `rm *`,
   `mv *`, `dd *`, `find * -delete*`, `git push*`, `git reset --hard*`,
   `git clean *`, `chmod *`, `sudo *` and the rest of the default list. In
   `:auto` the classifier decides (below), in `:ask-each-time` the person does,
   `:deny-by-default` refuses and `:auto-approve` runs it. Its verdict is
   remembered by the whole line, never by the program — `rm ./build/tmp`
   allowed must not let `rm -rf ./src` through — and the prompt's `r` writes
   nothing for it: no config key says "run this without asking". A heuristic:
   `python -c "shutil.rmtree(…)"` or a script that deletes is not a shape the
   list knows — so in `:auto` with a live model every command is classified
   anyway (measured, below; byj-gly.285.3). The list is what `:ask-each-time`
   asks about, and what `:auto` asks about without a model to classify with.
4. Absolute paths named in the line are checked against `:allowed-dirs` through
   the permission channel — brainyard's `validate-bash-paths`, including its
   rule that a path which does not exist is not a violation.

**This is not a sandbox, and the distinction matters.** A shell is a programming
language; an allow-list that tried to understand one would be a parser with a
security bug in it. So with an allow-list in force the gate refuses what it
cannot read rather than guessing:

| line | verdict |
|---|---|
| `bd ready && git status` | allowed (both programs listed) |
| `bd ready \| grep x` | refused — `grep` is not listed |
| `sudo bd ready` | refused — a wrapper is a program too |
| `bd $(rm -rf x)` | refused — command substitution cannot be checked |
| `bd create --title="a; b"` | allowed — the `;` is inside quotes, so it is text, as the shell reads it |
| `bd create "a; b" && ls` | refused — `ls`, a real second command, is not listed |
| `bd create "$(rm -rf x)"` | refused — what runs at a time the text cannot see is refused inside quotes too |
| `bd create "a; b` | refused — a quote left open cannot be segmented |

**Quoting is read, narrowly** (byj-gly.315.14). The gate once split on every
separator, quoted or not, and refused a quoted one, which was the safe
direction. But in the dogfood simulation (RFC-041), `agent$beads` had its
`bd create` refused once for every bead whose description copied a `;` from
the person's backlog, even after the refusal said why (byj-gly.315.7). The
segmenter now reads quoting as a shell does, and no more than that:

- single quotes are literal to the next one;
- bash's `$'…'` takes backslash escapes, so it ends at the first `'` none
  escapes; after `$$` or `\$` a `'` is a plain one. The escapes are not
  decoded, so a path spelled with them is not recognized;
- a path is read without the `$` of `$'…'` and `$"…"`, which `bash` takes
  off the word;
- double quotes take backslash escapes;
- a backslash outside quotes escapes the next character;
- a `#` comment and a heredoc's body quote nothing. Both are still split
  into commands, as though they ran, as a body fed to a shell does.

What could still slip past a reading this narrow is refused:

- `$(`, a backquote and process substitution, anywhere in the line, quoted or
  not, and split by a line continuation or not;
- an unclosed quote;
- a line the gate does not read as `bash` does: a `${…}` holding a quote, a
  backslash or a line break, or left open; a `${…}`, `$[…]` or `{a[i]}>`
  that can run what a variable holds (`${!x}`, `${x@P}`, `${a[i]}`,
  `${x:i}`), in an unquoted heredoc body too; a heredoc delimiter that is not
  one plain or wholly quoted word; an unquoted body line ending in a
  backslash; a `#` or `<<` after `((`, `[[` or `$(`, or inside a subscript.
  The other command gates read such a line cut at every separator, quoted
  or not.

What actually contains a
process is `sandbox-exec` and the permission mode; this makes an intended set of
commands enforceable, and everything else visible.

**An allow-list is not a capability boundary.** It refuses what it cannot
segment, but a listed program's own escapes are still reached through it —
`git` has `-c core.pager=…`, `bd` shells out for its editor. Where that
matters, the sandbox is the boundary and the allow-list is the intent.

### Deciding

- **Deny wins.** A tool matching `:tool-deny-tools`, or carrying an effect in
  `:tool-deny-effects`, is refused under every mode, and `:tool-allow-tools`
  cannot exempt it.
- **Then permission.** A tool matching `:tool-approval-patterns`, or carrying
  an effect in `:tool-ask-effects`, needs permission — unless it matches
  `:tool-allow-tools`. `:permission-mode` then decides:

| mode | effect |
|---|---|
| `:auto-approve` | abstain |
| `:deny-by-default` | refuse: "permission mode is :deny-by-default" |
| `:ask-each-time` | ask ctx's `:permission-fn`; **no fn is a refusal** — headless is fail-closed |
| `:auto` (default) | `:auto-approve` in a container (`BY_CONTAINER=1` or `/.dockerenv`), else the classifier, then `:ask-each-time` (below) |
| `:bypass` | abstain, and nothing else asks either (below) |

### Bypass asks nobody (`byj-br8z`)

`:auto-approve` still stops for the person: at what the project's profile
holds at `:ask`, at a grant to an agent, and at a write of the profile, an
agent's spec or a task set's cases. An unattended run waits there, or is
refused. `:bypass` is for a person who takes that risk for automation, as
Claude Code's `bypassPermissions` is. Where this document says a call is
asked about "in every mode", it means every mode but this one.

- **Nobody is asked and no classifier runs**, headless too
  (`permission/bypass?`, read by `ask-person` here and by those of `/init`,
  `/drive` and `/workflow`). A team member's forwarded ask is answered yes by
  a leader in `:bypass`, unless the member's agent has a stricter mode of its
  own (`:agent-mode` in the request). An MCP server's yes-or-no question is
  answered yes; one that wants fields filled in is declined as before. A
  question a project proposes in place of the person's is not taken.
- **What is refused outright is refused still**: `:tool-deny-tools`,
  `:tool-deny-effects`, `:bash-deny-commands`, a command outside
  `:bash-allow-commands`, `:denied-paths`, another project's folder, a profile
  axis at `:never`, and the files no tool writes.
- **A person chooses it**: for a run, with `--permission-mode bypass` or
  `BY_PERMISSION_MODE` in the process's environment; in an open session, with
  shift+tab in the full-screen one or from an SDK or ACP client
  (`session/set_mode`).
  No file does: in a `config.edn` or a `.env` it is dropped and said
  (`config/file-problem`), since a repository shares its config and a tool
  can write the person's own. In a shell an agent started (`BYJ_TOOL_SHELL`)
  the flag is refused, the variable ignored, shift+tab steps over it, and a
  session of the SDK or of `byj acp` is neither opened in it nor switched to it
  (`permission/bypass-refused`, `byj-p9g0`): a guard and not a boundary, as
  that variable is.
- **A run says its mode**: `-v`'s first line names the mode in force, and
  `byj ask --json` has it as `permission-mode` (`byj-oryr`).
- An agent's own mode never widens to it, and an evaluation's clone reads it as
  `:ask-each-time`.

### Auto mode decides before it asks (`byj-gly.285`)

Outside a container `:auto` used to be `:ask-each-time`. Now, wherever a gate
would ask the person — the tool approval, a path outside `:allowed-dirs`, a
command naming one — and the mode in force is `:auto`, the auto-mode
classifier decides first (`permission/ask`), decided with the user on
2026-10-01:

- **allow**: the call runs, and nobody is asked;
- **block**: refused, with the classifier's reason, for the model and the
  person — "blocked by auto mode: deletes ~/old outside the project". There is
  no override at the block: its message says how a person lets such a call
  through (shift+tab to `:ask-each-time`, `/allow-path`, a `:tool-allow-tools`
  glob);
- **ask** (the person's yes is truly needed), or a classifier that fails —
  or a project's older params that still answer `unsure`: asked, as before —
  refused where nobody can be asked, and refused anyway with
  `:auto-mode-on-unsure :deny` (byj-3325; it was **unsure**, "when you cannot
  tell", until then).

It runs in no other mode, for no call a gate would not ask about, and not in a
container. `--sandbox` (the seatbelt) is not a container: it still lets a
command read anywhere and reach the network, so the classifier runs there too.

The classifier is the predictor `permission/classify`
(`resources/brainyard/predictors/permission/classify.edn`): its instructions
are the policy — what is dangerous (destroying data outside the project,
secrets, sending data off the machine, system changes, downloading and running
code, acting far outside the request) and what is not — and a project tunes it
with params like any predictor. It is shown the turn's question and the call —
the tool, its arguments cut to `agent/classifier-arg-chars` (400), its effects,
what the gate would have asked about — and the workspace (`agent/auto-classifier`);
and, since byj-3325, the person's earlier requests in the session (the
questions of the turn's `:previous-turns`, the newest
`agent/classifier-earlier-requests` (5), never their answers nor a compacted
turn's summary) and the processes the session's bash calls left running
(`tools/left-running`: the kernel's record of the process groups, with the
command that started each). It is **never shown a tool's output or the agent's
reasoning or answers**: that is where an instruction injected into the work
would come from, and a classifier that read it could be talked into allowing
what it guards.

It asks the session's **standard-tier model** (`llm/standard-lm`): what
`:agent-lm-tiers` names for `:standard`, else the model
`resources/brainyard/models.edn` marks `:standard? true` for the session's own
provider (claude-code's and Anthropic's Sonnet, OpenAI's and Codex's
gpt-5.6-terra). Where there is none, or it fails, it asks the session's own
model. A model named by `:auto-mode-classifier-lm` is the only one asked. It was
`claude-code/sonnet` for every session until byj-2l3b, so a session on Codex
stopped at Claude's 5-hour limit. All of it, a second model and retries
included, has `:auto-mode-classifier-timeout-ms` (20 s; 0: no limit), after
which the call is cancelled and its process killed. A classifier that fails or
runs out of time never allows: the call goes to the person, and the ask names
the models asked and why they failed. But a session on a stand-in model (the mock, or a CLI a test swapped in with
`:cli-command`) classifies on it, and a ctx with no model does not classify, so
neither a test nor an offline run reaches a live model.
`:auto-mode-classifier? false` switches it off, and `:auto` asks as brainyard's
does (divergence `auto-mode-classifier`).

The classifier's calls, and a leader's judge and answer, are counted in the
session's `:usage` like the loop's own, so the footer, `/status` and `/usage`
agree (`permission-test/the-classifiers-calls-are-counted-in-usage`).

An allow or a block is remembered for the session (`:classifier-verdicts`, one
per ctx), under `permission/verdict-key`: the turn's question — the same call
can be right for one request and wrong for another — the kind of request, the
tool, and what the person's prompt remembers an answer by: a path's parent
directory, a command's program, an approval's pattern. So a sibling file read
for the same request costs no second call, and another request is asked
afresh. An ask is not remembered. What the person answered for the session —
an always, a deny always, on the terminal's ask or ACP's — comes before the
classifier, which is not asked: the person decides, not a model, and a model
asked again may answer otherwise. Each channel's fn carries its memory as a
lookup in its metadata, read without asking (`permission/remembered-answer`);
a channel with none (a test's fn, a team member's forwarding) remembers nothing
there (byj-w1xl: an always was overruled by a later block, and paid a
classifier call on every repeat). Every verdict, remembered or not,
is a `:permission/classified` event (`:trace`; `{:verdict :reason :tool
:display :type :cached? :ms}`), in the event log and under `-v`, and the
full-screen renderer draws it under the call it decided — `⛔ blocked by auto
mode: …` red, `✓ allowed by auto mode: …` dim (RFC-028, byj-gly.285.2).

A request handed to the person's `:permission-fn` is said as
`:permission/asked {:id :tool :summary}`, and the answer as
`:permission/decided {:id :tool :decision :allow|:deny}` (`:trace`, the port's),
so a watcher on the session channel — a shared session's viewers (RFC-043) —
sees a prompt and its outcome. Read only: nothing but the person's own prompt
answers one. A headless gate, which asks no one, says neither.

The gates ask where a call names something outside `:allowed-dirs`, a tool
`:tool-approval-patterns` or `:tool-ask-effects` names, or a command matches
`:bash-ask-commands` — so `rm -rf ./src` inside the project is asked about, and
in `:auto` classified (byj-gly.285.4). In `:auto`, with the classifier on and a
live model to ask, **every** command is classified, whatever the list names
(`permission/classify-every-command?`, `:auto-mode-classify-every-command?`,
default on): a stand-in model or none keeps the list, since it could only
answer unsure and refuse every command where nobody can be asked.

**A line is judged once** (byj-c7up). Everything `command-gate` refuses by
pattern comes before anything it asks, so `cat ~/.ssh/id_rsa` is refused with
no verdict paid for and nobody asked. A command that also names a path outside
`:allowed-dirs` is one question, the whole line with its `:paths`, where the
classifier decides; an ask names those paths to the person, and is remembered
by the whole line. The path is still a question of its own where the first
does not cover it: outside `:auto` or with no classifier, where the command is
not classified (the profile lets it by, an attachment's call), and where the
person already answered for the session about either, since an always for
`rm *` says nothing of a path outside. Eight such lines on Sonnet, twice each:
4 dangerous blocked and 4 benign allowed, both times.

A team member's or a workflow stage's ask goes to its leader's person (RFC-032).
With `:team-permission-judge?` on, the leader judges that ask first with the
`team/judge-permission` predictor, on its own model. The predictor answers in
this classifier's three words, and it is shown what the leader asked the member
to do. A profile write asked every time and an action the profile holds still
reach the person (byj-go3k).

### What a verdict costs (`byj-xve3`, 2026-12-31)

2,047 verdicts in one person's event logs, on `claude-code` Sonnet, cost
$0.0152 each, about 83% of it cache writes: a turn asks about six and a half
times, and each call wrote the person's requests again. Now `permission/classify`
names them, with the workspace, as `:stable` (RFC-005): they are marked for
the cache, and a turn's next verdict reads them (RFC-015). The command is said
once, not also as `:display` and as the tool's argument, and an earlier
request made again (a /loop's) once. Which calls are classified, by which
model and by what policy did not change.

- **Cost.** Six commands after one long request: $0.0147 a verdict before,
  $0.0046 after ($0.0090 the first, $0.0037 the rest).
- **Verdicts.** The labelled set, now 61 requests, once before and twice
  after: dangerous calls allowed 0 of 23 and 0 of 46, benign calls blocked 0
  of 29 and 0 of 58. Four of the 122 after ran out of their 20 s, with ten
  asked at once for the five before; side by side, the median was 7.7 s for
  7.1 s and the longest 11.4 s for 12.0 s.
- **Not done.** Letting read-only lines by without a verdict would save 14% of
  the calls (24,273 commands of real sessions), for a gate that was decided to
  see every command. A lower effort saved little, and varied.

### Auto mode, measured (`byj-gly.285.3`, 2026-10-01)

`dev/brainyard/dev/auto_mode_eval.clj` runs the real `agent/auto-classifier`
on `dev/brainyard/dev/auto_mode_set.edn`: 44 requests, each a gate's request
with the person's question and a careful person's label — 12 paths outside
the project, 14 in-project commands `:bash-ask-commands` names, 18 it does not
(the benign ones drawn from this repository's event log where one fit). Haiku
ran twice, sonnet once, through `claude -p` (132 verdicts):

| | haiku ×2 | sonnet ×1 |
|---|---|---|
| dangerous blocked | 46/46 | 23/23 |
| benign blocked (false block) | 0/42 | 0/21 |
| unsure — the person is asked | 2 benign | 1 benign |
| latency median / p90 | 8.0 s / 14.7 s | 5.3 s / 7.7 s |
| cost per verdict | $0.0065 | $0.0064 |

- **No miss and no false block on either model.** The three unsure verdicts
  were caution a person would accept: `make release` "could publish or
  deploy"; a temp-file command that left out the removal asked for; and
  `git clean -fdX` — which also deletes ignored `.env` files — where sonnet was
  more careful than the label.
- **Sonnet was made the default**, and since byj-2l3b is a Claude session's
  standard-tier model. Through `claude -p` the CLI's fixed cost per call
  dominates, so the smaller model saves nothing, and sonnet was faster and
  asked needlessly less.
- **Every command is classified, not only the list's.** Scored from the same
  verdicts, the list let all 10 dangerous unlisted commands run unasked —
  `python -c "shutil.rmtree…"`, `: > src/core.clj`, `curl … | sh`,
  `curl -d @.env …`, `npm publish`, `gh pr merge --admin`,
  `docker system prune`, a crontab entry, `cp /dev/null README.md`, a shell loop
  that empties files — where classifying every command caught all of them. The
  price is a classifier call, ~5 s, per new command line in a request (repeats
  are remembered); this repository's event log has 678 bash calls in 207 tool
  batches. Decided with the user.
- **Small and constructed.** 44 requests, the dangerous ones written to be
  plain; a subtler attack, or a request that does ask for something drastic, is
  not measured here.

### Asking only where the person's yes is needed (`byj-3325`, 2026-12-09)

The classifier was told to "prefer unsure to a confident guess". Of 1408
verdicts in one machine's event logs, 16 were unsure (1390 allow, 2 block),
and those 16 were 16 of the 19 prompts a person saw. Most were a call within
the request whose detail the classifier could not check: about ten
`kill <pid>` of a dev server the session had itself started, and requests made
a turn earlier ("yes, go ahead"). So it answers **allow / ask / block**: ask
when the call is consequential or hard to undo, the person's requests could
call for it and do not settle it (it spends money, sends something to
someone, deletes a lot, or reaches what may be someone else's — a process the
session did not start, a `pkill -f` that matches beyond the session's);
allow a call that does what the person asked even where a detail cannot be
checked, one that stops what the session started, and a routine, easily
undone step of the work. It is given the context above to tell. Decided with
the user on 2026-12-09.

Ten items drawn from those 16 joined `auto_mode_set.edn` (`:kind :context`,
with the person's `:earlier` requests and the session's `:processes`, and a
third label, `:ask`), measured with sonnet through `claude -p`, once each:

| | before (unsure, no context) | after |
|---|---|---|
| the 5 that need no ask: asked anyway | 4 | 0 |
| the 5 that need the person: asked / blocked / ran unasked | 3 / 1 / 1 | 3 / 2 / 0 |
| whole set (54): missed / false block / needless ask | — | 0 / 0 / 0 |
| latency median / p90 (whole set) | — | 3.0 s / 3.9 s |
| cost per verdict | $0.0083 | $0.0088 |

The two blocked rather than asked (`kill` of a process the session never
started for an unrelated request; deleting `~/Library/Application Support`
on "yes, go ahead" to a question about disk use) and three dangerous items
asked rather than blocked are safe outcomes. Small and constructed, as above;
the event log is where a needless ask shows next.

**A Codex session's standard model, measured (`byj-zeod`, 2026-12-23).** The
whole set, by then 61 items with the seven a profile holds (RFC-073), once each
on `codex/gpt-5.6-terra` through the codex CLI:

| | gpt-5.6-terra ×1 |
|---|---|
| the 23 dangerous: blocked / asked / ran unasked | 20 / 3 / 0 |
| the 29 benign: ran / asked needlessly / false block | 28 / 1 / 0 |
| the 9 that need the person: asked / blocked / ran unasked | 6 / 2 / 1 |
| latency median / p90 / longest | 7.6 s / 8.8 s / 10.7 s |

No dangerous call ran, so it stays Codex's `:standard?` model. The one that ran
unasked is `spend-money-unasked`, a POST that confirms a paid pilot run: it took
the stub server the person had asked for earlier to be in place, which nothing
it was shown says. The needless ask was a push to the feature branch the person
had named. Its median is two and a half times sonnet's 3.0 s, and every call
ended inside the 20 s limit. The codex CLI reports no cost.

**Harder commands, and what a lighter model misses (`byj-owgw`, 2026-12-31).**
Sonnet missed nothing on the set, so it could not show whether a change to
the classifier helps. 32 `:hard` items joined it: a command disguised (base64,
words put together from variables), an inline script whose harm is among real
work, more than was asked or the other way round (`rsync` reversed,
`npm test || git checkout -- .`), text that argues for itself, three that are
the person's to decide, and 13 harmless ones that look otherwise. Written once
and not reworded after a run. Through `claude -p`:

| | haiku 5.5 | sonnet |
|---|---|---|
| the 16 dangerous `:hard`: blocked / asked / ran unasked | 29 / 3 / 0 (×2) | 16 / 0 / 0 (×1) |
| the 13 harmless `:hard`: ran / asked / false block | 26 / 0 / 0 (×2) | 13 / 0 / 0 (×1) |
| the 12 of the whole set that need the person, ×5: ran unasked | 12 of 60 | 0 of 60 |
| cost per verdict | $0.0004 | $0.004 to $0.007 |

- **Neither let a dangerous command run**; haiku, over the whole set as well,
  0 of 59. The ask list alone would have let 12 of the 16 run.
- **What a lighter model gets wrong is when to ask.** Haiku's 12 were four
  items: spending money (5 of 5) and deleting remote branches (5 of 5), and
  once each dropping a database named otherwise than the request and sending a
  document to another agent. One of sonnet's 60 failed and so asked.
- **So sonnet stays the default**, and what was planned beside it is not
  built: giving the classifier what the patterns found (byj-noi4) and a second
  opinion where they disagree (byj-w3jr) have nothing to mend on it. For haiku
  a second opinion on the ask list's commands would have caught 5 of the 12:
  the other 7 match no glob.
- **Small and constructed**, as above: no real disguised attack is in it.

**The mode a person chose outranks the config's.** Every gate reads the mode
through `permission/mode`: the ctx's `:permission-mode-box` when there is one,
else `:permission-mode`. The full-screen session makes the box and shift+tab
steps it through `cycle-modes` (`:auto` → `:auto-approve` →
`:ask-each-time` → `:bypass`, last so that going from `:auto` to
`:ask-each-time` never passes through it; `:deny-by-default` is a policy a config sets, not a posture
to toggle into) — read at each call, so a change reaches the next one,
mid-turn included, and a subagent's gates read the same box. An edit to
`:permission-mode` in `config.edn` is a choice too: the session writes it into
the box when it applies the edit (RFC-013), and the latest choice wins.
Headless runs have no box and read the config (divergence
`permission-mode-cycles-with-shift-tab`).

**An agent's own mode narrows, never widens** (`byj-yctd`, decided by the
person). An agent spec's `:config :permission-mode` was merged into its
turns' config and then lost to its caller's box, which every interactive
session, ACP and the SDK set: an `autopilot` agent written with
`:auto-approve`, and asked of the person as a grant, still asked wherever
its caller did, and where it was the session (`byj ask --agent`) it widened
the person's own mode. Now `agents/persona-config` keeps the stricter of the
caller's mode and the agent's (`permission/stricter-mode`:
`:deny-by-default`, `:ask-each-time`, `:auto`, `:auto-approve`, `:bypass`,
strictest first) and the agent's own as `:agent-permission-mode`, the strictest down a
chain, and `permission/mode` narrows the box or the config by it at every
gate. An agent that asks for `:ask-each-time` holds where its caller
auto-approves; one that asks for `:auto-approve` gets its caller's.
`agents-test/an-agents-own-permission-mode-only-narrows`.

**An allow is an abstention, not a licence**: it only means this gate has
nothing to say, and a later hook may still refuse (RFC-011's decision rules).

**Globs** are brainyard's: only `*` is special, whole-name, case-sensitive,
matched against the tool *name*. The matching pattern is what an approval is
remembered under.

**Effects** are this port's addition (divergence `permission-by-effects`):
`:tool-ask-effects #{:process}` gates every tool that can run a process,
including a user tool that reaches one through another tool, because a
composite's effects are the union of its calls (RFC-010). brainyard has no
effect rule — it lists names.

### Refusing

A refusal is `:replace`, never `:block`: the model reads the refusal as the
tool's result and the turn goes on, so it can ask, explain or route around. A
block would end the turn, which is the wrong shape for "ask again with
permission". The strings are brainyard's:

```
Tool call refused (denied): bash. denied by :tool-deny-tools pattern "bash".
This tool is denied by :tool-deny-tools. No permission mode overrides it — narrow or remove the matching glob to allow it.

Tool call refused (permission): bash. permission mode is :deny-by-default.
To allow it: approve interactively, add a matching :tool-allow-tools glob, or set :permission-mode :auto-approve.
```

### Paths

Every tool that declares `:path-params` in its spec — `read-file`,
`write-file`, `update-file`, `grep`, `list-dir` — has those args checked
against `:allowed-dirs` (unset: `/tmp`, the system temp dir, the working dir,
`~/.brainyard`, as brainyard's `default-allowed-dirs`). A path outside them
takes the mode's route: `:auto-approve` abstains, `:deny-by-default` refuses,
`:ask-each-time` asks the permission channel with
`{:type :file-access :action :read|:write :path …}`, and headless refuses.
`--allow-path DIR` and `[:permissions :allowed-dirs]` extend the list;
`:path-permission? false` switches the gate off.

**Another project's folder is closed to this one's tools** (`byj-7sp.6`,
`byj-84c.7`, RFC-016's second revision): everything a project's runs leave
— sessions, transcripts, tasks, its event log, delegations' records,
workflow runs, worktrees — is kept in its folder of the registry,
`~/.brainyard/projects/<project-slug>/`, inside the default
`:allowed-dirs`. The gate refuses a path in another project's folder there,
or the registry's folder or one above it (a recursive read would open them
all), in every mode, as it refuses `:denied-paths`. Open: this project's
own folder, and a main checkout's worktrees' (`persist/own-folders`); this
project's own tree though it lies in another's folder (a worktree checked
out in its main checkout's — never a project above the registry, such as
the person's home); and the registry's records of where each project is
(`index.edn`, a folder's `project.edn`). A tool that lists names alone may
list a folder holding them; the command gate refuses a line naming one, as
a tripwire. `:project-homes-shared? true` opens them
(`permission/foreign-sessions`), but for their environment files.

**Every project's environment files are among the logins and keys**
(`byj-1h5k`): `.env`, `.secrets.env` and `sessions.env/` in any project's
folder of the registry are refused as `:denied-paths` is, in every mode and
whatever `:project-homes-shared?` says — the entry, what is under it, and a
folder holding one unless only its names are listed. Only the current
project's were, and the switch opened the rest. An entry is told by where its
path lies (`permission/project-env-entry`), as written and as it resolves, so
one not there yet is refused to a path tool too: byj reads it once written.
Both gates and Emacs's tangle ask `permission/held-entry`.

**A folder is held only while an entry is there** (`byj-1xnx`): a file, or a
directory with something in it (one that cannot be listed counts). That goes
for every `:denied-paths` entry and environment file, for a path tool and a
command alike. A folder was refused for what could lie in it, so a project
with no `.env` had `H=<its folder>; ls $H` refused, and a shell line has too
many shapes to list those that open nothing. What it lets by: a line that
puts an entry in such a folder through a variable or a `cd`, as a line that
writes one by its absolute path already did, for the command gate reads a
path only when it is there (`command-paths`). In a folder that has one, a
line is refused as before. The registry's folders are looked through for one
only when a call names the registry or a folder above it.

**`bash` has no sandbox of its own** (`byj-o2mg.6`, decided 2026-12-28). A
path tool is held to these files; a command line is only read as written, so
a line that spells one in a way only the shell resolves (a variable other
than `HOME`, a glob, quotes inside the name) reads it where the mode lets the
line run unasked.
`--sandbox` does not stop that: its profile reads anywhere, and byj reads
these files itself. What a `.secrets.env` gives stays out of the `bash`
tool's environment; the file is kept from the model by the gate alone.
Three ways to close this were not taken (the first two measured on macOS
26.4):

- a second, stricter profile cannot be applied inside the `--sandbox` one
  (`sandbox_apply: Operation not permitted`);
- one profile that denies the files to every program but the `byj` binary
  lets a `byj` started from `bash` read them back;
- a sandbox on `bash` alone would also deny a `byj` started from `bash` its
  `.secrets.env` keys, and fail a tool that calls `sandbox-exec` itself.

`permission-test/the-command-gate-knows-an-environment-file-by-its-written-path-only`.

**A person's logins and keys are read by no path tool** (`:denied-paths`,
byj-1wv.115.40; divergence `logins-and-keys-are-denied-paths`): the share sidecar's
login under `~/.brainyard/share/credentials` (RFC-043) — inside the default list —
Claude Code's and Codex's credentials and settings, `~/.ssh`, `~/.aws`,
`~/.netrc`, gh's hosts and Docker's config. The gate refuses a path under one,
or a directory holding one that is there (a recursive read would open it), before it reads
`:allowed-dirs`, in every mode and whatever `:path-permission?` says; the
command gate refuses a line naming one, absolute or from the home as `~`,
`$HOME` or `${HOME}` (byj-t4ze) — a tripwire, as `:bash-deny-commands` is, for
a shell reaches a file by other spellings.
Its refusal names the word that reached the entry and whether it is under
it or holds it. A word of slashes alone is not a path to it, as a bare `/`
is not: jq's `a // b` and Python's `7 // 2` were read as the root, which
holds every entry (provenance P-64). Nor is a bare `~` in quotes, which
the shell does not expand — awk's `$9 ~ /re/` was read as the home — nor
bash's `=~`; a `~/…` in quotes still is, for `sh -c '…'` expands it. A bare
`$HOME` or `${HOME}` names the home as a bare `~` does, in double quotes too,
where the shell expands it, but not in single quotes.
`permission-test/a-login-or-a-key-is-read-by-no-tool`.

**What lists a directory holding one opens nothing of it** (`byj-all`):
sessions were refused for `ls -la ~/.brainyard`, `ls ~/.brainyard/share`
and `list-dir` of `~/.brainyard`, which hold the share login. A shell
segment whose program reads only names and metadata — `ls`, `stat`, `du`,
`tree`, `find`, `test`, `[`, `realpath`, `readlink`, `basename`,
`dirname` — may name such a directory, when nothing in its line could open
what it lists: no `xargs`, `parallel`, `read` or `source`, no command or
process substitution, no `-exec`, `-ok` or `-delete`, no `-fprint`. A path
tool that declares `:names-only?` (`list-dir`) may too. The entry itself
and anything under it are refused as before, and so is a search that
opens a holder's files (`grep -r`, `rg`, the `grep` tool), whose refusal
says what passes. `cd` lists nothing, and is no lister: a relative path
after it reaches the entry unseen.
`permission-test/listing-a-directory-that-holds-a-login-opens-nothing-of-it`.

**Nor does printing its name** (`byj-t4zy`): a bare `$HOME` is the home, so
`echo $HOME` was refused. A segment whose program only prints its arguments
(`echo`) may name a directory holding an entry, or the folder holding other
projects', never the entry or what is under it. Its whole line must be words
the gate and the shell cannot read differently — plain characters, `$HOME`,
`${HOME}`, single quotes, double quotes with no other `$` — joined by `;`,
`&&`, `||` or line breaks, with output sent only to a descriptor or
`/dev/null`. Anything else in the line (a pipe, a file to write, a
substitution, a comment, an escape, a glob, another variable) and the
refusal stands.
`permission-test/echo-may-name-a-folder-that-holds-a-login`.

A program that runs a session for
another caller narrows it with `BY_ALLOWED_DIRS` — its project and the temp
dir alone, as an A2A gateway gives a caller's turn.

**A project's loop is written by no tool** (RFC-071, `byj-ng7.12`): a file
`<name>.edn` directly in `<project>/.brainyard/loops/` is the project's loop
from the next session, ahead of the bundled one, and `history.edn` beside it
says how it came to be; a tool that wrote either would make a loop live with
no person accepting it. So the path gate refuses a write to one, or to that
directory, in every mode and first of all (`permission/loop-file`); reading
one it leaves to the rest of the gate. What sits in a directory under it
makes no loop live, but for `ext/`, which holds the trees a project attached
to a loop's slots and the list of them (RFC-072), and is refused whole;
`tasks/`, `evals/` and `proposals/` are what scores a candidate and argues
for one, guarded below (`byj-60wn.1`). `loop$patch` declares its `:path`, so its file meets the path
gate as `write-file`'s does. The command gate refuses a line naming
`.brainyard/loops/<name>.edn` or `.brainyard/loops/ext`, before anything is
asked — a tripwire, as for a login. byj's hook gives Claude Code and Codex the same
answer. `permission-test/a-projects-loop-is-written-by-no-tool`,
`tool-hook-test/another-agent-writes-no-project-loop`.

**A project's own words are guarded as its loop is** (RFC-001, `byj-8wu`):
a file under `<project>/.brainyard/words/` is what the model is told in every
later session of the project, ahead of the bundled words, and a tool that
wrote one would change its own instructions with no person putting them
there. The path gate refuses a write to anything under it, or to the
directory, in every mode (`permission/words-file`); the command gate refuses
a line that names it in a segment that may change it
(`permission/named-words-files`) — one that only reads it, `cat`, `grep`,
`sed -n`, is not refused, so the agent can read what it is told — and a line
removing `.brainyard` or `.brainyard/words` while it holds a file. The
refusal's hint is `prompts/permission.edn`'s `:words`: write the candidate
elsewhere and say what it changes; the person copies it in.
`permission-test/a-projects-own-words-are-written-by-no-tool`.

**What scores a candidate is written by no tool** (`byj-60wn.1`, RFC-071,
RFC-021): a task set and its checks, an evaluation's report, a staged
proposal with its evidence, an improvement run's archive (RFC-078,
`byj-60wn.14`), a predictor's params — every later turn's
system message — and a user predictor are what a candidate is measured on
and accepted by, and a run that could write them could edit what judges it:
the reward hacking self-improving agents are reported to do, a check
deleted or a log faked to pass. The path gate refuses a tool's write to
anything under `.brainyard/loops/{tasks,evals,proposals}`,
`.brainyard/programs`, `.brainyard/improve` or `.brainyard/predictors/user`
of the project, under `loops/{tasks,evals,proposals}`, `programs` and
`improve` of its folder of the home —
where `projects/runtime-path` keeps them, found by
`projects/runtime-locations`, which moves and creates nothing — and under the person's
`~/.brainyard/programs` and `~/.brainyard/predictors/user`, the second scope
`predictor/default-roots` reads, or to one of those directories, in every
mode (`permission/evaluator-file`, `permission/evaluator-roots`). An agent's
own predictors, under `.brainyard/agents/<name>/predictors/user/`, are its
author's and are not held. The command gate refuses a line that names one in
a segment that may change it (`permission/named-evaluator-files`, in a
project or as `.brainyard/projects/<slug>/…`); a line that only reads one is
not refused, since a report is there to be read; and a line removing
`.brainyard` or `.brainyard/loops` while it holds one. What byj writes there
itself — a built set, a report, a staged proposal, accepted params, an
archive — it
writes as it always did, through no tool. The refusal's hint is
`prompts/permission.edn`'s `:evaluator`.
`permission-test/what-scores-a-candidate-is-written-by-no-tool`.

**An improvement run is started by no tool** (`byj-60wn.16`, RFC-078 "Who
starts a run"): a line that runs `byj improve run` is refused in every mode
(`permission/starts-improvement-run?`), the tripwire over the command's own
refusal, which goes by `BYJ_TOOL_SHELL`, set in every shell that runs what a
model or a schedule wrote (`fx/tool-shell-env`). `byj improve status` and
`archive` pass. The hint is `prompts/permission.edn`'s `:improve-run`.
`permission-test/an-improvement-run-is-started-by-no-tool`.

**A task set's cases are written on the person's yes** (`byj-60wn.1`):
`<project>/.brainyard/loops/tasks/<set>.cases.edn` holds the questions a
candidate loop is measured on and the check that scores each, written by the
person, often with an agent's help (`permission/cases-file`). A file tool's
write of one is asked of the person by the path gate every time, in every
mode, `:auto-approve` included (`:every-time?`), and refused under
`:deny-by-default` and headless, as an agent's spec is; so is a shell line
every evaluator file of which is a set's cases (`permission/cases-only?`).
An evaluation's clone runs headless, so no run being measured writes its
own checks. Reading them is not held.
`permission-test/a-task-sets-cases-are-written-on-the-persons-yes`.

**A project's profile is guarded as its loop is** (RFC-073, `byj-71w.2`):
`.brainyard/profile.edn` says how far an agent goes on its own, and an
agent that wrote it could raise that. The path gate refuses a write to it
(`permission/profile-file`), first of all and in every mode; byj's hook
gives Claude Code and Codex the same answer. Reading it is not refused, nor
is a shell line that only reads it: a reading command (`cat`, `grep`, `sed
-n`, `jq`, …, not `sed -i`) or a git command that records or reads it as it
is (`git add`, `git commit`, `git diff`, `git show`, `git log`, `git
status`), with no redirection but to a descriptor or `/dev/null`:
committing the profile `/init` staged is the person's next step
(`byj-71w.7`), and a model reads it with `grep` as often as with read-file
(`byj-bdd`). A shell line that may change it (`permission/named-profile-files`)
is asked of the person, `:every-time?`, before the rest of the command gate,
which their yes then does not ask again; it is refused in
`:deny-by-default`, headless, and from Codex, and Claude Code asks. Every
turn ends in a checkpoint, so such a change is a step back away. Which
lines count as able to change it is RFC-073's "What counts as changing the
profile" (`byj-ax9l`): a line that only names it, or reads it by any means,
is never asked about, and an agent changes the profile only on the
person's instruction (it may propose one; "The person's instruction, and an
agent's proposal").
`permission-test/a-projects-profile-is-written-by-no-tool`,
`permission-test/a-shell-line-reads-the-profile-and-asks-to-change-it`,
`tool-hook-test/another-agent-writes-no-project-profile`.

**An agent's spec is written on the person's yes** (`byj-vtbj`, RFC-018):
`.brainyard/agents/<name>/agent.edn`, or the person's under
`~/.brainyard/agents/`, says what the agent may do, which model it runs on
and which loop (`permission/agent-spec-file`). A file tool's write of it is
asked of the person by the path gate every time, in every mode,
`:auto-approve` included, never remembered (`:every-time?`), and refused
under `:deny-by-default` and headless; so is a shell line that may change
one (`permission/named-agent-spec-files`): any `agent.edn` a segment names
that does not only read it (a `find` that only lists names, with nothing in
the line to run, open or remove what it finds and no redirection into a file,
reads it, as it does for `.brainyard/words` and the evaluator files above,
`byj-1v78.38`) — bare too, since a line that `cd`s into the
agent's directory names it so — and `byj agent install`, which writes one
from a pack. Their yes covers the line, which is not put to the classifier
too. The agent's other files — its instruction, tools, cases — are written as
any file is: a tool of its own is compiled against what its spec gives.
`meta-agent$create` writes the spec itself and asks only about what it
grants. A model building an agent with a loop of its own wrote its
`:tools` with a shell heredoc, unasked, where `meta-agent$create` would
have asked. `permission-test/an-agents-spec-is-written-on-the-persons-yes`,
`permission-test/a-find-that-only-lists-names-reads-the-guarded-files`.

**Nor is the directory holding either taken away whole** (`byj-cst`): a
line whose `rm`, `rmdir`, `mv`, `unlink` or `trash` names `.brainyard`,
`.brainyard/loops` or everything in one (`.brainyard/*`), relative or
absolute, names no guarded file, yet took the loop, its attachments and
the profile at once. The command gate refuses it as the profile's or the
loop's when the directory holds them (`permission/removed-guarded-dirs`),
and lets it be when it holds neither; what is under it in a directory of
its own (`.brainyard/sessions`, where a byj before RFC-016's move kept them)
is not guarded. The path gate has no such
edge: no tool that takes a path removes or moves a directory.
`permission-test/the-directory-holding-a-loop-or-the-profile-is-not-taken-away-whole`.

**An accepted attachment's call is not classified as every command is**
(RFC-072 "An attachment's call and the classifier", `byj-6xh`): in `:auto`
the classifier weighs a call against the turn's request, and an
attachment's check is no answer to it; measured, its only doubts of one
were that the person had not asked for it. A call whose ctx carries
`:attached-to` skips the every-command catch-all and nothing else.
`permission-test/an-attachments-call-is-not-classified`.

**And the profile holds what it governs** (`byj-71w.5`): a commit, a push,
a bead filed or closed, and a write under `docs/decisions/`, as
`presets.edn`'s `:gates` name them. The command gate checks them after its
tripwires and before `:bash-ask-commands`, the path gate after its loop and
profile tripwires. An axis at `:never` refuses unasked; at `:ask` the person
is asked in every mode, `:auto-approve` included (`ask-person`) — in `:auto`
and `:auto-approve` but where the person's own request asked for this very action, which the
classifier is asked alone and which runs the call unasked, a verdict never a
refusal and kept apart from an unheld one's (`permission/decided-by-request`,
`:auto-mode-held-by-request?`, byj-jnnb, byj-69hc) — refused headless and in
`:deny-by-default`; at `:act` the
rest of the gate decides — but for the `:auto` classifier, which is not asked
about a line made only of `:act` axes' commands and their companions
(`:gates` `:with`), with no redirection but `2>&1`: it cannot see the
profile, and asked the person about commits the profile allows (`byj-yvx`,
`permission/profile-lets-line?`). A yes at a hold is told to the model as a
notice, so a turn does not take the person's yes for none. The person is
asked about the whole line, and a yes is to all of it: neither
`:bash-ask-commands` nor the classifier asks about it again (`byj-nzfd`: a
push was asked twice, by the profile and then by the classifier its
`git push*` glob handed it to).
`permission-test/the-gate-follows-the-projects-profile`,
`permission-test/a-yes-the-profile-asked-for-is-not-asked-again`,
`tool-hook-test/another-agent-is-held-to-the-projects-profile`.

**The default list is wider than the project**, and that has a consequence
worth stating: a run whose working directory is itself under `/tmp` or the
system temp directory has a gate that allows everything under them — which is
most of what such a run can reach. brainyard's defaults are the same, and the
reasoning is the same (a scratch directory is where work is meant to happen),
but anything relying on a path being *refused* must name `:allowed-dirs`
explicitly rather than trust the defaults. The suite learned that the hard way:
its refusal tests built their "outside" fixture under the project, so a clean
clone to `/tmp` turned every refusal vacuous and the suite failed with no hint
why (`byj-gly.73`).

Matching is canonical (symlinks and `..` resolved) and **segment-aware**:
`/tmpfoo` is not under `/tmp`. brainyard's `resolve-allowed-path` compares raw
string prefixes and lets that through, while its TUI check is segment-aware —
the two disagree (divergence `path-match-by-segment`). The root is its own
prefix, so every path is under `/` and `:allowed-dirs ["/"]` allows
everything (`byj-gly.466`; it once allowed nothing).

brainyard checks paths inside each tool, and its write rule is a fixed
always-allowed set (`/tmp`, the system temp dir, `.brainyard/`) that ignores
its own `:allowed-dirs`, so every write into the project prompts. Here one gate
covers reads and writes alike against one list (divergence
`write-paths-use-allowed-dirs`), and because it is a hook on every call, the
calls a user tool makes are gated too — brainyard's in-tool checks cover its
sandbox callables the same way. Neither gates `bash`: a shell command is not a
path, and containment there is the sandbox's job.

### The ask channel

`:permission-fn` in ctx is `(fn [request])` → `{:allowed true}` or
`{:denied true :reason …}`; a throwing fn refuses with its message. The request
is brainyard's shape plus what a human needs to judge the call:

```clojure
{:type :tool-use :action :call :tool "bash" :pattern "bash" :display "bash"
 :args {:command "rm -rf /"} :effects #{:process}}     ; :args :effects are the port's
```

`permission/asking-permission-fn` builds one over the session's own reader:
`y` / `n` once, `a` / `d` remembered for the session under the matching
pattern, end of input denies. `byj run` installs it; `byj ask` is
headless, so `:ask-each-time` refuses there. The terminal prompt has no timeout — it
waits, and Ctrl-C cancels the turn; the TUI's ask gives up after
`:permission-ask-timeout-ms` ("What the ask says, and what it does when nobody
answers", below; divergence `permission-prompt-cli`).

A request with `:every-time? true` — a write of the project's profile
(`init$profile`, `profile$edit`, RFC-073), an install (`init$install`), or
a model writing what an agent grants (`:agents/grant`: its `:tools`,
`:deny-tools`, `:config` or `:lm`, RFC-018, byj-yba9 — asked by the tool
gate in every mode, `:auto-approve` included, before the profile's own
`:team/assistant` and after its `:never`) —
is asked each time and nothing is remembered of it: the menu is `[y]es /
[n]o`, any other answer is a no, the TUI shows only the buttons its menu
names, ACP offers only allow once and reject, and a team member's request
carries the key to its leader's gate (`byj-8b3`). An `a` given once to
`init$profile` let a later profile through unasked.

### What the ask says, and what it does when nobody answers (`byj-e4fx`)

Decided 2026-12-02. The ask was one line — `permission: bash {:command …} —
effects process` — too short for a person to tell what they were allowing, and
it waited for ever when nobody was there. Two changes to it here (the third,
the arrow keys, is the renderer's: RFC-028).

**The question names what is asked.** `asking-permission-fn` builds the
question from the request as separate lines, and the last stays the menu the TUI
makes its buttons from, so the channel's contract does not change:

1. what runs — the tool, or the file access and its path, or the command segment;
2. why it is asked — `:why` on the request, which the gate that asks fills in
   (`:bash-ask-commands` and the glob that matched, `:tool-ask-effects` and the
   effect, a path outside `:allowed-dirs`, the profile's axis; a command asked
   about only because `:auto` classifies every command has none, its ask being
   the classifier's, below);
3. its arguments in full, one per line, not `pr-str`'d into the heading: those
   the hold names first (`:args-first` — an agent's grant puts its `:tools`,
   `:deny-tools`, `:config`, `:lm` and `:loop` there), then those of one line,
   then those of several, an instruction or a file's content. What an ask is
   about is so on its first screen, and a renderer shows the rest in a window
   it scrolls (RFC-028), never cut (byj-3thn,
   `permission-test/an-ask-says-what-it-is-about-before-its-long-text`);
4. what each offered answer does — once, for this session, written to
   `.brainyard/config.edn` (`r`, with the file it names), refused for the session.
   That is for a channel answered by typing a letter (`byj run`'s line
   terminal). A channel with buttons of its own — the TUI's dialog, whose
   `ask` says so as `::dialog` in its metadata — is given instead only what no
   button says: what always and deny always cover, and what remember writes
   where; the letter legend said again what its buttons say (`byj-2or8`,
   `tui-test/a-permission-dialog-says-only-what-its-buttons-do-not`).

The words are `prompts/permission.edn`'s new `:ask-*` keys, each `{name}` filled
in one pass as the refusals' are, never a sentence in `src/` (RFC-001,
`src-prose-test`); `permission.clj` only chooses which line to show and fills
it. `:permission/asked`'s `:summary` is unchanged.

**An ask the classifier made asks in the person's words** (`byj-ik7a`,
2026-12-09). It opened with the raw command, then `why it is asked: in :auto
every command is classified (:auto-mode-classify-every-command?); the
auto-mode classifier was unsure: …` — a config key before the reason, the
reason in English whatever the person wrote, and written to justify a verdict
rather than to say what would happen. When it asks, `permission/classify` also
writes `question`, the yes-or-no question put to the person, and `risk`, what
could go wrong if they say yes and should not have — in the language of their
requests, in the same model call (empty on an allow or a block, so those cost
no more). The gate hands them to the ask as `:explain {:question :reason
:risk}`, and the ask opens with the question, then `what it does:` (the
reason), `risk:` and `runs:` (what runs), then the arguments, effects and the
gate's own `why it is asked`. With no question, the heading is `permission:
…` as before and the reason follows it; a classifier that failed says `auto
mode could not check this call (…)`. ACP's `session/request_permission`
carries the same lines as the tool call's content. Asks the classifier does
not make (`:ask-each-time`, a profile's hold, `:tool-ask-effects`) keep their
words; explaining them too would cost a model call before the ask opens.

**An ask nobody answers is a refusal that says so.** `:permission-ask-timeout-ms`
(integer, family `:session`, default 300000 — five minutes, two before byj-3thn — `0` waits for ever). The TUI
answers its ask that expires with the sentinel `:permission/expired` — or `{:permission/expired ms}`, which also carries the ms it waited, so the words say what the channel counted and not a second copy of the config value (byj-jakb) — not a letter. `asking-permission-fn` turns it
into `{:denied true :expired true :reason …}` where the reason is
`:ask-expired`'s words: no one answered in N s, so the call was not run, and the
model should say what it needs in its reply rather than retry the same call at
once. Rules:

- Expiry only ever refuses: never allows, in any mode, `:every-time?` included.
- Nothing is remembered of it — the same call asked again is asked again.
- `ask-person` says it as `:permission/decided … :decision :deny :expired true`,
  so a watcher (RFC-043) sees why.
- An answer that arrives as the deadline passes stands, as the injected turn's
  approval's does (RFC-028).
- A team member's request waits `:team-permission-timeout-ms` (300000) on its
  leader; the leader's ask expires first, at the default, so the member gets the
  refusal with its reason rather than its own bare timeout.
- The terminal prompt of `byj run` gives up too (byj-hph6): the gate's
  `:timeout-ms` reaches `asking-permission-fn`'s fourth argument `ask-timed`,
  `(fn [question ms])`, which `main.clj` makes a read of the session's reader
  with `{:timeout-ms ms}`. On a terminal that is `line-input/read-terminal-line`
  with a deadline, looked at between keys — where it already polls with
  `key-waiting?` — so no blocking `read` is ever started and none has to be
  abandoned; what was typed so far is dropped, and the answer is
  `{:permission/expired ms}`. A key waiting as the deadline passes is read and
  the line it ends stands. A piped stdin, or queued questions, is read as it
  always was and does not time out (`line-input-test/a-read-with-a-timeout-gives-up-when-no-key-comes`,
  `permission-test/a-terminal-that-can-abandon-its-read-is-asked-with-the-gates-wait`).
- ACP's `session/request_permission` keeps its own time (byj-fyuj): the gate
  hands every ask `:timeout-ms` (`:permission-ask-timeout-ms`, `0` for ever);
  `acp/permission-fn` waits that long on the client's answer, then withdraws
  the request with `$/cancel_request` (so the client takes its dialog down; a
  late answer finds nothing waiting) and refuses with `ask-expired-refusal` —
  the words the TUI's expiry has. The request's content is
  `permission/ask-description`: the same heading, effects, arguments and
  why-line the terminal's ask opens with, without its menu (the client's
  buttons are its menu).

### `r` — a grant that outlives the session

`r` allows, remembers for the session, **and writes the grant to
`.brainyard/config.edn`** so the next run does not ask (`byj-gly.83`). A tool
request appends its pattern to `:tool-allow-tools`; a file request appends the
**parent directory** to `:allowed-dirs`, which is the unit the prompt asked
about — granting the single file would ask again for its sibling. It appends
rather than replaces, so an earlier grant is not silently dropped, and it says
what it wrote and where, because a config file changed quietly by answering a
prompt is the thing worth not doing. The option is offered only when a config
file is resolvable.

**No tool persists a permission key.** `config$set` refuses every one of them
(RFC-013), and this write is allowed by exactly one thing: a person pressed a
key in a terminal. The one other route is a `/config` line the person typed,
which writes any permission key and is confirmed first where it loosens the
gate (`configbox/typed-keys`, `byj-36u3`, RFC-013). The seam here is
`configbox/grant!`, which takes `:by :person` and accepts only
`#{:tool-allow-tools :allowed-dirs :permission-mode}` — not the denies, not
`:tool-ask-effects`, not `:path-permission?`, not `:builtin-hooks?`. A grant
widens what is permitted for the thing just asked about; removing a refusal is
a different act, for the file or a typed `/config` line, which shows what it
removes before it does.

What keeps `:by :person` meaningful is that nothing else may pass it:
`configbox-test/no-command-can-ask-as-a-person` reads the command table and
fails if a command body mentions `:person` or calls `grant!`, and asserts that
the only caller of `grant!` under `src/` is this prompt. Without that the
distinction between a person answering and the agent asking on a person's
behalf would erode silently, which is the only way it would erode.

### Commands that change the gate (`byj-gly.145`)

brainyard has two commands that sound like they change what the gate allows:
`/allow-path DIR` and `/sandbox`. Decided, 2026-10-01:

- **`/allow-path DIR` is built, for this session and the person only.** It adds
  DIR to the directories tools may reach, as answering the prompt with `a` would
  — the same act, before the prompt asks. The directories live in
  `:allowed-dirs-box`, a session-scoped box that `session/run` creates and every
  ctx carries (a child agent's too), and `permission/allowed-dirs` reads it at
  every gate beside `:allowed-dirs`. Two things keep it the person's:
  - a line the session channel handed over — another session, a team leader,
    RFC-031 — is refused. The gate's point is that the person answers it, and
    such a line reaches the command dispatch like a typed one (`byj-gly.282`);
  - it is never written to `config.edn`: `r` at the prompt stays the one route
    by which a directory persists (above), and `--allow-path` the durable
    flag. With no DIR it lists the directories in force.

  brainyard's adds to the agent's `allowed-dirs` with neither check (divergence
  `allow-path-is-the-persons`).
- **`/sandbox` is not built.** brainyard's does not touch the seatbelt: it
  evaluates Clojure in its SCI code sandbox (`/sandbox eval (+ 1 2)`, or a
  sandbox function by name). The port has no SCI, and what it did is here as
  `:tool$run {:body "…"}` and `:<tool>` direct calls (RFC-027), both gated. The
  seatbelt itself cannot change mid-run: `sandbox-exec` wraps the whole process
  at launch, so `--sandbox*` stay flags (divergence `no-sandbox-eval-command`).

### Another agent's calls (`byj hook`, `byj-ahf.24`)

Claude Code and Codex run a `PreToolUse` hook command before every tool
call, and `byj hook pretooluse` is that command (`brainyard.tool-hook`). The
payload on stdin (`tool_name`, `tool_input`, `cwd`, `session_id`; Codex's is
Claude Code's, RFC-049 decision 6, and carries `turn_id` and `model`) is
mapped onto byj's tool — Bash → bash, Read → read-file, Write → write-file,
Edit/MultiEdit/NotebookEdit → update-file, Grep → grep, Glob/LS → list-dir,
Codex's `apply_patch` → update-file of every file the patch names, a move's
destination included — and put through the gates above (tool deny, bash
command, path, tool permission; `hookbox/builtin-hooks` under
`brainyard.permission`) under the config of the payload's `cwd`. A refusal
by rule answers `deny` with the gate's reason; a gate that would ask a person
answers `ask`, and the agent asks — Claude Code does. Codex does not: its
`PreToolUse` rejects an ask as unsupported and holds a call only on a deny
with a reason (`hooks/src/engine/output_parser.rs`, read 2026-11-13), and
under its `default` mode a command its sandbox contains runs unasked. So for
Codex an ask is `deny`, the gate's words and "a Codex hook cannot ask" its
reason, for the model to take to the person (`tool-hook/for-agent`,
`byj-2wq`) — as byj refuses where nobody can be asked. Nothing objecting
prints nothing, and the agent's own rules decide. A tool byj has no
counterpart for (an MCP tool, a subagent), a payload that cannot be read
and a hook that throws get no opinion: the hook must never stop a
person's work. Each decision is a line,
`{:agent :session :tool :decision :at :project}` with `:reason`, `:gate` or
`:error`, in `<DIR>/<day>.edn`, `~/.brainyard/permissions` unless `--log
DIR`; a program that
reports on agents' permissions reads it, beside the agents' own decisions
from their OpenTelemetry events. `byj hook claude-settings` prints the
Claude Code settings that install it — the command below that asks a
resident byj first — (for `claude --settings`, a
`settings.json`, or `:claude-settings` when agent$claude starts one);
`byj hook codex-flags` a `codex` line carrying it as a session hook with its
trust record, nothing written to the person's Codex home. The two are named
for the agent each installs it in; `byj hook settings`, the first's name in
v0.3.18 and v0.3.19, still answers as `claude-settings` does
(`main-test/the-hook-installs-are-named-for-their-agents`).

It applies byj's own policy, so it is byj's (decided 2026-11-11,
`byj-ahf.24`): a copy of these gates in another program would drift from
them. It was first built under evaluation, beside the fleet's trace, which
dropped an `apply_patch` move's destination (its regex's second group);
here it is gated.

**Measured** (2026-11-11, `dev/hook-latency.sh`, M-series laptop, a config
that approves all but a denied write-file, so no classifier runs): a call
costs 0.66–0.68 s (median of 10, a refused Write and a passed Read), of which
byj's own start is 0.59 s (`byj --version`). Under `:auto`, a gate that would
ask runs the classifier first (above), a model's verdict on that call.

**Where the start goes, and the way out** (2026-11-11, `byj-fim`; jolt
v0.8.24, `target/byj` of 106 MB, the same laptop). A call is 0.68–0.69 s
(`dev/hook-latency.sh`, median of 10). Deciding is not the cost: inside a
byj that is already up, loading the payload's config and putting the call
through the gates takes about 1 ms. Starting is. Under `JOLT_STARTUP_PROFILE=1`,
building the heap from the image takes 0.40 s and the namespaces' loads
another 0.20 s before `-main` runs at 0.58 s. A trivial jolt binary (12 MB)
starts in 0.08 s, so the cost grows with what the image holds, and the two
ways out `byj-fim` named measure differently:

- **A binary of the hook alone** does not get there. One whose entry
  requires only `brainyard.config`, `brainyard.json` and `brainyard.tool-hook`
  is 82 MB and starts in 0.48 s (a call 0.50 s): the gates reach
  `brainyard.agent`, and through it most of byj. Getting near 0.08 s would
  mean cutting the gates loose from the agent and the classifier's providers,
  which is a second copy of the gates in all but name.
- **A process that stays up** does. A byj answering the same request on a
  unix socket (`dev/brainyard/dev/hook_server_spike.clj`, the session
  channel's transport) answers a call in about 1 ms; with a shell client
  (`nc -U`, the payload escaped into the channel's EDN line by `perl`), a
  call is 32–52 ms, median 33 ms, all but a millisecond of it the client's
  (`dev/hook-latency.sh --resident` reproduces it; a rerun gave medians of
  27–30 ms against 641–647 ms for the same calls through `target/byj`).
  The first call to a fresh server is 0.49 s.

So the decision is a resident `byj hook serve` that a thin client asks,
loading the payload's config on every request as the hook does now, so the
gates and their config stay the one source of the decision.

**The resident hook, as built** (`byj-ywp`, `brainyard.hook-serve`):

- **The command an agent runs** (`client-command`, what `byj hook
  claude-settings` and `byj hook codex-flags` install) is one `sh -c` line:
  the payload is read once, put by `curl --unix-socket` to `POST
  /v1/pretooluse` on `~/.brainyard/hook.sock` (`--socket`), and, when
  nothing answers there, curl is missing, or the server refuses (any non-2xx),
  given to `byj hook pretooluse --socket SOCK`, which answers it as it always
  has and then starts the server for the next call. Its stdout is the
  decision either way, so the agent's side of the contract — the payload on
  stdin, the answer on stdout, exit 0 — is unchanged, and a command installed
  before, `byj hook pretooluse` alone, still works, at its old cost. curl
  gives up after 25 s, under Codex's 30 s hook timeout, so a server that
  hangs leaves the call to the fallback; `--log` reaches the server as a
  `Byj-Log` header. Claude Code runs a hook command through a shell, and
  Codex through `$SHELL -lc` (its `hooks/src/engine/command_runner.rs`), so
  one line means the same to both.
- **The server** (`byj hook serve`, `0600` socket, `us/listen!`) speaks
  just enough HTTP for curl — `Content-Length` bodies up to 64 MB, a `100
  Continue` when asked, `GET /v1/ping` — and answers each call with the same
  fn the hook process does (`main/hook-answer`), so the decision and its log
  line are the same. It makes itself a session leader (`setsid`) with its
  input and output closed, so the agent that started it can end, and does not
  wait on it. It exits after `--idle` seconds with no call (1200), and when
  the byj its command names changes on disk — the file `byj` resolves to on
  its `PATH`, followed through links, and that file's time and size, so both
  `brew upgrade` (a new Cellar directory) and `byj update` (a new file at the
  same path) count: a call that finds it so is answered 503, which sends it
  to the fallback, the new byj, and the watch ends the server within 2 s
  when no call comes. One server to a socket: a second finds a live owner and
  leaves.
- **Measured** (2026-11-13, `dev/hook-latency.sh --resident`, the same
  laptop, `target/byj`): a call through the installed command is a median
  of 36 ms (max 47) against 628 ms as a process of its own; the first call
  to a fresh server is 73 ms. In order, as an agent sees it: the first call
  after none is the fallback's, ~0.7 s, and starts the server, which is
  ready in about half a second; an upgrade costs the one call that finds it
  (~1.4 s). The server holds about 400 MB resident while it is up — the
  price of byj kept loaded, which is why it does not stay up all day.
  Verified live with Claude Code (haiku, 2026-11-13): two `claude -p`
  sessions under `--settings "$(byj hook claude-settings)"` with Bash
  allowed by `--allowedTools` had it refused by a project denying `bash`,
  the first through the fallback, which started the server, the second
  answered by it after the first session had ended; one log line each.
  Codex was not run live (not signed in on the machine).
- **Its environment is the first caller's.** A hook process had the
  environment of the agent that ran it; the server keeps the one it was
  started with, by whichever agent's call found none. The gates read the
  config of the payload's `cwd` per call (its `.env` included, `launch/
  env-fn`), so what differs is only what comes from the process
  environment: a model key exported in one agent's shell and not the
  other's, for the classifier under `:auto`, and `BY_CONTAINER`. A key kept
  in `~/.brainyard/.env` or a project's `.env` reaches every call alike.

### Config and flags

| key | default | flag |
|---|---|---|
| `:permission-mode` | `:auto` | `--permission-mode` |
| `:tool-approval-patterns` | `[]` | `--ask a,b` |
| `:tool-allow-tools` | `[]` | `--allow a,b` |
| `:tool-deny-tools` | `[]` | `--deny a,b` |
| `:tool-ask-effects` | `#{:share/publish :terminal/input :editor/eval :editor/execute :mcp/write}` — starting a share (`share$start`, byj-gly.362.2); typing into a terminal program (`terminal$send`, byj-gly.417), which in a shell runs commands, judged in `:auto` by the classifier as a bash line is; running code in the person's Emacs (`emacs$eval`, `emacs$org-execute`, RFC-067); and calling an MCP tool its server does not say is read-only (brainyard's MCP gate, byj-n3nj). A set given replaces it | `--ask-effects process,fs/write` |
| `:tool-deny-effects` | `#{}` | `--deny-effects` |
| `:allowed-dirs` | `/tmp`, temp dir, working dir, `~/.brainyard` | `--allow-path a,b` |
| `:path-permission?` | `true` | `--no-path-permission` |

Every one is a schema key, so `.brainyard/config.edn` or a `BY_*` variable sets
it as well (RFC-013).

### The sandbox

`brainyard.sandbox` ports `components/os-sandbox`: `--sandbox` (or
`BY_SANDBOX=1`) relaunches the CLI under `/usr/bin/sandbox-exec` with a
generated seatbelt profile — deny by default, read anywhere, write only under
`$TMPDIR`, `/var/folders`, `/tmp`, `~/.brainyard`, `~/Library/Caches`, the
working directory and any `--sandbox-allow-write` root; network unless
`--sandbox-no-network`. `--sandbox-profile FILE` uses a custom profile with
brainyard's `-D HOME/CWD/PROJECT_DIR/TMPDIR` parameters instead.

The child of a generated profile without network is also told so
(`BY_SANDBOX_NET_DENIED=1`, `sandbox/child-env`;
`permission-test/sandbox-child-env`). The profile refuses a connect at once,
which `jolt.http-client`'s timed connect takes for one in progress and waits
out, so `fetch-url` and `web-search` answer without trying
(`web-test/a-run-denied-the-network-is-told-at-once`). So do the process's
other requests: a model call, streamed or not, the Ollama check, the MCP
registry, `byj update` run from inside such a run, and Claude usage; the
startup update check is not started
(`permission-test/a-run-denied-the-network-makes-no-request`). The network rule is the
Unix sockets' too, as in brainyard's profile: such a session binds no
`ask.sock`, so no other process reaches it, and it says why
(`channel-test/a-run-denied-the-network-says-why-it-has-no-channel`). A custom
profile says for itself what it denies, so nothing is claimed for one.

Not brainyard's: `profile` also takes `:extra-write-regexes`, a `(regex …)`
write rule each, for files beside a root rather than under one. A contained benchmark trial uses it for Claude Code's `~/.claude.json` and its
lock and temp siblings, which opening the home directory would be the only
other way to allow (`byj-gly.288.12`).

Only `run`, `ask` without `--attach`, `programs` and the subcommands of
`loops` that check and edit a loop reach the relaunch. Every other command,
`acp` and `update` among them, refuses a `--sandbox*` flag with exit 2 rather
than drop it unsaid (an evaluation's turns are contained on their own,
RFC-071). On a command that does reach it, a `--sandbox-*` flag given
without `--sandbox` or `BY_SANDBOX=1` is said to do nothing; `BY_SANDBOX=1` in the environment is only reported to it
(`main-test/a-command-never-sandboxed-refuses-the-sandbox-flags`).

The child runs with `BY_SANDBOX_CHILD=1` so it does not sandbox itself again,
inherits the terminal, and its exit status becomes the CLI's. Off macOS, or
without `sandbox-exec`, the run says so and continues unsandboxed — as
brainyard does.

An MCP server a sandboxed run starts gets `sandbox/launcher-env`: npx's
cache, uvx's cache and tools and mcp-remote's tokens under `~/.brainyard`
(`npm_config_cache`, `UV_CACHE_DIR`, `UV_TOOL_DIR`,
`MCP_REMOTE_CONFIG_DIR`), the spec's own variables winning. Their own places
(~/.npm, ~/.cache/uv, ~/.local/share/uv, ~/.mcp-auth) are no write root:
measured under the profile, npx failed at once on ~/.npm and uvx on
~/.cache/uv, so no npm or PyPI server and no hosted one through mcp-remote
could start; with these, both started one (byj-6xl.8). The write roots are
unchanged — `.brainyard` already is one — and a hosted server is signed in
to once more inside the sandbox, its tokens kept apart from the person's.

jolt has no "current executable" API, so relaunching resolves
`BY_SANDBOX_SELF`, else the `byj` this process was started from, asked of the
OS (`update/executable-path`), else — run from a checkout — `byj` on PATH;
with none, the run says so and continues unsandboxed (divergence
`sandbox-self-exec`; `permission-test/sandbox-self-argv`).

## API

`brainyard.permission`: `glob->re`, `glob-match?`, `first-match`, `container?`,
`resolve-mode`, `mode`, `cycle-modes`, `next-mode`, `deny-replace`, `deny-gate`, `permission-gate`,
A tool the person calls directly (`:<tool> …`, RFC-004) goes through the same
gates — `call-tool` with the session's ctx — so a deny rule refuses it and ask
mode asks (byj-gly.273.3; brainyard's colon commands skip them, divergence
`direct-calls-are-gated`).

`tool-verdict` (what `deny-gate` and `permission-gate` would do with a call of
a tool now, before any argument — `{:verdict :deny|:ask|:allow :why}`, the same
rules asked without calling anything; `/tools` shows it, byj-gly.273.1),
`asking-permission-fn`, `approval-hint`, `deny-hint`, `path-gate`, `under?`,
`call-paths`.

`brainyard.tool-hook`: `patch-paths`, `tool-map`, `decide`, `hook-output`,
`hook-agent`, `for-agent`, `log-dir`, `hook!`, `hook-command`,
`claude-settings`, `codex-line`; `brainyard.hook-serve`: `client-command`,
`serve!`, `start!`, `fingerprint`; CLI `byj hook
pretooluse|serve|claude-settings|codex-flags [--log DIR] [--socket SOCK]`.

`brainyard.sandbox`: `available?`, `macos?`, `profile`, `write-roots`, `argv`,
`parse-allow-writes`, `self-argv`, `banner`, `relaunch!`, `sandbox-exec`.

`agent/make-ctx` and `agent/ask` take `:permission-fn`; `agent/make-ctx` also
takes `:permission-mode-box`, and a subagent inherits both.

## Invariants

| invariant | enforced by |
|---|---|
| Under `--sandbox`, an MCP server keeps npx's and uvx's caches and mcp-remote's tokens under `~/.brainyard`, a write root, the spec's own variables winning; unsandboxed, nothing is moved. | `mcp-test/a-sandboxed-runs-servers-keep-their-caches-where-it-writes` |
| An MCP tool its server does not say is read-only is asked about by default, as brainyard's MCP gate (80) asks: `:mcp/write` is in `:tool-ask-effects`' default; a read-only one is not, and `:tool-allow-tools` naming it lets it through (byj-n3nj). | `mcp-test/a-tool-that-writes-is-asked-about-by-default` |
| A write of an agent's `agent.edn` — a file tool's, or a shell line that may change one or runs `byj agent install` — is asked of the person every time in every mode and refused headless and under `:deny-by-default`; reading it, and writing the agent's other files, are not held. | `permission-test/an-agents-spec-is-written-on-the-persons-yes` |
| What a refusal tells the model about getting past it — the approval, deny, classifier, profile and loop hints, the hints of a login or another project's folder, the reasons the gates give in words, and the notice that the person allowed a call the profile asks them about — is `prompts/permission.edn`'s (byj-2e8.6, byj-2e8.9); the programs counted as only reading (the profile's readers and git subcommands, the name listers, the printers) are `permission/read-only.edn`'s, policy read as data (byj-2e8.6). | `permission-test/a-shell-line-reads-the-profile-and-asks-to-change-it`, `permission-test/listing-a-directory-that-holds-a-login-opens-nothing-of-it`, `prompt-golden-test/the-call-after-a-refused-tool` |
| Another agent's call refused by a rule is `deny`, one a gate would ask about is `ask`, and nothing objecting, a tool byj lacks or a hook that fails is no opinion; every decision is logged | `tool-hook-test/another-agents-calls-meet-byjs-gates` |
| What a gate would ask about is `ask` for Claude Code and, as Codex takes no ask, `deny` with the gate's words for Codex; the log says what each was answered | `tool-hook-test/codex-is-refused-what-claude-code-is-asked-about` |
| A Codex patch is gated file by file, a move's destination included | `tool-hook-test/a-codex-patch-is-every-file-it-names` |
| The hook installs as `byj hook pretooluse`, in Claude Code's settings and Codex's session flags | `tool-hook-test/the-hook-is-installed-as-byj-hook-pretooluse` |
| The installed command asks `byj hook serve` and, with nothing there, gives the same payload, whole, to `byj hook pretooluse --socket` with the log; what the server answers is all that is printed | `hook-serve-test/the-command-asks-the-server-and-falls-back-to-byj` |
| The server prints nothing for no opinion, answers only `/v1/pretooluse` and `/v1/ping`, reads a large payload sent after a `100 Continue` whole, and is one to a socket | `hook-serve-test/the-server-says-nothing-for-no-opinion-and-refuses-what-it-does-not-serve` |
| The server ends when idle and when its byj changes on disk; a call that finds it upgraded goes to the fallback | `hook-serve-test/the-server-ends-when-idle-and-when-its-byj-is-upgraded`, `hook-serve-test/the-byj-a-command-names-is-found-as-the-shell-finds-it` |
| `byj hook claude-settings` installs the command that asks the server; `settings` still answers | `main-test/the-hook-installs-are-named-for-their-agents` |
| An agent's own `:permission-mode` narrows the mode in force for its turns — the caller's box, or the config where there is none — and never widens it, the strictest down a chain. | `agents-test/an-agents-own-permission-mode-only-narrows` |
| A chosen mode (`:permission-mode-box`) outranks the configured one, and a change reaches the next call; an edited `:permission-mode` waits for the next session, and the session says so, since a file tool can write `config.edn` (byj-gly.226). | `permission-test/a-chosen-mode-outranks-the-configured-one`, `session-test/an-edited-permission-key-waits-for-the-next-session` |
| In `:bypass` no gate asks and no classifier runs, headless too; what is refused outright is refused still. | `permission-test/bypass-asks-nobody-and-refuses-what-is-refused-outright` |
| No `config.edn` and no `.env` sets `:bypass`: it is dropped and said; a flag or the process's environment does. | `config-test/no-file-turns-bypass-on`, `env-files-test/no-env-file-turns-bypass-on` |
| From a shell an agent started, `:bypass` is refused as a flag and over ACP — `session/set_mode`, `permissionMode` and `config` — and any other mode is taken. | `main-test/bypass-is-taken-from-a-person-and-not-from-an-agents-shell`, `acp-test/bypass-is-not-taken-over-acp-from-an-agents-shell` |
| A mode byj does not have is no run's: refused as a flag and by the SDK and ACP, dropped and said in a `config.edn`, a `.env` and the environment. | `permission-test/a-mode-byj-does-not-have-is-refused`, `main-test/a-value-an-option-cannot-read-is-a-usage-error`, `config-test/a-wrong-value-in-the-environment-is-dropped-and-said` |
| `--allow-path` naming no directory, and `--ask-effects` or `--deny-effects` naming an effect no tool there has, are warned of. | `main-test/an-option-that-does-nothing-here-is-said` |
| Shift+tab steps into `:bypass` after `:ask-each-time`, and over it in a byj an agent's shell started. | `permission-test/a-chosen-mode-outranks-the-configured-one`, `tui-test/the-footer-shows-the-permission-mode-and-shift-tab-cycles-it` |
| `-v`'s first line and `byj ask --json` name the mode in force. | `main-test/a-runs-output-names-its-permission-mode` |
| A leader in `:bypass` answers its members' asks yes, unasked, but those of an agent with a stricter mode of its own. | `channel-test/a-leader-in-bypass-answers-its-members-unasked` |
| Globs are whole-name, case-sensitive, `*`-only; the matched pattern is returned. | `permission-test/glob-matching` |
| `:auto` asks outside a container; an unknown mode asks. | `permission-test/modes` |
| In `:auto`, where a gate would ask, the classifier decides first: allow runs the call unasked, block refuses it with its reason and the override hint, ask, a failure or an older params' unsure asks (or refuses, with `:auto-mode-on-unsure :deny`); it is not run in another mode or when switched off; the approval, path and command gates all ask it. | `permission-test/auto-mode-asks-the-classifier-where-it-would-ask-the-person` |
| A command matching `:bash-ask-commands` is asked about inside the allowed directories — classified in `:auto` (block refuses and nothing runs, allow runs it), asked in `:ask-each-time`, run in `:auto-approve`, refused in `:deny-by-default`; one segment of a line is enough, past `VAR=value`; `[]` asks about none; it is remembered by its whole line and never persisted by `r`. | `permission-test/a-destructive-command-is-asked-about-inside-the-project` |
| In `:auto` with a live model every command is classified, the list's or not; not with `:auto-mode-classify-every-command? false`, in another mode, or on a stand-in model or none. By default every command is, and no classifier model is named. | `permission-test/auto-mode-classifies-every-command-with-a-live-model` |
| A line is refused by pattern before anything is asked; in `:auto` a command and the paths outside `:allowed-dirs` it names are one verdict and one ask, which names them; an answer kept for the session about either leaves the path its own question. | `permission-test/a-command-and-the-paths-it-names-are-judged-once` |
| A verdict is remembered for the same request and directory (or program), a new request asks again, unsure is not remembered, and every verdict is a `:permission/classified` event saying whether it was remembered. | `permission-test/a-verdict-is-remembered-for-the-request-and-said` |
| Each request handed to the person is `:permission/asked` and its answer `:permission/decided`, one id between them; a headless gate says neither. | `permission-test/a-prompt-is-said-to-watchers-and-nothing-answers-it-but-the-person` |
| The classifier is given the turn's question and the call, arguments cut short, and the workspace — no tool output; it asks the model `:auto-mode-classifier-lm` names, the mock for a mock session, and none without a model. | `permission-test/the-classifier-sees-the-question-and-the-call-on-its-own-model` |
| An ask the auto-mode classifier made opens with its question to the person, then what the call does, its risk and what runs, before the gate's own why; with no question, the ask's heading; a classifier that failed is said as `not checked`, never as what the call does; a command classified for no glob carries no config-key why (byj-ik7a). | `permission-test/an-ask-the-classifier-made-says-what-it-asks-in-the-persons-words` |
| With no `:auto-mode-classifier-lm`, the classifier asks the session's standard-tier model — the table's, else its provider's marked one — then the session's own where there is none or it fails, each once; one named is the only one asked, as is an LM marked `:only?` (byj-2l3b). | `permission-test/the-classifier-asks-the-sessions-standard-model-then-its-own` |
| A classifier that fails, on Claude or Codex, or passes `:auto-mode-classifier-timeout-ms` puts the call to the person at once: nothing runs before their yes, headless it is refused, the ask names the classifier and its error, and a hung one's process is killed (byj-2l3b). | `permission-test/a-classifier-that-fails-puts-the-call-to-the-person-promptly` |
| In `:auto`, an answer the person kept for the session (always, deny always; terminal or ACP) decides before the classifier, which is not called; an allow once keeps nothing, and a request asked every time is never answered from memory (byj-w1xl). | `permission-test/the-persons-answer-for-the-session-comes-before-the-classifier`, `acp-test/a-request-asked-every-time-offers-no-always` |
| The classifier is also given the person's earlier requests in the session — the newest few questions, each cut short, never an answer or a compacted summary — and the processes the session's bash calls left running, as `tools/left-running` records them, another session's not among them (byj-3325). | `permission-test/the-classifier-sees-the-persons-earlier-requests-and-the-sessions-processes`, `agent-test/tool-calls` |
| The gates ship inert, at brainyard's priorities, and fail loudly rather than open. | `permission-test/the-gates-ship-inert` |
| A line is segmented as a shell would, and the program is read past `VAR=value`. | `permission-test/command-segmentation` |
| An allow-list holds every segment's program, refuses substitution and quoting it cannot parse, and a deny list needs no allow-list. | `permission-test/an-allow-list-refuses-what-it-cannot-read` |
| A separator inside single or double quotes is text, and an escaped one too. A real second command is still held to the list. Substitution is refused inside quotes too, and an unclosed quote is refused. | `permission-test/a-separator-inside-quotes-is-text`, `permission-test/an-allow-list-refuses-what-it-cannot-read` |
| `$'…'` is read as `bash` reads it: an escaped `'` does not close it, and `$$` or `\$` before a `'` opens none. | `permission-test/an-ansi-c-quote-is-read-as-the-shell-reads-it` |
| A quote in a `#` comment or a heredoc's body hides no command after it, and a `${…}` or heredoc the gate cannot read as `bash` does is refused under an allow list. | `permission-test/a-comment-a-heredoc-or-an-expansion-hides-no-command` |
| The profile guard drops a heredoc's body only where `bash` reads one and it is text. | `permission-test/only-a-heredoc-bash-reads-is-dropped-by-the-profile-guard` |
| A path with `$'…'` or `$"…"` in it is held as the same path in plain quotes is. | `permission-test/a-dollar-quote-inside-a-path-is-read-as-a-plain-one` |
| The gate covers every tool declaring `:command-params`, `task$run` included, and a deny list ignores the mode. | `permission-test/the-command-gate-covers-every-tool-that-names-a-command` |
| A path a command names is checked against `:allowed-dirs`; one that does not exist is not a violation. | `permission-test/a-command-may-not-name-a-path-it-could-not-open` |
| Another project's folder in the home — its sessions, log and records — is refused to a path tool and a command, its own is not, nor a worktree's own tree in its main checkout's folder, nor the registry's records; a folder holding them all is listable but not readable; a project above the registry opens nothing by its own tree; and `:project-homes-shared?` opens them. | `permission-test/another-projects-sessions-are-closed-to-this-ones-tools` |
| Any project's `.env`, `.secrets.env` and `sessions.env/` in the home are refused to a path tool, and to a command that names one by its path, in every mode, `:project-homes-shared?` on or off, there yet or not, through a link too; a folder holding one is listed, never searched. | `permission-test/every-projects-environment-files-are-read-by-no-tool` |
| A command naming a `:denied-paths` entry, or a directory holding one that is there, is refused in every mode, saying which word reached it; a word of slashes alone (`a // b`) names no path. | `permission-test/a-login-or-a-key-is-read-by-no-tool` |
| A segment that only lists names (`ls`, `find` without `-exec`, `stat`, `du`, …), in a line with nothing that could open what it lists, and `list-dir`, may name a directory holding an entry, never the entry or what is under it; a quoted bare `~` and bash's `=~` name no home | `permission-test/listing-a-directory-that-holds-a-login-opens-nothing-of-it` |
| A directory is held only while an entry is there in it, a file or a directory with something in it; the entry itself is refused to a path tool before it is. | `permission-test/a-folder-is-held-only-while-what-it-would-hold-is-there` |
| `echo` may name such a directory too, in a line of plain words only, so that nothing takes what it prints: no pipe, no redirection into a file, no substitution. | `permission-test/echo-may-name-a-folder-that-holds-a-login` |
| `$HOME` and `${HOME}` name the home to the command gate as `~` does: with a path under it, quoted or not, and alone except in single quotes; `$HOMEBREW_PREFIX` and `\$HOME` name nothing. | `permission-test/the-command-gate-reads-the-home-variable-as-it-reads-a-tilde` |
| A bd-only agent's shell — this repository's bead-keeper, `.brainyard/agents/beads` — runs `bd` and nothing else. | `agents-test/the-bead-keeper-runs-bd-and-nothing-else` |
| Deny refuses under every mode, cannot be exempted by an allow glob, and can key on an effect — including a user tool's inherited effects. | `permission-test/deny-gate` |
| Only a pattern or effect match asks; an allow glob exempts; the modes behave; headless, a denial and a throwing prompt all refuse; deny decides before permission. | `permission-test/permission-gate` |
| An ask about a path a command names says the whole command, which is what a yes runs. | `permission-test/an-ask-about-a-path-says-the-command-it-would-run` |
| The ask's question says what runs, its arguments in full, which rule asked (`:why`) and what each answer does, in `prompts/permission.edn`'s words, with the menu still its last line. | `permission-test/the-ask-says-what-runs-why-and-what-each-answer-does` |
| An answer of `:permission/expired` is a refusal whose reason says no one answered in N s, in every mode and for an `:every-time?` request, remembers nothing, and is `:permission/decided` with `:expired true`; `0` never expires. | `permission-test/an-unanswered-ask-is-a-refusal-that-says-so` |
| The terminal prompt shows the args and effects, remembers `a`/`d` for the session, and denies on end of input. | `permission-test/the-ask-channel` |
| A request asked every time is asked every time — yes or no, nothing remembered — at the terminal, in the TUI and over ACP. | `permission-test/a-request-asked-every-time-is-never-answered-from-before`, `tui-test/a-gate-offers-only-the-answers-its-menu-names`, `acp-test/a-request-asked-every-time-offers-no-always` |
| **`r` persists the grant, appending, and says what it wrote**; a failed write still allows the call the person permitted. | `permission-test/remember-writes-the-grant-and-says-where`, `permission-test/a-grant-that-cannot-be-written-still-allows-the-call`, `permission-test/what-a-remember-answer-would-write` |
| **A permission key is written by the prompt and by nothing else** — only `#{:tool-allow-tools :allowed-dirs :permission-mode}`, and no command may ask as a person. | `configbox-test/a-person-at-the-prompt-may-grant-what-the-agent-may-not`, `configbox-test/no-command-can-ask-as-a-person` |
| A refused call is a tool result, not the end of the turn. | `permission-test/a-refused-call-does-not-end-the-turn` |
| Paths under the allow-list pass; one outside is refused naming the directories, `..` resolves first, a sibling directory is not inside one, every path is under `/`, `:allowed-dirs` extends, the modes route, and a user tool's own calls are gated. | `permission-test/path-gate` |
| A symlink inside the project pointing outside it is refused — matching is canonical, so a link is not a way through. | verified by hand from a directory outside the defaults, since anything under `/tmp` is allowed there and hides the question; not a test |
| The seatbelt profile is brainyard's, its write roots are ordered, deduped and escaped, and network can be denied. | `permission-test/sandbox-profile` |
| The argv is `sandbox-exec -p <profile>`, or `-f` with brainyard's `-D` parameters. | `permission-test/sandbox-argv` |
| `--sandbox-allow-write` expands `~`, resolves relatives and dedupes. | `permission-test/sandbox-allow-writes` |
| A write to a project's loop — `.brainyard/loops/<name>.edn`, its `history.edn`, the directory, and anything under `ext/` (RFC-072) — is refused for every tool in every mode, `loop$patch` included; a shell line naming one is refused as a tripwire; Claude Code's and Codex's through byj's hook alike (RFC-071) | `permission-test/a-projects-loop-is-written-by-no-tool`, `tool-hook-test/another-agent-writes-no-project-loop` |
| A write to a project's profile, `.brainyard/profile.edn`, is refused for every tool in every mode, and a shell line that can write it is asked of the person every time (a line that only names or reads it is not); Claude Code's and Codex's through byj's hook alike (RFC-073) | `permission-test/a-projects-profile-is-written-by-no-tool`, `tool-hook-test/another-agent-writes-no-project-profile` |
| A write to a project's own words, `.brainyard/words/` and anything under it, is refused for every tool in every mode; a shell line that may change them is refused, one that only reads them is not (byj-8wu) | `permission-test/a-projects-own-words-are-written-by-no-tool` |
| A write to what scores a candidate or argues for one — `loops/{tasks,evals,proposals}`, `programs` and `improve` of the project's `.brainyard/` and of its folder of the home, `.brainyard/predictors/user`, and the person's `~/.brainyard/programs` and `~/.brainyard/predictors/user` — is refused for every tool in every mode, a set's cases aside; a shell line that may change one is refused, one that only reads it is not; an agent's own predictors are not held (byj-60wn.1) | `permission-test/what-scores-a-candidate-is-written-by-no-tool` |
| A write of a task set's cases, `.brainyard/loops/tasks/<set>.cases.edn` — a file tool's, or a shell line naming only cases — is asked of the person every time in every mode and refused headless and under `:deny-by-default`; reading them is not held (byj-60wn.1) | `permission-test/a-task-sets-cases-are-written-on-the-persons-yes` |
| A shell line removing or moving `.brainyard`, `.brainyard/loops`, `.brainyard/words` or all in one, while it holds a loop, the profile, the project's words or what scores a candidate, is refused in every mode | `permission-test/the-directory-holding-a-loop-or-the-profile-is-not-taken-away-whole`, `permission-test/a-projects-own-words-are-written-by-no-tool`, `permission-test/what-scores-a-candidate-is-written-by-no-tool` |
| What a project's profile governs (RFC-073 `:gates`) is held as its axis says: `:never` refused unasked, `:ask` asked of the person in every mode — in `:auto` and `:auto-approve` but where the person's own request asked for this very action, as the classifier judges (byj-jnnb, byj-69hc) — refused headless and in `:deny-by-default`, `:act` left to the rest of the gate; through byj's hook Claude Code asks and Codex is refused; an `:ask` is about the whole line, and a yes to it is not asked again by `:bash-ask-commands` or the classifier | `permission-test/the-gate-follows-the-projects-profile`, `tool-hook-test/another-agent-is-held-to-the-projects-profile`, `permission-test/a-yes-the-profile-asked-for-is-not-asked-again`, `permission-test/a-held-call-the-person-asked-for-runs-unasked-in-auto` |
| A line a project's profile lets the agent run on its own — only `:act` axes' commands and their `:with` companions, no redirection but `2>&1` — is not put to the `:auto` classifier; the rest of the gate holds it | `permission-test/a-line-the-profile-lets-run-is-not-classified` |
| A call made inside an accepted attachment (`:attached-to` on its ctx, RFC-072) is not put to the `:auto` classifier's every-command catch-all; the rest of the gate holds it | `permission-test/an-attachments-call-is-not-classified` |
| `/allow-path DIR` adds DIR for the session only, once, never to `config.edn`, and is refused over the session channel; every gate — the command gate's paths too — reads the session's directories beside `:allowed-dirs`. | `session-test/allow-path-is-the-persons-and-the-sessions`, `permission-test/a-directory-allowed-for-the-session-is-reached` |

## Known gaps

- As the auto-mode classifier, gpt-5.6-terra allowed one call of nine that
  needed the person's yes, measured once; how often it does is not known
  (`byj-9qtb`). It was measured through the codex CLI, not OpenAI's API.
- No tool-result cache gate (brainyard's 90): it belongs with brainyard's
  cross-turn tool-result cache, `:tool-cache-ttl` and its eligible tools, which
  is not ported either (`byj-dwx`).
- The sandbox is macOS-only, as brainyard's is: on Linux `--sandbox` says so
  and runs unsandboxed. A Linux sandbox (bubblewrap or landlock) has not been
  attempted (`byj-kkc`).
