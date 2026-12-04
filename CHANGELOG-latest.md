**byj v0.3.23** — a permission ask says what is asked and why, takes ←/→ and gives up after a timeout; workflow stages choose their model and effort and may name a check; effort is set within a session; replies stream from Anthropic, OpenAI-format and Bedrock models; and an agent sees images and reads the web. Full notes in `CHANGELOG.md`.

- **A permission ask says what is asked and why.** The question is several
  lines now: what runs, its arguments, why it asks, and what each answer
  does, with the choices last. With an ask up, ←/→ move between the choices
  as Tab and Shift+Tab do, and a long line wraps under its own text, not
  under the menu marker.
- **A permission ask gives up after a while.** `:permission-ask-timeout-ms`
  (default 120000; 0 waits for ever) counts down in the full-screen
  session, in `byj run`'s terminal line, and for an editor over ACP, whose
  request is withdrawn; each refuses with words that say no one answered.
- **An editor's session answers a member's permission prompt.** A workflow
  stage or team member that an editor's session leads asks that session's
  person, where it was refused with "this session cannot ask a person for
  permission"; a run started in a worktree from an editor could not commit
  under a profile that asks.
- **Workflow roles and stages choose their model and effort.** A role's or
  stage's `:lm` (`provider/model`) and `:effort` in `deps.edn` rule the
  stage's own work, over its role's and over the session's; the master
  judges on its role's. A level a model does not take is said dropped, and
  `byj deps write` refuses a label of no known provider.
- **A workflow stage can name a check.** `:check` in `deps.edn` is a
  command run in the stage's work tree after each turn, held to the
  session's command rules, its exit and last lines kept with the stage. A
  stage whose check failed goes again whatever the judgement, with the
  output in its brief, and one whose check was not run cannot be done.
- **A run gone on in another session leaves its earlier leader its
  members.** Resuming a run in session B took the stage sessions that A
  had started; each stays with the leader its snapshot names.
- **ACP shows a loop's steps as tool calls.** A step's start, progress and
  end, which the full-screen session already drew, reach an editor as a
  tool call in progress, its last 20 progress lines as its content, and a
  delegated stage's own calls and thoughts as it works. An editor saw
  `agent$workflow` pending with nothing in it for as long as a stage ran.
- **ACP no longer shows "Thought: answering" after a turn's last call**,
  and a call that timed out or exited non-zero is sent as failed, live and
  when replayed, where it showed as succeeded.
- **A bash call with no `:timeout` can go to the background.** Its default
  backstop, 120000 ms, ended a slow command (a whole test suite) with every
  process it had started before it could be handed over at 180000 ms. The
  default is now the two thresholds together, and a `:timeout` given holds.
- **A scrolled-back screen offers the bottom.** The rule over the input
  counts the rows below the screen, in yellow, beside a `[ ↓ jump to
  bottom ]` button; a click, or Down, follows the bottom again.
- **`:tool-result-rows` sets how many rows of a tool's result show under
  its call** (default 10, where it was 3).
- **`/config` writes a vector back as it was.** Enter on a writable vector
  key put `["a" "b"]` in the line, and sending it unchanged wrote
  `["[\"a\" \"b\"]"]`; a vector written out is now read as one vector.
- **A session lock whose process number went to another program no longer
  holds the session.** A live process counts as the holder only when it
  started before the lock was taken.
- **An inline session no longer loses a line typed the moment its prompt
  shows.** The prompt is written once the terminal can take a long line,
  where on macOS a line past the terminal driver's limit was dropped with
  its return, and no turn started.
- **A sidecar that ended by itself is not still sharing.** A `/share`
  between its end and its task settling said it was still sharing.
- **`/init` keeps `/exam-kits/` out of the repository.** The exam kits the
  share sidecar's exam-kit agent writes under `.brainyard/` hold hidden
  answers and reference solutions; an existing project gets the line on its
  next `/init`.
- **Effort changes within a session, and the footer shows it.** `/config
  effort high` used to wait for the next session, and a `/model` switch
  dropped the level until then. Now an edit is in force from the next turn,
  a switch keeps the level (where the new model takes one), and the rule
  under the input reads `claude-code/opus · high`.
- **`/effort` sets the effort for this session only.** `/effort high` (or
  `low` … `max`, or `auto` for the model's own default) applies from the
  next turn without touching `config.edn`, and a resumed session keeps it;
  `/effort reset` goes back to the configured level, and `/effort` says
  which level is in use and which levels the model takes.
- **`/config` says what waits for the next session.** A setting read only
  when a session starts — the permission keys, prompt caching, `max-turns`
  and a few more — keeps its value when the file changes, and the editor
  showed only that value, as if the write had not landed. Its row now reads
  `30 → 50 next session`.
- **A project's config snapshots are kept in your home.** `/config` and
  `config$set` copy a project's `config.edn` aside before changing it, into
  `.brainyard/config-snapshots/` beside it, where git saw them as the
  repository's. They are kept in `~/.brainyard/projects/<slug>/` now with
  the rest of what a project's runs leave (`byj project path
  config-snapshots`), and the ones already there move the first time they
  are asked for.
- **Bedrock and OpenAI-format replies stream as prose.** A model that wraps
  its reply in a ```` ```json ```` block — haiku on Bedrock did every time,
  and small local models do — streamed its whole JSON onto the screen, and
  a second call's text appeared under the first's. The fence is now read
  past, and each call's text goes when the next begins.
- **A Claude Code reply no longer streams its JSON raw.** When the model
  wrote a line of prose, or its reply as text, before giving the reply
  through Claude Code's structured output, the screen showed the reply's
  JSON behind the prose, or kept the text's version, sometimes with stray
  markup, until the answer landed; an ACP client could get the answer
  twice. Only the structured reply streams now, once.
- **A streamed reply no longer jumps when it lands.** While a thought or an
  answer streamed, it sat directly under what came before; once said, it
  sits behind a blank row, so everything above moved down a line as each
  one settled. It now streams where it will stay.
- **agent$claude presses Enter once for a short turn.** A line Claude Code
  took too quickly to be seen busy was recognised only after a 2 s wait, by
  then sometimes too late on a busy machine, and Enter was pressed again;
  byj now sees the line in the transcript as soon as it is written.
- **The simulation's tmux server starts with no config file**, as byj's own
  does: your `~/.tmux.conf` plugins no longer run there, nor save its
  sessions into your restore point.
- **A session whose process had just ended is no longer seen as live.**
  byj checks that a session's process is not a zombie (ended, its parent
  not yet waiting for it) with `ps`; a zombie reaped between that and the
  first check left `ps` saying nothing, which counted as alive, so a
  session that had just closed could list as live and hold its lock.
- **The delegation table tells models apart.** A delegation to Claude Code
  or Codex now records the model that did the work and the session's
  permission mode or sandbox, and the table a project can attach (RFC-072)
  lists each worker by them: the same Claude Code worker solved 9 to 20 of
  20 tasks depending on the model and mode behind it. It also shows the
  share of runs the delegation took for done — Claude Code's and Codex's
  supervisor's verdict, the worker's own word for the rest — beside the
  share that merely answered.
- **agent$claude works with Claude Code 2.1.332.** Claude Code began asking,
  on every new session, whether a directory byj gave it with `--add-dir` was
  trusted, and every new delegation waited at that question for 30 s and
  failed ("Claude Code was not up"). byj no longer gives it one: long
  guidance is written in the session's own worktree, under
  `.brainyard/claude-guidance/`, which git ignores. A project whose
  CLAUDE.md imports files from outside it now gets an error saying that
  Claude Code is asking you to allow them, instead of the timeout.
- **agent$claude on Haiku 4.5 no longer asks before every edit.** Claude
  Code offers no auto mode on some models, and byj switches such a session
  to accept edits; but Claude Code 2.1.332 first shows "auto mode on" and
  only then falls back to manual, and byj believed the first. It now waits
  until auto mode holds.
- **agent$claude offers "don't ask again".** When a delegated session stops
  to ask before running a command, the question you get lists the dialog's
  answers, Claude Code's "Yes, and don't ask again for: …" among them; say
  "always" (or 2) and Claude Code keeps the rule for the project, so later
  delegations run the project's tests without asking. On a model with no
  auto mode, such as Haiku 4.5, that was a question every time.
- **agent$claude in bypass permissions mode says when it needs your
  consent.** With `:claude-permission-mode "bypassPermissions"`, Claude
  Code warns before starting unless you have accepted it before; byj now
  says so at once instead of timing out after 30 s. Pushing stays blocked
  in that mode too.
- **Anthropic and OpenAI-compatible replies stream.** With `:stream?` (or
  `-v`), the Anthropic API and OpenAI-format providers — OpenAI,
  OpenRouter, Ollama, freellm — show a reply as it is written, as the claude
  CLI already did. byj asks them through `curl`, the key passed on its
  standard input, never on its command line; without curl the reply is
  waited for as before.
- **A reply that only pretends to call tools is caught.** On the Anthropic
  API and Bedrock, a model sometimes wrote its tool calls as text, imagined
  the results and answered from them; byj took that answer. It is now
  treated as a malformed reply: the model is told none of the calls ran and
  goes on to make them.
- **Sessions and editors stream by default.** The full-screen and inline
  sessions and ACP editors now show a reply as it is written without `-v`;
  `byj ask` still waits unless `-v`. A `:stream?` you set in `config.edn`
  is now obeyed — `-v` used to turn it back on.
- **Bedrock replies stream too.** With `:stream?` (or `-v`), Anthropic,
  Nova and every other Bedrock model show a reply as it is written. byj
  signs the request itself and sends it with `curl`; the aws CLI still
  finds your credentials (profile, SSO, role), and a CLI too old to hand
  them over means the reply is waited for as before.
- **A retried reply no longer runs on from the failed one.** When a call
  that had started streaming failed and was tried again, the new reply was
  shown glued to the end of the old one, garbled; the screen now drops the
  failed attempt's text (with `-v`, it says it is trying again).
- **A remote MCP server's sign-in link is shown.** Where mcp-remote cannot
  open a browser — over SSH, in a container — the URL it prints used to go
  unseen until the server timed out. byj now shows it while the server
  starts, and `/mcp NAME` shows what a server wrote last. mcp-remote is
  also pinned to one version (0.16.6) instead of whatever was newest.
- **MCP servers start under `--sandbox`.** npx, uvx and mcp-remote could not
  write their caches or tokens in the sandbox, so no npm, PyPI or hosted
  server started; they now keep them under `~/.brainyard`. A hosted server
  asks you to sign in once more inside the sandbox.
- **The agent sees images.** `read-file` of a PNG, JPEG, GIF or WebP shows
  it to the model for the rest of the turn instead of reading bytes as text,
  and an editor or SDK application can put an image in its prompt (ACP's
  image capability is on). Anthropic, Bedrock, OpenAI-compatible providers
  and the claude CLI send them; Codex is sent the text and says so.
  `:max-turn-images` (4) and `:max-image-bytes` (3.75 MB) bound them.
- **The agent reads the web.** `fetch-url` gets a page or an API's answer as
  text, and `web-search` searches through Tavily when `TAVILY_API_KEY` is
  set — brainyard's two tools, with its arguments and results. explore has
  them too. Under `--sandbox-no-network` they are refused with the rest, and
  `--deny-effects network` turns them off.
- **`byj acp` reports tokens and cost the standard way.** Each prompt's
  answer now carries the turn's tokens in ACP's own `usage` field, and as
  the turn ends a `usage_update` gives the context in use, the window and
  the session's cost in USD. Any ACP client can read them, not only one
  that asks for byj's extensions; Harbor, which runs byj on Terminal-Bench
  and SWE-bench (`dev/bench.sh`), records them for each trial.
- **An MCP tool that may change something asks first.** A tool whose server
  does not mark it read-only is now asked about before it runs, as in
  brainyard: in the default `:auto` mode the auto-mode classifier judges the
  call first, and if it is unsure you are asked — or, with no one to ask
  (`byj -p`), the call is refused. In a container, or with
  `--permission-mode auto-approve`, it runs as before. To let one through, add `mcp$<server>$<tool>` (a glob) to
  `:tool-allow-tools`, or name the server's read-only tools in its
  `:read-only-tools`.
- **Two processes no longer both take one session.** A session's lock is
  taken by creating its file exclusively. Before, a process checked that
  the session was free and then wrote the lock, so two processes starting
  together could both hold it. A lock file still being written is respected,
  and a stale one is replaced without losing a lock another process took
  meanwhile.
- **A session save that failed says so.** If the snapshot file could not be
  replaced, the save used to count as done, and the session was not saved.
  Now the session reports it ("could not save session") and says why.
- **A rate-limited provider is waited out.** When a provider answers 429 or
  5xx with a `retry-after` or `retry-after-ms` header, the retry waits at
  least that long instead of hitting the limit again. A provider that asks
  for more than two minutes fails at once and says how long it asked for.
- **Notes left for a session from outside are no longer lost.** Two notes
  left at once (from `byj turns rewind`, or a `/fork` that put the files
  back) could lose one. And a notes file that could not be read was deleted
  along with its notes; it is now kept.
- **Moving a project's old session folders says when it fails.** The move
  into the home is no longer recorded as done before it runs. A failed move
  is written to the project's event log and tried again a minute later.
