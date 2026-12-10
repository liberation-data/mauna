package org.liberationdata.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.engine.Transcript;
import org.liberationdata.mauna.http.Reply;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Cases the recorded Deepgram answers ({@link GoldenTest}) don't reach. */
class AlternativesTest {

    private static ListenParams params(boolean punctuate, String... replacements) {
        List<ListenParams.Replacement> r = new ArrayList<>();
        for (int i = 0; i < replacements.length; i += 2) r.add(new ListenParams.Replacement(replacements[i], replacements[i + 1]));
        return new ListenParams(null, null, false, true, punctuate, false, r, List.of(), null, 0, 1);
    }

    /** A model's text with no words: one word a second. */
    private static JsonNode timed(String text, ListenParams params) {
        List<Transcript.Word> words = new ArrayList<>();
        int t = 0;
        for (String w : text.split(" ")) words.add(new Transcript.Word(w, t, ++t, null));
        ObjectNode alt = Reply.JSON.createObjectNode();
        Alternatives.write(alt, text, words, params);
        return alt;
    }

    private static String transcript(String text, ListenParams params) {
        ObjectNode alt = Reply.JSON.createObjectNode();
        Alternatives.write(alt, text, List.of(), params);
        assertEquals(0, alt.get("words").size());
        return alt.get("transcript").asString();
    }

    @Test
    void plainWordsAreLowerCaseWithoutEdgePunctuation() {
        assertEquals("hello", Alternatives.plain("Hello,"));
        assertEquals("don't", Alternatives.plain("\"Don't!\""));
        assertEquals("", Alternatives.plain("—"));
    }

    @Test
    void withoutPunctuateTheTranscriptIsPlainWords() {
        assertEquals("hello world it's me", transcript("  Hello, world! It's me. ", params(false)));
        assertEquals("Hello, world! It's me.", transcript("  Hello, world! It's me. ", params(true)));
    }

    @Test
    void punctuationOnItsOwnJoinsTheWordBefore() {
        JsonNode alt = timed("Hello , world .", params(true));
        assertEquals("Hello, world.", alt.get("transcript").asString());
        assertEquals(2, alt.get("words").size());
        assertEquals("world.", alt.get("words").get(1).get("punctuated_word").asString());
    }

    @Test
    void replacesWholeWordsCaseAsideAndRemovesEmptyOnes() {
        assertEquals("Tierra is Tierra, not tierras. NYC.", transcript("tierra is um TIERRA, not tierras. New York.",
                params(true, "tierra", "Tierra", "um", "", "new york", "NYC")));
    }

    @Test
    void aCapitalisedFindMatchesOnlyCapitalisedWords() {
        assertEquals("apple Pear", transcript("apple Apple", params(true, "Apple", "Pear")));
    }

    @Test
    void replacementTextIsLiteral() {
        assertEquals("$1 \\x", transcript("a b", params(true, "a", "$1", "b", "\\x")));
    }

    @Test
    void aWordWithAnApostropheIsOneWord() {
        assertEquals("I can't, you could, don’t 'could'",
                transcript("I can't, you can, don’t 'can'", params(true, "can", "could", "t", "x", "don", "Don")));
    }

    @Test
    void aLongPauseBetweenSentencesStartsAParagraph() {
        List<Transcript.Word> words = List.of(new Transcript.Word("Hi.", 0, 0.5, null),
                new Transcript.Word("There?", 0.6, 1, null), new Transcript.Word("Later", 2.5, 3, null),
                new Transcript.Word("on", 3, 3.2, null));
        ObjectNode alt = Reply.JSON.createObjectNode();
        Alternatives.write(alt, "", words, new ListenParams(null, null, false, true, true, true, List.of(), List.of(), null, 0, 1));
        JsonNode p = alt.get("paragraphs");
        assertEquals("\nHi. There?\n\nLater on", p.get("transcript").asString());
        assertEquals(2, p.get("paragraphs").size());
        assertEquals(2, p.get("paragraphs").get(0).get("sentences").size());
        assertEquals(2, p.get("paragraphs").get(1).get("num_words").asInt());
        assertEquals(3.2, p.get("paragraphs").get(1).get("end").asDouble(), 1e-9);
        assertFalse(timed("Hi.", params(true)).has("paragraphs"));
    }

    @Test
    void aWordRemovedLeavesItsPunctuation() {
        assertEquals("Yes. No", transcript("Yes um. No", params(true, "um", "")));
    }

    @Test
    void aWordReplacedByNothingLeavesNoWord() {
        JsonNode alt = timed("um hello", params(false, "um", ""));
        assertEquals("hello", alt.get("transcript").asString());
        assertEquals(1, alt.get("words").size());
        assertFalse(alt.get("words").get(0).has("punctuated_word"));
    }

    @Test
    void punctuationBeforeTheFirstWordLeadsIt() {
        JsonNode alt = timed("\u201C \u2014 Hello world", params(true));
        assertEquals("\u201C\u2014Hello world", alt.get("transcript").asString());
        assertEquals(2, alt.get("words").size());
        assertEquals("hello", alt.get("words").get(0).get("word").asString());
        assertEquals(2.0, alt.get("words").get(0).get("start").asDouble(), 1e-9);
        assertEquals("", timed("\u2014 .", params(true)).get("transcript").asString());
    }

    @Test
    void punctuationInAReplacementJoinsItsWord() {
        JsonNode alt = timed("hello there", params(true, "hello", "hi !"));
        assertEquals("hi! there", alt.get("transcript").asString());
        assertEquals(1.0, alt.get("words").get(0).get("end").asDouble(), 1e-9);
        assertEquals("well\u2014 yes", timed("well um yes", params(true, "um", "\u2014")).get("transcript").asString());
        assertEquals("\u201Chi there", timed("hello there", params(true, "hello", "\u201C hi")).get("transcript")
                .asString());
    }
}
