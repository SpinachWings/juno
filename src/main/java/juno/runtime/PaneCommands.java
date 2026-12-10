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
        if (!text.startsWith("/")) return send(a, text);
        Parsed c = parse(text);
        boolean juno = Orchestration.isJuno(a);
        String args = c.args();
        switch (c.name()) {
            case "stop" -> { return said(runtime.stop(a), "Stopping " + a.name + "…"); }
            case "resume" -> { return said(runtime.resume(a), null); }
            case "new" -> { return said(runtime.newConversation(a), "New conversation from the next message."); }
            case "compact" -> { return said(runtime.compact(a), null); }
            case "help" -> { return new Outcome.Help(available(a)); }
            case "cantalkto", "stoptalkingto" -> {
                if (args.isBlank()) return new Outcome.Said("Usage: /" + c.name() + " <name>", "warn");
                return said(runtime.orchestration().linkByUser(a, args, c.name().equals("cantalkto")), null);
            }
            case "checkforcomments", "checkformergeconflicts" -> {
                if (juno) return new Outcome.Said("/" + c.name() + " is for agents working on a branch, not Juno.", "warn");
                return send(a, AgentPrompts.command(c.name(), a, args));
            }
            case "assign" -> {
                if (!juno) return new Outcome.Said("/assign works only in Juno's pane.", "warn");
                String[] parts = args.split("\s+", 2);
                if (parts[0].isBlank() || parts.length < 2 || parts[1].isBlank()) {
                    return new Outcome.Said("Usage: /assign <name> <task>", "warn");
                }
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

    private Outcome send(Agent a, String text) {
        runtime.send(a, text, "user");
        return new Outcome.Sent();
    }

    private static Outcome said(String error, String ok) {
        if (error != null) return new Outcome.Said(error, "warn");
        return ok == null ? new Outcome.Sent() : new Outcome.Said(ok, "dim");
    }
}
