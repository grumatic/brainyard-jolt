# Copyright (c) 2026 Grumatic, Inc. and byj contributors
# SPDX-License-Identifier: MIT
"""byj as a Harbor agent, reached only by `byj acp` (RFC-077).

Harbor (harborframework.com) runs Terminal-Bench and SWE-bench Verified,
each task in its own container, and grades the work with the task's own
tests. Its generic ACP agent drives any Agent Client Protocol agent; this
is that agent with byj's build and its provider settled:

    harbor run -d terminal-bench/terminal-bench-2-1 \
      -a byj_agent:ByjAgent -m anthropic/claude-sonnet-5-5 \
      --ak byj_bin=target/byj-linux-amd64          # or --ak release=v0.3.22

with `dev/bench` on PYTHONPATH (dev/bench.sh does both). `-m` is
`<provider>/<model>`, byj's `-p` and `-m`; `mock` alone is the scripted
provider, which spends nothing.

What it adds to Harbor's AcpAgent:
- the build: `byj_bin`, a Linux build on this machine, uploaded into the
  task's container; or `release`, a tag whose Linux binary the container
  fetches and checks against the release's SHA256SUMS.
- the provider's credentials, read from this machine's environment as
  each command runs and passed by name: never in a kwarg, so never in the
  job's config.json, which a workflow uploads.
- `agent-client-protocol` held below 1.0 in the runner's venv: Harbor
  0.27.0's acp_runner imports `text_block`, which 1.0.0 removed, and
  installs the package unpinned (RFC-077 "Measurements").
"""

from __future__ import annotations

import json
import os
import urllib.request
from pathlib import Path
from typing import Any

from pydantic import Field

from harbor.agents.installed.acp import AcpAgent, AcpOptions
from harbor.environments.base import BaseEnvironment

REPO = "grumatic/brainyard-jolt"
REMOTE_BIN = "/opt/byj/bin/byj"
ACP_PIN = "agent-client-protocol>=0.12,<1"

# What byj's Linux build loads at run time and a slim task image may lack:
# ncurses and libcrypto (without them it stops at start with "required
# native library not found"), and git, which its turns keep their
# checkpoints in (RFC-069). glibc only: byj does not run on musl.
BYJ_LIBS = """
set -eu
if command -v apt-get >/dev/null 2>&1; then
  apt-get update -qq
  apt-get install -y -qq libncursesw6 git ca-certificates
  apt-get install -y -qq libssl3 || apt-get install -y -qq libssl1.1
elif command -v dnf >/dev/null 2>&1; then
  dnf install -y ncurses-libs openssl-libs git
elif command -v yum >/dev/null 2>&1; then
  yum install -y ncurses-libs openssl-libs git
else
  echo "byj: no apt-get, dnf or yum here to install ncurses and libssl" >&2
  exit 1
fi
""".strip()

# The environment each provider reads its credentials from (RFC-006).
PROVIDER_ENV = {
    "anthropic": ["ANTHROPIC_API_KEY", "ANTHROPIC_BASE_URL"],
    "openai": ["OPENAI_API_KEY", "OPENAI_BASE_URL"],
    "openrouter": ["OPENROUTER_API_KEY"],
    "bedrock": [
        "AWS_ACCESS_KEY_ID",
        "AWS_SECRET_ACCESS_KEY",
        "AWS_SESSION_TOKEN",
        "AWS_REGION",
        "AWS_DEFAULT_REGION",
        "AWS_BEARER_TOKEN_BEDROCK",
    ],
    "mock": [],
}


def _provider_and_model(model_name: str | None) -> tuple[str, str | None]:
    """`anthropic/claude-sonnet-5-5` -> ("anthropic", "claude-sonnet-5-5");
    `mock` -> ("mock", None)."""
    if not model_name:
        raise ValueError("byj needs -m <provider>/<model>, or -m mock")
    provider, _, model = model_name.partition("/")
    if provider not in PROVIDER_ENV:
        raise ValueError(
            f"byj provider {provider!r} is not one this adapter passes credentials"
            f" for: {', '.join(sorted(PROVIDER_ENV))}"
        )
    return provider, (model or None)


def _release_sha256(tag: str, asset: str) -> str:
    url = f"https://github.com/{REPO}/releases/download/{tag}/SHA256SUMS"
    with urllib.request.urlopen(url, timeout=30) as r:
        for line in r.read().decode().splitlines():
            parts = line.split()
            if len(parts) == 2 and parts[1].lstrip("*") == asset:
                return parts[0]
    raise ValueError(f"{asset} is not in {url}")


class ByjOptions(AcpOptions):
    byj_bin: str | None = Field(
        default=None, description="A Linux build of byj on this machine, uploaded into the container."
    )
    release: str | None = Field(
        default=None, description="A byj release tag whose linux-amd64 binary the container fetches."
    )
    permission: str = Field(
        default="auto-approve", description="byj's --permission-mode (RFC-012)."
    )
    byj_args: str | list[str] | None = Field(
        default=None, description="More arguments for byj acp."
    )


class ByjAgent(AcpAgent):
    options_model = ByjOptions

    def __init__(
        self,
        *args: Any,
        byj_bin: str | None = None,
        release: str | None = None,
        permission: str = "auto-approve",
        byj_args: str | list[str] | None = None,
        **kwargs: Any,
    ):
        if (byj_bin is None) == (release is None):
            raise ValueError("give byj one of byj_bin=PATH or release=TAG")
        # Harbor passes -m as model_name; it is ours to read first
        provider, model = _provider_and_model(kwargs.get("model_name"))
        argv = ["acp", "-p", provider, "--permission-mode", permission]
        if model:
            argv += ["-m", model]
        if isinstance(byj_args, str):
            argv += byj_args.split()
        elif byj_args:
            argv += list(byj_args)

        if byj_bin is not None:
            self._byj_bin = Path(byj_bin).resolve()
            if not self._byj_bin.is_file():
                raise ValueError(f"byj_bin {self._byj_bin} is not a file")
            version = "local"
            distribution = {"local": {"cmd": REMOTE_BIN, "args": argv}}
        else:
            self._byj_bin = None
            v = release.removeprefix("v")
            asset = f"byj-{v}-linux-amd64"
            distribution = {
                "binary": {
                    "linux-x86_64": {
                        "archive": f"https://github.com/{REPO}/releases/download/{release}/{asset}",
                        "cmd": "byj",
                        "args": argv,
                        "checksum": "sha256:" + _release_sha256(release, asset),
                    }
                }
            }
            version = v

        self._provider = provider
        entry = {
            "id": "byj",
            "name": "byj",
            "version": version,
            "description": "byj, brainyard's coding agent on jolt, over ACP",
            "repository": f"https://github.com/{REPO}",
            "license": "MIT",
            "distribution": distribution,
        }
        super().__init__(
            *args,
            registry_entry=json.dumps(entry),
            byj_bin=byj_bin,
            release=release,
            permission=permission,
            byj_args=byj_args,
            **kwargs,
        )

    @staticmethod
    def name() -> str:
        return "byj"

    def _build_dependencies_command(self, kind):  # type: ignore[override]
        cmd = super()._build_dependencies_command(kind)
        unpinned = "pip install --python /opt/harbor-acp-venv/bin/python agent-client-protocol\n"
        if unpinned not in cmd:
            raise RuntimeError(
                "Harbor's ACP install step changed: check dev/bench/byj_agent.py's pin"
            )
        return cmd.replace(
            unpinned,
            f"pip install --python /opt/harbor-acp-venv/bin/python '{ACP_PIN}'\n",
        )

    async def install(self, environment: BaseEnvironment) -> None:
        await super().install(environment)
        await self.exec_as_root(
            environment, command=BYJ_LIBS, env={"DEBIAN_FRONTEND": "noninteractive"}
        )
        if self._byj_bin is not None:
            await self.exec_as_root(environment, command=f"mkdir -p {Path(REMOTE_BIN).parent}")
            await environment.upload_file(source_path=self._byj_bin, target_path=REMOTE_BIN)
            await self.exec_as_root(environment, command=f"chmod 0755 {REMOTE_BIN}")

    async def exec_as_agent(self, environment, command, env=None, cwd=None, timeout_sec=None):  # type: ignore[override]
        creds = {
            k: os.environ[k] for k in PROVIDER_ENV[self._provider] if os.environ.get(k)
        }
        env = {**creds, **(env or {})}
        # The model is byj's -m, set at launch. Harbor's runner would also ask
        # for it over ACP and fail, since byj advertises no session model
        # selection yet (byj-79m).
        env.pop("ACP_RUNNER_REQUESTED_MODEL", None)
        return await super().exec_as_agent(
            environment, command, env=env, cwd=cwd, timeout_sec=timeout_sec
        )
