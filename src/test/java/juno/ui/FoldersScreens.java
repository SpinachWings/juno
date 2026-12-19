package juno.ui;

import juno.app.AppContext;
import juno.app.MainWindow;
import juno.model.Agent;
import juno.provider.claude.ClaudeCodeProvider;
import juno.store.JunoHome;
import juno.store.TokenStore;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeView;
import javafx.scene.image.PixelReader;
import javafx.scene.image.WritableImage;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.stage.Stage;
import javax.imageio.ImageIO;
import org.fxmisc.richtext.StyleClassedTextArea;

/**
 * Not a unit test: drives the real window against a scratch Juno home and two scratch folders (no Claude Code
 * needed), writing a screenshot after each step and printing what it checked.
 * Usage: {@code java -cp ... juno.ui.FoldersScreens <scratch dir> <output dir>}.
 */
public final class FoldersScreens {
    private static Path out;
    private static AppContext ctx;
    private static MainWindow window;
    private static Stage stage;
    private static Path notes;
    private static Path repo;

    public static void main(String[] args) throws Exception {
        Path scratch = Path.of(args[0]);
        out = Path.of(args[1]);
        Files.createDirectories(out);
        notes = Files.createDirectories(scratch.resolve("my-notes"));
        repo = Files.createDirectories(scratch.resolve("repo"));
        Files.createDirectories(notes.resolve("projects"));
        Files.createDirectories(notes.resolve("daily"));
        Files.writeString(notes.resolve("ideas.md"), String.join("\n",
                "# Ideas", "", "A list of things to try, with **bold** and `code`:", "",
                "- first thing", "- second thing", "", "> A quote worth keeping.", "",
                "```java", "int x = 42; // a code block", "```", ""));
        Files.writeString(notes.resolve("todo.txt"), "plain text\nsecond line\n");
        Files.writeString(notes.resolve("short-lived.txt"), "deleted outside Juno while open\n");
        Files.writeString(notes.resolve("projects/api-plan.md"), "# API plan\n\nShip it.\n");
        Files.writeString(notes.resolve("daily/2026-11-02.md"), "# Monday\n");
        Files.createDirectories(repo.resolve("src"));
        Files.writeString(repo.resolve("src/Main.java"), "class Main {\n    public static void main(String[] a) {\n"
                + "        Helper.greet();\n    }\n}\n");
        Files.writeString(repo.resolve("src/Helper.java"), "class Helper {\n    static void greet() { }\n}\n");
        Files.writeString(repo.resolve("README.txt"), "a project folder inside the list\n");
        // A repository with a second worktree, and an uncommitted change for the margin.
        git(repo, "init", "-q", "-b", "main");
        git(repo, "-c", "user.name=t", "-c", "user.email=t@t", "add", ".");
        git(repo, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "one");
        git(repo, "worktree", "add", "-q", "-b", "feature", scratch.resolve("repo-feature").toString());
        Files.writeString(repo.resolve("src/Main.java"), "class Main {\n    // a new line\n    public static void main(String[] a) {\n"
                + "        Helper.greet(); // changed\n    }\n}\n");

        TokenStore memory = new TokenStore() {
            public boolean vaultAvailable() { return true; }
            public String vaultProblem() { return ""; }
            public String save(String id, String t) { return TokenStore.keyringReference(id); }
            public void delete(String id) {}
            public Optional<String> resolve(String r) { return Optional.empty(); }
        };
        JunoHome home = new JunoHome(scratch.resolve("home"));
        ctx = new AppContext(home, memory, new ClaudeCodeProvider(scratch.resolve("claude")));
        ctx.skills.refreshBundled(ctx.settings);
        ctx.save();
        ctx.runtime.start();

        Platform.startup(() -> {});
        run(() -> {
            stage = new Stage();
            window = new MainWindow(ctx, stage);
            Scene s = new Scene(window.root(), 1400, 900);
            Theme.apply(s);
            stage.setScene(s);
            stage.show();
        });
        Thread.sleep(1000);
        Thread.sleep(300);

        shot("01-board");
        System.out.println("agents toggle shown on the board: " + toggleShown("☰ Agents list"));
        toggle("Folders");
        Thread.sleep(400);
        System.out.println("agents toggle shown on folders: " + toggleShown("☰ Agents list"));
        shot("02-no-folders");

        run(() -> {
            ctx.settings.folders.add(notes.toString());
            ctx.settings.folders.add(repo.toString());
            ctx.save();
        });
        Thread.sleep(500);
        shot("03-two-folders");

        select(notes.resolve("ideas.md"));
        Thread.sleep(600);
        shot("04-open-file");

        // Typing is saved by itself.
        run(() -> editor().appendText("\n## Added while typing\n\nSaved without asking.\n"));
        Thread.sleep(1600);
        String disk = Files.readString(notes.resolve("ideas.md"));
        System.out.println("autosave: " + disk.contains("Saved without asking."));

        // Any text file opens: a source file of the second folder and a plain one of the first.
        select(repo.resolve("src/Main.java"));
        Thread.sleep(400);
        select(notes.resolve("todo.txt"));
        Thread.sleep(400);
        shot("05-three-tabs");
        String[] tip = new String[1];
        run(() -> {
            for (Node x : window.root().lookupAll(".tab-pane")) {
                if (x instanceof javafx.scene.control.TabPane p && showing(p) && p.getSelectionModel().getSelectedItem() != null
                        && p.getSelectionModel().getSelectedItem().getTooltip() != null) {
                    tip[0] = p.getSelectionModel().getSelectedItem().getTooltip().getText();
                }
            }
        });
        System.out.println("tab tooltip is the file's path: " + notes.resolve("todo.txt").toString().equals(tip[0]));

        // Ctrl+F in the open file (todo.txt): a find bar, "n of m", Enter goes to the next match.
        run(() -> editor().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.F, false, true, false, false)));
        javafx.scene.control.TextField[] fileFind = new javafx.scene.control.TextField[1];
        String[] count = new String[2];
        run(() -> {
            for (Node x : window.root().lookupAll(".find-bar")) {
                if (x.isVisible() && showing(x) && x instanceof javafx.scene.layout.HBox bar) {
                    fileFind[0] = (javafx.scene.control.TextField) bar.getChildren().get(0);
                }
            }
            fileFind[0].setText("e");
            count[0] = ((javafx.scene.control.Label) ((javafx.scene.layout.HBox) fileFind[0].getParent()).getChildren().get(4)).getText();
            fileFind[0].fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ENTER, false, false, false, false));
            count[1] = ((javafx.scene.control.Label) ((javafx.scene.layout.HBox) fileFind[0].getParent()).getChildren().get(4)).getText();
        });
        System.out.println("Ctrl+F in a file finds every match: " + "1 of 3".equals(count[0]) + " (" + count[0]
                + "); Enter goes to the next: " + "2 of 3".equals(count[1]) + "; selected: \"" + editorSelection() + "\"");
        shot("05b-find-in-file");
        run(() -> fileFind[0].fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ESCAPE, false, false, false, false)));

        // Ctrl+F in the tree: names searched only inside the listed folder of the selected row.
        run(() -> tree().getSelectionModel().select(find(tree().getRoot(), notes.resolve("todo.txt"))));
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.F, false, true, false, false)));
        run(() -> ((javafx.scene.control.TextField) window.root().lookup(".find-field")).setText("a"));
        Thread.sleep(1000);
        List<String> found = new ArrayList<>();
        run(() -> {
            for (Node x : window.root().lookupAll(".list-view")) {
                if (x.isVisible() && showing(x) && x.getParent() != null && x.getParent().lookup(".find-field") != null) {
                    for (Object o : ((javafx.scene.control.ListView<?>) x).getItems()) found.add(((juno.store.FolderTree.Entry) o).path());
                }
            }
        });
        System.out.println("Ctrl+F in the tree searches only that folder: " + (found.contains("projects/api-plan.md")
                && found.contains("daily") && found.stream().noneMatch(p -> p.contains("Main") || p.contains("README"))) + " " + found);
        shot("05c-find-in-tree");
        run(() -> {
            var field = (javafx.scene.control.TextField) window.root().lookup(".find-field");
            field.setText("api");
        });
        Thread.sleep(800);
        run(() -> ((javafx.scene.control.TextField) window.root().lookup(".find-field"))
                .fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ENTER, false, false, false, false)));
        Thread.sleep(500);
        System.out.println("Enter opened the file and closed the search: " + "api-plan.md".equals(selectedTabName())
                + "; tree back: " + tree().isVisible());
        System.out.println("open file marked in the tree: " + openRows());

        // A file deleted outside Juno (an agent, Explorer) closes its tab when it has no unsaved edits.
        select(notes.resolve("short-lived.txt"));
        Thread.sleep(400);
        int tabsBefore = openTabs();
        Files.delete(notes.resolve("short-lived.txt"));
        Thread.sleep(2600);
        System.out.println("tab of a file deleted outside Juno closed: " + (openTabs() == tabsBefore - 1));
        select(notes.resolve("todo.txt"));
        Thread.sleep(300);

        // Ctrl + and Ctrl - change the text size; Ctrl 0 resets it.
        double before = size();
        key(KeyCode.EQUALS);
        key(KeyCode.EQUALS);
        Thread.sleep(200);
        double bigger = size();
        key(KeyCode.MINUS);
        Thread.sleep(200);
        System.out.println("zoom: " + before + " -> " + bigger + " -> " + size());
        shot("06-bigger-text");
        key(KeyCode.DIGIT0);
        Thread.sleep(200);
        System.out.println("zoom reset: " + size());

        // Reordering the list: the selected folder moves down one.
        run(() -> tree().getSelectionModel().select(rootItem(0)));
        click("↓");
        Thread.sleep(500);
        System.out.println("order after down: " + ctx.settings.folders.stream().map(x -> Path.of(x).getFileName().toString()).toList());
        shot("07-reordered");

        // Collapse the first folder in the list.
        run(() -> rootItem(0).setExpanded(false));
        Thread.sleep(300);
        shot("08-collapsed");

        // Agent beside the files: the board's own Juno pane.
        run(() -> {
            @SuppressWarnings("unchecked")
            ComboBox<Agent> c = (ComboBox<Agent>) window.root().lookup(".combo-box");
            c.getSelectionModel().select(ctx.runtime.juno());
        });
        Thread.sleep(800);
        boolean[] inView = new boolean[1];
        run(() -> inView[0] = isInside(window.board().paneOf(ctx.runtime.juno()).root(), window.root().getCenter()));
        System.out.println("juno pane is inside the folders view: " + inView[0]);
        shot("09-agent-beside");

        // Back to the board: the pane returns to its cell, and the files are saved.
        toggle("Board");
        Thread.sleep(600);
        boolean[] back = new boolean[1];
        run(() -> back[0] = isInside(window.board().paneOf(ctx.runtime.juno()).root(), window.board().root()));
        System.out.println("juno pane is back on the board: " + back[0]);
        shot("10-board-again");

        // Back to the folders: tabs, collapsed state and the agent beside come back.
        toggle("Folders");
        Thread.sleep(700);
        boolean[] collapsed = new boolean[1];
        run(() -> collapsed[0] = !rootItem(0).isExpanded());
        System.out.println("first folder still collapsed: " + collapsed[0]);
        shot("11-folders-again");

        // A clean file changed on disk follows the disk.
        Files.writeString(notes.resolve("todo.txt"), "changed elsewhere\n");
        Files.setLastModifiedTime(notes.resolve("todo.txt"), FileTime.fromMillis(System.currentTimeMillis() + 5000));
        click("⟳");
        Thread.sleep(400);
        select(notes.resolve("todo.txt"));
        Thread.sleep(300);
        shot("12-reloaded-from-disk");
        System.out.println("reloaded: " + editor().getText().contains("changed elsewhere"));

        // A file being edited, changed on disk: asks.
        run(() -> editor().appendText("my edit\n"));
        Files.writeString(notes.resolve("todo.txt"), "changed elsewhere again\n");
        Files.setLastModifiedTime(notes.resolve("todo.txt"), FileTime.fromMillis(System.currentTimeMillis() + 9000));
        Thread.sleep(1500);
        shot("13-conflict");

        // The git margin: one added and one changed line in Main.java.
        select(repo.resolve("src/Main.java"));
        Thread.sleep(1500);
        shot("14-git-margin");

        // The repository has two worktrees: its folder offers to switch.
        Thread.sleep(500);
        int[] buttons = new int[1];
        run(() -> buttons[0] = window.root().lookupAll(".worktree-button").size());
        System.out.println("worktree buttons: " + buttons[0]);
        shot("15-worktrees");

        // Ctrl+click on Helper opens Helper.java at its declaration.
        run(() -> {
            StyleClassedTextArea ed = editor();
            int at = ed.getText().indexOf("Helper") + 2;
            var b = ed.getCharacterBoundsOnScreen(at, at + 1).orElseThrow();
            var scene = ed.localToScene(ed.screenToLocal(b.getCenterX(), b.getCenterY())); // events carry scene coordinates
            ed.fireEvent(new javafx.scene.input.MouseEvent(javafx.scene.input.MouseEvent.MOUSE_CLICKED, scene.getX(),
                    scene.getY(), b.getCenterX(), b.getCenterY(), javafx.scene.input.MouseButton.PRIMARY, 1, false, true,
                    false, false, true, false, false, true, false, true, null));
        });
        Thread.sleep(2000);
        boolean[] helper = new boolean[1];
        run(() -> helper[0] = editor() != null && editor().getText().startsWith("class Helper"));
        System.out.println("ctrl+click opened Helper.java: " + helper[0]);
        shot("16-ctrl-click");

        // Copy a note and paste it into another folder.
        run(() -> tree().getSelectionModel().select(find(tree().getRoot(), notes.resolve("ideas.md"))));
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.C, false, true, false, false)));
        run(() -> tree().getSelectionModel().select(find(tree().getRoot(), notes.resolve("projects"))));
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.V, false, true, false, false)));
        Thread.sleep(500);
        System.out.println("pasted: " + Files.exists(notes.resolve("projects/ideas.md")));
        shot("17-pasted");

        // Cut a note (it fades) and paste it into the other listed folder: it moves.
        run(() -> tree().getSelectionModel().select(find(tree().getRoot(), notes.resolve("projects/ideas.md"))));
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.X, false, true, false, false)));
        Thread.sleep(300);
        boolean[] faded = new boolean[1];
        run(() -> faded[0] = !tree().lookupAll(".folders-cut").isEmpty());
        System.out.println("cut item faded: " + faded[0]);
        shot("18-cut");
        run(() -> tree().getSelectionModel().select(find(tree().getRoot(), repo.resolve("src"))));
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.V, false, true, false, false)));
        Thread.sleep(500);
        System.out.println("cut moved across folders: " + (Files.exists(repo.resolve("src/ideas.md"))
                && !Files.exists(notes.resolve("projects/ideas.md"))));
        // And within one folder.
        run(() -> tree().getSelectionModel().select(find(tree().getRoot(), repo.resolve("src/ideas.md"))));
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.X, false, true, false, false)));
        run(() -> tree().getSelectionModel().select(find(tree().getRoot(), repo)));
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.V, false, true, false, false)));
        Thread.sleep(500);
        System.out.println("cut moved within a folder: " + (Files.exists(repo.resolve("ideas.md"))
                && !Files.exists(repo.resolve("src/ideas.md"))));
        shot("19-cut-pasted");

        // Ctrl+Z undoes the last cut and paste, Ctrl+Y redoes it, Ctrl+Z again.
        run(() -> tree().requestFocus());
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.Z, false, true, false, false)));
        Thread.sleep(500);
        System.out.println("undo put it back: " + (Files.exists(repo.resolve("src/ideas.md"))
                && !Files.exists(repo.resolve("ideas.md"))));
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.Y, false, true, false, false)));
        Thread.sleep(500);
        System.out.println("redo moved it again: " + Files.exists(repo.resolve("ideas.md")));
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.Z, false, true, false, false)));
        Thread.sleep(500);
        shot("20-undone");
        System.out.println("conflict left the disk alone: " + Files.readString(notes.resolve("todo.txt")).contains("again"));

        // The folder holding both is listed too, so my-notes shows twice: as its own listed folder and inside it.
        Path outer = notes.getParent();
        run(() -> {
            ctx.settings.folders.add(outer.toString());
            ctx.save();
        });
        Thread.sleep(500);
        int notesRow = -1;
        for (int i = 0; i < tree().getRoot().getChildren().size(); i++) if (absolute(rootItem(i)).equals(notes)) notesRow = i;
        TreeItem<Object> notesTop = rootItem(notesRow);
        run(() -> tree().getSelectionModel().select(notesTop));
        run(() -> ((javafx.scene.control.Button) window.root().lookupAll(".button").stream()
                .filter(n -> n instanceof javafx.scene.control.Button b && "⟳".equals(b.getText())).findFirst().orElseThrow()).fire());
        Thread.sleep(400);
        boolean[] stayed = new boolean[1];
        run(() -> {
            TreeItem<Object> sel = tree().getSelectionModel().getSelectedItem();
            stayed[0] = sel != null && sel.getParent() == tree().getRoot() && absolute(sel).equals(notes);
        });
        System.out.println("refresh kept the listed folder selected: " + stayed[0]);
        // A file opened under the listed my-notes follows a move made inside the outer folder.
        TreeItem<Object> outerTop = rootItem(tree().getRoot().getChildren().size() - 1);
        select(notes.resolve("todo.txt"));
        Thread.sleep(300);
        run(() -> {
            outerTop.setExpanded(true);
            TreeItem<Object> inOuter = find(outerTop, notes.resolve("todo.txt"));
            for (var q = inOuter.getParent(); q != null; q = q.getParent()) q.setExpanded(true);
            tree().getSelectionModel().select(inOuter);
        });
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.X, false, true, false, false)));
        run(() -> tree().getSelectionModel().select(find(outerTop, notes.resolve("daily"))));
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.V, false, true, false, false)));
        Thread.sleep(500);
        boolean[] followed = new boolean[1];
        run(() -> followed[0] = ((javafx.scene.control.TabPane) window.root().lookup(".tab-pane")).getTabs().stream()
                .anyMatch(t -> t.getText() != null && t.getText().startsWith("todo.txt"))
                && Files.exists(notes.resolve("daily/todo.txt")));
        System.out.println("moved inside the outer folder, tab still open: " + followed[0]);
        boolean[] kept = new boolean[1];
        run(() -> {
            TreeItem<Object> sel = tree().getSelectionModel().getSelectedItem();
            // The tree's rows are rebuilt on refresh: compare with the outer folder's row as it is now.
            TreeItem<Object> top = rootItem(tree().getRoot().getChildren().size() - 1);
            kept[0] = sel != null && absolute(sel).equals(notes.resolve("daily/todo.txt")) && isUnder(sel, top);
        });
        System.out.println("selection stayed in the outer folder: " + kept[0]);
        shot("21-nested-folders");

        // A big paste runs in the background: the window keeps answering and the tree says what it is doing.
        Path big = notes.resolve("big.bin");
        try (var raf = new java.io.RandomAccessFile(big.toFile(), "rw")) {
            raf.setLength(2000L * 1024 * 1024);
        }
        run(() -> ((javafx.scene.control.Button) window.root().lookupAll(".button").stream()
                .filter(n -> n instanceof javafx.scene.control.Button b && "⟳".equals(b.getText())).findFirst().orElseThrow()).fire());
        Thread.sleep(400);
        run(() -> {
            TreeItem<Object> top = null;
            for (TreeItem<Object> c : tree().getRoot().getChildren()) if (absolute(c).equals(notes)) top = c;
            TreeItem<Object> row = find(top, big);
            if (row == null) {
                top.setExpanded(true);
                row = find(top, big);
            }
            tree().getSelectionModel().select(row);
        });
        Thread.sleep(300);
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.C, false, true, false, false)));
        run(() -> tree().getSelectionModel().select(find(tree().getRoot(), repo.resolve("src"))));
        long t0 = System.nanoTime();
        run(() -> tree().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.V, false, true, false, false)));
        long pasteCall = (System.nanoTime() - t0) / 1_000_000;
        String[] saying = {""};
        long slowest = 0;
        for (int i = 0; i < 150 && saying[0].isEmpty() && !Files.exists(repo.resolve("src/big.bin.done")); i++) {
            long t1 = System.nanoTime();
            run(() -> saying[0] = window.root().lookupAll(".label").stream()
                    .filter(n -> n instanceof javafx.scene.control.Label l && l.getText() != null
                            && l.getText().startsWith("Pasting"))
                    .map(n -> ((javafx.scene.control.Label) n).getText()).findFirst().orElse(""));
            slowest = Math.max(slowest, (System.nanoTime() - t1) / 1_000_000);
            Thread.sleep(20);
        }
        System.out.println("big paste returned at once (" + pasteCall + " ms), window answered within " + slowest
                + " ms while copying, tree said: \"" + saying[0] + "\"");
        for (int i = 0; i < 300 && !(Files.exists(repo.resolve("src/big.bin")) && Files.size(repo.resolve("src/big.bin"))
                == Files.size(big)); i++) Thread.sleep(100);
        Thread.sleep(500);
        System.out.println("big paste finished: " + (Files.size(repo.resolve("src/big.bin")) == Files.size(big)));
        Files.deleteIfExists(repo.resolve("src/big.bin"));
        Files.deleteIfExists(big);

        ctx.runtime.shutdown();
        Platform.exit();
        System.exit(0);
    }

    private static boolean isInside(Node n, Node ancestor) {
        for (Node x = n; x != null; x = x.getParent()) if (x == ancestor) return true;
        return false;
    }

    private static StyleClassedTextArea editor() {
        StyleClassedTextArea found = null;
        for (Node n : window.root().lookupAll(".editor")) {
            if (n instanceof StyleClassedTextArea a && showing(a)) found = a;
        }
        return found;
    }

    private static double size() throws Exception {
        double[] v = new double[1];
        run(() -> v[0] = fontPoints(editor()));
        return v[0];
    }

    /** The editor's text size in points, read from its inline style (-fx-font-size: Npt). */
    private static double fontPoints(Node editor) {
        String style = editor.getStyle();
        if (style == null || !style.contains("-fx-font-size:")) return 13;
        String n = style.substring(style.indexOf(':') + 1, style.indexOf("pt")).trim();
        return Double.parseDouble(n);
    }

    private static String editorSelection() throws Exception {
        String[] s = new String[1];
        run(() -> s[0] = editor().getSelectedText());
        return s[0];
    }

    private static String selectedTabName() throws Exception {
        String[] s = {""};
        run(() -> {
            for (Node x : window.root().lookupAll(".tab-pane")) {
                if (x instanceof javafx.scene.control.TabPane p && showing(p) && p.getSelectionModel().getSelectedItem() != null) {
                    s[0] = p.getSelectionModel().getSelectedItem().getText().replace("●", "").strip();
                }
            }
        });
        return s[0];
    }

    private static boolean showing(Node n) {
        for (Node x = n; x != null; x = x.getParent()) if (!x.isVisible()) return false;
        return n.getScene() != null;
    }

    @SuppressWarnings("unchecked")
    private static boolean isUnder(TreeItem<Object> it, TreeItem<Object> ancestor) {
        for (var q = it; q != null; q = q.getParent()) if (q == ancestor) return true;
        return false;
    }

    private static TreeView<Object> tree() {
        return (TreeView<Object>) window.root().lookup(".folders-tree");
    }

    private static TreeItem<Object> rootItem(int i) {
        return tree().getRoot().getChildren().get(i);
    }

    /** The absolute path of a row; rows are private records, so it is read by reflection. */
    private static Path absolute(TreeItem<Object> row) {
        try {
            Object v = row.getValue();
            var m = v.getClass().getDeclaredMethod("absolute");
            m.setAccessible(true);
            return (Path) m.invoke(v);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Selects the row of an absolute path (in any listed folder) and opens it, like Enter. */
    private static void select(Path path) throws Exception {
        run(() -> {
            TreeView<Object> tv = tree();
            TreeItem<Object> it = find(tv.getRoot(), path);
            if (it == null) {
                System.out.println("no row for " + path);
                return;
            }
            for (var q = it.getParent(); q != null; q = q.getParent()) q.setExpanded(true);
            tv.getSelectionModel().select(it);
            tv.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ENTER, false, false, false, false));
        });
    }

    private static TreeItem<Object> find(TreeItem<Object> it, Path path) {
        for (TreeItem<Object> c : it.getChildren()) {
            Path here = c.getValue() == null ? null : absolute(c);
            if (here == null) continue;
            if (here.equals(path)) return c;
            if (path.startsWith(here) && !c.isLeaf()) {
                TreeItem<Object> r = find(c, path);
                if (r != null) return r;
            }
        }
        return null;
    }

    /** A Ctrl + key press in the editor, as the view's filter sees it. */
    private static void key(KeyCode code) throws Exception {
        run(() -> editor().fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, false, true, false, false)));
    }

    /** The names on tree rows marked as the open file. */
    private static java.util.List<String> openRows() throws Exception {
        java.util.List<String> out = new java.util.ArrayList<>();
        run(() -> {
            for (Node n : tree().lookupAll(".folders-open")) {
                if (n instanceof javafx.scene.control.TreeCell<?> c && c.getText() != null) out.add(c.getText());
            }
        });
        return out;
    }

    private static int openTabs() throws Exception {
        int[] n = new int[1];
        run(() -> {
            for (Node x : window.root().lookupAll(".tab-pane")) {
                if (x instanceof javafx.scene.control.TabPane p && showing(p)) n[0] = Math.max(n[0], p.getTabs().size());
            }
        });
        return n[0];
    }

    private static boolean toggleShown(String text) throws Exception {
        boolean[] shown = new boolean[1];
        run(() -> {
            for (Node n : stage.getScene().getRoot().lookupAll(".toggle-button"))
                if (n instanceof ToggleButton b && b.getText().equals(text)) shown[0] = b.isVisible() && b.isManaged();
        });
        return shown[0];
    }

    private static void click(String text) throws Exception {
        run(() -> {
            Button found = null;
            for (Node n : stage.getScene().getRoot().lookupAll(".button")) {
                if (n instanceof Button b && b.getText().equals(text) && !b.isDisabled() && showing(b)) found = b;
            }
            if (found != null) found.fire();
            else System.out.println("no button " + text);
        });
    }

    private static void toggle(String text) throws Exception {
        run(() -> {
            for (Node n : stage.getScene().getRoot().lookupAll(".toggle-button"))
                if (n instanceof ToggleButton b && b.getText().equals(text)) b.setSelected(true);
        });
    }

    private static void git(Path where, String... args) throws Exception {
        java.util.List<String> cmd = new java.util.ArrayList<>(java.util.List.of("git", "-C", where.toString()));
        cmd.addAll(java.util.List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        if (p.waitFor() != 0) throw new IllegalStateException("git " + String.join(" ", args) + " failed");
    }

    private static void run(Runnable r) throws Exception {
        CountDownLatch l = new CountDownLatch(1);
        Platform.runLater(() -> {
            try {
                r.run();
            } catch (RuntimeException e) {
                e.printStackTrace();
            } finally {
                l.countDown();
            }
        });
        l.await(30, TimeUnit.SECONDS);
    }

    private static void shot(String name) throws Exception {
        WritableImage[] img = new WritableImage[1];
        run(() -> img[0] = stage.getScene().snapshot(null));
        PixelReader pr = img[0].getPixelReader();
        int width = (int) img[0].getWidth(), height = (int) img[0].getHeight();
        BufferedImage bi = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) bi.setRGB(x, y, pr.getArgb(x, y));
        ImageIO.write(bi, "png", out.resolve(name + ".png").toFile());
        System.out.println("wrote " + name);
    }
}
