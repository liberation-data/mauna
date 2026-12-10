package org.liberationdata.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.engine.EngineException;
import org.liberationdata.mauna.engine.Voice;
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

    private static final Set<Kind> SPEECH = Set.of(Kind.SPEECH);

    private static final List<VoiceModel> VOICES = List.of(
            new VoiceModel("whisper", Set.of(Kind.TRANSCRIPTION), true),
            new VoiceModel("kokoro", SPEECH, true, List.of(new Voice("af_heart", "en-US", "female"),
                    new Voice("bm_george", "en-GB", "male"))),
            new VoiceModel("piper", SPEECH, true));

    @Test
    void aLocalVoiceIsThatModelAndVoiceWhateverIsConfigured() {
        assertEquals(new ModelChoice.Speaker("kokoro", "bm_george"),
                ModelChoice.speaker("kokoro-bm_george", null, null, VOICES));
        assertEquals(new ModelChoice.Speaker("kokoro", "bm_george"),
                ModelChoice.speaker("kokoro-bm_george", "piper", "amy", VOICES));
        // Not failed by a configured model that isn't there, as a named model isn't.
        assertEquals(new ModelChoice.Speaker("kokoro", "af_heart"),
                ModelChoice.speaker("kokoro-af_heart", "gone", "amy", VOICES));
    }

    @Test
    void aHyphenatedModelsVoiceGoesToTheLongestModelWhoseVoiceItIs() {
        List<VoiceModel> models = List.of(
                new VoiceModel("qwen3", SPEECH, true, List.of(new Voice("tts-ryan", null, null))),
                new VoiceModel("qwen3-tts", SPEECH, true, List.of(new Voice("ryan", null, null),
                        new Voice("vivian", null, null))));
        // Both read qwen3-tts-ryan as one of theirs: the longer model id wins.
        assertEquals(new ModelChoice.Speaker("qwen3-tts", "ryan"), ModelChoice.speaker("qwen3-tts-ryan", null, null,
                models));
        assertEquals(new ModelChoice.Speaker("qwen3-tts", "vivian"), ModelChoice.speaker("qwen3-tts-vivian", null, null,
                models));
        // A longer id that prefixes the ask but hasn't the voice doesn't take it from a shorter one that has.
        List<VoiceModel> shorterHasIt = List.of(
                new VoiceModel("qwen3", SPEECH, true, List.of(new Voice("tts-dylan", null, null))),
                new VoiceModel("qwen3-tts", SPEECH, true, List.of(new Voice("ryan", null, null))));
        assertEquals(new ModelChoice.Speaker("qwen3", "tts-dylan"), ModelChoice.speaker("qwen3-tts-dylan", null, null,
                shorterHasIt));
        // A hyphenated model's own id is still that model.
        assertEquals("qwen3-tts", ModelChoice.speaker("qwen3-tts", null, null, models).model());
    }

    @Test
    void aVoiceOfAModelThatTranscribesOnlyIsntOne() {
        List<VoiceModel> models = List.of(
                new VoiceModel("lfm", Set.of(Kind.TRANSCRIPTION), true, List.of(new Voice("anna", null, null))),
                new VoiceModel("kokoro", SPEECH, true));
        EngineException e = assertThrows(EngineException.class,
                () -> ModelChoice.speaker("lfm-anna", null, null, models));
        assertEquals(EngineException.Reason.UNKNOWN_MODEL, e.reason());
    }

    @Test
    void deepgramsVoicesStillGetTheDefault() {
        for (String aura : List.of("aura-2-thalia-en", "aura-asteria-en", "aura-2-anything-new")) {
            assertEquals(new ModelChoice.Speaker("kokoro", "af_heart"), ModelChoice.speaker(aura, null, "af_heart",
                    VOICES), aura);
            assertEquals(new ModelChoice.Speaker("piper", "amy"), ModelChoice.speaker(aura, "piper", "amy", VOICES),
                    aura);
        }
    }

    @Test
    void anythingElseIsRefusedNamingTheVoicesOnOffer() {
        for (String asked : List.of("kokoro-nobody", "nova-3", "whisper", "kokoro-", "piper-amy")) {
            EngineException e = assertThrows(EngineException.class,
                    () -> ModelChoice.speaker(asked, null, "af_heart", VOICES), asked);
            assertEquals(EngineException.Reason.UNKNOWN_MODEL, e.reason(), asked);
            assertEquals("model " + asked + " is neither a Deepgram voice (aura-...) nor a voice here; ask for one of "
                    + "kokoro-af_heart, kokoro-bm_george, piper (GET /v1/models lists them)", e.getMessage());
        }
    }

    @Test
    void aRefusalNamesTwentyVoicesAtMost() {
        List<Voice> many = java.util.stream.IntStream.range(0, 25).mapToObj(i -> new Voice("v" + i, null, null))
                .toList();
        List<VoiceModel> models = List.of(new VoiceModel("big", SPEECH, true, many), new VoiceModel("piper", SPEECH,
                true));
        String message = assertThrows(EngineException.class, () -> ModelChoice.speaker("nope", null, null, models))
                .getMessage();
        assertTrue(message.contains("big-v0, big-v1, "), message);
        assertTrue(message.contains("big-v19 and 6 more (GET /v1/models lists them)"), message);
        assertTrue(!message.contains("big-v20"), message);
    }

    @Test
    void withNoModelThatSpeaksAnUnknownIdIsToldSo() {
        EngineException e = assertThrows(EngineException.class,
                () -> ModelChoice.speaker("kokoro-af_heart", null, null, List.of(MODELS.get(0))));
        assertEquals(EngineException.Reason.UNKNOWN_MODEL, e.reason());
        assertTrue(e.getMessage().startsWith("there is no model that speaks"), e.getMessage());
    }

    @Test
    void choosingAModelToTranscribeIsUnchangedByVoices() {
        assertEquals("whisper", ModelChoice.choose("kokoro-af_heart", null, VOICES, Kind.TRANSCRIPTION));
        assertEquals("whisper", ModelChoice.choose("anything", null, VOICES, Kind.TRANSCRIPTION));
    }
}
