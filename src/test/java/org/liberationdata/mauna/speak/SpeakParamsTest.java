package org.liberationdata.mauna.speak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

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
