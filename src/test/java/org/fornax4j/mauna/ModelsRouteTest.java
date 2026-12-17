package org.fornax4j.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.InstantSource;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.mauna.auth.Scope;
import org.fornax4j.mauna.engine.Audio;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.FakeVoiceEngines;
import org.fornax4j.mauna.engine.ListenEvent;
import org.fornax4j.mauna.engine.ListenOptions;
import org.fornax4j.mauna.engine.Transcript;
import org.fornax4j.mauna.engine.TranscriptionStream;
import org.fornax4j.mauna.engine.Voice;
import org.fornax4j.mauna.engine.VoiceEngines;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.engine.VoiceModel.Kind;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.keys.KeyStore;
import tools.jackson.databind.JsonNode;

/** {@code GET /v1/models}: the models and voices here, as Deepgram lists its own, for any valid key. */
class ModelsRouteTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @TempDir
    Path dir;

    private final FakeVoiceEngines engines = new FakeVoiceEngines(List.of(
            new VoiceModel("whisper", Set.of(Kind.TRANSCRIPTION), true),
            new VoiceModel("kokoro", Set.of(Kind.SPEECH), false, List.of(new Voice("af_heart", "en-US", "female"),
                    new Voice("bm_george", "en-GB", "male"), new Voice("amy", null, null))),
            new VoiceModel("lfm-audio", Set.of(Kind.TRANSCRIPTION, Kind.SPEECH), true)));

    private static HttpResponse<String> send(Mauna m, String method, String path, String auth) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(m.url() + path))
                .method(method, HttpRequest.BodyPublishers.noBody());
        if (auth != null) b.header("Authorization", auth);
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode json(HttpResponse<String> r) {
        assertEquals(200, r.statusCode(), r.body());
        return Reply.JSON.readTree(r.body());
    }

    @Test
    void listsTheModelsThatTranscribeAndEachVoiceOfThoseThatSpeakInDeepgramsShape() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            JsonNode got = json(send(m, "GET", "/v1/models?include_outdated=true", null));
            assertEquals(Reply.JSON.readTree("""
                    {"stt": [
                      {"name": "whisper", "canonical_name": "whisper", "architecture": "whisper", "metadata": {"loaded": true}},
                      {"name": "lfm-audio", "canonical_name": "lfm-audio", "architecture": "lfm-audio",
                       "metadata": {"loaded": true}}],
                     "tts": [
                      {"name": "af_heart", "canonical_name": "kokoro-af_heart", "architecture": "kokoro",
                       "languages": ["en-US"],
                       "metadata": {"accent": "American", "display_name": "Heart", "tags": ["feminine"], "loaded": false}},
                      {"name": "bm_george", "canonical_name": "kokoro-bm_george", "architecture": "kokoro",
                       "languages": ["en-GB"],
                       "metadata": {"accent": "British", "display_name": "George", "tags": ["masculine"], "loaded": false}},
                      {"name": "amy", "canonical_name": "kokoro-amy", "architecture": "kokoro", "metadata": {"loaded": false}},
                      {"name": "lfm-audio", "canonical_name": "lfm-audio", "architecture": "lfm-audio",
                       "metadata": {"loaded": true}}]}
                    """), got);
        }
    }

    @Test
    void aVoicesMetadataKeysGoOutInDeepgramsOrder() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            // As sent, not as parsed: JSON equality doesn't see key order.
            String body = send(m, "GET", "/v1/models", null).body();
            assertTrue(body.contains(
                    "\"metadata\":{\"accent\":\"American\",\"display_name\":\"Heart\",\"tags\":[\"feminine\"],\"loaded\":false}"), body);
        }
    }

    @Test
    void anyValidKeyOrTokenMayListAsForTheProjectsButNoOneWithout() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit", null, Set.of(), null, null, dir),
                engines)) {
            KeyStore cli = new KeyStore(dir, InstantSource.system());
            String listen = cli.create("l", EnumSet.of(Scope.LISTEN), List.of(), null).secret();
            String speak = cli.create("s", EnumSet.of(Scope.SPEAK), List.of(), null).secret();
            Thread.sleep(1500);   // the new keys noticed
            String token = json(send(m, "POST", "/v1/auth/grant", "Token " + listen)).get("access_token").asString();
            for (String auth : List.of("Token sekrit", "Token " + listen, "Token " + speak, "Bearer " + token)) {
                assertEquals(2, json(send(m, "GET", "/v1/models", auth)).get("stt").size(), auth);
                HttpResponse<String> head = send(m, "HEAD", "/v1/models", auth);
                assertEquals(200, head.statusCode(), auth);
                assertEquals("", head.body(), auth);
            }
            assertEquals(401, send(m, "GET", "/v1/models", null).statusCode());
            assertEquals(401, send(m, "GET", "/v1/models", "Token wrong").statusCode());
        }
    }

    @Test
    void onlyGetAndHeadAreAllowed() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            for (String method : List.of("POST", "PUT", "DELETE")) {
                HttpResponse<String> r = send(m, method, "/v1/models", null);
                assertEquals(405, r.statusCode(), method);
                assertEquals("GET, HEAD", r.headers().firstValue("Allow").orElseThrow(), method);
            }
            // Only the exact path lists.
            assertEquals(404, send(m, "GET", "/v1/models/kokoro", null).statusCode());
        }
    }

    @Test
    void enginesThatCantListAnswerAsTheirFailureSays() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), new Unlisted(new EngineException(
                EngineException.Reason.FAILED, "can't reach http://10.0.0.7:8080/v1/models", null)))) {
            HttpResponse<String> r = send(m, "GET", "/v1/models", null);
            assertEquals(500, r.statusCode());
            // The engine's own words are the operator's: the client gets a fixed reason.
            assertTrue(r.body().contains("the model failed; the server's log says why"), r.body());
            assertFalse(r.body().contains("10.0.0.7"), r.body());
        }
        // Anything else is a bug, whose message may name paths on this machine: it stays in the log.
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), new Unlisted(
                new IllegalStateException("can't read /secret/path")))) {
            HttpResponse<String> r = send(m, "GET", "/v1/models", null);
            assertEquals(500, r.statusCode());
            assertFalse(r.body().contains("/secret/path"), r.body());
        }
    }

    /** Engines that can't list their models, and are asked for nothing else. */
    private record Unlisted(RuntimeException failure) implements VoiceEngines {
        @Override public List<VoiceModel> models() { throw failure; }
        @Override public Transcript transcribe(String model, float[] samples, int sampleRate, String language) {
            throw new AssertionError();
        }
        @Override public Audio speak(String model, String text, String voice, float speed, int sampleRate) {
            throw new AssertionError();
        }
        @Override public TranscriptionStream listen(String model, ListenOptions options, Consumer<ListenEvent> onEvent) {
            throw new AssertionError();
        }
    }
}
