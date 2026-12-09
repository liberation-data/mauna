package org.liberationdata.mauna.engine;

import java.util.List;
import java.util.Objects;

/**
 * What was said.
 *
 * @param text     the words, as one string
 * @param language the language it was taken to be in, or null where the model doesn't say
 * @param words    each word with its times; empty from a model that gives text alone (Qwen3-ASR)
 */
public record Transcript(String text, String language, List<Word> words) {

    public Transcript {
        Objects.requireNonNull(text, "text");
        words = List.copyOf(words);
    }

    /**
     * One word, in seconds from the start of the audio.
     *
     * @param probability how sure the model is of it, from 0 to 1, or null where the model doesn't say
     */
    public record Word(String text, double start, double end, Double probability) {
        public Word {
            Objects.requireNonNull(text, "text");
        }
    }
}
