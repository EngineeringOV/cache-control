package cachecontrol;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The running program's side of CacheControl, created on the first tracking call: knows the program's name and
 * folder, records writes, saves the index in the background and diffs a scan at start against one at exit.
 */
final class Tracker {
    private static volatile Tracker instance;

    static Tracker get() {
        Tracker t = instance;
        if (t == null) {
            synchronized (Tracker.class) {
                if (instance == null) instance = new Tracker();
                t = instance;
            }
        }
        return t;
    }

    final Index index = Index.get();
    final Path root;
    final String program;
    final Rules rules;
    private volatile Map<String, Scan.Found> snapshot;
    private final Thread snapshotThread;

    private Tracker() {
        root = detectRoot();
        program = detectProgram(root);
        rules = Rules.load(root);
        index.touchProgram(program, PathUtil.norm(root), true);

        snapshotThread = new Thread(() -> snapshot = scanMap(), "cachecontrol-scan");
        snapshotThread.setDaemon(true);
        snapshotThread.start();

        ScheduledExecutorService saver = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "cachecontrol-save");
            t.setDaemon(true);
            return t;
        });
        saver.scheduleWithFixedDelay(this::saveQuietly, 2, 5, TimeUnit.SECONDS);
        saver.scheduleWithFixedDelay(() -> index.touchProgram(program, null, true), 30, 30, TimeUnit.SECONDS);
        Runtime.getRuntime().addShutdownHook(new Thread(this::finish, "cachecontrol-exit"));
    }

    /** {@code -Dcachecontrol.root}, else the enclosing git repo, else the working directory. */
    private static Path detectRoot() {
        String p = System.getProperty("cachecontrol.root");
        if (p != null && !p.isBlank()) return Path.of(p).toAbsolutePath().normalize();
        Path cwd = Path.of("").toAbsolutePath().normalize();
        Path repo = Git.repoRoot(cwd);
        return repo != null ? repo : cwd;
    }

    /**
     * {@code -Dcachecontrol.program}, else the root folder's name (the same name Discover uses, so recorded and
     * discovered files end up under one program), else the main class or jar name.
     */
    private static String detectProgram(Path root) {
        String p = System.getProperty("cachecontrol.program");
        if (p != null && !p.isBlank()) return p.strip();
        if (root.getFileName() != null) return root.getFileName().toString();
        String cmd = System.getProperty("sun.java.command", "").strip();
        if (!cmd.isEmpty()) {
            String first = cmd.split("\\s+")[0];
            if (first.toLowerCase().endsWith(".jar")) {
                String name = Path.of(first).getFileName().toString();
                return name.substring(0, name.length() - 4);
            }
            return first.substring(first.lastIndexOf('.') + 1);
        }
        return "unknown";
    }

    void record(Path p, Type explicit) {
        if (p == null || !Files.exists(p)) return;
        String n = PathUtil.norm(p);
        if (rules.excluded(n) || PathUtil.insideGitDir(n) || PathUtil.isUnder(n, PathUtil.norm(index.home))) return;
        long[] sm = PathUtil.sizeAndMtime(p);
        Type t = explicit != null ? explicit : rules.typeFor(n);
        if (t == null) t = Classifier.classify(n, PathUtil.norm(root));
        index.record(n, Files.isDirectory(p), sm[0], sm[1], t, program, Entry.Source.RECORDED);
    }

    /** A file moved away by the program: its old entry is marked gone. */
    void moved(Path from) {
        index.setGone(PathUtil.key(from), true);
    }

    private Map<String, Scan.Found> scanMap() {
        Map<String, Scan.Found> m = new HashMap<>();
        for (Scan.Found f : Scan.programItems(program, root, rules)) m.put(PathUtil.key(f.path()), f);
        return m;
    }

    private void saveQuietly() {
        try {
            index.syncIfNeeded();
        } catch (IOException | RuntimeException e) {
            // try again next round; tracking must never break the program
        }
    }

    /** Exit: record what changed since the start scan, mark the program as stopped and save. */
    private void finish() {
        try {
            snapshotThread.join(10_000);
            Map<String, Scan.Found> before = snapshot;
            if (before != null) {
                for (Scan.Found f : scanMap().values()) {
                    Scan.Found prev = before.get(PathUtil.key(f.path()));
                    if (prev == null || prev.mtime() != f.mtime() || prev.size() != f.size())
                        index.record(f.path(), f.dir(), f.size(), f.mtime(), Scan.typeOf(f, rules, root), program,
                                Entry.Source.RECORDED);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ignored) {
            // still save what we have
        }
        index.touchProgram(program, null, false);
        saveQuietly();
    }
}
