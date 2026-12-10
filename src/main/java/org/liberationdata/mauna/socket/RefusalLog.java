package org.liberationdata.mauna.socket;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Logs sockets refused at a key's limit without letting the key's holder fill the log: a key's first refusal at once,
 * then at most one summary a {@link #WINDOW} while refusals go on. A window with none ends it, so the key's next refusal
 * is logged at once again. It names who holds the key ({@code key <id>}, never a secret or token).
 */
public final class RefusalLog {

    /** How often a key still being refused is summarised. */
    public static final Duration WINDOW = Duration.ofMinutes(1);

    private static final System.Logger LOG = System.getLogger(RefusalLog.class.getName());

    private final Consumer<String> log;
    private final BiConsumer<Duration, Runnable> later;
    /** Refusals since a key's last line, by who holds it; guarded by itself. */
    private final Map<String, int[]> since = new HashMap<>();

    /**
     * Logging to the server's log as a WARNING; summaries on {@link Timers#LOGGING}, a thread of their own, so a slow
     * log write delays no socket's idle close.
     */
    public RefusalLog() {
        this(line -> LOG.log(System.Logger.Level.WARNING, line),
                (after, run) -> Timers.LOGGING.schedule(run, after.toMillis(), TimeUnit.MILLISECONDS));
    }

    /**
     * @param log   where a line goes
     * @param later runs a summary after a while: for tests, a clock they move by hand
     */
    RefusalLog(Consumer<String> log, BiConsumer<Duration, Runnable> later) {
        this.log = Objects.requireNonNull(log, "log");
        this.later = Objects.requireNonNull(later, "later");
    }

    /**
     * One socket refused.
     *
     * @param who   who holds the key, as the log names it ({@code key 3f2a...}, {@code the master key})
     * @param first the line for a first refusal, which says why
     */
    public void refused(String who, String first) {
        synchronized (since) {
            int[] n = since.get(who);
            if (n != null) {
                n[0]++;
                return;
            }
            since.put(who, new int[] {0});
        }
        // the summary is due even if the line fails: else the key's entry stays, counting refusals no line reports
        try {
            log.accept(first);
        } finally {
            later.accept(WINDOW, () -> summarise(who));
        }
    }

    /** A window's end: its count logged if any came, and another window; or, if none came, the key forgotten. */
    private void summarise(String who) {
        int n;
        synchronized (since) {
            int[] count = since.get(who);
            if (count == null) return;
            n = count[0];
            if (n == 0) {
                since.remove(who);
                return;
            }
            count[0] = 0;
        }
        try {
            log.accept(who + " refused " + n + (n == 1 ? " time" : " times") + " in the last minute");
        } finally {
            later.accept(WINDOW, () -> summarise(who));
        }
    }
}
