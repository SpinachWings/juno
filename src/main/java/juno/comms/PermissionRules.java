package juno.comms;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tool rules in Claude Code's syntax (design §7.4): {@code Tool}, {@code Bash(prefix:*)}, {@code Bash(exact)},
 * {@code Edit(glob)} for file tools (relative to the agent's folder, or absolute), {@code WebFetch(domain:host)},
 * {@code mcp__server} / {@code mcp__server__tool}. A compound Bash command is allowed only if every part matches,
 * and disallowed if any part does.
 */
public final class PermissionRules {
    private static final Pattern RULE = Pattern.compile("^([A-Za-z0-9_\\-]+)(?:\\((.*)\\))?$", Pattern.DOTALL);
    private static final List<String> FILE_TOOLS = List.of("Read", "Edit", "Write", "MultiEdit", "NotebookEdit",
            "Glob", "Grep");
    private static final List<String> EDIT_TOOLS = List.of("Edit", "Write", "MultiEdit", "NotebookEdit");
    private static final Pattern HEREDOC = Pattern.compile("<<-?\\s*['\"]?([A-Za-z_][A-Za-z0-9_]*)['\"]?");

    /** Programs whose first word is a subcommand, so a proposed rule keeps it ({@code Bash(npm install:*)}). */
    static final java.util.Set<String> SUBCOMMAND_PROGRAMS = java.util.Set.of("npm", "npx", "pnpm", "yarn", "bun",
            "deno", "git", "cargo", "go", "docker", "podman", "kubectl", "helm", "mvn", "mvnw", "gradle", "gradlew",
            "dotnet", "pip", "pip3", "uv", "poetry", "conda", "brew", "apt", "apt-get", "winget", "choco", "make",
            "cmake", "terraform", "rustup", "composer", "bundle", "rake", "rails", "swift", "flutter", "dart", "az",
            "aws", "gcloud", "gh", "glab", "claude", "systemctl");

    private PermissionRules() {}

    /** A proposed rule and its plain-words description. */
    public record Proposal(String rule, String description) {}

    /** Whether any rule in {@code rules} allows the call (every part of a compound command must be covered). */
    public static boolean allows(List<String> rules, String tool, JsonNode input, Path folder) {
        return allows(rules, tool, input, folder, folder == null ? List.of() : List.of(folder));
    }

    /**
     * As above; {@code readable} are the agent's folders: a part that only looks inside them needs no rule (design
     * §7.4).
     */
    public static boolean allows(List<String> rules, String tool, JsonNode input, Path folder, List<Path> readable) {
        if (tool.equals("Bash")) {
            String command = input.path("command").asText("");
            List<String> parts = commandParts(command);
            if (parts.isEmpty()) return false;
            List<Boolean> looks = looksInside(parts, command, folder, readable);
            for (int i = 0; i < parts.size(); i++) {
                String part = parts.get(i);
                if (looks.get(i)) continue; // looking inside its folders never asks
                if (rules.stream().noneMatch(r -> matches(r, tool, input, part, folder))) return false;
            }
            return true;
        }
        return rules.stream().anyMatch(r -> matches(r, tool, input, null, folder));
    }

    /**
     * For each part: whether it only reads ({@link #readOnly}) and only inside {@code readable}, following {@code cd}
     * from {@code folder}. Claude Code already runs such commands itself; one that reaches Juno usually reads
     * elsewhere ({@code cat ~/.ssh/id_rsa}), and that still asks. Nothing counts when the command changes where
     * programs come from ({@code PATH=. ls}).
     */
    static List<Boolean> looksInside(List<String> parts, String command, Path folder, List<Path> readable) {
        List<Boolean> out = new ArrayList<>();
        boolean env = RISKY_ENV.matcher(command).find();
        Path start = folder == null ? null : folder.toAbsolutePath().normalize();
        // Loop variables (for f in *.md; do wc -l "$f"; done) stand for what the loop goes over: inside or not.
        java.util.Set<String> loopVars = new java.util.HashSet<>();
        Matcher loop = FOR_LOOP.matcher(command);
        while (start != null && loop.find()) {
            Path from = start;
            if (words(loop.group(2)).stream().allMatch(x -> pathInside(x, from, readable, java.util.Set.of()))) {
                loopVars.add(loop.group(1));
            }
        }
        Path cwd = start;
        for (String part : parts) {
            boolean ok = !env && readOnly(part);
            List<String> w = words(withoutAssignments(bare(part)));
            String prog = w.isEmpty() ? "" : program(w.get(0));
            if (prog.equals("cd")) {
                // Moving needs no rule; after a move out of the folders (or somewhere unknown), nothing read counts.
                Path to = cwd == null || w.size() < 2 || w.get(1).contains("$") ? null : resolve(w.get(1), cwd);
                cwd = to != null && inside(to, readable) ? to : null;
            } else if (ok && !NO_FILES.contains(prog)) {
                if (cwd == null) ok = false;
                else for (String arg : withoutPatterns(prog, w.subList(1, w.size()))) {
                    if (!pathInside(arg, cwd, readable, loopVars)) { ok = false; break; }
                }
            }
            out.add(ok);
        }
        return out;
    }

    /** Programs whose first plain argument (or each {@code -e} value) is a pattern or script, not a file. */
    private static final java.util.Set<String> PATTERN_FIRST = java.util.Set.of("grep", "egrep", "fgrep", "rg", "sed", "jq");

    /** The arguments that may name files: a search's pattern and sed's or jq's script are left out. */
    private static List<String> withoutPatterns(String prog, List<String> args) {
        if (!PATTERN_FIRST.contains(prog)) return args;
        List<String> out = new ArrayList<>();
        // Patterns given with -e (or read from a file with -f, which is a path and checked): no plain pattern then.
        boolean given = args.stream().anyMatch(a -> a.equals("-e") || a.equals("--regexp") || a.equals("--expression")
                || a.equals("-f") || a.startsWith("--file"));
        boolean skipped = given;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.equals("-e") || a.equals("--regexp") || a.equals("--expression")) {
                i++; // its value is a pattern
            } else if (!skipped && !a.startsWith("-")) {
                skipped = true;
            } else {
                out.add(a);
            }
        }
        return out;
    }

    private static final Pattern FOR_LOOP = Pattern.compile("\\bfor\\s+([A-Za-z_]\\w*)\\s+in\\s+([^;\\n]*)");

    /** Variables that change what a later command runs: a command setting one gets no read-only pass. */
    private static final Pattern RISKY_ENV = Pattern.compile(
            "(?:^|[\\s;&|(])(?:export\\s+|declare\\s+-x\\s+)?(?:\\w*PATH|BASH_ENV|ENV|\\w*PAGER|LD_\\w+|DYLD_\\w+|GIT_\\w+|EDITOR|VISUAL|PROMPT_COMMAND|NODE_OPTIONS)=");

    /** Programs that read no files, so their arguments aren't paths. */
    private static final java.util.Set<String> NO_FILES = java.util.Set.of("echo", "printf", "pwd", "which", "where",
            "whereis", "type", "date", "true", "false", "sleep", "whoami", "hostname", "uname", "id", "ps", "tasklist",
            "export", "unset", "set", "basename", "dirname", "printenv");

    private static String program(String word) {
        return word.replaceFirst("(?i)\\.exe$", "").replaceFirst(".*[/\\\\]", "");
    }

    /**
     * Whether an argument, if it names a path, names one inside {@code readable}. Options count by their value
     * ({@code --file=x}); words with a variable in them can't be told, so they don't count.
     */
    private static boolean pathInside(String arg, Path cwd, List<Path> readable, java.util.Set<String> loopVars) {
        String a = arg;
        Matcher v = Pattern.compile("^\\$\\{?([A-Za-z_]\\w*)}?$").matcher(a);
        if (v.matches()) return loopVars.contains(v.group(1));
        if (a.contains(">")) return true; // a redirection writesFile already let through (2>&1, >/dev/null)
        if (a.startsWith("<")) a = a.substring(1);
        if (a.startsWith("-")) {
            int eq = a.indexOf('=');
            if (eq < 0) return true;
            a = a.substring(eq + 1);
        }
        if (a.isEmpty()) return true;
        if (a.contains("$")) return false;
        boolean pathLike = a.startsWith("/") || a.startsWith("~") || a.startsWith("\\") || a.matches("^[A-Za-z]:.*")
                || a.equals("..") || a.startsWith("../") || a.startsWith("..\\") || a.contains("/../") || a.contains("\\..\\")
                || a.endsWith("/..") || a.endsWith("\\..");
        if (!pathLike) return true; // relative, staying where it is
        if (a.equals("/dev/null") || a.equalsIgnoreCase("nul")) return true;
        Path p = resolve(a, cwd);
        return p != null && inside(p, readable);
    }

    /** The path a word names from {@code cwd}: {@code ~} is home, {@code /c/x} is {@code C:/x} on Windows. Globs stop it. */
    private static Path resolve(String word, Path cwd) {
        String w = word;
        int glob = indexOfAny(w, "*?[{");
        if (glob >= 0) w = w.substring(0, glob);
        if (w.equals("~") || w.startsWith("~/") || w.startsWith("~\\")) w = System.getProperty("user.home") + w.substring(1);
        else if (w.startsWith("~")) return null; // another user's home
        if (java.io.File.separatorChar == '\\' && w.matches("^/[A-Za-z](/.*)?$")) w = w.charAt(1) + ":" + w.substring(2) + "/";
        try {
            return cwd.resolve(w.isEmpty() ? "." : w).toAbsolutePath().normalize();
        } catch (java.nio.file.InvalidPathException e) {
            return null;
        }
    }

    private static int indexOfAny(String s, String chars) {
        for (int i = 0; i < s.length(); i++) if (chars.indexOf(s.charAt(i)) >= 0) return i;
        return -1;
    }

    private static boolean inside(Path p, List<Path> readable) {
        for (Path r : readable) {
            if (r != null && p.startsWith(r.toAbsolutePath().normalize())) return true;
        }
        return false;
    }

    /** A command's words, with quotes removed ({@code "a b"} is one word). */
    static List<String> words(String s) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        boolean any = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                if (ch == quote) quote = 0;
                else if (ch == '\\' && quote == '"' && i + 1 < s.length()) cur.append(s.charAt(++i));
                else cur.append(ch);
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
                any = true;
            } else if (Character.isWhitespace(ch)) {
                if (any || cur.length() > 0) out.add(cur.toString());
                cur.setLength(0);
                any = false;
            } else {
                cur.append(ch);
            }
        }
        if (any || cur.length() > 0) out.add(cur.toString());
        return out;
    }


    static boolean matches(String rule, String tool, JsonNode input, String commandPart, Path folder) {
        String r = rule.strip();
        if (r.startsWith("mcp__")) {
            return tool.equals(r) || tool.startsWith(r + "__") || (r.endsWith("__*") && tool.startsWith(r.substring(0, r.length() - 1)));
        }
        Matcher m = RULE.matcher(r);
        if (!m.matches()) return false;
        String name = m.group(1), arg = m.group(2);
        boolean sameTool = name.equals(tool) || (name.equals("Edit") && EDIT_TOOLS.contains(tool));
        if (!sameTool) return false;
        if (arg == null || arg.isBlank() || arg.equals("*")) return true;
        if (tool.equals("Bash")) return commandMatches(arg, withoutAssignments(bare(commandPart == null ? "" : commandPart)));
        if (FILE_TOOLS.contains(tool)) {
            String file = filePath(input);
            return file != null && pathMatches(arg, file, folder);
        }
        if (tool.equals("WebFetch") && arg.startsWith("domain:")) {
            String host = host(input.path("url").asText(""));
            String want = arg.substring(7).toLowerCase(Locale.ROOT);
            return host.equals(want) || host.endsWith("." + want);
        }
        return false;
    }

    static boolean commandMatches(String arg, String command) {
        String c = command.strip();
        if (arg.endsWith(":*")) {
            String prefix = arg.substring(0, arg.length() - 2).strip();
            return c.equals(prefix) || c.startsWith(prefix + " ");
        }
        if (arg.endsWith(" *") || arg.endsWith("*")) {
            String prefix = arg.substring(0, arg.length() - 1).strip();
            return c.equals(prefix) || c.startsWith(prefix + " ") || (!arg.endsWith(" *") && c.startsWith(prefix));
        }
        return c.equals(arg.strip());
    }

    /**
     * {@code a && b; c | d} → its parts. Quoted separators aren't split (quotes are respected), a backslash-newline
     * continues the line, the body of a here-document ({@code cat <<EOF ... EOF}) belongs to its command, and a
     * subshell's brackets are dropped ({@code (cd x && y)} → {@code cd x}, {@code y}).
     */
    static List<String> commandParts(String command) {
        List<String> out = new ArrayList<>();
        for (String raw : rawParts(command)) {
            // Commands run inside $( ) are commands too: x=$(git rev-parse HEAD) runs git.
            for (String inner : substitutions(raw)) for (String p : commandParts(inner)) if (!out.contains(p)) out.add(p);
            String part = withoutKeywords(raw);
            if (part.isEmpty() || withoutAssignments(bare(part) + " x").equals("x")) continue; // only shell syntax, or x=1
            out.add(part);
        }
        return out;
    }

    /** Shell words that start or end a block, not programs: {@code for f in *; do wc "$f"; done} runs only wc. */
    private static final Pattern LEADING_KEYWORD = Pattern.compile("^(?:if|then|else|elif|while|until|do|time|!|\\{)\\s+");
    private static final Pattern ONLY_SYNTAX = Pattern.compile(
            "^(?:done|fi|esac|then|else|do|\\{|\\}|;;|(?:for|select)\\s+[A-Za-z_][A-Za-z0-9_]*(?:\\s+in\\b.*)?|for\\s*\\(\\(.*|case\\s+.*\\s+in|[A-Za-z_][A-Za-z0-9_]*\\s*\\(\\)\\s*\\{?)$",
            Pattern.DOTALL);

    static String withoutKeywords(String part) {
        String s = part.strip();
        for (Matcher m = LEADING_KEYWORD.matcher(s); m.find(); m = LEADING_KEYWORD.matcher(s)) s = s.substring(m.end()).strip();
        return ONLY_SYNTAX.matcher(s).matches() ? "" : s;
    }

    /** The index of the bracket closing the one at {@code open} (quotes respected), or the end. */
    private static int closing(String s, int open) {
        int depth = 0;
        char quote = 0;
        for (int j = open; j < s.length(); j++) {
            char c = s.charAt(j);
            if (quote != 0) {
                if (c == '\\' && quote == '"') j++;
                else if (c == quote) quote = 0;
                continue;
            }
            if (c == '"' || c == '\'') quote = c;
            else if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return j;
        }
        return s.length() - 1;
    }

    /** The part with each {@code $( )} and backtick command as {@code _}: what's left is what the part itself runs. */
    static String bare(String part) {
        StringBuilder b = new StringBuilder();
        boolean single = false, dbl = false;
        for (int i = 0; i < part.length(); i++) {
            char ch = part.charAt(i);
            if (ch == '\\' && !single && i + 1 < part.length()) {
                b.append(ch).append(part.charAt(++i));
                continue;
            }
            if (ch == '\'' && !dbl) single = !single;
            if (ch == '"' && !single) dbl = !dbl;
            if (!single && substitutionAt(part, i, dbl)) {
                i = closing(part, i + 1);
                b.append('_');
            } else if (!single && ch == '`') {
                int end = part.indexOf('`', i + 1);
                i = end < 0 ? part.length() - 1 : end;
                b.append('_');
            } else {
                b.append(ch);
            }
        }
        return b.toString();
    }

    /** {@code $(} here, or outside double quotes a process substitution {@code <(} or {@code >(}. */
    private static boolean substitutionAt(String s, int i, boolean inDoubleQuotes) {
        if (i + 1 >= s.length() || s.charAt(i + 1) != '(') return false;
        char ch = s.charAt(i);
        return ch == '$' || (!inDoubleQuotes && (ch == '<' || ch == '>'));
    }

    /**
     * The commands inside {@code $( )}, backticks and {@code <( )} / {@code >( )} (not in single quotes; an
     * apostrophe inside double quotes is just a character).
     */
    static List<String> substitutions(String part) {
        List<String> out = new ArrayList<>();
        boolean single = false, dbl = false;
        for (int i = 0; i < part.length(); i++) {
            char ch = part.charAt(i);
            if (ch == '\\' && !single) {
                i++;
                continue;
            }
            if (ch == '\'' && !dbl) single = !single;
            if (ch == '"' && !single) dbl = !dbl;
            if (single) continue;
            if (substitutionAt(part, i, dbl)) {
                int end = closing(part, i + 1);
                // $(( )) is arithmetic, not a command.
                if (!(i + 2 < part.length() && part.charAt(i + 2) == '(')) out.add(part.substring(i + 2, Math.max(i + 2, end)));
                i = end;
            } else if (ch == '`') {
                int end = part.indexOf('`', i + 1);
                if (end > i) {
                    out.add(part.substring(i + 1, end));
                    i = end;
                }
            }
        }
        return out;
    }

    private static List<String> rawParts(String command) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        List<String> heredocs = new ArrayList<>();
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (quote != 0) {
                cur.append(ch);
                // In double quotes \" is a quote character, not the end ("a \"b\" c"): ending there split
                // python -c "...\"...\"..." into nonsense rules.
                if (ch == '\\' && quote == '"' && i + 1 < command.length()) cur.append(command.charAt(++i));
                else if (ch == quote) quote = 0;
                continue;
            }
            if (ch == '\\' && i + 1 < command.length() && command.charAt(i + 1) != '\n') {
                cur.append(ch).append(command.charAt(++i)); // \; \" \| are characters, not syntax
                continue;
            }
            if ((ch == '$' || ch == '<' || ch == '>') && i + 1 < command.length() && command.charAt(i + 1) == '(') {
                // $( ... ) (and <( ), >( )) stays whole here, separators and all; its commands are read out by commandParts.
                int end = closing(command, i + 1);
                cur.append(command, i, end + 1);
                i = end;
                continue;
            }
            if (ch == '`') {
                int end = command.indexOf('`', i + 1);
                if (end < 0) end = command.length() - 1;
                cur.append(command, i, end + 1);
                i = end;
                continue;
            }
            if (ch == '\\' && i + 1 < command.length() && command.charAt(i + 1) == '\n') {
                i++;
                cur.append(' ');
                continue;
            }
            if (ch == '"' || ch == '\'') {
                quote = ch;
                cur.append(ch);
                continue;
            }
            if (ch == '<' && i + 2 < command.length() && command.charAt(i + 1) == '<' && command.charAt(i + 2) != '<') {
                Matcher h = HEREDOC.matcher(command).region(i, command.length());
                if (h.lookingAt()) {
                    heredocs.add(h.group(1));
                    cur.append(h.group());
                    i = h.end() - 1;
                    continue;
                }
            }
            if (ch == '\n' && !heredocs.isEmpty()) {
                // Skip each here-document's body, up to the line that is only its delimiter.
                int at = i + 1;
                for (String delim : heredocs) {
                    while (at <= command.length()) {
                        int end = command.indexOf('\n', at);
                        if (end < 0) end = command.length();
                        String line = command.substring(at, end).strip();
                        at = end + 1;
                        if (line.equals(delim)) break;
                    }
                }
                heredocs.clear();
                i = Math.min(at, command.length()) - 1;
                if (!cur.toString().isBlank()) parts.add(cur.toString().strip());
                cur.setLength(0);
                continue;
            }
            if ((ch == '(' || ch == ')') && cur.toString().isBlank() || ch == ')' && !cur.toString().contains("(")) {
                continue;
            }
            boolean two = i + 1 < command.length()
                    && ((ch == '&' && command.charAt(i + 1) == '&') || (ch == '|' && command.charAt(i + 1) == '|'));
            if (two || ch == ';' || ch == '|' || ch == '\n') {
                if (!cur.toString().isBlank()) parts.add(cur.toString().strip());
                cur.setLength(0);
                if (two) i++;
                continue;
            }
            cur.append(ch);
        }
        if (!cur.toString().isBlank()) parts.add(cur.toString().strip());
        return parts;
    }

    /** Programs that only look (or set the shell up), with no arguments that would make them write or run things. */
    private static final java.util.Set<String> READ_ONLY = java.util.Set.of("cd", "pwd", "ls", "dir", "cat", "head",
            "tail", "wc", "grep", "egrep", "fgrep", "rg", "echo", "printf", "which", "where", "whereis", "type", "file",
            "stat", "du", "df", "tree", "uniq", "cut", "tr", "diff", "cmp", "comm", "basename", "dirname", "realpath",
            "readlink", "date", "true", "false", "test", "[", "sleep", "nl", "column", "jq", "md5sum", "sha1sum",
            "sha256sum", "export", "unset", "set", "whoami", "hostname", "uname", "id", "printenv", "ps", "tasklist",
            "sort", "find", "sed");
    private static final java.util.Set<String> READ_ONLY_GIT = java.util.Set.of("status", "log", "diff", "show",
            "rev-parse", "ls-files", "ls-tree", "blame", "describe", "shortlog", "grep", "merge-base", "cat-file",
            "rev-list", "branch", "remote", "tag", "config", "worktree", "stash", "reflog");

    /**
     * Whether a part of a command only reads: a program from {@link #READ_ONLY} (or a reading git subcommand) with no
     * output written to a file and none of the arguments that write or run ({@code sed -i}, {@code find -delete},
     * {@code sort -o}, {@code git branch -D}…). As Claude Code itself lets read-only commands run.
     */
    static boolean readOnly(String part) {
        // Commands inside $( ) are parts of their own, checked on their own.
        String s = withoutAssignments(bare(part));
        if (s.isBlank() || writesFile(s)) return false;
        List<String> w = words(s);
        if (w.isEmpty()) return false;
        String prog = program(w.get(0));
        List<String> args = w.subList(1, w.size());
        if (prog.equals("git")) {
            int i = 0;
            while (i < args.size() && args.get(i).startsWith("-")) {
                // -c and --config-env can set a pager, an fsmonitor or a diff tool: a program of any kind.
                if (args.get(i).startsWith("-c") || args.get(i).startsWith("--config-env") || args.get(i).startsWith("--exec-path")) {
                    return false;
                }
                if (args.get(i).equals("-C")) i++; // its value
                i++;
            }
            if (i >= args.size() || !READ_ONLY_GIT.contains(args.get(i))) return false;
            String sub = args.get(i);
            List<String> rest = args.subList(i + 1, args.size());
            // Writing a file, or running a program on what's found.
            if (rest.stream().anyMatch(a -> a.startsWith("--output") || a.startsWith("-O") || a.startsWith("--open-files-in-pager")
                    || a.equals("--ext-diff") || a.equals("--textconv"))) {
                return false;
            }
            return switch (sub) {
                case "branch", "tag" -> rest.stream().allMatch(a -> a.matches("-(a|r|v|vv|l|--list|-all|-show-current|-contains|-merged|-no-merged)")
                        || a.equals("--list") || a.equals("--show-current") || a.equals("--all"));
                case "remote" -> rest.isEmpty() || rest.get(0).equals("-v") || rest.get(0).equals("get-url") || rest.get(0).equals("show");
                case "config" -> rest.stream().anyMatch(a -> a.equals("--get") || a.equals("--list") || a.equals("-l") || a.equals("--get-all"));
                case "worktree", "stash" -> !rest.isEmpty() && rest.get(0).equals("list");
                case "reflog" -> rest.isEmpty() || rest.get(0).equals("show");
                default -> true;
            };
        }
        if (!READ_ONLY.contains(prog)) return false;
        return switch (prog) {
            case "sed" -> sedOnlyPrints(args);
            case "find" -> args.stream().noneMatch(a -> a.matches("-(exec|execdir|ok|okdir|delete|fprint0?|fprintf|fls)"));
            case "sort" -> args.stream().noneMatch(a -> a.startsWith("-o") || a.startsWith("--output")
                    || a.startsWith("--compress-program"));
            case "rg" -> args.stream().noneMatch(a -> a.equals("--pre") || a.startsWith("--pre="));
            case "tree" -> args.stream().noneMatch(a -> a.equals("-o") || a.startsWith("-o"));
            case "file" -> args.stream().noneMatch(a -> a.equals("-C") || a.equals("--compile"));
            case "date" -> args.stream().noneMatch(a -> a.startsWith("-s") || a.startsWith("--set"));
            case "hostname" -> args.stream().allMatch(a -> a.startsWith("-"));
            default -> true;
        };
    }

    /** One {@code sed} script command that only prints: {@code 10,20p}, {@code /error/p}, {@code $p}, {@code =}. */
    private static final Pattern SED_PRINT;
    static {
        String addr = "(?:\\d+|\\$|/(?:[^/\\\\]|\\\\.)*/I?|\\\\(.)(?:(?!\\1).)*\\1)";
        SED_PRINT = Pattern.compile("^\\s*(?:" + addr + "(?:\\s*,\\s*(?:" + addr + "|[+~]\\d+))?)?\\s*!?\\s*[pPlq=]?\\s*$");
    }

    /**
     * {@code sed -n} whose scripts only print lines: its {@code e} command runs a shell command and {@code w} writes a
     * file, so anything beyond addresses and {@code p} isn't read-only.
     */
    private static boolean sedOnlyPrints(List<String> args) {
        if (args.stream().noneMatch(a -> a.equals("-n") || a.matches("-[a-zA-Z]*n[a-zA-Z]*") || a.equals("--quiet")
                || a.equals("--silent"))) {
            return false;
        }
        List<String> scripts = new ArrayList<>();
        boolean viaE = false;
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            if (a.startsWith("-i") || a.startsWith("--in-place") || a.equals("-f") || a.startsWith("--file")) return false;
            if (a.matches("-[a-zA-Z]*i[a-zA-Z]*")) return false; // -ni
            if (a.equals("-e") || a.equals("--expression")) {
                viaE = true;
                if (i + 1 < args.size()) scripts.add(args.get(++i));
            } else if (a.startsWith("--expression=")) {
                viaE = true;
                scripts.add(a.substring("--expression=".length()));
            }
        }
        if (!viaE) {
            String first = args.stream().filter(a -> !a.startsWith("-")).findFirst().orElse(null);
            if (first == null) return false;
            scripts.add(first);
        }
        for (String script : scripts) {
            for (String cmd : script.split("[;\\n]")) {
                if (!SED_PRINT.matcher(cmd).matches()) return false;
            }
        }
        return true;
    }

    private static final Pattern NULL_DEVICE = Pattern.compile("^(?:/dev/null|(?i:nul))(?:$|[\\s;&|)])");

    /** A {@code >} or {@code >>} to a file outside quotes ({@code 2>&1} and {@code >/dev/null} don't count). */
    private static boolean writesFile(String s) {
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                if (ch == quote) quote = 0;
                continue;
            }
            if (ch == '"' || ch == '\'') quote = ch;
            if (ch != '>') continue;
            String after = s.substring(i + 1).replaceFirst("^>", "").stripLeading();
            // Only the null device itself: "nullable.txt" is a file.
            if (after.startsWith("&") || NULL_DEVICE.matcher(after).find()) continue;
            return true;
        }
        return false;
    }

    /** {@code //abs/**} is absolute; anything else is relative to the agent's folder. Case-insensitive on Windows. */
    static boolean pathMatches(String glob, String file, Path folder) {
        String g = glob.replace('\\', '/');
        String f = file.replace('\\', '/');
        boolean windows = isWindowsLike(f);
        String target;
        if (g.startsWith("//")) {
            g = g.substring(2);
            if (!isWindowsLike(g)) g = "/" + g;
            target = f;
        } else {
            g = g.replaceFirst("^\\./", "").replaceFirst("^/", "");
            String base = folder == null ? "" : folder.toAbsolutePath().normalize().toString().replace('\\', '/');
            if (base.isEmpty()) return false;
            String fc = windows ? lower(f) : f, bc = windows ? lower(base) : base;
            if (!fc.startsWith(bc + "/")) return false;
            target = f.substring(base.length() + 1);
        }
        if (windows) {
            g = lower(g);
            target = lower(target);
        }
        return globRegex(g).matcher(target).matches();
    }

    private static boolean isWindowsLike(String p) {
        return p.matches("^[A-Za-z]:/.*");
    }

    private static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }

    static Pattern globRegex(String glob) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                    i++;
                    if (i + 1 < glob.length() && glob.charAt(i + 1) == '/') {
                        i++;
                        sb.append("(?:.*/)?");
                    } else {
                        sb.append(".*");
                    }
                } else {
                    sb.append("[^/]*");
                }
            } else if (c == '?') {
                sb.append("[^/]");
            } else {
                sb.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(sb.toString());
    }

    static String filePath(JsonNode input) {
        for (String k : List.of("file_path", "notebook_path", "path")) {
            if (input.hasNonNull(k) && !input.path(k).asText().isBlank()) return input.path(k).asText();
        }
        return null;
    }

    private static String host(String url) {
        try {
            String h = java.net.URI.create(url).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    /**
     * The default rule to save (design §7.4): program plus first word for commands ({@code Bash(npm install:*)}),
     * the folder for file tools ({@code Edit(src/**)}), the domain for fetches, else the tool.
     */
    public static Proposal propose(String tool, JsonNode input, Path folder) {
        return propose(tool, input, folder, List.of());
    }

    /**
     * As {@link #propose(String, JsonNode, Path)}, given the rules the agent already has. A compound command gets one
     * rule per part not already allowed, joined with ", " (see {@link #split}), so saving the proposal covers the
     * whole command and the same command never asks again.
     */
    public static Proposal propose(String tool, JsonNode input, Path folder, List<String> existing) {
        return propose(tool, input, folder, existing, folder == null ? List.of() : List.of(folder));
    }

    /** As above; {@code readable} are the agent's folders (see {@link #looksInside}). */
    public static Proposal propose(String tool, JsonNode input, Path folder, List<String> existing, List<Path> readable) {
        if (tool.equals("Bash")) {
            List<String> rules = new ArrayList<>();
            List<String> descriptions = new ArrayList<>();
            String command = input.path("command").asText("");
            List<String> parts = commandParts(command);
            // Parts that only look inside its folders need no rule, unless nothing else is left to propose.
            List<Boolean> looks = looksInside(parts, command, folder, readable);
            boolean skipReads = looks.contains(false);
            for (int i = 0; i < parts.size(); i++) {
                String part = parts.get(i);
                if ((skipReads && looks.get(i)) || existing.stream().anyMatch(r -> matches(r, tool, input, part, folder))) continue;
                String prefix = bashPrefix(part);
                if (prefix.isBlank()) return new Proposal("Bash", "any command");
                String rule = "Bash(" + prefix + ":*)";
                if (rules.contains(rule)) continue;
                rules.add(rule);
                descriptions.add("any `" + prefix + "` command");
            }
            if (rules.isEmpty()) return new Proposal("Bash", "any command");
            return new Proposal(String.join(", ", rules), String.join(" and ", descriptions));
        }
        if (FILE_TOOLS.contains(tool)) {
            String file = filePath(input);
            String ruleTool = EDIT_TOOLS.contains(tool) ? "Edit" : tool;
            String verb = switch (ruleTool) {
                case "Edit" -> "edits to files";
                case "Read" -> "reading files";
                default -> "`" + tool + "`";
            };
            if (file == null) return new Proposal(ruleTool, verb + " anywhere");
            String f = file.replace('\\', '/');
            String base = folder == null ? "" : folder.toAbsolutePath().normalize().toString().replace('\\', '/');
            String dir = f.contains("/") ? f.substring(0, f.lastIndexOf('/')) : "";
            if (!base.isEmpty() && (lower(dir) + "/").startsWith(lower(base) + "/")) {
                String rel = dir.length() > base.length() ? dir.substring(base.length() + 1) : "";
                if (rel.isEmpty()) return new Proposal(ruleTool + "(**)", verb + " anywhere in its folder");
                return new Proposal(ruleTool + "(" + rel + "/**)", verb + " under `" + rel + "/`");
            }
            return new Proposal(ruleTool + "(//" + dir.replaceFirst("^/", "") + "/**)", verb + " under `" + dir + "/`");
        }
        if (tool.equals("WebFetch")) {
            String host = host(input.path("url").asText(""));
            if (!host.isEmpty()) return new Proposal("WebFetch(domain:" + host + ")", "fetching pages from " + host);
        }
        return new Proposal(tool, "any use of " + tool);
    }

    /**
     * A rule older versions saved from a command with a variable set in front ({@code Bash(CHROME_BIN="/c/Program:*)}):
     * cut off mid-value, it never matches anything. Dropped when the agent loads.
     */
    public static boolean broken(String rule) {
        Matcher m = RULE.matcher(rule.strip());
        if (!m.matches() || !"Bash".equals(m.group(1)) || m.group(2) == null) return false;
        return m.group(2).strip().matches("^[A-Za-z_][A-Za-z0-9_]*=.*");
    }

    /** Leading {@code NAME=value} settings (quoted values too): {@code CHROME_BIN="/c/Program Files/x" npx ng test}. */
    private static final Pattern ASSIGNMENT =
            Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*=(\"[^\"]*\"|'[^']*'|[^\\s\"']*)\\s+");

    /** The command without the variables set in front of it: rules are about the program run. */
    static String withoutAssignments(String part) {
        String s = part.strip();
        for (Matcher m = ASSIGNMENT.matcher(s); m.find(); m = ASSIGNMENT.matcher(s)) s = s.substring(m.end());
        return s;
    }

    /** The program and, for programs with subcommands, the subcommand ({@code npm install}, {@code ls}). */
    private static String bashPrefix(String part) {
        String s = withoutAssignments(bare(part));
        // A quoted program ("C:/Program Files/x.exe" run) is one word, quotes and all, as the command has it.
        Matcher q = Pattern.compile("^(\"[^\"]*\"|'[^']*')(\\s|$)").matcher(s);
        if (q.find()) return q.group(1);
        String[] words = s.split("\\s+");
        String prefix = words.length == 0 ? "" : words[0];
        // The first word counts when it's a subcommand (npm install, git commit), not an argument (touch a.txt).
        if (words.length > 1 && words[1].matches("[a-z][a-z0-9:-]*") && SUBCOMMAND_PROGRAMS.contains(
                words[0].replaceFirst("(?i)\\.(exe|cmd|bat)$", "").replaceFirst(".*[/\\\\]", ""))) {
            prefix += " " + words[1];
        }
        return prefix;
    }

    /** {@code "Bash(cd:*), Bash(npm test:*)"} → its rules: commas inside brackets don't split. */
    public static List<String> split(String rules) {
        List<String> out = new ArrayList<>();
        if (rules == null) return out;
        int depth = 0;
        StringBuilder cur = new StringBuilder();
        for (char c : rules.toCharArray()) {
            if (c == '(') depth++;
            if (c == ')') depth = Math.max(0, depth - 1);
            if (c == ',' && depth == 0) {
                if (!cur.toString().isBlank()) out.add(cur.toString().strip());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        if (!cur.toString().isBlank()) out.add(cur.toString().strip());
        return out;
    }

    /** Plain words for one rule, or for several separated by commas. */
    public static String describeAll(String rules) {
        List<String> each = split(rules);
        return each.isEmpty() ? "" : String.join(" and ", each.stream().map(PermissionRules::describe).toList());
    }

    /** Whether every rule in a comma-separated list is valid (and there is at least one). */
    public static boolean validAll(String rules) {
        List<String> each = split(rules);
        return !each.isEmpty() && each.stream().allMatch(PermissionRules::valid);
    }

    /** Plain words for a rule typed by the user. */
    public static String describe(String rule) {
        Matcher m = RULE.matcher(rule.strip());
        if (rule.startsWith("mcp__")) return "the MCP tool(s) " + rule;
        if (!m.matches()) return rule;
        String name = m.group(1), arg = m.group(2);
        if (arg == null || arg.isBlank()) return "any use of " + name;
        if (name.equals("Bash")) {
            if (arg.endsWith(":*")) return "any `" + arg.substring(0, arg.length() - 2) + "` command";
            return "the command `" + arg + "`";
        }
        if (name.equals("Edit")) return "edits to files matching `" + arg + "`";
        if (name.equals("Read")) return "reading files matching `" + arg + "`";
        if (arg.startsWith("domain:")) return "fetching pages from " + arg.substring(7);
        return name + " on `" + arg + "`";
    }

    /** Whether a rule is syntactically valid. */
    public static boolean valid(String rule) {
        String r = rule == null ? "" : rule.strip();
        return !r.isEmpty() && (r.startsWith("mcp__") ? r.matches("mcp__[A-Za-z0-9_\\-]+(__[A-Za-z0-9_\\-*]+)?")
                : RULE.matcher(r).matches());
    }
}
