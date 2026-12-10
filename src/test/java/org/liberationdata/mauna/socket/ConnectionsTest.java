package org.liberationdata.mauna.socket;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ConnectionsTest {

    @Test
    void closingAKeyShutsItsSocketsOnly() {
        AtomicInteger a = new AtomicInteger(), b = new AtomicInteger();
        Connections c = new Connections(id -> true);
        c.register("k1", a::incrementAndGet);
        c.register("k1", a::incrementAndGet);
        c.register("k2", b::incrementAndGet);
        c.close(Set.of("k1"));
        assertEquals(2, a.get());
        assertEquals(0, b.get());
        c.close(Set.of("k1"));
        assertEquals(2, a.get());   // shut once
    }

    @Test
    void aSocketRegisteredAfterItsKeyStoppedIsShutAtOnce() {
        AtomicInteger shut = new AtomicInteger();
        new Connections(id -> false).register("gone", shut::incrementAndGet);
        assertEquals(1, shut.get());
    }

    @Test
    void anUnregisteredSocketIsLeftAlone() {
        AtomicInteger shut = new AtomicInteger();
        Connections c = new Connections(id -> true);
        c.register("k", shut::incrementAndGet).run();
        c.close(Set.of("k"));
        assertEquals(0, shut.get());
    }

    @Test
    void oneSocketFailingToCloseDoesntKeepTheOthersOpen() {
        Set<String> shut = new HashSet<>();
        Connections c = new Connections(id -> true);
        c.register("k", () -> {
            throw new IllegalStateException("already gone");
        });
        c.register("k", () -> shut.add("second"));
        c.register("other", () -> shut.add("other"));
        c.close(new java.util.LinkedHashSet<>(java.util.List.of("k", "other")));
        assertEquals(Set.of("second", "other"), shut);
    }
}
