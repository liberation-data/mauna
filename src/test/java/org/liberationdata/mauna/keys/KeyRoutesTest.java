package org.liberationdata.mauna.keys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;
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
}
