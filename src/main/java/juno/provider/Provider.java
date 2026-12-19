package juno.provider;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Everything CLI-specific (design §10): command line, output → events, resume, MCP config, skills and version
 * check. The rest of Juno only sees {@link AgentEvent}s and {@link LaunchSpec}s.
 */
public interface Provider {
    String id();

    /** The CLI's own config folder (where its conversation transcripts live). */
    Path configFolder();

    /** Runs the executable's version command. */
    VersionCheck checkVersion(String executable);

    /**
     * The command that signs the CLI in without its interactive screen: it prints a link to open and may then read a
     * code pasted back from the browser on its input (design §8, {@code /login}).
     */
    List<String> loginCommand(String executable);

    /** The command that signs the CLI out. */
    List<String> logoutCommand(String executable);

    /** Whether the CLI is signed in, and as whom; runs its status command. */
    AuthStatus authStatus(String executable);

    /**
     * {@code known} false when the status couldn't be read (an old CLI, or it failed); {@code who} is the account's
     * email or the way it signs in, when it says.
     */
    record AuthStatus(boolean known, boolean loggedIn, String who) {}

    /** The full command line for one agent process (the executable first; wrapped for Windows where needed). */
    List<String> commandLine(LaunchSpec spec);

    /** Environment changes for the process: values to set, and names (with a trailing {@code *} as a prefix) to drop. */
    Map<String, String> environment(LaunchSpec spec);

    List<String> environmentToRemove();

    /**
     * Drops from {@code env} what {@link #environmentToRemove} names (e.g. the variables of a Claude Code session Juno
     * itself runs in). Agents, the login and the status check all start this way, so they see the same config folder.
     */
    default void cleanEnvironment(Map<String, String> env) {
        for (String drop : environmentToRemove()) {
            if (drop.endsWith("*")) {
                String prefix = drop.substring(0, drop.length() - 1);
                env.keySet().removeIf(k -> k.startsWith(prefix));
            } else {
                env.remove(drop);
            }
        }
    }

    /** A parser for one process's output; it keeps state across lines. */
    StreamParser newParser();

    /** The line written to the process's input to send a message. */
    String userMessage(String text);

    /** The line that interrupts the current turn. */
    String interrupt(String requestId);

    /** The message that compacts the conversation. */
    String compactMessage();

    /**
     * MCP config file contents connecting the agent to Juno's server and, under their names, to the host MCP servers
     * it may use (URLs of Juno's proxy, design §6; same token).
     */
    String mcpConfig(String junoUrl, String token, Map<String, String> hostServers);

    /** Settings file contents: {@code allow} never asks, {@code deny} is refused (the tool isn't offered). */
    String permissionSettings(List<String> allow, List<String> deny);

    /** The name the permission prompt tool has inside the agent. */
    String permissionPromptTool();

    /** Writes the agent's skills as a session-only plugin folder; returns the folder to load, or null if none. */
    Path writeSkills(Path dir, List<SkillSet> skills) throws IOException;

    /** One pack: its folder of skills ({@code <dir>/<skill>/SKILL.md}) and their names. */
    record SkillSet(String packId, String packName, Path skillsDir, List<String> skills) {}

    /** Turns output lines into events. */
    interface StreamParser {
        List<AgentEvent> parse(String line);
    }

    /**
     * Everything one launch needs. Blank strings and nulls mean "CLI default" / "none". {@code gitEnvironment}: the git
     * settings of design §5.3; a null value removes the variable.
     */
    /**
     * One agent process. {@code addDirs}: further folders it may work in. {@code strictMcp}: only the servers in
     * {@code mcpConfigFile} (Juno), else the user's own MCP servers load too. {@code permissionsFile}: the rules that
     * never ask and the tools refused, written by {@link #permissionSettings} (a file, never the command line: a rule
     * with a quote in it once broke every argument after it on Windows).
     */
    record LaunchSpec(String executable, Path workingDir, List<Path> addDirs, String model, String effort,
                      Path permissionsFile, Path systemPromptFile,
                      Path mcpConfigFile, boolean strictMcp, Path pluginDir, String resumeSession, String agentId,
                      Map<String, String> gitEnvironment, boolean chrome, String permissionMode) {}

    /** Result of a version check; {@code message} is ready to show. */
    record VersionCheck(boolean ok, String version, String message) {}
}
