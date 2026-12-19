package juno.runtime;

import java.util.List;

/** The slash commands Juno adds to Claude Code (design §8). The About page, autocomplete and /help read this list. */
public final class CommandRegistry {
    public enum Scope {
        ANY_PANE("Any agent"), JUNO_ONLY("Juno's pane");

        public final String label;

        Scope(String label) {
            this.label = label;
        }
    }

    public record Command(String name, String usage, Scope scope, String description) {}

    private static final List<Command> COMMANDS = List.of(
            new Command("cantalkto", "/cantalkto <name> [message]", Scope.ANY_PANE,
                    "Link this agent and <name> so they can message each other; a message after the name is sent to "
                            + "this agent with the news, e.g. what to work out together."),
            new Command("stoptalkingto", "/stoptalkingto <name>", Scope.ANY_PANE, "Close that link."),
            new Command("checkforcomments", "/checkforcomments", Scope.ANY_PANE,
                    "Go through the review comments on the PR/MR of the current branch, one decision at a time."),
            new Command("checkformergeconflicts", "/checkformergeconflicts", Scope.ANY_PANE,
                    "Resolve the merge conflicts of the PR/MR of the current branch, one file at a time."),
            new Command("activate", "/activate <skill> [message]", Scope.ANY_PANE,
                    "Load and follow a skill (or a pack's entry skill: /activate superpowers) from your next message, "
                            + "or from the message typed after it. Repeat to cancel."),
            new Command("stop", "/stop", Scope.ANY_PANE, "Interrupt the current turn; the conversation is kept."),
            new Command("resume", "/resume", Scope.ANY_PANE,
                    "Continue an interrupted or failed agent, with a recap of what it had done."),
            new Command("login", "/login", Scope.ANY_PANE,
                    "Sign Claude Code in for every agent (a browser page; paste its code here if it shows one)."),
            new Command("logout", "/logout", Scope.ANY_PANE, "Sign Claude Code out (every agent)."),
            new Command("clear", "/clear", Scope.ANY_PANE,
                    "Empty the pane; the agent remembers everything (Show earlier brings it back). /new starts afresh."),
            new Command("new", "/new", Scope.ANY_PANE,
                    "Start a new conversation: a new pane and a new session (Claude Code's /clear)."),
            new Command("conversations", "/conversations", Scope.ANY_PANE,
                    "Earlier conversations, to open one again."),
            new Command("compact", "/compact", Scope.ANY_PANE, "Summarise the conversation to free context."),
            new Command("worktreesandbranches", "/worktreesandbranches", Scope.ANY_PANE,
                    "Each of the agent's folders: the branch checked out, and its repository's worktrees and branches."),
            new Command("help", "/help", Scope.ANY_PANE, "The commands available here."),
            new Command("assign", "/assign <name> <task>", Scope.JUNO_ONLY,
                    "Give <name> a task without spending Juno's tokens; its report comes back to Juno."),
            new Command("report", "/report <name>", Scope.JUNO_ONLY,
                    "Ask <name>, or all, for a short report; the answers come back to Juno."));

    private CommandRegistry() {}

    public static List<Command> all() {
        return COMMANDS;
    }

    public static List<Command> ofScope(Scope scope) {
        return COMMANDS.stream().filter(c -> c.scope() == scope).toList();
    }
}
