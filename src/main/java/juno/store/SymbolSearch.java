package juno.store;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ctrl+click in the Folders view (design §9): where a class, method or function is declared, found by scanning the
 * source files of the folder it was clicked in, the way IntelliJ's "go to declaration" lands. A plain text search, not a
 * compiler: it knows the usual declaration forms of Java, Kotlin, C#, C/C++, Go, Rust, Python, JavaScript/TypeScript
 * and the like.
 */
public final class SymbolSearch {
    /** One declaration: the file and its line (from 1). */
    public record Hit(Path file, int line, String text) {}

    private static final Set<String> SKIPPED = Set.of("node_modules", "target", "build", "dist", "out", "bin", "obj",
            "venv", "__pycache__", "vendor");
    private static final Set<String> SOURCE = Set.of("java", "kt", "kts", "scala", "groovy", "cs", "c", "h", "cpp", "hpp",
            "cc", "go", "rs", "py", "js", "jsx", "ts", "tsx", "mjs", "cjs", "swift", "rb", "php", "dart", "lua");
    private static final long MAX_FILE = 1_000_000;
    private static final int MAX_FILES = 20_000;
    private static final Set<String> NOT_A_RETURN_TYPE = Set.of("return", "new", "else", "throw", "await", "yield",
            "case", "if", "while", "for", "switch", "catch", "do");

    private SymbolSearch() {}

    /** The identifier around {@code offset} in {@code text}, or "" when there is none. */
    public static String wordAt(String text, int offset) {
        if (offset < 0 || offset > text.length()) return "";
        int start = offset, end = offset;
        while (start > 0 && Character.isJavaIdentifierPart(text.charAt(start - 1))) start--;
        while (end < text.length() && Character.isJavaIdentifierPart(text.charAt(end))) end++;
        if (start == end || !Character.isJavaIdentifierStart(text.charAt(start))) return "";
        return text.substring(start, end);
    }

    /** Where {@code word} starts and ends around {@code offset}, or null. */
    public static int[] wordRange(String text, int offset) {
        String w = wordAt(text, offset);
        if (w.isEmpty()) return null;
        int start = offset;
        while (start > 0 && Character.isJavaIdentifierPart(text.charAt(start - 1))) start--;
        return new int[] {start, start + w.length()};
    }

    /** Declarations of {@code word} under {@code root}: types first, a file named after it first among those. */
    public static List<Hit> declarations(Path root, String word) {
        if (word.isBlank()) return List.of();
        String w = Pattern.quote(word);
        Pattern type = Pattern.compile("\\b(class|interface|enum|record|struct|trait|object|protocol|type|typealias)\\s+"
                + w + "\\b");
        Pattern function = Pattern.compile("\\b(def|fun|func|function|fn|sub)\\s+(\\([^)]*\\)\\s*)?" + w + "\\b");
        Pattern method = Pattern.compile("^\\s*(?:[@\\w<>\\[\\],.?]+\\s+)*?([\\w<>\\[\\],.?]+)\\s+" + w + "\\s*\\(");
        Pattern variable = Pattern.compile("\\b(const|let|var|val)\\s+" + w + "\\b\\s*[=:]");
        List<Hit> types = new ArrayList<>(), others = new ArrayList<>();
        for (Path f : sources(root)) {
            List<String> lines;
            try {
                if (Files.size(f) > MAX_FILE) continue;
                lines = Files.readAllLines(f, StandardCharsets.UTF_8);
            } catch (IOException | RuntimeException e) {
                continue;
            }
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (!line.contains(word)) continue;
                Hit hit = new Hit(f, i + 1, line.strip());
                if (type.matcher(line).find()) types.add(hit);
                else if (function.matcher(line).find() || variable.matcher(line).find() || isMethod(method, line)) others.add(hit);
            }
        }
        String named = word.toLowerCase(Locale.ROOT) + ".";
        types.sort(Comparator.comparing(h -> !h.file().getFileName().toString().toLowerCase(Locale.ROOT).startsWith(named)));
        List<Hit> out = new ArrayList<>(types);
        out.addAll(others);
        return out;
    }

    /** {@code Type name(}, but not a call such as {@code return name(} or a statement ending in {@code ;}. */
    private static boolean isMethod(Pattern method, String line) {
        Matcher m = method.matcher(line);
        if (!m.find()) return false;
        String before = m.group(1);
        return !NOT_A_RETURN_TYPE.contains(before) && !line.strip().endsWith(";") && !line.contains("=")
                && !line.strip().startsWith("//");
    }

    private static List<Path> sources(Path root) {
        List<Path> out = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes a) {
                    String n = dir.getFileName() == null ? "" : dir.getFileName().toString();
                    if (!dir.equals(root) && (n.startsWith(".") || SKIPPED.contains(n))) return FileVisitResult.SKIP_SUBTREE;
                    return out.size() >= MAX_FILES ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes a) {
                    String n = file.getFileName().toString();
                    int dot = n.lastIndexOf('.');
                    if (dot > 0 && SOURCE.contains(n.substring(dot + 1).toLowerCase(Locale.ROOT))) out.add(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFileFailed(Path file, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            return out;
        }
        return out;
    }
}
