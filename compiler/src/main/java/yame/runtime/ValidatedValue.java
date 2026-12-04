package yame.runtime;

import java.util.Objects;

/**
 * Wrapper marking values that have passed boundary/refinement validation.
 */
public record ValidatedValue<T>(T value) {
    public ValidatedValue {
        Objects.requireNonNull(value, "value must not be null");
    }

    public static <T> ValidatedValue<T> of(T value) {
        return new ValidatedValue<>(value);
    }

    public T get() {
        return value;
    }
}
