package juno.ui.pane;

import com.fasterxml.jackson.databind.JsonNode;
import juno.provider.AgentEvent;
import juno.store.Json;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * An agent's events, rendered the way Claude Code's terminal shows them (design §7.3): {@code >} for what was sent,
 * {@code ●} for replies and tool calls, {@code ⎿} for results. File edits are the exception: they show as coloured
 * diffs. Sub-agents' events nest inside their call. {@link #add} marks the first top-level block that changed, so the
 * view re-renders only from there.
 */
final class OutputModel {
    /** Result lines shown before "+N lines". */
    static final int PREVIEW_LINES = 3;
    static final int NEW_FILE_PREVIEW = 30;

    private final java.util.function.Supplier<String> folder;
    private final Runnable changed;
    final List<Block> blocks = new ArrayList<>();
    private final Map<String, ToolBlock> tools = new HashMap<>();
    private final Map<String, SubAgentBlock> subAgents = new HashMap<>();
    private final Map<String, DiffBlock> diffsByTool = new HashMap<>();
    private final Map<String, PermissionBlock> permissions = new HashMap<>();
    private final Map<String, TodosBlock> lastTodos = new HashMap<>();
    /** First top-level index changed since the last render, or -1. */
    private int dirtyFrom = -1;

    OutputModel(java.util.function.Supplier<String> folder, Runnable changed) {
        this.folder = folder;
        this.changed = changed;
    }

    int takeDirty() {
        int d = dirtyFrom;
        dirtyFrom = -1;
        return d;
    }

    void clear() {
        blocks.clear();
        tools.clear();
        subAgents.clear();
        diffsByTool.clear();
        permissions.clear();
        lastTodos.clear();
        dirtyFrom = 0;
    }

    void add(AgentEvent e) {
        switch (e) {
            case AgentEvent.UserText u -> put(null, new UserBlock(u.text(), u.from()));
            case AgentEvent.Message m -> {
                if (!m.text().isBlank()) put(m.parent(), new MessageBlock(m.text()));
            }
            case AgentEvent.Thinking t -> put(t.parent(), new ThinkingBlock(t.text()));
            case AgentEvent.ToolUse t -> {
                if (t.name().equals("Agent") || t.name().equals("Task")) return; // shown by its SubAgent block
                ToolBlock b = new ToolBlock(t);
                tools.put(t.id(), b);
                // Edits show as diffs; a question shows as its own block (the Permission event), with its answer.
                if (!List.of("Edit", "MultiEdit", "Write", "TodoWrite", "AskUserQuestion").contains(t.name())) {
                    put(t.parent(), b);
                }
            }
            case AgentEvent.ToolResult r -> {
                SubAgentBlock sa = subAgents.get(r.toolUseId());
                if (sa != null) {
                    if (!r.text().startsWith("Async agent launched")) {
                        sa.result = r.text();
                        sa.status = r.error() ? "failed" : "done";
                        if (!sa.toggled) sa.expanded = false;
                    }
                    touch(sa);
                    return;
                }
                ToolBlock b = tools.get(r.toolUseId());
                if (b == null) return;
                b.result = r.text();
                b.error = r.error();
                DiffBlock d = diffsByTool.get(r.toolUseId());
                if (d != null && r.error()) {
                    d.error = r.text();
                    touch(d);
                } else if (b.shown) {
                    touch(b);
                } else if (r.error() && !b.tool.name().equals("TodoWrite")) {
                    put(b.tool.parent(), b);
                }
            }
            case AgentEvent.Diff d -> {
                DiffBlock b = diffsByTool.get(d.toolUseId());
                if (b != null && b.file.equals(d.file())) {
                    b.edits.add(d);
                    touch(b);
                } else {
                    b = new DiffBlock(d);
                    diffsByTool.put(d.toolUseId(), b);
                    put(d.parent(), b);
                }
            }
            case AgentEvent.SubAgent s -> {
                SubAgentBlock b = new SubAgentBlock(s);
                subAgents.put(s.toolUseId(), b);
                put(s.parent(), b);
            }
            case AgentEvent.SubAgentDone d -> {
                SubAgentBlock b = subAgents.get(d.toolUseId());
                if (b != null) {
                    b.status = d.status().equals("completed") ? "done" : d.status();
                    if (!b.toggled) b.expanded = false;
                    touch(b);
                }
            }
            case AgentEvent.Todos t -> {
                String key = String.valueOf(t.parent());
                TodosBlock prev = lastTodos.get(key);
                if (prev != null) {
                    prev.superseded = true;
                    touch(prev);
                }
                TodosBlock b = new TodosBlock(t.items());
                lastTodos.put(key, b);
                put(t.parent(), b);
            }
            case AgentEvent.Notice n -> put(null, new LineBlock(n.text(), "notice-" + n.level()));
            case AgentEvent.Cleared c -> put(null, new LineBlock("── /clear: the pane started again here ──", "notice-dim"));
            case AgentEvent.Permission p -> {
                PermissionBlock b = permissions.get(p.requestId());
                if (b == null) {
                    b = new PermissionBlock(p);
                    permissions.put(p.requestId(), b);
                    put(null, b);
                } else {
                    b.p = p;
                    touch(b);
                }
            }
            default -> { }
        }
    }

    /** A path inside the agent's folder, shown relative to it. */
    String shortPath(String path) {
        if (path == null) return "";
        String f = folder.get();
        if (f == null || f.isBlank()) return path;
        String p = path.replace('\\', '/'), base = f.replace('\\', '/');
        if (!base.endsWith("/")) base += "/";
        return p.toLowerCase(Locale.ROOT).startsWith(base.toLowerCase(Locale.ROOT)) ? p.substring(base.length()) : path;
    }

    private void put(String parent, Block b) {
        SubAgentBlock sa = parent == null ? null : subAgents.get(parent);
        b.shown = true;
        if (sa != null) {
            b.owner = sa;
            sa.children.add(b);
            touch(sa);
        } else {
            blocks.add(b);
            mark(blocks.size() - 1);
        }
    }

    /** Marks a block (or the top-level block containing it) for re-rendering. */
    void touch(Block b) {
        Block top = b;
        while (top.owner != null) top = top.owner;
        int i = blocks.indexOf(top);
        if (i >= 0) mark(i);
    }

    private void mark(int i) {
        if (dirtyFrom < 0 || i < dirtyFrom) dirtyFrom = i;
    }

    private void toggled(Block b) {
        touch(b);
        changed.run();
    }

    private static JsonNode json(String text) {
        try {
            return Json.MAPPER.readTree(text);
        } catch (Exception e) {
            return Json.MAPPER.createObjectNode();
        }
    }

    // ------------------------------------------------------------------ blocks

    abstract static class Block {
        SubAgentBlock owner;
        boolean shown;

        abstract void render(StyledDoc d, int depth);
    }

    static List<String> ind(int depth, String... more) {
        List<String> s = new ArrayList<>();
        s.add("ind" + Math.min(depth, 4));
        s.addAll(List.of(more));
        return s;
    }

    /** {@code ⎿} result lines: the first {@link #PREVIEW_LINES}, then "+N lines" that opens the rest. */
    private void resultLines(StyledDoc d, int depth, List<String> lines, String style, boolean open, Runnable toggle) {
        int show = open ? lines.size() : Math.min(lines.size(), PREVIEW_LINES);
        for (int i = 0; i < show; i++) {
            d.line(ind(depth)).add(i == 0 ? "  ⎿  " : "     ", "elbow").add(lines.get(i), style).newline();
        }
        if (lines.size() > PREVIEW_LINES) {
            d.line(ind(depth)).add("     ", "elbow");
            d.action(open ? "(show less)" : "… +" + (lines.size() - show) + " lines (click to expand)", toggle, "quiet", "toggle");
            d.newline();
        }
    }

    final class UserBlock extends Block {
        final String text, from;
        boolean expanded;

        UserBlock(String text, String from) {
            this.text = text;
            this.from = from;
            this.expanded = !from.equals("notice") && !from.equals("recap");
        }

        @Override
        void render(StyledDoc d, int depth) {
            String[] lines = text.split("\n", -1);
            boolean own = from.equals("user");
            String style = own ? "user-text" : "injected-text";
            if (own) {
                // Your own message: a rule across the pane above it and a coloured edge, so each exchange stands apart
                // from the agent's output (design §7.3).
                for (int i = 0; i < lines.length; i++) {
                    d.line(ind(depth, "user-line", "user-own", i == 0 ? "user-first" : "user-more",
                            i == lines.length - 1 ? "user-last" : "user-middle"));
                    d.add(i == 0 ? "> " : "  ", "prompt-mark").add(lines[i], style).newline();
                }
                return;
            }
            d.line(ind(depth, "gap-top", "user-line"));
            if (lines.length > 1 && !from.equals("user")) {
                d.action("> ", () -> {
                    expanded = !expanded;
                    toggled(this);
                }, "prompt-mark", "toggle");
            } else {
                d.add("> ", "prompt-mark");
            }
            d.add(lines[0], style).newline();
            if (!expanded && lines.length > 1) {
                d.line(ind(depth, "user-line")).add("  … " + (lines.length - 1) + " more lines", "quiet").newline();
                return;
            }
            for (int i = 1; i < lines.length; i++) d.line(ind(depth, "user-line")).add("  " + lines[i], style).newline();
        }
    }

    final class MessageBlock extends Block {
        final String text;

        MessageBlock(String text) {
            this.text = text;
        }

        @Override
        void render(StyledDoc d, int depth) {
            d.line(ind(depth)).newline(); // the space every block has above it
            MarkdownText.write(d, text, ind(depth), "● ", "dot-reply");
        }
    }

    final class ThinkingBlock extends Block {
        final String text;
        boolean expanded;

        ThinkingBlock(String text) {
            this.text = text;
        }

        @Override
        void render(StyledDoc d, int depth) {
            d.line(ind(depth, "gap-top"));
            if (text.isBlank()) {
                d.add("✻ Thinking…", "thinking").newline();
                return;
            }
            d.action("✻ Thinking…", () -> {
                expanded = !expanded;
                toggled(this);
            }, "thinking", "toggle");
            d.newline();
            if (expanded) for (String line : text.split("\n", -1)) d.line(ind(depth + 1)).add(line, "thinking-text").newline();
        }
    }

    final class ToolBlock extends Block {
        final AgentEvent.ToolUse tool;
        final JsonNode input;
        String result;
        boolean error;
        boolean expanded;

        ToolBlock(AgentEvent.ToolUse tool) {
            this.tool = tool;
            this.input = json(tool.input());
        }

        /** What goes in the brackets, as Claude Code writes it: {@code Bash(git status)}, {@code Read(src/A.java)}. */
        private String argument() {
            return switch (tool.name()) {
                case "Bash" -> input.path("command").asText();
                case "Read", "NotebookRead" -> shortPath(input.path("file_path").asText(input.path("notebook_path").asText()));
                case "Grep" -> "pattern: \"" + input.path("pattern").asText() + "\""
                        + (input.has("path") ? ", path: \"" + shortPath(input.path("path").asText()) + "\"" : "");
                case "Glob" -> "pattern: \"" + input.path("pattern").asText() + "\"";
                case "WebSearch" -> input.path("query").asText();
                case "WebFetch" -> input.path("url").asText();
                case "Skill" -> input.path("skill").asText(input.path("command").asText());
                default -> {
                    List<String> parts = new ArrayList<>();
                    input.fields().forEachRemaining(f -> parts.add(f.getKey() + ": " + (f.getValue().isTextual()
                            ? "\"" + f.getValue().asText() + "\"" : f.getValue().toString())));
                    yield String.join(", ", parts);
                }
            };
        }

        /** The tool's name as the terminal shows it ({@code mcp__juno__send_message} → {@code juno - send_message}). */
        private String title() {
            String n = tool.name();
            if (n.startsWith("mcp__")) {
                String[] p = n.substring(5).split("__", 2);
                return p.length == 2 ? p[0] + " - " + p[1] : n;
            }
            return n;
        }

        @Override
        void render(StyledDoc d, int depth) {
            String arg = argument();
            String firstArg = arg.split("\n", 2)[0];
            d.line(ind(depth, "gap-top"));
            d.add("● ", result == null ? "dot-running" : error ? "dot-error" : "dot-tool");
            d.add(title(), "tool-name").add("(", "tool-arg");
            if (tool.name().equals("Bash")) Highlight.write(d, firstArg, true, "tool-arg");
            else d.add(firstArg, "tool-arg");
            if (arg.contains("\n")) d.tip(arg, () -> d.add(" …", "dim"));
            d.add(")", "tool-arg").newline();
            if (result == null) return;
            List<String> lines = new ArrayList<>(java.util.Arrays.stream(result.stripTrailing().split("\n", -1))
                    .filter(x -> !x.startsWith("Shell cwd was reset to ")).toList());
            if (tool.name().equals("Read") && !error) {
                d.line(ind(depth)).add("  ⎿  ", "elbow").add("Read " + lines.size() + " lines", "tool-output").newline();
                return;
            }
            if (lines.isEmpty() || (lines.size() == 1 && lines.get(0).isBlank())) {
                d.line(ind(depth)).add("  ⎿  ", "elbow").add("(No content)", "quiet").newline();
                return;
            }
            resultLines(d, depth, lines, error ? "bad" : "tool-output", expanded, () -> {
                expanded = !expanded;
                toggled(this);
            });
        }
    }

    /** A file edit or new file: the one place the output isn't plain terminal text (design §7.3). */
    final class DiffBlock extends Block {
        final String file;
        final boolean newFile;
        final List<AgentEvent.Diff> edits = new ArrayList<>();
        String error;
        boolean expanded;

        DiffBlock(AgentEvent.Diff d) {
            this.file = d.file();
            this.newFile = d.newFile();
            edits.add(d);
        }

        @Override
        void render(StyledDoc d, int depth) {
            d.line(ind(depth, "gap-top")).add("● ", error == null ? "dot-tool" : "dot-error");
            d.add(newFile ? "Write" : "Update", "tool-name").add("(" + shortPath(file) + ")", "tool-arg").newline();
            if (error != null) {
                d.line(ind(depth)).add("  ⎿  ", "elbow").add(error.strip(), "bad").newline();
                return;
            }
            boolean hash = Highlight.hashComments(file);
            if (newFile) {
                String[] lines = edits.get(0).newText().split("\n", -1);
                d.line(ind(depth)).add("  ⎿  ", "elbow").add("Wrote " + lines.length + " lines to " + shortPath(file), "tool-output").newline();
                int show = expanded ? lines.length : Math.min(lines.length, NEW_FILE_PREVIEW);
                for (int i = 0; i < show; i++) {
                    d.line(ind(depth + 1, "diff-add-line")).add(String.format("%4d ", i + 1), "diff-num");
                    Highlight.write(d, lines[i], hash, "diff-add");
                    d.newline();
                }
                if (lines.length > NEW_FILE_PREVIEW) {
                    d.line(ind(depth + 1));
                    d.action(expanded ? "(show less)" : "… +" + (lines.length - show) + " lines (click to expand)", () -> {
                        expanded = !expanded;
                        toggled(this);
                    }, "toggle", "quiet");
                    d.newline();
                }
                return;
            }
            int added = 0, removed = 0;
            List<List<LineDiff.Line>> all = new ArrayList<>();
            for (AgentEvent.Diff e : edits) {
                List<LineDiff.Line> lines = LineDiff.withContext(LineDiff.diff(e.oldText(), e.newText()), 3);
                for (LineDiff.Line l : lines) {
                    if (l == null) continue;
                    if (l.kind() == LineDiff.Kind.ADD) added++;
                    if (l.kind() == LineDiff.Kind.DEL) removed++;
                }
                all.add(lines);
            }
            d.line(ind(depth)).add("  ⎿  ", "elbow").add("Updated " + shortPath(file) + " with " + added
                    + (added == 1 ? " addition" : " additions") + " and " + removed + (removed == 1 ? " removal" : " removals"),
                    "tool-output").newline();
            boolean firstEdit = true;
            for (List<LineDiff.Line> lines : all) {
                if (!firstEdit) d.line(ind(depth + 1)).add("     ⋯", "quiet").newline();
                firstEdit = false;
                for (LineDiff.Line l : lines) {
                    if (l == null) {
                        d.line(ind(depth + 1)).add("     ⋯", "quiet").newline();
                        continue;
                    }
                    switch (l.kind()) {
                        case DEL -> d.line(ind(depth + 1, "diff-del-line")).add(" -   ", "diff-del").add(l.text(), "diff-del");
                        case ADD -> d.line(ind(depth + 1, "diff-add-line")).add(" +   ", "diff-add").add(l.text(), "diff-add");
                        default -> {
                            d.line(ind(depth + 1, "diff-same-line")).add("     ", "diff-same");
                            Highlight.write(d, l.text(), hash, "diff-same");
                        }
                    }
                    d.newline();
                }
            }
        }
    }

    final class SubAgentBlock extends Block {
        final AgentEvent.SubAgent s;
        final List<Block> children = new ArrayList<>();
        String status = "running";
        String result;
        boolean expanded = true;
        boolean toggled;

        SubAgentBlock(AgentEvent.SubAgent s) {
            this.s = s;
        }

        @Override
        void render(StyledDoc d, int depth) {
            d.line(ind(depth, "gap-top"));
            d.add("● ", status.equals("running") ? "dot-running" : status.equals("failed") ? "dot-error" : "dot-tool");
            d.action((s.type().isBlank() ? "Task" : s.type()) + "(" + s.description() + ")", () -> {
                expanded = !expanded;
                toggled = true;
                toggled(this);
            }, "tool-name", "toggle");
            d.newline();
            if (expanded) for (Block c : children) c.render(d, depth + 1);
            String tail = status.equals("running") ? "Running…" : status.equals("failed") ? "Failed" : "Done";
            d.line(ind(depth)).add("  ⎿  ", "elbow").add(tail + (expanded ? "" : " (" + children.size() + " steps, click to expand)"),
                    status.equals("failed") ? "bad" : "tool-output").newline();
        }
    }

    final class TodosBlock extends Block {
        final Map<String, String> items;
        boolean superseded;

        TodosBlock(Map<String, String> items) {
            this.items = items;
        }

        @Override
        void render(StyledDoc d, int depth) {
            d.line(ind(depth, "gap-top")).add("● ", "dot-tool").add("Update Todos", "tool-name").newline();
            if (superseded) return;
            boolean first = true;
            for (Map.Entry<String, String> e : items.entrySet()) {
                String box = e.getValue().equals("completed") ? "☒ " : "☐ ";
                d.line(ind(depth)).add(first ? "  ⎿  " : "     ", "elbow")
                        .add(box + e.getKey(), "todo-" + e.getValue().toLowerCase(Locale.ROOT)).newline();
                first = false;
            }
        }
    }

    final class PermissionBlock extends Block {
        AgentEvent.Permission p;

        PermissionBlock(AgentEvent.Permission p) {
            this.p = p;
        }

        @Override
        void render(StyledDoc d, int depth) {
            boolean pending = p.answer() == null;
            JsonNode in = json(p.input());
            if (p.tool().equals("AskUserQuestion")) {
                renderQuestion(d, depth, in, pending);
                return;
            }
            String what = switch (p.tool()) {
                case "Bash" -> in.path("command").asText();
                case "Edit", "Write", "MultiEdit", "Read", "NotebookEdit" ->
                        shortPath(in.path("file_path").asText(in.path("notebook_path").asText()));
                case "WebFetch" -> in.path("url").asText();
                default -> p.input();
            };
            d.line(ind(depth, pending ? "perm-pending" : "perm-done", "gap-top"))
                    .add("🔐 " + p.tool() + "(", pending ? "perm-title" : "dim");
            d.shortened(what, 200, pending ? "plain" : "dim");
            d.add(")", pending ? "perm-title" : "dim").newline();
            if (pending) {
                if (p.tool().equals("Edit") || p.tool().equals("MultiEdit")) {
                    String oldText = in.path("old_string").asText(""), newText = in.path("new_string").asText("");
                    for (LineDiff.Line l : LineDiff.withContext(LineDiff.diff(oldText, newText), 2)) {
                        if (l == null) continue;
                        String st = l.kind() == LineDiff.Kind.DEL ? "diff-del" : l.kind() == LineDiff.Kind.ADD ? "diff-add" : "diff-same";
                        String pre = l.kind() == LineDiff.Kind.DEL ? " -   " : l.kind() == LineDiff.Kind.ADD ? " +   " : "     ";
                        d.line(ind(depth + 1, "perm-pending")).add(pre + l.text(), st).newline();
                    }
                }
                d.line(ind(depth, "perm-pending")).add("  ⎿  ", "elbow").add("Waiting for your answer below.", "quiet").newline();
            } else {
                d.line(ind(depth, "perm-done")).add("  ⎿  ", "elbow").add(p.answer(),
                        badAnswer(p.answer()) ? "bad" : "good").newline();
            }
        }

        /** An AskUserQuestion: each question and its choices; once answered, what was chosen. */
        private void renderQuestion(StyledDoc d, int depth, JsonNode in, boolean pending) {
            String box = pending ? "perm-pending" : "perm-done";
            boolean firstQ = true;
            for (JsonNode q : in.path("questions")) {
                d.line(ind(depth, box, firstQ ? "gap-top" : "perm-pending"))
                        .add("❓ ", pending ? "perm-title" : "dim").add(q.path("question").asText(), pending ? "perm-title" : "plain")
                        .newline();
                firstQ = false;
                if (!pending) continue;
                for (JsonNode o : q.path("options")) {
                    d.line(ind(depth + 1, box)).add("·  " + o.path("label").asText(), "plain");
                    String desc = o.path("description").asText("");
                    if (!desc.isBlank()) d.add("  —  " + desc, "quiet");
                    d.newline();
                }
            }
            if (pending) {
                d.line(ind(depth, box)).add("  ⎿  ", "elbow").add("Waiting for your answer below.", "quiet").newline();
            } else {
                d.line(ind(depth, box)).add("  ⎿  ", "elbow").add(p.answer(),
                        badAnswer(p.answer()) ? "bad" : "good").newline();
            }
        }
    }

    /** A card's outcome that means it didn't go ahead. */
    static boolean badAnswer(String a) {
        return a.startsWith("denied") || a.equals("cancelled") || a.equals("skipped") || a.startsWith("expired")
                || a.startsWith("not run");
    }

    final class LineBlock extends Block {
        final String text, style;

        LineBlock(String text, String style) {
            this.text = text;
            this.style = style;
        }

        @Override
        void render(StyledDoc d, int depth) {
            for (String l : text.split("\n", -1)) d.line(ind(depth)).add(l, style).newline();
        }
    }
}
