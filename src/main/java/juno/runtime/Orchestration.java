package juno.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import juno.comms.CommsStore;
import juno.comms.JunoMcpServer;
import juno.comms.JunoMcpServer.Reply;
import juno.comms.Links;
import juno.comms.LoopGuard;
import juno.model.Agent;
import juno.model.Agent.Status;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What Juno adds to Claude Code (design §4): agents messaging each other while linked, Juno assigning tasks and
 * collecting reports, and the loop guard. Every rule is enforced here, whatever a prompt says. Runs under the
 * runtime's lock.
 */
public final class Orchestration {
    /** Juno's agent id. */
    public static final String JUNO = "juno";
    /** Agent-to-agent messages in a chain before it stops without a message from the user (fixed). */
    static final int HOP_LIMIT = 10;

    private final AgentRuntime rt;
    private final CommsStore store;
    private final LoopGuard guard = new LoopGuard();

    Orchestration(AgentRuntime rt, CommsStore store) {
        this.rt = rt;
        this.store = store;
    }

    public static boolean isJuno(Agent a) {
        return a != null && JUNO.equals(a.id);
    }

    private Agent juno() {
        return rt.juno();
    }

    // ---------------------------------------------------------------- the MCP tools (design §4.4)

    /** Why {@code a} may not call {@code tool}, or null if it may. */
    String refusal(Agent a, String tool) {
        if (JunoMcpServer.ORCHESTRATOR_ONLY.contains(tool) && !isJuno(a)) {
            return result("common", "orchestrator-only", Map.of("tool", tool));
        }
        if (tool.equals("report") && isJuno(a)) return result("report", "no-task", Map.of());
        return null;
    }

    Reply call(String agentId, String tool, JsonNode args) {
        synchronized (rt) {
            LiveAgent l = rt.live(agentId);
            if (l == null) return Reply.refused(AgentPrompts.agentGone());
            Agent me = l.agent;
            String refused = refusal(me, tool);
            if (refused != null) return Reply.refused(refused);
            return switch (tool) {
                case "list_agents" -> Reply.ok(listAgents(me));
                case "send_message" -> need(args, "to", "text") != null ? missing(args, "to", "text")
                        : sendMessage(me, args.path("to").asText(), args.path("text").asText());
                case "report" -> need(args, "text") != null ? missing(args, "text") : report(me, args.path("text").asText());
                case "assign_task" -> need(args, "to", "task") != null ? missing(args, "to", "task")
                        : assign(args.path("to").asText(), args.path("task").asText(), false);
                case "request_report" -> need(args, "to") != null ? missing(args, "to") : requestReport(args.path("to").asText());
                case "set_link" -> need(args, "a", "b") != null ? missing(args, "a", "b")
                        : setLink(args.path("a").asText(), args.path("b").asText(), args.path("open").asBoolean(true));
                default -> Reply.refused(result("common", "unknown-tool", Map.of("tool", tool)));
            };
        }
    }

    private static String need(JsonNode args, String... names) {
        for (String n : names) if (args.path(n).asText("").isBlank()) return n;
        return null;
    }

    private static Reply missing(JsonNode args, String... names) {
        return Reply.refused(result("common", "missing", Map.of("param", need(args, names))));
    }

    // ---------------------------------------------------------------- who can talk to whom (design §4.1)

    /** Who the agent can message: Juno sees everyone; others see Juno and the agents they're linked to. */
    public List<Agent> contacts(Agent a) {
        synchronized (rt) {
            if (isJuno(a)) return rt.agents();
            List<Agent> out = new ArrayList<>();
            out.add(juno());
            for (String id : store.links().of(a.id)) {
                LiveAgent l = rt.live(id);
                if (l != null) out.add(l.agent);
            }
            return out;
        }
    }

    /** For the system prompt: "Juno, bob, jim". */
    String contactsText(Agent a) {
        return String.join(", ", contacts(a).stream().map(x -> x.name).toList());
    }

    private String listAgents(Agent me) {
        List<Agent> who = contacts(me);
        if (who.isEmpty()) return result("list_agents", "nobody", Map.of());
        StringBuilder rows = new StringBuilder();
        for (Agent x : who) rows.append(result("list_agents", "agent", agentValues(x))).append('\n');
        if (!isJuno(me)) return result("list_agents", "reachable", Map.of("agents", rows.toString().strip()));
        List<String> links = new ArrayList<>();
        for (Links.Link k : store.links().all()) links.add(name(k.a) + " ↔ " + name(k.b));
        return result("list_agents", "everyone", Map.of("agents", rows.toString().strip(), "links", String.join(", ", links)));
    }

    private Map<String, Object> agentValues(Agent x) {
        Map<String, Object> v = new HashMap<>();
        v.put("name", x.name);
        v.put("status", x.statusText());
        v.put("folders", x.folders.isEmpty() ? "none" : String.join(", ", x.folders));
        v.put("context", contextPct(x));
        return v;
    }

    /** "12 %", or "unknown" before the first reply tells the window. */
    public String contextPct(Agent x) {
        LiveAgent l = rt.live(x.id);
        return l == null || l.contextWindow <= 0 ? "unknown" : Meters.percent(l.contextTokens, l.contextWindow) + " %";
    }

    private String name(String id) {
        LiveAgent l = rt.live(id);
        return l == null ? id : l.agent.name;
    }

    /** Whether two agents are linked (Juno is always reachable). */
    public boolean linked(Agent a, Agent b) {
        synchronized (rt) {
            return isJuno(a) || isJuno(b) || store.links().linked(a.id, b.id);
        }
    }

    // ---------------------------------------------------------------- messages and the loop guard

    private Reply sendMessage(Agent me, String to, String text) {
        Agent target = rt.byName(to).orElse(null);
        if (target == null) return Reply.refused(result("common", "unknown-agent", Map.of("name", to)));
        if (target == me) return Reply.refused(result("send_message", "self", Map.of()));
        if (!linked(me, target)) {
            rt.say(me, "✗ Message to " + target.name + " refused: not linked.", "warn");
            return Reply.refused(result("send_message", "not-linked", Map.of("to", target.name)));
        }
        int hop = LoopGuard.nextHop(me.hop, HOP_LIMIT);
        if (hop < 0) {
            if (!guard.isStopped(me.id, target.id)) {
                guard.stop(me.id, target.id);
                String why = "⛔ Messages between " + me.name + " and " + target.name + " stopped: the chain reached "
                        + HOP_LIMIT + " hops without a message from you. A message from you to either resets it.";
                rt.say(me, why, "bad");
                rt.say(target, why, "bad");
                rt.notify(target, AgentPrompts.wrapper("loop-guard", Map.of("other", me.name, "hop_limit", HOP_LIMIT)));
            }
            return Reply.refused(result("send_message", "hop-limit", Map.of("to", target.name, "hop_limit", HOP_LIMIT)));
        }
        target.hop = Math.max(target.hop, hop);
        rt.send(target, AgentPrompts.wrapper("message", Map.of("from", me.name, "text", text.strip())), "message");
        return Reply.ok(result("send_message", "delivered", Map.of("to", target.name)));
    }

    /** A message from the user to {@code a}: its chain starts again (design §4.4). */
    void fromUser(Agent a) {
        a.hop = 0;
        for (String other : guard.reset(a.id)) {
            LiveAgent l = rt.live(other);
            if (l != null) l.agent.hop = 0;
        }
    }

    // ---------------------------------------------------------------- tasks and reports (design §4.2, §4.3)

    /** Gives an agent a task (Juno's tool, or /assign in her pane). Its report comes back to Juno. */
    Reply assign(String to, String task, boolean byUser) {
        Agent target = rt.byName(to).orElse(null);
        if (target == null) return Reply.refused(result("common", "unknown-agent", Map.of("name", to)));
        if (isJuno(target)) return Reply.refused(result("assign_task", "not-assignable", Map.of("to", target.name)));
        target.awaitingReport = AgentPrompts.oneLine(task);
        target.hop = 0;
        if (byUser) fromUser(target);
        rt.say(juno(), "→ Task for " + target.name + (byUser ? " (from you)" : "") + ": " + AgentPrompts.oneLine(task), "info");
        rt.send(target, AgentPrompts.wrapper("task", Map.of("task", task.strip(), "by_user", byUser)), "task");
        return Reply.ok(result("assign_task", "delivered", Map.of("to", target.name)));
    }

    /** Asks one agent, or all ({@code to} = "all"), for a report (Juno's tool, or /report in her pane). */
    Reply requestReport(String to) {
        List<Agent> who;
        if (to.strip().equalsIgnoreCase("all")) who = rt.agents();
        else {
            Agent target = rt.byName(to).orElse(null);
            if (target == null) return Reply.refused(result("common", "unknown-agent", Map.of("name", to)));
            if (isJuno(target)) return Reply.refused(result("assign_task", "not-assignable", Map.of("to", target.name)));
            who = List.of(target);
        }
        if (who.isEmpty()) return Reply.ok(result("request_report", "nobody", Map.of()));
        for (Agent a : who) {
            if (a.awaitingReport == null) a.awaitingReport = "";
            rt.send(a, AgentPrompts.wrapper("report-request", Map.of()), "juno");
        }
        String names = String.join(", ", who.stream().map(a -> a.name).toList());
        rt.say(juno(), "→ Report asked from " + names + ".", "info");
        return Reply.ok(result("request_report", "asked", Map.of("who", names)));
    }

    private Reply report(Agent me, String text) {
        if (me.awaitingReport == null) return Reply.ok(result("report", "no-task", Map.of()));
        deliverReport(me, text);
        return Reply.ok(result("report", "sent", Map.of()));
    }

    /** Sends a report to Juno: at once when she's free, else with her next turn's end. */
    private void deliverReport(Agent from, String summary) {
        String task = from.awaitingReport;
        from.awaitingReport = null;
        String text = AgentPrompts.wrapper("report", Map.of("agent", from.name, "status", from.statusText(),
                "task", task == null ? "" : task, "summary", summary.strip()));
        rt.say(from, "↗ Reported to Juno.", "dim");
        Agent j = juno();
        if (j.turnOpen) {
            j.pendingReports.add(text);
            rt.saved(j);
        } else {
            rt.send(j, text, "report");
        }
    }

    /**
     * The agent's turn ended: a task it never reported on is reported with its final reply; Juno's own turn end
     * sends her the reports that arrived meanwhile.
     */
    void turnEnded(LiveAgent l) {
        Agent a = l.agent;
        if (isJuno(a)) {
            if (!a.pendingReports.isEmpty()) {
                String all = String.join("\n\n", a.pendingReports);
                a.pendingReports.clear();
                rt.send(a, all, "report");
            }
            return;
        }
        if (a.awaitingReport != null && a.status != Status.INTERRUPTED) {
            String reply = l.lastReply == null || l.lastReply.isBlank() ? "(no reply)" : l.lastReply;
            deliverReport(a, reply);
        }
    }

    // ---------------------------------------------------------------- links

    private Reply setLink(String aName, String bName, boolean open) {
        Agent a = rt.byName(aName).orElse(null);
        Agent b = rt.byName(bName).orElse(null);
        if (a == null) return Reply.refused(result("common", "unknown-agent", Map.of("name", aName)));
        if (b == null) return Reply.refused(result("common", "unknown-agent", Map.of("name", bName)));
        if (isJuno(a) || isJuno(b)) return Reply.refused(result("set_link", "juno", Map.of()));
        if (a == b) return Reply.refused(result("set_link", "same", Map.of()));
        Map<String, Object> v = Map.of("a", a.name, "b", b.name, "open", open);
        if (open == store.links().linked(a.id, b.id)) return Reply.ok(result("set_link", "already", v));
        changeLink(a, b, open, false);
        return Reply.ok(result("set_link", open ? "opened" : "closed", v));
    }

    /** /cantalkto and /stoptalkingto in {@code from}'s pane. Null when done (the change is announced), else why not. */
    public String linkByUser(Agent from, String otherName, boolean open) {
        synchronized (rt) {
            if (isJuno(from)) return "Juno can always talk to everyone; links are between two other agents.";
            Agent other = rt.byName(otherName).orElse(null);
            if (other == null) return "There's no agent called " + otherName + ".";
            if (isJuno(other)) return from.name + " can always talk to Juno.";
            if (other == from) return "An agent can't be linked to itself.";
            if (open == store.links().linked(from.id, other.id)) {
                return from.name + " and " + other.name + " are already " + (open ? "linked." : "unlinked.");
            }
            changeLink(from, other, open, true);
            return null;
        }
    }

    /** Opens or closes a link; both agents are told with their next message, and every pane involved says so. */
    private void changeLink(Agent a, Agent b, boolean open, boolean byUser) {
        if (open) store.links().open(a.id, b.id, byUser ? "user" : "juno");
        else store.links().close(a.id, b.id);
        store.save();
        String line = (open ? "🔗 " : "✂ ") + a.name + " ↔ " + b.name + (open ? " linked" : " unlinked") + " by "
                + (byUser ? "you" : "Juno") + ".";
        for (Agent[] pair : new Agent[][] {{a, b}, {b, a}}) {
            rt.notify(pair[0], AgentPrompts.wrapper("link", open ? "opened" : "closed", Map.of("other", pair[1].name)));
            rt.say(pair[0], line, "info");
        }
        rt.say(juno(), line, "info");
        rt.saved(a);
        rt.saved(b);
    }

    /** The agent is being deleted: its links go, and the other agents are told. */
    void deleted(Agent a) {
        for (String other : store.links().remove(a.id)) {
            LiveAgent l = rt.live(other);
            if (l == null) continue;
            rt.notify(l.agent, AgentPrompts.wrapper("link", "removed", Map.of("other", a.name)));
            rt.say(l.agent, "✂ " + a.name + " was deleted; its link to " + l.agent.name + " is gone.", "dim");
        }
        store.save();
        guard.forget(a.id);
    }

    /** The agents linked to {@code a}, by name (for its pane's "can talk to" line). */
    public List<Agent> linkedTo(Agent a) {
        synchronized (rt) {
            List<Agent> out = new ArrayList<>();
            for (String id : store.links().of(a.id)) {
                LiveAgent l = rt.live(id);
                if (l != null) out.add(l.agent);
            }
            return out;
        }
    }

    private static String result(String file, String key, Map<String, ?> values) {
        return AgentPrompts.result(file, key, values);
    }

    // ---------------------------------------------------------------- Juno's pane commands (design §8.2)

    /** /assign in Juno's pane: delivered by the app, no Juno tokens spent. Null if done, else why not. */
    public String assignByUser(String to, String task) {
        synchronized (rt) {
            Reply r = assign(to, task, true);
            return r.error() ? r.text() : null;
        }
    }

    /** /report in Juno's pane. Null if done, else why not. */
    public String reportByUser(String to) {
        synchronized (rt) {
            Reply r = requestReport(to);
            return r.error() ? r.text() : null;
        }
    }
}
