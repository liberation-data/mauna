package org.fornax4j.mauna.audio;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ResamplerTest {

    private static float[] tone(double hertz, int rate, double seconds) {
        float[] s = new float[(int) (rate * seconds)];
        for (int i = 0; i < s.length; i++) s[i] = (float) (0.5 * Math.sin(2 * Math.PI * hertz * i / rate));
        return s;
    }

    /** RMS of the middle half, away from the ends' edge effects. */
    private static double rms(float[] s) {
        double sum = 0;
        int from = s.length / 4, to = 3 * s.length / 4;
        for (int i = from; i < to; i++) sum += s[i] * s[i];
        return Math.sqrt(sum / (to - from));
    }

    @Test
    void aToneKeepsItsLevelAndLengthUpOrDown() {
        float[] up = Resampler.resample(tone(440, 16000, 1), 16000, 24000);
        assertEquals(24000, up.length);
        assertEquals(0.5 / Math.sqrt(2), rms(up), 0.01);
        float[] down = Resampler.resample(tone(440, 48000, 1), 48000, 8000);
        assertEquals(8000, down.length);
        assertEquals(0.5 / Math.sqrt(2), rms(down), 0.01);
        // And still the tone: each sample where the tone would put it.
        for (int i = 2000; i < 6000; i += 97)
            assertEquals(0.5 * Math.sin(2 * Math.PI * 440 * i / 8000), down[i], 0.02, "sample " + i);
    }

    @Test
    void aToneAboveTheNewRatesNyquistIsFilteredOutNotFoldedDown() {
        float[] down = Resampler.resample(tone(6000, 48000, 1), 48000, 8000);
        assertTrue(rms(down) < 0.02, "rms " + rms(down));
    }

    @Test
    void theSameRateIsACopyAndANonsenseRateIsRefused() {
        float[] s = {0.1f, 0.2f};
        assertArrayEquals(s, Resampler.resample(s, 8000, 8000));
        assertThrows(IllegalArgumentException.class, () -> Resampler.resample(s, 0, 8000));
    }
}
