package juno.ui.settings;

import juno.app.AppContext;
import juno.ui.Ui;
import javafx.geometry.Insets;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;

/** Settings → Claude Code (design §5.2): where the {@code claude} command is, checked against the version Juno needs. */
public final class ClaudeTab extends VBox {
    private final AppContext ctx;
    private final TextField path = new TextField();
    private final Label result = new Label();

    public ClaudeTab(AppContext ctx) {
        super(10);
        this.ctx = ctx;
        setPadding(new Insets(16));
        path.setText(ctx.settings.claudePath);
        path.setPromptText("claude (found on PATH)");
        HBox.setHgrow(path, Priority.ALWAYS);
        result.setWrapText(true);
        getChildren().addAll(Ui.subheading("Claude Code"),
                Ui.dim("Every agent is a Claude Code process. Leave this blank to use `claude` from your PATH, or give "
                        + "the full path to it (on Windows often C:\\Users\\<you>\\.local\\bin\\claude.exe)."),
                Ui.row(new Label("Path"), path, Ui.button("Browse…", this::browse), Ui.primary("Save and check", this::save)),
                result);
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

    private void check() {
        String exe = ctx.settings.effectiveClaudePath();
        result.setText("Checking " + exe + "…");
        result.getStyleClass().setAll("label", "dim");
        Ui.background(() -> ctx.provider.checkVersion(exe), v -> {
            result.setText(v.message());
            result.getStyleClass().setAll("label", v.ok() ? "good" : "bad");
        });
    }
}
