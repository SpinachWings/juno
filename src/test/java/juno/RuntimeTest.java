package juno;

import static juno.TestRuntime.waitUntil;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import juno.model.Agent;
import juno.model.PullRequestEntry;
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

    @Test
    void alwaysAllowCoversTheWholeCommandNeverDuplicatesAndClearsOthersWaiting() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            String cdAndStatus = "{\"tool_name\":\"Bash\",\"input\":{\"command\":\"cd sub && git add a.txt\"},\"tool_use_id\":\"%s\"}";
            // Two calls waiting at once (parallel tools): one "always allow" answers both.
            CompletableFuture<String> one = CompletableFuture.supplyAsync(() -> callQuietly(t, bob, cdAndStatus.formatted("a")));
            CompletableFuture<String> two = CompletableFuture.supplyAsync(() -> callQuietly(t, bob,
                    cdAndStatus.formatted("b").replace("git add a.txt", "git add -A")));
            waitUntil(() -> t.rt.live(bob.id).pendingPermissions().size() == 2);
            assertNull(t.rt.answer(bob, "a", AgentRuntime.Answer.ALLOW_AGENT, null));
            assertTrue(one.get().contains("\"behavior\":\"allow\""));
            assertTrue(two.get().contains("\"behavior\":\"allow\""), "the other request was covered by the new rules");
            // cd only looks, so it needs no rule (design §7.4).
            assertEquals(List.of("Bash(git add:*)"), bob.rules.stream().map(r -> r.rule).toList());
            assertTrue(t.rt.live(bob.id).pendingPermissions().isEmpty());
            // The same command again: no question, no new rule.
            assertTrue(callQuietly(t, bob, cdAndStatus.formatted("c")).contains("\"behavior\":\"allow\""));
            // A rule typed that is already there isn't added twice.
            CompletableFuture<String> three = CompletableFuture.supplyAsync(() -> callQuietly(t, bob,
                    "{\"tool_name\":\"Bash\",\"input\":{\"command\":\"make\"},\"tool_use_id\":\"d\"}"));
            waitUntil(() -> !t.rt.live(bob.id).pendingPermissions().isEmpty());
            assertNull(t.rt.answer(bob, null, AgentRuntime.Answer.ALLOW_AGENT, "Bash(git add:*), Bash(make:*)"));
            assertTrue(three.get().contains("\"behavior\":\"allow\""));
            assertEquals(List.of("Bash(git add:*)", "Bash(make:*)"), bob.rules.stream().map(r -> r.rule).toList());
        }
    }

    @Test
    void typingWhileAPermissionWaitsAnswersItWithWhatWasTyped() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            CompletableFuture<String> waiting = CompletableFuture.supplyAsync(() -> callQuietly(t, bob,
                    "{\"tool_name\":\"Bash\",\"input\":{\"command\":\"rm -rf build\"},\"tool_use_id\":\"i1\"}"));
            waitUntil(() -> !t.rt.live(bob.id).pendingPermissions().isEmpty());
            new PaneCommands(t.rt).handle(bob, "don't do this yet");
            String said = waiting.get();
            assertTrue(said.contains("\"behavior\":\"deny\"") && said.contains("wrote to you instead")
                    && said.contains("don't do this yet"), said);
            assertTrue(t.rt.live(bob.id).pendingPermissions().isEmpty());
        }
    }

    @Test
    void anAgentAddsAPrItOpenedElsewhereOnlyForItsOwnRepositories() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            Path repo = Path.of(bob.folders.get(0));
            juno.git.Git.run(repo, "init", "-q");
            juno.git.Git.run(repo, "remote", "add", "origin", "git@github.com:Acme/API.git");
            String other = "{\"url\":\"https://github.com/acme/web/pull/3\",\"title\":\"Fix\",\"branch\":\"fix\"}";
            // Project B isn't in bob's folders: refused, and he's told to ask for the folder.
            String refused = TestRuntime.text(t.call(bob, "add_pr", other));
            assertTrue(refused.contains("acme/web") && refused.contains("add that project's folder"), refused);
            assertTrue(t.rt.pullRequests().isEmpty());
            // Once the folder is added, the same call goes in.
            Path b = java.nio.file.Files.createDirectories(dir.resolve("work").resolve("web"));
            juno.git.Git.run(b, "init", "-q");
            juno.git.Git.run(b, "remote", "add", "origin", "https://github.com/acme/web.git");
            assertNull(t.rt.edit(bob, new AgentRuntime.AgentSetup("bob", null, List.of(repo.toString(), b.toString()),
                    "", "", null, null)));
            assertTrue(TestRuntime.text(t.call(bob, "add_pr", other)).contains("Added acme/web #3"));
            PullRequestEntry e = t.rt.pullRequests().get(0);
            assertEquals("https://github.com/acme/web/pull/3", e.url);
            assertEquals("fix", e.branch);
            assertTrue(TestRuntime.text(t.call(bob, "add_pr", other)).contains("already"));
            // Its own repository, matched whatever the remote's form and case.
            assertTrue(TestRuntime.text(t.call(bob, "add_pr", "{\"url\":\"https://github.com/acme/api/pull/9\"}")).contains("Added"));
            assertTrue(TestRuntime.text(t.call(bob, "add_pr", "{\"url\":\"https://github.com/acme/api\"}")).contains("isn't a pull request"));
        }
    }

    @Test
    void autoModeRefusedFallsBackToAskAndSendsTheMessageAgain() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            t.provider.refuseAuto = true;
            Agent bob = t.agent("bob");
            assertEquals(Agent.AUTO, bob.permissionMode);
            t.rt.send(bob, "hello there", "user");
            waitUntil(() -> {
                try {
                    return Files.readString(t.provider.log(bob.id)).contains("hello there");
                } catch (java.io.IOException e) {
                    return false;
                }
            });
            assertTrue(t.rt.live(bob.id).history().stream().anyMatch(e -> e instanceof AgentEvent.Notice n
                    && n.text().contains("refused auto mode")));
            assertEquals(1, t.rt.live(bob.id).history().stream().filter(e -> e instanceof AgentEvent.UserText u
                    && u.text().equals("hello there")).count(), "shown once");
        }
    }

    @Test
    void aCardClaudeCodeStoppedWaitingOnIsClosed() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            CompletableFuture<String> waiting = CompletableFuture.supplyAsync(() -> callQuietly(t, bob,
                    "{\"tool_name\":\"Bash\",\"input\":{\"command\":\"npm install\"},\"tool_use_id\":\"x1\"}"));
            waitUntil(() -> !t.rt.live(bob.id).pendingPermissions().isEmpty());
            t.rt.send(bob, "TIMEOUT x1", "user");
            waitUntil(() -> t.rt.live(bob.id).pendingPermissions().isEmpty());
            assertTrue(waiting.get().contains("\"behavior\":\"deny\""));
            waitUntil(() -> bob.status == Agent.Status.DONE);
            // What's typed afterwards is a message again, not an answer to a card no one waits on.
            assertEquals(new PaneCommands.Outcome.Sent(), new PaneCommands(t.rt).handle(bob, "carry on"));
            waitUntil(() -> logged(t, bob, "carry on"));
        }
    }

    @Test
    void aQuestionWaitsForTheUsersAnswerAndGoesBackAsClaudeCodeExpects() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            bob.rules.add(new Agent.AgentRule("AskUserQuestion", "")); // even a rule never answers for the user
            String ask = "{\"tool_name\":\"AskUserQuestion\",\"tool_use_id\":\"%s\",\"input\":{\"questions\":["
                    + "{\"question\":\"Which cache?\",\"header\":\"Cache\",\"multiSelect\":false,\"options\":["
                    + "{\"label\":\"Redis\",\"description\":\"shared\"},{\"label\":\"In memory\",\"description\":\"simple\"}]},"
                    + "{\"question\":\"Which parts?\",\"header\":\"Parts\",\"multiSelect\":true,\"options\":["
                    + "{\"label\":\"API\",\"description\":\"\"},{\"label\":\"Jobs\",\"description\":\"\"}]}]}}";
            CompletableFuture<String> first = CompletableFuture.supplyAsync(() -> callQuietly(t, bob, ask.formatted("q1")));
            waitUntil(() -> t.rt.pendingQuestion(bob) != null);
            assertEquals(Agent.Status.PERMISSION, bob.status);
            assertTrue(t.rt.answer(bob, "q1", AgentRuntime.Answer.ALLOW_ONCE, null).contains("asked a question"),
                    "Allow once can't answer a question");
            assertNull(t.rt.answerQuestion(bob, "q1", java.util.Map.of("Which cache?", "Redis", "Which parts?", "API, Jobs")));
            String allowed = first.get();
            assertTrue(allowed.contains("\"behavior\":\"allow\""), allowed);
            assertTrue(allowed.contains("\"answers\":{\"Which cache?\":\"Redis\",\"Which parts?\":\"API, Jobs\"}"), allowed);
            assertTrue(allowed.contains("\"questions\":["), "the questions go back too");

            // Typed in the pane instead: the user's own reply to all of it, not a choice (as in Claude Code).
            CompletableFuture<String> second = CompletableFuture.supplyAsync(() -> callQuietly(t, bob, ask.formatted("q2")));
            waitUntil(() -> t.rt.pendingQuestion(bob) != null);
            assertEquals(new PaneCommands.Outcome.Sent(), new PaneCommands(t.rt).handle(bob, "neither, use files"));
            String replied = second.get();
            assertTrue(replied.contains("\"behavior\":\"deny\"") && replied.contains("in their own words")
                    && replied.contains("neither, use files"), replied);
            assertNull(t.rt.pendingQuestion(bob));
            assertFalse(logged(t, bob, "neither, use files"), "an answer, not a message");

            // Skipped: the agent is told and carries on.
            CompletableFuture<String> third = CompletableFuture.supplyAsync(() -> callQuietly(t, bob, ask.formatted("q3")));
            waitUntil(() -> t.rt.pendingQuestion(bob) != null);
            assertNull(t.rt.answerQuestion(bob, "q3", null));
            assertTrue(third.get().contains("\"behavior\":\"deny\"") && third.get().contains("skipped this question"));
        }
    }

    private static boolean logged(TestRuntime t, Agent a, String s) {
        try {
            return t.log(a).contains(s);
        } catch (Exception e) {
            return false;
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
    void aBrokenRuleIsDroppedAndRulesReachClaudeCodeInAFile() throws Exception {
        JunoHome home = new JunoHome(dir.resolve("home"));
        Agent a = new Agent();
        a.id = "a1";
        a.name = "bob";
        a.conversationId = "c1";
        a.rules.add(new Agent.AgentRule("Bash(ls:*)", ""));
        a.rules.add(new Agent.AgentRule("Bash(CHROME_BIN=\"/c/Program:*)", ""));
        a.rules.add(new Agent.AgentRule("Bash(\"C:/Program Files/x.exe\":*)", ""));
        new AgentStore(home).save(a);
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent back = t.rt.agents().get(0);
            assertEquals(List.of("Bash(ls:*)", "Bash(\"C:/Program Files/x.exe\":*)"), back.rules.stream().map(r -> r.rule).toList());
            t.rt.send(back, "hi", "user");
            waitUntil(() -> back.status == Agent.Status.DONE);
            var allow = juno.store.Json.MAPPER.readTree(java.nio.file.Files.readString(
                    t.home.agentRunDir("a1").resolve("permissions.json"))).path("permissions").path("allow");
            assertTrue(allow.toString().contains("\"Bash(\\\"C:/Program Files/x.exe\\\":*)\""), allow.toString());
        }
    }

    @Test
    void aConversationClaudeCodeDeletedStartsAFreshOneAndSaysSo() throws Exception {
        JunoHome home = new JunoHome(dir.resolve("home"));
        Agent a = new Agent();
        a.id = "a1";
        a.name = "bob";
        a.conversationId = "c1";
        a.sessionId = "gone-1";
        new AgentStore(home).save(a);
        java.nio.file.Files.createDirectories(dir.resolve("claude/projects/C--work"));
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent back = t.rt.agents().get(0);
            t.rt.send(back, "carry on", "user");
            waitUntil(() -> back.status == Agent.Status.DONE);
            assertNotEquals("gone-1", back.sessionId, "the dead session isn't resumed");
            assertTrue(t.rt.live("a1").history().stream().anyMatch(e -> e instanceof AgentEvent.Notice n
                    && n.text().contains("no longer has bob's conversation")));
            assertTrue(t.log(back).contains("carry on"), "the message still went");
            assertTrue(t.log(back).contains("[An earlier conversation, continued]"), "with a recap");
        }
        // A transcript that is there is resumed as before.
        Agent c = new Agent();
        c.id = "a2";
        c.name = "jim";
        c.conversationId = "c2";
        c.sessionId = "kept-1";
        new AgentStore(home).save(c);
        java.nio.file.Files.writeString(dir.resolve("claude/projects/C--work/kept-1.jsonl"), "{}");
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent jim = t.rt.byName("jim").orElseThrow();
            t.rt.send(jim, "hi", "user");
            waitUntil(() -> jim.status == Agent.Status.DONE);
            assertTrue(t.rt.live("a2").history().stream().noneMatch(e -> e instanceof AgentEvent.Notice n
                    && n.text().contains("no longer has")));
        }
    }

    @Test
    void clearEmptiesThePaneOnlyAndShowEarlierBringsItBack() throws Exception {
        String session;
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            t.rt.send(bob, "one", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE);
            session = bob.sessionId;
            new PaneCommands(t.rt).handle(bob, "/clear");
            assertTrue(t.rt.live(bob.id).history().isEmpty(), "the pane is empty");
            assertTrue(t.rt.live(bob.id).view().hidden() > 0);
            t.rt.send(bob, "two", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE);
            assertEquals(session, bob.sessionId, "same session: the agent remembers");
            assertTrue(t.log(bob).contains("two"));
        }
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.rt.byName("bob").orElseThrow();
            List<AgentEvent> shown = t.rt.live(bob.id).history();
            assertTrue(shown.stream().anyMatch(e -> e instanceof AgentEvent.UserText u && u.text().equals("two")));
            assertTrue(shown.stream().noneMatch(e -> e instanceof AgentEvent.UserText u && u.text().equals("one")),
                    "after a restart the pane still starts at the /clear");
            assertEquals(session, bob.sessionId);
            Journal.Tail all = t.rt.earlier(bob, AgentRuntime.WINDOW);
            assertEquals(0, all.hidden());
            assertTrue(all.events().stream().anyMatch(e -> e instanceof AgentEvent.UserText u && u.text().equals("one")));
            assertTrue(all.events().stream().anyMatch(e -> e instanceof AgentEvent.Cleared));
        }
    }

    @Test
    void aLongConversationLoadsOnlyItsEndButCountsAllOfIt() throws Exception {
        JunoHome home = new JunoHome(dir.resolve("home"));
        Agent a = new Agent();
        a.id = "a1";
        a.name = "bob";
        a.conversationId = "c1";
        new AgentStore(home).save(a);
        Journal j = new Journal(home.journalsDir("a1").resolve("c1.jsonl"));
        int total = AgentRuntime.WINDOW * 3;
        for (int i = 0; i < total; i++) {
            j.append(new AgentEvent.UserText("message " + i, "user"));
            j.append(new AgentEvent.Usage(10, 0, 0, 0, 10, 0, 0, false));
        }
        j.append(new AgentEvent.Message("the last reply", null));
        j.close();
        try (TestRuntime t = new TestRuntime(dir)) {
            var l = t.rt.live("a1");
            Journal.Tail view = l.view();
            assertEquals(AgentRuntime.WINDOW, view.events().size());
            assertEquals(2 * total + 1 - AgentRuntime.WINDOW, view.hidden());
            assertEquals(10L * total, l.conversationTokens, "the meters count the whole conversation");
            assertEquals("the last reply", l.lastReply);
            Journal.Tail more = t.rt.earlier(l.agent, AgentRuntime.WINDOW * 2);
            assertEquals(AgentRuntime.WINDOW * 2, more.events().size());
        }
    }

    @Test
    void conversationsRememberTheirSessionsAndOpenAgain() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            t.rt.send(bob, "first", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE);
            String first = bob.conversationId;
            String s1 = bob.sessionId;
            assertNotNull(s1);
            new PaneCommands(t.rt).handle(bob, "/new");
            t.rt.send(bob, "second", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE);
            String second = bob.conversationId;
            assertNotEquals(s1, bob.sessionId);

            List<AgentRuntime.ConversationInfo> list = t.rt.conversations(bob);
            assertEquals(List.of(second, first), list.stream().map(AgentRuntime.ConversationInfo::id).toList());
            assertTrue(list.get(0).current());
            assertEquals("first", list.get(1).firstMessage());
            assertEquals(AgentRuntime.Memory.KEPT, list.get(1).memory());

            assertNull(t.rt.openConversation(bob, first));
            assertEquals(first, bob.conversationId);
            assertEquals(s1, bob.sessionId, "its own session is resumed");
            assertTrue(t.rt.live(bob.id).history().stream()
                    .anyMatch(e -> e instanceof AgentEvent.UserText u && u.text().equals("first")));
            assertTrue(bob.notices.isEmpty(), "no recap when the agent remembers it");

            // Claude Code has deleted every transcript: the other one continues with a recap instead.
            Files.createDirectories(dir.resolve("claude/projects/C--work"));
            assertEquals(AgentRuntime.Memory.GONE, t.rt.conversations(bob).get(0).memory());
            assertNull(t.rt.openConversation(bob, second));
            assertNull(bob.sessionId);
            t.rt.send(bob, "go on", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE);
            String log = t.log(bob);
            String sent = log.substring(log.lastIndexOf("[An earlier conversation, continued]"));
            assertTrue(sent.contains("User: second"), sent);
            assertTrue(sent.contains("You: ok"), sent);
            assertTrue(sent.contains("go on"), sent);
        }
    }

    @Test
    void compactIsSentAloneAndNoticesWaitForTheNextMessage() throws Exception {
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            t.rt.send(bob, "hi", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE);
            bob.notices.add("[Link opened] You can now message jim.");
            assertNull(t.rt.compact(bob));
            waitUntil(() -> bob.status == Agent.Status.DONE);
            String[] sent = t.log(bob).split("\n----\n");
            assertEquals("/compact", sent[sent.length - 1], "Claude Code runs it only as the whole message");
            t.rt.send(bob, "next", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE);
            sent = t.log(bob).split("\n----\n");
            assertEquals("[Link opened] You can now message jim.\n\nnext", sent[sent.length - 1]);
        }
    }

    @Test
    void aSkillFolderStillInUseNeverStopsALaunch() throws Exception {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        try (TestRuntime t = new TestRuntime(dir)) {
            Agent bob = t.agent("bob");
            // As the brainstorming skill's mock-up server does: a program running from inside an earlier skill copy.
            Path held = Files.createDirectories(t.home.agentRunDir(bob.id).resolve("plugins/superpowers/skills/b/scripts"));
            Files.writeString(held.resolve("server.cjs"), "");
            Process holder = new ProcessBuilder(windows ? List.of("ping", "-n", "60", "127.0.0.1") : List.of("sleep", "60"))
                    .directory(held.toFile()).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            try {
                t.rt.send(bob, "hi", "user");
                waitUntil(() -> bob.status == Agent.Status.DONE);
                assertTrue(t.log(bob).contains("hi"), "it started and the message went");
                assertFalse(Files.exists(t.home.agentRunDir(bob.id).resolve("mcp.json")) && !bob.turnOpen
                        && !t.rt.live(bob.id).running(), "the token file never outlives the process");
            } finally {
                holder.destroy();
                holder.waitFor();
            }
            // Once nothing holds it, the next launch clears it.
            t.rt.newConversation(bob);
            t.rt.send(bob, "again", "user");
            waitUntil(() -> bob.status == Agent.Status.DONE);
            assertFalse(Files.exists(t.home.agentRunDir(bob.id).resolve("plugins")), "the old copy is gone");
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
