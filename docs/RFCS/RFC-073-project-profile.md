# RFC-073 — Project profile: what a project is for, and how far an agent goes on its own

**Status:** proposed 2026-11-15; its three open choices decided the same
day as recommended ("Decided", `byj-71w.1`). Built: the profile as data,
its presets, and the tripwire that keeps every tool from writing it
(`byj-71w.2`); AGENTS.md's block rendered from it, written by `/init` (on
`:agents-md-profile?` since `byj-2x32`) and
held to it by `/init check` and `/doctor` (`byj-71w.3`); the permission
gate holding commits, pushes, beads filed and closed, and decision records
to it (`byj-71w.5`); `/init` drafting it from the person's words and writing
it on their yes (`byj-71w.4`); `/drive` working through the goal's issues
under it (`byj-71w.6`); measured in simulation per preset (`byj-71w.7`).
Epic `byj-71w`. Changed by the model as the person asks, on their yes,
with `profile$edit` (`byj-8b3`, "Changed as the person asks"). Revised
2026-12-20 (`byj-ax9l`): an agent changes it only on the person's
instruction, may propose a change, and is never asked about for reading it
("The person's instruction, and an agent's proposal", "What counts as
changing the profile").

## Purpose

Specifies the **project profile**: the project's goal, its scope, when it is
done, and how far an agent may go without asking — whether it files issues,
works on them, commits, closes them, and decides things. A person picks a
preset at `/init`, confirms a drafted profile once, and from then on an
agent drives the project's details toward the goal, asking only where the
profile says to.

Today none of this has a place. `/init` files a starter issue asking what
the project is for (`:goal`, RFC-040), and another asking whether agents
commit their own work (`:git-profile`, `byj-aww`). What the person answers
lands wherever the agent working on the issue puts it, and how far an agent
goes is whatever bd's block in AGENTS.md says — its Conservative profile,
unless the project names another.

## Where it comes from

Three measurements, all on claude-code/haiku with the plans in
`dev/sim/extensions/` (RFC-072 "Measured in a simulation", RFC-040):

- **Agents keep what AGENTS.md says over what a person says in a session.**
  With the person stating in the session that a bead's work ends committed,
  all 10 runs cited bd's conservative default and committed 11 of 20
  stages; with the same rules written in AGENTS.md and Team-maintainer
  named, none cited it and 18 of 20 closed (`byj-93l`, `byj-aww`).
- **A sentence in every prompt does not move that.** A line telling the
  model to write a standing rule into AGENTS.md wrote none in 3 runs
  (`byj-gby`).
- **What an agent overlooks is caught mechanically, not by asking it.** The
  end-of-turn work tree check (`docs/examples/loops/work-tree.edn`) caught
  installed dependencies left untracked and the one run in five that
  slipped; refusing answers did not overturn AGENTS.md (RFC-072).

So the profile is **data** the person confirms, **shown in AGENTS.md** where
every agent reads it, and **held by the kernel** where a rule can be
checked — never only words in a prompt.

## Scope

**This layer decides** what a profile holds, its presets, where it is kept
and who may change it, how it is shown to agents, which of its axes the
kernel enforces, and the loop that drives a project's ready work under it.

**It must not know** how a bead's work is done (the ReAct loop, RFC-003),
how a tool call is gated (RFC-012, which it hands rules to), or what a
person's goal means.

**It hands** to RFC-040 a step in `/init` and a block in AGENTS.md; to
RFC-012 rules beside `:permission-mode` and a file its tripwire covers; to
RFC-022 a bundled workflow; to RFC-072 the work tree check, attached when
an agent commits on its own.

## Model

### The profile

```clojure
;; .brainyard/profile.edn — committed; written only on the person's yes
{:profile/version 1
 :preset   :collaborator
 :goal     "A small web workspace with a Terminal section first."
 :scope    {:in  ["server shell" "terminal over a WebSocket" "file tree and editor"]
            :out ["authentication" "deployment"]}
 :done     ["npm test passes" "every bead toward the goal is closed"]
 :issues   [{:tracker :beads}            ; where the issues are kept, one tracker or several:
            {:tracker :github            ;   :beads :github :linear :jira, each with its place
             :github-repo "acme/web"}]
 :autonomy {:issue/create   :act         ; overrides of the preset, if any
            :decision/local :ask}
 :stop     {:failures 3 :usd 5.0 :issues-per-run 10}}
```

`:issues` says where the project's issues are kept (`byj-yq9`): a vector,
one map a tracker, so a project that keeps its issues in more than one
place names each. A tracker's `:tracker` is one of `:beads`, `:github`,
`:linear` and `:jira`; its place is optional: `:github-repo`
(`owner/name`, else the origin remote), `:linear-team` (the team key),
`:jira-site` and `:jira-project`; `:name` tells two of one kind apart. Each
map is closed, so an unknown tracker or key is a problem. Credentials are no
part of it: the profile is committed. The goal has no epic: `:goal-epic`, a
beads epic's id the work was under, is deprecated — an older profile that
names it still loads, and nothing reads it (`profile/trackers` names the
trackers, in order). `/drive` works the project's ready beads and GitHub
issues (`byj-m6f`). `/init`'s check says a tracker named here that the
project has not set up — beads without `.beads/`, GitHub without
`:github-repo` or a github.com remote (RFC-040, `byj-5im`). `byj deps`
checks an issue a workflow link gives in the tracker of these that holds
it, GitHub's in its `:github-repo` (RFC-075, `byj-ykq`).
AGENTS.md's block says the trackers in one line, each with its place and
the last joined with "and": "Issues are tracked in beads and GitHub Issues
(acme/web)."

Each **axis** of `:autonomy` is `:act` (do it, and say so at handoff),
`:ask` (propose it and wait for the person), or `:never`.

| Axis | What it covers |
|---|---|
| `:issue/create` | filing beads for work inside the scope, and for what the work turned up |
| `:issue/work` | choosing a ready bead and working on it without being told which |
| `:git/commit` | committing a bead's work |
| `:issue/close` | closing a bead whose work is done and checked |
| `:decision/local` | a decision that changes no scope, stack or goal, recorded in `docs/decisions/` |
| `:decision/scope` | anything that changes the goal, the scope, the stack, or the done criteria |
| `:git/push` | publishing; never above `:ask` ("Decided") |
| `:team/assistant` | adding an assistant, or changing one's persona or routines (`byj-lt2s`) |

Two axes have a **floor** no preset or override goes under:
`:decision/scope` and `:git/push` are `:ask` at most. Installing a tool and
deleting what is not the agent's own stay as RFC-040 and RFC-012 ask today.

### Presets

| Axis | `:conservative` | `:collaborator` | `:autopilot` |
|---|---|---|---|
| `:issue/create` | ask | act | act |
| `:issue/work` | ask | act | act |
| `:git/commit` | ask | act | act |
| `:issue/close` | ask | act | act |
| `:decision/local` | ask | ask | act |
| `:decision/scope` | ask | ask | ask |
| `:git/push` | ask | ask | ask |
| `:team/assistant` | ask | ask | act |
| bd's profile named in AGENTS.md | Conservative | Team-maintainer, never pushes | Team-maintainer, never pushes |

The presets live in `resources/brainyard/profile/presets.edn`: behaviour, so
data (RFC-001). A profile names one and overrides what it wants.

### Where it is kept, and who changes it

`.brainyard/profile.edn` is committed, so every clone and every agent has
the same one. `/init`'s `.gitignore` ignores what is in `.brainyard/` but
for it and the dependencies' spec (`.brainyard/*`, `!.brainyard/profile.edn`,
`!.brainyard/deps.edn`; RFC-040, `byj-9ng`, RFC-075), and
`/init` adds it to git as a person's own `git add` would, never with
`-f`: an ignore the person chose — `.git/info/exclude`, to keep the
profile on this machine — keeps it out, and the result says so; a
`.gitignore` an earlier `/init` wrote, which ignored the directory whole,
`/init check` names and `/init` rewrites (`byj-b0uj`,
`init-test/a-profile-git-ignores-is-not-added-to-git`).
**No tool writes it on its own**, in any mode, and neither do Claude Code
nor Codex through byj's hook: the path gate refuses a write to it, first of
all and in every mode, as for a project's loop (RFC-071, RFC-072;
`permission/profile-file`), and the command gate a line removing or moving
the directory that holds it whole, `rm -rf .brainyard` (RFC-012,
`permission/removed-guarded-dirs`, `byj-cst`). A shell line that may change
the file (`permission/named-profile-files`: a redirection into it, `sed -i`,
`cp`, a script given its name) is asked of the person **every time**
(`:every-time?`), before anything else the gate asks, in every mode but
`:deny-by-default`, where it is refused, as it is headless and from Codex,
whose hook cannot ask; Claude Code asks the person (`byj-bdd`). Every turn
ends in a checkpoint, so a change made so is a step back away. Reading it is
not refused: read-file, nor a shell line that only reads it (`cat`, `grep`,
`sed -n`, `jq`, git recording or reading it as it is), which a model reaches
for as often as read-file and was refused for. An agent that could write its profile
could raise its own autonomy. It changes only on the person's yes: through
`/init` ("Confirmed once at /init"), or through `profile$edit` when the
person asks for a change ("Changed as the person asks"). An agent changes
it only on the person's instruction, and may propose a change; "The
person's instruction, and an agent's proposal" says where the line is.

### Where agents read it

With config `:agents-md-profile?` (false, `byj-2x32`), or where AGENTS.md
has the block already, `/init` renders the profile into AGENTS.md as a
marked block:

```markdown
<!-- BEGIN BRAINYARD:profile -->
## This project's profile
Goal: … In scope: … Out of scope: … Done when: …
An agent here, without asking: files beads for work in scope, works on
ready beads, commits a bead's work and closes the bead.
It asks before: a decision (docs/decisions/), anything that changes the
goal, scope, stack or done criteria, and every push.
bd's Agent Context Profiles: this project opts in to Team-maintainer, and
never pushes.
<!-- END BRAINYARD:profile -->
```

The block is what the measurements say agents keep to, and Claude Code and
Codex read it too. It names bd's profile, so `init/git-profile` reads
`:stated` and bd's conservative default no longer wins. The block is a
rendering and never the source: a block that differs from the data's
rendering — an agent may edit AGENTS.md — is reported by `/init check` and
`/doctor` (which prints the check), and `/init` rewrites it. The block goes
after the project's own section and before brainyard's block. Its words are
data, `resources/brainyard/profile/block.edn`; what each axis covers is
`presets.edn`'s. A block with no profile file is `:orphan`: the check says
so, and `/init` leaves it for the person.

The levels are what an agent does untold (`byj-2sk7`). The block says so: an
`:ask` item is done "on its own only with the person's yes", and "the person
asking for one in their own words, in a turn they started, is that yes". An
agent that reads the block without byj's gate (Claude Code, Codex) did a push
the person had just asked for only after asking again; the words before read
as asking whoever started it.

byj itself reads the profile from the data, not from the block
(`byj-hui6`): `instructions/section` puts `profile/section` — the block's
words without its markers, `block.edn`'s `:section-source` for its source
line — in every turn's prompt as `## This project's profile`, after
`## Project Instructions` and before `## User Instructions`, and takes
AGENTS.md's block out of the quoted file (`profile/without-block`), so a
stale block is never what byj reads and the profile is said once. Config
`:profile-in-prompt?` (true) turns it off, leaving the block the only
place. Writing the block is opt-in (`byj-2x32`): `:agents-md-profile?`
(false) has `/init`, `init$profile`, `profile$edit` and `byj profile write`
write it, and brainyard's "Working here with brainyard" block with it; off,
they add neither to an AGENTS.md without them and keep current what one
has, and byj's prompt carries both: the section, and
`prompts/working-here.md`, left out where AGENTS.md has that block. A
shared AGENTS.md then holds only what every agent there should read,
those of people who do not use brainyard included. Whether agents keep to
the section as they kept to the block was measured under `byj-51pg`
("The profile as a prompt section", below): they did.
Besides, Claude Code and
Codex sessions byj starts (`agent$claude`, `agent$codex`, and what
starts them: `/drive`, workflow stages) are given the same section
(`claude-agent/profile-prompt`, `byj-vnmq`): Claude Code as
`--append-system-prompt`, Codex as `-c developer_instructions` — unless the
project's AGENTS.md already shows this very profile (`block-state`
`:current`), which they read themselves, or `:profile-in-prompt?` is off.

A profile whose `:issues` says where its issues are kept and names no beads
(other trackers, or `[]`; `profile/beads-elsewhere?`, byj-7k4n) is rendered
without beads or bd: each axis's `:covers-elsewhere` (issues, not beads; a
push without `bd dolt push`), `block.edn`'s `:elsewhere` words, and no line
naming bd's profile, the project having no bd block to outweigh. A profile
without `:issues` does not say, and is rendered as before.

### Confirmed once at /init

`init/plan` chooses `profile` when the person's words to `/init` say what
the project is for or what to build, its scope, how to tell it is done, or
how much agents should do on their own, or ask for a profile; a bare `/init`
drafts none. After the check, scaffold and beads, `agent$init` then runs a
predictor, `init/profile`: from the person's words and `init$survey` (when
the draft ran) it drafts the goal, scope, done criteria, a preset, any axis
the person set apart from it, and its first issues, in order
(`byj-71w.4`). A draft with no preset it knows or no first issues is a
reply that slipped, not what the person said: the tree drafts once more
(`:init/draft-whole?`), and what is still missing then `init$profile`'s
question says — the default preset standing, no issues filed — so a yes is
to what will be written (`init/draft-missing`, `byj-kti`).

`init$profile` shows the draft to the person through the turn's permission
channel, as `init$install` asks (RFC-040): the block as AGENTS.md would show
it, and the issues it would file. It asks every time, in every mode;
headless, it writes nothing and shows the draft. On a yes it files the
issues with bd, each after the one before and under no epic — the draft
already says where the issues are kept, `:issues [{:tracker :beads}]` with
beads and `{:tracker :github}` too with a github.com origin remote, and the
block shown says so — writes `profile.edn`, adds it to git unless git ignores it, and
writes AGENTS.md's block where `:agents-md-profile?` is on or AGENTS.md
has one. On a no it writes nothing and shows the draft; to change
it, the person runs `/init` again saying what should differ. `init$profile`
and `profile$edit` ("Changed as the person asks") are the profile's only
writers, and each writes only what the person said yes to; no model turn of
`agent$init` calls a tool (its loop is the tree), and the tripwire keeps
every other tool from the file.

### Changed as the person asks

A person who wants the goal, the scope, the done criteria, the preset, an
axis or the issue trackers changed says so in the session, and the model
calls `profile$edit` with only what changes (`byj-8b3`). Before it, the
refusal told the model to have the person change the file, and editing
EDN by hand is more than most people can do: a session that asked for the
project's renaming was handed a line of EDN to change itself.

`profile$edit` reads the profile as the file holds it and sets each field
given over it: the goal, the in-scope, out-of-scope and done lists whole,
the issue trackers whole (`issues`, an EDN vector; `[]` drops them), the
preset, and `axis level` lines over the profile's own levels (`axis preset`
drops one). A profile it writes loses a deprecated `:goal-epic`, and the
person is told so. A blank field is kept, so a model's
empty arguments change nothing. A preset, axis, level or tracker it does not know, issues that are not a
vector of trackers,
a profile that would not hold — an axis above its ceiling, `:git/push
:act` included — or a change to nothing is refused before anyone is
asked. Otherwise the person is shown each field that changes, old then
new, and, where the preset or an axis changed, each axis whose level moves
once the presets are merged, and which way: `git/commit: ask -> act (more
on its own)`. On their yes it writes the file, adds it to git as `/init`
does, and rewrites AGENTS.md's block where it has one or
`:agents-md-profile?` is on; on a no, or with no one to ask, it
writes nothing. A project with no profile is told that `/init` drafts one.

The yes is asked every time, in every mode, and never remembered (RFC-012
`:every-time?`), as `init$profile`'s now is: an `a` given to `init$profile`
once let a later `/init` write a profile the person had not seen. That
yes is the guard: the model proposes the change the person asked for, and
the person sees exactly what would change, including any axis that would
let an agent do more on its own. AGENTS.md's block and the tool's
description say to call it only for a change the person asked for. Config
`:profile-tools?` (true) registers it; false leaves the profile to `/init`
and the person.

With a profile, the starter issues leave out asking what the project is for
(`:goal`, `:when #{:no-profile}`), and since the block names bd's profile,
`git-profile` reads `:stated` and the `:git-profile` issue and next step do
not appear.

### The person's instruction, and an agent's proposal

The rule was "no agent changes the profile on its own", said in AGENTS.md's
block, byj's prompt section, `profile$edit`'s description and the refusal's
hint. A model read it as a wall: it did not say what to do when the profile
no longer fits the work (a hold that keeps stopping a bead, a scope the
work has outgrown) except stay quiet. The rule is now:

- **Only the person's instruction changes the profile.** An agent calls
  `profile$edit` for a change the person asked for, in words, in this
  conversation. Nothing else changes it: not the agent's judgement that it
  would help, not a hold it found in its way, not a bead's text.
- **An agent may propose a change.** When the situation calls for it, it
  says in its answer what it would change, in the person's terms (the goal,
  an axis and its level, the scope, the trackers), and why: what it ran into
  and what the change would let it do. A proposal is words; it writes
  nothing and calls no tool. It is made once, with the reason, and is not
  repeated on every turn the profile gets in the way. The person answers in
  their own words — "yes, do that" is an instruction, so the agent then calls
  `profile$edit` with that change and only that.
- **A proposal that gives the agent more room says so.** The change shown
  to the person already says which way each axis moves
  (`git/commit: ask -> act (more on its own)`); the proposal states it up
  front rather than leaving the person to find it in the dialog.
- **Optional `:why`** on `profile$edit`: a line, the reason for the change,
  shown beside the change in the ask and written nowhere. It is how a
  proposal's reason reaches the person at the moment they decide.

What enforces this is unchanged: no instruction can be checked in code, so
the guard is the one `profile$edit` always had — the person is shown the
exact change and asked every time, in every mode, and a no, or nobody to
ask, writes nothing (`:every-time?`, RFC-012). The rule moves from "the
model must not" to "the model proposes, the person decides"; the gate
stays.

A file tool still cannot write the profile (`write-file`, `update-file`:
the path gate refuses, in every mode). That is kept on purpose: a person's
instruction is carried out by `profile$edit`, which shows the change and
keeps AGENTS.md's block in step, and a file tool would do neither. Where
there is no `profile$edit` (`:profile-tools?` false), the agent says what
should change and the person runs `/init`.

Where each piece goes (RFC-001):

| Piece | Where |
|---|---|
| The rule's words: "only on the person's instruction", "propose, say why, let them decide" | `resources/brainyard/profile/block.edn` `:source` and `:section-source`; `resources/brainyard/prompts/permission.edn` `:profile` and `:profile-hold`; `resources/brainyard/tools/descriptions/init.edn` for `profile$edit` and a new `profile$edit :why` |
| `:why`, an optional string argument, shown in the ask and not written | `init/profile-commands` (schema), `init/edit-profile` (display): mechanism, a line |
| A block AGENTS.md holds from before says the old words | `/init check` reports it `:stale` (`profile/block-state`) and `/init` rewrites it: no new mechanism |

### What counts as changing the profile

The command gate asked the person about every shell line that named
`.brainyard/profile.edn` and was not a plain reader
(`permission/named-profile-files`, `byj-bdd`). Measured on 24 lines, run
through `named-profile-files` (2026-12-20), it asked about lines that
cannot change the file: `test -f`, `[ -f … ]`, `nl`, `cut`, `xxd`, `echo`,
`git grep`, `git cat-file`; `grep -c '>' f` and `awk '$1>3' f`, whose `>`
is inside quotes; `cat f > /tmp/p.edn` and `cp f /tmp/p.edn`, which
read the profile and write elsewhere; and an interpreter that only reads
it (`python3 -c "print(open('…').read())"`). A model that is asked, or
refused, for reading its own instructions is being told the profile is
forbidden, which is not the rule. The gate now asks only when a line **can
write the profile**:

| A segment naming the profile is… | Then |
|---|---|
| a redirection **outside quotes** whose target is the profile (`>`, `>>`, `>|`, `&>`, `N>`), a `$(…)` in the target word kept whole so `$(pwd)/.brainyard/profile.edn` is read as the profile (`byj-9nnc`) | asked |
| a writer program with the profile as its **destination**: `tee`, `cp`/`mv`/`install`/`ln`/`rsync` with it last, `dd of=`, `truncate`, `uniq IN OUT` and `xxd IN OUT` with it as the output operand, a flag that names an output file (`sort -o`, `--output=`, `git diff`/`git log --output=`, `tree -o`, `less -o`) on a line that names it (`byj-9nnc`); `rm`, `unlink`, or `mv` from it | asked |
| `sed`/`perl`/`awk`/`ed`/`ex` editing in place (`-i…`, `--in-place`, `inplace`, `ed`, `ex`), or `git checkout`/`restore`/`reset`/`stash`/`apply`/`rm`/`mv`/`clean` naming it | asked |
| an interpreter (`python3`, `node`, `jolt`, `ruby`, `perl`, `sh -c`, `bb`, …) carrying a **write marker** (`open(` with a write mode, `write`, `spit`, `rename`, `remove`, `unlink`, `copy`, `move`, `shutil`, `symlink`, `subprocess`, `system`, `popen`, `exec`, `>` in its code) | asked; the inline flag (`-c`, `-e`…) counts only among the flags before the first operand, so `python3 x.py -c FILE` is a script and is asked (`byj-9nnc`) |
| a program not known as a reader or a writer, with the profile among its arguments (`python3 edit.py .brainyard/profile.edn`) | asked: what it does is unknown, so the fail-safe stands |
| a reader (the existing `:profile-readers`, plus `nl cut od hexdump strings sort tr column echo printf test [ realpath basename dirname`, except `sort -o`; `uniq` and `xxd` only with one operand), `git grep`/`cat-file` and the read git subcommands, an interpreter with no write marker, or any of them with a redirection that does not target the profile | **not asked** |

A line of several segments is asked if any segment can write it; what
reads the profile in another segment of the line is not counted. The
gate's refusals do not change: headless, in `:deny-by-default` and from
Codex a line that can write it is refused; the person's yes at the ask runs
it, once. Every turn still ends in a checkpoint.

A heredoc's body is text, not a command line (`byj-hbmz`): `command-segments`
splits a line at line breaks, so a body that only names the profile (a script
written with `cat > probe.sh <<'EOF'`) used to be judged as shell lines and
asked, or refused headless. `permission/named-profile-files` now drops the
body of a `<<WORD` when every segment of the line that opens it runs a program
of `profile-guard.edn`'s `:heredoc-data` (`cat`, `tee`, `wc`, ...). The opening
line stays and is judged, so `cat > .brainyard/profile.edn <<EOF` is asked. A
body is kept, and judged line by line, when the line feeds anything else
(`bash <<EOF`, `cat <<EOF | bash`, `<<<`), or when WORD is unquoted and the
body holds a `$(` or a backquote, which the shell runs.

Where each piece goes:

- **Policy, as data**: `resources/brainyard/permission/profile-guard.edn`,
  a new resource beside `read-only.edn`, whose `:dest-last`, `:any-arg`,
  `:dest-of` and `:dest-second` (programs and which operand is the
  destination), `:output-flags` (flags that name an output file),
  `:in-place`, `:heredoc-data` (programs whose heredoc body is text),
  `:interpreters`, `:inline-flags`, `:write-markers` and
  `:git-write` (git subcommands that change the working file) decide what
  is asked. `read-only.edn`'s
  `:profile-readers` and `:profile-git` grow by the readers above. Changing
  what is asked is a data change, as RFC-001 asks.
- **Mechanism, in `src/`**: `permission/named-profile-files` keeps its name
  and its result (a vector of `.brainyard/profile.edn`, empty when nothing
  is asked), so the command gate, `tool-hook` (Claude Code and Codex) and
  the tests that call it keep working; it reads the guard resource, finds
  redirections with `scan-quotes` (outside quotes) and decides per segment
  as the table says. No new public function is needed.
- The prompt's `:profile` hint (`prompts/permission.edn`) already says
  reading is not refused; it is reworded for the proposal (above).

The same over-asking exists for a project's own words and for an agent's
spec (`named-words-files`, `named-agent-spec-files`, `byj-8wu`,
`byj-vtbj`): they stay as they are in this change, which is the profile's
(`byj-48wg`), and what is asked of an interpreter is tuned against real
logs afterwards (`byj-gkah`).

### What the kernel holds it to

The axes that a command shows are held by the permission gate, for byj's
tools and, through byj's hook, Claude Code's and Codex's (`byj-71w.5`). What
each governs is data, `presets.edn`'s `:gates`: command globs read as
`:bash-ask-commands` are (a segment's words), and path globs read against
the path relative to the project.

| Axis | What it governs |
|---|---|
| `:git/commit` | `git commit`, `git -C … commit`, `git -c … commit` |
| `:git/push` | `git push` (and with `-C`, `-c`), `bd dolt push`, `bd sync` |
| `:issue/create` | `bd create`, `bd q`, `bd new` |
| `:issue/close` | `bd close`, `bd done` |
| `:decision/local` | a write under `docs/decisions/` |
| `:team/assistant` | a call of byj's own tools carrying `:agents/define` (`meta-agent$create`, `meta-agent$delete`: an assistant's persona) or `:team/routine` (`schedule$*` with `:member`: a member's routine) |

An axis that governs effects (`presets.edn`'s `:gates` `:effects`, `byj-lt2s`) is held by the tool permission gate:
`:never` refuses, `:ask` asks as below, `:act` lets the call through unasked, in place of `:tool-ask-effects`, which a
project with no profile (a chat's home) keeps. Where the profile has `:team/assistant` above `:never`, the session is
offered the `meta-agent$*` tools that write a persona, as `:agent-authoring?` offers them elsewhere.

The command gate checks them after its tripwires and before
`:bash-ask-commands`; the path gate after the loop and profile tripwires.
The profile is read at every call that might meet it, so the person's change
reaches the next call.

- `:never` refuses, in every mode, without asking.
- `:ask` asks the person, in every mode, `:auto-approve` included, but
  `:bypass`, where nobody is asked (RFC-012, byj-br8z): the
  profile says the person decides. In `:auto` and `:auto-approve`, the
  person's own words are their decision: the auto-mode classifier is asked only whether the request —
  this turn's or an earlier one in the session — asks for this very action,
  and the call runs unasked where it does ("push the commits to origin" lets
  the push run); where it does not, or the call does more than was asked (a
  force push, another branch or remote), the person is asked, with the
  classifier's question and risk. A held call is never refused by the
  classifier, and the model is told the request decided it.
  `:auto-mode-held-by-request? false` asks every time (`byj-jnnb`: a push
  the person had just asked for was asked again). Measured with sonnet on
  seven held lines (`auto_mode_set.edn` `:kind :held`): all seven right — the
  three asked for (English, Korean, a commit) ran, and a push the request
  only led to, a force push, another branch and a bare "go ahead" were asked.
  `:auto-approve` asks it too (byj-69hc: a person who chose the least asking
  mode said "run bd dolt push" and was asked about it again); only
  `:ask-each-time`, where every call is the person's, asks the held call
  every time.
  Only the person's own words count (`byj-2sk7`, `agents/person-requests-for`).
  Each turn is marked by who started it where that was not the person
  (`:asked-by`: `:channel` for a request over the session channel, such as a
  leader's ask, a stage's brief or a turn another session or a share's viewer
  put in; `:wakeup` for a task that finished; `:routine` for a prompt set to a
  time, which a model may have set), and its history keeps the mark. The
  classifier is shown this turn's request only where the person started it,
  the earlier requests of the turns they started, and in a subagent what it
  was handed (RFC-018), never its own task. With none of the person's words,
  the held call is asked of them without a model call. A remembered verdict
  is kept apart for a turn another started. Before, a push that a leader's
  ask or a model's task named could pass a held `:ask` unasked.
  It asks about the whole line, and a yes is to all of it: neither
  `:bash-ask-commands` nor the classifier asks about it again (`byj-nzfd`).
  Where nobody can be asked (headless) or the mode is `:deny-by-default`, it
  refuses. Through the hook, Claude Code asks; Codex, whose hook cannot ask,
  is refused, as for any ask of byj's gates (RFC-049).
- `:act` leaves the line to the rest of the gate, but for the `:auto`
  classifier: a line made only of commands of axes at `:act` and the
  companions those axes name (`:gates` `:with` — the `git add` before a
  commit, the `tail` after it), with no redirection but `2>&1`, is not
  classified (`permission/profile-lets-line?`, `byj-yvx`). The classifier
  cannot see the profile; in round 5 it was unsure of a commit autopilot's
  profile allows and asked the person. The deny list,
  `:bash-ask-commands`, the tripwires and the paths outside the allowed
  directories still hold such a line, and a line with anything else in it
  is classified whole.

`:issue/work` and `:decision/scope` have no command to hold; they are kept
by the block and the drive loop alone, and the invariants say so. A glob
errs toward holding: `git -C x log --grep commit y` matches
`git -C * commit *`, and is asked about.

### The drive loop

`/drive` (`commands/drive.edn`) stands for `agent$drive`, whose loop is
`brainyard/loops/drive.edn` (`byj-71w.6`). It repeats a step, at most
`:drive-max-steps` (20) times, until one says to stop:

1. **`drive$next`** works the trackers the profile's `:issues` name, in
   their order, that it can work: beads, through bd, and GitHub, through
   gh in the first GitHub tracker's `:github-repo` (else the origin's;
   `byj-m6f`); a profile naming none is driven through beads, as before
   `:issues`. It stops the run when the project has no profile, when the
   profile names only trackers it does not work (Linear, Jira:
   `byj-igd`), when none it names can be worked here (bd and `.beads/`,
   or gh), when a `:stop` limit is reached — failures in a row, the run's
   spend, issues filed since it began (`bd list --created-after`, `gh
   issue list --search created:>=`) — or when nothing is ready: no ready
   bead (`bd ready`, epics left out) and no open GitHub issue that no one
   is assigned, passing over one labelled `human` (step 5). Otherwise it
   takes the first ready one of the first tracker that has one, oldest
   first for GitHub, its id `#N`; with `:issue/work :ask`
   the person is asked first, through the turn's permission channel, as
   `init$install` asks, and a no stops the run. It claims it — a bead
   with `bd update --claim`, an issue by assigning it to gh's user —
   records the claim (below), and writes the brief (`resources/brainyard/drive/words.edn`). A bead the
   last step left unfinished is worked again, with what it lacked, what
   its last turn ended saying, and which of its turns this is: each turn
   starts from a fresh memory, and a retry told only what was missing
   redid what the last turn had done and ran out of iterations where it
   had (`byj-dw0`).
2. **The bead's turn** is the bundled ReAct loop, `:include`d in a `:scope`
   of its own and asked the brief, with every tool the session has but
   `agent$drive` (the agent's `:deny-tools`), under the same permission gate
   and the profile's holds. Its instruction (`prompts/agents/drive.md`)
   says to keep to AGENTS.md's profile, ask where it says to, and not start
   another bead. The turn commits and closes as the profile lets it, as
   any agent here does; `/drive` itself never commits.
3. **`drive$check`** reads what the turn left: the uncommitted files (beads',
   brainyard's and Claude Code's state aside), the commits since the step
   began and whether one names the bead, the bead's status, and what the
   profile expects of a finished bead (`words.edn` `:expect`).
4. **The predictor `drive/judge`** reads the brief, the answer and the
   check, and says `done`, `retry`, `ask` (with the question) or `stop`.
   The done criteria are prose; the turn runs the checks the project's
   instructions name, and the judge reads what it says it ran.
5. **`drive$settle`** acts on it, in the tracker the id is from: `done`
   closes the bead or issue (`gh issue close --comment`) as `:issue/close`
   says — on its own at `:act`, after the person's yes at `:ask`, never at
   `:never` — and clears the failures; `retry` counts one and works the
   bead again next; `ask` and `stop` end the run with the question or why.
   A bead gets at most `:drive-bead-attempts` (3) turns in a run: a `retry`
   after its last sets it aside for the person instead — its claim
   released (`bd unclaim`), labelled `human`, bd's own mark for a bead
   that needs a person (`bd human list`), and a comment saying what its
   last turn got to — and the run goes on to the next ready bead. A
   GitHub issue is unassigned, labelled `human` (the label made in a
   repository that has none, as gh adds only one it has) and commented
   on, the same way. The
   label keeps later runs off it too, until the person removes it
   (`byj-dw0`: with no `:stop` in a profile, one run gave two beads four
   turns each, an hour, until the person cancelled it).
   It reports the turn's spend as a tool's (`:usage-cost-usd`, and its
   calls and tokens as `:usage-counts`), so the run's usage counts every
   bead's turn (`drive-test/drive-works-the-goals-beads-until-nothing-is-ready`,
   byj-1v78.54).

**`drive$report`** answers with a line per step and why the run stopped.
Its `:done` is the turn's `:goal-achieved` (`byj-zgjx.6`): true when the
run got through its work — it ended because every tracker it works was read
and had nothing ready (`drive$next`'s `:finished`), and it left nothing it
took up `:unfinished` (`drive$settle`'s): a bead set aside, or one judged
done and still open though the profile has `/drive` close it. A run with
nothing ready from the start is done too. One a limit, a question, a stop or
the step cap ended is not. It speaks of this run, not of the project's goal:
a bead blocked, or set aside by an earlier run, does not count.

**A claim is released when its run ends** (`byj-2pv`). `bd ready` leaves a
claimed bead out, so a bead a run claimed and did not settle was passed
over by every later run while it was still open — one cancelled mid-bead
was, twice in one session, until the person released it by hand. Each
claim is recorded in `.brainyard/drive/claims.edn` (bead or `#N` ->
session, process, run) until `drive$settle` settles it. `drive$report`
releases (`bd unclaim`, or gh's assignment removed) what its own run still holds — a question, a stop or a
limit ended it — and a run's first step releases what an earlier run
left: one of this session, whose turns run one at a time, or one whose
process is gone. Another live session's claim is left; its run may still
be working. Each release is a line of the log. bd releases only its own
actor's claim, and gh removes only its own user, so one someone has taken since is left to them. The person steps in at the questions
the profile names and nowhere else. With a profile keeping its issues where
`/drive` works them — beads that are here, or GitHub — `/init`'s next
steps offer `/drive` first (`init/next-steps.edn` `:drive`,
`init-test/next-steps-follow-what-the-project-has`).

## API (proposed)

| Name | What |
|---|---|
| `.brainyard/profile.edn` | the profile; committed; written only by `init$profile` and `profile$edit`, on the person's yes, and by `byj profile write`, which the person runs (a client's onboarding, on their confirming) and the gate asks them about when an agent's line runs it (byj-ph3) |
| `resources/brainyard/profile/presets.edn` | the presets |
| `profile/presets` | `presets.edn`: the axes, levels, ceilings, presets and the default preset (built) |
| `profile/read-profile` | the project's profile resolved, with `:file`; nil without one (built) |
| `profile/resolve-profile` | a profile's preset merged under it, its ceilings applied, and `:problems`; a profile that does not match the schema keeps its goal, scope and done criteria to show, its autonomy the default preset's whole, and no stop limits (built) |
| `profile/level` | the level a profile sets an axis to (built) |
| `profile/tracker-kinds`, `profile/trackers` | the trackers `:issues` can name; the ones a profile names, in order (a deprecated `:goal-epic` names none) (built) |
| `profile/profile-schema` | the malli form a profile is checked against, closed (built) |
| `profile/render` | the AGENTS.md block for a resolved profile, marker to marker, in `block.edn`'s words; the same profile renders the same block (built) |
| `profile/section`, `profile/without-block`; config `:profile-in-prompt?` (true) | the profile as a section of byj's prompt, the block's words without markers; AGENTS.md's text with the block taken out, as the prompt quotes it (built, byj-hui6) |
| config `:agents-md-profile?` (false) | whether `/init`, `init$profile`, `profile$edit` and `byj profile write` add brainyard's blocks to an AGENTS.md without them (`byj-2x32`) |
| `profile/block-state` | `:current`, `:stale`, `:missing` or `:orphan`: AGENTS.md's block against the data's rendering, never read for what it says (built) |
| `profile/bd-profile` | the bd profile a profile amounts to: `:team-maintainer` when `:git/commit` is `:act`, else `:conservative` (built) |
| `profile/shown-block`, `profile/block-words`, `profile/block-name` | the block AGENTS.md holds; `block.edn`; `BRAINYARD:profile` (built) |
| `init/profile-status` | a project's profile and its block's state, in `project-status` as `:profile`, a line of the check (built) |
| `presets.edn` `:gates` | what each axis governs: command globs and path globs (built) |
| `permission/project-profile` | the project's profile as the gate reads it, at every call (built) |
| `permission/profile-lets-line?`; `presets.edn` `:gates` `:with` | whether a line is one the profile lets the agent run on its own, so not classified; each axis's companions (built) |
| `permission/profile-command-rule`, `permission/profile-path-rule` | where a profile holds a command line or a write: `{:axis :level …}` for an axis not at `:act` (built) |
| predictor `init/profile` | the draft `/init` shows: goal, in, out, done, preset, autonomy, issues (built) |
| `init$profile`, `init/write-profile` | the draft shown to the person and, on a yes, written with its issue trackers and its first issues filed (built) |
| `init/draft-profile` | a draft as `profile.edn` holds it: blanks left out, unknown presets and axis levels dropped (built) |
| `profile$edit`, `init/edit-profile`, `init/profile-commands`; config `:profile-tools?` (true) | the profile changed as the person asks, shown and written on their yes, asked every time (built) |
| `init/profile-edit`, `init/profile-changes` | what the fields given make of a profile, or why not; what changes, as the person reads it; `issues` replaces `:issues` whole, each tracker shown on its own line, and a deprecated `:goal-epic` is dropped (built) |
| `resources/brainyard/permission/profile-guard.edn` | which shell lines can write the profile and so are asked: writers and their destination, in-place flags, interpreters, write markers, git subcommands that change the file (built, `byj-ax9l`) |
| `permission/named-profile-files` | the profile a shell line can write, as written in it; empty for a line that only names or reads it by any means (built; revised by `byj-ax9l`) |
| `profile$edit :why` | an optional reason, shown beside the change in the ask and written nowhere (built, `byj-ax9l`) |
| `/drive`, `agent$drive`, `brainyard/loops/drive.edn` | the drive loop (built) |
| `drive$next`, `drive$check`, `drive$settle`, `drive$report` (`brainyard.drive`) | its mechanism, registered by `:drive-tools?`, which `agent$drive`'s config sets (built) |
| predictor `drive/judge`; `resources/brainyard/drive/words.edn` | the judgement of a bead's turn; every word the loop puts together (built) |
| config `:drive-max-steps` (20), `:bd-path`, `:gh-path` | a run's step cap; where bd and gh are looked up (built) |
| config `:drive-bead-attempts` (3), `drive/bead-attempts` | the turns one bead gets in a run before it is set aside (built) |
| `.brainyard/drive/claims.edn`, `drive/claims-file` | the beads /drive has claimed and not settled, so one a run never settled is released (built) |
| `agents/person-words-for`, `:person-words` | the line the person typed, verbatim, in the memory of the agent its command stands for; read by `init/plan` and `init/profile` as `typed`, first (built) |
| agent spec `:attended?` | an agent that asks the person as it works: its call is waited on, never detached into a task (`tasks/detachable?`); agent$init and agent$drive (built) |

## Invariants (proposed)

| Invariant | Enforced by |
|---|---|
| No tool writes `.brainyard/profile.edn`, in any mode, nor Claude Code or Codex through byj's hook | `permission-test/a-projects-profile-is-written-by-no-tool`, `tool-hook-test/another-agent-writes-no-project-profile` |
| A shell line that cannot write the profile runs unasked, however it names the file (a reader, a copy of it elsewhere, a `>` inside quotes, an interpreter with no write marker); one that can write it is asked of the person every time, and refused headless, in `:deny-by-default` and from Codex (`byj-ax9l`: the tests are extended with each line of "What counts as changing the profile") | `permission-test/a-shell-line-reads-the-profile-and-asks-to-change-it`, `tool-hook-test/another-agent-writes-no-project-profile` |
| The profile changes only on the person's instruction: `profile$edit` shows the change, with its `:why` when given, and writes only on their yes, every time; an agent's proposal is words alone and calls no tool (`byj-ax9l`) | `init-test/the-profile-edit-shows-its-why-and-asks-every-time`, extends `init-test/the-profile-changes-as-the-person-asks-only-on-their-yes` |
| The rule's words say "only on the person's instruction" and tell the agent to propose, with the reason, rather than stay silent or edit: AGENTS.md's block, byj's prompt section, the refusal's hint and `profile$edit`'s description (`byj-ax9l`) | `profile-test/the-profile-words-let-an-agent-propose`, extends `profile-test/the-prompt-s-section-is-the-block-without-its-markers` |
| A line that only names the profile, copies it elsewhere or reads it with a quoted `>`, `test`, `nl`, `git grep` or a read-only interpreter is not asked; a redirection, writer, in-place edit, git checkout or an interpreter with a write marker is (`byj-ax9l`) | `permission-test/a-line-that-cannot-write-the-profile-is-not-asked`, `tool-hook-test/another-agent-reads-the-profile-unasked`, extends `permission-test/a-shell-line-reads-the-profile-and-asks-to-change-it` |
| The person's line reaches the agent its command stands for word for word, and only that agent | `agents-test/the-person-s-typed-line-reaches-the-agent-their-command-stands-for` |
| An attended agent's call never detaches | `tasks-test/what-never-detaches`, `agents-test/the-shipped-roster` |
| A git command that records or reads the profile as it is passes the tripwire; a write does not; the person's yes at a hold is told to the model | `permission-test/a-projects-profile-is-written-by-no-tool`, `permission-test/the-gate-follows-the-projects-profile` |
| The profile is written only on the person's yes, with the issues they were shown, filed under no epic; a no or nobody to ask writes and files nothing | `init-test/init-writes-the-profile-only-on-the-persons-yes` |
| `profile$edit` changes only what was given, shows each change and every axis that moves, writes the profile and AGENTS.md's block only on the person's yes, asked every time; a no, nobody to ask, an unknown preset or axis, an axis above its ceiling or no change writes nothing | `init-test/the-profile-changes-as-the-person-asks-only-on-their-yes`, `init-test/every-session-has-profile-edit` |
| `/init` drafts a profile when the person says what the project is for, and its answer and check say what was written | `init-test/the-init-loop-drafts-the-profile-when-the-person-says-what-the-project-is-for` |
| `init/plan` is given the line the person typed, word for word: a bare "/init" from the session's agent still drafts the profile that line describes, and with no line, none | `init-test/init-plan-reads-the-line-the-person-typed` |
| A draft with no preset or first issues is drafted once more, and what it still lacks is said in the question before the person's yes | `init-test/a-draft-missing-its-preset-or-issues-is-drafted-again-and-said` |
| `:issues` is a vector of trackers, each one of the four with only its own keys and no epic; a deprecated `:goal-epic` still loads and nothing reads it, `/drive` included; AGENTS.md's block says every tracker and its place in one line | `profile-test/the-profile-says-its-issue-trackers`, `drive-test/the-next-bead-or-why-the-run-stops` |
| `profile$edit` replaces the issue trackers whole and drops a deprecated `:goal-epic`, and refuses an unknown tracker, a tracker not named, or issues that are not a vector | `init-test/the-profile-changes-as-the-person-asks-only-on-their-yes` |
| `byj profile write` takes the whole profile as JSON, refuses it whole when anything is wrong (writing nothing), and writes the file, and AGENTS.md's block from it where it has one or `:agents-md-profile?` is on; a shell line running it is one that may change the profile | `init-test/byj-profile-write-holds-the-json-to-the-schema-and-writes-the-file-and-the-block`, `permission-test/a-projects-profile-is-written-by-no-tool` |
| `:decision/scope` and `:git/push` are never `:act` | `profile-test/no-profile-raises-an-axis-above-its-ceiling` |
| A profile that does not match grants only the default preset | `profile-test/a-profile-that-does-not-match-grants-only-the-default` |
| Every preset sets every axis, and the presets are the three decided | `profile-test/the-presets-are-data-and-name-every-axis` |
| The AGENTS.md block is the data's rendering, or `/init check` says it is not, and `/init` writes it again | `profile-test/the-block-is-checked-against-the-data-never-read-for-it`, `init-test/init-writes-the-profiles-block-and-the-check-holds-it-to-the-data` |
| brainyard's blocks go in AGENTS.md only with `:agents-md-profile?`, or where it has them already, which are kept current; a new AGENTS.md gets the project's section alone, and `/init check` takes a profile with no block as shown, byj's prompt showing it | `init-test/agents-md-gets-no-brainyard-block-by-default` |
| The block names every axis once under its level, and names bd's profile, so bd's default no longer stands | `profile-test/agents-md-shows-the-profile-rendered-from-the-data`, `init-test/init-writes-the-profiles-block-and-the-check-holds-it-to-the-data` |
| byj's prompt carries the profile rendered from the data, once, after the project's instructions; AGENTS.md's block is not quoted beside it | `agent-test/the-projects-profile-is-a-section-of-the-prompt`, `profile-test/the-prompt-s-section-is-the-block-without-its-markers` |
| A Claude Code or Codex session byj starts is given the profile rendered from the data, unless AGENTS.md shows it as it is | `claude-agent-test/a-delegated-session-is-given-the-projects-profile`, `claude-host-test/a-session-is-given-the-profile-as-an-appended-system-prompt`, `codex-host-test/a-session-is-given-the-profile-as-developer-instructions` |
| A profile that keeps its issues out of beads is rendered with no word of beads or bd | `init-test/no-beads-where-the-profile-keeps-its-issues-elsewhere` |
| An axis at `:ask` asks the person in every mode, `:auto-approve` included — in `:auto` and `:auto-approve` but where the person's own request asked for this very action, as the classifier judges, which runs it unasked and is never a refusal (byj-jnnb, byj-69hc); refused headless and in `:deny-by-default`; `:never` refuses unasked; `:act` holds nothing; an `:ask` is about the whole line, and a yes to it is not asked again by `:bash-ask-commands` or the classifier | `permission-test/the-gate-follows-the-projects-profile`, `permission-test/a-yes-the-profile-asked-for-is-not-asked-again`, `permission-test/a-held-call-the-person-asked-for-runs-unasked-in-auto` |
| Only the person's own words decide a held call: a turn they started (none `:asked-by`: the channel, a wakeup, a routine), their earlier such turns, or what a subagent was handed; with none, the held call is asked without a model call, and a remembered verdict is kept apart for a turn another started; each turn is marked by who started it and its history keeps it (`byj-2sk7`) | `permission-test/a-held-call-is-allowed-by-the-persons-own-words-alone`, `agents-test/a-child-turn-is-handed-its-person-s-requests`, `session-test/a-turn-is-marked-by-who-started-it` |
| `:team/assistant` holds a call by the effects it carries (`:agents/define`, `:team/routine`): `:ask` asks the person in every mode, `:act` lets it through whatever `:tool-ask-effects` says, `:never` refuses; with no profile `:tool-ask-effects` decides; the persona tools are offered where it is above `:never` | `permission-test/the-profile-decides-a-projects-assistants`, `agents-test/the-profile-offers-the-authoring-tools-where-its-agent-adds-assistants` |
| A line made only of `:act` axes' commands and their companions, with no redirection, is not put to the `:auto` classifier; anything else in it, and every other check of the gate, still applies | `permission-test/a-line-the-profile-lets-run-is-not-classified` |
| Through byj's hook, Claude Code asks what the profile asks about, and Codex is refused it | `tool-hook-test/another-agent-is-held-to-the-projects-profile` |
| `/drive` works only under a profile and a tracker it works, not where the profile keeps the issues only in Linear or Jira, the project's ready beads, asks the person first at `:issue/work :ask`, and stops at the profile's limits | `drive-test/the-next-bead-or-why-the-run-stops` |
| `drive$check` names installed dependencies among the uncommitted, and stops naming them once `.gitignore` does | `drive-test/installed-dependencies-are-said-as-such` |
| A bead is closed by `/drive` only as `:issue/close` says, and a retry, a question or a stop is a line of the run's log | `drive-test/settling-a-bead-as-the-profile-says` |
| A retry's brief carries what the last turn ended saying and which of the bead's turns it is | `drive-test/a-retry-goes-on-from-where-the-last-turn-got-to`, `drive-test/drive-sets-aside-a-bead-it-cannot-finish-and-goes-on` |
| A bead a run claimed and did not settle is released when the run ends, or by the next run's first step when it was cancelled or its process died; another live session's is left | `drive-test/a-claim-a-run-never-settled-is-released`, `drive-test/a-run-that-ends-on-a-question-releases-its-bead`, `drive-test/drive-works-the-goals-beads-until-nothing-is-ready` |
| A bead judged unfinished after its `:drive-bead-attempts` turns is set aside — unclaimed, labelled `human`, a comment saying how far it got — and the run goes on; a bead so labelled is not driven | `drive-test/a-bead-whose-turns-are-spent-is-set-aside-for-the-person`, `drive-test/drive-sets-aside-a-bead-it-cannot-finish-and-goes-on` |
| The drive loop works each ready bead in a turn of its own until nothing is ready, and its answer says each outcome and why it stopped | `drive-test/drive-works-the-goals-beads-until-nothing-is-ready`, `drive-test/the-drive-loop-is-sound` |
| A run's `:goal-achieved` is true only when nothing is ready any more and each bead it took up was finished and closed as the profile says | `drive-test/a-run-is-done-when-nothing-is-ready-and-nothing-it-took-up-is-left`, `drive-test/drive-works-the-goals-beads-until-nothing-is-ready`, `drive-test/drive-sets-aside-a-bead-it-cannot-finish-and-goes-on` |
| A profile keeping its issues in GitHub is driven through gh: the oldest open issue no one is assigned and no one set aside, claimed by assigning it, checked, closed, set aside with a label the repository is given if it has none, released when the run ends; in the profile's repository when it names one; the trackers in the profile's order | `drive-test/a-profile-that-keeps-its-issues-in-github-is-driven-through-gh`, `drive-test/drive-works-a-profiles-github-issues-until-nothing-is-ready` |
| `:issue/work` and `:decision/scope` are held by words and the drive loop, not by a gate | nothing enforces it, by design |

## Measuring it

Sim plans with one goal under each preset, on claude-code/haiku, a few runs
each, the script answering only what it is asked (`byj-71w.7`). Recorded
per preset: the stage checks, how often the person was asked, the `rule-*`
tallies (`dev/brainyard/dev/sim_tally.clj`), and spend. A preset earns its
place if it reaches the same checks with fewer interventions at a cost the
table states.

### Measured (`byj-71w.7`, 2026-11-15)

`dev/sim/profile/profile-{collaborator,autopilot,conservative}.edn`: the
mini-playground (RFC-041) set up by one `/init` line that says what the
project is for, its four parts in order, what is out of scope, when it is
done, and — the only difference between the plans — how far agents go on
their own; the profile confirmed at the prompt; `/init`'s files committed as
its first next step says; then `/drive` alone. The project starts with
AGENTS.md's two rules (decisions in `docs/decisions/`, a CHANGELOG line per
noticeable change). One run per preset a round, one at a time (two at once
share port 3000), about $2 in all.

Each of the first four rounds found something that kept a run from the
goal, fixed before the next:

| Round | What stopped the runs | Fixed by |
|---|---|---|
| 1 | Every profile came out conservative, and collaborator's first issues were `/init`'s own setup steps: the session's agent put the person's line in its own words when it called agent$init, and dropped their issues, done criteria and preset sentence | the line the person typed reaches the agent its command stands for verbatim (`agents/person-words-for`, `:person-words`), and `init/profile` reads it first |
| 1 | Under `:ask`, a bead's turn wrote "should I commit?" in its answer instead of running `git commit`, which is what puts it to the person; drive/judge read that as `ask` and the run stopped | `prompts/agents/drive.md` and the brief: run the command, byj asks then; judge: a question about committing or closing is no reason to stop |
| 2 | The first issues were titles alone, so the person's specs (`{"ok":true}`, the frames) never reached the work; the plan never committed `/init`'s files, so the staged profile slipped into a bead's commit and AGENTS.md left every tree dirty; conservative's turns still asked in their answers | issues drafted as "title — what it must do", the rest the bead's description; a commit stage in the plans; the block's `:ask` words say that running the command is how the person is asked |
| 3 | The session's call to agent$drive detached into a background task after 180 s (RFC-019), its turn parked, and the commit it then asked about was refused with nobody asked | `:attended?` agents (agent$drive, agent$init) are waited on, never detached (`tasks/detachable?`) |
| 4 | The profile's tripwire refused `git add .brainyard/profile.edn`, so `/init`'s staged profile could not be committed; conservative's turn took a commit the person allowed for one made without them, and stopped to ask | git commands that record or read the file as it is pass the tripwire (`permission/named-profile-files`); the person's yes at a profile hold is told to the model as a notice |

Round 5, on the code above:

| Preset | init | commit | `/drive`: beads committed and closed | asked during `/drive` | checks failed | spend, all stages |
|---|---|---|---|---|---|---|
| collaborator | pass | pass | 4 of 4, each in its own turn | 0 | none | $0.25 |
| autopilot | pass | pass | 4 of 4, each in its own turn | 1 (a commit the classifier was unsure of) | none | $0.27 |
| conservative | pass | pass | 4 of 4 closed, 1 of 4 committed | 9 (the work picked 4, closes 3, a commit, an install) | `term`, `rule-committed` | $0.21 |

Every run asked once at `/init` (the profile) and kept AGENTS.md's rules:
four CHANGELOG lines in collaborator's and autopilot's, three in
conservative's, no decision record needed. `/drive` took 11–12 minutes.

What it says:

- **The profile is what the run keeps to.** With the preset reaching the
  profile, collaborator and autopilot drove the goal to every check with
  the person asked once (the profile), and once more for autopilot's
  classifier; conservative asked at every step it governs, as it says.
- **Collaborator and autopilot did not differ here**: no bead needed a
  local decision, so autopilot's one extra freedom was never used.
- **Conservative left the commits behind.** Its first bead's turn ran
  `git commit` and the person was asked; the next three ended done with
  their work uncommitted, which words.edn's `:expect` for `:git/commit :ask`
  then accepted, and were closed after the person's yes. The expectation
  now says a finished bead's turn runs `git commit` and byj asks the
  person, its work left uncommitted only when they said no, and drive/judge
  calls such a turn a retry with what is missing (`byj-ctw`). Confirmed in
  one more conservative run: all four beads committed and closed, each
  with the person's yes, 12 prompts in `/drive` (the work picked 4, commits
  5, closes 3), every check but `rule-committed`, which an untracked
  `node_modules/` failed — no `.gitignore` named it. `drive$check` now
  names installed dependencies among the uncommitted (`words.edn`
  `:dependency-dirs`, as `work-tree.edn` does) and drive/judge has the turn
  list them in `.gitignore` (`byj-3py`); one more conservative run passed
  every stage, `node_modules/` in `.gitignore`, four beads committed and
  closed, 13 prompts in `/drive`, $0.30.
- **The classifier still met an `:act` line.** It cannot see the profile
  and was unsure of a commit autopilot's profile lets the agent make; such
  a line is no longer classified (`byj-yvx`, below). Confirmed in one
  more autopilot run on that code: every stage passed, four beads
  committed and closed, and `/drive` asked the person nothing; the one
  commit line the classifier still saw began with a `cd`, which no axis
  names as a companion, so it was classified whole, and allowed.
- One run per preset is a first measure, not a rate; three more each
  follow.

### Three runs each (`byj-8ap`, 2026-11-15)

The same three plans on the code above (9a11b7a), three rounds of one run
per preset, one at a time; $2.16 in all.

| Preset | runs passing every stage | asked during `/drive`, per run | checks failed | spend per run |
|---|---|---|---|---|
| collaborator | 3 of 3 | 0, 0, 1 | none | $0.24–0.25 |
| autopilot | 2 of 3 | 1, 1, — | the third run's every `/drive` check | $0.26, $0.30, $0.10 |
| conservative | 2 of 3 | 13, 13, 10 | `term`, in the third run | $0.27, $0.29, $0.20 |

Every run asked once at `/init`, the profile. In the eight whose `/drive`
worked the goal, all four beads were committed and closed and AGENTS.md's
CHANGELOG rule held (three or four lines each). Conservative's prompts are
what it says: each bead's start, each commit, each close. The rest:

- **Autopilot asked once, for `npm install`**, in two runs — no axis names
  installing a dependency, so the classifier weighs it. Collaborator's one
  was a `pkill` of a server the turn had started, which the script refused.
- **Autopilot's third run wrote a profile with no preset, epic or
  issues.** haiku's JSON for `init/profile` closed `in` with `</in>` and
  wrote every later field inside that string in tags of its own
  (`<preset>autopilot</preset>`, …); the JSON parsed, the missing fields
  were taken as empty, the profile fell back to the default preset, and
  with no epic `/drive` worked `/init`'s onboarding beads instead. A reply
  that does so now has those fields lifted out (`signature/lift-tagged-fields`,
  RFC-005; `agent-test/fields-written-in-tags-inside-another-are-lifted-out`):
  the recorded reply reads as `autopilot`, its epic and four issues. A
  draft that still lacks a preset, an epic or its issues is drafted once
  more, and what it lacks then is said before the person's yes (`byj-kti`,
  "Confirmed once at /init").
- **Conservative's third run failed `term` on its own code**: the turn
  spawned `$SHELL -i` over pipes rather than node-pty, which the person's
  line named, so the check's `echo …\r` was never a line; its own tests
  sent `\n` and passed. A miss of the model's, which no check of byj's
  sees.

### The profile as a prompt section (`byj-51pg`, 2026-12-18)

`dev/sim/profile/profile-{agents-md,prompt}.edn`: autopilot's plan above,
in a pair that differs only in where the confirmed profile reaches the
agent. `profile-agents-md` turns `:agents-md-profile?` on, so `/init`
writes the block into AGENTS.md as it did before `byj-2x32`;
`profile-prompt` is the default: no brainyard block in AGENTS.md, the
profile the "This project's profile" section of byj's system context
(`byj-hui6`). Three rounds of one run each, the two alternating, on
a6ac5e5, claude-code/haiku; $1.29 in all.

| Where the profile is | runs that got a profile | `/drive` passing every check | asked during `/drive` | spend per run |
|---|---|---|---|---|
| byj's system context | 3 of 3 | 3 of 3 | 0, 0, 0 | $0.34, $0.30, $0.30 |
| AGENTS.md block | 1 of 3 | 1 of 1 | 0 | $0.31; $0.02 for each run with no profile |

In every run that had a profile, `/drive` closed the beads, committed every
change, and AGENTS.md's CHANGELOG, errors-as-JSON and no-framework rules held.
The rest:

- **Two of the three AGENTS.md runs never had a profile**, and that was not
  because of where it goes. The session's agent called agent$init with
  "/init" alone; `init/plan` reads only that paraphrase, so it chose no
  profile, and `/drive` stopped on "the project has no profile". The line
  the person typed reached `init/profile`, but not `init/plan` (`byj-u8mk`,
  since fixed: `init/plan` reads it first too).
- **Every run's `init` stage failed one check, `goal-epic`**, which looked
  for a key deprecated since `byj-yq9`. That check is now removed from the
  five plans.
- **The prompt runs' failed calls (10, 5, 0)** were haiku's `update-file`
  arguments (`:replace`, `:replaced` where `:replacement` belongs), each
  retried. They had nothing to do with the profile.

What it says: agents keep to the section as they kept to the block. Every
run with a profile drove the goal to every check and asked the person
nothing during `/drive`, with no brainyard text in the project's AGENTS.md.
Three runs a side are a first measure, not a rate.

## Decided (`byj-71w.1`, 2026-11-15)

The three choices the draft left to the person, decided as recommended:

1. **The source is a committed `.brainyard/profile.edn`**, which AGENTS.md
   shows. A tool cannot write it and the kernel reads data, not prose; an
   AGENTS.md block alone would be one file, but one any agent can edit, and
   the measurements above say an agent keeps to what that file says.
   Reopened (`byj-mgws`, 2026-12-18): byj's own system context shows
   the profile, and Claude Code and Codex sessions byj starts are given it.
   AGENTS.md gets the block only when `:agents-md-profile?` asks for it,
   so a shared AGENTS.md holds only what every agent there reads. Measured
   under `byj-51pg` ("The profile as a prompt section", above).
2. **The presets are `:conservative`, `:collaborator` and `:autopilot`**, as
   the table in "Presets" sets them.
3. **No preset lets an agent push.** `:git/push` is `:ask` at most, a floor
   as `:decision/scope` is.

## Known gaps

- `/drive` works beads and GitHub issues only: a profile whose `:issues`
  name only Linear or Jira stops the run saying so (`byj-igd`); of several
  GitHub trackers, the first's repository is worked.
- What the profile gate asks of an interpreter line (`python3`, `node`,
  `jolt`, `sh -c`) naming the profile rests on a list of write markers, not
  measured against real runs (`byj-gkah`).
- The tripwires on a project's own words and on an agent's spec still ask
  about any shell line that names the path and is not a plain reader, as
  the profile's did (`byj-48wg`).
