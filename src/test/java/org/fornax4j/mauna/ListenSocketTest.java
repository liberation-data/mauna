package org.fornax4j.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.fornax4j.mauna.engine.Audio;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.FakeVoiceEngines;
import org.fornax4j.mauna.engine.ListenEvent;
import org.fornax4j.mauna.engine.ListenOptions;
import org.fornax4j.mauna.engine.Transcript;
import org.fornax4j.mauna.engine.TranscriptionStream;
import org.fornax4j.mauna.engine.VoiceEngines;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.http.Reply;
import tools.jackson.databind.JsonNode;

/** The listen socket end to end: Jetty's handshake, auth, and the protocol over a real WebSocket. */
class ListenSocketTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String QUERY = "/v1/listen?encoding=linear16&sample_rate=16000&interim_results=true";

    private final FakeVoiceEngines engines = new FakeVoiceEngines(
            List.of(new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)));

    /** What a client socket heard: its texts, then its close code. */
    private static final class Heard implements WebSocket.Listener {
        final LinkedBlockingQueue<String> texts = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        volatile String reason;
        private final StringBuilder part = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                texts.add(part.toString());
                part.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            this.reason = reason;
            closed.complete(code);
            return null;
        }

        JsonNode next() throws InterruptedException {
            String t = texts.poll(10, TimeUnit.SECONDS);
            if (t == null) throw new AssertionError("nothing heard");
            return Reply.JSON.readTree(t);
        }
    }

    private static WebSocket connect(Mauna m, Heard heard, String... subprotocols) {
        WebSocket.Builder b = HTTP.newWebSocketBuilder();
        if (subprotocols.length > 0) b.subprotocols(subprotocols[0], java.util.Arrays.copyOfRange(subprotocols, 1,
                subprotocols.length));
        return b.buildAsync(URI.create(m.url().replace("http", "ws") + QUERY), heard).join();
    }

    @Test
    void transcribesOverASocketAuthenticatedBySubprotocol() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            Heard heard = new Heard();
            WebSocket ws = connect(m, heard, "token", "sekrit");
            assertEquals("token", ws.getSubprotocol());   // echoed, or a browser would drop it
            ws.sendBinary(ByteBuffer.wrap(new byte[3200]), true).join();
            // Fed on Jetty's thread: wait for it as long as the other waits here, not a second, which a loaded machine
            // can take.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while ((engines.streams().isEmpty() || engines.streams().get(0).samplesFed() == 0)
                    && System.nanoTime() < deadline)
                Thread.sleep(20);
            var stream = engines.streams().get(0);
            assertEquals(1600, stream.samplesFed());
            stream.emit(new ListenEvent.Final(new Transcript("Hi.", "en", List.of(new Transcript.Word("Hi.", 0, 0.1,
                    null))), 0, 0.1, true));
            JsonNode results = heard.next();
            assertEquals("Results", results.get("type").asString());
            assertTrue(results.get("speech_final").asBoolean());
            ws.sendText("{\"type\":\"CloseStream\"}", true).join();
            assertEquals("Metadata", heard.next().get("type").asString());
            assertEquals(1000, heard.closed.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void noLanguageIsEnglishUnlessALocalModelIsNamed() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            List<String> extras = List.of("&model=nova-3", "&model=whisper", "&detect_language=true", "&language=fr");
            for (int i = 0; i < extras.size(); i++) {
                WebSocket ws = HTTP.newWebSocketBuilder()
                        .buildAsync(URI.create(m.url().replace("http", "ws") + QUERY + extras.get(i)), new Heard())
                        .join();
                // One stream at a time, so they come in the order asked.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (engines.streams().size() <= i && System.nanoTime() < deadline) Thread.sleep(20);
                ws.sendClose(1000, "").join();
            }
            assertEquals(java.util.Arrays.asList("en", null, null, "fr"),
                    engines.streams().stream().map(s -> s.options.language()).toList());
        }
    }

    @Test
    void subprotocolsAreNoKeyForOtherRoutes() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines);
                java.net.Socket s = new java.net.Socket("127.0.0.1", m.port())) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(("GET /v1/stats HTTP/1.1\r\nHost: 127.0.0.1:" + m.port() + "\r\nUpgrade: websocket\r\n"
                    + "Connection: Upgrade\r\nSec-WebSocket-Protocol: token, sekrit\r\nConnection: close\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String status = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                    java.nio.charset.StandardCharsets.US_ASCII)).readLine();
            assertTrue(status.startsWith("HTTP/1.1 401 "), status);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"/v1/listen?encoding=linear16&sample_rate=16000",
            "/v1/realtime?intent=transcription", "/v1/speak?encoding=linear16&sample_rate=24000"})
    void aSocketTakesNoCompressionWhenTheClientOffersIt(String route) throws Exception {
        // Node's built-in WebSocket sometimes drops a compressed message that arrives with the close (1006).
        FakeVoiceEngines both = new FakeVoiceEngines(List.of(
                new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true),
                new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)));
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), both);
                java.net.Socket s = new java.net.Socket("127.0.0.1", m.port())) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(("GET " + route + " HTTP/1.1\r\nHost: 127.0.0.1:" + m.port() + "\r\n"
                    + "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                    + "Sec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                    java.nio.charset.StandardCharsets.US_ASCII));
            String status = in.readLine();
            assertTrue(status.startsWith("HTTP/1.1 101 "), status);
            for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine())
                assertFalse(line.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-extensions:"), line);
        }
    }

    @Test
    void subprotocolsAreNoKeyForAPostToTheListenRoute() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines);
                java.net.Socket s = new java.net.Socket("127.0.0.1", m.port())) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(("POST /v1/listen HTTP/1.1\r\nHost: 127.0.0.1:" + m.port() + "\r\nUpgrade: websocket\r\n"
                    + "Connection: Upgrade\r\nSec-WebSocket-Protocol: token, sekrit\r\nContent-Length: 0\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            String status = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                    java.nio.charset.StandardCharsets.US_ASCII)).readLine();
            assertTrue(status.startsWith("HTTP/1.1 401 "), status);
        }
    }

    @Test
    void theSubprotocolIsEchoedAsTheClientSpeltIt() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            WebSocket ws = connect(m, new Heard(), "Token", "sekrit");
            assertEquals("Token", ws.getSubprotocol());
            ws.sendClose(1000, "").join();
        }
    }

    @Test
    void aHeaderKeyWorksAndNoKeyIsRefusedBeforeTheUpgrade() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            WebSocket ws = HTTP.newWebSocketBuilder().header("Authorization", "Token sekrit")
                    .buildAsync(URI.create(m.url().replace("http", "ws") + QUERY), new Heard()).join();
            ws.sendClose(1000, "").join();
            CompletionException e = org.junit.jupiter.api.Assertions.assertThrows(CompletionException.class,
                    () -> connect(m, new Heard(), "token", "wrong"));
            assertTrue(e.getCause() instanceof java.net.http.WebSocketHandshakeException, e.toString());
            HttpResponse<?> r = ((java.net.http.WebSocketHandshakeException) e.getCause()).getResponse();
            assertEquals(401, r.statusCode());
        }
    }

    @Test
    void aSocketFromAPageNotAllowedIsRefusedBeforeTheUpgrade() {
        // A WebSocket isn't held back by CORS: without the origin check, any page could listen through a keyless
        // loopback Mauna.
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            CompletionException e = org.junit.jupiter.api.Assertions.assertThrows(CompletionException.class,
                    () -> HTTP.newWebSocketBuilder().header("Origin", "https://evil.example")
                            .buildAsync(URI.create(m.url().replace("http", "ws") + QUERY), new Heard()).join());
            assertEquals(403, ((java.net.http.WebSocketHandshakeException) e.getCause()).getResponse().statusCode());
            assertTrue(engines.streams().isEmpty());
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void parametersMaunaCantServeAreAnHttpRefusal() {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            CompletionException e = org.junit.jupiter.api.Assertions.assertThrows(CompletionException.class,
                    () -> HTTP.newWebSocketBuilder().buildAsync(URI.create(m.url().replace("http", "ws")
                            + "/v1/listen?encoding=opus"), new Heard()).join());
            assertEquals(400, ((java.net.http.WebSocketHandshakeException) e.getCause()).getResponse().statusCode());
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void anEngineWithoutStreamingClosesWith1011() throws Exception {
        engines.failingToListen(new org.fornax4j.mauna.engine.EngineException(
                org.fornax4j.mauna.engine.EngineException.Reason.UNSUPPORTED, "no streaming here", null));
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            Heard heard = new Heard();
            connect(m, heard);
            assertEquals(1011, heard.closed.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void anEngineThatThrowsClosesWith1011WithoutItsMessage() throws Exception {
        engines.failingToListen(new IllegalStateException("/home/someone/models/whisper.gguf"));
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            Heard heard = new Heard();
            connect(m, heard);
            assertEquals(1011, heard.closed.get(10, TimeUnit.SECONDS));
            assertFalse(heard.reason.contains("/home") || heard.reason.contains("Exception"), heard.reason);
        }
    }

    @Test
    void aFailureBeforeTheUpgradeIsJsonWithoutItsMessage() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null),
                listingFails(new IllegalStateException("/home/someone/models")))) {
            CompletionException e = org.junit.jupiter.api.Assertions.assertThrows(CompletionException.class,
                    () -> connect(m, new Heard()));
            HttpResponse<?> r = ((java.net.http.WebSocketHandshakeException) e.getCause()).getResponse();
            assertEquals(500, r.statusCode());
            String body = String.valueOf(r.body());
            assertFalse(body.contains("/home") || body.contains("Exception"), body);
            assertEquals(java.util.Optional.empty(), r.headers().firstValue("Retry-After"));
        }
    }

    /** A socket refused with a 503 at its handshake says when to try again, as a 503 over HTTP does (mauna#73). */
    @Test
    void a503AtTheHandshakeSaysWhenToTryAgain() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), listingFails(new EngineException(
                EngineException.Reason.UNDECIDED, "the server couldn't decide just now", null)))) {
            CompletionException e = org.junit.jupiter.api.Assertions.assertThrows(CompletionException.class,
                    () -> connect(m, new Heard()));
            HttpResponse<?> r = ((java.net.http.WebSocketHandshakeException) e.getCause()).getResponse();
            assertEquals(503, r.statusCode());
            assertEquals(java.util.Optional.of("1"), r.headers().firstValue("Retry-After"));
        }
    }

    /** The test's engines, but for their listing of models, which throws {@code failure}. */
    private VoiceEngines listingFails(RuntimeException failure) {
        return new VoiceEngines() {
            @Override public List<VoiceModel> models() { throw failure; }
            @Override public Transcript transcribe(String model, float[] samples, int rate, String language) {
                return engines.transcribe(model, samples, rate, language);
            }
            @Override public Audio speak(String model, String text, String voice, float speed, int sampleRate) {
                return engines.speak(model, text, voice, speed, sampleRate);
            }
            @Override public TranscriptionStream listen(String model, ListenOptions options,
                    Consumer<ListenEvent> onEvent) {
                return engines.listen(model, options, onEvent);
            }
        };
    }

    @Test
    void closeReasonsFitAFrame() {
        assertEquals("short", ProtocolSocket.fit("short"));
        String fitted = ProtocolSocket.fit("é".repeat(200));
        assertTrue(fitted.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 123, fitted);
        assertTrue(fitted.endsWith("…"));
        // a last clause that doesn't fit is dropped whole: a size is never cut short into another
        String hint = "model whisper-large-v3-turbo-q5 isn't loaded: load it first (POST /v1/models/whisper-large-v3-turbo-q5/load)";
        assertEquals(hint, ProtocolSocket.fit(hint + "; it needs 12.5 GB"));
        assertEquals("a; b", ProtocolSocket.fit("a; b"));
        // only as many clauses as it takes, from the last
        assertEquals("a; b", ProtocolSocket.fit("a; b; " + "c".repeat(130)));
        // a first clause still too long once the rest is dropped is cut short, the rest not kept
        String cut = ProtocolSocket.fit("x".repeat(130) + "; it needs 12 GB");
        assertTrue(cut.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 123, cut);
        assertTrue(cut.endsWith("…") && !cut.contains("GB"), cut);
    }

    /**
     * A client that leaves while its handshake is handled: Jetty's 101 fails to write, so the socket never opens and
     * Jetty tells it nothing. Its place must still come back, or a key loses one for good with each.
     */
    @Test
    void aHandshakeWhoseClientLeftBeforeTheAnswerGivesItsPlaceBack() throws Exception {
        java.util.concurrent.CountDownLatch asked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean hold = new java.util.concurrent.atomic.AtomicBoolean();
        VoiceEngines held = new VoiceEngines() {
            @Override
            public List<VoiceModel> models() {
                if (hold.compareAndSet(true, false)) {
                    asked.countDown();
                    try {
                        go.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return engines.models();
            }

            @Override
            public Transcript transcribe(String model, float[] samples, int sampleRate, String language) {
                return engines.transcribe(model, samples, sampleRate, language);
            }

            @Override
            public Audio speak(String model, String text, String voice, float speed, int sampleRate) {
                return engines.speak(model, text, voice, speed, sampleRate);
            }

            @Override
            public TranscriptionStream listen(String model, ListenOptions options, Consumer<ListenEvent> onEvent) {
                return engines.listen(model, options, onEvent);
            }
        };
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null, null, Set.of(), null, null, null, 8, 1),
                held)) {
            hold.set(true);
            try (java.net.Socket s = new java.net.Socket("127.0.0.1", m.port())) {
                s.getOutputStream().write(("GET " + QUERY + " HTTP/1.1\r\nHost: 127.0.0.1:" + m.port()
                        + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                assertTrue(asked.await(10, TimeUnit.SECONDS), "the handshake reached the engine");
                s.setSoLinger(true, 0);   // a reset, so the 101 can't be written
            }
            go.countDown();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            Object again;
            do {
                try {
                    again = connect(m, new Heard());
                } catch (CompletionException e) {
                    again = e.getCause();
                    Thread.sleep(20);
                }
            } while (!(again instanceof WebSocket) && System.nanoTime() < until);
            assertTrue(again instanceof WebSocket, "the place came back: " + again);
        }
    }

    /** The status line a raw handshake gets back. */
    private static String handshake(Mauna m, String headers) throws java.io.IOException {
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", m.port())) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(("GET " + QUERY + " HTTP/1.1\r\nHost: 127.0.0.1:" + m.port() + "\r\n" + headers
                    + "\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                    java.nio.charset.StandardCharsets.US_ASCII)).readLine();
        }
    }

    /**
     * A handshake Jetty turns down after the place was taken, whether it declines (no {@code Connection: Upgrade}) or
     * throws (no {@code Sec-WebSocket-Key}), gives the place back: else any client could use up a key's limit for good.
     */
    @Test
    void aHandshakeJettyTurnsDownGivesItsPlaceBack() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null, null, Set.of(), null, null, null, 8, 1),
                engines)) {
            for (int i = 0; i < 3; i++) {
                String declined = handshake(m, "Upgrade: websocket\r\nSec-WebSocket-Version: 13\r\n"
                        + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nConnection: close\r\n");
                assertTrue(declined.startsWith("HTTP/1.1 400"), declined);
                String thrown = handshake(m, "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Version: 13\r\n");
                assertTrue(thrown.startsWith("HTTP/1.1 400"), thrown);
            }
            connect(m, new Heard()).sendClose(1000, "").join();
        }
    }
}
