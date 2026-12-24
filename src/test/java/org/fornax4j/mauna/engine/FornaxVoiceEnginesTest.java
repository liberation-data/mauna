package org.fornax4j.mauna.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.ModelFailedException;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.ModelRefusedException;
import org.fornax4j.api.NoRoomException;
import org.fornax4j.api.NotLoadedException;
import org.fornax4j.api.RefusedException;
import org.fornax4j.api.ServerBusyException;
import org.fornax4j.api.ServerFailedException;
import org.fornax4j.api.ServerRefusedException;
import org.fornax4j.api.ServerUnreachableException;
import org.fornax4j.api.Speaker;
import org.fornax4j.api.Speech;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.Transcription;
import org.fornax4j.api.UnexpectedReplyException;
import org.fornax4j.api.UnknownModelException;
import org.fornax4j.api.UnsupportedByServerException;
import org.fornax4j.api.UnsupportedCapabilityException;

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
                        new org.fornax4j.api.Voice("af_heart", "en-US", "female"),
                        new org.fornax4j.api.Voice("bm_george", "en-GB", "male"),
                        new org.fornax4j.api.Voice("", null, null),   // a server's reply is anyone's
                        new org.fornax4j.api.Voice("amy", null, null)));
        assertEquals(List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true, List.of(
                new Voice("af_heart", "en-US", "female"), new Voice("bm_george", "en-GB", "male"),
                new Voice("amy", null, null)))), engines(List.of(kokoro), null, null).models());
        // A model that doesn't say has none.
        assertEquals(List.of(), engines(List.of(info("piper", ModelInfo.State.LOADED, Capability.SPEECH)), null, null)
                .models().get(0).voices());
    }

    @Test
    void aWordsProbabilityPassesThroughWhereTheModelGivesOne() {
        StubTranscriber t = new StubTranscriber(() -> new Transcription("Hi there", "en",
                List.of(new Transcription.Word("Hi", 0.0, 0.2, 0.75), new Transcription.Word("there", 0.3, 0.6))));
        assertEquals(List.of(new Transcript.Word("Hi", 0.0, 0.2, 0.75), new Transcript.Word("there", 0.3, 0.6, null)),
                engines(List.of(), t, null).transcribe("whisper", new float[] {0f}, 16000, null).words());
    }

    @Test
    void transcribesWithWordsWithoutAProbabilityWhereTheModelGivesNone() {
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
        Runnable listing = e::models;
        for (Runnable call : List.<Runnable>of(
                listing,
                () -> e.transcribe("m", new float[] {0f}, 16000, null),
                () -> e.speak("m", "hi", null, 0, 0))) {
            EngineException got = assertThrows(EngineException.class, call::run);
            // Listing asks nothing of the client's: a refusal there is none the client can fix.
            boolean clientsToFix = !new EngineException(reason, "", null).serverSide();
            assertEquals(call == listing && clientsToFix ? EngineException.Reason.FAILED : reason, got.reason());
            assertSame(thrown, got.getCause());
            assertEquals(thrown.getMessage(), got.getMessage());
        }
    }

    /**
     * A model not loaded, where the server loads models only when told to: the client is told the model it asked for,
     * the memory it needs as Fornax4j says it, and how to load it; never Fornax4j's words, which may name a path
     * (mauna#29). Streamed speech is told alike.
     */
    @Test
    void aModelNotLoadedIsToldByTheNameAskedWithTheMemoryItNeedsAndHowToLoadIt() {
        var thrown = new NotLoadedException("/srv/models/voxcpm2.gguf is not loaded", "/srv/models/voxcpm2.gguf",
                3_543_348_019L);
        FornaxVoiceEngines e = new FornaxVoiceEngines(List::of, id -> new StubTranscriber(() -> { throw thrown; }),
                id -> new StubSpeaker(() -> { throw thrown; }));
        EngineException got = assertThrows(EngineException.class, () -> e.speak("voxcpm2", "hi", null, 0, 0));
        assertEquals(EngineException.Reason.NOT_LOADED, got.reason());
        assertEquals("model voxcpm2 isn't loaded: load it first (POST /v1/models/voxcpm2/load); it needs 3.3 GB",
                got.clientMessage());
        // whole within a socket's close reason, for a name of this length
        assertTrue(got.clientMessage().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 123);
        assertFalse(got.serverSide());
        var streamed = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> e.speakStream("voxcpm2", "hi", null, 0, 0, a -> {}).get(5, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(got.clientMessage(), ((EngineException) streamed.getCause()).clientMessage());
        // without a size, none is said
        var sizeless = new FornaxVoiceEngines(List::of, id -> new StubTranscriber(() -> {
            throw new NotLoadedException("x", null, 0); }), id -> null);
        String told = assertThrows(EngineException.class,
                () -> sizeless.transcribe("whisper", new float[] {0f}, 16000, null)).clientMessage();
        assertTrue(told.startsWith("model whisper isn't loaded:") && !told.contains("needs"), told);
    }

    /**
     * The size is told whatever the name's length, last and as a clause of its own (a socket's close reason that can't
     * hold it drops it whole: ListenSocketTest.closeReasonsFitAFrame); a small model's is never "0 GB".
     */
    @ParameterizedTest
    @ValueSource(strings = {"whisper", "whisper-large-v3-turbo-q5", "whïspér-lärge-v3-türbo"})
    void aModelNotLoadedIsToldItsSizeAsAClauseOfItsOwn(String model) {
        assertEquals("model " + model + " isn't loaded: load it first (POST /v1/models/" + model + "/load); it needs 12 GB",
                notLoadedTold(model, 12L << 30));
        assertTrue(notLoadedTold(model, 31_000_000L).endsWith("; it needs under 0.1 GB"));
    }

    private static String notLoadedTold(String model, long sizeBytes) {
        var e = new FornaxVoiceEngines(List::of, id -> new StubTranscriber(() -> {
            throw new NotLoadedException("/srv/models/x.gguf is not loaded", "/srv/models/x.gguf", sizeBytes); }),
                id -> null);
        return assertThrows(EngineException.class, () -> e.transcribe(model, new float[] {0f}, 16000, null))
                .clientMessage();
    }

    /** Fornax4j's refusals the client can fix, each in words that name a file on the server. */
    static Stream<Arguments> refusalsNamingAPath() {
        String path = "/srv/models/x.gguf";
        return Stream.of(
                Arguments.of(new UnknownModelException("no model " + path + " here (models() lists them)"),
                        EngineException.Reason.UNKNOWN_MODEL, "no model %s here"),
                Arguments.of(new ModelRefusedException("java.lang.IllegalArgumentException: " + path + " isn't a GGUF"),
                        EngineException.Reason.UNKNOWN_MODEL, "model %s can't %s here"),
                Arguments.of(new UnsupportedCapabilityException(path, Capability.TRANSCRIPTION,
                        Set.of(Capability.CHAT)), EngineException.Reason.UNKNOWN_MODEL, "model %s can't %s here"),
                Arguments.of(new IllegalArgumentException("bad header in " + path),
                        EngineException.Reason.BAD_REQUEST, "model %s refused the request; check its"),
                Arguments.of(new NotLoadedException(path + " is not loaded", path, 1L << 30),
                        EngineException.Reason.NOT_LOADED, "model %s isn't loaded: load it first"));
    }

    @ParameterizedTest
    @MethodSource("refusalsNamingAPath")
    void aRefusalTheClientCanFixIsToldInMaunasWordsAndFornaxsAreLogged(RuntimeException thrown,
            EngineException.Reason reason, String told) {
        // From the model's lookup, as Fornax4j's in-process provider refuses a model it can't load.
        FornaxVoiceEngines e = new FornaxVoiceEngines(List::of, id -> { throw thrown; }, id -> { throw thrown; });
        record Call(String model, String verb, Runnable run) {}
        for (Call call : List.of(
                new Call("whisper", "transcribe", () -> e.transcribe("whisper", new float[] {0f}, 16000, "en")),
                new Call("whisper", "transcribe",
                        () -> e.listen("whisper", options("en", List.of(), 500, true), ev -> { })),
                new Call("kokoro", "speak", () -> e.speak("kokoro", "hi", "af_heart", 0, 0)))) {
            List<LogRecord> logged = new ArrayList<>();
            EngineException got = logging(logged, () -> assertThrows(EngineException.class, call.run()::run));
            assertEquals(reason, got.reason());
            assertFalse(got.serverSide());
            assertTrue(got.clientMessage().startsWith(told.formatted(call.model(), call.verb())), got.clientMessage());
            assertFalse(got.clientMessage().contains("/srv"), got.clientMessage());
            // The log has Fornax4j's words, the exception its message and cause for any caller that logs it.
            assertEquals(thrown.getMessage(), got.getMessage());
            assertSame(thrown, got.getCause());
            assertEquals(1, logged.size());
            assertEquals(java.util.logging.Level.INFO, logged.get(0).getLevel(), "a client's mistake: not an error");
            assertTrue(java.text.MessageFormat.format(logged.get(0).getMessage(), logged.get(0).getParameters())
                    .contains(thrown.getMessage()));
        }
    }

    @ParameterizedTest
    @MethodSource("refusalsNamingAPath")
    void aRefusalToListTheModelsIsTheServersFailure(RuntimeException thrown, EngineException.Reason reason,
            String told) {
        // Listing asks nothing of the client's, so nothing the client can fix: a 500 in a fixed reason, Fornax4j's
        // words in the log at ERROR (Reply.failure logs it), not at INFO here as well.
        FornaxVoiceEngines e = new FornaxVoiceEngines(() -> { throw thrown; }, id -> null, id -> null);
        List<LogRecord> logged = new ArrayList<>();
        EngineException got = logging(logged, () -> assertThrows(EngineException.class, e::models));
        assertEquals(EngineException.Reason.FAILED, got.reason());
        assertTrue(got.serverSide());
        assertEquals(new EngineException(EngineException.Reason.FAILED, "", null).clientMessage(), got.clientMessage());
        assertEquals(thrown.getMessage(), got.getMessage());
        assertSame(thrown, got.getCause());
        assertEquals(List.of(), logged);
    }

    @Test
    void aRefusalFromALiveStreamIsToldInMaunasWords() {
        // From the stream's opening, the model already had: Fornax4j's words name a file.
        FornaxVoiceEngines e = new FornaxVoiceEngines(List::of, id -> new Transcriber() {
            @Override public String id() { return id; }
            @Override public Set<Capability> capabilities() { return Set.of(Capability.TRANSCRIPTION); }
            @Override public Transcription transcribe(float[] samples, int rate, String language) { return null; }
            @Override public org.fornax4j.api.TranscriptionStream listen(
                    org.fornax4j.api.ListenOptions o, java.util.function.Consumer<
                            org.fornax4j.api.ListenEvent> onEvent) {
                throw new IllegalArgumentException("no vocabulary in /srv/models/whisper.bin");
            }
        }, id -> null);
        EngineException got = assertThrows(EngineException.class,
                () -> e.listen("whisper", options(null, List.of(), 500, true), ev -> { }));
        assertEquals(EngineException.Reason.BAD_REQUEST, got.reason());
        assertEquals("model whisper refused the request; check its audio, sample rate and language",
                got.clientMessage());
    }

    /**
     * The Fornax4j server Mauna runs in as a plugin refused a call (its 403) or couldn't decide on it (its 503, as for
     * a call bound to no request where the server has a usage recorder or a policy): told as that, on every call, the
     * listing too, never as a missing model or a model that failed; and never in the gate's words, which may name a
     * file on the server (mauna#66).
     */
    @ParameterizedTest
    @CsvSource({"403, forbidden, REFUSED", "503, server_error, UNDECIDED"})
    void aRefusalByTheServersGateIsToldAsOneOnEveryCall(int status, String code, EngineException.Reason reason) {
        RefusedException thrown = new RefusedException(status, code, "/srv/models/kokoro.onnx isn't the file decided on");
        FornaxVoiceEngines e = new FornaxVoiceEngines(() -> { throw thrown; },
                id -> { throw thrown; }, id -> { throw thrown; });
        for (Runnable call : List.<Runnable>of(
                e::models,
                () -> e.transcribe("whisper", new float[] {0f}, 16000, null),
                () -> e.listen("whisper", options("en", List.of(), 500, true), ev -> { }),
                () -> e.speak("kokoro", "hi", null, 0, 0))) {
            List<LogRecord> logged = new ArrayList<>();
            EngineException got = logging(logged, () -> assertThrows(EngineException.class, call::run));
            assertEquals(reason, got.reason());
            assertSame(thrown, got.getCause());
            assertEquals(thrown.getMessage(), got.getMessage());
            assertFalse(got.clientMessage().contains("/srv"), got.clientMessage());
            // An undecided call is the server's failure, which its caller logs; a refusal is decided, logged here.
            assertEquals(reason == EngineException.Reason.UNDECIDED, got.serverSide());
            assertEquals(reason == EngineException.Reason.REFUSED ? 1 : 0, logged.size());
        }
        // streamed speech, refused before anything is spoken, is told alike
        var streamed = assertThrows(ExecutionException.class,
                () -> e.speakStream("kokoro", "hi", null, 0, 0, a -> {}).get(5, TimeUnit.SECONDS));
        assertEquals(reason, ((EngineException) streamed.getCause()).reason());
    }

    @Test
    void aRefusalByTheServersGatePartWayThroughStreamedSpeechIsToldAsOne() throws Exception {
        RefusedException thrown = new RefusedException(503, "server_error", "the server couldn't decide just now");
        Speaker refusing = new Speaker() {
            @Override public String id() { return "kokoro"; }
            @Override public Set<Capability> capabilities() { return Set.of(Capability.SPEECH); }
            @Override public Speech speak(String text, String voice, float speed) { throw thrown; }
            @Override public java.util.concurrent.CompletableFuture<Void> speakAsync(String text, String voice,
                    float speed, int sampleRate, java.util.function.Consumer<org.fornax4j.api.SpeechChunk> onChunk) {
                return java.util.concurrent.CompletableFuture.failedFuture(thrown);
            }
        };
        FornaxVoiceEngines e = engines(List.of(), null, refusing);
        var streamed = assertThrows(ExecutionException.class,
                () -> e.speakStream("kokoro", "hi", null, 0, 0, a -> {}).get(5, TimeUnit.SECONDS));
        assertEquals(EngineException.Reason.UNDECIDED, ((EngineException) streamed.getCause()).reason());
    }

    /** What {@code body} returns, the records FornaxVoiceEngines' log got while it ran added to {@code logged}. */
    private static <T> T logging(List<LogRecord> logged, Supplier<T> body) {
        Logger logger = Logger.getLogger(FornaxVoiceEngines.class.getName());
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

    // Live transcription: Mauna's listen on Fornax4j's.

    private static final float[] TENTH = new float[1600];

    private static FornaxVoiceEngines listening(Transcriber t) { return new FornaxVoiceEngines(List::of, id -> t, id -> null); }

    private static ListenOptions options(String language, List<String> vocabulary, Integer endpointingMs,
            boolean interim) {
        return new ListenOptions(16000, language, vocabulary, endpointingMs, interim);
    }

    /** Opens a stream whose events, and the threads they came on, go to the lists given. */
    private static TranscriptionStream listen(FornaxVoiceEngines e, ListenOptions o, List<ListenEvent> events,
            List<Thread> threads) {
        return e.listen("whisper", o, ev -> {
            threads.add(Thread.currentThread());
            events.add(ev);
        });
    }

    @Test
    void listenGivesFornaxTheRateLanguageVocabularyEndpointingAndInterim() {
        FakeFornaxTranscriber t = new FakeFornaxTranscriber(Capability.TRANSCRIPTION, Capability.LANGUAGE);
        try (TranscriptionStream _ = listening(t).listen("whisper",
                new ListenOptions(48000, "de", List.of(" Mauna ", "Kea", "Mauna", ""), 750, false), e -> { })) {
            assertEquals(new org.fornax4j.api.ListenOptions(48000, "de", List.of("Mauna", "Kea"), 750,
                    false), t.options);
        }
    }

    @Test
    void listenLeavesOutTheLanguageForAModelThatDetectsIt() {
        FakeFornaxTranscriber t = new FakeFornaxTranscriber(Capability.TRANSCRIPTION);
        try (TranscriptionStream _ = listening(t).listen("whisper", options("en", List.of(), null, true), e -> { })) {
            assertNull(t.options.language());
            assertNull(t.options.endpointingMs());   // endpointing=false: none
            assertTrue(t.options.interim());
        }
    }

    @ParameterizedTest
    @CsvSource({"0, 100", "10, 100", "99, 100", "100, 100", "500, 500", "10000, 10000", "10001, 10000",
            "60000, 10000"})
    void endpointingIsHeldWithinFornaxsBounds(int asked, int given) {
        FakeFornaxTranscriber t = new FakeFornaxTranscriber(Capability.TRANSCRIPTION);
        try (TranscriptionStream _ = listening(t).listen("whisper", options(null, List.of(), asked, true), e -> { })) {
            assertEquals(given, t.options.endpointingMs());
        }
    }

    @Test
    void theVocabularyIsTheFirstTermsThatFitFornaxsLimit() {
        List<String> terms = new java.util.ArrayList<>();
        for (int i = 0; i < 60; i++) terms.add(String.format("term%06d", i));   // 10 characters each
        terms.add(49, "x".repeat(20));   // the 50th: doesn't fit after 49 others, and ends the list there
        List<String> kept = FornaxVoiceEngines.vocabulary(terms);
        assertEquals(terms.subList(0, 49), kept);
        assertEquals(List.of("a", "b"), FornaxVoiceEngines.vocabulary(List.of("a", "a\0", " ", "b", "a")));
        assertEquals(FornaxVoiceEngines.MAX_VOCABULARY,
                FornaxVoiceEngines.vocabulary(List.of("y".repeat(500))).get(0).length());

        FakeFornaxTranscriber t = new FakeFornaxTranscriber(Capability.TRANSCRIPTION);
        try (TranscriptionStream _ = listening(t).listen("whisper", options(null, terms, 10, true), e -> { })) {
            assertEquals(terms.subList(0, 49), t.options.vocabulary());   // and Fornax4j took it
        }
    }

    @Test
    void theVocabularyLimitIsInclusiveAndATermOverItIsLeftOut() {
        List<String> fits = new java.util.ArrayList<>();
        for (int i = 0; i < 50; i++) fits.add(String.format("term%06d", i));   // 500 characters in all
        assertEquals(fits, FornaxVoiceEngines.vocabulary(fits));
        fits.add("z");
        assertEquals(fits.subList(0, 50), FornaxVoiceEngines.vocabulary(fits));
        assertEquals(List.of(), FornaxVoiceEngines.vocabulary(List.of("y".repeat(501), "ok")));
    }

    @Test
    void eachFornaxEventIsMaunasWithTheSameTimesOnTheStreamsThread() throws Exception {
        FakeFornaxTranscriber t = new FakeFornaxTranscriber(Capability.TRANSCRIPTION);
        List<ListenEvent> events = new CopyOnWriteArrayList<>();
        List<Thread> threads = new CopyOnWriteArrayList<>();
        try (TranscriptionStream s = listen(listening(t), options(null, List.of(), 500, true), events, threads)) {
            FakeFornaxTranscriber.Stream f = t.stream();
            f.emit(new org.fornax4j.api.ListenEvent.SpeechStarted(0.25));
            f.emit(new org.fornax4j.api.ListenEvent.Partial("hello wor", 0.25, 0.9));
            f.emit(new org.fornax4j.api.ListenEvent.SpeechEnded(1.25));
            f.emit(new org.fornax4j.api.ListenEvent.Final(new Transcription("Hello, world.", "en",
                    List.of(new Transcription.Word("Hello,", 0.3, 0.6, 0.9), new Transcription.Word("world.", 0.7, 1.2))),
                    0.25, 1.25, true));
            f.emit(new org.fornax4j.api.ListenEvent.Final(new Transcription("Uh", null), 2.0, 2.5, false));
            s.finish().get(5, TimeUnit.SECONDS);   // after the events before it
        }
        assertEquals(List.of(new ListenEvent.SpeechStarted(0.25), new ListenEvent.Partial("hello wor", 0.25, 0.9),
                new ListenEvent.SpeechEnded(1.25),
                new ListenEvent.Final(new Transcript("Hello, world.", "en", List.of(
                        new Transcript.Word("Hello,", 0.3, 0.6, 0.9), new Transcript.Word("world.", 0.7, 1.2, null))),
                        0.25, 1.25, true),
                new ListenEvent.Final(new Transcript("Uh", null, List.of()), 2.0, 2.5, false)), events);
        assertEquals(Set.of(t.stream().callbackThread()), Set.copyOf(threads));
        assertNotSame(Thread.currentThread(), t.stream().callbackThread());
    }

    @Test
    void feedFinishAndCloseAreTheStreams() throws Exception {
        FakeFornaxTranscriber t = new FakeFornaxTranscriber(Capability.TRANSCRIPTION);
        t.onFinish = () -> List.of(new org.fornax4j.api.ListenEvent.Final(
                new Transcription("Done.", "en"), 0, 0.1, false));
        List<ListenEvent> events = new CopyOnWriteArrayList<>();
        TranscriptionStream s = listen(listening(t), options(null, List.of(), 500, true), events, new ArrayList<>());
        float[] audio = {0.25f, -0.5f};
        s.feed(audio);
        assertArrayEquals(audio, t.stream().fed.get(0));
        s.finish().get(5, TimeUnit.SECONDS);
        // Complete only once the callback has had the Final the finish causes.
        assertEquals(List.of(new ListenEvent.Final(new Transcript("Done.", "en", List.of()), 0, 0.1, false)), events);
        s.close();
        assertTrue(t.stream().closed());
        s.close();   // again: nothing more
        t.stream().emit(new org.fornax4j.api.ListenEvent.SpeechStarted(1));
        assertEquals(1, events.size());   // nothing after close()
    }

    @Test
    void aFailureIsMaunasFailedAndFailsTheFinish() {
        FakeFornaxTranscriber t = new FakeFornaxTranscriber(Capability.TRANSCRIPTION);
        List<ListenEvent> events = new CopyOnWriteArrayList<>();
        try (TranscriptionStream s = listen(listening(t), options(null, List.of(), 500, true), events,
                new ArrayList<>())) {
            ModelFailedException failure = new ModelFailedException("the GPU went away");
            t.stream().fail(failure);
            ExecutionException got = assertThrows(ExecutionException.class,
                    () -> s.finish().get(5, TimeUnit.SECONDS));
            assertSame(failure, got.getCause());
            assertEquals(List.of(new ListenEvent.Failed(failure)), events);
        }
    }

    /** Each decode of a live stream is a call of its own, so the server's gate may refuse one part-way (mauna#66). */
    @ParameterizedTest
    @CsvSource({"403, forbidden, REFUSED", "503, server_error, UNDECIDED"})
    void aRefusalByTheServersGatePartWayThroughAStreamIsMaunasFailed(int status, String code,
            EngineException.Reason reason) {
        FakeFornaxTranscriber t = new FakeFornaxTranscriber(Capability.TRANSCRIPTION);
        List<ListenEvent> events = new CopyOnWriteArrayList<>();
        try (TranscriptionStream s = listen(listening(t), options(null, List.of(), 500, true), events,
                new ArrayList<>())) {
            RefusedException thrown = new RefusedException(status, code, "/srv/models/whisper.bin has changed");
            t.stream().fail(thrown);
            assertThrows(ExecutionException.class, () -> s.finish().get(5, TimeUnit.SECONDS));
            assertEquals(1, events.size());
            var failed = (EngineException) ((ListenEvent.Failed) events.getFirst()).error();
            assertEquals(reason, failed.reason());
            assertSame(thrown, failed.getCause());
        }
    }

    @Test
    void closingFromTheCallbackReturnsAtOnceAndNothingFollows() {
        FakeFornaxTranscriber t = new FakeFornaxTranscriber(Capability.TRANSCRIPTION);
        List<ListenEvent> events = new CopyOnWriteArrayList<>();
        CountDownLatch closed = new CountDownLatch(1);
        AtomicReference<TranscriptionStream> stream = new AtomicReference<>();
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            stream.set(listening(t).listen("whisper", options(null, List.of(), 500, true), e -> {
                events.add(e);
                stream.get().close();   // on the stream's own thread
                closed.countDown();
            }));
            t.stream().emit(new org.fornax4j.api.ListenEvent.SpeechStarted(0.1));
            t.stream().emit(new org.fornax4j.api.ListenEvent.SpeechEnded(0.5));
            closed.await();
        });
        assertEquals(List.of(t.stream().callbackThread()), t.stream().closedFrom);
        assertEquals(List.of(new ListenEvent.SpeechStarted(0.1)), events);
    }

    @Test
    void aModelThatCantListenIsUnsupported() {
        // A transcriber with Fornax4j's default listen, as every engine without live transcription has.
        StubTranscriber whole = new StubTranscriber(() -> new Transcription("hi", "en"));
        EngineException got = assertThrows(EngineException.class,
                () -> listening(whole).listen("whisper", options(null, List.of(), 500, true), e -> { }));
        assertEquals(EngineException.Reason.UNSUPPORTED, got.reason());
        assertEquals("whisper doesn't transcribe live audio here", got.getMessage());
        assertTrue(got.getCause() instanceof UnsupportedCapabilityException);
    }

    @Test
    void aFornaxServerThatCantListenIsUnsupported() {
        FornaxVoiceEngines e = new FornaxVoiceEngines(List::of, id -> new Transcriber() {
            @Override public String id() { return id; }
            @Override public Set<Capability> capabilities() { return Set.of(Capability.TRANSCRIPTION); }
            @Override public Transcription transcribe(float[] samples, int rate, String language) { return null; }
            @Override public org.fornax4j.api.TranscriptionStream listen(
                    org.fornax4j.api.ListenOptions o, java.util.function.Consumer<
                            org.fornax4j.api.ListenEvent> onEvent) {
                throw new UnsupportedByServerException("no live transcription on http://s", "http://s", "listen");
            }
        }, id -> null);
        assertEquals(EngineException.Reason.UNSUPPORTED, assertThrows(EngineException.class,
                () -> e.listen("whisper", options(null, List.of(), 500, true), ev -> { })).reason());
    }

    static Stream<Arguments> listenFailures() {
        return Stream.of(
                Arguments.of(new UnknownModelException("no model nova-9"), EngineException.Reason.UNKNOWN_MODEL),
                Arguments.of(new UnsupportedCapabilityException("kokoro", Capability.TRANSCRIPTION,
                        Set.of(Capability.SPEECH)), EngineException.Reason.UNKNOWN_MODEL),
                Arguments.of(new NoRoomException("whisper needs 2 GB", "whisper", 2L << 30, 1L << 30, List.of()),
                        EngineException.Reason.NO_ROOM),
                Arguments.of(new ModelFailedException("failed to load"), EngineException.Reason.FAILED));
    }

    @ParameterizedTest
    @MethodSource("listenFailures")
    void aModelThatCantBeHadIsRefusedAsForWholeAudio(RuntimeException thrown, EngineException.Reason reason) {
        FornaxVoiceEngines e = new FornaxVoiceEngines(List::of, id -> { throw thrown; }, id -> null);
        EngineException got = assertThrows(EngineException.class,
                () -> e.listen("whisper", options(null, List.of(), 500, true), ev -> { }));
        assertEquals(reason, got.reason());
        assertSame(thrown, got.getCause());
    }

    @Test
    void aLanguageFornaxRefusesIsABadRequest() {
        FakeFornaxTranscriber t = new FakeFornaxTranscriber(Capability.TRANSCRIPTION, Capability.LANGUAGE);
        assertEquals(EngineException.Reason.BAD_REQUEST, assertThrows(EngineException.class,
                () -> listening(t).listen("whisper", options("e\0n", List.of(), 500, true), ev -> { })).reason());
        assertEquals(List.of(), t.streams);
    }
}
