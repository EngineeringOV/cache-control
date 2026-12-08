package cachecontrol;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/** The text-mode manager, for machines without a display. See {@link #HELP}. */
final class Cli {
    private Cli() {}

    static final String HELP = """
            Usage: cache-control <command> [options]

              list       tracked items          [filters]
              programs   programs and their totals
              clean      delete items           [filters] [--permanent] [--include-changed] [--yes]
              rules      apply a program's limit/expire rules now   --program NAME [--yes]
              refresh    re-check the disk: sizes and missing files
              discover   find files programs wrote before they used CacheControl   FOLDER

            Filters:
              --program NAME     items of one program (clean then only detaches it from shared items)
              --type T[,T...]    CACHE CONFIG DEPENDENCY LOG TEMP USER_DATA CRASH_DUMP BUILD_OUTPUT OTHER
              --older AGE        not written for AGE (30m, 12h, 7d, 2w)
              --path TEXT        path contains TEXT
              --gone             include items whose files no longer exist

            clean asks before deleting unless --yes is given, skips unconfirmed discovered items, and uses the
            recycle bin unless --permanent is given (where there is no recycle bin, --permanent is required).
            """;

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    /** Parsed options. */
    private static final class Opts {
        String program, path, folder;
        Set<FileKind> kinds;
        long olderThan = -1;
        boolean gone, yes, permanent, includeChanged;
    }

    static int run(String[] args, PrintStream out, PrintStream err, InputStream in) {
        if (args.length == 0 || args[0].equals("help") || args[0].equals("--help") || args[0].equals("-h")) {
            out.print(HELP);
            return 0;
        }
        Opts o;
        try {
            o = parse(args);
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            err.println("Run 'help' for usage.");
            return 2;
        }
        Index index = Index.get();
        try {
            index.sync();
            return switch (args[0]) {
                case "list" -> list(index, o, out);
                case "programs" -> programs(index, out);
                case "clean" -> clean(index, o, out, err, in);
                case "rules" -> rules(index, o, out, err, in);
                case "refresh" -> refresh(index, out);
                case "discover" -> discover(index, o, out, err);
                default -> {
                    err.println("Unknown command: " + args[0] + "\nRun 'help' for usage.");
                    yield 2;
                }
            };
        } catch (IOException e) {
            err.println("Couldn't read or save the index (" + index.file + "): " + e.getMessage());
            return 1;
        }
    }

    private static Opts parse(String[] args) {
        Opts o = new Opts();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--program" -> o.program = value(args, ++i, a);
                case "--path" -> o.path = value(args, ++i, a).toLowerCase(Locale.ROOT);
                case "--older" -> o.olderThan = PathUtil.parseAge(value(args, ++i, a));
                case "--type" -> {
                    o.kinds = EnumSet.noneOf(FileKind.class);
                    for (String t : value(args, ++i, a).split(",")) {
                        FileKind k = FileKind.parse(t, null);
                        if (k == null) throw new IllegalArgumentException("Unknown type: " + t);
                        o.kinds.add(k);
                    }
                }
                case "--gone" -> o.gone = true;
                case "--yes", "-y" -> o.yes = true;
                case "--permanent" -> o.permanent = true;
                case "--include-changed" -> o.includeChanged = true;
                default -> {
                    if (a.startsWith("-") || o.folder != null) throw new IllegalArgumentException("Unknown option: " + a);
                    o.folder = a;
                }
            }
        }
        return o;
    }

    private static String value(String[] args, int i, String option) {
        if (i >= args.length) throw new IllegalArgumentException(option + " needs a value");
        return args[i];
    }

    private static Predicate<Entry> filter(Opts o) {
        long now = System.currentTimeMillis();
        return e -> (o.program == null || e.programs.contains(o.program))
                && (o.kinds == null || o.kinds.contains(e.type))
                && (o.olderThan < 0 || (e.lastWrite > 0 && now - e.lastWrite > o.olderThan))
                && (o.path == null || e.path.toLowerCase(Locale.ROOT).contains(o.path))
                && (o.gone || !e.gone);
    }

    private static List<Entry> select(Index index, Opts o) {
        List<Entry> l = new ArrayList<>(index.entries().stream().filter(filter(o)).toList());
        l.sort(Comparator.comparing((Entry e) -> e.path, String.CASE_INSENSITIVE_ORDER));
        return l;
    }

    private static int list(Index index, Opts o, PrintStream out) {
        List<Entry> rows = select(index, o);
        for (Entry e : rows)
            out.printf("%9s  %-12s  %-16s  %-20s  %s%s%s%n", PathUtil.humanSize(e.size), e.type,
                    e.lastWrite > 0 ? TIME.format(Instant.ofEpochMilli(e.lastWrite)) : "",
                    String.join(",", e.programs), e.path, e.dir ? "/" : "",
                    e.gone ? "  (gone)" : !e.bulkDeletable() ? "  (unconfirmed)" : "");
        out.println(rows.size() + (rows.size() == 1 ? " item, " : " items, ") + PathUtil.humanSize(total(rows)));
        return 0;
    }

    /** Sum of sizes, each byte once: items inside another listed item are left out. */
    static long total(List<Entry> rows) {
        Set<String> nested = Index.nested(rows);
        long t = 0;
        for (Entry e : rows) if (!e.gone && !nested.contains(e.key())) t += Math.max(0, e.size);
        return t;
    }

    private static int programs(Index index, PrintStream out) {
        List<Entry> all = index.entries();
        for (Index.Program p : index.programs()) {
            List<Entry> mine = all.stream().filter(e -> e.programs.contains(p.name)).toList();
            out.printf("%-24s %9s  %5d items  %s%s%n", p.name, PathUtil.humanSize(total(mine)), mine.size(),
                    p.root == null ? "" : p.root, p.probablyRunning() ? "  (running)" : "");
        }
        return 0;
    }

    private static int clean(Index index, Opts o, PrintStream out, PrintStream err, InputStream in) {
        if (o.program == null && o.kinds == null && o.olderThan < 0 && o.path == null && !o.gone) {
            err.println("clean needs at least one filter (--program, --type, --older, --path or --gone).");
            return 2;
        }
        List<Entry> picked = select(index, o).stream().filter(Entry::bulkDeletable).toList();
        return delete(index, picked, o.program, o, out, err, in);
    }

    private static int rules(Index index, Opts o, PrintStream out, PrintStream err, InputStream in) {
        if (o.program == null) {
            err.println("rules needs --program NAME.");
            return 2;
        }
        Index.Program p = index.program(o.program);
        if (p == null || p.root == null) {
            err.println("The folder of " + o.program + " isn't known yet.");
            return 1;
        }
        Rules rules = Rules.load(Path.of(p.root));
        if (!rules.hasCleanup()) {
            out.println(p.root + "/" + Rules.FILE_NAME + " has no limit or expire lines.");
            return 0;
        }
        List<Entry> picked = Cleanup.pick(o.program, rules, index.entries(), System.currentTimeMillis());
        o.permanent = true; // like the automatic cleanup at exit
        return delete(index, picked, o.program, o, out, err, in);
    }

    private static int delete(Index index, List<Entry> picked, String program, Opts o, PrintStream out,
                              PrintStream err, InputStream in) {
        if (picked.isEmpty()) {
            out.println("Nothing to delete.");
            return 0;
        }
        if (!o.permanent && !Deleter.trashSupported()) {
            err.println("There is no recycle bin here: add --permanent to delete for good.");
            return 2;
        }
        List<Deleter.Item> plan = Deleter.plan(picked, program, index);
        long bytes = 0;
        int n = 0;
        for (Deleter.Item it : plan) {
            String what = switch (it.action) {
                case UNLINK -> "KEEP     (still used by " + String.join(", ", it.others) + ") ";
                case FORGET -> "MISSING  ";
                case DELETE -> it.blocked != null ? "BLOCKED  (" + it.blocked + ") "
                        : it.changed && !o.includeChanged ? "CHANGED  (left out) " : "DELETE   ";
            };
            if (it.action == Deleter.Action.DELETE && it.blocked == null && (!it.changed || o.includeChanged)) {
                bytes += Math.max(0, it.entry.size);
                n++;
            }
            out.println(what + it.entry.path + (it.entry.dir ? "/" : "") + "   " + PathUtil.humanSize(it.entry.size));
        }
        out.println("Delete " + n + " item(s), " + PathUtil.humanSize(bytes) + (o.permanent ? ", permanently" : ", to the recycle bin") + ".");
        if (!o.yes) {
            out.print("Go ahead? [y/N] ");
            out.flush();
            String answer;
            try {
                answer = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).readLine();
            } catch (IOException e) {
                answer = null;
            }
            if (answer == null || !answer.strip().toLowerCase(Locale.ROOT).startsWith("y")) {
                out.println("Nothing deleted.");
                return 0;
            }
        }
        Deleter.Result r = Deleter.execute(plan, o.includeChanged, o.permanent, index);
        out.println("Deleted " + r.deleted() + " (" + PathUtil.humanSize(r.bytes()) + "), detached " + r.unlinked()
                + ", dropped " + r.forgotten() + " missing, skipped " + r.skipped() + ".");
        for (String e : r.errors()) err.println(e);
        return r.errors().isEmpty() ? 0 : 1;
    }

    private static int refresh(Index index, PrintStream out) throws IOException {
        int gone = 0;
        for (Entry e : index.entries()) {
            Path p = Path.of(e.path);
            boolean missing = !Files.exists(p);
            index.setGone(e.key(), missing);
            if (missing) gone++;
            else if (e.dir || e.size < 0) {
                long[] sm = PathUtil.sizeAndMtime(p);
                index.updateSize(e.key(), sm[0], sm[1]);
            }
        }
        index.sync();
        out.println("Checked " + index.entries().size() + " items, " + gone + " gone.");
        return 0;
    }

    private static int discover(Index index, Opts o, PrintStream out, PrintStream err) throws IOException {
        if (o.folder == null || !Files.isDirectory(Path.of(o.folder))) {
            err.println("discover needs the folder that holds your projects.");
            return 2;
        }
        int n = Discover.run(Path.of(o.folder).toAbsolutePath().normalize(), index, name -> out.println("  " + name));
        index.sync();
        out.println("Found " + n + " items. New ones are unconfirmed: clean skips them until confirmed in the window.");
        return 0;
    }
}
