package juno;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import juno.store.FolderHistory;
import juno.store.FolderTree;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FolderHistoryTest {
    @TempDir Path dir;
    Path notes;
    Path trash;
    FolderHistory h;

    @BeforeEach
    void setUp() throws Exception {
        notes = Files.createDirectories(dir.resolve("notes"));
        Files.createDirectories(notes.resolve("projects"));
        Files.writeString(notes.resolve("ideas.md"), "ideas");
        Files.writeString(notes.resolve("projects/plan.md"), "plan");
        trash = dir.resolve("home/trash");
        h = new FolderHistory(trash);
    }

    @Test
    void deleteIsHeldAndUndoPutsItBack() throws Exception {
        h.delete("delete projects", notes.resolve("projects"));
        assertFalse(Files.exists(notes.resolve("projects")));
        assertTrue(Files.isDirectory(h.runDir()), "held under ~/.juno/trash/<run>");
        assertEquals("delete projects", h.undoLabel());

        List<FolderHistory.Change> c = h.undo();
        assertEquals("plan", Files.readString(notes.resolve("projects/plan.md")));
        assertEquals(notes.resolve("projects"), c.get(0).to());
        assertTrue(h.canRedo());

        h.redo();
        assertFalse(Files.exists(notes.resolve("projects")));
        h.undo();
        assertTrue(Files.exists(notes.resolve("projects/plan.md")));
    }

    @Test
    void movesAndRenamesUndoAndANewStepDropsRedo() throws Exception {
        FolderTree t = new FolderTree(notes);
        String to = t.rename("ideas.md", "thoughts");
        h.moved("rename ideas.md", notes.resolve("ideas.md"), notes.resolve(to));
        h.move("move plan.md", notes.resolve("projects/plan.md"), notes.resolve("plan.md"));

        h.undo();
        assertTrue(Files.exists(notes.resolve("projects/plan.md")));
        h.undo();
        assertTrue(Files.exists(notes.resolve("ideas.md")));
        assertFalse(Files.exists(notes.resolve("thoughts.md")));
        h.redo();
        assertTrue(Files.exists(notes.resolve("thoughts.md")));

        h.created("new file a.txt", Files.writeString(notes.resolve("a.txt"), ""));
        assertFalse(h.canRedo(), "a new step drops what could be redone");
        h.undo();
        assertFalse(Files.exists(notes.resolve("a.txt")), "undoing a new file sets it aside");
        h.redo();
        assertTrue(Files.exists(notes.resolve("a.txt")));
    }

    @Test
    void undoRefusesWhenSomethingChangedOnDisk() throws Exception {
        h.move("move ideas.md", notes.resolve("ideas.md"), notes.resolve("projects/ideas.md"));
        Files.writeString(notes.resolve("ideas.md"), "a new one, made outside Juno");
        assertThrows(FolderTree.FolderException.class, h::undo);
        assertTrue(h.canUndo(), "a refused undo stays to try again");
        assertEquals("a new one, made outside Juno", Files.readString(notes.resolve("ideas.md")));
    }

    @Test
    void groupsUndoTogetherAndListChangesGoThroughTheCallback() throws Exception {
        Files.writeString(notes.resolve("x.txt"), "x");
        Files.writeString(notes.resolve("y.txt"), "y");
        h.group("paste 2 items", List.of(h.createdStep("paste x.txt", notes.resolve("x.txt")),
                h.createdStep("paste y.txt", notes.resolve("y.txt"))));
        h.undo();
        assertFalse(Files.exists(notes.resolve("x.txt")));
        assertFalse(Files.exists(notes.resolve("y.txt")));

        List<String> list = new ArrayList<>(List.of("a", "b"));
        h.listChanged("move b up", List.of("a", "b"), List.of("b", "a"), l -> { list.clear(); list.addAll(l); });
        h.undo();
        assertEquals(List.of("a", "b"), list);
        h.redo();
        assertEquals(List.of("b", "a"), list);
    }

    @Test
    void closingSendsHeldItemsToTheSystemTrashFromWhereTheyWere() throws Exception {
        h.delete("delete ideas.md", notes.resolve("ideas.md"));
        List<Path> trashed = new ArrayList<>();
        Predicate<Path> system = p -> {
            trashed.add(p);
            try {
                Files.delete(p);
            } catch (Exception e) {
                return false;
            }
            return true;
        };
        h.close(system);
        assertEquals(List.of(notes.resolve("ideas.md").toAbsolutePath().normalize()), trashed,
                "trashed from its own place, so the system's Restore puts it back there");
        assertFalse(Files.exists(h.runDir()));
        assertFalse(h.canUndo());
    }

    @Test
    void withoutASystemTrashItIsKeptThenRemovedAfter30Days() throws Exception {
        h.delete("delete ideas.md", notes.resolve("ideas.md"));
        h.close(null);
        assertTrue(Files.isDirectory(h.runDir()), "no system trash: kept in ~/.juno/trash");

        FolderHistory.sweep(trash, null, null);
        assertTrue(Files.isDirectory(h.runDir()), "younger than 30 days");
        Files.setLastModifiedTime(h.runDir(), FileTime.from(Instant.now().minus(31, ChronoUnit.DAYS)));
        FolderHistory.sweep(trash, null, null);
        assertFalse(Files.exists(h.runDir()));
    }

    @Test
    void aRunLeftByACrashIsTrashedOnTheNextStart() throws Exception {
        h.delete("delete ideas.md", notes.resolve("ideas.md"));
        Files.writeString(notes.resolve("ideas.md"), "a new file in its place");
        List<Path> trashed = new ArrayList<>();
        FolderHistory next = new FolderHistory(trash);
        FolderHistory.sweep(trash, next.runDir(), p -> trashed.add(p) && deleted(p));
        assertEquals(1, trashed.size());
        assertTrue(trashed.get(0).startsWith(h.runDir()), "its place is taken: trashed from the holding folder");
        assertEquals("a new file in its place", Files.readString(notes.resolve("ideas.md")));
        assertFalse(Files.exists(h.runDir()));
    }

    private static boolean deleted(Path p) {
        try {
            Files.delete(p);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
