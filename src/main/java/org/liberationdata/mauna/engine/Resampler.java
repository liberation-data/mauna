package org.liberationdata.mauna.engine;

/**
 * Changes a whole stretch of audio's sample rate, for an engine that speaks only at its model's own rate: Fornax4j's
 * {@code Speaker} has no rate to ask for. A Hann-windowed sinc filter, cut off just below the lower of the two Nyquist
 * frequencies, so going down to 8 kHz doesn't alias; the same method as Fornax4j's own resampler, which Mauna's
 * dependency on fornax-api alone doesn't reach.
 *
 * <p>It treats the audio as silent beyond its ends, so it is for a whole utterance at a time: chunks of one, resampled
 * one by one, would click at their joins. The sinc rings, so audio near full scale can come out a little beyond ±1;
 * linear16 clips it there.
 */
final class Resampler {

    /** The most samples it makes: ten minutes at 48 kHz. Speech for one request is far shorter. */
    static final int MAX_LENGTH = 48_000 * 600;
    /** Sinc zero crossings each side of a sample: steep enough for speech, cheap enough to run per request. */
    private static final int ZERO_CROSSINGS = 16;

    private Resampler() {}

    /**
     * {@code audio} at {@code sampleRate}, or as it is for 0, the model's own: what {@link VoiceEngines#speak} asks of
     * an engine.
     *
     * @throws IllegalArgumentException as {@link #resample(float[], int, int)}
     */
    static Audio to(Audio audio, int sampleRate) {
        int rate = sampleRate == 0 ? audio.sampleRate() : sampleRate;
        return new Audio(resample(audio.samples(), audio.sampleRate(), rate), rate);
    }

    /**
     * {@code x}, at {@code from} Hz, at {@code to} Hz instead: itself when the rates are the same.
     *
     * @throws IllegalArgumentException for a rate that isn't positive, or for more than {@link #MAX_LENGTH} samples out
     */
    static float[] resample(float[] x, int from, int to) {
        if (from <= 0 || to <= 0) throw new IllegalArgumentException("sample rates must be positive: " + from + " -> " + to);
        if (from == to) return x;
        // Output sample i sits at input position i * m / l. Its fractional part takes only l values (the phases), so
        // the filter is worked out once per phase, when first used: an odd rate (47999 Hz from 22050) has tens of
        // thousands of phases, and a short utterance uses few of them.
        int g = gcd(from, to), l = to / g, m = from / g;
        // Every output sample before the input's end, rounding up: rounding down would drop the last one.
        long n = ((long) x.length * l + m - 1) / m;
        if (n > MAX_LENGTH)
            throw new IllegalArgumentException(x.length + " samples at " + from + " Hz are too many at " + to + " Hz");
        double cutoff = 0.95 * Math.min(1.0, (double) l / m);   // of the input's Nyquist frequency
        double half = ZERO_CROSSINGS / cutoff;                  // the filter's half-width, in input samples
        int taps = (int) Math.ceil(half);
        float[][] kernel = new float[l][];
        float[] y = new float[(int) n];
        for (int i = 0; i < y.length; i++) {
            long pos = (long) i * m;
            int base = (int) (pos / l) - taps, p = (int) (pos % l);
            float[] kp = kernel[p];
            if (kp == null) kp = kernel[p] = phase(p / (double) l, taps, cutoff, half);
            double acc = 0;
            int k0 = Math.max(0, -base), k1 = Math.min(kp.length, x.length - base);
            for (int k = k0; k < k1; k++) acc += x[base + k] * kp[k];
            y[i] = (float) acc;
        }
        return y;
    }

    /** The filter for an output sample {@code frac} of an input sample after the one at its centre tap. */
    private static float[] phase(double frac, int taps, double cutoff, double half) {
        float[] kp = new float[2 * taps + 1];
        double sum = 0;
        for (int k = 0; k < kp.length; k++) {
            double d = k - taps - frac;   // the input sample's distance from the output's position
            double v = 0;
            if (Math.abs(d) < half) {
                double t = d * cutoff;
                v = (t == 0 ? 1 : Math.sin(Math.PI * t) / (Math.PI * t)) * (0.5 + 0.5 * Math.cos(Math.PI * d / half));
            }
            kp[k] = (float) v;
            sum += v;
        }
        for (int k = 0; k < kp.length; k++) kp[k] /= (float) sum;   // unity gain at DC: no change in loudness
        return kp;
    }

    private static int gcd(int a, int b) { return b == 0 ? a : gcd(b, a % b); }
}
