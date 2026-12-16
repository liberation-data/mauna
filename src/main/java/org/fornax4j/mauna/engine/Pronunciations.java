package org.fornax4j.mauna.engine;

import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * How to say words a speech model would otherwise say wrong: each a whole word, matched with its case, and the spelling
 * to give the model in its place. Kokoro guesses a word its lexicon hasn't got from its letters, and says "Mauna" so it is
 * heard as "Mana"; spelled "Mau-na", its first syllable is read as {@code Maui}'s is, and the name is heard right
 * (mauna#27). The text a client sent is what Mauna counts and reports; only what the model is given changes.
 */
public final class Pronunciations {

    /** Mauna's own name, said right by default. */
    public static final Pronunciations DEFAULT = new Pronunciations(Map.of("Mauna", "Mau-na"));

    /** None: every word as the model says it. */
    public static final Pronunciations NONE = new Pronunciations(Map.of());

    private final Map<String, String> spellings;
    /** The words, longest first, so a word that starts another doesn't take its place; null for none. */
    private final Pattern words;

    /**
     * @param spellings each word, a run of letters, digits, {@code '} and {@code -} with a letter in it, and the
     *                  spelling to say it by, which is never blank
     * @throws IllegalArgumentException for a word that isn't one, or a blank spelling
     */
    public Pronunciations(Map<String, String> spellings) {
        Map<String, String> kept = new LinkedHashMap<>();
        spellings.forEach((word, spelling) -> {
            if (word == null || !word.matches("[\\p{L}\\p{N}'-]*\\p{L}[\\p{L}\\p{N}'-]*"))
                throw new IllegalArgumentException("a word to pronounce is letters, digits, ' and -, not \"" + word + "\"");
            if (spelling == null || spelling.isBlank())
                throw new IllegalArgumentException("\"" + word + "\" needs a spelling to say it by");
            kept.put(word, spelling.strip());
        });
        this.spellings = Collections.unmodifiableMap(kept);
        this.words = kept.isEmpty() ? null : Pattern.compile("(?<![\\p{L}\\p{N}])(?:"
                + kept.keySet().stream().sorted(Comparator.comparingInt(String::length).reversed()).map(Pattern::quote)
                        .collect(Collectors.joining("|"))
                + ")(?![\\p{L}\\p{N}])");
    }

    /**
     * From {@code MAUNA_SPEAK_PRONOUNCE}'s form: {@code word=spelling} pairs, comma-separated ({@code Mauna=Mau-na}),
     * or {@code none} for none.
     *
     * @throws IllegalArgumentException for a pair that isn't {@code word=spelling}, or a word given twice
     */
    public static Pronunciations parse(String setting) {
        if (setting.strip().equalsIgnoreCase("none")) return NONE;
        Map<String, String> out = new LinkedHashMap<>();
        for (String pair : setting.split(",")) {
            if (pair.isBlank()) continue;
            int eq = pair.indexOf('=');
            if (eq < 0) throw new IllegalArgumentException("a pronunciation is word=spelling, not \"" + pair.strip() + "\"");
            String word = pair.substring(0, eq).strip();
            if (out.put(word, pair.substring(eq + 1)) != null)
                throw new IllegalArgumentException("\"" + word + "\" is given two pronunciations");
        }
        return new Pronunciations(out);
    }

    /** The words and their spellings, in the order given. */
    public Map<String, String> spellings() { return spellings; }

    /** Whether there are none. */
    public boolean isEmpty() { return spellings.isEmpty(); }

    /** {@code text} with each word given here, whole and with its case, in its spelling. */
    public String apply(String text) {
        if (words == null || text == null || text.isEmpty()) return text;
        return words.matcher(text).replaceAll(m -> Matcher.quoteReplacement(spellings.get(m.group())));
    }

    @Override public boolean equals(Object o) { return o instanceof Pronunciations p && p.spellings.equals(spellings); }

    @Override public int hashCode() { return spellings.hashCode(); }

    /** {@code word=spelling} pairs, as {@link #parse} reads them, or {@code none}. */
    @Override public String toString() {
        return spellings.isEmpty() ? "none"
                : spellings.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining(","));
    }
}
