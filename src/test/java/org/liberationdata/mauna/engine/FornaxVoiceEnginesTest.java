package org.liberationdata.mauna.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.fornax.api.ModelFailedException;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.ModelRefusedException;
import org.liberationdata.fornax.api.NoRoomException;
import org.liberationdata.fornax.api.NotLoadedException;
import org.liberationdata.fornax.api.ServerBusyException;
import org.liberationdata.fornax.api.ServerFailedException;
import org.liberationdata.fornax.api.ServerRefusedException;
import org.liberationdata.fornax.api.ServerUnreachableException;
import org.liberationdata.fornax.api.Speaker;
import org.liberationdata.fornax.api.Speech;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.fornax.api.UnexpectedReplyException;
import org.liberationdata.fornax.api.UnknownModelException;
import org.liberationdata.fornax.api.UnsupportedCapabilityException;

class FornaxVoiceEnginesTest {

    /** A transcriber that answers with whatever {@code answer} gives, recording what it was asked. */
    private static final class StubTranscriber implements Transcriber {
        final Supplier<Transcription> answer;
        float[] samples;
        int sampleRate;
        String language;
        Set<Capability> capabilities = Set.of(Capability.TRANSCRIPTION, Capability.LANGUAGE);

        StubTranscriber(Supplier<Transcription> answer) { this.answer = answer; }

        @Override public String id() { return "whisper"; }
        @Override public Set<Capability> capabilities() { return capabilities; }
        @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
            this.samples = samples;
            this.sampleRate = sampleRate;
            this.language = language;
            return answer.get();
        }
    }

    private static final class StubSpeaker implements Speaker {
        final Supplier<Speech> answer;
        String text;
        String voice;
        float speed;
        int sampleRate = -1;

        StubSpeaker(Supplier<Speech> answer) { this.answer = answer; }

        @Override public String id() { return "kokoro"; }
        @Override public Set<Capability> capabilities() { return Set.of(Capability.SPEECH); }
        @Override public Speech speak(String text, String voice, float speed) {
            this.text = text;
            this.voice = voice;
            this.speed = speed;
            return answer.get();
        }
        @Override public Speech speak(String text, String voice, float speed, int sampleRate) {
            this.sampleRate = sampleRate;
            return Speaker.super.speak(text, voice, speed, sampleRate);   // Fornax4j's own resampling
        }
    }

    private static FornaxVoiceEngines engines(List<ModelInfo> models, Transcriber t, Speaker s) {
        return new FornaxVoiceEngines(() -> models, id -> t, id -> s);
    }

    private static ModelInfo info(String id, ModelInfo.State state, Capability... caps) {
        return new ModelInfo(id, Set.of(caps), state, 0, -1, -1, false);
    }

    @Test
    void listsOnlyModelsThatTranscribeOrSpeak() {
        FornaxVoiceEngines e = engines(List.of(
                info("whisper", ModelInfo.State.LOADED, Capability.TRANSCRIPTION, Capability.WORD_TIMES),
                info("qwen3-chat", ModelInfo.State.LOADED, Capability.CHAT),
                info("kokoro", ModelInfo.State.NOT_LOADED, Capability.SPEECH),
                info("lfm3-audio", ModelInfo.State.LOADING, Capability.TRANSCRIPTION, Capability.SPEECH)), null, null);
        assertEquals(List.of(
                new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true),
                new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), false),
                new VoiceModel("lfm3-audio", Set.of(VoiceModel.Kind.TRANSCRIPTION, VoiceModel.Kind.SPEECH), false)),
                e.models());
    }

    @Test
    void listsASpeechModelsVoicesInItsOrderWithWhatItSaysOfThem() {
        ModelInfo kokoro = new ModelInfo("kokoro", Set.of(Capability.SPEECH), ModelInfo.State.LOADED, 0, -1, -1, false,
                null, -1, -1, null, null, List.of(
                        new org.liberationdata.fornax.api.Voice("af_heart", "en-US", "female"),
                        new org.liberationdata.fornax.api.Voice("bm_george", "en-GB", "male"),
                        new org.liberationdata.fornax.api.Voice("", null, null),   // a server's reply is anyone's
                        new org.liberationdata.fornax.api.Voice("amy", null, null)));
        assertEquals(List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true, List.of(
                new Voice("af_heart", "en-US", "female"), new Voice("bm_george", "en-GB", "male"),
                new Voice("amy", null, null)))), engines(List.of(kokoro), null, null).models());
        // A model that doesn't say has none.
        assertEquals(List.of(), engines(List.of(info("piper", ModelInfo.State.LOADED, Capability.SPEECH)), null, null)
                .models().get(0).voices());
    }

    @Test
    void transcribesWithWordsAndNoProbabilityYet() {
        StubTranscriber t = new StubTranscriber(() -> new Transcription("Hello, world", "en",
                List.of(new Transcription.Word("Hello,", 0.0, 0.4), new Transcription.Word("world", 0.5, 0.9))));
        float[] audio = {0.1f, -0.2f};
        Transcript got = engines(List.of(), t, null).transcribe("whisper", audio, 16000, "en");
        assertEquals(new Transcript("Hello, world", "en", List.of(
                new Transcript.Word("Hello,", 0.0, 0.4, null), new Transcript.Word("world", 0.5, 0.9, null))), got);
        assertSame(audio, t.samples);
        assertEquals(16000, t.sampleRate);
        assertEquals("en", t.language);
    }

    @Test
    void transcribesTextAlone() {
        StubTranscriber t = new StubTranscriber(() -> new Transcription("hi", null));
        Transcript got = engines(List.of(), t, null).transcribe("qwen3-asr", new float[] {0f}, 16000, null);
        assertEquals("hi", got.text());
        assertNull(got.language());
        assertEquals(List.of(), got.words());
        assertNull(t.language);
    }

    @Test
    void speaks() {
        float[] pcm = {0.5f, -0.5f};
        StubSpeaker s = new StubSpeaker(() -> new Speech(pcm, 24000));
        Audio got = engines(List.of(), null, s).speak("kokoro", "Hi there.", "af_heart", 1.25f, 0);
        assertArrayEquals(pcm, got.samples());
        assertEquals(24000, got.sampleRate());
        assertEquals("Hi there.", s.text);
        assertEquals("af_heart", s.voice);
        assertEquals(1.25f, s.speed);
        assertEquals(0, s.sampleRate);
    }

    @Test
    void speaksAtTheRateAskedFor() {
        StubSpeaker s = new StubSpeaker(() -> new Speech(new float[2400], 24000));
        Audio got = engines(List.of(), null, s).speak("kokoro", "Hi there.", null, 0, 16000);
        assertEquals(16000, got.sampleRate());
        assertEquals(1600, got.samples().length);   // the same 0.1 s
        assertEquals(16000, s.sampleRate);           // asked of Fornax4j, which resamples
    }

    @ParameterizedTest
    @ValueSource(ints = {7999, 48001, -1})
    void aRateFornaxRefusesIsABadRequestAndNothingIsSpoken(int rate) {
        StubSpeaker s = new StubSpeaker(() -> new Speech(new float[2400], 24000));
        EngineException got = assertThrows(EngineException.class,
                () -> engines(List.of(), null, s).speak("kokoro", "Hi there.", null, 0, rate));
        assertEquals(EngineException.Reason.BAD_REQUEST, got.reason());
        assertNull(s.text);   // refused before the model is asked
    }

    @Test
    void aLanguageGoesToAModelThatTakesOneAndIsLeftOutForOneThatDetectsIt() {
        StubTranscriber whisper = new StubTranscriber(() -> new Transcription("hi", "en", List.of()));
        engines(List.of(), whisper, null).transcribe("whisper", new float[160], 16000, "en");
        assertEquals("en", whisper.language);

        StubTranscriber qwen = new StubTranscriber(() -> new Transcription("hi", "en", List.of()));
        qwen.capabilities = Set.of(Capability.TRANSCRIPTION);   // as Qwen3-ASR lists, and as any model on an old server
        engines(List.of(), qwen, null).transcribe("whisper", new float[160], 16000, "en");
        assertNull(qwen.language);
    }

    static Stream<Arguments> failures() {
        return Stream.of(
                Arguments.of(new UnknownModelException("no model nova-9"), EngineException.Reason.UNKNOWN_MODEL),
                Arguments.of(new ModelRefusedException("kokoro speaks; it doesn't transcribe"),
                        EngineException.Reason.UNKNOWN_MODEL),
                Arguments.of(new UnsupportedCapabilityException("kokoro", Capability.TRANSCRIPTION,
                        Set.of(Capability.SPEECH)), EngineException.Reason.UNKNOWN_MODEL),
                Arguments.of(new IllegalArgumentException("no samples"), EngineException.Reason.BAD_REQUEST),
                Arguments.of(new NoRoomException("whisper needs 2 GB", "whisper", 2L << 30, 1L << 30, List.of()),
                        EngineException.Reason.NO_ROOM),
                Arguments.of(new NotLoadedException("whisper isn't loaded", "whisper", 1L << 30), EngineException.Reason.NOT_LOADED),
                Arguments.of(new ModelFailedException("the model failed"), EngineException.Reason.FAILED),
                Arguments.of(new ServerFailedException("http://s", 500, "x", "boom"), EngineException.Reason.FAILED),
                Arguments.of(new ServerBusyException("http://s", "busy", "try later", null),
                        EngineException.Reason.FAILED),
                Arguments.of(new ServerRefusedException("http://s", 401), EngineException.Reason.FAILED),
                Arguments.of(new ServerUnreachableException("http://s", new IOException("refused")),
                        EngineException.Reason.FAILED),
                Arguments.of(new UnexpectedReplyException("http://s", "not JSON"), EngineException.Reason.FAILED));
    }

    @ParameterizedTest
    @MethodSource("failures")
    void turnsFornaxFailuresIntoReasons(RuntimeException thrown, EngineException.Reason reason) {
        FornaxVoiceEngines e = new FornaxVoiceEngines(() -> { throw thrown; },
                id -> new StubTranscriber(() -> { throw thrown; }), id -> new StubSpeaker(() -> { throw thrown; }));
        for (Runnable call : List.<Runnable>of(
                e::models,
                () -> e.transcribe("m", new float[] {0f}, 16000, null),
                () -> e.speak("m", "hi", null, 0, 0))) {
            EngineException got = assertThrows(EngineException.class, call::run);
            assertEquals(reason, got.reason());
            assertSame(thrown, got.getCause());
            assertEquals(thrown.getMessage(), got.getMessage());
        }
    }

    @Test
    void anUnknownModelFromTheLookupIsUnknown() {
        FornaxVoiceEngines e = new FornaxVoiceEngines(List::of,
                id -> { throw new UnknownModelException("no model " + id); }, id -> null);
        assertEquals(EngineException.Reason.UNKNOWN_MODEL,
                assertThrows(EngineException.class, () -> e.transcribe("nova-3", new float[] {0f}, 16000, null)).reason());
    }

    @Test
    void otherFailuresAreNotDisguised() {
        FornaxVoiceEngines e = new FornaxVoiceEngines(() -> { throw new NullPointerException("bug"); }, id -> null,
                id -> null);
        assertThrows(NullPointerException.class, e::models);
    }

    @Test
    void anIllegalStateFornaxDoesNotDocumentIsNotDisguised() {
        // Most of Fornax4j's failures are IllegalStateExceptions; a plain one (a closed Fornax) is not one of them.
        IllegalStateException closed = new IllegalStateException("this Fornax is closed");
        FornaxVoiceEngines e = new FornaxVoiceEngines(() -> { throw closed; }, id -> null, id -> null);
        assertSame(closed, assertThrows(IllegalStateException.class, e::models));
    }

    @Test
    void ofAFornaxListsItsModels() {
        // Only fornax-api is on the test classpath, so the Fornax has no engines and no models.
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertEquals(List.of(), FornaxVoiceEngines.of(fornax).models());
        }
    }
}
