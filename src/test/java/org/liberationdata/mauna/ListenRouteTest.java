package org.liberationdata.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.audio.Wavs;
import org.liberationdata.mauna.engine.FakeVoiceEngines;
import org.liberationdata.mauna.engine.Transcript;
import org.liberationdata.mauna.engine.VoiceModel;

class ListenRouteTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final byte[] WAV = Wavs.pcm16(16000, 1, new float[1600]);

    private static FakeVoiceEngines engines() {
        return new FakeVoiceEngines(List.of(new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)))
                .transcribing(s -> new Transcript("Hi.", "en", List.of()));
    }

    private static HttpResponse<String> post(Mauna m, String path, String auth, byte[] body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(m.url() + path)).header("Content-Type", "audio/wav")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (auth != null) b.header("Authorization", auth);
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void transcribesAWavOverHttp() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines())) {
            HttpResponse<String> r = post(m, "/v1/listen?model=nova-3&punctuate=true", null, WAV);
            assertEquals(200, r.statusCode());
            assertEquals("application/json", r.headers().firstValue("Content-Type").orElseThrow());
            assertTrue(r.body().contains("\"transcript\":\"Hi.\""), r.body());
        }
    }

    @Test
    void noLanguageIsEnglishUnlessALocalModelIsNamed() throws Exception {
        FakeVoiceEngines e = engines();
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), e)) {
            assertEquals(200, post(m, "/v1/listen?model=nova-3", null, WAV).statusCode());
            assertEquals(200, post(m, "/v1/listen?model=whisper", null, WAV).statusCode());
            assertEquals(200, post(m, "/v1/listen?model=nova-3&detect_language=true", null, WAV).statusCode());
            assertEquals(200, post(m, "/v1/listen?model=whisper&language=fr", null, WAV).statusCode());
            assertEquals(List.of(Optional.of("en"), Optional.empty(), Optional.empty(), Optional.of("fr")),
                    e.languages());
        }
    }

    @Test
    void withAMasterKeyItIsNeeded() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines())) {
            HttpResponse<String> none = post(m, "/v1/listen", null, WAV);
            assertEquals(401, none.statusCode());
            assertTrue(none.body().contains("INVALID_AUTH"));
            assertEquals(401, post(m, "/v1/listen", "Token wrong", WAV).statusCode());
            assertEquals(401, post(m, "/v1/listen", "Basic sekrit", WAV).statusCode());
            assertEquals(401, post(m, "/v1/listen", "sekrit", WAV).statusCode());
            assertEquals(200, post(m, "/v1/listen", "Token sekrit", WAV).statusCode());
            assertEquals(200, post(m, "/v1/listen", "bearer  sekrit ", WAV).statusCode());
            // health needs no key: a load balancer checks it
            assertEquals(200, HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/health")).build(),
                    HttpResponse.BodyHandlers.ofString()).statusCode());
        }
    }

    @Test
    void aMasterKeyWithSpaceAroundItStillWorks() throws Exception {
        // HTTP trims a header value, so a key set with a trailing newline could otherwise never be sent.
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, " sekrit\n"), engines())) {
            assertEquals(200, post(m, "/v1/listen", "Token sekrit", WAV).statusCode());
        }
    }

    @Test
    void keysFromWhoeverRunsMaunaDontDropAConfiguredMasterKey() throws Exception {
        // a Fornax4j server's keys, and Mauna's own as well
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines(),
                org.liberationdata.mauna.auth.KeyCheck.accepting("server-key"::equals), null)) {
            assertEquals(200, post(m, "/v1/listen", "Token server-key", WAV).statusCode());
            assertEquals(200, post(m, "/v1/listen", "Token sekrit", WAV).statusCode());
            assertEquals(401, post(m, "/v1/listen", "Token other", WAV).statusCode());
            assertEquals(401, post(m, "/v1/listen", null, WAV).statusCode());
        }
    }

    @Test
    void aBodyDeclaredOverTheCapIsRefusedBeforeItIsRead() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines());
                Socket s = new Socket("127.0.0.1", m.port())) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write(("POST /v1/listen HTTP/1.1\r\nHost: 127.0.0.1:" + m.port() + "\r\nContent-Type: audio/wav\r\n"
                    + "Content-Length: " + (300L << 20) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            s.getOutputStream().flush();
            String status = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII))
                    .readLine();
            assertTrue(status.startsWith("HTTP/1.1 413 "), status);
        }
    }

    @Test
    void anUnexpectedEngineFailureIsA500ThatKeepsItsMessageToTheServer() throws Exception {
        FakeVoiceEngines failing = new FakeVoiceEngines(
                List.of(new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)))
                .transcribing(s -> { throw new IllegalStateException("cannot read /home/someone/models/x.gguf"); });
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), failing)) {
            HttpResponse<String> r = post(m, "/v1/listen", null, WAV);
            assertEquals(500, r.statusCode());
            assertEquals("application/json", r.headers().firstValue("Content-Type").orElseThrow());
            assertFalse(r.body().contains("/home/someone"), r.body());
        }
    }

    @Test
    void anEngineThatDiesOfAnErrorIsA500ThatNamesNoPath() throws Exception {
        FakeVoiceEngines dying = new FakeVoiceEngines(
                List.of(new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)))
                .transcribing(s -> { throw new UnsatisfiedLinkError("/opt/private/libwhisper.so"); });
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), dying)) {
            HttpResponse<String> r = post(m, "/v1/listen", null, WAV);
            assertEquals(500, r.statusCode());
            assertEquals("application/json", r.headers().firstValue("Content-Type").orElseThrow());
            assertFalse(r.body().contains("/opt/private"), r.body());
        }
    }

    @Test
    void listenIsPostOnly() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines())) {
            HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/listen")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(405, r.statusCode());
            assertEquals("POST", r.headers().firstValue("Allow").orElseThrow());
        }
    }
}
