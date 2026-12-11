package juno.store;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Undo and redo for the Folders view (design §9), for as long as Juno is open. Deleting moves the item into a holding
 * folder under {@code ~/.juno/trash/<run>/}, so undo can put it back; when Juno closes, what is still held goes to the
 * system trash from where it was (so the system's Restore puts it back there). Where there is no system trash, it stays
 * in {@code ~/.juno/trash} and is removed after 30 days.
 */
public final class FolderHistory {
    /** How many steps are kept; older ones can't be undone (what they deleted stays held until Juno closes). */
    static final int LIMIT = 200;
    static final Duration KEEP_WITHOUT_SYSTEM_TRASH = Duration.ofDays(30);
    private static final String ORIGIN = "origin.txt";
    private static final String ITEM = "item";

    /** What a step did to one path: {@code from} went to {@code to}; null {@code to} means gone, null {@code from} appeared. */
    public record Change(Path from, Path to) { }

    /** One thing that can be undone and redone. */
    public interface Step {
        String label();
        List<Change> undo();
        List<Change> redo();
    }

    private final Path runDir;
    private final Deque<Step> undo = new ArrayDeque<>();
    private final Deque<Step> redo = new ArrayDeque<>();
    private int slots;

    public FolderHistory(Path trashRoot) {
        this.runDir = trashRoot.resolve(System.currentTimeMillis() + "-" + ProcessHandle.current().pid());
    }

    public Path runDir() { return runDir; }

    public boolean canUndo() { return !undo.isEmpty(); }
    public boolean canRedo() { return !redo.isEmpty(); }
    public String undoLabel() { return undo.isEmpty() ? "" : undo.peek().label(); }
    public String redoLabel() { return redo.isEmpty() ? "" : redo.peek().label(); }

    /** Undoes the last step. A refusal (something changed on disk since) throws and keeps the step. */
    public List<Change> undo() {
        Step s = undo.peek();
        if (s == null) return List.of();
        List<Change> c = s.undo();
        undo.pop();
        redo.push(s);
        return c;
    }

    public List<Change> redo() {
        Step s = redo.peek();
        if (s == null) return List.of();
        List<Change> c = s.redo();
        redo.pop();
        undo.push(s);
        return c;
    }

    /** Records a step that was just done; the redo list is dropped. */
    public void record(Step s) {
        undo.push(s);
        redo.clear();
        while (undo.size() > LIMIT) undo.removeLast();
    }

    // ---------------------------------------------------------------- the operations

    /** Moves (or renames) {@code from} to {@code to} and records it. Refuses when {@code to} exists. */
    public void move(String label, Path from, Path to) {
        relocate(from, to);
        record(new Moved(label, from, to));
    }

    /** Records a move or rename that was just done (by {@link FolderTree}). */
    public void moved(String label, Path from, Path to) {
        record(new Moved(label, from, to));
    }

    /** Moves {@code path} into the holding folder and records it. */
    public void delete(String label, Path path) {
        Deleted d = new Deleted(label, path);
        d.redo();
        record(d);
    }

    /** Records that {@code path} was just created (a new file or folder, a pasted copy); undo takes it away. */
    public void created(String label, Path path) {
        record(new Created(label, path));
    }

    /** Several steps that undo and redo as one (e.g. pasting several files). */
    public void group(String label, List<Step> steps) {
        if (!steps.isEmpty()) record(new Group(label, List.copyOf(steps)));
    }

    public Step createdStep(String label, Path path) { return new Created(label, path); }

    /** A change to the list of folders: undo puts {@code before} back through {@code apply}, redo {@code after}. */
    public void listChanged(String label, List<String> before, List<String> after, Consumer<List<String>> apply) {
        if (before.equals(after)) return;
        record(new ListChanged(label, List.copyOf(before), List.copyOf(after), apply));
    }

    private record Moved(String label, Path from, Path to) implements Step {
        public List<Change> undo() { relocate(to, from); return List.of(new Change(to, from)); }
        public List<Change> redo() { relocate(from, to); return List.of(new Change(from, to)); }
    }

    /** Deleted: redo (and the first time) holds it; undo puts it back. */
    private final class Deleted implements Step {
        private final String label;
        private final Path path;
        private Path slot;
        Deleted(String label, Path path) { this.label = label; this.path = path; }
        public String label() { return label; }
        public List<Change> undo() {
            relocate(slot.resolve(ITEM), path);
            deleteTree(slot);
            slot = null;
            return List.of(new Change(null, path));
        }
        public List<Change> redo() {
            slot = hold(path);
            return List.of(new Change(path, null));
        }
    }

    /** Created: undo holds it, redo puts it back. */
    private final class Created implements Step {
        private final Deleted inverse;
        Created(String label, Path path) { inverse = new Deleted(label, path); }
        public String label() { return inverse.label; }
        public List<Change> undo() { return inverse.redo(); }
        public List<Change> redo() { return inverse.undo(); }
    }

    private record Group(String label, List<Step> steps) implements Step {
        public List<Change> undo() {
            List<Change> out = new ArrayList<>();
            for (int i = steps.size() - 1; i >= 0; i--) out.addAll(steps.get(i).undo());
            return out;
        }
        public List<Change> redo() {
            List<Change> out = new ArrayList<>();
            for (Step s : steps) out.addAll(s.redo());
            return out;
        }
    }

    private record ListChanged(String label, List<String> before, List<String> after, Consumer<List<String>> apply)
            implements Step {
        public List<Change> undo() { apply.accept(before); return List.of(); }
        public List<Change> redo() { apply.accept(after); return List.of(); }
    }

    // ---------------------------------------------------------------- the holding folder

    /** Moves {@code path} into a new slot of this run's holding folder, with a note of where it came from. */
    private Path hold(Path path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS))
            throw new FolderTree.FolderException(path.getFileName() + " is no longer there.");
        Path slot = runDir.resolve(String.valueOf(++slots));
        try {
            Files.createDirectories(slot);
            Files.writeString(slot.resolve(ORIGIN), path.toAbsolutePath().normalize().toString());
        } catch (IOException e) {
            throw new FolderTree.FolderException("Couldn't set aside " + path.getFileName() + ": " + e.getMessage());
        }
        relocate(path, slot.resolve(ITEM));
        return slot;
    }

    /**
     * Moves a file or folder. A rename when both are on one drive; otherwise a copy, then the original is deleted.
     * Refuses when the source is gone or the target exists.
     */
    static void relocate(Path from, Path to) {
        if (!Files.exists(from, LinkOption.NOFOLLOW_LINKS))
            throw new FolderTree.FolderException(from.getFileName() + " is no longer there; it was changed outside Juno.");
        if (Files.exists(to, LinkOption.NOFOLLOW_LINKS))
            throw new FolderTree.FolderException("There is already something called " + to.getFileName() + " in "
                    + to.getParent() + ".");
        try {
            if (!Files.isDirectory(to.getParent()))
                throw new FolderTree.FolderException(to.getParent() + " is no longer there.");
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                copyTree(from, to);
                deleteTree(from);
            }
        } catch (IOException e) {
            throw new FolderTree.FolderException("Couldn't move " + from.getFileName() + ": " + e.getMessage());
        }
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path p : walk.toList()) {
                Path t = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(t);
                else Files.copy(p, t, StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
            }
        }
    }

    static void deleteTree(Path p) {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        try (Stream<Path> walk = Files.walk(p)) {
            for (Path x : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(x);
        } catch (IOException e) {
            throw new FolderTree.FolderException("Couldn't remove " + p.getFileName() + ": " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- emptying

    /**
     * On closing: what this run still holds goes to the system trash (or stays, see the class comment).
     * {@code systemTrash} is null where there is none.
     */
    public void close(Predicate<Path> systemTrash) {
        undo.clear();
        redo.clear();
        empty(runDir, systemTrash);
    }

    /**
     * On starting: runs left behind (Juno crashed or was killed) go to the system trash; where there is none, runs older
     * than 30 days are removed.
     */
    public static void sweep(Path trashRoot, Path exceptRun, Predicate<Path> systemTrash) {
        if (!Files.isDirectory(trashRoot)) return;
        try (DirectoryStream<Path> runs = Files.newDirectoryStream(trashRoot)) {
            for (Path run : runs) {
                if (run.equals(exceptRun) || !Files.isDirectory(run)) continue;
                if (systemTrash != null) empty(run, systemTrash);
                if (Files.exists(run) && old(run)) deleteTree(run);
            }
        } catch (IOException | RuntimeException e) {
            // best effort: what is left is tried again next start
        }
    }

    private static boolean old(Path run) {
        try {
            return Files.getLastModifiedTime(run).toInstant().isBefore(java.time.Instant.now().minus(KEEP_WITHOUT_SYSTEM_TRASH));
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Each held item goes back where it came from (when that place is free) and from there to the system trash; if its
     * place is taken, it goes to the system trash from the holding folder. With no system trash (null) the run stays.
     */
    static void empty(Path run, Predicate<Path> systemTrash) {
        if (systemTrash == null || !Files.isDirectory(run)) return;
        try (DirectoryStream<Path> slotDirs = Files.newDirectoryStream(run)) {
            for (Path slot : slotDirs) {
                Path item = slot.resolve(ITEM);
                if (!Files.exists(item, LinkOption.NOFOLLOW_LINKS)) {
                    deleteTree(slot);
                    continue;
                }
                Path origin = null;
                try {
                    origin = Path.of(Files.readString(slot.resolve(ORIGIN)).strip());
                } catch (IOException | RuntimeException e) {
                    // no note: trashed from the holding folder
                }
                if (origin != null && !Files.exists(origin, LinkOption.NOFOLLOW_LINKS)
                        && origin.getParent() != null && Files.isDirectory(origin.getParent())) {
                    try {
                        relocate(item, origin);
                        if (systemTrash.test(origin)) {
                            deleteTree(slot);
                            continue;
                        }
                        relocate(origin, item); // the system refused it: keep holding it
                    } catch (RuntimeException e) {
                        // put back failed: trash it from here instead
                    }
                }
                if (Files.exists(item, LinkOption.NOFOLLOW_LINKS) && systemTrash.test(item)) deleteTree(slot);
            }
        } catch (IOException | RuntimeException e) {
            return;
        }
        try (Stream<Path> left = Files.list(run)) {
            if (left.findAny().isEmpty()) Files.delete(run);
        } catch (IOException e) {
            // left for the next sweep
        }
    }

    /** The system trash through {@link java.awt.Desktop}, or null when this platform has none. */
    public static Predicate<Path> systemTrash() {
        try {
            if (!java.awt.Desktop.isDesktopSupported()) return null;
            java.awt.Desktop d = java.awt.Desktop.getDesktop();
            if (!d.isSupported(java.awt.Desktop.Action.MOVE_TO_TRASH)) return null;
            return p -> {
                try {
                    return d.moveToTrash(p.toFile());
                } catch (RuntimeException e) {
                    return false;
                }
            };
        } catch (RuntimeException | Error e) {
            return null;
        }
    }
}
