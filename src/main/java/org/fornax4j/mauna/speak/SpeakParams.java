package org.fornax4j.mauna.speak;

import org.fornax4j.mauna.http.InvalidQueryParameterException;
import org.fornax4j.mauna.http.Numbers;
import java.util.List;
import java.util.Map;

/**
 * The speak socket's parameters, read when it opens; one Mauna can't serve is refused then, with a 400.
 *
 * @param model      the model asked for: a local model's id, or one of its voices as {@code <model>-<voice>}
 *                   ({@code kokoro-af_heart}); null for the configured model and voice
 * @param sampleRate the rate of the audio sent back: Deepgram's default for linear16, 24000, unless asked
 * @param speed      how fast, 1 being the model's own pace; 0 when not asked
 * @param wav        the audio in a WAV file ({@code container=wav}), rather than raw ({@code container=none})
 */
public record SpeakParams(String model, int sampleRate, float speed, boolean wav) {

    /** Deepgram's rate for linear16 when a client doesn't say. */
    static final int DEFAULT_SAMPLE_RATE = 24000;

    /**
     * The speeds Deepgram takes, its documented range for aura-2, ends included: it refuses any other with a 400 on
     * the socket's handshake and on {@code POST /v1/speak} alike, rather than clamp it, so Mauna does too. A local model
     * may speak further out, but a client written for Deepgram never asks it to, and one that does would fail there.
     */
    public static final float MIN_SPEED = 0.7f, MAX_SPEED = 1.5f;

    /** Whether {@code speed} is one Deepgram takes, {@link #MIN_SPEED} to {@link #MAX_SPEED}: never NaN. */
    public static boolean speedInRange(double speed) {
        return speed >= MIN_SPEED && speed <= MAX_SPEED;
    }

    /** These, with {@code speed} if the client asked for none; the same if it did. */
    public SpeakParams orSpeed(float speed) {
        return this.speed != 0 ? this : new SpeakParams(model, sampleRate, speed, wav);
    }

    /**
     * From the socket's query.
     *
     * @throws IllegalArgumentException for audio Mauna doesn't send (only raw linear16), or a number that isn't one or is
     *                                  out of range; an {@link InvalidQueryParameterException} for a speed that isn't a
     *                                  number, as Deepgram answers it
     */
    public static SpeakParams of(Map<String, List<String>> query) {
        String container = first(query, "container");
        if (container != null && !container.equals("none"))
            throw new IllegalArgumentException("a speak socket sends raw audio: container must be none, not " + container);
        return parse(query, false);
    }

    /**
     * From a {@code POST /v1/speak}'s query: as the socket's, but the audio comes in a WAV file unless
     * {@code container=none}. Deepgram's own default there is MP3, which Mauna doesn't make: a client that doesn't
     * name an encoding gets linear16 in a WAV file, which says what it is.
     *
     * @throws IllegalArgumentException as {@link #of}, and for a container that isn't wav or none
     */
    public static SpeakParams rest(Map<String, List<String>> query) {
        String container = first(query, "container");
        if (container != null && !container.equals("wav") && !container.equals("none"))
            throw new IllegalArgumentException("container must be wav or none, not " + container);
        return parse(query, !"none".equals(container));
    }

    private static SpeakParams parse(Map<String, List<String>> query, boolean wav) {
        String encoding = first(query, "encoding");
        if (encoding != null && !encoding.equals("linear16"))
            throw new IllegalArgumentException("encoding " + encoding + " isn't sent: ask for linear16");
        String rate = first(query, "sample_rate");
        int sampleRate;
        try {
            sampleRate = rate == null ? DEFAULT_SAMPLE_RATE : Numbers.whole(rate);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("sample_rate must be a number of hertz, not \"" + rate + "\"");
        }
        if (sampleRate < 8000 || sampleRate > 48000)
            throw new IllegalArgumentException("sample_rate must be 8000 to 48000 for linear16");
        String s = first(query, "speed");
        float speed = 0;
        if (s != null) {
            try {
                speed = (float) Numbers.decimal(s);
            } catch (NumberFormatException e) {
                throw new InvalidQueryParameterException("Failed to deserialize query parameters: invalid float literal");
            }
            if (!speedInRange(speed))
                throw new IllegalArgumentException("'speed' must be within documented range.");
        }
        return new SpeakParams(first(query, "model"), sampleRate, speed, wav);
    }

    private static String first(Map<String, List<String>> query, String name) {
        List<String> values = query.get(name);
        if (values == null || values.isEmpty() || values.get(0).isBlank()) return null;
        return values.get(0).strip();
    }
}
