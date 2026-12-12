package org.liberationdata.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.hub.HubException;
import org.liberationdata.fornax.hub.ModelSet;

/**
 * The models the mauna command downloads before it starts its server: Mauna's configured listen and speak models, when
 * they are catalogue aliases not on disk, and nothing else. On a hub that stands in for Fornax4j's, so nothing is
 * downloaded.
 */
class ConfiguredModelsTest {

    @TempDir Path dir;

    /** A hub with the sets {@code cached} names on disk, recording what it is asked to pull. */
    static final class FakeHub implements ConfiguredModels.Hub {
        final Set<String> cached = new HashSet<>();
        final List<String> pulled = new ArrayList<>();
        Exception failure;

        @Override public boolean has(ModelSet set) { return cached.contains(set.id()); }

        @Override public void pull(ModelSet set) throws IOException {
            if (failure instanceof IOException io) throw io;
            if (failure != null) throw (RuntimeException) failure;
            pulled.add(set.id());
            cached.add(set.id());
        }
    }

    final FakeHub hub = new FakeHub();
    int hubsMade;

    private static EmbeddedSetup setup(String... pairs) {
        Map<String, String> settings = new HashMap<>();
        for (int i = 0; i < pairs.length; i += 2) settings.put(pairs[i], pairs[i + 1]);
        return new EmbeddedSetup(new InetSocketAddress("127.0.0.1", 0), settings, null, List.of());
    }

    private void pull(EmbeddedSetup setup) throws Main.Refused {
        ConfiguredModels.pull(setup, () -> {
            hubsMade++;
            return hub;
        });
    }

    @Test
    void theConfiguredListenAndSpeakAliasesAreDownloaded() throws Exception {
        pull(setup("MAUNA_LISTEN_MODEL", "whisper-base.en", "MAUNA_SPEAK_MODEL", " kokoro "));
        assertEquals(List.of("whisper-base.en", "kokoro"), hub.pulled);
    }

    @Test
    void aModelOnDiskIsNotDownloadedAgain() throws Exception {
        hub.cached.add("kokoro");
        pull(setup("MAUNA_LISTEN_MODEL", "whisper-base.en", "MAUNA_SPEAK_MODEL", "kokoro"));
        assertEquals(List.of("whisper-base.en"), hub.pulled);
    }

    @Test
    void anAliasByAnotherOfItsNamesIsDownloadedOnce() throws Exception {
        pull(setup("MAUNA_LISTEN_MODEL", "transcription:whisper-base.en"));
        assertEquals(List.of("whisper-base.en"), hub.pulled);
    }

    @Test
    void withNeitherSetNothingIsDownloadedAndNoHubIsMade() throws Exception {
        // Mauna then uses a model already on disk, as it always has
        pull(setup("MAUNA_SPEAK_VOICE", "af_heart"));
        assertEquals(List.of(), hub.pulled);
        assertEquals(0, hubsMade);
    }

    @Test
    void anIdThatIsNoAliasIsNotDownloaded() throws Exception {
        // a path, a model folder, a Hugging Face reference: on disk already, or refused when asked for
        pull(setup("MAUNA_LISTEN_MODEL", "/models/ggml-small.bin", "MAUNA_SPEAK_MODEL",
                "someone/Kokoro-GGUF:F16"));
        assertEquals(List.of(), hub.pulled);
        assertEquals(0, hubsMade);
    }

    @Test
    void aSetOfAKindTheSettingCantUseIsNotDownloaded() throws Exception {
        // a chat model to listen with, a speech-to-text model to speak with: Mauna would refuse them anyway
        pull(setup("MAUNA_LISTEN_MODEL", "qwen3-4b", "MAUNA_SPEAK_MODEL", "whisper-base.en"));
        assertEquals(List.of(), hub.pulled);
        assertEquals(Map.of(), ConfiguredModels.wanted(Map.of("MAUNA_LISTEN_MODEL", "kokoro")));
    }

    @Test
    void onlyMaunasListenAndSpeakModelsAreLookedAt() {
        assertEquals(Set.of("MAUNA_LISTEN_MODEL", "MAUNA_SPEAK_MODEL"), ConfiguredModels.wanted(Map.of(
                "MAUNA_LISTEN_MODEL", "whisper-base.en", "MAUNA_SPEAK_MODEL", "kokoro", "MAUNA_SPEAK_VOICE", "qwen3-4b",
                "MAUNA_HOST", "whisper-large-v3-turbo")).keySet());
    }

    @Test
    void aDownloadTheOperatorMustFixExitsWith2NamingTheModelAndTheHubsReason() {
        for (HubException.Reason reason : List.of(HubException.Reason.OFFLINE, HubException.Reason.ACCESS_DENIED,
                HubException.Reason.DISK_SPACE, HubException.Reason.NOT_FOUND)) {
            hub.failure = new HubException(reason, "ggerganov/whisper.cpp", "whisper-base.en: not on disk,\n  and "
                    + "HF_HUB_OFFLINE is set.");
            Main.Refused e = assertThrows(Main.Refused.class, () -> pull(setup("MAUNA_LISTEN_MODEL", "whisper-base.en")));
            assertEquals(2, e.status(), reason.name());
            assertEquals("mauna: couldn't download whisper-base.en (MAUNA_LISTEN_MODEL): whisper-base.en: not on disk, "
                    + "and HF_HUB_OFFLINE is set.", e.line());
        }
    }

    @Test
    void aHubAddressThatCantBeUsedExitsWith2() {
        hub.failure = new IllegalArgumentException("HF_ENDPOINT isn't a usable address");
        Main.Refused e = assertThrows(Main.Refused.class, () -> pull(setup("MAUNA_SPEAK_MODEL", "kokoro")));
        assertEquals(2, e.status());
        assertEquals("mauna: couldn't download kokoro (MAUNA_SPEAK_MODEL): HF_ENDPOINT isn't a usable address",
                e.line());
    }

    @Test
    void aDownloadWorthTryingAgainExitsWith1() {
        hub.failure = new IOException("Connection reset");
        Main.Refused e = assertThrows(Main.Refused.class, () -> pull(setup("MAUNA_SPEAK_MODEL", "kokoro")));
        assertEquals(1, e.status());
        assertEquals("mauna: couldn't download kokoro (MAUNA_SPEAK_MODEL): Connection reset", e.line());

        hub.failure = new HubException(HubException.Reason.RATE_LIMITED, "hexgrad/Kokoro", "the Hub says 429");
        assertEquals(1, assertThrows(Main.Refused.class, () -> pull(setup("MAUNA_SPEAK_MODEL", "kokoro"))).status());

        hub.failure = new IOException();
        assertTrue(assertThrows(Main.Refused.class, () -> pull(setup("MAUNA_SPEAK_MODEL", "kokoro"))).line()
                .endsWith("): IOException"));
    }

    @Test
    void aFailedDownloadStopsTheStartThroughMainWithItsLine() {
        hub.failure = new HubException(HubException.Reason.ACCESS_DENIED, "some/repo", "accept the terms first");
        Main.Refused e = assertThrows(Main.Refused.class, () -> Main.start(env("MAUNA_SPEAK_MODEL", "kokoro"),
                Map.of(), setup -> {
                    pull(setup);
                    throw new AssertionError("no server once a download fails");
                }));
        assertEquals(2, e.status());
        assertEquals("mauna: couldn't download kokoro (MAUNA_SPEAK_MODEL): accept the terms first", e.line());
    }

    @Test
    void overARemoteServerNothingIsDownloaded() throws Exception {
        // the models are the remote server's: mauna downloads nothing, and starts no server of its own
        List<EmbeddedSetup> embedded = new ArrayList<>();
        try (Main.Running r = Main.start(env("MAUNA_PORT", "0", "MAUNA_LISTEN_MODEL", "whisper-base.en",
                "MAUNA_SPEAK_MODEL", "kokoro", "FORNAX_SERVER", "http://127.0.0.1:9"), Map.of(), setup -> {
                    embedded.add(setup);
                    pull(setup);
                    return () -> {};
                })) {
            assertFalse(r == null);
        }
        assertEquals(List.of(), embedded);
        assertEquals(List.of(), hub.pulled);
        assertEquals(0, hubsMade);
    }

    private Map<String, String> env(String... pairs) {
        Map<String, String> env = new HashMap<>(Map.of("MAUNA_DATA_DIR", dir.resolve("mauna").toString()));
        for (int i = 0; i < pairs.length; i += 2) env.put(pairs[i], pairs[i + 1]);
        return env;
    }
}
