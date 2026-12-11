package juno;

import static org.junit.jupiter.api.Assertions.*;

import juno.model.*;
import juno.store.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SettingsStoreTest {
    @TempDir Path tmp;

    @Test
    void roundTripKeepsEverythingAndNeverWritesTokens() throws Exception {
        JunoHome home = new JunoHome(tmp);
        SettingsStore store = new SettingsStore(home);
        Settings s = store.load();
        Key k = new Key();
        k.label = "bot";
        k.token = TokenStore.keyringReference("abc");
        s.keys.add(k);
        s.claudePath = "C:/tools/claude.exe";
        s.folders.add(tmp.toString());
        store.save(s);

        Settings back = store.load();
        assertNotNull(back.keys.get(0).id);
        assertEquals("keyring:juno/key/abc", back.keys.get(0).token);
        assertEquals("C:/tools/claude.exe", back.effectiveClaudePath());
        assertEquals(List.of(tmp.toString()), back.folders);
        assertEquals(0, Files.list(tmp).filter(f -> f.toString().endsWith(".tmp")).count(), "no temp files left");
    }

    @Test
    void oldSettingsLoadWithoutTheirProfilesAndProjects() throws Exception {
        JunoHome home = new JunoHome(tmp);
        Files.writeString(home.settingsFile(), "{\"version\":1,\"system\":{\"claudePath\":\"x\"},\"profiles\":[{\"name\":\"coder\"}],"
                + "\"projects\":[{\"name\":\"api\"}],\"keys\":[{\"id\":\"k\",\"label\":\"me\"}]}");
        Settings s = new SettingsStore(home).load();
        assertEquals("me", s.keys.get(0).label, "what still exists is kept");
        assertEquals("claude", s.effectiveClaudePath());
    }

    @Test
    void keyValidation() {
        Key k = new Key();
        k.id = "1";
        k.label = "me";
        assertFalse(Validation.key(k, List.of(), false, "").isEmpty(), "needs a token");
        assertTrue(Validation.key(k, List.of(), true, "").isEmpty());
        assertTrue(Validation.key(k, List.of(), false, "GH_TOKEN").isEmpty());
        assertFalse(Validation.key(k, List.of(), false, "9 bad").isEmpty());
        k.gitName = "Bot";
        assertFalse(Validation.key(k, List.of(), true, "").isEmpty(), "name without email");
    }

    @Test
    void mcpUrls() {
        Key k = new Key();
        assertEquals(Optional.of("https://api.githubcopilot.com/mcp/"), McpUrls.forKey(k));
        k.host = "acme.ghe.com";
        assertEquals(Optional.of("https://copilot-api.acme.ghe.com/mcp"), McpUrls.forKey(k));
        k.host = "git.corp.example";
        assertEquals(Optional.empty(), McpUrls.forKey(k));
        k.mcpUrlOverride = "https://x.example/mcp";
        assertEquals(Optional.of("https://x.example/mcp"), McpUrls.forKey(k));
        Key g = new Key();
        g.kind = Key.Kind.GITLAB;
        g.host = "gitlab.example.org";
        assertEquals(Optional.of("https://gitlab.example.org/api/v4/mcp"), McpUrls.forKey(g));
    }
}
