package org.fornax4j.mauna.listen;

import java.util.Arrays;

/**
 * How much a stream's sound changes from one 20 ms frame to the next, over a stretch of it: speech changes all the
 * time, as its voice moves from one sound to the next, and so does noise; a steady tone (a fan, a fridge, mains hum)
 * hardly at all. Whisper can write a word for such a tone ("and", "Thank you.") that its word evidence alone doesn't
 * tell from speech; this does ({@link StrayWords}).
 *
 * <p>Each frame's spectrum is taken in {@link #BANDS} bands from 100 Hz to 4 kHz, a Hann-windowed DFT at each band's
 * centre, in decibels. A frame's change is the mean difference, over the bands loud in either frame (within
 * {@link #STRONG_DB} of the louder's loudest), from the frame before; a stretch's change is the median over its loud
 * frames (within {@link #LOUD_DB} of its loudest) that follow a loud frame. Measured over the sounds in
 * scripts/stray-words: steady hums 0.04 to 1.1 dB; spoken one-word answers, clean and over room hiss, 4.3 dB or more;
 * breaths, coughs, taps and hiss about 6 dB.
 *
 * <p>It keeps the frames of the last {@link #KEPT_SECONDS} seconds: a few hundred kilobytes a stream. Not thread-safe:
 * the stream's queue feeds and reads it.
 */
final class SoundChange {

    /** The frame: 20 ms. */
    static final double FRAME_SECONDS = 0.02;
    /** How many bands a frame's spectrum is taken in. */
    static final int BANDS = 24;
    /** The lowest and highest band centres, in Hz. */
    static final double LOWEST_HZ = 100, HIGHEST_HZ = 4000;
    /** A band counts in a frame's change if it is within this of the loudest band of the two frames. */
    static final double STRONG_DB = 30;
    /** A frame counts in a stretch if it is within this of the stretch's loudest frame. */
    static final double LOUD_DB = 20;
    /** How much of the stream it keeps frames for: longer than any one final. */
    static final int KEPT_SECONDS = 30;
    /** Fewer frame changes than this in a stretch say nothing of it. */
    static final int MIN_CHANGES = 5;
    /**
     * A stretch whose loudest frame is quieter than this, in dB below full scale, says nothing: silence doesn't change
     * either, and there is nothing in it to judge.
     */
    static final double QUIET_DBFS = -60;

    private final int frame;
    /** A frame's own length in seconds: {@link #FRAME_SECONDS} rounded to whole samples, which times its frames. */
    private final double frameSeconds;
    private final float[][] cos, sin;
    /** The frame being filled. */
    private final float[] pending;
    private int filled;
    /** Each kept frame's band levels (dB) and its own level (dB), in a ring. */
    private final float[][] spectra;
    private final float[] levels;
    /** Frames taken so far: the next frame's number. */
    private long frames;

    /** For audio at {@code sampleRate} Hz; a rate below 8 kHz has no 4 kHz to read, and is refused. */
    SoundChange(int sampleRate) {
        if (sampleRate < 8000) throw new IllegalArgumentException("sampleRate must be 8000 or more, not " + sampleRate);
        frame = (int) Math.round(sampleRate * FRAME_SECONDS);
        frameSeconds = (double) frame / sampleRate;
        cos = new float[BANDS][frame];
        sin = new float[BANDS][frame];
        for (int b = 0; b < BANDS; b++) {
            double hz = LOWEST_HZ * Math.pow(HIGHEST_HZ / LOWEST_HZ, (double) b / (BANDS - 1));
            for (int i = 0; i < frame; i++) {
                double hann = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (frame - 1));
                double phase = 2 * Math.PI * hz * i / sampleRate;
                cos[b][i] = (float) (hann * Math.cos(phase));
                sin[b][i] = (float) (hann * Math.sin(phase));
            }
        }
        pending = new float[frame];
        int kept = (int) Math.round(KEPT_SECONDS / FRAME_SECONDS);
        spectra = new float[kept][BANDS];
        levels = new float[kept];
    }

    /** Takes the next stretch of the stream's mono audio. */
    void feed(float[] mono) {
        for (int at = 0; at < mono.length; ) {
            int n = Math.min(frame - filled, mono.length - at);
            System.arraycopy(mono, at, pending, filled, n);
            filled += n;
            at += n;
            if (filled == frame) {
                take(pending);
                filled = 0;
            }
        }
    }

    private void take(float[] x) {
        int slot = (int) (frames % levels.length);
        double energy = 0;
        for (float v : x) energy += v * v;
        levels[slot] = (float) db(energy / frame);
        for (int b = 0; b < BANDS; b++) {
            double re = 0, im = 0;
            float[] c = cos[b], s = sin[b];
            for (int i = 0; i < frame; i++) {
                re += x[i] * c[i];
                im += x[i] * s[i];
            }
            spectra[slot][b] = (float) db(re * re + im * im);
        }
        frames++;
    }

    /**
     * The median change, in dB, of the sound from {@code start} to {@code end}, in seconds of the stream; NaN where it
     * can't say: fewer than {@link #MIN_CHANGES} changes in it, a stretch no longer kept, or one quieter than
     * {@link #QUIET_DBFS}.
     */
    double change(double start, double end) {
        long first = Math.max((long) Math.floor(start / frameSeconds), Math.max(0, frames - levels.length));
        long last = Math.min((long) Math.ceil(end / frameSeconds), frames) - 1;
        if (last - first < MIN_CHANGES) return Double.NaN;
        float loudest = Float.NEGATIVE_INFINITY;
        for (long f = first; f <= last; f++) loudest = Math.max(loudest, levels[slot(f)]);
        if (loudest < QUIET_DBFS) return Double.NaN;
        double[] changes = new double[(int) (last - first)];
        int n = 0;
        for (long f = first + 1; f <= last; f++) {
            if (levels[slot(f)] < loudest - LOUD_DB || levels[slot(f - 1)] < loudest - LOUD_DB) continue;
            changes[n++] = frameChange(spectra[slot(f - 1)], spectra[slot(f)]);
        }
        if (n < MIN_CHANGES) return Double.NaN;
        Arrays.sort(changes, 0, n);
        return n % 2 == 1 ? changes[n / 2] : (changes[n / 2 - 1] + changes[n / 2]) / 2;
    }

    private static double frameChange(float[] before, float[] now) {
        float loudest = Float.NEGATIVE_INFINITY;
        for (int b = 0; b < BANDS; b++) loudest = Math.max(loudest, Math.max(before[b], now[b]));
        double sum = 0;
        int n = 0;
        for (int b = 0; b < BANDS; b++) {
            if (Math.max(before[b], now[b]) < loudest - STRONG_DB) continue;
            sum += Math.abs(now[b] - before[b]);
            n++;
        }
        return sum / n;
    }

    private int slot(long frame) { return (int) (frame % levels.length); }

    /** Power in decibels, with a floor far below any microphone's, so silence is a number. */
    private static double db(double power) { return 10 * Math.log10(power + 1e-12); }
}
