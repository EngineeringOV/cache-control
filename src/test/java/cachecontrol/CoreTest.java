package cachecontrol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CoreTest {
    @TempDir
    Path tmp;

    @Test
    void jsonRoundTrip() {
        String text = Json.write(Map.of("a", List.of(1L, "x\"y\n", true), "b", Map.of("c", 2.5)));
        Object back = Json.parse(text);
        assertEquals(Map.of("a", List.of(1L, "x\"y\n", true), "b", Map.of("c", 2.5)), back);
        assertEquals("é", Json.parse("\"\\u00e9\""));
    }

    @Test
    void globs() {
        assertTrue(Glob.compile("D:/p/cache/**").matcher("D:/p/cache/a/b.png").matches());
        assertTrue(Glob.compile("D:/p/**/*.log").matcher("D:/p/x.log").matches());
        assertTrue(Glob.compile("D:/p/**/*.log").matcher("D:/p/a/b/x.log").matches());
        assertFalse(Glob.compile("D:/p/*.log").matcher("D:/p/a/x.log").matches());
        assertEquals("D:/p/cache", Glob.base("D:/p/cache/**/*.png"));
    }

    @Test
    void classifier() {
        String root = "D:/code/YTV";
        assertEquals(FileKind.CRASH_DUMP, Classifier.classify(root + "/hs_err_pid123.log", root));
        assertEquals(FileKind.LOG, Classifier.classify(root + "/logs/today.txt", root));
        assertEquals(FileKind.CONFIG, Classifier.classify(root + "/config.cfg", root));
        assertEquals(FileKind.DEPENDENCY, Classifier.classify(root + "/lib/x.jar", root));
        assertEquals(FileKind.BUILD_OUTPUT, Classifier.classify(root + "/build", root));
        assertEquals(FileKind.CACHE, Classifier.classify(root + "/.gradle", root));
        assertEquals(FileKind.USER_DATA, Classifier.classify(root + "/downloads/a.mp4", root));
        // folder names above the program root don't count
        assertEquals(FileKind.OTHER, Classifier.classify("D:/out/YTV/videos.json", "D:/out/YTV"));
    }

    @Test
    void rules() {
        Rules r = Rules.parse("""
                # comment
                include downloads/** USER_DATA
                exclude presets/**
                """, tmp);
        String base = PathUtil.norm(tmp);
        assertEquals(FileKind.USER_DATA, r.typeFor(base + "/downloads/a/b.mp4"));
        assertTrue(r.excluded(base + "/presets/x.json"));
        assertFalse(r.excluded(base + "/downloads/x"));
        assertNull(r.typeFor(base + "/other.txt"));
    }

    @Test
    void indexMergesTwoWriters() throws Exception {
        Index a = new Index(tmp.resolve("home")), b = new Index(tmp.resolve("home"));
        a.record("D:/x/shared.bin", false, 10, 1000, FileKind.CACHE, "A", Entry.Source.RECORDED);
        a.record("D:/x/only-a.bin", false, 5, 1000, FileKind.CACHE, "A", Entry.Source.RECORDED);
        a.sync();
        b.record("D:/x/shared.bin", false, 12, 2000, FileKind.CACHE, "B", Entry.Source.RECORDED);
        b.record("D:/x/found.log", false, 1, 500, FileKind.LOG, "B", Entry.Source.DISCOVERED);
        b.sync();
        a.sync();

        Entry shared = a.entry(PathUtil.key("D:/x/shared.bin"));
        assertNotNull(shared);
        assertEquals(List.of("A", "B"), List.copyOf(shared.programs));
        assertEquals(2000, shared.lastWrite);
        assertEquals(3, a.entries().size());
        Entry found = a.entry(PathUtil.key("D:/x/found.log"));
        assertFalse(found.bulkDeletable());

        // detaching A from the shared file and removing a file reach the other writer
        a.removeProgram(PathUtil.key("D:/x/shared.bin"), "A");
        a.remove(List.of(PathUtil.key("D:/x/only-a.bin")));
        a.sync();
        b.sync();
        assertEquals(List.of("B"), List.copyOf(b.entry(PathUtil.key("D:/x/shared.bin")).programs));
        assertNull(b.entry(PathUtil.key("D:/x/only-a.bin")));
    }

    @Test
    void deletePlanBlocksAndUnlinks() throws Exception {
        Index idx = new Index(tmp.resolve("home"));
        Path f = Files.writeString(tmp.resolve("cache.bin"), "data");
        long[] sm = PathUtil.sizeAndMtime(f);
        Entry shared = idx.record(PathUtil.norm(f), false, sm[0], sm[1], FileKind.CACHE, "A", Entry.Source.RECORDED);
        idx.record(PathUtil.norm(f), false, sm[0], sm[1], FileKind.CACHE, "B", Entry.Source.RECORDED);
        Path gitDir = Files.createDirectories(tmp.resolve("repo/.git"));
        idx.record(PathUtil.norm(gitDir.resolve("HEAD")), false, 1, 1, FileKind.OTHER, "A", Entry.Source.RECORDED);
        Files.writeString(gitDir.resolve("HEAD"), "x");

        List<Deleter.Item> plan = Deleter.plan(idx.entries(), "A", idx);
        assertTrue(plan.stream().anyMatch(i -> i.action == Deleter.Action.UNLINK));

        List<Deleter.Item> outright = Deleter.plan(idx.entries(), null, idx);
        Deleter.Item git = outright.stream().filter(i -> i.entry.path.contains("/.git/")).findFirst().orElseThrow();
        assertNotNull(git.blocked);
        Deleter.Item cache = outright.stream().filter(i -> i.entry.path.endsWith("cache.bin")).findFirst().orElseThrow();
        assertNull(cache.blocked);
        assertFalse(cache.changed);
        assertNotNull(shared);

        Deleter.Result r = Deleter.execute(outright, false, true, idx);
        assertEquals(1, r.deleted());
        assertFalse(Files.exists(f));
        assertTrue(Files.exists(gitDir.resolve("HEAD")));
    }
}
