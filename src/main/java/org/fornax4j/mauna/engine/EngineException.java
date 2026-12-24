package org.fornax4j.mauna.engine;

import java.util.Objects;

/**
 * A call to an engine that failed in a way the caller can tell its client about ({@link #clientMessage()}): in words
 * Mauna wrote when the client can fix it, else in a fixed reason, its message going to the log. An engine's own message
 * is written for its operator and may name files on the server, so it never reaches a client.
 */
public final class EngineException extends RuntimeException {

    /** Why it failed: each one maps to its own answer on the wire. */
    public enum Reason {
        /** No model by that name, or none of the kind asked for. The client's to fix. */
        UNKNOWN_MODEL,
        /** The request itself: bad audio, a language or voice the model hasn't, text it won't speak. */
        BAD_REQUEST,
        /** No memory to load the model now. The same call may go through later. */
        NO_ROOM,
        /**
         * The engine loads models only when told to, and this one isn't loaded. The client's to settle (another model,
         * or one loaded first), so it is told in Mauna's words: the model, the memory it needs, how to load it.
         */
        NOT_LOADED,
        /** The model or the server behind it failed. Not the request's fault. */
        FAILED,
        /** The engines can't do this at all, such as stream on a Fornax4j release without streaming. */
        UNSUPPORTED,
        /**
         * The Fornax4j server Mauna runs in refused the call, decided: its access policy or its allowed-models file.
         * The same call is refused again.
         */
        REFUSED,
        /**
         * The Fornax4j server Mauna runs in couldn't decide on the call: its policy failed or was late, or the call
         * reached its gate bound to no request. The same call may pass once asked again.
         */
        UNDECIDED
    }

    private static final long serialVersionUID = 1L;

    private final Reason reason;
    private final String clientText;

    /** In Mauna's own words, which the client is told if it is the client's to fix. */
    public EngineException(Reason reason, String message, Throwable cause) {
        this(reason, message, message, cause);
    }

    /**
     * With the engine's own words as its message, for the log, and {@code clientText}, what the client is told if it
     * is the client's to fix: Mauna's words, and nothing of the engine's.
     */
    public EngineException(Reason reason, String message, String clientText, Throwable cause) {
        super(message, cause);
        this.reason = Objects.requireNonNull(reason, "reason");
        this.clientText = clientText;
    }

    public Reason reason() { return reason; }

    /**
     * Whether the failure is on the server's side: a model or server that failed, no room, or a server that couldn't
     * decide on the call. Its message is written for the operator and may name files on this machine, so it goes to
     * the log, not the client.
     */
    public boolean serverSide() {
        return switch (reason) {
            case NO_ROOM, FAILED, UNDECIDED -> true;
            case UNKNOWN_MODEL, BAD_REQUEST, UNSUPPORTED, NOT_LOADED, REFUSED -> false;
        };
    }

    /**
     * What the client is told: Mauna's words, for a failure that's the client's to fix or settle; else a fixed reason.
     * A model not loaded that Mauna has no words for is told only that.
     */
    public String clientMessage() {
        return switch (reason) {
            case NO_ROOM -> "no room for the model now; try again later";
            case NOT_LOADED -> clientText != null ? clientText : "the model isn't loaded; load it first";
            case FAILED -> "the model failed; the server's log says why";
            // Fixed words, not the gate's: a refusal's reason may name a file on the server.
            case REFUSED -> "the server refused this request";
            case UNDECIDED -> "the server couldn't decide on this request just now; try again";
            case UNKNOWN_MODEL, BAD_REQUEST, UNSUPPORTED -> clientText;
        };
    }
}
