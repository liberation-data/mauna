package org.fornax4j.mauna.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class EngineExceptionTest {

    private static final String OWN_WORDS = "can't load /srv/models/whisper.bin";

    @ParameterizedTest
    @EnumSource(value = EngineException.Reason.class, names = {"NO_ROOM", "FAILED", "UNDECIDED"})
    void aFailureOnTheServersSideIsToldInAFixedReason(EngineException.Reason reason) {
        EngineException e = new EngineException(reason, OWN_WORDS, null);
        assertEquals(true, e.serverSide());
        assertEquals(false, e.clientMessage().contains("/srv"), e.clientMessage());
    }

    @ParameterizedTest
    @EnumSource(value = EngineException.Reason.class, names = {"UNKNOWN_MODEL", "BAD_REQUEST", "UNSUPPORTED"})
    void aFailureTheClientCanActOnIsToldInItsOwnWords(EngineException.Reason reason) {
        EngineException e = new EngineException(reason, "no model nobody", null);
        assertEquals(false, e.serverSide());
        assertEquals("no model nobody", e.clientMessage());
    }

    @ParameterizedTest
    @EnumSource(value = EngineException.Reason.class, names = {"UNKNOWN_MODEL", "BAD_REQUEST", "UNSUPPORTED"})
    void anEnginesOwnWordsAreForTheLogAndMaunasForTheClient(EngineException.Reason reason) {
        EngineException e = new EngineException(reason, OWN_WORDS, "no model nobody here", null);
        assertEquals(OWN_WORDS, e.getMessage());
        assertEquals("no model nobody here", e.clientMessage());
    }

    /** A model not loaded is the client's to settle: told in Mauna's words, or only that, with none (mauna#29). */
    @org.junit.jupiter.api.Test
    void aModelNotLoadedIsToldInMaunasWords() {
        EngineException e = new EngineException(EngineException.Reason.NOT_LOADED, OWN_WORDS, "model voxcpm2 isn't loaded", null);
        assertEquals(false, e.serverSide());
        assertEquals(OWN_WORDS, e.getMessage());
        assertEquals("model voxcpm2 isn't loaded", e.clientMessage());
        assertEquals("the model isn't loaded; load it first",
                new EngineException(EngineException.Reason.NOT_LOADED, OWN_WORDS, null, null).clientMessage());
    }

    @ParameterizedTest
    @EnumSource(value = EngineException.Reason.class, names = {"NO_ROOM", "FAILED", "REFUSED", "UNDECIDED"})
    void aFailureOnTheServersSideIsToldInAFixedReasonWhateverMaunasWords(EngineException.Reason reason) {
        assertEquals(new EngineException(reason, OWN_WORDS, null).clientMessage(),
                new EngineException(reason, OWN_WORDS, "no model nobody here", null).clientMessage());
    }

    /**
     * A refusal by the server Mauna runs in, decided, is no failure of the server's: not logged as one, and told in a
     * fixed reason, as the gate's words may name a file (mauna#66).
     */
    @org.junit.jupiter.api.Test
    void aRefusalByTheServerIsToldInAFixedReason() {
        EngineException e = new EngineException(EngineException.Reason.REFUSED, OWN_WORDS, null);
        assertEquals(false, e.serverSide());
        assertEquals("the server refused this request", e.clientMessage());
    }
}
