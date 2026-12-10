package juno.runtime;

import juno.model.Agent;
import juno.store.JunoHome;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Juno's own record of earlier conversations (design §7.9): the journal and log of each conversation an agent had.
 * The current one is always kept; of the others, the last {@value #KEEP} younger than {@value #MAX_DAYS} days are.
 */
final class JournalFiles {
    static final int KEEP = 10;
    static final int MAX_DAYS = 30;

    private JournalFiles() {}

    /** Deletes the journals and logs that fall outside the limits, for an agent on the board. */
    static void applyLimits(JunoHome home, Agent a, long now) {
        applyLimits(home.agentDir(a.id), a, now);
    }

    /** The same, for the agent whose folder is {@code agentDir} (under {@code agents/} or {@code archive/}). */
    static void applyLimits(Path agentDir, Agent a, long now) {
        List<Path> earlier = new ArrayList<>();
        Path dir = agentDir.resolve("journal");
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(p -> p.getFileName().toString().endsWith(".jsonl"))
                    .filter(p -> !id(p).equals(a.conversationId)).forEach(earlier::add);
        } catch (IOException e) {
            return;
        }
        earlier.sort(Comparator.comparing((Path p) -> id(p)).reversed()); // ids start with their date and time
        long oldest = now - MAX_DAYS * 24L * 3600 * 1000;
        for (int i = 0; i < earlier.size(); i++) {
            Path p = earlier.get(i);
            if (i < KEEP && modified(p) >= oldest) continue;
            delete(agentDir, a, id(p));
        }
    }

    private static String id(Path journal) {
        String n = journal.getFileName().toString();
        return n.substring(0, n.length() - ".jsonl".length());
    }

    private static long modified(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    private static void delete(Path agentDir, Agent a, String conversation) {
        try {
            Files.deleteIfExists(agentDir.resolve("journal").resolve(conversation + ".jsonl"));
            Files.deleteIfExists(agentDir.resolve("logs").resolve(conversation + ".log"));
            Files.deleteIfExists(agentDir.resolve("logs").resolve(conversation + ".log.1"));
        } catch (IOException e) {
            System.err.println("Couldn't delete an old conversation of " + a.name + ": " + e.getMessage());
        }
    }
}
