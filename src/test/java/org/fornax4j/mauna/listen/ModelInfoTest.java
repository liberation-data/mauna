package org.fornax4j.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.fornax4j.mauna.engine.Voice;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.engine.VoiceModel.Kind;
import org.fornax4j.mauna.http.Reply;
import tools.jackson.databind.node.ObjectNode;

/** A voice's readable name and accent in {@code GET /v1/models}, so a voice picker can tell voices apart. */
class ModelInfoTest {

    @Test
    void aKokoroStyleIdIsNamedByItsOwnNameCapitalised() {
        assertEquals("Heart", ModelInfo.readableName("af_heart"));
        assertEquals("George", ModelInfo.readableName("bm_george"));
        // Kokoro's own ids, across its languages.
        assertEquals("Xiaobei", ModelInfo.readableName("zf_xiaobei"));
        assertEquals("Alpha", ModelInfo.readableName("jf_alpha"));
        assertEquals("Alpha", ModelInfo.readableName("hf_alpha"));
        assertEquals("Alex", ModelInfo.readableName("pm_alex"));
        assertEquals("Sara", ModelInfo.readableName("if_sara"));
        assertEquals("Dora", ModelInfo.readableName("ef_dora"));
        assertEquals("Santa", ModelInfo.readableName("em_santa"));
        // Only the first underscore ends the prefix; later ones part words.
        assertEquals("Santa Claus", ModelInfo.readableName("em_santa_claus"));
    }

    @Test
    void anyOtherIdHasNoReadableName() {
        // Piper-style, a prefix that isn't a language and gender, a capitalised name, ids too short to split, a
        // number for a name, and underscores that part no words.
        for (String id : List.of("amy", "Amy", "en_US-lessac-medium", "ab_heart", "af_Heart", "a_b", "af_", "_heart",
                "voice-1", "zf_001", "em_santa_", "em_santa__claus")) {
            assertNull(ModelInfo.readableName(id), id);
        }
    }

    @Test
    void englishRegionsNameTheirAccentAndOtherLanguagesNone() {
        assertEquals("American", ModelInfo.accent("en-US"));
        assertEquals("British", ModelInfo.accent("en-GB"));
        assertEquals("Australian", ModelInfo.accent("en-AU"));
        assertEquals("Indian", ModelInfo.accent("en-IN"));
        // Language tags are case-insensitive.
        assertEquals("British", ModelInfo.accent("en-gb"));
        for (String language : List.of("en", "ja-JP", "pt-BR", "fr-FR", "es")) {
            assertNull(ModelInfo.accent(language), language);
        }
        assertNull(ModelInfo.accent(null));
    }

    @Test
    void theListingNamesEachVoiceReadablyAndKeepsTheIdClientsSendBack() {
        List<VoiceModel> models = List.of(new VoiceModel("kokoro", Set.of(Kind.SPEECH), true, List.of(
                new Voice("af_heart", "en-US", "female"), new Voice("jf_alpha", "ja-JP", "female"),
                new Voice("im_nicola", "it-IT", null), new Voice("amy", "en-GB", null),
                new Voice("voice-1", null, null))));
        ObjectNode listing = ModelInfo.listing(models);
        assertEquals(Reply.JSON.readTree("""
                {"stt": [],
                 "tts": [
                  {"name": "af_heart", "canonical_name": "kokoro-af_heart", "architecture": "kokoro",
                   "languages": ["en-US"],
                   "metadata": {"accent": "American", "display_name": "Heart", "tags": ["feminine"], "loaded": true}},
                  {"name": "jf_alpha", "canonical_name": "kokoro-jf_alpha", "architecture": "kokoro",
                   "languages": ["ja-JP"], "metadata": {"display_name": "Alpha", "tags": ["feminine"], "loaded": true}},
                  {"name": "im_nicola", "canonical_name": "kokoro-im_nicola", "architecture": "kokoro",
                   "languages": ["it-IT"], "metadata": {"display_name": "Nicola", "loaded": true}},
                  {"name": "amy", "canonical_name": "kokoro-amy", "architecture": "kokoro",
                   "languages": ["en-GB"], "metadata": {"accent": "British", "loaded": true}},
                  {"name": "voice-1", "canonical_name": "kokoro-voice-1", "architecture": "kokoro",
                   "metadata": {"loaded": true}}]}
                """), listing);
        // In Deepgram's order, then Mauna's own, which JSON equality doesn't see.
        assertEquals("{\"accent\":\"American\",\"display_name\":\"Heart\",\"tags\":[\"feminine\"],\"loaded\":true}",
                listing.get("tts").get(0).get("metadata").toString());
    }

    /** Every entry says whether its model is loaded now, so a client can leave out what would be refused (mauna#29). */
    @Test
    void eachEntrySaysWhetherItsModelIsLoaded() {
        ObjectNode listing = ModelInfo.listing(List.of(
                new VoiceModel("whisper", Set.of(Kind.TRANSCRIPTION), true),
                new VoiceModel("kokoro", Set.of(Kind.SPEECH), true, List.of(new Voice("af_heart", "en-US", "female"))),
                new VoiceModel("voxcpm2", Set.of(Kind.SPEECH), false)));
        assertEquals(true, listing.get("stt").get(0).get("metadata").get("loaded").asBoolean());
        assertEquals(true, listing.get("tts").get(0).get("metadata").get("loaded").asBoolean());
        assertEquals("voxcpm2", listing.get("tts").get(1).get("name").asString());
        assertEquals(false, listing.get("tts").get(1).get("metadata").get("loaded").asBoolean());
    }
}
