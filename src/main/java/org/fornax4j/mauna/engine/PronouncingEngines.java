package org.fornax4j.mauna.engine;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Engines that speak with {@link Pronunciations}: the text each model is given has the words spelled as they say, and
 * everything else is the engines' own. A decorator, so the engines themselves, Fornax4j's or a test's, are unchanged.
 *
 * <p>A spelling is longer than its word, so a text that fits Fornax4j's speakers as the client sent it may not once
 * spelled; such a text is said as sent ({@link #MAX_SPOKEN}) rather than refused.
 */
public final class PronouncingEngines implements VoiceEngines {

    /**
     * The longest text given spelled: Fornax4j's speakers take up to 4096 characters, and the speak socket cuts the
     * client's text into calls of 4000, which many spelled words can take past it.
     */
    static final int MAX_SPOKEN = 4096;

    private final VoiceEngines engines;
    private final Pronunciations pronunciations;

    /** {@code engines}, speaking with {@code pronunciations}. */
    public PronouncingEngines(VoiceEngines engines, Pronunciations pronunciations) {
        this.engines = Objects.requireNonNull(engines, "engines");
        this.pronunciations = Objects.requireNonNull(pronunciations, "pronunciations");
    }

    /** {@code engines} with {@code pronunciations}, or {@code engines} as they are when there are none. */
    public static VoiceEngines of(VoiceEngines engines, Pronunciations pronunciations) {
        return pronunciations.isEmpty() ? engines : new PronouncingEngines(engines, pronunciations);
    }

    @Override public List<VoiceModel> models() { return engines.models(); }

    @Override public String describe() { return engines.describe(); }

    @Override
    public Transcript transcribe(String model, float[] samples, int sampleRate, String language) {
        return engines.transcribe(model, samples, sampleRate, language);
    }

    @Override
    public Audio speak(String model, String text, String voice, float speed, int sampleRate) {
        return engines.speak(model, spelled(text), voice, speed, sampleRate);
    }

    @Override
    public CompletableFuture<Void> speakStream(String model, String text, String voice, float speed, int sampleRate,
            Consumer<Audio> onChunk) {
        return engines.speakStream(model, spelled(text), voice, speed, sampleRate, onChunk);
    }

    /** {@code text} with its words spelled, unless that takes it past {@link #MAX_SPOKEN}: then as it is. */
    private String spelled(String text) {
        String spelled = pronunciations.apply(text);
        return spelled == null || spelled.length() <= Math.max(MAX_SPOKEN, text.length()) ? spelled : text;
    }

    @Override
    public TranscriptionStream listen(String model, ListenOptions options, Consumer<ListenEvent> onEvent) {
        return engines.listen(model, options, onEvent);
    }
}
