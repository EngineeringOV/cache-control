package cachecontrol;

import java.io.BufferedWriter;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;

/**
 * Tracks the files a program writes so they can be found and deleted later from the manager window.
 *
 * <p>No setup: the first call sets everything up. Write through these methods (or call {@link #track} for files
 * written another way) and open the manager with {@link #openWindow()}. The program name defaults to the program's
 * folder name; override it with {@code -Dcachecontrol.program=Name} (and the folder with {@code -Dcachecontrol.root}).
 *
 * <p>Types are optional everywhere: without one, the program's rules and the built-in classifier decide.
 */
public final class CacheControl {
    private CacheControl() {}

    // ------------------------------------------------------------ writing

    public static Path write(Path file, byte[] bytes, Type type, OpenOption... options) throws IOException {
        Files.write(file, bytes, options);
        track(file, type);
        return file;
    }

    public static Path write(Path file, byte[] bytes) throws IOException {
        return write(file, bytes, null);
    }

    public static Path writeString(Path file, CharSequence text, Type type, OpenOption... options) throws IOException {
        Files.writeString(file, text, StandardCharsets.UTF_8, options);
        track(file, type);
        return file;
    }

    public static Path writeString(Path file, CharSequence text) throws IOException {
        return writeString(file, text, null);
    }

    /** The file is recorded when the stream is closed. */
    public static OutputStream newOutputStream(Path file, Type type, OpenOption... options) throws IOException {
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
                    track(file, type);
                }
            }
        };
    }

    public static OutputStream newOutputStream(Path file) throws IOException {
        return newOutputStream(file, null);
    }

    /** UTF-8 writer; the file is recorded when the writer is closed. */
    public static BufferedWriter newBufferedWriter(Path file, Type type, OpenOption... options) throws IOException {
        return new BufferedWriter(new OutputStreamWriter(newOutputStream(file, type, options), StandardCharsets.UTF_8));
    }

    public static BufferedWriter newBufferedWriter(Path file) throws IOException {
        return newBufferedWriter(file, null);
    }

    /** Creates the folders and records the innermost one as a single item. */
    public static Path createDirectories(Path dir, Type type) throws IOException {
        Files.createDirectories(dir);
        track(dir, type);
        return dir;
    }

    public static Path copy(Path source, Path target, Type type, CopyOption... options) throws IOException {
        Files.copy(source, target, options);
        track(target, type);
        return target;
    }

    public static Path move(Path source, Path target, Type type, CopyOption... options) throws IOException {
        Files.move(source, target, options);
        try {
            Tracker.get().moved(source);
        } catch (RuntimeException ignored) {
            // tracking must never break the program
        }
        track(target, type);
        return target;
    }

    // ------------------------------------------------------------ tracking

    /** Records a file or folder this program wrote some other way (a library, a child process, native code). */
    public static void track(Path path, Type type) {
        try {
            Tracker.get().record(path, type);
        } catch (RuntimeException ignored) {
            // tracking must never break the program
        }
    }

    public static void track(Path path) {
        track(path, null);
    }

    /** Name this program is tracked under. */
    public static String program() {
        return Tracker.get().program;
    }

    // ------------------------------------------------------------ window

    /** Opens the manager window, or brings it to the front. Safe to call from any thread. */
    public static void openWindow() {
        ManagerWindow.open(false);
    }

    /** Runs the manager window on its own: {@code java -jar CacheControl.jar}. */
    public static void main(String[] args) {
        ManagerWindow.open(true);
    }
}
