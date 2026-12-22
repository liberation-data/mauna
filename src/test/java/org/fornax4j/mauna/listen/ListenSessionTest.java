package org.fornax4j.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.FakeVoiceEngines;
import org.fornax4j.mauna.engine.FakeVoiceEngines.FakeStream;
import org.fornax4j.mauna.engine.ListenEvent;
import org.fornax4j.mauna.engine.Transcript;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.stats.Stats;
import tools.jackson.databind.JsonNode;

class ListenSessionTest {

    private static final InstantSource CLOCK = InstantSource.fixed(Instant.parse("2026-12-10T00:00:00Z"));

    /** What a session sent. */
    private static final class Recorder implements org.fornax4j.mauna.socket.Sink {
        final List<JsonNode> messages = new ArrayList<>();
        int closeCode = -1;
        String closeReason;

        @Override public synchronized void text(String json) { messages.add(Reply.JSON.readTree(json)); }
        @Override public synchronized void close(int code, String reason) {
            closeCode = code;
            closeReason = reason;
        }

        List<String> types() { return messages.stream().map(m -> m.get("type").asString()).toList(); }

        JsonNode last() { return messages.getLast(); }
    }

    private final FakeVoiceEngines engines = new FakeVoiceEngines(List.of(
            new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)));
    private final Recorder sink = new Recorder();
    private final Stats stats = new Stats();
    private final AtomicLong clockNanos = new AtomicLong();

    /** A typical voice client's parameters. */
    private static final Map<String, List<String>> CLIENT = Map.of("model", List.of("nova-3"), "encoding",
            List.of("linear16"), "sample_rate", List.of("16000"), "channels", List.of("1"), "endpointing",
            List.of("500"), "interim_results", List.of("true"), "utterance_end_ms", List.of("1000"), "punctuate",
            List.of("true"), "smart_format", List.of("true"), "replace", List.of("tierra:Tierra"));

    private ListenSession open(Map<String, List<String>> query) {
        ListenSession s = new ListenSession(engines, "whisper", StreamParams.of(query), sink, CLOCK, stats, clockNanos::get, Runnable::run);
        s.open();
        return s;
    }

    private FakeStream stream() { return engines.streams().get(0); }

    /** Silence: this many seconds of 16 kHz mono linear16. */
    private static ByteBuffer seconds(double s) { return ByteBuffer.wrap(new byte[(int) Math.round(s * 16000) * 2]); }

    /** A final's transcript: its words spread evenly over its time. */
    private static Transcript text(String t, double start, double end) {
        String[] ws = t.split(" ");
        List<Transcript.Word> words = new ArrayList<>();
        double step = (end - start) / ws.length;
        for (int i = 0; i < ws.length; i++) words.add(new Transcript.Word(ws[i], start + i * step, start + (i + 1) * step, null));
        return new Transcript(t, "en", words);
    }

    /**
     * The language the engine stream was opened with, null to detect, for a socket opened with this query (and a
     * linear16 stream's own parameters): its model chosen as the socket route chooses it.
     */
    private static String languageAsked(Map<String, List<String>> query) {
        FakeVoiceEngines e = new FakeVoiceEngines(List.of(
                new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)));
        Map<String, List<String>> q = new HashMap<>(query);
        q.put("encoding", List.of("linear16"));
        q.put("sample_rate", List.of("16000"));
        StreamParams params = StreamParams.of(q);
        String model = ModelChoice.choose(params.common().model(), null, e.models(), VoiceModel.Kind.TRANSCRIPTION);
        new ListenSession(e, model, params, new Recorder(), CLOCK, new Stats(), System::nanoTime, Runnable::run).open();
        return e.streams().get(0).options.language();
    }

    @Test
    void noLanguageIsEnglishForADeepgramModelOrNone() {
        // As Deepgram: English is its models' default; detecting could hear English as another language.
        assertEquals("en", languageAsked(Map.of("model", List.of("nova-3"))));
        assertEquals("en", languageAsked(Map.of()));
        assertEquals("en", languageAsked(Map.of("model", List.of("nova-3"), "detect_language", List.of("false"))));
    }

    @Test
    void aLocalModelNamedByItsIdKeepsItsOwnDefault() {
        assertNull(languageAsked(Map.of("model", List.of("whisper"))));
    }

    @Test
    void detectLanguageDetects() {
        assertNull(languageAsked(Map.of("model", List.of("nova-3"), "detect_language", List.of("true"))));
        assertNull(languageAsked(Map.of("language", List.of("multi"))));
    }

    @Test
    void anExplicitLanguageIsAskedFor() {
        assertEquals("fr", languageAsked(Map.of("model", List.of("nova-3"), "language", List.of("fr-FR"))));
        assertEquals("fr", languageAsked(Map.of("model", List.of("whisper"), "language", List.of("fr"))));
    }

    @Test
    void opensTheEngineStreamWithTheClientsOptions() {
        open(CLIENT);
        assertEquals(16000, stream().options.sampleRate());
        assertEquals(500, stream().options.endpointingMs());
        assertTrue(stream().options.interim());
    }

    @Test
    void feedsAudioAsMonoSamplesKeepingPartFramesForTheNextMessage() {
        ListenSession s = open(CLIENT);
        ByteBuffer b = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN).putShort((short) 16384).putShort((short) 0);
        b.put((byte) 0x00).flip();
        s.binary(b);
        assertEquals(2, stream().samplesFed());
        s.binary(ByteBuffer.wrap(new byte[] {(byte) 0xC0}));   // completes -16384
        assertEquals(3, stream().samplesFed());
        assertEquals(-0.5f, stream().fed().get(1)[0], 1e-4);
    }

    @Test
    void mixesChannelsToMono() {
        Map<String, List<String>> stereo = new HashMap<>(CLIENT);
        stereo.put("channels", List.of("2"));
        ListenSession s = open(stereo);
        s.binary(ByteBuffer.wrap(new byte[8]));
        assertEquals(2, stream().samplesFed());
    }

    @Test
    void partialsAreInterimResultsAndFinalsCarrySpeechFinal() {
        open(CLIENT);
        stream().emit(new ListenEvent.Partial("hello tierra", 0.1, 0.6));
        stream().emit(new ListenEvent.Final(text("Hello, tierra.", 0.1, 0.8), 0.1, 0.8, false));
        stream().emit(new ListenEvent.Final(text("Bye.", 0.9, 1.2), 0.9, 1.2, true));
        assertEquals(List.of("Results", "Results", "Results"), sink.types());
        JsonNode partial = sink.messages.get(0);
        assertFalse(partial.get("is_final").asBoolean());
        assertFalse(partial.get("speech_final").asBoolean());
        assertEquals("hello Tierra", partial.get("channel").get("alternatives").get(0).get("transcript").asString());
        JsonNode fin = sink.messages.get(1);
        assertTrue(fin.get("is_final").asBoolean());
        assertFalse(fin.get("speech_final").asBoolean());
        assertEquals(0.1, fin.get("start").asDouble(), 1e-9);
        assertEquals(0.7, fin.get("duration").asDouble(), 1e-9);
        assertEquals("Hello, Tierra.", fin.get("channel").get("alternatives").get(0).get("transcript").asString());
        assertEquals("whisper", fin.get("metadata").get("model_info").get("name").asString());
        assertTrue(sink.messages.get(2).get("speech_final").asBoolean());
        assertFalse(fin.get("from_finalize").asBoolean());
    }

    /** Whisper's "Thank you." for a hum, as it came through the listen socket. */
    private static ListenEvent.Final hum() {
        return new ListenEvent.Final(new Transcript("Thank you.", "en", List.of(
                new Transcript.Word("thank", 0.70, 0.70, 0.185), new Transcript.Word("you", 0.70, 0.72, 0.977))),
                0.0, 0.74, true);
    }

    @Test
    void aFinalWithNoSpeechBehindItIsSentEmptyStillEndingTheSpeechAndNoUtteranceEndFollows() {
        ListenSession s = open(CLIENT);
        s.binary(seconds(1));
        stream().emit(hum());
        s.binary(seconds(2));
        stream().emit(new ListenEvent.SpeechEnded(0.74));
        assertEquals(List.of("Results"), sink.types(), "no words heard, so no UtteranceEnd");
        JsonNode fin = sink.messages.get(0);
        assertTrue(fin.get("is_final").asBoolean());
        assertTrue(fin.get("speech_final").asBoolean());
        assertEquals(0.74, fin.get("duration").asDouble(), 1e-9);
        JsonNode alternative = fin.get("channel").get("alternatives").get(0);
        assertEquals("", alternative.get("transcript").asString());
        assertEquals(0, alternative.get("words").size());
    }

    @Test
    void anInterimOverQuietWhoseFinalIsSentEmptyBringsNoUtteranceEnd() {
        // Whisper writes an interim over the quiet before someone speaks; its final, judged stray, goes empty.
        ListenSession s = open(CLIENT);
        s.binary(seconds(0.8));
        stream().emit(new ListenEvent.Partial("See you.", 0.0, 0.74));
        s.binary(seconds(1.5));   // 2.3 s: well past the interim's words
        stream().emit(hum());
        s.binary(seconds(2));
        assertEquals(List.of("Results", "Results"), sink.types(), "no final kept a word, so no UtteranceEnd");
        assertFalse(sink.messages.get(0).get("is_final").asBoolean());
        assertEquals("", sink.messages.get(1).get("channel").get("alternatives").get(0).get("transcript").asString());
    }

    @Test
    void anInterimHoldsTheUtteranceEndBackUntilItsFinalComes() {
        ListenSession s = open(CLIENT);
        s.binary(seconds(1.0));
        stream().emit(new ListenEvent.Final(text("Hi.", 0.5, 0.8), 0.5, 0.8, true));
        stream().emit(new ListenEvent.Partial("um", 1.3, 1.5));
        s.binary(seconds(1.5));   // 2.5 s: 1.7 s past the kept word, but the interim's final hasn't come
        assertEquals(List.of("Results", "Results"), sink.types());
        stream().emit(new ListenEvent.Final(new Transcript("", "en", List.of()), 1.3, 1.5, true));
        assertEquals(List.of("Results", "Results", "Results", "UtteranceEnd"), sink.types());
        assertEquals(0.8, sink.messages.get(3).get("last_word_end").asDouble(), 1e-9);
    }

    @Test
    void anInterimsWordsCountOnceItsFinalKeepsThem() {
        ListenSession s = open(CLIENT);
        s.binary(seconds(1.0));
        stream().emit(new ListenEvent.Partial("Yes", 0.5, 0.7));
        stream().emit(new ListenEvent.Final(text("Yes.", 0.5, 0.8), 0.5, 0.8, true));
        s.binary(seconds(0.9));   // 1.9 s: 1.1 s past the word
        assertEquals(List.of("Results", "Results", "UtteranceEnd"), sink.types());
    }

    @Test
    void withoutInterimResultsAPartialDoesntHoldTheUtteranceEndBack() {
        Map<String, List<String>> q = new HashMap<>(CLIENT);
        q.remove("interim_results");
        ListenSession s = open(q);
        s.binary(seconds(1.0));
        stream().emit(new ListenEvent.Final(text("Hi.", 0.5, 0.8), 0.5, 0.8, true));
        stream().emit(new ListenEvent.Partial("um", 1.3, 1.5));   // not sent, so no final owed to the client
        s.binary(seconds(1.0));   // 2.0 s: 1.2 s past the kept word
        assertEquals(List.of("Results", "UtteranceEnd"), sink.types());
    }

    @Test
    void anInterimWithNoWordsDoesntHoldTheUtteranceEndBack() {
        ListenSession s = open(CLIENT);
        s.binary(seconds(1.0));
        stream().emit(new ListenEvent.Final(text("Hi.", 0.5, 0.8), 0.5, 0.8, true));
        stream().emit(new ListenEvent.Partial("", 1.3, 1.5));   // no words, so no final owed for them
        s.binary(seconds(1.0));   // 2.0 s: 1.2 s past the kept word
        assertEquals(List.of("Results", "Results", "UtteranceEnd"), sink.types());
    }

    @Test
    void withEndpointingOffAnInterimsWordsBringTheUtteranceEnd() {
        // No final comes at the end of speech without endpointing, so the interim's words are what was heard.
        Map<String, List<String>> q = new HashMap<>(CLIENT);
        q.put("endpointing", List.of("false"));
        ListenSession s = open(q);
        s.binary(seconds(1.0));
        stream().emit(new ListenEvent.Partial("Hello", 0.5, 0.8));
        s.binary(seconds(0.9));   // 1.9 s: 1.1 s past the interim's words
        assertEquals(List.of("Results", "UtteranceEnd"), sink.types());
        assertEquals(0.8, sink.messages.get(1).get("last_word_end").asDouble(), 1e-9);
    }

    @Test
    void strayWordsKeepSendsTheFinalAsTheModelGaveIt() {
        Map<String, List<String>> q = new HashMap<>(CLIENT);
        q.put("stray_words", List.of("keep"));
        open(q);
        stream().emit(hum());
        JsonNode alternative = sink.messages.get(0).get("channel").get("alternatives").get(0);
        assertEquals(2, alternative.get("words").size());
        assertFalse(alternative.get("transcript").asString().isEmpty());
    }

    @Test
    void withoutInterimResultsPartialsArentSent() {
        Map<String, List<String>> q = new HashMap<>(CLIENT);
        q.remove("interim_results");
        open(q);
        stream().emit(new ListenEvent.Partial("hello", 0, 0.5));
        assertEquals(List.of(), sink.types());
        assertFalse(stream().options.interim());
    }

    @Test
    void utteranceEndComesOnceTheAudioRunsUtteranceEndMsPastTheLastWord() {
        ListenSession s = open(CLIENT);
        s.binary(seconds(1.0));
        stream().emit(new ListenEvent.Final(text("Hi.", 0.5, 0.8), 0.5, 0.8, true));
        s.binary(seconds(0.5));   // 1.5 s fed: 0.7 s past the word
        assertEquals(List.of("Results"), sink.types());
        s.binary(seconds(0.4));   // 1.9 s: 1.1 s past
        assertEquals(List.of("Results", "UtteranceEnd"), sink.types());
        assertEquals(0.8, sink.messages.get(1).get("last_word_end").asDouble(), 1e-9);
        s.binary(seconds(2));     // no word since: no second one
        assertEquals(2, sink.messages.size());
    }

    @Test
    void speechStartedOnlyWithVadEvents() {
        open(CLIENT);
        stream().emit(new ListenEvent.SpeechStarted(0.2));
        assertEquals(List.of(), sink.types());
        sink.messages.clear();
        Map<String, List<String>> q = new HashMap<>(CLIENT);
        q.put("vad_events", List.of("true"));
        FakeVoiceEngines e = new FakeVoiceEngines(List.of(new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)));
        new ListenSession(e, "whisper", StreamParams.of(q), sink, CLOCK, stats, clockNanos::get, Runnable::run).open();
        e.streams().get(0).emit(new ListenEvent.SpeechStarted(0.2));
        assertEquals(List.of("SpeechStarted"), sink.types());
        assertEquals(0.2, sink.messages.get(0).get("timestamp").asDouble(), 1e-9);
    }

    @Test
    void finalizeMarksTheFinalsItCauses() {
        ListenSession s = open(CLIENT);
        stream().onFinish(() -> stream().emit(new ListenEvent.Final(text("Hm.", 0, 0.3), 0, 0.3, false)));
        s.text("{\"type\":\"Finalize\"}");
        assertTrue(sink.messages.get(0).get("from_finalize").asBoolean());
        stream().emit(new ListenEvent.Final(text("Later.", 1, 1.3), 1, 1.3, true));
        assertFalse(sink.messages.get(1).get("from_finalize").asBoolean());
        assertEquals(-1, sink.closeCode);
    }

    @Test
    void closeStreamFinishesThenSendsMetadataAndCloses() {
        ListenSession s = open(CLIENT);
        s.binary(seconds(0.5));
        stream().onFinish(() -> stream().emit(new ListenEvent.Final(text("Done.", 0, 0.4), 0, 0.4, false)));
        s.text("{\"type\":\"CloseStream\"}");
        assertEquals(List.of("Results", "Metadata"), sink.types());
        JsonNode meta = sink.messages.get(1);
        assertEquals(0.5, meta.get("duration").asDouble(), 1e-9);
        assertEquals(1, meta.get("channels").asInt());
        assertEquals(s.requestId(), meta.get("request_id").asString());
        assertEquals("2026-12-10T00:00:00Z", meta.get("created").asString());
        assertEquals(64, meta.get("sha256").asString().length());
        assertEquals(ListenSession.NORMAL, sink.closeCode);
        assertTrue(stream().closed());
        s.binary(seconds(0.1));   // after the close: ignored
        assertEquals(1, stream().fed().size());
    }

    /** What a meter was told. */
    private static class Counted implements org.fornax4j.mauna.usage.Usage.Meter {
        final List<Double> heard = new ArrayList<>();
        final List<Long> spoke = new ArrayList<>();
        int served;

        @Override public synchronized void served() { served++; }
        @Override public synchronized void heard(double seconds) { heard.add(seconds); }
        @Override public synchronized void spoke(long characters) { spoke.add(characters); }
    }

    @Test
    void theAudioHeardIsMeteredOnceWhenTheStreamEndsThoughTheClientThenLeaves() {
        Counted meter = new Counted();
        ListenSession s = new ListenSession(engines, "whisper", StreamParams.of(CLIENT), sink, CLOCK, stats,
                clockNanos::get, Runnable::run, meter);
        s.open();
        s.binary(seconds(0.5));
        s.binary(seconds(0.25));
        s.text("{\"type\":\"CloseStream\"}");
        s.closed();
        assertEquals(List.of(0.75), meter.heard);
        assertEquals(List.of(), meter.spoke);
    }

    @Test
    void aStreamIsServedOnceWhenItOpensAndNotWhenTheEngineRefusesIt() {
        Counted meter = new Counted();
        ListenSession s = new ListenSession(engines, "whisper", StreamParams.of(CLIENT), sink, CLOCK, stats,
                clockNanos::get, Runnable::run, meter);
        s.open();
        s.binary(seconds(0.5));
        s.closed();
        assertEquals(1, meter.served);
        engines.failingToListen(new EngineException(EngineException.Reason.NO_ROOM, "no room", null));
        Counted refused = new Counted();
        new ListenSession(engines, "whisper", StreamParams.of(CLIENT), sink, CLOCK, stats, clockNanos::get,
                Runnable::run, refused).open();
        assertEquals(0, refused.served);
    }

    @Test
    void aClientThatLeavesWithoutCloseStreamIsMeteredToo() {
        Counted meter = new Counted();
        ListenSession s = new ListenSession(engines, "whisper", StreamParams.of(CLIENT), sink, CLOCK, stats,
                clockNanos::get, Runnable::run, meter);
        s.open();
        s.binary(seconds(1));
        s.closed();
        s.closed();
        assertEquals(List.of(1.0), meter.heard);
    }

    @Test
    void aMeterThatFailsAsTheStreamEndsStillClosesTheSocketAndIsToldOnce() {
        // A failing end, retried by the posted event's failure handling, would count the audio twice and never close.
        Counted meter = new Counted() {
            @Override public synchronized void heard(double seconds) {
                super.heard(seconds);
                throw new java.io.UncheckedIOException(new java.io.IOException("disk full"));
            }
        };
        ListenSession s = new ListenSession(engines, "whisper", StreamParams.of(CLIENT), sink, CLOCK, stats,
                clockNanos::get, Runnable::run, meter);
        s.open();
        s.binary(seconds(0.5));
        s.text("{\"type\":\"CloseStream\"}");
        assertEquals(List.of(0.5), meter.heard);
        assertEquals(List.of("Metadata"), sink.types());
        assertEquals(ListenSession.NORMAL, sink.closeCode);
        assertTrue(stream().closed());
    }

    @Test
    void anEmptyBinaryMessageClosesTheStreamToo() {
        ListenSession s = open(CLIENT);
        s.binary(ByteBuffer.allocate(0));
        assertEquals(List.of("Metadata"), sink.types());
        assertEquals(ListenSession.NORMAL, sink.closeCode);
    }

    @Test
    void keepAliveDoesNothingAndUnknownMessagesAreSchemaErrors() {
        ListenSession s = open(CLIENT);
        s.text("{\"type\":\"KeepAlive\"}");
        assertEquals(List.of(), sink.types());
        s.text("{\"type\":\"" + "x".repeat(100) + "\"}");
        s.text("not json");
        assertEquals(List.of("Error", "Error"), sink.types());
        assertEquals("SchemaError", sink.messages.get(0).get("variant").asString());
        assertTrue(sink.messages.get(0).get("description").asString().length() < 120);
        assertEquals(-1, sink.closeCode);
    }

    @Test
    void aSchemaErrorEchoesTheMessageCutShort() {
        ListenSession s = open(CLIENT);
        s.text("not json");
        s.text("{\"type\":\"" + "x".repeat(100) + "\"}");
        assertEquals("not json", sink.messages.get(0).get("message").asString());
        assertEquals("{\"type\":\"" + "x".repeat(23) + "…", sink.messages.get(1).get("message").asString());
    }

    @Test
    void theMetadataNamesTheModelOnceAudioWasHeardAsTheResultsDo() {
        ListenSession s = open(CLIENT);
        s.binary(seconds(0.5));
        stream().onFinish(() -> stream().emit(new ListenEvent.Final(text("Done.", 0, 0.4), 0, 0.4, false)));
        s.text("{\"type\":\"CloseStream\"}");
        JsonNode meta = sink.messages.get(1);
        String uuid = meta.get("models").get(0).asString();
        assertEquals(1, meta.get("models").size());
        assertEquals(sink.messages.get(0).get("metadata").get("model_uuid").asString(), uuid);
        assertEquals("whisper", meta.get("model_info").get(uuid).get("name").asString());
        assertEquals(1, meta.get("model_info").size());
    }

    @Test
    void theMetadataOfASessionThatHeardNothingNamesNoModel() {
        ListenSession s = open(CLIENT);
        s.text("{\"type\":\"CloseStream\"}");
        assertFalse(sink.messages.get(0).has("models"));
        assertFalse(sink.messages.get(0).has("model_info"));
    }

    @Test
    void aSchemaErrorCutsTheClientsTypeBetweenCharactersNotInsideOne() {
        ListenSession s = open(CLIENT);
        s.text("{\"type\":\"a" + "\uD834\uDD1E".repeat(20) + "\"}");   // a clef: two chars each
        String description = sink.messages.get(0).get("description").asString();
        // A lone half of a pair is sent as '?' by the socket's UTF-8 encoder.
        assertTrue(description.codePoints().noneMatch(c -> Character.isSurrogate((char) c)), description);
        assertTrue(description.contains("a" + "\uD834\uDD1E".repeat(15) + "…"), description);
    }

    @Test
    void anEngineThatCantStreamClosesTheSocketWithItsReason() {
        engines.failingToListen(new EngineException(EngineException.Reason.UNSUPPORTED,
                "no listen in /srv/models/whisper.bin", "no streaming here", null));
        ListenSession[] opened = new ListenSession[1];
        assertEquals(List.of(), thrownLogged(() -> opened[0] = open(CLIENT)), "the client's to fix: not logged");
        ListenSession s = opened[0];
        assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
        assertEquals("no streaming here", sink.closeReason);
        s.binary(seconds(0.1));
        s.text("{\"type\":\"CloseStream\"}");
        assertEquals(List.of(), sink.types());
    }

    @Test
    void aModelNotLoadedClosesTheSocketInMaunasWordsAndIsNotLogged() {
        engines.failingToListen(new EngineException(EngineException.Reason.NOT_LOADED,
                "/srv/models/whisper.bin is not loaded", "model whisper isn't loaded: load it first", null));
        assertEquals(List.of(), thrownLogged(() -> open(CLIENT)), "the client's to settle: not logged");
        assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
        assertEquals("model whisper isn't loaded: load it first", sink.closeReason);
    }

    @Test
    void anEngineThatFailsToStartClosesWithAFixedReasonNotItsOwnWords() {
        // The engine's message is for the operator and may name files on the server: the client gets a fixed reason.
        EngineException failure = new EngineException(EngineException.Reason.FAILED,
                "can't load /srv/models/whisper.bin", null);
        engines.failingToListen(failure);
        assertEquals(List.of(failure), thrownLogged(() -> open(CLIENT)), "the log has the engine's own words");
        assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
        assertEquals("the model failed; the server's log says why", sink.closeReason);
    }

    @Test
    void aFailedStreamClosesTheSocketWith1011AndTheStream() {
        ListenSession s = open(CLIENT);
        s.binary(seconds(0.1));
        stream().emit(new ListenEvent.Failed(new IllegalStateException("fell behind")));
        assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
        assertEquals("transcription failed; the server's log says why", sink.closeReason);
        assertTrue(stream().closed());
        stream().emit(new ListenEvent.Final(text("late", 0, 1), 0, 1, true));
        assertEquals(List.of(), sink.types());
    }

    @Test
    void theClientLeavingClosesTheStreamAndSilencesIt() {
        ListenSession s = open(CLIENT);
        s.closed();
        assertTrue(stream().closed());
        stream().emit(new ListenEvent.Final(text("late", 0, 1), 0, 1, true));
        assertEquals(List.of(), sink.types());
    }

    private JsonNode latency(String metric) {
        for (JsonNode l : stats.snapshot().get("latency"))
            if (l.get("metric").asString().equals(metric)) return l;
        return null;
    }

    @Test
    void timesEventsAgainstWhenTheirAudioArrived() {
        ListenSession s = open(CLIENT);
        s.binary(seconds(1.0));                    // audio to 1.0 s arrives at t = 0
        clockNanos.set(2_000_000_000L);
        s.binary(seconds(1.0));                    // audio to 2.0 s arrives at t = 2 s
        stream().emit(new ListenEvent.SpeechStarted(0.5));
        clockNanos.set(2_300_000_000L);
        stream().emit(new ListenEvent.Partial("hi", 0.5, 1.5));
        clockNanos.set(2_500_000_000L);
        stream().emit(new ListenEvent.Final(text("Hi.", 0.5, 1.8), 0.5, 1.8, true));
        assertEquals(300, latency("partial_lag").get("ms").get("p50").asDouble(), 1e-6);
        assertEquals(2300, latency("speech_to_first_partial").get("ms").get("p50").asDouble(), 1e-6);
        assertEquals(500, latency("end_of_speech_to_final").get("ms").get("p50").asDouble(), 1e-6);
        assertEquals("whisper", latency("partial_lag").get("model").asString());
    }

    @Test
    void endOfSpeechToFinalIsTimedFromWhereTheSpeechStoppedNotTheEndpoint() {
        ListenSession s = open(CLIENT);
        s.binary(seconds(1.0));                    // audio to 1.0 s arrives at t = 0
        clockNanos.set(1_000_000_000L);
        s.binary(seconds(1.0));                    // audio to 2.0 s arrives at t = 1 s
        stream().emit(new ListenEvent.SpeechStarted(0.2));
        stream().emit(new ListenEvent.SpeechEnded(0.4));   // a pause shorter than the endpointing...
        stream().emit(new ListenEvent.SpeechStarted(0.6));   // ...so speech goes on, and that end doesn't count
        stream().emit(new ListenEvent.SpeechEnded(0.9));   // the speech stops in the first second's audio
        clockNanos.set(1_400_000_000L);
        // the Final ends after the endpointing silence, in the second second's audio
        stream().emit(new ListenEvent.Final(text("Hi there.", 0.2, 1.2), 0.2, 1.2, true));
        assertEquals(1400, latency("end_of_speech_to_final").get("ms").get("p50").asDouble(), 1e-6);
    }

    @Test
    void manyTinyMessagesDontGrowItsArrivalTimesWithoutBound() {
        ListenSession s = open(CLIENT);
        for (int i = 0; i < 100_000; i++) s.binary(ByteBuffer.wrap(new byte[2]));   // one sample each
        assertEquals(100_000, stream().samplesFed());
        assertTrue(s.arrivalsHeld() <= ListenSession.MAX_ARRIVALS, "held " + s.arrivalsHeld());
    }

    @Test
    void overlappingFinalizesEachMarkTheirFinals() {
        ListenSession s = open(CLIENT);
        java.util.concurrent.CompletableFuture<Void> first = new java.util.concurrent.CompletableFuture<>();
        java.util.concurrent.CompletableFuture<Void> second = new java.util.concurrent.CompletableFuture<>();
        java.util.Iterator<java.util.concurrent.CompletableFuture<Void>> finishes = List.of(first, second).iterator();
        stream().finishing(finishes::next);
        s.text("{\"type\":\"Finalize\"}");
        s.text("{\"type\":\"Finalize\"}");
        first.complete(null);
        stream().emit(new ListenEvent.Final(text("Still.", 0, 0.3), 0, 0.3, false));
        assertTrue(sink.messages.get(0).get("from_finalize").asBoolean());
        second.complete(null);
        stream().emit(new ListenEvent.Final(text("Later.", 1, 1.3), 1, 1.3, false));
        assertFalse(sink.messages.get(1).get("from_finalize").asBoolean());
    }

    @Test
    void aStreamThatFailsToFinishClosesWith1011() {
        ListenSession s = open(CLIENT);
        stream().finishing(() -> java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("x")));
        s.text("{\"type\":\"CloseStream\"}");
        assertEquals(List.of(), sink.types());
        assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
        assertTrue(stream().closed());
    }

    @Test
    void aFinalAfterAFinalizeCompletesIsntMarked() {
        // The finish completes within the Finalize's own event: its completion is queued, and runs before the engine's
        // next event, which is queued after it.
        ListenSession s = open(CLIENT);
        s.text("{\"type\":\"Finalize\"}");   // finishes at once
        stream().emit(new ListenEvent.Final(text("Later.", 1, 1.3), 1, 1.3, false));
        assertFalse(sink.messages.get(0).get("from_finalize").asBoolean());
    }

    @Test
    void nothingFollowsTheMetadataThoughABadMessageRacesIt() throws Exception {
        for (int i = 0; i < 200; i++) {
            Recorder r = new Recorder();
            FakeVoiceEngines e = new FakeVoiceEngines(List.of(
                    new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)));
            ListenSession s = new ListenSession(e, "whisper", StreamParams.of(CLIENT), r, CLOCK, stats, clockNanos::get,
                    Runnable::run);
            s.open();
            java.util.concurrent.CompletableFuture<Void> finished = new java.util.concurrent.CompletableFuture<>();
            e.streams().get(0).finishing(() -> finished);
            s.text("{\"type\":\"CloseStream\"}");
            java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
            Thread client = Thread.ofPlatform().start(() -> {
                started.countDown();
                for (int j = 0; j < 200; j++) s.text("not json");
            });
            started.await();
            finished.complete(null);
            client.join();
            List<String> types;
            synchronized (r) {
                types = r.types();
            }
            assertEquals("Metadata", types.get(types.size() - 1), "message " + i + ": " + types);
        }
    }

    @Test
    void anEventTheEngineSendsWithinFeedCountsBeforeTheUtteranceEndCheck() {
        // Words in the audio just fed: the gap since the last word isn't there, though the audio alone would say it is.
        ListenSession s = open(CLIENT);
        s.binary(seconds(1.0));
        stream().emit(new ListenEvent.Final(text("Hi.", 0.5, 0.8), 0.5, 0.8, true));
        stream().onFeed(() -> stream().emit(new ListenEvent.Final(text("Again.", 1.5, 1.85), 1.5, 1.85, true)));
        s.binary(seconds(0.9));   // 1.9 s: 1.1 s past the first word, but not past the second
        assertEquals(List.of("Results", "Results"), sink.types());
    }

    @Test
    void anEngineDeliveringUnderItsOwnLockWhileTheSessionFeedsDoesntDeadlock() {
        ListenSession s = open(CLIENT);
        ReentrantLock engine = new ReentrantLock();
        stream().onFeed(() -> {
            engine.lock();   // as a real engine takes its own lock to buffer audio
            engine.unlock();
        });
        deliverUnderTheEnginesLock(engine, () -> s.binary(seconds(0.1)));
        assertEquals(List.of("Results"), sink.types());
    }

    @Test
    void anEngineDeliveringUnderItsOwnLockWhileTheSessionClosesTheStreamDoesntDeadlock() {
        ListenSession s = open(CLIENT);
        ReentrantLock engine = new ReentrantLock();
        stream().onClose(() -> {
            engine.lock();
            engine.unlock();
        });
        deliverUnderTheEnginesLock(engine, () -> s.text("{\"type\":\"CloseStream\"}"));
        assertEquals(List.of("Metadata"), sink.types());   // the final came after the Metadata: dropped
        assertEquals(ListenSession.NORMAL, sink.closeCode);
    }

    /**
     * Runs {@code client} while the engine, on its own thread, holds its lock and sends a final: the client's message
     * needs that lock. A session that took its own lock for both would wait on the engine as the engine waits on it.
     */
    private void deliverUnderTheEnginesLock(ReentrantLock engine, Runnable client) {
        CountDownLatch held = new CountDownLatch(1);
        Thread delivering = Thread.ofPlatform().start(() -> {
            engine.lock();
            try {
                held.countDown();
                // Once the session's thread waits for the lock, or after a while if it never takes it.
                long giveUp = System.nanoTime() + 5_000_000_000L;
                while (!engine.hasQueuedThreads() && System.nanoTime() < giveUp) Thread.onSpinWait();
                stream().emit(new ListenEvent.Final(text("Hi.", 0, 0.05), 0, 0.05, false));
            } finally {
                engine.unlock();
            }
        });
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            held.await();
            client.run();
            delivering.join();
        });
    }

    @Test
    void anEngineThatThrowsAsTheStreamClosesStillClosesTheSocket() {
        ListenSession s = open(CLIENT);
        stream().onClose(() -> {
            throw new IllegalStateException("engine bug");
        });
        s.text("{\"type\":\"CloseStream\"}");
        assertEquals(List.of("Metadata"), sink.types());
        assertEquals(ListenSession.NORMAL, sink.closeCode);
    }

    @Test
    void anEngineEventThatFailsClosesWith1011RatherThanLeaveTheSocketOpen() {
        ListenSession s = open(CLIENT);
        stream().emit(null);   // an engine's bug: the session can't handle it
        assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
        assertTrue(stream().closed());
        s.binary(seconds(0.1));
        assertEquals(0, stream().samplesFed());
    }

    @Test
    void anEngineEventThatFailsWithinFeedEndsTheSessionBeforeItsUtteranceEndCheck() {
        // The check is queued after the failing event: by then the socket is closed, and nothing may follow.
        ListenSession s = open(CLIENT);
        s.binary(seconds(1.0));
        stream().emit(new ListenEvent.Final(text("Hi.", 0.5, 0.8), 0.5, 0.8, true));
        stream().onFeed(() -> stream().emit(null));
        s.binary(seconds(0.9));   // 1.9 s: 1.1 s past the word, an UtteranceEnd were the session still open
        assertEquals(List.of("Results"), sink.types());
        assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
    }

    @Test
    void aSocketSilentForTenSecondsIsClosedAsDeepgramClosesOne() {
        ListenSession s = open(CLIENT);
        clockNanos.addAndGet(Duration.ofSeconds(9).toNanos());
        s.checkIdle();
        assertEquals(-1, sink.closeCode, "nine seconds is not idle");
        s.text("{\"type\":\"KeepAlive\"}");   // any message counts, as audio does
        clockNanos.addAndGet(Duration.ofSeconds(9).toNanos());
        s.checkIdle();
        assertEquals(-1, sink.closeCode, "a KeepAlive starts the ten seconds again");
        s.binary(seconds(0.1));
        clockNanos.addAndGet(Duration.ofSeconds(10).toNanos());
        s.checkIdle();
        assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
        assertEquals("Deepgram did not receive audio data or a text message within the timeout window. "
                + "See https://dpgr.am/net0001", sink.closeReason);   // Deepgram's own, recorded 2026-12-10
    }

    @Test
    void afterCloseStreamItWaitsOnTheEngineNotTheClient() {
        ListenSession s = open(CLIENT);
        s.text("{\"type\":\"CloseStream\"}");
        clockNanos.addAndGet(Duration.ofSeconds(60).toNanos());
        s.checkIdle();
        assertTrue(sink.closeCode != ListenSession.SERVER_ERROR, "the client is owed the rest of its stream");
    }

    @Test
    void aClientWaitingOnASlowEngineIsntIdle() {
        ListenSession s = open(CLIENT);
        stream().onFeed(() -> clockNanos.addAndGet(Duration.ofSeconds(11).toNanos()));
        s.binary(seconds(0.1));
        s.checkIdle();
        assertEquals(-1, sink.closeCode, "the client can't send its next message until this one is handled");
    }

    @Test
    void aStreamSlowToOpenLeavesTheClientItsTenSeconds() {
        engines.onListen(() -> clockNanos.addAndGet(Duration.ofSeconds(11).toNanos()));
        ListenSession s = open(CLIENT);
        s.checkIdle();
        assertEquals(-1, sink.closeCode, "the client waits on the open before it sends");
    }

    @Test
    void theIdleChecksItSchedulesCloseASilentSocket() {
        Runnable[] check = new Runnable[1];
        long[] every = new long[1];
        ScheduledThreadPoolExecutor idleClock = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> scheduleWithFixedDelay(Runnable r, long first, long delay, TimeUnit unit) {
                check[0] = r;   // run by hand, on the test's clock
                every[0] = unit.toMillis(delay);
                return super.scheduleWithFixedDelay(() -> { }, 1, 1, TimeUnit.HOURS);
            }
        };
        try {
            ListenSession s = new ListenSession(engines, "whisper", StreamParams.of(CLIENT), sink, CLOCK, stats,
                    clockNanos::get, Runnable::run, idleClock);
            s.open();
            assertEquals(1000, every[0], "checked each second, so closed within a second of the ten");
            clockNanos.addAndGet(Duration.ofSeconds(10).toNanos());
            check[0].run();
            assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
            assertTrue(stream().closed());
        } finally {
            idleClock.shutdownNow();
        }
    }

    @Test
    void aClientGoneAsTheIdleChecksStartLeavesNoneRunning() {
        ListenSession[] s = new ListenSession[1];
        ScheduledFuture<?>[] checks = new ScheduledFuture<?>[1];
        ScheduledThreadPoolExecutor idleClock = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> scheduleWithFixedDelay(Runnable r, long first, long every, TimeUnit unit) {
                s[0].closed();   // as Jetty may, from another thread, while the socket's thread opens the session
                return checks[0] = super.scheduleWithFixedDelay(r, first, every, unit);
            }
        };
        try {
            s[0] = new ListenSession(engines, "whisper", StreamParams.of(CLIENT), sink, CLOCK, stats, clockNanos::get,
                    Runnable::run, idleClock);
            s[0].open();
            assertTrue(stream().closed());
            assertTrue(checks[0].isCancelled(), "a check every second for a session that has gone, for ever");
        } finally {
            idleClock.shutdownNow();
        }
    }

    /** The throwables ListenSession's log got while {@code body} ran. */
    private static List<Throwable> thrownLogged(Runnable body) {
        return logged(ListenSession.class, body).stream().map(LogRecord::getThrown).filter(t -> t != null).toList();
    }

    /** The stream summaries Stats logged while {@code body} ran. */
    private static List<String> summariesLogged(Runnable body) {
        return logged(Stats.class, body).stream().map(LogRecord::getMessage)
                .filter(m -> m.startsWith("listen.stream ")).toList();
    }

    /** What {@code source}'s log got while {@code body} ran. */
    private static List<LogRecord> logged(Class<?> source, Runnable body) {
        Logger logger = Logger.getLogger(source.getName());
        List<LogRecord> records = Collections.synchronizedList(new ArrayList<>());
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) { records.add(record); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(handler);
        try {
            body.run();
        } finally {
            logger.removeHandler(handler);
        }
        return List.copyOf(records);
    }

    @Test
    void aClientThatClosesBeforeCloseStreamIsSaidToHaveAndTheAudioNoFinalCoveredIsCounted() {
        // The case that prompted it: the engine still reading when the client closed, so its last audio had no final.
        List<String> summaries = summariesLogged(() -> {
            ListenSession s = open(CLIENT);
            s.binary(seconds(2));
            stream().emit(new ListenEvent.Final(text("Hello.", 0.1, 0.8), 0.1, 0.8, true));
            clockNanos.addAndGet(Duration.ofMillis(2100).toNanos());
            s.closed();
        });
        assertEquals(List.of("listen.stream whisper: 2.0 s of audio over 2100 ms, 1 finals; the client closed before "
                + "CloseStream, with the last 1.2 s of audio not yet in a final"), summaries);
    }

    @Test
    void aStreamWithNoFinalCountsAllItsAudio() {
        List<String> summaries = summariesLogged(() -> {
            ListenSession s = open(CLIENT);
            s.binary(seconds(1));
            s.closed();
        });
        assertEquals(List.of("listen.stream whisper: 1.0 s of audio over 0 ms, 0 finals; the client closed before "
                + "CloseStream, with the last 1.0 s of audio not yet in a final"), summaries);
    }

    @Test
    void aStreamEndedByCloseStreamSaysSoAndNothingOfItsTail() {
        // Finished: the engine read all of it, so audio after the last final was only silence.
        List<String> summaries = summariesLogged(() -> {
            ListenSession s = open(CLIENT);
            s.binary(seconds(2));
            stream().emit(new ListenEvent.Final(text("Hello.", 0.1, 0.8), 0.1, 0.8, true));
            s.text("{\"type\":\"CloseStream\"}");
        });
        assertEquals(List.of("listen.stream whisper: 2.0 s of audio over 0 ms, 1 finals; ended by CloseStream"), summaries);
    }

    @Test
    void aClientThatClosesWhileItsCloseStreamFinishesIsSaidToHave() {
        List<String> summaries = summariesLogged(() -> {
            ListenSession s = open(CLIENT);
            s.binary(seconds(1));
            stream().finishing(java.util.concurrent.CompletableFuture::new);   // still reading
            s.text("{\"type\":\"CloseStream\"}");
            s.closed();
        });
        assertEquals(List.of("listen.stream whisper: 1.0 s of audio over 0 ms, 0 finals; the client closed after "
                + "CloseStream, before its last results, with the last 1.0 s of audio not yet in a final"), summaries);
    }

    @Test
    void aTailShorterThanATenthOfASecondGoesUnmentioned() {
        List<String> summaries = summariesLogged(() -> {
            ListenSession s = open(CLIENT);
            s.binary(seconds(1));
            stream().emit(new ListenEvent.Final(text("Hello.", 0.1, 0.95), 0.1, 0.95, true));
            s.closed();
        });
        assertEquals(List.of("listen.stream whisper: 1.0 s of audio over 0 ms, 1 finals; the client closed before "
                + "CloseStream"), summaries);
    }

    @Test
    void anIdleOrFailedStreamSaysSo() {
        List<String> idle = summariesLogged(() -> {
            ListenSession s = open(CLIENT);
            clockNanos.addAndGet(ListenSession.IDLE.toNanos());
            s.checkIdle();
        });
        assertEquals(List.of("listen.stream whisper: 0.0 s of audio over 10000 ms, 0 finals; closed as idle"), idle);
        List<String> failed = summariesLogged(() -> {
            open(CLIENT);
            engines.streams().getLast().emit(new ListenEvent.Failed(new IllegalStateException("fell behind")));
        });
        assertEquals(List.of("listen.stream whisper: 0.0 s of audio over 0 ms, 0 finals; transcription failed"), failed);
    }

    @Test
    void aStreamThatFailsToFinishSaysSoWithTheAudioNoFinalCovered() {
        List<String> summaries = summariesLogged(() -> {
            ListenSession s = open(CLIENT);
            s.binary(seconds(1));
            stream().finishing(() -> java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("x")));
            s.text("{\"type\":\"CloseStream\"}");
        });
        assertEquals(List.of("listen.stream whisper: 1.0 s of audio over 0 ms, 0 finals; failed to finish, with the "
                + "last 1.0 s of audio not yet in a final"), summaries);
    }

    @Test
    void aStreamThatFailsToOpenSaysSo() {
        engines.failingToListen(new EngineException(EngineException.Reason.NO_ROOM, "no room", null));
        List<String> summaries = summariesLogged(() -> open(CLIENT));
        assertEquals(List.of("listen.stream whisper: 0.0 s of audio over 0 ms, 0 finals; failed to open"), summaries);
    }

    /** {@link #CLIENT}'s parameters, asking for Mauna's lag events too. */
    private static Map<String, List<String>> lagEvents() {
        Map<String, List<String>> q = new HashMap<>(CLIENT);
        q.put("lag_events", List.of("true"));
        return q;
    }

    /** {@link #lagEvents()}, with these parameters too: names and values in turn. */
    private static Map<String, List<String>> lagEvents(String... nameValues) {
        Map<String, List<String>> q = lagEvents();
        for (int i = 0; i < nameValues.length; i += 2) q.put(nameValues[i], List.of(nameValues[i + 1]));
        return q;
    }

    /** The client sends {@code seconds} of audio in real time, a second at a time, as the idle checks run. */
    private void realTime(ListenSession s, int seconds) {
        for (int i = 0; i < seconds; i++) {
            advance(1);
            s.binary(seconds(1));
            s.checkIdle();
        }
    }

    private long lagMessages() {
        return sink.types().stream().filter(t -> t.equals("FallingBehind") || t.equals("CaughtUp")).count();
    }

    private void advance(double seconds) { clockNanos.addAndGet(Math.round(seconds * 1e9)); }

    @Test
    void speechTheEngineHasntReadForThreeSecondsIsSaidToBeFallingBehindThenCaughtUp() {
        List<LogRecord> logged = logged(ListenSession.class, () -> {
            ListenSession s = open(lagEvents());
            s.binary(seconds(0.5));
            stream().emit(new ListenEvent.SpeechStarted(0.2));
            stream().emit(new ListenEvent.Partial("hello", 0.2, 0.5));
            for (int i = 0; i < 3; i++) {   // the client goes on in real time, the engine says nothing
                advance(1);
                s.binary(seconds(1));
                s.checkIdle();
            }
            assertEquals(List.of(), sink.messages.stream().filter(m -> m.get("type").asString().equals("FallingBehind"))
                    .toList(), "not yet: the audio after the partial came under three seconds ago");
            advance(1);
            s.checkIdle();
            JsonNode behind = sink.last();
            assertEquals("FallingBehind", behind.get("type").asString());
            // timed from when the first audio the engine hasn't read came: a second in
            assertEquals(3.0, behind.get("behind_seconds").asDouble(), 1e-9);
            assertTrue(behind.get("message").asString().contains("falling behind"), behind.toString());
            advance(1);
            s.checkIdle();
            assertEquals(1, sink.types().stream().filter("FallingBehind"::equals).count(), "told once");
            // the engine reads the latest audio, which came just now
            s.binary(seconds(0.5));
            stream().emit(new ListenEvent.Partial("hello there how are you", 0.2, 4.0));
            assertEquals("CaughtUp", sink.last().get("type").asString());
        });
        assertTrue(logged.stream().anyMatch(r -> r.getLevel() == java.util.logging.Level.WARNING
                && r.getMessage().contains("3.0 s behind the audio")), logged.toString());
        assertTrue(logged.stream().anyMatch(r -> r.getMessage().contains("caught up")), logged.toString());
    }

    @Test
    void anEventAboutAudioThatCameThreeSecondsAgoIsFallingBehind() {
        ListenSession s = open(lagEvents());
        s.binary(seconds(1));
        advance(3.5);
        stream().emit(new ListenEvent.Final(text("Hello.", 0.1, 0.8), 0.1, 1.0, true));
        assertEquals(List.of("Results", "FallingBehind"), sink.types().subList(sink.types().size() - 2,
                sink.types().size()));
        assertEquals(3.5, sink.last().get("behind_seconds").asDouble(), 1e-9);
    }

    @Test
    void silenceTheEngineHasNothingToSayOfIsntFallingBehind() {
        ListenSession s = open(lagEvents());
        for (int i = 0; i < 8; i++) {
            advance(1);
            s.binary(seconds(1));
            s.checkIdle();
        }
        // after speech too: its final came, and the silence since is the engine's to skip
        stream().emit(new ListenEvent.SpeechStarted(8.1));
        stream().emit(new ListenEvent.SpeechEnded(8.6));
        stream().emit(new ListenEvent.Final(text("Hi.", 8.1, 8.6), 8.1, 9.0, true));
        for (int i = 0; i < 5; i++) {
            advance(1);
            s.binary(seconds(1));
            s.checkIdle();
        }
        assertTrue(sink.types().stream().noneMatch(t -> t.equals("FallingBehind") || t.equals("CaughtUp")),
                sink.types().toString());
    }

    @Test
    void withoutLagEventsTheClientIsToldNothingButTheSummarySaysIt() {
        List<String> summaries = summariesLogged(() -> {
            ListenSession s = open(CLIENT);
            s.binary(seconds(1));
            advance(5);
            stream().emit(new ListenEvent.Final(text("Hello.", 0.1, 0.8), 0.1, 1.0, true));
            assertTrue(sink.types().stream().noneMatch(t -> t.equals("FallingBehind")), sink.types().toString());
            s.closed();
        });
        assertEquals(1, summaries.size(), summaries.toString());
        assertTrue(summaries.get(0).endsWith("; transcription fell behind the audio 1 time, by up to 5.0 s"),
                summaries.get(0));
    }

    @Test
    void longSpeechWithoutInterimResultsIsntFallingBehind() {
        // Without interim results the engine reads speech only once it ends: a long sentence has no events in it.
        ListenSession s = open(lagEvents("interim_results", "false"));
        s.binary(seconds(0.5));
        stream().emit(new ListenEvent.SpeechStarted(0.2));
        realTime(s, 8);
        stream().emit(new ListenEvent.SpeechEnded(8.4));
        stream().emit(new ListenEvent.Final(text("A long sentence.", 0.2, 8.4), 0.2, 8.9, true));
        assertEquals(0, lagMessages(), sink.types().toString());
    }

    @Test
    void aLongEndpointingSilenceIsntFallingBehind() {
        // The turn's final comes once the silence reaches the endpointing time: about audio that came 5 s before.
        ListenSession s = open(lagEvents("endpointing", "5000"));
        s.binary(seconds(1));
        stream().emit(new ListenEvent.SpeechStarted(0.2));
        stream().emit(new ListenEvent.Partial("hello", 0.2, 1.0));
        stream().emit(new ListenEvent.SpeechEnded(0.9));
        realTime(s, 5);
        stream().emit(new ListenEvent.Final(text("Hello.", 0.2, 0.9), 0.2, 1.1, true));
        assertEquals(0, lagMessages(), sink.types().toString());
    }

    @Test
    void aFinalizesFinalForSpeechLongGoneIsntFallingBehind() {
        ListenSession s = open(lagEvents("endpointing", "false"));
        s.binary(seconds(1));
        stream().emit(new ListenEvent.SpeechStarted(0.2));
        stream().emit(new ListenEvent.Partial("hello", 0.2, 1.0));
        stream().emit(new ListenEvent.SpeechEnded(0.9));
        realTime(s, 6);
        stream().onFinish(() -> stream().emit(new ListenEvent.Final(text("Hello.", 0.2, 0.9), 0.2, 1.1, false)));
        s.text("{\"type\":\"Finalize\"}");
        assertEquals(0, lagMessages(), sink.types().toString());
    }

    @Test
    void speechWhoseFinalDoesntComeIsFallingBehind() {
        // The issue's case: 13 s of speech, no interim results, and the GPU busy: the turn's final never comes.
        ListenSession s = open(lagEvents("interim_results", "false", "endpointing", "10"));
        s.binary(seconds(0.5));
        stream().emit(new ListenEvent.SpeechStarted(0.2));
        realTime(s, 13);
        stream().emit(new ListenEvent.SpeechEnded(13.2));
        realTime(s, 2);
        assertEquals(List.of(), sink.types(), "not yet: the silence that ends the turn came under three seconds ago");
        realTime(s, 1);
        assertEquals("FallingBehind", sink.last().get("type").asString());
        assertEquals(3.0, sink.last().get("behind_seconds").asDouble(), 1e-9);
        // its final comes at last; the next speech the engine hears at once
        stream().emit(new ListenEvent.Final(text("Thirteen seconds.", 0.2, 13.2), 0.2, 13.21, true));
        assertEquals(1, lagMessages());
        stream().emit(new ListenEvent.SpeechStarted(16.2));
        assertEquals("CaughtUp", sink.last().get("type").asString());
    }

    @Test
    void aCloseStreamTheEngineDoesntFinishIsFallingBehindAndNothingFollowsTheClose() {
        ListenSession s = open(lagEvents("endpointing", "false"));
        s.binary(seconds(1));
        java.util.concurrent.CompletableFuture<Void> finish = new java.util.concurrent.CompletableFuture<>();
        stream().finishing(() -> finish);
        s.text("{\"type\":\"CloseStream\"}");
        for (int i = 0; i < 4; i++) {
            advance(1);
            s.checkIdle();
        }
        assertEquals(List.of("FallingBehind"), sink.types());
        finish.complete(null);
        // its finish came 4 s after it was asked: late, so not caught up, and the stream ends
        assertEquals(List.of("FallingBehind", "Metadata"), sink.types());
        assertEquals(ListenSession.NORMAL, sink.closeCode);
        advance(5);
        s.checkIdle();
        assertEquals("Metadata", sink.last().get("type").asString(), "nothing after the close");
    }

    @Test
    void eventsInABurstAfterAStallFallBehindOnceThenCatchUp() {
        ListenSession s = open(lagEvents());
        s.binary(seconds(0.5));
        stream().emit(new ListenEvent.SpeechStarted(0.2));
        realTime(s, 3);   // the audio up to 3.5 s came by 3 s, the last of it just now
        advance(0.5);
        stream().emit(new ListenEvent.Partial("one", 0.2, 0.5));   // the stalled engine's backlog, all at once
        stream().emit(new ListenEvent.Partial("one two", 0.2, 1.5));
        stream().emit(new ListenEvent.Partial("one two three", 0.2, 3.5));
        assertEquals(List.of("FallingBehind", "CaughtUp"), sink.types().stream()
                .filter(t -> t.equals("FallingBehind") || t.equals("CaughtUp")).toList());
    }

    @Test
    void aClientSendingFasterThanRealTimeIsBehindOnceTheEngineCantKeepUp() {
        ListenSession s = open(lagEvents());
        stream().emit(new ListenEvent.SpeechStarted(0.2));
        for (int i = 0; i < 10; i++) s.binary(seconds(1));   // ten seconds of audio at once
        stream().emit(new ListenEvent.Partial("one", 0.2, 1.0));
        advance(3);
        s.checkIdle();
        assertEquals("FallingBehind", sink.last().get("type").asString());
    }

    @Test
    void aFinalizeRightAfterSpeechWhoseEndTheEngineGivesAfterItIsntFallingBehind() {
        // The engine gives the speech's end after the Finalize is asked but before it is done: the finish settles the
        // turn in its silence, short of the endpoint, so no endpoint final is owed.
        ListenSession s = open(lagEvents("endpointing", "300"));
        s.binary(seconds(1));
        stream().emit(new ListenEvent.SpeechStarted(0.2));
        stream().emit(new ListenEvent.Partial("hello", 0.2, 0.8));
        java.util.concurrent.CompletableFuture<Void> finish = new java.util.concurrent.CompletableFuture<>();
        stream().finishing(() -> finish);
        s.text("{\"type\":\"Finalize\"}");
        stream().emit(new ListenEvent.SpeechEnded(0.9));
        stream().emit(new ListenEvent.Final(text("Hello.", 0.2, 0.9), 0.2, 1.0, false));
        finish.complete(null);
        realTime(s, 6);
        assertEquals(0, lagMessages(), sink.types().toString());
    }
}
