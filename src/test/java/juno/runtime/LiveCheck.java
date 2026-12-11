package juno.runtime;

import juno.model.Agent;
import juno.model.Settings;
import juno.provider.AgentEvent;
import juno.provider.claude.ClaudeCodeProvider;
import juno.skills.SkillLibrary;
import juno.store.JunoHome;
import juno.store.TokenStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Not a unit test: the real Claude Code CLI (haiku, low effort) behind the runtime, with a scratch Juno home and the
 * Claude config folder in {@code CLAUDE_CONFIG_DIR}. Checks a plain task with a permission prompt, a message typed
 * mid-turn, /assign with its report back to Juno, a link and a message between agents, and Juno collecting reports.
 * Usage: {@code java ... juno.runtime.LiveCheck <scratch dir> [claude executable]}.
 */
public final class LiveCheck {
    private static final List<String> permissions = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        Path scratch = Path.of(args[0]);
        Path repo = Files.createDirectories(scratch.resolve("repo"));
        Path other = Files.createDirectories(scratch.resolve("other"));
        git(repo, "init", "-q", "-b", "main");
        Files.writeString(repo.resolve("README.md"), "# demo\n");
        git(repo, "add", ".");
        git(repo, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "init");

        JunoHome home = new JunoHome(scratch.resolve("home"));
        Settings settings = new Settings();
        if (args.length > 1) settings.claudePath = args[1];
        AgentRuntime rt = new AgentRuntime(home, new ClaudeCodeProvider(), () -> settings, new SkillLibrary(home), TokenStore.NONE);
        rt.addListener(new AgentRuntime.Listener() {
            @Override public void event(Agent a, AgentEvent e) {
                if (e instanceof AgentEvent.Permission p && p.answer() == null) {
                    permissions.add(a.name + ": " + p.tool() + " " + p.input());
                    new Thread(() -> rt.answer(a, p.requestId(), AgentRuntime.Answer.ALLOW_ONCE, null)).start();
                }
            }
        });
        rt.start();
        PaneCommands pc = new PaneCommands(rt);
        Agent juno = rt.juno();
        rt.edit(juno, new AgentRuntime.AgentSetup("Juno", null, List.of(), "haiku", "low", null, null));
        Agent bob = rt.create(new AgentRuntime.AgentSetup("bob", null, List.of(repo.toString()), "haiku", "low", null, null));
        Agent jim = rt.create(new AgentRuntime.AgentSetup("jim", null, List.of(other.toString()), "haiku", "low", null, null));

        System.out.println("== 1. a plain task (default permissions)");
        pc.handle(bob, "Create a file hello.txt containing the word hi. Nothing else.");
        waitDone(rt, bob);
        System.out.println("status " + bob.statusText() + " · hello.txt " + Files.exists(repo.resolve("hello.txt"))
                + " · permissions asked: " + permissions);
        System.out.println("reply: " + last(rt, bob));

        System.out.println("== 2. typing while it works");
        pc.handle(bob, "Run `sleep 6` with Bash, then tell me the result in one line.");
        Thread.sleep(3000);
        System.out.println("working when typed: " + bob.turnOpen);
        pc.handle(bob, "Also end your final answer with the word BANANA.");
        waitDone(rt, bob);
        System.out.println("status " + bob.statusText() + " · reply: " + last(rt, bob));

        System.out.println("== 3. /assign and the report back to Juno");
        pc.handle(juno, "/assign bob Reply with the single word READY.");
        waitUntil(() -> history(rt, juno).stream().anyMatch(e -> e instanceof AgentEvent.UserText u && "report".equals(u.from())), 240);
        waitDone(rt, juno);
        System.out.println("bob " + bob.statusText() + " · juno " + juno.statusText() + " · juno says: " + last(rt, juno));

        System.out.println("== 4. a link and a message between agents");
        System.out.println("link: " + pc.handle(bob, "/cantalkto jim"));
        pc.handle(bob, "Use send_message to send jim the text: hello from bob. Then stop.");
        waitUntil(() -> history(rt, jim).stream().anyMatch(e -> e instanceof AgentEvent.UserText u
                && u.text().contains("[Message from bob]")), 240);
        waitDone(rt, jim);
        System.out.println("jim got it · jim " + jim.statusText() + " · bob " + bob.statusText());

        System.out.println("== 5. Juno collects reports");
        int before = reports(rt, juno);
        pc.handle(juno, "Ask every agent for a short report on what they are doing, then sum up in two lines.");
        waitUntil(() -> reports(rt, juno) >= before + 2, 300);
        waitDone(rt, juno);
        System.out.println("reports reached Juno: " + (reports(rt, juno) - before) + " · juno says: " + last(rt, juno));

        System.out.println("== statuses at the end: " + rt.all().stream().map(a -> a.name + "=" + a.statusText()).toList());
        rt.shutdown();
        System.exit(0);
    }

    private static int reports(AgentRuntime rt, Agent juno) {
        int n = 0;
        for (AgentEvent e : history(rt, juno)) {
            if (e instanceof AgentEvent.UserText u && "report".equals(u.from())) n += u.text().split("\\[Report from ", -1).length - 1;
        }
        return n;
    }

    private static List<AgentEvent> history(AgentRuntime rt, Agent a) {
        return rt.live(a.id).history();
    }

    private static String last(AgentRuntime rt, Agent a) {
        String s = rt.live(a.id).lastReply;
        return s == null ? "" : s.strip().replace('\n', ' ');
    }

    private static void waitDone(AgentRuntime rt, Agent a) throws InterruptedException {
        Thread.sleep(1500);
        waitUntil(() -> !a.turnOpen && a.status != Agent.Status.WORKING, 300);
    }

    private static void waitUntil(BooleanSupplier c, int seconds) throws InterruptedException {
        long until = System.currentTimeMillis() + seconds * 1000L;
        while (!c.getAsBoolean() && System.currentTimeMillis() < until) Thread.sleep(250);
        if (!c.getAsBoolean()) System.out.println("!! timed out");
    }

    private static void git(Path where, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of("git", "-C", where.toString()));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        p.waitFor();
    }
}
