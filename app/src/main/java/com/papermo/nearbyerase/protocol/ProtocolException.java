package com.papermo.nearbyerase.protocol;

/**
 * A user-visible failure in the Nearby Recovery protocol.
 *
 * <p>Messages are written for the person holding the phone, not for a log
 * parser. Technical detail can be appended when it helps diagnose a mismatch.
 */
public final class ProtocolException extends Exception {
    public ProtocolException(String message) {
        super(message);
    }

    public ProtocolException(String message, Throwable cause) {
        super(message, cause);
    }
}
