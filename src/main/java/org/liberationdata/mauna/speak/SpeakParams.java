package org.liberationdata.mauna.speak;

import java.util.List;
import java.util.Map;

/**
 * The speak socket's parameters, read when it opens; one Mauna can't serve is refused then, with a 400.
 *
 * @param model      the model asked for: a local model's id, or a Deepgram voice ({@code aura-2-thalia-en}) that
 *                   Mauna maps to its configured model and voice
 * @param sampleRate the rate of the audio sent back: Deepgram's default for linear16, 24000, unless asked
 * @param speed      how fast, 1 being the model's own pace; 0 when not asked
 */
public record SpeakParams(String model, int sampleRate, float speed) {

    /** Deepgram's rate for linear16 when a client doesn't say. */
    static final int DEFAULT_SAMPLE_RATE = 24000;

    /**
     * From the socket's query.
     *
     * @throws IllegalArgumentException for audio Mauna doesn't send (only raw linear16), or a number that isn't one
     */
    public static SpeakParams of(Map<String, List<String>> query) {
        String encoding = first(query, "encoding");
        if (encoding != null && !encoding.equals("linear16"))
            throw new IllegalArgumentException("encoding " + encoding + " isn't sent: ask for linear16");
        String container = first(query, "container");
        if (container != null && !container.equals("none"))
            throw new IllegalArgumentException("a speak socket sends raw audio: container must be none, not " + container);
        String rate = first(query, "sample_rate");
        int sampleRate;
        try {
            sampleRate = rate == null ? DEFAULT_SAMPLE_RATE : Integer.parseInt(rate);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("sample_rate must be a number of hertz, not \"" + rate + "\"");
        }
        if (sampleRate < 8000 || sampleRate > 48000)
            throw new IllegalArgumentException("sample_rate must be 8000 to 48000 for linear16");
        String s = first(query, "speed");
        float speed = 0;
        if (s != null) {
            try {
                speed = Float.parseFloat(s);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("speed must be a number, not \"" + s + "\"");
            }
            if (!(speed >= 0.25f && speed <= 4f)) throw new IllegalArgumentException("speed must be 0.25 to 4");
        }
        return new SpeakParams(first(query, "model"), sampleRate, speed);
    }

    private static String first(Map<String, List<String>> query, String name) {
        List<String> values = query.get(name);
        if (values == null || values.isEmpty() || values.get(0).isBlank()) return null;
        return values.get(0).strip();
    }
}
