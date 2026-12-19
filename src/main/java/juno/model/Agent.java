package juno.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.List;

/**
 * An agent (design §3): Claude Code with a name, folders, model, effort and keys. Saved in
 * {@code ~/.juno/agents/<id>/agent.json} as things happen; runtime-only state (the process, pending permission
 * requests) lives in {@code juno.runtime}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class Agent {
    public enum Status {
        @com.fasterxml.jackson.annotation.JsonEnumDefaultValue IDLE("Idle", ""),
        WORKING("Working", ""),
        DONE("Done", ""),
        PERMISSION("Needs you", "🔐"),
        FAILED("Failed", "⚠"),
        INTERRUPTED("Interrupted", "⏸");

        public final String label;
        public final String icon;

        Status(String label, String icon) {
            this.label = label;
            this.icon = icon;
        }

        /** Whether the user has to act before the agent goes on (the inbox lists these). */
        public boolean needsUser() {
            return this == PERMISSION || this == FAILED || this == INTERRUPTED;
        }
    }

    public String id;
    public String name = "";
    public String colour = "#6FD6FF";
    /** The folders it works in: the first is its working folder, the rest are added directories. Empty: a private one. */
    public List<String> folders = new ArrayList<>();
    /** Blank = Claude Code's default. */
    public String model = "";
    public String effort = "";
    /** GitHub and GitLab keys (Settings → Keys ids); null for none. */
    public String githubKeyId;
    public String gitlabKeyId;
    /**
     * How Claude Code asks (design §7.4): {@link #AUTO} (its auto mode: routine actions run, the rest come as cards),
     * {@link #ASK} (a card for anything not allowed by a rule) or {@link #FULL} (never asks). Agents made before this
     * read as auto.
     */
    public String permissionMode = AUTO;
    public static final String AUTO = "auto", ASK = "ask", FULL = "full";
    /** Whether the pane has said which permission mode it runs in (once, for agents made before the choice existed). */
    public boolean permissionModeShown;

    public Status status = Status.IDLE;
    /** One line shown with the status (e.g. why it failed). */
    public String statusDetail = "";
    public long statusSince;
    public boolean unread;
    public long created;
    /** When it was archived (design §7.6); 0 while it is on the board. */
    public long archivedAt;
    /** Claude Code's conversation id; null until the first message of a conversation. */
    public String sessionId;
    /**
     * Every Claude Code session id this agent has had, across {@code /new} and resumes, so deleting it from the archive
     * can remove all of Claude Code's transcripts of it.
     */
    public List<String> sessions = new ArrayList<>();
    /** Juno's id for the current conversation (names its journal). */
    public String conversationId;
    /** "Always allow for this agent" permission rules (design §7.4). */
    public List<AgentRule> rules = new ArrayList<>();
    /** Set while a turn runs, so a crash can be told from an idle shutdown. */
    public boolean turnOpen;
    public String interruptReason = "";
    /** The branch checked out in the first folder, as last seen. */
    public String branch = "";

    /** What Juno is waiting to hear back about: a task she gave, or a report she asked for. Null for nothing. */
    public String awaitingReport;
    /** Notices sent with the agent's next message (link changes, loop guard); never on their own. */
    public List<String> notices = new ArrayList<>();
    /** A skill to load with the next message (/activate), as Claude Code names it ({@code superpowers:brainstorming}). */
    public String pendingSkill;
    /** Hops of the agent-to-agent chain it is in (loop guard); 0 after a message from the user. */
    public int hop;
    /** Juno only: reports that arrived while she worked, sent together when she is next free. */
    public List<String> pendingReports = new ArrayList<>();

    /** "Always allow for this agent" (design §7.4). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AgentRule {
        public String rule = "";
        public String description = "";
        public long added;

        public AgentRule() {}

        public AgentRule(String rule, String description) {
            this.rule = rule;
            this.description = description;
            this.added = System.currentTimeMillis();
        }
    }

    public String statusText() {
        return status.icon.isEmpty() ? status.label : status.icon + " " + status.label;
    }
}
