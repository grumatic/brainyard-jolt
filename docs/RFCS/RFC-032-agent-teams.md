# RFC-032 — Agent teams

**Status:** built (`byj-gly.253`): teams (`.5`), a member's prompts to its
leader (`.7`), its spend in the leader's usage (`.8`), resuming a team
(`.10`), the board (`.11`); what a run in tmux found (`byj-gly.256`).

## Purpose

Decides how a leader session runs a team of member sessions on one piece of
work, with each member at work at the same time. brainyard has no teams: one
host process may hold several sessions, and A2A peers are its only
agent-to-agent calls (divergence `agent-teams`), so everything here is the
port's. It is built on the session channel (RFC-031), which is how one live
session reaches another.

## Scope

**This layer decides** who is on a team and how a member is started, stopped
and brought back; how work is handed out; what a member may ask its leader;
and what a member's work costs the leader.

**It must not know** how to lead — how to split the work, what a good
assignment says, when to check a member's claim. That is a prompt,
`resources/brainyard/prompts/team-lead.md`, handed to the leader when it
creates a team, as a skill's procedure arrives when it is called (RFC-017,
RFC-001). Nor does it know the transport: a member is asked over RFC-031's
channel like any other session.

**It hands** members to RFC-031 as headless sessions (`jolt run:byj --serve`)
and to RFC-019 as background tasks of the leader's. An assignment is RFC-031's
`session$send`.

## Model

- **A team** is opened by `team$create`: its roster is `teams/<id>/team.edn`
  in the project's folder of the home (`byj-9f8`, RFC-016) — its members'
  sessions, tasks and state are no repository's — and the reply carries
  `team-lead.md`.
  A session leads one open team at a time.
- **A member** is started by
  `team$spawn {:name :agent? :provider? :model? :worktree?}`. It is a headless
  session (RFC-031) labelled `<team>/<name>`, with the persona of its agent
  spec (RFC-018): its instruction, tools, predictors, and its own model and loop
  unless `-p`/`-m` are given. It runs as a **background task of the leader's**,
  so it shows in `/task`. When the leader's session closes, the session cancels
  its tasks and the member goes with it: nothing a session starts outlives it.
  `:worktree true` gives the member a git worktree on its own branch,
  `team/<team>/<name>`, so members editing code at once never share files.
  The worktree is then the member's project (`byj-9f8`), as any worktree is
  one: it reads the `.brainyard/` its branch checked out, keeps its records
  in the worktree's own folder of the home, may reach the worktree and not
  the main checkout (`:allowed-dirs`), and its turns are the worktree's
  (RFC-069). The leader finds it, and it finds the leader to forward its
  permission prompts, among the repository's other checkouts
  (`channel/checkout-sessions`, `find-session`); the leader's own list is
  its own. A worktree checks out only what is committed, so it is given the
  checkout's ignored files the repository's `.worktreeinclude` names —
  gitignore's syntax, the file Claude Code reads for its worktrees — or, with
  none, `.env` and `.brainyard/.env` (`worktree/include!`); and what of the
  project's `.brainyard/` is not committed, which the member would not see,
  is said with the spawn (`:warning`, `worktree/unshared`). Every worktree
  byj adds is given them, a delegation's and a workflow run's too.
  `team$spawn` waits until the member is live (`:team-spawn-timeout-ms`, 60 s).
  It lives under the leader's process (`byj-6psj.7`): its shell line
  (`member-shell-command`) names that process in `BYJ_PARENT_PID`, so the
  member closes itself within two seconds of the process being gone
  (`main/watch-parent`, RFC-031) — killed outright as well as ended — where
  before only the leader's session closing ended it.
- **Handing out work.** `team$assign {:member :task}` is `session$send` to
  that member, recorded on the roster, so `task$wakeup` resumes the leader as
  its answer lands. `:question`, the `session$*` word, is taken as `:task`.
  It waits `:team-assign-timeout-ms` (an hour), not the channel's
  `:ask-timeout-ms` (five minutes), which a member's work of a few minutes
  outlasted, failing the leader's task while the member went on; the ask is
  marked `:assignment`, so the member's channel waits it so long too, as it
  does a workflow stage's (RFC-031; byj-tsd3).
- **The board.** `team$assign {:task}` with no `:member` puts the task on the
  team's queue. A **dispatcher** hands each queued task to the next member
  that is up and free. The dispatcher is a background task of the leader's
  kernel, not a model turn. Its task ends once the queue is empty and
  everything it dispatched is answered, and its result is every answer, so one
  `task$wakeup` waits for the whole batch. Members need no tools of their own.
  `byj-gly.253.11` decided this on a simulation of the three ways a leader
  could hand out work (`dev/brainyard/dev/team_dispatch_spike.clj`, 500 seeded
  trials, task durations log-normal around 60 s, a leader turn of `L` s):

  | members / tasks | L | upfront (round-robin, one turn) | wakeup (assign the next on each answer) | **board** | ideal |
  |---|---|---|---|---|---|
  | 2 / 6 | 15 | 335 | 335 | **304** | 257 |
  | 3 / 12 | 15 | 483 | 465 | **420** | 350 |
  | 4 / 16 | 30 | 539 | 549 | **459** | 356 |
  | 4 / 40 | 30 | 1128 | 1217 | **949** | 827 |

  Pulling finishes 3–22% sooner than assigning on each wakeup, more as a
  leader turn gets slower, and saves one leader turn per task after the first
  round. Upfront assignment is slowest whenever durations vary: a member that
  draws the long tasks finishes last.
- **Seeing where it stands.** `team$status` lists each member, whether it is
  up and what its answers cost (`:spent`), each assignment with its state and
  the start of its answer, and what is still on the board.
- **Closing.** `team$close {:member?}` asks each member to close (RFC-031's
  `:close-session`), stops any that has not closed after
  `:team-close-grace-ms` (10 s), and leaves worktrees and branches for the
  leader to merge.
- **A member asks its leader's person.** A member is started
  `--leader <leader's id>`, and its `:permission-fn` forwards each prompt to
  the leader's channel as `{:op :permission :from :from-label :request}`
  (`channel/forwarding-permission-fn`). There the leader's own gate asks, with
  `⇠ <member>:` in front, and the answer goes back. If the leader is gone,
  cannot ask, or doesn't answer within `:team-permission-timeout-ms`
  (5 min), the prompt is refused. Only a full-screen leader answers: a terminal
  leader's reader and a forwarded prompt would read one stdin at once, so it
  advertises no `:permission`, and its members' prompts refuse.
- **A leader judges its members' prompts** (`byj-go3k`), where
  `:team-permission-judge?` is on (off by default). The leader's session lends its
  channel a judge (`channel/attach!`'s `:judge-permission`, `agent/leader-judge`).
  The channel's `:permission` op runs it before the person's gate.
  - **What it runs.** The `team/judge-permission` predictor, on the leader's own
    model. No turn of the leader's: the leader is in one, waiting on
    `workflow$delegate` or `team$assign`.
  - **What it is shown.** The leader's person's requests, this turn's and the
    earlier ones, in their own words. Which member asks (its label). What the
    leader last asked that member over its channel: an assignment, or a stage's
    brief (`channel/asked-of`, its first `channel/asked-chars`). The call, its
    arguments cut short, and why the member's gate asked. Never a tool's output or
    the member's reasoning.
  - **What its verdict does.** `allow` answers the member yes. `block` answers it
    no, with `refused by the leader: REASON`. `ask`, or a judge that fails, puts
    the prompt to the person as before, with the judge's question, reason and risk
    as the ask's `:explain`.
  - **What it never decides.** A prompt that is a profile write asked every time
    (`:every-time?`), or an action the project's profile holds for the person
    (`:profile/axis`, `:held`), goes to the person unjudged
    (`channel/never-judged?`). The member forwards those keys and `:why` with its
    prompt.
  - **What is said.** Each verdict is told on the leader's bus as
    `:permission/judged {:from :from-label :tool :summary :verdict :reason
    :decision}`: the verdict, and what came of it, which is the person's answer
    after an `ask`. Not brainyard's (divergence `leader-judges-member-prompts`).
  - **What the leader's model is told** (`byj-1z13`). The judge decides outside the
    leader's steps, so each verdict is also kept for the leader's model
    (`channel/judged-told!`, the newest 50). Its turn takes them at its next step,
    where it folds back a background task that landed (`agent/harvest-tasks-action`),
    and tells each once (`agent/judged-notice`, `prompts/loop-notices.edn`
    `:judged`): the member, the call, allowed, refused, or the person's answer after
    an `ask`, and the reason. The verdicts go where the model reads them in that
    step's prompt: the turn's user-context on its first step, otherwise the notices
    of the last iteration's record. A notice queued as usual would reach it a step
    later, after it may have answered. It is never a turn of its own: verdicts given
    while the leader is idle wait for its next turn. A subagent's turn takes none.
- **A member's routines report to its leader.** A prompt set to a time in a
  member's own session (RFC-019) with `:report :leader` is put into the leader
  as a turn of its own from the member when the routine's turn ends, and with
  `:report :note` as a note for the leader's people, never a turn
  (`byj-6psj.5`): the person's assistants tell the leader what their routines
  found without the member's model having to send it.
- **A leader sets its members' routines** (`byj-p5x0`). The `schedule$*` tools take `:member`, a member of the team
  the session leads (closed ones too, so a stopped assistant's routines are still its own): the job is the member's —
  its session's, in its project (its worktree's when it has one) — kept until removed, and a member's watch repeats;
  `:report` and `:max-runs-per-day` are the job's, as `byj schedule add --session` gives them; `schedule$list :member
  "*"` lists every member's; `schedule$update` changes a job in place. A call with `:member` carries
  `:team/routine` (its `:effects-for`), which `:tool-ask-effects` asks about by default: an assistant repeats a
  routine on its own. `/assistant WORDS` (`commands/assistant.edn`, `byj-034t`) is the leader's agent adding an
  assistant — its persona written (`meta-agent$create`) and tried (`meta-agent$validate`), started (`team$spawn
  :agent`), its routines set — or changing one: its persona rewritten and the member closed and resumed to take it, a
  routine updated in place, work assigned.
- **What a member spends is the leader's.** Each answer's usage is added to the
  leader's session usage through RFC-031's `channel/spent!`, so `/usage` and
  the footer count the team.
- **Quiet tasks.** A member's process, and each ask the board makes, is
  started `:quiet?` (RFC-019): the end-of-turn wakeup is not armed for it. A
  member's ending is the team closing, not a result. And the leader waits on the
  dispatcher, so an ask that finished first would otherwise wake it with
  partial answers.
- **A team is resumed with its leader.** Members die with the leader's
  process, but their sessions are saved and the roster stays open — an open
  team's leader and members are kept though they never ran a turn
  (`persist/in-open-team?`, RFC-016, `byj-6psj.8`). A resumed
  leader tells its person so, and `team$resume` starts each member again
  with `--resume <its own session>`: the same session, with its history, label,
  role, model and worktree. A member still live is left alone, and one closed
  stays closed — but `team$resume {:member}` starts that member again as
  itself even when it was closed, and it is the team's again
  (`byj-6psj.11`): a client's Start after its Stop (`team$close {:member}`),
  which `team$spawn` refused, the name being taken. An assignment
  the old process was waiting on is `lost` in `team$status`, to be assigned
  again.
- **Limits.** `:max-team-members` (4). A member is started with
  `BY_TEAM_TOOLS=false`, so a member leads no team, and a subagent has no team
  tools. A member runs `:team-member-command`, by default `jolt run:byj` from a
  checkout or, from a binary, that binary's own `run` — the file the OS says
  the leader's process was started from — so a leader started from a byj that
  is not the PATH's (a workbench's `BYJ_BIN`, a build under test) starts its
  members from the same one, where they ran whichever `byj` was first on PATH
  (`byj-6psj.13`); `byj run` when that file cannot be found.

### Observed in tmux

A haiku leader and two haiku `explore` members ran on a scratch repository,
with `jolt sessions:byj watch` in a pane per member. The run showed three problems,
now fixed:
- The leader wrote `question`, the `session$*` word, in `team$assign`, which
  now takes it.
- It polled the dispatcher after `task$wakeup` instead of ending its turn, and
  `team-lead.md` now tells it to stop.
- It was woken again when the members stopped, which quiet tasks now prevent.

The run after the fixes took two leader turns (set up and park; then resume,
report and close), showed no warnings, and left no member process.

## API

`brainyard.teams`: `commands` (the `team$*` tools: `team$create`, `$spawn`,
`$assign`, `$status`, `$resume`, `$close`), `spawn!`, `resume!`, `assign!`,
`enqueue!`, `status`, `close!`, `current-team`, `read-team`, `teams-dir`,
`member-command`, `member-shell-command` (the line a member runs under its
leader's process), `list-teams` (the project's teams as data), and
`start-session!` — the headless session a member is,
started as a background task of the caller's and waited for until live,
which a workflow run's stages use too (RFC-076). From RFC-031: `channel/forwarding-permission-fn`,
`channel/spent!`, `channel/asked-of`, `channel/never-judged?`. From RFC-012's neighbour in
`brainyard.agent`: `leader-judge`, the `:judge-permission` seam (predictor
`team/judge-permission`). From RFC-018: `agents/persona-config`, `agents/child-lm`,
`agents/loop-path`.

`byj session teams [--json]` (`list-teams`, `byj-6psj.4`) gives the
project's teams, newest first: each roster's id, leader, when it was created
and closed, its members — `name`, `session-id`, `agent`, `provider`, `model`,
`worktree`, `branch`, `closed?`, `live?` — and the tasks on its board, for a
program that starts again and must know which leaders to open and which teams
to resume without reading the rosters itself; a contract
(`contract/session/teams.json`).

A client drives a team over ACP with no model turn (`byj-6psj.1`, RFC-053):
`_byj/team/create`, `spawn`, `assign`, `close` and `resume` on a session it
holds run these tools as the person's own `:<tool>` lines in that session,
and `_byj/team/status` reads `status` with the session's task registry.

`/team WORDS` (`commands/team.edn`, RFC-004) asks for a team in words: a
turn whose usage walks `prompts/team-lead.md`'s steps with these tools.

Config (RFC-013): `:team-tools?` (true), `:max-team-members` (4),
`:team-member-command` (nil: `jolt run:byj`, or the running binary's `run`),
`:team-spawn-timeout-ms` (60000), `:team-close-grace-ms` (10000),
`:team-permission-timeout-ms` (300000), `:team-assign-timeout-ms` (3600000),
`:team-permission-judge?` (false).

## Invariants

| invariant | enforced by |
|---|---|
| With `:team-permission-judge?` on, a leader's judge answers a member's forwarded prompt first. `allow` answers it with no person asked, and `block` refuses it with the judge's reason. `ask`, no verdict or a failing judge puts it to the person with what the judge wrote. A profile write asked every time and an action the profile holds are never judged. Each verdict is told as `:permission/judged` (`byj-go3k`). | `channel-test/a-leader-judges-its-members-prompts-before-its-person-is-asked` |
| The verdicts a leader's judge gave reach the leader's model in the step after they were given, each once: on a turn's first step in its user-context, after that in the last iteration's notices. A subagent's turn takes none of them (`byj-1z13`). | `channel-test/a-leaders-model-is-told-what-its-judge-decided-for-its-members` |
| The judge is shown the leader's person's requests (never the answers), the member, what the leader last asked it over its channel, and the call cut short, on the leader's own model. A session with no model does not judge. | `permission-test/the-leaders-judge-sees-its-persons-requests-the-members-task-and-the-call`, `channel-test/what-a-session-asked-another-is-kept-for-its-judge` |
| A member keeps the session leading it in its snapshot (`:leader`), which `byj session list` and `session/list` say, so a client lists it under its leader (`byj-cm4.13`) | `workflow-test/a-stage-in-a-session-of-its-own-is-asked-there`, `acp-test/saved-sessions-are-listed-for-an-editor-to-import` |
| A team hands its leader the protocol; a member is a live session found by its team label; an assignment returns at once and lands as the leader's completed task; status shows members, answers and what each spent; a member in a worktree has its own branch; closing stops every member and leaves the worktree. Members are real `--serve` processes on the mock model. | `teams-test/a-leader-runs-a-team-of-live-sessions` |
| An assignment waits `:team-assign-timeout-ms`, marked `:assignment`, and a member's channel waits such an ask its own timeout over its `:ask-timeout-ms` (`byj-tsd3`). | `teams-test/an-assignment-waits-the-teams-timeout-not-the-channels`, `channel-test/a-teams-assignment-waits-its-own-timeout-over-the-cap` |
| Tasks on the board go to the next free member; one dispatcher works them all and lands once every one is answered, with the answers; both members worked. | `teams-test/the-board-hands-each-task-to-the-next-free-member` |
| A resumed leader sees its member down and what it was waiting on lost; `team$resume` brings the member back as the same session with its history, and leaves a live one alone. | `teams-test/a-resumed-leader-brings-its-team-back` |
| A team refuses work before it is created, a member past `:max-team-members`, an assignment to no member and an empty one; `question` is taken as the task. | `teams-test/what-a-team-refuses` |
| A client opens a team, starts a live member, hands it work answered as the leader's task, reads where it stands and closes the member over ACP, no model turn running. | `acp-test/a-client-drives-a-leaders-team-with-no-model-turn` |
| A member's routine turn reports to its leader as its job asks: a turn from it, a note, or kept. | `teams-test/a-members-routine-reports-to-its-leader-as-it-asks` |
| A leader sets, lists, changes, pauses, runs and removes its members' routines with `:member` — the member's session's, no expiry, a watch repeating, its report and cap, another session's job refused — and each such call carries `:team/routine` | `schedule-test/a-leader-works-on-its-assistants-routines` |
| `/assistant` is bundled and stands for the `team$*`, `meta-agent$*` and `schedule$*` tools: `/assistant WORDS` checks `team$status`, writes and tries a persona, starts the member, sets its routines with `:member`, or changes one in place | `session-test/assistant-adds-or-changes-a-teams-assistant` |
| The project's teams are listed newest first, each its leader, members (closed or not, live or not) and board; none where there is none; `byj session teams --json` gives what `contract/session/teams.json` holds. | `teams-test/the-projects-teams-are-listed-for-a-program-that-starts-again`, `contract-test/a-projects-sessions-are-byjs-contract` |
| A closed member is started again by name as the same session, live and the team's again; with no name a closed one stays closed; a live one is left alone. | `teams-test/a-closed-member-is-started-again-by-name`, `acp-test/a-client-drives-a-leaders-team-with-no-model-turn` |
| A member's shell line names the leader's process in `BYJ_PARENT_PID`, and a served session closes when the process it names is gone. | `teams-test/a-member-lives-under-its-leaders-process`, `main-test/a-served-session-closes-when-its-starter-is-gone` |
| A member's prompt reaches its leader's gate with the member's name on it; allow and deny come back; a leader that cannot ask, or is gone, is a refusal and not a hang. | `channel-test/a-member-asks-its-leaders-person` |
| A quiet task — a member, a board's ask — is neither armed for nor named in a wakeup. | `tasks-test/a-quiet-task-is-not-armed` |
| A member takes its spec's instruction, tools, predictors, model and loop; `-p`/`-m` and `--loop` win. | `channel-test/a-headless-session-takes-an-agents-persona`, `channel-test/a-headless-session-takes-an-agents-model-and-loop` |
| Pulling from a board beats assigning on each wakeup, and upfront assignment, for varied task durations. | `dev/brainyard/dev/team_dispatch_spike.clj` (a simulation, not a test) |

## Known gaps

None open.
