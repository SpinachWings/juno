package juno.runtime;

import static juno.TestRuntime.text;
import static juno.TestRuntime.waitUntil;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
    void addPrTakesForksAndSshAliasesOfItsRepositories() throws Exception {
        Path a = java.nio.file.Files.createDirectories(dir.resolve("alias"));
        juno.git.Git.run(a, "init", "-q");
        juno.git.Git.run(a, "remote", "add", "origin", "git@work-gitlab:group/app.git");
        assertTrue(AgentRuntime.repositoryOf(a, "https://gitlab.example.com/group/app/-/merge_requests/4", ""));
        assertFalse(AgentRuntime.repositoryOf(a, "https://gitlab.example.com/group/web/-/merge_requests/4", ""));
        Path f = java.nio.file.Files.createDirectories(dir.resolve("fork"));
        juno.git.Git.run(f, "init", "-q");
        juno.git.Git.run(f, "remote", "add", "origin", "https://github.com/me/api.git");
        juno.git.Git.run(f, "-c", "user.name=t", "-c", "user.email=t@x", "commit", "-q", "--allow-empty", "-m", "x");
        juno.git.Git.run(f, "branch", "fix-login");
        String upstream = "https://github.com/acme/api/pull/7";
        assertTrue(AgentRuntime.repositoryOf(f, upstream, "fix-login"), "a fork with the PR's branch");
        assertFalse(AgentRuntime.repositoryOf(f, upstream, "other"), "a fork without it");
        assertFalse(AgentRuntime.repositoryOf(f, "https://github.com/acme/web/pull/7", "fix-login"), "another repository");
    }

    @Test
    void autoModeErrorsAreToldApart() {
        assertTrue(AgentRuntime.refusesAuto("Error: --permission-mode auto is not available with this model"));
        assertFalse(AgentRuntime.refusesAuto("Error: No conversation found with session ID x"));
    }

    @Test
    void agentsReadTheirSkillCopiesButNotTheirTokens() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            java.nio.file.Path run = t.home.agentRunDir(bob.id);
            List<String> rules = t.rt.ownFileRules(bob);
            java.util.function.Function<java.nio.file.Path, Boolean> reads = p -> juno.comms.PermissionRules.allows(rules,
                    "Read", juno.store.Json.MAPPER.createObjectNode().put("file_path", p.toString()), run);
            assertTrue(reads.apply(run.resolve("plugins-123").resolve("superpowers").resolve("SKILL.md")));
            assertFalse(reads.apply(run.resolve("mcp.json")));
            assertFalse(reads.apply(run.resolve("git-credential.sh")));
        }
    }

    @Test
    void toolsDependOnWhoCalls() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            assertEquals(List.of("list_agents", "send_message", "report", "add_pr", "request_permission"), t.tools(bob));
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
    void aWorkingAgentHearsOfALinkAtOnce() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob"), jim = t.agent("jim");
            t.rt.send(bob, "SLOW", "user");
            waitUntil(() -> bob.turnOpen);
            assertNull(t.rt.orchestration().linkByUser(jim, "bob", true));
            waitUntil(() -> logged(t, bob, "[Link opened] You can now message jim."));
            assertTrue(bob.notices.isEmpty(), "delivered into the running turn, not kept for later");
            assertFalse(logged(t, jim, "[Link opened]"), "jim is idle: it hears with its next message");
            assertFalse(jim.notices.isEmpty());
        }
    }

    @Test
    void slashCanTalkToSendsAnOptionalMessageWithTheLink() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            t.agent("code reviewer");
            PaneCommands pc = new PaneCommands(t.rt);
            assertTrue(pc.handle(bob, "/cantalkto code reviewer compare your API notes") instanceof PaneCommands.Outcome.Sent);
            assertTrue(t.rt.orchestration().linked(bob, t.rt.byName("code reviewer").orElseThrow()));
            waitUntil(() -> logged(t, bob, "compare your API notes"));
            assertTrue(logged(t, bob, "[Link opened] You can now message code reviewer."));
            assertEquals(new PaneCommands.Outcome.Said("bob and code reviewer are already linked.", "warn"),
                    pc.handle(bob, "/cantalkto code reviewer"));
        }
    }

    @Test
    void theLoopGuardStopsLongChainsUntilTheUserSpeaks() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob"), jim = t.agent("jim");
            t.rt.orchestration().linkByUser(bob, "jim", true);
            bob.hop = t.rt.settingsNow().hops();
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
    void slashLoginSignsInWithTheCodePastedInThePane() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            PaneCommands pc = new PaneCommands(t.rt);
            assertEquals(new PaneCommands.Outcome.Sent(), pc.handle(bob, "/login"));
            waitUntil(() -> t.notices(bob).stream().anyMatch(n -> n.startsWith("Paste code here")));
            assertTrue(t.notices(bob).stream().anyMatch(n -> n.contains("https://example.test/oauth")), "the link shows");
            assertTrue(pc.handle(bob, "/login") instanceof PaneCommands.Outcome.Said s && s.text().contains("already running"));
            pc.handle(bob, "good-code");
            waitUntil(() -> t.notices(bob).stream().anyMatch(n -> n.startsWith("Signed in as tester@example.com")));
            assertFalse(logged(t, bob, "good-code"), "the code never reaches the agent");
            assertTrue(t.notices(bob).stream().noneMatch(n -> n.contains("good-code")), "nor the output");
            assertFalse(t.rt.loginRunningIn(bob));
            // After it, typing is for the agent again.
            pc.handle(bob, "hello");
            waitUntil(() -> logged(t, bob, "hello"));
        }
    }

    @Test
    void commandsTakeTheirArgumentWithOrWithoutASpace() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            new juno.skills.SkillLibrary(t.home).refreshBundled(t.settings);
            Agent bob = t.agent("bob");
            Agent reviewer = t.agent("code reviewer");
            PaneCommands pc = new PaneCommands(t.rt);
            assertEquals(new PaneCommands.Parsed("cantalkto", "code reviewer hi"),
                    pc.glued(bob, "/cantalktocode reviewer hi"));
            assertEquals(new PaneCommands.Parsed("report", "all"), pc.glued(bob, "/reportall"));
            assertEquals(new PaneCommands.Parsed("assign", "Bob fix the login"),
                    pc.glued(bob, "/assignBob fix the login"), "case of the name doesn't matter");
            assertEquals(new PaneCommands.Parsed("activate", "superpowers"),
                    pc.glued(bob, "/activatesuperpowers"));
            // Not followed by a name or skill: someone's own Claude Code command, left alone.
            assertEquals(new PaneCommands.Parsed("reportbug", "now"), pc.glued(bob, "/reportbug now"));
            assertEquals(new PaneCommands.Parsed("activatenosuch", ""), pc.glued(bob, "/activatenosuch"));

            pc.handle(bob, "/cantalktocode reviewer");
            assertTrue(t.rt.orchestration().linked(bob, reviewer));
            pc.handle(bob, "/stoptalkingtocode reviewer");
            assertFalse(t.rt.orchestration().linked(bob, reviewer));
            pc.handle(bob, "/reportbug now");
            waitUntil(() -> logged(t, bob, "/reportbug now"));
        }
    }

    @Test
    void activateQueuesASkillForTheNextMessage() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            new juno.skills.SkillLibrary(t.home).refreshBundled(t.settings);
            Agent bob = t.agent("bob");
            PaneCommands pc = new PaneCommands(t.rt);
            assertTrue(pc.handle(bob, "/activate superpowers") instanceof PaneCommands.Outcome.Said s
                    && s.text().startsWith("Queued: bob loads superpowers:using-superpowers"));
            assertTrue(pc.handle(bob, "/activate Superpowers") instanceof PaneCommands.Outcome.Said s
                    && s.text().startsWith("Cancelled"), "repeating cancels");
            pc.handle(bob, "/activatebrainstorming");
            assertEquals("superpowers:brainstorming", bob.pendingSkill, "v2's spelling works too");
            pc.handle(bob, "let's design the cache");
            waitUntil(() -> logged(t, bob, "load and follow the `superpowers:brainstorming` skill"));
            assertTrue(logged(t, bob, "let's design the cache"));
            assertEquals(null, bob.pendingSkill, "only for one message");
            assertTrue(pc.handle(bob, "/activate nosuch") instanceof PaneCommands.Outcome.Said s
                    && s.level().equals("warn") && s.text().contains("no skill called nosuch"));
            assertTrue(pc.handle(t.rt.juno(), "/activate superpowers") instanceof PaneCommands.Outcome.Said s
                    && s.text().startsWith("Juno has no skills"));
        }
    }

    @Test
    void aWrongCodeOrStopEndsTheLogin() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            PaneCommands pc = new PaneCommands(t.rt);
            pc.handle(bob, "/login");
            waitUntil(() -> t.notices(bob).stream().anyMatch(n -> n.startsWith("Paste code here")));
            pc.handle(bob, "wrong");
            waitUntil(() -> t.notices(bob).stream().anyMatch(n -> n.startsWith("The login didn't finish")));
            pc.handle(bob, "/login");
            waitUntil(() -> t.notices(bob).stream().filter(n -> n.startsWith("Paste code here")).count() == 2);
            pc.handle(bob, "/stop");
            waitUntil(() -> t.notices(bob).contains("Login cancelled."));
            assertFalse(t.rt.loginRunningIn(bob));
            pc.handle(bob, "/logout");
            waitUntil(() -> t.notices(bob).stream().anyMatch(n -> n.startsWith("Signed Claude Code out")));
        }
    }

    @Test
    void anExpiredLoginIsToldApartFromOtherFailures() {
        assertTrue(AgentRuntime.loginExpired("Failed to authenticate: OAuth session expired and could not be refreshed"));
        assertTrue(AgentRuntime.loginExpired("Invalid API key · Please run /login"));
        assertFalse(AgentRuntime.loginExpired("API Error: 529 overloaded"));
    }

    @Test
    void theHopLimitComesFromSettingsAndStaysInRange() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob"), jim = t.agent("jim");
            t.rt.orchestration().linkByUser(bob, "jim", true);
            t.rt.settingsNow().hopLimit = 2;
            bob.hop = 2;
            String r = text(t.call(bob, "send_message", "{\"to\":\"jim\",\"text\":\"3\"}"));
            assertTrue(r.startsWith("Not delivered") && r.contains("2 hops"), r);
            t.rt.settingsNow().hopLimit = 0;
            assertEquals(1, t.rt.settingsNow().hops());
            t.rt.settingsNow().idleMinutes = -5;
            assertEquals(60_000L, t.rt.settingsNow().idleMillis());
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
    void slashAssignTakesNamesWithSpaces() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            t.agent("code reviewer");
            PaneCommands pc = new PaneCommands(t.rt);
            assertArrayEquals(new String[] {"code reviewer", "look at the diff"}, pc.splitName("code reviewer look at the diff"));
            assertArrayEquals(new String[] {"bob", "tidy up"}, pc.splitName("bob\ttidy up"));
            assertNull(pc.splitName("code reviewer"));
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
