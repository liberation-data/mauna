package org.liberationdata.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class TextFormatTest {

    @Test
    void plainWordsAreLowerCaseWithoutEdgePunctuation() {
        assertEquals("hello", TextFormat.plain("Hello,"));
        assertEquals("don't", TextFormat.plain("\"Don't!\""));
        assertEquals("", TextFormat.plain("—"));
    }

    @Test
    void plainTextDropsPunctuation() {
        assertEquals("hello world it's me", TextFormat.plainText("  Hello, world! — It's me. "));
    }

    @Test
    void replacesWholeWordsCaseAside() {
        List<ListenParams.Replacement> r = List.of(new ListenParams.Replacement("tierra", "Tierra"),
                new ListenParams.Replacement("um", ""), new ListenParams.Replacement("new york", "NYC"));
        assertEquals("Tierra is Tierra, not tierras. NYC.", TextFormat.replace("tierra is um TIERRA, not tierras. New York.", r));
    }

    @Test
    void aCapitalisedFindMatchesOnlyCapitalisedWords() {
        // Deepgram's rule: a lower-case find matches any case, a capitalised one only that case.
        assertEquals("apple Pear",
                TextFormat.replace("apple Apple", List.of(new ListenParams.Replacement("Apple", "Pear"))));
    }

    @Test
    void replacementTextIsLiteral() {
        assertEquals("$1 \\x", TextFormat.replace("a b", List.of(new ListenParams.Replacement("a", "$1"),
                new ListenParams.Replacement("b", "\\x"))));
    }

    @Test
    void aWordWithAnApostropheIsOneWord() {
        List<ListenParams.Replacement> r = List.of(new ListenParams.Replacement("can", "could"),
                new ListenParams.Replacement("t", "x"), new ListenParams.Replacement("don", "Don"));
        assertEquals("I can't, you could, don\u2019t 'could'",
                TextFormat.replace("I can't, you can, don\u2019t 'can'", r));
    }
}
