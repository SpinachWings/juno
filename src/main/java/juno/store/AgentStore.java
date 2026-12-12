package juno.store;

import juno.model.Agent;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** Agents under {@code ~/.juno/agents/<id>/agent.json}, saved atomically as things happen (design §12). */
public final class AgentStore {
    private final JunoHome home;

    public AgentStore(JunoHome home) {
        this.home = home;
    }

    public List<Agent> loadAll() {
        return load(home.agentsDir());
    }

    /** The archived agents (design §7.6), most recently archived first. */
    public List<Agent> loadArchived() {
        List<Agent> out = load(home.archiveDir());
        out.sort(Comparator.comparingLong((Agent a) -> a.archivedAt).reversed());
        return out;
    }

    private static List<Agent> load(Path parent) {
        List<Agent> out = new ArrayList<>();
        if (!Files.isDirectory(parent)) return out;
        try (Stream<Path> dirs = Files.list(parent)) {
            for (Path d : (Iterable<Path>) dirs::iterator) {
                Path f = d.resolve("agent.json");
                if (!Files.isRegularFile(f)) continue;
                try {
                    Agent a = Json.MAPPER.readValue(f.toFile(), Agent.class);
                    // Older versions could save the same "always allow" rule many times; keep the first of each.
                    java.util.Set<String> seen = new java.util.HashSet<>();
                    a.rules.removeIf(r -> r.rule == null || juno.comms.PermissionRules.broken(r.rule)
                            || !seen.add(r.rule.strip()));
                    out.add(a);
                } catch (IOException e) {
                    System.err.println("Skipping unreadable agent " + f + ": " + e.getMessage());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        out.sort(Comparator.comparingLong(a -> a.created));
        return out;
    }

    public synchronized void save(Agent a) {
        write(home.agentDir(a.id), a);
    }

    private static void write(Path dir, Agent a) {
        try {
            AtomicFiles.write(dir.resolve("agent.json"), Json.MAPPER.writeValueAsBytes(a));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save agent " + a.name + ": " + e.getMessage(), e);
        }
    }
}
