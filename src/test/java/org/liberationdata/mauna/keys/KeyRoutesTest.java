package org.liberationdata.mauna.keys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.mauna.auth.Principal;
import org.liberationdata.mauna.usage.Usage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.MissingNode;
import tools.jackson.databind.node.StringNode;

class KeyRoutesTest {

    private static final JsonNode NONE = MissingNode.getInstance();

    @Test
    void anExpiryIsAnInstantAnOffsetTimeOrADay() {
        assertEquals(Instant.parse("2030-01-01T00:00:00Z"), KeyRoutes.expiry(StringNode.valueOf("2030-01-01T00:00:00Z"),
                NONE));
        assertEquals(Instant.parse("2029-12-31T22:00:00Z"),
                KeyRoutes.expiry(StringNode.valueOf("2030-01-01T00:00:00+02:00"), NONE));
        assertEquals(Instant.parse("2030-01-01T00:00:00Z"), KeyRoutes.expiry(StringNode.valueOf("2030-01-01"), NONE));
        assertNull(KeyRoutes.expiry(NONE, NONE));
        assertThrows(IllegalArgumentException.class, () -> KeyRoutes.expiry(StringNode.valueOf("soon"), NONE));
    }

    @Test
    void aTimeToLiveTooLongIsToldAsTooLong() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> KeyRoutes.expiry(NONE, LongNode.valueOf(400_000_000L)));
        assertTrue(e.getMessage().contains("315360000"), e.getMessage());
    }

    @Test
    void aUsageReportCoversAtMostTheDaysKeptAndTheEdgesOfTheCalendarArentServerErrors(@TempDir Path dir) {
        KeyStore store = new KeyStore(dir, InstantSource.system());
        KeyRoutes routes = new KeyRoutes(store, ids -> {}, new Usage(null, Clock.systemUTC()));
        String path = "/v1/projects/" + store.projectId() + "/usage/breakdown";
        java.util.function.BiFunction<String, String, Integer> status = (start, end) -> routes.handle("GET", path,
                Map.of("start", List.of(start), "end", List.of(end)), null, Principal.MASTER).status();
        assertEquals(200, status.apply("2026-01-01", "2027-02-04"));   // 400 days, both ends included
        assertEquals(400, status.apply("2026-01-01", "2027-02-05"));   // 401
        assertEquals(200, status.apply("+999999999-12-01", "+999999999-12-31"));   // the last days there are
        assertEquals(400, routes.handle("GET", path, Map.of("end", List.of("-999999999-01-01")), null,
                Principal.MASTER).status());
    }
}
