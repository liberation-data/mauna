package org.liberationdata.mauna.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ResamplerTest {

    private static float[] tone(double hz, int rate, double seconds) {
        float[] x = new float[(int) (rate * seconds)];
        for (int i = 0; i < x.length; i++) x[i] = (float) (0.5 * Math.sin(2 * Math.PI * hz * i / rate));
        return x;
    }

    /** The tone's level at {@code hz}, by correlation, away from the ends where the filter sees silence. */
    private static double level(float[] x, double hz, int rate) {
        double s = 0, c = 0;
        int from = x.length / 4, to = 3 * x.length / 4;
        for (int i = from; i < to; i++) {
            s += x[i] * Math.sin(2 * Math.PI * hz * i / rate);
            c += x[i] * Math.cos(2 * Math.PI * hz * i / rate);
        }
        return 2 * Math.hypot(s, c) / (to - from);
    }

    @Test
    void theSameRateIsTheSameAudio() {
        float[] x = tone(440, 24_000, 0.1);
        assertSame(x, Resampler.resample(x, 24_000, 24_000));
    }

    @ParameterizedTest
    @CsvSource({"24000, 16000", "24000, 48000", "24000, 8000", "22050, 44100", "24000, 44100"})
    void aToneKeepsItsPitchItsLoudnessAndItsLength(int from, int to) {
        float[] y = Resampler.resample(tone(440, from, 0.5), from, to);
        assertEquals(to / 2, y.length, 1);
        assertEquals(0.5, level(y, 440, to), 0.01);   // at 440 Hz still, and as loud
        assertEquals(0, level(y, 440 * (double) from / to, to), 0.02);   // not at the pitch of a rate mistaken
    }

    @ParameterizedTest
    @CsvSource({"24000, 16000", "24000, 48000", "44100, 8000", "22050, 47999"})
    void eachSampleOutLandsWhereItShouldInTime(int from, int to) {
        // Against the tone itself, sample by sample: a filter that delayed the audio would keep its level, not this.
        float[] y = Resampler.resample(tone(440, from, 0.5), from, to);
        for (int i = y.length / 4; i < 3 * y.length / 4; i++)
            assertEquals(0.5 * Math.sin(2 * Math.PI * 440 * i / to), y[i], 0.01, "sample " + i);
    }

    @ParameterizedTest
    @CsvSource({"3001, 24000, 16000, 2001", "1, 24000, 16000, 1", "1, 48000, 8000, 1", "0, 24000, 16000, 0",
                "2400, 24000, 16000, 1600", "7, 8000, 48000, 42"})
    void everySampleOutThatFallsWithinTheAudioIsKept(int length, int from, int to, int expected) {
        // Output sample i sits at input position i * from / to; every one before the input's end is made.
        assertEquals(expected, Resampler.resample(new float[length], from, to).length);
    }

    @Test
    void aToneAboveTheNewNyquistIsFilteredRatherThanFoldedDown() {
        // 6 kHz at 24 kHz, taken to 8 kHz: unfiltered it would fold to 2 kHz.
        float[] y = Resampler.resample(tone(6000, 24_000, 0.5), 24_000, 8_000);
        assertTrue(level(y, 2000, 8_000) < 0.005, "aliased at " + level(y, 2000, 8_000));
    }

    @Test
    void ratesThatArentPositiveAndTooMuchOutAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> Resampler.resample(new float[4], 0, 16_000));
        assertThrows(IllegalArgumentException.class, () -> Resampler.resample(new float[4], 24_000, -1));
        assertThrows(IllegalArgumentException.class,
                () -> Resampler.resample(new float[Resampler.MAX_LENGTH / 2 + 1], 8_000, 16_000));
    }
}
