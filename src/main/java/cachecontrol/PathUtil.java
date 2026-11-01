package cachecontrol;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;

/** Path normalization and small file helpers shared by the index, scans and deletes. */
final class PathUtil {
    static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");

    private PathUtil() {}

    /** Absolute, normalized, forward slashes. This is the form stored in the index. */
    static String norm(Path p) {
        return p.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    /** Map key for a normalized path: case-insensitive on Windows. */
    static String key(String normPath) {
        return WINDOWS ? normPath.toLowerCase(Locale.ROOT) : normPath;
    }

    static String key(Path p) {
        return key(norm(p));
    }

    /** True if {@code child} (normalized) is {@code parent} or inside it. */
    static boolean isUnder(String child, String parent) {
        String c = key(child), p = key(parent);
        if (p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return c.equals(p) || c.startsWith(p + "/");
    }

    /** Path relative to {@code root} when inside it, else the full path. Both normalized. */
    static String relativeOrFull(String path, String root) {
        if (root == null || !isUnder(path, root)) return path;
        int len = root.endsWith("/") ? root.length() - 1 : root.length();
        return path.length() > len ? path.substring(len + 1) : "";
    }

    /** True if any path segment is ".git" (the repo database is never touched). */
    static boolean insideGitDir(String normPath) {
        for (String seg : normPath.split("/")) if (seg.equalsIgnoreCase(".git")) return true;
        return false;
    }

    /** Size and newest modification time of a file, or of everything below a directory. */
    static long[] sizeAndMtime(Path p) {
        long[] r = {0, 0};
        try {
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            r[1] = a.lastModifiedTime().toMillis();
            if (!a.isDirectory()) {
                r[0] = a.size();
                return r;
            }
            Files.walkFileTree(p, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path f, BasicFileAttributes fa) {
                    r[0] += fa.size();
                    r[1] = Math.max(r[1], fa.lastModifiedTime().toMillis());
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path f, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // missing or unreadable: zeros
        }
        return r;
    }

    static void deleteRecursively(Path p) throws IOException {
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            Files.delete(p);
            return;
        }
        Files.walkFileTree(p, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                Files.delete(f);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                if (e != null) throw e;
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        String[] units = {"KB", "MB", "GB", "TB"};
        double v = bytes;
        int u = -1;
        do {
            v /= 1024;
            u++;
        } while (v >= 1024 && u < units.length - 1);
        return String.format(Locale.ROOT, v < 10 ? "%.1f %s" : "%.0f %s", v, units[u]);
    }
}
