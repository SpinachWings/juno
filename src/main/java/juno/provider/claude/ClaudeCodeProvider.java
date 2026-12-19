package juno.provider.claude;

import com.fasterxml.jackson.databind.node.ObjectNode;
import juno.provider.Provider;
import juno.store.AtomicFiles;
import juno.store.Json;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Claude Code behind {@link Provider} (design §10). Flags verified against Claude Code 2.1.314. */
public final class ClaudeCodeProvider implements Provider {
    /** Juno's MCP server's name inside agents: its tools are {@code mcp__juno__<tool>}. */
    public static final String JUNO_SERVER = "juno";
    /** How long Claude Code waits on a call to Juno's server: a day, so a permission card can wait for the user. */
    static final long JUNO_SERVER_TIMEOUT_MS = 24L * 3600 * 1000;

    /**
     * Variables a parent Claude Code session sets for its own children. Passed on, they make an agent behave as part
     * of that session (its tools, auth, messaging), e.g. when Juno itself is started from Claude Code.
     */
    private static final List<String> PARENT_SESSION_VARIABLES = List.of(
            "CLAUDECODE", "CLAUDE_PID", "CLAUDE_EFFORT", "AI_AGENT", "CLAUDE_AGENT_SDK_*",
            "CLAUDE_CODE_ENTRYPOINT", "CLAUDE_CODE_SESSION_ID", "CLAUDE_CODE_HOST_SESSION_ID",
            "CLAUDE_CODE_CHILD_SESSION", "CLAUDE_CODE_SESSION_ATTENDED", "CLAUDE_CODE_SDK_HAS_HOST_AUTH_REFRESH",
            "CLAUDE_CODE_MESSAGING_*", "CLAUDE_CODE_EXECPATH", "CLAUDE_CODE_TERMINAL_MCP_TOOLS",
            "CLAUDE_CODE_DESKTOP_APP_VERSION", "CLAUDE_CODE_ACCOUNT_UUID", "CLAUDE_CODE_ORGANIZATION_UUID",
            "CLAUDE_CODE_USER_EMAIL", "CLAUDE_CODE_OAUTH_SCOPES", "CLAUDE_CODE_EMIT_*", "CLAUDE_CODE_ENABLE_*",
            "CLAUDE_CODE_REPORT_FINDINGS", "CLAUDE_CODE_EAGER_FLUSH", "CLAUDE_CODE_STARTUP_FAILURE_RESULTS",
            "CLAUDE_CODE_DISABLE_CRON", "CLAUDE_CODE_DISABLE_TERMINAL_TITLE", "CLAUDE_PREVIEW_CLASSIFIER_FLOOR",
            "CLAUDE_CODE_SIMPLE", "BAGGAGE");

    private final Path claudeDir;

    public ClaudeCodeProvider() {
        this(defaultClaudeDir());
    }

    public ClaudeCodeProvider(Path claudeDir) {
        this.claudeDir = claudeDir;
    }

    /** Claude Code's config folder: {@code CLAUDE_CONFIG_DIR}, else {@code ~/.claude}. */
    public static Path defaultClaudeDir() {
        String env = System.getenv("CLAUDE_CONFIG_DIR");
        return env != null && !env.isBlank() ? Path.of(env) : Path.of(System.getProperty("user.home"), ".claude");
    }

    @Override public String id() { return "claude"; }

    @Override public VersionCheck checkVersion(String executable) { return ClaudeVersion.check(executable); }

    @Override
    public List<String> loginCommand(String executable) {
        List<String> c = ClaudeVersion.launcher(executable);
        c.addAll(List.of("auth", "login"));
        return c;
    }

    @Override
    public List<String> logoutCommand(String executable) {
        List<String> c = ClaudeVersion.launcher(executable);
        c.addAll(List.of("auth", "logout"));
        return c;
    }

    /** {@code claude auth status --json}: {@code loggedIn}, and the email (or the auth method) when signed in. */
    @Override
    public AuthStatus authStatus(String executable) {
        try {
            List<String> c = ClaudeVersion.launcher(executable);
            c.addAll(List.of("auth", "status", "--json"));
            ProcessBuilder pb = new ProcessBuilder(c);
            cleanEnvironment(pb.environment());
            Process p = pb.start();
            p.getOutputStream().close();
            byte[] out = p.getInputStream().readAllBytes(); // exits 1 when not signed in; the JSON says so anyway
            p.waitFor(15, java.util.concurrent.TimeUnit.SECONDS);
            com.fasterxml.jackson.databind.JsonNode j = Json.MAPPER.readTree(out);
            if (j == null || !j.has("loggedIn")) return new AuthStatus(false, false, "");
            String who = "";
            for (String f : List.of("email", "emailAddress", "accountEmail")) {
                if (j.path(f).isTextual() && !j.path(f).asText().isBlank()) { who = j.path(f).asText(); break; }
            }
            if (who.isEmpty() && j.path("account").path("email").isTextual()) who = j.path("account").path("email").asText();
            if (who.isEmpty() && j.path("authMethod").isTextual() && !"none".equals(j.path("authMethod").asText())) {
                who = j.path("authMethod").asText();
            }
            return new AuthStatus(true, j.path("loggedIn").asBoolean(), who);
        } catch (IOException | RuntimeException e) {
            return new AuthStatus(false, false, "");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new AuthStatus(false, false, "");
        }
    }

    @Override
    public Path configFolder() { return claudeDir; }

    @Override
    public List<String> commandLine(LaunchSpec s) {
        List<String> c = ClaudeVersion.launcher(s.executable());
        c.addAll(List.of("-p", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose",
                "--forward-subagent-text"));
        if (notBlank(s.model())) c.addAll(List.of("--model", s.model()));
        if (notBlank(s.effort())) c.addAll(List.of("--effort", s.effort()));
        if (s.permissionsFile() != null) c.addAll(List.of("--settings", s.permissionsFile().toString()));
        // Auto: Claude Code's classifier runs routine actions and asks (through the prompt tool) for the rest.
        if (juno.model.Agent.AUTO.equals(s.permissionMode())) c.addAll(List.of("--permission-mode", "auto"));
        if (juno.model.Agent.FULL.equals(s.permissionMode())) c.add("--dangerously-skip-permissions");
        if (s.systemPromptFile() != null) {
            c.addAll(List.of("--append-system-prompt-file", s.systemPromptFile().toString()));
        }
        for (Path d : s.addDirs()) c.addAll(List.of("--add-dir", d.toString()));
        if (s.chrome()) c.add("--chrome");
        if (s.strictMcp()) c.add("--strict-mcp-config");
        if (s.mcpConfigFile() != null) {
            c.addAll(List.of("--mcp-config", s.mcpConfigFile().toString()));
            c.addAll(List.of("--permission-prompt-tool", permissionPromptTool()));
        }
        if (s.pluginDir() != null) c.addAll(List.of("--plugin-dir", s.pluginDir().toString()));
        if (notBlank(s.resumeSession())) c.addAll(List.of("--resume", s.resumeSession()));
        return c;
    }

    @Override
    public Map<String, String> environment(LaunchSpec s) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("JUNO_AGENT_ID", s.agentId());
        return env;
    }

    @Override public List<String> environmentToRemove() { return PARENT_SESSION_VARIABLES; }

    @Override public StreamParser newParser() { return new ClaudeStreamParser(); }

    @Override
    public String userMessage(String text) {
        ObjectNode root = Json.MAPPER.createObjectNode();
        root.put("type", "user");
        ObjectNode msg = root.putObject("message");
        msg.put("role", "user");
        msg.put("content", text);
        return root.toString();
    }

    @Override
    public String interrupt(String requestId) {
        ObjectNode root = Json.MAPPER.createObjectNode();
        root.put("type", "control_request");
        root.put("request_id", requestId);
        root.putObject("request").put("subtype", "interrupt");
        return root.toString();
    }

    @Override public String compactMessage() { return "/compact"; }

    @Override
    public String mcpConfig(String junoUrl, String token, Map<String, String> hostServers) {
        ObjectNode root = Json.MAPPER.createObjectNode();
        ObjectNode servers = root.putObject("mcpServers");
        Map<String, String> all = new LinkedHashMap<>();
        all.put(JUNO_SERVER, junoUrl);
        all.putAll(hostServers);
        all.forEach((name, url) -> {
            ObjectNode s = servers.putObject(name);
            s.put("type", "http");
            s.put("url", url);
            // Claude Code gives up on an MCP call after 60 s unless the server says otherwise; permission prompts and
            // questions wait on Juno's server for the user, however long that takes (design §7.4).
            if (name.equals(JUNO_SERVER)) s.put("timeout", JUNO_SERVER_TIMEOUT_MS);
            s.putObject("headers").put("Authorization", "Bearer " + token);
        });
        return root.toPrettyString();
    }

    /** Claude Code's settings format; it adds these to the user's own settings for this process only. */
    @Override
    public String permissionSettings(List<String> allow, List<String> deny) {
        ObjectNode root = Json.MAPPER.createObjectNode();
        ObjectNode p = root.putObject("permissions");
        allow.forEach(p.putArray("allow")::add);
        deny.forEach(p.putArray("deny")::add);
        return root.toPrettyString();
    }

    @Override public String permissionPromptTool() { return "mcp__" + JUNO_SERVER + "__request_permission"; }

    /** One plugin per pack, named after the pack, so skills are {@code <pack>:<skill>} as packs expect. */
    @Override
    public Path writeSkills(Path dir, List<SkillSet> skills) throws IOException {
        deleteTree(dir);
        if (skills.isEmpty()) return null;
        for (SkillSet set : skills) {
            Path plugin = dir.resolve(set.packId());
            ObjectNode manifest = Json.MAPPER.createObjectNode();
            manifest.put("name", set.packId());
            manifest.put("version", "1.0.0");
            manifest.put("description", set.packName() + " (skills given by Juno)");
            AtomicFiles.writeString(plugin.resolve(".claude-plugin/plugin.json"), manifest.toPrettyString());
            for (String skill : set.skills()) copyTree(set.skillsDir().resolve(skill), plugin.resolve("skills/" + skill));
        }
        return dir;
    }

    private static void copyTree(Path from, Path to) throws IOException {
        if (!Files.isDirectory(from)) return;
        try (var walk = Files.walk(from)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                Path dest = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(dest);
                else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(p, dest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        List<Path> all;
        try (var walk = Files.walk(dir)) {
            all = new ArrayList<>(walk.toList());
        }
        all.sort(java.util.Comparator.reverseOrder());
        for (Path p : all) Files.deleteIfExists(p);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
