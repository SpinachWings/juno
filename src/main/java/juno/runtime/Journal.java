package juno.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import juno.provider.AgentEvent;
import juno.store.Json;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * One conversation's event journal: {@code journal/<conversation>.jsonl}, one event per line, written as it happens
 * (design §12). It is the pane's history after a restart and the source of the resume recap and usage history.
 * Lines are appended and flushed one at a time; a torn last line (crash mid-write) is skipped on reading.
 */
public final class Journal {
    public record Entry(long at, AgentEvent event) {}

    private final Path file;
    private BufferedWriter out;

    public Journal(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    public synchronized void append(AgentEvent e) {
        try {
            if (out == null) {
                Files.createDirectories(file.getParent());
                out = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            }
            ObjectNode line = Json.MAPPER.createObjectNode();
            line.put("at", System.currentTimeMillis());
            line.set("ev", Json.MAPPER.valueToTree(e));
            out.write(Json.MAPPER.writer().without(com.fasterxml.jackson.databind.SerializationFeature.INDENT_OUTPUT)
                    .writeValueAsString(line));
            out.write('\n');
            out.flush();
        } catch (IOException ex) {
            System.err.println("Journal write failed (" + file + "): " + ex.getMessage());
        }
    }

    public synchronized void close() {
        if (out == null) return;
        try {
            out.close();
        } catch (IOException ignored) {
            // nothing to do
        }
        out = null;
    }

    /** Every entry, in order. Only for small journals and tests; a pane loads {@link #tail}. */
    public static List<Entry> read(Path file) {
        List<Entry> out = new ArrayList<>();
        lines(file, line -> {
            Entry e = parse(line);
            if (e != null) out.add(e);
        });
        return out;
    }

    /** Every line in order, unparsed, read one at a time (a long journal is never held whole). */
    public static void lines(Path file, Consumer<String> each) {
        if (!Files.isRegularFile(file)) return;
        try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            for (String line; (line = r.readLine()) != null; ) {
                if (!line.isBlank()) each.accept(line);
            }
        } catch (IOException e) {
            System.err.println("Journal read failed (" + file + "): " + e.getMessage());
        }
    }

    /** A line's entry, or null for a line cut short by a crash. */
    public static Entry parse(String line) {
        try {
            JsonNode n = Json.MAPPER.readTree(line);
            return new Entry(n.path("at").asLong(), Json.MAPPER.treeToValue(n.get("ev"), AgentEvent.class));
        } catch (Exception torn) {
            return null;
        }
    }

    /** A line's kind of event ({@code usage}, {@code session}, {@code cleared}…), found without parsing it. */
    public static String kind(String line) {
        int i = line.indexOf("\"event\":\"");
        if (i < 0) return "";
        int start = i + 9;
        int end = line.indexOf('"', start);
        return end < 0 ? "" : line.substring(start, end);
    }

    /** What a pane loads: the end of the journal, and how many events come before it. */
    public record Tail(List<AgentEvent> events, int hidden) {}

    /**
     * The last {@code maxEvents} events, at most {@code maxBytes} of them (always at least one), after the last
     * {@code cleared} mark when {@code fromLastClear} (design §7.6). {@code every} sees each line on the way, for meters.
     * Session lines aren't shown, so they are neither in the tail nor counted.
     */
    public static Tail tail(Path file, int maxEvents, long maxBytes, boolean fromLastClear, Consumer<String> every) {
        ArrayDeque<String> window = new ArrayDeque<>();
        long[] bytes = {0};
        int[] hidden = {0};
        lines(file, line -> {
            if (every != null) every.accept(line);
            String kind = kind(line);
            if (kind.equals("session")) return;
            if (fromLastClear && kind.equals("cleared")) {
                hidden[0] += window.size() + 1;
                window.clear();
                bytes[0] = 0;
                return;
            }
            window.addLast(line);
            bytes[0] += line.length();
            while (window.size() > maxEvents || window.size() > 1 && bytes[0] > maxBytes) {
                bytes[0] -= window.removeFirst().length();
                hidden[0]++;
            }
        });
        List<AgentEvent> events = new ArrayList<>();
        for (String line : window) {
            Entry e = parse(line);
            if (e != null) events.add(e.event());
        }
        return new Tail(events, hidden[0]);
    }
}
