package org.fornax4j.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.fornax4j.mauna.PluginInServerTest.listen;
import static org.fornax4j.mauna.PluginInServerTest.speak;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Speaker;
import org.fornax4j.api.Speech;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelFolders;

/**
 * The {@code mauna} command as it runs Mauna on this machine ({@link Main#start}): a Fornax4j server embedded in it,
 * on stand-in models ({@link StandInServer}), with Mauna as its plugin, from Mauna's own environment.
 */
class MaunaCommandTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @TempDir Path dir;
    Main.Running running;

    @AfterEach
    void stop() {
        if (running != null) running.close();
    }

    /**
     * Mauna's environment: its data folder in the test's, never the user's, no preloading (a server on stand-ins
     * refuses models to load at start), and {@code more}, in pairs.
     */
    private Map<String, String> env(String... more) {
        Map<String, String> env = new HashMap<>(Map.of("MAUNA_DATA_DIR", dir.resolve("mauna").toString(),
                "MAUNA_PRELOAD", "off"));
        for (int i = 0; i < more.length; i += 2) env.put(more[i], more[i + 1]);
        return env;
    }

    private static Main.Running start(Map<String, String> env) throws Main.Refused {
        return Main.start(env, Map.of(), setup -> EmbeddedServer.start(setup, StandInServer::on));
    }

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return s.getLocalPort();
        }
    }

    @Test
    void runsMaunaInAServerOfItsOwnAtMaunaPortWithMaunaApiKeyOpeningBoth() throws Exception {
        int port = freePort();
        running = start(env("MAUNA_PORT", Integer.toString(port), "MAUNA_API_KEY", "the-key",
                "MAUNA_SPEAK_MODEL", "kokoro", "MAUNA_LISTEN_MODEL", "whisper"));
        EmbeddedServer server = assertInstanceOf(EmbeddedServer.class, running);
        assertTrue(server.url().matches("http://127\\.0\\.0\\.1:\\d+/v1"), server.url());
        assertTrue(server.port() != port);

        // the server's /health lists Mauna at MAUNA_PORT, and asks for the key
        String health = get("http://127.0.0.1:" + server.port() + "/health", "Bearer the-key").body();
        String maunaUrl = "http://127.0.0.1:" + port;
        assertTrue(health.contains("\"name\":\"mauna\"") && health.contains("\"url\":\"" + maunaUrl + "/\""), health);
        assertEquals(401, get(server.url() + "/models", null).statusCode());
        assertEquals(200, get(server.url() + "/models", "Bearer the-key").statusCode());

        // Mauna takes MAUNA_API_KEY as Deepgram's clients send it, and nothing without it
        assertEquals(401, speak(maunaUrl, null).statusCode());
        HttpResponse<byte[]> spoken = speak(maunaUrl, "Token the-key");
        assertEquals(200, spoken.statusCode(), new String(spoken.body()));
        assertEquals("kokoro", spoken.headers().firstValue("dg-model-name").orElseThrow());
        assertEquals(44 + 2 * StandInServer.SPOKEN_SAMPLES, spoken.body().length);
        HttpResponse<byte[]> heard = listen(maunaUrl, "Token the-key");
        String transcript = new String(heard.body());
        assertEquals(200, heard.statusCode(), transcript);
        assertTrue(transcript.contains("\"transcript\":\"" + StandInServer.HEARD + "\""), transcript);
    }

    /** Posts the fixture {@code name} to Mauna's {@code /v1/listen}, as it comes. */
    private static HttpResponse<byte[]> listenTo(String maunaUrl, String name) throws Exception {
        byte[] body;
        try (var in = MaunaCommandTest.class.getResourceAsStream(name)) {
            body = in.readAllBytes();
        }
        return PluginInServerTest.post(maunaUrl + "/v1/listen", null, "application/octet-stream", body);
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void compressedUploadsAreDecodedByTheServerMaunaRunsIn() throws Exception {
        // 440 Hz tones Fornax4j's fornax-av tests decode too: a second of each, but half one of FLAC and μ-law
        int port = freePort();
        running = start(env("MAUNA_PORT", Integer.toString(port)));
        String maunaUrl = "http://127.0.0.1:" + port;
        Map<String, Double> seconds = Map.of("tone.ogg", 1.0, "tone.mp3", 1.0, "tone.webm", 1.0, "tone.flac", 0.5,
                "tone-mulaw.wav", 0.5);
        for (var e : seconds.entrySet()) {
            HttpResponse<byte[]> r = listenTo(maunaUrl, e.getKey());
            String body = new String(r.body());
            assertEquals(200, r.statusCode(), e.getKey() + ": " + body);
            assertTrue(body.contains("\"transcript\":\"" + StandInServer.HEARD.toLowerCase(java.util.Locale.ROOT)
                    .replaceAll("[.,]", "") + "\""), body);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"duration\":([0-9.]+)").matcher(body);
            assertTrue(m.find(), body);
            assertEquals(e.getValue(), Double.parseDouble(m.group(1)), 0.06, e.getKey());
        }
        // AAC in MP4 the server's build doesn't read: a 415, as before
        HttpResponse<byte[]> m4a = listenTo(maunaUrl, "tone.m4a");
        assertEquals(415, m4a.statusCode(), new String(m4a.body()));
        assertTrue(new String(m4a.body()).contains("MP4 audio isn't read"), new String(m4a.body()));
    }

    @Test
    void withoutAKeyMaunaAndTheServerAnswerThisMachine() throws Exception {
        int port = freePort();
        running = start(env("MAUNA_PORT", Integer.toString(port), "MAUNA_SPEAK_MODEL", "kokoro"));
        assertEquals(200, speak("http://127.0.0.1:" + port, null).statusCode());
        assertEquals(200, get(((EmbeddedServer) running).url() + "/models", null).statusCode());
    }

    @Test
    void pastLoopbackMaunaApiKeyIsTheServersKeySoItsGuardLetsMaunaListenThere() throws Exception {
        int port = freePort();
        running = start(env("MAUNA_HOST", "0.0.0.0", "MAUNA_PORT", Integer.toString(port), "MAUNA_API_KEY",
                "the-key", "MAUNA_SPEAK_MODEL", "kokoro"));
        EmbeddedServer server = (EmbeddedServer) running;
        // the server's own listener stays on loopback, and takes the key alone
        assertTrue(server.url().startsWith("http://127.0.0.1:"), server.url());
        assertEquals(401, get(server.url() + "/models", null).statusCode());
        assertEquals(200, get(server.url() + "/models", "Bearer the-key").statusCode());
        String maunaUrl = "http://127.0.0.1:" + port;
        assertEquals(401, speak(maunaUrl, null).statusCode());
        assertEquals(200, speak(maunaUrl, "Token the-key").statusCode());
    }

    @Test
    void aBusyMaunaPortExitsWith1InMaunasWords() throws Exception {
        try (ServerSocket busy = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Main.Refused e = assertThrows(Main.Refused.class,
                    () -> start(env("MAUNA_PORT", Integer.toString(busy.getLocalPort()))));
            assertEquals(1, e.status());
            assertTrue(e.line().startsWith("mauna: "), e.line());
            assertFalse(e.line().contains("plugin mauna"), e.line());
            assertFalse(e.line().contains("\n"), e.line());
        }
    }

    @Test
    void aDataFolderInUseExitsWith2InMaunasWords() throws Exception {
        running = start(env("MAUNA_PORT", "0"));
        Main.Refused e = assertThrows(Main.Refused.class, () -> start(env("MAUNA_PORT", "0")));
        assertEquals(2, e.status());
        assertTrue(e.line().startsWith("mauna: another Mauna is using the data folder"), e.line());
    }

    @Test
    void aSettingMaunaRefusesExitsWith2() throws Exception {
        Main.Refused e = assertThrows(Main.Refused.class,
                () -> start(env("MAUNA_PORT", "0", "MAUNA_MAX_SOCKETS_PER_KEY", "-1")));
        assertEquals(2, e.status());
        assertTrue(e.line().startsWith("mauna: MAUNA_MAX_SOCKETS_PER_KEY"), e.line());
    }

    @Test
    void anErrorInMaunasStartIsThrownOnAsABugNotTakenForASettingToFix() {
        // a speaker whose capabilities fail once the server has checked them, as a broken native library would when
        // Mauna lists the models it has
        AtomicInteger asked = new AtomicInteger();
        LinkageError broken = new LinkageError("natives broken");
        Speaker breaking = new Speaker() {
            @Override public String id() { return "breaking"; }
            @Override public Set<Capability> capabilities() {
                if (asked.getAndIncrement() > 0) throw broken;
                return Set.of(Capability.SPEECH);
            }
            @Override public Speech speak(String text, String voice, float speed) { throw new AssertionError(); }
        };
        assertSame(broken, assertThrows(LinkageError.class, () -> Main.start(env("MAUNA_PORT", "0"), Map.of(),
                setup -> EmbeddedServer.start(setup, b -> StandInServer.on(b).standIn(breaking)))));
    }

    @Test
    void maunaAllowedOriginsAreMaunasAsOnItsOwn() throws Exception {
        int port = freePort();
        running = start(env("MAUNA_PORT", Integer.toString(port), "MAUNA_SPEAK_MODEL", "kokoro",
                "MAUNA_ALLOWED_ORIGINS", "http://localhost:5173"));
        String maunaUrl = "http://127.0.0.1:" + port;
        HttpResponse<byte[]> allowed = PluginInServerTest.post(maunaUrl + "/v1/speak", null,
                "application/json", "{\"text\":\"Hi.\"}".getBytes(), "Origin", "http://localhost:5173");
        assertEquals(200, allowed.statusCode(), new String(allowed.body()));
        assertEquals("http://localhost:5173", allowed.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());
        assertEquals(403, PluginInServerTest.post(maunaUrl + "/v1/speak", null,
                "application/json", "{\"text\":\"Hi.\"}".getBytes(), "Origin", "https://evil.example").statusCode());
    }

    @Test
    void theServersApiDownloadsNoModelARequestNamesAsAFornaxServerDoesnt() throws Exception {
        // The server's own engines, not stand-ins (which answer only for themselves, downloads or not), on an empty
        // cache and a hub that may not reach the Hub, so nothing is loaded or fetched. With downloads on, the request
        // would be tried and fail offline (a 500 naming HF_HUB_OFFLINE); off, as for a fornax server, it is a 404.
        FornaxHub offline = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none())
                .offline(true).build();
        running = Main.start(env("MAUNA_PORT", "0"), Map.of(),
                setup -> EmbeddedServer.start(setup, b -> b.hub(offline)));
        HttpResponse<byte[]> r = PluginInServerTest.post(((EmbeddedServer) running).url() + "/chat/completions", null,
                "application/json", "{\"model\":\"qwen3-0.6b\",\"messages\":[{\"role\":\"user\",\"content\":\"Hi\"}]}"
                        .getBytes());
        String body = new String(r.body());
        assertEquals(404, r.statusCode(), body);
        assertTrue(body.contains("model_not_found"), body);
        assertFalse(body.contains("HF_HUB_OFFLINE"), body);
    }

    @Test
    void aModelThatCantLoadAtStartExitsWith2BeforeMaunaListens() throws Exception {
        // The server's own engines on an empty cache and an offline hub: the listen model, given to the server to load
        // at start (MAUNA_PRELOAD on, as by default), can't be had, so the start stops before Mauna listens
        FornaxHub offline = FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(ModelFolders.none())
                .offline(true).build();
        int port = freePort();
        Main.Refused e = assertThrows(Main.Refused.class, () -> Main.start(env("MAUNA_PORT", Integer.toString(port),
                "MAUNA_LISTEN_MODEL", "whisper-base.en", "MAUNA_PRELOAD", "on"), Map.of(),
                setup -> EmbeddedServer.start(setup, b -> b.hub(offline))));
        assertEquals(2, e.status());
        assertTrue(e.line().startsWith("mauna: ") && e.line().contains("whisper-base.en"), e.line());
        assertFalse(e.line().contains("\n"), e.line());
        try (ServerSocket free = new ServerSocket(port, 1, InetAddress.getLoopbackAddress())) {
            assertEquals(port, free.getLocalPort(), "Mauna never listened");
        }
    }

    @Test
    void closingStopsMaunaAndTheServerAndASecondCloseDoesNothing() throws Exception {
        int port = freePort();
        EmbeddedServer server = (EmbeddedServer) start(env("MAUNA_PORT", Integer.toString(port)));
        server.close();
        server.close();
        for (int p : new int[] {port, server.port()}) {
            try (ServerSocket again = new ServerSocket(p, 1, InetAddress.getLoopbackAddress())) {
                assertEquals(p, again.getLocalPort());
            }
        }
    }

    private static HttpResponse<String> get(String url, String auth) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url));
        if (auth != null) b.header("Authorization", auth);
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }
}
