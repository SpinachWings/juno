package juno.ui.pane;

import juno.app.AppContext;
import juno.model.Agent;
import juno.model.Key;
import juno.runtime.AgentRuntime;
import juno.runtime.Orchestration;
import juno.ui.Theme;
import juno.ui.Ui;
import juno.ui.settings.SettingsWindow;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.StringConverter;

/**
 * Creating or editing an agent (design §7.5): name, colour, folders, model, effort and keys; for an existing agent
 * also its "always allow" rules and Archive. Juno has only colour, model, effort and rules. The key lists are read
 * again whenever settings are saved, so a key added in Settings meanwhile shows up at once.
 */
public final class AgentEditor {
    /** Model choices; any other model id can be typed. Blank = Claude Code's default. */
    static final List<String> MODELS = List.of("", "opus", "sonnet", "haiku", "fable");
    static final List<String> EFFORTS = List.of("", "low", "medium", "high", "xhigh", "max");
    /** v2's palette: pre-filled in turn as agents are created, and offered first in the picker; any colour can be picked. */
    static final List<String> COLOURS = List.of("#6FD6FF", "#FF4FD8", "#7CFFB2", "#FFD166", "#B69CFF", "#FF8A5C",
            "#5CE1E6");
    private static final Key NO_KEY = new Key();

    private final AppContext ctx;
    private final Agent agent;
    private final Stage stage = new Stage();
    private final TextField name = new TextField();
    private final javafx.scene.control.ColorPicker colourPicker = new javafx.scene.control.ColorPicker();
    private final ListView<String> folders = new ListView<>();
    private final ComboBox<String> model = new ComboBox<>(FXCollections.observableArrayList(MODELS));
    private final ComboBox<String> effort = new ComboBox<>(FXCollections.observableArrayList(EFFORTS));
    private final ComboBox<String> permissions = new ComboBox<>(FXCollections.observableArrayList(
            Agent.AUTO, Agent.ASK, Agent.FULL));
    private final ComboBox<Key> github = new ComboBox<>();
    private final ComboBox<Key> gitlab = new ComboBox<>();
    private final VBox rules = new VBox(4);
    private String colour;
    private Agent result;

    private AgentEditor(AppContext ctx, Window owner, Agent agent, List<Agent> hidden) {
        this.ctx = ctx;
        this.agent = agent;
        boolean juno = Orchestration.isJuno(agent);
        stage.setTitle(agent == null ? "New agent" : "Edit " + agent.name);
        stage.initModality(Modality.WINDOW_MODAL);
        if (owner != null) stage.initOwner(owner);

        name.setPromptText("e.g. bob");
        colour = agent != null ? agent.colour : COLOURS.get(ctx.runtime.agents().size() % COLOURS.size());
        for (String c : COLOURS) colourPicker.getCustomColors().add(javafx.scene.paint.Color.web(c));
        try {
            colourPicker.setValue(javafx.scene.paint.Color.web(colour));
        } catch (IllegalArgumentException e) {
            colourPicker.setValue(javafx.scene.paint.Color.web(COLOURS.get(0)));
        }
        colourPicker.valueProperty().addListener((o, a, c) -> { if (c != null) colour = hex(c); });

        // As tall as its folders (one row when empty, up to five, then it scrolls).
        folders.setFixedCellSize(26);
        folders.prefHeightProperty().bind(javafx.beans.binding.Bindings.createDoubleBinding(
                () -> Math.clamp(folders.getItems().size(), 1, 5) * 26 + 4.0, folders.getItems()));
        folders.setMinHeight(Region.USE_PREF_SIZE);
        folders.setMaxHeight(Region.USE_PREF_SIZE);
        folders.setCellFactory(v -> new ListCell<>() {
            { Ui.fit(this); }
            @Override protected void updateItem(String f, boolean empty) {
                super.updateItem(f, empty);
                setText(empty || f == null ? null : (getIndex() == 0 ? "▸ " : "   ") + f);
            }
        });
        Button addFolder = Ui.button("Add folder…", () -> Ui.chooseFolder(stage, "Add a folder", "")
                .ifPresent(f -> { if (!folders.getItems().contains(f.getAbsolutePath())) folders.getItems().add(f.getAbsolutePath()); }));
        Button removeFolder = Ui.button("Remove", () -> folders.getItems().remove(folders.getSelectionModel().getSelectedItem()));
        removeFolder.disableProperty().bind(folders.getSelectionModel().selectedItemProperty().isNull());
        Button first = Ui.button("Make working folder", () -> {
            String f = folders.getSelectionModel().getSelectedItem();
            if (f == null) return;
            folders.getItems().remove(f);
            folders.getItems().add(0, f);
        });
        first.disableProperty().bind(folders.getSelectionModel().selectedItemProperty().isNull());

        model.setEditable(true);
        model.setConverter(blankIs("Claude Code's default"));
        effort.setConverter(blankIs("Claude Code's default"));
        permissions.setConverter(new StringConverter<>() {
            @Override public String toString(String m) {
                return Agent.ASK.equals(m) ? "Ask: a card for anything not always allowed"
                        : Agent.FULL.equals(m) ? "Full access: never asks" : "Auto: asks only when it matters (as in Claude's app)";
            }
            @Override public String fromString(String s) { return null; }
        });
        permissions.setMaxWidth(Double.MAX_VALUE);
        for (ComboBox<Key> c : List.of(github, gitlab)) {
            c.setConverter(new StringConverter<>() {
                @Override public String toString(Key k) { return k == null || k == NO_KEY ? "No key" : k.label + "  ·  " + k.host; }
                @Override public Key fromString(String s) { return null; }
            });
            c.setMaxWidth(Double.MAX_VALUE);
        }
        fillKeys();
        Runnable refreshKeys = this::fillKeys;
        ctx.onSaved(refreshKeys);
        stage.setOnHidden(e -> ctx.offSaved(refreshKeys));

        if (agent != null) {
            name.setText(agent.name);
            folders.getItems().setAll(agent.folders);
            model.setValue(agent.model);
            effort.setValue(agent.effort);
            permissions.setValue(agent.permissionMode == null || agent.permissionMode.isBlank() ? Agent.AUTO : agent.permissionMode);
        } else {
            permissions.setValue(Agent.AUTO);
            model.setValue("");
            effort.setValue("");
        }

        GridPane g = new GridPane();
        g.setHgap(10);
        g.setVgap(10);
        int r = 0;
        if (!juno) g.addRow(r++, label("Name"), name);
        g.addRow(r++, label("Colour"), colourPicker);
        if (!juno) {
            VBox folderBox = new VBox(6, folders, new HBox(6, addFolder, removeFolder, first),
                    Ui.dim("The first is its working folder; the others it may also work in. None: a private empty folder."));
            g.addRow(r++, label("Folders"), folderBox);
        }
        g.addRow(r++, label("Model"), model);
        g.addRow(r++, label("Effort"), effort);
        if (!juno) {
            g.addRow(r++, label("Permissions"), permissions);
            g.add(Ui.dim("Auto: Claude Code's auto mode runs routine actions and asks you about the rest. Full access "
                    + "runs everything without asking, so give it only to agents whose folders you'd let anything touch."), 1, r++);
        }
        if (!juno) {
            Button manage = Ui.button("Manage keys…", () -> SettingsWindow.show(ctx, stage, SettingsWindow.Page.KEYS));
            manage.setMinWidth(Region.USE_PREF_SIZE);
            g.addRow(r++, label("GitHub key"), github);
            g.addRow(r++, label("GitLab key"), gitlab);
            g.add(manage, 1, r++);
            g.add(Ui.dim("Without a key the agent uses your own git setup, like Claude Code. With one, it reaches that host "
                    + "with the key only, and gets its MCP tools (for PRs and the PRs tab)."), 1, r++);
        }
        javafx.scene.layout.ColumnConstraints c0 = new javafx.scene.layout.ColumnConstraints();
        c0.setMinWidth(Region.USE_PREF_SIZE);
        javafx.scene.layout.ColumnConstraints c1 = new javafx.scene.layout.ColumnConstraints();
        c1.setHgrow(Priority.ALWAYS);
        g.getColumnConstraints().setAll(c0, c1);

        VBox body = new VBox(14);
        if (agent == null && !hidden.isEmpty()) body.getChildren().add(hiddenRow(hidden));
        body.getChildren().add(g);
        if (agent != null) {
            body.getChildren().addAll(Ui.subheading("Always allowed for " + agent.name), rules);
            fillRules();
        }
        body.setPadding(new Insets(16));
        ScrollPane scroll = new ScrollPane(body);
        scroll.setFitToWidth(true);

        Button save = Ui.primary(agent == null ? "Create" : "Save", this::save);
        save.setDefaultButton(true);
        Button cancel = Ui.button("Cancel", stage::close);
        cancel.setCancelButton(true);
        HBox buttons = new HBox(8);
        if (agent != null && !juno) {
            Button archive = Ui.button("Archive agent…", this::archive);
            archive.getStyleClass().add("danger");
            buttons.getChildren().add(archive);
        }
        buttons.getChildren().addAll(Ui.grow(), cancel, save);
        buttons.setPadding(new Insets(10, 16, 14, 16));
        BorderPane root = new BorderPane(scroll);
        root.setBottom(buttons);
        Scene scene = new Scene(root, 620, agent == null ? 520 : 600);
        Theme.apply(scene);
        stage.setScene(scene);
    }

    /** Asks for a new agent (or shows a hidden one); returns it, or empty when cancelled. */
    public static Optional<Agent> create(AppContext ctx, Window owner, List<Agent> hidden) {
        AgentEditor e = new AgentEditor(ctx, owner, null, hidden);
        e.stage.showAndWait();
        return Optional.ofNullable(e.result);
    }

    /** Edits an agent; {@code archived} runs when it was archived from here. */
    public static void edit(AppContext ctx, Window owner, Agent agent, Runnable archived) {
        AgentEditor e = new AgentEditor(ctx, owner, agent, List.of());
        e.onArchived = archived;
        e.stage.showAndWait();
    }

    private Runnable onArchived = () -> {};

    private Node hiddenRow(List<Agent> hidden) {
        ComboBox<Agent> pick = new ComboBox<>(FXCollections.observableArrayList(hidden));
        pick.setConverter(new StringConverter<>() {
            @Override public String toString(Agent a) { return a == null ? "" : a.name; }
            @Override public Agent fromString(String s) { return null; }
        });
        pick.setPromptText("A hidden agent");
        Button show = Ui.button("Show it here", () -> {
            if (pick.getValue() == null) return;
            result = pick.getValue();
            stage.close();
        });
        show.disableProperty().bind(pick.valueProperty().isNull());
        HBox row = new HBox(8, Ui.dim("Or show a hidden agent:"), pick, show);
        row.setAlignment(Pos.CENTER_LEFT);
        return row;
    }

    private static Label label(String text) {
        Label l = new Label(text);
        l.setMinWidth(Region.USE_PREF_SIZE);
        return l;
    }

    private static StringConverter<String> blankIs(String shown) {
        return new StringConverter<>() {
            @Override public String toString(String s) { return s == null || s.isBlank() ? shown : s; }
            @Override public String fromString(String s) { return s == null || s.equals(shown) ? "" : s.strip(); }
        };
    }

    static String hex(javafx.scene.paint.Color c) {
        return String.format("#%02X%02X%02X", Math.round(c.getRed() * 255), Math.round(c.getGreen() * 255),
                Math.round(c.getBlue() * 255));
    }

    private void fillKeys() {
        fill(github, Key.Kind.GITHUB, agent == null ? null : agent.githubKeyId);
        fill(gitlab, Key.Kind.GITLAB, agent == null ? null : agent.gitlabKeyId);
    }

    private void fill(ComboBox<Key> box, Key.Kind kind, String savedId) {
        Key chosen = box.getValue();
        String id = chosen != null && chosen != NO_KEY ? chosen.id : chosen == NO_KEY ? null : savedId;
        List<Key> keys = new ArrayList<>();
        keys.add(NO_KEY);
        ctx.settings.keys.stream().filter(k -> k.kind == kind).forEach(keys::add);
        box.getItems().setAll(keys);
        box.setValue(keys.stream().filter(k -> k != NO_KEY && k.id.equals(id)).findFirst().orElse(NO_KEY));
    }

    private void fillRules() {
        rules.getChildren().clear();
        if (agent.rules.isEmpty()) {
            rules.getChildren().add(Ui.dim("None yet. \"Always allow\" on a permission request adds one."));
            return;
        }
        for (Agent.AgentRule rule : List.copyOf(agent.rules)) {
            Label l = new Label(rule.rule + "  —  " + rule.description);
            l.setMinWidth(0);
            l.setTooltip(new javafx.scene.control.Tooltip(rule.rule + "\n" + rule.description));
            // Only the rule's text gives way when the row is narrow; the button keeps its full size.
            HBox.setHgrow(l, Priority.ALWAYS);
            l.setMaxWidth(Double.MAX_VALUE);
            javafx.scene.control.Button remove = Ui.button("Remove", () -> {
                ctx.runtime.removeRule(agent, rule);
                fillRules();
            });
            remove.setMinWidth(javafx.scene.control.Control.USE_PREF_SIZE);
            HBox row = new HBox(8, l, remove);
            row.setAlignment(Pos.CENTER_LEFT);
            rules.getChildren().add(row);
        }
    }

    private String keyId(ComboBox<Key> box) {
        Key k = box.getValue();
        return k == null || k == NO_KEY ? null : k.id;
    }

    private void save() {
        String m = model.getEditor().getText() == null ? model.getValue() : model.getConverter().fromString(model.getEditor().getText());
        AgentRuntime.AgentSetup s = new AgentRuntime.AgentSetup(name.getText(), colour, List.copyOf(folders.getItems()),
                m, effort.getValue(), keyId(github), keyId(gitlab), Orchestration.isJuno(agent) ? null : permissions.getValue());
        if (agent == null) {
            try {
                result = ctx.runtime.create(s);
            } catch (IllegalArgumentException e) {
                Ui.error(stage, "Can't create it yet", e.getMessage());
                return;
            }
        } else {
            String problem = ctx.runtime.edit(agent, s);
            if (problem != null) {
                Ui.error(stage, "Can't save yet", problem);
                return;
            }
            if (ctx.runtime.pendingRestart(agent)) {
                ctx.runtime.say(agent, "The new settings apply from the next message.", "dim");
            }
        }
        stage.close();
    }

    private void archive() {
        if (!Ui.confirm(stage, "Archive " + agent.name, "Archive " + agent.name + "? It leaves the board and its links "
                + "close. The Archived tab keeps its conversation, so you can restore it, or delete it for good there.",
                "Archive")) return;
        String problem = ctx.runtime.archive(agent);
        if (problem != null) {
            Ui.error(stage, "Archive", problem);
            return;
        }
        onArchived.run();
        stage.close();
    }
}
