package org.fornax4j.mauna.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CredentialTest {

    @Test
    void readsTheHeaderSchemesInAnyCase() {
        assertEquals(Optional.of(new Credential(Credential.Scheme.TOKEN, "k1")), Credential.fromHeader("Token k1"));
        assertEquals(Optional.of(new Credential(Credential.Scheme.BEARER, "j.w.t")), Credential.fromHeader("  bearer   j.w.t "));
        assertTrue(Credential.fromHeader("Basic abc").isEmpty());
        assertTrue(Credential.fromHeader("Token").isEmpty());
        assertTrue(Credential.fromHeader("Token   ").isEmpty());
        assertTrue(Credential.fromHeader(null).isEmpty());
    }

    @Test
    void readsBrowserSubprotocols() {
        Credential c = Credential.fromSubprotocols(List.of("token", "k1")).orElseThrow();
        assertEquals(new Credential(Credential.Scheme.TOKEN, "k1"), c);
        assertEquals("token", c.protocol());
        assertEquals("bearer", Credential.fromSubprotocols(List.of("x", "bearer", "j.w.t")).orElseThrow().protocol());
        assertTrue(Credential.fromSubprotocols(List.of("token")).isEmpty());
        assertTrue(Credential.fromSubprotocols(List.of("chat", "v2")).isEmpty());
    }

    @Test
    void readsOpenAIsRealtimeSubprotocolsAsATokenOnly() {
        Credential c = Credential.fromRealtimeSubprotocols(List.of("realtime", "openai-insecure-api-key.j.w.t",
                "openai-beta.realtime-v1")).orElseThrow();
        assertEquals(new Credential(Credential.Scheme.TOKEN_ONLY, "j.w.t"), c);
        assertEquals("realtime", c.protocol());
        assertTrue(Credential.fromRealtimeSubprotocols(List.of("realtime")).isEmpty());
        assertTrue(Credential.fromRealtimeSubprotocols(List.of("realtime", "openai-insecure-api-key.")).isEmpty());
        // Deepgram's forms are a different socket's
        assertTrue(Credential.fromRealtimeSubprotocols(List.of("bearer", "j.w.t")).isEmpty());
        assertTrue(Credential.fromSubprotocols(List.of("realtime", "openai-insecure-api-key.j.w.t")).isEmpty());
    }

    @Test
    void aHeaderCantClaimTheTokenOnlyScheme() {
        assertTrue(Credential.fromHeader("Token_only abc").isEmpty());
    }

    @Test
    void neverShowsItsSecret() {
        assertFalse(new Credential(Credential.Scheme.TOKEN, "s3cret").toString().contains("s3cret"));
    }
}
