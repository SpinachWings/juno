package juno.ui;

import juno.provider.AgentEvent;
import juno.ui.pane.OutputView;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import javafx.application.Platform;
import javafx.geometry.Bounds;
import javafx.scene.Scene;
import javafx.scene.layout.StackPane;
import javafx.scene.robot.Robot;
import javafx.stage.Stage;
import org.fxmisc.flowless.VirtualizedScrollPane;
import org.fxmisc.richtext.StyleClassedTextArea;

/**
 * Not a unit test: an agent's output in a real window while output keeps coming, scrolled with the real mouse wheel
 * (JavaFX's Robot). Checks that it stays at the bottom without a frame elsewhere (no flicker), including when a block
 * higher up is re-rendered (a sub-agent's step, a tool's result), and that once scrolled up it stays exactly where it
 * is. Needs the window in front. Usage: {@code java -cp ... juno.ui.OutputScrollChecks}.
 */
public final class OutputScrollChecks {
    private static Stage stage;
    private static OutputView view;
    private static StyleClassedTextArea area;
    private static Robot robot;
    private static int failures;
    /** Frames drawn while following that weren't at the bottom. */
    private static int framesOff;
    private static boolean watching;

    public static void main(String[] args) throws Exception {
        Platform.startup(() -> {});
        run(() -> {
            stage = new Stage();
            view = new OutputView(() -> "C:/work");
            @SuppressWarnings("unchecked")
            VirtualizedScrollPane<StyleClassedTextArea> sp = (VirtualizedScrollPane<StyleClassedTextArea>) view.node();
            area = sp.getContent();
            Scene s = new Scene(new StackPane(view.node()), 700, 500);
            Theme.apply(s);
            s.addPostLayoutPulseListener(() -> {
                if (watching && !atBottom()) framesOff++;
            });
            stage.setScene(s);
            stage.show();
            stage.toFront();
            robot = new Robot();
        });
        List<AgentEvent> start = new ArrayList<>();
        start.add(new AgentEvent.UserText("build the thing", "user"));
        start.add(new AgentEvent.SubAgent("sub", "explore the code", "Explore", "look around", null));
        for (int i = 0; i < 40; i++) {
            start.add(new AgentEvent.Message("Paragraph " + i + ": " + "words that wrap across the width of the pane ".repeat(4), null));
            start.add(new AgentEvent.ToolUse("t" + i, "Bash", "{\"command\":\"echo " + i + "\"}", null));
        }
        run(() -> view.addAll(start));
        Thread.sleep(800);
        check("starts at the bottom", get(OutputScrollChecks::atBottom));

        // Following: new output at the end, and blocks higher up re-rendered, never show a frame off the bottom.
        watching = true;
        for (int i = 0; i < 30; i++) {
            int n = i;
            run(() -> {
                view.add(new AgentEvent.ToolResult("t" + n, "output " + n + "\n".repeat(n % 4) + "done", false, null));
                view.add(new AgentEvent.ToolUse("s" + n, "Read", "{\"file_path\":\"C:/work/f" + n + ".txt\"}", "sub"));
                view.add(new AgentEvent.Message("More output " + n + " " + "and more ".repeat(n % 7 * 5), null));
            });
            Thread.sleep(90);
        }
        Thread.sleep(500);
        watching = false;
        check("still at the bottom after 30 rounds of output", get(OutputScrollChecks::atBottom));
        check("no frame drawn away from the bottom meanwhile (" + framesOff + ")", framesOff == 0);

        // Scrolled up with the wheel: it stays put while output comes, even when the block on screen is re-rendered.
        Bounds b = get(() -> area.localToScreen(area.getBoundsInLocal()));
        robot(() -> robot.mouseMove(b.getMinX() + b.getWidth() / 2, b.getMinY() + b.getHeight() / 2));
        for (int i = 0; i < 6; i++) {
            robot(() -> robot.mouseWheel(-5));
            Thread.sleep(60);
        }
        Thread.sleep(400);
        check("scrolled up", !get(OutputScrollChecks::atBottom));
        double[] before = get(OutputScrollChecks::topLine);
        String was = get(() -> area.getParagraph((int) before[0]).getText());
        for (int i = 0; i < 20; i++) {
            int n = i;
            run(() -> {
                view.add(new AgentEvent.ToolResult("t" + (39 - n % 10), "late result " + n + "\nline\nline", false, null));
                view.add(new AgentEvent.ToolUse("u" + n, "Read", "{\"file_path\":\"C:/work/g" + n + ".txt\"}", "sub"));
                view.add(new AgentEvent.Message("Even more " + n, null));
            });
            Thread.sleep(90);
            if (System.getenv("TRACE") != null) {
                double[] t = get(OutputScrollChecks::topLine);
                System.out.println("  " + n + ": " + shorten(get(() -> area.getParagraph((int) t[0]).getText())) + " @" + t[1]);
            }
        }
        Thread.sleep(500);
        double[] after = get(OutputScrollChecks::topLine);
        String text = get(() -> area.getParagraph((int) after[0]).getText());
        // Lines were added above it (the sub-agent's steps), so it's the same text at the same height, not index.
        check("the line at the top stays the same (" + shorten(was) + " → " + shorten(text) + ")",
                was.equals(text) && Math.abs(before[1] - after[1]) < 3);
        check("not pulled to the bottom", !get(OutputScrollChecks::atBottom));

        // Back to the bottom with the wheel: it follows again.
        for (int i = 0; i < 60; i++) {
            robot(() -> robot.mouseWheel(10));
            Thread.sleep(20);
        }
        Thread.sleep(400);
        check("wheeled back to the bottom", get(OutputScrollChecks::atBottom));
        for (int i = 0; i < 5; i++) {
            int n = i;
            run(() -> view.add(new AgentEvent.Message("Final " + n + " " + "text ".repeat(40), null)));
            Thread.sleep(120);
        }
        Thread.sleep(400);
        check("follows new output again", get(OutputScrollChecks::atBottom));

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        Platform.runLater(() -> {
            stage.close();
            Platform.exit();
        });
        System.exit(failures == 0 ? 0 : 1);
    }

    private static String shorten(String s) {
        return s.length() > 30 ? s.substring(0, 30) + "…" : s;
    }

    /** The first visible paragraph and its offset from the top of the view. */
    private static double[] topLine() {
        Bounds p = area.getVisibleParagraphBoundsOnScreen(0);
        Bounds a = area.localToScreen(area.getBoundsInLocal());
        return new double[] {area.visibleParToAllParIndex(0), p.getMinY() - a.getMinY()};
    }

    private static boolean atBottom() {
        var visible = area.getVisibleParagraphs();
        if (visible.isEmpty()) return true;
        int last = area.visibleParToAllParIndex(visible.size() - 1);
        return last >= area.getParagraphs().size() - 1;
    }

    private static void check(String what, boolean ok) {
        System.out.println(what + ": " + ok);
        if (!ok) failures++;
    }

    private static void robot(Runnable r) throws Exception {
        run(r);
    }

    private static void run(Runnable r) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        Platform.runLater(() -> {
            try {
                r.run();
            } finally {
                done.countDown();
            }
        });
        if (!done.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("FX thread stuck");
    }

    private static <T> T get(Supplier<T> s) throws Exception {
        Object[] out = new Object[1];
        run(() -> out[0] = s.get());
        @SuppressWarnings("unchecked") T t = (T) out[0];
        return t;
    }
}
