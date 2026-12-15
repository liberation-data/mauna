package org.fornax4j.mauna.speak;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.fornax4j.mauna.engine.Audio;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.FakeVoiceEngines;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.stats.Stats;
import org.fornax4j.mauna.usage.Usage;

class SpeechRequestTest {

    private final FakeVoiceEngines engines = new FakeVoiceEngines(
            List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
            .speaking(t -> new Audio(new float[] {0.5f, -0.5f, 0f, 2f}, 24000));
    private final SpeechRequest speech = new SpeechRequest(engines, null, null, new Stats());

    /** What a meter was told. */
    private static final class Counted implements Usage.Meter {
        int served;
        final List<Long> spoke = new ArrayList<>();

        @Override public void served() { served++; }
        @Override public void heard(double seconds) {}
        @Override public void spoke(long characters) { spoke.add(characters); }
    }

    private static byte[] json(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    private static Map<String, List<String>> query(String... kv) {
        Map<String, List<String>> q = new java.util.HashMap<>();
        for (int i = 0; i < kv.length; i += 2) q.put(kv[i], List.of(kv[i + 1]));
        return q;
    }

    @Test
    void speaksAWavByDefaultWithDeepgramsHeaders() {
        Counted meter = new Counted();
        SpeechRequest.Spoken s = assertInstanceOf(SpeechRequest.Spoken.class,
                speech.handle(query("model", "kokoro"), json("{\"text\":\"Hello there.\"}"), meter));
        assertEquals("audio/wav", s.contentType());
        ByteBuffer b = ByteBuffer.wrap(s.body()).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals("RIFF", new String(s.body(), 0, 4, StandardCharsets.US_ASCII));
        assertEquals(36 + 8, b.getInt(4));
        assertEquals(1, b.getShort(22));          // mono
        assertEquals(24000, b.getInt(24));        // the rate
        assertEquals(16, b.getShort(34));         // 16-bit
        assertEquals(8, b.getInt(40));            // four samples
        assertEquals(16384, b.getShort(44), 1);   // 0.5
        assertEquals(32767, b.getShort(50));      // 2, clipped
        assertEquals("kokoro", s.headers().get("dg-model-name"));
        assertEquals("12", s.headers().get("dg-char-count"));
        assertEquals(36, s.headers().get("dg-request-id").length());
        assertEquals(1, meter.served);
        assertEquals(List.of(12L), meter.spoke);
    }

    @Test
    void rawAudioAtTheRateAskedFor() {
        SpeechRequest.Spoken s = assertInstanceOf(SpeechRequest.Spoken.class, speech.handle(
                query("encoding", "linear16", "container", "none", "sample_rate", "48000"),
                json("{\"text\":\"Hi.\"}"), Usage.Meter.NONE));
        assertEquals("audio/l16;rate=48000", s.contentType());
        assertEquals(2 * 8, s.body().length);   // four samples at 24 kHz are eight at 48 kHz
        assertEquals(List.of(48000), engines.rates());
    }

    @Test
    void whatItWontSpeakIsA400AndUncounted() {
        Counted meter = new Counted();
        for (String[] bad : new String[][] {
                {"{\"text\":\"Hi\"}", "encoding", "mp3"},
                {"{\"text\":\"Hi\"}", "container", "ogg"},
                {"{\"text\":\"Hi\"}", "sample_rate", "96000"},
                {"not json"},
                {"{\"words\":\"Hi\"}"},
                {"{\"text\":5}"},
                {"{\"text\":\"  \"}"},
                {"{\"text\":\"" + "x".repeat(SpeakSession.MAX_SPEAK_CHARS + 1) + "\"}"}}) {
            String[] kv = java.util.Arrays.copyOfRange(bad, 1, bad.length);
            SpeechRequest.Refused r = assertInstanceOf(SpeechRequest.Refused.class,
                    speech.handle(query(kv), json(bad[0]), meter), bad[0]);
            assertEquals(400, r.reply().status(), r.reply().json());
        }
        assertEquals(0, meter.served);
        assertTrue(meter.spoke.isEmpty());
    }

    @Test
    void charactersAreCountedAsCharactersNotUtf16Units() {
        Counted meter = new Counted();
        String emoji = "\uD83D\uDE00".repeat(SpeakSession.MAX_SPEAK_CHARS);   // each one character, two UTF-16 units
        SpeechRequest.Spoken s = assertInstanceOf(SpeechRequest.Spoken.class,
                speech.handle(query(), json("{\"text\":\"" + emoji + "\"}"), meter));
        assertEquals(Integer.toString(SpeakSession.MAX_SPEAK_CHARS), s.headers().get("dg-char-count"));
        assertEquals(List.of((long) SpeakSession.MAX_SPEAK_CHARS), meter.spoke);
        assertInstanceOf(SpeechRequest.Refused.class,
                speech.handle(query(), json("{\"text\":\"" + emoji + "x\"}"), Usage.Meter.NONE));
    }

    @Test
    void aBodyWithAByteOrderMarkIsRead() {
        byte[] body = json("\uFEFF{\"text\":\"Hi\"}");
        assertInstanceOf(SpeechRequest.Spoken.class, speech.handle(query(), body, Usage.Meter.NONE));
    }

    @Test
    void aBodyWithAnythingAfterItsObjectIsRefused() {
        SpeechRequest.Refused r = assertInstanceOf(SpeechRequest.Refused.class,
                speech.handle(query(), json("{\"text\":\"Hi\"} {\"text\":\"more\"}"), Usage.Meter.NONE));
        assertEquals(400, r.reply().status());
    }

    @Test
    void anEngineThatFailsIsAnsweredAsTheListenRouteAnswersOne() {
        FakeVoiceEngines busy = new FakeVoiceEngines(
                List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
                .speaking(t -> { throw new EngineException(EngineException.Reason.NO_ROOM, "no room", null); });
        Counted meter = new Counted();
        SpeechRequest.Refused r = assertInstanceOf(SpeechRequest.Refused.class,
                new SpeechRequest(busy, null, null, new Stats()).handle(query(), json("{\"text\":\"Hi\"}"), meter));
        assertEquals(503, r.reply().status());
        assertEquals(0, meter.served);
    }

    @Test
    void aModelNotLoadedIsA409InMaunasWords() {
        FakeVoiceEngines unloaded = new FakeVoiceEngines(
                List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
                .speaking(t -> { throw new EngineException(EngineException.Reason.NOT_LOADED,
                        "/srv/kokoro.gguf is not loaded", "model kokoro isn't loaded: load it first", null); });
        SpeechRequest.Refused r = assertInstanceOf(SpeechRequest.Refused.class,
                new SpeechRequest(unloaded, null, null, new Stats()).handle(query(), json("{\"text\":\"Hi\"}"),
                        Usage.Meter.NONE));
        assertEquals(409, r.reply().status());
        assertTrue(r.reply().json().contains("model kokoro isn't loaded: load it first"), r.reply().json());
        assertFalse(r.reply().json().contains("/srv"), r.reply().json());
    }

    @Test
    void noModelThatSpeaksIsA400() {
        FakeVoiceEngines none = new FakeVoiceEngines(
                List.of(new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)));
        SpeechRequest.Refused r = assertInstanceOf(SpeechRequest.Refused.class,
                new SpeechRequest(none, null, null, new Stats()).handle(query(), json("{\"text\":\"Hi\"}"),
                        Usage.Meter.NONE));
        assertEquals(400, r.reply().status());
    }

    @Test
    void anEngineAtTheWrongRateIsABugNotAnAnswer() {
        SpeechRequest wrong = new SpeechRequest(new org.fornax4j.mauna.engine.VoiceEngines() {
            @Override public List<VoiceModel> models() {
                return List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true));
            }
            @Override public Audio speak(String m, String t, String v, float s, int rate) {
                return new Audio(new float[4], 22050);   // ignores the rate asked for
            }
            @Override public org.fornax4j.mauna.engine.Transcript transcribe(String m, float[] a, int r, String l) {
                throw new UnsupportedOperationException();
            }
            @Override public org.fornax4j.mauna.engine.TranscriptionStream listen(String m,
                    org.fornax4j.mauna.engine.ListenOptions o,
                    java.util.function.Consumer<org.fornax4j.mauna.engine.ListenEvent> e) {
                throw new UnsupportedOperationException();
            }
        }, null, null, new Stats());
        assertThrows(IllegalStateException.class,
                () -> wrong.handle(query(), json("{\"text\":\"Hi\"}"), Usage.Meter.NONE));
    }

    @Test
    void aWavHeaderDescribesItsAudio() {
        byte[] wav = SpeechRequest.wav(ByteBuffer.wrap(new byte[] {1, 0, 2, 0}), 16000);
        assertArrayEquals(new byte[] {1, 0, 2, 0}, java.util.Arrays.copyOfRange(wav, 44, 48));
        assertEquals(32000, ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).getInt(28));   // bytes a second
    }
}
