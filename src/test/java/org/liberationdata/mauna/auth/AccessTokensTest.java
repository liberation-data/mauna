package org.liberationdata.mauna.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Base64;
import java.util.EnumSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class AccessTokensTest {

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-10T00:00:00Z"));
    private final InstantSource clock = () -> now.get();
    private final AccessTokens tokens = new AccessTokens(clock);

    @Test
    void aTokenNamesItsHolderAndScopesUntilItExpires() {
        String t = tokens.mint("master", EnumSet.of(Scope.LISTEN, Scope.SPEAK), Duration.ofSeconds(30));
        assertEquals(3, t.split("\\.").length);
        Principal p = tokens.verify(t).orElseThrow();
        assertEquals("master", p.name());
        assertEquals(Set.of(Scope.LISTEN, Scope.SPEAK), p.scopes());
        now.set(now.get().plusSeconds(29));
        assertTrue(tokens.verify(t).isPresent());
        now.set(now.get().plusSeconds(1));
        assertTrue(tokens.verify(t).isEmpty());
    }

    @Test
    void anotherServersTokenOrATamperedOneIsRefused() {
        String t = tokens.mint("master", EnumSet.of(Scope.LISTEN), Duration.ofSeconds(30));
        assertTrue(new AccessTokens(clock).verify(t).isEmpty());   // a restart: a new secret
        String[] parts = t.split("\\.");
        String widened = Base64.getUrlEncoder().withoutPadding().encodeToString(
                new String(Base64.getUrlDecoder().decode(parts[1])).replace("listen", "admin").getBytes());
        assertTrue(tokens.verify(parts[0] + "." + widened + "." + parts[2]).isEmpty());
        assertTrue(tokens.verify(parts[0] + "." + parts[1] + ".!!").isEmpty());
        assertTrue(tokens.verify("not-a-token").isEmpty());
        assertTrue(tokens.verify("").isEmpty());
    }

    @Test
    void anotherAlgorithmIsRefused() {
        String t = tokens.mint("master", EnumSet.of(Scope.LISTEN), Duration.ofSeconds(30));
        String[] parts = t.split("\\.");
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        for (String header : new String[] {"{\"alg\":\"none\",\"typ\":\"JWT\"}", "{\"alg\":\"HS512\",\"typ\":\"JWT\"}",
                "{\"alg\":\"none\"}"}) {
            String h = b64.encodeToString(header.getBytes());
            assertTrue(tokens.verify(h + "." + parts[1] + ".").isEmpty(), header);
            assertTrue(tokens.verify(h + "." + parts[1] + "." + parts[2]).isEmpty(), header);
        }
        assertTrue(tokens.verify(parts[0] + "." + parts[1]).isEmpty());   // no signature at all
        assertTrue(tokens.verify(parts[0] + "." + parts[1] + ".").isEmpty());
    }

    @Test
    void refusesATtlOutOfRange() {
        assertThrows(IllegalArgumentException.class, () -> tokens.mint("m", Set.of(), Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> tokens.mint("m", Set.of(), Duration.ofSeconds(3601)));
        assertTrue(tokens.verify(tokens.mint("m", Set.of(), Duration.ofHours(1))).isPresent());
    }

    @Test
    void aSubSecondTtlIsKept() {
        String t = tokens.mint("m", Set.of(Scope.LISTEN), Duration.ofMillis(500));
        now.set(now.get().plusMillis(499));
        assertTrue(tokens.verify(t).isPresent());
        now.set(now.get().plusMillis(1));
        assertTrue(tokens.verify(t).isEmpty());
    }
}
