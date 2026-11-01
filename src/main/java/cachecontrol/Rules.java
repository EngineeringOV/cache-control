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
 * </pre>
 *
 * Relative globs are resolved against the program root; {@code %VAR%} and a leading {@code ~} are expanded.
 */
final class Rules {
    static final String FILE_NAME = "cachecontrol.rules";

    record Rule(boolean include, String glob, Pattern pattern, Type type) {}

    static final Rules NONE = new Rules(List.of());

    final List<Rule> rules;

    private Rules(List<Rule> rules) {
        this.rules = rules;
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
        for (String line : text.split("\\R")) {
            line = line.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] t = line.split("\\s+");
            if (t.length < 2) continue;
            boolean include = t[0].equalsIgnoreCase("include");
            if (!include && !t[0].equalsIgnoreCase("exclude")) continue;
            Type type = null;
            int end = t.length;
            if (include && t.length > 2) {
                type = Type.parse(t[t.length - 1], null);
                if (type != null) end--;
            }
            String glob = expand(String.join(" ", java.util.Arrays.copyOfRange(t, 1, end)), root);
            list.add(new Rule(include, glob, Glob.compile(glob), type));
        }
        return new Rules(List.copyOf(list));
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

    /** Type from the first matching include rule that names one, or null. */
    Type typeFor(String normPath) {
        for (Rule r : rules)
            if (r.include && r.type != null && r.pattern.matcher(normPath).matches()) return r.type;
        return null;
    }

    List<Rule> includes() {
        return rules.stream().filter(Rule::include).toList();
    }
}
