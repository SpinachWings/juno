package juno.ui;

import juno.app.AppContext;
import juno.app.MainWindow;
import juno.model.Agent;
import juno.model.Key;
import juno.provider.AgentEvent;
import juno.provider.claude.ClaudeCodeProvider;
import juno.runtime.Journal;
import juno.store.AgentStore;
import juno.store.JunoHome;
import juno.store.TokenStore;
import juno.ui.pane.AgentEditor;
import juno.ui.settings.SettingsWindow;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.image.PixelReader;
import javafx.scene.image.WritableImage;
import javafx.stage.Stage;
import javafx.stage.Window;
import javax.imageio.ImageIO;

/**
 * Not a unit test: renders each screen to a PNG for checking the look (no Claude Code needed): the board with an
 * agent's output as Claude Code would show it, the agent editor, and every Settings page. Uses a scratch Juno home
 * and an in-memory token store. Usage: {@code java -cp ... juno.ui.ScreenshotTool <output dir>}.
 */
public final class ScreenshotTool {
    private static Path out;

    public static void main(String[] args) throws Exception {
        out = Path.of(args[0]);
        Files.createDirectories(out);
        Path scratch = Files.createTempDirectory("juno-shots");
        Path repo = Files.createDirectories(scratch.resolve("repo"));
        JunoHome home = new JunoHome(scratch.resolve("home"));
        sampleAgent(home, repo);

        TokenStore memory = new TokenStore() {
            public boolean vaultAvailable() { return true; }
            public String vaultProblem() { return ""; }
            public String save(String id, String t) { return TokenStore.keyringReference(id); }
            public void delete(String id) {}
            public Optional<String> resolve(String r) { return Optional.empty(); }
        };
        AppContext ctx = new AppContext(home, memory, new ClaudeCodeProvider(scratch.resolve("claude")));
        ctx.skills.refreshBundled(ctx.settings);
        Key k = new Key();
        k.id = "k1"; k.label = "me"; k.token = TokenStore.keyringReference("k1");
        Key bot = new Key();
        bot.id = "k2"; bot.label = "review-bot-with-a-very-long-label-for-the-tooltip-check"; bot.host = "gitlab.com";
        bot.kind = Key.Kind.GITLAB; bot.token = "env:GITLAB_BOT_TOKEN"; bot.gitName = "Review Bot"; bot.gitEmail = "bot@example.com";
        ctx.settings.keys.add(k);
        ctx.settings.keys.add(bot);
        ctx.save();

        ctx.runtime.start();
        Platform.startup(() -> {});
        MainWindow[] window = new MainWindow[1];
        run(() -> {
            Stage main = new Stage();
            window[0] = new MainWindow(ctx, main);
            Scene s = new Scene(window[0].root(), 1400, 860);
            Theme.apply(s);
            main.setScene(s);
            main.show();
        });
        Thread.sleep(2000);
        shot("main", Stage.getWindows().get(0));

        // Archive an agent, look at the Archived tab, restore it.
        Path jimFolder = Files.createDirectories(out.resolve("jim-work"));
        Agent jim = ctx.runtime.create(new juno.runtime.AgentRuntime.AgentSetup("jim", null,
                List.of(jimFolder.toString()), "", "", null, null));
        Thread.sleep(500);
        System.out.println("archived: " + (ctx.runtime.archive(jim) == null));
        Thread.sleep(500);
        run(() -> toggle(window[0], "Archived").fire());
        Thread.sleep(800);
        shot("archived", Stage.getWindows().get(0));
        run(() -> {
            for (javafx.scene.Node n : window[0].root().lookupAll(".button"))
                if (n instanceof javafx.scene.control.Button b && "Restore".equals(b.getText())) b.fire();
        });
        Thread.sleep(800);
        System.out.println("restored: " + ctx.runtime.byName("jim").isPresent());
        run(() -> toggle(window[0], "Board").fire());
        Thread.sleep(800);
        shot("board-after-restore", Stage.getWindows().get(0));

        // Typing /res shows /resume above the input; one Enter sends it (not just fills it in).
        javafx.scene.control.TextArea[] bobInput = new javafx.scene.control.TextArea[1];
        run(() -> {
            for (javafx.scene.Node n : window[0].root().lookupAll(".pane-input"))
                if (n instanceof javafx.scene.control.TextArea t && t.getPromptText().startsWith("Message bob")) bobInput[0] = t;
            bobInput[0].requestFocus();
            bobInput[0].setText("/res");
            bobInput[0].positionCaret(4);
        });
        Thread.sleep(400);
        boolean[] suggested = new boolean[1];
        run(() -> suggested[0] = javafx.stage.Window.getWindows().stream().anyMatch(w -> w instanceof javafx.stage.Popup && w.isShowing()));
        run(() -> bobInput[0].fireEvent(new javafx.scene.input.KeyEvent(javafx.scene.input.KeyEvent.KEY_PRESSED, "", "",
                javafx.scene.input.KeyCode.ENTER, false, false, false, false)));
        Thread.sleep(400);
        String[] left = new String[1];
        run(() -> left[0] = bobInput[0].getText());
        System.out.println("/res suggested /resume: " + suggested[0] + "; one Enter sent it: " + left[0].isEmpty() + " (input now: \"" + left[0] + "\")");
        // A command that still needs a name is only filled in: /ass + Enter in Juno's pane leaves "/assign ".
        javafx.scene.control.TextArea[] junoInput = new javafx.scene.control.TextArea[1];
        run(() -> {
            for (javafx.scene.Node n : window[0].root().lookupAll(".pane-input"))
                if (n instanceof javafx.scene.control.TextArea t && t.getPromptText().startsWith("Message Juno")) junoInput[0] = t;
            junoInput[0].requestFocus();
            junoInput[0].setText("/ass");
            junoInput[0].positionCaret(4);
        });
        Thread.sleep(400);
        run(() -> junoInput[0].fireEvent(new javafx.scene.input.KeyEvent(javafx.scene.input.KeyEvent.KEY_PRESSED, "", "",
                javafx.scene.input.KeyCode.ENTER, false, false, false, false)));
        Thread.sleep(400);
        run(() -> left[0] = junoInput[0].getText());
        System.out.println("/ass + Enter filled in, not sent: " + left[0].equals("/assign ") + " (input now: \"" + left[0] + "\")");
        run(() -> junoInput[0].clear());
        // Shift+Enter is a new line in the input, not a send.
        run(() -> {
            bobInput[0].requestFocus();
            bobInput[0].setText("line one");
            bobInput[0].positionCaret(8);
            bobInput[0].fireEvent(new javafx.scene.input.KeyEvent(javafx.scene.input.KeyEvent.KEY_PRESSED, "", "",
                    javafx.scene.input.KeyCode.ENTER, true, false, false, false));
            bobInput[0].insertText(bobInput[0].getCaretPosition(), "line two");
            left[0] = bobInput[0].getText();
        });
        System.out.println("Shift+Enter made a new line, not a send: " + left[0].equals("line one\nline two")
                + " (input now: \"" + left[0].replace("\n", "\\n") + "\")");
        shot("input-new-line", Stage.getWindows().get(0));
        run(() -> bobInput[0].clear());

        Agent bob = ctx.runtime.byName("bob").orElseThrow();
        // bob asks with AskUserQuestion: a card with the choices; one click and Answer send it back.
        var question = juno.store.Json.MAPPER.readTree("{\"questions\":[{\"question\":\"Which cache should the API use?\","
                + "\"header\":\"Cache\",\"multiSelect\":false,\"options\":[{\"label\":\"Redis\",\"description\":\"Shared "
                + "between instances\"},{\"label\":\"In memory\",\"description\":\"Simplest; lost on restart\"}]},"
                + "{\"question\":\"Which parts get it?\",\"header\":\"Parts\",\"multiSelect\":true,\"options\":["
                + "{\"label\":\"API\",\"description\":\"\"},{\"label\":\"Jobs\",\"description\":\"\"}]}]}");
        var asked = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> ctx.runtime.requestPermission(bob.id, "AskUserQuestion", question, "q1"));
        Thread.sleep(900);
        shot("question-card", Stage.getWindows().get(0));
        run(() -> {
            for (javafx.scene.Node n : window[0].root().lookupAll(".question-option")) {
                if (n instanceof javafx.scene.control.ToggleButton b && List.of("In memory", "API", "Jobs").contains(b.getText())) b.fire();
            }
            for (javafx.scene.Node n : window[0].root().lookupAll(".button")) {
                if (n instanceof javafx.scene.control.Button b && "Answer".equals(b.getText())) b.fire();
            }
        });
        String reply = asked.get(5, java.util.concurrent.TimeUnit.SECONDS).toString();
        System.out.println("question answered from the card: "
                + reply.contains("\"answers\":{\"Which cache should the API use?\":\"In memory\",\"Which parts get it?\":\"API, Jobs\"}"));
        Thread.sleep(500);
        shot("question-answered", Stage.getWindows().get(0));
        // /clear empties bob's pane only; "Show earlier" brings it back; /conversations lists both conversations.
        java.util.function.Supplier<javafx.scene.Node> bobEarlier = () -> {
            for (javafx.scene.Node n : window[0].root().lookupAll(".pane-earlier"))
                if (n.getParent() != null && n.getParent().getParent() != null
                        && n.getParent().getParent().lookupAll(".pane-input").stream().anyMatch(x -> x == bobInput[0])) return n;
            return window[0].root().lookupAll(".pane-earlier").stream().filter(javafx.scene.Node::isVisible).findFirst().orElse(null);
        };
        run(() -> {
            bobInput[0].setText("/clear");
            bobInput[0].fireEvent(new javafx.scene.input.KeyEvent(javafx.scene.input.KeyEvent.KEY_PRESSED, "", "",
                    javafx.scene.input.KeyCode.ENTER, false, false, false, false));
        });
        Thread.sleep(600);
        boolean[] bar = new boolean[1];
        run(() -> { javafx.scene.Node n = bobEarlier.get(); bar[0] = n != null && n.isVisible(); });
        System.out.println("/clear emptied the pane, Show earlier offered: " + bar[0]
                + "; bob's memory kept: " + ctx.runtime.live(bob.id).agent.conversationId.equals("c1"));
        shot("pane-cleared", Stage.getWindows().get(0));
        run(() -> {
            for (javafx.scene.Node n : window[0].root().lookupAll(".button"))
                if (n instanceof javafx.scene.control.Button b && "Show earlier".equals(b.getText()) && b.isVisible()) b.fire();
        });
        Thread.sleep(600);
        run(() -> { javafx.scene.Node n = bobEarlier.get(); bar[0] = n != null && n.isVisible(); });
        System.out.println("Show earlier brought it all back (bar gone): " + !bar[0]);
        shot("pane-show-earlier", Stage.getWindows().get(0));
        Platform.runLater(() -> {
            bobInput[0].setText("/conversations");
            bobInput[0].fireEvent(new javafx.scene.input.KeyEvent(javafx.scene.input.KeyEvent.KEY_PRESSED, "", "",
                    javafx.scene.input.KeyCode.ENTER, false, false, false, false));
        });
        Thread.sleep(1200);
        int[] rows = new int[1];
        run(() -> Window.getWindows().stream().filter(x -> x instanceof Stage st && "bob's conversations".equals(st.getTitle()))
                .findFirst().ifPresent(w -> rows[0] = ((javafx.scene.control.ListView<?>) w.getScene().getRoot()
                        .lookup(".list-view")).getItems().size()));
        System.out.println("/conversations lists both of bob's conversations: " + (rows[0] == 2));
        shot("conversations", Window.getWindows().stream().filter(x -> x instanceof Stage st
                && "bob's conversations".equals(st.getTitle())).findFirst().orElseThrow());
        // Open the earlier one: it becomes current, with a recap queued (its session wasn't recorded).
        run(() -> {
            Window w = Window.getWindows().stream().filter(x -> x instanceof Stage st
                    && "bob's conversations".equals(st.getTitle())).findFirst().orElseThrow();
            @SuppressWarnings("unchecked")
            var list = (javafx.scene.control.ListView<juno.runtime.AgentRuntime.ConversationInfo>) w.getScene().getRoot()
                    .lookup(".list-view");
            for (int i = 0; i < list.getItems().size(); i++) if (!list.getItems().get(i).current()) list.getSelectionModel().select(i);
            for (javafx.scene.Node n : w.getScene().getRoot().lookupAll(".button"))
                if (n instanceof javafx.scene.control.Button b && "Open".equals(b.getText())) b.fire();
        });
        Thread.sleep(800);
        System.out.println("opened the earlier conversation: " + bob.conversationId.equals("c0")
                + "; recap queued: " + bob.notices.stream().anyMatch(n -> n.contains("[An earlier conversation")));
        shot("conversation-reopened", Stage.getWindows().get(0));
        // A short and a very long "always allow" rule: only the rule's text may be cut short, never its Remove button.
        bob.rules.add(new Agent.AgentRule("Bash(npm test:*)", "any `npm test` command"));
        bob.rules.add(new Agent.AgentRule("Bash(" + "C:/Users/someone/projects/a-very-long-folder-name/".repeat(3)
                + "build.cmd:*)", "a very long command"));
        Platform.runLater(() -> AgentEditor.create(ctx, null, List.of()));
        Thread.sleep(1200);
        shotAndClose("New agent", "editor-new");
        Platform.runLater(() -> AgentEditor.edit(ctx, null, bob, () -> { }));
        Thread.sleep(1200);
        boolean[] removeWhole = {true};
        int[] removes = new int[1];
        run(() -> {
            Window w = Window.getWindows().stream().filter(x -> x instanceof Stage s && "Edit bob".equals(s.getTitle()))
                    .findFirst().orElseThrow();
            for (javafx.scene.Node n : w.getScene().getRoot().lookupAll(".button")) {
                if (n instanceof javafx.scene.control.Button b && "Remove".equals(b.getText())) {
                    removes[0]++;
                    if (b.getWidth() + 0.5 < b.prefWidth(-1)) removeWhole[0] = false;
                }
            }
        });
        // Two rules' buttons plus the folder list's own Remove.
        System.out.println("Remove buttons at full width: " + (removes[0] == 3 && removeWhole[0]));
        shotAndClose("Edit bob", "editor-edit");

        String[] names = {"about", "claude", "keys", "skills"};
        for (int i = 0; i < names.length; i++) {
            int page = i;
            run(() -> SettingsWindow.show(ctx, null, SettingsWindow.Page.values()[page]));
            Thread.sleep(i == 1 ? 2500 : 900);
            shot("settings-" + names[i], SettingsWindow.current());
            if (i == 2) {
                // A GitLab key: its two tokens are named for what they're for.
                run(() -> {
                    for (javafx.scene.Node n : SettingsWindow.current().getScene().getRoot().lookupAll(".combo-box")) {
                        if (n instanceof javafx.scene.control.ComboBox<?> c && !c.getItems().isEmpty()
                                && c.getItems().get(0) instanceof juno.model.Key.Kind) {
                            @SuppressWarnings("unchecked")
                            javafx.scene.control.ComboBox<juno.model.Key.Kind> kinds = (javafx.scene.control.ComboBox<juno.model.Key.Kind>) c;
                            kinds.setValue(juno.model.Key.Kind.GITLAB);
                        }
                    }
                });
                Thread.sleep(500);
                shot("settings-keys-gitlab", SettingsWindow.current());
            }
            if (i == 0) {
                // The statuses table: each status's name on one line, the text beside it wrapping.
                javafx.scene.layout.GridPane[] grid = new javafx.scene.layout.GridPane[1];
                boolean[] oneLine = {true};
                run(() -> {
                    for (javafx.scene.Node n : SettingsWindow.current().getScene().getRoot().lookupAll(".label")) {
                        if (n instanceof javafx.scene.control.Label l && l.getText().equals(Agent.Status.IDLE.label)
                                && l.getParent() instanceof javafx.scene.layout.GridPane g) grid[0] = g;
                    }
                    for (javafx.scene.Node n : grid[0].getChildren()) {
                        if (javafx.scene.layout.GridPane.getColumnIndex(n) == null
                                || javafx.scene.layout.GridPane.getColumnIndex(n) == 0) {
                            javafx.scene.control.Label l = (javafx.scene.control.Label) n;
                            if (l.getHeight() > l.getFont().getSize() * 2) oneLine[0] = false;
                        }
                    }
                });
                System.out.println("About: every status name on one line: " + oneLine[0]);
                WritableImage[] img = new WritableImage[1];
                run(() -> img[0] = grid[0].snapshot(null, null));
                PixelReader pr = img[0].getPixelReader();
                BufferedImage bi = new BufferedImage((int) img[0].getWidth(), (int) img[0].getHeight(), BufferedImage.TYPE_INT_ARGB);
                for (int y = 0; y < bi.getHeight(); y++) for (int x = 0; x < bi.getWidth(); x++) bi.setRGB(x, y, pr.getArgb(x, y));
                ImageIO.write(bi, "png", out.resolve("settings-about-statuses.png").toFile());
            }
        }
        run(() -> SettingsWindow.current().close());
        ctx.runtime.shutdown();
        Platform.exit();
        System.exit(0);
    }

    /** bob, with a conversation that shows every kind of output block. */
    private static void sampleAgent(JunoHome home, Path repo) {
        Agent a = new Agent();
        a.id = "b0b";
        a.name = "bob";
        a.colour = "#7CFFB2";
        a.folders = List.of(repo.toString());
        a.conversationId = "c1";
        a.created = 1;
        a.status = Agent.Status.DONE;
        new AgentStore(home).save(a);
        Journal j = new Journal(home.journalsDir(a.id).resolve("c1.jsonl"));
        String file = repo.resolve("src/Login.java").toString().replace("\\", "/");
        Map<String, String> todos = new LinkedHashMap<>();
        todos.put("Find why the login fails", "completed");
        todos.put("Fix the null check", "in_progress");
        todos.put("Run the tests", "pending");
        for (AgentEvent e : List.of(
                new AgentEvent.UserText("Fix the login bug: users with a blank name can't sign in.", "user"),
                new AgentEvent.Thinking("", 120, null),
                new AgentEvent.Message("I'll look at **Login.java** first.", null),
                new AgentEvent.ToolUse("t1", "Read", "{\"file_path\":\"" + file + "\"}", null),
                new AgentEvent.ToolResult("t1", "1 package x;\n2 class Login {}\n3 // more", false, null),
                new AgentEvent.Todos(todos, null),
                new AgentEvent.ToolUse("t2", "Edit", "{\"file_path\":\"" + file + "\"}", null),
                new AgentEvent.Diff("t2", file, "if (name.isEmpty()) return;\nsignIn(name);",
                        "if (name == null || name.isBlank()) return;\nsignIn(name);", false, null),
                new AgentEvent.ToolResult("t2", "ok", false, null),
                new AgentEvent.ToolUse("t3", "Bash", "{\"command\":\"mvn -q test\"}", null),
                new AgentEvent.ToolResult("t3", "Tests run: 12, Failures: 0\nTests run: 4, Failures: 0\nTests run: 9, "
                        + "Failures: 0\nTests run: 2, Failures: 0\nBUILD SUCCESS", false, null),
                new AgentEvent.Permission("p1", "Bash", "{\"command\":\"git push\"}", "Bash(git push:*)", "any git push", "allowed once"),
                new AgentEvent.Message("Fixed: blank names are now refused before sign-in.\n\n- `Login.java`: null-safe check\n"
                        + "- tests pass", null),
                new AgentEvent.Notice("🔗 bob ↔ jim linked by you.", "info"))) {
            j.append(e);
        }
        j.close();
        // An earlier conversation, for /conversations; its session isn't recorded (from before Juno recorded them).
        Journal earlier = new Journal(home.journalsDir(a.id).resolve("c0.jsonl"));
        earlier.append(new AgentEvent.UserText("Set up the project: a Maven build with JUnit 5.", "user"));
        earlier.append(new AgentEvent.Message("Done: `pom.xml` with JUnit 5, and one test.", null));
        earlier.close();
    }

    private static javafx.scene.control.ToggleButton toggle(MainWindow w, String text) {
        for (javafx.scene.Node n : w.root().lookupAll(".toggle-button"))
            if (n instanceof javafx.scene.control.ToggleButton t && text.equals(t.getText())) return t;
        throw new IllegalStateException("no toggle " + text);
    }

    private static void run(Runnable r) throws Exception {
        CountDownLatch l = new CountDownLatch(1);
        Platform.runLater(() -> {
            try { r.run(); } finally { l.countDown(); }
        });
        l.await(30, TimeUnit.SECONDS);
    }

    private static void shotAndClose(String title, String name) throws Exception {
        Window w = Window.getWindows().stream().filter(x -> x instanceof Stage s && title.equals(s.getTitle())).findFirst()
                .orElseThrow();
        shot(name, w);
        run(w::hide);
    }

    private static void shot(String name, Window w) throws Exception {
        WritableImage[] img = new WritableImage[1];
        run(() -> img[0] = w.getScene().snapshot(null));
        PixelReader pr = img[0].getPixelReader();
        int width = (int) img[0].getWidth(), height = (int) img[0].getHeight();
        BufferedImage bi = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) bi.setRGB(x, y, pr.getArgb(x, y));
        ImageIO.write(bi, "png", out.resolve(name + ".png").toFile());
        System.out.println("wrote " + name);
    }
}
