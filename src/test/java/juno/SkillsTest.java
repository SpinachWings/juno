package juno;

import static org.junit.jupiter.api.Assertions.*;

import juno.model.Settings;
import juno.model.SkillPack;
import juno.skills.SkillLibrary;
import juno.store.JunoHome;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SkillsTest {
    @TempDir Path tmp;

    private static void skill(Path dir, String name) throws Exception {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: d\n---\nbody\n");
    }

    /** Zips {@code folder} (entries under its own name) next to it, as a skill pack archive. */
    private static Path zipOf(Path folder) throws Exception {
        Path zip = folder.resolveSibling(folder.getFileName() + ".zip");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip)); var files = Files.walk(folder)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                z.putNextEntry(new ZipEntry(folder.getFileName() + "/" + folder.relativize(f).toString().replace('\\', '/')));
                z.write(Files.readAllBytes(f));
                z.closeEntry();
            }
        }
        return zip;
    }

    @Test
    void bundledSuperpowersIsRefreshedOnStartUp() throws Exception {
        JunoHome home = new JunoHome(tmp);
        SkillLibrary lib = new SkillLibrary(home);
        Settings s = new Settings();
        lib.refreshBundled(s);
        SkillPack sp = s.skillPacks.get(0);
        assertTrue(sp.bundled);
        assertEquals("superpowers", sp.id);
        assertTrue(lib.skillsOf(sp).containsAll(List.of("brainstorming", "writing-plans", "using-git-worktrees")));
        // A stale file is replaced on the next start-up.
        Files.writeString(home.bundledSkillsDir().resolve("superpowers/stale.txt"), "x");
        lib.refreshBundled(s);
        assertEquals(1, s.skillPacks.size());
        assertFalse(Files.exists(home.bundledSkillsDir().resolve("superpowers/stale.txt")));
        assertThrows(java.io.IOException.class, () -> lib.remove(sp, s), "bundled packs stay");
    }

    @Test
    void importsSingleFileAndZips() throws Exception {
        SkillLibrary lib = new SkillLibrary(new JunoHome(tmp.resolve("home")));
        Settings s = new Settings();

        Path single = tmp.resolve("SKILL.md");
        Files.writeString(single, "---\nname: tidy\n---\nbody");
        SkillPack a = lib.importPack(single, s);
        assertEquals(List.of("tidy"), lib.skillsOf(a));

        Path folder = tmp.resolve("my-pack");
        skill(folder.resolve("one"), "one");
        skill(folder.resolve("two"), "two");
        SkillPack b = lib.importPack(zipOf(folder), s);
        assertEquals(List.of("one", "two"), lib.skillsOf(b));
        assertEquals("my-pack", b.name);

        Path zip = tmp.resolve("bundle.skill");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip))) {
            z.putNextEntry(new ZipEntry("bundle/skills/alpha/SKILL.md"));
            z.write("---\nname: alpha\n---\n".getBytes());
            z.closeEntry();
        }
        SkillPack c = lib.importPack(zip, s);
        assertEquals(List.of("alpha"), lib.skillsOf(c));

        // Same name again gets its own id.
        SkillPack b2 = lib.importPack(zipOf(folder), s);
        assertNotEquals(b.id, b2.id);

        lib.remove(b2, s);
        assertFalse(Files.exists(lib.packDir(b2)));
        assertThrows(java.io.IOException.class, () -> lib.importPack(tmp.resolve("a-folder"), s), "folders are not imported");
    }

    @Test
    void rejectsUnsafeZipAndEmptyFolders() throws Exception {
        SkillLibrary lib = new SkillLibrary(new JunoHome(tmp.resolve("home")));
        Settings s = new Settings();
        Path zip = tmp.resolve("evil.zip");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip))) {
            z.putNextEntry(new ZipEntry("../escape.txt"));
            z.write(1);
            z.closeEntry();
        }
        assertThrows(java.io.IOException.class, () -> lib.importPack(zip, s));
        assertFalse(Files.exists(tmp.resolve("escape.txt")));

        Path empty = Files.createDirectories(tmp.resolve("empty"));
        assertThrows(java.io.IOException.class, () -> lib.importPack(zipOf(empty), s));
        assertTrue(s.skillPacks.isEmpty());
    }
}
