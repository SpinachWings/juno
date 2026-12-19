package juno.ui.pane;

import juno.provider.AgentEvent;
import juno.ui.Ui;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.scene.Cursor;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.MenuItem;
import javafx.util.Duration;
import org.fxmisc.flowless.VirtualizedScrollPane;
import org.fxmisc.richtext.StyleClassedTextArea;
import org.fxmisc.richtext.model.StyleSpansBuilder;

/**
 * The rendered output of one agent (design §7.3): one read-only rich text area, so selection drags across blocks and
 * copies as plain text. Toggles and copy buttons are clickable ranges. Only the blocks from the first changed one
 * onwards are re-rendered, so a selection higher up survives new output.
 */
public final class OutputView {
    private record Action(int start, int end, Runnable run) {}

    private record Tip(int start, int end, String text) {}

    private final StyleClassedTextArea area = new StyleClassedTextArea();
    private final VirtualizedScrollPane<StyleClassedTextArea> scroll = new VirtualizedScrollPane<>(area);
    private final OutputModel model;
    private final List<Integer> offsets = new ArrayList<>();
    private final List<Integer> paragraphs = new ArrayList<>();
    private final List<Action> actions = new ArrayList<>();
    private final List<Tip> tips = new ArrayList<>();
    private final javafx.scene.control.Tooltip tipPopup = new javafx.scene.control.Tooltip();
    private final PauseTransition throttle = new PauseTransition(Duration.millis(60));
    private boolean scheduled;
    /** Whether new output keeps the view at the bottom. Changed only by the user's own scrolling (design §7.3). */
    private boolean follow = true;
    private Runnable onUserScroll = () -> {};

    /** {@code folder} gives the agent's working folder, so paths inside it are shown relative to it. */
    public OutputView(java.util.function.Supplier<String> folder) {
        model = new OutputModel(folder, this::requestRender);
        // Indentation (sub-agents, block bodies) as a paragraph graphic: wrapped lines stay indented, copies stay clean.
        area.setParagraphGraphicFactory(i -> {
            int depth = 0;
            if (i < area.getParagraphs().size()) {
                for (String c : area.getParagraph(i).getParagraphStyle()) {
                    if (c.startsWith("ind")) depth = c.charAt(3) - '0';
                }
            }
            javafx.scene.layout.HBox box = new javafx.scene.layout.HBox();
            for (int d = 0; d < depth; d++) {
                javafx.scene.layout.Region r = new javafx.scene.layout.Region();
                r.getStyleClass().add("indent-guide");
                r.setMinWidth(16);
                r.setPrefWidth(16);
                box.getChildren().add(r);
            }
            return box;
        });
        area.setEditable(false);
        area.setWrapText(true);
        area.getStyleClass().add("output");
        scroll.getStyleClass().add("output-scroll");
        throttle.setOnFinished(e -> render());
        area.setOnMouseClicked(e -> {
            if (!e.isStillSincePress() || e.getClickCount() != 1) return;
            Action a = actionAt(e.getX(), e.getY());
            if (a != null) {
                area.deselect();
                a.run().run();
            }
        });
        tipPopup.setWrapText(true);
        tipPopup.setMaxWidth(560);
        area.setMouseOverTextDelay(java.time.Duration.ofMillis(400));
        area.addEventHandler(org.fxmisc.richtext.event.MouseOverTextEvent.MOUSE_OVER_TEXT_BEGIN, e -> {
            int i = e.getCharacterIndex();
            for (Tip t : tips) {
                if (i >= t.start() && i < t.end()) {
                    tipPopup.setText(t.text());
                    tipPopup.show(area, e.getScreenPosition().getX() + 8, e.getScreenPosition().getY() + 12);
                    return;
                }
            }
        });
        area.addEventHandler(org.fxmisc.richtext.event.MouseOverTextEvent.MOUSE_OVER_TEXT_END, e -> tipPopup.hide());
        area.setOnMouseMoved(e -> area.setCursor(actionAt(e.getX(), e.getY()) != null ? Cursor.HAND : Cursor.TEXT));
        area.addEventHandler(javafx.scene.input.ScrollEvent.SCROLL, e -> onUserScroll.run());
        // Wheel, scroll bar, keys or a selection drag: once the scroll has happened, follow again only at the bottom.
        for (var type : List.of(javafx.scene.input.ScrollEvent.SCROLL, javafx.scene.input.MouseEvent.MOUSE_DRAGGED,
                javafx.scene.input.MouseEvent.MOUSE_RELEASED, javafx.scene.input.KeyEvent.KEY_PRESSED)) {
            scroll.addEventFilter(type, e -> Platform.runLater(() -> follow = atBottom()));
        }
        MenuItem copy = new MenuItem("Copy");
        copy.setOnAction(e -> area.copy());
        MenuItem copyAll = new MenuItem("Copy all");
        copyAll.setOnAction(e -> Ui.copy(area.getText()));
        MenuItem selectAll = new MenuItem("Select all");
        selectAll.setOnAction(e -> area.selectAll());
        area.setContextMenu(new ContextMenu(copy, copyAll, selectAll));
    }

    public javafx.scene.Node node() {
        return scroll;
    }

    public void onUserScroll(Runnable r) {
        onUserScroll = r;
    }

    /** Called on the FX thread. */
    public void add(AgentEvent e) {
        model.add(e);
        requestRender();
    }

    public void addAll(List<AgentEvent> events) {
        for (AgentEvent e : events) model.add(e);
        requestRender();
    }

    /** /clear: empties the pane (the journal and log are kept). */
    public void clear() {
        model.clear();
        requestRender();
    }

    public String text() {
        return area.getText();
    }

    private void requestRender() {
        if (scheduled) return;
        scheduled = true;
        throttle.playFromStart();
    }

    private Action actionAt(double x, double y) {
        var hit = area.hit(x, y);
        var idx = hit.getCharacterIndex();
        if (idx.isEmpty()) return null;
        int i = idx.getAsInt();
        for (Action a : actions) if (i >= a.start() && i < a.end()) return a;
        return null;
    }

    void render() {
        scheduled = false;
        int from = model.takeDirty();
        if (from < 0) return;
        // Where the user is reading, as a block and a line in it, so it stays on screen whatever changes above it.
        int anchorBlock = -1, anchorLine = 0;
        double anchorOffset = 0;
        var flow = flow();
        if (!follow && flow != null && !area.getVisibleParagraphs().isEmpty()) {
            int top = area.visibleParToAllParIndex(0);
            javafx.geometry.Bounds b = area.getVisibleParagraphBoundsOnScreen(0);
            javafx.geometry.Bounds v = flow.localToScreen(flow.getBoundsInLocal());
            for (int i = 0; i < paragraphs.size() && paragraphs.get(i) <= top; i++) anchorBlock = i;
            if (anchorBlock >= 0 && b != null && v != null) {
                anchorLine = top - paragraphs.get(anchorBlock);
                // Whole pixels: a fractional offset crept up half a pixel with every update once lines had padding.
                anchorOffset = Math.round(b.getMinY() - v.getMinY());
            } else {
                anchorBlock = -1;
            }
        }
        int start = from < offsets.size() ? offsets.get(from) : area.getLength();
        int par = from < paragraphs.size() ? paragraphs.get(from) : Math.max(0, area.getParagraphs().size() - 1);
        if (from >= offsets.size()) {
            // Appending: the area's text ends with a newline, so the new text starts at the last (empty) paragraph.
            start = area.getLength();
        }
        while (offsets.size() > from) offsets.remove(offsets.size() - 1);
        while (paragraphs.size() > from) paragraphs.remove(paragraphs.size() - 1);
        final int s0 = start;
        actions.removeIf(a -> a.start() >= s0);
        tips.removeIf(t -> t.start() >= s0);

        StyledDoc doc = new StyledDoc();
        for (int i = from; i < model.blocks.size(); i++) {
            offsets.add(start + doc.length());
            paragraphs.add(par + doc.lineStyles.size());
            model.blocks.get(i).render(doc, 0);
        }
        // Only the part that changed is replaced, not what is the same before and after it: replacing paragraphs that
        // are on screen makes the view jump to where the replacement starts.
        String now = area.getText(start, area.getLength());
        String next = doc.text.toString();
        int same = 0;
        int max = Math.min(now.length(), next.length());
        while (same < max && now.charAt(same) == next.charAt(same)) same++;
        int tail = 0;
        while (tail < max - same && now.charAt(now.length() - 1 - tail) == next.charAt(next.length() - 1 - tail)) tail++;
        if (same < now.length() - tail || same < next.length() - tail) {
            area.replaceText(start + same, start + now.length() - tail, next.substring(same, next.length() - tail));
        }
        if (doc.length() > 0) area.setStyleSpans(start, spans(doc));
        for (int i = 0; i < doc.lineStyles.size(); i++) {
            int p = par + i;
            if (p < area.getParagraphs().size()) area.setParagraphStyle(p, doc.lineStyles.get(i));
        }
        // The empty last paragraph after the final newline keeps whatever style was there before.
        int last = area.getParagraphs().size() - 1;
        if (last >= 0 && area.getParagraph(last).length() == 0) area.setParagraphStyle(last, Collections.emptyList());
        for (StyledDoc.Action a : doc.actions) actions.add(new Action(a.start() + start, a.end() + start, a.run()));
        for (StyledDoc.Tip t : doc.tips) tips.add(new Tip(t.start() + start, t.end() + start, t.text()));
        if (follow) {
            scrollToEnd();
            // Wrapped lines get their real heights at layout, so the bottom is set again once that has happened.
            Platform.runLater(() -> {
                if (follow) scrollToEnd();
            });
        } else if (anchorBlock >= 0 && anchorBlock < paragraphs.size()) {
            int first = paragraphs.get(anchorBlock);
            int end = anchorBlock + 1 < paragraphs.size() ? paragraphs.get(anchorBlock + 1) : area.getParagraphs().size();
            int p = Math.max(first, Math.min(first + anchorLine, end - 1));
            flow.showAtOffset(Math.min(p, area.getParagraphs().size() - 1), anchorOffset);
        }
    }

    /**
     * The area's own virtual flow (RichTextFX keeps it private): it can put a paragraph at an exact pixel offset, which
     * the area's public methods can't. Null if that ever changes.
     */
    private org.fxmisc.flowless.VirtualFlow<?, ?> flow() {
        try {
            var f = org.fxmisc.richtext.GenericStyledArea.class.getDeclaredField("virtualFlow");
            f.setAccessible(true);
            return (org.fxmisc.flowless.VirtualFlow<?, ?>) f.get(area);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static org.fxmisc.richtext.model.StyleSpans<Collection<String>> spans(StyledDoc doc) {
        StyleSpansBuilder<Collection<String>> b = new StyleSpansBuilder<>();
        int pos = 0;
        for (StyledDoc.Span s : doc.spans) {
            if (s.start() > pos) b.add(Collections.emptyList(), s.start() - pos);
            b.add(s.styles(), s.end() - s.start());
            pos = s.end();
        }
        if (pos < doc.length()) b.add(Collections.emptyList(), doc.length() - pos);
        return b.create();
    }

    /** Whether the last line is on screen (the text ends with a newline, so the last paragraph is empty). */
    private boolean atBottom() {
        var visible = area.getVisibleParagraphs();
        if (visible.isEmpty()) return true;
        int n = area.getParagraphs().size();
        int last = area.visibleParToAllParIndex(visible.size() - 1);
        if (last >= n - 1) return true;
        if (last < n - 2) return false;
        javafx.geometry.Bounds b = area.getVisibleParagraphBoundsOnScreen(visible.size() - 1);
        javafx.geometry.Bounds a = area.localToScreen(area.getBoundsInLocal());
        return b == null || a == null || b.getMaxY() <= a.getMaxY() + 24;
    }

    /** Back to the bottom, following new output again. */
    public void scrollToEnd() {
        follow = true;
        int last = area.getParagraphs().size() - 1;
        if (last >= 0) area.showParagraphAtBottom(last);
    }
}
