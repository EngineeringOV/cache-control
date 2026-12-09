package cachecontrol;

import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * The running program's side of CacheControl, created on the first tracking call: knows the program's name and
 * folder, records writes, saves the index in the background and diffs a scan at start against one at exit.
 */
final class Tracker {
    private static volatile Tracker instance;
    /** Set once tracking is known to be off (tests, -Dcachecontrol.off). */
    private static volatile boolean off;
    private static volatile String configuredProgram;
    private static volatile Path configuredRoot;

    /** The tracker, or null when tracking is off. */
    static Tracker get() {
        Tracker t = instance;
        if (t == null && !off) {
            synchronized (Tracker.class) {
                if (instance == null && !off) {
                    if (isOff()) off = true;
                    else instance = new Tracker();
                }
                t = instance;
            }
        }
        return t;
    }

    /** Names the program before the first tracking call. @return false if tracking had already started */
    static synchronized boolean configure(String program, Path root) {
        if (instance != null) return false;
        if (program != null && !program.isBlank()) configuredProgram = program.strip();
        if (root != null) configuredRoot = root.toAbsolutePath().normalize();
        return true;
    }

    /**
     * Off with {@code -Dcachecontrol.off=true}, and by default while tests run, so they don't fill the user's index:
     * when the JVM was started by a test runner (Gradle's test worker, Maven Surefire, IntelliJ, Eclipse, the JUnit
     * console), when the JUnit Platform launcher is on the class path, or when JUnit, TestNG or Spock is on the calling
     * stack. Thread pools that tests start are covered by the first two. {@code -Dcachecontrol.off=false} forces it on.
     */
    static boolean isOff() {
        String p = System.getProperty("cachecontrol.off");
        if (p != null && !p.isBlank()) return !p.strip().equalsIgnoreCase("false");
        String cmd = System.getProperty("sun.java.command", "");
        for (String runner : TEST_RUNNERS) if (cmd.contains(runner)) return true;
        if (ClassLoader.getSystemResource("org/junit/platform/launcher/Launcher.class") != null) return true;
        return StackWalker.getInstance().walk(s -> s.anyMatch(f -> {
            String c = f.getClassName();
            return c.startsWith("org.junit.") || c.startsWith("junit.framework.") || c.startsWith("org.testng.")
                    || c.startsWith("org.spockframework.");
        }));
    }

    private static final String[] TEST_RUNNERS = {"GradleWorkerMain", "surefire", "ForkedBooter", "JUnitStarter",
            "RemoteTestRunner", "junit-platform-console", "org.junit.platform.console", "org.testng.TestNG"};

    final Index index = Index.get();
    final Path root;
    final String program;
    final Rules rules;
    private volatile Map<String, Scan.Found> snapshot;
    private final Thread snapshotThread;
    /** Entries recorded without a size (folders): measured in the background before the next save. */
    private final Set<String> unsized = ConcurrentHashMap.newKeySet();
    /** TEMP entries this run recorded: dropped from the index once their files are gone. */
    private final Set<String> temps = ConcurrentHashMap.newKeySet();

    private Tracker() {
        Path code = codeLocation();
        root = detectRoot(code);
        program = detectProgram(root, code);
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

    // ---------------------------------------------------------------- name and folder

    /** The jar or classes folder the program's main class was loaded from, or null. */
    static Path codeLocation() {
        String cmd = System.getProperty("sun.java.command", "").strip();
        if (cmd.isEmpty()) return null;
        String first = cmd.split("\\s+")[0];
        try {
            if (first.toLowerCase(Locale.ROOT).endsWith(".jar")) return Path.of(first).toAbsolutePath().normalize();
            URL u = ClassLoader.getSystemResource(first.replace('.', '/') + ".class");
            if (u == null) return null;
            if (u.getProtocol().equals("jar")) {
                String s = u.getPath();
                return Path.of(new URL(s.substring(0, s.indexOf("!/"))).toURI());
            }
            if (u.getProtocol().equals("file")) {
                Path p = Path.of(u.toURI());
                for (int i = first.split("\\.").length; i > 0 && p != null; i--) p = p.getParent();
                return p;
            }
        } catch (URISyntaxException | IOException | RuntimeException ignored) {
            // unusual launcher: fall back to the working directory
        }
        return null;
    }

    /**
     * {@link CacheControl#setProgram}, else {@code -Dcachecontrol.root}, else the git repo the program's code is in,
     * else the folder of the program's jar, else the git repo of the working directory, else the working directory.
     */
    private static Path detectRoot(Path code) {
        if (configuredRoot != null) return configuredRoot;
        String p = System.getProperty("cachecontrol.root");
        if (p != null && !p.isBlank()) return Path.of(p).toAbsolutePath().normalize();
        if (code != null) {
            Path dir = Files.isDirectory(code) ? code : code.getParent();
            Path repo = dir == null ? null : Git.repoRoot(dir);
            if (repo != null) return repo;
            if (isJar(code) && dir != null) return dir;
        }
        Path cwd = Path.of("").toAbsolutePath().normalize();
        Path repo = Git.repoRoot(cwd);
        return repo != null ? repo : cwd;
    }

    /**
     * {@link CacheControl#setProgram}, else {@code -Dcachecontrol.program}, else for a jar outside any repo the
     * {@code CacheControl-Program} or {@code Implementation-Title} of its manifest or the jar's name, else the root
     * folder's name (the same name Discover uses, so recorded and discovered files end up under one program).
     */
    private static String detectProgram(Path root, Path code) {
        if (configuredProgram != null) return configuredProgram;
        String p = System.getProperty("cachecontrol.program");
        if (p != null && !p.isBlank()) return p.strip();
        if (isJar(code)) {
            String m = manifestName(code);
            if (m != null) return m;
            if (Git.repoRoot(code.getParent()) == null) return jarName(code);
        }
        if (root.getFileName() != null) return root.getFileName().toString();
        return code != null ? jarName(code) : "unknown";
    }

    private static boolean isJar(Path p) {
        return p != null && p.getFileName() != null && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".jar")
                && Files.isRegularFile(p);
    }

    /** {@code CacheControl-Program} from the jar's manifest; {@code Implementation-Title} too outside a repo. */
    static String manifestName(Path jar) {
        try (JarFile jf = new JarFile(jar.toFile())) {
            Manifest m = jf.getManifest();
            if (m == null) return null;
            String n = m.getMainAttributes().getValue("CacheControl-Program");
            if ((n == null || n.isBlank()) && Git.repoRoot(jar.getParent()) == null)
                n = m.getMainAttributes().getValue("Implementation-Title");
            return n == null || n.isBlank() ? null : n.strip();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** "realmmover-1.2.0.jar" and "realmmover.jar" are both "realmmover". */
    static String jarName(Path jar) {
        String n = jar.getFileName().toString();
        n = n.replaceFirst("(?i)\\.jar$", "");
        return n.replaceFirst("-\\d[\\w.]*(-SNAPSHOT)?$", "");
    }

    // ---------------------------------------------------------------- recording

    void record(Path p, FileKind explicit) {
        if (p == null || !Files.exists(p)) return;
        String n = PathUtil.norm(p);
        if (rules.excluded(n) || PathUtil.insideGitDir(n) || PathUtil.isUnder(n, PathUtil.norm(index.home))) return;
        boolean dir = Files.isDirectory(p);
        long mtime = PathUtil.mtime(p);
        String folder = index.foldIntoFolder(n, explicit != null ? explicit : rules.typeFor(n), program, mtime);
        if (folder != null) {
            unsized.add(folder);
            return;
        }
        FileKind t = explicit != null ? explicit : rules.typeFor(n);
        if (t == null) t = Classifier.classify(n, PathUtil.norm(root));
        // a file's size is one stat; a folder is measured later, off the program's thread
        long size = dir ? -1 : PathUtil.sizeAndMtime(p)[0];
        Entry e = index.record(n, dir, size, mtime, t, program, Entry.Source.RECORDED);
        if (dir) unsized.add(e.key());
        if (e.type == FileKind.TEMP) temps.add(e.key());
    }

    /** A file moved away by the program: its old entry is marked gone. */
    void moved(Path from) {
        index.setGone(PathUtil.key(from), true);
    }

    void untrack(Path p) {
        String k = PathUtil.key(p);
        unsized.remove(k);
        temps.remove(k);
        index.untrack(k, program);
    }

    /** Measures folders recorded without a size and drops TEMP entries whose files are gone. */
    private void settle() {
        for (String k : Set.copyOf(unsized)) {
            unsized.remove(k);
            Entry e = index.entry(k);
            if (e == null) continue;
            long[] sm = PathUtil.sizeAndMtime(Path.of(e.path));
            index.updateSize(k, sm[0], sm[1]);
        }
        for (String k : Set.copyOf(temps)) {
            Entry e = index.entry(k);
            if (e == null) temps.remove(k);
            else if (!Files.exists(Path.of(e.path))) {
                temps.remove(k);
                index.untrack(k, program);
            }
        }
    }

    private Map<String, Scan.Found> scanMap() {
        Map<String, Scan.Found> m = new HashMap<>();
        for (Scan.Found f : Scan.programItems(program, root, rules)) m.put(PathUtil.key(f.path()), f);
        return m;
    }

    private void saveQuietly() {
        try {
            settle();
            index.syncIfNeeded();
        } catch (IOException | RuntimeException e) {
            // try again next round; tracking must never break the program
        }
    }

    /** Exit: record what changed since the start scan, apply the cleanup rules, mark the program stopped and save. */
    private void finish() {
        try {
            snapshotThread.join(10_000);
            Map<String, Scan.Found> before = snapshot;
            if (before != null) {
                for (Scan.Found f : scanMap().values()) {
                    Scan.Found prev = before.get(PathUtil.key(f.path()));
                    if ((prev == null || prev.mtime() != f.mtime() || prev.size() != f.size())
                            && index.foldIntoFolder(f.path(), null, program, f.mtime()) == null)
                        index.record(f.path(), f.dir(), f.size(), f.mtime(), Scan.typeOf(f, rules, root), program,
                                Entry.Source.RECORDED);
                }
            }
            settle();
            if (rules.hasCleanup()) Cleanup.apply(program, rules, index);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ignored) {
            // still save what we have
        }
        index.touchProgram(program, null, false);
        saveQuietly();
    }
}
