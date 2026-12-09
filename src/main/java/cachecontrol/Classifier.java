package cachecontrol;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;

/** Built-in rules that guess a file's type from its path and extension. First match wins. */
final class Classifier {
    private Classifier() {}

    private static final Set<String> CONFIG_EXT = Set.of("cfg", "properties", "ini", "conf", "config", "toml", "yml", "yaml");
    private static final Set<String> DEP_EXT = Set.of("jar", "dll", "so", "dylib", "jnilib");
    private static final Set<String> DEP_DIRS = Set.of("lib", "libs", "natives", "node_modules", "dependencies");
    private static final Set<String> BUILD_DIRS = Set.of("build", "out", "bin", "target", "dist", "classes");
    private static final Set<String> CACHE_DIRS = Set.of("cache", ".cache", "caches", ".gradle", "thumbnails");
    private static final Set<String> TEMP_DIRS = Set.of("tmp", "temp");

    private static final String TMP = norm(System.getProperty("java.io.tmpdir"));
    private static final String LOCALAPPDATA = norm(System.getenv("LOCALAPPDATA"));
    private static final String APPDATA = norm(System.getenv("APPDATA"));

    private static String norm(String p) {
        return p == null || p.isBlank() ? null : PathUtil.norm(Path.of(p));
    }

    /**
     * @param path normalized absolute path
     * @param root program root (normalized) or null; folder names are only matched below it, so a project that
     *             itself lives under a "bin" or "out" folder isn't misread
     */
    static FileKind classify(String path, String root) {
        String rel = PathUtil.relativeOrFull(path, root).toLowerCase(Locale.ROOT);
        String[] segs = rel.split("/");
        String name = segs[segs.length - 1];
        int dot = name.lastIndexOf('.');
        String ext = dot > 0 ? name.substring(dot + 1) : "";

        if ((name.startsWith("hs_err_pid") && ext.equals("log")) || ext.equals("dmp") || ext.equals("mdmp")
                || name.startsWith("replay_pid")) return FileKind.CRASH_DUMP;
        if (ext.equals("log") || hasSeg(segs, "logs") || hasSeg(segs, "log")) return FileKind.LOG;
        if (CONFIG_EXT.contains(ext) || hasSeg(segs, "config") || hasSeg(segs, ".config") || name.startsWith("settings."))
            return FileKind.CONFIG;
        if (DEP_EXT.contains(ext) || hasAny(segs, DEP_DIRS)) return FileKind.DEPENDENCY;
        if (ext.equals("class") || hasAny(segs, BUILD_DIRS)) return FileKind.BUILD_OUTPUT;
        if (ext.equals("cache") || hasAny(segs, CACHE_DIRS)) return FileKind.CACHE;
        if (ext.equals("tmp") || hasAny(segs, TEMP_DIRS)) return FileKind.TEMP;
        if (hasSeg(segs, "downloads")) return FileKind.USER_DATA;
        // locations outside the program folder
        if (LOCALAPPDATA != null && PathUtil.isUnder(path, LOCALAPPDATA)) return FileKind.CACHE;
        if (TMP != null && PathUtil.isUnder(path, TMP)) return FileKind.TEMP;
        if (APPDATA != null && PathUtil.isUnder(path, APPDATA)) return FileKind.CONFIG;
        return FileKind.OTHER;
    }

    private static boolean hasSeg(String[] segs, String s) {
        for (String x : segs) if (x.equals(s)) return true;
        return false;
    }

    private static boolean hasAny(String[] segs, Set<String> set) {
        for (String x : segs) if (set.contains(x)) return true;
        return false;
    }
}
