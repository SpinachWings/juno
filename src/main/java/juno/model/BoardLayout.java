package juno.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Which pane is where (design §7.1): rows of panes, top to bottom, each row left to right. A row's height is shared by
 * all its panes; widths are per pane. Sizes are divider positions (0–1), as JavaFX's split panes keep them. Juno's pane
 * is always somewhere. Hidden agents remember their row, so showing one puts it back there. Plain data, saved as JSON.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public final class BoardLayout {
    /** Juno's pane: always on the board. */
    public static final String JUNO = "juno";

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class Row {
        public List<String> panes = new ArrayList<>();
        /** Divider positions between the panes (one fewer than panes); empty = equal widths. */
        public List<Double> dividers = new ArrayList<>();

        public Row() {}

        Row(String pane) {
            panes.add(pane);
        }
    }

    public List<Row> rows = new ArrayList<>(List.of(new Row(JUNO)));
    /** Divider positions between the rows (one fewer than rows); empty = equal heights. */
    public List<Double> rowDividers = new ArrayList<>();
    /** Hidden agents and the row they were in. */
    public Map<String, Integer> hidden = new LinkedHashMap<>();

    /** Ids of the panes shown, in reading order. */
    public List<String> shownIds() {
        List<String> out = new ArrayList<>();
        for (Row r : rows) out.addAll(r.panes);
        return out;
    }

    public boolean shown(String id) {
        return rowOf(id) >= 0;
    }

    public boolean isHidden(String id) {
        return hidden.containsKey(id);
    }

    int rowOf(String id) {
        for (int i = 0; i < rows.size(); i++) if (rows.get(i).panes.contains(id)) return i;
        return -1;
    }

    /** Puts {@code newId} right of {@code target}, in its row. */
    public void addRight(String target, String newId) {
        hidden.remove(newId);
        int r = rowOf(target);
        if (r < 0) r = rows.size() - 1;
        Row row = rows.get(r);
        int at = row.panes.indexOf(target);
        row.panes.add(at < 0 ? row.panes.size() : at + 1, newId);
        row.dividers = new ArrayList<>();
    }

    /** Puts {@code newId} in a new row below {@code target}'s row. */
    public void addBelow(String target, String newId) {
        hidden.remove(newId);
        int r = rowOf(target);
        rows.add(r < 0 ? rows.size() : r + 1, new Row(newId));
        rowDividers = new ArrayList<>();
    }

    /** Whether {@code id} may be hidden: anyone, Juno too, except the last pane shown (the board is never empty). */
    public boolean canHide(String id) {
        return shown(id) && shownIds().size() > 1;
    }

    /** Hides an agent (or Juno): it keeps running, its neighbours take the space. */
    public void hide(String id) {
        if (!canHide(id)) return;
        int r = rowOf(id);
        remove(id);
        hidden.put(id, r);
    }

    /** Takes a pane off the board altogether (the agent was archived). */
    public void remove(String id) {
        hidden.remove(id);
        int r = rowOf(id);
        if (r < 0) return;
        Row row = rows.get(r);
        row.panes.remove(id);
        row.dividers = new ArrayList<>();
        if (row.panes.isEmpty()) {
            rows.remove(r);
            rowDividers = new ArrayList<>();
        }
        if (rows.isEmpty() && !id.equals(JUNO)) { // the last pane shown went while Juno was hidden: she comes back
            hidden.remove(JUNO);
            rows.add(new Row(JUNO));
        }
    }

    /** Shows a hidden (or new) agent again: back in the row it was in, at its end. */
    public void show(String id) {
        if (shown(id)) return;
        Integer r = hidden.remove(id);
        int at = r == null ? rows.size() - 1 : Math.min(r, rows.size() - 1);
        Row row = rows.get(at);
        row.panes.add(id);
        row.dividers = new ArrayList<>();
    }

    /** Swaps two panes (dragging one top bar onto another). */
    public void swap(String a, String b) {
        int ra = rowOf(a), rb = rowOf(b);
        if (ra < 0 || rb < 0 || a.equals(b)) return;
        List<String> la = rows.get(ra).panes, lb = rows.get(rb).panes;
        int ia = la.indexOf(a), ib = lb.indexOf(b);
        la.set(ia, b);
        lb.set(ib, a);
    }

    /**
     * Makes the layout match the agents that exist: unknown panes go, Juno is shown unless the user hid her (and
     * always when nothing else is), and agents nobody placed (e.g. made while the window was closed) are added at the
     * end of the last row.
     */
    public void reconcile(Collection<String> agentIds) {
        for (Row row : rows) {
            int before = row.panes.size();
            row.panes.removeIf(id -> !id.equals(JUNO) && !agentIds.contains(id));
            if (row.panes.size() != before) row.dividers = new ArrayList<>();
        }
        int rowsBefore = rows.size();
        rows.removeIf(r -> r.panes.isEmpty());
        if (rows.size() != rowsBefore) rowDividers = new ArrayList<>();
        hidden.keySet().removeIf(id -> !id.equals(JUNO) && !agentIds.contains(id));
        if (rows.isEmpty()) {
            hidden.remove(JUNO);
            rows.add(new Row(JUNO));
        }
        if (!shown(JUNO) && !isHidden(JUNO)) rows.get(0).panes.add(0, JUNO);
        for (String id : agentIds) if (!shown(id) && !isHidden(id)) show(id);
        for (Row r : rows) if (r.dividers.size() != r.panes.size() - 1) r.dividers = new ArrayList<>();
        if (rowDividers.size() != rows.size() - 1) rowDividers = new ArrayList<>();
    }
}
