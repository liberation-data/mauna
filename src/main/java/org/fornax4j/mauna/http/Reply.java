package org.fornax4j.mauna.http;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.fornax4j.mauna.engine.EngineException;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * An answer to an HTTP request: a status, a JSON body and any headers of its own. Errors take Deepgram's shape
 * ({@code err_code}, {@code err_msg}, {@code request_id}), so clients written for its API read them as they would its
 * own. A 503 says when to try again ({@code Retry-After}), as the Fornax4j server's own 503s do.
 */
public record Reply(int status, String json, Map<String, String> headers) {

    /** The JSON mapper every reply is written with. Thread-safe. */
    public static final JsonMapper JSON = JsonMapper.builder().build();
    private static final System.Logger LOG = System.getLogger(Reply.class.getName());

    /** How many seconds a 503 asks a client to wait before it tries again: the Fornax4j server's own figure. */
    public static final String RETRY_AFTER_SECONDS = "1";

    public Reply {
        Objects.requireNonNull(json, "json");
        headers = Map.copyOf(headers);
    }

    /** A reply with no headers of its own. */
    public Reply(int status, String json) { this(status, json, Map.of()); }

    /** A 200 with this body. */
    public static Reply ok(ObjectNode body) { return new Reply(200, JSON.writeValueAsString(body)); }

    /** An error, in Deepgram's shape, with a request id of its own. */
    public static Reply error(int status, String code, String message) {
        ObjectNode body = JSON.createObjectNode();
        body.put("err_code", code);
        body.put("err_msg", message);
        body.put("request_id", UUID.randomUUID().toString());
        // A 503 is the server busy or undecided just now, never the request at fault: the same request may work soon.
        Map<String, String> headers = status == 503 ? Map.of("Retry-After", RETRY_AFTER_SECONDS) : Map.of();
        return new Reply(status, JSON.writeValueAsString(body), headers);
    }

    /** A 400: the request is the client's to fix. */
    public static Reply badRequest(String message) { return error(400, "Bad Request", message); }

    /** A 400 for a request refused as it was read: under Deepgram's code for a parameter not of its type, if it is one. */
    public static Reply badRequest(IllegalArgumentException e) {
        return error(400, e instanceof InvalidQueryParameterException ? "INVALID_QUERY_PARAMETER" : "Bad Request",
                e.getMessage());
    }

    /**
     * What an engine's failure means to the client: its own fault, a model to load first, the server busy, or the
     * server broken. A failure on the server's side is logged, and the client gets only
     * {@link EngineException#clientMessage()}.
     */
    public static Reply failure(EngineException e) {
        if (e.serverSide()) LOG.log(System.Logger.Level.ERROR, "the engine failed", e);
        return switch (e.reason()) {
            case UNKNOWN_MODEL, BAD_REQUEST -> badRequest(e.clientMessage());
            case NO_ROOM -> error(503, "Service Unavailable", e.clientMessage());
            // as a Fornax4j server answers it: the server's state, which the client settles by loading the model
            case NOT_LOADED -> error(409, "MODEL_NOT_LOADED", e.clientMessage());
            case FAILED -> error(500, "Internal Server Error", e.clientMessage());
            case UNSUPPORTED -> error(501, "Not Implemented", e.clientMessage());
            // as the Fornax4j server Mauna runs in answers the same call: its 403, or its 503 where it couldn't decide
            case REFUSED -> error(403, "FORBIDDEN", e.clientMessage());
            case UNDECIDED -> error(503, "Service Unavailable", e.clientMessage());
        };
    }
}
