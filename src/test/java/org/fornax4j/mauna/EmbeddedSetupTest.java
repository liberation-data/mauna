package org.fornax4j.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** What the mauna command gives the Fornax4j server it embeds, from Mauna's environment. */
class EmbeddedSetupTest {

    private static EmbeddedSetup of(String... pairs) {
        Map<String, String> env = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) env.put(pairs[i], pairs[i + 1]);
        return EmbeddedSetup.of(MaunaConfig.fromEnvironment(env), env);
    }

    @Test
    void nothingSetIsMaunasDefaults() {
        EmbeddedSetup s = of();
        assertEquals(new InetSocketAddress("127.0.0.1", MaunaConfig.DEFAULT_PORT), s.listen());
        assertEquals(Map.of(), s.settings());
        assertNull(s.apiKey());
        assertEquals(List.of(), s.corsOrigins());
    }

    @Test
    void maunaHostAndPortAreWhereItListensIpv6Included() {
        EmbeddedSetup s = of("MAUNA_HOST", "::1", "MAUNA_PORT", "8095");
        assertTrue(s.listen().getAddress() instanceof Inet6Address, s.listen().toString());
        assertTrue(s.listen().getAddress().isLoopbackAddress());
        assertFalse(s.listen().isUnresolved());
        assertEquals(8095, s.listen().getPort());
        assertTrue(of("MAUNA_HOST", "localhost").listen().getAddress().isLoopbackAddress());
    }

    @Test
    void theOtherSettingsArePassedUnderTheirOwnNamesOnlyWhenSet() {
        EmbeddedSetup s = of("MAUNA_LISTEN_MODEL", "whisper", "MAUNA_SPEAK_MODEL", "kokoro", "MAUNA_SPEAK_VOICE", " ",
                "MAUNA_DATA_DIR", "/srv/mauna", "MAUNA_MAX_SOCKETS_PER_KEY", "2", "MAUNA_MAX_SOCKETS_MASTER", "0",
                "MAUNA_HOST", "127.0.0.1", "MAUNA_PORT", "9", "MAUNA_ALLOWED_ORIGINS", "*", "HOME", "/home/someone");
        assertEquals(Map.of("MAUNA_LISTEN_MODEL", "whisper", "MAUNA_SPEAK_MODEL", "kokoro", "MAUNA_DATA_DIR",
                "/srv/mauna", "MAUNA_MAX_SOCKETS_PER_KEY", "2", "MAUNA_MAX_SOCKETS_MASTER", "0"), s.settings());
    }

    @Test
    void theKeyIsTheServersNeverASetting() {
        EmbeddedSetup s = of("MAUNA_API_KEY", "the-key", "MAUNA_SPEAK_MODEL", "kokoro");
        assertEquals("the-key", s.apiKey());
        assertEquals(Map.of("MAUNA_SPEAK_MODEL", "kokoro"), s.settings());
        assertFalse(s.toString().contains("the-key"), s.toString());
    }

    @Test
    void theAllowedOriginsAreTheServersOneByOne() {
        assertEquals(List.of("http://localhost:5173", "https://app.example"),
                of("MAUNA_ALLOWED_ORIGINS", "https://App.example, http://localhost:5173").corsOrigins());
        assertEquals(List.of("*"), of("MAUNA_ALLOWED_ORIGINS", "*").corsOrigins());
    }

    @Test
    void thePluginReadsTheSettingsAsMaunaOnItsOwnReadsTheEnvironment() {
        Map<String, String> env = Map.of("MAUNA_LISTEN_MODEL", " whisper ", "MAUNA_SPEAK_VOICE", "af_heart",
                "MAUNA_DATA_DIR", "/srv/mauna", "MAUNA_MAX_SOCKETS_MASTER", "3", "MAUNA_PORT", "9",
                "MAUNA_SPEAK_PRONOUNCE", "Kea=Kay-ah", "MAUNA_WORKING_SOUND", "hum", "MAUNA_WORKING_LEVEL", "-36");
        MaunaConfig own = MaunaConfig.fromEnvironment(env);
        EmbeddedSetup s = EmbeddedSetup.of(own, env);
        assertEquals(own, MaunaPlugin.config(s.settings(), s.listen(), Map.of()));
    }

    @Test
    void pastLoopbackWithoutMaunaApiKeyIsRefusedInMaunasWords() {
        var e = assertThrows(IllegalArgumentException.class, () -> of("MAUNA_HOST", "0.0.0.0"));
        assertTrue(e.getMessage().contains("0.0.0.0") && e.getMessage().contains("MAUNA_API_KEY"), e.getMessage());
        assertEquals("0.0.0.0", of("MAUNA_HOST", "0.0.0.0", "MAUNA_API_KEY", "k").listen().getAddress()
                .getHostAddress());
    }

    @Test
    void aHostThatDoesntResolveIsRefused() {
        var e = assertThrows(IllegalArgumentException.class, () -> of("MAUNA_HOST", "no-such-host.invalid"));
        assertTrue(e.getMessage().contains("no-such-host.invalid"), e.getMessage());
    }

    @Test
    void theListenAndSpeakModelsArePreloadedEachOnceUnlessPreloadIsOff() {
        assertEquals(List.of("whisper-base.en", "kokoro"),
                of("MAUNA_LISTEN_MODEL", " whisper-base.en ", "MAUNA_SPEAK_MODEL", "kokoro").preload());
        assertEquals(List.of("kokoro"), of("MAUNA_SPEAK_MODEL", "kokoro").preload());
        assertEquals(List.of("same"), of("MAUNA_LISTEN_MODEL", "same", "MAUNA_SPEAK_MODEL", "same").preload());
        assertEquals(List.of(), of().preload(), "neither set: Mauna takes whichever loads first, as before");
        assertEquals(List.of("kokoro"), of("MAUNA_SPEAK_MODEL", "kokoro", "MAUNA_PRELOAD", " ON ").preload());
        assertEquals(List.of("kokoro"), of("MAUNA_SPEAK_MODEL", "kokoro", "MAUNA_PRELOAD", " ").preload());
        assertEquals(List.of(), of("MAUNA_LISTEN_MODEL", "whisper-base.en", "MAUNA_PRELOAD", "Off").preload());
        assertTrue(of("MAUNA_SPEAK_MODEL", "kokoro").toString().contains("preload=[kokoro]"));
    }

    @Test
    void aCatalogueModelOfAKindMaunaCantUseThereIsNotPreloaded() {
        // as it isn't downloaded (ConfiguredModels): it would be fetched and loaded only to be refused
        assertEquals(List.of("kokoro"), of("MAUNA_LISTEN_MODEL", "qwen3-4b", "MAUNA_SPEAK_MODEL", "kokoro").preload());
        assertEquals(List.of("kokoro"), of("MAUNA_LISTEN_MODEL", "kokoro", "MAUNA_SPEAK_MODEL", "kokoro").preload());
        assertEquals(List.of("whisper-base.en"),
                of("MAUNA_LISTEN_MODEL", "whisper-base.en", "MAUNA_SPEAK_MODEL", "whisper-base.en").preload());
        // a reference or path can't be told apart before it is on disk: preloaded as named
        assertEquals(List.of("org/whisper-gguf:Q8_0"), of("MAUNA_LISTEN_MODEL", "org/whisper-gguf:Q8_0").preload());
    }

    @Test
    void preloadIsOnOrOffAndNeverPassedToThePlugin() {
        var e = assertThrows(IllegalArgumentException.class, () -> of("MAUNA_PRELOAD", "lazy"));
        assertEquals("MAUNA_PRELOAD must be on or off, not \"lazy\"", e.getMessage());
        assertEquals(Map.of(), of("MAUNA_PRELOAD", "off").settings(), "only the mauna command reads it");
    }
}
