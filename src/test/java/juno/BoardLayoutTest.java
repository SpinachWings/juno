package juno;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import juno.model.BoardLayout;
import juno.store.Json;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The board's rows (design §7.1). */
class BoardLayoutTest {
    @Test
    void addRightJoinsTheRowAndAddBelowStartsARow() {
        BoardLayout l = new BoardLayout();
        l.addRight(BoardLayout.JUNO, "a");
        l.addRight(BoardLayout.JUNO, "b");
        assertEquals(List.of(BoardLayout.JUNO, "b", "a"), l.rows.get(0).panes);
        l.addBelow("b", "c");
        assertEquals(2, l.rows.size());
        assertEquals(List.of("c"), l.rows.get(1).panes);
        l.addBelow(BoardLayout.JUNO, "d");
        assertEquals(List.of("d"), l.rows.get(1).panes, "below the row of the pane it was asked from");
        assertEquals(List.of(BoardLayout.JUNO, "b", "a", "d", "c"), l.shownIds());
    }

    @Test
    void hidingKeepsTheRowAndShowingPutsItBack() {
        BoardLayout l = new BoardLayout();
        l.addBelow(BoardLayout.JUNO, "a");
        l.addRight("a", "b");
        l.hide("a");
        assertTrue(l.isHidden("a"));
        assertFalse(l.shown("a"));
        l.show("a");
        assertEquals(List.of("b", "a"), l.rows.get(1).panes);
        l.hide(BoardLayout.JUNO);
        assertTrue(l.shown(BoardLayout.JUNO), "Juno can't be hidden");
    }

    @Test
    void anEmptiedRowGoesAndSwapWorksAcrossRows() {
        BoardLayout l = new BoardLayout();
        l.addBelow(BoardLayout.JUNO, "a");
        l.addRight(BoardLayout.JUNO, "b");
        l.swap("a", "b");
        assertEquals(List.of(BoardLayout.JUNO, "a"), l.rows.get(0).panes);
        assertEquals(List.of("b"), l.rows.get(1).panes);
        l.remove("b");
        assertEquals(1, l.rows.size());
    }

    @Test
    void reconcileDropsTheUnknownAndPlacesTheNew() {
        BoardLayout l = new BoardLayout();
        l.addRight(BoardLayout.JUNO, "gone");
        l.rows.get(0).dividers.add(0.3);
        l.reconcile(List.of("new"));
        assertEquals(List.of(BoardLayout.JUNO, "new"), l.shownIds());
        assertTrue(l.rows.get(0).dividers.isEmpty(), "sizes for a different set of panes are dropped");
    }

    @Test
    void sizesSurviveJson() throws Exception {
        BoardLayout l = new BoardLayout();
        l.addRight(BoardLayout.JUNO, "a");
        l.addBelow("a", "b");
        l.rows.get(0).dividers = List.of(0.4);
        l.rowDividers = List.of(0.7);
        l.hide("b");
        BoardLayout back = Json.MAPPER.readValue(Json.MAPPER.writeValueAsBytes(l), BoardLayout.class);
        assertEquals(List.of(0.4), back.rows.get(0).dividers);
        assertEquals(l.shownIds(), back.shownIds());
        assertTrue(back.isHidden("b"));
    }
}
