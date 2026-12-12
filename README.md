# Juno

Juno is a light desktop wrapper around [Claude Code](https://claude.com/claude-code). You run several agents side by
side on a board; each one is plain Claude Code — it works, asks for permission and answers exactly as Claude Code does.
On top of that Juno adds:

- **Links** between agents, so two of them can message each other.
- **Juno**, an orchestrator agent that hands tasks to the others, collects their reports and links them when you ask.
- **`/checkforcomments`** and **`/checkformergeconflicts`** for the review comments and merge conflicts of a branch's
  PR/MR, one decision at a time.
- A **Folders** view to browse and edit your notes and code beside the agents, a **PRs** tab with the PRs/MRs your
  agents opened, and an **Archived** tab for agents you've taken off the board (restore them with their conversation).

## Requirements

- Java 27 and Maven (JavaFX comes through Maven).
- Claude Code **2.1.314 or later**, signed in (or sign in from Juno with `/login`), on your `PATH` or with its full path set in Settings → Claude Code.
- Optional: GitHub or GitLab tokens, if you want agents to use a separate account (see *Keys*).
- Windows first; macOS and Linux should work.

## Run

```bash
mvn javafx:run
```

To try it without touching your real data, point it at a scratch folder first (PowerShell):

```powershell
$env:JUNO_HOME = "$env:TEMP\juno-scratch"; mvn javafx:run
```

`mvn verify` builds and runs the tests. Settings opens on its About page, which explains everything below in more
detail.

## Using it

- **Agents:** + New agent (or ⇥ / ⤓ on a pane) asks for a name, colour (any, from a picker), the folders it works in, model, effort and an
  optional key. ⋯ on a pane (or in the Agents list) changes them later, or archives the agent: it leaves the board with its
  conversation kept, and the Archived tab restores it.
- **The board** is made of rows: drag the line between rows to resize a whole row, the line between two panes to
  resize just those. Drag a pane's top bar onto another to swap them; double-click it to maximise. ✕ hides a pane
  (Juno's too); ☰ Agents list shows it again. The output stays at the bottom while you're there, and stays put while
  you've scrolled up.
- **Talking:** type in a pane. Typing while an agent works adds to its current turn, as in Claude Code. Anything that
  isn't one of Juno's commands, including Claude Code's own `/commands` and skills, goes straight to the agent.
- **Permissions:** an agent asks exactly when Claude Code would. Allow once, always allow for that agent (with the rule
  editable first), or deny. Always allow covers the whole command (`cd app && npm test` gets a rule for each part), so
  the same command never asks twice.
- **Questions:** when an agent needs you to decide, it stops and shows a card with the choices in its pane (or type
  your own answer), as in Claude's own apps.
- **Juno:** ask her in plain words ("give bob the login bug", "how is everyone doing?", "let bob and jim talk").

| Command | Where | What |
| --- | --- | --- |
| `/cantalkto <name> [message]` / `/stoptalkingto <name>` | agents | Link or unlink two agents; the message tells this agent what to do with the link |
| `/checkforcomments` / `/checkformergeconflicts` | agents | Work through a PR's review comments or merge conflicts with you |
| `/activate <skill> [message]` | agents | Load and follow a skill from your next message (`/activate superpowers`) |
| `/stop` / `/resume` | any | Interrupt a turn / continue after an interruption |
| `/login` / `/logout` | any | Sign Claude Code in or out for every agent (paste the browser's code in the pane) |
| `/clear` | any | Empty the pane; the agent still remembers everything ("Show earlier" brings it back) |
| `/new` / `/compact` / `/help` | any | New conversation / compact it / list the commands |
| `/conversations` | any | Earlier conversations, to open one again |
| `/assign <name> <task>` | Juno | Give an agent a task; its report comes back to Juno |
| `/report <name>` or `/report all` | Juno | Ask agents where they stand |

Commands that need a name or skill take it with or without a space: `/cantalktobob`, `/activatesuperpowers`.

- **Folders:** add any folders (notes, a project, your dev directory). Cut, copy, paste and drag files, also between
  the listed folders, undo with Ctrl+Z
  (deleted files go to your system trash when Juno closes), Ctrl+click a name to jump to its declaration, see lines
  changed since the last commit, switch between git worktrees, zoom with Ctrl + / Ctrl −. In a file: cut, copy and
  paste by keys or right-click, and undo that steps through your edits only. The open file is marked in the tree; a
  file deleted outside Juno closes its tab.
- **Keys:** a GitHub or GitLab token per key, kept in your OS keyring. Give one to an agent and it uses that account
  for git and PRs; without one it uses your own git setup, like Claude Code.
- **Skills:** skill packs in Settings → Skills go to every agent but Juno; the superpowers pack is bundled.
- **Limits** (Settings → Claude Code): how many messages two agents can trade without you before Juno stops them
  (default 10), and how long an idle agent's process stays open (default 10 minutes; its next message resumes it).

## Where data lives

Everything is under `~/.juno` (or `JUNO_HOME`), and every write is atomic: `settings.json` (keys as references only,
skill packs, listed folders), `agents/<id>/` (each agent's state, journals and logs), `archive/<id>/` (archived
agents), `trash/` (files deleted in Folders, while Juno is open), `layout.json`, `folders.json`, `comms.json` (links),
`prs.json` and `skills/`. Juno never changes your git config or branches.

## License

MIT. The bundled fonts are under the SIL Open Font License; the bundled superpowers skills are MIT.
