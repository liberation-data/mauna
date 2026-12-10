package org.liberationdata.mauna.socket;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * The one thread Mauna's light timed work shares: sockets' idle checks, refusal summaries. A daemon, so it never keeps
 * the JVM up; one per JVM, so Mauna instances share it rather than each start one and have to stop it. What runs on it
 * must be quick, and hand anything slow to another thread, or it delays every other timer.
 */
public final class Timers {

    /** The shared thread. */
    public static final ScheduledExecutorService SHARED = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "mauna-timers");
        t.setDaemon(true);
        return t;
    });

    private Timers() {}
}
