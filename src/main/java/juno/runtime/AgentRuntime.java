package juno.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import juno.comms.JunoMcpServer;
import juno.comms.PermissionRules;
import juno.git.Git;
import juno.git.GitAccess;
import juno.model.Agent;
import juno.model.Agent.Status;
import juno.model.Key;
import juno.model.PullRequestEntry;
import juno.model.Settings;
import juno.model.SkillPack;
import juno.provider.AgentEvent;
import juno.provider.Provider;
import juno.provider.claude.ClaudeCodeProvider;
import juno.skills.SkillLibrary;
import juno.store.AgentStore;
import juno.store.AtomicFiles;
import juno.store.Json;
import juno.store.JunoHome;
import juno.store.PrStore;
import juno.store.TokenStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * All agents and their Claude Code processes (design §3, §10, §12). An agent is Claude Code with a name, folders,
 * model, effort and keys; its status follows its output: a turn ends when Claude Code says so. Everything that matters
 * after a crash (session id, status, rules) is saved as it happens, and every event goes to the conversation's journal.
 *
 * <p>Listeners are called on whichever thread the change happened on.
 */
public final class AgentRuntime implements JunoMcpServer.Calls {
    static final long STOP_GRACE_MS = 10_000L;
    /** Tools Juno never gets: she routes work, she doesn't do it (design §10). */
    static final List<String> JUNO_DISALLOWED = List.of("Bash", "Edit", "Write", "MultiEdit", "NotebookEdit");

    public interface Listener {
        /** The agent's saved state or meters changed. */
        default void changed(Agent a) {}

        /** A new event for the agent's pane. */
        default void event(Agent a, AgentEvent e) {}

        /** Plan limits from a rate-limit event. */
        default void rateLimit(AgentEvent.RateLimit r) {}

        /** The agent list changed (created / removed). */
        default void agentsChanged() {}

        /** A PR/MR was opened or an entry of the PRs tab was closed. */
        default void prsChanged() {}

        /** The agent's conversation was replaced (/new): reload its pane. */
        default void conversationChanged(Agent a) {}

        /** An agent was archived, restored or deleted from the archive. */
        default void archiveChanged() {}
    }

    public enum Answer { ALLOW_ONCE, ALLOW_AGENT, DENY }

    private final JunoHome home;
    private final Provider provider;
    private final Supplier<Settings> settings;
    private final SkillLibrary skills;
    private final AgentStore store;
    private final JunoMcpServer mcp;
    private final Orchestration orchestration;
    private final HostAccess host;
    private final PrStore prs;
    private final Login login;
    private final Map<String, LiveAgent> live = new ConcurrentHashMap<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Map<String, Provider.VersionCheck> versions = new ConcurrentHashMap<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "juno-runtime-timer");
        t.setDaemon(true);
        return t;
    });
    private volatile AgentEvent.RateLimit rateLimit;
    /** Set by {@link #shutdown()}: output still arriving from dying processes is dropped. */
    private volatile boolean closed;
    /** Every process started, so shutdown can wait for them all to end. */
    private final Set<AgentProcess> started = ConcurrentHashMap.newKeySet();

    public AgentRuntime(JunoHome home, Provider provider, Supplier<Settings> settings, SkillLibrary skills,
                        TokenStore tokens) {
        this.home = home;
        this.provider = provider;
        this.settings = settings;
        this.skills = skills;
        this.store = new AgentStore(home);
        this.mcp = new JunoMcpServer(this);
        this.orchestration = new Orchestration(this, new juno.comms.CommsStore(home.commsFile()));
        this.host = new HostAccess(this, tokens);
        this.prs = new PrStore(home.prsFile());
        this.login = new Login(this, provider, () -> this.settings.get().effectiveClaudePath());
    }

    // ---------------------------------------------------------------- lifecycle

    /** Loads the agents, marks those cut off by a crash or shutdown as interrupted (§12), starts the server. */
    public void start() throws IOException {
        for (Agent a : store.loadAll()) {
            LiveAgent l = new LiveAgent(a);
            live.put(a.id, l);
            if (a.conversationId == null) a.conversationId = newConversationId();
            loadJournal(l);
            if (a.turnOpen || a.status == Status.WORKING || a.status == Status.PERMISSION) {
                if (a.interruptReason == null || a.interruptReason.isBlank()) a.interruptReason = "Juno crashed";
                a.turnOpen = false;
                setStatus(l, Status.INTERRUPTED, a.interruptReason + " while " + a.name + " was working.");
                notice(l, "⏸ " + a.interruptReason + " while " + a.name + " was working. /resume continues.", "bad");
                a.unread = true;
            }
            JournalFiles.applyLimits(home, a, System.currentTimeMillis());
            store.save(a);
            refreshBranch(l);
        }
        for (Agent a : store.loadArchived()) JournalFiles.applyLimits(home.archivedAgentDir(a.id), a, System.currentTimeMillis());
        if (!live.containsKey(Orchestration.JUNO)) createJuno();
        mcp.start();
        timer.scheduleWithFixedDelay(this::tick, 5, 5, TimeUnit.SECONDS);
    }

    /** Juno: the orchestrator, always there (design §3), in a private folder. */
    private void createJuno() {
        Agent j = new Agent();
        j.id = Orchestration.JUNO;
        j.name = "Juno";
        j.colour = "#FF4FD8";
        j.statusSince = System.currentTimeMillis();
        j.conversationId = newConversationId();
        LiveAgent l = new LiveAgent(j);
        l.journal = new Journal(journalFile(j));
        live.put(j.id, l);
        store.save(j);
    }

    /** Ends every process; agents in the middle of a turn show as interrupted on the next start. */
    public void shutdown() {
        login.cancel();
        closed = true;
        for (LiveAgent l : live.values()) {
            if (l.process != null) {
                noteChildren(l);
                l.process.kill();
            }
            endChildren(l);
            if (l.agent.turnOpen) l.agent.interruptReason = "Juno was closed";
            cleanRun(l);
            l.journal.close();
            store.save(l.agent);
        }
        mcp.stop();
        timer.shutdownNow();
        // Let them go, so nothing holds their folders open (Windows) once Juno is gone.
        long until = System.currentTimeMillis() + 3_000;
        for (AgentProcess p : started) {
            if (p.alive()) p.kill();
            p.awaitExit(until - System.currentTimeMillis());
        }
        // What the processes held while they ran (a skill copy in use) can go now.
        for (LiveAgent l : live.values()) cleanRun(l);
    }

    public void addListener(Listener l) {
        listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    /** Every agent but Juno, oldest first. */
    public List<Agent> agents() {
        return all().stream().filter(a -> !Orchestration.isJuno(a)).toList();
    }

    /** Juno and every agent, Juno first. */
    public List<Agent> all() {
        return live.values().stream().map(l -> l.agent)
                .sorted(Comparator.<Agent>comparingLong(a -> a.created).thenComparing(a -> a.name)).toList();
    }

    public Agent juno() {
        return live.get(Orchestration.JUNO).agent;
    }

    public Orchestration orchestration() {
        return orchestration;
    }

    public HostAccess host() {
        return host;
    }

    /** The agent's live state, or null once it has been archived. */
    public LiveAgent live(String agentId) {
        return live.get(agentId);
    }

    public Optional<Agent> byName(String name) {
        String n = normalise(name);
        return all().stream().filter(a -> normalise(a.name).equals(n)).findFirst();
    }

    public AgentEvent.RateLimit rateLimit() {
        return rateLimit;
    }

    public Settings settingsNow() {
        return settings.get();
    }

    /** Names in commands ignore case and spaces (design §8). */
    public static String normalise(String name) {
        return name == null ? "" : name.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    // ---------------------------------------------------------------- creating and editing

    /**
     * What an agent is set up with (design §7.5). {@code permissionMode}: null keeps what the agent has (auto for a
     * new one).
     */
    public record AgentSetup(String name, String colour, List<String> folders, String model, String effort,
                             String githubKeyId, String gitlabKeyId, String permissionMode) {
        public AgentSetup(String name, String colour, List<String> folders, String model, String effort,
                          String githubKeyId, String gitlabKeyId) {
            this(name, colour, folders, model, effort, githubKeyId, gitlabKeyId, null);
        }
    }

    public Agent create(AgentSetup s) {
        String problem = nameProblem(null, s.name());
        if (problem != null) throw new IllegalArgumentException(problem);
        Agent a = new Agent();
        a.id = UUID.randomUUID().toString().substring(0, 8);
        a.created = System.currentTimeMillis();
        a.statusSince = a.created;
        a.conversationId = newConversationId();
        a.permissionModeShown = true; // chosen in the editor that made it
        apply(a, s);
        LiveAgent l = new LiveAgent(a);
        l.journal = new Journal(journalFile(a));
        live.put(a.id, l);
        store.save(a);
        refreshBranch(l);
        listeners.forEach(Listener::agentsChanged);
        return a;
    }

    /** Changes an agent's setup; the process restarts with its next message (never mid-turn). Null if done, else why not. */
    public synchronized String edit(Agent a, AgentSetup s) {
        String problem = nameProblem(a, s.name());
        if (problem != null) return problem;
        apply(a, s);
        store.save(a);
        refreshBranch(live.get(a.id));
        listeners.forEach(x -> x.changed(a));
        return null;
    }

    private static void apply(Agent a, AgentSetup s) {
        if (!Orchestration.isJuno(a)) {
            a.name = s.name().strip();
            a.folders = new ArrayList<>(s.folders().stream().map(String::strip).filter(f -> !f.isEmpty()).distinct().toList());
            a.githubKeyId = blankToNull(s.githubKeyId());
            a.gitlabKeyId = blankToNull(s.gitlabKeyId());
            if (s.permissionMode() != null) a.permissionMode = s.permissionMode();
        }
        a.colour = s.colour() == null || s.colour().isBlank() ? a.colour : s.colour();
        a.model = s.model() == null ? "" : s.model().strip();
        a.effort = s.effort() == null ? "" : s.effort().strip();
    }

    private String nameProblem(Agent self, String name) {
        if (self != null && Orchestration.isJuno(self)) return null;
        if (name == null || name.isBlank()) return "Give the agent a name.";
        if (normalise(name).equals("juno") || normalise(name).equals("all")) return name.strip() + " is taken.";
        Optional<Agent> other = byName(name);
        if (other.isPresent() && other.get() != self) return "There's already an agent called " + name.strip() + ".";
        if (store.loadArchived().stream().anyMatch(a -> normalise(a.name).equals(normalise(name)))) {
            return "An archived agent is called " + name.strip() + ": restore it, or delete it from the archive first.";
        }
        return null;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    // ---------------------------------------------------------------- messages

    /**
     * Sends a message: into the running turn when the agent is working (Claude Code reads it when its current step
     * ends, as when you type while it works), else as the start of a new turn. {@code from}: "user", or who else.
     */
    public synchronized void send(Agent a, String text, String from) {
        LiveAgent l = live.get(a.id);
        if (l == null) return;
        if (from.equals("user")) orchestration.fromUser(a);
        if (from.equals("user") && a.pendingSkill != null) {
            text = AgentPrompts.wrapper("activate-skill", Map.of("skill", a.pendingSkill)) + "\n\n" + text;
            a.pendingSkill = null;
            store.save(a);
        }
        if (a.turnOpen && l.running()) {
            record(l, new AgentEvent.UserText(text, from));
            l.process.send(provider.userMessage(text));
            return;
        }
        startTurn(l, text, from);
    }

    private void startTurn(LiveAgent l, String text, String from) {
        Agent a = l.agent;
        if (!ensureProcess(l)) return;
        String sent = text;
        // Notices ride along with the next message (link changes, the loop guard), but never in front of /compact:
        // Claude Code runs a command only when it is the whole message, so they wait for the message after it.
        if (!a.notices.isEmpty() && !from.equals("compact")) {
            String notes = String.join("\n\n", a.notices);
            a.notices.clear();
            record(l, new AgentEvent.UserText(notes, "notice"));
            sent = notes + "\n\n" + text;
        }
        record(l, new AgentEvent.UserText(text, from));
        l.lastSent = sent;
        l.process.send(provider.userMessage(sent));
        l.stopRequested = false;
        a.turnOpen = true;
        a.interruptReason = "";
        setStatus(l, Status.WORKING, "");
        store.save(a);
    }

    /** Starts the process if needed (resuming the conversation). False if it couldn't start (the status says why). */
    private boolean ensureProcess(LiveAgent l) {
        Agent a = l.agent;
        String launch = launchFingerprint(a);
        if (l.running() && !a.turnOpen && !launch.equals(l.launched)) stopProcess(l);
        if (l.running()) return true;
        String exe = settings.get().effectiveClaudePath();
        Provider.VersionCheck v = versions.computeIfAbsent(exe, provider::checkVersion);
        if (!v.ok()) {
            versions.remove(exe);
            fail(l, v.message());
            return false;
        }
        if (a.sessionId != null && !a.sessionId.isBlank() && transcriptGone(a.sessionId)) {
            // Resuming it would fail on every message ("No conversation found"), /resume included (design §7.6).
            notice(l, "Claude Code no longer has " + a.name + "'s conversation (it deletes conversations unused for "
                    + "30 days: its cleanupPeriodDays setting), so this starts a new session with a recap of what "
                    + "was said.", "warn");
            a.sessionId = null;
            a.notices.add(reopenRecap(l.journal.file(), "Claude Code deleted it after 30 days unused"));
            store.save(a);
        }
        try {
            List<Path> folders = folders(a);
            Files.createDirectories(folders.get(0));
            Path run = home.agentRunDir(a.id);
            Files.createDirectories(run);
            boolean juno = Orchestration.isJuno(a);
            Path sys = run.resolve("system-prompt.md");
            AtomicFiles.writeString(sys, AgentPrompts.systemPrompt(a, orchestration.contactsText(a)));
            l.token = mcp.register(a.id);
            Map<String, String> hostServers = juno ? Map.of() : host.servers(a, mcp.hostBase());
            Path mcpFile = run.resolve("mcp.json");
            AtomicFiles.writeString(mcpFile, provider.mcpConfig(mcp.url(), l.token, hostServers));
            Path helper = run.resolve("git-credential.sh");
            AtomicFiles.writeString(helper, GitAccess.helperScript(mcp.credentialUrl(), l.token));
            // Skills go into a folder of this launch's own: a program an agent started from an earlier copy (the
            // brainstorming skill's mock-up server runs from its scripts folder, for hours) can hold that copy, and
            // Windows can't delete a folder in use. Old copies are cleared when they can be (design §10).
            clearOldPlugins(run);
            Path plugins = juno ? null
                    : provider.writeSkills(run.resolve("plugins-" + System.currentTimeMillis()), skillSets());
            List<String> allowed = new ArrayList<>();
            for (String tool : JunoMcpServer.TOOLS) {
                if (!tool.equals("request_permission") && orchestration.refusal(a, tool) == null) {
                    allowed.add("mcp__" + ClaudeCodeProvider.JUNO_SERVER + "__" + tool);
                }
            }
            if (!juno) allowed.addAll(host.readRules(a));
            if (!juno) allowed.add(ownFileRules(a).get(0)); // Claude Code's Read rules cover Grep and Glob too
            a.rules.forEach(r -> allowed.add(r.rule));
            Path permissions = run.resolve("permissions.json");
            AtomicFiles.writeString(permissions, provider.permissionSettings(allowed, juno ? JUNO_DISALLOWED : List.of()));
            // Auto falls back to Ask once Claude Code has refused it (an account or model without auto mode).
            String mode = juno ? Agent.ASK
                    : Agent.AUTO.equals(a.permissionMode) && autoRefused != null ? Agent.ASK : a.permissionMode;
            if (!juno && !a.permissionModeShown) {
                notice(l, a.name + " now runs in " + modeName(a.permissionMode) + " mode: " + switch (String.valueOf(a.permissionMode)) {
                    case Agent.ASK -> "a card for anything not always allowed.";
                    case Agent.FULL -> "nothing asks.";
                    default -> "Claude Code's auto mode runs routine actions and asks you about the rest.";
                } + " Change it with ⋯ → Permissions.", "info");
                a.permissionModeShown = true;
                store.save(a);
            }
            Provider.LaunchSpec spec = new Provider.LaunchSpec(exe, folders.get(0), folders.subList(1, folders.size()),
                    a.model, a.effort, permissions, sys, mcpFile, juno, plugins,
                    a.sessionId, a.id, juno ? Map.of() : host.gitEnvironment(a, helper), !juno, mode);
            l.launchedMode = mode;
            l.heard = false;
            AgentProcess[] self = new AgentProcess[1];
            l.process = self[0] = AgentProcess.start(provider, spec,
                    home.logsDir(a.id).resolve(a.conversationId + ".log"), e -> onEvent(l, self[0], e));
            started.removeIf(x -> !x.alive());
            started.add(l.process);
            l.launched = launch;
            l.lastActivity = System.currentTimeMillis();
            return true;
        } catch (IOException | RuntimeException e) {
            cleanRun(l);
            fail(l, "Couldn't start " + a.name + ": " + e.getMessage());
            return false;
        }
    }

    /** What a launch depends on: a change restarts the process at the next message. */
    private String launchFingerprint(Agent a) {
        return String.join("|", a.folders) + "|" + a.model + "|" + a.effort + "|" + a.githubKeyId + "|" + a.gitlabKeyId
                + "|" + a.permissionMode
                + "|" + settings.get().effectiveClaudePath() + "|"
                + String.join(",", settings.get().skillPacks.stream().map(p -> p.id).toList());
    }

    /** Whether the next message restarts the process to apply changed settings. */
    public boolean pendingRestart(Agent a) {
        LiveAgent l = live.get(a.id);
        return l != null && l.running() && !launchFingerprint(a).equals(l.launched);
    }

    // ---------------------------------------------------------------- /activate (design §8)

    /**
     * /activate: queues a skill to load with the next message, or cancels it when it is already queued. A pack name
     * means its entry skill ({@code using-<pack>}, or the pack's only skill). Returns what the pane says and whether
     * it was a refusal.
     */
    public synchronized ActivateResult activate(Agent a, String query) {
        if (Orchestration.isJuno(a)) return new ActivateResult("Juno has no skills: /activate is for the other agents.", true);
        String found = resolveSkill(query);
        if (found == null || found.startsWith("?")) {
            String why = found == null ? a.name + " has no skill called " + query.strip() + "."
                    : found.substring(1);
            return new ActivateResult(why + " Its skills: " + String.join(", ", activateChoices(a)), true);
        }
        if (found.equals(a.pendingSkill)) {
            a.pendingSkill = null;
            store.save(a);
            return new ActivateResult("Cancelled: " + found + " won't be loaded.", false);
        }
        a.pendingSkill = found;
        store.save(a);
        return new ActivateResult("Queued: " + a.name + " loads " + found + " with your next message. "
                + "/activate it again to cancel.", false);
    }

    public record ActivateResult(String text, boolean refused) {}

    /** {@code pack:skill} for a skill or pack name (case, spaces and dashes ignored); "?why" when it's unclear. */
    private String resolveSkill(String query) {
        String q = query.strip();
        String packPart = null;
        if (q.contains(":")) {
            packPart = squash(q.substring(0, q.indexOf(':')));
            q = q.substring(q.indexOf(':') + 1);
        }
        String want = squash(q);
        if (want.isEmpty()) return null;
        for (SkillPack pack : settings.get().skillPacks) {
            List<String> names = skills.skillsOf(pack);
            if (names.isEmpty()) continue;
            if (packPart != null && !packPart.equals(squash(pack.id)) && !packPart.equals(squash(pack.name))) continue;
            for (String sk : names) if (squash(sk).equals(want)) return pack.id + ":" + sk;
            if (packPart == null && (want.equals(squash(pack.id)) || want.equals(squash(pack.name)))) {
                for (String sk : names) {
                    if (squash(sk).equals("using" + squash(pack.id)) || squash(sk).equals(squash(pack.id))) {
                        return pack.id + ":" + sk;
                    }
                }
                if (names.size() == 1) return pack.id + ":" + names.get(0);
                return "?" + pack.name + " has several skills; name one.";
            }
        }
        return null;
    }

    private static String squash(String s) {
        return s.toLowerCase(java.util.Locale.ROOT).replaceAll("[\\s_\\-]", "");
    }

    /** Whether {@code query} names one of the agent's skills or packs (Juno has none). */
    public boolean hasSkill(Agent a, String query) {
        return !Orchestration.isJuno(a) && resolveSkill(query) != null;
    }

    /** Pack ids and skill names usable with /activate (Juno has none). */
    public List<String> activateChoices(Agent a) {
        List<String> out = new ArrayList<>();
        if (Orchestration.isJuno(a)) return out;
        for (SkillPack pack : settings.get().skillPacks) {
            List<String> names = skills.skillsOf(pack);
            if (names.isEmpty()) continue;
            out.add(pack.id);
            for (String sk : names) if (!out.contains(sk)) out.add(sk);
        }
        return out;
    }

    private List<Provider.SkillSet> skillSets() {
        List<Provider.SkillSet> out = new ArrayList<>();
        for (SkillPack pack : settings.get().skillPacks) {
            List<String> names = skills.skillsOf(pack);
            if (!names.isEmpty()) out.add(new Provider.SkillSet(pack.id, pack.name, skills.packDir(pack).resolve("skills"), names));
        }
        return out;
    }

    /** A PR/MR was opened through the host proxy: it goes into the PRs tab until the user closes it (design §9). */
    void prOpened(LiveAgent l, String host, Key.Kind kind, JsonNode sent, JsonNode result) {
        PullRequestEntry e = PullRequestEntry.fromOpen(kind, host, sent, result, l.agent);
        prs.add(e);
        listeners.forEach(Listener::prsChanged);
    }

    /**
     * {@code add_pr}: a PR/MR the agent opened some other way goes into the PRs tab, if its repository is one of the
     * agent's folders' remotes (design §9); otherwise the agent is told to ask the user to add the folder.
     */
    JunoMcpServer.Reply prAddedByAgent(LiveAgent l, String url, String title, String branch) {
        String link = PullRequestEntry.linkIn(url);
        if (link.isBlank()) return JunoMcpServer.Reply.refused(AgentPrompts.result("add_pr", "not-a-link", Map.of("url", url)));
        PullRequestEntry e = PullRequestEntry.fromLink(link, title, branch, l.agent);
        String what = (e.repo + " " + e.number).strip();
        if (prs.list().stream().anyMatch(p -> p.url.equalsIgnoreCase(link))) {
            return JunoMcpServer.Reply.ok(AgentPrompts.result("add_pr", "already", Map.of("what", what)));
        }
        boolean mine = false;
        for (Path f : folders(l.agent)) {
            if (!mine && Files.isDirectory(f)) mine = repositoryOf(f, link, e.branch);
        }
        if (!mine) {
            return JunoMcpServer.Reply.refused(AgentPrompts.result("add_pr", "outside-folders", Map.of("repo", e.repo)));
        }
        prs.add(e);
        listeners.forEach(Listener::prsChanged);
        return JunoMcpServer.Reply.ok(AgentPrompts.result("add_pr", "added", Map.of("what", what)));
    }

    /**
     * Whether the PR/MR at {@code link} belongs to the repository in {@code folder}: one of its remotes names the same
     * {@code owner/repo} (on any host name, so an SSH alias like {@code git@work-gitlab:group/app} counts), or it is a
     * fork of it (a remote with the same repository name) that has the PR's branch.
     */
    static boolean repositoryOf(Path folder, String link, String branch) {
        String want = PullRequestEntry.repoKeyOfLink(link);
        String wantPath = want.substring(want.indexOf('/') + 1);
        String wantName = want.substring(want.lastIndexOf('/') + 1);
        boolean sameName = false;
        try {
            for (String line : Git.run(folder, "remote", "-v").split("\n")) {
                String[] w = line.strip().split("\\s+");
                if (w.length < 2) continue;
                String key = PullRequestEntry.repoKeyOfRemote(w[1]);
                if (key.isEmpty()) continue;
                if (key.equals(want) || key.substring(key.indexOf('/') + 1).equals(wantPath)) return true;
                if (key.substring(key.lastIndexOf('/') + 1).equals(wantName)) sameName = true;
            }
            if (!sameName || branch == null || branch.isBlank()) return false;
            for (String ref : Git.run(folder, "for-each-ref", "--format=%(refname)", "refs/heads", "refs/remotes").split("\n")) {
                String r = ref.strip();
                if (r.equals("refs/heads/" + branch) || (r.startsWith("refs/remotes/") && r.endsWith("/" + branch))) return true;
            }
        } catch (IOException ex) {
            // not a repository
        }
        return false;
    }

    /** The PRs/MRs agents opened that you have not closed yet. */
    public List<PullRequestEntry> pullRequests() {
        return prs.list();
    }

    /** Closes an entry of the PRs tab; the PR/MR itself is untouched. */
    public void closePullRequest(String id) {
        prs.remove(id);
        listeners.forEach(Listener::prsChanged);
    }

    private void fail(LiveAgent l, String message) {
        l.agent.turnOpen = false;
        notice(l, message, "bad");
        setStatus(l, Status.FAILED, message);
        l.agent.unread = true;
        store.save(l.agent);
    }

    // ---------------------------------------------------------------- events

    /** {@code from} is the process the event came from; events of a replaced process are dropped. */
    private void onEvent(LiveAgent l, AgentProcess from, AgentEvent e) {
        if (closed) return;
        synchronized (this) {
            if (from != null && from != l.process) return;
            Agent a = l.agent;
            l.lastActivity = System.currentTimeMillis();
            if (!(e instanceof AgentEvent.Exited)) l.heard = true;
            switch (e) {
                case AgentEvent.SessionStarted s -> {
                    // The journal records which sessions hold this conversation's memory (design §7.6); not shown.
                    if (!s.sessionId().equals(a.sessionId)) l.journal.append(s);
                    if (!s.sessionId().equals(a.sessionId) || !a.sessions.contains(s.sessionId())) {
                        a.sessionId = s.sessionId();
                        if (!a.sessions.contains(a.sessionId)) a.sessions.add(a.sessionId);
                        store.save(a);
                    }
                    return; // not shown
                }
                case AgentEvent.RateLimit r -> {
                    rateLimit = r;
                    listeners.forEach(x -> x.rateLimit(r));
                    return;
                }
                case AgentEvent.Background b -> {
                    return; // background work doesn't hold the turn open; its later output opens a new one
                }
                case AgentEvent.Usage u -> usage(l, u);
                case AgentEvent.Result r -> {
                    closeTurn(l, r);
                    if (l.process != null) noteChildren(l);
                }
                case AgentEvent.Exited x -> {
                    exited(l, x);
                    return;
                }
                case AgentEvent.Message m -> {
                    if (m.parent() == null) l.lastReply = m.text();
                    if (!a.turnOpen) openTurn(l);
                }
                case AgentEvent.ToolUse t -> {
                    if (!a.turnOpen) openTurn(l);
                }
                case AgentEvent.ToolResult t -> {
                    if (t.error()) expirePermission(l, t.toolUseId(), shortError(t.text()));
                }
                default -> { }
            }
        }
        record(l, e);
    }

    /** Output arriving with no turn open (e.g. background work finishing) starts one. */
    private void openTurn(LiveAgent l) {
        l.agent.turnOpen = true;
        setStatus(l, Status.WORKING, "");
        store.save(l.agent);
    }

    private void usage(LiveAgent l, AgentEvent.Usage u) {
        if (u.turnTotal()) {
            if (u.contextWindow() > 0) l.contextWindow = u.contextWindow();
            l.lastTurnCost = u.costUsd();
            l.conversationCost += u.costUsd();
            l.lastTurnTokens = l.turnTokens;
            l.turnTokens = 0;
        } else {
            l.contextTokens = u.contextTokens();
            l.lastInput = u.input();
            l.lastOutput = u.output();
            l.lastCacheRead = u.cacheRead();
            l.lastCacheWrite = u.cacheWrite();
            long t = u.input() + u.output() + u.cacheRead() + u.cacheWrite();
            l.turnTokens += t;
            l.conversationTokens += t;
        }
        listeners.forEach(x -> x.changed(l.agent));
    }

    // ---------------------------------------------------------------- signing Claude Code in

    /** {@code /login} in {@code a}'s pane; an error to show, or null. */
    public String login(Agent a) {
        return login.start(a);
    }

    /** Whether a login runs in {@code a}'s pane: what is typed there is its code, not a message. */
    public boolean loginRunningIn(Agent a) {
        return login.runningIn(a);
    }

    public void loginInput(String code) {
        login.input(code);
    }

    public void cancelLogin() {
        login.cancel();
    }

    /** {@code /logout}: signs Claude Code out off the UI thread; the outcome shows in {@code a}'s pane. */
    public void logout(Agent a) {
        Thread t = new Thread(() -> {
            String said = login.logout();
            say(a, said, said.startsWith("Signed") ? "warn" : "bad");
        }, "juno-logout");
        t.setDaemon(true);
        t.start();
    }

    /** Whether Claude Code is signed in, and as whom (Settings → Claude Code). Runs a process: not on the UI thread. */
    public Provider.AuthStatus authStatus() {
        return provider.authStatus(settings.get().effectiveClaudePath());
    }

    /** Claude Code's error says its login is gone (expired, revoked, or never made in that config folder). */
    static boolean loginExpired(String error) {
        String e = error.toLowerCase(java.util.Locale.ROOT);
        return e.contains("authenticate") || e.contains("oauth") || e.contains("/login") || e.contains("not logged in")
                || e.contains("invalid api key");
    }

    /** What to do about it: log in again, in the config folder the agents use. */
    String loginHint() {
        return "Claude Code isn't signed in for agents (config folder: " + provider.configFolder() + "): /login signs "
                + "it in from here.";
    }

    /** Claude Code ended the turn: Done (or Failed, or Interrupted when you stopped it). */
    private void closeTurn(LiveAgent l, AgentEvent.Result r) {
        Agent a = l.agent;
        if (!a.turnOpen && r != null) return;
        a.turnOpen = false;
        if (l.stopRequested) {
            l.stopRequested = false;
            a.interruptReason = "you stopped it";
            setStatus(l, Status.INTERRUPTED, "Stopped by you.");
            notice(l, "Stopped. /resume continues where it left off.", "warn");
        } else if (r != null && r.error()) {
            String why = r.text() == null || r.text().isBlank() ? "The turn failed (" + r.kind() + ")."
                    : AgentPrompts.oneLine(r.text());
            notice(l, why + (loginExpired(why) ? " " + loginHint() : "") + " /resume tries again.", "bad");
            a.interruptReason = why;
            setStatus(l, Status.FAILED, why);
        } else {
            setStatus(l, Status.DONE, "");
        }
        a.unread = true;
        store.save(a);
        refreshBranch(l);
        JournalFiles.applyLimits(home, a, System.currentTimeMillis());
        orchestration.turnEnded(l);
    }

    private void exited(LiveAgent l, AgentEvent.Exited x) {
        Agent a = l.agent;
        boolean expected = "stopped".equals(x.detail()) || l.process == null;
        cancelPermissions(l, "the process ended");
        cleanRun(l);
        l.process = null;
        if (!expected && Agent.AUTO.equals(l.launchedMode) && !l.heard && refusesAuto(x.detail())) {
            // Claude Code refused auto mode before saying anything: Ask from now on, and the message goes again.
            autoRefused = AgentPrompts.oneLine(x.detail());
            notice(l, "Claude Code refused auto mode (" + autoRefused + "), so agents set to Auto run in Ask mode until "
                    + "Juno restarts.", "warn");
            if (a.turnOpen && l.lastSent != null && ensureProcess(l)) {
                l.process.send(provider.userMessage(l.lastSent));
                listeners.forEach(z -> z.changed(a));
                return;
            }
        }
        if (!expected && a.turnOpen) {
            String why = x.detail() == null || x.detail().isBlank()
                    ? "the process ended unexpectedly (exit " + x.code() + ")" : launchError(x.detail());
            a.turnOpen = false;
            a.interruptReason = why;
            record(l, new AgentEvent.Notice("Interrupted: " + why + ". /resume continues.", "bad"));
            setStatus(l, Status.INTERRUPTED, why);
            a.unread = true;
            store.save(a);
        } else if (!expected && x.code() != 0) {
            record(l, new AgentEvent.Notice("The process ended (exit " + x.code() + ")"
                    + (x.detail() == null || x.detail().isBlank() ? "." : ": " + AgentPrompts.oneLine(x.detail())), "warn"));
        }
        listeners.forEach(z -> z.changed(a));
    }

    /** Why Claude Code refused auto mode this run (Agent.AUTO launches as Ask meanwhile), or null. */
    private volatile String autoRefused;

    /** An error at launch that is about auto mode (not available for the account or model, or an unknown choice). */
    static boolean refusesAuto(String stderr) {
        String d = stderr == null ? "" : stderr.toLowerCase(java.util.Locale.ROOT);
        return d.contains("auto") && (d.contains("permission") || d.contains("mode"));
    }

    private static String modeName(String mode) {
        return Agent.ASK.equals(mode) ? "Ask" : Agent.FULL.equals(mode) ? "Full access" : "Auto";
    }

    /** "if a launch fails on an unknown flag, the error names the flag and the version" (design §10). */
    private String launchError(String stderr) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("unknown option '([^']+)'").matcher(stderr);
        if (m.find()) {
            String version = versions.values().stream().map(Provider.VersionCheck::version).findFirst().orElse("?");
            return "Claude Code " + version + " doesn't know the flag " + m.group(1);
        }
        return AgentPrompts.oneLine(stderr);
    }

    // ---------------------------------------------------------------- commands

    /** /stop: interrupts the current turn; the conversation is kept. Null if done, else why not. */
    public synchronized String stop(Agent a) {
        LiveAgent l = live.get(a.id);
        if (l == null || !l.running() || !a.turnOpen) return a.name + " isn't working.";
        l.stopRequested = true;
        cancelPermissions(l, "the user stopped you");
        l.process.send(provider.interrupt("stop-" + System.currentTimeMillis()));
        AgentProcess p = l.process;
        timer.schedule(() -> {
            synchronized (this) {
                if (l.process == p && a.turnOpen && l.stopRequested) {
                    p.kill();
                    closeTurn(l, null);
                }
            }
        }, STOP_GRACE_MS, TimeUnit.MILLISECONDS);
        return null;
    }

    /** /resume: continues an interrupted or failed agent, with a recap of what it had done (design §12). */
    public synchronized String resume(Agent a) {
        LiveAgent l = live.get(a.id);
        if (a.turnOpen) return a.name + " is working.";
        if (a.status != Status.INTERRUPTED && a.status != Status.FAILED) {
            return "There's nothing to resume: " + a.name + " wasn't interrupted.";
        }
        startTurn(l, AgentPrompts.recap(a, l.history(), folders(a).get(0)), "recap");
        return null;
    }

    /** /new: the next message starts a new conversation (like Claude Code's /clear). */
    public synchronized String newConversation(Agent a) {
        LiveAgent l = live.get(a.id);
        if (a.turnOpen) return "Not while " + a.name + " is working.";
        rememberSession(l);
        stopProcess(l);
        a.sessionId = null;
        a.conversationId = newConversationId();
        a.awaitingReport = null;
        loadJournal(l);
        setStatus(l, Status.IDLE, "");
        JournalFiles.applyLimits(home, a, System.currentTimeMillis());
        store.save(a);
        listeners.forEach(x -> x.conversationChanged(a));
        return null;
    }

    /** Whether an earlier conversation's memory is still there to resume (design §7.6). */
    public enum Memory { KEPT, GONE, NOT_RECORDED }

    /** One of an agent's conversations, for /conversations. */
    public record ConversationInfo(String id, long started, String firstMessage, long bytes, boolean current,
                                   Memory memory) {}

    /** /conversations: the agent's conversations, newest first (design §7.6). */
    public List<ConversationInfo> conversations(Agent a) {
        LiveAgent l = live.get(a.id);
        List<ConversationInfo> out = new ArrayList<>();
        Path dir = home.journalsDir(a.id);
        List<Path> files = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (var s = Files.list(dir)) {
                s.filter(p -> p.getFileName().toString().endsWith(".jsonl")).forEach(files::add);
            } catch (IOException e) {
                return out;
            }
        }
        for (Path f : files) {
            String id = f.getFileName().toString().replaceFirst("\\.jsonl$", "");
            boolean current = id.equals(a.conversationId);
            String[] first = {null};
            long[] started = {0};
            String last = lastSession(f, line -> {
                if (started[0] == 0) {
                    Journal.Entry e = Journal.parse(line);
                    if (e != null) started[0] = e.at();
                }
                if (first[0] == null && Journal.kind(line).equals("user")) {
                    Journal.Entry e = Journal.parse(line);
                    if (e != null && e.event() instanceof AgentEvent.UserText u && u.from().equals("user")) {
                        first[0] = u.text();
                    }
                }
            });
            if (current && a.sessionId != null && !a.sessionId.isBlank()) last = a.sessionId;
            Memory m = last == null ? Memory.NOT_RECORDED : transcriptGone(last) ? Memory.GONE : Memory.KEPT;
            long bytes;
            try {
                bytes = Files.size(f);
            } catch (IOException e) {
                bytes = 0;
            }
            out.add(new ConversationInfo(id, started[0], first[0] == null ? "" : first[0], bytes, current, m));
        }
        if (l != null && out.stream().noneMatch(ConversationInfo::current)) {
            // A new conversation with nothing said yet has no journal file.
            out.add(new ConversationInfo(a.conversationId, System.currentTimeMillis(), "", 0, true,
                    a.sessionId == null ? Memory.NOT_RECORDED : Memory.KEPT));
        }
        // Newest first: by when each started (ids start with the second they were made, so two can tie).
        out.sort(java.util.Comparator.comparingLong(ConversationInfo::started).thenComparing(ConversationInfo::id).reversed());
        return out;
    }

    /** /conversations → Open: makes an earlier conversation current again (design §7.6). Null if done, else why not. */
    public synchronized String openConversation(Agent a, String id) {
        LiveAgent l = live.get(a.id);
        if (l == null) return null;
        if (a.turnOpen) return "Not while " + a.name + " is working.";
        if (id.equals(a.conversationId)) return null;
        Path file = home.journalsDir(a.id).resolve(id + ".jsonl");
        if (!Files.isRegularFile(file)) return "That conversation is no longer kept.";
        rememberSession(l);
        stopProcess(l);
        a.conversationId = id;
        a.awaitingReport = null;
        String session = lastSession(file, null);
        a.sessionId = session != null && !transcriptGone(session) ? session : null;
        loadJournal(l);
        if (a.sessionId == null) {
            a.notices.add(reopenRecap(file, session == null ? "it is from before Juno recorded sessions"
                    : "Claude Code deleted it after 30 days unused"));
        }
        setStatus(l, Status.IDLE, "");
        store.save(a);
        listeners.forEach(x -> x.conversationChanged(a));
        notice(l, a.sessionId != null ? "Opened this conversation again; " + a.name + " remembers it."
                : "Opened this conversation again. Claude Code no longer has it, so the next message starts a new "
                        + "session with a recap of what was said.", a.sessionId != null ? "dim" : "warn");
        return null;
    }

    /** The last session recorded in a journal, or null; {@code each} sees every line on the way. */
    private static String lastSession(Path journal, java.util.function.Consumer<String> each) {
        String[] last = {null};
        Journal.lines(journal, line -> {
            if (each != null) each.accept(line);
            if (!Journal.kind(line).equals("session")) return;
            Journal.Entry e = Journal.parse(line);
            if (e != null && e.event() instanceof AgentEvent.SessionStarted s) last[0] = s.sessionId();
        });
        return last[0];
    }

    /**
     * Before leaving a conversation: its journal records the session it ends on, so it can be opened again later
     * (one from before sessions were recorded, or resumed without a new one, may not have it yet).
     */
    private void rememberSession(LiveAgent l) {
        Agent a = l.agent;
        if (a.sessionId == null || a.sessionId.isBlank()) return;
        if (a.sessionId.equals(lastSession(l.journal.file(), null))) return;
        l.journal.append(new AgentEvent.SessionStarted(a.sessionId, "", ""));
    }

    /** A recap of a conversation whose session is gone, from its journal (design §7.6); rides with the next message. */
    private static String reopenRecap(Path journal, String reason) {
        java.util.ArrayDeque<String> parts = new java.util.ArrayDeque<>();
        int[] chars = {0};
        Journal.lines(journal, line -> {
            String kind = Journal.kind(line);
            if (!kind.equals("user") && !kind.equals("message")) return;
            Journal.Entry e = Journal.parse(line);
            if (e == null) return;
            String part = switch (e.event()) {
                case AgentEvent.UserText u when !u.from().equals("notice") && !u.from().equals("recap") ->
                        (u.from().equals("user") ? "User: " : "From " + u.from() + ": ") + shorten(u.text());
                case AgentEvent.Message m when m.parent() == null && !m.text().isBlank() -> "You: " + shorten(m.text());
                default -> null;
            };
            if (part == null) return;
            parts.addLast(part);
            chars[0] += part.length();
            while (parts.size() > 1 && chars[0] > RECAP_CHARS) chars[0] -= parts.removeFirst().length();
        });
        return AgentPrompts.reopenRecap(reason, parts.isEmpty() ? "(nothing)" : String.join("\n\n", parts));
    }

    static final int RECAP_CHARS = 12_000;

    /** The gist of a tool error for a closed card: "The operation timed out", without Claude Code's tags. */
    private static String shortError(String text) {
        String t = text == null ? "" : text.replaceAll("</?tool_use_error>", "").strip();
        int colon = t.indexOf("): ");
        if (t.startsWith("Error calling tool") && colon > 0) t = t.substring(colon + 3);
        if (t.isEmpty()) t = "Claude Code stopped waiting";
        return t.length() <= 120 ? t : t.substring(0, 120) + " …";
    }

    private static String shorten(String text) {
        String t = text.strip();
        return t.length() <= 800 ? t : t.substring(0, 800) + " …";
    }

    /** /compact: Claude Code's own. */
    public synchronized String compact(Agent a) {
        if (a.turnOpen) return "Not while " + a.name + " is working.";
        if (a.sessionId == null) return "There's no conversation to compact yet.";
        startTurn(live.get(a.id), provider.compactMessage(), "compact");
        return null;
    }

    // ---------------------------------------------------------------- permissions (design §7.4)

    @Override
    public ObjectNode requestPermission(String agentId, String tool, JsonNode input, String toolUseId) {
        LiveAgent l = live.get(agentId);
        if (l == null) return deny(AgentPrompts.agentGone());
        Agent a = l.agent;
        Path folder = folders(a).get(0);
        boolean question = tool.equals(LiveAgent.QUESTION_TOOL);
        List<String> rules = ruleStrings(a);
        rules.addAll(ownFileRules(a));
        // Together: each part of a compound command may be allowed by a different rule. A question always waits.
        if (!question && PermissionRules.allows(rules, tool, input, folder, folders(a))) return allow(input);
        PermissionRules.Proposal proposal = question ? new PermissionRules.Proposal("", "a question for you")
                : PermissionRules.propose(tool, input, folder, rules, folders(a));
        String id = toolUseId == null || toolUseId.isBlank() ? UUID.randomUUID().toString() : toolUseId;
        LiveAgent.PendingPermission pending = new LiveAgent.PendingPermission(id, tool, input, proposal.rule(),
                proposal.description());
        synchronized (this) {
            record(l, new AgentEvent.Permission(id, tool, input.toString(), proposal.rule(), proposal.description(), null));
            setStatus(l, Status.PERMISSION, question ? "a question for you" : tool);
            // Seen as waiting only once the status says so.
            synchronized (l.permissions) {
                l.permissions.put(id, pending);
            }
            listeners.forEach(x -> x.changed(a));
            a.unread = true;
            store.save(a);
        }
        try {
            return pending.answer.get();
        } catch (Exception e) {
            return deny(AgentPrompts.result("request_permission", "denied", Map.of()));
        } finally {
            synchronized (l.permissions) {
                l.permissions.remove(id);
            }
        }
    }

    /** Answers a pending permission request. {@code rule} is the (edited) rule for "always allow". Null if done. */
    public synchronized String answer(Agent a, String requestId, Answer answer, String rule) {
        LiveAgent l = live.get(a.id);
        if (l == null) return null;
        LiveAgent.PendingPermission pp;
        synchronized (l.permissions) {
            pp = requestId == null ? l.pendingPermissions().stream().findFirst().orElse(null) : l.permissions.get(requestId);
        }
        if (pp == null || pp.answer.isDone()) return "There's no permission request waiting.";
        if (pp.question() && answer != Answer.DENY) return a.name + " asked a question: answer it in its pane.";
        String r = rule == null || rule.isBlank() ? pp.proposedRule : rule.strip();
        if (answer == Answer.ALLOW_AGENT && !PermissionRules.validAll(r)) return "`" + r + "` isn't a valid rule.";
        String outcome = switch (answer) {
            case ALLOW_ONCE -> "allowed once";
            case ALLOW_AGENT -> {
                List<String> have = ruleStrings(a);
                for (String one : PermissionRules.split(r)) {
                    if (!have.contains(one)) {
                        a.rules.add(new Agent.AgentRule(one, PermissionRules.describe(one)));
                        have.add(one);
                    }
                }
                yield "always allowed for " + a.name + ": " + r;
            }
            case DENY -> "denied";
        };
        record(l, new AgentEvent.Permission(pp.id, pp.tool, pp.input.toString(), r, PermissionRules.describeAll(r), outcome));
        pp.answer.complete(answer == Answer.DENY
                ? deny(AgentPrompts.result("request_permission", "denied", Map.of())) : allow(pp.input));
        if (answer == Answer.ALLOW_AGENT) {
            // Other requests waiting at the same time (parallel tools, sub-agents) that the new rules now cover.
            List<String> rules = ruleStrings(a);
            Path folder = folders(a).get(0);
            for (LiveAgent.PendingPermission other : l.pendingPermissions()) {
                if (other == pp || !PermissionRules.allows(rules, other.tool, other.input, folder, folders(a))) continue;
                record(l, new AgentEvent.Permission(other.id, other.tool, other.input.toString(), other.proposedRule,
                        other.proposedDescription, "allowed by a rule for " + a.name));
                other.answer.complete(allow(other.input));
            }
        }
        if (l.pendingPermissions().isEmpty() && a.turnOpen) setStatus(l, Status.WORKING, "");
        store.save(a);
        return null;
    }

    /** The question the agent is waiting on (AskUserQuestion), if any. */
    public LiveAgent.PendingPermission pendingQuestion(Agent a) {
        LiveAgent l = live.get(a.id);
        if (l == null) return null;
        return l.pendingPermissions().stream().filter(LiveAgent.PendingPermission::question).findFirst().orElse(null);
    }

    /**
     * Answers an agent's AskUserQuestion (design §7.4): {@code answers} maps each question's text to the chosen
     * option's label (several joined with ", ") or to what the user typed. Null {@code answers} skips the question.
     * Returns an error for the pane, or null.
     */
    public synchronized String answerQuestion(Agent a, String requestId, Map<String, String> answers) {
        return answerQuestion(a, requestId, answers, null);
    }

    /**
     * A message typed in the pane's input while a question waits: the user's own reply to all of its questions, not
     * one of the choices (as in Claude Code). Null if done, else why not.
     */
    public synchronized String replyToQuestion(Agent a, String requestId, String reply) {
        return answerQuestion(a, requestId, null, reply);
    }

    /**
     * A message typed while permission cards wait (design §7.4): the agent is blocked on them and reads nothing else
     * until they're answered, so the message goes to it as the answer: not run, and what the user said instead (as
     * "No, and tell Claude what to do differently" in Claude Code). False if no card waits.
     */
    public synchronized boolean interjectOnPermissions(Agent a, String text) {
        LiveAgent l = live.get(a.id);
        if (l == null) return false;
        List<LiveAgent.PendingPermission> waiting = l.pendingPermissions().stream().filter(p -> !p.question()).toList();
        if (waiting.isEmpty()) return false;
        record(l, new AgentEvent.UserText(text, "user"));
        for (LiveAgent.PendingPermission pp : waiting) {
            record(l, new AgentEvent.Permission(pp.id, pp.tool, pp.input.toString(), pp.proposedRule,
                    pp.proposedDescription, "not run: you wrote instead"));
            pp.answer.complete(deny(AgentPrompts.result("request_permission", "interjected", Map.of("reply", text.strip()))));
        }
        if (l.pendingPermissions().isEmpty() && a.turnOpen) setStatus(l, Status.WORKING, "");
        store.save(a);
        return true;
    }

    /**
     * Claude Code gave up waiting on a card (its result for that tool came back first, e.g. a timeout): the card is
     * closed, so nothing typed or chosen later goes to a request no one is waiting on.
     */
    private void expirePermission(LiveAgent l, String toolUseId, String why) {
        LiveAgent.PendingPermission pp;
        synchronized (l.permissions) {
            pp = l.permissions.remove(toolUseId);
        }
        if (pp == null || pp.answer.isDone()) return;
        record(l, new AgentEvent.Permission(pp.id, pp.tool, pp.input.toString(), pp.proposedRule,
                pp.proposedDescription, "expired: " + why));
        pp.answer.complete(deny(AgentPrompts.result("request_permission", "cancelled", Map.of("reason", why))));
        if (l.pendingPermissions().isEmpty() && l.agent.turnOpen) setStatus(l, Status.WORKING, "");
        else listeners.forEach(x -> x.changed(l.agent));
    }

    private String answerQuestion(Agent a, String requestId, Map<String, String> answers, String reply) {
        LiveAgent l = live.get(a.id);
        LiveAgent.PendingPermission pp = l == null ? null : l.permissions.get(requestId);
        if (pp == null || !pp.question() || pp.answer.isDone()) return "There's no question waiting.";
        String outcome;
        if (reply != null) {
            outcome = "replied: " + reply.strip();
            pp.answer.complete(deny(AgentPrompts.result("request_permission", "replied", Map.of("reply", reply.strip()))));
        } else if (answers == null) {
            outcome = "skipped";
            pp.answer.complete(deny(AgentPrompts.result("request_permission", "skipped", Map.of())));
        } else {
            ObjectNode updated = (ObjectNode) pp.input.deepCopy();
            ObjectNode out = updated.putObject("answers");
            List<String> said = new ArrayList<>();
            for (JsonNode q : pp.input.path("questions")) {
                String text = q.path("question").asText();
                String value = answers.getOrDefault(text, "").strip();
                out.put(text, value);
                said.add(value);
            }
            outcome = "answered: " + String.join(" · ", said);
            pp.answer.complete(allow(updated));
        }
        record(l, new AgentEvent.Permission(pp.id, pp.tool, pp.input.toString(), "", "", outcome));
        if (l.pendingPermissions().isEmpty() && a.turnOpen) setStatus(l, Status.WORKING, "");
        store.save(a);
        return null;
    }

    /**
     * Reading the skills Juno copied for it never asks: a skill reading its own files is part of using it (design
     * §7.4). Only the skill copies: the rest of its run folder holds its tokens ({@code mcp.json}, the git helper).
     */
    List<String> ownFileRules(Agent a) {
        String run = home.agentRunDir(a.id).toAbsolutePath().normalize().toString().replace('\\', '/').replaceFirst("^/", "");
        String skills = "//" + run + "/plugins-*/**";
        return List.of("Read(" + skills + ")", "Grep(" + skills + ")", "Glob(" + skills + ")");
    }

    /** The agent's "always allow" rules, as strings. */
    private static List<String> ruleStrings(Agent a) {
        List<String> out = new ArrayList<>();
        for (Agent.AgentRule r : List.copyOf(a.rules)) out.add(r.rule.strip());
        return out;
    }

    private void cancelPermissions(LiveAgent l, String why) {
        for (LiveAgent.PendingPermission pp : l.pendingPermissions()) {
            record(l, new AgentEvent.Permission(pp.id, pp.tool, pp.input.toString(), pp.proposedRule,
                    pp.proposedDescription, "cancelled"));
            pp.answer.complete(deny(AgentPrompts.result("request_permission", "cancelled", Map.of("reason", why))));
        }
    }

    private static ObjectNode allow(JsonNode input) {
        ObjectNode o = Json.MAPPER.createObjectNode();
        o.put("behavior", "allow");
        o.set("updatedInput", input);
        return o;
    }

    private static ObjectNode deny(String message) {
        ObjectNode o = Json.MAPPER.createObjectNode();
        o.put("behavior", "deny");
        o.put("message", message);
        return o;
    }

    public synchronized void removeRule(Agent a, Agent.AgentRule rule) {
        a.rules.remove(rule);
        saved(a);
    }

    // ---------------------------------------------------------------- the archive (design §7.6)

    /**
     * Takes the agent off the board into the archive: its process stops, its links go, and its folder under
     * {@code agents/} (state, journals, logs, rules, session id) moves to {@code archive/} as it is. Null if done.
     */
    public synchronized String archive(Agent a) {
        LiveAgent l = live.get(a.id);
        if (l == null) return null;
        if (Orchestration.isJuno(a)) return "Juno can't be archived.";
        cancelPermissions(l, "the agent was archived");
        if (l.process != null) {
            AgentProcess p = l.process;
            l.process = null;
            noteChildren(l);
            p.kill();
            p.awaitExit(3_000); // its folder moves next: nothing of it may still have files open (Windows)
        }
        endChildren(l);
        cleanRun(l);
        l.journal.close();
        a.turnOpen = false;
        a.archivedAt = System.currentTimeMillis();
        if (a.status == Status.WORKING || a.status == Status.PERMISSION) a.status = Status.INTERRUPTED;
        store.save(a);
        try {
            Files.createDirectories(home.archiveDir());
            Files.move(home.agentDir(a.id), home.archivedAgentDir(a.id));
        } catch (IOException e) {
            a.archivedAt = 0;
            store.save(a);
            l.journal = new Journal(journalFile(a));
            return "Couldn't archive " + a.name + ": " + e.getMessage();
        }
        live.remove(a.id);
        orchestration.leftBoard(a);
        listeners.forEach(Listener::agentsChanged);
        listeners.forEach(Listener::archiveChanged);
        return null;
    }

    /** The archived agents, most recently archived first. */
    public List<Agent> archived() {
        return store.loadArchived();
    }

    /** Puts an archived agent back on the board with its conversation, which /resume or a message continues. */
    public synchronized String restore(String id) {
        Agent a = archived().stream().filter(x -> x.id.equals(id)).findFirst().orElse(null);
        if (a == null) return "That agent isn't in the archive any more.";
        if (byName(a.name).isPresent()) return "There's already an agent called " + a.name + " on the board.";
        try {
            Files.move(home.archivedAgentDir(id), home.agentDir(id));
        } catch (IOException e) {
            return "Couldn't restore " + a.name + ": " + e.getMessage();
        }
        a.archivedAt = 0;
        a.unread = false;
        LiveAgent l = new LiveAgent(a);
        loadJournal(l);
        live.put(a.id, l);
        store.save(a);
        refreshBranch(l);
        listeners.forEach(Listener::agentsChanged);
        listeners.forEach(Listener::archiveChanged);
        return null;
    }

    /**
     * Deletes an archived agent for good: everything Juno kept for it, and Claude Code's own transcripts of every
     * conversation it had. Its folders are untouched. Null if done.
     */
    public synchronized String deleteArchived(String id) {
        Agent a = archived().stream().filter(x -> x.id.equals(id)).findFirst().orElse(null);
        if (a == null) return null;
        try {
            java.util.Set<String> ids = new java.util.LinkedHashSet<>(a.sessions);
            if (a.sessionId != null) ids.add(a.sessionId);
            for (String session : ids) {
                for (Path t : transcripts(session)) {
                    if (Files.isDirectory(t)) deleteTree(t);
                    else Files.deleteIfExists(t);
                }
            }
            deleteTree(home.archivedAgentDir(id));
        } catch (IOException e) {
            return "Couldn't delete everything of " + a.name + ": " + e.getMessage();
        } finally {
            listeners.forEach(Listener::archiveChanged);
        }
        return null;
    }

    /**
     * Whether Claude Code has deleted a session's transcript. Only when its {@code projects} folder exists: without it
     * (a config folder never used, or one Juno can't see) nothing is concluded and the resume is tried.
     */
    private boolean transcriptGone(String sessionId) {
        if (!Files.isDirectory(provider.configFolder().resolve("projects"))) return false;
        try {
            return transcripts(sessionId).stream().noneMatch(t -> t.toString().endsWith(".jsonl"));
        } catch (IOException e) {
            return false;
        }
    }

    /** Claude Code's files for a session: {@code projects/<project>/<session>.jsonl} and a folder of the same name. */
    private List<Path> transcripts(String sessionId) throws IOException {
        List<Path> out = new ArrayList<>();
        Path projects = provider.configFolder().resolve("projects");
        if (!Files.isDirectory(projects)) return out;
        try (var dirs = Files.list(projects)) {
            for (Path d : dirs.toList()) {
                for (Path t : List.of(d.resolve(sessionId + ".jsonl"), d.resolve(sessionId))) if (Files.exists(t)) out.add(t);
            }
        }
        return out;
    }

    /** The last reply in an archived agent's conversation, for the archive's list; "" if there is none. */
    public String lastReply(Agent archived) {
        String[] last = {""};
        Journal.lines(home.archivedAgentDir(archived.id).resolve("journal").resolve(archived.conversationId + ".jsonl"),
                line -> {
                    if (!Journal.kind(line).equals("message")) return;
                    Journal.Entry e = Journal.parse(line);
                    if (e != null && e.event() instanceof AgentEvent.Message m && m.parent() == null) last[0] = m.text();
                });
        return last[0];
    }

    static void deleteTree(Path dir) throws IOException {
        try (var walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                p.toFile().setWritable(true);
                Files.deleteIfExists(p);
            }
        }
    }

    // ---------------------------------------------------------------- timers and helpers

    private void tick() {
        try {
            long now = System.currentTimeMillis();
            synchronized (this) {
                for (LiveAgent l : live.values()) {
                    if (l.running() && !l.agent.turnOpen && l.pendingPermissions().isEmpty()
                            && now - l.lastActivity > settings.get().idleMillis()) {
                        stopProcess(l); // the next message resumes the conversation
                    }
                }
            }
        } catch (RuntimeException e) {
            System.err.println("Runtime tick failed: " + e);
        }
    }

    private void stopProcess(LiveAgent l) {
        if (l.process != null) {
            AgentProcess p = l.process;
            l.process = null;
            noteChildren(l); // they may outlive it: ended when Juno closes or the agent is archived
            p.close();
        }
        cleanRun(l);
    }

    /** Remembers the programs the agent's process has running now (see {@link LiveAgent#children}). */
    private static void noteChildren(LiveAgent l) {
        AgentProcess p = l.process;
        if (p == null) return;
        try {
            l.children.removeIf(h -> !h.isAlive());
            l.children.addAll(p.children());
        } catch (RuntimeException e) {
            // the system wouldn't list them: nothing remembered this time
        }
    }

    /** Ends the programs the agent started that are still running (the handles know their start time: no stranger). */
    private static void endChildren(LiveAgent l) {
        for (ProcessHandle h : l.children) {
            if (h.isAlive()) h.destroyForcibly();
        }
        l.children.clear();
    }

    /** The per-process files hold the MCP token: deleted when the process ends (design §12). */
    private void cleanRun(LiveAgent l) {
        mcp.unregister(l.token);
        l.token = null;
        synchronized (l.upstreams) {
            l.upstreams.clear();
        }
        Path run = home.agentRunDir(l.agent.id);
        // Everything that can go goes (the token files first of all); a skill folder still in use stays until later.
        List<Path> left = deleteWhatCan(run);
        if (!left.isEmpty()) System.err.println("Left in " + run + " for now (in use): " + left.size() + " entries");
    }

    /** Skill copies of earlier launches, left because something still used them: removed if they can be now. */
    private static void clearOldPlugins(Path run) {
        try (var s = Files.list(run)) {
            for (Path p : s.filter(p -> p.getFileName().toString().startsWith("plugins")).toList()) deleteWhatCan(p);
        } catch (IOException e) {
            // tried again at the next launch
        }
    }

    /**
     * Deletes {@code dir} and everything in it that can be deleted, carrying on past what can't (a file or folder in
     * use on Windows). Returns what is left.
     */
    static List<Path> deleteWhatCan(Path dir) {
        List<Path> left = new ArrayList<>();
        if (!Files.exists(dir)) return left;
        List<Path> all;
        try (var walk = Files.walk(dir)) {
            all = walk.sorted(Comparator.reverseOrder()).toList();
        } catch (IOException | java.io.UncheckedIOException e) {
            left.add(dir);
            return left;
        }
        for (Path p : all) {
            try {
                p.toFile().setWritable(true);
                Files.deleteIfExists(p);
            } catch (IOException e) {
                left.add(p);
            }
        }
        return left;
    }

    void setStatus(LiveAgent l, Status s, String detail) {
        Agent a = l.agent;
        if (a.status != s) a.statusSince = System.currentTimeMillis();
        a.status = s;
        a.statusDetail = detail == null ? "" : detail;
        listeners.forEach(x -> x.changed(a));
    }

    /** The user looked at the pane: the unread dot goes, and Done becomes Idle. */
    public synchronized void markRead(Agent a) {
        LiveAgent l = live.get(a.id);
        if (l == null || (!a.unread && a.status != Status.DONE)) return;
        a.unread = false;
        if (a.status == Status.DONE) setStatus(l, Status.IDLE, "");
        store.save(a);
        listeners.forEach(x -> x.changed(a));
    }

    /** Saves agent changes made elsewhere and tells listeners. */
    public void saved(Agent a) {
        store.save(a);
        listeners.forEach(x -> x.changed(a));
    }

    void notice(LiveAgent l, String text, String level) {
        record(l, new AgentEvent.Notice(text, level));
    }

    /** A pane-only line (e.g. a command's answer); journalled like everything else. */
    public void say(Agent a, String text, String level) {
        LiveAgent l = live.get(a.id);
        if (l != null) notice(l, text, level);
    }

    private void record(LiveAgent l, AgentEvent e) {
        l.journal.append(e);
        synchronized (l.history) {
            l.history.add(e);
            if (l.history.size() > 2 * WINDOW) {
                // Only the end is kept for a pane being built; the journal has the rest (design §7.6).
                l.history.subList(0, WINDOW).clear();
                l.hidden += WINDOW;
            }
        }
        listeners.forEach(x -> x.event(l.agent, e));
    }

    /** Events a pane loads at a time, and at most how much of the journal they may take (design §7.6). */
    public static final int WINDOW = 1500;
    static final long WINDOW_BYTES = 4L * 1024 * 1024;

    /**
     * Opens the current conversation's journal: the end of it (after the last /clear) as history, the meters and last
     * reply counted over all of it, read a line at a time.
     */
    private void loadJournal(LiveAgent l) {
        if (l.journal != null) l.journal.close();
        l.journal = new Journal(journalFile(l.agent));
        l.contextTokens = l.conversationTokens = l.lastTurnTokens = l.turnTokens = 0;
        l.conversationCost = l.lastTurnCost = 0;
        l.lastReply = "";
        Journal.Tail t = Journal.tail(l.journal.file(), WINDOW, WINDOW_BYTES, true, line -> {
            String kind = Journal.kind(line);
            if (!kind.equals("usage") && !kind.equals("message")) return;
            Journal.Entry e = Journal.parse(line);
            if (e == null) return;
            if (e.event() instanceof AgentEvent.Usage u) usage(l, u);
            if (e.event() instanceof AgentEvent.Message m && m.parent() == null) l.lastReply = m.text();
        });
        synchronized (l.history) {
            l.history.clear();
            l.history.addAll(t.events());
            l.hidden = t.hidden();
        }
    }

    /**
     * "Show earlier": the last {@code count} events of the current conversation, past any /clear (design §7.6), and
     * how many come before them.
     */
    public Journal.Tail earlier(Agent a, int count) {
        LiveAgent l = live.get(a.id);
        if (l == null) return new Journal.Tail(List.of(), 0);
        long bytes = WINDOW_BYTES * Math.max(1, (count + WINDOW - 1) / WINDOW);
        return Journal.tail(l.journal.file(), count, bytes, false, null);
    }

    /** /clear: the pane starts again; the agent and the journal keep everything (design §7.6). */
    public synchronized String clearPane(Agent a) {
        LiveAgent l = live.get(a.id);
        if (l == null) return null;
        l.journal.append(new AgentEvent.Cleared("user"));
        synchronized (l.history) {
            l.hidden += l.history.size() + 1;
            l.history.clear();
        }
        listeners.forEach(x -> x.conversationChanged(a));
        return null;
    }

    /** The agent's folders, first = working folder; a private one under {@code ~/.juno} when it has none (design §3). */
    public List<Path> folders(Agent a) {
        List<Path> out = new ArrayList<>();
        for (String f : a.folders) {
            try {
                out.add(Path.of(f));
            } catch (java.nio.file.InvalidPathException e) {
                // an unusable path is skipped
            }
        }
        if (out.isEmpty()) out.add(home.agentHome(a.id));
        return out;
    }

    /** Looks up the branch checked out in the agent's first folder off the calling thread; tells listeners if it changed. */
    private void refreshBranch(LiveAgent l) {
        if (closed || l == null) return;
        timer.execute(() -> {
            try {
                Agent a = l.agent;
                if (a.folders.isEmpty()) return;
                Path f = Path.of(a.folders.get(0));
                String b = Files.isDirectory(f) && Git.isRepository(f) ? Git.currentBranch(f) : "";
                if (!b.equals(a.branch)) {
                    a.branch = b;
                    store.save(a);
                    listeners.forEach(x -> x.changed(a));
                }
            } catch (RuntimeException e) {
                // a pane label; never worth failing for
            }
        });
    }

    private Path journalFile(Agent a) {
        return home.journalsDir(a.id).resolve(a.conversationId + ".jsonl");
    }

    private static String newConversationId() {
        return java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    // ---------------------------------------------------------------- Juno's MCP server (design §4.4)

    @Override
    public String refusal(String agentId, String tool) {
        LiveAgent l = live.get(agentId);
        if (l == null) return AgentPrompts.agentGone();
        return orchestration.refusal(l.agent, tool);
    }

    @Override
    public JunoMcpServer.Reply call(String agentId, String tool, JsonNode args) {
        return orchestration.call(agentId, tool, args);
    }

    @Override
    public ArrayNode hostTools(String agentId, String server) {
        return host.tools(agentId, server);
    }

    @Override
    public ObjectNode hostCall(String agentId, String server, String tool, JsonNode args) {
        return host.call(agentId, server, tool, args);
    }

    @Override
    public String gitCredential(String agentId, String request) {
        return host.gitCredential(agentId, request);
    }

    /**
     * A notice for the agent (a link change, the loop guard): into its running turn at once when it is working, as a
     * message typed mid-turn would be; otherwise with its next message. It never starts a turn by itself.
     */
    synchronized void notify(Agent a, String text) {
        LiveAgent l = live.get(a.id);
        if (l != null && a.turnOpen && l.running()) {
            record(l, new AgentEvent.UserText(text, "notice"));
            l.process.send(provider.userMessage(text));
            return;
        }
        a.notices.add(text);
        store.save(a);
    }

    /** For tests: the MCP server's URL. */
    public String mcpUrl() {
        return mcp.url();
    }
}
