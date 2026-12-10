package org.liberationdata.mauna.listen;

import org.liberationdata.mauna.http.Numbers;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The listen socket's parameters: the ones it shares with pre-recorded transcription, and those only a live stream
 * has. Read when the socket is opened; a stream Mauna can't serve is refused then, with a 400, as Deepgram's is.
 *
 * @param common         the parameters both share
 * @param interim        {@code interim_results}: send text before it's final
 * @param endpointingMs  {@code endpointing}: silence that ends speech ({@code speech_final}); null when turned off
 *                       ({@code endpointing=false}). Deepgram's default is 10 ms
 * @param utteranceEndMs {@code utterance_end_ms}: a gap after the last word that sends {@code UtteranceEnd}; null for
 *                       none
 * @param vadEvents      {@code vad_events}: send {@code SpeechStarted}
 */
public record StreamParams(ListenParams common, boolean interim, Integer endpointingMs, Integer utteranceEndMs,
        boolean vadEvents) {

    /** Deepgram's endpointing when a client doesn't say. */
    static final int DEFAULT_ENDPOINTING_MS = 10;

    public StreamParams {
        Objects.requireNonNull(common, "common");
    }

    /**
     * From the socket's query.
     *
     * @throws IllegalArgumentException for audio Mauna can't take live (only raw linear16 with its sample_rate), or a
     *                                  number that isn't one
     */
    public static StreamParams of(Map<String, List<String>> query) {
        ListenParams common = ListenParams.of(query);
        if (common.encoding() == null)
            throw new IllegalArgumentException("a live stream needs encoding=linear16 and its sample_rate: Mauna doesn't "
                    + "read containers (WebM, Ogg) live");
        if (!common.encoding().equals("linear16"))
            throw new IllegalArgumentException("encoding " + common.encoding() + " isn't read live: send linear16");
        if (common.sampleRate() < 8000 || common.sampleRate() > 384000)
            throw new IllegalArgumentException("sample_rate must be 8000 to 384000 for linear16");
        if (common.channels() < 1 || common.channels() > 32)
            throw new IllegalArgumentException("channels must be 1 to 32");
        String endpointing = first(query, "endpointing");
        Integer endpointingMs = endpointing == null ? Integer.valueOf(DEFAULT_ENDPOINTING_MS)
                : endpointing.equalsIgnoreCase("false") ? null
                : endpointing.equalsIgnoreCase("true") ? Integer.valueOf(DEFAULT_ENDPOINTING_MS)
                : milliseconds("endpointing", endpointing);
        String utteranceEnd = first(query, "utterance_end_ms");
        return new StreamParams(common, flag(query, "interim_results"), endpointingMs,
                utteranceEnd == null ? null : milliseconds("utterance_end_ms", utteranceEnd), flag(query, "vad_events"));
    }

    private static Integer milliseconds(String name, String value) {
        try {
            int ms = Numbers.whole(value);
            if (ms < 0) throw new NumberFormatException();
            return ms;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a number of milliseconds, not \"" + value + "\"");
        }
    }

    private static String first(Map<String, List<String>> query, String name) {
        List<String> values = query.get(name);
        if (values == null || values.isEmpty() || values.get(0).isBlank()) return null;
        return values.get(0).strip();
    }

    private static boolean flag(Map<String, List<String>> query, String name) {
        String v = first(query, name);
        return v != null && v.equalsIgnoreCase("true");
    }
}
