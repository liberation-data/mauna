package org.liberationdata.mauna.engine;

import java.util.List;

/**
 * How a {@link VoiceEngines#listen} stream transcribes, as agreed for Fornax4j's streaming transcription.
 *
 * @param sampleRate    the rate of the samples fed to it
 * @param language      such as {@code en}, or null to detect it
 * @param vocabulary    terms to bias recognition toward
 * @param endpointingMs silence that ends speech, giving a {@link ListenEvent.Final} with {@code endOfSpeech}; null for
 *                      none, so finals come only from {@link TranscriptionStream#finish()} or a full window
 * @param interim       whether to send {@link ListenEvent.Partial}s
 */
public record ListenOptions(int sampleRate, String language, List<String> vocabulary, Integer endpointingMs,
        boolean interim) {

    public ListenOptions {
        if (sampleRate <= 0) throw new IllegalArgumentException("sampleRate must be positive, not " + sampleRate);
        vocabulary = List.copyOf(vocabulary);
        if (endpointingMs != null && endpointingMs < 0)
            throw new IllegalArgumentException("endpointingMs must not be negative, not " + endpointingMs);
    }
}
