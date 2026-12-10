package org.liberationdata.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.engine.EngineException;
import org.liberationdata.mauna.engine.FakeVoiceEngines;
import org.liberationdata.mauna.engine.FakeVoiceEngines.FakeStream;
import org.liberationdata.mauna.engine.ListenEvent;
import org.liberationdata.mauna.engine.Transcript;
import org.liberationdata.mauna.engine.VoiceModel;
import org.liberationdata.mauna.http.Reply;
import org.liberationdata.mauna.stats.Stats;
import tools.jackson.databind.JsonNode;

class ListenSessionTest {

    private static final InstantSource CLOCK = InstantSource.fixed(Instant.parse("2026-12-10T00:00:00Z"));

    /** What a session sent. */
    private static final class Recorder implements org.liberationdata.mauna.socket.Sink {
        final List<JsonNode> messages = new ArrayList<>();
        int closeCode = -1;
        String closeReason;

        @Override public synchronized void text(String json) { messages.add(Reply.JSON.readTree(json)); }
        @Override public synchronized void close(int code, String reason) {
            closeCode = code;
            closeReason = reason;
        }

        List<String> types() { return messages.stream().map(m -> m.get("type").asString()).toList(); }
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
        s.audio(b);
        assertEquals(2, stream().samplesFed());
        s.audio(ByteBuffer.wrap(new byte[] {(byte) 0xC0}));   // completes -16384
        assertEquals(3, stream().samplesFed());
        assertEquals(-0.5f, stream().fed().get(1)[0], 1e-4);
    }

    @Test
    void mixesChannelsToMono() {
        Map<String, List<String>> stereo = new java.util.HashMap<>(CLIENT);
        stereo.put("channels", List.of("2"));
        ListenSession s = open(stereo);
        s.audio(ByteBuffer.wrap(new byte[8]));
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
        assertFalse(fin.has("from_finalize"));
    }

    @Test
    void withoutInterimResultsPartialsArentSent() {
        Map<String, List<String>> q = new java.util.HashMap<>(CLIENT);
        q.remove("interim_results");
        open(q);
        stream().emit(new ListenEvent.Partial("hello", 0, 0.5));
        assertEquals(List.of(), sink.types());
        assertFalse(stream().options.interim());
    }

    @Test
    void utteranceEndComesOnceTheAudioRunsUtteranceEndMsPastTheLastWord() {
        ListenSession s = open(CLIENT);
        s.audio(seconds(1.0));
        stream().emit(new ListenEvent.Final(text("Hi.", 0.5, 0.8), 0.5, 0.8, true));
        s.audio(seconds(0.5));   // 1.5 s fed: 0.7 s past the word
        assertEquals(List.of("Results"), sink.types());
        s.audio(seconds(0.4));   // 1.9 s: 1.1 s past
        assertEquals(List.of("Results", "UtteranceEnd"), sink.types());
        assertEquals(0.8, sink.messages.get(1).get("last_word_end").asDouble(), 1e-9);
        s.audio(seconds(2));     // no word since: no second one
        assertEquals(2, sink.messages.size());
    }

    @Test
    void speechStartedOnlyWithVadEvents() {
        open(CLIENT);
        stream().emit(new ListenEvent.SpeechStarted(0.2));
        assertEquals(List.of(), sink.types());
        sink.messages.clear();
        Map<String, List<String>> q = new java.util.HashMap<>(CLIENT);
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
        s.control("{\"type\":\"Finalize\"}");
        assertTrue(sink.messages.get(0).get("from_finalize").asBoolean());
        stream().emit(new ListenEvent.Final(text("Later.", 1, 1.3), 1, 1.3, true));
        assertFalse(sink.messages.get(1).has("from_finalize"));
        assertEquals(-1, sink.closeCode);
    }

    @Test
    void closeStreamFinishesThenSendsMetadataAndCloses() {
        ListenSession s = open(CLIENT);
        s.audio(seconds(0.5));
        stream().onFinish(() -> stream().emit(new ListenEvent.Final(text("Done.", 0, 0.4), 0, 0.4, false)));
        s.control("{\"type\":\"CloseStream\"}");
        assertEquals(List.of("Results", "Metadata"), sink.types());
        JsonNode meta = sink.messages.get(1);
        assertEquals(0.5, meta.get("duration").asDouble(), 1e-9);
        assertEquals(1, meta.get("channels").asInt());
        assertEquals(s.requestId(), meta.get("request_id").asString());
        assertEquals("2026-12-10T00:00:00Z", meta.get("created").asString());
        assertEquals(64, meta.get("sha256").asString().length());
        assertEquals(ListenSession.NORMAL, sink.closeCode);
        assertTrue(stream().closed());
        s.audio(seconds(0.1));   // after the close: ignored
        assertEquals(1, stream().fed().size());
    }

    /** What a meter was told. */
    private static final class Counted implements org.liberationdata.mauna.usage.Usage.Meter {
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
        s.audio(seconds(0.5));
        s.audio(seconds(0.25));
        s.control("{\"type\":\"CloseStream\"}");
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
        s.audio(seconds(0.5));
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
        s.audio(seconds(1));
        s.closed();
        s.closed();
        assertEquals(List.of(1.0), meter.heard);
    }

    @Test
    void anEmptyBinaryMessageClosesTheStreamToo() {
        ListenSession s = open(CLIENT);
        s.audio(ByteBuffer.allocate(0));
        assertEquals(List.of("Metadata"), sink.types());
        assertEquals(ListenSession.NORMAL, sink.closeCode);
    }

    @Test
    void keepAliveDoesNothingAndUnknownMessagesAreSchemaErrors() {
        ListenSession s = open(CLIENT);
        s.control("{\"type\":\"KeepAlive\"}");
        assertEquals(List.of(), sink.types());
        s.control("{\"type\":\"" + "x".repeat(100) + "\"}");
        s.control("not json");
        assertEquals(List.of("Error", "Error"), sink.types());
        assertEquals("SchemaError", sink.messages.get(0).get("variant").asString());
        assertTrue(sink.messages.get(0).get("description").asString().length() < 120);
        assertEquals(-1, sink.closeCode);
    }

    @Test
    void aSchemaErrorCutsTheClientsTypeBetweenCharactersNotInsideOne() {
        ListenSession s = open(CLIENT);
        s.control("{\"type\":\"a" + "\uD834\uDD1E".repeat(20) + "\"}");   // a clef: two chars each
        String description = sink.messages.get(0).get("description").asString();
        // A lone half of a pair is sent as '?' by the socket's UTF-8 encoder.
        assertTrue(description.codePoints().noneMatch(c -> Character.isSurrogate((char) c)), description);
        assertTrue(description.contains("a" + "\uD834\uDD1E".repeat(15) + "…"), description);
    }

    @Test
    void anEngineThatCantStreamClosesTheSocketWithItsReason() {
        engines.failingToListen(new EngineException(EngineException.Reason.UNSUPPORTED, "no streaming here", null));
        ListenSession s = open(CLIENT);
        assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
        assertEquals("no streaming here", sink.closeReason);
        s.audio(seconds(0.1));
        s.control("{\"type\":\"CloseStream\"}");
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
        s.audio(seconds(1.0));                    // audio to 1.0 s arrives at t = 0
        clockNanos.set(2_000_000_000L);
        s.audio(seconds(1.0));                    // audio to 2.0 s arrives at t = 2 s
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
    void manyTinyMessagesDontGrowItsArrivalTimesWithoutBound() {
        ListenSession s = open(CLIENT);
        for (int i = 0; i < 100_000; i++) s.audio(ByteBuffer.wrap(new byte[2]));   // one sample each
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
        s.control("{\"type\":\"Finalize\"}");
        s.control("{\"type\":\"Finalize\"}");
        first.complete(null);
        stream().emit(new ListenEvent.Final(text("Still.", 0, 0.3), 0, 0.3, false));
        assertTrue(sink.messages.get(0).get("from_finalize").asBoolean());
        second.complete(null);
        stream().emit(new ListenEvent.Final(text("Later.", 1, 1.3), 1, 1.3, false));
        assertFalse(sink.messages.get(1).has("from_finalize"));
    }

    @Test
    void aStreamThatFailsToFinishClosesWith1011() {
        ListenSession s = open(CLIENT);
        stream().finishing(() -> java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("x")));
        s.control("{\"type\":\"CloseStream\"}");
        assertEquals(List.of(), sink.types());
        assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
        assertTrue(stream().closed());
    }
    @Test
    void aFinalAfterAFinalizeCompletesIsntMarkedThoughItsCompletionHasntRun() {
        List<Runnable> later = new ArrayList<>();   // a completion still waiting for its thread
        ListenSession s = new ListenSession(engines, "whisper", StreamParams.of(CLIENT), sink, CLOCK, stats,
                clockNanos::get, later::add);
        s.open();
        s.control("{\"type\":\"Finalize\"}");   // finishes at once
        stream().emit(new ListenEvent.Final(text("Later.", 1, 1.3), 1, 1.3, false));
        assertFalse(sink.messages.get(0).has("from_finalize"));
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
            s.control("{\"type\":\"CloseStream\"}");
            java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
            Thread client = Thread.ofPlatform().start(() -> {
                started.countDown();
                for (int j = 0; j < 200; j++) s.control("not json");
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
}
