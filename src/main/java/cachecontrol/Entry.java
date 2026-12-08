package cachecontrol;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** One tracked file or directory in the index. Times are epoch millis, 0 = unknown. */
final class Entry {
    enum Source { RECORDED, DISCOVERED }

    final String path;
    final Set<String> programs = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    FileKind type = FileKind.OTHER;
    /** FileKind was set by hand in the window; automatic classification no longer changes it. */
    boolean typeManual;
    boolean dir;
    long size;
    long firstWrite;
    long lastWrite;
    Source source = Source.RECORDED;
    /** Discovered entries must be confirmed before bulk deletes include them. Recorded ones always are. */
    boolean confirmed = true;
    boolean gone;
    /** When this entry last changed in the index; the newer side wins when two processes merge. */
    long updated;

    Entry(String path) {
        this.path = path;
    }

    String key() {
        return PathUtil.key(path);
    }

    /** Included in bulk deletes (by type, by program, by age). */
    boolean bulkDeletable() {
        return source == Source.RECORDED || confirmed;
    }

    Entry copy() {
        Entry e = new Entry(path);
        e.programs.addAll(programs);
        e.type = type;
        e.typeManual = typeManual;
        e.dir = dir;
        e.size = size;
        e.firstWrite = firstWrite;
        e.lastWrite = lastWrite;
        e.source = source;
        e.confirmed = confirmed;
        e.gone = gone;
        e.updated = updated;
        return e;
    }

    /** Combines two versions of the same entry: newest wins, program lists are joined, recorded beats discovered. */
    static Entry merge(Entry a, Entry b) {
        Entry base = a.updated >= b.updated ? a : b, other = base == a ? b : a;
        Entry r = base.copy();
        r.programs.addAll(other.programs);
        r.lastWrite = Math.max(a.lastWrite, b.lastWrite);
        if (a.firstWrite > 0 && b.firstWrite > 0) r.firstWrite = Math.min(a.firstWrite, b.firstWrite);
        else r.firstWrite = Math.max(a.firstWrite, b.firstWrite);
        if (a.source == Source.RECORDED || b.source == Source.RECORDED) r.source = Source.RECORDED;
        r.confirmed = a.confirmed || b.confirmed;
        return r;
    }

    Map<String, Object> toJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        m.put("programs", new ArrayList<>(programs));
        m.put("type", type.name());
        if (typeManual) m.put("typeManual", true);
        if (dir) m.put("dir", true);
        m.put("size", size);
        m.put("firstWrite", time(firstWrite));
        m.put("lastWrite", time(lastWrite));
        m.put("source", source.name());
        m.put("confirmed", confirmed);
        if (gone) m.put("gone", true);
        m.put("updated", time(updated));
        return m;
    }

    static Entry fromJson(Map<?, ?> m) {
        Object p = m.get("path");
        if (!(p instanceof String s) || s.isEmpty()) return null;
        Entry e = new Entry(s);
        if (m.get("programs") instanceof List<?> l) for (Object o : l) if (o instanceof String n) e.programs.add(n);
        e.type = FileKind.parse(str(m.get("type")), FileKind.OTHER);
        e.typeManual = Boolean.TRUE.equals(m.get("typeManual"));
        e.dir = Boolean.TRUE.equals(m.get("dir"));
        e.size = m.get("size") instanceof Number n ? n.longValue() : 0;
        e.firstWrite = parseTime(m.get("firstWrite"));
        e.lastWrite = parseTime(m.get("lastWrite"));
        e.source = "DISCOVERED".equals(m.get("source")) ? Source.DISCOVERED : Source.RECORDED;
        e.confirmed = !Boolean.FALSE.equals(m.get("confirmed"));
        e.gone = Boolean.TRUE.equals(m.get("gone"));
        e.updated = parseTime(m.get("updated"));
        return e;
    }

    static Object time(long millis) {
        return millis <= 0 ? null : Instant.ofEpochMilli(millis).toString();
    }

    static long parseTime(Object o) {
        if (!(o instanceof String s)) return 0;
        try {
            return Instant.parse(s).toEpochMilli();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static String str(Object o) {
        return o instanceof String s ? s : null;
    }
}
