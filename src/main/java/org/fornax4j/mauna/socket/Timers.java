package org.fornax4j.mauna.socket;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Mauna's timer threads, one per JVM each, so Mauna instances share them rather than each start their own and have to
 * stop them. Daemons, so they never keep the JVM up. Kept apart so a slow log handler can't delay a socket's close.
 */
public final class Timers {

    /** Sockets' idle checks: what runs here must be quick and hand anything slow to another thread. */
    public static final ScheduledExecutorService IDLE = daemon("mauna-idle-checks");

    /**
     * Paced audio: a speak socket's working sound, sent a frame at a time. Its ticks only queue an event on their
     * socket, so one thread serves every socket.
     */
    public static final ScheduledExecutorService PACING = daemon("mauna-pacing");

    /** Refusal summaries: a log write, which may be slow, so never on {@link #IDLE}. */
    public static final ScheduledExecutorService LOGGING = daemon("mauna-refusal-log");

    private static ScheduledExecutorService daemon(String name) {
        return Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
    }

    private Timers() {}
}
