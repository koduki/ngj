package yame.typechecker;

import java.util.*;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Generic immutable recursive value-tree abstraction for single-pass left-to-right
 * evaluation snapshots across scalar leaves, tuples, and record/data fields.
 *
 * Shared across static analysis passes (protocols, refinements, capabilities, IFC)
 * so composite values preserve exact per-element/per-field analysis state without
 * ad-hoc per-pass tree boilerplate.
 */
public sealed interface ValueTree<T> permits ValueTree.Leaf, ValueTree.Tuple, ValueTree.Fields {

    record Leaf<T>(T value) implements ValueTree<T> {}

    record Tuple<T>(List<ValueTree<T>> elements) implements ValueTree<T> {
        public Tuple {
            elements = Collections.unmodifiableList(new ArrayList<>(elements));
        }
    }

    record Fields<T>(Map<String, ValueTree<T>> fields) implements ValueTree<T> {
        public Fields {
            fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
        }
    }

    static <T> ValueTree<T> ofLeaf(T value) {
        return value != null ? new Leaf<>(value) : null;
    }

    static <T> ValueTree<T> ofTuple(List<ValueTree<T>> elements) {
        if (elements == null) return null;
        boolean hasAny = false;
        for (ValueTree<T> e : elements) {
            if (e != null && e.containsAnyLeaf()) {
                hasAny = true;
                break;
            }
        }
        return hasAny ? new Tuple<>(elements) : null;
    }

    static <T> ValueTree<T> ofFields(Map<String, ValueTree<T>> fields) {
        if (fields == null || fields.isEmpty()) return null;
        boolean hasAny = false;
        for (ValueTree<T> v : fields.values()) {
            if (v != null && v.containsAnyLeaf()) {
                hasAny = true;
                break;
            }
        }
        return hasAny ? new Fields<>(fields) : null;
    }

    default boolean isLeaf() {
        return this instanceof Leaf<T>;
    }

    default boolean isTuple() {
        return this instanceof Tuple<T>;
    }

    default boolean isFields() {
        return this instanceof Fields<T>;
    }

    default T asLeaf() {
        return this instanceof Leaf<T>(T v) ? v : null;
    }

    default List<ValueTree<T>> asTupleElements() {
        return this instanceof Tuple<T>(List<ValueTree<T>> elems) ? elems : null;
    }

    default Map<String, ValueTree<T>> asFieldMap() {
        return this instanceof Fields<T>(Map<String, ValueTree<T>> map) ? map : null;
    }

    default ValueTree<T> field(String name) {
        return this instanceof Fields<T>(Map<String, ValueTree<T>> map) ? map.get(name) : null;
    }

    default boolean containsAnyLeaf() {
        return switch (this) {
            case Leaf<T>(T v) -> v != null;
            case Tuple<T>(List<ValueTree<T>> elems) -> {
                for (ValueTree<T> e : elems) {
                    if (e != null && e.containsAnyLeaf()) yield true;
                }
                yield false;
            }
            case Fields<T>(Map<String, ValueTree<T>> map) -> {
                for (ValueTree<T> v : map.values()) {
                    if (v != null && v.containsAnyLeaf()) yield true;
                }
                yield false;
            }
        };
    }

    default void forEachLeaf(Consumer<T> visitor) {
        switch (this) {
            case Leaf<T>(T v) -> {
                if (v != null) visitor.accept(v);
            }
            case Tuple<T>(List<ValueTree<T>> elems) -> {
                for (ValueTree<T> e : elems) {
                    if (e != null) e.forEachLeaf(visitor);
                }
            }
            case Fields<T>(Map<String, ValueTree<T>> map) -> {
                for (ValueTree<T> v : map.values()) {
                    if (v != null) v.forEachLeaf(visitor);
                }
            }
        }
    }

    default boolean anyLeaf(Predicate<T> predicate) {
        return switch (this) {
            case Leaf<T>(T v) -> v != null && predicate.test(v);
            case Tuple<T>(List<ValueTree<T>> elems) -> {
                for (ValueTree<T> e : elems) {
                    if (e != null && e.anyLeaf(predicate)) yield true;
                }
                yield false;
            }
            case Fields<T>(Map<String, ValueTree<T>> map) -> {
                for (ValueTree<T> v : map.values()) {
                    if (v != null && v.anyLeaf(predicate)) yield true;
                }
                yield false;
            }
        };
    }

    default List<T> collectLeaves() {
        List<T> out = new ArrayList<>();
        forEachLeaf(out::add);
        return out;
    }

    default <R> ValueTree<R> mapLeaves(Function<T, R> mapper) {
        return switch (this) {
            case Leaf<T>(T v) -> ofLeaf(v != null ? mapper.apply(v) : null);
            case Tuple<T>(List<ValueTree<T>> elems) -> {
                List<ValueTree<R>> mapped = new ArrayList<>(elems.size());
                for (ValueTree<T> e : elems) {
                    mapped.add(e != null ? e.mapLeaves(mapper) : null);
                }
                yield ofTuple(mapped);
            }
            case Fields<T>(Map<String, ValueTree<T>> map) -> {
                Map<String, ValueTree<R>> mapped = new LinkedHashMap<>();
                for (var entry : map.entrySet()) {
                    ValueTree<T> v = entry.getValue();
                    if (v != null) {
                        ValueTree<R> mv = v.mapLeaves(mapper);
                        if (mv != null) mapped.put(entry.getKey(), mv);
                    }
                }
                yield ofFields(mapped);
            }
        };
    }
}
