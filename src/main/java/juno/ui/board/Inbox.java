package juno.ui.board;

import juno.app.AppContext;
import juno.model.Agent;
import juno.runtime.AgentRuntime;
import juno.runtime.LiveAgent;
import juno.ui.Ui;
import java.util.ArrayList;
import java.util.List;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Popup;

/**
 * The inbox (design §7.2): permission requests, failures and interruptions, each with the agent, a one-line summary
 * and its answer
 * buttons. Items come from the agents' state, so they vanish when answered anywhere.
 */
public final class Inbox {
    /** One thing waiting on the user. */
    record Item(Agent agent, String reason, String summary, List<Button> buttons) {}

    private final AppContext ctx;
    private final BoardView board;
    private final Button button = new Button("Inbox");
    private final Popup popup = new Popup();
    private final VBox content = new VBox(6);
    private boolean refreshQueued;

    public Inbox(AppContext ctx, BoardView board) {
        this.ctx = ctx;
        this.board = board;
        button.setOnAction(e -> toggle());
        ScrollPane sp = new ScrollPane(content);
        sp.setFitToWidth(true);
        sp.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        sp.setPrefViewportWidth(520);
        sp.setMaxHeight(460);
        sp.setPrefViewportHeight(300);
        VBox frame = new VBox(sp);
        frame.getStyleClass().add("inbox-popup");
        frame.getStylesheets().setAll(juno.ui.Theme.class.getResource("/juno/ui/juno.css").toExternalForm());
        popup.getContent().add(frame);
        Ui.truncationTips(frame);
        popup.setAutoHide(true);
        content.setPadding(new Insets(10));
        ctx.runtime.addListener(new AgentRuntime.Listener() {
            @Override public void changed(Agent a) { later(); }
            @Override public void agentsChanged() { later(); }
            @Override public void conversationChanged(Agent a) { later(); }
            @Override public void event(Agent a, juno.provider.AgentEvent e) { /* permissions arrive as status changes */ }
        });
        refresh();
    }

    public Button button() {
        return button;
    }

    /** The items waiting now: permission requests, failures and interruptions (design §7.2). */
    List<Item> items() {
        List<Item> out = new ArrayList<>();
        for (Agent a : ctx.runtime.all()) {
            LiveAgent l = ctx.runtime.live(a.id);
            if (l == null || !a.status.needsUser()) continue;
            if (a.status == Agent.Status.PERMISSION) {
                List<LiveAgent.PendingPermission> perms = l.pendingPermissions();
                if (perms.isEmpty()) continue;
                LiveAgent.PendingPermission q = perms.stream().filter(LiveAgent.PendingPermission::question).findFirst()
                        .orElse(null);
                if (q != null) { // answered in the pane, where the choices are
                    String first = q.input.path("questions").path(0).path("question").asText("");
                    out.add(new Item(a, a.statusText(), "asks: " + first, List.of(go(a))));
                    continue;
                }
                LiveAgent.PendingPermission pp = perms.get(0);
                Button allow = Ui.primary("Allow once", () -> answer(a, pp, AgentRuntime.Answer.ALLOW_ONCE));
                Button deny = Ui.button("Deny", () -> answer(a, pp, AgentRuntime.Answer.DENY));
                deny.getStyleClass().add("danger");
                out.add(new Item(a, a.statusText(), "wants " + pp.tool + ": " + oneLine(pp), List.of(allow, deny, go(a))));
            } else {
                Button resume = Ui.primary("Resume", () -> {
                    String err = ctx.runtime.resume(a);
                    if (err != null) ctx.runtime.say(a, err, "warn");
                });
                out.add(new Item(a, a.statusText(), a.statusDetail, List.of(resume, go(a))));
            }
        }
        return out;
    }

    private static String oneLine(LiveAgent.PendingPermission pp) {
        String s = switch (pp.tool) {
            case "Bash" -> pp.input.path("command").asText();
            case "Edit", "Write", "MultiEdit", "Read" -> pp.input.path("file_path").asText();
            default -> pp.input.toString();
        };
        return s;
    }

    private Button go(Agent a) {
        return Ui.button("Go to pane", () -> {
            popup.hide();
            board.showAgent(a);
        });
    }

    private void answer(Agent a, LiveAgent.PendingPermission pp, AgentRuntime.Answer answer) {
        String err = ctx.runtime.answer(a, pp.id, answer, null);
        if (err != null) ctx.runtime.say(a, err, "warn");
    }

    private void toggle() {
        if (popup.isShowing()) {
            popup.hide();
            return;
        }
        refresh();
        var b = button.localToScreen(button.getBoundsInLocal());
        popup.show(button, Math.max(0, b.getMaxX() - 540), b.getMaxY() + 2);
    }

    public void open() {
        if (!popup.isShowing()) toggle();
    }

    private void later() {
        if (refreshQueued) return;
        refreshQueued = true;
        Platform.runLater(() -> {
            refreshQueued = false;
            refresh();
        });
    }

    private void refresh() {
        List<Item> items = items();
        button.setText("Inbox (" + items.size() + ")");
        button.getStyleClass().remove("inbox-busy");
        if (!items.isEmpty()) button.getStyleClass().add("inbox-busy");
        content.getChildren().clear();
        content.getChildren().add(Ui.subheading("Waiting on you"));
        if (items.isEmpty()) content.getChildren().add(Ui.dim("Nothing is waiting for you."));
        for (Item it : items) {
            Label who = new Label(it.agent().name);
            who.setStyle("-fx-text-fill: " + it.agent().colour + ";");
            Label why = new Label(it.reason());
            why.getStyleClass().add("warn");
            HBox head = new HBox(8, who, why);
            head.setAlignment(Pos.CENTER_LEFT);
            Label summary = Ui.dim(it.summary());
            summary.setWrapText(true);
            summary.setMaxHeight(48); // three lines; the rest is an ellipsis with the whole text in a tooltip
            HBox buttons = new HBox(8);
            buttons.setAlignment(Pos.CENTER_RIGHT);
            for (Button b : it.buttons()) {
                b.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
                buttons.getChildren().add(b);
            }
            VBox card = new VBox(4, head, summary, buttons);
            card.getStyleClass().add("inbox-item");
            HBox.setHgrow(card, Priority.ALWAYS);
            content.getChildren().add(card);
        }
    }
}
