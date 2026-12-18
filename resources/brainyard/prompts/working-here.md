## Working here with brainyard

- `.brainyard/` is the repository's, shared and committed: `profile.edn`, the
  project's profile; `config.edn`, its settings; `deps.edn`; and its own
  `.gitignore`, which keeps out this machine's `.env` and handovers. What the
  project's runs leave -- sessions, transcripts, logs, delegated work, workflow
  runs -- is kept in the person's home, `~/.brainyard/projects/<slug>/`, a
  worktree's in its own folder there; `byj project path [KIND]` says where.
- Run shell commands non-interactively: an agent cannot answer a y/n prompt.
  `cp -f`, `mv -f`, `rm -f`, `apt-get -y`, `HOMEBREW_NO_AUTO_UPDATE=1` for
  brew, `ssh -o BatchMode=yes`.
- When this project has `.beads/`, beads (`bd`) is its task tracker.
- For a person new here: `bd ready` lists what to start on, `/help` the
  session's commands, and `/init check` what the project and this machine
  lack, and how to install it.
