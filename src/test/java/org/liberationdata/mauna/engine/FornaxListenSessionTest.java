package org.liberationdata.mauna.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.ListenEvent;
import org.liberationdata.fornax.api.ModelFailedException;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.mauna.http.Reply;
import org.liberationdata.mauna.listen.ListenSession;
import org.liberationdata.mauna.listen.StreamParams;
import org.liberationdata.mauna.socket.Sink;
import org.liberationdata.mauna.stats.Stats;
import tools.jackson.databind.JsonNode;

/**
 * The listen socket's session on {@link FornaxVoiceEngines}, over a Fornax4j stream that calls back on its own thread,
 * with the session's events on virtual threads as in the server: Deepgram's messages in, Fornax4j's events out, and no
 * thread waiting on another.
 */
class FornaxListenSessionTest {

    /** What a session sent; {@link #closed} counts down when it closes the socket. */
    private static final class Recorder implements Sink {
        final List<JsonNode> messages = new ArrayList<>();
        final CountDownLatch closed = new CountDownLatch(1);
        volatile int closeCode = -1;
        volatile String closeReason;

        @Override public synchronized void text(String json) { messages.add(Reply.JSON.readTree(json)); }

        @Override public void close(int code, String reason) {
            closeCode = code;
            closeReason = reason;
            closed.countDown();
        }

        synchronized List<JsonNode> messages() { return List.copyOf(messages); }

        synchronized List<String> types() { return messages.stream().map(m -> m.get("type").asString()).toList(); }

        void awaitClose() throws InterruptedException {
            assertTrue(closed.await(5, TimeUnit.SECONDS), "the socket wasn't closed");
        }
    }

    private static final Map<String, List<String>> CLIENT = Map.of("model", List.of("whisper"), "encoding",
            List.of("linear16"), "sample_rate", List.of("16000"), "endpointing", List.of("300"), "interim_results",
            List.of("true"), "vad_events", List.of("true"), "keyterm", List.of("Mauna"), "language", List.of("en"));

    private final FakeFornaxTranscriber whisper = new FakeFornaxTranscriber(Capability.TRANSCRIPTION,
            Capability.LANGUAGE);
    private final Recorder sink = new Recorder();

    /** A session over this transcriber, open: its stream is open too, or the socket closed. */
    private ListenSession open(Transcriber transcriber) {
        FornaxVoiceEngines engines = new FornaxVoiceEngines(List::of, id -> transcriber, id -> null);
        ListenSession s = new ListenSession(engines, "whisper", StreamParams.of(CLIENT), sink,
                InstantSource.fixed(Instant.parse("2026-12-11T00:00:00Z")), new Stats(), System::nanoTime);
        s.open();
        return s;
    }

    private static ByteBuffer tenth() { return ByteBuffer.wrap(new byte[3200]); }   // 0.1 s of 16 kHz linear16

    /** Waits until the session has sent this many messages. */
    private void awaitMessages(int n) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (sink.messages().size() < n) {
            assertTrue(System.nanoTime() < until, "only " + sink.types() + " came");
            Thread.sleep(5);
        }
    }

    @Test
    void speechThenFinalizeThenCloseStream() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            ListenSession s = open(whisper);
            FakeFornaxTranscriber.Stream f = whisper.stream();
            assertEquals(new org.liberationdata.fornax.api.ListenOptions(16000, "en", List.of("Mauna"), 300, true),
                    whisper.options);

            s.binary(tenth());
            assertEquals(1600, f.fed.get(0).length);
            f.emit(new ListenEvent.SpeechStarted(0.05));
            f.emit(new ListenEvent.Partial("hello", 0.05, 0.1));
            f.emit(new ListenEvent.SpeechEnded(0.1));
            f.emit(new ListenEvent.Final(new Transcription("Hello.", "en"), 0.05, 0.1, true));
            awaitMessages(3);

            whisper.onFinish = () -> List.of(new ListenEvent.Final(new Transcription("Again.", "en"), 0.1, 0.2, false));
            s.binary(tenth());
            s.text("{\"type\":\"Finalize\"}");
            awaitMessages(4);

            whisper.onFinish = List::of;   // nothing new to settle
            s.text("{\"type\":\"CloseStream\"}");
            sink.awaitClose();

            assertEquals(List.of("SpeechStarted", "Results", "Results", "Results", "Metadata"), sink.types());
            List<JsonNode> m = sink.messages();
            assertEquals(0.05, m.get(0).get("timestamp").asDouble());
            assertFalse(m.get(1).get("is_final").asBoolean());
            assertTrue(m.get(2).get("speech_final").asBoolean());
            assertFalse(m.get(2).get("from_finalize").asBoolean());
            // No punctuate: plain lower case, as Deepgram gives it.
            assertEquals("again", m.get(3).get("channel").get("alternatives").get(0).get("transcript").asString());
            assertTrue(m.get(3).get("from_finalize").asBoolean());
            assertEquals(0.2, m.get(4).get("duration").asDouble());
            assertEquals(ListenSession.NORMAL, sink.closeCode);

            // The finish completed on the stream's thread; the session closed the stream from its own, never waiting
            // on that thread from there.
            assertTrue(f.closed());
            assertFalse(f.closedFrom.contains(f.callbackThread()));
        });
    }

    @Test
    void aFailedStreamClosesTheSocketWith1011() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            ListenSession s = open(whisper);
            FakeFornaxTranscriber.Stream f = whisper.stream();
            s.binary(tenth());
            f.fail(new ModelFailedException("the GPU went away"));
            sink.awaitClose();
            assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
            assertEquals("transcription failed; the server's log says why", sink.closeReason);
            assertTrue(f.closed());
            assertEquals(List.of(), sink.types());
            s.binary(tenth());   // after the end: ignored
            assertEquals(1, f.fed.size());
        });
    }

    @Test
    void aFailureWhileClosingTheStreamStillEndsItOnce() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            ListenSession s = open(whisper);
            FakeFornaxTranscriber.Stream f = whisper.stream();
            s.binary(tenth());
            f.fail(new ModelFailedException("the GPU went away"));
            s.text("{\"type\":\"CloseStream\"}");   // its finish fails too
            sink.awaitClose();
            assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
            assertFalse(sink.types().contains("Metadata"));
        });
    }

    @Test
    void theClientLeavingWhileEventsComeClosesTheStreamWithoutWaitingOnIt() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            ListenSession s = open(whisper);
            FakeFornaxTranscriber.Stream f = whisper.stream();
            for (int i = 0; i < 200; i++) f.emit(new ListenEvent.Partial("word " + i, 0, 0.1));
            s.closed();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!f.closed()) {
                assertTrue(System.nanoTime() < until, "the stream wasn't closed");
                Thread.sleep(5);
            }
            assertEquals(-1, sink.closeCode);   // the client's socket is gone already
        });
    }

    @Test
    void aModelThatCantListenClosesTheSocketWithTheReason() throws Exception {
        // Fornax4j's default listen, as every engine without live transcription has.
        open(new Transcriber() {
            @Override public String id() { return "whisper"; }
            @Override public Set<Capability> capabilities() { return Set.of(Capability.TRANSCRIPTION); }
            @Override public Transcription transcribe(float[] samples, int rate, String language) {
                return new Transcription("", null);
            }
        });
        sink.awaitClose();
        assertEquals(ListenSession.SERVER_ERROR, sink.closeCode);
        assertEquals("whisper doesn't transcribe live audio here", sink.closeReason);
    }
}
