package org.liberationdata.mauna.engine;

import java.util.Objects;

/**
 * A call to an engine that failed in a way the caller can tell its client about: in its own words when the client can
 * fix it, else in a fixed reason ({@link #clientMessage()}), its message going to the log.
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
        /** The engine loads models only when told to, and this one isn't loaded. */
        NOT_LOADED,
        /** The model or the server behind it failed. Not the request's fault. */
        FAILED,
        /** The engines can't do this at all, such as stream on a Fornax4j release without streaming. */
        UNSUPPORTED
    }

    private static final long serialVersionUID = 1L;

    private final Reason reason;

    public EngineException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    public Reason reason() { return reason; }

    /**
     * Whether the failure is on the server's side: a model or server that failed, no room, a model not loaded. Its
     * message is written for the operator and may name files on this machine, so it goes to the log, not the client.
     */
    public boolean serverSide() {
        return switch (reason) {
            case NO_ROOM, NOT_LOADED, FAILED -> true;
            case UNKNOWN_MODEL, BAD_REQUEST, UNSUPPORTED -> false;
        };
    }

    /** What the client is told: the message, for a failure that's the client's to fix; else a fixed reason. */
    public String clientMessage() {
        return switch (reason) {
            case NO_ROOM -> "no room for the model now; try again later";
            case NOT_LOADED -> "the model isn't loaded; the server's log says why";
            case FAILED -> "the model failed; the server's log says why";
            case UNKNOWN_MODEL, BAD_REQUEST, UNSUPPORTED -> getMessage();
        };
    }
}
