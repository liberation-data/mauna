package org.fornax4j.mauna.audio;

/**
 * Changes mono audio's sample rate, with a windowed-sinc filter that also keeps a lower rate free of aliasing. Good
 * enough for sound played under speech, such as a working sound; the engines resample speech themselves.
 */
public final class Resampler {

    /** Taps each side of a sample. */
    private static final int HALF_TAPS = 16;

    /**
     * {@code samples} at {@code from} Hz, as they would be at {@code to} Hz.
     *
     * @throws IllegalArgumentException for a rate under 1
     */
    public static float[] resample(float[] samples, int from, int to) {
        if (from < 1 || to < 1) throw new IllegalArgumentException("rates must be 1 Hz or more, not " + from + " and " + to);
        if (from == to) return samples.clone();
        int n = (int) ((long) samples.length * to / from);
        float[] out = new float[n];
        double step = (double) from / to;
        // Below the input's rate, the filter's cutoff falls to the output's Nyquist frequency, and it widens to match.
        double cutoff = Math.min(1.0, (double) to / from);
        int half = (int) Math.ceil(HALF_TAPS / cutoff);
        for (int i = 0; i < n; i++) {
            double at = i * step;
            int centre = (int) Math.floor(at);
            double sum = 0, weights = 0;
            for (int k = centre - half + 1; k <= centre + half; k++) {
                if (k < 0 || k >= samples.length) continue;
                double x = (at - k) * cutoff;
                double w = sinc(x) * hann((at - k) / half);
                sum += samples[k] * w;
                weights += w;
            }
            out[i] = weights == 0 ? 0f : (float) (sum / weights);
        }
        return out;
    }

    private static double sinc(double x) {
        if (Math.abs(x) < 1e-9) return 1;
        double px = Math.PI * x;
        return Math.sin(px) / px;
    }

    /** A Hann window over -1..1. */
    private static double hann(double x) {
        return Math.abs(x) >= 1 ? 0 : 0.5 + 0.5 * Math.cos(Math.PI * x);
    }

    private Resampler() {}
}
