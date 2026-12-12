package org.liberationdata.mauna.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.ModelFailedException;
import org.liberationdata.fornax.api.ModelRefusedException;
import org.liberationdata.fornax.api.Speaker;
import org.liberationdata.fornax.api.Speech;
import org.liberationdata.fornax.api.SpeechChunk;
import org.liberationdata.fornax.api.UnknownModelException;

/** Streamed speech on {@link FornaxVoiceEngines}, over a Fornax4j speaker that gives chunks on a thread of its own. */
class FornaxSpeakStreamTest {

    private static final String BAD = "model kokoro refused the request; check its text, voice, speed and sample rate";
    private static final String FAILED = new EngineException(EngineException.Reason.FAILED, "", null).clientMessage();

    private final FakeFornaxSpeaker kokoro = new FakeFornaxSpeaker();
    private final FornaxVoiceEngines engines = new FornaxVoiceEngines(List::of, id -> null, id -> kokoro);
    private final List<Audio> heard = new CopyOnWriteArrayList<>();
    private final List<Thread> heardOn = new CopyOnWriteArrayList<>();

    private CompletableFuture<Void> speak(String text) {
        return engines.speakStream("kokoro", text, "af_heart", 1f, 16000, a -> {
            heard.add(a);
            heardOn.add(Thread.currentThread());
        });
    }

    private static EngineException failure(CompletableFuture<Void> f) {
        ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
        return assertInstanceOf(EngineException.class, e.getCause());
    }

    @Test
    void chunksArriveInOrderWithTheirAudio() throws Exception {
        CompletableFuture<Void> f = speak("One. Two. Three.");
        FakeFornaxSpeaker.Call call = kokoro.call(0);
        assertEquals("One. Two. Three.", call.text);
        assertEquals(16000, call.sampleRate);
        float[][] pieces = {{0.1f, 0.2f}, {0.3f}, {0.4f, 0.5f, 0.6f}};
        call.chunk(pieces[0], "One.");
        call.chunk(pieces[1], "Two.");
        call.chunk(pieces[2], "Three.");
        call.finish();
        f.get(5, TimeUnit.SECONDS);
        assertEquals(3, heard.size());
        for (int i = 0; i < 3; i++) {
            assertArrayEquals(pieces[i], heard.get(i).samples());
            assertEquals(16000, heard.get(i).sampleRate());
        }
        // Off the calling thread, on Fornax4j's.
        assertNotSame(Thread.currentThread(), heardOn.get(0));
    }

    /** Fornax4j's refusals and failures, in words that name a file on the server, and what the client is told. */
    static Stream<Arguments> failures() {
        return Stream.of(
                Arguments.of(new IllegalArgumentException("a voice that names a file: /srv/models/x.bin"),
                        EngineException.Reason.BAD_REQUEST, BAD),
                Arguments.of(new UnknownModelException("no model /srv/models/x.gguf here"),
                        EngineException.Reason.UNKNOWN_MODEL, "no model kokoro here (GET /v1/models lists them)"),
                Arguments.of(new ModelRefusedException("/srv/models/x.gguf isn't a speech model"),
                        EngineException.Reason.UNKNOWN_MODEL,
                        "model kokoro can't speak here (GET /v1/models lists the models that can)"),
                Arguments.of(new ModelFailedException("the GPU failed in /srv/models/x.gguf"),
                        EngineException.Reason.FAILED, FAILED));
    }

    @ParameterizedTest
    @MethodSource("failures")
    void aRefusalBeforeAnythingIsSpokenFailsTheFutureInMaunasWords(RuntimeException thrown,
            EngineException.Reason reason, String told) {
        kokoro.refusal = thrown;
        EngineException got = failure(speak("Hi."));
        assertEquals(reason, got.reason());
        assertEquals(told, got.clientMessage());
        assertSame(thrown, got.getCause());
        assertTrue(kokoro.calls.isEmpty());
    }

    @ParameterizedTest
    @MethodSource("failures")
    void aFailurePartWayFailsTheFutureInMaunasWords(RuntimeException thrown, EngineException.Reason reason,
            String told) throws Exception {
        CompletableFuture<Void> f = speak("One. Two.");
        FakeFornaxSpeaker.Call call = kokoro.call(0);
        call.chunk(new float[] {0.1f}, "One.");
        call.fail(thrown);
        EngineException got = failure(f);
        assertEquals(reason, got.reason());
        assertEquals(told, got.clientMessage());
        assertFalse(got.clientMessage().contains("/srv"), got.clientMessage());
        assertSame(thrown, got.getCause());
        assertEquals(1, heard.size());
    }

    @Test
    void aFailurePartWayWrappedInACompletionExceptionIsToldInMaunasWords() throws Exception {
        ModelFailedException thrown = new ModelFailedException("the GPU failed in /srv/models/x.gguf");
        CompletableFuture<Void> f = speak("One. Two.");
        FakeFornaxSpeaker.Call call = kokoro.call(0);
        call.fail(new CompletionException(thrown));
        EngineException got = failure(f);
        assertEquals(EngineException.Reason.FAILED, got.reason());
        assertEquals(FAILED, got.clientMessage());
        assertSame(thrown, got.getCause());
    }

    @Test
    void aModelThatCantBeFoundIsToldInMaunasWords() {
        FornaxVoiceEngines e = new FornaxVoiceEngines(List::of, id -> null, id -> {
            throw new UnknownModelException("no model /srv/models/nova.gguf");
        });
        EngineException got = failure(e.speakStream("nova", "Hi.", null, 0, 0, a -> { }));
        assertEquals(EngineException.Reason.UNKNOWN_MODEL, got.reason());
        assertEquals("no model nova here (GET /v1/models lists them)", got.clientMessage());
    }

    @Test
    void cancellingStopsTheChunksAndCancelsFornaxsCall() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            AtomicInteger handed = new AtomicInteger();
            CountDownLatch first = new CountDownLatch(1);
            CompletableFuture<Void> f = engines.speakStream("kokoro", "Many sentences.", null, 0, 0, a -> {
                handed.incrementAndGet();
                first.countDown();
                try {
                    Thread.sleep(1);   // a chunk under way as the cancel comes
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            FakeFornaxSpeaker.Call call = kokoro.call(0);
            for (int i = 0; i < 500; i++) call.chunk(new float[] {0.1f}, "Sentence.");
            assertTrue(first.await(5, TimeUnit.SECONDS));
            assertTrue(f.cancel(true));
            int atCancel = handed.get();
            assertTrue(call.isCancelled(), "Fornax4j's call wasn't cancelled");
            call.finish();
            call.settle();
            assertEquals(atCancel, handed.get(), "a chunk came after cancel returned");
            assertTrue(atCancel < 500);
        });
    }

    @Test
    void anExceptionFromTheCallbackFailsTheFutureAsItIsAndStopsTheSpeech() throws Exception {
        IllegalArgumentException thrown = new IllegalArgumentException("the player has gone");
        AtomicInteger handed = new AtomicInteger();
        CompletableFuture<Void> f = engines.speakStream("kokoro", "One. Two.", null, 0, 0, a -> {
            handed.incrementAndGet();
            throw thrown;
        });
        FakeFornaxSpeaker.Call call = kokoro.call(0);
        call.chunk(new float[] {0.1f}, "One.");
        call.chunk(new float[] {0.2f}, "Two.");
        call.finish();
        ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
        // The caller's own failure, not told as a refusal of the request.
        assertSame(thrown, e.getCause());
        call.settle();
        assertTrue(call.isCompletedExceptionally(), "Fornax4j's call went on");
        assertEquals(1, handed.get());
    }

    @Test
    void anErrorBeforeAnythingIsSpokenFailsTheFutureRatherThanThrowing() {
        LinkageError thrown = new LinkageError("no native library");
        FornaxVoiceEngines e = new FornaxVoiceEngines(List::of, id -> null, id -> {
            throw thrown;
        });
        CompletableFuture<Void> f = e.speakStream("kokoro", "Hi.", null, 0, 0, a -> { });
        ExecutionException got = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
        assertSame(thrown, got.getCause());
    }

    @Test
    void aFailurePartWayThatFornaxDoesntDocumentFailsTheFutureAsItIs() throws Exception {
        // Not a refusal of the request: the socket tells the client a generic reason, and logs this.
        List<Throwable> failures = List.of(new LinkageError("no native library"),
                new IllegalStateException("closed: /srv/models/x.gguf"));
        for (int i = 0; i < failures.size(); i++) {
            CompletableFuture<Void> f = speak("One. Two.");
            FakeFornaxSpeaker.Call call = kokoro.call(i);
            call.chunk(new float[] {0.1f}, "One.");
            call.fail(failures.get(i));
            ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
            assertSame(failures.get(i), e.getCause());
        }
    }

    @Test
    void aDeliveryCancelledBeforeItIsGivenItsCallCancelsTheCallAtOnce() {
        VoiceEngines.Delivery d = new VoiceEngines.Delivery();
        assertTrue(d.cancel(true));
        CompletableFuture<Void> call = new CompletableFuture<>();
        d.cancels(call);
        assertTrue(call.isCancelled());
    }

    @Test
    void aDeliveryThatIsDoneLeavesItsCallAloneWhenCancelled() {
        VoiceEngines.Delivery d = new VoiceEngines.Delivery();
        CompletableFuture<Void> call = new CompletableFuture<>();
        d.cancels(call);
        d.complete(null);
        assertFalse(d.cancel(true));
        assertFalse(call.isDone());
    }

    /**
     * A Fornax4j speaker whose {@code speakAsync} is Fornax4j's own, so that these tests run on its real stream: each
     * piece spoken by {@code speak}, the chunks given under its own lock.
     */
    private static final class PieceSpeaker implements Speaker {
        final List<String> spoken = new CopyOnWriteArrayList<>();
        final List<CompletableFuture<Void>> streams = new CopyOnWriteArrayList<>();
        /** Thrown by {@code speak} for the second piece. */
        volatile RuntimeException second;
        /** How long {@code speak} takes for each piece, as a model does: outside the lock a chunk is given under. */
        volatile long speakNanos;

        @Override public String id() { return "kokoro"; }

        @Override public Set<Capability> capabilities() { return Set.of(Capability.SPEECH); }

        @Override public Speech speak(String text, String voice, float speed) {
            spoken.add(text);
            if (speakNanos > 0) LockSupport.parkNanos(speakNanos);
            if (second != null && spoken.size() == 2) throw second;
            return new Speech(new float[] {0.1f, 0.2f}, 24000);
        }

        @Override
        public CompletableFuture<Void> speakAsync(String text, String voice, float speed, int sampleRate,
                Consumer<SpeechChunk> onChunk) {
            CompletableFuture<Void> f = Speaker.super.speakAsync(text, voice, speed, sampleRate, onChunk);
            streams.add(f);
            return f;
        }
    }

    private final PieceSpeaker real = new PieceSpeaker();
    private final FornaxVoiceEngines onReal = new FornaxVoiceEngines(List::of, id -> null, id -> real);

    @Test
    void onFornaxsOwnStreamEachSentenceComesInOrder() throws Exception {
        onReal.speakStream("kokoro", "One. Two. Three.", null, 0, 24000, heard::add).get(5, TimeUnit.SECONDS);
        assertEquals(List.of("One.", "Two.", "Three."), real.spoken);
        assertEquals(3, heard.size());
        assertEquals(24000, heard.get(2).sampleRate());
    }

    @Test
    void onFornaxsOwnStreamACancelWhileAChunkIsHandedNeitherDeadlocksNorLetsAChunkThrough() {
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            // Each piece takes 1 ms to make, so the stream runs for about a second: a pause of the test thread can't let
            // it end before the cancel. (A longer text can't do it: Fornax4j takes at most 4096 characters.)
            int pieces = 1000;
            String text = "Go. ".repeat(pieces);
            real.speakNanos = TimeUnit.MILLISECONDS.toNanos(1);
            for (int round = 0; round < 200; round++) {
                AtomicInteger handed = new AtomicInteger();
                CountDownLatch first = new CountDownLatch(1);
                CompletableFuture<Void> f = onReal.speakStream("kokoro", text, null, 0, 24000, a -> {
                    handed.incrementAndGet();
                    first.countDown();
                    long until = System.nanoTime() + 20_000;
                    while (System.nanoTime() < until) Thread.onSpinWait();   // a chunk under way as the cancel comes
                });
                assertTrue(first.await(5, TimeUnit.SECONDS));
                assertTrue(f.cancel(true));
                int atCancel = handed.get();
                CompletableFuture<Void> stream = real.streams.get(round);
                assertTrue(stream.isCancelled(), "Fornax4j's call wasn't cancelled");
                Thread.sleep(1);
                assertEquals(atCancel, handed.get(), "a chunk came after cancel returned");
                assertTrue(atCancel < pieces);
            }
        });
    }

    @Test
    void onFornaxsOwnStreamACallbackMayCancelFromInsideItself() {
        assertTimeoutPreemptively(Duration.ofSeconds(10), () -> {
            CompletableFuture<CompletableFuture<Void>> self = new CompletableFuture<>();
            AtomicInteger handed = new AtomicInteger();
            CompletableFuture<Void> f = onReal.speakStream("kokoro", "One. Two. Three.", null, 0, 24000, a -> {
                handed.incrementAndGet();
                self.join().cancel(true);   // holding both locks already, as the chunk's thread
            });
            self.complete(f);
            CompletableFuture<Void> stream = real.streams.get(0);
            assertThrows(CancellationException.class, () -> stream.get(5, TimeUnit.SECONDS));
            assertTrue(f.isCancelled());
            assertEquals(1, handed.get());
            assertEquals(List.of("One."), real.spoken);
        });
    }

    @Test
    void onFornaxsOwnStreamARefusalIsToldInMaunasWords() {
        EngineException got = failure(onReal.speakStream("kokoro", "Hi.", "af_heart", 10f, 24000, heard::add));
        assertEquals(EngineException.Reason.BAD_REQUEST, got.reason());
        assertEquals(BAD, got.clientMessage());
        assertTrue(real.spoken.isEmpty());
    }

    @Test
    void onFornaxsOwnStreamAFailurePartWayIsToldInMaunasWords() {
        real.second = new ModelFailedException("the GPU failed in /srv/models/x.gguf");
        EngineException got = failure(onReal.speakStream("kokoro", "One. Two. Three.", null, 0, 24000, heard::add));
        assertEquals(EngineException.Reason.FAILED, got.reason());
        assertEquals(FAILED, got.clientMessage());
        assertSame(real.second, got.getCause());
        assertEquals(1, heard.size());
        assertEquals(2, real.spoken.size());
    }

    @Test
    void onFornaxsOwnStreamAnExceptionFromTheCallbackFailsTheFutureAsItIsAndStopsTheSpeech() throws Exception {
        IllegalStateException thrown = new IllegalStateException("the player has gone");
        List<Audio> got = new ArrayList<>();
        CompletableFuture<Void> f = onReal.speakStream("kokoro", "One. Two. Three.", null, 0, 24000, a -> {
            got.add(a);
            throw thrown;
        });
        ExecutionException e = assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
        assertSame(thrown, e.getCause());
        CompletableFuture<Void> stream = real.streams.get(0);
        assertThrows(ExecutionException.class, () -> stream.get(5, TimeUnit.SECONDS));
        assertEquals(1, got.size());
        assertEquals(List.of("One."), real.spoken);
    }
}
