package org.fornax4j.mauna.speak;

/**
 * A working sound playing: its loop, read on frame after frame from where the last left off. It ends with a fade
 * rather than a cut, either on its own ({@link #fadeOut}) or under the speech that ends it ({@link #fadeUnder}).
 */
final class WorkingBed {

    private final short[] loop;
    private int at;

    /** @param loop the sound's loop, at the socket's rate; not empty */
    WorkingBed(short[] loop) {
        if (loop.length == 0) throw new IllegalArgumentException("a working sound's loop can't be empty");
        this.loop = loop;
    }

    /** Its loop. */
    short[] loop() { return loop; }

    /** The next {@code n} samples, the loop repeating as often as it takes. */
    float[] next(int n) {
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            out[i] = loop[at] / 32768f;
            if (++at == loop.length) at = 0;
        }
        return out;
    }

    /** The next {@code n} samples, falling from full to silence. */
    float[] fadeOut(int n) {
        float[] out = next(n);
        for (int i = 0; i < n; i++) out[i] *= 1f - (float) (i + 1) / n;
        return out;
    }

    /**
     * Adds a fade-out of {@code n} samples into the start of {@code speech}, so the sound runs on under the speech's
     * first moments and dies away: no gap before the speech, and no time added. Where the speech is shorter, the fade
     * is cut at its end.
     *
     * @return {@code speech}, with the fade added
     */
    float[] fadeUnder(float[] speech, int n) {
        float[] fade = fadeOut(n);
        for (int i = 0; i < Math.min(n, speech.length); i++) speech[i] += fade[i];
        return speech;
    }
}
