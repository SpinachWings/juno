# Juno — design (v3)

> The spec of the `v3` branch. What is verified and what is not is in §13.

## 1. Goal

Juno is a very light desktop wrapper around Claude Code. You run several **agents** side by side on a board; each is
plain Claude Code — it works, asks for permission and answers exactly as Claude Code does. Juno adds only:

1. **Links:** two agents can message each other while you've linked them.
2. **Juno, the orchestrator:** an agent that hands others tasks, collects their reports, links and unlinks them, and
   answers questions about the board.
3. **Two PR commands:** `/checkforcomments` and `/checkformergeconflicts`.
4. **Folders:** a file browser and editor beside the agents (with undo), a **PRs** tab listing the PRs/MRs agents
   opened, and an **Archived** tab for agents taken off the board.

There are no profiles and no projects. Configuration is minimal: where Claude Code is, GitHub/GitLab keys, and skill
packs. Everything a user needs to know is on one About page.

## 2. Stack & look
- Java 27, JavaFX 27, Maven, Jackson. Windows first; macOS/Linux should work. Standard Maven layout, root package
  `juno`.
- **RichTextFX** for terminal text and the editor; **commonmark-java** for Markdown in replies; **java-keyring** (OS
  vaults, via JNA) for tokens.
- Theme: near-black greys, light blue `#6FD6FF` and magenta `#FF4FD8` accents, square corners; Share Tech Mono for UI
  text, VT323 for titles and headings (bundled, SIL OFL). Palette defined once at the top of one stylesheet.
- Icon: a ringed planet (`ui/icons`, several sizes), next to the title in the toolbar, on every window, and the
  taskbar/dock icon (window icons, plus the AWT taskbar API where supported).
- Text that doesn't fit is cut with an ellipsis and shows in full as a tooltip; list cells take their list's width.
- All data under `~/.juno` (override with `JUNO_HOME`). Every write is atomic (temp file + move).

## 3. Agents and statuses

An agent has a **name**, **colour**, **folders** (the first is its working folder, the rest are added directories, as
in Claude Code; none: a private empty folder under `~/.juno`), **model** and **effort** (blank = Claude Code's
default), and optionally a **GitHub key** and a **GitLab key** (§5.3). Juno is an agent too, with the id `juno`: always
there and can't be renamed or archived (never deleted); only her colour, model and effort can be changed. Her pane can
be hidden like any other (she keeps running, and her row stays first in the agent list).

| Status | Meaning |
| --- | --- |
| **Idle** | Nothing to do. |
| **Working** | In the middle of a turn. |
| **Done** | Finished its turn; becomes Idle once you've looked at its pane. |
| **🔐 Needs you** | Waiting for your answer to a permission request. |
| **⚠ Failed** | Couldn't start (Claude Code missing or too old, an unknown flag, not logged in), or the turn ended with an error. `/resume` tries again. A lost login (expired OAuth session) also says `/login` signs it in from the pane, naming the config folder agents use (`CLAUDE_CONFIG_DIR` as Juno was started with, else `~/.claude`). |
| **⏸ Interrupted** | You stopped it, or Juno closed or crashed mid-turn. `/resume` continues with a recap. |

A turn ends when Claude Code says so (its `result` line); background work doesn't hold it open, and output that comes
later starts a new turn. **Unread** is a separate dot (pane bar and agent list) set when something happened in a pane
since you last looked; clicking into or scrolling the pane clears it.

## 4. What Juno adds

### 4.1 Links
- Juno and every agent can always message each other. Two other agents can message each other only while a **link**
  between them is open. Links are two-way, saved (`comms.json`), survive restarts, and go with either agent.
- Opened/closed with `/cantalkto <name> [message]` / `/stoptalkingto <name>` in an agent's pane, or by Juno
  (`set_link`) when you ask her. Every change shows in both panes and Juno's. Each agent is told at once if it is
  working (into its running turn); an idle one is told with its next message, never woken just for this. So that a
  link leads somewhere: a message after the name in `/cantalkto` is sent to that pane's agent with the news (e.g.
  `/cantalkto jim compare your API notes`), and Juno's prompt has her follow `set_link` with a message saying what the
  two should do.

### 4.2 Tasks and reports
- **Tasks:** Juno's `assign_task` (or `/assign <name> <task>` in her pane, which spends none of her tokens) puts a
  `[Task from Juno]` block into the agent's conversation — into its running turn if it is working.
- **Reports:** `request_report` (or `/report <name|all>`) asks agents where they stand. An agent answers with `report`;
  if a turn that had a task or a report request ends without one, its final reply is the report. Reports reach Juno at
  once when she is free, else together when her turn ends.
- Juno's system prompt keeps her to routing: tasks, reports, links, the state of the board.

### 4.3 Loop guard
Each agent-to-agent message carries a hop count; a chain stops after **10** hops (the default; Settings → Claude
Code, 1–100) without a message from you, and both agents and you are told why. A message from you to either agent resets it.

### 4.4 Juno's MCP server
A local MCP server (HTTP on `127.0.0.1`, random token per process) every agent is connected to. It enforces the rules
above whatever a prompt says.

| Tool | Who | What |
| --- | --- | --- |
| `list_agents` | everyone | Agents the caller may message: name, status, folders, context use. Juno sees all, plus links. |
| `send_message(to, text)` | everyone | Into the target's conversation (its running turn if working). Refused without a link. |
| `report(text)` | agents | The answer to Juno's task or report request; refused when she asked for nothing. |
| `assign_task(to, task)` | Juno | §4.2. |
| `request_report(to)` | Juno | `to` is a name or `all`. |
| `set_link(a, b, open)` | Juno | §4.1. |
| `add_pr(url, title, branch)` | agents | Adds a PR/MR the agent opened another way (`gh`, `glab`, a push) to the PRs tab (§9). Refused, with what to tell the user, when its repository isn't one of the agent's folders' remotes. |
| `request_permission` | — | Claude Code's permission prompt tool (§7.4). |

## 5. Settings
One window, four pages.

### 5.1 About
Everything a user needs to know: what Juno is, the board, talking to agents, statuses, Juno, the command list (read from
the command registry), Folders, PRs, keys (an agent can do whatever its token, or your own git setup, allows), what happens when things stop, where data lives.
The Settings button always opens on this page; Juno behaves the same on its first start as on any other.

### 5.2 Claude Code
The path to `claude` (blank = on PATH), checked against the minimum version on save (§10), then whether it is signed
in (`claude auth status --json`: "Signed in as …", or "Not signed in" pointing to `/login`, §8). Below it, **Limits**: the
hop limit (§4.3, default 10) and the idle timeout (§7.6, default 10 minutes), saved with their own button and applied at
once. v2's other system settings (assign approval, telling Juno about direct tasks, the fresh-start threshold, report
length, agents working at once) are not in v3.

### 5.3 Keys
- Any number of GitHub and GitLab keys: **label**, **kind**, **host**, **token**, optional **git identity**. Tokens go
  to the OS vault (`keyring:juno/key/<id>`), or `env:VARIABLE` where there is no vault; never plain text, never shown
  in full, logged or put in prompts. A GitLab key holds two tokens, labelled **MCP token** (for GitLab's MCP server)
  and **Git token** (for git). **Test** checks a key. Juno suggests no token permissions: an agent can do whatever its
  token allows, or without a key whatever your own setup allows.
- A key is chosen per agent. **With a key:** the agent's `mcp.json` points at Juno's host MCP proxy for that host (§6);
  git reaches that host through a per-process credential helper (SSH remotes used over HTTPS; your own helpers and SSH
  agent aren't passed in); commits use the key's git identity if set (environment only). **Without one:** nothing
  changes — the agent uses your own git setup, `gh`, SSH and so on, like Claude Code.

| Host | MCP URL |
| --- | --- |
| `github.com` | `https://api.githubcopilot.com/mcp/` |
| `<name>.ghe.com` | `https://copilot-api.<name>.ghe.com/mcp` (verify) |
| `gitlab.com` / self-managed | `https://<host>/api/v4/mcp` |

### 5.4 Skills
Skill packs (a `SKILL.md`, or a `.zip` / `.skill` archive) copied into `~/.juno/skills`. **Every agent but Juno gets
every pack** as a session-only plugin (`--plugin-dir`); there are no per-agent or per-skill switches. The bundled
**superpowers** pack (obra/superpowers, MIT) is refreshed from Juno's copy on start-up and can't be removed. Agents also
have whatever skills and plugins your own Claude Code setup has.

## 6. Host MCP proxy
Agents never talk to GitHub's or GitLab's MCP server directly: a thin proxy in Juno's server holds the key's token,
puts the 🤖 marker ("🤖 Claude:", the name used on PRs/MRs too, not the agent's) in front of replies, and notes each PR/MR opened for the PRs tab (§9). Everything else
goes through unchanged. The read-only tools (`pull_request_read`, `issue_read`, `list_*`, `get_*`…; GitLab:
`get_merge_request`, `get_issue`, `list_*`, `get_project`) run without asking; every other tool of the host (opening a
PR, replying, merging…) makes Claude Code ask, as for any MCP tool. GitHub needs the `Mcp-Protocol-Version` header; the
proxy asks for the default toolset plus `actions`.

### 6.1 PR commands
Both are prompt templates sent as a message (`prompts/commands/`). **Nothing changes until you've decided.** Both first
check the repository has a remote, then find the branch's PR/MR with the host's MCP tools (agents with a key) or
`gh` / `glab`. Only when it can't be found do they ask you for its link; with no key and no `gh` / `glab` they say so
(add a key or install one) before asking.
- **`/checkforcomments`:** the unresolved review threads on the branch's PR/MR, numbered and grouped by file; one at a
  time: the comment, the code, whether it agrees, its proposal; you choose fix / fix differently / reply only / skip.
  Then the changes, tests, commit and push; replies are shown and posted only after you approve. Never resolves threads.
- **`/checkformergeconflicts`:** asks the host whether the PR/MR has conflicts; asks which branch to merge against,
  suggesting the PR/MR's base; refuses over uncommitted changes; merges that branch locally (`--no-commit --no-ff`);
  one conflicted file at a time with your decision (as proposed / differently / mine / theirs / abort); then tests,
  merge commit and an ordinary push.

## 7. Board

### 7.1 Layout
- **Rows** of panes, top to bottom; each row left to right. Dragging the divider between two rows resizes the whole
  rows; dragging one between two panes of a row resizes just those. Sizes are saved (`layout.json`).
- **⇥** on a pane adds an agent to its right, in its row; **⤓** adds one in a new row below. **+ New agent** adds one to
  the right of the pane used last. Both open the agent editor (§7.5), which can also show a hidden agent instead.
- Drag a pane's top bar onto another to swap them. Double-click a top bar (or ⤢) to maximise; again or Esc restores.
  ✕ hides an agent (it keeps running), Juno included. The board always shows at least one pane: the last one shown
  can't be hidden, and if it goes (archived) while Juno is hidden, she comes back. Minimum pane size 320 × 220.

### 7.2 Top bar, toolbar, inbox
- **Pane top bar:** status, unread dot, name (Juno's: "orchestrator"), model · effort; resume, stop,
  ⇥, ⤓, maximise, hide, ⋯ (the agent editor). Each button has a tooltip (resume and stop too while disabled, saying
  when they apply). The agent's colour outlines the pane. It used to show the first folder and its branch, which
  couldn't say which folder a branch belonged to once an agent had several: `/worktreesandbranches` lists them.
- **Toolbar:** icon and title, + New agent, the view tabs Board, Folders, PRs, **Archived**, then **☰ Agents list**
  (shows or hides the agent list beside the board; shown on the board only; borderless, so it doesn't read as another
  tab), **Inbox**, the **usage meter** (your plan's limits from Claude Code's rate-limit events), Settings.
- **Inbox:** permission requests (Allow once / Deny), failures and interruptions (Resume), each with Go to pane. Items
  vanish when answered anywhere.
- **Agent list:** colour, unread dot, name, status, context %, a show/hide box, ⋯ (the agent editor, as on its pane,
  so a hidden agent can be changed or archived too), search, a filter (All, Unread, Idle, Working, Needs you, Done).

### 7.3 Output
Rendered as Claude Code's terminal shows it: `>` for what was sent (your messages bright, on a raised band with a blue
left edge and a rule across the pane above, so each exchange stands apart from the agent's output; tasks, messages and
notices dimmer, folded when long), `●` before replies (Markdown) and tool calls (`Bash(git status)`, `Read(src/A.java)`,
`server - tool(...)`), `⎿` before results (three lines, then "+N lines"), `✻ Thinking…`, `Update Todos` with ☐ / ☒,
sub-agents as `Task(description)` with their steps nested. **The exception: file edits and new files show as coloured
diffs** ("Updated x with N additions and M removals"). Claude Code's `<system-reminder>` notes inside tool results are
removed. Everything is selectable and copyable. Context meter under the output: `ctx 46k / 200k · 23%`, amber from
70 %, red from 90 %, plus last turn and conversation tokens and their API-price estimate.

**Scrolling:** at the bottom, the output stays at the bottom as it grows, with no frame drawn anywhere else. Scrolled
up (wheel, scroll bar, keys, a selection drag), it stays exactly where it is while output keeps coming, even when a
block on screen or above it changes (a sub-agent's step, a tool's result); scrolling back to the bottom follows again.
Only the user's own scrolling changes which of the two it does. How: only the text that changed is replaced (the
virtual flow behind the output jumps to the start of any replaced paragraph that was on screen), and when scrolled up,
the top line is kept by its block and line within it and put back at the same pixel offset after each update (in whole pixels: a fractional
offset crept up half a pixel with each update).

**Line styles** (your messages' band, diff lines, a waiting permission, the space above each block) are RichTextFX
paragraph styles, which it puts on each line's `.paragraph-text`, not its `.paragraph-box`: the stylesheet's earlier
`.paragraph-box` selectors never matched, so none of these showed until they were moved.

### 7.4 Permissions
Each agent has a **permission mode** (agent editor, §7.5), passed to Claude Code with `--permission-prompt-tool`:
**Auto** (the default, also for agents made before it existed: `--permission-mode auto`, Claude Code's auto mode, as
in Claude's own app: its classifier runs routine actions and anything it would ask you about comes as a card),
**Ask** (Claude Code's default mode: a card for anything not allowed by a rule; Juno herself always runs so, and her own
tools never ask) or **Full access** (`--dangerously-skip-permissions`: nothing asks). Why: in Ask mode agents raised
223 cards in a few days, 186 for Bash commands, over half of them only looking (`cd`, `ls`, `cat`, `grep`), and 33
"always allow" answers saved rules that never match again (below). Not yet seen with a signed-in run: auto mode's
cards reaching Juno, and questions under Full access. The request shows as a card in the pane and in the inbox: **Allow once**, **Always allow for <agent>**
(the proposed rule — e.g. `Bash(npm install:*)`, `Edit(src/**)` — is editable first; rules are kept per agent, listed
in its editor with Remove, and passed as allowed tools at its next start), or **Deny**. Juno's own tools never ask.
- **A card waits as long as you take.** Claude Code gives up on an MCP call after 60 seconds unless the server's
  config sets a `timeout`, and permission prompts and questions are calls to Juno's server that wait for you. Before
  this was set, every card left longer than a minute failed in the agent ("Error calling tool (…): The operation timed
  out."), and the answer given later went nowhere: a typed answer to a question seemed ignored, and four questions
  could rarely be answered in time. Juno's server now has `"timeout": 86400000` (a day) in the agent's `mcp.json`;
  the host servers keep Claude Code's default.
- **A card Claude Code stopped waiting on closes.** If the call to Juno ends anyway (an older Juno without the
  timeout, a crash), Claude Code reports the tool as failed; that result closes the card as "expired: …", so nothing
  typed or chosen afterwards goes to a request no one waits on (it used to: a typed message went nowhere until the
  card was skipped).
- **Typing while a card waits answers it.** The agent is blocked on the card and reads nothing else until it's
  answered (a message sent meanwhile only arrived after it). So a message typed while permission cards wait denies
  them with what you wrote ("not run: you wrote instead"; the agent reads it and goes by it, as with "No, and tell
  Claude what to do differently" in Claude Code), and one typed while a question waits is your own reply to it. With
  no card up, a message typed mid-turn goes into the running turn, read when the agent's current step ends.
- **Commands that only look inside the agent's folders never ask** (as Claude Code itself lets read-only commands
  run): `cd`, `ls`, `cat`, `head`, `tail`, `grep`, `rg`, `find`, `sed -n` that only prints, `sort`, `wc`, `echo`,
  `diff`, `jq` and the like, and git's `status`, `log`, `diff`, `show`, `branch` (listing), `remote -v`… — with no
  `>`/`>>` into a file. They're left out of proposals too, unless nothing else is left. Only inside the folders:
  Claude Code already runs such commands there itself, so one that reaches Juno usually reads elsewhere
  (`cat ~/.ssh/id_rsa`), and that still asks. Every path a part names (after `~`, `..`, `/c/…` and `cd` are followed)
  must be inside a folder; a search's pattern and sed's script aren't paths; a word with a variable isn't known, except
  a `for` variable over paths inside. Not read-only after all: sed's `e`/`w`/`s` commands, `git -c`/`--config-env`
  (a pager or fsmonitor is a program), `--output`, `-O`/`--open-files-in-pager`, `--ext-diff`, `rg --pre`,
  `sort --compress-program`, `tree -o`, `find -exec`/`-delete`/`-fprint`; `<( )` and `>( )` hold commands of their
  own; and nothing in a command that sets `PATH`, `GIT_*`, a pager, `LD_*` and the like counts as read-only.
- **Only real commands become rules.** A `\"` inside double quotes no longer ends them (a `python -c "…\"…"` once
  made rules like `Bash(\n",":*)`); a variable set on its own (`W=dir`) needs no rule; `for`/`do`/`done`, `if`/`then`
  and `until` are shell syntax, not programs; commands inside `$( )` and backticks are parts of their own.
- **Reading its own skills** (`run/plugins-*`, where Juno copies them) never asks. Only those: the rest of `run/`
  holds its tokens (`mcp.json`, the git helper).
- **Auto refused.** If Claude Code exits at launch in auto mode, before saying anything, with an error about the mode
  (an account or model without auto mode), agents set to Auto run in Ask mode until Juno restarts, the pane says so,
  and the message is sent again. Agents made before the choice existed show once which mode they run in.
- A compound command (`cd app && npm test | tail -5`) is allowed only if every part is, each by any of the agent's
  rules. So the proposal holds one rule per part not yet allowed, comma-separated (`Bash(cd:*), Bash(npm test:*),
  Bash(tail:*)`), and saving it covers the whole command: the same command never asks again. (Earlier, only the first
  part got a rule, so it asked again and saved the same rule again.) Here-document bodies, `\`-continued lines and
  subshell brackets are read as part of their command, not as commands.
- **Questions.** An agent that needs a decision asks with Claude Code's `AskUserQuestion` tool, which reaches Juno
  through the same permission prompt tool, so the agent is stopped until it's answered, as in Claude's own apps.
  Juno shows a blue card above the input instead of a permission card (a question goes before any permission waiting
  at the same time): each question with its header, its choices as buttons (one, or any when it allows several; the
  description on hover), a field for an answer of your own, **Answer** and **Skip**. A message typed in the pane's
  own input while it waits is your reply in your own words to all of it, as in Claude Code: the question is declined
  with `results/request_permission.md#replied`, which hands the agent your text. The card's answer goes back as Claude
  Code's SDK documents it: the input with `answers` added, each question's text → the chosen label (several joined
  with ", ") or the typed text; Skip denies it with `results/request_permission.md#skipped`. The output shows the question and its choices, then what was
  chosen; the Inbox lists it with Go to pane only. Rules never answer a question. Agents are told to ask this way and
  not to carry on meanwhile (`agent.md`; `juno.md` for Juno); asked in plain text, they should end the turn there.
  Why agents seemed to carry on after asking: a question in plain text doesn't end a turn, so the model (or its
  sub-agents, which can't use `AskUserQuestion`) could go on calling tools.
- Variables set in front of a command aren't the command: `CHROME_BIN="/c/Program Files/…" npx ng test` proposes
  `Bash(npx ng:*)`, and Juno's own check matches it the same way (Claude Code itself may still ask, and then the rule
  answers). A quoted program (`"C:/Program Files/x.exe" run`) is one word, quotes kept. Rules older versions saved
  from such commands (`Bash(NAME=…`) never matched anything; they're dropped on load.
- Saving never adds a rule the agent already has (duplicates saved before are dropped on load), and other requests
  waiting at the same moment (parallel tools, sub-agents) that the new rules cover are allowed at once.

### 7.5 Agent editor
A dialog for creating and editing: name, colour (a colour picker, as in v2: any colour, with v2's palette, Juno's
magenta included, as its custom colours; new agents get the next palette colour in turn), folders (Add folder…, Remove,
Make working folder), model (editable list: default, opus, sonnet, haiku, fable, or any id), effort, **permissions** (Auto / Ask / Full access, §7.4), GitHub key, GitLab
key (Manage keys… opens Settings → Keys; the lists update when keys are saved), and for an existing agent its always-allowed rules and Archive. Changes
apply from the next message (the process restarts; never mid-turn). Juno's editor has colour, model, effort and rules.

### 7.6 Conversations and data
Two things make up a conversation: Juno's **journal** (what the pane shows) and Claude Code's **sessions** (what the
agent remembers; usually one, more when a session had to be replaced). Each journal records the sessions it used, as
a `session` line that the pane doesn't show, so Juno knows which memory goes with which pane.
- **Three commands, three things.** `/clear` empties the pane only: it journals a `cleared` mark, and the pane (and the
  recap, and what is loaded) starts after the last mark; the agent remembers everything and the journal keeps it all
  ("Show earlier" brings it back). `/new` starts a new conversation: a new journal and a new session, the old journal
  kept as an earlier conversation. `/compact` shrinks the session (Claude Code's), and leaves the pane alone.
- **Earlier conversations** (`/conversations`, not while the agent works): a list of the agent's conversations, newest
  first, with when it started, its first message, its size and whether its memory is still there. **Open** makes one
  current again (the one left becomes an earlier one, so nothing is lost): the pane shows it, and its next message
  resumes its last session when Claude Code still has the transcript. When it doesn't (deleted, below, or a
  conversation from before sessions were recorded), the next message starts a new session with a recap of what was
  said (`reopen-recap.md`: the conversation's messages and replies, oldest first, shortened to about 12,000
  characters), so the agent isn't starting blank. Claude Code's own `/resume` picker needs its interactive screen,
  which agents over `-p` don't have, so the list is Juno's.
- **Long conversations stay light.** A pane loads only the end of its journal: the last 1,500 events, at most 4 MB of
  them, after the last `/clear`. "Show earlier" above the output loads 1,500 more each time (past a `/clear` too).
  Meters and the last reply are still counted over the whole journal, which is read line by line rather than all at
  once. While the app runs, the runtime keeps at most twice the window in memory for a pane being built; the pane
  itself keeps what it shows until `/clear`, `/new`, a switch of conversation or a restart. No prompt to `/new` for
  size: a long conversation no longer costs more to open.
- **A conversation Claude Code deleted.** Claude Code deletes transcripts unused for `cleanupPeriodDays` (30 days by
  default), and resuming one then fails on every message, `/resume` included ("No conversation found with session
  ID"). Before resuming, Juno checks the transcript is still in Claude Code's `projects` folder; when it isn't, it
  starts a new session in the same pane with the recap above and says so: the message still goes and the pane keeps
  its history. With no `projects` folder at all nothing is concluded.
- **What is kept:** the current conversation always; of the earlier ones, the last 10 younger than 30 days (journal and
  logs; logs rotate above 5 MB).
- **Archive** (agent editor) instead of delete: the agent leaves the board, its links go (linked agents are told it
  left), and its state, journals and logs move to `~/.juno/archive/<id>`, still trimmed by the same limits. Its name
  stays taken. The **Archived** tab (toolbar) lists archived agents, newest first, with their folders and last reply:
  **Restore** puts one back on the board with its conversation (the next message resumes it; one archived mid-turn
  comes back Interrupted); **Delete…** removes it for good after one confirmation, always with Claude Code's
  own transcripts of all its conversations (Juno keeps every session id the agent had, across `/new` and resumes), so
  nothing of it is left behind in Claude Code's config folder. Its folders are never touched.
- An idle agent's process closes after 10 minutes (the default; Settings → Claude Code, 1 minute to a day); its next
  message resumes it.

## 8. Commands
Juno's own commands; **everything else** — plain text and any other `/command` (Claude Code's custom commands and
skills) — goes to the agent. Typing while an agent works adds the message to its running turn, as in Claude Code.

| Command | Where | What |
| --- | --- | --- |
| `/cantalkto <name> [message]` / `/stoptalkingto <name>` | agents | §4.1 |
| `/checkforcomments` / `/checkformergeconflicts` | agents | §6.1 |
| `/activate <skill> [message]` | agents | Load and follow a skill from the next message (below). |
| `/stop` | any | Interrupt the current turn; the conversation is kept. |
| `/resume` | any | Continue an interrupted or failed agent with a recap. |
| `/login` / `/logout` | any | Sign Claude Code in or out, for every agent (they share its config folder). |
| `/clear` | any | Empty the pane; the agent remembers everything (§7.6). |
| `/new` | any | New conversation: new pane and new session (Claude Code's `/clear`). |
| `/conversations` | any | Earlier conversations, to open one again (§7.6). |
| `/compact` | any | Claude Code's `/compact`, sent as the whole message: notices waiting to ride along (a new link…) wait for the message after it, or Claude Code takes it as text and the agent only says it can't compact. |
| `/worktreesandbranches` | any | Each of the agent's folders: its branch, and its repository's worktrees with theirs (the one that is the folder marked). |
| `/help` | any | The commands available there. |
| `/assign <name> <task>` | Juno | §4.2, without Juno's tokens. |
| `/report <name>` / `/report all` | Juno | §4.2. |

**`/login`:** Claude Code's own `/login` needs its interactive screen, which agents driven over `-p` don't have, so
Juno runs `claude auth login` (same executable and environment as the agents, so the same config folder). Its output
shows in the pane it was typed in; it opens the browser and prints the link. While it runs, what is typed in that pane
is the code the browser page shows, sent to its input and never shown, kept in a journal or sent to the agent; `/stop`
cancels it. One login at a time. On success the pane says who is signed in; `/resume` carries on with an agent that
failed for want of it. `/logout` runs `claude auth logout`. Same meaning as in Claude Code, so it isn't confusing.

**`/activate`** (back from v2): `/activate brainstorming` queues that skill for your next message, which goes with a
line asking the agent to load and follow it (`wrappers/activate-skill.md`; the skill as Claude Code names it,
`superpowers:brainstorming`). A pack's name means its entry skill: `using-<pack>` (`/activate superpowers` →
`using-superpowers`), else a skill named like the pack, else its only skill. Case, spaces and dashes don't matter, and
`pack:skill` picks one pack's. Typed again, it cancels. Text after the skill is sent at once with it
(`/activate brainstorming a cache for the API`). Juno has no skills.

**With or without a space:** every command that needs something after it (`/cantalkto`, `/stoptalkingto`, `/assign`,
`/report`, `/activate`) takes it either way: `/cantalktobob` is `/cantalkto bob`, `/reportall` is `/report all`,
`/activatesuperpowers` is `/activate superpowers` (as in v2). The joined form counts only when what follows really is
an agent's name (case ignored; names with spaces too) or one of the agent's skills or packs, so a Claude Code command
of yours that happens to start the same way (`/reportbug`, `/assignee`) still goes to the agent as typed. The one
clash left: your own command named exactly like a command plus an agent's name (`/reportbob` with an agent bob) is
taken as Juno's; add a space to it, or rename it. Commands with nothing after them (`/stop`, `/new`…) and the PR
commands (whose text after them is optional) are only matched whole. Autocomplete offers names and skills in both
forms.

Autocomplete: `/` lists the commands available, then agent names after the ones that take one (skill and pack names
after `/activate`). ↑ / ↓ choose; Enter
on something complete (`/resume`, `/report all`, `/cantalkto jim`) sends it at once, Enter on one that still needs
more (`/assign` → a name) fills it in; Tab only fills in; Esc closes the list. (While the list shows, JavaFX hands
these keys to the list's popup rather than the input, so the list answers them too.)

## 9. Folders and PRs
- **Folders** (toolbar toggle): any folders you add (notes, a project, your dev directory), listed in order in
  `settings.json`. Each is a collapsible tree; a line separates them. Re-order with ↑ / ↓, the right-click menu or by
  dragging one onto another; "Remove from the list" deletes nothing. Trees list a folder when it's opened; dot-entries
  are hidden; only UTF-8 text files up to 2 MB open.
- Files and folders: new, rename, delete, **cut, copy and paste** (Ctrl+X / Ctrl+C / Ctrl+V or the menu; files
  copied elsewhere on the system clipboard paste too). A cut item shows faded until pasted; pasting moves it. Drag and
  drop moves too. All of these work across listed folders: the trees are only drawn apart, and moves, copies and the
  undo history span all of them (a move to another drive is a copy then delete). A paste or move onto a name already
  there is refused, copy and cut alike (never renamed, never overwritten). A listed folder itself can't be cut, copied
  or deleted.
- Moves, deletes, pastes, undo and redo run off the UI thread, one at a time, so a big copy (across drives, or into
  the trash) never freezes the window: meanwhile the tree takes no input and, after a quarter of a second, says what
  it is doing ("Moving notes…"). Closing Juno waits for one under way.
- **Listed folders inside one another** (dev listed, and dev/notes listed too): each tree keeps its own selection and
  open folders, so refreshing or acting in one never jumps to the same folder seen in the other. Open tabs follow a
  file by its place on disk, whichever tree opened it. Moving or deleting a listed folder from inside another doesn't
  update the list: it shows as missing until removed or re-added.
- **Undo / redo** (Ctrl+Z; Ctrl+Y or Ctrl+Shift+Z; also in the right-click menu, which names the step): new, rename,
  delete, cut and paste, copy and paste (several pasted files are one step), drag and drop, and changes to the list
  (add, remove, reorder, worktree switch). Text inside an open file has the editor's own undo (below). The history lasts while
  Juno is open (up to 200 steps). An undo that would overwrite something, or whose item changed on disk since, is
  refused with a message and stays to try again.
- **Delete** moves the item into `~/.juno/trash/<run>/` (a rename on the same drive, a copy then delete across
  drives), so undo can put it back. When Juno closes, each held item goes back to where it was and from there to the
  system trash (so the system's Restore returns it there; if its place is taken, it's trashed from the holding folder).
  A run left by a crash is handled the same way on the next start. Where Java has no system trash (some Linux
  desktops), held items stay in `~/.juno/trash` and are removed after 30 days.
- **Editor:** tabs, autosave (0.7 s after typing, Ctrl+S, on leaving), a scrollbar, Ctrl + / Ctrl − / Ctrl 0 and
  Ctrl+wheel for the text size (remembered). Markdown files are formatted (headings, emphasis, code, quotes, lists,
  links). A margin marks lines added (green) or changed (blue) since the last commit, and where lines were deleted
  (red), beside each line's number. A file changed on disk is never overwritten unasked: a notice above the text
  offers **Discard my edits** (load the disk's version) or **Save mine over it** (the buttons never shrink to "…"). Open files are looked at every two seconds (and on any
  refresh): a file deleted outside Juno (an agent, Explorer) closes its tab, unless the tab has unsaved edits, which
  then stay with a notice. Deleting in the tree closes its tabs at once.
- **The open file** (the selected tab) is marked in the tree: a blue bar and text, on its row in every listed folder
  that shows it. Folders are never opened to show it.
- **Editing a file:** Ctrl+X / Ctrl+C / Ctrl+V, and a right-click menu: Cut and Copy on a selection (right-clicking
  on it keeps it), Paste anywhere (right-clicking elsewhere puts the caret there first), Select all. The clipboard
  holds plain text (RichTextFX's own styled copy can't be read back on current JavaFX, so its paste did nothing).
  The editor's undo and redo (Ctrl+Z; Ctrl+Y or Ctrl+Shift+Z) step through text edits only (typing, cut, paste,
  delete), never caret moves, the Markdown styling or the Ctrl-hover underline, and stop at the file as it was
  opened or reloaded from disk.
- **Ctrl+F** in an open file: a find bar above the text (the selected text, one line of it, filled in): "n of m",
  Enter / F3 for the next match, Shift+Enter / Shift+F3 for the previous one (wrapping round), **Aa** to match case,
  Esc to close. **Ctrl+F in the tree** searches file and folder names inside the listed folder of the selected row only
  (each listed folder is its own tree): names containing what you type, case ignored, those starting with it first;
  hidden entries and `node_modules`, `__pycache__`, `venv` are skipped, and a search stops after 200,000 entries or 300
  matches. The results replace the tree until Enter (or a double-click) opens the file, or shows the folder, in the
  tree; Esc goes back.
- **Ctrl+click** a name (class, method, function) to go to its declaration, as in IntelliJ: hovering with Ctrl
  underlines it; the declaration is found by scanning the source files of the listed folder (skipping dot folders,
  `node_modules`, `target`, `build`…); one hit opens it at the line, several give a menu.
- **Worktrees:** a listed folder in a repository with several git worktrees shows ⑂ and their count; its menu switches
  the folder to another worktree. The list is re-read every 10 seconds, so a worktree an agent adds appears.
- **Timers:** the 10-second worktree scan and the 2-second look at open files run on a background scheduler with a
  fixed delay, handing the work to the UI thread only when the last hand-over is done. They were JavaFX timelines,
  which run every cycle they missed: after hours asleep, thousands of git scans started at once and the UI thread
  re-read open files thousands of times, freezing Juno ("not responding") and slowing the whole computer; a running
  timeline also kept JavaFX drawing 60 times a second.
- One agent's pane can sit beside the files (the same pane, lent from the board).
- **PRs** (toolbar toggle): the PRs/MRs agents opened through the proxy, newest first; Open, Copy link, Close (closing
  never touches the PR/MR). Kept in `prs.json`. One opened another way (`gh`, `glab`, a push) is added when the agent
  calls `add_pr`, which it's told to do; Juno takes it only when the link's repository is a remote of one of the
  agent's folders. For a repository outside them, the agent is told to ask you to add that folder and then call again,
  so you choose whether it's listed (a fix needed in project B while working on project A). A folder's repository
  counts when one of its remotes has the same `owner/repo` on any host name (an SSH alias such as
  `git@work-gitlab:group/app`), or it's a fork (a remote with the same repository name) that has the PR's branch. The link is the answer's `html_url`/`web_url`, else such a field
  anywhere in it, else any PR/MR link in its text, else built from the key's host, the project and the number
  (GitLab's MCP answer isn't documented; GitLab 19.3 renamed `create_merge_request` to `save_merge_request`, both are
  recognised). Open uses the system's own opener when Java's isn't there (often on macOS and Linux).

## 10. Talking to Claude Code
- Juno runs `claude -p --input-format stream-json --output-format stream-json --verbose --forward-subagent-text` per
  agent, writes messages to stdin and parses events from stdout (the protocol of Anthropic's Agent SDKs). On Windows,
  npm-installed CLIs go through `cmd.exe /c`.
- Per launch: `--model`, `--effort` (when set), `--add-dir` for every folder after the first, `--settings <run>/permissions.json`
  (`permissions.allow`: Juno's tools the agent may call, the host's read-only tools, the agent's always-allowed rules;
  `permissions.deny`: Juno's refused tools), `--append-system-prompt-file`
  (§11), `--mcp-config` (Juno's server and the host proxy), `--permission-prompt-tool`, `--plugin-dir` (skill packs),
  `--chrome` (Claude in Chrome), `--resume <session>`; environment `JUNO_AGENT_ID` and the git settings of §5.3.
  Agents also get your own MCP servers; **Juno** gets `--strict-mcp-config`, no skills, no Chrome, no host servers, and
  `Bash`, `Edit`, `Write`, `MultiEdit`, `NotebookEdit` denied (checked: denied tools leave the tool list).
- **Programs agents start** (a dev server, a skill's mock-up server) are remembered at each turn's end and when the
  process closes, and ended when Juno closes or the agent is archived; an agent closed for being idle leaves them
  running. (One kept running after its agent's process closed, holding a skill copy, until it ended itself.)
- **Skills are copied per launch** into `run/plugins-<time>`, never into a folder an earlier launch used. A program an
  agent started can keep running from inside its skill copy after the agent stops: the brainstorming skill's mock-up
  server `cd`s into its `scripts` folder and stays up to 4 hours. Windows can't delete a folder in use, and when every
  launch rebuilt the same `run/plugins`, the agent couldn't start ("Couldn't start …: … The process cannot access the
  file because it is being used by another process"). Now `run/` is cleared as far as it can be when a process ends
  (the token files always), and copies left in use are removed at a later launch once they're free.
- **Rules go in a file, never on the command line.** They used to be one `--allowedTools` argument. Java on Windows
  doesn't escape a `"` inside an argument, so a rule with a quote in it (`Bash(CHROME_BIN="/c/Program:*)`) merged every
  later argument into it: the agent started with no `--mcp-config`, `--permission-prompt-tool`, `--chrome` or
  `--resume`, so a new conversation with no Juno, where everything needing approval was refused ("This command requires
  approval") with no card.
- **Version check:** a minimum Claude Code version (2.1.314, the one the flags were verified with); missing or older →
  a clear message, a banner in the main window, and agents fail to start with the same message.
- A `Provider` interface holds everything CLI-specific, so another CLI could be added.

```
juno
├── app        JavaFX entry point, main window, toolbar
├── model      agents, keys, settings, board layout, PR entries (plain data, JSON)
├── store      ~/.juno persistence; folder trees, Folders undo and trash, symbol search
├── provider   Provider interface + AgentEvent types
│   └── claude ClaudeCodeProvider: command line, stream-json parser, version check, auth commands
├── runtime    AgentRuntime, AgentProcess, Journal, Orchestration (links, tasks, reports), commands, host access,
│              Claude Code sign-in (/login)
├── comms      JunoMcpServer, links, loop guard, permission rules, host MCP client and REST checks
├── git        git helpers: credential helper environment, worktrees, line changes
├── prompts    built-in prompt templates (§11)
├── skills     skill library and bundled packs
└── ui         board, panes and output, agent editor, inbox, agent list, settings pages, Folders view, PRs and
               Archived tabs
```

## 11. Built-in prompts
All text Juno sends to agents lives in `src/main/resources/juno/prompts/` (format in its `README.md`):
`agent.md` (a few lines appended to every agent's system prompt: who it can talk to and the blocks it may receive;
close browser tabs it opened, and since it can't end Chrome's debugging session, tell the user they can close it), `juno.md` (Juno's), `commands/` (the two PR commands), `tools/` (MCP tool
descriptions), `results/` (tool answers and refusals), `wrappers/` (tasks, messages, reports, report requests, link
notices, the loop guard), `resume-recap.md`.

## 12. Non-negotiables
- GitHub/GitLab tokens only through the agent's own key: temporary `mcp.json` (deleted when the process ends); tokens
  never in prompts or logs. Likewise the code pasted during `/login`: straight to Claude Code's input, never shown,
  journaled or sent to an agent.
- Session id, status, links and an event journal are saved as they happen; after a crash an agent shows ⏸ and `/resume`
  continues the same conversation.
- Working/idle follows the agent's output events, not message counts.
- Token usage and context size recorded per turn for every agent.

## 13. Verification status and open items
**Verified (v2, still applies):** the Keys Test on GitHub; a PR opened through the proxy and its PRs-tab entry;
`/checkforcomments` waiting for decisions; `/checkformergeconflicts` on a clean PR; crash recovery; the usage meter.

**Verified for v3:** unit tests for the runtime with a stand-in CLI (turns end Done, a message typed mid-turn goes into
the running turn, permissions with always-allow rules, interruption and resume, editing restarts the process, links,
the loop guard and its limit from Settings, link notices reaching a working agent at once, `/cantalkto` with a
message, `/login` with a stand-in login (the pasted code goes to it and nowhere else, a wrong code, `/stop`,
`/logout`), tasks and reports to Juno, `/assign` (also with names that have spaces), `/report`, archive and restore, and
deleting from the archive removing the transcripts of every conversation); Folders undo/redo and the trash (unit tests, and on Windows a held file went to the Recycle Bin on closing
with its own folder as the restore location); the real window for the board, the output, the agent editor, the
settings pages, the Archived tab (archive, restore) and the Folders view (several folders, separators, reorder,
collapse, text size, git margin, the worktree switcher, Ctrl+click, cut, copy and paste, undo and redo, an agent
beside the files, change-on-disk conflicts, and a listed folder inside another: refresh keeps its own selection, and
a cut and paste inside the outer one keeps a tab opened from the inner one); the file editor with real key presses
and clicks (Ctrl+X/C/V, the right-click menu, undo and redo of typing, cut, paste and Delete only, nothing to undo
right after opening); the output's scrolling with the real mouse wheel (no frame off the bottom while following, the
top line kept while scrolled up as blocks above and on screen change; the old code failed both); the open file marked
in the tree, and a tab closing when its file is deleted outside Juno; full-width Remove buttons beside a long rule.
Unit tests: rules proposed for every part of a compound command (cd, pipes, here-documents, continued lines,
subshells), no duplicate rules, one "always allow" answering other waiting requests, `/activate`, hiding Juno,
commands with or without a space, and questions (answers in the SDK's shape, typed answers, Skip, rules never
answering). The question card in the real window (choices clicked, Answer sent the right answers back); the file
tab's tooltip showing its path. Rules passed in a settings file (a quoted rule stays one value; the real CLI drops denied
tools from its list); variables in front of a command. A deleted transcript starting a fresh session with a recap (fake CLI). Cards and questions waiting past 60 s (the `timeout` in `mcp.json`, read from Claude Code 2.1.314; not yet seen working with a signed-in run), a typed reply to a question, `/compact` sent alone (fake CLI). Shift+Enter in the input, Ctrl+F in a file and in the tree, the About statuses on one line, the band and edge on your messages (real window). A typed message answering waiting permission cards, a card closed when Claude Code reports its call failed (fake CLI). PR/MR links found nested, in prose and built from the host (unit). `/worktreesandbranches` against a repository with a worktree (unit). Line numbers, the file notice's buttons, the Keys page for GitLab, the pane top bar without folder or branch (real window). That JavaFX timelines run every missed cycle (a 20 s pause fired a 1 s timeline 20 times at once); the fix itself not yet seen after a real sleep. Permission modes on the command line, read-only commands, proposals from the commands that made junk rules, and `add_pr` refused for a repository outside the folders then taken once the folder is added (fake CLI and unit). The Permissions choice in the agent editor (real window). Read-only commands only inside the folders, the commands that ran or wrote things after all, auto mode refused at launch falling back to Ask and sending the message again, `add_pr` for an SSH alias and a fork, and the token files left out of the skill rule (fake CLI and unit). Ending the programs agents started: not checked with a real skill server. `/clear` (pane only, same session, kept after a restart), a long journal loading only its end with the meters counted over all of it, "Show earlier", and `/conversations` (sessions recorded per conversation, opening one resumes its own session, or sends the recap when Claude Code no longer has it), with a fake CLI and in the real window.

**Still to verify:**
- v3 agents against the real Claude Code (the scratch config's login had expired at the time of writing).
  Including: that `AskUserQuestion` reaches `--permission-prompt-tool` in `-p` mode and takes the answers as the SDK
  documents (the SDK's `canUseTool` gets it; the prompt tool is expected to behave the same), and that agents follow
  the prompt and stop at their question; and that "always allow" stops repeat prompts with real commands, with the
  rules now in a `--settings` file (that the CLI reads the file and applies `deny` was checked; `allow` needs a
  signed-in run).
- `/login` signing in for real (the browser page, its code pasted in a pane). Checked so far: what `claude auth login`
  prints and that it waits for a code, and `claude auth status --json` on a config folder that isn't signed in.
- The PR commands' new steps (remote check, `gh` / `glab`, asking for the link or the branch) against a real host.
- Everything on GitLab (tool names from its documentation); the `<name>.ghe.com` MCP URL.
- GitHub with real data: a PR that really has merge conflicts, reading issues, a private repository.
- A coder driving a web app through Claude in Chrome end to end; whether agents close their browser tabs.
- The system trash, and the taskbar/dock icon, on macOS and Linux.
- Real mouse drags (pane swap, tree moves, dividers); the underlying moves are tested.
- Whether the occasionally blurry pane input of v2 is gone with the split-pane board (v2 placed panes at fractional
  positions; JavaFX split panes snap them).
