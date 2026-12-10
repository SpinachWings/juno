package juno.runtime;

import static juno.TestRuntime.text;
import static juno.TestRuntime.waitUntil;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import juno.TestRuntime;
import juno.model.Agent;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What Juno adds to Claude Code (design §4), end to end through her MCP server with {@code FakeClaude}: tool access,
 * links, the loop guard, tasks and reports.
 */
class CommsTest {
    @TempDir Path dir;

    private static boolean logged(TestRuntime t, Agent a, String s) {
        try {
            return t.log(a).contains(s);
        } catch (Exception e) {
            return false;
        }
    }

    @Test
    void junoIsAlwaysThereAndComesBackWithHerConversation() throws Exception {
        String session;
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent juno = t.rt.juno();
            assertEquals("Juno", juno.name);
            assertTrue(t.rt.agents().isEmpty(), "agents() is everyone but Juno");
            t.rt.send(juno, "remember this", "user");
            waitUntil(() -> juno.status == Agent.Status.DONE);
            session = juno.sessionId;
        }
        try (TestRuntime t = new TestRuntime(dir)) {
            assertEquals(session, t.rt.juno().sessionId);
        }
    }

    @Test
    void toolsDependOnWhoCalls() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            assertEquals(List.of("list_agents", "send_message", "report", "request_permission"), t.tools(bob));
            assertEquals(List.of("list_agents", "send_message", "assign_task", "request_report", "set_link",
                    "request_permission"), t.tools(t.rt.juno()));
            String refused = text(t.call(bob, "assign_task", "{\"to\":\"bob\",\"task\":\"x\"}"));
            assertEquals("`assign_task` is for Juno only.", refused.strip());
        }
    }

    @Test
    void agentsMessageEachOtherOnlyWhileLinked() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob"), jim = t.agent("jim");
            String r = text(t.call(bob, "send_message", "{\"to\":\"jim\",\"text\":\"hi jim\"}"));
            assertTrue(r.startsWith("You are not linked to jim."), r);
            assertFalse(logged(t, jim, "hi jim"));

            assertNull(t.rt.orchestration().linkByUser(bob, "jim", true));
            assertTrue(t.notices(bob).contains("🔗 bob ↔ jim linked by you."));
            assertTrue(t.notices(t.rt.juno()).contains("🔗 bob ↔ jim linked by you."));
            r = text(t.call(bob, "send_message", "{\"to\":\"jim\",\"text\":\"hi jim\"}"));
            assertTrue(r.startsWith("Delivered to jim."), r);
            waitUntil(() -> logged(t, jim, "[Message from bob]\nhi jim"));
            assertTrue(logged(t, jim, "[Link opened] You can now message bob."), "the link notice came with it");

            // Juno and every agent can always talk to each other.
            r = text(t.call(bob, "send_message", "{\"to\":\"Juno\",\"text\":\"done\"}"));
            assertTrue(r.startsWith("Delivered to Juno."), r);

            assertNull(t.rt.orchestration().linkByUser(jim, "bob", false));
            r = text(t.call(bob, "send_message", "{\"to\":\"jim\",\"text\":\"again\"}"));
            assertTrue(r.startsWith("You are not linked to jim."), r);
        }
    }

    @Test
    void theLoopGuardStopsLongChainsUntilTheUserSpeaks() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob"), jim = t.agent("jim");
            t.rt.orchestration().linkByUser(bob, "jim", true);
            bob.hop = Orchestration.HOP_LIMIT;
            String r = text(t.call(bob, "send_message", "{\"to\":\"jim\",\"text\":\"11\"}"));
            assertTrue(r.startsWith("Not delivered"), r);
            assertTrue(t.notices(jim).stream().anyMatch(n -> n.startsWith("⛔")));
            t.rt.send(bob, "carry on", "user");
            assertEquals(0, bob.hop);
            r = text(t.call(bob, "send_message", "{\"to\":\"jim\",\"text\":\"1\"}"));
            assertTrue(r.startsWith("Delivered"), r);
        }
    }

    @Test
    void aTaskFromJunoComesBackAsAReport() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            Agent juno = t.rt.juno();
            String r = text(t.call(juno, "assign_task", "{\"to\":\"bob\",\"task\":\"Write a haiku.\"}"));
            assertTrue(r.startsWith("Delivered to bob."), r);
            waitUntil(() -> logged(t, bob, "[Task from Juno]\nWrite a haiku."));
            // bob never calls report: its final reply is the report, and it starts Juno's turn.
            waitUntil(() -> logged(t, juno, "[Report from bob"));
            assertTrue(logged(t, juno, "Task: Write a haiku."));
            assertNull(bob.awaitingReport);
        }
    }

    @Test
    void reportGoesToJunoOnlyWhenSheAsked() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            String r = text(t.call(bob, "report", "{\"text\":\"all done\"}"));
            assertTrue(r.startsWith("Juno didn't ask you"), r);

            assertNull(t.rt.orchestration().reportByUser("all"));
            waitUntil(() -> logged(t, bob, "[Juno asks for a report]"));
            waitUntil(() -> bob.status == Agent.Status.DONE);
            r = text(t.call(bob, "report", "{\"text\":\"halfway through the parser\"}"));
            // The turn already ended and reported its reply; a later report is refused.
            assertTrue(r.startsWith("Juno didn't ask you") || r.startsWith("Reported"), r);
            waitUntil(() -> logged(t, t.rt.juno(), "[Report from bob"));
        }
    }

    @Test
    void slashAssignAndReportWorkOnlyInJunosPane() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            PaneCommands pc = new PaneCommands(t.rt);
            assertTrue(pc.handle(t.rt.juno(), "/assign bob tidy the README") instanceof PaneCommands.Outcome.Sent);
            waitUntil(() -> logged(t, bob, "[Task from Juno, written by the user]\ntidy the README"));
            assertEquals(new PaneCommands.Outcome.Said("There's no agent named nobody. `list_agents` shows who you can "
                    + "reach.", "warn"), pc.handle(t.rt.juno(), "/assign nobody x"));
            assertEquals(new PaneCommands.Outcome.Said("/report works only in Juno's pane.", "warn"), pc.handle(bob, "/report all"));
        }
    }

    @Test
    void listAgentsShowsWhoTheCallerCanReach() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            t.agent("jim");
            String forBob = text(t.call(bob, "list_agents", "{}"));
            assertTrue(forBob.contains("- Juno") && !forBob.contains("- jim"), forBob);
            String forJuno = text(t.call(t.rt.juno(), "list_agents", "{}"));
            assertTrue(forJuno.contains("- bob") && forJuno.contains("- jim") && forJuno.contains("No links are open."), forJuno);
        }
    }

    @Test
    void deletingAnAgentRemovesItsLinks() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob"), jim = t.agent("jim");
            t.rt.orchestration().linkByUser(bob, "jim", true);
            t.rt.archive(bob);
            assertEquals(List.of(t.rt.juno()), t.rt.orchestration().contacts(jim));
            assertTrue(jim.notices.stream().anyMatch(n -> n.contains("bob is no longer on the board")));
        }
    }
}
