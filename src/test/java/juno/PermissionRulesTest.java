package juno;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import juno.comms.PermissionRules;
import juno.store.Json;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class PermissionRulesTest {
    private static final Path FOLDER = Path.of("C:/work/repo");

    private static JsonNode json(String s) {
        try {
            return Json.MAPPER.readTree(s);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static JsonNode bash(String cmd) {
        return Json.MAPPER.createObjectNode().put("command", cmd);
    }

    private static JsonNode file(String path) {
        return Json.MAPPER.createObjectNode().put("file_path", path);
    }

    @Test
    void bashPrefixRules() {
        List<String> rules = List.of("Bash(npm install:*)", "Bash(npm test)");
        assertTrue(PermissionRules.allows(rules, "Bash", bash("npm install left-pad"), FOLDER));
        assertTrue(PermissionRules.allows(rules, "Bash", bash("npm install"), FOLDER));
        assertFalse(PermissionRules.allows(rules, "Bash", bash("npm installer"), FOLDER));
        assertTrue(PermissionRules.allows(rules, "Bash", bash("npm test"), FOLDER));
        assertFalse(PermissionRules.allows(rules, "Bash", bash("npm test --watch"), FOLDER));
    }

    @Test
    void compoundCommandsNeedEveryPart() {
        List<String> rules = List.of("Bash(npm install:*)");
        assertFalse(PermissionRules.allows(rules, "Bash", bash("npm install x && rm -rf /"), FOLDER));
        assertTrue(PermissionRules.allows(List.of("Bash(npm install:*)", "Bash(npm test:*)"), "Bash",
                bash("npm install && npm test"), FOLDER));
        assertTrue(PermissionRules.allows(rules, "Bash", bash("npm install \"a && b\""), FOLDER), "quoted && isn't a split");
    }

    @Test
    void fileRulesAreRelativeToTheFolder() {
        assertTrue(PermissionRules.allows(List.of("Edit(src/**)"), "Edit", file("C:\\work\\repo\\src\\a\\b.py"), FOLDER));
        assertFalse(PermissionRules.allows(List.of("Edit(src/**)"), "Edit", file("C:/work/repo/test/b.py"), FOLDER));
        assertTrue(PermissionRules.allows(List.of("Edit(*.md)"), "Write", file("C:/work/repo/README.md"), FOLDER));
        assertFalse(PermissionRules.allows(List.of("Edit(*.md)"), "Write", file("C:/work/repo/docs/x.md"), FOLDER));
        assertTrue(PermissionRules.allows(List.of("Read(//C:/other/**)"), "Read", file("C:/other/x/y.txt"), FOLDER));
        assertTrue(PermissionRules.allows(List.of("Read"), "Read", file("anything"), FOLDER));
    }

    @Test
    void mcpAndFetchRules() {
        assertTrue(PermissionRules.allows(List.of("mcp__github"), "mcp__github__create_pr", json("{}"), FOLDER));
        assertFalse(PermissionRules.allows(List.of("mcp__github"), "mcp__githubx__a", json("{}"), FOLDER));
        assertTrue(PermissionRules.allows(List.of("WebFetch(domain:example.com)"), "WebFetch",
                json("{\"url\":\"https://docs.example.com/a\"}"), FOLDER));
        assertFalse(PermissionRules.allows(List.of("WebFetch(domain:example.com)"), "WebFetch",
                json("{\"url\":\"https://evil-example.com/a\"}"), FOLDER));
    }

    @Test
    void proposals() {
        assertEquals(new PermissionRules.Proposal("Bash(npm install:*), Bash(npm test:*)",
                        "any `npm install` command and any `npm test` command"),
                PermissionRules.propose("Bash", bash("npm install left-pad && npm test"), FOLDER));
        assertEquals("Bash(ls:*)", PermissionRules.propose("Bash", bash("ls -la"), FOLDER).rule());
        assertEquals("Bash(touch:*)", PermissionRules.propose("Bash", bash("touch beta.txt"), FOLDER).rule());
        assertEquals("Bash(mkdir:*)", PermissionRules.propose("Bash", bash("mkdir gamma"), FOLDER).rule());
        assertEquals("Bash(git commit:*)", PermissionRules.propose("Bash", bash("git commit -m x"), FOLDER).rule());
        assertEquals("Edit(src/**)", PermissionRules.propose("Write", file("C:\\work\\repo\\src\\a.py"), FOLDER).rule());
        assertEquals("Edit(**)", PermissionRules.propose("Edit", file("C:/work/repo/a.py"), FOLDER).rule());
        assertEquals("Edit(//C:/elsewhere/**)", PermissionRules.propose("Edit", file("C:/elsewhere/a.py"), FOLDER).rule());
        assertEquals("WebFetch(domain:example.com)",
                PermissionRules.propose("WebFetch", json("{\"url\":\"https://example.com/x\"}"), FOLDER).rule());
        assertEquals("NotebookRead", PermissionRules.propose("NotebookRead", json("{}"), FOLDER).rule());
        // a proposal always matches the call it was made for
        JsonNode in = bash("npm install left-pad");
        assertTrue(PermissionRules.allows(List.of(PermissionRules.propose("Bash", in, FOLDER).rule()), "Bash", in, FOLDER));
        JsonNode f = file("C:/elsewhere/a.py");
        assertTrue(PermissionRules.allows(List.of(PermissionRules.propose("Edit", f, FOLDER).rule()), "Edit", f, FOLDER));
    }

    @Test
    void savingAProposalCoversTheWholeCommand() {
        // The bug: "cd x && git status" proposed only Bash(cd:*), so it asked again and saved it again.
        for (String cmd : List.of("cd C:/work/repo && git status", "cd repo; npm test | tail -5",
                "(cd sub && ls) && git diff", "cat > a.txt <<'EOF'\nline one\nnpm ci\nEOF\ngit add a.txt",
                "mvn -q verify \\\n  -DskipTests && echo done", "git commit -m \"$(cat <<'EOF'\nfix: it\n\nbody\nEOF\n)\"")) {
            JsonNode in = bash(cmd);
            List<String> saved = PermissionRules.split(PermissionRules.propose("Bash", in, FOLDER).rule());
            assertTrue(PermissionRules.allows(saved, "Bash", in, FOLDER), cmd + " → " + saved);
        }
        assertEquals("Bash(git status:*)", PermissionRules.propose("Bash", bash("cd repo && git status"), FOLDER,
                List.of("Bash(cd:*)")).rule(), "parts already allowed aren't proposed again");
        assertEquals(List.of("Bash(cat:*)", "Bash(git add:*)"), PermissionRules.split(PermissionRules.propose("Bash",
                bash("cat > a.txt <<EOF\nrm -rf /\nEOF\ngit add a.txt"), FOLDER).rule()), "a here-document is data");
    }

    @Test
    void variablesSetInFrontAreNotTheCommand() {
        // The bug: this saved Bash(CHROME_BIN="/c/Program:*), which matched nothing and broke the agent's launch.
        JsonNode in = bash("CHROME_BIN=\"/c/Program Files/Google/Chrome/chrome.exe\" CI=1 npx ng test --watch=false");
        String rule = PermissionRules.propose("Bash", in, FOLDER).rule();
        assertEquals("Bash(npx ng:*)", rule);
        assertTrue(PermissionRules.allows(List.of(rule), "Bash", in, FOLDER));
        assertEquals("Bash(\"C:/Program Files/x.exe\":*)",
                PermissionRules.propose("Bash", bash("\"C:/Program Files/x.exe\" --run a"), FOLDER).rule());
        assertTrue(PermissionRules.broken("Bash(CHROME_BIN=\"/c/Program:*)"));
        assertFalse(PermissionRules.broken("Bash(npm test:*)"));
        assertFalse(PermissionRules.broken("Edit(**)"));
    }

    @Test
    void onlyRealCommandsAreProposed() {
        // Escaped quotes inside double quotes don't end them (these made Bash(\n",":*) and the like).
        assertEquals("Bash(python3:*)", PermissionRules.propose("Bash",
                bash("python3 -c \"import sys; print(\\\"a; b\\\"); x = \\\"\\\\n\\\".join([])\""), FOLDER).rule());
        // A variable set on its own is not a command; the command after it is.
        assertEquals("Bash(npx vitest:*)", PermissionRules.propose("Bash",
                bash("W=.superpowers/sdd/x; S=\"C:/a b\"; npx vitest run $W"), FOLDER).rule());
        // Loop and if keywords aren't programs.
        assertEquals("Bash(docker rm:*)", PermissionRules.propose("Bash",
                bash("for f in a b; do docker rm $f; done"), FOLDER).rule());
        assertEquals("Bash(curl:*)", PermissionRules.propose("Bash",
                bash("until curl -s localhost:8080; do sleep 1; done"), FOLDER).rule());
        // Commands inside $( ) count; the variable they fill doesn't.
        assertEquals("Bash(npm run:*)", PermissionRules.propose("Bash",
                bash("ROOT=$(git rev-parse --show-toplevel) && cd \"$ROOT\" && npm run build"), FOLDER).rule());
        assertEquals("Bash(docker exec:*)", PermissionRules.propose("Bash",
                bash("docker exec db mysql -e \"$(cat q.sql | tr -d ';')\""), FOLDER).rule());
    }

    @Test
    void readOnlyCommandsNeverAsk() {
        for (String c : List.of("ls -la", "cd src && grep -rn foo . | head -20", "git status --short", "git log --oneline -5",
                "cat a.txt 2>/dev/null | wc -l", "sed -n 1,20p a.txt", "find . -name '*.ts'", "git branch",
                "echo \"$(git rev-parse HEAD)\"", "for f in *.md; do wc -l \"$f\"; done", "sed -n '/error/p;$p' log.txt",
                "cat C:/work/repo/a.txt", "cat /c/work/repo/src/x.java", "cd src && cat ../README.md", "echo hi > /dev/null",
                "ls C:/work/other", "diff <(sort a) <(sort b)")) {
            assertTrue(PermissionRules.allows(List.of(), "Bash", bash(c), FOLDER, List.of(FOLDER, Path.of("C:/work/other"))), c);
        }
        for (String c : List.of("rm -rf build", "echo hi > a.txt", "sed -i s/a/b/ f", "find . -delete", "git commit -m x",
                "git branch -D old", "ls && npm install", "sort -o out.txt in.txt", "cat a | tee b", "echo $(rm x)",
                // Reading outside its folders: Claude Code asked for a reason.
                "cat ~/.ssh/id_rsa", "cat C:/Users/me/.git-credentials", "git -C ../x diff --stat", "cd .. && cat secret",
                "ls /", "cat $HOME/x", "find / -name id_rsa", "cd /etc && cat passwd", "for f in ~/.ssh/*; do cat \"$f\"; done",
                // Running or writing something after all.
                "sed -n '1e touch pwned' f", "sed -n 'w out.txt' f", "sed -n 's/a/b/w out' f", "git -c core.fsmonitor=./x status",
                "git grep --open-files-in-pager=./x y", "git log --output=out.txt", "git diff --ext-diff", "rg --pre ./x y",
                "sort --compress-program=x f", "tree -o out.txt", "echo hi > nullable.txt", "echo \"it's $(touch p)\"",
                "diff <(touch p) f", "export PATH=.:$PATH && ls", "PATH=. ls", "GIT_PAGER=./x git log")) {
            assertFalse(PermissionRules.allows(List.of(), "Bash", bash(c), FOLDER, List.of(FOLDER, Path.of("C:/work/other"))), c);
        }
        // A proposal leaves out the parts that only read.
        assertEquals("Bash(npm test:*)", PermissionRules.propose("Bash", bash("cd app && npm test | tail -5"), FOLDER).rule());
    }

    @Test
    void ruleLists() {
        assertEquals(List.of("Bash(cd:*)", "Bash(echo a, b)", "Read"), PermissionRules.split("Bash(cd:*), Bash(echo a, b),Read"));
        assertTrue(PermissionRules.validAll("Bash(cd:*), Bash(npm test:*)"));
        assertFalse(PermissionRules.validAll("Bash(cd:*), Bash(npm"));
        assertFalse(PermissionRules.validAll(" , "));
    }

    @Test
    void validity() {
        assertTrue(PermissionRules.valid("Bash(npm test:*)"));
        assertTrue(PermissionRules.valid("mcp__juno__report"));
        assertFalse(PermissionRules.valid(""));
        assertFalse(PermissionRules.valid("Bash(npm"));
    }
}
