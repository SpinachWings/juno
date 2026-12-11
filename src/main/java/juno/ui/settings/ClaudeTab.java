package juno.ui.settings;

import juno.app.AppContext;
import juno.ui.Ui;
import javafx.geometry.Insets;
import javafx.scene.control.Label;
import javafx.scene.control.Spinner;
import javafx.scene.control.TextField;
import juno.model.Settings;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

/**
 * Settings → Claude Code (design §5.2): where the {@code claude} command is, checked against the version Juno needs;
 * and the two limits on agents (hops in a chain of messages, idle minutes before a process closes).
 */
public final class ClaudeTab extends VBox {
    private final AppContext ctx;
    private final TextField path = new TextField();
    private final Label result = new Label();
    private final Label account = new Label();
    private final Spinner<Integer> hops = new Spinner<>(1, Settings.MAX_HOPS, 10);
    private final Spinner<Integer> idle = new Spinner<>(1, Settings.MAX_IDLE_MINUTES, 10);
    private final Label limitsSaved = Ui.dim("");

    public ClaudeTab(AppContext ctx) {
        super(10);
        this.ctx = ctx;
        setPadding(new Insets(16));
        path.setText(ctx.settings.claudePath);
        path.setPromptText("claude (found on PATH)");
        HBox.setHgrow(path, Priority.ALWAYS);
        result.setWrapText(true);
        account.setWrapText(true);
        getChildren().addAll(Ui.subheading("Claude Code"),
                Ui.dim("Every agent is a Claude Code process. Leave this blank to use `claude` from your PATH, or give "
                        + "the full path to it (on Windows often C:\\Users\\<you>\\.local\\bin\\claude.exe)."),
                Ui.row(new Label("Path"), path, Ui.button("Browse…", this::browse), Ui.primary("Save and check", this::save)),
                result, account);

        hops.getValueFactory().setValue(ctx.settings.hops());
        idle.getValueFactory().setValue((int) (ctx.settings.idleMillis() / 60_000L));
        for (Spinner<Integer> s : java.util.List.of(hops, idle)) {
            s.setEditable(true);
            s.setPrefWidth(110);
            s.valueProperty().addListener((o, a, b) -> limitsSaved.setText(""));
        }
        javafx.scene.layout.GridPane limits = new javafx.scene.layout.GridPane();
        limits.setHgap(10);
        limits.setVgap(8);
        limits.addRow(0, new Label("Hop limit"), hops,
                Ui.dim("Messages in a chain between agents before it stops without a message from you (1–100)."));
        limits.addRow(1, new Label("Idle timeout"), idle,
                Ui.dim("Minutes before an idle agent's Claude Code process closes; its next message resumes it."));
        getChildren().addAll(new javafx.scene.control.Separator(), Ui.subheading("Limits"), limits,
                Ui.row(Ui.primary("Save limits", this::saveLimits), limitsSaved));
        check();
    }

    private void browse() {
        javafx.stage.FileChooser fc = new javafx.stage.FileChooser();
        fc.setTitle("Claude Code");
        java.io.File f = fc.showOpenDialog(getScene().getWindow());
        if (f != null) path.setText(f.getAbsolutePath());
    }

    private void save() {
        ctx.settings.claudePath = path.getText().strip();
        ctx.save();
        check();
    }

    private void saveLimits() {
        for (Spinner<Integer> s : java.util.List.of(hops, idle)) {
            try {
                s.commitValue(); // a typed number counts without pressing Enter (kept within range)
            } catch (RuntimeException notANumber) {
                s.cancelEdit(); // back to the last good value
                limitsSaved.setText("Not a number; nothing saved.");
                return;
            }
        }
        ctx.settings.hopLimit = hops.getValue();
        ctx.settings.idleMinutes = idle.getValue();
        ctx.save();
        limitsSaved.setText("Saved; applies at once.");
    }

    private void check() {
        String exe = ctx.settings.effectiveClaudePath();
        result.setText("Checking " + exe + "…");
        result.getStyleClass().setAll("label", "dim");
        account.setText("");
        Ui.background(() -> ctx.provider.checkVersion(exe), v -> {
            result.setText(v.message());
            result.getStyleClass().setAll("label", v.ok() ? "good" : "bad");
            if (v.ok()) checkAccount();
        });
    }

    /** Whether Claude Code is signed in (agents share its login): {@code claude auth status}. */
    private void checkAccount() {
        account.setText("Checking the sign-in…");
        account.getStyleClass().setAll("label", "dim");
        Ui.background(ctx.runtime::authStatus, s -> {
            if (!s.known()) {
                account.setText("Couldn't read whether Claude Code is signed in.");
                account.getStyleClass().setAll("label", "dim");
            } else if (s.loggedIn()) {
                account.setText("Signed in" + (s.who().isBlank() ? "" : " as " + s.who()) + " (config folder: "
                        + ctx.provider.configFolder() + ").");
                account.getStyleClass().setAll("label", "good");
            } else {
                account.setText("Not signed in: agents can't work. Type /login in any agent's pane (config folder: "
                        + ctx.provider.configFolder() + ").");
                account.getStyleClass().setAll("label", "bad");
            }
        });
    }
}
