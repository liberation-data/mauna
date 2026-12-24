package org.fornax4j.mauna.speak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.fornax4j.mauna.engine.Audio;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.FakeVoiceEngines;
import org.fornax4j.mauna.engine.FakeVoiceEngines.FakeSpeech;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.socket.Sink;
import org.fornax4j.mauna.stats.Stats;
import tools.jackson.databind.JsonNode;

class SpeakSessionTest {

    /** What a session sent: JSON, audio byte counts, and its close. */
    private static class Recorder implements Sink {
        final List<Object> sent = new ArrayList<>();
        int closeCode = -1;
        String closeReason;

        @Override public synchronized void text(String json) { sent.add(Reply.JSON.readTree(json)); notifyAll(); }
        /** Set to hold writes back, as a client that stops reading does. */
        volatile CompletableFuture<Void> writes = CompletableFuture.completedFuture(null);

        @Override public synchronized CompletableFuture<Void> binary(ByteBuffer audio) {
            sent.add(audio.remaining());
            notifyAll();
            return writes;
        }
        @Override public synchronized void close(int code, String reason) {
            closeCode = code;
            closeReason = reason;
            notifyAll();
        }

        synchronized List<String> kinds() {
            return sent.stream().map(o -> o instanceof JsonNode j ? j.get("type").asString() : "audio").toList();
        }

        /** Waits until {@code n} messages are in, as a finish's completion runs on its own thread. */
        synchronized void await(int n) throws InterruptedException {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (sent.size() < n && closeCode < 0 && System.nanoTime() < until) wait(100);
        }

        synchronized void awaitClose() throws InterruptedException {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (closeCode < 0 && System.nanoTime() < until) wait(100);
        }
    }

    private final FakeVoiceEngines engines = new FakeVoiceEngines(
            List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true))).scriptingSpeech();
    private final Recorder sink = new Recorder();
    private final Stats stats = new Stats();
    private final AtomicLong nanos = new AtomicLong();

    private SpeakSession open() {
        SpeakSession s = new SpeakSession(engines, "kokoro", "af_heart",
                SpeakParams.of(Map.of("encoding", List.of("linear16"), "sample_rate", List.of("24000"))), sink, stats,
                nanos::get, Runnable::run);
        s.open();
        return s;
    }

    private static Audio audio(int samples) { return new Audio(new float[samples], 24000); }

    private static String speak(String text) { return "{\"type\":\"Speak\",\"text\":" + Reply.JSON.writeValueAsString(text) + "}"; }

    private FakeSpeech speech(int i) throws InterruptedException {
        for (int t = 0; t < 500 && engines.speeches().size() <= i; t++) Thread.sleep(10);
        return engines.speeches().get(i);
    }

    @Test
    void opensWithMetadata() {
        open();
        JsonNode m = (JsonNode) sink.sent.get(0);
        assertEquals("Metadata", m.get("type").asString());
        assertEquals("kokoro", m.get("model_name").asString());
        assertEquals(36, m.get("model_uuid").asString().length());
    }

    @Test
    void aFlushSpeaksWhatGatheredThenSaysFlushed() throws Exception {
        SpeakSession s = open();
        s.text(speak("Hello "));
        s.text(speak("there."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech sp = speech(0);
        assertEquals("Hello there.", sp.text);
        nanos.set(150_000_000);
        sp.chunk(audio(2400));
        sp.chunk(audio(1200));
        sp.done();
        sink.await(4);
        assertEquals(List.of("Metadata", "audio", "audio", "Flushed"), sink.kinds());
        assertEquals(4800, sink.sent.get(1));   // 2400 samples as 16-bit
        assertEquals(0, ((JsonNode) sink.sent.get(3)).get("sequence_id").asInt());
        JsonNode first = stats.snapshot().get("latency").get(0);
        assertEquals("first_audio", first.get("metric").asString());
        assertEquals(150, first.get("ms").get("p50").asDouble(), 1e-6);
        assertEquals("speak", stats.snapshot().get("stats").get(0).get("kind").asString());
    }

    @Test
    void flushesAreSpokenInOrderAndAnEmptyOneIsStillAnswered() throws Exception {
        SpeakSession s = open();
        s.text(speak("One."));
        s.text("{\"type\":\"Flush\"}");
        s.text("{\"type\":\"Flush\"}");   // nothing to say
        s.text(speak("Two."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech one = speech(0);
        assertEquals(1, engines.speeches().size());   // the second waits for the first
        one.chunk(audio(10));
        one.done();
        FakeSpeech two = speech(1);
        assertEquals("Two.", two.text);
        two.done();
        sink.await(5);
        List<Integer> flushed = sink.sent.stream().filter(o -> o instanceof JsonNode j && j.get("type").asString()
                .equals("Flushed")).map(o -> ((JsonNode) o).get("sequence_id").asInt()).toList();
        assertEquals(List.of(0, 1, 2), flushed);
    }

    @Test
    void theNextFlushWaitsUntilTheAudioBeforeItIsWritten() throws Exception {
        SpeakSession s = open();
        CompletableFuture<Void> held = new CompletableFuture<>();
        sink.writes = held;
        s.text(speak("One."));
        s.text("{\"type\":\"Flush\"}");
        s.text(speak("Two."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech one = speech(0);
        one.chunk(audio(10));
        one.done();
        Thread.sleep(200);
        assertEquals(1, engines.speeches().size());   // a client not reading holds the speaking back
        assertEquals(List.of("Metadata", "audio"), sink.kinds());
        held.complete(null);
        speech(1).done();
        sink.await(4);
        assertEquals(List.of("Metadata", "audio", "Flushed", "Flushed"), sink.kinds());
    }

    @Test
    void aSlowReaderCountsInTheFlushsTotalButNotInTheEngineTime() throws Exception {
        SpeakSession s = open();
        CompletableFuture<Void> held = new CompletableFuture<>();
        sink.writes = held;
        s.text(speak("One."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech one = speech(0);
        one.chunk(audio(24000));
        nanos.set(100_000_000);
        one.done();
        Thread.sleep(200);   // the call's end is seen while the audio is still unwritten
        nanos.set(900_000_000);
        held.complete(null);
        sink.await(3);
        JsonNode speak = stats.snapshot().get("stats").get(0);
        assertEquals(900, speak.get("total_ms").get("p50").asDouble(), 1e-6);
        assertEquals(100, speak.get("engine_ms").get("p50").asDouble(), 1e-6);
        assertEquals(0.1, speak.get("rtf").get("p50").asDouble(), 1e-6);
    }

    @Test
    void theNextFlushsTimesStartOnceTheAudioBeforeItIsWritten() throws Exception {
        SpeakSession s = open();
        CompletableFuture<Void> held = new CompletableFuture<>();
        sink.writes = held;
        s.text(speak("One."));
        s.text("{\"type\":\"Flush\"}");
        s.text(speak("Two."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech one = speech(0);
        one.chunk(audio(24000));
        one.done();
        Thread.sleep(200);
        nanos.set(900_000_000);   // the first flush's reader was slow: none of that is the second's
        sink.writes = CompletableFuture.completedFuture(null);
        held.complete(null);
        FakeSpeech two = speech(1);
        nanos.set(1_000_000_000);
        two.chunk(audio(24000));
        two.done();
        sink.await(5);
        JsonNode firstAudio = stats.snapshot().get("latency").get(0).get("ms");
        assertEquals(100, firstAudio.get("p95").asDouble(), 1e-6);   // the first flush's is 0
        // The first flush's total is 900, the second's 100: the lower is the p50.
        assertEquals(100, stats.snapshot().get("stats").get(0).get("total_ms").get("p50").asDouble(), 1e-6);
    }

    @Test
    void closeWhileAudioIsUnwrittenSpeaksWhatIsLeftThenCloses() throws Exception {
        // As Deepgram does (golden speak-close-flush.jsonl): the audio, each Flushed, and only then the close.
        SpeakSession s = open();
        CompletableFuture<Void> held = new CompletableFuture<>();
        sink.writes = held;
        s.text(speak("One."));
        s.text("{\"type\":\"Flush\"}");
        s.text(speak("Two."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech one = speech(0);
        one.chunk(audio(10));
        one.done();
        Thread.sleep(100);
        s.text("{\"type\":\"Close\"}");
        assertEquals(-1, sink.closeCode, "not while audio waits to be written");
        sink.writes = CompletableFuture.completedFuture(null);
        held.complete(null);
        FakeSpeech two = speech(1);
        assertEquals("Two.", two.text);
        two.chunk(audio(10));
        assertEquals(-1, sink.closeCode, "not while a flush is spoken");
        two.done();
        sink.awaitClose();
        assertEquals(List.of("Metadata", "audio", "Flushed", "audio", "Flushed"), sink.kinds());
        assertEquals(1, ((JsonNode) sink.sent.get(4)).get("sequence_id").asInt());
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
    }

    @Test
    void closeSpeaksTextNeverFlushedWithNoFlushed() throws Exception {
        // As Deepgram does (golden speak-close.jsonl): Speak then Close, and the text is spoken; no Flushed, as none
        // was asked for.
        Counted meter = new Counted();
        SpeakSession s = open(meter);
        s.text(speak("Said, "));
        s.text(speak("never flushed."));
        s.text("{\"type\":\"Close\"}");
        FakeSpeech sp = speech(0);
        assertEquals("Said, never flushed.", sp.text);
        sp.chunk(audio(10));
        sp.done();
        sink.awaitClose();
        assertEquals(List.of("Metadata", "audio"), sink.kinds());
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
        assertEquals(List.of(20L), meter.spoke, "spoken, so counted");
    }

    @Test
    void closeWithNothingLeftClosesAtOnce() {
        SpeakSession s = open();
        s.text(speak("   "));
        s.text("{\"type\":\"Close\"}");
        assertEquals(List.of("Metadata"), sink.kinds());
        assertEquals(0, engines.speeches().size());
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
    }

    @Test
    void afterCloseWhatTheClientSendsIsIgnored() throws Exception {
        SpeakSession s = open();
        s.text(speak("Hi."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech sp = speech(0);
        s.text("{\"type\":\"Close\"}");
        s.text(speak("More."));
        s.text("{\"type\":\"Flush\"}");
        s.text("{\"type\":\"Clear\"}");
        s.text("not JSON");
        s.binary(ByteBuffer.allocate(4));
        s.text("{\"type\":\"Close\"}");
        assertTrue(!sp.future.isCancelled(), "a Clear after Close doesn't stop it");
        sp.done();
        sink.awaitClose();
        assertEquals(List.of("Metadata", "Flushed"), sink.kinds());
        assertEquals(1, engines.speeches().size());
    }

    @Test
    void closeAfterAClearWaitsForTheClearedAudiosWriteThenCloses() throws Exception {
        SpeakSession s = open();
        CompletableFuture<Void> held = new CompletableFuture<>();
        sink.writes = held;
        s.text(speak("One."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech one = speech(0);
        one.chunk(audio(10));
        one.done();
        s.text(speak("Two."));
        s.text("{\"type\":\"Flush\"}");
        s.text("{\"type\":\"Clear\"}");
        s.text("{\"type\":\"Close\"}");
        assertEquals(-1, sink.closeCode, "not while the audio sent before the Clear waits to be written");
        held.complete(null);
        sink.awaitClose();
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
        assertEquals(List.of("Metadata", "audio", "Cleared"), sink.kinds());
        assertEquals(1, engines.speeches().size(), "the cleared flush isn't spoken");
    }

    @Test
    void closeWhileTheLastFlushsAudioIsUnwrittenWaitsForItThenSaysFlushedAndCloses() throws Exception {
        SpeakSession s = open();
        CompletableFuture<Void> held = new CompletableFuture<>();
        sink.writes = held;
        s.text(speak("Hi."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech sp = speech(0);
        sp.chunk(audio(10));
        sp.done();
        s.text("{\"type\":\"Close\"}");
        assertEquals(List.of("Metadata", "audio"), sink.kinds(), "no Flushed before its audio is written");
        assertEquals(-1, sink.closeCode);
        held.complete(null);
        sink.awaitClose();
        assertEquals(List.of("Metadata", "audio", "Flushed"), sink.kinds());
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
    }

    @Test
    void anEngineFailureWhileClosingClosesWith1011NotTheDrainsNormalClose() throws Exception {
        Counted meter = new Counted();
        SpeakSession s = open(meter);
        s.text(speak("Never flushed."));
        s.text("{\"type\":\"Close\"}");
        speech(0).future.completeExceptionally(new EngineException(EngineException.Reason.NO_ROOM, "no room", null));
        sink.awaitClose();
        assertEquals(SpeakSession.SERVER_ERROR, sink.closeCode);
        assertEquals("no room for the model now; try again later", sink.closeReason);
        assertEquals(List.of("Metadata"), sink.kinds());
        assertEquals(List.of(), meter.spoke, "not spoken, so not counted");
        assertEquals(1, stats.snapshot().get("stats").get(0).get("failed").asInt());
    }

    /**
     * The server Mauna runs in refusing a later flush's call, part-way through the socket: closed with 1011 in Mauna's
     * fixed words, never the gate's, after the speech already sent (mauna#66).
     */
    @Test
    void aFlushTheServerRefusesPartWayClosesTheSocketInMaunasWords() throws Exception {
        SpeakSession s = open(new Counted());
        s.text(speak("One."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(audio(2400));
        speech(0).done();
        sink.await(3);
        s.text(speak("Two."));
        s.text("{\"type\":\"Flush\"}");
        speech(1).future.completeExceptionally(new EngineException(EngineException.Reason.REFUSED,
                "/srv/models/kokoro.onnx isn't the file decided on", null));
        sink.awaitClose();
        assertEquals(SpeakSession.SERVER_ERROR, sink.closeCode);
        assertEquals("the server refused this request", sink.closeReason);
        assertEquals(List.of("Metadata", "audio", "Flushed"), sink.kinds());
    }

    @Test
    void aModelNotLoadedClosesTheSocketInMaunasWords() throws Exception {
        SpeakSession s = open(new Counted());
        s.text(speak("Hello."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).future.completeExceptionally(new EngineException(EngineException.Reason.NOT_LOADED,
                "/srv/models/kokoro.gguf is not loaded", "model kokoro isn't loaded: load it first", null));
        sink.awaitClose();
        assertEquals(SpeakSession.SERVER_ERROR, sink.closeCode);
        assertEquals("model kokoro isn't loaded: load it first", sink.closeReason);
    }

    @Test
    void textSpokenOnCloseIsInTheStatsAsAFlushIs() throws Exception {
        SpeakSession s = open();
        s.text(speak("Never flushed."));
        s.text("{\"type\":\"Close\"}");
        FakeSpeech sp = speech(0);
        sp.chunk(audio(24000));
        sp.done();
        sink.awaitClose();
        JsonNode speak = stats.snapshot().get("stats").get(0);
        assertEquals(1, speak.get("requests").asInt());
        assertEquals(0, speak.get("failed").asInt());
        assertEquals(1.0, speak.get("audio_seconds").asDouble(), 1e-6);
    }

    @Test
    void aClientThatGoesAwayWhileClosingStopsTheSpeaking() throws Exception {
        SpeakSession s = open();
        s.text(speak("Hi."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech sp = speech(0);
        s.text("{\"type\":\"Close\"}");
        s.closed();
        assertTrue(sp.future.isCancelled());
        sp.done();
        assertEquals(List.of("Metadata"), sink.kinds());
        assertEquals(-1, sink.closeCode, "gone already: nothing to close");
    }

    @Test
    void aFlushArrivingWhileAudioIsUnwrittenWaitsToo() throws Exception {
        SpeakSession s = open();
        CompletableFuture<Void> held = new CompletableFuture<>();
        sink.writes = held;
        s.text(speak("One."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech one = speech(0);
        one.chunk(audio(10));
        one.done();
        Thread.sleep(100);
        s.text(speak("Two."));
        s.text("{\"type\":\"Flush\"}");   // must not start speaking past the unwritten audio
        Thread.sleep(100);
        assertEquals(1, engines.speeches().size());
        held.complete(null);
        speech(1).done();
        sink.await(4);
        assertEquals(List.of("Metadata", "audio", "Flushed", "Flushed"), sink.kinds());
    }

    @Test
    void aClearWhileAudioIsUnwrittenLetsTheNextFlushSpeakOnceItIsWritten() throws Exception {
        SpeakSession s = open();
        CompletableFuture<Void> held = new CompletableFuture<>();
        sink.writes = held;   // not written: the client stopped reading, then cleared
        s.text(speak("One."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech one = speech(0);
        one.chunk(audio(10));
        one.done();
        Thread.sleep(100);
        s.text("{\"type\":\"Clear\"}");
        s.text(speak("Two."));
        s.text("{\"type\":\"Flush\"}");
        // A Clear doesn't lift the wait: a client looping Speak, Flush, Clear without reading can't pile audio up.
        assertEquals(1, engines.speeches().size());
        assertEquals("Cleared", sink.kinds().getLast());
        held.complete(null);
        assertEquals("Two.", speech(1).text);
    }

    @Test
    void clearingAndFlushingWithoutReadingWaitsOnceForTheSameWrite() throws Exception {
        SpeakSession s = open();
        CompletableFuture<Void> held = new CompletableFuture<>();
        sink.writes = held;
        s.text(speak("One."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech one = speech(0);
        one.chunk(audio(10));
        one.done();
        for (int i = 0; i < 100; i++) {
            s.text(speak("Again."));
            s.text("{\"type\":\"Flush\"}");
            s.text("{\"type\":\"Clear\"}");
        }
        assertEquals(1, held.getNumberOfDependents());
        s.text(speak("Last."));
        s.text("{\"type\":\"Flush\"}");
        held.complete(null);
        assertEquals("Last.", speech(1).text);
    }

    @Test
    void clearDropsWhatWaitsAndStopsWhatIsSpoken() throws Exception {
        SpeakSession s = open();
        s.text(speak("A long one."));
        s.text("{\"type\":\"Flush\"}");
        s.text(speak("Next."));
        s.text("{\"type\":\"Flush\"}");
        s.text(speak("Unflushed."));
        FakeSpeech sp = speech(0);
        s.text("{\"type\":\"Clear\"}");
        assertTrue(sp.future.isCancelled());
        sp.chunk(audio(10));   // too late: dropped
        assertEquals(List.of("Metadata", "Cleared"), sink.kinds());
        assertEquals(1, ((JsonNode) sink.sent.get(1)).get("sequence_id").asInt());
        s.text(speak("After."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech after = speech(1);
        assertEquals("After.", after.text);
        after.done();
        sink.await(3);
        assertEquals(2, ((JsonNode) sink.sent.get(2)).get("sequence_id").asInt());
    }

    /** Characters a meter was told were spoken. */
    private static final class Counted implements org.fornax4j.mauna.usage.Usage.Meter {
        final List<Long> spoke = new ArrayList<>();
        int served;

        @Override public synchronized void served() { served++; }
        @Override public void heard(double seconds) { throw new AssertionError("a speak session hears nothing"); }
        @Override public synchronized void spoke(long characters) { spoke.add(characters); }
    }

    private SpeakSession open(Counted meter) {
        SpeakSession s = new SpeakSession(engines, "kokoro", "af_heart",
                SpeakParams.of(Map.of("encoding", List.of("linear16"), "sample_rate", List.of("24000"))), sink, stats,
                nanos::get, Runnable::run, meter);
        s.open();
        return s;
    }

    @Test
    void eachFlushSpokenIsMeteredButOneClearedOrClosedIsnt() throws Exception {
        Counted meter = new Counted();
        SpeakSession s = open(meter);
        s.text(speak("Hello."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).done();
        sink.await(2);
        assertEquals(List.of(6L), meter.spoke);
        s.text(speak("Cleared before it ends."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech cleared = speech(1);
        s.text("{\"type\":\"Clear\"}");
        cleared.done();
        s.text(speak("Closed before it ends."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech closed = speech(2);
        s.closed();
        closed.done();
        assertEquals(List.of(6L), meter.spoke);
        assertEquals(1, meter.served, "served once, as it opened");
    }

    @Test
    void charactersAreCountedAsCharactersNotUtf16Units() throws Exception {
        Counted meter = new Counted();
        SpeakSession s = open(meter);
        s.text(speak("\uD83D\uDE00".repeat(SpeakSession.MAX_SPEAK_CHARS)));   // each one character, two UTF-16 units
        s.text("{\"type\":\"Flush\"}");
        speech(0).done();
        sink.await(2);
        assertEquals(List.of("Metadata", "Flushed"), sink.kinds().stream().filter(k -> !k.equals("audio")).toList());
        assertEquals(List.of((long) SpeakSession.MAX_SPEAK_CHARS), meter.spoke);
    }

    @Test
    void anEngineFailureClosesWith1011AndAFixedReasonNotItsOwnWords() throws Exception {
        // The engine's message is for the operator and may name files on the server: the client gets a fixed reason.
        SpeakSession s = open();
        s.text(speak("Hi."));
        s.text("{\"type\":\"Flush\"}");
        EngineException failure = new EngineException(EngineException.Reason.FAILED,
                "can't load /srv/models/kokoro.onnx", null);
        assertEquals(List.of(failure), thrownLogged(() -> {
            speech(0).future.completeExceptionally(failure);
            sink.awaitClose();
        }), "the log has the engine's own words");
        assertEquals(SpeakSession.SERVER_ERROR, sink.closeCode);
        assertEquals("the model failed; the server's log says why", sink.closeReason);
    }

    @Test
    void aFailureThatIsTheClientsToFixClosesWithItsReason() throws Exception {
        SpeakSession s = open();
        s.text(speak("Hi."));
        s.text("{\"type\":\"Flush\"}");
        assertEquals(List.of(), thrownLogged(() -> {
            speech(0).future.completeExceptionally(new EngineException(EngineException.Reason.BAD_REQUEST,
                    "no voice af_nobody in /srv/models/kokoro.onnx", "no voice af_nobody", null));
            sink.awaitClose();
        }), "the client's to fix: not logged");
        assertEquals(SpeakSession.SERVER_ERROR, sink.closeCode);
        assertEquals("no voice af_nobody", sink.closeReason);
    }

    @Test
    void anEngineThatSpeaksAtAnotherRateThanAskedClosesWith1011() throws Exception {
        SpeakSession s = open();
        s.text(speak("Hi."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(new Audio(new float[10], 22050));   // played at 24 kHz it would be the wrong pitch
        assertEquals(SpeakSession.SERVER_ERROR, sink.closeCode);
        assertTrue(sink.closeReason.contains("22050 Hz"), sink.closeReason);
    }

    @Test
    void aChunkAtAnotherRateAfterAGoodOneClosesWith1011AndStopsTheSpeech() throws Exception {
        SpeakSession s = open();
        s.text(speak("One. Two."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech sp = speech(0);
        sp.chunk(audio(2400));
        sp.chunk(new Audio(new float[10], 22050));
        assertEquals(SpeakSession.SERVER_ERROR, sink.closeCode);
        assertTrue(sink.closeReason.contains("22050 Hz"), sink.closeReason);
        assertTrue(sp.future.isCancelled(), "the engine's call goes on");
        assertEquals(List.of("Metadata", "audio"), sink.kinds());
        assertEquals(1, stats.snapshot().get("stats").get(0).get("failed").asInt());
    }

    @Test
    void aStreamedFlushsAudioIsSummedOverItsChunksAndItsFirstAudioTimedOnce() throws Exception {
        SpeakSession s = open();
        s.text(speak("One. Two."));
        s.text("{\"type\":\"Flush\"}");
        FakeSpeech sp = speech(0);
        nanos.set(100_000_000);
        sp.chunk(audio(12000));
        nanos.set(300_000_000);
        sp.chunk(audio(12000));
        nanos.set(400_000_000);
        sp.done();
        sink.await(4);
        assertEquals(List.of("Metadata", "audio", "audio", "Flushed"), sink.kinds());
        JsonNode firstAudio = stats.snapshot().get("latency").get(0);
        assertEquals(1, firstAudio.get("count").asInt());
        assertEquals(100, firstAudio.get("ms").get("p50").asDouble(), 1e-6);
        JsonNode speak = stats.snapshot().get("stats").get(0);
        assertEquals(1.0, speak.get("audio_seconds").asDouble(), 1e-6);
        assertEquals(400, speak.get("engine_ms").get("p50").asDouble(), 1e-6);
        assertEquals(0.4, speak.get("rtf").get("p50").asDouble(), 1e-6);
    }

    @Test
    void theRateAskedForIsTheRateTheEngineIsAskedFor() throws Exception {
        SpeakSession s = new SpeakSession(engines, "kokoro", "af_heart",
                SpeakParams.of(Map.of("encoding", List.of("linear16"), "sample_rate", List.of("16000"))), sink, stats,
                nanos::get, Runnable::run);
        s.open();
        s.text(speak("Hi."));
        s.text("{\"type\":\"Flush\"}");
        assertEquals(List.of(16000), engines.rates());
    }

    @Test
    void badMessagesAreWarnings() {
        SpeakSession s = open();
        s.text("nope");
        s.text("{\"type\":\"Shout\"}");
        s.text("{\"type\":\"Speak\",\"text\":5}");
        s.text(speak("x".repeat(SpeakSession.MAX_SPEAK_CHARS + 1)));
        s.binary(ByteBuffer.allocate(4));
        assertEquals(List.of("Metadata", "Warning", "Warning", "Warning", "Warning", "Warning"), sink.kinds());
        assertEquals(-1, sink.closeCode);
    }

    @Test
    void unflushedTextIsCapped() {
        SpeakSession s = open();
        String chunk = "x".repeat(SpeakSession.MAX_SPEAK_CHARS);
        for (int i = 0; i <= SpeakSession.MAX_PENDING_CHARS / SpeakSession.MAX_SPEAK_CHARS; i++) s.text(speak(chunk));
        assertEquals("Warning", sink.kinds().getLast());
    }

    @Test
    void textFlushedButWaitingBehindSpeechIsCappedToo() throws Exception {
        SpeakSession s = open();
        s.text(speak("First."));
        s.text("{\"type\":\"Flush\"}");
        speech(0);   // never finishes, so every later flush waits
        String chunk = "x".repeat(SpeakSession.MAX_SPEAK_CHARS);
        for (int i = 0; i <= SpeakSession.MAX_PENDING_CHARS / SpeakSession.MAX_SPEAK_CHARS; i++) {
            s.text(speak(chunk));
            s.text("{\"type\":\"Flush\"}");
        }
        assertTrue(sink.kinds().contains("Warning"), sink.kinds().toString());
    }

    @Test
    void anEngineThatDiesOfAnErrorStillClosesTheSocket() throws Exception {
        FakeVoiceEngines dying = new FakeVoiceEngines(
                List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true))).speaking(text -> {
                    throw new UnsatisfiedLinkError("no native speaker");
                });
        SpeakSession s = new SpeakSession(dying, "kokoro", null, SpeakParams.of(Map.of()), sink, stats, nanos::get, Runnable::run);
        s.open();
        s.text(speak("Hi."));
        s.text("{\"type\":\"Flush\"}");
        sink.awaitClose();
        assertEquals(SpeakSession.SERVER_ERROR, sink.closeCode);
        assertEquals("speech failed; the server's log says why", sink.closeReason);
    }

    @Test
    void anEngineThatThrowsAnErrorBeforeReturningStillClosesTheSocket() throws Exception {
        engines.failingToStartSpeech(new NoClassDefFoundError("no native speaker"));
        SpeakSession s = open();
        s.text(speak("Hi."));
        s.text("{\"type\":\"Flush\"}");
        sink.awaitClose();
        assertEquals(SpeakSession.SERVER_ERROR, sink.closeCode);
        assertEquals("speech failed; the server's log says why", sink.closeReason);
    }

    @Test
    void longTextIsSpokenInPiecesAtSentenceEnds() {
        String sentence = "This sentence is about forty characters. ";
        List<String> pieces = SpeakSession.pieces(sentence.repeat(250));
        assertTrue(pieces.size() >= 3, "" + pieces.size());
        for (String p : pieces) {
            assertTrue(p.length() <= SpeakSession.MAX_CALL_CHARS);
            assertTrue(p.endsWith("."), p.substring(p.length() - 10));
        }
        assertEquals(List.of(), SpeakSession.pieces("   "));
        assertEquals(SpeakSession.MAX_CALL_CHARS, SpeakSession.pieces("x".repeat(9000)).get(0).length());
    }

    @Test
    void longTextWithoutSentenceEndsIsCutAtASpaceElseAnywhereButInsideACharacter() {
        String words = "word ".repeat(1000);
        List<String> pieces = SpeakSession.pieces(words);
        for (String p : pieces) assertTrue(p.endsWith("word"), p.substring(p.length() - 10));
        assertEquals(words.strip(), String.join(" ", pieces));
        String emoji = "\uD83D\uDE00";   // two chars: cut at MAX_CALL_CHARS, it would split here
        List<String> cut = SpeakSession.pieces("x".repeat(SpeakSession.MAX_CALL_CHARS - 1) + emoji + "x".repeat(100));
        assertEquals(SpeakSession.MAX_CALL_CHARS - 1, cut.get(0).length());
        assertTrue(cut.get(1).startsWith(emoji));
    }

    @Test
    void aWriteThatThrowsClosesTheSocketRatherThanLeaveItStuck() throws Exception {
        Recorder throwing = new Recorder() {
            @Override public synchronized CompletableFuture<Void> binary(ByteBuffer audio) {
                throw new IllegalStateException("socket gone");
            }
        };
        SpeakSession s = new SpeakSession(engines, "kokoro", null, SpeakParams.of(Map.of()), throwing, stats,
                nanos::get, Runnable::run);
        s.open();
        s.text(speak("Hi."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(audio(10));
        assertEquals(SpeakSession.SERVER_ERROR, throwing.closeCode);
        assertEquals("speech failed; the server's log says why", throwing.closeReason);
    }

    @Test
    void linear16IsLittleEndianAndClipped() {
        ByteBuffer b = SpeakSession.linear16(new float[] {1f, -2f, 0.5f}).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(32767, b.getShort());
        assertEquals(-32767, b.getShort());
        assertEquals(16384, b.getShort());
    }

    /** What {@code body} may throw. */
    private interface Body {
        void run() throws Exception;
    }

    /** The throwables SpeakSession's log got while {@code body} ran. */
    private static List<Throwable> thrownLogged(Body body) throws Exception {
        Logger logger = Logger.getLogger(SpeakSession.class.getName());
        List<Throwable> thrown = Collections.synchronizedList(new ArrayList<>());
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) {
                if (record.getThrown() != null) thrown.add(record.getThrown());
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(handler);
        try {
            body.run();
        } finally {
            logger.removeHandler(handler);
        }
        return List.copyOf(thrown);
    }
}
