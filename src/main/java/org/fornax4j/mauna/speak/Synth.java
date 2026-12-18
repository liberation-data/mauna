package org.fornax4j.mauna.speak;

import java.util.SplittableRandom;

/**
 * The built-in working sounds, made in code rather than recorded, so there's nothing to license: each a loop at any
 * rate from 8 kHz up, the same every time it's made (its noise is seeded). Levels are set afterwards
 * ({@link WorkingSounds#level}).
 */
final class Synth {

    /** A built-in sound's loop at {@code rate}. */
    static float[] make(String name, int rate) {
        return switch (name) {
            case WorkingSounds.TYPING -> typing(rate);
            case WorkingSounds.AMBIENCE -> ambience(rate);
            case WorkingSounds.HUM -> hum(rate);
            default -> throw new IllegalArgumentException("no built-in sound \"" + name + "\"");
        };
    }

    /**
     * Keystrokes: bursts of noise through a resonant filter, each with a softer release, in runs of a few words with
     * short pauses between, now and then a space bar's lower thud. Six seconds; the loop's seam falls in a pause.
     */
    static float[] typing(int rate) {
        float[] out = new float[6 * rate];
        SplittableRandom random = new SplittableRandom(40);
        // The keys ring at 1.8 to 3.6 kHz, kept under the rate's Nyquist frequency at low rates.
        double top = Math.min(3600, 0.42 * rate), bottom = Math.min(1800, 0.3 * rate);
        double t = 0.15;
        int inWord = 0, wordLength = 3 + random.nextInt(6);
        while (t < 5.4) {
            boolean space = inWord == wordLength;
            double centre = space ? Math.min(900, 0.3 * rate) : bottom + random.nextDouble() * (top - bottom);
            double loudness = space ? 0.8 : 0.5 + 0.5 * random.nextDouble();
            click(out, rate, t, centre, loudness, space ? 0.006 : 0.003, random);
            // The key's release, softer, 40 to 80 ms later.
            click(out, rate, t + 0.04 + 0.04 * random.nextDouble(), centre * 1.1, loudness * 0.35, 0.002, random);
            if (space) {
                inWord = 0;
                wordLength = 3 + random.nextInt(6);
                t += random.nextInt(5) == 0 ? 0.45 + 0.35 * random.nextDouble() : 0.16 + 0.1 * random.nextDouble();
            } else {
                inWord++;
                t += 0.09 + 0.12 * random.nextDouble();
            }
        }
        return out;
    }

    /** One click: white noise that dies away over {@code decay} seconds, through a band-pass at {@code centre} Hz. */
    private static void click(float[] out, int rate, double at, double centre, double loudness, double decay,
            SplittableRandom random) {
        int start = (int) (at * rate), length = (int) (decay * 8 * rate);
        Biquad band = Biquad.bandPass(centre, 2.5, rate);
        for (int i = 0; i < length && start + i < out.length; i++) {
            double envelope = Math.exp(-(double) i / (decay * rate));
            double noise = random.nextDouble() * 2 - 1;
            out[start + i] += (float) (band.next(noise * envelope) * loudness);
        }
    }

    /**
     * A quiet room's tone: pink noise, low-passed to about 1 kHz, its loudness drifting slowly. Eight seconds made,
     * the last quarter-second crossfaded into the start.
     */
    static float[] ambience(int rate) {
        int fade = rate / 4;
        float[] out = new float[8 * rate + fade];
        SplittableRandom random = new SplittableRandom(41);
        double b0 = 0, b1 = 0, b2 = 0;   // Kellet's pink-noise filter, the economy one
        Biquad low = Biquad.lowPass(Math.min(1000, 0.4 * rate), 0.7, rate);
        for (int i = 0; i < out.length; i++) {
            double white = random.nextDouble() * 2 - 1;
            b0 = 0.99765 * b0 + white * 0.0990460;
            b1 = 0.96300 * b1 + white * 0.2965164;
            b2 = 0.57000 * b2 + white * 1.0526913;
            double pink = b0 + b1 + b2 + white * 0.1848;
            double t = (double) i / rate;
            double drift = 1 + 0.12 * Math.sin(2 * Math.PI * 0.125 * t) + 0.08 * Math.sin(2 * Math.PI * 0.25 * t + 1);
            out[i] = (float) (low.next(pink) * drift);
        }
        return WorkingSounds.crossfaded(out, fade);
    }

    /**
     * A soft hum: A2 and the E above it, each with a little of its octave and a slightly detuned twin, swelling gently.
     * Eight seconds, in which every part makes whole cycles, so it loops with no seam at all.
     */
    static float[] hum(int rate) {
        float[] out = new float[8 * rate];
        double[] hertz = {110, 110.25, 165, 165.25, 220, 330};
        double[] gains = {1, 0.7, 0.6, 0.45, 0.15, 0.1};
        for (int i = 0; i < out.length; i++) {
            double t = (double) i / rate;
            double sum = 0;
            for (int k = 0; k < hertz.length; k++) sum += gains[k] * Math.sin(2 * Math.PI * hertz[k] * t);
            out[i] = (float) (sum * (0.85 + 0.15 * Math.sin(2 * Math.PI * 0.25 * t)));
        }
        return out;
    }

    /** A second-order filter, as in the Audio EQ Cookbook. */
    private static final class Biquad {
        private final double b0, b1, b2, a1, a2;
        private double x1, x2, y1, y2;

        private Biquad(double b0, double b1, double b2, double a0, double a1, double a2) {
            this.b0 = b0 / a0;
            this.b1 = b1 / a0;
            this.b2 = b2 / a0;
            this.a1 = a1 / a0;
            this.a2 = a2 / a0;
        }

        static Biquad bandPass(double hertz, double q, int rate) {
            double w = 2 * Math.PI * hertz / rate, alpha = Math.sin(w) / (2 * q);
            return new Biquad(alpha, 0, -alpha, 1 + alpha, -2 * Math.cos(w), 1 - alpha);
        }

        static Biquad lowPass(double hertz, double q, int rate) {
            double w = 2 * Math.PI * hertz / rate, alpha = Math.sin(w) / (2 * q), c = Math.cos(w);
            return new Biquad((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + alpha, -2 * c, 1 - alpha);
        }

        double next(double x) {
            double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1;
            x1 = x;
            y2 = y1;
            y1 = y;
            return y;
        }
    }

    private Synth() {}
}
