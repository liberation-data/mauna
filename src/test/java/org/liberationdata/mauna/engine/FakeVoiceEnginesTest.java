package org.liberationdata.mauna.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class FakeVoiceEnginesTest {

    private final FakeVoiceEngines engines = new FakeVoiceEngines(List.of(
            new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true),
            new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), false)));

    @Test
    void answersAndRecordsEachCall() {
        engines.transcribing(samples -> new Transcript("heard " + samples.length, null, List.of()));
        float[] audio = {0f, 0f};
        assertEquals("heard 2", engines.transcribe("whisper", audio, 16000, null).text());
        assertEquals(24000, engines.speak("kokoro", "hi", null, 0, 0).sampleRate());
        assertEquals(List.of(new FakeVoiceEngines.Call("transcribe", "whisper", audio),
                new FakeVoiceEngines.Call("speak", "kokoro", "hi")), engines.calls());
    }

    @Test
    void refusesAModelItHasNotOrOfAnotherKind() {
        for (Runnable call : List.<Runnable>of(
                () -> engines.transcribe("nova-3", new float[] {0f}, 16000, null),
                () -> engines.transcribe("kokoro", new float[] {0f}, 16000, null),
                () -> engines.speak("whisper", "hi", null, 0, 0))) {
            assertEquals(EngineException.Reason.UNKNOWN_MODEL,
                    assertThrows(EngineException.class, call::run).reason());
        }
    }
}
