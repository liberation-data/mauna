package org.liberationdata.mauna.usage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import org.liberationdata.mauna.data.DataFile;
import org.liberationdata.mauna.http.Reply;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Who used what: requests, audio heard and characters spoken, per day (UTC), per accessor (a per-user key's id,
 * {@code master} or {@code anonymous}) and per endpoint ({@code listen}, {@code speak}). Counted in memory and added to
 * {@code usage.json} in Mauna's data folder now and then ({@link #flush}), under the file's lock, re-reading it each
 * time, so counts are added to what is there rather than overwrite it. One Mauna uses a data folder at a time
 * ({@link org.liberationdata.mauna.data.FolderLock}). Without a data folder it is counted in memory only, for as long
 * as Mauna runs.
 *
 * <p>A {@code usage.json} it can't use mustn't stop every flush for good, losing the counts when Mauna stops. One that
 * isn't a usage file this Mauna knows (not JSON, no version, or a version-1 file gone bad) is moved aside to
 * {@code usage.json.unreadable-<UTC time>} and a fresh one started. One in a newer format is left as it is, since a
 * newer Mauna, run on the same folder before or after this one, keeps it: this one counts in memory instead, for the
 * days it would keep.
 */
public final class Usage {

    /** The file's format. */
    static final int VERSION = 1;
    /** Days kept, today included: a year and a bit, so a year-on-year look still has its start. */
    public static final int KEEP_DAYS = 400;

    /** One day's use by one accessor of one endpoint. */
    record Bucket(LocalDate day, String accessor, String endpoint) {}

    /** What was counted in a bucket. */
    static final class Counts {
        long requests;
        double seconds;
        long characters;

        void add(Counts o) {
            requests += o.requests;
            seconds += o.seconds;
            characters += o.characters;
        }
    }

    /**
     * One request's use, counted as it goes. A request counts once it is served, not when it arrives: as Deepgram
     * bills only what it transcribes or speaks, one refused (bad audio, too large, the engine failing) counts nothing.
     */
    public interface Meter {
        /** The request was served: a transcript answered, or a socket's session opened. Counts it once. */
        void served();

        /** Audio heard, for transcription. */
        void heard(double seconds);

        /** Text spoken. */
        void spoke(long characters);

        /** Counts nothing: for a caller that isn't metered, such as a test. */
        Meter NONE = new Meter() {
            @Override
            public void served() {}

            @Override
            public void heard(double seconds) {}

            @Override
            public void spoke(long characters) {}
        };
    }

    private static final System.Logger LOG = System.getLogger(Usage.class.getName());
    /** For a file set aside: UTC, sortable, and no colons, which Windows refuses in a file name. */
    private static final DateTimeFormatter ASIDE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);

    /** The file isn't a usage file this Mauna can read, nor one a newer Mauna wrote. */
    static final class Unreadable extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        Unreadable(String message, Throwable cause) { super(message, cause); }
    }

    /** The file is in a format newer than this Mauna's: left alone, since a newer Mauna may be keeping it. */
    static final class Newer extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        Newer(String message) { super(message); }
    }

    private final DataFile file;
    private final Clock clock;
    /** Counted since the last flush; with no file, everything. */
    private final Map<Bucket, Counts> pending = new HashMap<>();
    /** The file as of the last flush, so a report needn't read it. */
    private Map<Bucket, Counts> flushed = Map.of();
    /** Once closed, each count is flushed as it comes: a session still ending as Mauna stops would be lost. */
    private boolean closed;
    /** A newer format has been logged: once, not every minute. */
    private boolean newerLogged;

    /** @param file {@code usage.json}, or null to count in memory only */
    public Usage(DataFile file, Clock clock) {
        this.file = file;
        this.clock = Objects.requireNonNull(clock, "clock");
        if (file != null) {
            try {
                flushed = parse(file.read());
            } catch (Newer e) {
                logNewer(e);
            } catch (RuntimeException e) {
                // Usage is a record, not a lock: a file gone bad is logged, and counting goes on. An unreadable one is
                // set aside by the first flush, under the file's lock.
                LOG.log(System.Logger.Level.ERROR, "couldn't read " + file.path() + "; counts are kept in memory "
                        + "until it can be", e);
            }
        }
    }

    /**
     * Starts metering one request to {@code endpoint} by {@code accessor}, counted on today's date (UTC) however long
     * it runs. It counts as a request only once {@link Meter#served} is called.
     */
    public Meter start(String accessor, String endpoint) {
        Bucket b = new Bucket(LocalDate.now(clock.withZone(ZoneOffset.UTC)), accessor, endpoint);
        AtomicBoolean served = new AtomicBoolean();
        return new Meter() {
            @Override
            public void served() {
                if (served.compareAndSet(false, true)) add(b, c -> c.requests++);
            }

            @Override
            public void heard(double seconds) {
                if (seconds > 0) add(b, c -> c.seconds += seconds);
            }

            @Override
            public void spoke(long characters) {
                if (characters > 0) add(b, c -> c.characters += characters);
            }
        };
    }

    private synchronized void add(Bucket b, Consumer<Counts> count) {
        count.accept(pending.computeIfAbsent(b, k -> new Counts()));
        if (closed) flush();
    }

    /**
     * Adds what was counted since the last flush to the file. A failure is logged and the counts kept for the next
     * try: losing them would undercount.
     */
    public synchronized void flush() {
        // All under the lock, so a report never finds counts on their way to the file in neither place. Meters wait
        // for it, once a minute, about as long as a small file takes to write.
        if (file == null || pending.isEmpty()) return;
        LocalDate oldest = LocalDate.now(clock.withZone(ZoneOffset.UTC)).minusDays(KEEP_DAYS - 1);
        try {
            String written = file.update(text -> {
                Map<Bucket, Counts> all = readOrSetAside(text);
                pending.forEach((b, c) -> all.computeIfAbsent(b, k -> new Counts()).add(c));
                all.keySet().removeIf(b -> b.day().isBefore(oldest));
                return serialize(all);
            });
            flushed = parse(written);
            pending.clear();
            newerLogged = false;
        } catch (Newer e) {
            logNewer(e);
            pending.keySet().removeIf(b -> b.day().isBefore(oldest));   // counted in memory, bounded as the file is
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "couldn't add usage to " + file.path() + "; will try again", e);
            pending.keySet().removeIf(b -> b.day().isBefore(oldest));
        }
    }

    /** The file's buckets; none, once it is set aside, if it is unreadable. */
    private Map<Bucket, Counts> readOrSetAside(String text) {
        try {
            return parse(text);
        } catch (Unreadable e) {
            setAside(e);
            return new HashMap<>();
        }
    }

    /** Moves an unreadable file aside, under the file's lock, so a fresh one can start: kept, in case it matters. */
    private void setAside(Unreadable why) {
        Path aside = file.path().resolveSibling(file.path().getFileName() + ".unreadable-"
                + ASIDE.format(clock.instant()));
        try {
            Files.move(file.path(), aside);
        } catch (IOException e) {
            throw new UncheckedIOException("couldn't move " + file.path() + " aside: " + e, e);
        }
        LOG.log(System.Logger.Level.WARNING, file.path() + " isn't a usage file this Mauna can read ("
                + why.getMessage() + "); moved it to " + aside + " and started a fresh one");
    }

    private void logNewer(Newer e) {
        if (newerLogged) return;
        newerLogged = true;
        LOG.log(System.Logger.Level.WARNING, file.path() + ": " + e.getMessage() + "; left as it is, for the Mauna "
                + "that wrote it. This one counts in memory, and its counts are lost when it stops");
    }

    /** Flushes, and from now on flushes each count as it comes. */
    public synchronized void close() {
        closed = true;
        flush();
    }

    /**
     * Use from {@code start} to {@code end}, both days included, as Deepgram's usage breakdown reports it.
     *
     * @param grouping null for one row, or {@code accessor} or {@code endpoint} for a row each
     * @param accessor only this accessor's use, or null for all
     * @param endpoint only this endpoint's, or null for all
     */
    public synchronized ObjectNode breakdown(LocalDate start, LocalDate end, String grouping, String accessor,
            String endpoint) {
        Map<Bucket, Counts> all = copy(flushed);
        pending.forEach((b, c) -> all.computeIfAbsent(b, k -> new Counts()).add(c));
        Function<Bucket, String> key = switch (grouping == null ? "" : grouping) {
            case "accessor" -> Bucket::accessor;
            case "endpoint" -> Bucket::endpoint;
            default -> b -> "";
        };
        Map<String, Counts> rows = new TreeMap<>();
        if (grouping == null) rows.put("", new Counts());
        all.forEach((b, c) -> {
            if (b.day().isBefore(start) || b.day().isAfter(end)) return;
            if (accessor != null && !accessor.equals(b.accessor())) return;
            if (endpoint != null && !endpoint.equals(b.endpoint())) return;
            rows.computeIfAbsent(key.apply(b), k -> new Counts()).add(c);
        });
        ObjectNode out = Reply.JSON.createObjectNode();
        out.put("start", start.toString());
        out.put("end", end.toString());
        ObjectNode resolution = out.putObject("resolution");
        resolution.put("units", "day");
        resolution.put("amount", 1);
        ArrayNode results = out.putArray("results");
        rows.forEach((group, c) -> {
            ObjectNode r = results.addObject();
            double hours = c.seconds / 3600;
            r.put("hours", hours);
            r.put("total_hours", hours);
            r.put("agent_hours", 0);
            r.put("tokens_in", 0);
            r.put("tokens_out", 0);
            r.put("tts_characters", c.characters);
            r.put("requests", c.requests);
            ObjectNode g = r.putObject("grouping");
            g.put("start", start.toString());
            g.put("end", end.toString());
            g.put("accessor", "accessor".equals(grouping) ? group : accessor);
            g.put("endpoint", "endpoint".equals(grouping) ? group : endpoint);
            g.putNull("feature_set");
            g.putArray("models");
            g.putNull("method");
            g.putNull("tags");
            g.putNull("deployment");
        });
        return out;
    }

    private static Map<Bucket, Counts> copy(Map<Bucket, Counts> from) {
        Map<Bucket, Counts> out = new HashMap<>();
        from.forEach((b, c) -> out.computeIfAbsent(b, k -> new Counts()).add(c));
        return out;
    }

    /**
     * The file's buckets: none for no file.
     *
     * @throws Newer for a file in a newer format
     * @throws Unreadable for anything else that isn't a usage file in this one
     */
    static Map<Bucket, Counts> parse(String text) {
        Map<Bucket, Counts> out = new HashMap<>();
        if (text == null) return out;
        JsonNode root;
        int version;
        try {
            root = Reply.JSON.readTree(text);
            version = root.path("version").asInt(0);
        } catch (RuntimeException e) {
            throw new Unreadable("not JSON: " + e.getMessage(), e);
        }
        if (version > VERSION) throw new Newer("usage file format " + version + "; this Mauna reads " + VERSION);
        if (version != VERSION) throw new Unreadable("no usage file format", null);
        try {
            for (JsonNode d : root.path("days")) {
                Bucket b = new Bucket(LocalDate.parse(d.path("day").asString()), d.path("accessor").asString(),
                        d.path("endpoint").asString());
                Counts c = out.computeIfAbsent(b, k -> new Counts());
                c.requests += d.path("requests").asLong(0);
                c.seconds += d.path("seconds").asDouble(0);
                c.characters += d.path("characters").asLong(0);
            }
        } catch (RuntimeException e) {
            throw new Unreadable("a day that can't be read: " + e.getMessage(), e);
        }
        return out;
    }

    static String serialize(Map<Bucket, Counts> all) {
        ObjectNode root = Reply.JSON.createObjectNode();
        root.put("version", VERSION);
        ArrayNode days = root.putArray("days");
        List<Bucket> order = new ArrayList<>(all.keySet());
        order.sort(Comparator.comparing(Bucket::day).thenComparing(Bucket::accessor).thenComparing(Bucket::endpoint));
        for (Bucket b : order) {
            Counts c = all.get(b);
            ObjectNode d = days.addObject();
            d.put("day", b.day().toString());
            d.put("accessor", b.accessor());
            d.put("endpoint", b.endpoint());
            d.put("requests", c.requests);
            d.put("seconds", c.seconds);
            d.put("characters", c.characters);
        }
        return Reply.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root);
    }
}
