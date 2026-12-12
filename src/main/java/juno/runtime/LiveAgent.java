package juno.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import juno.model.Agent;
import juno.provider.AgentEvent;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** What the runtime knows about an agent beyond its saved {@link Agent}: the process, pending requests, meters. */
public final class LiveAgent {
    public final Agent agent;
    AgentProcess process;
    String token;
    Journal journal;
    /** What the running process was started with, to tell when a settings change needs a restart. */
    String launched;
    /** This process's clients of the host MCP servers, with the key's token (design §6). Gone with the process. */
    final Map<String, HostAccess.Upstream> upstreams = new LinkedHashMap<>();
    boolean stopRequested;
    long lastActivity = System.currentTimeMillis();
    final Map<String, PendingPermission> permissions = new LinkedHashMap<>();
    final List<AgentEvent> history = new ArrayList<>();

    // Meters (design §7.3)
    public long contextTokens;
    public long contextWindow;
    public long lastTurnTokens;
    public long conversationTokens;
    public double lastTurnCost;
    public double conversationCost;
    public long lastInput, lastOutput, lastCacheRead, lastCacheWrite;
    long turnTokens;
    public String lastReply = "";

    LiveAgent(Agent agent) {
        this.agent = agent;
    }

    public boolean running() {
        return process != null && process.alive();
    }

    public List<PendingPermission> pendingPermissions() {
        synchronized (permissions) {
            // Answered ones stay in the map until their waiting thread wakes; they aren't pending any more.
            return permissions.values().stream().filter(p -> !p.answer.isDone()).toList();
        }
    }

    /** The events of the current conversation so far (for a pane being built). */
    public List<AgentEvent> history() {
        synchronized (history) {
            return List.copyOf(history);
        }
    }

    /** Claude Code's tool for asking the user to choose; it reaches Juno through the permission prompt tool. */
    public static final String QUESTION_TOOL = "AskUserQuestion";

    /** A permission prompt, or a question (AskUserQuestion), waiting for the user (design §7.4). */
    public static final class PendingPermission {
        public final String id;
        public final String tool;
        public final JsonNode input;
        public final String proposedRule;
        public final String proposedDescription;
        final CompletableFuture<ObjectNode> answer = new CompletableFuture<>();

        PendingPermission(String id, String tool, JsonNode input, String rule, String description) {
            this.id = id;
            this.tool = tool;
            this.input = input;
            this.proposedRule = rule;
            this.proposedDescription = description;
        }

        /** Whether this is the agent asking the user to choose, not asking for permission. */
        public boolean question() {
            return QUESTION_TOOL.equals(tool);
        }
    }
}
