package cachecontrol;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The shared index of all tracked files of all programs, stored in {@code ~/.cachecontrol/index.json}.
 *
 * <p>Several programs may use it at once. Changes are kept in memory and written by {@link #sync()}, which takes an OS
 * file lock, reads what is on disk, merges the local changes in, writes the result atomically and adopts it.
 */
final class Index {
    /** A program that uses (or used) CacheControl, or was found by Discover. */
    static final class Program {
        final String name;
        String root;
        long lastSeen;
        boolean running;
        long updated;

        Program(String name) {
            this.name = name;
        }

        Program copy() {
            Program p = new Program(name);
            p.root = root;
            p.lastSeen = lastSeen;
            p.running = running;
            p.updated = updated;
            return p;
        }

        /** Running according to its heartbeat (saved at least every 30 s while it runs). */
        boolean probablyRunning() {
            return running && System.currentTimeMillis() - lastSeen < 90_000;
        }
    }

    private static volatile Index instance;

    static Index get() {
        Index i = instance;
        if (i == null) {
            synchronized (Index.class) {
                if (instance == null) {
                    String home = System.getProperty("cachecontrol.home");
                    instance = new Index(home != null ? Path.of(home)
                            : Path.of(System.getProperty("user.home"), ".cachecontrol"));
                }
                i = instance;
            }
        }
        return i;
    }

    final Path home, file, lockFile;
    private TreeMap<String, Entry> entries = new TreeMap<>();
    private Map<String, Program> programs = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    private Map<String, String> settings = new TreeMap<>();
    private final Set<String> dirty = new HashSet<>();
    private final Set<String> removed = new HashSet<>();
    private final Map<String, Set<String>> programRemovals = new HashMap<>();
    private final Set<String> dirtyPrograms = new HashSet<>();
    private final Set<String> dirtySettings = new HashSet<>();
    private long loadedMtime = -1;
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    Index(Path home) {
        this.home = home.toAbsolutePath().normalize();
        this.file = this.home.resolve("index.json");
        this.lockFile = this.home.resolve("index.lock");
    }

    /** Called (on the syncing thread) after the in-memory state was replaced by a sync. */
    void addListener(Runnable r) {
        listeners.add(r);
    }

    void removeListener(Runnable r) {
        listeners.remove(r);
    }

    // ---------------------------------------------------------------- changes

    /**
     * Adds or updates an entry. A recorded folder absorbs the entries below it that have the same type and programs:
     * it already counts them.
     *
     * @param size    -1 if not known yet (see {@link #updateSize}); an existing entry keeps its size then
     * @param type    null keeps the current type (OTHER for new entries); ignored if the type was set by hand
     * @param program null to not attribute it to a program
     */
    synchronized Entry record(String path, boolean dir, long size, long mtime, FileKind type, String program,
                              Entry.Source source) {
        String key = PathUtil.key(path);
        long now = System.currentTimeMillis();
        Entry e = entries.get(key);
        if (size < 0) size = e != null && e.size >= 0 ? e.size : -1;
        if (e == null) {
            e = new Entry(path);
            e.source = source;
            e.confirmed = source == Entry.Source.RECORDED;
            e.firstWrite = mtime > 0 ? mtime : now;
            entries.put(key, e);
        } else if (source == Entry.Source.RECORDED) {
            e.source = Entry.Source.RECORDED;
            e.confirmed = true;
        }
        if (program != null) {
            e.programs.add(program);
            Set<String> r = programRemovals.get(key);
            if (r != null) r.remove(program);
        }
        if (type != null && !e.typeManual) e.type = type;
        e.dir = dir;
        e.size = size;
        e.lastWrite = mtime > 0 ? mtime : now;
        e.gone = false;
        e.updated = now;
        removed.remove(key);
        dirty.add(key);
        if (dir && source == Entry.Source.RECORDED && program != null) absorbBelow(key, e);
        return e;
    }

    /** Drops entries inside {@code folder} that say nothing more than the folder does. */
    private void absorbBelow(String key, Entry folder) {
        List<String> gone = new ArrayList<>();
        for (Map.Entry<String, Entry> c : below(key).entrySet()) {
            Entry e = c.getValue();
            if (e.type == folder.type && !e.typeManual && e.source == Entry.Source.RECORDED
                    && folder.programs.containsAll(e.programs)) gone.add(c.getKey());
        }
        if (!gone.isEmpty()) remove(gone);
    }

    /** Entries strictly inside the folder with this key. */
    private Map<String, Entry> below(String key) {
        return entries.subMap(key + "/", true, key + "0", false); // '0' sorts right after '/'
    }

    /**
     * A write inside a folder this program already tracks with the same type (or with no type asked for) is folded
     * into that folder instead of getting its own entry: only its last write time changes, and its size is counted
     * again later.
     *
     * @return the folder's key, or null if the path gets its own entry
     */
    synchronized String foldIntoFolder(String path, FileKind type, String program, long mtime) {
        String key = PathUtil.key(path);
        if (entries.containsKey(key)) return null;
        for (int i = key.lastIndexOf('/'); i > 0; i = key.lastIndexOf('/', i - 1)) {
            Entry f = entries.get(key.substring(0, i));
            if (f == null) continue;
            if (!f.dir || f.gone || !f.programs.contains(program) || (type != null && type != f.type)) return null;
            f.lastWrite = Math.max(f.lastWrite, mtime > 0 ? mtime : System.currentTimeMillis());
            touch(f.key(), f);
            return f.key();
        }
        return null;
    }

    /** Fills in a size measured later (sizes of folders are measured lazily). */
    synchronized void updateSize(String key, long size, long mtime) {
        Entry e = entries.get(key);
        if (e == null || (e.size == size && e.lastWrite >= mtime)) return;
        e.size = size;
        e.lastWrite = Math.max(e.lastWrite, mtime);
        touch(key, e);
    }

    /** After a folder is deleted, the entries inside it are gone too. */
    synchronized void markGoneBelow(String key) {
        for (Map.Entry<String, Entry> c : below(key).entrySet())
            if (!c.getValue().gone) {
                c.getValue().gone = true;
                touch(c.getKey(), c.getValue());
            }
    }

    /** Stops tracking a path for a program; the entry is dropped once no program uses it. */
    synchronized void untrack(String key, String program) {
        Entry e = entries.get(key);
        if (e == null) return;
        if (program != null && e.programs.size() > 1 && e.programs.contains(program)) removeProgram(key, program);
        else remove(List.of(key));
    }

    /**
     * Keys of the entries that sit inside another entry of the same list. Totals skip them so a folder and the files
     * tracked inside it aren't counted twice.
     */
    static Set<String> nested(Collection<Entry> list) {
        Set<String> keys = new HashSet<>();
        for (Entry e : list) if (!e.gone) keys.add(e.key());
        Set<String> out = new HashSet<>();
        for (String k : keys)
            for (int i = k.lastIndexOf('/'); i > 0; i = k.lastIndexOf('/', i - 1))
                if (keys.contains(k.substring(0, i))) {
                    out.add(k);
                    break;
                }
        return out;
    }

    synchronized void setType(Collection<String> keys, FileKind type) {
        for (String k : keys) {
            Entry e = entries.get(k);
            if (e == null) continue;
            e.type = type;
            e.typeManual = true;
            touch(k, e);
        }
    }

    synchronized void confirm(Collection<String> keys) {
        for (String k : keys) {
            Entry e = entries.get(k);
            if (e == null || e.confirmed) continue;
            e.confirmed = true;
            touch(k, e);
        }
    }

    synchronized void setGone(String key, boolean gone) {
        Entry e = entries.get(key);
        if (e == null || e.gone == gone) return;
        e.gone = gone;
        touch(key, e);
    }

    synchronized void remove(Collection<String> keys) {
        for (String k : keys) {
            entries.remove(k);
            dirty.remove(k);
            programRemovals.remove(k);
            removed.add(k);
        }
    }

    /** Detaches a program from a shared entry; the file itself stays. */
    synchronized void removeProgram(String key, String program) {
        Entry e = entries.get(key);
        if (e == null) return;
        e.programs.remove(program);
        programRemovals.computeIfAbsent(key, k -> new HashSet<>()).add(program);
        touch(key, e);
    }

    private void touch(String key, Entry e) {
        e.updated = System.currentTimeMillis();
        dirty.add(key);
    }

    synchronized void touchProgram(String name, String root, Boolean running) {
        Program p = programs.computeIfAbsent(name, Program::new);
        if (root != null) p.root = root;
        if (running != null) {
            p.running = running;
            p.lastSeen = System.currentTimeMillis();
        }
        p.updated = System.currentTimeMillis();
        dirtyPrograms.add(name);
    }

    synchronized String setting(String key) {
        return settings.get(key);
    }

    synchronized void setSetting(String key, String value) {
        if (value == null) settings.remove(key);
        else settings.put(key, value);
        dirtySettings.add(key);
    }

    // ---------------------------------------------------------------- reads (copies, safe to use on any thread)

    synchronized List<Entry> entries() {
        List<Entry> l = new ArrayList<>(entries.size());
        for (Entry e : entries.values()) l.add(e.copy());
        return l;
    }

    synchronized Entry entry(String key) {
        Entry e = entries.get(key);
        return e == null ? null : e.copy();
    }

    synchronized List<Program> programs() {
        List<Program> l = new ArrayList<>();
        for (Program p : programs.values()) l.add(p.copy());
        return l;
    }

    synchronized Program program(String name) {
        Program p = programs.get(name);
        return p == null ? null : p.copy();
    }

    synchronized boolean hasChanges() {
        return !dirty.isEmpty() || !removed.isEmpty() || !programRemovals.isEmpty() || !dirtyPrograms.isEmpty()
                || !dirtySettings.isEmpty();
    }

    // ---------------------------------------------------------------- disk

    /** Syncs only if there are local changes or another process changed the file. */
    void syncIfNeeded() throws IOException {
        boolean need;
        synchronized (this) {
            need = hasChanges() || fileMtime() != loadedMtime;
        }
        if (need) sync();
    }

    /** Merges local changes with the file on disk, writes the result and adopts it. */
    void sync() throws IOException {
        synchronized (this) {
            Files.createDirectories(home);
            try (FileChannel ch = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = ch.lock()) {
                TreeMap<String, Entry> diskEntries = new TreeMap<>();
                Map<String, Program> diskPrograms = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                Map<String, String> diskSettings = new TreeMap<>();
                read(diskEntries, diskPrograms, diskSettings);

                boolean changes = hasChanges();
                for (String k : removed) diskEntries.remove(k);
                for (String k : dirty) {
                    Entry local = entries.get(k);
                    if (local == null) continue;
                    Entry d = diskEntries.get(k);
                    diskEntries.put(k, d == null ? local.copy() : Entry.merge(d, local));
                }
                for (Map.Entry<String, Set<String>> r : programRemovals.entrySet()) {
                    Entry d = diskEntries.get(r.getKey());
                    if (d != null) d.programs.removeAll(r.getValue());
                }
                for (String name : dirtyPrograms) {
                    Program local = programs.get(name);
                    Program d = diskPrograms.get(name);
                    if (local != null && (d == null || local.updated >= d.updated)) {
                        Program c = local.copy();
                        if (c.root == null && d != null) c.root = d.root;
                        diskPrograms.put(name, c);
                    }
                }
                for (String k : dirtySettings) {
                    String v = settings.get(k);
                    if (v == null) diskSettings.remove(k);
                    else diskSettings.put(k, v);
                }
                if (changes) write(diskEntries, diskPrograms, diskSettings);

                entries = diskEntries;
                programs = diskPrograms;
                settings = diskSettings;
                dirty.clear();
                removed.clear();
                programRemovals.clear();
                dirtyPrograms.clear();
                dirtySettings.clear();
                loadedMtime = fileMtime();
            }
        }
        for (Runnable r : listeners) r.run();
    }

    private long fileMtime() {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    private void read(Map<String, Entry> es, Map<String, Program> ps, Map<String, String> ss) throws IOException {
        if (!Files.isRegularFile(file)) return;
        Object root;
        try {
            root = Json.parse(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            // keep the broken file for inspection and start over rather than refusing to work
            Files.copy(file, home.resolve("index.broken-" + System.currentTimeMillis() + ".json"),
                    StandardCopyOption.REPLACE_EXISTING);
            return;
        }
        if (!(root instanceof Map<?, ?> m)) return;
        if (m.get("files") instanceof List<?> files)
            for (Object o : files) {
                if (!(o instanceof Map<?, ?> fm)) continue;
                Entry e = Entry.fromJson(fm);
                if (e != null) es.put(e.key(), e);
            }
        if (m.get("programs") instanceof Map<?, ?> pm)
            for (Map.Entry<?, ?> pe : pm.entrySet()) {
                if (!(pe.getValue() instanceof Map<?, ?> v)) continue;
                Program p = new Program(String.valueOf(pe.getKey()));
                p.root = v.get("root") instanceof String s ? s : null;
                p.lastSeen = Entry.parseTime(v.get("lastSeen"));
                p.running = Boolean.TRUE.equals(v.get("running"));
                p.updated = Entry.parseTime(v.get("updated"));
                ps.put(p.name, p);
            }
        if (m.get("settings") instanceof Map<?, ?> sm)
            for (Map.Entry<?, ?> se : sm.entrySet())
                if (se.getValue() instanceof String s) ss.put(String.valueOf(se.getKey()), s);
    }

    private void write(Map<String, Entry> es, Map<String, Program> ps, Map<String, String> ss) throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", 1L);
        Map<String, Object> pm = new LinkedHashMap<>();
        for (Program p : ps.values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("root", p.root);
            m.put("lastSeen", Entry.time(p.lastSeen));
            m.put("running", p.running);
            m.put("updated", Entry.time(p.updated));
            pm.put(p.name, m);
        }
        root.put("programs", pm);
        root.put("settings", ss);
        List<Object> files = new ArrayList<>();
        es.values().stream().sorted((a, b) -> a.path.compareToIgnoreCase(b.path)).forEach(e -> files.add(e.toJson()));
        root.put("files", files);

        Path tmp = home.resolve("index.json.tmp");
        Files.writeString(tmp, Json.write(root), StandardCharsets.UTF_8);
        IOException last = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                try {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (IOException e) {
                // on Windows a reader may briefly hold the file open
                last = e;
                try {
                    Thread.sleep(50L * (attempt + 1));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw last;
    }
}
