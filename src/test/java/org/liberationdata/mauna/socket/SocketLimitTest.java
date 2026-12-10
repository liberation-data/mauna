package org.liberationdata.mauna.socket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class SocketLimitTest {

    @Test
    void aKeyHoldsItsLimitAndAGivenBackSlotIsFreeAgain() {
        SocketLimit limit = new SocketLimit(2, 5);
        Runnable a = limit.take("k1", "member");
        assertNotNull(limit.take("k1", "member"));
        assertNull(limit.take("k1", "member"), "at its limit");
        assertNotNull(limit.take("k2", "member"), "another key's own limit");
        a.run();
        a.run();   // once only
        assertEquals(1, limit.open("k1", "member"));
        assertNotNull(limit.take("k1", "member"));
    }

    @Test
    void theMasterKeysHoldersShareTheirOwnLimit() {
        SocketLimit limit = new SocketLimit(1, 3);
        for (int i = 0; i < 3; i++) assertNotNull(limit.take(null, "master"));
        assertNull(limit.take(null, "master"));
        assertEquals(3, limit.limit(null));
        assertEquals(1, limit.limit("k1"));
    }

    @Test
    void zeroIsNoLimit() {
        SocketLimit limit = new SocketLimit(0, 0);
        for (int i = 0; i < 100; i++) assertNotNull(limit.take("k1", "member"));
        assertThrows(IllegalArgumentException.class, () -> new SocketLimit(-1, 0));
    }
}
