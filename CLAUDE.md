# Juno v3

A light desktop wrapper around Claude Code. The spec is `docs/design.md` (§13 says what is verified and what is not);
`README.md` is for users on GitHub only. Built on the `v3` branch.

## Conventions
- Java 27, JavaFX 27, Maven, Jackson. RichTextFX, commonmark-java, java-keyring (design §2). Windows first;
  macOS/Linux should work. Standard Maven layout, root package `juno` (design §10):
  - `app`: JavaFX entry point, main window, toolbar
  - `model`: agents, keys, settings, board layout, PR entries (plain data, JSON)
  - `store`: `~/.juno` persistence; folder trees, Folders undo and trash, symbol search
  - `provider`: `Provider` interface + `AgentEvent` types; `provider.claude`: command line, stream-json parser, version,
    `claude auth` (login, logout, status)
  - `runtime`: `AgentRuntime`, `AgentProcess`, `Journal`, `Orchestration` (links, tasks, reports), commands, host access,
    `Login` (`/login`)
  - `comms`: `JunoMcpServer`, links, loop guard, permission rules, host MCP client and REST checks
  - `git`: git helpers (credential helper environment, worktrees, line changes)
  - `prompts`: built-in prompt templates (§11)
  - `skills`: skill library and bundled packs
  - `ui`: board, panes and output, agent editor, inbox, agent list, settings pages, Folders view, PRs and Archived tabs
- Keep it a light wrapper: agents are plain Claude Code. New behaviour on top of Claude Code needs a reason in the
  design doc.
- All data under `~/.juno`, overridable with `JUNO_HOME`. Every write is atomic (temp file + move).
- Tokens are never logged, shown in full, or put in prompts.
- All text sent to agents lives in `src/main/resources/juno/prompts/` (format in its `README.md`), never inline in Java.
- Palette defined once at the top of one stylesheet.

## Build, test, run
Keep these commands true.

```bash
mvn verify
```

```bash
mvn test
```

Run against a scratch home, never the real `~/.juno` (PowerShell):

```powershell
$env:JUNO_HOME = "$env:TEMP\juno-scratch"; mvn javafx:run
```

## Working rules
- Never point agents or tests at real repositories or the real `~/.claude`; use scratch copies.
- Agent behaviour is checked against the real Claude Code CLI with haiku and low effort.
- Spec wrong, ambiguous or impossible → stop and ask. Record decisions the spec didn't make in `docs/design.md`.
- Don't push.

## Still to do (pick these up when the user asks)
- **Live check of v3 against the real Claude Code:** never run, because the scratch config's login had expired. Ask the
  user to log in again (`$env:CLAUDE_CONFIG_DIR = "$env:TEMP\juno-manual\claude"; & "C:\Users\vph66\.local\bin\claude.exe"`,
  then `/login`; or `/login` in a pane of a Juno started with that variable), then run `juno.runtime.LiveCheck`
  (plain task with a permission prompt, typing mid-turn, `/assign` and the report to Juno, a link and a message, Juno
  collecting reports). Also try a real `/login` sign-in in a pane (design §13). Also check: auto mode's cards reaching
  Juno and a question under Full access (§7.4), a card left over a minute still answerable (the `timeout`), and an
  agent calling `add_pr` after `gh pr create`.
- **GitLab:** nothing has ever run against a real GitLab (tool names come from its documentation). Needs a sandbox
  project and both tokens from the user.
- The rest of the unverified list is in `docs/design.md` §13.

## Known issues (left as they are for now; fix only when the user asks)
- **A link notice can start a turn by itself:** `AgentRuntime.notify` sends a notice into a working agent's running
  turn. If the turn ends at that moment, the notice arrives after it and starts a new turn, against "never woken just
  for this" (design §4.1). Rare and harmless.
- **A listed folder moved from inside another shows "(missing)":** moving or deleting e.g. `dev/notes` from the `dev`
  tree doesn't update `settings.folders`, so the listed `notes` stays as "(missing)" until removed or re-added
  (design §9).
- **The idle timeout applies to Juno too:** her process closes after the idle timeout like any agent's; her next
  message resumes her.
- **Archiving an agent while `/login` runs in its pane:** the sign-in keeps running with no pane to paste the code
  into; `/login` from another pane says one is already running until it ends (`Login` is per runtime, tied to the
  pane it started in).

## Planned features (agreed with the user; discuss the design before building, then record it in `docs/design.md`)
1. **An executable of the app.** `jpackage` with a bundled runtime (JDK modules plus the JavaFX jmods) builds an
   `.msi`/`.exe`, `.dmg` and `.deb`; a GitHub Actions matrix builds each on its own OS. Watch for: the app isn't
   modular, so the runtime image is built separately; unsigned builds get SmartScreen warnings, and macOS needs signing
   and notarization (a paid Apple Developer account); about 100 MB; Claude Code is still installed by the user.
2. **Support for other providers** (e.g. Codex CLI, Gemini CLI), chosen per agent. Add a `Provider` per CLI with
   capability flags (permission prompts, resume, skills, Chrome, usage events) so the UI hides what one can't do.
   Watch for: Juno's permission cards rely on Claude Code's `--permission-prompt-tool`, which others lack; each CLI has
   its own output format, resume, MCP config format and skills support; Juno herself stays on Claude Code. It bends the
   "light wrapper around Claude Code" rule, so the design doc needs the reason first.
3. **Voice controls with Juno** (speak to her, she speaks back). Push-to-talk in Juno's pane, speech-to-text with
   Whisper (whisper.cpp locally, or a cloud API), and a short spoken summary of her reply through the OS voice (Windows
   speech, macOS `say`, piper on Linux) or a cloud voice; Markdown and code aren't read aloud. Watch for: Java has no
   speech recognition (a ~150 MB local model, or audio sent to the cloud: a privacy choice for the user); microphone
   permission in a packaged macOS app (ties to 1); an always-on wake word costs CPU and misfires, so push-to-talk first.
4. **Code linting in Folders files** for common languages. Phase 1: on save, run the linter the user has installed
   (eslint, ruff, checkstyle, shellcheck, golangci-lint…; prefer JSON/SARIF output) and show findings as underlines
   and margin marks with the message on hover. Phase 2 (optional): language servers over LSP, which would also replace
   `SymbolSearch` for Ctrl+click. Watch for: styling alongside the Markdown and git-margin styles; language servers are
   heavy (process management, big downloads); it pushes the editor towards an IDE, against keeping Juno light.
5. **Refreshing skills for newer versions**, for the bundled superpowers pack and imported packs. Superpowers: keep it
   vendored (no download at runtime), add a `VERSION` file with the `obra/superpowers` commit (today's copy is a
   snapshot of 1 Nov 2026 with no recorded commit), and a script or documented step to refresh it. Imported packs:
   record each pack's source at import (a folder, a git URL and commit, or a zip URL) and add "Check for updates" in
   Settings → Skills that shows what changed before applying, keeps the previous copy to roll back, and restarts agents
   (put the pack's version in `AgentRuntime.launchFingerprint`). Watch for: packs from a one-off zip have no source
   (re-import by hand); updates only when the user asks; updated skills are instructions agents follow, so the user
   sees the changes first.
6. **Retention you can control** (point 5 of the conversations design, design §7.6). Replace the fixed limits in
   `JournalFiles` (keep the last 10 earlier conversations younger than 30 days; logs rotate above 5 MB) with settings:
   last N conversations, D days, M MB per agent; the current conversation is always kept. Gzip earlier journals and
   logs (text shrinks about 10×; `Journal.lines` and `/conversations` would read them through a gzip stream). A
   Settings → Storage page showing what each agent and the archive take, with a "Clean up" button, and which
   conversations Claude Code has already deleted (`cleanupPeriodDays`), so it's clear which can still be fully
   resumed. Watch for: tidiness rather than need at today's sizes (~7 MB in `~/.juno`); never delete the current
   conversation or one being opened; `JournalFiles` sorts by id, which ties within one second (sort by start time, as
   `AgentRuntime.conversations` does).

## Checking things (notes for Claude)
- Real window checks: `juno.ui.ScreenshotTool <output dir>` (board, output, agent editor, Archived tab, settings pages)
  and `juno.ui.FoldersScreens <scratch dir> <output dir>` (the Folders view, including cut, undo and nested listed folders), and
  `juno.ui.EditorChecks <scratch dir>` (the file editor with real key presses and clicks through JavaFX's Robot:
  clipboard, right-click menu, undo; it uses the system clipboard and needs the window in front), and
  `juno.ui.OutputScrollChecks` (an agent's output while output keeps coming, scrolled with the real wheel: no frame
  off the bottom while following, the top line kept while scrolled up; needs the window in front), run with
  `java -cp "target/classes;target/test-classes;<mvn dependency:build-classpath>"`; each writes a PNG per step.
  Real-CLI checks: `juno.runtime.LiveCheck <scratch dir> [claude path]`, haiku at low effort, with a scratch
  `JUNO_HOME` and a scratch `CLAUDE_CONFIG_DIR` (the user logs in there once with `claude` and `/login`; never copy
  their credentials).
- The user may be running Juno from this checkout's `target/classes`; rebuilding there swaps classes under the running
  app (`NoClassDefFoundError`). Build and run checks in a scratch copy (`pom.xml` and `src` copied to the scratchpad).
- In Git Bash set `MSYS_NO_PATHCONV=1` when passing a leading-slash argument such as `/help` to a driver, or it is
  turned into a Windows path. `claude` may not be on the user's PowerShell `PATH`; the full path goes in Settings.
- GitHub host checks need a sandbox repository and a throwaway token, both supplied by the user for the run. Pass the
  token only as an environment variable, never write it to a file, and close any PR and delete any branch made.
- Write Java edits with the Edit tool; inline Python or shell heredocs mangle backslash escapes in Java strings (a
  `"\s+"` written that way once broke `/assign`).
