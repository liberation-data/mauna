package org.liberationdata.mauna.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class VoiceModelTest {

    @Test
    void refusesABlankIdOrNoKinds() {
        assertThrows(IllegalArgumentException.class, () -> new VoiceModel(" ", Set.of(VoiceModel.Kind.SPEECH), true));
        assertThrows(IllegalArgumentException.class, () -> new VoiceModel("kokoro", Set.of(), true));
    }

    @Test
    void aVoiceNeedsAnIdButNotALanguageOrGender() {
        assertThrows(NullPointerException.class, () -> new Voice(null, "en-US", "female"));
        assertThrows(IllegalArgumentException.class, () -> new Voice(" ", "en-US", "female"));
        Voice plain = new Voice("amy", null, null);
        assertNull(plain.language());
        assertNull(plain.gender());
    }

    @Test
    void itsVoicesAreItsOwnCopyAndNoneUnlessGiven() {
        List<Voice> given = new ArrayList<>(List.of(new Voice("af_heart", "en-US", "female")));
        VoiceModel kokoro = new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true, given);
        given.add(new Voice("bm_george", "en-GB", "male"));
        assertEquals(List.of(new Voice("af_heart", "en-US", "female")), kokoro.voices());
        assertThrows(UnsupportedOperationException.class, () -> kokoro.voices().add(new Voice("x", null, null)));
        assertTrue(kokoro.hasVoice("af_heart"));
        assertFalse(kokoro.hasVoice("bm_george"));
        assertEquals(List.of(), new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true).voices());
        assertThrows(NullPointerException.class,
                () -> new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true, null));
    }

    @Test
    void refusesAudioWithNoRate() {
        assertThrows(IllegalArgumentException.class, () -> new Audio(new float[0], 0));
    }
}
