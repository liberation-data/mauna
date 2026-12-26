package org.fornax4j.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.mauna.engine.Audio;
import org.fornax4j.mauna.engine.FakeVoiceEngines;
import org.fornax4j.mauna.engine.Voice;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.http.Reply;
import tools.jackson.databind.JsonNode;

class SpeakSocketTest {

    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String QUERY = "/v1/speak?encoding=linear16&sample_rate=24000";

    private final FakeVoiceEngines engines = new FakeVoiceEngines(
            List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
            .speaking(text -> new Audio(new float[2400], 24000));

    /** What a client socket heard, in order: JSON types, and "audio:<bytes>". */
    private static final class Heard implements WebSocket.Listener {
        final LinkedBlockingQueue<String> heard = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        private final StringBuilder part = new StringBuilder();
        private int bytes;

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            part.append(data);
            if (last) {
                JsonNode j = Reply.JSON.readTree(part.toString());
                heard.add(j.get("type").asString());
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

    @Test
    void speaksOverASocketAuthenticatedBySubprotocol() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            Heard heard = new Heard();
            WebSocket ws = HTTP.newWebSocketBuilder().subprotocols("token", "sekrit")
                    .buildAsync(URI.create(m.url().replace("http", "ws") + QUERY), heard).join();
            assertEquals("token", ws.getSubprotocol());
            assertEquals("Metadata", heard.next());
            ws.sendText("{\"type\":\"Speak\",\"text\":\"Hello.\"}", true).join();
            ws.sendText("{\"type\":\"Flush\"}", true).join();
            assertEquals("audio:4800", heard.next());
            assertEquals("Flushed", heard.next());
            ws.sendText("{\"type\":\"Close\"}", true).join();
            assertEquals(1000, heard.closed.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void closeSpeaksWhatIsLeftBeforeTheSocketCloses() throws Exception {
        // As Deepgram does: Close straight after Speak, with or without a Flush, still has it spoken.
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            for (boolean flush : List.of(true, false)) {
                Heard heard = new Heard();
                WebSocket ws = HTTP.newWebSocketBuilder()
                        .buildAsync(URI.create(m.url().replace("http", "ws") + QUERY), heard).join();
                assertEquals("Metadata", heard.next());
                ws.sendText("{\"type\":\"Speak\",\"text\":\"Hello.\"}", true).join();
                if (flush) ws.sendText("{\"type\":\"Flush\"}", true).join();
                ws.sendText("{\"type\":\"Close\"}", true).join();
                assertEquals("audio:4800", heard.next());
                if (flush) assertEquals("Flushed", heard.next());
                assertEquals(1000, heard.closed.get(10, TimeUnit.SECONDS));
                assertTrue(heard.heard.isEmpty(), heard.heard.toString());
            }
        }
    }

    @Test
    void theEngineIsGivenTheSpellingOfAWordSplitAcrossSpeakMessagesAndNoMoreThanItTakes() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            Heard heard = new Heard();
            WebSocket ws = HTTP.newWebSocketBuilder()
                    .buildAsync(URI.create(m.url().replace("http", "ws") + QUERY), heard).join();
            assertEquals("Metadata", heard.next());
            ws.sendText("{\"type\":\"Speak\",\"text\":\"Hi from Mau\"}", true).join();
            ws.sendText("{\"type\":\"Speak\",\"text\":\"na.\"}", true).join();
            ws.sendText("{\"type\":\"Flush\"}", true).join();
            assertEquals("audio:4800", heard.next());
            assertEquals("Flushed", heard.next());
            // Two Speak messages within Deepgram's 2000 characters each: one call, past 4096 characters if spelled.
            String half = "Mauna ".repeat(333);
            for (int i = 0; i < 2; i++) ws.sendText("{\"type\":\"Speak\",\"text\":\"" + half + "\"}", true).join();
            ws.sendText("{\"type\":\"Flush\"}", true).join();
            assertEquals("audio:4800", heard.next());
            assertEquals("Flushed", heard.next());
            ws.sendText("{\"type\":\"Close\"}", true).join();
            assertEquals(1000, heard.closed.get(10, TimeUnit.SECONDS));
        }
        List<String> given = engines.calls().stream().filter(c -> c.method().equals("speak"))
                .map(c -> (String) c.input()).toList();
        assertEquals("Hi from Mau-na.", given.get(0));
        assertEquals(2, given.size(), given.toString());
        assertTrue(given.get(1).length() <= 4096, Integer.toString(given.get(1).length()));
    }

    @Test
    void aSpeakSocketWaitsPastTheListenSocketsIdleLimit() throws Exception {
        // A voice agent opens its speak socket before its reply is written: it must outlast a slow LLM, as Deepgram's
        // does, where a listen socket closes at 10 s and Jetty's backstop for it is 15.
        assertTrue(Mauna.SPEAK_IDLE.compareTo(Duration.ofMinutes(5)) >= 0, Mauna.SPEAK_IDLE.toString());
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            Heard heard = new Heard();
            WebSocket ws = HTTP.newWebSocketBuilder().buildAsync(URI.create(m.url().replace("http", "ws") + QUERY), heard)
                    .join();
            assertEquals("Metadata", heard.next());
            Thread.sleep(Mauna.LISTEN_IDLE.plusSeconds(1).toMillis());   // silent past 15 s
            assertTrue(!heard.closed.isDone(), "closed after " + Mauna.LISTEN_IDLE);
            ws.sendText("{\"type\":\"Speak\",\"text\":\"Hello.\"}", true).join();
            ws.sendText("{\"type\":\"Flush\"}", true).join();
            assertEquals("audio:4800", heard.next());
            assertEquals("Flushed", heard.next());
            ws.sendClose(1000, "").join();
        }
    }

    @Test
    void anUtteranceSlowerToSpeakThanTheWriteStallLimitIsStillSent() throws Exception {
        // A busy engine may take a while: the stall limit counts from the write, not from the client's last message.
        FakeVoiceEngines slow = new FakeVoiceEngines(
                List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
                .speaking(text -> {
                    try {
                        Thread.sleep(Mauna.SPEAK_WRITE_STALL.plusSeconds(1).toMillis());
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return new Audio(new float[2400], 24000);
                });
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), slow)) {
            Heard heard = new Heard();
            WebSocket ws = HTTP.newWebSocketBuilder().buildAsync(URI.create(m.url().replace("http", "ws") + QUERY), heard)
                    .join();
            assertEquals("Metadata", heard.next());
            ws.sendText("{\"type\":\"Speak\",\"text\":\"Hello.\"}", true).join();
            ws.sendText("{\"type\":\"Flush\"}", true).join();
            assertEquals("audio:4800", heard.heard.poll(Mauna.SPEAK_WRITE_STALL.plusSeconds(10).toMillis(),
                    TimeUnit.MILLISECONDS));
            assertEquals("Flushed", heard.next());
            ws.sendClose(1000, "").join();
        }
    }

    @Test
    void aGrantedTokenMaySpeak() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            HttpResponse<String> g = HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/auth/grant"))
                    .header("Authorization", "Token sekrit").POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            String token = Reply.JSON.readTree(g.body()).get("access_token").asString();
            Heard heard = new Heard();
            WebSocket ws = HTTP.newWebSocketBuilder().header("Authorization", "Bearer " + token)
                    .buildAsync(URI.create(m.url().replace("http", "ws") + QUERY), heard).join();
            assertEquals("Metadata", heard.next());
            ws.sendClose(1000, "").join();
        }
    }

    @Test
    void parametersMaunaCantServeAreAnHttpRefusal() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            var failed = HTTP.newWebSocketBuilder()
                    .buildAsync(URI.create(m.url().replace("http", "ws") + "/v1/speak?encoding=mp3"), new Heard());
            var e = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.CompletionException.class,
                    failed::join);
            assertEquals(400, ((java.net.http.WebSocketHandshakeException) e.getCause()).getResponse().statusCode());
        }
    }

    @Test
    void aSpeedRefusedAtTheHandshakeIsDeepgramsError() throws Exception {
        // As Deepgram's socket answers (golden speak-speed.jsonl), with its code and message.
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            URI u = URI.create(m.url());
            for (var asked : List.of(List.of("2.0", "Bad Request", "'speed' must be within documented range."),
                    List.of("fast", "INVALID_QUERY_PARAMETER",
                            "Failed to deserialize query parameters: invalid float literal"))) {
                try (java.net.Socket raw = new java.net.Socket(u.getHost(), u.getPort())) {
                    raw.getOutputStream().write(("GET /v1/speak?speed=" + asked.get(0) + " HTTP/1.1\r\nHost: "
                            + u.getHost() + ":" + u.getPort() + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                            + "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                            + "Connection: close\r\n\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    String answer = new String(raw.getInputStream().readAllBytes(),
                            java.nio.charset.StandardCharsets.UTF_8);
                    assertTrue(answer.startsWith("HTTP/1.1 400"), answer);
                    JsonNode body = Reply.JSON.readTree(answer.substring(answer.indexOf("\r\n\r\n") + 4));
                    assertEquals(asked.get(1), body.get("err_code").asString());
                    assertEquals(asked.get(2), body.get("err_msg").asString());
                }
            }
        }
    }

    @Test
    void subprotocolsAreNoKeyForAPlainRequestToTheSpeakRoute() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit"), engines)) {
            HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/speak"))
                    .header("Sec-WebSocket-Protocol", "token, sekrit").GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, r.statusCode());
        }
    }

    @Test
    void theConfiguredVoiceIsOnlyForTheConfiguredModel() throws Exception {
        FakeVoiceEngines two = new FakeVoiceEngines(List.of(
                new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true),
                new VoiceModel("piper", Set.of(VoiceModel.Kind.SPEECH), true)))
                .speaking(text -> new Audio(new float[2400], 24000));
        MaunaConfig config = new MaunaConfig("127.0.0.1", 0, null, null, Set.of(), "kokoro", "af_heart");
        try (Mauna m = Mauna.start(config, two)) {
            // No model, or an empty one: the configured one.
            for (String query : List.of("", "?model=", "?model=kokoro", "?model=piper")) {
                Heard heard = new Heard();
                WebSocket ws = HTTP.newWebSocketBuilder().buildAsync(URI.create(m.url().replace("http", "ws")
                        + "/v1/speak" + query), heard).join();
                assertEquals("Metadata", heard.next());
                ws.sendText("{\"type\":\"Speak\",\"text\":\"Hi.\"}", true).join();
                ws.sendText("{\"type\":\"Flush\"}", true).join();
                assertEquals("audio:4800", heard.next());
                ws.sendClose(1000, "").join();
            }
        }
        // piper has no af_heart: a client naming it gets its own default voice.
        assertEquals(java.util.Arrays.asList("af_heart", "af_heart", "af_heart", null), two.voices());
    }

    @Test
    void theConfiguredVoiceIsTheDefaultModelsWhenNoModelIsConfigured() throws Exception {
        MaunaConfig config = new MaunaConfig("127.0.0.1", 0, null, null, Set.of(), null, "bf_emma");
        try (Mauna m = Mauna.start(config, engines)) {
            for (String query : List.of("", "?model=kokoro")) {
                Heard heard = new Heard();
                WebSocket ws = HTTP.newWebSocketBuilder().buildAsync(URI.create(m.url().replace("http", "ws")
                        + "/v1/speak" + query), heard).join();
                assertEquals("Metadata", heard.next());
                ws.sendText("{\"type\":\"Speak\",\"text\":\"Hi.\"}", true).join();
                ws.sendText("{\"type\":\"Flush\"}", true).join();
                assertEquals("audio:4800", heard.next());
                ws.sendClose(1000, "").join();
            }
        }
        // kokoro, named by its id, is the model the voice is configured for: the first loaded.
        assertEquals(List.of("bf_emma", "bf_emma"), engines.voices());
    }

    @Test
    void aLocalVoiceAskedForByModelAndVoiceIsTheOneSpoken() throws Exception {
        FakeVoiceEngines voiced = new FakeVoiceEngines(List.of(
                new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true,
                        List.of(new Voice("af_heart", "en-US", "female"), new Voice("bm_george", "en-GB", "male"))),
                new VoiceModel("qwen3-tts", Set.of(VoiceModel.Kind.SPEECH), true, List.of(new Voice("ryan", null, null)))))
                .speaking(text -> new Audio(new float[2400], 24000));
        MaunaConfig config = new MaunaConfig("127.0.0.1", 0, null, null, Set.of(), "kokoro", "af_heart");
        try (Mauna m = Mauna.start(config, voiced)) {
            for (String model : List.of("kokoro-bm_george", "qwen3-tts-ryan")) {
                Heard heard = new Heard();
                WebSocket ws = HTTP.newWebSocketBuilder().buildAsync(URI.create(m.url().replace("http", "ws")
                        + "/v1/speak?model=" + model), heard).join();
                assertEquals("Metadata", heard.next());
                ws.sendText("{\"type\":\"Speak\",\"text\":\"Hi.\"}", true).join();
                ws.sendText("{\"type\":\"Flush\"}", true).join();
                assertEquals("audio:4800", heard.next());
                assertEquals("Flushed", heard.next());
                // The voice chosen at open holds after a Clear.
                ws.sendText("{\"type\":\"Clear\"}", true).join();
                assertEquals("Cleared", heard.next());
                ws.sendText("{\"type\":\"Speak\",\"text\":\"Again.\"}", true).join();
                ws.sendText("{\"type\":\"Flush\"}", true).join();
                assertEquals("audio:4800", heard.next());
                ws.sendClose(1000, "").join();
            }
            // A voice that isn't here is refused before the socket opens, not spoken in another; so is a Deepgram voice.
            for (String model : List.of("kokoro-nobody", "aura-2-thalia-en")) {
                var failed = HTTP.newWebSocketBuilder().buildAsync(URI.create(m.url().replace("http", "ws")
                        + "/v1/speak?model=" + model), new Heard());
                var e = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.CompletionException.class,
                        failed::join);
                assertEquals(400, ((java.net.http.WebSocketHandshakeException) e.getCause()).getResponse().statusCode(),
                        model);
            }
        }
        assertEquals(List.of("bm_george", "bm_george", "ryan", "ryan"), voiced.voices());
        assertEquals(List.of("kokoro", "kokoro", "qwen3-tts", "qwen3-tts"), voiced.calls().stream().map(FakeVoiceEngines.Call::model).toList());
    }

    @Test
    void aClientsOwnWorkingSoundPlaysPacedUntilTheReplyThenTheSocketCloses() throws Exception {
        // A 20 s WAV of noise at 16 kHz is 640 kB: in base64, over the server's 64 KiB text limit, which the speak
        // socket raises for this.
        float[] noise = new float[20 * 16000];
        java.util.SplittableRandom random = new java.util.SplittableRandom(3);
        for (int i = 0; i < noise.length; i++) noise[i] = (float) (random.nextDouble() * 0.4 - 0.2);
        String file = java.util.Base64.getEncoder().encodeToString(org.fornax4j.mauna.audio.Wavs.pcm16(16000, 1, noise));
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            Heard heard = new Heard();
            WebSocket ws = HTTP.newWebSocketBuilder()
                    .buildAsync(URI.create(m.url().replace("http", "ws") + QUERY), heard).join();
            assertEquals("Metadata", heard.next());
            ws.sendText("{\"type\":\"AddWorkingSound\",\"name\":\"rain\",\"audio\":\"" + file + "\"}", true).join();
            ws.sendText("{\"type\":\"StartWorking\",\"sound\":\"rain\"}", true).join();
            assertEquals("WorkingStarted", heard.next());   // just before the sound's first frame (mauna#82)
            assertEquals("audio:4800", heard.next());   // the lead: 100 ms at 24 kHz
            long frames = 0;
            for (int i = 0; i < 5; i++) if (heard.next().startsWith("audio:")) frames++;
            assertEquals(5, frames, "paced frames follow, and nothing else");
            ws.sendText("{\"type\":\"Speak\",\"text\":\"Found it.\"}", true).join();
            ws.sendText("{\"type\":\"Flush\"}", true).join();
            String next;
            do next = heard.next(); while (next.startsWith("audio:"));   // the sound's frames, until
            assertEquals("WorkingStopped", next);   // just before the reply's first frame, as it arrives on the socket
            assertEquals("audio:4800", heard.next());   // the reply, the sound fading under it
            // The reply, 100 ms, is shorter than the 120 ms fade: the fade's last 20 ms follow it.
            assertEquals("audio:960", heard.next());
            assertEquals("Flushed", heard.next());
            Thread.sleep(200);
            assertTrue(heard.heard.isEmpty(), "the sound ended with the reply: " + heard.heard);
            ws.sendText("{\"type\":\"Close\"}", true).join();
            assertEquals(1000, heard.closed.get(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void endAfterSpeechSpeaksTheGoodbyeThenEndsTheConversation() throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), engines)) {
            Heard heard = new Heard();
            WebSocket ws = HTTP.newWebSocketBuilder()
                    .buildAsync(URI.create(m.url().replace("http", "ws") + QUERY), heard).join();
            assertEquals("Metadata", heard.next());
            ws.sendText("{\"type\":\"Speak\",\"text\":\"Goodbye.\"}", true).join();
            long sent = System.nanoTime();
            ws.sendText("{\"type\":\"EndAfterSpeech\",\"reason\":\"caller_done\",\"grace_ms\":200}", true).join();
            assertEquals("audio:4800", heard.next());   // 0.1 s of speech
            assertEquals("Flushed", heard.next());
            assertEquals("ConversationEnded", heard.next());
            assertEquals(1000, heard.closed.get(10, TimeUnit.SECONDS));
            assertTrue(System.nanoTime() - sent >= 300_000_000L, "it waited for the speech to play and the grace");
        }
    }

    @Test
    void theConfiguredSpeedIsSpokenAtUnlessTheClientAsksForOne() throws Exception {
        MaunaConfig config = new MaunaConfig("127.0.0.1", 0, null, null, Set.of(), null, null, null, 8, 64, null, null,
                1.2f);
        try (Mauna m = Mauna.start(config, engines)) {
            for (String query : List.of(QUERY, QUERY + "&speed=", QUERY + "&speed=0.8")) {
                Heard heard = new Heard();
                WebSocket ws = HTTP.newWebSocketBuilder().buildAsync(URI.create(m.url().replace("http", "ws")
                        + query), heard).join();
                assertEquals("Metadata", heard.next());
                ws.sendText("{\"type\":\"Speak\",\"text\":\"Hi.\"}", true).join();
                ws.sendText("{\"type\":\"Flush\"}", true).join();
                assertEquals("audio:4800", heard.next());
                ws.sendClose(1000, "").join();
            }
        }
        assertEquals(List.of(1.2f, 1.2f, 0.8f), engines.speeds());
    }

    @Test
    void aConversationsListenAndSpeakSocketsAreJoined() throws Exception {
        FakeVoiceEngines both = new FakeVoiceEngines(List.of(
                new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true),
                new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
                .speaking(text -> new Audio(new float[2400], 24000));
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, null), both)) {
            String ws = m.url().replace("http", "ws");
            for (String path : List.of("/v1/speak?conversation=a%20b", "/v1/listen?encoding=linear16&sample_rate=16000"
                    + "&conversation=caf%C3%A9", "/v1/realtime?conversation=" + "x".repeat(129))) {
                var failed = HTTP.newWebSocketBuilder().buildAsync(URI.create(ws + path), new Heard());
                var e = org.junit.jupiter.api.Assertions.assertThrows(java.util.concurrent.CompletionException.class,
                        failed::join, path);
                assertEquals(400, ((java.net.http.WebSocketHandshakeException) e.getCause()).getResponse()
                        .statusCode(), path);
            }
            Heard listened = new Heard();
            WebSocket listen = HTTP.newWebSocketBuilder().buildAsync(URI.create(ws
                    + "/v1/listen?encoding=linear16&sample_rate=16000&vad_events=true&conversation=call-1"), listened)
                    .join();
            Heard spoken = new Heard();
            WebSocket speak = HTTP.newWebSocketBuilder().buildAsync(URI.create(ws + QUERY + "&conversation=call-1"),
                    spoken).join();
            assertEquals("Metadata", spoken.next());
            listen.sendBinary(ByteBuffer.wrap(new byte[3200]), true).join();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (both.streams().isEmpty() && System.nanoTime() < deadline) Thread.sleep(20);
            // the agent says goodbye with a long grace; the caller speaks in it
            speak.sendText("{\"type\":\"Speak\",\"text\":\"Goodbye.\"}", true).join();
            speak.sendText("{\"type\":\"EndAfterSpeech\",\"reason\":\"caller_done\",\"grace_ms\":10000}", true)
                    .join();
            assertEquals("audio:4800", spoken.next());
            assertEquals("Flushed", spoken.next());
            both.streams().get(0).emit(new org.fornax4j.mauna.engine.ListenEvent.SpeechStarted(0.05));
            assertEquals("SpeechStarted", listened.next());
            assertEquals("EndCancelled", spoken.next());
            // asked again, with no grace: the end comes, and closes the listen socket too
            speak.sendText("{\"type\":\"EndAfterSpeech\",\"reason\":\"caller_done\",\"grace_ms\":0}", true).join();
            assertEquals("ConversationEnded", spoken.next());
            assertEquals("ConversationEnded", listened.next());
            assertEquals(1000, spoken.closed.get(10, TimeUnit.SECONDS));
            assertEquals(1000, listened.closed.get(10, TimeUnit.SECONDS));
        }
    }

    @TempDir
    java.nio.file.Path dir;

    /** A per-user key's secret, made by the master key {@code sekrit}, that may listen and speak. */
    private static String memberKey(Mauna m) throws Exception {
        String p = Reply.JSON.readTree(HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/projects"))
                .header("Authorization", "Token sekrit").build(), HttpResponse.BodyHandlers.ofString()).body())
                .get("projects").get(0).get("project_id").asString();
        HttpResponse<String> made = HTTP.send(HttpRequest.newBuilder(URI.create(m.url() + "/v1/projects/" + p
                + "/keys")).header("Authorization", "Token sekrit").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"comment\":\"a caller\",\"scopes\":[\"member\"]}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, made.statusCode(), made.body());
        return Reply.JSON.readTree(made.body()).get("key").asString();
    }

    /** The same id under another key, end to end: one caller's speech cancels nothing of another's, nor its end. */
    @Test
    void anotherKeysSocketsOfTheSameConversationIdAreNotJoined() throws Exception {
        FakeVoiceEngines both = new FakeVoiceEngines(List.of(
                new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true),
                new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
                .speaking(text -> new Audio(new float[2400], 24000));
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, "sekrit", null, Set.of(), null, null, dir),
                both)) {
            String ws = m.url().replace("http", "ws");
            String alice = memberKey(m), mallory = memberKey(m);
            Heard listened = new Heard();
            WebSocket listen = HTTP.newWebSocketBuilder().header("Authorization", "Token " + alice).buildAsync(
                    URI.create(ws + "/v1/listen?encoding=linear16&sample_rate=16000&vad_events=true"
                            + "&conversation=call-1"), listened).join();
            Heard spoken = new Heard();
            WebSocket speak = HTTP.newWebSocketBuilder().header("Authorization", "Token " + mallory).buildAsync(
                    URI.create(ws + QUERY + "&conversation=call-1"), spoken).join();
            assertEquals("Metadata", spoken.next());
            listen.sendBinary(ByteBuffer.wrap(new byte[3200]), true).join();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (both.streams().isEmpty() && System.nanoTime() < deadline) Thread.sleep(20);
            speak.sendText("{\"type\":\"Speak\",\"text\":\"Goodbye.\"}", true).join();
            speak.sendText("{\"type\":\"EndAfterSpeech\",\"reason\":\"caller_done\",\"grace_ms\":1000}", true)
                    .join();
            assertEquals("audio:4800", spoken.next());
            assertEquals("Flushed", spoken.next());
            both.streams().get(0).emit(new org.fornax4j.mauna.engine.ListenEvent.SpeechStarted(0.05));
            assertEquals("SpeechStarted", listened.next());
            assertEquals("ConversationEnded", spoken.next(), "alice's caller cancels nothing of mallory's");
            assertEquals(1000, spoken.closed.get(10, TimeUnit.SECONDS));
            listen.sendText("{\"type\":\"CloseStream\"}", true).join();
            assertEquals(1000, listened.closed.get(10, TimeUnit.SECONDS));
            assertTrue(listened.heard.contains("Metadata") && !listened.heard.contains("ConversationEnded"),
                    "and mallory's end doesn't end alice's: " + listened.heard);
        }
    }
}
