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
                    || c.name().startsWith("checkfor"));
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
        if (!text.startsWith("/")) return send(a, text);
        Parsed c = parse(text);
        boolean juno = Orchestration.isJuno(a);
        String args = c.args();
        switch (c.name()) {
            case "stop" -> { return said(runtime.stop(a), "Stopping " + a.name + "…"); }
            case "resume" -> { return said(runtime.resume(a), null); }
            case "login" -> { return said(runtime.login(a), null); }
            case "logout" -> {
                runtime.logout(a);
                return new Outcome.Said("Signing Claude Code out…", "dim");
            }
            case "new" -> { return said(runtime.newConversation(a), "New conversation from the next message."); }
            case "compact" -> { return said(runtime.compact(a), null); }
            case "help" -> { return new Outcome.Help(available(a)); }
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

    private Outcome send(Agent a, String text) {
        runtime.send(a, text, "user");
        return new Outcome.Sent();
    }

    private static Outcome said(String error, String ok) {
        if (error != null) return new Outcome.Said(error, "warn");
        return ok == null ? new Outcome.Sent() : new Outcome.Said(ok, "dim");
    }
}
