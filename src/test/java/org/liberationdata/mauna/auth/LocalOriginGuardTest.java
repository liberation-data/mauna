package org.liberationdata.mauna.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

class LocalOriginGuardTest {

    private final LocalOriginGuard loopback = new LocalOriginGuard(true, () -> 54155, Set.of("http://localhost:5173"));

    @Test
    void onLoopbackOnlyALoopbackHostWithThePort() {
        for (String ok : new String[] {"127.0.0.1:54155", "localhost:54155", "LOCALHOST:54155", "[::1]:54155", "[0:0:0:0:0:0:0:1]:54155", "127.9.9.9:54155"})
            assertNull(loopback.admitOrigin("GET", ok, null, null).refusal(), ok);
        for (String bad : new String[] {"evil.example:54155", "127.0.0.1", "127.0.0.1:1", "localhost.evil:54155", "", "128.0.0.1:54155", "[::2]:54155", "[fe80::1%lo]:54155", "[]:54155"})
            assertEquals(403, loopback.admitOrigin("GET", bad, null, null).refusal().status(), bad);
        assertNotNull(loopback.admitOrigin("GET", null, null, null).refusal());
    }

    @Test
    void otherSpellingsOfLoopbackAreRefused() {
        // inet_aton forms, a trailing dot and userinfo: no browser sends them to a loopback URL, so refuse
        for (String bad : new String[] {"127.1:54155", "2130706433:54155", "0x7f.0.0.1:54155", "localhost.:54155",
                "u@localhost:54155", "localhost:054155", "localhost: 54155", "[::1]", "::1:54155"})
            assertNotNull(loopback.admitOrigin("GET", bad, null, null).refusal(), bad);
        assertNull(loopback.admitOrigin("GET", "[::ffff:127.0.0.1]:54155", null, null).refusal());
    }

    @Test
    void onPort80TheHostMayOmitIt() {
        // HTTP clients leave the default port out of Host
        LocalOriginGuard on80 = new LocalOriginGuard(true, () -> 80, Set.of());
        assertNull(on80.admitOrigin("GET", "localhost", null, null).refusal());
        assertNull(on80.admitOrigin("GET", "[::1]", null, null).refusal());
        assertNull(on80.admitOrigin("GET", "localhost:80", null, null).refusal());
        assertNotNull(on80.admitOrigin("GET", "evil.example", null, null).refusal());
        assertNotNull(loopback.admitOrigin("GET", "localhost", null, null).refusal());
    }

    @Test
    void anOpaqueOriginIsRefusedUnlessAllowed() {
        // sandboxed iframes and file: pages send "null"
        assertNotNull(loopback.admitOrigin("GET", "localhost:54155", "null", null).refusal());
        assertNotNull(loopback.admitOrigin("OPTIONS", "localhost:54155", "null", null).refusal());
    }

    @Test
    void offLoopbackAnyHost() {
        LocalOriginGuard open = new LocalOriginGuard(false, () -> 54155, Set.of());
        assertNull(open.admitOrigin("GET", "voice.example", null, null).refusal());
    }

    @Test
    void aPageMustBeFromAnAllowedOrigin() {
        OriginGuard.Admission bad = loopback.admitOrigin("GET", "localhost:54155", "https://evil.example", null);
        assertEquals(403, bad.refusal().status());
        assertFalse(bad.refusal().message().contains("evil"));
        OriginGuard.Admission good = loopback.admitOrigin("GET", "localhost:54155", "http://localhost:5173", null);
        assertNull(good.refusal());
        assertEquals("http://localhost:5173", good.cors().get("Access-Control-Allow-Origin"));
        assertFalse(good.preflight());
    }

    @Test
    void aStarAllowsAnyOrigin() {
        LocalOriginGuard any = new LocalOriginGuard(true, () -> 1, Set.of("*"));
        assertNull(any.admitOrigin("GET", "localhost:1", "https://anything.example", null).refusal());
    }

    @Test
    void anAllowedPreflightIsAnswered() {
        OriginGuard.Admission a = loopback.admitOrigin("OPTIONS", "localhost:54155", "http://localhost:5173",
                "authorization, content-type");
        assertTrue(a.preflight());
        assertEquals("authorization, content-type", a.cors().get("Access-Control-Allow-Headers"));
        assertEquals("Authorization, Content-Type", loopback.admitOrigin("OPTIONS", "localhost:54155",
                "http://localhost:5173", "x\r\ninjected: 1").cors().get("Access-Control-Allow-Headers"));
    }
}
