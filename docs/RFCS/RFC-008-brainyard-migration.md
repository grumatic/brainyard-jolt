# RFC-008 — Migrating the rest of brainyard

**Status:** living. The inventory was redone from the code on 2026-11-29
(`byj-l4x.3`), against brainyard at `b9a74b3` (2026-09-23, its latest
commit). Tracked by epic `byj-gly`.

## Purpose

Says what of brainyard (`../brainyard`) is here, what is here differently,
what is not here and why, and the procedure every port follows. Beads are
the live state of the work; this RFC is where a session finds which RFC,
divergence or bead to read for a part of brainyard.

## Scope

**This RFC decides** method, and keeps the inventory.

**It must not** restate each subsystem's design: that is the RFC the port
wrote, or brainyard's `docs/` until one exists.

## The porting procedure

Every subsystem port, in this order:

1. **Claim the bead** (`bd update <id> --claim`). Read brainyard's source *and*
   its design doc (listed below) before writing anything.
2. **Decide the halves** (RFC-001). What is mechanism goes in `src/brainyard/`;
   what is behaviour — when it runs, what it says, thresholds — goes in a tree,
   a predictor spec, a prompt resource or a params file.
3. **Write or extend the RFC first** for any new layer, API or invariant.
4. **Port faithfully.** Keep brainyard's key names, event names and defaults.
   Every intentional difference gets an entry in `docs/divergences.md` +
   `docs/divergences.edn` in the same change.
5. **Replace JVM dependencies with jolt-native ones**, never with a JVM shim
   hunt: see the substitution table.
6. **Measure against brainyard**, not memory of it. For anything a model sees,
   compare the request (`dev/brainyard/dev/replay.clj`); for behaviour, run
   `by ask` and `byj ask` on the same input.
7. **Tests pin the invariants** the RFC names; `dev/cold-load.sh` passes.
8. **Close the bead with `--reason`**, file beads for what was deferred, and
   update the row below.

## Substitutions

| brainyard (JVM) | jolt |
|---|---|
| `java.net.http` / clj-http-native | `jolt-lang/http-client`, which buffers a response: no SSE (divergence `no-streaming`; the claude CLI streams `stream-json` over its pipe) |
| `ProcessBuilder`, `clojure.java.shell` | `jolt.process` — spread command vectors (provenance P-1) |
| cheshire / data.json | `clojure.data.json` after `jolt.time` (`brainyard.json`) |
| malli | malli itself, loaded from source: tool arguments and results are brainyard's `:input-schema` / `:output-schema` (RFC-030, `brainyard.schema`) |
| selmer | pre-rendered prompt resources with `{name}` fills (`brainyard.words`) |
| missionary | ebb, behind `brainyard.effect` (RFC-009) |
| core.async | not on the runtime path (no cancellation; RFC-009) |
| sqlite-jdbc | `jolt-lang/db` (jdbc.core over the system's libsqlite3) |
| SCI | not ported: agent-written code is Tool Lisp, interpreted (RFC-010); the code channel is replaced by `tool$run` |
| mulog | `:on-event`, declared and levelled, written to the project's `logs/events.log` (RFC-026), plus a record per turn (RFC-025) |
| aws-api | the aws CLI as a subprocess (divergence `bedrock-via-cli`); a streamed call SigV4-signed in `brainyard.aws` and sent through curl, the credentials the CLI's (byj-2m9.4) |
| GraalVM native image | `jolt build` (`jolt build:byj`, built `--no-direct-link --opt`, provenance P-24, RFC-029) |

## Inventory

Every part of brainyard's `components/` and `bases/`, and of
`components/agent`'s `core`, `common`, `task` and `mcp`, is named in a row
(one split between two uses is named in both) or under the tables.
**Here** is the RFC that specifies the port, or the namespace when the
port has none of its own. **How**:

- **ported** — the same behaviour, with brainyard's names; the RFC lists
  what differs, each a divergence;
- **differently** — what it is for is met another way, decided and
  recorded (the RFC, and the divergence named);
- **not ported** — a bead names it (Known gaps), or it is not scheduled
  (below the tables);
- **not byj's** — it belongs to a program built on byj, which reaches byj
  only through its protocols (RFC-070).

### The loop and the model

| brainyard | design docs | here | how |
|---|---|---|---|
| `components/behavior-tree`, `core/{bt,bt_context}.clj` | `core/bt.md`, `specs/behavior-tree.md`, `design/bt-context-schema-design.md` | RFC-002 | ported |
| `core/{agent,runtime,protocol}.clj`, `common/{react_agent,coact_agent,context_actions}.clj` | `core/agent.md`, `specs/agent-runtime.md`, `design/react-coact-unification-plan.md` | RFC-003 | differently: one meta-harness loop, as data; no code channel (divergence `tool-only-signature`) |
| `common/{evaluation,eval}.clj` | `design/eval-agent-design.md` | RFC-003 (the answer gate) | ported, shipped off |
| `common/{eval_agent,research,research_agent,router,router_agent,router_agent_hooks}.clj` | `design/{eval,research,router}-agent-design.md`, `design/router-agent-model-routing-plan.md` | — | not ported (`byj-05c5`) |
| `components/clj-llm` `{predict,predictor,signature,prompt,schema,chain_of_thought}.clj` | `design/dspy-programming-model-proposal.md` | RFC-005 | ported |
| `components/clj-llm` `{llm,providers,bedrock,claude_code}.clj` | `design/login-auth-methods.md` | RFC-006 | ported; Bedrock through the aws CLI (divergence `bedrock-via-cli`) |
| `components/clj-llm` `{sse,sse_flow,sse_publisher,http_flow}.clj` | `session-channel.md` | RFC-006 | differently: only the claude CLI streams (divergence `no-streaming`) |
| `components/clj-llm` `{usage,catalog,catalog_store,catalog_fetch}.clj` | `core/usage.md` | RFC-025 (`brainyard.cost`) | ported: cost from what the provider reports, else the price table |
| `components/clj-llm` `{evaluate,optimize}.clj`, `common/{programs,predictions,predictor_agent,user_predictors}.clj` | `design/predictor-agent-design.md` | RFC-021 | ported: datasets, measurement, two optimizers; predictor agent `byj-05c5`, more optimizers `byj-gly.121` |
| `components/clj-llm` `oauth.clj`, `components/clj-oauth`, `common/{auth,auth_agent,auth_commands}.clj` | `design/oauth.md`, `design/login-auth-methods.md` | — | not ported: providers read keys from the environment, the CLIs keep their own logins (below) |
| `components/effect` | `design/functional-effect-system.md` | RFC-009 | differently: ebb, not missionary |
| `core/{context,context_budget}.clj`, `common/context_compaction.clj` | `design/compaction.md`, `design/context-management.md`, `reference/CONTEXT-MANAGEMENT.md` | RFC-014 | ported |
| `common/cache.clj`, `core/system_info.clj` | `design/prompt-cache-arrangement.md` | RFC-015 | ported; the zones are RFC-015's, the clock in user-context; behind `claude -p` the turn's zones go on stdin (divergence `claude-cli-turn-zones-on-stdin`) |
| `common/previous_turns.clj` | — | RFC-004 (`brainyard.history`) | ported |
| `common/{workflow,workflow_agent,plan,plan_agent,exec,exec_agent,todo,todo_agent,doc}.clj` | `design/{workflow,plan,exec,todo}-agent-design.md` | RFC-022, RFC-023, RFC-076 | differently: the chain is a workflow tree with a checklist on disk; brainyard's workflow substrate is `byj-05c5` |
| `common/{fsm,state_machine_agent}.clj` | `design/state-machine-design.md`, `design/state-machine-agent-design.md` | — | not ported: a session is a behaviour tree (RFC-002); `byj-05c5` |
| `common/{evoharness_agent,evoharness_commands}.clj` | `design/evoharness-agent-design.md` | RFC-071 | differently: a better loop is a proposal a clone of the agent measures |

### Tools, permission and hooks

| brainyard | design docs | here | how |
|---|---|---|---|
| `core/{tool,proc}.clj`, `common/{tools,tool_agent,user_tools,def_store}.clj` | `core/tool.md`, `specs/tool-system.md`, `design/tool-agent-design.md` | RFC-007, RFC-010 | ported; user tools have Tool Lisp bodies |
| `components/clj-sandbox`, `common/{code_eval,sandbox_bindings,sandbox_meta,nrepl_bindings}.clj` | `reference/SANDBOX.md`, `reference/SANDBOX-BINDINGS.md`, `design/dual-action-channel-discussion.md`, `design/sandbox-surface-and-macros-design.md` | RFC-010 | differently: no code channel; `tool$run` composes tools (divergence `tool-only-signature`) |
| `common/tool_permission.clj`, `components/os-sandbox` | `sandboxing.md`, `specs/permission.md`, `design/tool-permission-gate-design.md` | RFC-012 | ported; gates on effects too (divergence `permission-by-effects`); macOS only, as brainyard's |
| `core/hooks.clj`, `common/{user_hooks,hook_agent,loop_guard_hook}.clj` | `design/event-bus-and-reactor.md` | RFC-011 | ported; hooks are written with `hook$*` commands, not a hook agent; the tool-cache gate is `byj-dwx` |
| `common/{events,reactor,event_agent,trace}.clj` | `design/event-agent-design.md`, `design/event-bus-and-reactor.md` | RFC-026 | events ported; user-defined events and reactions are `byj-gly.329` |
| `agent/mcp/{client,commands,integration,permission}.clj`, `common/mcp_agent.clj` | `design/mcp-agent-design.md` | RFC-024 | ported for stdio; HTTP and OAuth servers through `mcp-remote`; the MCP gate is the effects gate (divergence `mcp-asks-through-the-effects-gate`); no call proxy (divergence `mcp-has-no-call-proxy`) |
| `common/{schedule,schedule_agent}.clj` | `design/schedule-agent-design.md` | `brainyard.schedule` | ported, as commands, not an agent; a due job is a turn of the session that made it (divergence `schedule-fires-into-the-session`) |

### Sessions, agents and memory

| brainyard | design docs | here | how |
|---|---|---|---|
| `core/session.clj`, `components/agent-tui-persist` | `tui/persistence.md`, `tui/pause-resume.md` | RFC-016 | ported; sessions kept in the home |
| `core/{config,feature,env_files}.clj`, `common/{config,config_agent}.clj` | `core/config.md`, `specs/configuration.md`, `design/{env-files,feature-flags,environment-scoping}-design.md` | RFC-013 | ported; the config agent is `config$*` commands; no per-agent `.env` and no session layer (`byj-xhyx`) |
| `common/{agent_roster,user_agents,delegation_use,meta_agent,edit_agent,explore_agent}.clj` | `design/agent-lifecycle-management.md`, `design/meta-agent-design.md`, `design/edit-agent-design.md`, `design/explore-agent-design.md` | RFC-018 | ported: agents as data (`resources/brainyard/agents/`); the specialists below are `byj-05c5` |
| `agent/task/{commands,executor,format,manager,persist,protocol}.clj`, `common/{background,auto_notify}.clj` | `core/task.md`, `specs/task-manager.md`, `reference/TASK-MGMT.md` | RFC-019 | ported; five of brainyard's job types are not offered, as brainyard's own commands do not offer them; no deflect step (`byj-xhyx`) |
| `core/memory.clj`, `components/memory`, `common/{memory_agent,project_memory}.clj` | `core/memory.md`, `design/memory-agent-design.md`, `design/context-graph-memory-design.md`, `design/project-memory.md` | RFC-020, RFC-042 | differently: an external store behind commands; a turn is told only which memories may bear on it |
| `common/{skills,skill_agent,skill_distill,skill_refine,skill_watch,self_improve_nudge}.clj` | `design/skills.md`, `design/self-improve-design.md`, `design/skill-agent-design.md` | RFC-017 | ported |
| `core/projects.clj` | `design/project-registry.md` | RFC-074 | ported |
| `common/{trajectory,trajectory_export,trace}.clj`, `components/{mulog,analytics}`, `common/analytics_commands.clj` | `design/observability.md`, `design/analytics.md` | RFC-025, RFC-026 | ported |
| `common/{init,init_agent,boot}.clj`, `components/env-detect` | `design/init-agent-design.md`, `design/bootstrapping-design.md` | RFC-040 | differently: AGENTS.md and beads, not BRAINYARD.md |
| `common/acp_agent.clj` (`:claude-code`) | `design/acp-agent-management.md` | RFC-039 | differently: Claude Code driven in tmux (divergence `claude-agent-in-tmux`) |
| `components/{acp,acp-client}`, `common/{acp_agent,acp_commands}.clj` (other agents), `bases/acp-stub-agent` | `design/acp-design.md`, `design/acp-client-adapter-notes.md`, `design/acp-agent-redesign-boundary.md` | RFC-053 | differently: byj is an ACP *agent* (`byj acp`, divergence `an-agent-sdk`); byj driving other agents over ACP is not scheduled |
| `components/{a2a,a2a-client,a2a-server}`, `common/{a2a,a2a_agent,a2a_serve}.clj`, `core/remote_agent.clj` | `design/a2a-design.md` | RFC-031, RFC-070 | not byj's |

### The interface

| brainyard | design docs | here | how |
|---|---|---|---|
| `bases/agent-tui`, `components/display-block`, `agent/tui/{ansi,format,terminal_caps}.clj`, `core/queue.clj` | `tui/architecture.md`, `tui/renderer.md`, `specs/tui.md`, `reference/INPUT-QUEUE.md`, `design/scrollback-search-design.md`, `design/tui-menu-design.md` | RFC-027, RFC-028 | ported for Mode A, with glimmer |
| `components/agent-tui-tmux` (Mode B side panes, popup) | `tui/architecture.md` | RFC-028 | not ported (`byj-xhyx`) |
| `components/ask-channel` | `design/ask-attach-channel.md`, `design/session-channel-extensions.md` | RFC-031 | ported, through libc |
| `components/web-share` | `web-sharing.md` | RFC-027 (`brainyard.web-share`) | ported |
| `common/commands.clj` | — | RFC-004 | ported |
| `common/artifacts.clj` (Live Artifacts) | `design/artifacts.md` | RFC-017 | not ported: a loaded skill does not stay into later turns (`byj-2qb`) |
| `common/artifact.clj` (charts, UI layouts) | `design/artifacts.md` | — | not ported, not scheduled |
| `bases/playground-server` | `design/playground-design.md` | RFC-070 | not byj's |
| `components/{aws-client,clj-http-native,util}` | — | Substitutions | replaced |
| `components/clj-nrepl` | `design/clj-nrepl-eval.md` | — | not ported: the dev image uses jolt's nREPL (AGENTS.md); no agent-facing nREPL |

**Not ported, not scheduled** — file a bead before starting any: the RLM
agent (`common/{rlm,rlm_agent}.clj`), TSF (`common/{tsf_agent,tsf_commands}.clj`),
scripts (`common/{script_agent,script_bridge,scripts}.clj`), RAG
(`common/{rag_agent,rag_commands}.clj`), debug (`common/debug_agent.clj`),
usage guides and the nudges (`core/usage.clj`,
`common/{usage_guides,usage_nudge,procedure_nudge,procedure_seed}.clj`),
the `feature$*` commands (`common/feature_commands.clj`; the features
themselves are RFC-013's), the `time$*` tools (`core/timeutil.clj`), the
execution-backend seam (`core/exec_backend.clj`), the dossier write guard
(`common/guard.clj`), the query, chart, email, Slack and AWS commands
(`common/query_commands.clj`, `common/chart_commands.clj`,
`common/email_commands.clj`, `common/slack_commands.clj`,
`common/aws_commands.clj`), chat gateways (`common/gateway.clj`), login and
OAuth, and byj driving other agents over ACP.

## Invariants

| invariant | enforced by |
|---|---|
| Every part of brainyard's `components/` and `bases/`, and of `components/agent`'s `core`, `common`, `task` and `mcp`, is named in a row or in "Not ported, not scheduled". | Not enforced. Redo with `ls` of those folders against this RFC when brainyard moves past `b9a74b3`. |
| A part ported or ported differently names the RFC that specifies it; a difference is a divergence. | `divergences-test` checks the record is consistent; nothing detects an unrecorded one. |
| A part not ported that is to be ported names an open bead, in Known gaps. | `dev/spec-beads.sh`, by hand |

## Known gaps

- brainyard's specialist agents — eval, research, router, predictor agent —
  and its workflow and state-machine substrate are not ported, nor is it
  recorded why not (`byj-05c5`).
- No per-agent `.env`, no session config layer, no deflect step before a
  task parks, and no tmux Mode B: differences still to be recorded as
  divergences, or ported (`byj-xhyx`).
- User-defined events, reactions and watches (`byj-gly.329`, deferred).
- The tool-result cache gate and its cache (`byj-dwx`).
- Live Artifacts: a loaded skill pinned into later turns (`byj-2qb`).
- Ensemble, knn few-shot and instruction-proposal optimizers (`byj-gly.121`).
