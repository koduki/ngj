package yame.runtime;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Deterministic, null-rejecting, locale-independent (Locale.ROOT) String stdlib runtime for YAME.
 */
public final class StringRuntime {
    private StringRuntime() {}

    public static int length(String s) {
        return Objects.requireNonNull(s, "s").length();
    }

    public static boolean isEmpty(String s) {
        return Objects.requireNonNull(s, "s").isEmpty();
    }

    public static boolean contains(String s, String sub) {
        Objects.requireNonNull(s, "s");
        Objects.requireNonNull(sub, "sub");
        return s.contains(sub);
    }

    public static boolean startsWith(String s, String prefix) {
        Objects.requireNonNull(s, "s");
        Objects.requireNonNull(prefix, "prefix");
        return s.startsWith(prefix);
    }

    public static boolean endsWith(String s, String suffix) {
        Objects.requireNonNull(s, "s");
        Objects.requireNonNull(suffix, "suffix");
        return s.endsWith(suffix);
    }

    public static String trim(String s) {
        return Objects.requireNonNull(s, "s").trim();
    }

    public static String toUpperCase(String s) {
        return Objects.requireNonNull(s, "s").toUpperCase(Locale.ROOT);
    }

    public static String toLowerCase(String s) {
        return Objects.requireNonNull(s, "s").toLowerCase(Locale.ROOT);
    }

    public static String replace(String s, String target, String replacement) {
        Objects.requireNonNull(s, "s");
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(replacement, "replacement");
        return s.replace(target, replacement);
    }

    public static List<Object> split(String s, String delimiter) {
        Objects.requireNonNull(s, "s");
        Objects.requireNonNull(delimiter, "delimiter");
        String[] parts = s.split(Pattern.quote(delimiter), -1);
        return Collections.unmodifiableList(Arrays.asList((Object[]) parts));
    }

    public static Optional<String> substring(String s, int start, int end) {
        Objects.requireNonNull(s, "s");
        if (start < 0 || end < start || end > s.length()) {
            return Optional.empty();
        }
        return Optional.of(s.substring(start, end));
    }

    public static Optional<Integer> indexOf(String s, String sub) {
        Objects.requireNonNull(s, "s");
        Objects.requireNonNull(sub, "sub");
        int idx = s.indexOf(sub);
        return idx < 0 ? Optional.empty() : Optional.of(idx);
    }

    public static String join(String sep, List<?> items) {
        Objects.requireNonNull(sep, "sep");
        Objects.requireNonNull(items, "items");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(sep);
            }
            Object item = Objects.requireNonNull(items.get(i), "item");
            sb.append(item);
        }
        return sb.toString();
    }

    public static Optional<Integer> parseInt(String s) {
        Objects.requireNonNull(s, "s");
        try {
            return Optional.of(Integer.parseInt(s));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    public static Optional<Long> parseLong(String s) {
        Objects.requireNonNull(s, "s");
        try {
            return Optional.of(Long.parseLong(s));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    public static Optional<Double> parseDouble(String s) {
        Objects.requireNonNull(s, "s");
        try {
            return Optional.of(Double.parseDouble(s));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }
}
