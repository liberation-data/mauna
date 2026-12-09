package org.liberationdata.mauna.listen;

import java.util.List;
import java.util.Locale;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deepgram's text conventions over a model's own text: a {@code word} is lower case without punctuation, a
 * {@code punctuated_word} as the model wrote it, and a transcript without {@code punctuate} is plain lower case.
 */
final class TextFormat {

    /** Punctuation at either end of a word; an apostrophe inside one (don't) stays. */
    private static final Pattern EDGES = Pattern.compile("^[\\p{P}\\p{S}]+|[\\p{P}\\p{S}]+$");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    private TextFormat() {}

    /** A word as Deepgram's {@code word} has it: lower case, no punctuation at its ends. */
    static String plain(String word) {
        return EDGES.matcher(word.strip()).replaceAll("").toLowerCase(Locale.ROOT);
    }

    /** A transcript without punctuation: each word made {@link #plain}, the empty ones dropped. */
    static String plainText(String text) {
        StringBuilder out = new StringBuilder();
        for (String w : SPACES.split(text.strip())) {
            String p = plain(w);
            if (p.isEmpty()) continue;
            if (!out.isEmpty()) out.append(' ');
            out.append(p);
        }
        return out.toString();
    }

    /**
     * The text with each find replaced, whole words only, in order; removals leave no double space. As Deepgram has it,
     * a lower-case find matches any case, and one with capitals matches only that case.
     */
    static String replace(String text, List<ListenParams.Replacement> replacements) {
        return replacer(replacements).apply(text);
    }

    /**
     * The replacements compiled once, for a request that applies them to its transcript and to each of its words:
     * compiling them per word would cost replacements times words.
     */
    static UnaryOperator<String> replacer(List<ListenParams.Replacement> replacements) {
        List<Pattern> patterns = replacements.stream().map(r -> {
            boolean anyCase = r.find().equals(r.find().toLowerCase(Locale.ROOT));
            // A word runs on through an apostrophe between letters, so a find of "can" leaves "can't" alone.
            return Pattern.compile("(?<![\\p{L}\\p{N}]|[\\p{L}\\p{N}]['\u2019])" + Pattern.quote(r.find())
                    + "(?![\\p{L}\\p{N}]|['\u2019][\\p{L}\\p{N}])",
                    anyCase ? Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE : 0);
        }).toList();
        List<String> withs = replacements.stream().map(r -> Matcher.quoteReplacement(r.with())).toList();
        return text -> {
            String out = text;
            for (int i = 0; i < patterns.size(); i++) out = patterns.get(i).matcher(out).replaceAll(withs.get(i));
            return SPACES.matcher(out).replaceAll(" ").strip();
        };
    }
}
