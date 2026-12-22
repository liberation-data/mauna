package org.fornax4j.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StreamParamsTest {

    private static Map<String, List<String>> raw(String... more) {
        Map<String, List<String>> q = new HashMap<>(Map.of("encoding", List.of("linear16"), "sample_rate", List.of("16000")));
        for (int i = 0; i < more.length; i += 2) q.put(more[i], List.of(more[i + 1]));
        return q;
    }

    @Test
    void defaultsAreDeepgrams() {
        StreamParams p = StreamParams.of(raw());
        assertFalse(p.interim());
        assertEquals(10, p.endpointingMs());
        assertNull(p.utteranceEndMs());
        assertFalse(p.vadEvents());
        assertFalse(p.keepStrayWords(), "stray words are sent empty unless the client asks");
        assertFalse(p.lagEvents(), "Mauna's own lag events only for a client that asks");
        assertTrue(StreamParams.of(raw("lag_events", "true")).lagEvents());
    }

    @Test
    void readsTheLiveParameters() {
        StreamParams p = StreamParams.of(raw("interim_results", "true", "endpointing", "500", "utterance_end_ms", "1000",
                "vad_events", "true"));
        assertTrue(p.interim());
        assertEquals(500, p.endpointingMs());
        assertEquals(1000, p.utteranceEndMs());
        assertTrue(p.vadEvents());
        assertNull(StreamParams.of(raw("endpointing", "false")).endpointingMs());
        assertEquals(10, StreamParams.of(raw("endpointing", "true")).endpointingMs());
    }

    @Test
    void refusesWhatItCantTakeLive() {
        assertThrows(IllegalArgumentException.class, () -> StreamParams.of(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> StreamParams.of(raw("encoding", "opus")));
        assertThrows(IllegalArgumentException.class, () -> StreamParams.of(raw("sample_rate", "100")));
        assertThrows(IllegalArgumentException.class, () -> StreamParams.of(raw("channels", "0")));
        assertThrows(IllegalArgumentException.class, () -> StreamParams.of(raw("endpointing", "-1")));
        assertThrows(IllegalArgumentException.class, () -> StreamParams.of(raw("utterance_end_ms", "soon")));
    }

    @Test
    void millisecondsWrittenAsAFloatAreReadAndAFractionIsNot() {
        assertEquals(500, StreamParams.of(raw("endpointing", "500.0")).endpointingMs());
        assertThrows(IllegalArgumentException.class, () -> StreamParams.of(raw("utterance_end_ms", "1000.5")));
        assertThrows(IllegalArgumentException.class, () -> StreamParams.of(raw("endpointing", "-1.0")));
    }

    @Test
    void strayWordsAreKeptOrSentEmptyAndNothingElse() {
        assertTrue(StreamParams.of(raw("stray_words", "keep")).keepStrayWords());
        assertTrue(StreamParams.of(raw("stray_words", "KEEP")).keepStrayWords());
        assertFalse(StreamParams.of(raw("stray_words", "empty")).keepStrayWords());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> StreamParams.of(raw("stray_words", "drop")));
        assertEquals("stray_words must be keep or empty, not \"drop\"", e.getMessage());
    }
}
