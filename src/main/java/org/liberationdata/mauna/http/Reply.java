package org.liberationdata.mauna.http;

import java.util.Objects;
import java.util.UUID;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * An answer to an HTTP request: a status and a JSON body. Errors take Deepgram's shape ({@code err_code},
 * {@code err_msg}, {@code request_id}), so clients written for its API read them as they would its own.
 */
public record Reply(int status, String json) {

    /** The JSON mapper every reply is written with. Thread-safe. */
    public static final JsonMapper JSON = JsonMapper.builder().build();

    public Reply {
        Objects.requireNonNull(json, "json");
    }

    /** A 200 with this body. */
    public static Reply ok(ObjectNode body) { return new Reply(200, JSON.writeValueAsString(body)); }

    /** An error, in Deepgram's shape, with a request id of its own. */
    public static Reply error(int status, String code, String message) {
        ObjectNode body = JSON.createObjectNode();
        body.put("err_code", code);
        body.put("err_msg", message);
        body.put("request_id", UUID.randomUUID().toString());
        return new Reply(status, JSON.writeValueAsString(body));
    }

    /** A 400: the request is the client's to fix. */
    public static Reply badRequest(String message) { return error(400, "Bad Request", message); }
}
