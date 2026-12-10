package org.liberationdata.mauna.speak;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.engine.Audio;
import org.liberationdata.mauna.engine.FakeVoiceEngines;
import org.liberationdata.mauna.engine.VoiceModel;
import org.liberationdata.mauna.golden.Golden;
import org.liberationdata.mauna.stats.Stats;

/**
 * Mauna's speak socket against Deepgram's own messages, recorded once by {@code scripts/record-golden-streams.py}:
 * the opening Metadata, Flushed and Cleared have Deepgram's fields. Audio and how the socket closed aren't messages,
 * and Deepgram's answer to a message it can't read (it closes the socket; Mauna warns) is a known difference,
 * written down in docs/compatibility.md.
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
}
