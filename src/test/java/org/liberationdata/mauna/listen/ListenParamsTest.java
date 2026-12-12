package org.liberationdata.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ListenParamsTest {

    @Test
    void defaults() {
        ListenParams p = ListenParams.of(Map.of());
        assertNull(p.model());
        assertNull(p.language());
        assertFalse(p.punctuate());
        assertFalse(p.detectLanguage());
        assertNull(p.encoding());
        assertEquals(0, p.sampleRate());
        assertEquals(1, p.channels());
    }

    @Test
    void readsWhatConsoleClientsSend() {
        ListenParams p = ListenParams.of(Map.of("model", List.of("nova-3"), "language", List.of("en"),
                "smart_format", List.of("true"), "replace", List.of("tierra:Tierra", "um", " ", "a:b:c"),
                "keyterm", List.of("Kubernetes", ""), "encoding", List.of("LINEAR16"), "sample_rate", List.of("16000"),
                "channels", List.of("2")));
        assertEquals("nova-3", p.model());
        assertEquals("en", p.language());
        assertTrue(p.punctuate());
        assertEquals(List.of(new ListenParams.Replacement("tierra", "Tierra"), new ListenParams.Replacement("um", ""),
                new ListenParams.Replacement("a:b", "c")), p.replacements());
        assertEquals(List.of("Kubernetes"), p.keyterms());
        assertEquals("linear16", p.encoding());
        assertEquals(16000, p.sampleRate());
        assertEquals(2, p.channels());
    }

    @Test
    void keywordsJoinTheKeytermsWithoutTheirIntensifiers() {
        ListenParams p = ListenParams.of(Map.of("keyterm", List.of("Mauna Kea"), "keywords",
                List.of("Hilo:2", "Kona", "um:-5", "uh:0", "ratio:1:3", " : ", "Waimea:1.5")));
        assertEquals(List.of("Mauna Kea", "Hilo", "Kona", "ratio:1", "Waimea"), p.keyterms());
    }

    @Test
    void paragraphsComeFromParagraphsOrSmartFormat() {
        assertTrue(ListenParams.of(Map.of("paragraphs", List.of("true"))).paragraphs());
        assertTrue(ListenParams.of(Map.of("smart_format", List.of("true"))).paragraphs());
        assertFalse(ListenParams.of(Map.of("punctuate", List.of("true"))).paragraphs());
    }

    @Test
    void multiOrDetectMeansNoLanguage() {
        assertNull(ListenParams.of(Map.of("language", List.of("multi"))).language());
        ListenParams p = ListenParams.of(Map.of("language", List.of("en"), "detect_language", List.of("true")));
        assertNull(p.language());
        assertTrue(p.detectLanguage());
    }

    @Test
    void aRegionalLanguageIsItsLanguage() {
        // Deepgram takes en-US and pt-BR; the engines know only en and pt, and would refuse the request.
        assertEquals("en", ListenParams.of(Map.of("language", List.of("en-US"))).language());
        assertEquals("pt", ListenParams.of(Map.of("language", List.of("PT-br"))).language());
    }

    @Test
    void refusesANumberThatIsnt() {
        assertThrows(IllegalArgumentException.class, () -> ListenParams.of(Map.of("sample_rate", List.of("fast"))));
    }

    @Test
    void aWholeNumberWrittenAsAFloatIsReadAsOneAndAFractionIsNot() {
        // Deepgram's Python SDK types sample_rate as a float, so it may send 16000.0.
        assertEquals(16000, ListenParams.of(Map.of("sample_rate", List.of("16000.0"))).sampleRate());
        assertEquals(2, ListenParams.of(Map.of("channels", List.of("2.00"))).channels());
        for (String bad : List.of("16000.5", "1e99", "0x10"))
            assertThrows(IllegalArgumentException.class, () -> ListenParams.of(Map.of("sample_rate", List.of(bad))), bad);
    }

    @Test
    void theEngineGetsEnglishWhenNoLanguageIsSaidUnlessALocalModelIsNamed() {
        assertEquals("en", ListenParams.of(Map.of("model", List.of("nova-3"))).languageFor("whisper"));
        assertEquals("en", ListenParams.of(Map.of()).languageFor("whisper"));
        assertNull(ListenParams.of(Map.of("model", List.of("whisper"))).languageFor("whisper"));
        assertNull(ListenParams.of(Map.of("detect_language", List.of("true"))).languageFor("whisper"));
        assertNull(ListenParams.of(Map.of("language", List.of("multi"))).languageFor("whisper"));
        assertEquals("de", ListenParams.of(Map.of("language", List.of("de"))).languageFor("whisper"));
        assertEquals("fr", ListenParams.of(Map.of("detect_language", List.of("false"), "language", List.of("fr")))
                .languageFor("whisper"));
        // An empty language is none; of two, the first counts, as for every parameter.
        assertEquals("en", ListenParams.of(Map.of("language", List.of(" "))).languageFor("whisper"));
        assertEquals("fr", ListenParams.of(Map.of("language", List.of("fr", "de"))).languageFor("whisper"));
    }
}
