package cachecontrol;

/** What kind of data a tracked file holds. Used for filtering and bulk deletes in the manager window. */
public enum FileKind {
    CACHE, CONFIG, DEPENDENCY, LOG, TEMP, USER_DATA, CRASH_DUMP, BUILD_OUTPUT, OTHER;

    static FileKind parse(String s, FileKind fallback) {
        if (s == null) return fallback;
        try {
            return valueOf(s.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }
}
