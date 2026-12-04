package yame.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Immutable, deterministic-order (LinkedHashMap), null-rejecting Map runtime for YAME.
 */
public final class MapRuntime {
    private MapRuntime() {}

    public static <K, V> Map<K, V> empty() {
        return Collections.emptyMap();
    }

    public static <K, V> Map<K, V> of() {
        return Collections.emptyMap();
    }

    public static <K, V> Map<K, V> of(K k1, V v1) {
        Map<K, V> m = new LinkedHashMap<>(2);
        putChecked(m, k1, v1);
        return Collections.unmodifiableMap(m);
    }

    public static <K, V> Map<K, V> of(K k1, V v1, K k2, V v2) {
        Map<K, V> m = new LinkedHashMap<>(4);
        putChecked(m, k1, v1);
        putChecked(m, k2, v2);
        return Collections.unmodifiableMap(m);
    }

    public static <K, V> Map<K, V> of(K k1, V v1, K k2, V v2, K k3, V v3) {
        Map<K, V> m = new LinkedHashMap<>(6);
        putChecked(m, k1, v1);
        putChecked(m, k2, v2);
        putChecked(m, k3, v3);
        return Collections.unmodifiableMap(m);
    }

    public static <K, V> Map<K, V> of(K k1, V v1, K k2, V v2, K k3, V v3, K k4, V v4) {
        Map<K, V> m = new LinkedHashMap<>(8);
        putChecked(m, k1, v1);
        putChecked(m, k2, v2);
        putChecked(m, k3, v3);
        putChecked(m, k4, v4);
        return Collections.unmodifiableMap(m);
    }

    public static <K, V> Map<K, V> of(K k1, V v1, K k2, V v2, K k3, V v3, K k4, V v4, K k5, V v5) {
        Map<K, V> m = new LinkedHashMap<>(10);
        putChecked(m, k1, v1);
        putChecked(m, k2, v2);
        putChecked(m, k3, v3);
        putChecked(m, k4, v4);
        putChecked(m, k5, v5);
        return Collections.unmodifiableMap(m);
    }

    public static Map<Object, Object> fromEntries(Object... kvPairs) {
        Objects.requireNonNull(kvPairs, "kvPairs");
        if (kvPairs.length % 2 != 0) {
            throw new IllegalArgumentException("Map.of requires an even number of arguments (key/value pairs)");
        }
        Map<Object, Object> m = new LinkedHashMap<>(kvPairs.length);
        for (int i = 0; i < kvPairs.length; i += 2) {
            putChecked(m, kvPairs[i], kvPairs[i + 1]);
        }
        return Collections.unmodifiableMap(m);
    }

    public static <K, V> Optional<V> get(Map<K, V> m, K k) {
        Objects.requireNonNull(m, "map");
        Objects.requireNonNull(k, "key");
        return Optional.ofNullable(m.get(k));
    }

    public static <K, V> Map<K, V> put(Map<K, V> m, K k, V v) {
        Objects.requireNonNull(m, "map");
        Objects.requireNonNull(k, "key");
        Objects.requireNonNull(v, "value");
        Map<K, V> copy = new LinkedHashMap<>(m);
        copy.put(k, v);
        return Collections.unmodifiableMap(copy);
    }

    public static <K, V> Map<K, V> remove(Map<K, V> m, K k) {
        Objects.requireNonNull(m, "map");
        Objects.requireNonNull(k, "key");
        Map<K, V> copy = new LinkedHashMap<>(m);
        copy.remove(k);
        return Collections.unmodifiableMap(copy);
    }

    public static <K, V> boolean containsKey(Map<K, V> m, K k) {
        Objects.requireNonNull(m, "map");
        Objects.requireNonNull(k, "key");
        return m.containsKey(k);
    }

    public static <K, V> List<K> keys(Map<K, V> m) {
        Objects.requireNonNull(m, "map");
        return Collections.unmodifiableList(new ArrayList<>(m.keySet()));
    }

    public static <K, V> List<V> values(Map<K, V> m) {
        Objects.requireNonNull(m, "map");
        return Collections.unmodifiableList(new ArrayList<>(m.values()));
    }

    public static <K, V> int size(Map<K, V> m) {
        Objects.requireNonNull(m, "map");
        return m.size();
    }

    public static <K, V> boolean isEmpty(Map<K, V> m) {
        Objects.requireNonNull(m, "map");
        return m.isEmpty();
    }

    private static <K, V> void putChecked(Map<K, V> m, K k, V v) {
        Objects.requireNonNull(k, "key");
        Objects.requireNonNull(v, "value");
        m.put(k, v);
    }
}
