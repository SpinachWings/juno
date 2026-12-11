package juno.store;

import java.nio.file.Path;

/** The data folder: {@code ~/.juno}, or {@code JUNO_HOME} when set. */
public final class JunoHome {
    private final Path root;

    public JunoHome(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    public static JunoHome fromEnvironment() {
        String env = System.getenv("JUNO_HOME");
        if (env != null && !env.isBlank()) return new JunoHome(Path.of(env));
        return new JunoHome(Path.of(System.getProperty("user.home"), ".juno"));
    }

    public Path root() { return root; }
    public Path settingsFile() { return root.resolve("settings.json"); }
    public Path skillsDir() { return root.resolve("skills"); }
    public Path bundledSkillsDir() { return skillsDir().resolve("bundled"); }
    public Path librarySkillsDir() { return skillsDir().resolve("library"); }
    public Path agentsDir() { return root.resolve("agents"); }
    public Path agentDir(String id) { return agentsDir().resolve(id); }
    /** An agent's private empty working folder when it has no folders (design §3). */
    public Path agentHome(String id) { return agentDir(id).resolve("home"); }
    /** Per-process files (system prompt, mcp.json, skills plugin); deleted when the process ends. */
    public Path agentRunDir(String id) { return agentDir(id).resolve("run"); }
    public Path journalsDir(String id) { return agentDir(id).resolve("journal"); }
    public Path logsDir(String id) { return agentDir(id).resolve("logs"); }
    /** PRs/MRs agents opened, until closed in the PRs tab (design §9). */
    public Path prsFile() { return root.resolve("prs.json"); }
    public Path layoutFile() { return root.resolve("layout.json"); }
    /** The Folders view's open tabs and layout (design §9). */
    public Path foldersStateFile() { return root.resolve("folders.json"); }
    /** Archived agents, each in its own folder as it was under {@code agents/} (design §7.6). */
    public Path archiveDir() { return root.resolve("archive"); }
    public Path archivedAgentDir(String id) { return archiveDir().resolve(id); }
    /** Files and folders deleted in the Folders view, held while Juno is open so they can be undone (design §9). */
    public Path trashDir() { return root.resolve("trash"); }
    /** Open links between agents (design §4.1). */
    public Path commsFile() { return root.resolve("comms.json"); }
}
