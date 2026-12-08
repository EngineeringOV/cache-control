package cachecontrol;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Finds the files a program has on disk: non-source files in its folder, its AppData / home / temp folders and
 * anything matched by its rules. Used by the scans at start and exit of a run, and by Discover.
 */
final class Scan {
    private Scan() {}

    /** A file, or a folder counted as one item. */
    record Found(String path, boolean dir, long size, long mtime, FileKind hint) {}

    /** Folder names at the top of a project that are build output, used when the folder isn't a git repo. */
    private static final Set<String> OUTPUT_DIRS = Set.of("bin", "out", "build", "target", ".gradle");
    private static final int MAX_RULE_FILES = 100_000;

    /**
     * @param program program name, used to find its AppData / home / temp folders
     * @param root    program folder, or null
     */
    static List<Found> programItems(String program, Path root, Rules rules) {
        Map<String, Found> out = new LinkedHashMap<>();
        if (root != null && Files.isDirectory(root)) {
            boolean viaGit = false;
            if (Git.isRepo(root)) {
                try {
                    for (String rel : Git.untrackedAndIgnored(root)) {
                        Path p = root.resolve(rel.endsWith("/") ? rel.substring(0, rel.length() - 1) : rel);
                        if (rel.endsWith("/") && Git.isRepo(p)) continue; // nested repo, not output
                        add(out, p, null);
                    }
                    viaGit = true;
                } catch (IOException e) {
                    // git missing or the repo is unusable: fall back to known output names
                }
            }
            if (!viaGit) outputPatterns(root, out);
        }
        outsideLocations(program, out);
        ruleIncludes(rules, out);

        String home = PathUtil.norm(Index.get().home);
        String rulesFile = root == null ? null : PathUtil.key(root.resolve(Rules.FILE_NAME));
        out.values().removeIf(f -> rules.excluded(f.path) || PathUtil.insideGitDir(f.path)
                || PathUtil.isUnder(f.path, home) || PathUtil.key(f.path).equals(rulesFile));
        return new ArrayList<>(out.values());
    }

    /** FileKind for a found item: rules first, then the location hint, then the built-in classifier. */
    static FileKind typeOf(Found f, Rules rules, Path root) {
        FileKind t = rules.typeFor(f.path);
        if (t != null) return t;
        if (f.hint != null) return f.hint;
        return Classifier.classify(f.path, root == null ? null : PathUtil.norm(root));
    }

    private static void add(Map<String, Found> out, Path p, FileKind hint) {
        if (!Files.exists(p)) return;
        long[] sm = PathUtil.sizeAndMtime(p);
        String n = PathUtil.norm(p);
        out.putIfAbsent(PathUtil.key(n), new Found(n, Files.isDirectory(p), sm[0], sm[1], hint));
    }

    /** Top-level output folders and stray logs / crash dumps in a folder that isn't a git repo. */
    static void outputPatterns(Path dir, Map<String, Found> out) {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                if (Files.isDirectory(p)) {
                    if (OUTPUT_DIRS.contains(name)) add(out, p, null);
                } else if (name.endsWith(".log") || name.startsWith("hs_err_pid") || name.startsWith("replay_pid")
                        || name.endsWith(".tmp") || name.endsWith(".dmp") || name.endsWith(".mdmp")) {
                    add(out, p, null);
                }
            }
        } catch (IOException ignored) {
            // unreadable folder
        }
    }

    /** %APPDATA%\name, %LOCALAPPDATA%\name, ~/.name and temp entries starting with the name. */
    static void outsideLocations(String program, Map<String, Found> out) {
        if (program == null || program.isBlank()) return;
        String appData = System.getenv("APPDATA"), local = System.getenv("LOCALAPPDATA");
        if (appData != null) add(out, Path.of(appData, program), FileKind.CONFIG);
        if (local != null) add(out, Path.of(local, program), FileKind.CACHE);
        add(out, Path.of(System.getProperty("user.home"), "." + program), FileKind.CONFIG);

        if (program.length() < 3) return; // too short a prefix to say anything about temp files
        String prefix = program.toLowerCase(Locale.ROOT);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(Path.of(System.getProperty("java.io.tmpdir")))) {
            for (Path p : ds)
                if (p.getFileName().toString().toLowerCase(Locale.ROOT).startsWith(prefix)) add(out, p, FileKind.TEMP);
        } catch (IOException ignored) {
            // no temp folder
        }
    }

    private static void ruleIncludes(Rules rules, Map<String, Found> out) {
        for (Rules.Rule r : rules.includes()) {
            if (!Glob.hasWildcard(r.glob())) {
                add(out, Path.of(r.glob()), r.type());
                continue;
            }
            String base = Glob.base(r.glob());
            if (base.isEmpty()) continue;
            Path b = Path.of(base);
            if (!Files.isDirectory(b)) continue;
            int[] count = {0};
            try {
                Files.walkFileTree(b, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                        return d.getFileName() != null && d.getFileName().toString().equals(".git")
                                ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                        String n = PathUtil.norm(f);
                        if (r.pattern().matcher(n).matches()) {
                            out.putIfAbsent(PathUtil.key(n), new Found(n, false, a.size(),
                                    a.lastModifiedTime().toMillis(), r.type()));
                            if (++count[0] >= MAX_RULE_FILES) return FileVisitResult.TERMINATE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path f, IOException e) {
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException ignored) {
                // partial results are fine
            }
        }
    }
}
