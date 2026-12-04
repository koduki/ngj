package yame.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * Immutable, null-rejecting List stdlib runtime for YAME.
 */
public final class ListRuntime {
    private ListRuntime() {}

    public static <T> List<T> append(List<T> list, T elem) {
        Objects.requireNonNull(list, "list");
        Objects.requireNonNull(elem, "elem");
        List<T> copy = new ArrayList<>(list.size() + 1);
        for (T item : list) {
            copy.add(Objects.requireNonNull(item, "item"));
        }
        copy.add(elem);
        return Collections.unmodifiableList(copy);
    }

    public static <T> List<T> concat(List<T> a, List<T> b) {
        Objects.requireNonNull(a, "a");
        Objects.requireNonNull(b, "b");
        List<T> copy = new ArrayList<>(a.size() + b.size());
        for (T item : a) {
            copy.add(Objects.requireNonNull(item, "item"));
        }
        for (T item : b) {
            copy.add(Objects.requireNonNull(item, "item"));
        }
        return Collections.unmodifiableList(copy);
    }

    public static <T> List<T> reverse(List<T> list) {
        Objects.requireNonNull(list, "list");
        List<T> copy = new ArrayList<>(list.size());
        for (int i = list.size() - 1; i >= 0; i--) {
            copy.add(Objects.requireNonNull(list.get(i), "item"));
        }
        return Collections.unmodifiableList(copy);
    }

    public static <T> List<T> filter(List<T> list, Function<Object, Object> predicate) {
        Objects.requireNonNull(list, "list");
        Objects.requireNonNull(predicate, "predicate");
        List<T> result = new ArrayList<>();
        for (T item : list) {
            Objects.requireNonNull(item, "item");
            Object keep = predicate.apply(item);
            if (!(keep instanceof Boolean b)) {
                throw new IllegalStateException("List.filter predicate must return Bool, got: " + keep);
            }
            if (b) {
                result.add(item);
            }
        }
        return Collections.unmodifiableList(result);
    }
}
