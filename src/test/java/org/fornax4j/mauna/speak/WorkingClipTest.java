package org.fornax4j.mauna.speak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** {@code GET /v1/speak/working}'s clips, made by {@link SpeechRequest#working}. */
class WorkingClipTest {

    private static SpeechRequest.Answer clip(Map<String, List<String>> query) {
        return SpeechRequest.working(query, WorkingSounds.DEFAULT);
    }

    private static short[] samples(byte[] pcm, int from) {
        ByteBuffer b = ByteBuffer.wrap(pcm, from, pcm.length - from).order(ByteOrder.LITTLE_ENDIAN);
        short[] s = new short[b.remaining() / 2];
        b.asShortBuffer().get(s);
        return s;
    }

    @Test
    void aClipIsTheSoundForTheSecondsAskedAsAWav() {
        var spoken = assertInstanceOf(SpeechRequest.Spoken.class,
                clip(Map.of("sound", List.of("hum"), "seconds", List.of("1.5"))));
        assertEquals("audio/wav", spoken.contentType());
        short[] s = samples(spoken.body(), 44);
        assertEquals(36000, s.length);   // 1.5 s at Deepgram's default 24 kHz
        assertEquals(0, s[0], "it fades in");
        assertTrue(Math.abs(s[s.length - 1]) < 50, "and out");
        assertTrue(spoken.headers().containsKey("dg-request-id"));
    }

    @Test
    void theShortestClipFadesOutOverItsSecondHalf() {
        var spoken = assertInstanceOf(SpeechRequest.Spoken.class, clip(Map.of("sound", List.of("hum"),
                "seconds", List.of("0.1"), "sample_rate", List.of("8000"))));
        short[] s = samples(spoken.body(), 44);
        assertEquals(800, s.length);
        assertEquals(0, s[0], "it fades in");
        assertEquals(0, s[799], "and out");
        int peak = 0;
        for (int i = 160; i < 400; i++) peak = Math.max(peak, Math.abs(s[i]));
        assertTrue(peak > 100, "it plays between, at full level once faded in: " + peak);
    }

    @Test
    void rawLinear16AtTheRateAskedAndTheDefaultSound() {
        var spoken = assertInstanceOf(SpeechRequest.Spoken.class, clip(Map.of("seconds", List.of("2"),
                "encoding", List.of("linear16"), "container", List.of("none"), "sample_rate", List.of("16000"))));
        assertEquals("audio/l16;rate=16000", spoken.contentType());
        assertEquals(64000, spoken.body().length);
    }

    @Test
    void aBadAskIsRefused() {
        for (var q : List.<Map<String, List<String>>>of(Map.of(), Map.of("seconds", List.of("0")),
                Map.of("seconds", List.of("31")), Map.of("seconds", List.of("lots")),
                Map.of("seconds", List.of("1"), "sound", List.of("jingle")),
                Map.of("seconds", List.of("1"), "sample_rate", List.of("4000")))) {
            var refused = assertInstanceOf(SpeechRequest.Refused.class, clip(q), q.toString());
            assertEquals(400, refused.reply().status(), q.toString());
        }
        var off = assertInstanceOf(SpeechRequest.Refused.class,
                SpeechRequest.working(Map.of("seconds", List.of("1")), WorkingSounds.of("off", null, null)));
        assertTrue(off.reply().json().contains("MAUNA_WORKING_SOUND is off"));
    }
}
