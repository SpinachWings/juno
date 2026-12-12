package juno.ui.pane;

import juno.model.Agent;
import juno.runtime.AgentRuntime;
import juno.runtime.AgentRuntime.ConversationInfo;
import juno.ui.Theme;
import juno.ui.Ui;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.input.KeyCode;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;

/**
 * /conversations (design §7.6): an agent's conversations, newest first, with whether each one's memory is still there;
 * Open makes one current again.
 */
public final class ConversationsWindow {
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.ENGLISH);

    final Stage stage = new Stage();
    final ListView<ConversationInfo> list;

    ConversationsWindow(AgentRuntime runtime, Agent agent, Window owner, List<ConversationInfo> conversations) {
        stage.setTitle(agent.name + "'s conversations");
        stage.initModality(Modality.WINDOW_MODAL);
        if (owner != null) stage.initOwner(owner);
        list = new ListView<>(FXCollections.observableArrayList(conversations));
        list.setCellFactory(v -> new ListCell<>() {
            @Override protected void updateItem(ConversationInfo c, boolean empty) {
                super.updateItem(c, empty);
                if (empty || c == null) {
                    setGraphic(null);
                    setText(null);
                    return;
                }
                Label title = new Label(heading(c));
                if (c.current()) title.getStyleClass().add("pane-name");
                Label first = Ui.dim(c.firstMessage().isBlank() ? "(nothing said yet)" : oneLine(c.firstMessage()));
                Label memory = Ui.dim(memory(c));
                VBox box = new VBox(2, title, first, memory);
                for (Label l : List.of(title, first, memory)) l.setMinWidth(0);
                box.setMinWidth(0);
                setGraphic(box);
                setText(null);
            }
        });
        Label note = Ui.dim("Opening one makes it current; the one open now stays here as an earlier one. Juno keeps "
                + "the last 10 earlier conversations younger than 30 days.");
        note.setWrapText(true);
        Button open = Ui.primary("Open", () -> open(runtime, agent));
        open.disableProperty().bind(list.getSelectionModel().selectedItemProperty().isNull()
                .or(javafx.beans.binding.Bindings.createBooleanBinding(() -> {
                    ConversationInfo c = list.getSelectionModel().getSelectedItem();
                    return c == null || c.current();
                }, list.getSelectionModel().selectedItemProperty())));
        Button close = Ui.button("Close", stage::close);
        list.setOnMouseClicked(e -> {
            if (e.getClickCount() == 2) open(runtime, agent);
        });
        list.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ENTER) open(runtime, agent);
        });
        HBox buttons = new HBox(8, Ui.grow(), close, open);
        BorderPane root = new BorderPane(list);
        root.setTop(note);
        root.setBottom(buttons);
        BorderPane.setMargin(note, new Insets(0, 0, 8, 0));
        BorderPane.setMargin(buttons, new Insets(8, 0, 0, 0));
        root.setPadding(new Insets(12));
        Scene scene = new Scene(root, 620, 460);
        scene.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) stage.close();
        });
        Theme.apply(scene);
        stage.setScene(scene);
        if (!conversations.isEmpty()) list.getSelectionModel().select(0);
    }

    /** Shows the agent's conversations; returns when the window closes. */
    public static void show(AgentRuntime runtime, Agent agent, Window owner) {
        new ConversationsWindow(runtime, agent, owner, runtime.conversations(agent)).stage.showAndWait();
    }

    private void open(AgentRuntime runtime, Agent agent) {
        ConversationInfo c = list.getSelectionModel().getSelectedItem();
        if (c == null || c.current()) return;
        String err = runtime.openConversation(agent, c.id());
        if (err != null) {
            Ui.error(stage, "Can't open it", err);
            return;
        }
        stage.close();
    }

    static String heading(ConversationInfo c) {
        String when = c.started() > 0 ? WHEN.format(Instant.ofEpochMilli(c.started()).atZone(ZoneId.systemDefault()))
                : c.id();
        return when + " · " + size(c.bytes()) + (c.current() ? " · open now" : "");
    }

    static String memory(ConversationInfo c) {
        return switch (c.memory()) {
            case KEPT -> "Remembered: its next message resumes it.";
            case GONE -> "Claude Code deleted its memory: it continues with a recap of what was said.";
            case NOT_RECORDED -> c.current() ? (c.bytes() == 0 ? "Nothing sent yet." : "Its next message starts a new session.")
                    : "From before Juno recorded sessions: it continues with a recap of what was said.";
        };
    }

    private static String size(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return Math.round(bytes / 1024.0) + " KB";
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024));
    }

    private static String oneLine(String text) {
        String t = text.strip().replaceAll("\\s+", " ");
        return t.length() > 140 ? t.substring(0, 140) + "…" : t;
    }
}
