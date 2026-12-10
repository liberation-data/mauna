package org.liberationdata.mauna.listen;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.engine.FakeVoiceEngines;
import org.liberationdata.mauna.engine.ListenEvent;
import org.liberationdata.mauna.engine.Transcript;
import org.liberationdata.mauna.engine.VoiceModel;
import org.liberationdata.mauna.golden.Golden;
import org.liberationdata.mauna.stats.Stats;

/**
 * Mauna's listen socket against Deepgram's own messages, recorded once by {@code scripts/record-golden-streams.py}:
 * each kind of message Deepgram sent, Mauna sends with the same fields. Values aren't compared: the words come from
 * Mauna's model, and the timings from how the audio was sent.
 */
class ListenGoldenTest {

    private final Golden.Recorder sink = new Golden.Recorder();

    private static ByteBuffer seconds(double s) { return ByteBuffer.wrap(new byte[(int) Math.round(s * 16000) * 2]); }

    private static Transcript words(String text, double start, double end) {
        String[] ws = text.split(" ");
        List<Transcript.Word> words = new ArrayList<>();
        double step = (end - start) / ws.length;
        for (int i = 0; i < ws.length; i++)
            words.add(new Transcript.Word(ws[i].toLowerCase().replaceAll("[^a-z]", ""), start + i * step,
                    start + (i + 1) * step, 0.9));
        return new Transcript(text, "en", words);
    }

    /** A session through each message Deepgram sent: speech, results, an utterance's end, a finalize, the close. */
    private void mauna(Map<String, List<String>> query, boolean bad) {
        FakeVoiceEngines engines = new FakeVoiceEngines(List.of(
                new VoiceModel("nova-3", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)));
        ListenSession s = new ListenSession(engines, "nova-3", StreamParams.of(query), sink,
                InstantSource.fixed(Instant.parse("2026-12-10T00:00:00Z")), new Stats(), new AtomicLong()::get,
                Runnable::run);
        s.open();
        if (bad) {
            s.text("not json");
            s.text("{\"type\":\"Shout\"}");
        } else {
            FakeVoiceEngines.FakeStream stream = engines.streams().get(0);
            s.binary(seconds(1));
            stream.emit(new ListenEvent.SpeechStarted(0.1));
            stream.emit(new ListenEvent.Partial("The weather", 0.1, 0.6));
            stream.emit(new ListenEvent.Final(words("The weather today.", 0.1, 0.9), 0.1, 0.9, true));
            s.binary(seconds(2));   // past utterance_end_ms: UtteranceEnd
            CompletableFuture<Void> finished = new CompletableFuture<>();
            stream.finishing(() -> finished);
            s.text("{\"type\":\"Finalize\"}");
            stream.emit(new ListenEvent.Final(words("Tomorrow it should", 3.0, 3.6), 3.0, 3.6, true));
            finished.complete(null);
            stream.finishing(() -> CompletableFuture.completedFuture(null));
        }
        s.text("{\"type\":\"CloseStream\"}");
    }

    @Test
    void eachMessageHasDeepgramsFields() {
        Map<String, List<String>> query = Map.of("model", List.of("nova-3"), "encoding", List.of("linear16"),
                "sample_rate", List.of("16000"), "interim_results", List.of("true"), "vad_events", List.of("true"),
                "utterance_end_ms", List.of("1000"), "endpointing", List.of("300"), "punctuate", List.of("true"));
        mauna(query, false);
        Golden.assertSameFields(Golden.shapes(Golden.messages("listen")), sink.sent);
    }

    @Test
    void errorsHaveDeepgramsFields() {
        Map<String, List<String>> query = Map.of("model", List.of("nova-3"), "encoding", List.of("linear16"),
                "sample_rate", List.of("16000"));
        Map<String, Set<String>> deepgram = Golden.shapes(Golden.messages("listen-errors"));
        deepgram.remove("(closed)");   // how the socket ended, not a message
        mauna(query, true);
        Golden.assertSameFields(deepgram, sink.sent);
    }
}
