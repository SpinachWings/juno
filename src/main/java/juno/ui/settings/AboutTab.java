package juno.ui.settings;

import juno.model.Agent;
import juno.runtime.CommandRegistry;
import juno.ui.Icons;
import juno.ui.Ui;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;

/** Settings → About (design §5.1): everything a user needs to know, on one page. */
public final class AboutTab extends ScrollPane {
    private final VBox box = new VBox(8);

    public AboutTab() {
        setFitToWidth(true);
        box.setPadding(new Insets(20, 24, 28, 24));
        box.setMaxWidth(900);
        setContent(box);

        Label title = Ui.heading("Juno");
        HBox head = new HBox(12, Icons.logo(40), title);
        head.setAlignment(Pos.CENTER_LEFT);
        box.getChildren().add(head);
        text("Juno runs several Claude Code agents side by side. Each agent is plain Claude Code: it works, asks for "
                + "permission and answers exactly as Claude Code does. On top of that Juno adds three things: agents can "
                + "message each other while you've linked them, Juno (the orchestrator) can hand agents tasks and collect "
                + "their reports, and a Folders view lets you browse and edit files next to your agents.");

        section("The board");
        bullet("Each pane is one agent. ⇥ adds an agent to the right of a pane, in its row; ⤓ adds one in a new row "
                + "below. + New agent adds one next to the pane you used last.");
        bullet("Drag the line between two rows to make the whole row taller or shorter; drag the line between two panes "
                + "of a row to share its width differently. Drag a pane's top bar onto another pane to swap them.");
        bullet("Double-click a top bar (or ⤢) to fill the board; Esc restores it. ✕ hides an agent, Juno too: it keeps "
                + "running, and ☰ Agents list (right of Archived) shows it again. The board always keeps one pane.");
        bullet("An agent's output stays at the bottom while you're there. Scroll up and it stays where you are while "
                + "more comes; scroll back down and it follows again.");
        bullet("⋯ (on the pane, or beside the agent in the Agents list) opens the agent's settings: name, colour, folders, model, effort, GitHub/GitLab key, the rules you "
                + "always allowed, and Archive.");
        bullet("The Inbox lists what waits for you: permission requests, failures and interruptions. The meter at the top "
                + "right shows your Claude plan's usage limits.");

        section("Talking to an agent");
        bullet("Type in its pane and press Enter (Shift+Enter for a new line). Typing while it works adds your message to "
                + "the turn it's in, just as in Claude Code.");
        bullet("It asks for permission exactly when Claude Code would. Answer with Allow once, Always allow for the agent "
                + "(the rule is shown and can be edited first), or Deny. Always allow covers every part of a command "
                + "(cd app && npm test gets a rule for each), so the same command doesn't ask again.");
        bullet("When it needs you to decide, it stops and shows a card with the choices above the input: pick one (or "
                + "several where allowed), or type your own answer, then Answer. Skip lets it choose for itself.");
        bullet("Commands that need a name or a skill take it with or without a space: /cantalktobob is /cantalkto bob, "
                + "/activatesuperpowers is /activate superpowers.");
        bullet("Its folders: the first is the folder it works in; the others it may also use. Without any, it works in a "
                + "private empty folder.");
        bullet("Its skills: every skill pack in Settings → Skills, plus whatever your own Claude Code setup has. "
                + "/activate <skill> has it load and follow one from your next message; a pack's name means its entry "
                + "skill (/activate superpowers).");

        section("Statuses");
        GridPane statuses = grid();
        int r = 0;
        for (Agent.Status s : Agent.Status.values()) {
            statuses.addRow(r++, name((s.icon.isEmpty() ? "" : s.icon + " ") + s.label), cell(switch (s) {
                case IDLE -> "Nothing to do.";
                case WORKING -> "In the middle of a turn.";
                case DONE -> "Finished its turn; becomes Idle once you've looked at its pane.";
                case PERMISSION -> "Waiting for your answer to a permission request.";
                case FAILED -> "Couldn't start, or the turn ended with an error (shown in the pane). /resume tries again; "
                        + "/login first if Claude Code isn't signed in.";
                case INTERRUPTED -> "You stopped it, or Juno closed or crashed mid-turn. /resume continues it.";
            }));
        }
        box.getChildren().add(statuses);
        text("A dot next to an agent's name means something happened in its pane since you last looked.");

        section("Juno, the orchestrator");
        bullet("Juno is always there (her pane can be hidden, never removed). Ask her in plain words: \"give bob the login bug\", \"how is everyone "
                + "doing?\", \"let bob and jim talk\".");
        bullet("Tasks: she writes a self-contained task for an agent; when the agent finishes, its report comes back to her "
                + "and she sums it up for you. /assign gives a task without spending her tokens.");
        bullet("Reports: she can ask one agent or all of them where they stand (/report).");
        bullet("Links: two agents can message each other only while linked (/cantalkto, /stoptalkingto, or ask Juno). "
                + "A working agent hears of a new link at once, an idle one with its next message; /cantalkto jim <message> "
                + "sends this agent a message with the link, e.g. what to work out with jim. Every agent can always message "
                + "Juno. A chain of messages between agents (10 by default; Settings → Claude Code) without a message "
                + "from you stops; a message from you to either agent resets it.");

        section("Commands");
        text("Anything else you type, including Claude Code's own /commands and your skills, goes to the agent.");
        GridPane cmds = grid();
        r = 0;
        for (CommandRegistry.Command c : CommandRegistry.all()) {
            cmds.addRow(r++, mono(c.usage()), cell(c.description() + (c.scope() == CommandRegistry.Scope.JUNO_ONLY
                    ? " (Juno's pane)" : "")));
        }
        box.getChildren().add(cmds);

        section("Folders");
        bullet("+ Folder adds any folder: notes, a project, your whole dev directory. Expand and collapse them, re-order "
                + "them with ↑ / ↓ or by dragging, and remove them from the list (nothing on disk is deleted).");
        bullet("Cut (Ctrl+X), copy (Ctrl+C) and paste (Ctrl+V) files and folders in the tree, also from the right-click "
                + "menu. A cut item fades until you paste it somewhere; dragging moves too, also between listed folders. "
                + "Undo and redo cover all the listed folders together. Nothing is ever pasted or moved over a file or "
                + "folder of the same name. A big move or copy runs in the background; the tree says what it is doing.");
        bullet("Ctrl+Z undoes what you did in the tree (new, rename, delete, moves, pastes, changes to the list); Ctrl+Y "
                + "redoes it. The history lasts while Juno is open. Deleted items are kept so they can come back, and go "
                + "to your system trash when Juno closes.");
        bullet("Files open in tabs and save themselves. Ctrl + and Ctrl - change the text size, Ctrl 0 resets it. "
                + "Markdown is formatted; lines changed since the last commit are marked in the margin. The open file "
                + "is marked in the tree; if it's deleted outside Juno, its tab closes.");
        bullet("In a file, Ctrl+X, Ctrl+C and Ctrl+V cut, copy and paste, also from the right-click menu. Ctrl+Z and "
                + "Ctrl+Y undo and redo your edits to the text (moving the cursor isn't a step).");
        bullet("Ctrl+click a name (a class, method or function) to jump to where it's declared, as in IntelliJ.");
        bullet("A folder with several git worktrees shows ⑂: click it to switch the folder to another worktree.");
        bullet("One agent's pane can sit beside your files: pick it top right.");

        section("PRs");
        text("The PRs/MRs your agents opened through their key, newest first, with Open, Copy link and Close. Closing an "
                + "entry never touches the PR/MR itself. Pushing and opening PRs is up to you and the agent, as in Claude Code.");

        section("Archived");
        text("Archiving an agent (⋯ → Archive agent…) takes it off the board and keeps its conversation. The Archived tab "
                + "lists them: Restore puts one back where it left off; Delete… removes it for good, with Claude Code's "
                + "own transcripts of its conversations.");

        section("Keys");
        text("A key is a GitHub or GitLab token, stored in your OS keyring (or read from an environment variable), never "
                + "in a file, a log or a prompt. Give an agent a key in its settings: it then reaches that host with the "
                + "key only, can read and open PRs/MRs through the host's MCP tools (opening one asks you first, like any "
                + "tool Claude Code doesn't run by itself), and its commits use the key's git identity if you set one. "
                + "Without a key an agent uses your own git setup, like Claude Code. An agent can do whatever the "
                + "token (or your own setup) allows.");

        section("When things stop");
        bullet("After a crash or when Juno is closed mid-turn, agents show ⏸ Interrupted; /resume continues the same "
                + "conversation with a recap.");
        bullet("An agent's Claude Code process is closed after 10 idle minutes (Settings → Claude Code); its next "
                + "message resumes the conversation.");
        bullet("/clear empties a pane and nothing else: the agent remembers everything. /new starts a new conversation; "
                + "/conversations opens an earlier one again. If Claude Code no longer has its memory (it deletes "
                + "conversations unused for 30 days), it continues with a recap of what was said.");
        bullet("Long conversations load only their end; \"Show earlier\" above the output loads more.");
        bullet("If Claude Code can't be found or is too old, Settings → Claude Code says so; set its full path there.");
        bullet("If Claude Code isn't signed in (Settings → Claude Code says), type /login in any pane: a browser page "
                + "opens; paste the code it shows into that pane. It signs in every agent at once.");

        section("Where your data lives");
        text("Everything is under ~/.juno (or JUNO_HOME), and every write is atomic: settings.json (keys as references "
                + "only, skill packs, listed folders), agents/<id>/ (each agent's state, journals and logs; the last 10 "
                + "conversations of the past 30 days are kept), archive/<id>/ (archived agents), trash/ (files deleted in "
                + "Folders, while Juno is open), layout.json, folders.json, comms.json (links), prs.json and skills/. Juno never changes your git config or branches.");
    }

    private void section(String title) {
        Label l = Ui.subheading(title);
        VBox.setMargin(l, new Insets(14, 0, 2, 0));
        box.getChildren().add(l);
    }

    private void text(String s) {
        Label l = new Label(s);
        l.setWrapText(true);
        box.getChildren().add(l);
    }

    private void bullet(String s) {
        Label dot = new Label("•");
        dot.setMinWidth(14);
        Label l = new Label(s);
        l.setWrapText(true);
        HBox row = new HBox(4, dot, l);
        box.getChildren().add(row);
    }

    private static GridPane grid() {
        GridPane g = new GridPane();
        g.setHgap(16);
        g.setVgap(6);
        return g;
    }

    private static Node cell(String s) {
        Label l = new Label(s);
        l.setWrapText(true);
        return l;
    }

    /** A name in the first column: always on one line, however narrow the window (the text beside it wraps). */
    private static Node name(String s) {
        Label l = new Label(s);
        l.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        return l;
    }

    private static Node mono(String s) {
        Label l = new Label(s);
        l.getStyleClass().add("mono");
        l.setMinWidth(Label.USE_PREF_SIZE);
        return l;
    }
}
