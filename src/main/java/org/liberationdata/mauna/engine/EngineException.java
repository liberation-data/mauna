package org.liberationdata.mauna.engine;

import java.util.Objects;

/** A call to an engine that failed in a way the caller can tell its client about. */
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
}
