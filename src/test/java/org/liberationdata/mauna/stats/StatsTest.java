package org.liberationdata.mauna.stats;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class StatsTest {

    private static Timing ok(String model, long engineMs) {
        return new Timing("listen", model, 10, Duration.ofMillis(engineMs + 5), Duration.ofMillis(engineMs), null, null,
                true);
    }

    @Test
    void percentilesPerKindAndModel() {
        Stats s = new Stats();
        for (int i = 1; i <= 100; i++) s.record(ok("a", i));
        s.record(ok("b", 7));
        s.record(new Timing("listen", "a", 10, Duration.ofMillis(3), Duration.ofMillis(2), null, null, false));
        JsonNode stats = s.snapshot().get("stats");
        assertEquals(2, stats.size());
        JsonNode a = stats.get(0);
        assertEquals("a", a.get("model").asString());
        assertEquals(101, a.get("requests").asLong());
        assertEquals(1, a.get("failed").asLong());
        assertEquals(100, a.get("recent").asInt());
        assertEquals(1000, a.get("audio_seconds").asDouble(), 1e-9);
        assertEquals(50, a.get("engine_ms").get("p50").asDouble(), 1e-9);
        assertEquals(95, a.get("engine_ms").get("p95").asDouble(), 1e-9);
        assertEquals(100, a.get("total_ms").get("p95").asDouble(), 1e-9);
        assertEquals(0.0095, a.get("rtf").get("p95").asDouble(), 1e-9);
        assertFalse(a.has("waited_ms"));   // the engine doesn't say
        assertEquals(7, stats.get(1).get("engine_ms").get("p50").asDouble(), 1e-9);
    }

    @Test
    void onlyTheRecentCountForPercentiles() {
        Stats s = new Stats();
        for (int i = 0; i < Stats.RECENT; i++) s.record(ok("a", 1000));
        for (int i = 0; i < Stats.RECENT; i++) s.record(ok("a", 10));
        JsonNode a = s.snapshot().get("stats").get(0);
        assertEquals(2 * Stats.RECENT, a.get("requests").asLong());
        assertEquals(10, a.get("engine_ms").get("p95").asDouble(), 1e-9);
    }

    @Test
    void aModelThatOnlyFailedHasCountsAndNoPercentiles() {
        Stats s = new Stats();
        s.record(new Timing("listen", "a", 1, Duration.ofMillis(3), Duration.ofMillis(2), null, null, false));
        JsonNode a = s.snapshot().get("stats").get(0);
        assertEquals(1, a.get("failed").asLong());
        assertFalse(a.has("total_ms"));
    }

    @Test
    void theRealTimeFactorLeavesOutTheWaitAndTheLoad() {
        Timing t = new Timing("listen", "a", 10, Duration.ofMillis(1600), Duration.ofMillis(1500),
                Duration.ofMillis(800), Duration.ofMillis(200), true);
        assertEquals(0.05, t.realTimeFactor(), 1e-9);
        assertTrue(t.summary().contains("waited 800 ms"), t.summary());
        Stats s = new Stats();
        s.record(t);
        assertEquals(800, s.snapshot().get("stats").get(0).get("waited_ms").get("p50").asDouble(), 1e-9);
    }

    @Test
    void theSummaryHasNumbersOnly() {
        assertEquals("listen a: 10.0 s of audio in 505 ms (RTF 0.050)", ok("a", 500).summary());
        assertEquals("listen a: failed after 3 ms", new Timing("listen", "a", 1, Duration.ofMillis(3),
                Duration.ofMillis(2), null, null, false).summary());
    }
}
