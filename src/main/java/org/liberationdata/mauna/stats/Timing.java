package org.liberationdata.mauna.stats;

import java.time.Duration;
import java.util.Objects;

/**
 * How long one request took, and on what.
 *
 * @param kind         what was asked: {@code listen} (pre-recorded), and later {@code listen.stream} and {@code speak}
 * @param model        the local model that did the work
 * @param audioSeconds the audio heard or spoken
 * @param total        from the request read to the answer ready
 * @param engine       the engine call, including any wait for the model and its load
 * @param waited       of {@code engine}, the wait for the model pool; null where the engine doesn't say
 * @param loaded       of {@code engine}, loading the model; null where the engine doesn't say, zero for one loaded
 * @param ok           whether it answered, rather than failed
 */
public record Timing(String kind, String model, double audioSeconds, Duration total, Duration engine, Duration waited,
        Duration loaded, boolean ok) {

    public Timing {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(total, "total");
        Objects.requireNonNull(engine, "engine");
    }

    /**
     * The real-time factor: model time over audio time, so 0.05 is twenty times faster than real time. Model time
     * leaves out the pool's wait and the load where the engine says them, so a queue can't pass for a slow model.
     */
    public double realTimeFactor() {
        if (audioSeconds <= 0) return 0;
        Duration model = engine;
        if (waited != null) model = model.minus(waited);
        if (loaded != null) model = model.minus(loaded);
        return Math.max(0, model.toNanos() / 1e9) / audioSeconds;
    }

    /** One line for the log: the numbers, never the audio or its text. */
    public String summary() {
        StringBuilder s = new StringBuilder(kind).append(' ').append(model).append(": ");
        if (!ok) s.append("failed after ").append(ms(total));
        else s.append(String.format("%.1f s of audio in %s (RTF %.3f)", audioSeconds, ms(total), realTimeFactor()));
        if (waited != null && !waited.isZero()) s.append(", waited ").append(ms(waited));
        if (loaded != null && !loaded.isZero()) s.append(", loading ").append(ms(loaded));
        return s.toString();
    }

    private static String ms(Duration d) { return d.toMillis() + " ms"; }
}
