package org.fornax4j.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.fornax4j.mauna.engine.FakeVoiceEngines;
import org.fornax4j.mauna.engine.ListenEvent;
import org.fornax4j.mauna.engine.Transcript;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.http.Reply;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/** {@code /v1/realtime} and {@code /v1/realtime/client_secrets} end to end: the handshake, auth, and the session. */
class RealtimeRouteTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private final FakeVoiceEngines engines = new FakeVoiceEngines(
            List.of(new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)));

    @TempDir
    Path dir;

    /** What a client socket heard: its texts, then its close code. */
    private static final class Heard implements WebSocket.Listener {
        final LinkedBlockingQueue<String> texts = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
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
            closed.complete(code);
            return null;
        }

        JsonNode next() throws InterruptedException {
            String t = texts.poll(10, TimeUnit.SECONDS);
            if (t == null) throw new AssertionError("nothing heard");
            return Reply.JSON.readTree(t);
        }
    }

    private static URI socket(Mauna m, String query) { return URI.create(m.url().replace("http", "ws") + "/v1/realtime" + query); }

    private static WebSocket connect(Mauna m, Heard heard, String auth, String... subprotocols) {
        WebSocket.Builder b = HTTP.newWebSocketBuilder();
        if (auth != null) b.header("Authorization", auth);
        if (subprotocols.length > 0)
            b.subprotocols(subprotocols[0], java.util.Arrays.copyOfRange(subprotocols, 1, subprotocols.length));
        return b.buildAsync(socket(m, "?intent=transcription&model=gpt-realtime"), heard).join();
    }

    /** The HTTP status a handshake was refused with. */
    private static int refused(Mauna m, String auth, String... subprotocols) {
        CompletionException e = assertThrows(CompletionException.class,
                () -> connect(m, new Heard(), auth, subprotocols));
        assertTrue(e.getCause() instanceof WebSocketHandshakeException, e.toString());
        return ((WebSocketHandshakeException) e.getCause()).getResponse().statusCode();
    }

    private static HttpResponse<String> post(Mauna m, String path, String auth, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(m.url() + path))
                .POST(body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json");
        if (auth != null) b.header("Authorization", auth);
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String token(Mauna m) throws Exception {
        return Reply.JSON.readTree(post(m, "/v1/auth/grant", "Token sekrit", null).body()).get("access_token")
                .asString();
    }

    private static String append(int samples) {
        return "{\"type\":\"input_audio_buffer.append\",\"audio\":\""
                + Base64.getEncoder().encodeToString(new byte[samples * 2]) + "\"}";
    }

    @Test
    void transcribesOverASocketOpenedWithAKeyAsBearer() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            Heard heard = new Heard();
            WebSocket ws = connect(m, heard, "Bearer sekrit");
            assertEquals("", ws.getSubprotocol(), "none offered, none accepted");
            JsonNode created = heard.next();
            assertEquals("session.created", created.get("type").asString());
            assertEquals("transcription", created.get("session").get("type").asString());
            ws.sendText(append(2400), true).join();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while ((engines.streams().isEmpty() || engines.streams().get(0).samplesFed() == 0)
                    && System.nanoTime() < deadline)
                Thread.sleep(20);
            var stream = engines.streams().get(0);
            assertEquals(2400, stream.samplesFed());
            assertEquals(24000, stream.options.sampleRate());
            stream.emit(new ListenEvent.SpeechStarted(0.01));
            stream.emit(new ListenEvent.Final(new Transcript("Hi.", "en", List.of()), 0, 0.1, true));
            assertEquals("input_audio_buffer.speech_started", heard.next().get("type").asString());
            assertEquals("conversation.item.input_audio_transcription.delta", heard.next().get("type").asString());
            assertEquals("input_audio_buffer.speech_stopped", heard.next().get("type").asString());
            assertEquals("input_audio_buffer.committed", heard.next().get("type").asString());
            JsonNode completed = heard.next();
            assertEquals("conversation.item.input_audio_transcription.completed", completed.get("type").asString());
            assertEquals("Hi.", completed.get("transcript").asString());
            ws.sendClose(1000, "").join();
            assertEquals(1000, heard.closed.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void anAppendFarOverTheServersTextLimitIsTakenWhole() throws Exception {
        assertTrue(Mauna.REALTIME_IDLE.compareTo(org.fornax4j.mauna.realtime.RealtimeSession.IDLE) > 0,
                "the socket's own limit is a backstop past the session's idle close");
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            Heard heard = new Heard();
            WebSocket ws = connect(m, heard, "Bearer sekrit");
            assertEquals("session.created", heard.next().get("type").asString());
            // Thirty seconds, about the most one takes: 1.9 MB of base64, 30 times the 64 KiB other sockets take.
            int samples = 30 * 24000;
            ws.sendText(append(samples), true).join();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while ((engines.streams().isEmpty() || engines.streams().get(0).samplesFed() < samples)
                    && System.nanoTime() < deadline && !heard.closed.isDone())
                Thread.sleep(20);
            assertFalse(heard.closed.isDone(), "closed: " + heard.closed.getNow(null));
            assertEquals(samples, engines.streams().get(0).samplesFed());
            ws.sendClose(1000, "").join();
        }
    }

    @Test
    void anAppendOverTheSocketsLimitClosesItWith1009() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            Heard heard = new Heard();
            WebSocket ws = connect(m, heard, "Bearer sekrit");
            assertEquals("session.created", heard.next().get("type").asString());
            String over = append(800_000);   // 33 s: 2.1 MB of base64
            assertTrue(over.length() > Mauna.REALTIME_MAX_TEXT, "over the limit");
            ws.sendText(over, true);
            assertEquals(1009, heard.closed.get(10, TimeUnit.SECONDS), "Jetty's close for a message too large");
            assertEquals(0, engines.streams().stream().mapToInt(s -> s.samplesFed()).sum(), "none of it fed");
        }
    }

    @Test
    void aTokenOpensItAsBearerOrAsOpenAIsSubprotocolWhichIsAcceptedBack() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            String token = token(m);
            Heard byHeader = new Heard();
            WebSocket a = connect(m, byHeader, "Bearer " + token);
            assertEquals("session.created", byHeader.next().get("type").asString());
            a.sendClose(1000, "").join();

            Heard bySubprotocol = new Heard();
            WebSocket b = connect(m, bySubprotocol, null, "realtime", "openai-insecure-api-key." + token);
            assertEquals("realtime", b.getSubprotocol(), "accepted back, or a browser drops the socket");
            assertEquals("session.created", bySubprotocol.next().get("type").asString());
            b.sendClose(1000, "").join();
        }
    }

    @Test
    void aKeyAsOpenAIsSubprotocolIsRefusedAsAreDeepgramsFormsAndNone() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            assertEquals(401, refused(m, null, "realtime", "openai-insecure-api-key.sekrit"));
            assertEquals(401, refused(m, null, "realtime", "openai-insecure-api-key.wrong"));
            assertEquals(401, refused(m, null, "token", "sekrit"), "Deepgram's form is the listen socket's");
            assertEquals(401, refused(m, null));
            assertEquals(401, refused(m, "Bearer wrong"));
            assertTrue(engines.streams().isEmpty());
        }
    }

    @Test
    void openAIsSubprotocolIsNoKeyForOtherRoutes() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            String token = token(m);
            CompletionException e = assertThrows(CompletionException.class, () -> HTTP.newWebSocketBuilder()
                    .subprotocols("realtime", "openai-insecure-api-key." + token)
                    .buildAsync(URI.create(m.url().replace("http", "ws") + "/v1/listen?encoding=linear16"
                            + "&sample_rate=16000"), new Heard()).join());
            assertEquals(401, ((WebSocketHandshakeException) e.getCause()).getResponse().statusCode());
        }
    }

    @Test
    void aKeyWithoutTheListenScopeIsForbidden() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit", null, Set.of(), null, null, dir, 8, 64),
                engines)) {
            String p = Reply.JSON.readTree(HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/projects"))
                    .header("Authorization", "Token sekrit").build(), HttpResponse.BodyHandlers.ofString()).body())
                    .get("projects").get(0).get("project_id").asString();
            String speaker = Reply.JSON.readTree(post(m, "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"voice\",\"scopes\":[\"speak\"]}").body()).get("key").asString();
            assertEquals(403, refused(m, "Token " + speaker));
        }
    }

    @Test
    void itSharesTheSocketLimitAndIsMeteredAsRealtime() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit", null, Set.of(), null, null, dir, 8, 1),
                engines)) {
            Heard heard = new Heard();
            WebSocket ws = connect(m, heard, "Token sekrit");
            assertEquals("session.created", heard.next().get("type").asString());
            assertEquals(429, refused(m, "Token sekrit"));
            ws.sendText(append(24000), true).join();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while ((engines.streams().isEmpty() || engines.streams().get(0).samplesFed() == 0)
                    && System.nanoTime() < deadline)
                Thread.sleep(20);
            ws.sendClose(1000, "").join();
            heard.closed.get(10, TimeUnit.SECONDS);
            String p = Reply.JSON.readTree(HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/projects"))
                    .header("Authorization", "Token sekrit").build(), HttpResponse.BodyHandlers.ofString()).body())
                    .get("projects").get(0).get("project_id").asString();
            JsonNode row = null;
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                JsonNode rows = Reply.JSON.readTree(HTTP.send(HttpRequest.newBuilder(URI.create(m.url()
                        + "/v1/projects/" + p + "/usage/breakdown?grouping=endpoint")).header("Authorization",
                        "Token sekrit").build(), HttpResponse.BodyHandlers.ofString()).body()).get("results");
                row = rows.isEmpty() ? null : rows.get(0);
                if (row != null && row.get("hours").asDouble() > 0) break;
                Thread.sleep(20);
            }
            assertEquals("realtime", row.get("grouping").get("endpoint").asString(), String.valueOf(row));
            assertEquals(1, row.get("requests").asLong());
            assertEquals(1.0 / 3600, row.get("hours").asDouble(), 1e-9);
        }
    }

    /**
     * A query Jetty can't decode, such as a stray {@code %}, is the client's mistake: a 400, as any parameter Mauna
     * can't read is, not a 500 and an error in the server's log.
     */
    @Test
    void aQueryThatCantBeDecodedIsRefusedWith400() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            for (String path : List.of("/v1/realtime?model=gpt%zz", "/v1/realtime?conversation=a%zz",
                    "/v1/listen?conversation=a%zz", "/v1/speak?conversation=a%zz")) {
                try (java.net.Socket s = new java.net.Socket("127.0.0.1", m.port())) {
                    s.setSoTimeout(10_000);
                    s.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + m.port()
                            + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                            + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
                            .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    String status = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream(),
                            java.nio.charset.StandardCharsets.US_ASCII)).readLine();
                    assertTrue(status.startsWith("HTTP/1.1 400"), path + ": " + status);
                }
            }
        }
    }

    @Test
    void aPlainGetIsToldToUpgrade() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/realtime")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(426, r.statusCode());
        }
    }

    @Test
    void clientSecretsMintsATokenInOpenAIsShape() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            long before = Instant.now().getEpochSecond();
            HttpResponse<String> r = post(m, "/v1/realtime/client_secrets", "Token sekrit", null);
            assertEquals(200, r.statusCode(), r.body());
            JsonNode secret = Reply.JSON.readTree(r.body());
            long expires = secret.get("expires_at").asLong();
            assertTrue(expires >= before + 30 && expires <= Instant.now().getEpochSecond() + 30, r.body());
            assertEquals("transcription", secret.get("session").get("type").asString());
            assertEquals("server_vad", secret.get("session").get("audio").get("input").get("turn_detection")
                    .get("type").asString());

            Heard heard = new Heard();
            WebSocket ws = connect(m, heard, null, "realtime",
                    "openai-insecure-api-key." + secret.get("value").asString());
            assertEquals("session.created", heard.next().get("type").asString());
            ws.sendClose(1000, "").join();

            JsonNode longer = Reply.JSON.readTree(post(m, "/v1/realtime/client_secrets", "Token sekrit",
                    "{\"expires_after\":{\"anchor\":\"created_at\",\"seconds\":600},\"session\":{\"type\":"
                            + "\"transcription\",\"audio\":{\"input\":{\"transcription\":{\"model\":"
                            + "\"gpt-4o-transcribe\",\"language\":\"en\"},\"turn_detection\":null}}}}").body());
            assertTrue(longer.get("expires_at").asLong() >= before + 600);
            JsonNode input = longer.get("session").get("audio").get("input");
            assertEquals("gpt-4o-transcribe", input.get("transcription").get("model").asString());
            assertTrue(input.get("turn_detection").isNull());

            JsonNode g711 = Reply.JSON.readTree(post(m, "/v1/realtime/client_secrets", "Token sekrit",
                    "{\"session\":{\"type\":\"transcription\",\"audio\":{\"input\":{\"format\":"
                            + "{\"type\":\"audio/pcma\"}}}}}").body());
            assertEquals(Reply.JSON.readTree("{\"type\":\"audio/pcma\"}"),
                    g711.get("session").get("audio").get("input").get("format"), "as OpenAI shows G.711: no rate");
        }
    }

    @Test
    void clientSecretsRefusesWhatGrantRefuses() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            String path = "/v1/realtime/client_secrets";
            for (String bad : List.of("{\"expires_after\":{\"seconds\":0}}", "{\"expires_after\":{\"seconds\":3601}}",
                    "{\"expires_after\":{\"seconds\":\"60\"}}", "not json", "{\"session\":{\"type\":\"realtime\"}}",
                    "{\"session\":{\"audio\":{\"input\":{\"format\":{\"type\":\"audio/pcmu\",\"rate\":24000}}}}}",
                    "{\"session\":{\"audio\":{\"input\":{\"transcription\":{\"model\":\"nope\"}}}}}")) {
                HttpResponse<String> r = post(m, path, "Token sekrit", bad);
                assertEquals(400, r.statusCode(), bad);
                assertFalse(r.body().contains("\"value\""), r.body());
            }
            assertEquals(400, post(m, path, "Token sekrit", "x".repeat(5000)).statusCode());
            assertEquals(403, post(m, path, "Bearer " + token(m), null).statusCode(), "a token can't mint another");
            assertEquals(200, post(m, path, "Bearer sekrit", null).statusCode(), "the key, presented as Bearer");
            assertEquals(401, post(m, path, null, null).statusCode());
            assertEquals(401, post(m, path, "Token wrong", null).statusCode());
            HttpResponse<String> get = HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + path))
                    .header("Authorization", "Token sekrit").build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(405, get.statusCode());
            assertEquals("POST", get.headers().firstValue("Allow").orElse(null));
        }
    }

    @Test
    void clientSecretsSaysWhyItRefusesASession() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            HttpResponse<String> r = post(m, "/v1/realtime/client_secrets", null,
                    "{\"session\":{\"type\":\"realtime\"}}");
            assertEquals(400, r.statusCode());
            String message = Reply.JSON.readTree(r.body()).get("err_msg").asString();
            assertTrue(message.contains("only transcription sessions") && message.contains("session.type"), message);
            assertNull(Reply.JSON.readTree(r.body()).get("value"));
        }
    }
}
