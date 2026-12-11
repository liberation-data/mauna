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

    @Test
    void aSocketWhoseCheckStopsHoldingIsShutAtTheNextRecheckOnce() {
        java.util.concurrent.atomic.AtomicBoolean held = new java.util.concurrent.atomic.AtomicBoolean(true);
        AtomicInteger shut = new AtomicInteger(), other = new AtomicInteger();
        Connections c = Connections.none();
        c.registerHeld(held::get, shut::incrementAndGet);
        c.registerHeld(() -> true, other::incrementAndGet);
        c.recheck();
        assertEquals(0, shut.get());
        held.set(false);
        c.recheck();
        c.recheck();
        assertEquals(1, shut.get());
        assertEquals(0, other.get());
    }

    @Test
    void aSocketRegisteredAfterItsCheckStoppedHoldingIsShutAtOnce() {
        AtomicInteger shut = new AtomicInteger();
        Connections c = Connections.none();
        c.registerHeld(() -> false, shut::incrementAndGet);
        assertEquals(1, shut.get());
        c.recheck();
        assertEquals(1, shut.get());
    }

    @Test
    void anUnregisteredCheckedSocketIsLeftAlone() {
        AtomicInteger shut = new AtomicInteger();
        java.util.concurrent.atomic.AtomicBoolean held = new java.util.concurrent.atomic.AtomicBoolean(true);
        Connections c = Connections.none();
        c.registerHeld(held::get, shut::incrementAndGet).run();
        held.set(false);
        c.recheck();
        assertEquals(0, shut.get());
    }

    @Test
    void aCheckThatFailsShutsItsSocketAndTheOthersAreStillAsked() {
        Set<String> shut = new HashSet<>();
        java.util.concurrent.atomic.AtomicBoolean broken = new java.util.concurrent.atomic.AtomicBoolean();
        Connections c = Connections.none();
        c.registerHeld(() -> {
            if (broken.get()) throw new IllegalStateException("can't tell");
            return true;
        }, () -> shut.add("unknown"));
        c.registerHeld(() -> !broken.get(), () -> {
            shut.add("revoked");
            throw new IllegalStateException("already gone");
        });
        c.registerHeld(() -> !broken.get(), () -> shut.add("also revoked"));
        broken.set(true);
        c.recheck();
        assertEquals(Set.of("unknown", "revoked", "also revoked"), shut);
    }
}
