package juno.ui.folders;

import juno.app.AppContext;
import juno.model.Agent;
import juno.runtime.AgentRuntime;
import juno.git.Git;
import juno.store.FolderHistory;
import juno.store.FolderTree;
import juno.store.FoldersState;
import juno.ui.Theme;
import juno.ui.Ui;
import juno.ui.board.BoardView;
import juno.ui.pane.AgentPane;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Optional;
import java.util.Set;
import javafx.application.Platform;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.SplitPane;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.control.TextInputDialog;
import javafx.scene.control.Tooltip;
import javafx.scene.control.TreeCell;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeView;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.DragEvent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.util.StringConverter;

/**
 * The Folders view (design §9): any number of folders you chose (notes, a project, your dev directory…), each an
 * expandable, collapsible, re-orderable root of one file tree; tabs with a text editor; and, if you like, one agent's
 * own pane beside them. That pane is the board's pane lent for the time, not a copy.
 */
public final class FoldersView {
    private static final String DRAG_FILE = "juno-file:";
    private static final String DRAG_FOLDER = "juno-folder:";
    /** "No agent" entry of the picker. */
    private static final Agent NONE = new Agent();

    /** One row of the tree: a file or folder of one listed folder. {@code path} is relative to that folder's root. */
    private record Item(FolderTree tree, String path, String name, boolean folder) {
        boolean top() {
            return path.isEmpty();
        }

        Path absolute() {
            return tree.root().resolve(path);
        }
    }

    /** A tree row that lists its folder the first time it is read, so a big directory costs nothing until it is opened. */
    private static final class Row extends TreeItem<Item> {
        private boolean loaded;

        Row(Item item) {
            super(item);
        }

        @Override public boolean isLeaf() {
            return !getValue().folder();
        }

        @Override public ObservableList<TreeItem<Item>> getChildren() {
            if (!loaded) {
                loaded = true;
                Item v = getValue();
                if (v != null && v.folder() && v.tree().exists()) {
                    for (FolderTree.Entry e : v.tree().list(v.path())) {
                        super.getChildren().add(new Row(new Item(v.tree(), e.path(), e.name(), e.folder())));
                    }
                }
            }
            return super.getChildren();
        }
    }

    private final AppContext ctx;
    private final BoardView board;
    private final BorderPane root = new BorderPane();
    private final TreeView<Item> tree = new TreeView<>();
    private final TabPane tabs = new TabPane();
    private final SplitPane split = new SplitPane();
    private final VBox treeBox = new VBox(6);
    private final StackPane editorArea = new StackPane();
    private final ComboBox<Agent> beside = new ComboBox<>();
    private final StackPane emptyCentred;
    private final FoldersState state;
    private final List<FolderTree> trees = new ArrayList<>();
    /** The worktrees of each listed folder's repository, re-read every few seconds (an agent may add one). */
    private final Map<Path, List<Git.Worktree>> worktrees = new ConcurrentHashMap<>();
    /**
     * The worktree scan (every 10 s) and the look at open files (every 2 s; one deleted elsewhere closes its tab).
     * Not JavaFX timelines: a repeating timeline runs every cycle it missed, so after hours asleep it ran thousands of
     * scans at once (each starting git) and froze the window and the computer; it also kept JavaFX drawing 60 times a
     * second. A fixed delay runs once after a gap, and a run is never queued while the last one is still waiting.
     */
    private final java.util.concurrent.ScheduledExecutorService ticker =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "juno-folders-ticker");
                t.setDaemon(true);
                return t;
            });
    private final java.util.concurrent.atomic.AtomicBoolean scanQueued = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean scanRunning = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean diskQueued = new java.util.concurrent.atomic.AtomicBoolean();
    /** What Ctrl+C / Ctrl+X (or Copy / Cut) took: a file or folder, pasted with Ctrl+V or Paste. */
    private Path copied;
    /** Whether {@link #copied} was cut: pasting moves it, and it shows faded until then. */
    private boolean cutting;
    /** Undo and redo of file operations and list changes, while Juno is open (design §9). */
    private final FolderHistory history;
    private AgentPane lent;
    private boolean showing;
    private boolean updating;
    /**
     * Moves, deletes, pastes, undo and redo run here, one at a time, so a big copy (across drives, or into the trash)
     * never freezes the window. While one runs the tree takes no input, and after a moment says what it is doing.
     */
    private final java.util.concurrent.ExecutorService fileWork = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "juno-folders-work");
        t.setDaemon(true);
        return t;
    });
    private boolean busy;
    private final Label working = Ui.dim("");
    /** Ctrl+F in the tree (design §9): a file-name search within one listed folder, shown in place of the tree. */
    private final VBox finder = new VBox(6);
    private final javafx.scene.control.TextField findField = new javafx.scene.control.TextField();
    private final Label findInfo = Ui.dim("");
    private final javafx.scene.control.ListView<FolderTree.Entry> findResults = new javafx.scene.control.ListView<>();
    private final javafx.animation.PauseTransition findDelay = new javafx.animation.PauseTransition(javafx.util.Duration.millis(200));
    private FolderTree findIn;
    /** Bumped by each search, so a slower earlier one can't overwrite a later one's results. */
    private volatile int findRun;

    public FoldersView(AppContext ctx, BoardView board) {
        this.ctx = ctx;
        this.board = board;
        this.state = FoldersState.load(ctx.home);
        this.history = new FolderHistory(ctx.home.trashDir());
        Thread sweep = new Thread(() -> {
            if (java.nio.file.Files.isDirectory(ctx.home.trashDir()))
                FolderHistory.sweep(ctx.home.trashDir(), history.runDir(), FolderHistory.systemTrash());
        }, "juno-trash");
        sweep.setDaemon(true);
        sweep.start();

        beside.setConverter(new StringConverter<>() {
            @Override public String toString(Agent a) { return a == null || a == NONE ? "none" : a.name; }
            @Override public Agent fromString(String s) { return null; }
        });
        beside.valueProperty().addListener((o, a, b) -> {
            if (!updating && b != null) chooseBeside(b == NONE ? null : b);
        });
        Label besideLabel = new Label("Agent beside the files");
        Ui.withTip(besideLabel, "Shows that agent's pane here, the same pane that stays on the board: same output, same "
                + "input. Back on the board it returns to its cell.");
        HBox bar = new HBox(10, Ui.grow(), besideLabel, beside);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.setPadding(new Insets(6, 10, 6, 10));
        bar.getStyleClass().add("folders-bar");

        Button add = Ui.button("+ Folder", this::addFolder);
        Ui.withTip(add, "Add a folder to this list: notes, a project, a whole directory");
        Button up = Ui.button("↑", () -> moveSelectedRoot(-1));
        Button down = Ui.button("↓", () -> moveSelectedRoot(1));
        Ui.withTip(up, "Move the selected folder up the list");
        Ui.withTip(down, "Move the selected folder down the list");
        Button refresh = Ui.button("⟳", this::refresh);
        Ui.withTip(refresh, "Reload the file tree and any file changed on disk");
        HBox treeBar = new HBox(6, add, up, down, refresh, working);
        treeBar.setAlignment(Pos.CENTER_LEFT);
        tree.setShowRoot(false);
        tree.getStyleClass().add("folders-tree");
        tree.setCellFactory(tv -> new ItemCell());
        tree.setOnKeyPressed(e -> {
            if (busy) return; // a file operation is still running
            if (e.isShortcutDown() && e.getCode() == KeyCode.Z) {
                if (e.isShiftDown()) redo(); else undo();
            } else if (e.isShortcutDown() && e.getCode() == KeyCode.Y) redo();
            else if (e.isShortcutDown() && e.getCode() == KeyCode.C) copy(selectedItem());
            else if (e.isShortcutDown() && e.getCode() == KeyCode.X) cut(selectedItem());
            else if (e.isShortcutDown() && e.getCode() == KeyCode.V) paste(selectedItem());
            else if (e.getCode() == KeyCode.ENTER) openSelected();
            else if (e.getCode() == KeyCode.DELETE) delete(selectedItem());
            else if (e.getCode() == KeyCode.F2) rename(selectedItem());
            else if (e.isShortcutDown() && e.getCode() == KeyCode.F) {
                e.consume();
                openFinder();
            }
        });
        tree.setOnMouseClicked(e -> { // a folder opens and closes by itself on a double-click
            Item v = selectedItem();
            if (e.getClickCount() == 2 && v != null && !v.folder()) openFile(v);
        });
        VBox.setVgrow(tree, Priority.ALWAYS);
        buildFinder();
        treeBox.getChildren().addAll(treeBar, finder, tree);
        treeBox.setPadding(new Insets(8));
        treeBox.getStyleClass().add("side-list");
        treeBox.setMinWidth(180);
        treeBox.setPrefWidth(260);

        Label none = Ui.dim("Open a file from the tree, or make a new one.");
        none.setPadding(new Insets(16));
        editorArea.getChildren().addAll(none, tabs);
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.ALL_TABS);
        tabs.getTabs().addListener((ListChangeListener<Tab>) c -> {
            tabs.setVisible(!tabs.getTabs().isEmpty());
            saveState();
        });
        tabs.setVisible(false);
        tabs.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> {
            if (!updating) saveState();
            tree.refresh(); // the open file's row is marked
        });

        split.getItems().addAll(treeBox, editorArea);
        SplitPane.setResizableWithParent(treeBox, false);

        VBox empty = new VBox(10);
        empty.setAlignment(Pos.CENTER);
        empty.setPadding(new Insets(40));
        empty.setMaxWidth(560);
        empty.getChildren().addAll(Ui.label("No folders yet.", "label"),
                Ui.dim("Add the folders you want to browse and edit here: notes, a project you are working on, your "
                        + "whole dev directory. Each one can be opened, collapsed and moved in the list."),
                Ui.primary("Add a folder", this::addFolder));
        emptyCentred = new StackPane(empty);
        emptyCentred.getStyleClass().add("board-placeholder");

        root.setTop(bar);
        root.setCenter(split);
        root.getStyleClass().add("folders-view");
        root.addEventFilter(KeyEvent.KEY_PRESSED, this::zoomKey);
        root.addEventFilter(ScrollEvent.SCROLL, e -> {
            if (e.isShortcutDown() && e.getDeltaY() != 0) {
                zoom(e.getDeltaY() > 0 ? 1 : -1);
                e.consume();
            }
        });

        ticker.scheduleWithFixedDelay(() -> onFx(scanQueued, this::scanWorktrees), 10, 10, java.util.concurrent.TimeUnit.SECONDS);
        ticker.scheduleWithFixedDelay(() -> onFx(diskQueued, () -> { if (showing && !busy) checkTabs(); }),
                2, 2, java.util.concurrent.TimeUnit.SECONDS);
        ctx.onSaved(() -> { if (showing) Platform.runLater(this::open); });
        ctx.runtime.addListener(new AgentRuntime.Listener() {
            @Override public void agentsChanged() {
                if (showing) Platform.runLater(FoldersView.this::agentsChanged);
            }
        });
    }

    public Node root() {
        return root;
    }

    // ---------------------------------------------------------------- showing and leaving

    /** The Folders view was switched to. */
    public void show() {
        showing = true;
        open();
    }

    /** The Folders view was switched away from: edits are saved and the lent agent pane goes back to the board. */
    public void leave() {
        if (!showing) return;
        flush();
        returnLent();
        showing = false;
    }

    /** Saves every edited file now (also on closing the window). */
    public void flush() {
        for (FileTab t : fileTabs()) t.save();
    }

    /** Juno is closing: edits are saved, and what was deleted here goes to the system trash. */
    public void close() {
        flush();
        ticker.shutdownNow();
        fileWork.shutdown(); // a move or copy under way finishes first
        try {
            fileWork.awaitTermination(5, java.util.concurrent.TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (java.nio.file.Files.isDirectory(history.runDir())) history.close(FolderHistory.systemTrash());
    }

    private void open() {
        trees.clear();
        for (String p : ctx.settings.folders) {
            try {
                trees.add(new FolderTree(Path.of(p)));
            } catch (InvalidPathException e) {
                // an unusable path is skipped; it can't be shown
            }
        }
        if (trees.isEmpty()) {
            returnLent();
            root.setCenter(emptyCentred);
            return;
        }
        root.setCenter(split);
        refresh();
        scanWorktrees();
        restoreTabs();
        fillAgents();
        Platform.runLater(this::layoutDividers);
        if (!state.agent.isBlank() && lent == null) {
            Agent a = ctx.runtime.all().stream().filter(x -> x.id.equals(state.agent)).findFirst().orElse(null);
            if (a != null) lend(a);
        }
    }

    private void refresh() {
        Set<String> expanded = new HashSet<>();
        collectExpanded(tree.getRoot(), expanded);
        Item selected = selectedItem();
        TreeItem<Item> hidden = new TreeItem<>();
        for (FolderTree t : trees) {
            Row top = new Row(new Item(t, "", label(t), true));
            String key = t.root().toString();
            top.setExpanded(!state.collapsed.contains(key));
            top.expandedProperty().addListener((o, was, is) -> {
                if (is) state.collapsed.remove(key);
                else if (!state.collapsed.contains(key)) state.collapsed.add(key);
                saveState();
            });
            hidden.getChildren().add(top);
        }
        tree.setRoot(hidden);
        restoreExpanded(hidden, expanded);
        if (selected != null) select(selected.tree(), selected.absolute());
        checkTabs();
    }

    /**
     * Each open file follows the disk; a tab whose file is gone closes, unless it holds edits not yet saved (then it
     * says so and keeps them).
     */
    private void checkTabs() {
        boolean closed = false;
        for (FileTab t : fileTabs()) {
            t.checkDisk();
            if (t.gone()) {
                tabs.getTabs().remove(t);
                closed = true;
            }
        }
        if (closed) tree.refresh();
    }

    /** The file in the selected tab, or null. */
    private Path activeFile() {
        Tab sel = tabs.getSelectionModel().getSelectedItem();
        return sel instanceof FileTab f ? f.absolute().normalize() : null;
    }

    private static String label(FolderTree t) {
        return t.root().getFileName() == null ? t.root().toString() : t.root().getFileName().toString();
    }

    private void collectExpanded(TreeItem<Item> it, Set<String> out) {
        if (it == null) return;
        for (TreeItem<Item> c : it.getChildren()) {
            if (!c.isExpanded()) continue;
            if (c.getValue() != null && !c.getValue().top()) out.add(key(c.getValue()));
            collectExpanded(c, out);
        }
    }

    private void restoreExpanded(TreeItem<Item> it, Set<String> expanded) {
        for (TreeItem<Item> c : it.getChildren()) {
            Item v = c.getValue();
            if (v == null || !v.folder()) continue;
            if (v.top() ? c.isExpanded() : expanded.contains(key(v))) {
                c.setExpanded(true);
                restoreExpanded(c, expanded);
            }
        }
    }

    /**
     * A row's key for keeping it open across refreshes: its listed folder and path, so that when listed folders
     * contain each other (dev, and dev/notes listed too) the same folder seen twice keeps its own state in each.
     */
    private static String key(Item v) {
        return v.tree().root() + "|" + v.path();
    }

    /**
     * Selects the row for {@code absolute}: under the selected row's listed folder if it is there, else under the
     * deepest listed folder that holds it.
     */
    private void select(Path absolute) {
        Item sel = selectedItem();
        select(sel != null && absolute.startsWith(sel.tree().root()) ? sel.tree() : treeFor(absolute), absolute);
    }

    /** Selects the row for {@code absolute} under the listed folder {@code in} (if it holds it), else anywhere. */
    private void select(FolderTree in, Path absolute) {
        TreeItem<Item> it = null;
        if (in != null && tree.getRoot() != null) {
            for (TreeItem<Item> top : tree.getRoot().getChildren()) {
                Item v = top.getValue();
                if (v == null || !v.tree().root().equals(in.root())) continue;
                it = v.absolute().equals(absolute) ? top : find(top, absolute);
                break;
            }
        }
        if (it == null) it = find(tree.getRoot(), absolute);
        if (it == null) return;
        for (TreeItem<Item> p = it.getParent(); p != null; p = p.getParent()) p.setExpanded(true);
        tree.getSelectionModel().select(it);
        tree.scrollTo(tree.getRow(it));
    }

    private TreeItem<Item> find(TreeItem<Item> it, Path absolute) {
        if (it == null) return null;
        for (TreeItem<Item> c : it.getChildren()) {
            Item v = c.getValue();
            if (v == null) continue;
            if (v.absolute().equals(absolute)) return c;
            if (v.folder() && absolute.startsWith(v.absolute())) {
                TreeItem<Item> r = find(c, absolute);
                if (r != null) return r;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- Ctrl+F in the tree

    private void buildFinder() {
        findField.setPromptText("File or folder name");
        findField.getStyleClass().add("find-field");
        Button close = Ui.button("✕", this::closeFinder);
        Ui.withTip(close, "Close the search and go back to the tree (Esc)");
        HBox row = new HBox(6, findField, close);
        HBox.setHgrow(findField, Priority.ALWAYS);
        row.setAlignment(Pos.CENTER_LEFT);
        findInfo.setWrapText(true);
        findResults.setCellFactory(v -> new javafx.scene.control.ListCell<>() {
            { Ui.fit(this); }
            @Override protected void updateItem(FolderTree.Entry e, boolean empty) {
                super.updateItem(e, empty);
                if (empty || e == null) {
                    setText(null);
                    setTooltip(null);
                    return;
                }
                setText((e.folder() ? "▸ " : "   ") + e.path());
                setTooltip(new Tooltip(findIn == null ? e.path() : findIn.root().resolve(e.path()).toString()));
            }
        });
        VBox.setVgrow(findResults, Priority.ALWAYS);
        finder.getChildren().addAll(row, findInfo, findResults);
        finder.setVisible(false);
        finder.managedProperty().bind(finder.visibleProperty());
        VBox.setVgrow(finder, Priority.ALWAYS);
        tree.managedProperty().bind(tree.visibleProperty());
        findDelay.setOnFinished(e -> runFind());
        findField.textProperty().addListener((o, a, b) -> findDelay.playFromStart());
        findField.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) closeFinder();
            else if (e.getCode() == KeyCode.DOWN && !findResults.getItems().isEmpty()) {
                findResults.requestFocus();
                findResults.getSelectionModel().selectFirst();
                e.consume();
            } else if (e.getCode() == KeyCode.ENTER) {
                if (findResults.getSelectionModel().isEmpty()) findResults.getSelectionModel().selectFirst();
                openFound();
            }
        });
        findResults.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) closeFinder();
            else if (e.getCode() == KeyCode.ENTER) openFound();
        });
        findResults.setOnMouseClicked(e -> { if (e.getClickCount() == 2) openFound(); });
    }

    /** Ctrl+F with the tree focused: search the names in the listed folder of the selected row (or the only one). */
    void openFinder() {
        Item sel = selectedItem();
        FolderTree in = sel != null ? sel.tree() : trees.size() == 1 ? trees.get(0) : null;
        if (in == null) {
            Ui.info(window(), "Find a file", "Select a row in one of the listed folders first: the search looks only "
                    + "inside that folder.");
            return;
        }
        boolean same = in.equals(findIn) && finder.isVisible();
        findIn = in;
        findField.setPromptText("Find in " + in.root().getFileName());
        finder.setVisible(true);
        tree.setVisible(false);
        if (!same) {
            findResults.getItems().clear();
            findInfo.setText("Names containing what you type, anywhere in " + in.root() + ".");
            runFind();
        }
        findField.requestFocus();
        findField.selectAll();
    }

    private void closeFinder() {
        findRun++;
        finder.setVisible(false);
        tree.setVisible(true);
        tree.requestFocus();
    }

    private void runFind() {
        FolderTree in = findIn;
        String q = findField.getText();
        int run = ++findRun;
        if (in == null || q.isBlank()) {
            findResults.getItems().clear();
            if (in != null) findInfo.setText("Names containing what you type, anywhere in " + in.root() + ".");
            return;
        }
        findInfo.setText("Searching…");
        Ui.background(() -> in.findByName(q, () -> run != findRun), found -> {
            if (run != findRun) return;
            findResults.getItems().setAll(found.entries());
            int n = found.entries().size();
            findInfo.setText((n == 0 ? "Nothing named like that" : n == 1 ? "1 match" : n + " matches")
                    + (found.cut() ? " (stopped early: a very big folder; type more of the name)" : "")
                    + ". Enter opens, Esc goes back to the tree.");
        });
    }

    /** Opens the chosen file (or shows the chosen folder) in the tree, and closes the search. */
    private void openFound() {
        FolderTree.Entry e = findResults.getSelectionModel().getSelectedItem();
        FolderTree in = findIn;
        if (e == null || in == null) return;
        closeFinder();
        Item item = new Item(in, e.path(), e.name(), e.folder());
        select(in, item.absolute());
        if (!e.folder()) openFile(item);
    }

    private Item selectedItem() {
        TreeItem<Item> it = tree.getSelectionModel().getSelectedItem();
        return it == null ? null : it.getValue();
    }

    private static Item folderOf(Item v) {
        if (v.folder()) return v;
        String parent = v.path().contains("/") ? v.path().substring(0, v.path().lastIndexOf('/')) : "";
        return new Item(v.tree(), parent, parent, true);
    }

    // ---------------------------------------------------------------- the list of folders

    private static String normal(String path) {
        return Path.of(path).toAbsolutePath().normalize().toString();
    }

    private void addFolder() {
        Optional<java.io.File> f = Ui.chooseFolder(window(), "Add a folder", "");
        if (f.isEmpty()) return;
        String path = normal(f.get().getAbsolutePath());
        if (ctx.settings.folders.stream().anyMatch(p -> normal(p).equals(path))) {
            Ui.error(window(), "Folders", path + " is already in the list.");
            return;
        }
        List<String> before = List.copyOf(ctx.settings.folders);
        ctx.settings.folders.add(path);
        listChanged("add " + Path.of(path).getFileName(), before);
        ctx.save();
    }

    /** Records a change to the list of folders, made since {@code before}, for undo. */
    private void listChanged(String label, List<String> before) {
        history.listChanged(label, before, List.copyOf(ctx.settings.folders), list -> onFx(() -> {
            flush();
            ctx.settings.folders.clear();
            ctx.settings.folders.addAll(list);
            ctx.save();
        }));
    }

    private void removeFolder(FolderTree t) {
        if (!Ui.confirm(window(), "Remove folder", "Remove " + t.root() + " from the list? Nothing on disk is deleted.",
                "Remove")) return;
        flush();
        updating = true;
        for (FileTab f : fileTabs()) if (f.tree().root().equals(t.root())) tabs.getTabs().remove(f);
        updating = false;
        List<String> before = List.copyOf(ctx.settings.folders);
        ctx.settings.folders.removeIf(p -> normal(p).equals(t.root().toString()));
        listChanged("remove " + label(t) + " from the list", before);
        state.collapsed.remove(t.root().toString());
        saveState();
        ctx.save();
    }

    private void moveSelectedRoot(int by) {
        Item v = selectedItem();
        if (v != null) moveRoot(v.tree(), by);
    }

    private void moveRoot(FolderTree t, int by) {
        int i = indexOf(t.root().toString());
        int j = i + by;
        if (i < 0 || j < 0 || j >= ctx.settings.folders.size()) return;
        List<String> before = List.copyOf(ctx.settings.folders);
        String p = ctx.settings.folders.remove(i);
        ctx.settings.folders.add(j, p);
        listChanged("move " + label(t) + (by < 0 ? " up" : " down"), before);
        ctx.save();
        Platform.runLater(() -> select(t, t.root()));
    }

    private int indexOf(String normalPath) {
        for (int i = 0; i < ctx.settings.folders.size(); i++) if (normal(ctx.settings.folders.get(i)).equals(normalPath)) return i;
        return -1;
    }

    /** Puts {@code moving} where {@code before} is in the list (drag and drop). */
    private void moveRootBefore(String moving, String before) {
        int i = indexOf(moving);
        int j = indexOf(before);
        if (i < 0 || j < 0 || i == j) return;
        List<String> was = List.copyOf(ctx.settings.folders);
        String p = ctx.settings.folders.remove(i);
        ctx.settings.folders.add(i < j ? j - 1 : j, p);
        listChanged("move " + Path.of(p).getFileName() + " in the list", was);
        ctx.save();
    }

    // ---------------------------------------------------------------- copy, cut and paste

    /** Ctrl+C: a file or folder (not a listed folder itself); also on the system clipboard as a file. */
    private void copy(Item e) {
        if (e == null || e.top()) return;
        copied = e.absolute();
        cutting = false;
        tree.refresh();
        javafx.scene.input.ClipboardContent cc = new javafx.scene.input.ClipboardContent();
        cc.putFiles(List.of(copied.toFile()));
        cc.putString(copied.toString());
        javafx.scene.input.Clipboard.getSystemClipboard().setContent(cc);
    }

    /**
     * Ctrl+X: a file or folder to move with the next paste. Kept here only (the system clipboard is cleared of files,
     * so a paste elsewhere doesn't copy it); it shows faded until pasted.
     */
    private void cut(Item e) {
        if (e == null || e.top()) return;
        copied = e.absolute();
        cutting = true;
        javafx.scene.input.ClipboardContent cc = new javafx.scene.input.ClipboardContent();
        cc.putString(copied.toString());
        javafx.scene.input.Clipboard.getSystemClipboard().setContent(cc);
        tree.refresh();
    }

    /**
     * Ctrl+V: what was cut moves into the selected folder (copied then deleted when it's in another listed folder);
     * otherwise a copy of what was copied (here, or files copied elsewhere).
     */
    private void paste(Item target) {
        Item into = target == null ? null : folderOf(target);
        if (into == null) return;
        var clip = javafx.scene.input.Clipboard.getSystemClipboard();
        if (cutting && copied != null && !clip.hasFiles()) {
            pasteCut(into);
            return;
        }
        List<Path> sources = new ArrayList<>();
        if (clip.hasFiles()) clip.getFiles().forEach(f -> sources.add(f.toPath()));
        else if (copied != null) sources.add(copied);
        if (sources.isEmpty()) return;
        List<FolderHistory.Step> made = new ArrayList<>();
        String[] last = new String[1];
        String[] problem = new String[1];
        inBackground("Pasting " + (sources.size() == 1 ? sources.get(0).getFileName() : sources.size() + " items"), () -> {
            try {
                for (Path p : sources) {
                    last[0] = into.tree().paste(p, into.path());
                    made.add(history.createdStep("paste " + p.getFileName(), into.tree().root().resolve(last[0])));
                }
            } catch (FolderTree.FolderException ex) {
                problem[0] = ex.getMessage(); // what was pasted before it stays, as one undo step
            }
            history.group(made.size() == 1 ? made.get(0).label() : "paste " + made.size() + " items", made);
            return null;
        }, x -> {
            if (problem[0] != null) Ui.error(window(), "Folders", problem[0]);
            refresh();
            if (last[0] != null && !made.isEmpty()) select(into.tree(), into.tree().root().resolve(last[0]));
        }, null);
    }

    private void pasteCut(Item into) {
        moveInto(copied, into, () -> {
            copied = null;
            cutting = false;
        });
    }

    /**
     * Moves a file or folder into the folder {@code into}, from any listed folder (the trees are only drawn apart): a
     * rename on the same drive, a copy then delete across drives. Never over something already there. One undo step;
     * open tabs follow it. {@code done} runs once it has moved.
     */
    private void moveInto(Path source, Item into, Runnable done) {
        if (source == null || into == null) return;
        Path to = into.absolute().resolve(source.getFileName().toString());
        if (source.equals(to)) { // already there
            done.run();
            return;
        }
        if (into.absolute().startsWith(source)) {
            Ui.error(window(), "Folders", "Can't move " + source.getFileName() + " into itself.");
            return;
        }
        flush();
        inBackground("Moving " + source.getFileName(), () -> {
            history.move("move " + source.getFileName(), source, to);
            return null;
        }, x -> {
            applyChanges(List.of(new FolderHistory.Change(source, to)));
            select(into.tree(), to);
            done.run();
        }, null);
    }

    // ---------------------------------------------------------------- undo and redo

    private void undo() {
        if (busy || !history.canUndo()) return;
        flush();
        String what = history.undoLabel();
        inBackground("Undoing " + what, history::undo, this::applyChanges, "Couldn't undo " + what);
    }

    private void redo() {
        if (busy || !history.canRedo()) return;
        flush();
        String what = history.redoLabel();
        inBackground("Redoing " + what, history::redo, this::applyChanges, "Couldn't redo " + what);
    }

    /** Work that may refuse with a {@link FolderTree.FolderException}. */
    private interface FileWork<T> {
        T run();
    }

    /**
     * Runs {@code work} off the UI thread (one at a time; refused while another runs), then {@code done} with its
     * result on the UI thread; a refusal shows as an error, after {@code failed} when given. The tree takes no input meanwhile, and after a
     * quarter of a second shows {@code what}.
     */
    private <T> void inBackground(String what, FileWork<T> work, java.util.function.Consumer<T> done, String failed) {
        if (busy) return;
        busy = true;
        treeBox.setMouseTransparent(true);
        javafx.animation.PauseTransition later = new javafx.animation.PauseTransition(javafx.util.Duration.millis(250));
        later.setOnFinished(e -> { if (busy) working.setText(what + "…"); });
        later.play();
        fileWork.execute(() -> {
            T result = null;
            String error = null;
            try {
                result = work.run();
            } catch (RuntimeException ex) { // a refusal, or a disk error
                error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            }
            T r = result;
            String err = error;
            Platform.runLater(() -> {
                busy = false;
                later.stop();
                working.setText("");
                treeBox.setMouseTransparent(false);
                if (err == null) {
                    done.accept(r);
                } else {
                    Ui.error(window(), "Folders", failed == null ? err : failed + ": " + err);
                    refresh();
                }
            });
        });
    }

    private static void onFx(Runnable r) {
        if (Platform.isFxApplicationThread()) r.run();
        else Platform.runLater(r);
    }

    /** Open tabs follow what moved and close for what went; the tree shows the last place touched. */
    private void applyChanges(List<FolderHistory.Change> changes) {
        Path last = null;
        updating = true;
        for (FolderHistory.Change c : changes) {
            if (c.from() == null) { last = c.to(); continue; }
            followTabs(c.from(), c.to());
            if (c.to() != null) last = c.to();
        }
        updating = false;
        saveState();
        refresh();
        if (last != null) select(last);
    }

    // ---------------------------------------------------------------- worktrees

    /** Runs {@code r} on the JavaFX thread unless an earlier one is still waiting there. */
    private static void onFx(java.util.concurrent.atomic.AtomicBoolean queued, Runnable r) {
        if (!queued.compareAndSet(false, true)) return;
        Platform.runLater(() -> {
            queued.set(false);
            r.run();
        });
    }

    /** Re-reads the worktrees of each listed folder off the UI thread; the tree redraws when they changed. */
    private void scanWorktrees() {
        if (!showing || !scanRunning.compareAndSet(false, true)) return; // one scan at a time
        List<Path> roots = trees.stream().map(FolderTree::root).toList();
        Thread t = new Thread(() -> {
            try {
                boolean changed = false;
                for (Path r : roots) {
                    List<Git.Worktree> now = java.nio.file.Files.isDirectory(r) ? Git.worktrees(r) : List.of();
                    if (!now.equals(worktrees.put(r, now))) changed = true;
                }
                if (changed) Platform.runLater(tree::refresh);
            } finally {
                scanRunning.set(false);
            }
        }, "juno-worktrees");
        t.setDaemon(true);
        t.start();
    }

    /** Switches a listed folder to another worktree of its repository (design §9). */
    private void switchWorktree(FolderTree t, Path to) {
        int i = indexOf(t.root().toString());
        if (i < 0) return;
        flush();
        List<String> before = List.copyOf(ctx.settings.folders);
        ctx.settings.folders.set(i, to.toAbsolutePath().normalize().toString());
        listChanged("switch " + label(t) + " to another worktree", before);
        ctx.save();
    }

    // ---------------------------------------------------------------- tabs

    private List<FileTab> fileTabs() {
        List<FileTab> out = new ArrayList<>();
        for (Tab t : tabs.getTabs()) if (t instanceof FileTab n) out.add(n);
        return out;
    }

    /** The listed folder that holds {@code absolute}; the deepest one when listed folders contain each other. */
    private FolderTree treeFor(Path absolute) {
        FolderTree best = null;
        for (FolderTree t : trees) {
            if (absolute.startsWith(t.root()) && (best == null || t.root().getNameCount() > best.root().getNameCount())) best = t;
        }
        return best;
    }

    private static String relative(FolderTree t, Path absolute) {
        return t.root().relativize(absolute).toString().replace('\\', '/');
    }

    private void restoreTabs() {
        if (!tabs.getTabs().isEmpty()) return;
        updating = true;
        for (String p : new ArrayList<>(state.open)) {
            Path abs = Path.of(p);
            FolderTree t = treeFor(abs);
            if (t != null && Files.isRegularFile(abs)) addTab(t, relative(t, abs), false);
        }
        FileTab active = fileTabs().stream().filter(t -> t.absolute().toString().equals(state.active)).findFirst().orElse(null);
        if (active != null) tabs.getSelectionModel().select(active);
        updating = false;
        saveState();
    }

    private void openSelected() {
        Item e = selectedItem();
        if (e == null) return;
        if (e.folder()) {
            TreeItem<Item> it = tree.getSelectionModel().getSelectedItem();
            if (it != null) it.setExpanded(!it.isExpanded());
            return;
        }
        openFile(e);
    }

    private void openFile(Item e) {
        for (FileTab t : fileTabs()) {
            if (t.absolute().equals(e.absolute())) {
                tabs.getSelectionModel().select(t);
                t.checkDisk();
                return;
            }
        }
        try {
            e.tree().read(e.path()); // refuse a file that isn't text before a tab is made
        } catch (FolderTree.FolderException ex) {
            Ui.error(window(), "Folders", ex.getMessage());
            return;
        }
        FileTab t = addTab(e.tree(), e.path(), true);
        Platform.runLater(t::focusEditor);
    }

    /** Ctrl+click landed on a declaration: open that file (in whichever listed folder holds it) at the line. */
    private void openAt(Path file, int line) {
        FolderTree t = treeFor(file);
        if (t == null) return;
        Item item = new Item(t, relative(t, file), file.getFileName().toString(), false);
        openFile(item);
        for (FileTab tab : fileTabs()) {
            if (tab.absolute().equals(file)) {
                FileTab target = tab;
                Platform.runLater(() -> target.goToLine(line));
            }
        }
        select(file);
    }

    private FileTab addTab(FolderTree folder, String path, boolean select) {
        FileTab t = new FileTab(folder, path, this::openAt, () -> { });
        t.setOnCloseRequest(e -> t.save());
        t.size(state.size);
        tabs.getTabs().add(t);
        if (select) tabs.getSelectionModel().select(t);
        return t;
    }

    private void saveState() {
        if (updating) return;
        state.open = fileTabs().stream().map(t -> t.absolute().toString()).toList();
        Tab sel = tabs.getSelectionModel().getSelectedItem();
        state.active = sel instanceof FileTab n ? n.absolute().toString() : "";
        state.save(ctx.home);
    }

    // ---------------------------------------------------------------- text size

    private void zoomKey(KeyEvent e) {
        if (!e.isShortcutDown()) return;
        switch (e.getCode()) {
            case EQUALS, PLUS, ADD -> { zoom(1); e.consume(); }
            case MINUS, SUBTRACT -> { zoom(-1); e.consume(); }
            case DIGIT0, NUMPAD0 -> { setSize(FoldersState.DEFAULT_SIZE); e.consume(); }
            default -> { }
        }
    }

    private void zoom(int steps) {
        setSize(state.size + steps);
    }

    private void setSize(double points) {
        state.size = Math.max(FoldersState.MIN_SIZE, Math.min(FoldersState.MAX_SIZE, points));
        for (FileTab t : fileTabs()) t.size(state.size);
        saveState();
    }

    // ---------------------------------------------------------------- file operations

    private void create(boolean folder, Item parent) {
        if (parent == null) return;
        Optional<String> name = ask(folder ? "New folder" : "New file", "In " + parent.absolute() + ":", "");
        if (name.isEmpty()) return;
        try {
            String path = folder ? parent.tree().createFolder(parent.path(), name.get())
                    : parent.tree().createFile(parent.path(), name.get());
            history.created((folder ? "new folder " : "new file ") + name.get(), parent.tree().root().resolve(path));
            refresh();
            select(parent.tree(), parent.tree().root().resolve(path));
            if (!folder) openFile(new Item(parent.tree(), path, name.get(), false));
        } catch (FolderTree.FolderException e) {
            Ui.error(window(), "Folders", e.getMessage());
        }
    }

    private void rename(Item e) {
        if (e == null || e.top()) return;
        Optional<String> name = ask("Rename", "New name for " + e.name() + ":", e.name());
        if (name.isEmpty() || name.get().trim().equals(e.name())) return;
        flush();
        try {
            String to = e.tree().rename(e.path(), name.get());
            history.moved("rename " + e.name(), e.absolute(), e.tree().root().resolve(to));
            retarget(e, to);
        } catch (FolderTree.FolderException ex) {
            Ui.error(window(), "Folders", ex.getMessage());
        }
    }

    private void delete(Item e) {
        if (e == null || e.top()) return;
        String what = e.folder()
                ? "the folder " + e.name() + " and the " + e.tree().countBelow(e.path()) + " item(s) in it"
                : "the file " + e.name();
        if (!Ui.confirm(window(), "Delete", "Delete " + what + "? Ctrl+Z brings it back while Juno is open; after that "
                + "it is in your system trash.", "Delete")) return;
        flush();
        inBackground("Deleting " + e.name(), () -> {
            history.delete("delete " + e.name(), e.absolute());
            return null;
        }, x -> {
            updating = true;
            followTabs(e.absolute(), null);
            updating = false;
            saveState();
            refresh();
        }, null);
    }

    /** Open tabs follow a file that was renamed or moved (or a folder that held them). */
    private void retarget(Item e, String to) {
        Path now = e.tree().root().resolve(to);
        followTabs(e.absolute(), now);
        saveState();
        refresh();
        select(e.tree(), now);
    }

    /**
     * Open tabs of {@code from} (a file, or anything in a folder) follow it to {@code to}, or close when it went
     * (null) or left their listed folder. By path on disk, so a tab opened under either of two listed folders that
     * hold the same file follows it.
     */
    private void followTabs(Path from, Path to) {
        for (FileTab t : fileTabs()) {
            Path abs = t.absolute().normalize();
            if (!abs.startsWith(from)) continue;
            Path now = to == null ? null : to.resolve(from.relativize(abs).toString());
            if (now != null && now.startsWith(t.tree().root())) t.retarget(relative(t.tree(), now));
            else tabs.getTabs().remove(t);
        }
    }

    private Optional<String> ask(String title, String header, String initial) {
        TextInputDialog d = new TextInputDialog(initial);
        d.setTitle(title);
        d.setHeaderText(header);
        style(d);
        d.initOwner(window());
        return d.showAndWait().map(String::trim).filter(s -> !s.isEmpty());
    }

    private void style(javafx.scene.control.Dialog<?> d) {
        d.getDialogPane().getStylesheets().setAll(Theme.class.getResource("/juno/ui/juno.css").toExternalForm());
    }

    private javafx.stage.Window window() {
        return root.getScene() == null ? null : root.getScene().getWindow();
    }

    // ---------------------------------------------------------------- one agent beside the files

    private void fillAgents() {
        updating = true;
        List<Agent> all = new ArrayList<>();
        all.add(NONE);
        all.addAll(ctx.runtime.all());
        beside.getItems().setAll(all);
        beside.setValue(lent == null ? NONE : lent.agent());
        updating = false;
    }

    private void agentsChanged() {
        Agent current = lent == null ? null : lent.agent();
        if (current != null && ctx.runtime.all().stream().noneMatch(a -> a.id.equals(current.id))) {
            split.getItems().remove(lent.root());
            lent = null;
            state.agent = "";
            saveState();
        }
        fillAgents();
    }

    private void chooseBeside(Agent a) {
        returnLent();
        layoutDividers();
        state.agent = a == null ? "" : a.id;
        saveState();
        if (a != null) lend(a);
    }

    private void lend(Agent a) {
        returnLent();
        AgentPane p = board.borrow(a);
        if (p == null) return;
        lent = p;
        p.root().setMinWidth(AgentPane.MIN_WIDTH);
        split.getItems().add(p.root());
        SplitPane.setResizableWithParent(p.root(), false);
        layoutDividers();
        p.focusInput();
        updating = true;
        beside.setValue(a);
        updating = false;
    }

    /** The tree keeps a fixed width; an agent beside the files gets its minimum width, the editor the rest. */
    private void layoutDividers() {
        double w = Math.max(900, split.getWidth());
        double list = 260 / w;
        if (split.getItems().size() == 2) split.setDividerPositions(list);
        else split.setDividerPositions(list, Math.max(list + 0.2, 1 - (AgentPane.MIN_WIDTH + 40) / w));
    }

    private void returnLent() {
        if (lent == null) return;
        split.getItems().remove(lent.root());
        lent = null;
        board.release();
        updating = true;
        beside.setValue(NONE);
        updating = false;
    }

    // ---------------------------------------------------------------- tree cells

    private final class ItemCell extends TreeCell<Item> {
        ItemCell() {
            MenuItem open = new MenuItem("Open");
            open.setOnAction(e -> openSelected());
            MenuItem newFile = new MenuItem("New file here");
            newFile.setOnAction(e -> { if (getItem() != null) create(false, folderOf(getItem())); });
            MenuItem newFolder = new MenuItem("New folder here");
            newFolder.setOnAction(e -> { if (getItem() != null) create(true, folderOf(getItem())); });
            MenuItem rename = new MenuItem("Rename");
            rename.setOnAction(e -> rename(getItem()));
            MenuItem delete = new MenuItem("Delete…");
            delete.setOnAction(e -> delete(getItem()));
            MenuItem up = new MenuItem("Move up the list");
            up.setOnAction(e -> { if (getItem() != null) moveRoot(getItem().tree(), -1); });
            MenuItem down = new MenuItem("Move down the list");
            down.setOnAction(e -> { if (getItem() != null) moveRoot(getItem().tree(), 1); });
            MenuItem remove = new MenuItem("Remove from the list…");
            remove.setOnAction(e -> { if (getItem() != null) removeFolder(getItem().tree()); });
            MenuItem copyItem = new MenuItem("Copy");
            copyItem.setOnAction(e -> copy(getItem()));
            MenuItem cutItem = new MenuItem("Cut");
            cutItem.setOnAction(e -> cut(getItem()));
            MenuItem pasteItem = new MenuItem("Paste");
            pasteItem.setOnAction(e -> paste(getItem()));
            MenuItem undoItem = new MenuItem("Undo");
            undoItem.setOnAction(e -> undo());
            MenuItem redoItem = new MenuItem("Redo");
            redoItem.setOnAction(e -> redo());
            ContextMenu menu = new ContextMenu(open, newFile, newFolder, cutItem, copyItem, pasteItem, rename, delete,
                    new SeparatorMenuItem(), up, down, remove, new SeparatorMenuItem(), undoItem, redoItem);
            menu.setOnShowing(e -> {
                Item v = getItem();
                boolean top = v == null || v.top();
                open.setVisible(v != null && !v.folder());
                rename.setVisible(!top);
                cutItem.setVisible(!top);
                delete.setVisible(!top);
                copyItem.setVisible(!top);
                pasteItem.setDisable(copied == null && !javafx.scene.input.Clipboard.getSystemClipboard().hasFiles());
                up.setVisible(top);
                down.setVisible(top);
                remove.setVisible(top);
                boolean u = !busy && history.canUndo(), r = !busy && history.canRedo();
                undoItem.setText(u ? "Undo " + history.undoLabel() + "   (Ctrl+Z)" : "Undo");
                undoItem.setDisable(!u);
                redoItem.setText(r ? "Redo " + history.redoLabel() + "   (Ctrl+Y)" : "Redo");
                redoItem.setDisable(!r);
            });
            setContextMenu(menu);

            setOnDragDetected(e -> {
                Item v = getItem();
                if (v == null) return;
                var db = startDragAndDrop(TransferMode.MOVE);
                ClipboardContent cc = new ClipboardContent();
                cc.putString(v.top() ? DRAG_FOLDER + v.absolute() : DRAG_FILE + v.absolute());
                db.setContent(cc);
                e.consume();
            });
            setOnDragOver(e -> {
                Item target = getItem();
                if (target == null) return;
                String file = dragged(e, DRAG_FILE);
                String folder = dragged(e, DRAG_FOLDER);
                boolean ok = false;
                if (file != null && target.folder()) {
                    Path from = Path.of(file);
                    // Anywhere but into itself or where it already is; between listed folders too.
                    ok = !target.absolute().startsWith(from) && !from.getParent().equals(target.absolute());
                } else if (folder != null && target.top()) {
                    ok = !target.absolute().toString().equals(folder);
                }
                if (ok) {
                    e.acceptTransferModes(TransferMode.MOVE);
                    e.consume();
                }
            });
            setOnDragDropped(e -> {
                Item target = getItem();
                String file = dragged(e, DRAG_FILE);
                String folder = dragged(e, DRAG_FOLDER);
                if (target == null) return;
                e.setDropCompleted(true);
                e.consume();
                if (file != null && target.folder()) {
                    Platform.runLater(() -> moveInto(Path.of(file), target, () -> { }));
                } else if (folder != null && target.top()) {
                    Platform.runLater(() -> moveRootBefore(folder, target.absolute().toString()));
                }
            });
        }

        private String dragged(DragEvent e, String prefix) {
            if (!e.getDragboard().hasString()) return null;
            String s = e.getDragboard().getString();
            return s.startsWith(prefix) ? s.substring(prefix.length()) : null;
        }

        @Override
        protected void updateItem(Item v, boolean empty) {
            super.updateItem(v, empty);
            getStyleClass().removeAll("folders-folder", "folders-top", "folders-top-first", "folders-cut", "folders-open");
            setGraphic(null);
            if (empty || v == null) {
                setText(null);
                setTooltip(null);
                return;
            }
            boolean missing = v.top() && !v.tree().exists();
            setText(v.folder() ? v.name() + "/" + (missing ? " (missing)" : "") : v.name());
            setTooltip(new Tooltip(v.absolute().toString()));
            if (v.folder()) getStyleClass().add("folders-folder");
            if (cutting && v.absolute().equals(copied)) getStyleClass().add("folders-cut");
            if (!v.folder() && v.absolute().normalize().equals(activeFile())) getStyleClass().add("folders-open");
            if (v.top()) {
                // Each listed folder starts a section of its own, with a line above all but the first.
                boolean first = getTreeItem() != null && tree.getRoot().getChildren().indexOf(getTreeItem()) == 0;
                getStyleClass().add(first ? "folders-top-first" : "folders-top");
                List<Git.Worktree> wts = worktrees.getOrDefault(v.tree().root(), List.of());
                if (wts.size() > 1) setGraphic(worktreeButton(v.tree(), wts));
            }
        }

        /** ⑂ on a folder whose repository has several worktrees: a menu of them, to switch the folder to another. */
        private Node worktreeButton(FolderTree t, List<Git.Worktree> wts) {
            Button b = new Button("⑂ " + wts.size());
            b.getStyleClass().add("worktree-button");
            Ui.withTip(b, "This repository has " + wts.size() + " worktrees: switch this folder to another");
            ContextMenu menu = new ContextMenu();
            for (Git.Worktree w : wts) {
                boolean here = w.path().toAbsolutePath().normalize().equals(t.root());
                MenuItem item = new MenuItem((here ? "● " : "   ") + (w.branch().isBlank() ? "(detached)" : w.branch())
                        + "   " + w.path());
                item.setDisable(here);
                item.setOnAction(e -> switchWorktree(t, w.path()));
                menu.getItems().add(item);
            }
            b.setOnAction(e -> menu.show(b, javafx.geometry.Side.BOTTOM, 0, 0));
            return b;
        }
    }
}
