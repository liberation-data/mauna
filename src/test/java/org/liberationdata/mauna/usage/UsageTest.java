package org.liberationdata.mauna.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.mauna.data.DataFile;
import tools.jackson.databind.JsonNode;

class UsageTest {

    @TempDir
    Path dir;

    private static final LocalDate DAY = LocalDate.of(2026, 12, 10);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-10T12:00:00Z"), ZoneOffset.UTC);

    private static JsonNode row(JsonNode report, int i) { return report.get("results").get(i); }

    /** A request started and served, as one that is answered is. */
    private static Usage.Meter served(Usage u, String accessor, String endpoint) {
        Usage.Meter m = u.start(accessor, endpoint);
        m.served();
        return m;
    }

    @Test
    void aRequestCountsOnceWhenServedAndNotAtAllIfRefused() {
        Usage u = new Usage(null, clock);
        u.start("k1", "listen");   // refused: bad audio, say
        Usage.Meter m = u.start("k1", "listen");
        assertEquals(0, row(u.breakdown(DAY, DAY, null, null, null), 0).get("requests").asLong());
        m.served();
        m.served();
        m.heard(36);
        assertEquals(1, row(u.breakdown(DAY, DAY, null, null, null), 0).get("requests").asLong());
        assertEquals(0.01, row(u.breakdown(DAY, DAY, null, null, null), 0).get("hours").asDouble(), 1e-9);
    }

    @Test
    void countsRequestsHoursAndCharactersInDeepgramsShape() {
        Usage u = new Usage(null, clock);
        served(u, "k1", "listen").heard(1800);
        served(u, "k1", "speak").spoke(120);
        served(u, "master", "listen").heard(-5);   // nothing heard: no hours, still a request
        JsonNode all = u.breakdown(DAY, DAY, null, null, null);
        assertEquals("day", all.get("resolution").get("units").asString());
        assertEquals(1, all.get("results").size());
        assertEquals(0.5, row(all, 0).get("hours").asDouble(), 1e-9);
        assertEquals(120, row(all, 0).get("tts_characters").asLong());
        assertEquals(3, row(all, 0).get("requests").asLong());
        JsonNode byAccessor = u.breakdown(DAY, DAY, "accessor", null, null);
        assertEquals("k1", row(byAccessor, 0).get("grouping").get("accessor").asString());
        assertEquals(2, row(byAccessor, 0).get("requests").asLong());
        assertEquals("master", row(byAccessor, 1).get("grouping").get("accessor").asString());
        JsonNode speak = u.breakdown(DAY, DAY, "endpoint", "k1", "speak");
        assertEquals(1, speak.get("results").size());
        assertEquals("speak", row(speak, 0).get("grouping").get("endpoint").asString());
        assertEquals(0, u.breakdown(DAY.plusDays(1), DAY.plusDays(2), null, null, null).get("results").get(0)
                .get("requests").asLong());
    }

    @Test
    void twoMaunasOnOneFolderAddUpAndAFreshOneReadsTheTotal() {
        DataFile file = new DataFile(dir.resolve("usage.json"));
        Usage a = new Usage(file, clock), b = new Usage(file, clock);
        served(a, "k1", "listen").heard(3600);
        served(b, "k1", "listen").heard(3600);
        a.flush();
        b.flush();
        a.flush();   // nothing new: nothing changes
        JsonNode total = new Usage(file, clock).breakdown(DAY, DAY, null, null, null);
        assertEquals(2.0, row(total, 0).get("hours").asDouble(), 1e-9);
        assertEquals(2, row(total, 0).get("requests").asLong());
    }

    @Test
    void oldDaysAreDroppedWhenFlushed() throws Exception {
        DataFile file = new DataFile(dir.resolve("usage.json"));
        Usage old = new Usage(file, Clock.fixed(Instant.parse("2025-01-01T00:00:00Z"), ZoneOffset.UTC));
        served(old, "k1", "listen");
        old.flush();
        Usage now = new Usage(file, clock);
        served(now, "k1", "listen");
        now.flush();
        String text = Files.readString(dir.resolve("usage.json"));
        assertTrue(!text.contains("2025-01-01") && text.contains("2026-12-10"), text);
    }

    @Test
    void aFlushThatFailsKeepsItsCountsForTheNext() throws Exception {
        Path blocked = dir.resolve("not-a-folder");
        Files.writeString(blocked, "a file where the folder should be");
        Usage u = new Usage(new DataFile(blocked.resolve("usage.json")), clock);
        served(u, "k1", "listen").heard(60);
        u.flush();   // fails: logged
        assertEquals(1, row(u.breakdown(DAY, DAY, null, null, null), 0).get("requests").asLong());
    }

    @Test
    void aFileGoneBadIsLoggedAndCountingGoesOn() throws Exception {
        Files.writeString(dir.resolve("usage.json"), "nonsense");
        Usage u = new Usage(new DataFile(dir.resolve("usage.json")), clock);
        served(u, "k1", "listen");
        assertEquals(1, row(u.breakdown(DAY, DAY, null, null, null), 0).get("requests").asLong());
    }

    @Test
    void theFileKeepsKeepDaysTodayIncluded() throws Exception {
        DataFile file = new DataFile(dir.resolve("usage.json"));
        LocalDate oldest = DAY.minusDays(Usage.KEEP_DAYS - 1);
        for (LocalDate d : List.of(oldest.minusDays(1), oldest)) {
            Usage then = new Usage(file, Clock.fixed(d.atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC));
            served(then, "k1", "listen");
            then.flush();
        }
        Usage now = new Usage(file, clock);
        served(now, "k1", "listen");
        now.flush();
        String text = Files.readString(dir.resolve("usage.json"));
        assertTrue(!text.contains(oldest.minusDays(1).toString()) && text.contains(oldest.toString()), text);
    }

    @Test
    void useMeteredAfterCloseStillReachesTheFile() {
        DataFile file = new DataFile(dir.resolve("usage.json"));
        Usage u = new Usage(file, clock);
        Usage.Meter m = served(u, "k1", "speak");
        u.close();
        m.spoke(5);   // a session still ending as Mauna stops
        served(u, "k1", "listen").heard(36);
        JsonNode r = new Usage(file, clock).breakdown(DAY, DAY, null, null, null);
        assertEquals(5, row(r, 0).get("tts_characters").asLong());
        assertEquals(2, row(r, 0).get("requests").asLong());
        assertEquals(0.01, row(r, 0).get("hours").asDouble(), 1e-9);
    }

    @Test
    void aReportWhileAFlushIsUnderWayCountsEverything() throws Exception {
        Usage u = new Usage(new DataFile(dir.resolve("usage.json")), clock);
        AtomicLong counted = new AtomicLong(), low = new AtomicLong(Long.MAX_VALUE);
        Thread reporter = Thread.ofPlatform().start(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                long before = counted.get();
                long seen = row(u.breakdown(DAY, DAY, null, null, null), 0).get("requests").asLong();
                low.accumulateAndGet(seen - before, Math::min);
            }
        });
        try {
            for (int i = 0; i < 200; i++) {
                served(u, "k1", "listen");
                counted.incrementAndGet();
                u.flush();
            }
        } finally {
            reporter.interrupt();
            reporter.join();
        }
        assertTrue(low.get() >= 0, "a report missed " + -low.get() + " requests");
    }

    @Test
    void groupedRowsCarryTheFiltersAndNoRowsAreMadeForWhatTheFiltersExclude() {
        Usage u = new Usage(null, clock);
        served(u, "k1", "listen");
        served(u, "k2", "speak");
        JsonNode r = u.breakdown(DAY, DAY, "endpoint", "k1", null);
        assertEquals(1, r.get("results").size());
        assertEquals("listen", row(r, 0).get("grouping").get("endpoint").asString());
        assertEquals("k1", row(r, 0).get("grouping").get("accessor").asString());
        assertEquals(0, u.breakdown(DAY, DAY, "accessor", "k3", null).get("results").size());
    }

    /** Collects what Usage logs, through java.util.logging, where System.Logger goes without another provider. */
    private static List<String> logged(Runnable run) {
        List<String> out = new ArrayList<>();
        Logger log = Logger.getLogger(Usage.class.getName());
        Handler h = new Handler() {
            @Override
            public void publish(LogRecord r) { out.add(r.getMessage()); }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        log.addHandler(h);
        try {
            run.run();
        } finally {
            log.removeHandler(h);
        }
        return out;
    }

    private List<Path> setAside() throws Exception {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(f -> f.getFileName().toString().startsWith("usage.json.unreadable-")).toList();
        }
    }

    @Test
    void aFileThatIsntAUsageFileIsSetAsideOnceAndAFreshOneStarted() throws Exception {
        for (String bad : List.of("nonsense", "{\"days\":[]}", "{\"version\":1,\"days\":[{\"day\":\"someday\"}]}")) {
            Path usage = dir.resolve("usage.json");
            Files.writeString(usage, bad);
            Usage u = new Usage(new DataFile(usage), clock);
            served(u, "k1", "listen");
            List<String> log = logged(u::flush);
            assertTrue(log.stream().anyMatch(m -> m.contains("usage.json.unreadable-20261210T120000Z")), bad + log);
            assertEquals(List.of(dir.resolve("usage.json.unreadable-20261210T120000Z")), setAside(), bad);
            assertEquals(bad, Files.readString(setAside().get(0)));
            served(u, "k1", "listen");
            u.flush();   // the fresh file is read: nothing more set aside
            assertEquals(1, setAside().size());
            assertEquals(2, row(new Usage(new DataFile(usage), clock).breakdown(DAY, DAY, null, null, null), 0)
                    .get("requests").asLong(), bad);
            Files.delete(setAside().get(0));
        }
    }

    @Test
    void aNewerFormatIsLeftAloneLoggedOnceAndCountedInMemoryForTheDaysKept() throws Exception {
        Path usage = dir.resolve("usage.json");
        String newer = "{\"version\":2,\"something\":\"else\"}";
        Files.writeString(usage, newer);
        Instant[] now = {Instant.parse("2025-01-01T12:00:00Z")};
        Clock moving = new Clock() {
            @Override
            public java.time.ZoneId getZone() { return ZoneOffset.UTC; }

            @Override
            public Clock withZone(java.time.ZoneId zone) { return this; }

            @Override
            public Instant instant() { return now[0]; }
        };
        List<String> log = new ArrayList<>();
        Usage[] u = new Usage[1];
        log.addAll(logged(() -> u[0] = new Usage(new DataFile(usage), moving)));
        served(u[0], "k1", "listen");
        log.addAll(logged(u[0]::flush));
        now[0] = Instant.parse("2026-12-10T12:00:00Z");   // long enough for the first day to go
        served(u[0], "k1", "listen").heard(3600);
        log.addAll(logged(u[0]::flush));
        log.addAll(logged(u[0]::close));
        assertEquals(1, log.stream().filter(m -> m.contains("format 2")).count(), log.toString());
        assertEquals(newer, Files.readString(usage));
        assertEquals(List.of(), setAside());
        JsonNode r = u[0].breakdown(LocalDate.of(2025, 1, 1), DAY.minusDays(1), null, null, null);
        assertEquals(0, row(r, 0).get("requests").asLong(), "a day older than kept is dropped from memory too");
        r = u[0].breakdown(DAY, DAY, null, null, null);
        assertEquals(1, row(r, 0).get("requests").asLong());
        assertEquals(1.0, row(r, 0).get("hours").asDouble(), 1e-9);
    }
}
