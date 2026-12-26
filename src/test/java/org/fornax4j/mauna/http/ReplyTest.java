package org.fornax4j.mauna.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.fornax4j.mauna.engine.EngineException;

class ReplyTest {

    private static final String OWN_WORDS = "can't load /srv/models/whisper.bin";

    @ParameterizedTest
    @CsvSource({"NO_ROOM, 503", "FAILED, 500", "UNDECIDED, 503"})
    void aFailureOnTheServersSideIsLoggedAndTheClientGetsAFixedReason(EngineException.Reason reason, int status) {
        EngineException e = new EngineException(reason, OWN_WORDS, null);
        List<LogRecord> logged = new ArrayList<>();
        Reply r = logging(logged, () -> Reply.failure(e));
        assertEquals(status, r.status());
        assertEquals(e.clientMessage(), Reply.JSON.readTree(r.json()).get("err_msg").asString());
        assertFalse(r.json().contains("/srv"), r.json());
        assertEquals(1, logged.size());
        assertSame(e, logged.get(0).getThrown());
    }

    /** A model not loaded: a 409, as a Fornax4j server answers it, in Mauna's words, and no error logged (mauna#29). */
    @org.junit.jupiter.api.Test
    void aModelNotLoadedIsA409InMaunasWords() {
        EngineException e = new EngineException(EngineException.Reason.NOT_LOADED, OWN_WORDS, "model voxcpm2 isn't loaded", null);
        List<LogRecord> logged = new ArrayList<>();
        Reply r = logging(logged, () -> Reply.failure(e));
        assertEquals(409, r.status());
        var json = Reply.JSON.readTree(r.json());
        assertEquals("MODEL_NOT_LOADED", json.get("err_code").asString());
        assertEquals("model voxcpm2 isn't loaded", json.get("err_msg").asString());
        assertFalse(r.json().contains("/srv"), r.json());
        assertEquals(0, logged.size());
    }

    /**
     * A call the server Mauna runs in refused: its 403, in a fixed reason, and no error logged, as a decision is no
     * failure; never a 500 naming a missing model (mauna#66).
     */
    @org.junit.jupiter.api.Test
    void aRefusalByTheServerIsA403InAFixedReason() {
        EngineException e = new EngineException(EngineException.Reason.REFUSED, OWN_WORDS, null);
        List<LogRecord> logged = new ArrayList<>();
        Reply r = logging(logged, () -> Reply.failure(e));
        assertEquals(403, r.status());
        var json = Reply.JSON.readTree(r.json());
        assertEquals("FORBIDDEN", json.get("err_code").asString());
        assertEquals("the server refused this request", json.get("err_msg").asString());
        assertFalse(r.json().contains("/srv"), r.json());
        assertEquals(List.of(), logged);
    }

    @ParameterizedTest
    @CsvSource({"UNKNOWN_MODEL, 400", "BAD_REQUEST, 400", "UNSUPPORTED, 501"})
    void aFailureTheClientCanActOnIsToldInItsOwnWordsAndNotLogged(EngineException.Reason reason, int status) {
        List<LogRecord> logged = new ArrayList<>();
        Reply r = logging(logged, () -> Reply.failure(new EngineException(reason, "no model nobody", null)));
        assertEquals(status, r.status());
        assertEquals("no model nobody", Reply.JSON.readTree(r.json()).get("err_msg").asString());
        assertEquals(List.of(), logged);
    }

    @ParameterizedTest
    @CsvSource({"UNKNOWN_MODEL, 400", "BAD_REQUEST, 400", "UNSUPPORTED, 501"})
    void aRefusalInTheEnginesOwnWordsIsToldInMaunas(EngineException.Reason reason, int status) {
        Reply r = Reply.failure(new EngineException(reason, OWN_WORDS, "no model nobody here", null));
        assertEquals(status, r.status());
        assertEquals("no model nobody here", Reply.JSON.readTree(r.json()).get("err_msg").asString());
        assertFalse(r.json().contains("/srv"), r.json());
    }

    /**
     * A 503 says when to try again, as the Fornax4j server's own 503s do: the server short of room, or undecided, or any
     * other 503 (mauna#73). Every other status sends no {@code Retry-After}.
     */
    @ParameterizedTest
    @CsvSource({"NO_ROOM, 1", "UNDECIDED, 1", "FAILED, ", "NOT_LOADED, ", "REFUSED, ", "UNKNOWN_MODEL, "})
    void a503SaysWhenToTryAgainAndNothingElseDoes(EngineException.Reason reason, String retryAfter) {
        Reply r = logging(new ArrayList<>(), () -> Reply.failure(new EngineException(reason, OWN_WORDS, null)));
        assertEquals(retryAfter, r.headers().get("Retry-After"), reason.name());
        assertEquals("1", Reply.error(503, "Service Unavailable", "the decoder isn't there").headers().get("Retry-After"));
        assertEquals(Map.of(), Reply.error(429, "TOO_MANY_REQUESTS", "slow down").headers());
        assertEquals(Map.of(), new Reply(200, "{}").headers());
    }

    /** What {@code body} returns, the records Reply's log got while it ran added to {@code logged}. */
    private static Reply logging(List<LogRecord> logged, java.util.function.Supplier<Reply> body) {
        Logger logger = Logger.getLogger(Reply.class.getName());
        List<LogRecord> records = Collections.synchronizedList(logged);
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) { records.add(record); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(handler);
        try {
            return body.get();
        } finally {
            logger.removeHandler(handler);
        }
    }
}
