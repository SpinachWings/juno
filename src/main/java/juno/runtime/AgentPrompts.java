package juno.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import juno.model.Agent;
import juno.prompts.Prompts;
import juno.provider.AgentEvent;
import juno.store.Json;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Renders the built-in prompts (design §11): system prompts, tool results, wrappers, the recap, command templates. */
public final class AgentPrompts {
    private AgentPrompts() {}

    /** What is appended to Claude Code's own system prompt. {@code contacts}: who the agent can talk to. */
    static String systemPrompt(Agent a, String contacts) {
        if (Orchestration.isJuno(a)) return Prompts.render(body("juno.md"), Map.of()).trim() + "\n";
        return Prompts.render(body("agent.md"), Map.of("agent_name", a.name, "contacts", contacts)).trim() + "\n";
    }

    /** A prompt file without its first-line title. */
    private static String body(String file) {
        return Prompts.load(file).replaceFirst("^# .*\n", "");
    }

    /** {@code /checkforcomments} and {@code /checkformergeconflicts}, with what was typed after the command. */
    public static String command(String name, Agent a, String args) {
        return Prompts.render(Prompts.load("commands/" + name + ".md"), Map.of("agent_name", a.name, "args", args)).trim();
    }

    public static String result(String file, String key, Map<String, ?> values) {
        return Prompts.render(Prompts.sections(Prompts.load("results/" + file + ".md")).get(key), values);
    }

    public static String wrapper(String name, Map<String, ?> values) {
        return Prompts.render(Prompts.load("wrappers/" + name + ".md"), values).trim();
    }

    public static String wrapper(String name, String key, Map<String, ?> values) {
        return Prompts.render(Prompts.sections(Prompts.load("wrappers/" + name + ".md")).get(key), values).trim();
    }

    /** The refusal for a call from an agent that has been archived meanwhile. */
    public static String agentGone() {
        return result("common", "call-failed", Map.of("reason", "this agent no longer exists"));
    }

    /** The resume recap (design §12), built from the journal. */
    static String recap(Agent a, List<AgentEvent> history, Path folder) {
        List<String> actions = new ArrayList<>();
        long at = 0;
        for (AgentEvent e : history) {
            if (e instanceof AgentEvent.UserText) actions.clear();
            if (e instanceof AgentEvent.ToolUse t && t.parent() == null) actions.add(describeTool(t, folder));
        }
        List<String> last = actions.subList(Math.max(0, actions.size() - 6), actions.size());
        Map<String, Object> v = new HashMap<>();
        v.put("when", ago(a.statusSince));
        v.put("reason", a.interruptReason == null || a.interruptReason.isBlank() ? "interrupted" : a.interruptReason);
        v.put("recent_actions", last.isEmpty() ? "none" : String.join("; ", last));
        return Prompts.render(Prompts.load("resume-recap.md"), v).trim();
    }

    /** The recap of a conversation that continues without its Claude Code session (design §7.6). */
    static String reopenRecap(String reason, String exchanges) {
        return Prompts.render(Prompts.load("reopen-recap.md"), Map.of("reason", reason, "exchanges", exchanges)).trim();
    }

    static String describeTool(AgentEvent.ToolUse t, Path folder) {
        JsonNode in;
        try {
            in = Json.MAPPER.readTree(t.input());
        } catch (Exception e) {
            return t.name();
        }
        String detail = switch (t.name()) {
            case "Bash" -> in.path("command").asText();
            case "Read", "Edit", "Write", "MultiEdit" -> relative(in.path("file_path").asText(), folder);
            case "Grep", "Glob" -> in.path("pattern").asText();
            case "WebFetch" -> in.path("url").asText();
            case "WebSearch" -> in.path("query").asText();
            default -> "";
        };
        return detail.isBlank() ? t.name() : t.name() + " " + firstLine(detail, 120);
    }

    /** A path inside {@code folder}, relative to it; other paths unchanged. */
    public static String relative(String path, Path folder) {
        if (path == null || folder == null) return path;
        String p = path.replace('\\', '/');
        String base = folder.toString().replace('\\', '/');
        if (!base.endsWith("/")) base += "/";
        return p.toLowerCase(java.util.Locale.ROOT).startsWith(base.toLowerCase(java.util.Locale.ROOT))
                ? p.substring(base.length()) : path;
    }

    /** The whole text on one line (whitespace collapsed). */
    public static String oneLine(String s) {
        return s == null ? "" : s.strip().replaceAll("\\s+", " ");
    }

    static String firstLine(String s, int max) {
        if (s == null) return "";
        String line = s.strip();
        int nl = line.indexOf('\n');
        if (nl >= 0) line = line.substring(0, nl) + " …";
        return line.length() > max ? line.substring(0, max) + "…" : line;
    }

    static String ago(long at) {
        if (at <= 0) return "earlier";
        long min = (System.currentTimeMillis() - at) / 60000;
        if (min < 1) return "just now";
        if (min < 60) return min + " min ago";
        if (min < 48 * 60) return (min / 60) + " h ago";
        return (min / 1440) + " days ago";
    }
}
