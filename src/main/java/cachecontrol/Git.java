package cachecontrol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** The few git commands CacheControl needs. Fails with IOException when git is missing or the repo is unusable. */
final class Git {
    private Git() {}

    static boolean isRepo(Path dir) {
        return dir != null && Files.exists(dir.resolve(".git"));
    }

    /** Nearest folder at or above {@code p} that has a {@code .git}, or null. */
    static Path repoRoot(Path p) {
        for (Path d = p.toAbsolutePath().normalize(); d != null; d = d.getParent())
            if (isRepo(d)) return d;
        return null;
    }

    /**
     * Untracked and ignored paths of a repo, relative, with forward slashes. Folders that are untracked or ignored as a
     * whole are listed once, ending in "/".
     */
    static List<String> untrackedAndIgnored(Path repo) throws IOException {
        String out = run(repo, "status", "--porcelain", "-z", "--ignored");
        List<String> result = new ArrayList<>();
        String[] parts = out.split("\0");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            if (p.length() < 4) continue;
            String xy = p.substring(0, 2);
            if (xy.charAt(0) == 'R' || xy.charAt(0) == 'C') i++; // rename/copy: the old path follows
            if (xy.equals("??") || xy.equals("!!")) result.add(p.substring(3));
        }
        return result;
    }

    /** Keys ({@link PathUtil#key}) of every file git tracks in the repo. */
    static Set<String> trackedKeys(Path repo) throws IOException {
        String out = run(repo, "ls-files", "-z");
        Set<String> keys = new HashSet<>();
        for (String rel : out.split("\0")) if (!rel.isEmpty()) keys.add(PathUtil.key(repo.resolve(rel)));
        return keys;
    }

    private static String run(Path dir, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of("git", "-C", dir.toString(), "-c", "core.quotepath=off"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream in = p.getInputStream()) {
                in.transferTo(buf);
            } catch (IOException ignored) {
                // process died; exit code tells
            }
        }, "cachecontrol-git");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!p.waitFor(60, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException("git " + args[0] + " timed out in " + dir);
            }
            reader.join(5000);
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
        if (p.exitValue() != 0) throw new IOException("git " + args[0] + " failed in " + dir + " (exit " + p.exitValue() + ")");
        synchronized (buf) {
            return buf.toString(StandardCharsets.UTF_8);
        }
    }
}
