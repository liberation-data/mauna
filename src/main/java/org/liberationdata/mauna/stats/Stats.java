package org.liberationdata.mauna.stats;

import java.time.Duration;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.ToDoubleFunction;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Recent request timings, per kind and model: counts since start, and percentiles over the last {@link #RECENT}. Kept
 * in memory and never written down, like the log; they describe the machine, not its callers.
 */
public final class Stats {

    /** How many recent requests the percentiles cover, per kind and model. */
    public static final int RECENT = 512;

    private static final System.Logger LOG = System.getLogger(Stats.class.getName());

    private final Map<String, Series> series = new TreeMap<>();
    private final Map<String, Latency> latencies = new TreeMap<>();

    /**
     * Records one latency of a live stream, such as how far a partial trails the audio it covers. Not logged: a stream
     * has many, and its summary is logged once it ends.
     */
    public void observe(String kind, String model, String metric, Duration d) {
        synchronized (series) {
            latencies.computeIfAbsent(kind + " " + model + " " + metric, k -> new Latency(kind, model, metric)).add(d);
        }
    }

    /** Logs a line, as {@link #record} does for a request: for a stream's summary. */
    public void log(String summary) { LOG.log(System.Logger.Level.INFO, summary); }

    /** Records a request, and logs its summary. */
    public void record(Timing t) {
        LOG.log(System.Logger.Level.INFO, t.summary());
        synchronized (series) {
            series.computeIfAbsent(t.kind() + " " + t.model(), k -> new Series(t.kind(), t.model())).add(t);
        }
    }

    /** What {@code GET /v1/stats} answers: per kind and model, counts and recent p50/p95. */
    public ObjectNode snapshot() {
        ObjectNode root = JsonNodeFactory.instance.objectNode();
        var out = root.putArray("stats");
        var lat = root.putArray("latency");
        synchronized (series) {
            for (Series s : series.values()) s.write(out.addObject());
            for (Latency l : latencies.values()) l.write(lat.addObject());
        }
        return root;
    }

    /** One latency of one kind on one model: the recent ones' p50 and p95. */
    private static final class Latency {
        private final String kind, model, metric;
        private final double[] recent = new double[RECENT];
        private int next, size;
        private long count;

        Latency(String kind, String model, String metric) {
            this.kind = kind;
            this.model = model;
            this.metric = metric;
        }

        void add(Duration d) {
            count++;
            recent[next] = d.toNanos() / 1e6;
            next = (next + 1) % RECENT;
            size = Math.min(size + 1, RECENT);
        }

        void write(ObjectNode o) {
            o.put("kind", kind);
            o.put("model", model);
            o.put("metric", metric);
            o.put("count", count);
            double[] v = Arrays.copyOf(recent, size);
            Arrays.sort(v);
            ObjectNode ms = o.putObject("ms");
            ms.put("p50", Series.rank(v, 0.50));
            ms.put("p95", Series.rank(v, 0.95));
        }
    }

    /** One kind on one model. */
    private static final class Series {
        private final String kind, model;
        private final Timing[] recent = new Timing[RECENT];
        private int next, size;
        private long count, failed;
        private double audioSeconds;

        Series(String kind, String model) {
            this.kind = kind;
            this.model = model;
        }

        void add(Timing t) {
            count++;
            if (!t.ok()) {
                failed++;
                return;   // a failure's time says nothing about the model's speed
            }
            audioSeconds += t.audioSeconds();
            recent[next] = t;
            next = (next + 1) % RECENT;
            size = Math.min(size + 1, RECENT);
        }

        void write(ObjectNode o) {
            o.put("kind", kind);
            o.put("model", model);
            o.put("requests", count);
            o.put("failed", failed);
            o.put("audio_seconds", audioSeconds);
            o.put("recent", size);
            if (size == 0) return;
            percentiles(o.putObject("total_ms"), t -> millis(t.total()));
            percentiles(o.putObject("engine_ms"), t -> millis(t.engine()));
            percentiles(o.putObject("rtf"), Timing::realTimeFactor);
            if (any(t -> t.waited() != null)) percentiles(o.putObject("waited_ms"), t -> millis(t.waited()));
            if (any(t -> t.loaded() != null)) percentiles(o.putObject("loaded_ms"), t -> millis(t.loaded()));
        }

        private boolean any(java.util.function.Predicate<Timing> p) {
            for (int i = 0; i < size; i++) if (p.test(recent[i])) return true;
            return false;
        }

        /** p50 and p95 by nearest rank, over the recent requests that have the value. */
        private void percentiles(ObjectNode o, ToDoubleFunction<Timing> value) {
            double[] v = new double[size];
            int n = 0;
            for (int i = 0; i < size; i++) {
                double x = value.applyAsDouble(recent[i]);
                if (!Double.isNaN(x)) v[n++] = x;
            }
            v = Arrays.copyOf(v, n);
            Arrays.sort(v);
            if (n == 0) return;
            o.put("p50", rank(v, 0.50));
            o.put("p95", rank(v, 0.95));
        }

        private static double rank(double[] sorted, double p) {
            return sorted[Math.max(0, (int) Math.ceil(p * sorted.length) - 1)];
        }

        private static double millis(Duration d) { return d == null ? Double.NaN : d.toNanos() / 1e6; }
    }
}
