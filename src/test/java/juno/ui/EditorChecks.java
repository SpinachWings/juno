package juno.ui;

import juno.app.AppContext;
import juno.app.MainWindow;
import juno.provider.claude.ClaudeCodeProvider;
import juno.store.JunoHome;
import juno.store.TokenStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javafx.application.Platform;
import javafx.geometry.Point2D;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeView;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.robot.Robot;
import javafx.stage.Stage;
import javafx.stage.Window;
import org.fxmisc.richtext.StyleClassedTextArea;

/**
 * Not a unit test: the file editor in Folders, driven with real key presses and mouse clicks (JavaFX's Robot), against
 * a scratch Juno home and folder. Checks cut, copy and paste by keys and by the right-click menu, and that undo and redo
 * follow edits only, not caret moves or the Markdown styling. Uses the system clipboard while it runs.
 * Usage: {@code java -cp ... juno.ui.EditorChecks <scratch dir>}.
 */
public final class EditorChecks {
    private static Stage stage;
    private static MainWindow window;
    private static Robot robot;
    private static int failures;

    public static void main(String[] args) throws Exception {
        Path scratch = Path.of(args[0]);
        Path notes = Files.createDirectories(scratch.resolve("notes"));
        Path md = notes.resolve("ideas.md");
        Files.writeString(md, "# Ideas\n\nalpha beta gamma\n\n- **bold** item\n");
        TokenStore memory = new TokenStore() {
            public boolean vaultAvailable() { return true; }
            public String vaultProblem() { return ""; }
            public String save(String id, String t) { return TokenStore.keyringReference(id); }
            public void delete(String id) {}
            public Optional<String> resolve(String r) { return Optional.empty(); }
        };
        AppContext ctx = new AppContext(new JunoHome(scratch.resolve("home")), memory,
                new ClaudeCodeProvider(scratch.resolve("claude")));
        ctx.settings.folders.add(notes.toString());
        ctx.save();
        ctx.runtime.start();

        Platform.startup(() -> {});
        run(() -> {
            stage = new Stage();
            window = new MainWindow(ctx, stage);
            Scene s = new Scene(window.root(), 1200, 800);
            Theme.apply(s);
            stage.setScene(s);
            stage.show();
            stage.toFront();
            stage.requestFocus();
            robot = new Robot();
            for (Node n : s.getRoot().lookupAll(".toggle-button"))
                if (n instanceof ToggleButton b && b.getText().equals("Folders")) b.setSelected(true);
        });
        Thread.sleep(800);
        run(() -> {
            @SuppressWarnings("unchecked") TreeView<Object> tv = (TreeView<Object>) window.root().lookup(".folders-tree");
            TreeItem<Object> root = tv.getRoot().getChildren().get(0);
            root.setExpanded(true);
            for (TreeItem<Object> c : root.getChildren())
                if (String.valueOf(c.getValue()).contains("ideas.md")) tv.getSelectionModel().select(c);
            tv.fireEvent(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.ENTER, false, false, false, false));
        });
        Thread.sleep(800);
        StyleClassedTextArea ed = get(EditorChecks::editor);
        if (ed == null) {
            System.out.println("no editor opened");
            System.exit(1);
        }
        clickAt(ed, 0, MouseButton.PRIMARY); // real focus in the editor
        Thread.sleep(300);
        // The file as it opened is not an undo step, and neither are clicks or caret moves.
        String opened = get(ed::getText);
        clickAt(ed, 5, MouseButton.PRIMARY);
        keys(KeyCode.DOWN);
        keys(KeyCode.CONTROL, KeyCode.Z);
        keys(KeyCode.CONTROL, KeyCode.Z);
        check("undo right after opening changes nothing", opened.equals(get(ed::getText)), get(ed::getText));
        if (!opened.equals(get(ed::getText))) run(() -> ed.replaceText(opened)); // carry on with the rest

        // --- Keys: select "beta", Ctrl+C, move to the end, Ctrl+V.
        int beta = get(() -> ed.getText().indexOf("beta"));
        run(() -> ed.selectRange(beta, beta + 4));
        setClipboard("before");
        keys(KeyCode.CONTROL, KeyCode.C);
        check("Ctrl+C copies the selection", "beta".equals(get(EditorChecks::clipboard)), get(EditorChecks::clipboard));
        run(() -> ed.moveTo(ed.getLength()));
        keys(KeyCode.CONTROL, KeyCode.V);
        check("Ctrl+V pastes at the caret", get(ed::getText).endsWith("item\nbeta"), tail(ed));

        // Ctrl+X cuts.
        int alpha = get(() -> ed.getText().indexOf("alpha"));
        run(() -> ed.selectRange(alpha, alpha + 6));
        keys(KeyCode.CONTROL, KeyCode.X);
        check("Ctrl+X cuts the selection", !get(ed::getText).contains("alpha ") && "alpha ".equals(get(EditorChecks::clipboard)),
                get(EditorChecks::clipboard));
        // Cut, paste and Delete are edits: undo takes each back.
        String beforeUndo = get(ed::getText);
        keys(KeyCode.CONTROL, KeyCode.Z);
        check("Ctrl+Z takes back the cut", get(ed::getText).contains("alpha beta"), tail(ed));
        keys(KeyCode.CONTROL, KeyCode.Z);
        check("Ctrl+Z takes back the paste", !get(ed::getText).endsWith("item\nbeta"), tail(ed));
        keys(KeyCode.CONTROL, KeyCode.Y);
        keys(KeyCode.CONTROL, KeyCode.Y);
        check("Ctrl+Y redoes both", get(ed::getText).equals(beforeUndo), tail(ed));
        run(() -> ed.moveTo(0));
        keys(KeyCode.DELETE);
        keys(KeyCode.CONTROL, KeyCode.Z);
        check("Ctrl+Z takes back Delete", get(ed::getText).equals(beforeUndo), tail(ed));

        // --- Right-click menu: on selected text it offers Cut and Copy; anywhere it offers Paste.
        int gamma = get(() -> ed.getText().indexOf("gamma"));
        run(() -> ed.selectRange(gamma, gamma + 5));
        clickAt(ed, gamma + 2, MouseButton.SECONDARY);
        Thread.sleep(400);
        ContextMenu menu = get(EditorChecks::openMenu);
        check("right-click opens a menu", menu != null, "");
        if (menu != null) {
            check("selection kept by the right-click", "gamma".equals(get(ed::getSelectedText)), get(ed::getSelectedText));
            check("Cut and Copy enabled on a selection", enabled(menu, "Cut") && enabled(menu, "Copy"), items(menu));
            fire(menu, "Copy");
            check("menu Copy copies", "gamma".equals(get(EditorChecks::clipboard)), get(EditorChecks::clipboard));
        }
        // Right-click with no selection: Cut and Copy off, Paste on and pastes where clicked.
        run(() -> ed.moveTo(0));
        Thread.sleep(200);
        int end = get(ed::getLength);
        clickAt(ed, end - 1, MouseButton.SECONDARY);
        Thread.sleep(400);
        menu = get(EditorChecks::openMenu);
        if (menu != null) {
            check("Cut and Copy off without a selection", !enabled(menu, "Cut") && !enabled(menu, "Copy"), items(menu));
            check("Paste on", enabled(menu, "Paste"), items(menu));
            int before = get(ed::getLength);
            fire(menu, "Paste");
            check("menu Paste pastes where clicked", get(ed::getLength) == before + 5
                    && get(ed::getText).contains("gamma"), tail(ed));
        } else check("right-click without a selection opens a menu", false, "");

        // --- Undo only follows edits.
        run(() -> {
            ed.replaceText("# Ideas\n\nalpha beta gamma\n\n- **bold** item\n");
            ed.getUndoManager().forgetHistory();
            ed.moveTo(ed.getText().indexOf("beta"));
        });
        Thread.sleep(200);
        type("X");
        String typed = get(ed::getText);
        // Move the caret around, hold Ctrl over a word (underline), then undo once.
        run(() -> ed.moveTo(0));
        keys(KeyCode.DOWN);
        keys(KeyCode.DOWN);
        keys(KeyCode.END);
        clickAt(ed, 3, MouseButton.PRIMARY);
        keys(KeyCode.CONTROL, KeyCode.Z);
        check("Ctrl+Z undoes the typing", get(ed::getText).equals("# Ideas\n\nalpha beta gamma\n\n- **bold** item\n"),
                get(ed::getText));
        keys(KeyCode.CONTROL, KeyCode.Z);
        check("a second Ctrl+Z has nothing left (no caret or style steps)",
                get(ed::getText).equals("# Ideas\n\nalpha beta gamma\n\n- **bold** item\n"), "");
        keys(KeyCode.CONTROL, KeyCode.Y);
        check("Ctrl+Y redoes the typing", get(ed::getText).equals(typed), get(ed::getText));
        keys(KeyCode.CONTROL, KeyCode.Y);
        check("redo has nothing more", get(ed::getText).equals(typed), "");

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        ctx.runtime.shutdown();
        Platform.exit();
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void check(String what, boolean ok, String detail) {
        if (!ok) failures++;
        System.out.println(what + ": " + ok + (ok || detail.isEmpty() ? "" : "  [" + detail.replace("\n", "\\n") + "]"));
    }

    private static StyleClassedTextArea editor() {
        StyleClassedTextArea found = null;
        for (Node n : window.root().lookupAll(".editor"))
            if (n instanceof StyleClassedTextArea a && a.getScene() != null && a.isVisible()) found = a;
        return found;
    }

    private static ContextMenu openMenu() {
        for (Window w : Window.getWindows()) if (w instanceof ContextMenu m && m.isShowing()) return m;
        return null;
    }

    private static boolean enabled(ContextMenu m, String text) {
        return m.getItems().stream().anyMatch(i -> text.equals(i.getText()) && !i.isDisable());
    }

    private static String items(ContextMenu m) {
        return m.getItems().stream().map(i -> i.getText() + (i.isDisable() ? "(off)" : "")).toList().toString();
    }

    private static void fire(ContextMenu m, String text) throws Exception {
        run(() -> {
            for (MenuItem i : m.getItems()) if (text.equals(i.getText())) i.fire();
            m.hide();
        });
        Thread.sleep(300);
    }

    private static String tail(StyleClassedTextArea ed) throws Exception {
        String t = get(ed::getText);
        return t.substring(Math.max(0, t.length() - 30));
    }

    private static void clickAt(StyleClassedTextArea ed, int at, MouseButton button) throws Exception {
        Point2D p = get(() -> ed.getCharacterBoundsOnScreen(at, at + 1)
                .map(b -> new Point2D(b.getCenterX(), b.getCenterY())).orElse(null));
        if (p == null) throw new IllegalStateException("no bounds for " + at);
        run(() -> {
            robot.mouseMove(p);
            robot.mouseClick(button);
        });
        Thread.sleep(250);
    }

    private static void keys(KeyCode... codes) throws Exception {
        run(() -> {
            for (KeyCode c : codes) robot.keyPress(c);
            for (int i = codes.length - 1; i >= 0; i--) robot.keyRelease(codes[i]);
        });
        Thread.sleep(250);
    }

    private static void type(String s) throws Exception {
        for (char c : s.toCharArray()) {
            KeyCode k = KeyCode.getKeyCode(String.valueOf(Character.toUpperCase(c)));
            if (Character.isUpperCase(c)) keys(KeyCode.SHIFT, k);
            else keys(k);
        }
    }

    private static void setClipboard(String s) throws Exception {
        run(() -> {
            ClipboardContent c = new ClipboardContent();
            c.putString(s);
            Clipboard.getSystemClipboard().setContent(c);
        });
    }

    private static String clipboard() {
        return Clipboard.getSystemClipboard().getString();
    }

    private static <T> T get(Supplier<T> s) throws Exception {
        Object[] v = new Object[1];
        run(() -> v[0] = s.get());
        @SuppressWarnings("unchecked") T t = (T) v[0];
        return t;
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
}
