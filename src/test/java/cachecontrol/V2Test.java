package cachecontrol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class V2Test {
    @TempDir
    Path tmp;

    @Test
    void foldsWritesIntoTrackedFolder() {
        Index idx = new Index(tmp.resolve("home"));
        idx.record("/p/assets", true, -1, 1, FileKind.DEPENDENCY, "A", Entry.Source.RECORDED);
        assertEquals(PathUtil.key("/p/assets"), idx.foldIntoFolder("/p/assets/objects/ab/abc", FileKind.DEPENDENCY, "A", 5));
        assertEquals(PathUtil.key("/p/assets"), idx.foldIntoFolder("/p/assets/x", null, "A", 5));
        assertNull(idx.foldIntoFolder("/p/assets/crash.log", FileKind.LOG, "A", 5)); // other kind: own entry
        assertNull(idx.foldIntoFolder("/p/assets/x", null, "B", 5)); // other program
        assertNull(idx.foldIntoFolder("/p/assets-2/x", null, "A", 5)); // sibling, not inside
        assertEquals(1, idx.entries().size());
        assertEquals(5, idx.entry(PathUtil.key("/p/assets")).lastWrite);
    }

    @Test
    void folderAbsorbsSameKindEntriesBelowIt() {
        Index idx = new Index(tmp.resolve("home"));
        idx.record("/p/lib/a.jar", false, 10, 1, FileKind.DEPENDENCY, "A", Entry.Source.RECORDED);
        idx.record("/p/lib/b.log", false, 10, 1, FileKind.LOG, "A", Entry.Source.RECORDED);
        idx.record("/p/lib/shared.jar", false, 10, 1, FileKind.DEPENDENCY, "B", Entry.Source.RECORDED);
        idx.record("/p/lib", true, -1, 1, FileKind.DEPENDENCY, "A", Entry.Source.RECORDED);
        assertNull(idx.entry(PathUtil.key("/p/lib/a.jar")));
        assertNotNull(idx.entry(PathUtil.key("/p/lib/b.log")));
        assertNotNull(idx.entry(PathUtil.key("/p/lib/shared.jar")));
    }

    @Test
    void totalsCountNestedItemsOnce() {
        Index idx = new Index(tmp.resolve("home"));
        idx.record("/p/data", true, 100, 1, FileKind.USER_DATA, "A", Entry.Source.RECORDED);
        idx.record("/p/data/crash.dmp", false, 40, 1, FileKind.CRASH_DUMP, "A", Entry.Source.RECORDED);
        idx.record("/p/data 2", false, 7, 1, FileKind.USER_DATA, "A", Entry.Source.RECORDED);
        assertEquals(107, Cli.total(idx.entries()));
        assertEquals(java.util.Set.of(PathUtil.key("/p/data/crash.dmp")), Index.nested(idx.entries()));
    }

    @Test
    void unknownSizeKeepsKnownOneAndCanBeFilledIn() {
        Index idx = new Index(tmp.resolve("home"));
        idx.record("/p/c", true, 50, 1, FileKind.CACHE, "A", Entry.Source.RECORDED);
        idx.record("/p/c", true, -1, 2, FileKind.CACHE, "A", Entry.Source.RECORDED);
        assertEquals(50, idx.entry(PathUtil.key("/p/c")).size);
        idx.updateSize(PathUtil.key("/p/c"), 80, 3);
        assertEquals(80, idx.entry(PathUtil.key("/p/c")).size);
    }

    @Test
    void deletingFolderMarksItemsInsideGone() throws Exception {
        Index idx = new Index(tmp.resolve("home"));
        Path dir = Files.createDirectories(tmp.resolve("out"));
        Path log = Files.writeString(dir.resolve("x.log"), "x");
        long[] d = PathUtil.sizeAndMtime(dir), f = PathUtil.sizeAndMtime(log);
        idx.record(PathUtil.norm(dir), true, d[0], d[1], FileKind.BUILD_OUTPUT, "A", Entry.Source.RECORDED);
        idx.record(PathUtil.norm(log), false, f[0], f[1], FileKind.LOG, "A", Entry.Source.RECORDED);
        Entry folder = idx.entry(PathUtil.key(dir));
        Deleter.execute(Deleter.plan(List.of(folder), null, idx), false, true, idx);
        assertFalse(Files.exists(dir));
        assertTrue(idx.entry(PathUtil.key(log)).gone);
    }

    @Test
    void cleanupRules() {
        Rules r = Rules.parse("""
                limit CACHE 100B   # newest kept
                expire TEMP 2d
                limit nonsense 5GB
                expire ALL bad
                """, tmp);
        assertEquals(2, r.cleanups.size());
        long day = 86_400_000L, now = 100 * day;
        Index idx = new Index(tmp.resolve("home"));
        idx.record("/p/c1", false, 60, now - day, FileKind.CACHE, "A", Entry.Source.RECORDED);
        idx.record("/p/c2", false, 60, now - 2 * day, FileKind.CACHE, "A", Entry.Source.RECORDED);
        idx.record("/p/c3", false, 60, now - 3 * day, FileKind.CACHE, "A", Entry.Source.RECORDED);
        idx.record("/p/t1", false, 1, now - 3 * day, FileKind.TEMP, "A", Entry.Source.RECORDED);
        idx.record("/p/t2", false, 1, now - day, FileKind.TEMP, "A", Entry.Source.RECORDED);
        idx.record("/p/shared", false, 1, now - 9 * day, FileKind.TEMP, "A", Entry.Source.RECORDED);
        idx.record("/p/shared", false, 1, now - 9 * day, FileKind.TEMP, "B", Entry.Source.RECORDED);
        List<String> picked = Cleanup.pick("A", r, idx.entries(), now).stream().map(e -> e.path).sorted().toList();
        assertEquals(List.of("/p/c2", "/p/c3", "/p/t1"), picked);
    }

    @Test
    void parsers() {
        assertEquals(2L << 30, PathUtil.parseSize("2GB"));
        assertEquals(1536L * 1024, PathUtil.parseSize("1.5 MB"));
        assertEquals(7 * 86_400_000L, PathUtil.parseAge("7d"));
        assertEquals(30 * 60_000L, PathUtil.parseAge("30m"));
        assertEquals("realmmover", Tracker.jarName(Path.of("realmmover-1.2.0.jar")));
        assertEquals("mc-launch", Tracker.jarName(Path.of("mc-launch.jar")));
    }

    @Test
    void offWhileTestsRun() throws Exception {
        assertTrue(Tracker.isOff());
        boolean[] onPoolThread = {false};
        Thread t = new Thread(() -> onPoolThread[0] = Tracker.isOff()); // no JUnit frames on this stack
        t.start();
        t.join();
        assertTrue(onPoolThread[0]);
        assertFalse(CacheControl.isTracking());
        Path f = CacheControl.writeStringAtomic(tmp.resolve("a.txt"), "hello", FileKind.CONFIG);
        assertEquals("hello", Files.readString(f));
        try (var s = Files.list(tmp)) {
            assertEquals(1, s.count()); // no temp file left behind
        }
    }

    @Test
    void commandLineListsAndCleans() throws Exception {
        System.setProperty("cachecontrol.home", tmp.resolve("clihome").toString());
        Index idx = Index.get();
        Path keep = Files.writeString(tmp.resolve("keep.cfg"), "c"), junk = Files.writeString(tmp.resolve("junk.tmp"), "t");
        long[] a = PathUtil.sizeAndMtime(keep), b = PathUtil.sizeAndMtime(junk);
        idx.record(PathUtil.norm(keep), false, a[0], a[1], FileKind.CONFIG, "A", Entry.Source.RECORDED);
        idx.record(PathUtil.norm(junk), false, b[0], b[1], FileKind.TEMP, "A", Entry.Source.RECORDED);
        idx.sync();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PrintStream ps = new PrintStream(out, true, StandardCharsets.UTF_8);
        assertEquals(0, Cli.run(new String[]{"list", "--type", "TEMP"}, ps, ps, new ByteArrayInputStream(new byte[0])));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("junk.tmp"));
        assertFalse(out.toString(StandardCharsets.UTF_8).contains("keep.cfg"));

        assertEquals(2, Cli.run(new String[]{"clean"}, ps, ps, new ByteArrayInputStream(new byte[0])));
        assertEquals(0, Cli.run(new String[]{"clean", "--type", "TEMP", "--permanent"}, ps, ps,
                new ByteArrayInputStream("n\n".getBytes(StandardCharsets.UTF_8))));
        assertTrue(Files.exists(junk));
        assertEquals(0, Cli.run(new String[]{"clean", "--type", "TEMP", "--permanent", "--yes"}, ps, ps,
                new ByteArrayInputStream(new byte[0])));
        assertFalse(Files.exists(junk));
        assertTrue(Files.exists(keep));
    }
}
