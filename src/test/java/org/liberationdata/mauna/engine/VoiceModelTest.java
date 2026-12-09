package org.liberationdata.mauna.engine;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Set;
import org.junit.jupiter.api.Test;

class VoiceModelTest {

    @Test
    void refusesABlankIdOrNoKinds() {
        assertThrows(IllegalArgumentException.class, () -> new VoiceModel(" ", Set.of(VoiceModel.Kind.SPEECH), true));
        assertThrows(IllegalArgumentException.class, () -> new VoiceModel("kokoro", Set.of(), true));
    }

    @Test
    void refusesAudioWithNoRate() {
        assertThrows(IllegalArgumentException.class, () -> new Audio(new float[0], 0));
    }
}
