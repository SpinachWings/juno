package juno.runtime;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import juno.git.Git;
import juno.model.Agent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorktreesAndBranchesTest {
    @TempDir Path dir;

    @Test
    void eachFolderShowsItsBranchAndItsRepositorysWorktrees() throws Exception {
        Path repo = Files.createDirectories(dir.resolve("repo"));
        Git.run(repo, "init", "-q", "-b", "main");
        Files.writeString(repo.resolve("a.txt"), "a");
        Git.run(repo, "add", ".");
        Git.run(repo, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "-m", "first");
        Path wt = dir.resolve("repo-feature");
        Git.run(repo, "worktree", "add", "-q", "-b", "feature", wt.toString());
        Path plain = Files.createDirectories(dir.resolve("notes"));

        Agent a = new Agent();
        a.name = "bob";
        a.folders = new java.util.ArrayList<>(List.of(repo.toString(), plain.toString(), dir.resolve("gone").toString()));
        String out = PaneCommands.worktreesAndBranches(a);
        assertTrue(out.contains("branch: main"), out);
        assertTrue(out.contains("repo-feature · feature"), out);
        assertTrue(out.contains("← this folder"), out);
        assertTrue(out.contains("not a git repository"), out);
        assertTrue(out.contains("(missing)"), out);
    }
}
