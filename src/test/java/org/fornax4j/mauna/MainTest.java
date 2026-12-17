package org.fornax4j.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * How the mauna command starts Mauna: where it routes (a Fornax4j server of its own, or Mauna on its own over a remote
 * one), and what a start that fails exits with and says. The embedded server itself is tested in src/pluginTest.
 */
class MainTest {

    @TempDir Path dir;

    /** The setups given to the embedded server, which this stands in for. */
    final List<EmbeddedSetup> embedded = new ArrayList<>();
    final Main.Running running = () -> {};

    private Map<String, String> env(String... pairs) {
        Map<String, String> env = new HashMap<>(Map.of("MAUNA_DATA_DIR", dir.resolve("mauna").toString()));
        for (int i = 0; i < pairs.length; i += 2) env.put(pairs[i], pairs[i + 1]);
        return env;
    }

    private Main.Running start(Map<String, String> env, Map<String, String> properties) throws Main.Refused {
        return Main.start(env, properties, setup -> {
            embedded.add(setup);
            return running;
        });
    }

    private static boolean remote(Map<String, String> env, Map<String, String> properties) {
        return Main.remote(Main.fornaxSettings(env, properties), env, properties);
    }

    @Test
    void onThisMachineMaunaRunsInAServerOfItsOwn() throws Exception {
        assertSame(running, start(env("MAUNA_PORT", "8095", "MAUNA_API_KEY", "k"), Map.of()));
        assertEquals(1, embedded.size());
        assertEquals(8095, embedded.get(0).listen().getPort());
        assertEquals("k", embedded.get(0).apiKey());
    }

    @Test
    void aRemoteServerIsAnyFornaxSettingNamingOneButLocal() {
        assertFalse(remote(Map.of(), Map.of()));
        assertFalse(remote(Map.of("FORNAX_SERVER", "local"), Map.of()));
        assertFalse(remote(Map.of("FORNAX_SERVER", " "), Map.of()));
        assertTrue(remote(Map.of("FORNAX_SERVER", "http://gpu-box:8080"), Map.of()));
        assertTrue(remote(Map.of(), Map.of("fornax.server", "https://gpu-box")));
        assertTrue(remote(Map.of("FORNAX_MODEL_KOKORO_SERVER", "https://gpu-box"), Map.of()));
        assertFalse(remote(Map.of("FORNAX_MODEL_KOKORO_SERVER", "LOCAL"), Map.of()));
        assertTrue(remote(Map.of(), Map.of("fornax.model.whisper-base.en.server", "https://gpu-box")));
        // the model's own key alone names no server
        assertFalse(remote(Map.of("FORNAX_MODEL_KOKORO_API_KEY", "k"), Map.of()));
        var e = assertThrows(IllegalArgumentException.class, () -> remote(Map.of("FORNAX_SERVER", "gpu-box"), Map.of()));
        assertTrue(e.getMessage().contains("FORNAX_SERVER"), e.getMessage());
    }

    @Test
    void overARemoteServerMaunaRunsOnItsOwnAsBefore() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = s.getLocalPort();
        }
        // nothing listens on port 9 of this machine: Mauna starts all the same, saying so in the log
        try (Main.Running r = start(env("MAUNA_PORT", Integer.toString(port), "FORNAX_SERVER", "http://127.0.0.1:9"),
                Map.of())) {
            assertEquals(List.of(), embedded);
            assertNotSame(running, r);
            HttpResponse<String> h = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/health")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, h.statusCode());
        }
    }

    @Test
    void overARemoteServerABusyPortExitsWith1() throws Exception {
        try (ServerSocket busy = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Main.Refused e = assertThrows(Main.Refused.class, () -> start(env("MAUNA_PORT",
                    Integer.toString(busy.getLocalPort()), "FORNAX_SERVER", "http://127.0.0.1:9"), Map.of()));
            assertEquals(1, e.status());
            assertTrue(e.line().startsWith("mauna: "), e.line());
        }
    }

    @Test
    void pastLoopbackWithoutMaunaApiKeyExitsWith2BeforeAnyServer() {
        Main.Refused e = assertThrows(Main.Refused.class, () -> start(env("MAUNA_HOST", "0.0.0.0"), Map.of()));
        assertEquals(2, e.status());
        assertTrue(e.line().startsWith("mauna: Mauna binds to 0.0.0.0") && e.line().contains("MAUNA_API_KEY"),
                e.line());
        assertEquals(List.of(), embedded);
    }

    @Test
    void overARemoteServerMaunasOwnGuardStillTakesPerUserKeys() throws Exception {
        // the guard is Mauna's own there, as before: only the embedded server needs MAUNA_API_KEY
        Main.Refused e = assertThrows(Main.Refused.class,
                () -> start(env("MAUNA_HOST", "0.0.0.0", "FORNAX_SERVER", "http://127.0.0.1:9"), Map.of()));
        assertTrue(e.line().contains("per-user keys"), e.line());
    }

    @Test
    void overARemoteServerABadMaunaPreloadIsStillRefused() {
        Main.Refused e = assertThrows(Main.Refused.class,
                () -> start(env("MAUNA_PRELOAD", "lazy", "FORNAX_SERVER", "http://127.0.0.1:9"), Map.of()));
        assertEquals(2, e.status());
        assertEquals("mauna: MAUNA_PRELOAD must be on or off, not \"lazy\"", e.line());
    }

    @Test
    void aSettingMaunaRefusesExitsWith2() {
        Main.Refused e = assertThrows(Main.Refused.class, () -> start(env("MAUNA_PORT", "eighty"), Map.of()));
        assertEquals(2, e.status());
        assertEquals("mauna: MAUNA_PORT must be a port number, not \"eighty\"", e.line());
    }

    @Test
    void theEmbeddedServersFailuresExitAsMaunasOwn() {
        record Case(Exception thrown, int status) {}
        for (Case c : List.of(new Case(new IOException("Failed to bind to /127.0.0.1:54155"), 1),
                new Case(new IllegalStateException("another Mauna is using the data folder /d"), 2),
                new Case(new IllegalArgumentException("MAUNA_SPEAK_MODEL must not be blank"), 2))) {
            Main.Refused e = assertThrows(Main.Refused.class, () -> Main.start(env(), Map.of(), setup -> {
                if (c.thrown() instanceof IOException io) throw io;
                throw (RuntimeException) c.thrown();
            }));
            assertEquals(c.status(), e.status());
            assertEquals("mauna: " + c.thrown().getMessage(), e.line());
        }
    }

    @Test
    void aBugIsThrownOnWithItsStackTrace() {
        NullPointerException bug = new NullPointerException("a bug");
        assertSame(bug, assertThrows(NullPointerException.class, () -> Main.start(env(), Map.of(), setup -> {
            throw bug;
        })));
        assertNull(Main.refused(bug));
    }
}
