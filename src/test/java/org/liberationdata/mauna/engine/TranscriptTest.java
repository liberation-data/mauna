package org.liberationdata.mauna.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class TranscriptTest {

    @Test
    void refusesNoTextOrNoWords() {
        assertThrows(NullPointerException.class, () -> new Transcript(null, "en", List.of()));
        assertThrows(NullPointerException.class, () -> new Transcript("hi", "en", null));
        assertThrows(NullPointerException.class, () -> new Transcript.Word(null, 0, 1, null));
    }

    @Test
    void keepsItsOwnCopyOfTheWords() {
        List<Transcript.Word> words = new ArrayList<>(List.of(new Transcript.Word("hi", 0, 0.3, 0.9)));
        Transcript t = new Transcript("hi", null, words);
        words.clear();
        assertEquals(1, t.words().size());
        assertThrows(UnsupportedOperationException.class, () -> t.words().clear());
    }

    @Test
    void anEngineExceptionNeedsAReason() {
        assertThrows(NullPointerException.class, () -> new EngineException(null, "x", null));
        assertEquals(EngineException.Reason.NO_ROOM,
                new EngineException(EngineException.Reason.NO_ROOM, "x", null).reason());
    }
}
