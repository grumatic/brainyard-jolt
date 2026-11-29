# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT
"""A Harbor job's results as one Markdown table (RFC-077).

    python3 dev/bench/summary.py JOB_DIR [--json]

One row per trial: the task, its reward (the task's own tests: 1 resolved,
0 not), why it ended if not by the agent's own end, byj's turn's stop
reason, tokens, cost and the agent's wall time. Then the resolved rate
and the job's totals. A trial that failed for the infrastructure (an
exception before the agent ran) is counted apart: it says nothing about
byj. --json prints the same as data, for a comparison of two jobs.
Reads only the job's files; standard library only.
"""

from __future__ import annotations

import json
import sys
from datetime import datetime
from pathlib import Path

# Exceptions that end a trial before byj could do anything; a trial ending so
# is the infrastructure's failure, never counted against byj.
INFRA = {
    "EnvironmentStartTimeoutError",
    "DockerBuildError",
    "AgentSetupTimeoutError",
    "AgentInstallError",
}


def _secs(span: dict | None) -> float | None:
    if not span or not span.get("started_at") or not span.get("finished_at"):
        return None
    a = datetime.fromisoformat(span["started_at"].replace("Z", "+00:00"))
    b = datetime.fromisoformat(span["finished_at"].replace("Z", "+00:00"))
    return (b - a).total_seconds()


def trial_row(t: dict) -> dict:
    ar = t.get("agent_result") or {}
    acp = (ar.get("metadata") or {}).get("acp") or {}
    exc = (t.get("exception_info") or {}).get("exception_type")
    rewards = (t.get("verifier_result") or {}).get("rewards") or {}
    reward = rewards.get("reward")
    return {
        "task": t.get("task_name", "").split("/", 1)[-1],
        "trial": t.get("trial_name"),
        "reward": reward,
        "exception": exc,
        "infra": exc in INFRA or (exc is not None and t.get("agent_execution") is None),
        "stop": ((acp.get("prompt_response") or {}).get("stopReason")),
        "in": ar.get("n_input_tokens"),
        "cache": ar.get("n_cache_tokens"),
        "out": ar.get("n_output_tokens"),
        "cost": ar.get("cost_usd"),
        "agent_s": _secs(t.get("agent_execution")),
    }


def summarize(job: Path) -> dict:
    rows = []
    for f in sorted(job.glob("*/result.json")):
        rows.append(trial_row(json.loads(f.read_text())))
    scored = [r for r in rows if not r["infra"]]
    resolved = sum(1 for r in scored if (r["reward"] or 0) >= 1)
    total = lambda k: (
        sum(r[k] for r in rows if r[k] is not None)
        if any(r[k] is not None for r in rows)
        else None
    )
    lock = job / "lock.json"
    harbor = json.loads(lock.read_text()).get("harbor", {}).get("version") if lock.exists() else None
    cfg = job / "config.json"
    agents = json.loads(cfg.read_text()).get("agents", []) if cfg.exists() else []
    return {
        "job": job.name,
        "harbor": harbor,
        "model": agents[0].get("model_name") if agents else None,
        "trials": len(rows),
        "scored": len(scored),
        "infra_failures": len(rows) - len(scored),
        "resolved": resolved,
        "resolved_rate": (resolved / len(scored)) if scored else None,
        "tokens_in": total("in"),
        "tokens_cache": total("cache"),
        "tokens_out": total("out"),
        "cost_usd": total("cost"),
        "rows": rows,
    }


def _fmt(v, kind=None) -> str:
    if v is None:
        return "—"
    if kind == "usd":
        return f"${v:.2f}"
    if kind == "s":
        return f"{v:.0f}s"
    if isinstance(v, float):
        return f"{v:g}"
    return str(v)


def markdown(s: dict) -> str:
    rate = "—" if s["resolved_rate"] is None else f"{100 * s['resolved_rate']:.0f}%"
    out = [
        f"### {s['job']}",
        "",
        f"byj on `{s['model']}`, Harbor {s['harbor']}: **{s['resolved']}/{s['scored']} resolved ({rate})**"
        + (f", {s['infra_failures']} not counted (the infrastructure failed)" if s["infra_failures"] else "")
        + f"; tokens in {_fmt(s['tokens_in'])}, cached {_fmt(s['tokens_cache'])}, out {_fmt(s['tokens_out'])}; cost {_fmt(s['cost_usd'], 'usd')}",
        "",
        "| task | reward | ended | stop | in | cached | out | cost | agent |",
        "|---|---|---|---|---|---|---|---|---|",
    ]
    for r in s["rows"]:
        ended = r["exception"] or "—"
        if r["infra"]:
            ended += " (not counted)"
        out.append(
            f"| {r['task']} | {_fmt(r['reward'])} | {ended} | {_fmt(r['stop'])} | {_fmt(r['in'])} "
            f"| {_fmt(r['cache'])} | {_fmt(r['out'])} | {_fmt(r['cost'], 'usd')} | {_fmt(r['agent_s'], 's')} |"
        )
    return "\n".join(out) + "\n"


def main(argv: list[str]) -> int:
    if not argv or argv[0] in ("-h", "--help"):
        print(__doc__)
        return 2
    job = Path(argv[0])
    if not (job / "result.json").exists() and not list(job.glob("*/result.json")):
        print(f"summary: {job} holds no Harbor job", file=sys.stderr)
        return 1
    s = summarize(job)
    print(json.dumps(s, indent=1) if "--json" in argv else markdown(s), end="")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
