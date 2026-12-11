package juno;

import static juno.TestRuntime.waitUntil;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import juno.model.Agent;
import juno.provider.AgentEvent;
import juno.runtime.AgentRuntime;
import juno.runtime.Journal;
import juno.runtime.PaneCommands;
import juno.store.AgentStore;
import juno.store.JunoHome;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The runtime with {@link FakeClaude} in place of Claude Code: turns, statuses, permissions, commands, recovery. */
class RuntimeTest {
    @TempDir Path dir;

    @Test
    void aTurnEndsDoneAndLookingAtThePaneMakesItIdle() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            t.rt.send(bob, "hello", "user");
            assertEquals(Agent.Status.WORKING, bob.status);
            waitUntil(() -> bob.status == Agent.Status.DONE);
            assertTrue(bob.unread);
            assertEquals(List.of("ok"), t.replies(bob));
            assertNotNull(bob.sessionId);
            t.rt.markRead(bob);
            assertEquals(Agent.Status.IDLE, bob.status);
            assertFalse(bob.unread);
        }
    }

    @Test
    void typingWhileItWorksGoesIntoTheRunningTurn() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            t.rt.send(bob, "SLOW", "user");
            new PaneCommands(t.rt).handle(bob, "and one more thing");
            assertTrue(bob.turnOpen, "no refusal, no /hey: it went straight in");
            waitUntil(() -> {
                try {
                    return t.log(bob).contains("and one more thing");
                } catch (Exception e) {
                    return false;
                }
            });
            assertTrue(t.log(bob).indexOf("SLOW") < t.log(bob).indexOf("and one more thing"));
        }
    }

    @Test
    void anythingButJunosOwnCommandsGoesToClaudeCode() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            PaneCommands pc = new PaneCommands(t.rt);
            assertTrue(pc.handle(bob, "/review the last commit") instanceof PaneCommands.Outcome.Sent);
            waitUntil(() -> bob.status == Agent.Status.DONE);
            assertTrue(t.log(bob).contains("/review the last commit"));
            assertTrue(pc.handle(bob, "/help") instanceof PaneCommands.Outcome.Help);
            assertEquals(new PaneCommands.Outcome.Said("/assign works only in Juno's pane.", "warn"),
                    pc.handle(bob, "/assign jim x"));
            pc.handle(bob, "/checkforcomments only the newest");
            waitUntil(() -> {
                try {
                    return t.log(bob).contains("Check the review comments") && t.log(bob).contains("only the newest");
                } catch (Exception e) {
                    return false;
                }
            });
        }
    }

    @Test
    void permissionsAskOnceAndAlwaysAllowAddsARule() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            String input = "{\"tool_name\":\"Bash\",\"input\":{\"command\":\"npm install left-pad\"},\"tool_use_id\":\"t1\"}";
            CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> callQuietly(t, bob, input));
            waitUntil(() -> bob.status == Agent.Status.PERMISSION);
            assertEquals(1, t.rt.live(bob.id).pendingPermissions().size());
            assertNull(t.rt.answer(bob, null, AgentRuntime.Answer.ALLOW_AGENT, null));
            assertTrue(first.get().contains("\"behavior\":\"allow\""));
            assertEquals("Bash(npm install:*)", bob.rules.get(0).rule);
            // The same kind of call again runs without asking.
            assertTrue(callQuietly(t, bob, input.replace("left-pad", "lodash")).contains("\"behavior\":\"allow\""));
            assertTrue(t.rt.live(bob.id).pendingPermissions().isEmpty());

            CompletableFuture<String> denied = CompletableFuture.supplyAsync(() -> callQuietly(t, bob,
                    "{\"tool_name\":\"Bash\",\"input\":{\"command\":\"rm -rf build\"},\"tool_use_id\":\"t2\"}"));
            waitUntil(() -> !t.rt.live(bob.id).pendingPermissions().isEmpty());
            t.rt.answer(bob, null, AgentRuntime.Answer.DENY, null);
            assertTrue(denied.get().contains("\"behavior\":\"deny\""));
        }
    }

    private static String callQuietly(TestRuntime t, Agent a, String args) {
        try {
            return TestRuntime.text(t.call(a, "request_permission", args));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void anAgentCutOffMidTurnIsInterruptedAfterARestartAndResumes() throws Exception {
        JunoHome home = new JunoHome(dir.resolve("home"));
        Agent a = new Agent();
        a.id = "a1";
        a.name = "bob";
        a.conversationId = "c1";
        a.status = Agent.Status.WORKING;
        a.turnOpen = true;
        a.sessionId = "s1";
        new AgentStore(home).save(a);
        Journal j = new Journal(home.journalsDir("a1").resolve("c1.jsonl"));
        j.append(new AgentEvent.UserText("fix the bug", "user"));
        j.close();
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent back = t.rt.agents().get(0);
            assertEquals(Agent.Status.INTERRUPTED, back.status);
            assertTrue(back.unread);
            assertEquals("s1", back.sessionId, "the conversation is kept for Resume");
            assertEquals(new AgentEvent.UserText("fix the bug", "user"), t.rt.live("a1").history().get(0));
            assertNull(t.rt.resume(back));
            waitUntil(() -> back.status == Agent.Status.DONE);
            assertTrue(t.log(back).contains("[Resumed after an interruption]"));
        }
    }

    @Test
    void aMissingClaudeCodeFails() throws Exception {
        JunoHome home = new JunoHome(dir.resolve("home"));
        juno.model.Settings settings = new juno.model.Settings();
        settings.claudePath = dir.resolve("no-claude").toString();
        AgentRuntime real = new AgentRuntime(home, new juno.provider.claude.ClaudeCodeProvider(dir.resolve("claude")),
                () -> settings, new juno.skills.SkillLibrary(home), juno.store.TokenStore.NONE);
        real.start();
        try {
            Agent bob = real.create(new AgentRuntime.AgentSetup("bob", null, List.of(), "", "", null, null));
            real.send(bob, "hi", "user");
            assertEquals(Agent.Status.FAILED, bob.status);
            assertTrue(bob.statusDetail.contains("wasn't found"), bob.statusDetail);
            assertFalse(bob.turnOpen);
        } finally {
            real.shutdown();
        }
    }

    @Test
    void namesAreUniqueAndJunoAndAllAreTaken() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            t.agent("Big Bob");
            assertTrue(t.rt.byName("bigbob").isPresent());
            assertThrows(IllegalArgumentException.class, () -> t.agent("bigbob"));
            assertThrows(IllegalArgumentException.class, () -> t.agent("Juno"));
            assertThrows(IllegalArgumentException.class, () -> t.agent("all"));
        }
    }

    @Test
    void editingTheSetupRestartsTheProcessAtTheNextMessage() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            t.rt.send(bob, "one", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE);
            assertFalse(t.rt.pendingRestart(bob));
            Path more = Files.createDirectories(dir.resolve("more"));
            assertNull(t.rt.edit(bob, new AgentRuntime.AgentSetup("bob", "#FFFFFF",
                    List.of(bob.folders.get(0), more.toString()), "haiku", "low", null, null)));
            assertTrue(t.rt.pendingRestart(bob));
            assertEquals(List.of(bob.folders.get(0), more.toString()), bob.folders);
            assertEquals("haiku", bob.model);
            t.rt.send(bob, "two", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE);
            assertFalse(t.rt.pendingRestart(bob));
            assertEquals("juno is taken.", t.rt.edit(bob, new AgentRuntime.AgentSetup("juno", null, List.of(), "", "", null, null)));
        }
    }

    @Test
    void newStartsAFreshConversationAndDeleteRemovesTheAgent() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            t.rt.send(bob, "one", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE);
            String conversation = bob.conversationId;
            assertNull(t.rt.newConversation(bob));
            assertNull(bob.sessionId);
            assertFalse(conversation.equals(bob.conversationId));
            assertTrue(t.rt.live(bob.id).history().isEmpty());
            assertEquals("Juno can't be archived.", t.rt.archive(t.rt.juno()));
            assertNull(t.rt.archive(bob));
            assertEquals(1, t.rt.archived().size());
            assertNull(t.rt.deleteArchived(bob.id));
            assertNull(t.rt.live(bob.id));
            assertFalse(Files.exists(t.home.agentDir(bob.id)));
            assertTrue(Files.isDirectory(Path.of(bob.folders.get(0))), "its folders are never touched");
        }
    }

    @Test
    void deletingFromTheArchiveRemovesTheTranscriptsOfEveryConversation() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            t.rt.send(bob, "one", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE);
            assertNull(t.rt.newConversation(bob));
            t.rt.send(bob, "two", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE && bob.sessions.size() == 2);
            Path project = Files.createDirectories(dir.resolve("claude/projects/C--work-bob"));
            List<Path> transcripts = new java.util.ArrayList<>();
            for (String s : bob.sessions) {
                transcripts.add(Files.writeString(project.resolve(s + ".jsonl"), "{}"));
                transcripts.add(Files.createDirectories(project.resolve(s)));
            }
            Path other = Files.writeString(project.resolve("someone-else.jsonl"), "{}");
            assertNull(t.rt.archive(bob));
            assertNull(t.rt.deleteArchived(bob.id));
            for (Path p : transcripts) assertFalse(Files.exists(p), p + " is gone");
            assertTrue(Files.exists(other), "other sessions are untouched");
        }
    }

    @Test
    void anArchivedAgentComesBackWithItsConversation() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            t.rt.send(bob, "one", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE);
            String session = bob.sessionId;
            String reply = t.rt.live(bob.id).lastReply;
            assertNull(t.rt.archive(bob));
            assertNull(t.rt.live(bob.id));
            assertTrue(Files.isDirectory(t.home.archivedAgentDir(bob.id)));
            assertFalse(Files.exists(t.home.agentDir(bob.id)));
            assertThrows(IllegalArgumentException.class, () -> t.agent("bob"), "an archived agent keeps its name");
            assertEquals(reply, t.rt.lastReply(t.rt.archived().get(0)));

            assertNull(t.rt.restore(bob.id));
            assertTrue(t.rt.archived().isEmpty());
            Agent back = t.rt.live(bob.id).agent;
            assertEquals(session, back.sessionId);
            assertEquals(0, back.archivedAt);
            assertFalse(t.rt.live(bob.id).history().isEmpty());
        }
    }
}
