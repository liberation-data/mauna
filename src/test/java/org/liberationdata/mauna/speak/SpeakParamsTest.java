package org.liberationdata.mauna.speak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.http.InvalidQueryParameterException;

class SpeakParamsTest {

    @Test
    void defaultsAreDeepgrams() {
        SpeakParams p = SpeakParams.of(Map.of());
        assertEquals(24000, p.sampleRate());
        assertEquals(0f, p.speed());
    }

    @Test
    void readsWhatAVoiceClientSends() {
        SpeakParams p = SpeakParams.of(Map.of("model", List.of("aura-2-thalia-en"), "encoding", List.of("linear16"),
                "sample_rate", List.of("24000"), "container", List.of("none"), "speed", List.of("1.1")));
        assertEquals("aura-2-thalia-en", p.model());
        assertEquals(1.1f, p.speed(), 1e-6);
    }

    @Test
    void refusesWhatItDoesntSend() {
        assertThrows(IllegalArgumentException.class, () -> SpeakParams.of(Map.of("encoding", List.of("mulaw"))));
        assertThrows(IllegalArgumentException.class, () -> SpeakParams.of(Map.of("container", List.of("wav"))));
        assertThrows(IllegalArgumentException.class, () -> SpeakParams.of(Map.of("sample_rate", List.of("96000"))));
        assertThrows(IllegalArgumentException.class, () -> SpeakParams.of(Map.of("sample_rate", List.of("fast"))));
        assertThrows(IllegalArgumentException.class, () -> SpeakParams.of(Map.of("speed", List.of("9"))));
        assertThrows(IllegalArgumentException.class, () -> SpeakParams.of(Map.of("speed", List.of("NaN"))));
    }

    @Test
    void aSpeedIsDeepgramsRangeEndsIncludedAndAnythingElseIsRefused() {
        assertEquals(0.7f, SpeakParams.of(Map.of("speed", List.of("0.7"))).speed(), 1e-6);
        assertEquals(1.5f, SpeakParams.of(Map.of("speed", List.of("1.5"))).speed(), 1e-6);
        assertEquals(1f, SpeakParams.of(Map.of("speed", List.of("1"))).speed(), 1e-6);
        for (String out : List.of("0.69", "1.51", "0.25", "4", "0", "-1", "1e3")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> SpeakParams.of(Map.of("speed", List.of(out))), out);
            assertEquals("'speed' must be within documented range.", e.getMessage(), out);
            assertEquals(IllegalArgumentException.class, e.getClass(), out);
        }
        for (String notANumber : List.of("fast", "1.5f", "0x1p0", "NaN", "Infinity", "1,5")) {
            IllegalArgumentException e = assertThrows(InvalidQueryParameterException.class,
                    () -> SpeakParams.rest(Map.of("speed", List.of(notANumber))), notANumber);
            assertEquals("Failed to deserialize query parameters: invalid float literal", e.getMessage(), notANumber);
        }
    }

    @Test
    void aSpeedIsReadAsAnyDecimalAQueryWrites() {
        // As Deepgram's float parsing reads them; "+1" here is a %2B in the URL, as a bare + is a space.
        for (String n : List.of("1e0", "+1", "1.", ".9", "0.70", "1.50", "1.5E0"))
            assertEquals(Float.parseFloat(n), SpeakParams.rest(Map.of("speed", List.of(n))).speed(), 1e-6, n);
        // Taken as not asked, as every parameter left empty is: Deepgram's answer wasn't recorded.
        assertEquals(0f, SpeakParams.of(Map.of("speed", List.of(""))).speed());
    }

    @Test
    void overRestTheAudioIsAWavUnlessNoneIsAsked() {
        assertEquals(true, SpeakParams.rest(Map.of()).wav());
        assertEquals(true, SpeakParams.rest(Map.of("container", List.of("wav"))).wav());
        assertEquals(false, SpeakParams.rest(Map.of("container", List.of("none"))).wav());
        assertEquals(false, SpeakParams.of(Map.of()).wav());
        assertEquals(1.5f, SpeakParams.rest(Map.of("speed", List.of("1.5"))).speed(), 1e-6);
        assertThrows(IllegalArgumentException.class, () -> SpeakParams.rest(Map.of("container", List.of("ogg"))));
        assertThrows(IllegalArgumentException.class, () -> SpeakParams.rest(Map.of("encoding", List.of("mp3"))));
    }

    @Test
    void aSampleRateWrittenAsAFloatIsReadAndAFractionIsNot() {
        assertEquals(16000, SpeakParams.of(java.util.Map.of("sample_rate", java.util.List.of("16000.0"))).sampleRate());
        assertEquals(16000, SpeakParams.rest(java.util.Map.of("sample_rate", java.util.List.of("16000.0"))).sampleRate());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> SpeakParams.of(java.util.Map.of("sample_rate", java.util.List.of("16000.5"))));
    }
}
