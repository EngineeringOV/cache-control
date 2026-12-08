package cachecontrol;

import java.io.BufferedWriter;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Tracks the files a program writes so they can be found and deleted later from the manager window.
 *
 * <p>No setup: the first call sets everything up. Write through these methods (or call {@link #track} for files
 * written another way) and open the manager with {@link #openWindow()}. The program is named after the git repo (or,
 * outside a repo, the jar) its code runs from; name it yourself with {@link #setProgram} or
 * {@code -Dcachecontrol.program=Name} (and the folder with {@code -Dcachecontrol.root}).
 *
 * <p>Kinds are optional everywhere: without one, the program's rules and the built-in classifier decide. Writes inside
 * a folder the program already tracks fold into that folder's entry.
 *
 * <p>Tracking is off while unit tests run, and with {@code -Dcachecontrol.off=true}; the methods then only write.
 */
public final class CacheControl {
    private CacheControl() {}

    // ------------------------------------------------------------ setup

    /**
     * Names this program instead of the detected name. Call it first thing in {@code main}, before anything else
     * here. @return false (and changes nothing) if tracking had already started
     */
    public static boolean setProgram(String name) {
        return Tracker.configure(name, null);
    }

    /** Same, with the program's folder (its {@code cachecontrol.rules} and the git status scanned at exit). */
    public static boolean setProgram(String name, Path root) {
        return Tracker.configure(name, root);
    }

    // ------------------------------------------------------------ writing

    public static Path write(Path file, byte[] bytes, FileKind kind, OpenOption... options) throws IOException {
        Files.write(file, bytes, options);
        track(file, kind);
        return file;
    }

    public static Path write(Path file, byte[] bytes) throws IOException {
        return write(file, bytes, null);
    }

    public static Path writeString(Path file, CharSequence text, FileKind kind, OpenOption... options) throws IOException {
        Files.writeString(file, text, StandardCharsets.UTF_8, options);
        track(file, kind);
        return file;
    }

    public static Path writeString(Path file, CharSequence text) throws IOException {
        return writeString(file, text, null);
    }

    /**
     * Writes to a temp file next to {@code file} and moves it into place, so readers never see half a file and a
     * crash keeps the old one.
     */
    public static Path writeAtomic(Path file, byte[] bytes, FileKind kind) throws IOException {
        Path abs = file.toAbsolutePath();
        Path tmp = Files.createTempFile(abs.getParent(), "." + abs.getFileName(), ".tmp");
        try {
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, abs, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
        track(file, kind);
        return file;
    }

    /** {@link #writeAtomic} for UTF-8 text. */
    public static Path writeStringAtomic(Path file, CharSequence text, FileKind kind) throws IOException {
        return writeAtomic(file, text.toString().getBytes(StandardCharsets.UTF_8), kind);
    }

    /** The file is recorded when the stream is closed. */
    public static OutputStream newOutputStream(Path file, FileKind kind, OpenOption... options) throws IOException {
        OutputStream out = Files.newOutputStream(file, options);
        return new FilterOutputStream(out) {
            private boolean closed;

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                out.write(b, off, len);
            }

            @Override
            public void close() throws IOException {
                if (closed) return;
                closed = true;
                try {
                    super.close();
                } finally {
                    track(file, kind);
                }
            }
        };
    }

    public static OutputStream newOutputStream(Path file) throws IOException {
        return newOutputStream(file, null);
    }

    /** UTF-8 writer; the file is recorded when the writer is closed. */
    public static BufferedWriter newBufferedWriter(Path file, FileKind kind, OpenOption... options) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(newOutputStream(file, kind, options), StandardCharsets.UTF_8));
    }

    public static BufferedWriter newBufferedWriter(Path file) throws IOException {
        return newBufferedWriter(file, null);
    }

    /** Creates the folders and records the innermost one as a single item. */
    public static Path createDirectories(Path dir, FileKind kind) throws IOException {
        Files.createDirectories(dir);
        track(dir, kind);
        return dir;
    }

    public static Path copy(Path source, Path target, FileKind kind, CopyOption... options) throws IOException {
        Files.copy(source, target, options);
        track(target, kind);
        return target;
    }

    public static Path move(Path source, Path target, FileKind kind, CopyOption... options) throws IOException {
        Files.move(source, target, options);
        try {
            Tracker t = Tracker.get();
            if (t != null) t.moved(source);
        } catch (RuntimeException ignored) {
            // tracking must never break the program
        }
        track(target, kind);
        return target;
    }

    /** A new temp file (in {@code java.io.tmpdir}), tracked as TEMP until it is deleted. */
    public static Path createTempFile(String prefix, String suffix) throws IOException {
        Path p = Files.createTempFile(prefix, suffix);
        track(p, FileKind.TEMP);
        return p;
    }

    /** A new temp folder, tracked as one TEMP item until it is deleted. */
    public static Path createTempDirectory(String prefix) throws IOException {
        Path p = Files.createTempDirectory(prefix);
        track(p, FileKind.TEMP);
        return p;
    }

    /** Deletes a file, or a folder with everything in it, and stops tracking it. @return false if it didn't exist */
    public static boolean delete(Path path) throws IOException {
        boolean existed = Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        PathUtil.deleteRecursively(path);
        untrack(path);
        return existed;
    }

    // ------------------------------------------------------------ tracking

    /** Records a file or folder this program wrote some other way (a library, a child process, native code). */
    public static void track(Path path, FileKind kind) {
        try {
            Tracker t = Tracker.get();
            if (t != null) t.record(path, kind);
        } catch (RuntimeException ignored) {
            // tracking must never break the program
        }
    }

    public static void track(Path path) {
        track(path, null);
    }

    /**
     * Forgets a path this program wrote (for this program only, if others use it too); the file stays. Files deleted
     * through {@link #delete} and TEMP items whose files are gone are forgotten on their own.
     */
    public static void untrack(Path path) {
        try {
            Tracker t = Tracker.get();
            if (t != null) t.untrack(path);
        } catch (RuntimeException ignored) {
            // tracking must never break the program
        }
    }

    /** Name this program is tracked under, or null when tracking is off. */
    public static String program() {
        Tracker t = Tracker.get();
        return t == null ? null : t.program;
    }

    /** False while tests run or with {@code -Dcachecontrol.off=true}. */
    public static boolean isTracking() {
        return Tracker.get() != null;
    }

    // ------------------------------------------------------------ window

    /** Opens the manager window, or brings it to the front. Safe to call from any thread. */
    public static void openWindow() {
        ManagerWindow.open(false);
    }

    /**
     * The command line, for servers and scripts without a display: {@code list}, {@code programs}, {@code clean},
     * {@code refresh}, {@code discover}, {@code rules}; {@code help} explains them. A program can pass its own
     * arguments through (e.g. {@code myprog files list --type CACHE}).
     *
     * @return exit code: 0 ok, 1 failed, 2 bad arguments
     */
    public static int cli(String... args) {
        return Cli.run(args, System.out, System.err, System.in);
    }

    /**
     * {@code java -jar cache-control.jar} opens the manager window; with arguments it runs {@link #cli} instead.
     */
    public static void main(String[] args) {
        if (args.length == 0 && !java.awt.GraphicsEnvironment.isHeadless()) ManagerWindow.open(true);
        else System.exit(cli(args.length == 0 ? new String[]{"help"} : args));
    }
}
