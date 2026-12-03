package yame.runtime;

import java.util.Objects;

/**
 * Immutable runtime error representing a recoverable Java exception caught at an
 * {@code @java_adapter} / {@code extern fn} boundary.
 */
public final class AdapterError {
    private final String errorType;
    private final String message;

    public AdapterError(String errorType, String message) {
        this.errorType = errorType != null ? errorType : "java.lang.Exception";
        this.message = message != null ? message : "";
    }

    public String errorType() {
        return errorType;
    }

    public String message() {
        return message;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof AdapterError other)) {
            return false;
        }
        return Objects.equals(errorType, other.errorType)
                && Objects.equals(message, other.message);
    }

    @Override
    public int hashCode() {
        return Objects.hash(errorType, message);
    }

    @Override
    public String toString() {
        return "AdapterError[errorType=" + errorType + ", message=" + message + "]";
    }
}
