package org.fornax4j.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Random;
import org.junit.jupiter.api.Test;

class SoundChangeTest {

    private static final int RATE = 16000;
    /** The rule's line between a steady sound and a changing one. */
    private static final double STEADY = StrayWords.MAX_STEADY_DB;

    /** A steady hum: the first seven harmonics of {@code f0}, for {@code seconds}. */
    private static float[] hum(double f0, double seconds, int rate) {
        float[] x = new float[(int) (seconds * rate)];
        for (int i = 0; i < x.length; i++)
            for (int k = 1; k <= 7; k++) x[i] += (float) (0.03 * Math.sin(2 * Math.PI * f0 * k * i / rate) / k);
        return x;
    }

    /** A voice-like sound: a pulse train whose pitch glides, through a formant that moves, as a vowel changes. */
    private static float[] glide(double seconds) {
        float[] x = new float[(int) (seconds * RATE)];
        double phase = 0, y1 = 0, y2 = 0;
        for (int i = 0; i < x.length; i++) {
            double t = (double) i / RATE;
            phase += (120 + 80 * Math.sin(2 * Math.PI * 3 * t)) / RATE;
            double pulse = phase >= 1 ? 1 : 0;
            if (phase >= 1) phase -= 1;
            double formant = 500 + 1500 * (0.5 + 0.5 * Math.sin(2 * Math.PI * 4 * t));
            double r = 0.97, c = 2 * r * Math.cos(2 * Math.PI * formant / RATE);
            double y = pulse + c * y1 - r * r * y2;
            y2 = y1;
            y1 = y;
            x[i] = (float) (0.01 * y);
        }
        return x;
    }

    private static float[] noise(double seconds, long seed) {
        Random random = new Random(seed);
        float[] x = new float[(int) (seconds * RATE)];
        for (int i = 0; i < x.length; i++) x[i] = (float) (0.05 * random.nextGaussian());
        return x;
    }

    private static SoundChange fed(float[]... parts) {
        SoundChange s = new SoundChange(RATE);
        for (float[] p : parts) s.feed(p);
        return s;
    }

    @Test
    void aSteadyHumHardlyChanges() {
        assertTrue(fed(hum(160, 1.2, RATE)).change(0, 1.2) < STEADY, "hum");
        assertTrue(fed(hum(110, 1.2, RATE)).change(0, 1.2) < STEADY, "low hum");
    }

    @Test
    void aVoiceAndNoiseChangeAllTheTime() {
        assertTrue(fed(glide(1.0)).change(0, 1.0) > STEADY, "voice-like");
        assertTrue(fed(noise(1.0, 1)).change(0, 1.0) > STEADY, "noise");
    }

    @Test
    void onlyTheStretchAskedAboutCounts() {
        SoundChange s = fed(glide(1.0), hum(160, 1.0, RATE));
        assertTrue(s.change(0, 1.0) > STEADY);
        assertTrue(s.change(1.0, 2.0) < STEADY);
    }

    @Test
    void framesWellBelowTheStretchsLoudestDontCount() {
        // a hum with quiet noise around it, about 25 dB down: the hum alone is judged
        float[] quiet = noise(0.5, 2);
        for (int i = 0; i < quiet.length; i++) quiet[i] *= 0.03f;
        assertTrue(fed(quiet, hum(160, 1.0, RATE), quiet).change(0, 2.0) < STEADY);
    }

    @Test
    void audioFedInPiecesOfAnySizeIsTheSame() {
        float[] x = glide(1.0);
        SoundChange whole = fed(x);
        SoundChange pieces = new SoundChange(RATE);
        for (int at = 0; at < x.length; at += 77) {
            float[] p = new float[Math.min(77, x.length - at)];
            System.arraycopy(x, at, p, 0, p.length);
            pieces.feed(p);
        }
        assertEquals(whole.change(0, 1.0), pieces.change(0, 1.0), 1e-9);
    }

    @Test
    void anyRateReadsTheSame() {
        for (int rate : new int[] {8000, 48000}) {
            SoundChange s = new SoundChange(rate);
            s.feed(hum(160, 1.2, rate));
            assertTrue(s.change(0, 1.2) < STEADY, rate + " Hz");
        }
    }

    @Test
    void aRateWithNoWholeSamplesInAFrameStaysInTimeLateInALongStream() {
        // 11025 Hz has 220.5 samples in 20 ms: frames must be timed by their own length, or they drift from the stream
        int rate = 11025;
        SoundChange s = new SoundChange(rate);
        s.feed(new float[600 * rate]);
        s.feed(hum(160, 1.0, rate));
        double change = s.change(600, 601);
        assertTrue(change < STEADY, "a hum ten minutes in, not " + change);
    }

    @Test
    void tooShortAStretchOrOneNoLongerKeptSaysNothing() {
        SoundChange s = fed(hum(160, 1.0, RATE));
        assertTrue(Double.isNaN(s.change(0, 0.08)), "four frames");
        assertTrue(Double.isNaN(s.change(2, 3)), "not heard yet");
        s.feed(new float[SoundChange.KEPT_SECONDS * RATE]);
        assertTrue(Double.isNaN(s.change(0, 1.0)), "gone from the ring");
        assertTrue(Double.isNaN(s.change(SoundChange.KEPT_SECONDS, SoundChange.KEPT_SECONDS + 0.5)), "silence");
    }

    @Test
    void aStretchTooQuietToJudgeSaysNothing() {
        float[] faint = hum(160, 1.0, RATE);
        for (int i = 0; i < faint.length; i++) faint[i] *= 0.01f;   // about -75 dBFS
        assertTrue(Double.isNaN(fed(faint).change(0, 1.0)));
    }

    @Test
    void aStretchWithTooFewLoudFramesSaysNothing() {
        // a 60 ms click in silence: three loud frames, two changes between them, too few to judge
        assertTrue(Double.isNaN(fed(new float[RATE / 2], noise(0.06, 3), new float[RATE / 2]).change(0, 1.06)));
    }

    @Test
    void aRateWithNoFourKilohertzIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new SoundChange(4000));
    }
}
