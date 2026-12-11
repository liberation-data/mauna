package org.liberationdata.mauna.listen;

import org.liberationdata.mauna.http.Numbers;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The query parameters of a listen request that Mauna acts on, out of those Deepgram's API takes. Others are accepted
 * and ignored, as Deepgram ignores ones it doesn't know.
 *
 * @param model          the model asked for: a local model's id, or a Deepgram name that Mauna maps to its default
 * @param language       the language asked for, without its region ({@code en-US} is {@code en}), or null for none
 *                       ({@code multi} and {@code detect_language} mean detect it); the engine is asked for
 *                       {@link #languageFor}
 * @param detectLanguage whether to say which language was heard ({@code detect_language=true})
 * @param languageUnsaid whether the client gave no {@code language} and didn't ask to detect it: the model's
 *                       default then decides, English for Deepgram's ({@link #languageFor})
 * @param punctuate      whether the transcript keeps the model's punctuation and capitals ({@code punctuate},
 *                       {@code paragraphs} or {@code smart_format}); Deepgram gives plain lower case without them
 * @param paragraphs     whether to add {@code paragraphs} ({@code paragraphs} or {@code smart_format})
 * @param replacements   {@code replace=find:replacement} pairs, in order; a bare {@code find} removes the term
 * @param keyterms       terms to bias recognition toward: each {@code keyterm}, then each of the older
 *                       {@code keywords} without its {@code :intensifier}; not used by whole-clip transcription yet
 * @param encoding       the raw audio's encoding, or null for a container (WAV) that says
 * @param sampleRate     the raw audio's rate, or 0 when not given
 * @param channels       the raw audio's channels (1 unless given)
 */
public record ListenParams(String model, String language, boolean detectLanguage, boolean languageUnsaid,
        boolean punctuate, boolean paragraphs, List<Replacement> replacements, List<String> keyterms, String encoding,
        int sampleRate, int channels) {

    /** One find-and-replace: whole words; a lower-case find matches any case, one with capitals only that case. */
    public record Replacement(String find, String with) {}

    /** The language of Deepgram's models when a client names none, and doesn't ask to detect it. */
    static final String DEEPGRAM_DEFAULT_LANGUAGE = "en";

    public ListenParams {
        replacements = List.copyOf(replacements);
        keyterms = List.copyOf(keyterms);
    }

    /**
     * The language to ask the engine for, once {@code chosen} is the model that answers. A client that says nothing of
     * the language gets English for a Deepgram model's name, or none, as Deepgram gives it: left to detect, the engine
     * can hear English as another language and transcribe it so. A local model named by its id keeps its own default,
     * which is to detect. Otherwise {@link #language}.
     */
    public String languageFor(String chosen) {
        if (!languageUnsaid || ModelChoice.namedLocal(model, chosen)) return language;
        return DEEPGRAM_DEFAULT_LANGUAGE;
    }

    /**
     * From a request's query, each name to its values in order.
     *
     * @throws IllegalArgumentException for a {@code sample_rate} or {@code channels} that isn't a number
     */
    public static ListenParams of(Map<String, List<String>> query) {
        String language = first(query, "language");
        boolean languageSaid = language != null;
        if (language != null && language.equalsIgnoreCase("multi")) language = null;
        // Deepgram takes regional tags (en-US, pt-BR); the engines know languages only, and refuse a tag they don't.
        if (language != null) language = language.split("[-_]", 2)[0].toLowerCase(Locale.ROOT);
        String detect = first(query, "detect_language");
        boolean detectLanguage = detect != null && !detect.equalsIgnoreCase("false");
        if (detectLanguage) language = null;
        boolean languageUnsaid = !languageSaid && !detectLanguage;
        boolean punctuate = flag(query, "punctuate") || flag(query, "smart_format");
        List<Replacement> replacements = query.getOrDefault("replace", List.of()).stream()
                .filter(r -> !r.isBlank())
                .map(r -> {
                    int colon = r.lastIndexOf(':');
                    return colon < 0 ? new Replacement(r.strip(), "")
                            : new Replacement(r.substring(0, colon).strip(), r.substring(colon + 1).strip());
                })
                .filter(r -> !r.find().isEmpty())
                .toList();
        List<String> keyterms = java.util.stream.Stream.concat(
                        query.getOrDefault("keyterm", List.of()).stream(),
                        query.getOrDefault("keywords", List.of()).stream().map(ListenParams::keyword))
                .filter(k -> k != null && !k.isBlank())
                .toList();
        String encoding = first(query, "encoding");
        boolean paragraphs = flag(query, "paragraphs") || flag(query, "smart_format");
        return new ListenParams(first(query, "model"), language, detectLanguage, languageUnsaid, punctuate || paragraphs,
                paragraphs, replacements, keyterms,
                encoding == null ? null : encoding.toLowerCase(Locale.ROOT), number(query, "sample_rate", 0),
                number(query, "channels", 1));
    }

    /**
     * A {@code keywords} entry's term: {@code word:2} is {@code word}. One with an intensifier of zero or less asks for
     * the word to be heard less, which a vocabulary can't do: null, left out.
     */
    private static String keyword(String entry) {
        int colon = entry.lastIndexOf(':');
        if (colon < 0) return entry.strip();
        String suffix = entry.substring(colon + 1).strip();
        if (suffix.isEmpty()) return entry.substring(0, colon).strip();
        try {
            double intensifier = Double.parseDouble(suffix);
            return intensifier > 0 ? entry.substring(0, colon).strip() : null;
        } catch (NumberFormatException e) {
            return entry.strip();   // a colon in the term itself
        }
    }

    private static String first(Map<String, List<String>> query, String name) {
        List<String> values = query.get(name);
        if (values == null || values.isEmpty()) return null;
        String v = values.get(0).strip();
        return v.isEmpty() ? null : v;
    }

    private static boolean flag(Map<String, List<String>> query, String name) {
        String v = first(query, name);
        return v != null && v.equalsIgnoreCase("true");
    }

    private static int number(Map<String, List<String>> query, String name, int otherwise) {
        String v = first(query, name);
        if (v == null) return otherwise;
        try {
            return Numbers.whole(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a whole number, not \"" + v + "\"");
        }
    }
}
