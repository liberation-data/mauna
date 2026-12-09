package org.liberationdata.mauna.engine;

import java.util.Objects;

/**
 * Mono audio.
 *
 * @param samples from -1 to 1
 * @param sampleRate samples a second
 */
public record Audio(float[] samples, int sampleRate) {

    /** @throws IllegalArgumentException for a rate that isn't positive */
    public Audio {
        Objects.requireNonNull(samples, "samples");
        if (sampleRate <= 0) throw new IllegalArgumentException("sampleRate must be positive, not " + sampleRate);
    }
}
