package org.liberationdata.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.mauna.engine.Audio;
import org.liberationdata.mauna.engine.FakeVoiceEngines;
import org.liberationdata.mauna.engine.ListenEvent;
import org.liberationdata.mauna.engine.Transcript;
import org.liberationdata.mauna.engine.Voice;
import org.liberationdata.mauna.engine.VoiceModel;
import org.liberationdata.mauna.http.Reply;
import tools.jackson.databind.JsonNode;

/**
 * A desktop voice-assistant client, replayed: what it sends, in the order and shape it sends it, with the fields it
 * reads checked in what comes back. Its server holds a per-user key, made with the operator's key, and uses it as it
 * is: it checks the key ({@code GET /v1/projects}) and picks a voice from {@code GET /v1/models}, then hands the key to
 * its page, which opens each socket with it as a {@code token} subprotocol, from the client's own loopback origin.
 * Speech is half-duplex: the listen socket closes before a reply is spoken, and opens again after. Time is compressed:
 * audio goes as fast as it is taken, and the {@code KeepAlive} the client sends every 8 s goes once, between frames.
 */
class ClientReplayTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** The page's origin: the client's own server on loopback, which Mauna's operator allows. */
    private static final String ORIGIN = "http://127.0.0.1:47811";

    /** The client's frame: 4096 samples captured at 48 kHz, sent at 16 kHz as linear16 (1365 samples, 2730 bytes). */
    private static final int FRAME_SAMPLES = Math.round(4096 / 3f);

    /** The client's word corrections, {@code heard:intended}, each sent as a {@code replace}. */
    private static final List<String> REPLACEMENTS = List.of("go planner:GOAP", "Kaplan:Kotlin",
            "tooling vacations:tool invocations");

    /** The listen socket's query, in the client's order: its recogniser's name, then the audio, then the rest. */
    private static final List<Map.Entry<String, String>> LISTEN = listen();

    @TempDir
    Path dir;

    private final FakeVoiceEngines engines = new FakeVoiceEngines(List.of(
            new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true),
            new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true, List.of(
                    new Voice("af_heart", "en-US", "female"), new Voice("ff_siwis", "fr-FR", "female"),
                    new Voice("bm_george", "en-GB", "male")))))
            .speaking(text -> new Audio(new float[2400], 24000));

    private static List<Map.Entry<String, String>> listen() {
        List<Map.Entry<String, String>> q = new ArrayList<>(List.of(Map.entry("model", "nova-3"),
                Map.entry("encoding", "linear16"), Map.entry("sample_rate", "16000"), Map.entry("channels", "1"),
                Map.entry("endpointing", "500"), Map.entry("interim_results", "true"),
                Map.entry("utterance_end_ms", "1000"), Map.entry("punctuate", "true"),
                Map.entry("smart_format", "true")));
        for (String r : REPLACEMENTS) q.add(Map.entry("replace", r));
        return q;
    }

    /** The speak socket's query, for the voice its server picked, at the client's default pace. */
    private static List<Map.Entry<String, String>> speak(String voice) {
        return List.of(Map.entry("model", voice), Map.entry("encoding", "linear16"), Map.entry("sample_rate", "24000"),
                Map.entry("container", "none"), Map.entry("speed", "1.15"));
    }

    /** A query written as a browser's URLSearchParams writes it: form encoding, so a space is {@code +}. */
    private static String query(List<Map.Entry<String, String>> params) {
        return params.stream().map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8)).collect(Collectors.joining("&"));
    }

    /** What a client socket heard, in order: each text as JSON, each binary message as its length. */
    private static final class Heard implements WebSocket.Listener {
        final LinkedBlockingQueue<Object> heard = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        private final StringBuilder part = new StringBuilder();
        private int bytes;

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                heard.add(Reply.JSON.readTree(part.toString()));
                part.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            bytes += data.remaining();
            if (last) {
                heard.add(bytes);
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

        Object next() throws InterruptedException {
            Object o = heard.poll(10, TimeUnit.SECONDS);
            if (o == null) throw new AssertionError("nothing heard");
            return o;
        }

        JsonNode json() throws InterruptedException {
            Object o = next();
            if (!(o instanceof JsonNode j)) throw new AssertionError("audio where a message was due: " + o);
            return j;
        }
    }

    /** Opens a socket as the page does: the key as a {@code token} subprotocol, from its own origin. */
    private static WebSocket open(Mauna m, String path, List<Map.Entry<String, String>> params, String key,
            Heard heard) {
        WebSocket ws = HTTP.newWebSocketBuilder().subprotocols("token", key).header("Origin", ORIGIN)
                .buildAsync(URI.create(m.url().replace("http", "ws") + path + "?" + query(params)), heard).join();
        assertEquals("token", ws.getSubprotocol());   // echoed, or the browser drops the socket
        return ws;
    }

    private static HttpResponse<String> get(Mauna m, String path, String auth) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + path)).header("Authorization", auth).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    /**
     * {@code ws.close()} as the client calls it, right after its {@code CloseStream} or {@code Close}: Mauna may have
     * closed the socket already in answer to that, and a browser's close is then a no-op, where the JDK's fails with
     * "Output closed". Any other failure is still one.
     */
    private static void closeAsABrowserDoes(WebSocket ws) {
        try {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "").join();
        } catch (java.util.concurrent.CompletionException e) {
            if (!(e.getCause() instanceof java.io.IOException io && "Output closed".equals(io.getMessage()))) throw e;
        }
    }

    private static void await(BooleanSupplier done, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("waited for " + what);
            Thread.sleep(20);
        }
    }

    /** The per-user key, made as the operator's side makes it: listen and speak, no more. */
    private String userKey(Mauna m) throws Exception {
        String master = "Token operator-key";
        String project = Reply.JSON.readTree(get(m, "/v1/projects", master).body()).get("projects").get(0)
                .get("project_id").asString();
        HttpResponse<String> made = HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/projects/" + project
                + "/keys")).header("Authorization", master).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"comment\":\"one user\",\"scopes\":[\"member\"]}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, made.statusCode(), made.body());
        return Reply.JSON.readTree(made.body()).get("key").asString();
    }

    @Test
    void theClientsKeyCheckAndVoiceListAnswerWithWhatItReads() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "operator-key", null, Set.of(ORIGIN), null, null,
                dir), engines)) {
            String key = userKey(m);
            // Its key check: any 2xx accepts the key, a 401 or 403 refuses it.
            assertEquals(200, get(m, "/v1/projects", "Token " + key).statusCode());
            assertEquals(401, get(m, "/v1/projects", "Token not-a-key").statusCode());
            // Its voice list: tts entries in English or no language, each named by canonical_name, else name.
            HttpResponse<String> models = get(m, "/v1/models", "Token " + key);
            assertEquals(200, models.statusCode(), models.body());
            List<String> offered = new ArrayList<>();
            for (JsonNode e : Reply.JSON.readTree(models.body()).get("tts")) {
                List<String> languages = e.path("languages").valueStream().map(JsonNode::asString).toList();
                if (!languages.isEmpty() && languages.stream().noneMatch(l -> l.startsWith("en"))) continue;
                offered.add(e.hasNonNull("canonical_name") ? e.get("canonical_name").asString()
                        : e.get("name").asString());
            }
            assertEquals(List.of("kokoro-af_heart", "kokoro-bm_george"), offered);
        }
    }

    @Test
    void listenSpeakAndListenAgainAsTheClientDoes() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "operator-key", null, Set.of(ORIGIN), null, null,
                dir), engines)) {
            String key = userKey(m);

            // Listening: frames as captured, a KeepAlive among them.
            Heard heard = new Heard();
            WebSocket ws = open(m, "/v1/listen", LISTEN, key, heard);
            await(() -> !engines.streams().isEmpty(), "the stream");
            FakeVoiceEngines.FakeStream stream = engines.streams().get(0);
            assertEquals(16000, stream.options.sampleRate());
            assertEquals(500, stream.options.endpointingMs());
            assertTrue(stream.options.interim());
            byte[] frame = new byte[2 * FRAME_SAMPLES];
            for (int i = 0; i < 12; i++) {
                ws.sendBinary(ByteBuffer.wrap(frame), true).join();
                if (i == 5) ws.sendText("{\"type\":\"KeepAlive\"}", true).join();
            }
            await(() -> stream.samplesFed() == 12 * FRAME_SAMPLES, "the audio fed");

            // It reads type, is_final, speech_final and the first alternative's transcript, corrected.
            stream.emit(new ListenEvent.Partial("the go planner", 0.1, 0.45));
            JsonNode interim = heard.json();
            assertEquals("Results", interim.get("type").asString());
            assertFalse(interim.get("is_final").asBoolean());
            assertEquals("the GOAP", interim.get("channel").get("alternatives").get(0).get("transcript").asString());
            stream.emit(new ListenEvent.Final(new Transcript("The go planner ran in Kaplan.", "en", List.of(
                    new Transcript.Word("The", 0.1, 0.2, null), new Transcript.Word("go", 0.2, 0.3, null),
                    new Transcript.Word("planner", 0.3, 0.45, null), new Transcript.Word("ran", 0.45, 0.6, null),
                    new Transcript.Word("in", 0.6, 0.7, null), new Transcript.Word("Kaplan.", 0.7, 0.9, null))),
                    0.1, 0.9, true));
            JsonNode last = heard.json();
            assertEquals("Results", last.get("type").asString());
            assertTrue(last.get("is_final").asBoolean());
            assertTrue(last.get("speech_final").asBoolean());
            assertEquals("The GOAP ran in Kotlin.",
                    last.get("channel").get("alternatives").get(0).get("transcript").asString());

            // Its backstop: UtteranceEnd, once 1000 ms of audio pass the last word, with nothing else before it.
            for (int i = 0; i < 12; i++) ws.sendBinary(ByteBuffer.wrap(frame), true).join();
            assertEquals("UtteranceEnd", heard.json().get("type").asString());

            // A reply is due: CloseStream, and the socket closed at once, without waiting for the Metadata.
            ws.sendText("{\"type\":\"CloseStream\"}", true).join();
            closeAsABrowserDoes(ws);
            await(stream::closed, "the stream closed");
            assertEquals(1, stream.finishes());

            // Speaking: a Speak and a Flush per sentence, the next after Flushed, then Close once all are flushed.
            Heard spoken = new Heard();
            WebSocket tts = open(m, "/v1/speak", speak("kokoro-af_heart"), key, spoken);
            List<String> sentences = List.of("Hello there.", "The plan has three steps.");
            for (String sentence : sentences) {
                tts.sendText(Reply.JSON.writeValueAsString(Map.of("type", "Speak", "text", sentence)), true).join();
                tts.sendText("{\"type\":\"Flush\"}", true).join();
                int audio = 0;
                for (Object o = spoken.next(); !(o instanceof JsonNode j && j.get("type").asString().equals("Flushed"));
                        o = spoken.next()) {
                    if (o instanceof Integer bytes) {
                        // Read as 16-bit samples at 24 kHz: an odd length would not make an Int16Array.
                        assertTrue(bytes > 0 && bytes % 2 == 0, "audio of " + bytes + " bytes");
                        audio += bytes;
                    } else {
                        // Ignored by the client, but only the opening Metadata is due: a Warning means unspoken text.
                        assertEquals("Metadata", ((JsonNode) o).get("type").asString(), o.toString());
                    }
                }
                assertEquals(4800, audio, sentence);
            }
            tts.sendText("{\"type\":\"Close\"}", true).join();
            // Anything but 1000 the client reports as a reply that couldn't be spoken.
            assertEquals(1000, spoken.closed.get(10, TimeUnit.SECONDS));
            assertEquals(List.of("af_heart", "af_heart"), engines.voices());
            assertEquals(List.of(24000, 24000), engines.rates());
            assertEquals(List.of(1.15f, 1.15f), engines.speeds());

            // Interrupted: Close and the socket closed at once, mid-reply.
            Heard cut = new Heard();
            WebSocket again = open(m, "/v1/speak", speak("kokoro-af_heart"), key, cut);
            again.sendText("{\"type\":\"Speak\",\"text\":\"This will be cut short.\"}", true).join();
            again.sendText("{\"type\":\"Flush\"}", true).join();
            again.sendText("{\"type\":\"Close\"}", true).join();
            closeAsABrowserDoes(again);

            // Listening again, with the same key: the sockets before gave their places back.
            Heard heardAgain = new Heard();
            WebSocket relisten = open(m, "/v1/listen", LISTEN, key, heardAgain);
            await(() -> engines.streams().size() == 2, "the second stream");
            relisten.sendBinary(ByteBuffer.wrap(frame), true).join();
            await(() -> engines.streams().get(1).samplesFed() == FRAME_SAMPLES, "the audio fed");
            relisten.sendText("{\"type\":\"CloseStream\"}", true).join();
            closeAsABrowserDoes(relisten);
            await(engines.streams().get(1)::closed, "the second stream closed");
        }
    }
}
