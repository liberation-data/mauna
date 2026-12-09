package org.liberationdata.mauna.socket;

import java.util.ArrayDeque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

/**
 * Runs a session's events one at a time, in the order they came, on whatever thread {@code base} gives: a client's
 * messages, an engine's output and completions, writes finishing. A session's state is then touched by one event at a
 * time, with no lock and no interleaving, and each event is a plain step from one state to the next.
 *
 * <p>Events the client sends are {@linkplain #call called}: the socket's thread waits for its event to run, so a
 * client that sends faster than its messages are handled is held back rather than queued without limit. Events from
 * the engine and from writes are {@linkplain #post posted}.
 */
public final class Serial {

    private static final System.Logger LOG = System.getLogger(Serial.class.getName());

    private final Executor base;
    private final ArrayDeque<Runnable> events = new ArrayDeque<>();
    private boolean draining;
    /** The thread draining, so a {@link #call} from an event fails instead of waiting for itself. */
    private volatile Thread drainer;

    /** @param base starts a drain: {@code Thread::startVirtualThread}, or {@code Runnable::run} in tests */
    public Serial(Executor base) { this.base = base; }

    /** Queues an event to run after those before it. One that throws is logged; it should catch its own. */
    public void post(Runnable event) {
        synchronized (this) {
            events.addLast(event);
            if (draining) return;
            draining = true;
        }
        base.execute(this::drain);
    }

    /**
     * Queues an event and waits for it to run; what it throws is thrown here.
     *
     * @throws IllegalStateException called from an event, which would wait forever for itself to finish
     */
    public void call(Runnable event) {
        if (Thread.currentThread() == drainer) throw new IllegalStateException("call() from an event waits for itself");
        CompletableFuture<Void> ran = new CompletableFuture<>();
        post(() -> {
            try {
                event.run();
                ran.complete(null);
            } catch (Throwable t) {
                ran.completeExceptionally(t);
            }
        });
        try {
            ran.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException r) throw r;
            if (e.getCause() instanceof Error err) throw err;
            throw e;
        }
    }

    private void drain() {
        drainer = Thread.currentThread();
        while (true) {
            Runnable next;
            synchronized (this) {
                next = events.pollFirst();
                if (next == null) {
                    // Cleared before another thread can start a drain: this one may then call() as a client would.
                    drainer = null;
                    draining = false;
                    return;
                }
            }
            try {
                next.run();
            } catch (Throwable t) {
                // Thrown on, it would end the drain with draining still set, and no event would run again.
                LOG.log(System.Logger.Level.ERROR, "a socket event failed", t);
            }
        }
    }
}
