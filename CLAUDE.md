# Juno v3

A light desktop wrapper around Claude Code. The spec is `docs/design.md` (§13 says what is verified and what is not);
`README.md` is for users on GitHub only. Built on the `v3` branch.

## Conventions
- Java 27, JavaFX 27, Maven, Jackson. RichTextFX, commonmark-java, java-keyring (design §2). Windows first;
  macOS/Linux should work. Standard Maven layout, root package `juno` (design §10):
  - `app`: JavaFX entry point, main window, toolbar
  - `model`: agents, keys, settings, board layout, PR entries (plain data, JSON)
  - `store`: `~/.juno` persistence; folder trees, symbol search
  - `provider`: `Provider` interface + `AgentEvent` types; `provider.claude`: command line, stream-json parser, version
  - `runtime`: `AgentRuntime`, `AgentProcess`, `Journal`, `Orchestration` (links, tasks, reports), commands, host access
  - `comms`: `JunoMcpServer`, links, loop guard, permission rules, host MCP client and REST checks
  - `git`: git helpers (credential helper environment, worktrees, line changes)
  - `prompts`: built-in prompt templates (§11)
  - `skills`: skill library and bundled packs
  - `ui`: board, panes and output, agent editor, inbox, agent list, settings pages, Folders view, PRs tab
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
  then `/login`), then run `juno.runtime.LiveCheck` (plain task with a permission prompt, typing mid-turn, `/assign`
  and the report to Juno, a link and a message, Juno collecting reports).
- **GitLab:** nothing has ever run against a real GitLab (tool names come from its documentation). Needs a sandbox
  project and both tokens from the user.
- **Refreshing the bundled superpowers pack:** the copy in `src/main/resources/juno/skills/bundled/superpowers` is a
  snapshot (1 Nov 2026) with no record of its upstream commit. Plan agreed with the user: keep it vendored (no download
  at runtime), add a `VERSION` file with the `obra/superpowers` commit, and a script or documented step to refresh it.
- **Undo / redo in the Folders view** (file operations and whole folders, standard keys): discuss with the user before
  building; open questions were whether the history survives a restart, whether delete becomes a recoverable trash, and
  multi-select.
- The rest of the unverified list is in `docs/design.md` §13.

## Checking things (notes for Claude)
- Real window checks: `juno.ui.ScreenshotTool <output dir>` (board, output, agent editor, settings pages) and
  `juno.ui.FoldersScreens <scratch dir> <output dir>` (the Folders view), run with
  `java -cp "target/classes;target/test-classes;<mvn dependency:build-classpath>"`; each writes a PNG per step.
  Real-CLI checks: `juno.runtime.LiveCheck <scratch dir> [claude path]`, haiku at low effort, with a scratch
  `JUNO_HOME` and a scratch `CLAUDE_CONFIG_DIR` (the user logs in there once with `claude` and `/login`; never copy
  their credentials).
- In Git Bash set `MSYS_NO_PATHCONV=1` when passing a leading-slash argument such as `/help` to a driver, or it is
  turned into a Windows path. `claude` may not be on the user's PowerShell `PATH`; the full path goes in Settings.
- GitHub host checks need a sandbox repository and a throwaway token, both supplied by the user for the run. Pass the
  token only as an environment variable, never write it to a file, and close any PR and delete any branch made.
- Write Java edits with the Edit tool; inline Python or shell heredocs mangle backslash escapes in Java strings.
