package org.liberationdata.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.engine.EngineException;
import org.liberationdata.mauna.engine.VoiceModel;
import org.liberationdata.mauna.engine.VoiceModel.Kind;

class ModelChoiceTest {

    private static final List<VoiceModel> MODELS = List.of(
            new VoiceModel("whisper", Set.of(Kind.TRANSCRIPTION), false),
            new VoiceModel("qwen3-asr", Set.of(Kind.TRANSCRIPTION), true),
            new VoiceModel("kokoro", Set.of(Kind.SPEECH), true));

    @Test
    void aLocalIdIsUsedAsAsked() {
        assertEquals("whisper", ModelChoice.choose("whisper", "qwen3-asr", MODELS, Kind.TRANSCRIPTION));
    }

    @Test
    void aDeepgramNameGetsTheConfiguredModel() {
        assertEquals("whisper", ModelChoice.choose("nova-3", "whisper", MODELS, Kind.TRANSCRIPTION));
    }

    @Test
    void otherwiseALoadedModelBeforeOneThatWouldLoad() {
        assertEquals("qwen3-asr", ModelChoice.choose("nova-3", null, MODELS, Kind.TRANSCRIPTION));
        assertEquals("qwen3-asr", ModelChoice.choose(null, null, MODELS, Kind.TRANSCRIPTION));
    }

    @Test
    void aModelOfTheOtherKindIsntUsedAsAsked() {
        assertEquals("qwen3-asr", ModelChoice.choose("kokoro", null, MODELS, Kind.TRANSCRIPTION));
    }

    @Test
    void aConfiguredModelThatIsntThereFails() {
        EngineException e = assertThrows(EngineException.class,
                () -> ModelChoice.choose("nova-3", "kokoro", MODELS, Kind.TRANSCRIPTION));
        assertEquals(EngineException.Reason.FAILED, e.reason());
    }

    @Test
    void noModelOfTheKindIsUnknown() {
        EngineException e = assertThrows(EngineException.class,
                () -> ModelChoice.choose("nova-3", null, List.of(MODELS.get(2)), Kind.TRANSCRIPTION));
        assertEquals(EngineException.Reason.UNKNOWN_MODEL, e.reason());
    }

    @Test
    void theConfiguredVoiceGoesWithTheDefaultModelOnly() {
        var speech = java.util.Set.of(VoiceModel.Kind.SPEECH);
        List<VoiceModel> models = List.of(new VoiceModel("kokoro", speech, true), new VoiceModel("piper", speech, true));
        // No model configured: the first loaded is the default, by any name.
        assertEquals(new ModelChoice.Speaker("kokoro", "af_heart"),
                ModelChoice.speaker("aura-2-thalia-en", null, "af_heart", models));
        assertEquals(new ModelChoice.Speaker("kokoro", "af_heart"), ModelChoice.speaker("kokoro", null, "af_heart", models));
        assertEquals(new ModelChoice.Speaker("piper", null), ModelChoice.speaker("piper", null, "af_heart", models));
        // Configured: its voice goes with it, not with another the client names.
        assertEquals(new ModelChoice.Speaker("piper", "amy"), ModelChoice.speaker("aura-2-thalia-en", "piper", "amy",
                models));
        assertEquals(new ModelChoice.Speaker("kokoro", null), ModelChoice.speaker("kokoro", "piper", "amy", models));
        assertEquals(new ModelChoice.Speaker("kokoro", null), ModelChoice.speaker(null, null, null, models));
    }

    @Test
    void aLocalModelTheClientNamesIsServedEvenWhenTheConfiguredOneIsntThere() {
        var speech = java.util.Set.of(VoiceModel.Kind.SPEECH);
        List<VoiceModel> models = List.of(new VoiceModel("kokoro", speech, true));
        // As choose does: the operator's mistake fails only the clients that fall back to the configured model.
        assertEquals(new ModelChoice.Speaker("kokoro", null), ModelChoice.speaker("kokoro", "gone", "amy", models));
        EngineException e = assertThrows(EngineException.class,
                () -> ModelChoice.speaker("aura-2-thalia-en", "gone", "amy", models));
        assertEquals(EngineException.Reason.FAILED, e.reason());
    }
}
