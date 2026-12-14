**byj v0.3.25** — Hangul typed in the full-screen view no longer breaks into Latin letters; a file an MCP tool hands back is saved, not dropped; the answer you reply to reaches the next turn whole, and byj asks which one you mean before deleting on a guess; a push you asked for is not asked about again in auto-approve; `/restart` ends byj and starts it again, resuming what was open; an agent `/agent-author` writes is callable in the session that asked for it. Full notes in `CHANGELOG.md`.

- **Typing Hangul in the full-screen view no longer breaks into Latin
  letters.** In some terminals (Orca's, xterm.js) 안녕하세요 came out part
  Hangul, part the letters of its keys, even with nothing running: the
  footer's tip changed every 10 s and its repaint landed in the middle of a
  syllable the terminal was still composing. The tip and the spinner now
  wait while you type.
- **A file an MCP tool hands back is saved, not dropped.** A server that
  answers with a file's bytes — Slack's `slack_read_file` on a PDF, an image
  from any server — reached the model as `[resource slack-file://…]` and
  nothing more, so a turn asked to save the file had no way to it. The bytes
  are now written to the turn's transcript folder and the model is told the
  path, type and size, from where it can copy the file where you asked.
- **The answer you are replying to reaches the next turn whole.** Every
  earlier answer was cut at 1000 characters, the last one too, so "2번" after
  an answer that closed on its options past that point was answered on a
  guess. The last answer now goes whole, the two before it up to 4000
  characters (`:full-answer-chars`), and history shows turns by the numbers
  you see, not counted from 1 in what it keeps. An answer still cut says
  so, and `memory$history` with that turn's number reads it whole.
- **byj asks which one you mean before deleting on a guess.** A turn that
  could not tell what "2번" or "the old ones" pointed at went ahead on its
  reading and ran `rm -rf`. Where the target is not in front of it and cannot
  be read back, it now asks before deleting, overwriting, pushing or sending.
- **A push you asked for is not asked about again in auto-approve.** Where the
  project's profile has a push, a commit or a bead change ask you first, your
  own words ("push", "run bd dolt push") already answered it in `:auto`, but
  in `:auto-approve` byj asked again. It now runs there too when your request
  asked for that very action; `:ask-each-time` still asks every time.
- **`/restart` ends byj and starts it again, resuming what was open.** A
  setting read only when a run starts (the model, the prompt cache, the event
  log, the permissions) and a loop accepted with `/proposals` waited for you
  to quit and run byj again; `/restart` does that in place, every session in
  the full-screen window coming back. It is yours alone: no tool restarts a
  session, and with background work running it asks for `/restart now`.
- **An agent `/agent-author` writes is callable in the session that asked for
  it.** It was written under the authoring subagent's tools, so the session
  had it only once restarted, and its schedules could not call it either. A
  session now picks up agents and project user tools written on disk — by a
  subagent, another session or a shell — at its next turn, and says what is
  new. `config$reload` says they need no reload.
