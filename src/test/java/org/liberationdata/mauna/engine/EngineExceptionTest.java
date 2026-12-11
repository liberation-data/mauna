package org.liberationdata.mauna.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class EngineExceptionTest {

    private static final String OWN_WORDS = "can't load /srv/models/whisper.bin";

    @ParameterizedTest
    @EnumSource(value = EngineException.Reason.class, names = {"NO_ROOM", "NOT_LOADED", "FAILED"})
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

    @ParameterizedTest
    @EnumSource(value = EngineException.Reason.class, names = {"NO_ROOM", "NOT_LOADED", "FAILED"})
    void aFailureOnTheServersSideIsToldInAFixedReasonWhateverMaunasWords(EngineException.Reason reason) {
        assertEquals(new EngineException(reason, OWN_WORDS, null).clientMessage(),
                new EngineException(reason, OWN_WORDS, "no model nobody here", null).clientMessage());
    }
}
