package org.fornax4j.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.fornax4j.mauna.engine.Audio;
import org.fornax4j.mauna.engine.FakeVoiceEngines;
import org.fornax4j.mauna.engine.Pronunciations;
import org.fornax4j.mauna.engine.Voice;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.http.Reply;
import tools.jackson.databind.JsonNode;

/** {@code POST /v1/speak} over HTTP: the route around {@link org.fornax4j.mauna.speak.SpeechRequest}. */
class SpeakRouteTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static FakeVoiceEngines engines() {
        return new FakeVoiceEngines(List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
                .speaking(t -> new Audio(new float[2400], 24000));
    }

    private static HttpResponse<byte[]> post(Mauna m, String path, String auth, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(m.url() + path))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        if (auth != null) b.header("Authorization", auth);
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    void speaksAWavOverHttp() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines())) {
            HttpResponse<byte[]> r = post(m, "/v1/speak?sample_rate=16000", "Token sekrit",
                    "{\"text\":\"Hello there.\"}");
            assertEquals(200, r.statusCode());
            assertEquals("audio/wav", r.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("kokoro", r.headers().firstValue("dg-model-name").orElseThrow());
            assertEquals(44 + 2 * 1600, r.body().length);   // 0.1 s at 16 kHz
        }
    }

    @Test
    void saysMaunasNameAsSpelledAndCountsTheTextAsSent() throws Exception {
        FakeVoiceEngines fake = engines();
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), fake)) {
            HttpResponse<byte[]> r = post(m, "/v1/speak", null, "{\"text\":\"Mauna says hi.\"}");
            assertEquals(200, r.statusCode());
            assertEquals("14", r.headers().firstValue("dg-char-count").orElseThrow());
            assertSame(fake, m.engines(), "Mauna.engines() stays the engines it was given");
        }
        assertEquals(List.of("Mau-na says hi."), fake.calls().stream().filter(c -> c.method().equals("speak"))
                .map(FakeVoiceEngines.Call::input).toList());
    }

    @Test
    void saysTheTextAsSentWithPronunciationsTurnedOff() throws Exception {
        FakeVoiceEngines fake = engines();
        MaunaConfig off = new MaunaConfig("127.0.0.1", 0, null, null, Set.of(), null, null, null, 8, 64,
                Pronunciations.NONE);
        try (Mauna m = Mauna.start(off, fake)) {
            assertEquals(200, post(m, "/v1/speak", null, "{\"text\":\"Mauna says hi.\"}").statusCode());
        }
        assertEquals(List.of("Mauna says hi."), fake.calls().stream().filter(c -> c.method().equals("speak"))
                .map(FakeVoiceEngines.Call::input).toList());
    }

    @Test
    void speaksInTheLocalVoiceAskedForAndRefusesOneThatIsntHere() throws Exception {
        FakeVoiceEngines voiced = new FakeVoiceEngines(List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH),
                true, List.of(new Voice("af_heart", "en-US", "female"), new Voice("bm_george", "en-GB", "male")))))
                .speaking(t -> new Audio(new float[2400], 24000));
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), voiced)) {
            HttpResponse<byte[]> r = post(m, "/v1/speak?model=kokoro-bm_george", null, "{\"text\":\"Hello.\"}");
            assertEquals(200, r.statusCode());
            assertEquals("kokoro", r.headers().firstValue("dg-model-name").orElseThrow());
            HttpResponse<byte[]> refused = post(m, "/v1/speak?model=kokoro-nobody", null, "{\"text\":\"Hello.\"}");
            assertEquals(400, refused.statusCode());
            String message = Reply.JSON.readTree(refused.body()).get("err_msg").asString();
            assertTrue(message.contains("kokoro-af_heart, kokoro-bm_george (GET /v1/models lists them)"), message);
            // Deepgram's voice names are no voices here
            HttpResponse<byte[]> deepgrams = post(m, "/v1/speak?model=aura-2-thalia-en", null, "{\"text\":\"Hello.\"}");
            assertEquals(400, deepgrams.statusCode());
            assertTrue(Reply.JSON.readTree(deepgrams.body()).get("err_msg").asString()
                    .startsWith("model aura-2-thalia-en isn't a voice here; ask for one of kokoro-af_heart"));
        }
        assertEquals(List.of("bm_george"), voiced.voices());
    }

    @Test
    void itNeedsAKeyAndTheSpeakScopeAndAPost() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines())) {
            assertEquals(401, post(m, "/v1/speak", null, "{\"text\":\"Hi\"}").statusCode());
            HttpResponse<String> get = HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/speak"))
                    .header("Authorization", "Token sekrit").build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(405, get.statusCode());
            assertEquals("POST", get.headers().firstValue("Allow").orElseThrow());
        }
    }

    @Test
    void aBodyOverTheCapIsA413ThatSaysTheCap() throws Exception {
        // Over a raw socket that sends only the headers: Mauna answers before reading the body, so a client still
        // sending one can see its pipe broken before it reads the answer.
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines());
                java.net.Socket s = new java.net.Socket("127.0.0.1", m.port())) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(("POST /v1/speak HTTP/1.1\r\nHost: 127.0.0.1:" + m.port()
                    + "\r\nContent-Type: application/json\r\nContent-Length: 70000\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            java.io.BufferedReader in = new java.io.BufferedReader(
                    new java.io.InputStreamReader(s.getInputStream(), java.nio.charset.StandardCharsets.US_ASCII));
            String status = in.readLine();
            assertTrue(status.startsWith("HTTP/1.1 413 "), status);
            StringBuilder rest = new StringBuilder();   // the headers, then the JSON body, which ends with }
            for (String line = in.readLine(); line != null; line = in.readLine()) {
                rest.append(line).append('\n');
                if (line.endsWith("}")) break;
            }
            assertTrue(rest.toString().contains("the body is over 64 KiB"), rest.toString());
        }
    }

    @Test
    void anEngineThatDiesOfAnErrorIsA500ThatNamesNoPath() throws Exception {
        FakeVoiceEngines dying = new FakeVoiceEngines(
                List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
                .speaking(t -> { throw new UnsatisfiedLinkError("/opt/private/libspeak.so"); });
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), dying)) {
            HttpResponse<byte[]> r = post(m, "/v1/speak", null, "{\"text\":\"Hi\"}");
            assertEquals(500, r.statusCode());
            assertEquals("application/json", r.headers().firstValue("Content-Type").orElseThrow());
            assertTrue(new String(r.body()).contains("err_msg"), new String(r.body()));
            assertTrue(!new String(r.body()).contains("/opt/private"), new String(r.body()));
        }
    }

    @Test
    void aSpeedOutOfRangeOrNotANumberIsRefusedAsDeepgramRefusesIt() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines())) {
            HttpResponse<byte[]> out = post(m, "/v1/speak?speed=2.0", null, "{\"text\":\"Hi\"}");
            assertEquals(400, out.statusCode());
            JsonNode body = Reply.JSON.readTree(out.body());
            assertEquals("Bad Request", body.get("err_code").asString());
            assertEquals("'speed' must be within documented range.", body.get("err_msg").asString());
            HttpResponse<byte[]> nan = post(m, "/v1/speak?speed=fast", null, "{\"text\":\"Hi\"}");
            assertEquals(400, nan.statusCode());
            body = Reply.JSON.readTree(nan.body());
            assertEquals("INVALID_QUERY_PARAMETER", body.get("err_code").asString());
            assertEquals("Failed to deserialize query parameters: invalid float literal", body.get("err_msg").asString());
            assertEquals(200, post(m, "/v1/speak?speed=0.7", null, "{\"text\":\"Hi\"}").statusCode());
        }
    }

    @Test
    void aRefusalIsDeepgramsJsonError() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines())) {
            HttpResponse<byte[]> r = post(m, "/v1/speak?encoding=mp3", null, "{\"text\":\"Hi\"}");
            assertEquals(400, r.statusCode());
            assertEquals("application/json", r.headers().firstValue("Content-Type").orElseThrow());
            assertTrue(new String(r.body()).contains("err_msg"));
        }
    }

    @Test
    void givesAWorkingSoundsClipOverHttp() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines())) {
            HttpRequest.Builder get = HttpRequest.newBuilder(URI.create(m.url() + "/v1/speak/working?sound=ambience&seconds=1"));
            HttpResponse<byte[]> r = HTTP.send(get.header("Authorization", "Token sekrit").build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, r.statusCode());
            assertEquals("audio/wav", r.headers().firstValue("Content-Type").orElseThrow());
            assertEquals(44 + 2 * 24000, r.body().length);
            assertEquals(401, HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/speak/working?seconds=1"))
                    .build(), HttpResponse.BodyHandlers.ofByteArray()).statusCode());
            HttpResponse<byte[]> posted = post(m, "/v1/speak/working?seconds=1", "Token sekrit", "{}");
            assertEquals(405, posted.statusCode());
            assertEquals("GET, HEAD", posted.headers().firstValue("Allow").orElseThrow());
            assertEquals(400, HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/speak/working?seconds=99"))
                    .header("Authorization", "Token sekrit").build(), HttpResponse.BodyHandlers.ofByteArray())
                    .statusCode());
        }
    }

    @Test
    void theClipAnswersHeadWithoutABodyAndNeedsAKeyThatMaySpeak(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit", null, Set.of(), null, null, dir, 8, 64),
                engines())) {
            URI clip = URI.create(m.url() + "/v1/speak/working?seconds=1");
            HttpResponse<byte[]> head = HTTP.send(HttpRequest.newBuilder(clip).method("HEAD",
                    HttpRequest.BodyPublishers.noBody()).header("Authorization", "Token sekrit").build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, head.statusCode());
            assertEquals("audio/wav", head.headers().firstValue("Content-Type").orElseThrow());
            assertEquals(0, head.body().length);
            String p = Reply.JSON.readTree(HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/projects"))
                    .header("Authorization", "Token sekrit").build(), HttpResponse.BodyHandlers.ofString()).body())
                    .get("projects").get(0).get("project_id").asString();
            String listener = Reply.JSON.readTree(post(m, "/v1/projects/" + p + "/keys", "Token sekrit",
                    "{\"comment\":\"ears\",\"scopes\":[\"listen\"]}").body()).get("key").asString();
            assertEquals(403, HTTP.send(HttpRequest.newBuilder(clip).header("Authorization", "Token " + listener).build(),
                    HttpResponse.BodyHandlers.ofByteArray()).statusCode());
        }
    }

    @Test
    void theConfiguredSpeedIsSpokenAtUnlessTheRequestAsksForOne() throws Exception {
        FakeVoiceEngines fake = engines();
        MaunaConfig config = new MaunaConfig("127.0.0.1", 0, null, null, Set.of(), null, null, null, 8, 64, null, null,
                0.9f);
        try (Mauna m = Mauna.start(config, fake)) {
            assertEquals(200, post(m, "/v1/speak", null, "{\"text\":\"Hi\"}").statusCode());
            assertEquals(200, post(m, "/v1/speak?speed=1.5", null, "{\"text\":\"Hi\"}").statusCode());
            assertEquals(400, post(m, "/v1/speak?speed=1.6", null, "{\"text\":\"Hi\"}").statusCode());
        }
        assertEquals(List.of(0.9f, 1.5f), fake.speeds());
    }
}
