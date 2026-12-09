package cachecontrol;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rules for one program, read from {@code cachecontrol.rules} in the program root:
 *
 * <pre>
 * # comment
 * include  downloads/**             USER_DATA
 * include  %LOCALAPPDATA%/ytv/**    CACHE
 * exclude  presets/**
 * limit    CACHE  2GB               # at exit, delete the oldest CACHE items until they fit
 * expire   TEMP   7d                # at exit, delete TEMP items not written for 7 days (m, h, d, w)
 * </pre>
 *
 * {@code limit} and {@code expire} take a type or {@code ALL}. Relative globs are resolved against the program root; {@code %VAR%} and a leading {@code ~} are expanded.
 */
final class Rules {
    static final String FILE_NAME = "cachecontrol.rules";

    record Rule(boolean include, String glob, Pattern pattern, FileKind type) {}

    /** A {@code limit} (maxBytes &gt;= 0) or {@code expire} (maxAge &gt;= 0) line; kind null means all types. */
    record Cleanup(FileKind kind, long maxBytes, long maxAge) {
        boolean matches(FileKind k) {
            return kind == null || kind == k;
        }
    }

    static final Rules NONE = new Rules(List.of(), List.of());

    final List<Rule> rules;
    final List<Cleanup> cleanups;

    private Rules(List<Rule> rules, List<Cleanup> cleanups) {
        this.rules = rules;
        this.cleanups = cleanups;
    }

    boolean hasCleanup() {
        return !cleanups.isEmpty();
    }

    static Rules load(Path root) {
        if (root == null) return NONE;
        Path f = root.resolve(FILE_NAME);
        if (!Files.isRegularFile(f)) return NONE;
        try {
            return parse(Files.readString(f, StandardCharsets.UTF_8), root);
        } catch (IOException e) {
            return NONE;
        }
    }

    static Rules parse(String text, Path root) {
        List<Rule> list = new ArrayList<>();
        List<Cleanup> cleanups = new ArrayList<>();
        for (String line : text.split("\\R")) {
            int hash = line.indexOf(" #");
            if (hash >= 0) line = line.substring(0, hash);
            line = line.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] t = line.split("\\s+");
            if (t.length < 2) continue;
            if (t[0].equalsIgnoreCase("limit") || t[0].equalsIgnoreCase("expire")) {
                if (t.length != 3) continue;
                FileKind kind = FileKind.parse(t[1], null);
                if (kind == null && !t[1].equalsIgnoreCase("all") && !t[1].equals("*")) continue;
                try {
                    cleanups.add(t[0].equalsIgnoreCase("limit") ? new Cleanup(kind, PathUtil.parseSize(t[2]), -1)
                            : new Cleanup(kind, -1, PathUtil.parseAge(t[2])));
                } catch (IllegalArgumentException e) {
                    // a bad line is skipped: rules must never break the program
                }
                continue;
            }
            boolean include = t[0].equalsIgnoreCase("include");
            if (!include && !t[0].equalsIgnoreCase("exclude")) continue;
            FileKind type = null;
            int end = t.length;
            if (include && t.length > 2) {
                type = FileKind.parse(t[t.length - 1], null);
                if (type != null) end--;
            }
            String glob = expand(String.join(" ", java.util.Arrays.copyOfRange(t, 1, end)), root);
            list.add(new Rule(include, glob, Glob.compile(glob), type));
        }
        return new Rules(List.copyOf(list), List.copyOf(cleanups));
    }

    private static final Pattern VAR = Pattern.compile("%([A-Za-z0-9_]+)%");

    static String expand(String glob, Path root) {
        glob = glob.replace('\\', '/');
        Matcher m = VAR.matcher(glob);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String v = System.getenv(m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? m.group() : v.replace('\\', '/')));
        }
        m.appendTail(sb);
        glob = sb.toString();
        if (glob.equals("~") || glob.startsWith("~/"))
            glob = System.getProperty("user.home").replace('\\', '/') + glob.substring(1);
        boolean absolute = glob.startsWith("/") || (glob.length() > 1 && glob.charAt(1) == ':');
        if (!absolute && root != null) glob = PathUtil.norm(root) + "/" + glob;
        return glob;
    }

    boolean excluded(String normPath) {
        for (Rule r : rules) if (!r.include && r.pattern.matcher(normPath).matches()) return true;
        return false;
    }

    /** FileKind from the first matching include rule that names one, or null. */
    FileKind typeFor(String normPath) {
        for (Rule r : rules)
            if (r.include && r.type != null && r.pattern.matcher(normPath).matches()) return r.type;
        return null;
    }

    List<Rule> includes() {
        return rules.stream().filter(Rule::include).toList();
    }
}
