package juno.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import juno.model.Agent;
import juno.prompts.Prompts;
import juno.provider.AgentEvent;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The built-in prompts and the command list (design §8, §11). */
class PromptsAndCommandsTest {
    @TempDir Path dir;

    @Test
    void systemPromptsRenderWithContacts() {
        Agent bob = new Agent();
        bob.id = "b";
        bob.name = "bob";
        String p = AgentPrompts.systemPrompt(bob, "Juno, jim");
        assertTrue(p.startsWith("You are bob,"), p);
        assertTrue(p.contains("Right now you can talk to: Juno, jim."));
        assertTrue(p.contains("ask with the\n  `AskUserQuestion` tool and wait for the answer"), "agents ask with the card");
        assertTrue(AgentPrompts.result("request_permission", "skipped", Map.of()).contains("skipped this question"));
        assertFalse(p.contains("{{"));
        Agent juno = new Agent();
        juno.id = Orchestration.JUNO;
        assertTrue(AgentPrompts.systemPrompt(juno, "").startsWith("You are Juno, the orchestrator"));
    }

    @Test
    void everyPromptFileIsUsedAndRenders() {
        for (String f : List.of("agent.md", "juno.md", "resume-recap.md", "wrappers/report-request.md")) {
            assertFalse(Prompts.load(f).isBlank(), f);
        }
        Agent a = new Agent();
        a.name = "bob";
        assertTrue(AgentPrompts.command("checkforcomments", a, "only #42").endsWith("only #42"));
        assertTrue(AgentPrompts.command("checkformergeconflicts", a, "").contains("merge conflicts"));
        assertTrue(AgentPrompts.wrapper("task", Map.of("task", "x", "by_user", false)).startsWith("[Task from Juno]"));
        assertTrue(AgentPrompts.wrapper("link", "opened", Map.of("other", "jim")).contains("jim"));
        assertTrue(AgentPrompts.wrapper("activate-skill", Map.of("skill", "superpowers:using-superpowers"))
                .startsWith("[Skill] From this message on, load and follow the `superpowers:using-superpowers` skill"));
    }

    @Test
    void theCommandListIsSmall() {
        assertEquals(List.of("cantalkto", "stoptalkingto", "checkforcomments", "checkformergeconflicts", "activate",
                        "stop", "resume",
                        "login", "logout", "clear", "new", "conversations", "compact", "worktreesandbranches", "help", "assign", "report"),
                CommandRegistry.all().stream().map(CommandRegistry.Command::name).toList());
        assertEquals(new PaneCommands.Parsed("assign", "bob fix it"), PaneCommands.parse("/Assign bob fix it"));
    }

    @Test
    void recapSaysWhatHappened() {
        Agent a = new Agent();
        a.interruptReason = "the process ended unexpectedly";
        a.statusSince = System.currentTimeMillis() - 5 * 60_000;
        String recap = AgentPrompts.recap(a, List.of(
                new AgentEvent.UserText("old task", "user"),
                new AgentEvent.UserText("fix the login bug", "user"),
                new AgentEvent.ToolUse("t1", "Read", "{\"file_path\":\"C:\\\\w\\\\src\\\\login.py\"}", null),
                new AgentEvent.ToolUse("t2", "Bash", "{\"command\":\"pytest\"}", null),
                new AgentEvent.ToolUse("t3", "Read", "{\"file_path\":\"inner\"}", "sub")), Path.of("C:/w"));
        assertTrue(recap.contains("5 min ago"), recap);
        assertTrue(recap.contains("the process ended unexpectedly"));
        assertTrue(recap.contains("Read src/login.py; Bash pytest"));
        assertFalse(recap.contains("inner"), "sub-agents' steps aren't the agent's own");
    }

    @Test
    void journalRoundTripSkipsATornLine() throws Exception {
        Path f = dir.resolve("j.jsonl");
        Journal j = new Journal(f);
        j.append(new AgentEvent.Message("hi", null));
        j.append(new AgentEvent.Usage(1, 2, 3, 4, 10, 200, 0.1, true));
        j.close();
        java.nio.file.Files.writeString(f, "{\"at\":1,\"ev\":{\"event\":\"mess", java.nio.file.StandardOpenOption.APPEND);
        List<Journal.Entry> back = Journal.read(f);
        assertEquals(2, back.size());
        assertEquals(new AgentEvent.Message("hi", null), back.get(0).event());
    }

    @Test
    void meters() {
        assertEquals("46k / 200k · 23%", Meters.context(46_000, 200_000));
        assertEquals("950", Meters.tokens(950));
        assertEquals("1.2M", Meters.tokens(1_200_000));
    }
}
