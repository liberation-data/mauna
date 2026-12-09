package org.liberationdata.mauna.listen;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.liberationdata.mauna.engine.Transcript;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes one of Deepgram's {@code alternatives} from a model's words, as Deepgram does (its recorded answers are in
 * the tests' {@code golden/deepgram}):
 * <ul>
 *   <li>each word has a {@code word}, lower case without punctuation, and with {@code punctuate} or
 *       {@code smart_format} a {@code punctuated_word} as the model wrote it; without, none;</li>
 *   <li>{@code replace} works on the words: a find of several words may become one ({@code of course:naturally}) and
 *       one may become several ({@code don't:do not}), sharing the time they had. A lower-case find matches any case,
 *       one with capitals only that case; a word runs on through an apostrophe, so {@code is} leaves {@code isn't};</li>
 *   <li>the transcript is the words, joined;</li>
 *   <li>with {@code smart_format}, {@code paragraphs}: sentences end at {@code . ? !}, and a pause of
 *       {@value #PARAGRAPH_PAUSE_S} s or more between sentences starts a paragraph. Deepgram decides paragraphs with its
 *       own model; a pause is Mauna's nearest plain rule.</li>
 * </ul>
 * Pre-recorded answers are written with it.
 */
final class Alternatives {

    private static final Pattern LEAD = Pattern.compile("^[\\p{P}\\p{S}]+");
    private static final Pattern TRAIL = Pattern.compile("[\\p{P}\\p{S}]+$");
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Pattern SENTENCE_END = Pattern.compile("[.?!][\"'\u201D\u2019)\\]]*$");

    /** The silence between sentences that starts a paragraph. */
    static final double PARAGRAPH_PAUSE_S = 1.0;

    /** A word as the answer will have it. */
    private record Word(String word, String punctuated, double start, double end, double confidence) {}

    private Alternatives() {}

    /**
     * Fills {@code alternative} from a model's text and words. A model that gives text without words gets a transcript
     * made the same way, and no words. Confidence is the mean of the words', each 1.0 where the model gives none.
     */
    static void write(ObjectNode alternative, String text, List<Transcript.Word> modelWords, ListenParams params) {
        boolean timed = !modelWords.isEmpty();
        List<Word> words = new ArrayList<>();
        if (timed) {
            for (Transcript.Word w : modelWords)
                add(words, w.text(), w.start(), w.end(), w.probability() == null ? 1.0 : w.probability());
        } else {
            for (String t : SPACES.split(text.strip())) add(words, t, 0, 0, 1.0);
        }
        words.removeIf(w -> w.word().isEmpty());
        for (ListenParams.Replacement r : params.replacements()) words = replace(words, r, params.punctuate());

        StringBuilder transcript = new StringBuilder();
        for (Word w : words) {
            if (!transcript.isEmpty()) transcript.append(' ');
            transcript.append(params.punctuate() ? w.punctuated() : w.word());
        }
        alternative.put("transcript", transcript.toString());
        double sum = 0;
        for (Word w : words) sum += w.confidence();
        alternative.put("confidence", words.isEmpty() ? 1.0 : sum / words.size());
        if (params.paragraphs() && timed && !words.isEmpty()) paragraphs(alternative.putObject("paragraphs"), words);
        ArrayNode out = alternative.putArray("words");
        if (!timed) return;
        for (Word w : words) {
            ObjectNode o = out.addObject();
            o.put("word", w.word());
            o.put("start", w.start());
            o.put("end", w.end());
            o.put("confidence", w.confidence());
            if (params.punctuate()) o.put("punctuated_word", w.punctuated());
        }
    }

    /** Deepgram's {@code paragraphs}: its transcript, each paragraph a blank line apart, and the sentences. */
    private static void paragraphs(ObjectNode node, List<Word> words) {
        List<List<Word>> sentences = new ArrayList<>();
        List<Word> sentence = new ArrayList<>();
        for (Word w : words) {
            sentence.add(w);
            if (SENTENCE_END.matcher(w.punctuated()).find()) {
                sentences.add(sentence);
                sentence = new ArrayList<>();
            }
        }
        if (!sentence.isEmpty()) sentences.add(sentence);
        List<List<List<Word>>> paragraphs = new ArrayList<>();
        for (List<Word> s : sentences) {
            if (paragraphs.isEmpty() || s.getFirst().start() - paragraphs.getLast().getLast().getLast().end()
                    >= PARAGRAPH_PAUSE_S) paragraphs.add(new ArrayList<>());
            paragraphs.getLast().add(s);
        }
        StringBuilder transcript = new StringBuilder();
        ArrayNode out = node.putArray("paragraphs");
        for (List<List<Word>> paragraph : paragraphs) {
            ObjectNode p = out.addObject();
            ArrayNode ss = p.putArray("sentences");
            int count = 0;
            transcript.append('\n');
            for (int i = 0; i < paragraph.size(); i++) {
                List<Word> s = paragraph.get(i);
                String text = String.join(" ", s.stream().map(Word::punctuated).toList());
                ObjectNode o = ss.addObject();
                o.put("text", text);
                o.put("start", s.getFirst().start());
                o.put("end", s.getLast().end());
                count += s.size();
                transcript.append(i == 0 ? "" : " ").append(text);
            }
            transcript.append('\n');
            p.put("num_words", count);
            p.put("start", paragraph.getFirst().getFirst().start());
            p.put("end", paragraph.getLast().getLast().end());
        }
        node.put("transcript", transcript.toString().stripTrailing());
    }

    /**
     * Adds a model's word; punctuation on its own joins the word before it, or, before the first word (an opening
     * quote), leads it. Until that word comes it waits as a word with no text, which {@link #write} drops if none does.
     */
    private static void add(List<Word> words, String text, double start, double end, double confidence) {
        String t = text.strip();
        if (t.isEmpty()) return;
        String plain = plain(t);
        Word last = words.isEmpty() ? null : words.getLast();
        if (last != null && last.word().isEmpty()) {
            words.removeLast();
            words.add(new Word(plain, last.punctuated() + t, start, end, confidence));
        } else if (plain.isEmpty() && last != null) {
            words.removeLast();
            words.add(new Word(last.word(), last.punctuated() + t, last.start(), last.end(), last.confidence()));
        } else {
            words.add(new Word(plain, t, start, end, confidence));
        }
    }

    /** Lower case, without punctuation at either end; an apostrophe inside (don't) stays. */
    static String plain(String word) {
        return TRAIL.matcher(LEAD.matcher(word.strip()).replaceAll("")).replaceAll("").toLowerCase(Locale.ROOT);
    }

    /** The words with each run matching {@code r}'s find replaced by its words, in order, left to right. */
    private static List<Word> replace(List<Word> words, ListenParams.Replacement r, boolean punctuate) {
        String[] find = SPACES.split(r.find().strip());
        String with = r.with().strip();
        String[] withWords = with.isEmpty() ? new String[0] : SPACES.split(with);
        boolean anyCase = r.find().equals(r.find().toLowerCase(Locale.ROOT));
        List<Word> out = new ArrayList<>(words.size());
        int i = 0;
        while (i < words.size()) {
            if (!matches(words, i, find, anyCase, punctuate)) {
                out.add(words.get(i++));
                continue;
            }
            Word first = words.get(i), last = words.get(i + find.length - 1);
            double confidence = 0;
            for (int j = i; j < i + find.length; j++) confidence += words.get(j).confidence();
            confidence /= find.length;
            String lead = edge(LEAD, first.punctuated()), trail = edge(TRAIL, last.punctuated());
            // Punctuation on its own in the replacement joins its words, as a model's does, so none is lost.
            List<String> parts = new ArrayList<>();
            String pending = "";
            for (String p : withWords) {
                if (!plain(p).isEmpty()) {
                    parts.add(pending + p);
                    pending = "";
                } else if (parts.isEmpty()) pending += p;
                else parts.add(parts.removeLast() + p);
            }
            // A word removed (um:) or made punctuation leaves its punctuation on the word before: "yes um." stays a
            // sentence.
            if (parts.isEmpty() && !(pending + trail).isEmpty() && !out.isEmpty()) {
                Word before = out.removeLast();
                out.add(new Word(before.word(), before.punctuated() + pending + trail, before.start(), before.end(),
                        before.confidence()));
            }
            double step = (last.end() - first.start()) / Math.max(1, parts.size());
            for (int k = 0; k < parts.size(); k++) {
                String punctuated = (k == 0 ? lead : "") + parts.get(k) + (k == parts.size() - 1 ? trail : "");
                double start = first.start() + k * step;
                double end = k == parts.size() - 1 ? last.end() : start + step;
                out.add(new Word(plain(parts.get(k)), punctuated, start, end, confidence));
            }
            i += find.length;
        }
        return out;
    }

    /** Whether the words from {@code at} are the find's: their text without edge punctuation, as shown. */
    private static boolean matches(List<Word> words, int at, String[] find, boolean anyCase, boolean punctuate) {
        if (at + find.length > words.size()) return false;
        for (int j = 0; j < find.length; j++) {
            Word w = words.get(at + j);
            String shown = punctuate ? TRAIL.matcher(LEAD.matcher(w.punctuated()).replaceAll("")).replaceAll("")
                    : w.word();
            if (anyCase ? !shown.equalsIgnoreCase(find[j]) : !shown.equals(find[j])) return false;
        }
        return true;
    }

    private static String edge(Pattern p, String s) {
        Matcher m = p.matcher(s);
        return m.find() ? m.group() : "";
    }
}
