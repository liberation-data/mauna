package org.fornax4j.mauna.engine;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Words said as spelled here (mauna#27): whole words, with their case, in what the model is given and nothing else. */
class PronunciationsTest {

    @Test
    void mauna_is_said_as_its_spelling_by_default() {
        assertEquals("Mau-na is a voice server. Mau-na's own.", Pronunciations.DEFAULT.apply("Mauna is a voice server. Mauna's own."));
    }

    @Test
    void only_whole_words_with_their_case_are_spelled() {
        Pronunciations p = Pronunciations.DEFAULT;
        assertEquals("Maunakea, mauna, MAUNA, the Mau-na", p.apply("Maunakea, mauna, MAUNA, the Mauna"));
        assertEquals("(Mau-na)", p.apply("(Mauna)"));
        assertEquals("2Mauna", p.apply("2Mauna"));
    }

    @Test
    void a_longer_word_isnt_taken_by_one_it_starts_with() {
        Pronunciations p = Pronunciations.parse("Mau=Mow, Mau-na=Mau-nah");
        assertEquals("Mau-nah and Mow", p.apply("Mau-na and Mau"));
    }

    @Test
    void a_spelling_with_replacement_marks_in_it_is_said_as_it_is() {
        assertEquals("$1 \\x", Pronunciations.parse("Odd=$1 \\x").apply("Odd"));
    }

    @Test
    void parse_reads_pairs_or_none() {
        assertEquals(Map.of("Mauna", "Mau-na", "Kea", "Kay-ah"), Pronunciations.parse(" Mauna = Mau-na ,Kea=Kay-ah,").spellings());
        assertTrue(Pronunciations.parse(" None ").isEmpty());
        assertEquals("Mauna", Pronunciations.NONE.apply("Mauna"));
        assertEquals("Mauna=Mau-na", Pronunciations.DEFAULT.toString());
        assertEquals("none", Pronunciations.NONE.toString());
        assertEquals(Pronunciations.DEFAULT, Pronunciations.parse(Pronunciations.DEFAULT.toString()));
    }

    @Test
    void parse_refuses_what_isnt_a_pair() {
        for (String bad : List.of("Mauna", "=Mau-na", "Mauna=", "Mauna= ", "two words=x", "Mauna=a,Mauna=b", "123=x"))
            assertThrows(IllegalArgumentException.class, () -> Pronunciations.parse(bad), bad);
    }

    @Test
    void the_engines_are_given_the_spelling_and_the_rest_is_theirs() throws Exception {
        FakeVoiceEngines fake = new FakeVoiceEngines(List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
                .speaking(t -> new Audio(new float[240], 24000));
        VoiceEngines e = PronouncingEngines.of(fake, Pronunciations.DEFAULT);
        e.speak("kokoro", "Mauna speaks.", null, 0, 0);
        e.speakStream("kokoro", "And Mauna streams.", null, 0, 0, a -> {}).get();
        assertEquals(List.of("Mau-na speaks.", "And Mau-na streams."),
                fake.calls().stream().filter(c -> c.method().equals("speak")).map(FakeVoiceEngines.Call::input).toList());
        assertEquals(fake.models(), e.models());
        assertSame(fake, PronouncingEngines.of(fake, Pronunciations.NONE), "no pronunciations, no wrapper");
    }

    @Test
    void a_text_its_spellings_would_take_past_what_the_speakers_take_is_said_as_sent() {
        FakeVoiceEngines fake = new FakeVoiceEngines(List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)))
                .speaking(t -> new Audio(new float[240], 24000));
        VoiceEngines e = PronouncingEngines.of(fake, Pronunciations.DEFAULT);
        String many = "Mauna ".repeat(680).strip();   // 4079 characters, 4759 spelled
        e.speak("kokoro", many, null, 0, 0);
        e.speak("kokoro", "Mauna " + "x".repeat(4000), null, 0, 0);
        List<String> given = fake.calls().stream().filter(c -> c.method().equals("speak")).map(c -> (String) c.input()).toList();
        assertEquals(many, given.get(0));
        assertEquals("Mau-na " + "x".repeat(4000), given.get(1), "one spelling more still fits");
    }
}
