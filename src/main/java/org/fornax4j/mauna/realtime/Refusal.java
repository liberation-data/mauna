package org.fornax4j.mauna.realtime;

/**
 * A client event, or part of one, that Mauna won't act on: told to the client in an OpenAI {@code error} event, the
 * socket kept open, as OpenAI keeps it.
 *
 * @param type    OpenAI's error type, such as {@code invalid_request_error}
 * @param code    OpenAI's error code, or Mauna's in its style, such as {@code unsupported_session_type}
 * @param message what to fix, in Mauna's words
 * @param param   the field at fault, such as {@code session.audio.input.format.type}, or null
 */
record Refusal(String type, String code, String message, String param) {

    /** A request the client can fix. */
    static Refusal invalid(String code, String message, String param) {
        return new Refusal("invalid_request_error", code, message, param);
    }

    /** Thrown where a refusal is found, deep in a session update, and caught where the event is answered. */
    static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;

        private final transient Refusal refusal;

        Refused(Refusal refusal) {
            super(refusal.message(), null, false, false);
            this.refusal = refusal;
        }

        Refusal refusal() { return refusal; }
    }

    /** As an exception, to throw. */
    Refused thrown() { return new Refused(this); }
}
