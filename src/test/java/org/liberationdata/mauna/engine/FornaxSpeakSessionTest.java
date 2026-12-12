package org.liberationdata.mauna.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.http.Reply;
import org.liberationdata.mauna.socket.Sink;
import org.liberationdata.mauna.speak.SpeakParams;
import org.liberationdata.mauna.speak.SpeakSession;
import org.liberationdata.mauna.stats.Stats;

/**
 * The speak socket's session on {@link FornaxVoiceEngines}, over a Fornax4j speaker that streams on its own thread,
 * with the session's events on virtual threads as in the server: a flush's audio as it is spoken, then {@code Flushed};
 * and a {@code Clear} that stops the speech, with no audio after {@code Cleared}.
 */
class FornaxSpeakSessionTest {

    /** What a session sent: each message's type, {@code audio} for a binary one. */
    private static final class Recorder implements Sink {
        final List<String> kinds = new ArrayList<>();
        volatile int closeCode = -1;

        @Override public synchronized void text(String json) {
            kinds.add(Reply.JSON.readTree(json).get("type").asString());
        }

        @Override public synchronized CompletableFuture<Void> binary(ByteBuffer audio) {
            kinds.add("audio");
            return CompletableFuture.completedFuture(null);
        }

        @Override public void close(int code, String reason) { closeCode = code; }

        synchronized List<String> kinds() { return List.copyOf(kinds); }

        /** Waits until the session has sent this many messages. */
        void await(int n) throws InterruptedException {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (kinds().size() < n) {
                assertTrue(System.nanoTime() < until, "only " + kinds() + " came");
                Thread.sleep(5);
            }
        }
    }

    private final FakeFornaxSpeaker kokoro = new FakeFornaxSpeaker();
    private final Recorder sink = new Recorder();

    private SpeakSession open() {
        FornaxVoiceEngines engines = new FornaxVoiceEngines(List::of, id -> null, id -> kokoro);
        SpeakSession s = new SpeakSession(engines, "kokoro", "af_heart",
                SpeakParams.of(Map.of("encoding", List.of("linear16"), "sample_rate", List.of("24000"))), sink,
                new Stats(), System::nanoTime);
        s.open();
        return s;
    }

    private static String speak(String text) {
        return "{\"type\":\"Speak\",\"text\":" + Reply.JSON.writeValueAsString(text) + "}";
    }

    @Test
    void aFlushSendsEachSentencesAudioAsItIsSpokenThenFlushed() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            SpeakSession s = open();
            s.text(speak("Hello there. Goodbye."));
            s.text("{\"type\":\"Flush\"}");
            FakeFornaxSpeaker.Call call = kokoro.call(0);
            assertEquals("Hello there. Goodbye.", call.text);
            assertEquals(24000, call.sampleRate);
            call.chunk(new float[2400], "Hello there.");
            sink.await(2);
            assertEquals(List.of("Metadata", "audio"), sink.kinds());   // the first sentence before the second is made
            call.chunk(new float[1200], "Goodbye.");
            call.finish();
            sink.await(4);
            assertEquals(List.of("Metadata", "audio", "audio", "Flushed"), sink.kinds());
            assertEquals(-1, sink.closeCode);
        });
    }

    @Test
    void aClearMidStreamStopsTheSpeechAndNoAudioComesAfterCleared() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            SpeakSession s = open();
            s.text(speak("One. Two. Three."));
            s.text("{\"type\":\"Flush\"}");
            FakeFornaxSpeaker.Call call = kokoro.call(0);
            call.chunk(new float[2400], "One.");
            sink.await(2);
            s.text("{\"type\":\"Clear\"}");
            sink.await(3);
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!call.isCancelled()) {
                assertTrue(System.nanoTime() < until, "Fornax4j's call wasn't cancelled");
                Thread.sleep(5);
            }
            call.chunk(new float[2400], "Two.");
            call.chunk(new float[2400], "Three.");
            call.finish();
            call.settle();
            Thread.sleep(50);   // time for any stray audio to reach the socket
            assertEquals(List.of("Metadata", "audio", "Cleared"), sink.kinds());
            assertEquals(-1, sink.closeCode);
        });
    }
}
