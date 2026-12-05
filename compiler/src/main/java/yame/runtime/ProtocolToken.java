package yame.runtime;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Immutable runtime carrier representing a finite-state protocol token and its current state.
 */
public record ProtocolToken(String protocolName, String state, long instanceId) {
    private static final AtomicLong NEXT_INSTANCE_ID = new AtomicLong(1L);

    public ProtocolToken {
        if (protocolName == null || protocolName.isBlank()) {
            throw new IllegalArgumentException("Protocol name must not be blank");
        }
        if (state == null || state.isBlank()) {
            throw new IllegalArgumentException("Protocol state must not be blank");
        }
        if (instanceId < 0L) {
            throw new IllegalArgumentException("Protocol instanceId must not be negative: " + instanceId);
        }
    }

    public static ProtocolToken start(String protocolName, String initialState) {
        return new ProtocolToken(protocolName, initialState, NEXT_INSTANCE_ID.getAndIncrement());
    }

    public static ProtocolToken of(String protocolName, String state, long instanceId) {
        return new ProtocolToken(protocolName, state, instanceId);
    }

    public ProtocolToken transition(String expectedProtocol, String expectedFromState, String toState) {
        if (expectedProtocol == null || expectedProtocol.isBlank()) {
            throw new IllegalArgumentException("Expected protocol name must not be blank");
        }
        if (expectedFromState == null || expectedFromState.isBlank()) {
            throw new IllegalArgumentException("Expected source state must not be blank");
        }
        if (toState == null || toState.isBlank()) {
            throw new IllegalArgumentException("Target protocol state must not be blank");
        }
        if (!protocolName.equals(expectedProtocol)) {
            throw new IllegalStateException(
                "Protocol mismatch: expected '" + expectedProtocol + "', got '" + protocolName + "'"
            );
        }
        if (!state.equals(expectedFromState)) {
            throw new IllegalStateException(
                "Invalid protocol transition for '" + protocolName + "': expected state '"
                    + expectedFromState + "', got '" + state + "'"
            );
        }
        return new ProtocolToken(protocolName, toState, instanceId);
    }
}
