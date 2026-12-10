package juno.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The git environment (design §5.1.1), with real git and only local repositories. */
class GitAccessTest {
    @TempDir Path dir;
    private Path origin, repo;
    private String head;

    private static String git(Path where, String... args) throws IOException {
        return Git.run(where, args).strip();
    }

    @BeforeEach
    void repositories() throws Exception {
        origin = dir.resolve("owner/repo.git");
        Files.createDirectories(origin);
        git(origin, "init", "--bare", "-b", "main");
        repo = dir.resolve("checkout");
        Files.createDirectories(repo);
        git(repo, "init", "-b", "main");
        git(repo, "config", "user.name", "t");
        git(repo, "config", "user.email", "t@example.com");
        Files.writeString(repo.resolve("a.txt"), "one\n");
        git(repo, "add", ".");
        git(repo, "commit", "-m", "one");
        git(repo, "remote", "add", "origin", origin.toString());
        git(repo, "push", "-q", "origin", "main");
        head = git(repo, "rev-parse", "HEAD");
    }

    @Test
    void withoutAKeyTheUsersOwnGitSetupIsUsed() {
        assertTrue(GitAccess.forAgent(List.of(), "").isEmpty(), "nothing changes: like Claude Code");
    }

    @Test
    void withAKeyTheUsersCredentialHelpersAreCleared() throws Exception {
        git(repo, "config", "credential.helper", "!echo mine");
        Map<String, String> env = GitAccess.forAgent(List.of("github.com"), "helper.sh");
        // git applies an empty value as "forget the helpers so far"; the key's helper comes after it.
        assertEquals("credential.helper", env.get("GIT_CONFIG_KEY_0"));
        assertEquals("", env.get("GIT_CONFIG_VALUE_0"));
        assertTrue(env.get("GIT_CONFIG_VALUE_1").contains("helper.sh"));
        assertTrue(env.containsKey("SSH_AUTH_SOCK") && env.get("SSH_AUTH_SOCK") == null, "the SSH agent isn't passed in");
        assertTrue(Git.run(repo, env, 30, "config", "--get-all", "credential.helper").strip().endsWith("helper.sh'"));
    }

    @Test
    void worktreesAreListedMainFirst() throws Exception {
        Path other = dir.resolve("wt-feature");
        git(repo, "worktree", "add", "-q", "-b", "feature", other.toString());
        List<Git.Worktree> wts = Git.worktrees(repo);
        assertEquals(2, wts.size());
        assertEquals("main", wts.get(0).branch());
        assertEquals("feature", wts.get(1).branch());
        assertEquals(other.toRealPath(), wts.get(1).path().toRealPath());
        assertEquals(wts, Git.worktrees(other), "the same list from any worktree");
        assertTrue(Git.worktrees(dir.resolve("owner")).isEmpty() || Git.worktrees(dir).isEmpty());
    }

    @Test
    void lineChangesSinceTheLastCommit() throws Exception {
        Path f = repo.resolve("notes.txt");
        Files.writeString(f, "a\nb\nc\nd\n");
        git(repo, "add", ".");
        git(repo, "commit", "-q", "-m", "notes");
        Files.writeString(f, "a\nB\nc\nnew\nd\n");
        Git.LineChanges c = Git.lineChanges(f);
        assertEquals(java.util.Set.of(2), c.modified());
        assertEquals(java.util.Set.of(4), c.added());
        Files.writeString(f, "a\nb\nd\n");
        assertEquals(java.util.Set.of(2), Git.lineChanges(f).deletedAfter());
        Path untracked = Files.writeString(repo.resolve("fresh.txt"), "x\ny\n");
        assertEquals(java.util.Set.of(1, 2), Git.lineChanges(untracked).added());
        assertEquals(Git.LineChanges.NONE, Git.lineChanges(Files.writeString(dir.resolve("loose.txt"), "x")));
    }

    @Test
    void sshRemotesAreUsedOverHttpsWithAKey() throws Exception {
        Map<String, String> env = GitAccess.forAgent(List.of("github.com"), "helper.sh");
        assertEquals("file:https", env.get("GIT_ALLOW_PROTOCOL"));
        assertEquals("https://github.com/acme/api.git",
                Git.run(repo, env, 30, "ls-remote", "--get-url", "git@github.com:acme/api.git").strip());
        assertEquals("https://github.com/acme/api.git",
                Git.run(repo, env, 30, "ls-remote", "--get-url", "ssh://git@github.com/acme/api.git").strip());
        assertEquals("git@gitlab.com:acme/api.git",
                Git.run(repo, env, 30, "ls-remote", "--get-url", "git@gitlab.com:acme/api.git").strip(),
                "only the key's own host");
    }

    @Test
    void nothingIsWrittenIntoGitConfigOrRemotes() throws Exception {
        String before = git(repo, "config", "--list", "--local");
        Git.run(repo, GitAccess.forAgent(List.of("github.com"), "helper.sh"), 30, "ls-remote", "--get-url", "origin");
        assertEquals(before, git(repo, "config", "--list", "--local"));
        assertFalse(git(repo, "remote", "-v").contains("secret"));
    }

    @Test
    void aCredentialRequestNamesItsHostOnlyOverHttps() {
        assertEquals("github.com", GitAccess.parseHost("protocol=https\nhost=github.com\n"));
        assertEquals("", GitAccess.parseHost("protocol=http\nhost=github.com\n"));
        assertEquals("", GitAccess.parseHost("host=github.com\n"));
    }
}
