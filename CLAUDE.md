# CLAUDE.md

@AGENTS.md

The agent rules for this repository live in [AGENTS.md](AGENTS.md). The line
above imports that file for Claude Code, which reads `CLAUDE.md` and not
`AGENTS.md`; DeepSeek Harness loads both files on its own.

Read it in full before changing anything: it is the single source of truth for
the build and test commands, the deploy procedure, the commit-and-push policy,
the hard rule that no API key, personal secret or health data is ever committed,
the model invariants that must not be broken, the Bluetooth and Android security
rules, and the list of things not to do.

Do not duplicate those rules here. Update `AGENTS.md` instead.
