package juno.git;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Local git commands Juno runs itself (no network, no tokens). */
public final class Git {
    private Git() {}

    /** Runs {@code git -C folder args...}; returns stdout, or throws with stderr on failure. */
    public static String run(Path folder, String... args) throws IOException {
        return run(folder, Map.of(), 30, args);
    }

    /**
     * The same with extra environment (a null value removes the variable) and a time limit, for what may use the
     * network. Never put tokens in {@code args}: they'd show in process lists and error messages.
     */
    public static String run(Path folder, Map<String, String> env, long seconds, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of("git", "-C", folder.toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        env.forEach((k, v) -> {
            if (v == null) pb.environment().remove(k);
            else pb.environment().put(k, v);
        });
        Process p = pb.start();
        p.getOutputStream().close();
        CompletableFuture<byte[]> out = CompletableFuture.supplyAsync(() -> readAll(p.getInputStream()));
        CompletableFuture<byte[]> err = CompletableFuture.supplyAsync(() -> readAll(p.getErrorStream()));
        try {
            if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
                p.descendants().forEach(ProcessHandle::destroyForcibly);
                p.destroyForcibly();
                throw new IOException("git timed out");
            }
            if (p.exitValue() != 0) throw new IOException(new String(err.get(), StandardCharsets.UTF_8).strip());
            return new String(out.get(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        } catch (ExecutionException e) {
            throw new IOException(e.getCause());
        }
    }

    private static byte[] readAll(InputStream in) {
        try {
            return in.readAllBytes();
        } catch (IOException e) {
            return new byte[0];
        }
    }

    /** The branch checked out in {@code folder}, or the short commit when detached; "" when it is not a repository. */
    public static String currentBranch(Path folder) {
        try {
            String b = run(folder, "rev-parse", "--abbrev-ref", "HEAD").strip();
            return b.equals("HEAD") ? run(folder, "rev-parse", "--short", "HEAD").strip() : b;
        } catch (IOException e) {
            return "";
        }
    }

    public static boolean isRepository(Path folder) {
        return Files.exists(folder.resolve(".git"));
    }

    /** One worktree of a repository: its folder and the branch checked out there ("" when detached). */
    public record Worktree(Path path, String branch) {}

    /** The repository's worktrees (the main one first), or an empty list when {@code folder} isn't in a repository. */
    public static List<Worktree> worktrees(Path folder) {
        List<Worktree> out = new ArrayList<>();
        try {
            Path path = null;
            String branch = "";
            for (String line : run(folder, "worktree", "list", "--porcelain").split("\n")) {
                if (line.startsWith("worktree ")) {
                    if (path != null) out.add(new Worktree(path, branch));
                    path = Path.of(line.substring(9).strip());
                    branch = "";
                } else if (line.startsWith("branch ")) {
                    branch = line.substring(7).strip().replaceFirst("^refs/heads/", "");
                }
            }
            if (path != null) out.add(new Worktree(path, branch));
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
        return out;
    }

    /** How the lines of a file differ from its last commit (design §9), by line number from 1. */
    public record LineChanges(java.util.Set<Integer> added, java.util.Set<Integer> modified,
                              java.util.Set<Integer> deletedAfter) {
        public static final LineChanges NONE = new LineChanges(java.util.Set.of(), java.util.Set.of(), java.util.Set.of());
    }

    private static final java.util.regex.Pattern HUNK =
            java.util.regex.Pattern.compile("^@@ -\\d+(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@");

    /**
     * Lines added, changed, or followed by a deletion since the last commit, for a file in a repository. A file git
     * doesn't track counts as all added; outside a repository there are none.
     */
    public static LineChanges lineChanges(Path file) {
        Path dir = file.getParent();
        try {
            if (dir == null || run(dir, "rev-parse", "--is-inside-work-tree").strip().isEmpty()) return LineChanges.NONE;
        } catch (IOException e) {
            return LineChanges.NONE;
        }
        String name = file.getFileName().toString();
        java.util.Set<Integer> added = new java.util.HashSet<>(), modified = new java.util.HashSet<>(),
                deleted = new java.util.HashSet<>();
        try {
            if (run(dir, "ls-files", "--", name).isBlank()) {
                long lines;
                try (var s = Files.lines(file)) {
                    lines = s.count();
                }
                for (int i = 1; i <= lines; i++) added.add(i);
                return new LineChanges(added, modified, deleted);
            }
            String diff = run(dir, "diff", "-U0", "--no-color", "--no-ext-diff", "HEAD", "--", name);
            for (String line : diff.split("\n")) {
                java.util.regex.Matcher m = HUNK.matcher(line);
                if (!m.find()) continue;
                int oldCount = m.group(1) == null ? 1 : Integer.parseInt(m.group(1));
                int start = Integer.parseInt(m.group(2));
                int newCount = m.group(3) == null ? 1 : Integer.parseInt(m.group(3));
                if (newCount == 0) deleted.add(Math.max(1, start));
                for (int i = start; i < start + newCount; i++) (oldCount == 0 ? added : modified).add(i);
            }
        } catch (IOException | java.io.UncheckedIOException e) {
            return LineChanges.NONE;
        }
        return new LineChanges(added, modified, deleted);
    }
}
