package juno;

import juno.provider.Provider;
import juno.provider.claude.ClaudeCodeProvider;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Claude Code's provider, but launching {@link FakeClaude}: every agent's messages are logged to {@code <dir>/<agent>.log}. */
public final class FakeProvider implements Provider {
    private final ClaudeCodeProvider real;
    private final Path logs;

    public FakeProvider(ClaudeCodeProvider real, Path logs) {
        this.real = real;
        this.logs = logs;
    }

    public Path log(String agentId) {
        return logs.resolve(agentId + ".log");
    }

    @Override public String id() { return real.id(); }
    @Override public Path configFolder() { return real.configFolder(); }
    @Override public VersionCheck checkVersion(String executable) { return new VersionCheck(true, "9.9.9", "fake"); }

    private static List<String> java(String... args) {
        List<String> c = new java.util.ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), FakeLogin.class.getName()));
        c.addAll(List.of(args));
        return c;
    }

    @Override public List<String> loginCommand(String executable) { return java(); }
    @Override public List<String> logoutCommand(String executable) { return java("logout"); }
    @Override public AuthStatus authStatus(String executable) { return new AuthStatus(true, true, "tester@example.com"); }

    /** Set: a launch in auto mode fails at once, as Claude Code does when auto mode isn't available. */
    public volatile boolean refuseAuto;

    @Override
    public List<String> commandLine(LaunchSpec spec) {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> c = new java.util.ArrayList<>(List.of(java, "-cp", System.getProperty("java.class.path"),
                FakeClaude.class.getName(), spec.mcpConfigFile().toString(),
                "fake-" + spec.agentId() + "-" + System.nanoTime(), log(spec.agentId()).toString()));
        if (refuseAuto && juno.model.Agent.AUTO.equals(spec.permissionMode())) c.add("REFUSE_AUTO");
        return c;
    }

    @Override public Map<String, String> environment(LaunchSpec spec) { return Map.of(); }
    @Override public List<String> environmentToRemove() { return List.of(); }
    @Override public StreamParser newParser() { return real.newParser(); }
    @Override public String userMessage(String text) { return real.userMessage(text); }
    @Override public String interrupt(String requestId) { return real.interrupt(requestId); }
    @Override public String compactMessage() { return real.compactMessage(); }
    @Override public String mcpConfig(String junoUrl, String token, Map<String, String> hostServers) { return real.mcpConfig(junoUrl, token, hostServers); }
    @Override public String permissionPromptTool() { return real.permissionPromptTool(); }
    @Override public String permissionSettings(List<String> allow, List<String> deny) { return real.permissionSettings(allow, deny); }
    @Override public Path writeSkills(Path dir, List<SkillSet> skills) throws IOException { return real.writeSkills(dir, skills); }
}
