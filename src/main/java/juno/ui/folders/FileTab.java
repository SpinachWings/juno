package juno.ui.folders;

import juno.git.Git;
import juno.store.FolderTree;
import juno.store.SymbolSearch;
import juno.ui.Ui;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javafx.animation.PauseTransition;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Button;
import javafx.scene.control.IndexRange;
import javafx.scene.control.Label;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.Tab;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.util.Duration;
import org.fxmisc.flowless.VirtualizedScrollPane;
import org.fxmisc.richtext.StyleClassedTextArea;
import org.fxmisc.richtext.model.StyleSpansBuilder;
import org.fxmisc.richtext.util.UndoUtils;

/**
 * One open file (design §9): a text editor with a scrollbar, Markdown formatting, a margin that marks the lines changed
 * since the last commit, and Ctrl+click to jump to a declaration. Edits are saved a moment after typing stops, and when
 * the tab is closed or the Folders view is left. A file changed on disk meanwhile is never overwritten unasked.
 */
final class FileTab extends Tab {
    /** Markdown, line by line and inline: headings, fences, quotes, lists, rules; code, bold, italics, links. */
    private static final Pattern MARKDOWN = Pattern.compile(
            "(?<h1>^# .*$)|(?<h2>^## .*$)|(?<h3>^#{3,6} .*$)|(?<fence>^(```|~~~).*$)|(?<quote>^> .*$)"
                    + "|(?<rule>^(-{3,}|\\*{3,}|_{3,})\\s*$)|(?<list>^\\s*([-*+]|\\d+\\.) (\\[[ xX]] )?)"
                    + "|(?<code>`[^`\\n]+`)|(?<bold>\\*\\*[^*\\n]+\\*\\*|__[^_\\n]+__)"
                    + "|(?<italic>(?<![*\\w])\\*[^*\\n]+\\*(?![*\\w])|(?<![_\\w])_[^_\\n]+_(?![_\\w]))"
                    + "|(?<link>\\[[^]\\n]+]\\([^)\\n]+\\))",
            Pattern.MULTILINE);

    /** Opens a file at a line (Ctrl+click), searching under the root it belongs to. */
    interface Opener {
        void open(Path file, int line);
    }

    private final FolderTree notes;
    private final Opener opener;
    private final Runnable onTitle;
    private String path;
    private final StyleClassedTextArea editor = new PlainClipboardArea();
    private final VirtualizedScrollPane<StyleClassedTextArea> editorScroll = new VirtualizedScrollPane<>(editor);
    private final HBox banner = new HBox(10);
    private final Label bannerText = new Label();
    private final PauseTransition save = new PauseTransition(Duration.millis(700));
    private Git.LineChanges changes = Git.LineChanges.NONE;
    private int[] link;
    private long knownModified;
    private boolean dirty;
    private boolean conflict;
    private boolean loading;
    /** Ctrl+F (design §9): a find bar above the text. */
    private final HBox findBar = new HBox(6);
    private final javafx.scene.control.TextField findField = new javafx.scene.control.TextField();
    private final Label findCount = Ui.dim("");
    private final javafx.scene.control.ToggleButton matchCase = new javafx.scene.control.ToggleButton("Aa");

    FileTab(FolderTree notes, String path, Opener opener, Runnable onTitle) {
        this.notes = notes;
        this.path = path;
        this.opener = opener;
        this.onTitle = onTitle;

        editor.setWrapText(true);
        editor.getStyleClass().add("editor");
        editorScroll.getStyleClass().add("editor-scroll");
        editor.setParagraphGraphicFactory(this::margin);
        editor.getParagraphs().addListener((javafx.collections.ListChangeListener<Object>) ch -> {
            int d = digits(editor.getParagraphs().size());
            if (d != numberDigits) {
                numberDigits = d;
                editor.setParagraphGraphicFactory(null);
                editor.setParagraphGraphicFactory(this::margin);
            }
        });
        // Undo and redo follow the text only: the Markdown styling and the Ctrl-hover underline are style changes,
        // and RichTextFX's default undo would step through them (moving the caret back to each).
        editor.setUndoManager(UndoUtils.plainTextUndoManager(editor));
        editor.setContextMenu(contextMenu());
        editor.addEventFilter(MouseEvent.MOUSE_PRESSED, e -> {
            if (e.getButton() != MouseButton.SECONDARY) return;
            // Right-click on the selection keeps it (for Cut and Copy); elsewhere it puts the caret there (for Paste).
            int at = editor.hit(e.getX(), e.getY()).getInsertionIndex();
            IndexRange sel = editor.getSelection();
            if (sel.getLength() == 0 || at < sel.getStart() || at > sel.getEnd()) editor.moveTo(at);
            editor.requestFocus();
            e.consume();
        });
        editor.textProperty().addListener((o, a, b) -> {
            if (loading) return;
            dirty = true;
            retitle();
            save.playFromStart();
            highlight();
        });
        save.setOnFinished(e -> save());
        editor.addEventFilter(KeyEvent.KEY_PRESSED, e -> {
            if (e.isShortcutDown() && e.getCode() == KeyCode.S) {
                e.consume();
                save();
            } else if (e.isShortcutDown() && e.getCode() == KeyCode.F) {
                e.consume();
                openFind();
            } else if (e.getCode() == KeyCode.F3) {
                e.consume();
                findNext(!e.isShiftDown());
            } else if (e.getCode() == KeyCode.ESCAPE && findBar.isVisible()) {
                e.consume();
                closeFind();
            }
        });
        editor.addEventFilter(KeyEvent.KEY_RELEASED, e -> {
            if (e.getCode() == KeyCode.CONTROL || e.getCode() == KeyCode.META) clearLink();
        });
        editor.addEventHandler(MouseEvent.MOUSE_MOVED, this::hover);
        editor.addEventFilter(MouseEvent.MOUSE_CLICKED, e -> {
            if (!e.isShortcutDown() || e.getClickCount() != 1) return;
            int at = editor.hit(e.getX(), e.getY()).getInsertionIndex();
            String word = SymbolSearch.wordAt(editor.getText(), at);
            if (word.isEmpty()) return;
            e.consume();
            goToDeclaration(word);
        });

        bannerText.setWrapText(true);
        bannerText.getStyleClass().add("warn");
        HBox.setHgrow(bannerText, Priority.ALWAYS);
        bannerText.setMinWidth(120); // the text wraps; the buttons keep their whole labels
        Button useDisk = Ui.button("Discard my edits", this::reload);
        Ui.withTip(useDisk, "Throw away your unsaved edits and show the file as it is on disk.");
        Button keep = Ui.button("Save mine over it", this::keepMine);
        Ui.withTip(keep, "Write your edits to the file, replacing what is on disk (or creating it again).");
        for (Button b : List.of(useDisk, keep)) b.setMinWidth(Region.USE_PREF_SIZE);
        banner.setAlignment(Pos.CENTER_LEFT);
        banner.getChildren().addAll(bannerText, useDisk, keep);
        banner.getStyleClass().add("banner-warn");
        banner.setPadding(new Insets(6, 10, 6, 10));
        banner.setVisible(false);
        banner.setManaged(false);

        buildFind();
        VBox box = new VBox(banner, findBar, editorScroll);
        VBox.setVgrow(editorScroll, Priority.ALWAYS);
        setContent(box);
        setClosable(true);
        reload();
    }

    private void buildFind() {
        findField.setPromptText("Find in this file");
        findField.setPrefColumnCount(24);
        findField.textProperty().addListener((o, a, b) -> findFrom(editor.getSelection().getStart(), true));
        findField.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER || e.getCode() == KeyCode.F3) {
                e.consume();
                findNext(!e.isShiftDown());
            } else if (e.getCode() == KeyCode.ESCAPE) {
                e.consume();
                closeFind();
            }
        });
        Ui.withTip(matchCase, "Match case");
        matchCase.selectedProperty().addListener((o, a, b) -> findFrom(editor.getSelection().getStart(), true));
        Button previous = Ui.button("↑", () -> findNext(false));
        Ui.withTip(previous, "Previous match (Shift+Enter, Shift+F3)");
        Button next = Ui.button("↓", () -> findNext(true));
        Ui.withTip(next, "Next match (Enter, F3)");
        Button close = Ui.button("✕", this::closeFind);
        Ui.withTip(close, "Close (Esc)");
        findBar.getChildren().addAll(findField, matchCase, previous, next, findCount, Ui.grow(), close);
        findBar.setAlignment(Pos.CENTER_LEFT);
        findBar.setPadding(new Insets(4, 10, 4, 10));
        findBar.getStyleClass().add("find-bar");
        findBar.setVisible(false);
        findBar.managedProperty().bind(findBar.visibleProperty());
    }

    /** Ctrl+F: shows the find bar, with the selected text (one line of it) to find. */
    void openFind() {
        String sel = editor.getSelectedText();
        if (!sel.isEmpty() && !sel.contains("\n")) findField.setText(sel);
        findBar.setVisible(true);
        findField.requestFocus();
        findField.selectAll();
        findFrom(editor.getSelection().getStart(), true);
    }

    private void closeFind() {
        findBar.setVisible(false);
        findCount.setText("");
        editor.requestFocus();
    }

    /** Every start of the text in the find field, case ignored unless Aa is on. */
    List<Integer> matches() {
        String q = findField.getText();
        List<Integer> out = new ArrayList<>();
        if (q.isEmpty()) return out;
        String text = editor.getText();
        if (!matchCase.isSelected()) {
            text = text.toLowerCase(Locale.ROOT);
            q = q.toLowerCase(Locale.ROOT);
        }
        for (int i = text.indexOf(q); i >= 0; i = text.indexOf(q, i + Math.max(1, q.length()))) out.add(i);
        return out;
    }

    /** Selects the next match after the current one (or the previous one before it), wrapping round. */
    void findNext(boolean forward) {
        if (!findBar.isVisible()) {
            openFind();
            return;
        }
        IndexRange sel = editor.getSelection();
        findFrom(forward ? sel.getStart() + 1 : sel.getStart(), forward);
    }

    /** Selects the first match at or after {@code from} (forward), or the last one before it; shows "n of m". */
    private void findFrom(int from, boolean forward) {
        if (!findBar.isVisible()) return;
        List<Integer> all = matches();
        int len = findField.getText().length();
        if (all.isEmpty()) {
            findCount.setText(findField.getText().isEmpty() ? "" : "No matches");
            findField.getStyleClass().remove("find-none");
            if (!findField.getText().isEmpty()) findField.getStyleClass().add("find-none");
            return;
        }
        findField.getStyleClass().remove("find-none");
        int index = -1;
        if (forward) {
            for (int i = 0; i < all.size(); i++) if (all.get(i) >= from) { index = i; break; }
            if (index < 0) index = 0;
        } else {
            for (int i = all.size() - 1; i >= 0; i--) if (all.get(i) < from) { index = i; break; }
            if (index < 0) index = all.size() - 1;
        }
        int at = all.get(index);
        editor.selectRange(at, at + len);
        editor.requestFollowCaret();
        findCount.setText((index + 1) + " of " + all.size());
    }

    String path() {
        return path;
    }

    FolderTree tree() {
        return notes;
    }

    Path absolute() {
        return notes.root().resolve(path);
    }

    /** The file moved or was renamed. */
    void retarget(String newPath) {
        this.path = newPath;
        retitle();
    }

    String text() {
        return editor.getText();
    }

    void focusEditor() {
        editor.requestFocus();
    }

    /** Puts the caret at the start of {@code line} (from 1) and scrolls it into view. */
    void goToLine(int line) {
        int p = Math.max(0, Math.min(line - 1, editor.getParagraphs().size() - 1));
        editor.moveTo(p, 0);
        editor.requestFollowCaret();
        editor.showParagraphAtTop(Math.max(0, p - 5));
        editor.requestFocus();
    }

    /** Editor text size in points. */
    void size(double points) {
        editor.setStyle("-fx-font-size: " + points + "pt;");
    }

    private void retitle() {
        String name = path.contains("/") ? path.substring(path.lastIndexOf('/') + 1) : path;
        setText(name + (dirty ? " ●" : ""));
        setTooltip(new javafx.scene.control.Tooltip(absolute().toString()));
        onTitle.run();
    }

    // ---------------------------------------------------------------- disk

    /** (Re)loads the file, dropping any unsaved edits. */
    void reload() {
        save.stop();
        String text;
        try {
            text = notes.read(path);
        } catch (FolderTree.FolderException e) {
            showBanner(e.getMessage());
            conflict = true;
            return;
        }
        loading = true;
        editor.replaceText(text);
        editor.getUndoManager().forgetHistory(); // the file as read is where undo stops
        loading = false;
        knownModified = notes.modified(path);
        dirty = false;
        conflict = false;
        banner.setVisible(false);
        banner.setManaged(false);
        highlight();
        retitle();
        refreshChanges();
    }

    /** Writes the edits now, unless the file changed on disk since this tab read it. */
    void save() {
        save.stop();
        if (!dirty || conflict) return;
        if (!notes.isFile(path)) {
            conflict = true;
            showBanner(path + " was deleted or moved outside Juno. Your edits are still here.");
            return;
        }
        if (notes.modified(path) != knownModified) {
            conflict = true;
            showBanner(path + " changed on disk while you were editing it.");
            return;
        }
        try {
            notes.write(path, editor.getText());
        } catch (FolderTree.FolderException e) {
            conflict = true;
            showBanner(e.getMessage());
            return;
        }
        knownModified = notes.modified(path);
        dirty = false;
        retitle();
        refreshChanges();
    }

    /** Whether the file is gone from disk and the tab has nothing unsaved, so it can simply close. */
    boolean gone() {
        return !dirty && !notes.isFile(path);
    }

    /** Looks at the file: a clean tab follows the disk, an edited one asks. */
    void checkDisk() {
        if (conflict) return;
        if (!notes.isFile(path)) {
            if (dirty) {
                conflict = true;
                showBanner(path + " was deleted or moved outside Juno. Your edits are still here.");
            }
            return;
        }
        if (notes.modified(path) == knownModified) {
            refreshChanges(); // a commit elsewhere changes the margin, not the file
            return;
        }
        if (!dirty) reload();
        else {
            conflict = true;
            showBanner(path + " changed on disk while you were editing it.");
        }
    }

    private void keepMine() {
        conflict = false;
        banner.setVisible(false);
        banner.setManaged(false);
        if (notes.isFile(path)) knownModified = notes.modified(path);
        else try {
            notes.write(path, editor.getText());
            knownModified = notes.modified(path);
            dirty = false;
            retitle();
            return;
        } catch (FolderTree.FolderException e) {
            conflict = true;
            showBanner(e.getMessage());
            return;
        }
        save();
    }

    private void showBanner(String text) {
        bannerText.setText(text);
        banner.setVisible(true);
        banner.setManaged(true);
    }

    // ---------------------------------------------------------------- clipboard

    /**
     * Cut, Copy and Paste as plain text. RichTextFX's own put a styled copy on the clipboard too, and reading that back
     * fails on current JavaFX (a ByteBuffer where it expects a byte[]), so Ctrl+V pasted nothing.
     */
    private static final class PlainClipboardArea extends StyleClassedTextArea {
        @Override
        public void copy() {
            String text = getSelectedText();
            if (text.isEmpty()) return;
            ClipboardContent c = new ClipboardContent();
            c.putString(text);
            Clipboard.getSystemClipboard().setContent(c);
        }

        @Override
        public void cut() {
            if (getSelection().getLength() == 0) return;
            copy();
            replaceSelection("");
        }

        @Override
        public void paste() {
            String text = Clipboard.getSystemClipboard().getString();
            if (text == null || text.isEmpty()) return;
            replaceSelection(text.replace("\r\n", "\n").replace('\r', '\n'));
        }
    }

    /** Right-click: Cut and Copy on a selection, Paste anywhere, then Select all. */
    private ContextMenu contextMenu() {
        MenuItem cut = new MenuItem("Cut");
        cut.setOnAction(e -> editor.cut());
        cut.setAccelerator(new KeyCodeCombination(KeyCode.X, KeyCombination.SHORTCUT_DOWN));
        MenuItem copy = new MenuItem("Copy");
        copy.setOnAction(e -> editor.copy());
        copy.setAccelerator(new KeyCodeCombination(KeyCode.C, KeyCombination.SHORTCUT_DOWN));
        MenuItem paste = new MenuItem("Paste");
        paste.setOnAction(e -> editor.paste());
        paste.setAccelerator(new KeyCodeCombination(KeyCode.V, KeyCombination.SHORTCUT_DOWN));
        MenuItem all = new MenuItem("Select all");
        all.setOnAction(e -> editor.selectAll());
        all.setAccelerator(new KeyCodeCombination(KeyCode.A, KeyCombination.SHORTCUT_DOWN));
        ContextMenu menu = new ContextMenu(cut, copy, paste, new SeparatorMenuItem(), all);
        menu.setOnShowing(e -> {
            boolean none = editor.getSelection().getLength() == 0;
            cut.setDisable(none);
            copy.setDisable(none);
            paste.setDisable(!Clipboard.getSystemClipboard().hasString());
        });
        return menu;
    }

    // ---------------------------------------------------------------- git margin

    /** Reads how the file differs from its last commit, off the UI thread, and redraws the margin. */
    private void refreshChanges() {
        Path file = absolute();
        Ui.background(() -> Git.lineChanges(file), c -> {
            changes = c;
            editor.setParagraphGraphicFactory(null);
            editor.setParagraphGraphicFactory(this::margin);
        });
    }

    /** Digits in the line numbers now: the margin is redrawn when it changes, so every number has the same width. */
    private int numberDigits = 2;

    private static int digits(int n) {
        return Math.max(2, String.valueOf(Math.max(1, n)).length());
    }

    /**
     * A line's margin: its number, then green for added, blue for changed, a red mark where lines were deleted below
     * it.
     */
    private javafx.scene.Node margin(int paragraph) {
        int line = paragraph + 1;
        Label number = new Label(String.valueOf(line));
        number.getStyleClass().add("line-number");
        number.setAlignment(Pos.CENTER_RIGHT);
        // As wide as the longest number in the editor's (monospaced) font, so the column stays straight.
        number.setStyle("-fx-min-width: " + (numberDigits * 0.62 + 0.3) + "em; -fx-pref-width: "
                + (numberDigits * 0.62 + 0.3) + "em;");
        Region bar = new Region();
        bar.setMinWidth(4);
        bar.setPrefWidth(4);
        bar.setMaxHeight(Double.MAX_VALUE);
        String style = changes.added().contains(line) ? "gutter-added" : changes.modified().contains(line) ? "gutter-changed"
                : changes.deletedAfter().contains(line) ? "gutter-deleted" : "gutter-none";
        bar.getStyleClass().add(style);
        HBox box = new HBox(6, number, bar);
        box.setPadding(new Insets(0, 8, 0, 0));
        return box;
    }

    // ---------------------------------------------------------------- Ctrl+click

    /** Ctrl over a name underlines it and shows a hand, as in IntelliJ. */
    private void hover(MouseEvent e) {
        if (!e.isShortcutDown()) {
            clearLink();
            return;
        }
        int at = editor.hit(e.getX(), e.getY()).getInsertionIndex();
        int[] range = SymbolSearch.wordRange(editor.getText(), at);
        if (java.util.Arrays.equals(range, link)) return;
        clearLink();
        if (range == null) return;
        link = range;
        editor.setStyleClass(range[0], range[1], "ed-link");
        editor.setCursor(Cursor.HAND);
    }

    private void clearLink() {
        if (link == null) return;
        link = null;
        editor.setCursor(Cursor.TEXT);
        highlight();
    }

    private void goToDeclaration(String word) {
        clearLink();
        Path root = notes.root();
        Ui.background(() -> SymbolSearch.declarations(root, word), hits -> {
            if (hits.isEmpty()) {
                Ui.info(editor.getScene() == null ? null : editor.getScene().getWindow(), "Go to declaration",
                        "No declaration of " + word + " found under " + root + ".");
            } else if (hits.size() == 1) {
                opener.open(hits.get(0).file(), hits.get(0).line());
            } else {
                javafx.scene.control.ContextMenu menu = new javafx.scene.control.ContextMenu();
                for (SymbolSearch.Hit h : hits.subList(0, Math.min(hits.size(), 20))) {
                    javafx.scene.control.MenuItem item = new javafx.scene.control.MenuItem(
                            root.relativize(h.file()).toString().replace('\\', '/') + ":" + h.line() + "   " + h.text());
                    item.setOnAction(x -> opener.open(h.file(), h.line()));
                    menu.getItems().add(item);
                }
                editor.getCaretBounds().ifPresentOrElse(b -> menu.show(editor, b.getMinX(), b.getMaxY()),
                        () -> menu.show(editor, javafx.geometry.Side.TOP, 40, 40));
            }
        });
    }

    // ---------------------------------------------------------------- Markdown formatting

    private void highlight() {
        String text = editor.getText();
        if (text.isEmpty()) return;
        if (!path.toLowerCase(Locale.ROOT).matches(".*\\.(md|markdown)")) {
            editor.clearStyle(0, text.length());
            return;
        }
        StyleSpansBuilder<Collection<String>> b = new StyleSpansBuilder<>();
        Matcher m = MARKDOWN.matcher(text);
        int last = 0;
        boolean inFence = false;
        List<int[]> fences = new ArrayList<>();
        int fenceStart = -1;
        while (m.find()) {
            if (m.end() == m.start()) continue;
            String style = null;
            for (String g : List.of("h1", "h2", "h3", "fence", "quote", "rule", "list", "code", "bold", "italic", "link")) {
                if (m.group(g) != null) {
                    style = "ed-" + g;
                    break;
                }
            }
            if ("ed-fence".equals(style)) {
                if (!inFence) fenceStart = m.start();
                else fences.add(new int[] {fenceStart, m.end()});
                inFence = !inFence;
            }
            if (inFence && !"ed-fence".equals(style)) continue; // inside a code block: no inline formatting
            b.add(Collections.emptyList(), m.start() - last);
            b.add(Collections.singleton(style), m.end() - m.start());
            last = m.end();
        }
        b.add(Collections.emptyList(), text.length() - last);
        editor.setStyleSpans(0, b.create());
        for (int[] f : fences) editor.setStyleClass(f[0], f[1], "ed-codeblock");
    }
}
