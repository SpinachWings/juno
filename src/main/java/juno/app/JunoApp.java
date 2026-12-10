package juno.app;

import juno.ui.settings.SettingsWindow;
import juno.ui.Icons;
import juno.ui.Theme;
import juno.ui.Ui;
import java.io.IOException;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.stage.Stage;

public final class JunoApp extends Application {
    @Override
    public void start(Stage stage) {
        AppContext ctx = AppContext.create();
        try {
            ctx.skills.refreshBundled(ctx.settings);
            ctx.save();
        } catch (IOException e) {
            System.err.println("Could not refresh the bundled skills: " + e.getMessage());
        }

        try {
            ctx.runtime.start();
        } catch (IOException e) {
            Ui.error(null, "Juno can't start its agent server", e.getMessage());
        }
        stage.setOnHidden(e -> ctx.runtime.shutdown());
        Runtime.getRuntime().addShutdownHook(new Thread(ctx.runtime::shutdown));

        MainWindow window = new MainWindow(ctx, stage);
        Scene scene = new Scene(window.root(), 1280, 800);
        Theme.apply(scene);
        stage.setTitle("Juno");
        Icons.taskbar();
        stage.setScene(scene);
        stage.show();
        window.checkClaude();

        if (!ctx.settings.welcomed) {
            ctx.settings.welcomed = true;
            ctx.save();
            Platform.runLater(() -> SettingsWindow.show(ctx, stage, SettingsWindow.Page.ABOUT));
        }
    }
}
