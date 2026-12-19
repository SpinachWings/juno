package juno.runtime;

import juno.model.Agent;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * What a pane does with typed input (design §8): Juno's own commands are handled here; everything else, plain text and
 * any other {@code /command} (Claude Code's custom commands and skills), goes to the agent as Claude Code would take it.
 */
public final class PaneCommands {
    /** What the pane should do besides showing the agent's events. */
    public sealed interface Outcome {
        record Sent() implements Outcome {}
        record Said(String text, String level) implements Outcome {}
        record Help(List<CommandRegistry.Command> commands) implements Outcome {}
        /** /conversations: the pane shows the agent's conversations to open one again. */
        record Conversations() implements Outcome {}
    }

    private final AgentRuntime runtime;

    public PaneCommands(AgentRuntime runtime) {
        this.runtime = runtime;
    }

    /** A parsed {@code /command}: its name and the text after it. */
    record Parsed(String name, String args) {}

    static Parsed parse(String input) {
        String body = input.strip().substring(1);
        int space = body.indexOf(' ');
        String word = (space < 0 ? body : body.substring(0, space)).toLowerCase(Locale.ROOT);
        return new Parsed(word, space < 0 ? "" : body.substring(space + 1).strip());
    }

    /** Commands available in this agent's pane. */
    public List<CommandRegistry.Command> available(Agent a) {
        List<CommandRegistry.Command> out = new ArrayList<>(CommandRegistry.ofScope(CommandRegistry.Scope.ANY_PANE));
        if (Orchestration.isJuno(a)) {
            out.removeIf(c -> c.name().equals("cantalkto") || c.name().equals("stoptalkingto")
                    || c.name().startsWith("checkfor") || c.name().equals("activate"));
            out.addAll(CommandRegistry.ofScope(CommandRegistry.Scope.JUNO_ONLY));
        }
        return out;
    }

    public Outcome handle(Agent a, String input) {
        String text = input.strip();
        if (text.isEmpty()) return new Outcome.Said("", "dim");
        if (runtime.loginRunningIn(a)) {
            // While /login runs here, what is typed is the code from the browser: for Claude Code, not the agent.
            if (text.equalsIgnoreCase("/stop")) {
                runtime.cancelLogin();
                return new Outcome.Said("", "dim");
            }
            if (!text.startsWith("/")) {
                runtime.loginInput(text);
                return new Outcome.Said("", "dim");
            }
        }
        if (!text.startsWith("/")) {
            LiveAgent.PendingPermission q = runtime.pendingQuestion(a);
            if (q == null) {
                // A permission card waits: the agent can't read anything until it's answered, so this answers it.
                if (runtime.interjectOnPermissions(a, text)) return new Outcome.Said("", "dim");
                return send(a, text);
            }
            // The agent is waiting on a question: what is typed is the user's own reply to all of it, not a choice.
            return said(runtime.replyToQuestion(a, q.id, text), null);
        }
        Parsed c = glued(a, text);
        boolean juno = Orchestration.isJuno(a);
        String args = c.args();
        switch (c.name()) {
            case "activate" -> {
                if (args.isBlank()) return new Outcome.Said("Usage: /activate <skill> [message]", "warn");
                String[] p = args.split("\\s+", 2);
                AgentRuntime.ActivateResult r = runtime.activate(a, p[0]);
                if (r.refused()) return new Outcome.Said(r.text(), "warn");
                if (p.length > 1 && !p[1].isBlank()) {
                    if (a.pendingSkill == null) runtime.activate(a, p[0]); // it was queued already: keep it, don't cancel
                    return send(a, p[1]); // the skill rides along with it
                }
                return new Outcome.Said(r.text(), "info");
            }
            case "stop" -> { return said(runtime.stop(a), "Stopping " + a.name + "…"); }
            case "resume" -> { return said(runtime.resume(a), null); }
            case "login" -> { return said(runtime.login(a), null); }
            case "logout" -> {
                runtime.logout(a);
                return new Outcome.Said("Signing Claude Code out…", "dim");
            }
            case "clear" -> { return said(runtime.clearPane(a), null); }
            case "new" -> { return said(runtime.newConversation(a), "New conversation from the next message."); }
            case "conversations" -> {
                if (a.turnOpen) return new Outcome.Said("Not while " + a.name + " is working.", "warn");
                return new Outcome.Conversations();
            }
            case "compact" -> { return said(runtime.compact(a), null); }
            case "help" -> { return new Outcome.Help(available(a)); }
            case "worktreesandbranches" -> { return new Outcome.Said(worktreesAndBranches(a), "info"); }
            case "cantalkto" -> {
                if (args.isBlank()) return new Outcome.Said("Usage: /cantalkto <name> [message]", "warn");
                String[] p = nameAndRest(args);
                String err = runtime.orchestration().linkByUser(a, p[0], true);
                if (err != null || p[1].isBlank()) return said(err, null);
                return send(a, p[1]); // the link notice rides along with it
            }
            case "stoptalkingto" -> {
                if (args.isBlank()) return new Outcome.Said("Usage: /stoptalkingto <name>", "warn");
                return said(runtime.orchestration().linkByUser(a, args, false), null);
            }
            case "checkforcomments", "checkformergeconflicts" -> {
                if (juno) return new Outcome.Said("/" + c.name() + " is for agents working on a branch, not Juno.", "warn");
                return send(a, AgentPrompts.command(c.name(), a, args));
            }
            case "assign" -> {
                if (!juno) return new Outcome.Said("/assign works only in Juno's pane.", "warn");
                String[] parts = splitName(args);
                if (parts == null) return new Outcome.Said("Usage: /assign <name> <task>", "warn");
                return said(runtime.orchestration().assignByUser(parts[0], parts[1]), null);
            }
            case "report" -> {
                if (!juno) return new Outcome.Said("/report works only in Juno's pane.", "warn");
                if (args.isBlank()) return new Outcome.Said("Usage: /report <name> or /report all", "warn");
                return said(runtime.orchestration().reportByUser(args), null);
            }
            default -> { return send(a, text); } // Claude Code's own: custom commands, skills
        }
    }

    /** Juno's commands that need something after them: a name, or a skill. */
    static final List<String> WITH_ARGUMENT = List.of("stoptalkingto", "cantalkto", "activate", "assign", "report");

    /**
     * {@code /cantalktobob} as {@code /cantalkto bob}, for every command that needs something after it (design §8). Only
     * when what follows really is an agent's name (or {@code all} for /report) or one of the agent's skills; anything
     * else ({@code /reportbug}, a Claude Code command of yours) stays as typed and goes to the agent.
     */
    Parsed glued(Agent a, String input) {
        Parsed c = parse(input);
        if (CommandRegistry.all().stream().anyMatch(x -> x.name().equals(c.name()))) return c;
        String body = input.strip().substring(1);
        for (String cmd : WITH_ARGUMENT) {
            if (!c.name().startsWith(cmd) || c.name().length() == cmd.length()) continue;
            String rest = body.substring(cmd.length()).strip();
            boolean ours = cmd.equals("activate") ? runtime.hasSkill(a, rest.split("\\s+", 2)[0])
                    : startsWithName(rest, cmd.equals("report"));
            if (ours) return new Parsed(cmd, rest);
        }
        return c;
    }

    /** Whether {@code text} starts with an agent's name (Juno's too), case ignored, or with {@code all}. */
    private boolean startsWithName(String text, boolean allowAll) {
        String lower = text.toLowerCase(Locale.ROOT);
        List<String> names = new ArrayList<>();
        for (Agent x : runtime.all()) names.add(x.name.toLowerCase(Locale.ROOT));
        if (allowAll) names.add("all");
        for (String n : names) {
            if (lower.equals(n) || lower.startsWith(n) && Character.isWhitespace(lower.charAt(n.length()))) return true;
        }
        return false;
    }

    /**
     * {@code <name> <task>}: the longest agent name the text starts with (names may have spaces), else its first word.
     * Null when there is no task after the name.
     */
    String[] splitName(String args) {
        String lower = args.toLowerCase(Locale.ROOT);
        String best = null;
        for (Agent x : runtime.agents()) {
            String n = x.name.toLowerCase(Locale.ROOT);
            if (lower.strip().equals(n)) return null; // a name, no task
            if (lower.startsWith(n) && lower.length() > n.length() && Character.isWhitespace(lower.charAt(n.length()))
                    && (best == null || n.length() > best.length())) best = n;
        }
        String[] parts = best != null
                ? new String[] {args.substring(0, best.length()), args.substring(best.length()).strip()}
                : args.split("\\s+", 2);
        if (parts.length < 2 || parts[0].isBlank() || parts[1].isBlank()) return null;
        return parts;
    }

    /** {@code <name> [message]}: the longest agent name the text starts with (or all of it), and what follows. */
    String[] nameAndRest(String args) {
        String lower = args.toLowerCase(Locale.ROOT).strip();
        for (Agent x : runtime.agents()) if (lower.equals(x.name.toLowerCase(Locale.ROOT))) return new String[] {args.strip(), ""};
        String[] p = splitName(args);
        return p != null ? p : new String[] {args.strip(), ""};
    }

    /**
     * For each folder the agent has: the branch checked out there and every worktree of its repository with its branch
     * (an agent may work in a worktree beside the folder). Replaces the branch once shown in the pane's top bar, which
     * couldn't say which folder it belonged to.
     */
    static String worktreesAndBranches(Agent a) {
        if (a.folders.isEmpty()) return a.name + " has no folders.";
        StringBuilder sb = new StringBuilder();
        for (String f : a.folders) {
            java.nio.file.Path folder = java.nio.file.Path.of(f);
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(f);
            if (!java.nio.file.Files.isDirectory(folder)) {
                sb.append("\n  (missing)");
                continue;
            }
            String branch = juno.git.Git.currentBranch(folder);
            if (branch.isBlank()) {
                sb.append("\n  not a git repository");
                continue;
            }
            sb.append("\n  branch: ").append(branch);
            List<juno.git.Git.Worktree> trees = juno.git.Git.worktrees(folder);
            if (trees.size() > 1) {
                sb.append("\n  worktrees:");
                java.nio.file.Path here = folder.toAbsolutePath().normalize();
                for (juno.git.Git.Worktree w : trees) {
                    boolean mine = w.path().toAbsolutePath().normalize().equals(here);
                    sb.append("\n    ").append(w.path()).append(" · ").append(w.branch().isBlank() ? "(detached)" : w.branch())
                            .append(mine ? "  ← this folder" : "");
                }
            }
        }
        return sb.toString();
    }

    private Outcome send(Agent a, String text) {
        runtime.send(a, text, "user");
        return new Outcome.Sent();
    }

    private static Outcome said(String error, String ok) {
        if (error != null) return new Outcome.Said(error, "warn");
        return ok == null ? new Outcome.Sent() : new Outcome.Said(ok, "dim");
    }
}
