package org.liberationdata.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.audio.Wavs;
import org.liberationdata.mauna.engine.FakeVoiceEngines;
import org.liberationdata.mauna.engine.Transcript;
import org.liberationdata.mauna.engine.VoiceModel;
import org.liberationdata.mauna.http.Reply;
import tools.jackson.databind.JsonNode;

class AuthRouteTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final byte[] WAV = Wavs.pcm16(16000, 1, new float[1600]);

    private static FakeVoiceEngines engines() {
        return new FakeVoiceEngines(List.of(new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)))
                .transcribing(s -> new Transcript("Hi.", "en", List.of()));
    }

    private static HttpResponse<String> send(Mauna m, String method, String path, Map<String, String> headers,
            byte[] body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(m.url() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach(b::header);
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> grant(Mauna m, String auth, String body) throws Exception {
        return send(m, "POST", "/v1/auth/grant", Map.of("Authorization", auth, "Content-Type", "application/json"),
                body == null ? null : body.getBytes(StandardCharsets.UTF_8));
    }

    private static HttpResponse<String> listen(Mauna m, String auth) throws Exception {
        return send(m, "POST", "/v1/listen", Map.of("Authorization", auth, "Content-Type", "audio/wav"), WAV);
    }

    @Test
    void aKeyMintsATokenThatTranscribes() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines())) {
            HttpResponse<String> r = grant(m, "Token sekrit", null);
            assertEquals(200, r.statusCode(), r.body());
            JsonNode g = Reply.JSON.readTree(r.body());
            assertEquals(30, g.get("expires_in").asInt());
            String token = g.get("access_token").asString();
            assertEquals(200, listen(m, "Bearer " + token).statusCode());
            assertEquals(401, listen(m, "Token " + token).statusCode());   // a token isn't a key
            assertEquals(401, listen(m, "Bearer " + token + "x").statusCode());
        }
    }

    @Test
    void theTtlIsTheClientsWithinDeepgramsRange() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines())) {
            assertEquals(600, Reply.JSON.readTree(grant(m, "Token sekrit", "{\"ttl_seconds\": 600}").body())
                    .get("expires_in").asInt());
            for (String bad : new String[] {"{\"ttl_seconds\": 0}", "{\"ttl_seconds\": 3601}", "{\"ttl_seconds\": 1.5}",
                    "{\"ttl_seconds\": \"60\"}", "not json", "{\"ttl_seconds\": 18446744073709551676}",
                    "{\"ttl_seconds\": -18446744073709551556}"})
                assertEquals(400, grant(m, "Token sekrit", bad).statusCode(), bad);
            assertEquals(400, grant(m, "Token sekrit", "x".repeat(5000)).statusCode());
        }
    }

    @Test
    void aTokenCantMintAnother() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines())) {
            String token = Reply.JSON.readTree(grant(m, "Token sekrit", null).body()).get("access_token").asString();
            HttpResponse<String> r = grant(m, "Bearer " + token, null);
            assertEquals(403, r.statusCode());
            assertTrue(r.body().contains("INSUFFICIENT_PERMISSIONS"));
            assertEquals(200, grant(m, "Bearer sekrit", null).statusCode());   // the key, presented as Bearer
            assertEquals(401, grant(m, "Token wrong", null).statusCode());
        }
    }

    @Test
    void statsAreForTheMasterKeyNotATokenAndCountRequests() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines())) {
            assertEquals(200, listen(m, "Token sekrit").statusCode());
            HttpResponse<String> r = send(m, "GET", "/v1/stats", Map.of("Authorization", "Token sekrit"), null);
            assertEquals(200, r.statusCode(), r.body());
            JsonNode stats = Reply.JSON.readTree(r.body()).get("stats").get(0);
            assertEquals("unknown", Reply.JSON.readTree(r.body()).get("engine").asString());   // the fake's
            assertEquals("listen", stats.get("kind").asString());
            assertEquals("whisper", stats.get("model").asString());
            assertEquals(1, stats.get("requests").asLong());
            String token = Reply.JSON.readTree(grant(m, "Token sekrit", null).body()).get("access_token").asString();
            assertEquals(403, send(m, "GET", "/v1/stats", Map.of("Authorization", "Bearer " + token), null).statusCode());
            assertEquals(401, send(m, "GET", "/v1/stats", Map.of(), null).statusCode());
            assertEquals(405, send(m, "POST", "/v1/stats", Map.of("Authorization", "Token sekrit"), null).statusCode());
        }
    }

    @Test
    void withNoKeyLocalCallersSeeStats() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines())) {
            assertEquals(200, send(m, "GET", "/v1/stats", Map.of(), null).statusCode());
        }
    }

    @Test
    void grantIsPostOnly() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines())) {
            HttpResponse<String> r = send(m, "GET", "/v1/auth/grant", Map.of("Authorization", "Token sekrit"), null);
            assertEquals(405, r.statusCode());
            assertEquals("POST", r.headers().firstValue("Allow").orElseThrow());
        }
    }

    @Test
    void withNoKeyLocalCallersMayGrantToo() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines())) {
            HttpResponse<String> r = send(m, "POST", "/v1/auth/grant", Map.of(), null);
            assertEquals(200, r.statusCode());
            assertTrue(r.body().contains("access_token"));
        }
    }

    @Test
    void aPageFromAnOriginNotAllowedIsRefused() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines())) {
            HttpResponse<String> r = send(m, "POST", "/v1/listen",
                    Map.of("Origin", "https://evil.example", "Content-Type", "text/plain"), WAV);
            assertEquals(403, r.statusCode());
            assertFalse(r.headers().firstValue("Access-Control-Allow-Origin").isPresent());
            assertEquals(403, send(m, "GET", "/health", Map.of("Origin", "https://evil.example"), null).statusCode());
        }
    }

    @Test
    void anAllowedPageGetsCorsAndItsPreflightAnswered() throws Exception {
        MaunaConfig config = new MaunaConfig("127.0.0.1", 0, "sekrit", null, Set.of("http://localhost:5173"));
        try (Mauna m = Mauna.start(config, engines())) {
            HttpResponse<String> pre = send(m, "OPTIONS", "/v1/listen", Map.of("Origin", "http://localhost:5173",
                    "Access-Control-Request-Method", "POST", "Access-Control-Request-Headers", "authorization"), null);
            assertEquals(204, pre.statusCode());   // no key needed: a browser sends none with a preflight
            assertEquals("http://localhost:5173", pre.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());
            assertEquals("authorization", pre.headers().firstValue("Access-Control-Allow-Headers").orElseThrow());
            HttpResponse<String> r = send(m, "POST", "/v1/listen", Map.of("Origin", "http://localhost:5173",
                    "Authorization", "Token sekrit", "Content-Type", "audio/wav"), WAV);
            assertEquals(200, r.statusCode());
            assertEquals("http://localhost:5173", r.headers().firstValue("Access-Control-Allow-Origin").orElseThrow());
            // a refusal carries CORS too, so the page can read why
            HttpResponse<String> no = send(m, "POST", "/v1/listen", Map.of("Origin", "http://localhost:5173"), WAV);
            assertEquals(401, no.statusCode());
            assertTrue(no.headers().firstValue("Access-Control-Allow-Origin").isPresent());
        }
    }

    @Test
    void aRequestThroughARenamedHostIsRefusedOnLoopback() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines());
                Socket s = new Socket("127.0.0.1", m.port())) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(("GET /health HTTP/1.1\r\nHost: rebound.example:" + m.port()
                    + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            String status = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                    .readLine();
            assertTrue(status.startsWith("HTTP/1.1 403 "), status);
        }
    }

    @Test
    void aRefusalSentBeforeTheBodyArrivesSaysItClosesTheConnection() throws Exception {
        // Mauna refuses before reading the body, and Jetty then drops a connection whose body is still due. Without
        // "Connection: close" a client reuses it and its next request fails with no response (issue #75).
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines());
                Socket s = new Socket("127.0.0.1", m.port())) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(("POST /v1/listen HTTP/1.1\r\nHost: 127.0.0.1:" + m.port()
                    + "\r\nAuthorization: Token wrong\r\nContent-Type: audio/wav\r\nContent-Length: " + WAV.length
                    + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));   // the body not sent yet
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            String status = in.readLine();
            assertTrue(status.startsWith("HTTP/1.1 401 "), status);
            List<String> headers = new java.util.ArrayList<>();
            for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) headers.add(line);
            assertTrue(headers.stream().anyMatch(h -> h.equalsIgnoreCase("Connection: close")), headers.toString());
        }
    }

    @Test
    void anAnswerAfterTheWholeBodyIsReadKeepsTheConnection() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines());
                Socket s = new Socket("127.0.0.1", m.port())) {
            s.setSoTimeout(10_000);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            for (int i = 0; i < 2; i++) {   // the second on the same connection
                s.getOutputStream().write(("POST /v1/listen HTTP/1.1\r\nHost: 127.0.0.1:" + m.port()
                        + "\r\nAuthorization: Token sekrit\r\nContent-Type: audio/wav\r\nContent-Length: " + WAV.length
                        + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().write(WAV);
                String status = in.readLine();
                assertTrue(status != null && status.startsWith("HTTP/1.1 200 "), status);
                List<String> headers = new java.util.ArrayList<>();
                for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) headers.add(line);
                assertFalse(headers.stream().anyMatch(h -> h.toLowerCase(java.util.Locale.ROOT).startsWith("connection:")),
                        headers.toString());
                int length = headers.stream().filter(h -> h.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
                        .map(h -> Integer.parseInt(h.substring(h.indexOf(':') + 1).trim())).findFirst().orElseThrow();
                assertEquals(length, in.skip(length));   // the JSON is ASCII: a char per byte
            }
        }
    }

    @Test
    void allowedOriginsComeFromTheEnvironment() {
        MaunaConfig c = MaunaConfig.fromEnvironment(Map.of("MAUNA_ALLOWED_ORIGINS", " http://localhost:5173, ,https://a.example "));
        assertEquals(Set.of("http://localhost:5173", "https://a.example"), c.allowedOrigins());
        assertEquals(Set.of(), MaunaConfig.defaults().allowedOrigins());
        assertEquals(Set.of("https://app.example"),
                MaunaConfig.fromEnvironment(Map.of("MAUNA_ALLOWED_ORIGINS", "https://App.Example")).allowedOrigins());
        assertThrows(IllegalArgumentException.class,
                () -> MaunaConfig.fromEnvironment(Map.of("MAUNA_ALLOWED_ORIGINS", "localhost:5173")));
        assertThrows(IllegalArgumentException.class,
                () -> MaunaConfig.fromEnvironment(Map.of("MAUNA_ALLOWED_ORIGINS", "https://a.example/path")));
    }

    @Test
    void aHostServerPassingNoKeysKeepsTheConfiguredMasterKey() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines(), null, null)) {
            assertEquals(401, send(m, "POST", "/v1/auth/grant", Map.of(), null).statusCode());
            assertEquals(200, grant(m, "Token sekrit", null).statusCode());
        }
    }

    @Test
    void noSpellingOfAV1PathOrMethodSkipsTheKey() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines())) {
            assertEquals(401, send(m, "OPTIONS", "/v1/listen", Map.of(), null).statusCode());
            assertEquals(401, send(m, "HEAD", "/v1/listen", Map.of(), null).statusCode());
            for (String target : List.of("/v1/%6Cisten", "/x/../v1/listen", "/v1/./listen", "//v1/listen",
                    "/v1/listen;x=1", "/v1%2Flisten")) {
                try (Socket s = new Socket("127.0.0.1", m.port())) {
                    s.setSoTimeout(10_000);
                    s.getOutputStream().write(("POST " + target + " HTTP/1.1\r\nHost: 127.0.0.1:" + m.port()
                            + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    String status = new BufferedReader(
                            new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII)).readLine();
                    assertTrue(status.matches("HTTP/1.1 (400|401|404) .*"), target + " -> " + status);
                }
            }
        }
    }
}
