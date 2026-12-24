package org.fornax4j.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.api.plugin.AccessPolicy;
import org.fornax4j.api.plugin.Decision;
import org.fornax4j.api.plugin.Event;
import org.fornax4j.api.plugin.PluginContext;
import org.fornax4j.api.plugin.ServerPlugin;
import org.fornax4j.api.plugin.UsageRecorder;
import org.fornax4j.server.FornaxServer;
import org.fornax4j.server.TestEngines;

/**
 * Mauna as a plugin in a real Fornax4j server, loaded from the plugin jar the build makes, pinned by its SHA-256 in a
 * plugins file as an operator would: it starts with the server and is listed in its {@code /health}, binds loopback,
 * speaks and transcribes with the server's models (stand-ins: {@link StandInServer}), takes its settings from the
 * plugins file, is held to the server's guard and keys, logs to the server's log, and stops with it.
 */
class PluginInServerTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final Pattern URL = Pattern.compile("\"name\":\"mauna\",\"version\":\"([^\"]+)\",\"url\":\"([^\"]+)\"");

    @TempDir Path dir;
    final List<String> logged = new CopyOnWriteArrayList<>();
    FornaxServer server;

    @AfterEach
    void stop() {
        if (server != null) server.close();
    }

    /** The plugins file: the jar the build made, its pin, and {@code settings} as Mauna's own. */
    private Path plugins(String... settings) throws Exception {
        Path jar = Path.of(System.getProperty("mauna.pluginJar"));
        String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)));
        List<String> lines = new ArrayList<>(List.of("plugin.mauna.jar = " + jar.toString().replace('\\', '/'),
                "plugin.mauna.sha256 = " + sha256,
                // never the user's own data folder
                "plugin.mauna.MAUNA_DATA_DIR = " + dir.resolve("mauna").toString().replace('\\', '/')));
        for (String s : settings) lines.add("plugin.mauna." + s);
        return Files.write(dir.resolve("plugins.properties"), lines);
    }

    private FornaxServer.Builder builder(Path plugins) throws Exception {
        return StandInServer.on(FornaxServer.builder().port(0).log(logged::add).plugins(plugins));
    }

    private String health(String auth) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/health"));
        if (auth != null) b.header("Authorization", auth);
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    /** Mauna's URL, as the server's {@code /health} lists it, without the final slash. */
    private String maunaUrl(String auth) throws Exception {
        String h = health(auth);
        Matcher m = URL.matcher(h);
        assertTrue(m.find(), h);
        return m.group(2).replaceAll("/$", "");
    }

    static HttpResponse<byte[]> post(String url, String auth, String type, byte[] body, String... headers)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", type)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (auth != null) b.header("Authorization", auth);
        if (headers.length > 0) b.headers(headers);
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    static HttpResponse<byte[]> speak(String url, String auth) throws Exception {
        return post(url + "/v1/speak?sample_rate=24000", auth, "application/json",
                "{\"text\":\"Hello there.\"}".getBytes());
    }

    static HttpResponse<byte[]> listen(String url, String auth) throws Exception {
        return post(url + "/v1/listen?model=nova-3&punctuate=true", auth, "audio/wav", wav(new short[1600]));
    }

    /** A 16 kHz mono 16-bit WAV of {@code samples}. */
    static byte[] wav(short[] samples) {
        ByteBuffer b = ByteBuffer.allocate(44 + 2 * samples.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(36 + 2 * samples.length).put("WAVE".getBytes());
        b.put("fmt ".getBytes()).putInt(16).putShort((short) 1).putShort((short) 1).putInt(16000).putInt(32000)
                .putShort((short) 2).putShort((short) 16);
        b.put("data".getBytes()).putInt(2 * samples.length);
        for (short s : samples) b.putShort(s);
        return b.array();
    }

    @Test
    void startsWithTheServerOnLoopbackAndSpeaksAndTranscribesWithItsModels() throws Exception {
        server = builder(plugins("MAUNA_SPEAK_MODEL = kokoro", "MAUNA_LISTEN_MODEL = whisper")).build().start();
        Matcher listed = URL.matcher(health(null));
        assertTrue(listed.find(), health(null));
        // the jar manifest's Implementation-Version
        assertEquals(System.getProperty("mauna.version"), listed.group(1));
        String url = maunaUrl(null);
        assertTrue(url.matches("http://127\\.0\\.0\\.1:\\d+"), url);

        HttpResponse<String> h = HTTP.send(HttpRequest.newBuilder(URI.create(url + "/health")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, h.statusCode());
        assertTrue(h.body().contains("\"version\":\"" + listed.group(1) + "\""), h.body());

        HttpResponse<byte[]> spoken = speak(url, null);
        assertEquals(200, spoken.statusCode(), new String(spoken.body()));
        assertEquals("audio/wav", spoken.headers().firstValue("Content-Type").orElseThrow());
        assertEquals("kokoro", spoken.headers().firstValue("dg-model-name").orElseThrow());
        assertEquals(44 + 2 * StandInServer.SPOKEN_SAMPLES, spoken.body().length);

        HttpResponse<byte[]> heard = listen(url, null);
        String transcript = new String(heard.body());
        assertEquals(200, heard.statusCode(), transcript);
        assertTrue(transcript.contains("\"transcript\":\"" + StandInServer.HEARD + "\""), transcript);

        // Mauna's own log lines are the server's, under the plugin's name
        assertTrue(logged.stream().anyMatch(l -> l.startsWith("plugin mauna: ") && l.contains("listening on " + url)),
                logged.toString());
    }

    @Test
    void theJarCarriesNoFornax4jClassesNotEvenTheServerOrHubTheMaunaCommandUses() throws Exception {
        // fornax-api is the server's own, and fornax-server and fornax-core are the mauna command's: none is bundled.
        // Mauna's own packages share Fornax4j's prefix, so they, and the folder above them, are left out of the check.
        try (JarFile jar = new JarFile(System.getProperty("mauna.pluginJar"))) {
            List<String> fornax = jar.stream().map(JarEntry::getName)
                    .filter(n -> n.startsWith("org/fornax4j/") && !n.equals("org/fornax4j/")
                            && !n.startsWith("org/fornax4j/mauna/"))
                    .toList();
            assertEquals(List.of(), fornax);
            assertTrue(jar.getEntry("org/fornax4j/mauna/MaunaPlugin.class") != null);
        }
    }

    @Test
    void theJarCarriesItsNoticeAndEachBundledLibrarysLicenceAndNotice() throws Exception {
        try (JarFile jar = new JarFile(System.getProperty("mauna.pluginJar"))) {
            assertTrue(jar.getEntry("META-INF/LICENSE") != null);
            String notice = new String(jar.getInputStream(jar.getEntry("META-INF/NOTICE")).readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(notice.contains("Copyright 2026 Liberation Data"), notice);
            assertTrue(notice.contains("not affiliated with Deepgram"), notice);
            // Jetty's jars carry no notice of their own, so the jar carries its source's
            String jettyNotice = new String(jar.getInputStream(jar.getEntry("META-INF/licenses/jetty/NOTICE.txt"))
                    .readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            // jetty-util carries UnixCrypt, whose permission asks its copyright notice be kept in all copies
            assertTrue(jar.getEntry("org/eclipse/jetty/util/security/UnixCrypt.class") == null
                    || jettyNotice.contains("Copyright 1996 Aki Yoshida") && notice.contains("UnixCrypt"), notice);
            List<String> licences = jar.stream().map(JarEntry::getName)
                    .filter(n -> n.matches("META-INF/licenses/[^/]+/[^/]+")).toList();
            for (String library : List.of("jackson-core-", "jackson-databind-", "jackson-annotations-", "slf4j-api-",
                    "slf4j-jdk14-")) {
                assertTrue(licences.stream().anyMatch(n -> n.startsWith("META-INF/licenses/" + library)
                        && n.contains("LICENSE")), library + " in " + licences);
            }
            // jackson-core carries others' code under their own licences (its NOTICE names them), so NOTICE says so
            assertTrue(licences.stream().anyMatch(n -> n.startsWith("META-INF/licenses/jackson-core-")
                    && n.endsWith("/FastDoubleParser-LICENSE")), licences.toString());
            assertTrue(notice.contains("FastDoubleParser"), notice);
        }
    }

    @Test
    void speaksOverItsSocket() throws Exception {
        server = builder(plugins("MAUNA_SPEAK_MODEL = kokoro")).build().start();
        String url = maunaUrl(null);
        Heard heard = new Heard();
        WebSocket ws = HTTP.newWebSocketBuilder().buildAsync(URI.create(url.replace("http", "ws")
                + "/v1/speak?encoding=linear16&sample_rate=24000"), heard).join();
        assertTrue(heard.next().contains("\"type\":\"Metadata\""));
        ws.sendText("{\"type\":\"Speak\",\"text\":\"Hello.\"}", true).join();
        ws.sendText("{\"type\":\"Flush\"}", true).join();
        assertEquals("audio:" + 2 * StandInServer.SPOKEN_SAMPLES, heard.next());
        assertTrue(heard.next().contains("\"type\":\"Flushed\""));
        ws.sendText("{\"type\":\"Close\"}", true).join();
        assertEquals(1000, heard.closed.get(10, TimeUnit.SECONDS));
    }

    @Test
    void stopsWithTheServer() throws Exception {
        server = builder(plugins()).build().start();
        String url = maunaUrl(null);
        server.close();
        server = null;
        var e = assertThrows(IOException.class, () -> HTTP.send(HttpRequest.newBuilder(URI.create(url + "/health"))
                .build(), HttpResponse.BodyHandlers.discarding()));
        assertTrue(e instanceof ConnectException || e.getCause() instanceof ConnectException, e.toString());
    }

    @Test
    void isHeldToTheServersHostAndOriginChecks() throws Exception {
        server = builder(plugins()).corsOrigin("https://app.example").build().start();
        String url = maunaUrl(null);
        int port = URI.create(url).getPort();
        // a page from an origin the server allows (--cors), and one from any other
        HttpResponse<byte[]> allowed = post(url + "/v1/listen", null, "audio/wav", wav(new short[1600]),
                "Origin", "https://app.example");
        assertEquals(200, allowed.statusCode(), new String(allowed.body()));
        assertEquals("https://app.example", allowed.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
        HttpResponse<byte[]> page = post(url + "/v1/listen", null, "audio/wav", wav(new short[1600]),
                "Origin", "https://evil.example");
        assertEquals(403, page.statusCode());
        assertTrue(new String(page.body()).contains("FORBIDDEN"), new String(page.body()));
        // a preflight from an allowed page is answered with the server's own CORS headers
        HttpResponse<Void> preflight = HTTP.send(HttpRequest.newBuilder(URI.create(url + "/v1/listen"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).header("Origin", "https://app.example")
                .header("Access-Control-Request-Method", "POST").build(), HttpResponse.BodyHandlers.discarding());
        assertEquals(204, preflight.statusCode());
        assertEquals("https://app.example", preflight.headers().firstValue("Access-Control-Allow-Origin").orElse(null));
        // a Host that isn't loopback with Mauna's port: a name rebound to 127.0.0.1 (DNS rebinding)
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", port)) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(("GET /health HTTP/1.1\r\nHost: rebound.example:" + port
                    + "\r\nConnection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String status = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                    java.nio.charset.StandardCharsets.US_ASCII)).readLine();
            assertTrue(status.startsWith("HTTP/1.1 403 "), status);
        }
    }

    @Test
    void takesTheServersKeysAndItsOwn() throws Exception {
        server = builder(plugins("MAUNA_SPEAK_MODEL = kokoro", "MAUNA_API_KEY = mauna-key")).apiKey("server-key")
                .build().start();
        String url = maunaUrl("Bearer server-key");
        assertEquals(401, speak(url, null).statusCode());
        assertEquals(401, speak(url, "Token wrong").statusCode());
        assertEquals(200, speak(url, "Token server-key").statusCode());
        assertEquals(200, speak(url, "Token mauna-key").statusCode());
        // the server's /health asks for its own key, never Mauna's
        assertTrue(!health("Bearer mauna-key").contains("\"plugins\""), health("Bearer mauna-key"));
    }

    @Test
    void aKeyRevokedInTheServersKeysFileShutsTheSocketsItOpened() throws Exception {
        Path keys = dir.resolve("keys").resolve("keys.txt");
        String laptop = org.fornax4j.server.ApiKeys.add(keys, "laptop");
        String phone = org.fornax4j.server.ApiKeys.add(keys, "phone");
        server = builder(plugins("MAUNA_SPEAK_MODEL = kokoro")).keysFile(keys).build().start();
        String url = maunaUrl("Bearer " + laptop);
        Heard byLaptop = new Heard(), byPhone = new Heard();
        URI socket = URI.create(url.replace("http", "ws") + "/v1/speak?encoding=linear16");
        HTTP.newWebSocketBuilder().header("Authorization", "Token " + laptop).buildAsync(socket, byLaptop).join();
        HTTP.newWebSocketBuilder().header("Authorization", "Token " + phone).buildAsync(socket, byPhone).join();
        org.fornax4j.server.ApiKeys.revoke(keys, "laptop");
        // within a second or two: the server's look at its file, then Mauna's at its sockets
        assertEquals(1008, byLaptop.closed.get(10, TimeUnit.SECONDS));
        assertEquals(401, speak(url, "Token " + laptop).statusCode());
        assertTrue(!byPhone.closed.isDone());
        assertEquals(200, speak(url, "Token " + phone).statusCode());
    }

    @Test
    void aKeyRevokedInTheServersKeysFileShutsOutTheTokensItMintedAndTheirSockets() throws Exception {
        Path keys = dir.resolve("keys").resolve("keys.txt");
        String laptop = org.fornax4j.server.ApiKeys.add(keys, "laptop");
        String phone = org.fornax4j.server.ApiKeys.add(keys, "phone");
        server = builder(plugins("MAUNA_SPEAK_MODEL = kokoro")).keysFile(keys).build().start();
        String url = maunaUrl("Bearer " + laptop);
        String byLaptop = token(url, laptop), byPhone = token(url, phone);
        Heard laptops = new Heard(), phones = new Heard();
        URI socket = URI.create(url.replace("http", "ws") + "/v1/speak?encoding=linear16");
        HTTP.newWebSocketBuilder().header("Authorization", "Bearer " + byLaptop).buildAsync(socket, laptops).join();
        HTTP.newWebSocketBuilder().header("Authorization", "Bearer " + byPhone).buildAsync(socket, phones).join();
        assertEquals(200, speak(url, "Bearer " + byLaptop).statusCode());
        org.fornax4j.server.ApiKeys.revoke(keys, "laptop");
        assertEquals(1008, laptops.closed.get(10, TimeUnit.SECONDS));
        assertEquals(401, speak(url, "Bearer " + byLaptop).statusCode());
        assertTrue(!phones.closed.isDone());
        assertEquals(200, speak(url, "Bearer " + byPhone).statusCode());
    }

    /** A token minted with {@code key}, living ten minutes. */
    private static String token(String url, String key) throws Exception {
        HttpResponse<byte[]> r = post(url + "/v1/auth/grant", "Token " + key, "application/json",
                "{\"ttl_seconds\":600}".getBytes());
        assertEquals(200, r.statusCode(), new String(r.body()));
        Matcher m = Pattern.compile("\"access_token\":\"([^\"]+)\"").matcher(new String(r.body()));
        assertTrue(m.find());
        return m.group(1);
    }

    @Test
    void aServerWithoutKeysLetsInWhomItsGuardLetsIn() throws Exception {
        server = builder(plugins("MAUNA_SPEAK_MODEL = kokoro")).build().start();
        assertEquals(200, speak(maunaUrl(null), null).statusCode());
    }

    @Test
    void aSettingMaunaDoesntTakeStopsTheServerNamingIt() throws Exception {
        for (String bad : List.of("MAUNA_PORT = 8080", "MAUNA_ALLOWED_ORIGINS = *", "MAUNA_SPEAK_MODLE = kokoro",
                "MAUNA_MAX_SOCKETS_PER_KEY = -1")) {
            FornaxServer s = builder(plugins(bad)).build();
            var e = assertThrows(IllegalStateException.class, s::start);
            assertTrue(e.getMessage().startsWith("plugin mauna failed to start"), e.getMessage());
            String name = bad.substring(0, bad.indexOf(' '));
            assertTrue(e.getMessage().contains(name), e.getMessage());
        }
    }

    /**
     * A plugin beside Mauna that only gives the server a usage recorder, or an access policy: so the server binds a
     * request to each model call, and refuses one bound to none.
     */
    private record Beside(String name, UsageRecorder recorder, AccessPolicy policy) implements ServerPlugin {
        @Override public void start(PluginContext context) {}
        @Override public void stop() {}
        @Override public Optional<UsageRecorder> usageRecorder() { return Optional.ofNullable(recorder); }
        @Override public Optional<AccessPolicy> accessPolicy() { return Optional.ofNullable(policy); }
    }

    /**
     * A server on fornax-server's {@link TestEngines}, with kokoro: its own runtime, which a recorder and a policy hold
     * to (they refuse stand-ins), with Mauna set to speak with kokoro, and {@code beside} given to it.
     */
    private FornaxServer.Builder onTestEngines(Beside beside) throws Exception {
        FornaxServer.Builder b = TestEngines.builder(dir.resolve("hub"), "kokoro").port(0).log(logged::add)
                .plugins(plugins("MAUNA_SPEAK_MODEL = kokoro"));
        return beside == null ? b : b.plugin(beside, new InetSocketAddress("127.0.0.1", 0), Map.of());
    }

    /** A route's refusal: its status and Mauna's words, never a 500 naming a missing model. */
    private static void refusedAsUndecided(HttpResponse<byte[]> refused) {
        String body = new String(refused.body());
        assertEquals(503, refused.statusCode(), body);
        assertTrue(body.contains("\"err_msg\":\"the server couldn't decide on this request just now; try again\""),
                body);
    }

    /**
     * Mauna in a server with a usage recorder (mauna#66), whose calls the server refuses as undecided where they carry
     * no request. Fornax4j 0.4.8 gives a plugin's own listener no way to make its calls for the request that asked
     * (fornax4j#1179): so Mauna says what the refusal is, the server's 503 in a plain reason, never a 500 naming a
     * missing model. Once a plugin can make its calls for its request, this is a 200 with the audio, and the recorder
     * sees the call.
     */
    @Test
    void aCallTheServerCantDecideOnForWantOfARequestIsA503NotAMissingModel() throws Exception {
        // the same server and plugins, with no recorder named: Mauna speaks
        server = onTestEngines(new Beside("counter", e -> { }, null)).build().start();
        HttpResponse<byte[]> spoken = speak(maunaUrl(null), null);
        assertEquals(200, spoken.statusCode(), new String(spoken.body()));
        assertEquals("audio/wav", spoken.headers().firstValue("Content-Type").orElseThrow());
        server.close();

        List<Event> recorded = new CopyOnWriteArrayList<>();
        server = onTestEngines(new Beside("counter", recorded::add, null)).recordFrom("counter").build().start();
        String url = maunaUrl(null);
        refusedAsUndecided(speak(url, null));
        refusedAsUndecided(listen(url, null));
        refusedAsUndecided(HTTP.send(HttpRequest.newBuilder(URI.create(url + "/v1/models")).build(),
                HttpResponse.BodyHandlers.ofByteArray()));
        // each socket, refused as it opens: the model is chosen before the upgrade
        for (String socket : List.of("/v1/speak?encoding=linear16", "/v1/listen?encoding=linear16&sample_rate=16000",
                "/v1/realtime"))
            assertEquals(503, refusedUpgrade(url.replace("http", "ws") + socket), socket);
        // and the server's log says where the call came from
        assertTrue(logged.stream().anyMatch(l -> l.contains("no request or server call bound")), logged.toString());
        // nothing was recorded for the requests, refused before their calls were made: only Mauna's start, which the
        // server binds to the plugin's own caller
        assertTrue(recorded.stream().allMatch(e -> e.caller().name().equals("(plugin mauna)")), recorded.toString());
    }

    /**
     * Mauna in a server whose access policy refuses everything. Bound to no request on 0.4.8 (fornax4j#1179), its
     * calls reach the gate undecided, before the policy is asked: the server's 503, never a 500. A refusal the policy
     * decides is the server's 403 (ReplyTest, FornaxVoiceEnginesTest).
     */
    @Test
    void aServerWithAPolicyNeverHasMaunaAnswerA500() throws Exception {
        server = onTestEngines(new Beside("gate", null, (caller, action) -> Decision.refuse("no speech here")))
                .decisionFrom("gate").build().start();
        refusedAsUndecided(speak(maunaUrl(null), null));
    }

    /** The status a WebSocket upgrade to {@code url} is refused with. */
    private static int refusedUpgrade(String url) {
        var e = assertThrows(java.util.concurrent.CompletionException.class,
                () -> HTTP.newWebSocketBuilder().buildAsync(URI.create(url), new Heard()).join());
        assertTrue(e.getCause() instanceof java.net.http.WebSocketHandshakeException, e.toString());
        return ((java.net.http.WebSocketHandshakeException) e.getCause()).getResponse().statusCode();
    }

    /** What a client socket heard, in order: text messages as sent, binary ones as "audio:<bytes>". */
    private static final class Heard implements WebSocket.Listener {
        final LinkedBlockingQueue<String> heard = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        private final StringBuilder part = new StringBuilder();
        private int bytes;

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                heard.add(part.toString());
                part.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            bytes += data.remaining();
            if (last) {
                heard.add("audio:" + bytes);
                bytes = 0;
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            closed.complete(code);
            return null;
        }

        String next() throws InterruptedException {
            String t = heard.poll(10, TimeUnit.SECONDS);
            if (t == null) throw new AssertionError("nothing heard");
            return t;
        }
    }
}
