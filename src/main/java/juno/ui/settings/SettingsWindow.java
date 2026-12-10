package juno.ui.settings;

import juno.app.AppContext;
import juno.ui.Theme;
import javafx.scene.Scene;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.stage.Stage;
import javafx.stage.Window;

/** The Settings window (design §5): About, Claude Code, Keys, Skills. */
public final class SettingsWindow {
    public enum Page { ABOUT, CLAUDE, KEYS, SKILLS }

    private static SettingsWindow open;

    private final Stage stage = new Stage();
    private final TabPane tabs = new TabPane();

    private SettingsWindow(AppContext ctx, Window owner) {
        stage.setTitle("Juno · Settings");
        if (owner != null) stage.initOwner(owner);
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);
        SkillsTab skills = new SkillsTab(ctx);
        tabs.getTabs().addAll(
                new Tab("About", new AboutTab()),
                new Tab("Claude Code", new ClaudeTab(ctx)),
                new Tab("Keys", new KeysTab(ctx)),
                new Tab("Skills", skills));
        Scene scene = new Scene(tabs, 1020, 760);
        Theme.apply(scene);
        stage.setScene(scene);
        stage.setOnHidden(e -> open = null);
    }

    /** The open Settings window, or null. */
    public static Stage current() {
        return open == null ? null : open.stage;
    }

    /** Opens the window (one at a time) on the given page. */
    public static void show(AppContext ctx, Window owner, Page page) {
        if (open == null) open = new SettingsWindow(ctx, owner);
        open.tabs.getSelectionModel().select(page.ordinal());
        open.stage.show();
        open.stage.toFront();
    }
}
