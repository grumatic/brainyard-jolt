// Copyright (c) 2026 Grumatic, Inc. and byj contributors
// SPDX-License-Identifier: MIT

// The TypeScript SDK against a real `byj acp` (RFC-053, byj-g5n.6). No model
// is spent: byj runs `-p mock -m script:FILE`, a scripted mock. byj is this
// checkout (`jolt -m brainyard.main`) unless BYJ_BIN names a binary.
import { test } from "node:test";
import assert from "node:assert/strict";
import { existsSync, mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { execFileSync, spawn } from "node:child_process";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { chmodSync } from "node:fs";
import { ByjClient, ByjVersionError, query, tool, type ClientOptions, type Message } from "../src/index.js";

const repo = fileURLToPath(new URL("../../../../", import.meta.url));
const byj: ClientOptions = process.env.BYJ_BIN
  ? { byjPath: process.env.BYJ_BIN }
  : { byjPath: "jolt", byjArgs: ["-m", "brainyard.main"], processCwd: repo };

/** A project with a scripted mock (`-m script:FILE`): each reply an EDN map. */
function project(replies: string[], files: Record<string, string> = {}) {
  const dir = mkdtempSync(join(tmpdir(), "byj-sdk-ts-"));
  for (const [f, text] of Object.entries(files)) writeFileSync(join(dir, f), text);
  const script = join(dir, "replies.edn");
  writeFileSync(script, `[${replies.join("\n")}]`);
  return { cwd: dir, provider: "mock", model: `script:${script}`,
           config: { "builtin-agents?": false, "memory?": false, "memory-hint?": false } };
}

const collect = async (it: AsyncIterable<Message>) => { const out: Message[] = []; for await (const m of it) out.push(m); return out; };

test("query streams a turn and ends with its result", async () => {
  const p = project([
    `{:reasoning "r" :tool-calls [{:tool-name "read-file" :tool-args {:path "notes.md"}}] :answer ""}`,
    `{:reasoning "r" :tool-calls [] :answer "the notes say hi" :goal-achieved true}`,
  ], { "notes.md": "hi" });
  const ms = await collect(query({ prompt: "what do the notes say?", options: { ...byj, ...p } }));
  const call = ms.find((m) => m.type === "toolCall");
  const done = ms.find((m) => m.type === "toolResult");
  assert.ok(call && call.type === "toolCall" && call.kind === "read" && call.title.startsWith("read-file notes.md"));
  assert.ok(done && done.type === "toolResult" && done.status === "completed" && done.output.includes("hi"));
  assert.ok(ms.some((m) => m.type === "text" && m.text === "the notes say hi"));
  const r = ms.at(-1)!;
  assert.equal(r.type, "result");
  if (r.type !== "result") return;
  assert.equal(r.isError, false);
  assert.equal(r.stopReason, "end_turn");
  assert.equal(r.answer, "the notes say hi");
  assert.equal(typeof r.iterations, "number");
});

test("a tool of the application's is called, after canUseTool allows it", async () => {
  const p = project([
    `{:reasoning "r" :tool-calls [{:tool-name "order_lookup" :tool-args {:id "1042"}}] :answer ""}`,
    `{:reasoning "r" :tool-calls [] :answer "refunded" :goal-achieved true}`,
  ]);
  const calls: unknown[] = [];
  const asked: string[] = [];
  const lookup = tool("order_lookup", "An order by its id",
    { type: "object", properties: { id: { type: "string", description: "the order id" } }, required: ["id"] },
    async (args: { id: string }) => { calls.push(args); return { id: args.id, status: "refunded" }; });
  const ms = await collect(query({
    prompt: "why was 1042 refunded?",
    options: { ...byj, ...p, tools: [lookup], permissionMode: "ask-each-time",
               config: { ...p.config, "tool-ask-effects": ["sdk/call"] },
               canUseTool: (req) => { asked.push(req.title); return { behavior: "allow" }; } },
  }));
  assert.deepEqual(calls, [{ id: "1042" }]);
  assert.deepEqual(asked, ["order_lookup"]);
  assert.ok(ms.some((m) => m.type === "permission" && m.by === "callback" && m.decision.behavior === "allow"));
  const r = ms.at(-1)!;
  assert.ok(r.type === "result" && r.answer === "refunded");
});

test("with no canUseTool, a prompt is refused and said so", async () => {
  const p = project([
    `{:reasoning "r" :tool-calls [{:tool-name "read-file" :tool-args {:path "a.md"}}] :answer ""}`,
    `{:reasoning "r" :tool-calls [] :answer "could not read it"}`,
  ], { "a.md": "A" });
  const ms = await collect(query({
    prompt: "read a",
    options: { ...byj, ...p, permissionMode: "ask-each-time", config: { ...p.config, "tool-ask-effects": ["fs/read"] } },
  }));
  assert.ok(ms.some((m) => m.type === "permission" && m.by === "none" && m.decision.behavior === "deny"));
  assert.ok(ms.some((m) => m.type === "toolResult" && m.output.includes("denied")));
});

test("a hook blocks a call", async () => {
  const p = project([
    `{:reasoning "r" :tool-calls [{:tool-name "bash" :tool-args {:command "touch made-it"}}] :answer ""}`,
    `{:reasoning "r" :tool-calls [] :answer "done"}`,
  ]);
  const seen: string[] = [];
  await collect(query({
    prompt: "make it",
    options: { ...byj, ...p, permissionMode: "auto-approve",
               hooks: [{ event: "agent.session/created", handler: () => { seen.push("created"); } },
                       { event: "agent.tool-use/pre", tool: "bash",
                         handler: (payload) => { seen.push(payload["tool-name"]); return { block: "no shell here" }; } }] },
  }));
  assert.deepEqual(seen, ["created", "bash"], "a hook on the session's opening is answered too");
  assert.equal(existsSync(join(p.cwd, "made-it")), false);
});

test("what the session says beside its answer is a notice, not text (byj-tc7)", async () => {
  const p = project([]);
  const ms = await collect(query({ prompt: "/usage", options: { ...byj, ...p, commands: true } }));
  const notice = ms.find((m) => m.type === "notice");
  assert.ok(notice && notice.type === "notice" && notice.kind === "info" && notice.text.includes("turn(s)"), JSON.stringify(ms));
  assert.ok(!ms.some((m) => m.type === "text"), "none of it is the answer's text");
});

test("a client holds sessions: events, a cancel, a mode, predict", async () => {
  const client = await ByjClient.start(byj);
  try {
    assert.equal(client.agentInfo?.name, "byj");
    const p = project([`{:reasoning "r" :tool-calls [{:tool-name "bash" :tool-args {:command "sleep 30"}}] :answer ""}`]);
    const s = await client.newSession({ ...p, permissionMode: "auto-approve", events: ["session.turn/start", "session.turn/end"] });
    assert.ok(s.modes.some((m) => m.id === "ask-each-time"));
    const ms: Message[] = [];
    const running = (async () => { for await (const m of s.prompt("wait")) { ms.push(m); if (m.type === "toolCall") s.cancel(); } })();
    await running;
    const r = ms.at(-1)!;
    assert.ok(r.type === "result" && r.stopReason === "cancelled", JSON.stringify(r));
    assert.ok(ms.some((m) => m.type === "event" && m.event === "session.turn/start"));
    await s.setPermissionMode("deny-by-default");

    const q = project([`{:reasoning "a charge twice is billing" :category "billing"}`]);
    const out = await client.predict({
      cwd: q.cwd, provider: "mock", model: q.model,
      signature: { instructions: "Classify the ticket.",
                   inputs: [{ name: "ticket", description: "the ticket" }],
                   outputs: [{ name: "category", schema: { enum: ["billing", "bug", "other"] } }] },
      inputs: { ticket: "I was charged twice" },
    });
    assert.equal(out.outputs.category, "billing");
    assert.equal(out.predictorId, "user/inline");
  } finally {
    await client.close();
  }
});

test("a session is loaded with its history", async () => {
  const p = project([`{:reasoning "r" :tool-calls [] :answer "first answer" :goal-achieved true}`]);
  const one = await ByjClient.start(byj);
  const s = await one.newSession(p);
  assert.deepEqual(s.lm, { provider: "mock", model: p.model, label: `mock/${p.model}` }, "the model it runs on (byj-66y)");
  await s.run("first question");
  await one.close();
  const two = await ByjClient.start(byj);
  try {
    const history: Message[] = [];
    await two.loadSession(s.id, p, (m) => history.push(m));
    assert.ok(history.some((m) => m.type === "user" && m.text === "first question"));
    assert.ok(history.some((m) => m.type === "text" && m.text === "first answer"));
  } finally {
    await two.close();
  }
});

test("a byj with no acp is refused before it is started, and spends nothing", async () => {
  // an older byj takes `acp` for a question; its help is what it answers to -h
  const dir = mkdtempSync(join(tmpdir(), "byj-old-"));
  const old = join(dir, "byj");
  const asked = join(dir, "asked");
  writeFileSync(old, `#!/bin/sh\ncase "$*" in *-h*) echo "NAME:"; echo " byj - brainyard's agent runtime";; *) touch ${asked};; esac\n`);
  chmodSync(old, 0o755);
  await assert.rejects(ByjClient.start({ byjPath: old }), (e: Error) =>
    e instanceof ByjVersionError && /no `acp` command/.test(e.message));
  assert.equal(existsSync(asked), false, "it was never run as an agent");
  await assert.rejects(ByjClient.start({ byjPath: join(dir, "nothing-here") }), /no .* to run/);
});

test("an answer is given back as the data asked for", async () => {
  const p = project([
    `{:reasoning "r" :tool-calls [] :answer "Order 1042 was charged twice and refunded." :goal-achieved true}`,
    `{:reasoning "r" :order "1042" :refunded true}`,
  ]);
  const ms = await collect(query({
    prompt: "what happened to 1042?",
    options: { ...byj, ...p, outputSchema: { type: "object", properties: { order: { type: "string" }, refunded: { type: "boolean" } },
                                             required: ["order", "refunded"] } },
  }));
  const r = ms.at(-1)!;
  assert.ok(r.type === "result");
  if (r.type !== "result") return;
  assert.deepEqual(r.structuredOutput, { order: "1042", refunded: true });
  assert.equal(r.answer, "Order 1042 was charged twice and refunded.");
});

test("a live session it did not start: listed, asked, watched", async () => {
  const dir = mkdtempSync(join(tmpdir(), "byj-live-"));
  // a headless session of the project, as byj-a2a starts one (RFC-031)
  const argv = process.env.BYJ_BIN ? [process.env.BYJ_BIN] : ["jolt", "-m", "brainyard.main"];
  const served = spawn(argv[0], [...argv.slice(1), "-C", dir, "run", "--serve", "-p", "mock", "--label", "worker"],
                       { cwd: process.env.BYJ_BIN ? dir : repo, stdio: ["ignore", "pipe", "inherit"] });
  await new Promise<void>((resolve, reject) => {
    served.stdout.on("data", (d) => { if (String(d).includes("serving session")) resolve(); });
    served.on("exit", (code) => reject(new Error(`byj run --serve ended (${code})`)));
  });
  const client = await ByjClient.start(byj);
  try {
    const rows = await client.live.list(dir);
    assert.equal(rows.length, 1);
    assert.equal(rows[0].label, "worker");
    const seen: string[] = [];
    const w = await client.live.attach(dir, "worker", (e) => seen.push(e.event), { events: ["session.turn/start", "session.turn/end"] });
    const r = await client.live.ask(dir, "worker", "how far along?");
    assert.match(r.answer, /how far along\?/);
    for (let i = 0; i < 100 && seen.length < 2; i++) await new Promise((res) => setTimeout(res, 20));
    assert.deepEqual(seen, ["session.turn/start", "session.turn/end"]);
    await w.detach();
  } finally {
    await client.close();
    served.kill("SIGINT");
    await new Promise((res) => served.on("exit", res));
  }
});

test("a live session is sent a turn without waiting: queued at once, its answer followed by attach", async () => {
  const dir = mkdtempSync(join(tmpdir(), "byj-live-send-"));
  const argv = process.env.BYJ_BIN ? [process.env.BYJ_BIN] : ["jolt", "-m", "brainyard.main"];
  const served = spawn(argv[0], [...argv.slice(1), "-C", dir, "run", "--serve", "-p", "mock", "--label", "worker"],
                       { cwd: process.env.BYJ_BIN ? dir : repo, stdio: ["ignore", "pipe", "inherit"] });
  await new Promise<void>((resolve, reject) => {
    served.stdout.on("data", (d) => { if (String(d).includes("serving session")) resolve(); });
    served.on("exit", (code) => reject(new Error(`byj run --serve ended (${code})`)));
  });
  const client = await ByjClient.start(byj);
  try {
    const seen: string[] = [];
    const w = await client.live.attach(dir, "worker", (e) => seen.push(e.event), { events: ["session.turn/start", "session.turn/end"] });
    const r = await client.live.send(dir, "worker", "carry on", { from: { name: "the scheduler", role: "ops" } });
    assert.equal(r.queued, true);
    assert.ok(r.sessionId);
    for (let i = 0; i < 200 && seen.length < 2; i++) await new Promise((res) => setTimeout(res, 20));
    assert.deepEqual(seen, ["session.turn/start", "session.turn/end"]);
    await assert.rejects(client.live.send(dir, "worker", "  "), /empty text/);
    await w.detach();
  } finally {
    await client.close();
    served.kill("SIGINT");
    await new Promise((res) => served.on("exit", res));
  }
});

test("a leader's team is driven by its client: opened, a member started, work handed, read, closed, resumed", async () => {
  const p = project([]);
  const client = await ByjClient.start(byj);
  try {
    const leader = await client.newSession({ ...p, config: { ...p.config, "team-spawn-timeout-ms": 90000 } });
    const t = await client.team.create(leader.id, "Inbox");
    assert.match(t.team, /^inbox-/);
    await assert.rejects(client.team.create(leader.id), /already leads team/);
    const m = await client.team.spawn(leader.id, "mail", { provider: "mock" });
    assert.equal(m.name, "mail");
    assert.equal((await client.team.status(leader.id)).members.map((x: any) => x.name).join(), "mail");
    const a = await client.team.assign(leader.id, "count the files", { member: "mail" });
    assert.equal(a.member, "mail");
    let done: any;
    for (let i = 0; i < 600; i++) {
      done = ((await client.team.status(leader.id)).assignments ?? [])[0];
      if (done?.status === "completed") break;
      await new Promise((res) => setTimeout(res, 50));
    }
    assert.equal(done?.status, "completed");
    assert.match(String(done.answer), /count the files/);
    assert.deepEqual((await client.team.close(leader.id, "mail")).closed, ["mail"]);
    assert.equal((await client.team.status(leader.id)).members.length, 0);
    await assert.rejects(client.team.assign(leader.id, "q", { member: "mail" }));
    assert.deepEqual((await client.team.resume(leader.id, "mail")).resumed, ["mail"]);
    assert.equal((await client.team.status(leader.id)).members[0].name, "mail");
    await client.team.close(leader.id);
    await assert.rejects(client.team.status("nobody"));
    await leader.close();
  } finally {
    await client.close();
  }
});

test("a session is forked: its history, a new id, the original left as it was", async () => {
  const p = project([`{:reasoning "r" :tool-calls [] :answer "first answer" :goal-achieved true}`]);
  const client = await ByjClient.start(byj);
  try {
    const one = await client.newSession(p);
    await one.run("first question");
    await one.close();
    const history: Message[] = [];
    const two = await client.forkSession(one.id, p, (m) => history.push(m));
    assert.notEqual(two.id, one.id);
    assert.ok(history.some((m) => m.type === "user" && m.text === "first question"));
    await two.close();
    // the original is still there to load, as it was
    const again: Message[] = [];
    const three = await client.loadSession(one.id, p, (m) => again.push(m));
    assert.equal(again.filter((m) => m.type === "user").length, 1);
    await three.close();
  } finally {
    await client.close();
  }
});

test("a session's turns are listed, taken back and forked before (RFC-069)", async () => {
  const p = project([
    `{:reasoning "r" :tool-calls [{:tool-name "bash" :tool-args {:command "echo a > a.txt"}}] :answer ""}`,
    `{:reasoning "r" :tool-calls [] :answer "wrote a" :goal-achieved true}`,
    `{:reasoning "r" :tool-calls [{:tool-name "bash" :tool-args {:command "echo b > b.txt"}}] :answer ""}`,
    `{:reasoning "r" :tool-calls [] :answer "wrote b" :goal-achieved true}`,
  ], { "notes.md": "the notes\n" });
  const git = (...a: string[]) => execFileSync("git", a, { cwd: p.cwd, encoding: "utf8" }).trim();
  git("init", "-q"); git("add", "-A"); git("-c", "user.name=t", "-c", "user.email=t@x.invalid", "commit", "-q", "-m", "first");
  const client = await ByjClient.start(byj);
  try {
    const s = await client.newSession({ ...p, permissionMode: "auto-approve" });
    const r1 = await s.run("write a");
    assert.equal(r1.turn, 1);
    assert.equal(r1.filesChanged, 1);
    assert.equal(r1.checkpoint?.ref, `refs/byj/turns/${s.id}/1`);
    await s.run("write b");
    const ts = await s.turns();
    assert.deepEqual(ts.map((t) => [t.turn, t.files]), [[1, ["a.txt"]], [2, ["b.txt"]]]);
    assert.match((await s.diff(1)).diff, /\+a/);
    const back = await s.rewind(2);
    assert.deepEqual([back.kind, back.files], ["rewind", ["b.txt"]]);
    assert.equal(existsSync(join(p.cwd, "b.txt")), false);
    assert.deepEqual((await s.undoRewind()).files, ["b.txt"]);
    assert.deepEqual((await s.undoTurn(1)).files, ["a.txt"]);
    await assert.rejects(s.rewind(9), /not kept/);
    await s.close();
    const f = await client.forkSession(s.id, p, undefined, { beforeTurn: 2 });
    // back as turn 2 began: a.txt, which undoTurn(1) took away, and no b.txt
    assert.deepEqual(f.fork && [f.fork.from, f.fork.beforeTurn, f.fork.files], [s.id, 2, ["a.txt", "b.txt"]]);
    assert.equal(existsSync(join(p.cwd, "a.txt")), true);
    assert.equal(existsSync(join(p.cwd, "b.txt")), false);
    await f.close();
    // into a worktree of its own: the project's files left as they are
    writeFileSync(join(p.cwd, "b.txt"), "b\n");
    const w = await client.forkSession(s.id, p, undefined, { beforeTurn: 2, worktree: { branch: "try-again" } });
    assert.equal(w.fork?.worktree?.branch, "try-again");
    assert.equal(w.fork?.files, undefined);
    assert.equal(readFileSync(join(w.fork!.worktree!.cwd, "a.txt"), "utf8"), "a\n");
    assert.equal(existsSync(join(w.fork!.worktree!.cwd, "b.txt")), false);
    assert.equal(existsSync(join(p.cwd, "b.txt")), true);
    await w.close();
    // a new session in a worktree of its own, no fork: a clean checkout of HEAD
    const n = await client.newSession(p, { worktree: { branch: "fresh" } });
    assert.deepEqual([n.worktree?.branch, n.worktree?.created, n.fork], ["fresh", true, undefined]);
    assert.equal(readFileSync(join(n.worktree!.cwd, "notes.md"), "utf8"), "the notes\n");
    assert.equal(existsSync(join(n.worktree!.cwd, "b.txt")), false);
    await n.close();
  } finally {
    await client.close();
  }
});
