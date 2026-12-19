package org.fornax4j.mauna.listen;

import java.util.List;
import java.util.regex.Pattern;
import org.fornax4j.mauna.engine.Transcript;

/**
 * Tells a final with no speech behind it: the one or two words Whisper writes for a breath, a click, a hum or a quiet
 * room ("You", "Thank you.", "I"), from a stretch of audio its voice detector let through. A live stream sends such a
 * final as an empty one ({@link StreamDriver}), so a voice agent doesn't answer a word nobody said.
 *
 * <p>The rule is the word evidence the model gives with its text. A short final (at most {@link #MAX_WORDS} words) is
 * stray when none of its words was heard: a word is heard when the model is at least {@link #MIN_PROBABILITY} sure of
 * it and its audio lasts at least {@link #MIN_SECONDS}. Whisper's words for noise come with a low probability or with
 * almost no time under them, or both; a real one-word answer has both. Measured with Whisper large-v3-turbo through
 * Mauna's listen socket, hums gave "Thank you." (thank at 0.11 and 0.19, you at 0.98 over 20 ms or less) and "and" (at
 * 0.26); spoken "Yes.", "Okay.", "Sure.", "Hi." and "I.", clean and over room hiss, gave one word at 0.61 or more over
 * 160 ms or more, and a "No." it heard as "Number" at 0.47.
 *
 * <p>A steady tone (a fan, a fridge, mains hum) can give a word the model is sure of over plenty of time ("and" at 0.88
 * over 400 ms, for a 110 Hz hum), so a short final whose sound hardly changes under its words ({@link SoundChange}: a
 * median change of less than {@link #MAX_STEADY_DB} from one 20 ms frame to the next, from its first word's start to
 * its last word's end) is stray too, whatever its words. Measured there: hums 1.3 dB or less; one-word answers 4.0 dB
 * or more, 3.5 dB or more over a hum as loud as the voice, and 2.7 dB or more under one 6 dB louder. It is measured
 * under the words, not over the whole final, whose stretch also holds the room around them: a hum there would make
 * any speech in it look steady.
 *
 * <p>Whisper also writes a sound it hears as a tag ("*Gunshot*" for a loud cough, "[Music]", "(coughs)"): a final that
 * is only such tags is stray too, whatever its words.
 *
 * <p>A final of more words is never stray, nor one whose model gives no words (text alone, as Qwen3-ASR's), which
 * this can't judge, unless it is only tags.
 */
final class StrayWords {

    /** Finals of more words than this are taken as speech: noise gives Whisper one or two. */
    static final int MAX_WORDS = 2;
    /** How sure the model must be of a word for it to count as heard. */
    static final double MIN_PROBABILITY = 0.35;
    /** How long a word's audio must last for it to count as heard. */
    static final double MIN_SECONDS = 0.1;
    /** A short final's sound changing less than this, in dB from frame to frame, is a steady tone, not speech. */
    static final double MAX_STEADY_DB = 2.0;

    /**
     * Text that is only sound tags: each in asterisks, brackets or parentheses, or music signs. Possessive throughout,
     * so a long final of tags is matched in one pass, without backtracking or a stack frame per tag.
     */
    private static final Pattern TAGS =
            Pattern.compile("(?:\\s*+(?:\\*[^*]++\\*|\\[[^\\]]++]|\\([^)]++\\)|[♪♫])[.!]?+)++\\s*+");

    private StrayWords() {}

    /** As {@link #stray(Transcript, double)}, with nothing known of its sound. */
    static boolean stray(Transcript transcript) { return stray(transcript, Double.NaN); }

    /**
     * Whether {@code transcript} is only sound tags, or a short one (at most {@link #MAX_WORDS} words, in its words and
     * in its text) whose sound was steady or none of whose words was heard.
     *
     * @param change how much its sound changed under its words ({@link #change}), or NaN where that isn't known
     */
    static boolean stray(Transcript transcript, double change) {
        String text = transcript.text().strip();
        if (text.isEmpty()) return false;
        if (TAGS.matcher(text).matches()) return true;
        List<Transcript.Word> words = transcript.words();
        // The text is what the client gets: more words in it than the model timed are speech it can't judge.
        if (words.size() > MAX_WORDS || text.split("\\s+").length > MAX_WORDS) return false;
        if (words.isEmpty()) return false;
        if (change < MAX_STEADY_DB) return true;   // false for NaN
        for (Transcript.Word w : words) if (heard(w)) return false;
        return true;
    }

    /**
     * How much the sound changed under {@code transcript}'s words, from the first's start to the last's end; NaN with no
     * words, or no sound to ask.
     */
    static double change(Transcript transcript, SoundChange sound) {
        List<Transcript.Word> words = transcript.words();
        if (sound == null || words.isEmpty()) return Double.NaN;
        return sound.change(words.getFirst().start(), words.getLast().end());
    }

    /** Sure enough of, where the model says how sure, and long enough. */
    static boolean heard(Transcript.Word word) {
        return (word.probability() == null || word.probability() >= MIN_PROBABILITY)
                && word.end() - word.start() >= MIN_SECONDS;
    }
}
