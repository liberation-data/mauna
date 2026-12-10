package org.liberationdata.mauna.speak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.engine.Audio;
import org.liberationdata.mauna.engine.FakeVoiceEngines;
import org.liberationdata.mauna.engine.VoiceModel;
import org.liberationdata.mauna.golden.Golden;
import org.liberationdata.mauna.http.Reply;
import org.liberationdata.mauna.socket.Sink;
import org.liberationdata.mauna.stats.Stats;
import tools.jackson.databind.JsonNode;

/**
 * Mauna's speak socket against Deepgram's own messages, recorded once by {@code scripts/record-golden-streams.py}:
 * the opening Metadata, Flushed and Cleared have Deepgram's fields. Audio and how the socket closed aren't messages,
 * and Deepgram's answer to a message it can't read (it closes the socket; Mauna warns) is a known difference,
 * written down in docs/compatibility.md. And against Deepgram's handling of a {@code speed} and of {@code Close},
 * recorded by {@code scripts/record-speak-checks.py}.
 */
class SpeakGoldenTest {

    private final Golden.Recorder sink = new Golden.Recorder();

    @Test
    void eachMessageHasDeepgramsFields() {
        FakeVoiceEngines engines = new FakeVoiceEngines(
                List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true))).scriptingSpeech();
        SpeakSession s = new SpeakSession(engines, "kokoro", null,
                SpeakParams.of(Map.of("encoding", List.of("linear16"), "sample_rate", List.of("24000"))), sink,
                new Stats(), new AtomicLong()::get, Runnable::run);
        s.open();
        s.text("{\"type\":\"Speak\",\"text\":\"Hello there.\"}");
        s.text("{\"type\":\"Flush\"}");
        engines.speeches().get(0).chunk(new Audio(new float[2400], 24000));
        engines.speeches().get(0).done();
        s.text("{\"type\":\"Speak\",\"text\":\"The weather today is cool and clear.\"}");
        s.text("{\"type\":\"Clear\"}");

        Map<String, Set<String>> deepgram = Golden.shapes(Golden.messages("speak"));
        deepgram.remove("(audio)");    // audio, not a message
        deepgram.remove("(closed)");   // how the socket ended
        Golden.assertSameFields(deepgram, sink.sent);
    }

    /**
     * Each speed Deepgram was asked for, on its socket and over REST: one it took Mauna takes, and one it refused Mauna
     * refuses with its status, code and message. The audio's length shows Deepgram spoke the ones it took at their
     * speed rather than clamped or ignored them.
     */
    @Test
    void eachSpeedIsTakenOrRefusedAsDeepgramDid() {
        List<JsonNode> asked = Golden.messages("speak-speed");
        assertEquals(16, asked.size());
        for (JsonNode a : asked) {
            Map<String, List<String>> query = a.get("speed").isNull() ? Map.of()
                    : Map.of("speed", List.of(a.get("speed").asString()));
            boolean socket = a.get("type").asString().equals("(socket)");
            String which = a.get("type").asString() + " speed=" + a.get("speed");
            if (!a.has("status") || a.get("status").asInt() == 200) {
                SpeakParams p = socket ? SpeakParams.of(query) : SpeakParams.rest(query);
                if (query.isEmpty()) assertEquals(0f, p.speed(), which);
                else assertEquals(Float.parseFloat(a.get("speed").asString()), p.speed(), which);
                continue;
            }
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> { if (socket) SpeakParams.of(query); else SpeakParams.rest(query); }, which);
            Reply r = Reply.badRequest(e);
            JsonNode theirs = Reply.JSON.readTree(a.get("body").asString()), ours = Reply.JSON.readTree(r.json());
            assertEquals(a.get("status").asInt(), r.status(), which);
            assertEquals(theirs.get("err_code"), ours.get("err_code"), which);
            assertEquals(theirs.get("err_msg"), ours.get("err_msg"), which);
            assertEquals(Golden.paths(theirs), Golden.paths(ours), which);
        }
    }

    /** What a session sent, as the recorder writes it: messages' types, consecutive audio as one, and the close. */
    private static final class Kinds implements Sink {
        final List<String> sent = new ArrayList<>();

        @Override public synchronized void text(String json) { sent.add(Reply.JSON.readTree(json).get("type").asString()); }
        @Override public synchronized CompletableFuture<Void> binary(ByteBuffer data) {
            if (sent.isEmpty() || !sent.getLast().equals("(audio)")) sent.add("(audio)");
            return CompletableFuture.completedFuture(null);
        }
        @Override public synchronized void close(int code, String reason) { sent.add("(closed " + code + ")"); }
    }

    /** {@code Speak} then {@code Close} at once, with a {@code Flush} between or not: Deepgram speaks it all first. */
    @Test
    void closeSpeaksWhatIsLeftAsDeepgramDid() {
        for (String name : List.of("speak-close-flush", "speak-close")) {
            FakeVoiceEngines engines = new FakeVoiceEngines(
                    List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true))).scriptingSpeech();
            Kinds kinds = new Kinds();
            SpeakSession s = new SpeakSession(engines, "kokoro", null, SpeakParams.of(Map.of()), kinds, new Stats(),
                    new AtomicLong()::get, Runnable::run);
            s.open();
            s.text("{\"type\":\"Speak\",\"text\":\"The weather today is cool and clear.\"}");
            if (name.equals("speak-close-flush")) s.text("{\"type\":\"Flush\"}");
            s.text("{\"type\":\"Close\"}");
            engines.speeches().get(0).chunk(new Audio(new float[2400], 24000));
            engines.speeches().get(0).chunk(new Audio(new float[2400], 24000));
            engines.speeches().get(0).done();

            List<String> deepgram = Golden.messages(name).stream().map(m -> m.get("type").asString().equals("(closed)")
                    ? "(closed " + m.get("code").asInt() + ")" : m.get("type").asString()).toList();
            assertEquals(deepgram, kinds.sent, name);
        }
    }
}
