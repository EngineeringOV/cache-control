package cachecontrol;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Applies a program's {@code limit} and {@code expire} rules: picks its items that are too old, or the oldest ones
 * past a size limit, and deletes them for good. Only items the program alone uses and that bulk deletes may touch are
 * considered, and the usual safety checks of {@link Deleter} still apply (changed items are left alone).
 */
final class Cleanup {
    private Cleanup() {}

    static Deleter.Result apply(String program, Rules rules, Index index) {
        List<Entry> picked = pick(program, rules, index.entries(), System.currentTimeMillis());
        if (picked.isEmpty()) return new Deleter.Result(0, 0, 0, 0, 0, List.of());
        return Deleter.execute(Deleter.plan(picked, program, index), false, true, index);
    }

    static List<Entry> pick(String program, Rules rules, List<Entry> entries, long now) {
        Set<String> nested = Index.nested(entries);
        List<Entry> mine = new ArrayList<>();
        for (Entry e : entries)
            if (!e.gone && e.bulkDeletable() && e.programs.size() == 1 && e.programs.contains(program)
                    && !nested.contains(e.key())) mine.add(e);
        mine.sort(Comparator.comparingLong((Entry e) -> e.lastWrite).reversed()); // newest first

        Map<String, Entry> out = new LinkedHashMap<>();
        for (Rules.Cleanup c : rules.cleanups) {
            long total = 0;
            for (Entry e : mine) {
                if (!c.matches(e.type)) continue;
                if (c.maxAge() >= 0 && e.lastWrite > 0 && now - e.lastWrite > c.maxAge()) out.put(e.key(), e);
                if (c.maxBytes() >= 0) {
                    total += Math.max(0, e.size);
                    if (total > c.maxBytes()) out.put(e.key(), e);
                }
            }
        }
        return new ArrayList<>(out.values());
    }
}
