package org.liberationdata.mauna.engine;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Speaker;
import org.liberationdata.fornax.api.Speech;
import org.liberationdata.fornax.api.SpeechChunk;

/**
 * A Fornax4j speaker that streams as Fornax4j's own {@code speakAsync} does, on the points Mauna relies on: a refusal
 * thrown before anything is spoken; chunks given in order on a thread of the call's own, under a lock that
 * {@code cancel} takes too, so none comes once {@code cancel} has returned, and a cancel from another thread waits for a
 * chunk being given; and an exception the callback throws failing the call with it.
 */
final class FakeFornaxSpeaker implements Speaker {

    final List<Call> calls = new CopyOnWriteArrayList<>();
    /** Thrown by {@code speakAsync} before anything is spoken, as Fornax4j checks a call. */
    volatile RuntimeException refusal;

    @Override public String id() { return "kokoro"; }

    @Override public Set<Capability> capabilities() { return Set.of(Capability.SPEECH); }

    @Override public Speech speak(String text, String voice, float speed) {
        throw new UnsupportedOperationException("this fake only streams");
    }

    @Override
    public CompletableFuture<Void> speakAsync(String text, String voice, float speed, int sampleRate,
            Consumer<SpeechChunk> onChunk) {
        if (refusal != null) throw refusal;
        Call c = new Call(text, sampleRate == 0 ? 24000 : sampleRate, onChunk);
        calls.add(c);
        return c;
    }

    /** The {@code i}th call, waiting for it to be made, as a session makes it on a thread of its own. */
    Call call(int i) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (calls.size() <= i) {
            if (System.nanoTime() > until) throw new AssertionError("only " + calls.size() + " calls were made");
            Thread.sleep(5);
        }
        return calls.get(i);
    }

    static final class Call extends CompletableFuture<Void> {
        final String text;
        final int sampleRate;
        private final Consumer<SpeechChunk> onChunk;
        private final ReentrantLock lock = new ReentrantLock(true);
        private final ExecutorService callbacks = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "fake-fornax-speech");
            t.setDaemon(true);
            return t;
        });

        private Call(String text, int sampleRate, Consumer<SpeechChunk> onChunk) {
            this.text = text;
            this.sampleRate = sampleRate;
            this.onChunk = onChunk;
        }

        /** Speaks a piece: its chunk is given on the call's thread, unless the call is done by then. */
        void chunk(float[] samples, String piece) {
            callbacks.execute(() -> give(new SpeechChunk(samples, sampleRate, piece)));
        }

        /** Completes the call after the chunks given before it. */
        void finish() { callbacks.execute(() -> complete(null)); }

        /** Fails the call part-way, after the chunks given before it. */
        void fail(Throwable error) { callbacks.execute(() -> completeExceptionally(error)); }

        /** Waits until the call's thread has done what it was given so far. */
        void settle() throws InterruptedException, ExecutionException, TimeoutException {
            callbacks.submit(() -> { }).get(5, TimeUnit.SECONDS);
        }

        private void give(SpeechChunk chunk) {
            lock.lock();
            try {
                if (isDone()) return;
                try {
                    onChunk.accept(chunk);
                } catch (RuntimeException | Error e) {
                    completeExceptionally(e);
                }
            } finally {
                lock.unlock();
            }
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            lock.lock();
            try {
                return super.cancel(mayInterruptIfRunning);
            } finally {
                lock.unlock();
            }
        }
    }
}
