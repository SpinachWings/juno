package juno.ui.board;

import juno.app.AppContext;
import juno.model.Agent;
import juno.model.BoardLayout;
import juno.runtime.AgentRuntime;
import juno.store.LayoutStore;
import juno.ui.pane.AgentEditor;
import juno.ui.pane.AgentPane;
import juno.ui.pane.PaneHost;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.geometry.Orientation;
import javafx.scene.Node;
import javafx.scene.control.Label;
import javafx.scene.control.SplitPane;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.DragEvent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.StackPane;
import javafx.util.Duration;

/**
 * The board (design §7.1): rows of panes. Dragging the divider between two rows resizes the whole rows; dragging the
 * one between two panes of a row resizes just those. Panes are added to the right or below with the agent editor,
 * swapped by dragging a top bar, hidden by closing, maximised to fill the board, and the layout is saved after every
 * change.
 */
public final class BoardView implements PaneHost {
    private static final String DRAG = "juno-pane:";

    private final AppContext ctx;
    private final LayoutStore store;
    private final BoardLayout layout;
    private final StackPane root = new StackPane();
    private final Map<String, AgentPane> panes = new HashMap<>();
    private final List<Runnable> listeners = new ArrayList<>();
    private final List<SplitPane> splits = new ArrayList<>();
    private final PauseTransition saveSizes = new PauseTransition(Duration.millis(400));
    private String maximised;
    /** The agent whose pane is shown beside the files right now; its board cell says so instead. */
    private String borrowed;
    private Runnable showRequested = () -> {};
    private String lastUsed = BoardLayout.JUNO;
    private AgentPane current;
    private boolean building;

    public BoardView(AppContext ctx) {
        this.ctx = ctx;
        this.store = new LayoutStore(ctx.home);
        this.layout = store.load();
        root.getStyleClass().add("board");
        root.addEventHandler(KeyEvent.KEY_PRESSED, e -> {
            if (e.getCode() == KeyCode.ESCAPE && maximised != null && !e.isConsumed()) {
                e.consume();
                toggleMaximise(maximised);
            }
        });
        saveSizes.setOnFinished(e -> captureSizes());
        pane(ctx.runtime.juno()); // Juno's pane: on the board unless hidden, movable, never archived (design §3)
        layout.reconcile(ids());
        ctx.runtime.addListener(new AgentRuntime.Listener() {
            @Override public void agentsChanged() {
                Platform.runLater(BoardView.this::agentsChanged);
            }
        });
        rebuild();
        persist();
    }

    public StackPane root() {
        return root;
    }

    public BoardLayout layout() {
        return layout;
    }

    /** The pane of the agent last shown or used. */
    public AgentPane currentPane() {
        return current;
    }

    public AgentPane paneOf(Agent a) {
        return a == null ? null : panes.get(a.id);
    }

    /** What to do before the board is asked to show an agent (the main window switches back from the Folders view). */
    public void onShowRequested(Runnable r) {
        showRequested = r;
    }

    /** Lends the agent's pane to the Folders view (design §9); returns it, or null if that agent is gone. */
    public AgentPane borrow(Agent a) {
        if (a == null || ctx.runtime.live(a.id) == null) return null;
        String before = borrowed;
        borrowed = a.id;
        if (a.id.equals(maximised)) maximised = null;
        AgentPane p = pane(a);
        rebuild();
        if (before != null && !before.equals(a.id) && panes.containsKey(before)) panes.get(before).setEmbedded(false);
        p.setEmbedded(true);
        return p;
    }

    /** Takes the lent pane back into its cell. */
    public void release() {
        if (borrowed == null) return;
        String id = borrowed;
        borrowed = null;
        rebuild();
        if (panes.containsKey(id)) panes.get(id).setEmbedded(false);
    }

    /** Called after every change of what is shown (the agent list refreshes from it). */
    public void onChanged(Runnable r) {
        listeners.add(r);
    }

    public boolean isShown(String agentId) {
        return layout.shown(agentId);
    }

    /** False for the last pane on the board: it can't be hidden. */
    public boolean canHide(String agentId) {
        return layout.canHide(agentId);
    }

    private List<String> ids() {
        return ctx.runtime.agents().stream().map(a -> a.id).toList();
    }

    private void agentsChanged() {
        layout.reconcile(ids());
        panes.entrySet().removeIf(e -> {
            if (ctx.runtime.live(e.getKey()) != null) return false;
            e.getValue().dispose();
            return true;
        });
        rebuild();
        persist();
    }

    // ---------------------------------------------------------------- showing and hiding

    /** Shows the agent's pane (back where it was if hidden) and focuses its input. */
    public void showAgent(Agent a) {
        showRequested.run();
        if (maximised != null && !maximised.equals(a.id)) maximised = null;
        if (!layout.shown(a.id)) layout.show(a.id);
        AgentPane p = pane(a);
        current = p;
        lastUsed = a.id;
        rebuild();
        persist();
        Platform.runLater(p::focusInput);
    }

    @Override
    public void hide(String id) {
        if (!layout.canHide(id)) {
            Agent a = id.equals(BoardLayout.JUNO) ? ctx.runtime.juno() : null;
            for (Agent x : ctx.runtime.agents()) if (x.id.equals(id)) a = x;
            if (a != null) ctx.runtime.say(a, "The board always shows at least one pane.", "dim");
            return;
        }
        if (id.equals(maximised)) maximised = null;
        layout.hide(id);
        if (id.equals(lastUsed)) lastUsed = layout.shownIds().get(0);
        rebuild();
        persist();
    }

    @Override
    public void archived(Agent a) {
        layout.remove(a.id);
        AgentPane p = panes.remove(a.id);
        if (p != null) p.dispose();
        if (a.id.equals(maximised)) maximised = null;
        if (a.id.equals(borrowed)) borrowed = null;
        rebuild();
        persist();
    }

    // ---------------------------------------------------------------- adding agents

    /** ⇥ / ⤓ on a pane: a new agent (or a hidden one) to its right, or in a new row below it. */
    @Override
    public void split(String paneId, boolean right) {
        String target = layout.shown(paneId) ? paneId : layout.shownIds().get(0);
        AgentEditor.create(ctx, root.getScene() == null ? null : root.getScene().getWindow(), hiddenAgents())
                .ifPresent(a -> place(a, target, right));
    }

    /** + New agent: to the right of the pane you used last. */
    public void addAgent() {
        showRequested.run();
        split(layout.shown(lastUsed) ? lastUsed : layout.shownIds().get(0), true);
    }

    private void place(Agent a, String target, boolean right) {
        maximised = null;
        if (layout.shown(a.id)) layout.remove(a.id);
        if (right) layout.addRight(target, a.id);
        else layout.addBelow(target, a.id);
        current = pane(a);
        lastUsed = a.id;
        rebuild();
        persist();
        Platform.runLater(current::focusInput);
    }

    private List<Agent> hiddenAgents() {
        return ctx.runtime.agents().stream().filter(a -> layout.isHidden(a.id)).toList();
    }

    // ---------------------------------------------------------------- maximise, swap

    @Override
    public void toggleMaximise(String id) {
        maximised = id.equals(maximised) ? null : id;
        rebuild();
    }

    @Override
    public boolean maximised(String id) {
        return id.equals(maximised);
    }

    @Override
    public void used(String id) {
        lastUsed = id;
        AgentPane p = panes.get(id);
        if (p != null) current = p;
    }

    public void swap(String a, String b) {
        layout.swap(a, b);
        rebuild();
        persist();
    }

    private void wireDrag(String id, Node bar, Node cell) {
        bar.setOnDragDetected(e -> {
            var db = bar.startDragAndDrop(TransferMode.MOVE);
            ClipboardContent cc = new ClipboardContent();
            cc.putString(DRAG + id);
            db.setContent(cc);
            e.consume();
        });
        cell.addEventFilter(DragEvent.DRAG_OVER, e -> {
            String from = dragged(e);
            if (from != null && !from.equals(id)) {
                e.acceptTransferModes(TransferMode.MOVE);
                if (!cell.getStyleClass().contains("drop-target")) cell.getStyleClass().add("drop-target");
                e.consume();
            }
        });
        cell.addEventFilter(DragEvent.DRAG_EXITED, e -> cell.getStyleClass().remove("drop-target"));
        cell.addEventFilter(DragEvent.DRAG_DROPPED, e -> {
            String from = dragged(e);
            cell.getStyleClass().remove("drop-target");
            if (from != null && !from.equals(id)) {
                swap(from, id);
                e.setDropCompleted(true);
                e.consume();
            }
        });
    }

    private static String dragged(DragEvent e) {
        if (!e.getDragboard().hasString()) return null;
        String s = e.getDragboard().getString();
        return s.startsWith(DRAG) ? s.substring(DRAG.length()) : null;
    }

    // ---------------------------------------------------------------- building

    private AgentPane pane(Agent a) {
        return panes.computeIfAbsent(a.id, id -> {
            AgentPane p = new AgentPane(ctx, a, this);
            wireDrag(id, p.topBar(), p.root());
            return p;
        });
    }

    private Node cell(String id) {
        Agent a = id.equals(BoardLayout.JUNO) ? ctx.runtime.juno()
                : ctx.runtime.agents().stream().filter(x -> x.id.equals(id)).findFirst().orElse(null);
        if (a == null) return new StackPane();
        if (id.equals(borrowed)) {
            Label l = new Label(a.name + " is beside your files.\nSwitch back to the board to see it here.");
            l.getStyleClass().add("dim");
            StackPane holder = new StackPane(l);
            holder.getStyleClass().add("borrowed-cell");
            return holder;
        }
        return pane(a).root();
    }

    private void rebuild() {
        building = true;
        for (SplitPane s : splits) s.getItems().clear(); // lets the panes move to their new place
        splits.clear();
        if (maximised != null && layout.shown(maximised)) {
            StackPane full = new StackPane(cell(maximised));
            full.getStyleClass().add("board-maximised");
            root.getChildren().setAll(full);
        } else {
            maximised = null;
            SplitPane rows = new SplitPane();
            rows.setOrientation(Orientation.VERTICAL);
            rows.getStyleClass().add("board-rows");
            for (BoardLayout.Row row : layout.rows) {
                SplitPane r = new SplitPane();
                r.getStyleClass().add("board-row");
                for (String id : row.panes) r.getItems().add(cell(id));
                positions(r, row.dividers);
                watch(r);
                splits.add(r);
                rows.getItems().add(r);
            }
            positions(rows, layout.rowDividers);
            watch(rows);
            splits.add(0, rows);
            root.getChildren().setAll(rows);
        }
        building = false;
        for (AgentPane p : panes.values()) p.refreshNow();
        listeners.forEach(Runnable::run);
    }

    private static void positions(SplitPane s, List<Double> saved) {
        int n = s.getItems().size() - 1;
        double[] p = new double[Math.max(0, n)];
        for (int i = 0; i < p.length; i++) p[i] = saved.size() == n ? saved.get(i) : (i + 1.0) / (n + 1);
        s.setDividerPositions(p);
    }

    /** A divider the user drags: the new sizes are saved a moment after it stops. */
    private void watch(SplitPane s) {
        for (SplitPane.Divider d : s.getDividers()) {
            d.positionProperty().addListener((o, a, b) -> {
                if (!building) saveSizes.playFromStart();
            });
        }
    }

    private void captureSizes() {
        if (splits.isEmpty() || maximised != null) return;
        SplitPane rows = splits.get(0);
        layout.rowDividers = new ArrayList<>();
        for (double p : rows.getDividerPositions()) layout.rowDividers.add(p);
        for (int i = 0; i < layout.rows.size() && i + 1 < splits.size(); i++) {
            List<Double> d = new ArrayList<>();
            for (double p : splits.get(i + 1).getDividerPositions()) d.add(p);
            layout.rows.get(i).dividers = d;
        }
        persist();
    }

    private void persist() {
        store.save(layout);
    }
}
