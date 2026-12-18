package org.fornax4j.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.fornax4j.mauna.engine.Transcript;
import org.fornax4j.mauna.engine.Transcript.Word;

/**
 * The finals Whisper large-v3-turbo gave through Mauna's listen socket, streamed in real time with a voice agent's
 * query (endpointing 500, interim results): for noise, and for real one-word answers, which must still be heard.
 */
class StrayWordsTest {

    private static Transcript said(String text, Word... words) { return new Transcript(text, "en", List.of(words)); }

    /** Noise the voice detector let through. */
    static List<Transcript> noise() {
        return List.of(
                // steady voiced hums, about 34 dB over the room, at 160, 110 and 220 Hz
                said("Thank you.", new Word("thank", 0.70, 0.70, 0.185), new Word("you", 0.70, 0.72, 0.977)),
                said("and", new Word("and", 0.48, 1.03, 0.257)),
                said("Thank you.", new Word("thank", 0.48, 0.73, 0.111), new Word("you", 0.73, 0.75, 0.981)),
                // a cough, 24 dB louder than a headset hears one
                said("*Gunshot*", new Word("gunshot", 1.00, 1.68, 0.914)));
    }

    /** One-word answers, spoken by Kokoro's af_heart and am_michael, clean and over room hiss. */
    static List<Transcript> answers() {
        return List.of(
                said("Yes.", new Word("yes", 0.38, 0.78, 0.691)),
                said("Yes.", new Word("yes", 0.34, 0.90, 1.000)),
                said("Okay.", new Word("okay", 0.38, 0.93, 1.000)),
                said("Okay.", new Word("okay", 0.56, 0.72, 0.671)),
                said("Sure.", new Word("sure", 0.36, 0.68, 0.777)),
                said("Sure.", new Word("sure", 0.33, 0.88, 1.000)),
                said("Hi.", new Word("hi", 0.36, 0.81, 0.636)),
                said("Hi.", new Word("hi", 0.33, 0.83, 0.988)),
                said("I.", new Word("i", 0.34, 0.56, 0.927)),
                // over room hiss
                said("Hi.", new Word("hi", 0.36, 1.06, 0.649)),
                said("I...", new Word("i", 0.34, 0.98, 0.611)),
                said("Number", new Word("number", 0.34, 1.12, 0.467)),
                said("Sure.", new Word("sure", 0.36, 1.12, 0.625)));
    }

    @ParameterizedTest
    @MethodSource("noise")
    void noiseIsStray(Transcript t) { assertTrue(StrayWords.stray(t), t.text()); }

    @ParameterizedTest
    @MethodSource("answers")
    void aOneWordAnswerIsHeard(Transcript t) { assertFalse(StrayWords.stray(t), t.text()); }

    @Test
    void oneHeardWordIsEnough() {
        assertFalse(StrayWords.stray(said("Thank you.", new Word("thank", 0.2, 0.2, 0.1),
                new Word("you", 0.2, 0.5, 0.9))));
    }

    @Test
    void aSureWordWithNoTimeUnderItIsNotHeard() {
        assertTrue(StrayWords.stray(said("You", new Word("you", 1.0, 1.02, 0.99))));
    }

    @Test
    void aLongWordTheModelIsUnsureOfIsNotHeard() {
        assertTrue(StrayWords.stray(said("You", new Word("you", 1.0, 1.5, 0.3))));
    }

    @Test
    void textThatIsOnlySoundTagsIsStrayWhateverItsWords() {
        Word sure = new Word("x", 0, 1, 0.99);
        for (String tags : List.of("[Music]", "(coughs)", "*Gunshot*.", "♪", "[BLANK_AUDIO] (silence)", " [Music] "))
            assertTrue(StrayWords.stray(said(tags, sure, sure, sure)), tags);
        assertTrue(StrayWords.stray(new Transcript("(laughs)", "en", List.of())), "with no words too");
        for (String speech : List.of("Yes [Music]", "(coughs) yes", "Yes.", "*", "[]", "Sorry (I mean yes)."))
            assertFalse(StrayWords.stray(said(speech, sure)), speech);
    }

    @Test
    void aLongFinalOfTagsIsJudgedAtOnce() {
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> {
            for (String tag : List.of("(coughs) ", "[Music] ", "*click* ", "♪ ", "♪")) {
                String tags = tag.repeat(5000);
                assertTrue(StrayWords.stray(new Transcript(tags, "en", List.of())), tag);
                assertFalse(StrayWords.stray(new Transcript(tags + "yes", "en", List.of())), tag);
            }
        });
    }

    @Test
    void moreThanTwoWordsOfTextAreSpeechWhateverTheWordsGiven() {
        Word faint = new Word("x", 0, 0, 0.1);
        assertFalse(StrayWords.stray(said("I really don't know.", faint, faint)));
    }

    @Test
    void aShortFinalOverASteadySoundIsStrayHoweverSureItsWords() {
        // a 110 Hz hum: Whisper was sure of it, and the sound changed 1.07 dB a frame
        Transcript and = said("and", new Word("and", 0.63, 1.03, 0.876));
        assertFalse(StrayWords.stray(and), "its words alone pass");
        assertTrue(StrayWords.stray(and, 1.07));
        assertFalse(StrayWords.stray(said("Okay.", new Word("okay", 0.56, 0.72, 0.671)), 4.27), "a spoken answer");
        assertFalse(StrayWords.stray(and, Double.NaN), "sound not known");
        assertFalse(StrayWords.stray(said("and so on", new Word("and", 0.63, 1.03, 0.876)), 0.5), "three words");
    }

    @Test
    void textWithNoWordsIsNotJudgedOnItsSound() {
        assertFalse(StrayWords.stray(new Transcript("Thank you.", "en", List.of()), 0.4), "no words to measure under");
        assertFalse(StrayWords.stray(new Transcript("", "en", List.of()), 0.4), "nothing to send empty");
    }

    @Test
    void theSoundIsMeasuredUnderTheWordsAlone() {
        SoundChange sound = new SoundChange(16000);
        float[] x = new float[32000];
        java.util.Random random = new java.util.Random(1);
        for (int i = 0; i < x.length; i++) {
            x[i] = (float) (0.03 * Math.sin(2 * Math.PI * 110 * i / 16000.0));   // a hum throughout
            if (i >= 16000) x[i] += (float) (0.05 * random.nextGaussian());     // something changing in the second half
        }
        sound.feed(x);
        assertTrue(StrayWords.change(said("and", new Word("and", 0.2, 0.8, 0.9)), sound) < StrayWords.MAX_STEADY_DB);
        assertTrue(StrayWords.change(said("yes", new Word("yes", 1.2, 1.8, 0.9)), sound) > StrayWords.MAX_STEADY_DB);
        assertTrue(Double.isNaN(StrayWords.change(new Transcript("yes", "en", List.of()), sound)));
        assertTrue(Double.isNaN(StrayWords.change(said("yes", new Word("yes", 1.2, 1.8, 0.9)), null)));
    }

    @Test
    void moreThanTwoWordsAreSpeech() {
        Word faint = new Word("x", 0, 0, 0.1);
        assertFalse(StrayWords.stray(said("Thank you so", faint, faint, faint)));
        assertFalse(StrayWords.stray(said("谢谢你", faint, faint, faint)), "a language written without spaces");
    }

    @Test
    void textWithNoWordsCantBeJudgedSoGoesThrough() {
        assertFalse(StrayWords.stray(new Transcript("Thank you.", "en", List.of())));
    }

    @Test
    void aModelThatGivesNoProbabilityIsJudgedOnTimeAlone() {
        assertFalse(StrayWords.stray(said("Yes.", new Word("yes", 0.3, 0.8, null))));
        assertTrue(StrayWords.stray(said("You", new Word("you", 0.3, 0.31, null))));
    }
}
