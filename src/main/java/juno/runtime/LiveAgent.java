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
    /** The permission mode the running process was started with, and whether it has said anything yet. */
    String launchedMode;
    boolean heard;
    /** The last message sent, with its notices: sent again when a launch in auto mode is refused (design §7.4). */
    String lastSent;
    /**
     * Programs the agent's processes started (seen at each turn's end): one can outlive its process (a skill's
     * mock-up server once Claude Code closed after the idle timeout), so they're ended when Juno closes or the agent is
     * archived (design §10).
     */
    final java.util.Set<ProcessHandle> children = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** This process's clients of the host MCP servers, with the key's token (design §6). Gone with the process. */
    final Map<String, HostAccess.Upstream> upstreams = new LinkedHashMap<>();
    boolean stopRequested;
    long lastActivity = System.currentTimeMillis();
    final Map<String, PendingPermission> permissions = new LinkedHashMap<>();
    /** The end of the current conversation (design §7.6): at most twice a pane's window, after the last /clear. */
    final List<AgentEvent> history = new ArrayList<>();
    /** How many events of the current conversation's journal come before {@link #history}. */
    int hidden;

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

    /** The end of the current conversation (for a pane being built). */
    public List<AgentEvent> history() {
        synchronized (history) {
            return List.copyOf(history);
        }
    }

    /** {@link #history()} and how many earlier events it leaves out ("Show earlier"), taken together. */
    public Journal.Tail view() {
        synchronized (history) {
            return new Journal.Tail(List.copyOf(history), hidden);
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
