package cachecontrol;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Finds files that programs wrote before they used CacheControl. Every Java project below the chosen root is treated
 * as a program named after its folder: git repos contribute their untracked and ignored files, other folders their
 * known output folders and logs. Plain folders of projects are looked into one level further down. Folders that
 * aren't Java projects (C++, Unity, websites, asset folders) are skipped unless they have a cachecontrol.rules file.
 * Results are added as DISCOVERED and unconfirmed. Running it again only adds and updates.
 */
final class Discover {
    private Discover() {}

    /** @return number of items found */
    static int run(Path codeRoot, Index index, Consumer<String> progress) {
        int[] count = {0};
        for (Path dir : subfolders(codeRoot)) folder(dir, 0, index, progress, count);
        return count[0];
    }

    private static void folder(Path dir, int depth, Index index, Consumer<String> progress, int[] count) {
        String name = dir.getFileName().toString();
        progress.accept(name);
        if (isJavaProject(dir)) {
            Rules rules = Rules.load(dir);
            List<Scan.Found> items = Scan.programItems(name, dir, rules);
            index.touchProgram(name, PathUtil.norm(dir), null);
            for (Scan.Found f : items) {
                index.record(f.path(), f.dir(), f.size(), f.mtime(), Scan.typeOf(f, rules, dir), name,
                        Entry.Source.DISCOVERED);
                count[0]++;
            }
        }
        // a plain folder of projects (e.g. "work stuff") is looked into once more; a project folder is not
        if (!Git.isRepo(dir) && depth < 1 && !looksLikeProject(dir))
            for (Path sub : subfolders(dir)) folder(sub, depth + 1, index, progress, count);
    }

    private static final List<String> PROJECT_MARKERS = List.of("src", "build.gradle", "build.gradle.kts", "pom.xml",
            ".project", "settings.gradle", "CMakeLists.txt", "package.json");

    private static final Set<String> SKIP_DIRS = Set.of(".git", "node_modules", "build", "out",
            "bin", "target", ".gradle", ".idea");

    /**
     * A Java build file or Eclipse/IntelliJ Java project at the top, a cachecontrol.rules file, or a .java file within
     * a few levels (skipping output and dependency folders).
     */
    static boolean isJavaProject(Path dir) {
        for (String m : List.of("build.gradle", "build.gradle.kts", "pom.xml", ".classpath", Rules.FILE_NAME))
            if (Files.exists(dir.resolve(m))) return true;
        boolean[] found = {false};
        try {
            Files.walkFileTree(dir, Set.of(), 5, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) {
                    return !d.equals(dir) && SKIP_DIRS.contains(d.getFileName().toString())
                            ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
                    String n = f.getFileName().toString();
                    if (n.endsWith(".java") || n.endsWith(".iml")) {
                        found[0] = true;
                        return FileVisitResult.TERMINATE;
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path f, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            return false;
        }
        return found[0];
    }

    static boolean looksLikeProject(Path dir) {
        for (String m : PROJECT_MARKERS) if (Files.exists(dir.resolve(m))) return true;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.iml")) {
            return ds.iterator().hasNext();
        } catch (IOException e) {
            return false;
        }
    }

    private static List<Path> subfolders(Path dir) {
        List<Path> l = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, Files::isDirectory)) {
            for (Path p : ds) {
                String n = p.getFileName().toString();
                if (!n.startsWith(".")) l.add(p);
            }
        } catch (IOException ignored) {
            // unreadable
        }
        l.sort(null);
        return l;
    }
}
