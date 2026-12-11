package org.liberationdata.mauna.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.ListenEvent;
import org.liberationdata.fornax.api.ListenOptions;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.fornax.api.TranscriptionStream;

/**
 * A Fornax4j transcriber that listens as Fornax4j's own streams do, on the points Mauna relies on: events on a thread
 * of the stream's own; {@code finish()} completing there, after the events it causes; a failure as the last event,
 * failing finishes; and {@code close()} returning at once from the callback, and from any other thread waiting for a
 * callback under way to return.
 */
final class FakeFornaxTranscriber implements Transcriber {

    private final Set<Capability> capabilities;
    final List<Stream> streams = new CopyOnWriteArrayList<>();
    volatile ListenOptions options;
    /** The events each {@code finish()} gives before it completes. */
    volatile Supplier<List<ListenEvent>> onFinish = List::of;

    FakeFornaxTranscriber(Capability... capabilities) { this.capabilities = Set.of(capabilities); }

    @Override public String id() { return "whisper"; }

    @Override public Set<Capability> capabilities() { return capabilities; }

    @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
        throw new UnsupportedOperationException("this fake only listens");
    }

    @Override
    public TranscriptionStream listen(ListenOptions options, Consumer<ListenEvent> onEvent) {
        this.options = options;
        Stream s = new Stream(onEvent);
        streams.add(s);
        return s;
    }

    Stream stream() { return streams.get(0); }

    final class Stream implements TranscriptionStream {
        private final Consumer<ListenEvent> onEvent;
        private volatile Thread callbackThread;
        private final ExecutorService callbacks = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "fake-fornax-callback");
            t.setDaemon(true);
            callbackThread = t;
            return t;
        });
        final List<float[]> fed = new CopyOnWriteArrayList<>();
        /** The threads {@link #close()} was called from. */
        final List<Thread> closedFrom = new CopyOnWriteArrayList<>();
        private volatile boolean closed;
        private volatile Throwable failure;

        private Stream(Consumer<ListenEvent> onEvent) { this.onEvent = onEvent; }

        Thread callbackThread() { return callbackThread; }

        boolean closed() { return closed; }

        /** Gives an event on the stream's thread, unless it is closed by then. */
        void emit(ListenEvent event) { onCallbackThread(() -> give(event)); }

        /** Fails the stream: its last event. */
        void fail(Throwable error) {
            onCallbackThread(() -> {
                if (closed || failure != null) return;
                failure = error;
                onEvent.accept(new ListenEvent.Failed(error));
            });
        }

        private void give(ListenEvent event) {
            if (closed || failure != null) return;
            onEvent.accept(event);
        }

        private void onCallbackThread(Runnable work) {
            try {
                callbacks.execute(work);
            } catch (RejectedExecutionException e) {
                // closed: dropped, as Fornax4j drops events after close()
            }
        }

        @Override
        public void feed(float[] samples) {
            if (closed) throw new IllegalStateException("closed");
            if (failure != null) return;
            fed.add(samples.clone());
        }

        @Override
        public CompletableFuture<Void> finish() {
            if (closed) throw new IllegalStateException("closed");
            CompletableFuture<Void> done = new CompletableFuture<>();
            Runnable work = () -> {
                if (closed) {
                    done.cancel(false);
                } else if (failure != null) {
                    done.completeExceptionally(failure);
                } else {
                    for (ListenEvent e : new ArrayList<>(onFinish.get())) give(e);
                    done.complete(null);   // on the callback's thread, as Fornax4j's
                }
            };
            try {
                callbacks.execute(work);
            } catch (RejectedExecutionException e) {
                done.cancel(false);
            }
            return done;
        }

        @Override
        public void close() {
            closedFrom.add(Thread.currentThread());
            if (closed) return;
            closed = true;
            callbacks.shutdown();
            if (Thread.currentThread() == callbackThread) return;   // from the callback: at once
            try {
                // Waits for a callback under way, as Fornax4j's does: a callback waiting on this thread would hang here.
                if (!callbacks.awaitTermination(10, TimeUnit.SECONDS))
                    throw new AssertionError("a callback didn't return while the stream closed");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
