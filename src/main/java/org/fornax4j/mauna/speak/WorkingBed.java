package org.fornax4j.mauna.speak;

/**
 * A working sound playing: its loop, read on frame after frame from where the last left off. It begins with a fade in
 * ({@link #fadeIn}), and ends with a fade rather than a cut ({@link #fadeOut}), on its own or mixed under the speech
 * that ends it ({@link WorkingPlayer#underSpeech}): a loop can be anywhere in its waveform where it starts or stops, and
 * a step there is heard as a click.
 */
final class WorkingBed {

    private final short[] loop;
    private int at;
    /** The fade in: its length, and how far into it the loop is. */
    private int rising, risen;

    /** @param loop the sound's loop, at the socket's rate; not empty */
    WorkingBed(short[] loop) {
        if (loop.length == 0) throw new IllegalArgumentException("a working sound's loop can't be empty");
        this.loop = loop;
    }

    /** Its loop. */
    short[] loop() { return loop; }

    /** Makes the next {@code n} samples rise from silence: it starts, or starts again after a pause, without a click. */
    void fadeIn(int n) {
        rising = n;
        risen = 0;
    }

    /** The next {@code n} samples, the loop repeating as often as it takes. */
    float[] next(int n) {
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            out[i] = loop[at] / 32768f;
            if (risen < rising) out[i] *= (float) risen++ / rising;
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
}
