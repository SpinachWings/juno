package juno.ui.prs;

import juno.app.AppContext;
import juno.model.Agent;
import juno.runtime.AgentRuntime;
import juno.ui.Ui;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;

/**
 * The Archived tab (design §7.6): agents taken off the board with their conversation, newest first. Restore puts one
 * back on the board; Delete removes it for good, and can also remove Claude Code's transcript of its conversation.
 */
public final class ArchiveView {
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMM HH:mm");

    private final AppContext ctx;
    private final ScrollPane root = new ScrollPane();
    private final VBox list = new VBox(8);

    public ArchiveView(AppContext ctx) {
        this.ctx = ctx;
        list.setPadding(new Insets(12));
        root.setContent(list);
        root.setFitToWidth(true);
        root.getStyleClass().add("options-panel");
        ctx.runtime.addListener(new AgentRuntime.Listener() {
            @Override public void archiveChanged() {
                Platform.runLater(ArchiveView.this::refresh);
            }
        });
        refresh();
    }

    public Node root() {
        return root;
    }

    public int count() {
        return ctx.runtime.archived().size();
    }

    public void refresh() {
        list.getChildren().setAll(Ui.heading("Archived agents"),
                Ui.dim("Agents you archived, with their conversation. Restore one to put it back on the board."));
        List<Agent> all = ctx.runtime.archived();
        if (all.isEmpty()) list.getChildren().add(Ui.dim("Nothing archived. ⋯ → Archive agent on a pane puts it here."));
        for (Agent a : all) list.getChildren().add(card(a));
    }

    private Node card(Agent a) {
        Label name = new Label(a.name);
        name.getStyleClass().add("subheading");
        name.setStyle("-fx-text-fill: " + a.colour + ";");
        Label when = Ui.dim("archived " + WHEN.format(Instant.ofEpochMilli(a.archivedAt).atZone(ZoneId.systemDefault())));
        HBox head = new HBox(10, name, Ui.grow(), when);
        head.setAlignment(Pos.CENTER_LEFT);
        Label folders = Ui.dim(a.folders.isEmpty() ? "no folder" : String.join("  ·  ", a.folders));
        Label last = new Label(ctx.runtime.lastReply(a).strip().replaceAll("\\s+", " "));
        last.setMaxHeight(48);
        last.setWrapText(true);
        Button restore = Ui.primary("Restore", () -> {
            String err = ctx.runtime.restore(a.id);
            if (err != null) Ui.error(root.getScene().getWindow(), "Restore", err);
        });
        Button delete = Ui.button("Delete…", () -> delete(a));
        delete.getStyleClass().add("danger");
        HBox buttons = new HBox(8, restore, Ui.grow(), delete);
        VBox card = new VBox(4, head, folders, last, buttons);
        card.getStyleClass().add("inbox-item");
        return card;
    }

    private void delete(Agent a) {
        var w = root.getScene().getWindow();
        if (!Ui.confirm(w, "Delete " + a.name, "Delete " + a.name + " for good? Its conversation in Juno goes; its folders "
                + "are untouched.", "Delete")) return;
        boolean transcripts = Ui.confirm(w, "Claude Code's transcript", "Also delete Claude Code's own transcript of "
                + a.name + "'s last conversation?", "Delete it too");
        String err = ctx.runtime.deleteArchived(a.id, transcripts);
        if (err != null) Ui.error(w, "Delete", err);
    }
}
