package juno;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import juno.comms.JunoMcpServer;
import juno.model.Agent;
import juno.model.Settings;
import juno.provider.AgentEvent;
import juno.provider.claude.ClaudeCodeProvider;
import juno.runtime.AgentRuntime;
import juno.skills.SkillLibrary;
import juno.store.Json;
import juno.store.JunoHome;
import juno.store.SettingsStore;
import juno.store.TokenStore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * A runtime for tests (not a test): a scratch Juno home and {@link FakeClaude} in place of Claude Code, with helpers to
 * call Juno's MCP tools as an agent and to wait for things to happen.
 */
public final class TestRuntime implements AutoCloseable {
    public final Path dir;
    public final JunoHome home;
    public final Settings settings;
    public final FakeProvider provider;
    public final AgentRuntime rt;

    public TestRuntime(Path dir) throws Exception {
        this.dir = dir;
        home = new JunoHome(dir.resolve("home"));
        SettingsStore store = new SettingsStore(home);
        settings = store.load();
        Files.createDirectories(dir.resolve("logs"));
        provider = new FakeProvider(new ClaudeCodeProvider(dir.resolve("claude")), dir.resolve("logs"));
        rt = new AgentRuntime(home, provider, () -> settings, new SkillLibrary(home), TokenStore.NONE);
        rt.start();
    }

    @Override
    public void close() {
        rt.shutdown();
    }

    /** A new agent with a folder of its own under the test's directory. */
    public Agent agent(String name) throws Exception {
        Path folder = Files.createDirectories(dir.resolve("work").resolve(name));
        return rt.create(new AgentRuntime.AgentSetup(name, null, List.of(folder.toString()), "", "", null, null));
    }

    /** Everything that reached the agent's (fake) Claude Code, in order. */
    public String log(Agent a) throws Exception {
        Path p = provider.log(a.id);
        return Files.exists(p) ? Files.readString(p) : "";
    }

    public List<String> replies(Agent a) {
        List<String> out = new ArrayList<>();
        for (AgentEvent e : rt.live(a.id).history()) if (e instanceof AgentEvent.Message m) out.add(m.text());
        return out;
    }

    public List<String> notices(Agent a) {
        List<String> out = new ArrayList<>();
        for (AgentEvent e : rt.live(a.id).history()) if (e instanceof AgentEvent.Notice n) out.add(n.text());
        return out;
    }

    public List<String> tools(Agent a) throws Exception {
        JsonNode tools = Json.MAPPER.readTree(post(token(a), "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").body())
                .path("result").path("tools");
        List<String> out = new ArrayList<>();
        tools.forEach(t -> out.add(t.path("name").asText()));
        return out;
    }

    /** Calls one of Juno's MCP tools as the agent; returns the tool result. */
    public JsonNode call(Agent a, String tool, String args) throws Exception {
        ObjectNode c = Json.MAPPER.createObjectNode();
        c.put("jsonrpc", "2.0");
        c.put("id", 3);
        c.put("method", "tools/call");
        c.putObject("params").put("name", tool).set("arguments", Json.MAPPER.readTree(args));
        return Json.MAPPER.readTree(post(token(a), c.toString()).body()).path("result");
    }

    public static String text(JsonNode result) {
        return result.path("content").get(0).path("text").asText();
    }

    private String token(Agent a) throws Exception {
        var f = AgentRuntime.class.getDeclaredField("mcp");
        f.setAccessible(true);
        return ((JunoMcpServer) f.get(rt)).register(a.id);
    }

    private HttpResponse<String> post(String token, String body) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(rt.mcpUrl()))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
    }

    public static void waitUntil(BooleanSupplier c) throws InterruptedException {
        long until = System.currentTimeMillis() + 20_000;
        while (!c.getAsBoolean() && System.currentTimeMillis() < until) Thread.sleep(25);
        assertTrue(c.getAsBoolean(), "timed out");
    }
}
