package cachecontrol;

import java.util.regex.Pattern;

/**
 * Globs on normalized (forward-slash) paths: {@code **} matches across folders, {@code *} and {@code ?} within one.
 * Case-insensitive on Windows.
 */
final class Glob {
    private Glob() {}

    static Pattern compile(String glob) {
        StringBuilder re = new StringBuilder();
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                    i++;
                    if (i + 1 < glob.length() && glob.charAt(i + 1) == '/') {
                        i++;
                        re.append("(?:.*/)?"); // "**/" = zero or more folders
                    } else re.append(".*");
                } else re.append("[^/]*");
            } else if (c == '?') re.append("[^/]");
            else if ("\\.[]{}()+-^$|".indexOf(c) >= 0) re.append('\\').append(c);
            else re.append(c);
        }
        return Pattern.compile(re.toString(), PathUtil.WINDOWS ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0);
    }

    static boolean hasWildcard(String s) {
        return s.indexOf('*') >= 0 || s.indexOf('?') >= 0;
    }

    /** The fixed folder part before the first wildcard, e.g. "D:/x/cache" for "D:/x/cache/**&#47;*.png". */
    static String base(String glob) {
        int w = glob.length();
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*' || c == '?') {
                w = i;
                break;
            }
        }
        if (w == glob.length()) return glob;
        int slash = glob.lastIndexOf('/', w);
        return slash <= 0 ? glob.substring(0, Math.max(slash, 0)) : glob.substring(0, slash);
    }
}
