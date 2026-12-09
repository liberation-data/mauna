package org.liberationdata.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.liberationdata.mauna.audio.Wavs;
import org.liberationdata.mauna.engine.FakeVoiceEngines;
import org.liberationdata.mauna.engine.Transcript;
import org.liberationdata.mauna.engine.VoiceModel;
import org.liberationdata.mauna.http.Reply;
import org.liberationdata.mauna.stats.Stats;
import tools.jackson.databind.JsonNode;

/**
 * Mauna against Deepgram's own answers, recorded by {@code scripts/record-golden.sh} for the requests in
 * {@code golden/deepgram/requests.txt}. The model's words are Deepgram's punctuated ones, so what's compared is what
 * Mauna makes of them for each request: the transcript, every word and its timing, and the answer's shape.
 */
class GoldenTest {

    private static final String DIR = "/golden/deepgram/";
    /** Fields of Deepgram's answer Mauna doesn't give, and why. */
    private static final Set<String> NOT_GIVEN = Set.of(
            "results.channels[].language_confidence");   // the engines say which language, not how sure

    static Stream<String> requests() throws IOException {
        List<String> names = new ArrayList<>();
        for (String line : read("requests.txt").split("\n"))
            if (!line.isBlank() && !line.startsWith("#")) names.add(line.substring(0, line.indexOf('|')));
        return names.stream();
    }

    @ParameterizedTest
    @MethodSource("requests")
    void answersAsDeepgramDoes(String name) throws IOException {
        JsonNode deepgram = Reply.JSON.readTree(read(name + ".json"));
        JsonNode model = Reply.JSON.readTree(read("punctuate.json")).at("/results/channels/0/alternatives/0");
        List<Transcript.Word> words = new ArrayList<>();
        for (JsonNode w : model.get("words"))
            words.add(new Transcript.Word(w.get("punctuated_word").asString(), w.get("start").asDouble(),
                    w.get("end").asDouble(), w.get("confidence").asDouble()));
        FakeVoiceEngines engines = new FakeVoiceEngines(
                List.of(new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)))
                .transcribing(s -> new Transcript(model.get("transcript").asString(), "en", words));
        Prerecorded prerecorded = new Prerecorded(engines, null, InstantSource.fixed(Instant.EPOCH), new Stats());

        JsonNode mauna = Reply.JSON.readTree(prerecorded.handle(query(name), "audio/wav",
                Wavs.pcm16(16000, 1, new float[16000])).json());

        JsonNode d = deepgram.at("/results/channels/0/alternatives/0"), m = mauna.at("/results/channels/0/alternatives/0");
        assertEquals(d.get("transcript").asString(), m.get("transcript").asString(), name);
        assertEquals(d.get("words").size(), m.get("words").size(), name + ": words");
        for (int i = 0; i < d.get("words").size(); i++) {
            JsonNode dw = d.get("words").get(i), mw = m.get("words").get(i);
            String at = name + ": word " + i;
            assertEquals(dw.get("word").asString(), mw.get("word").asString(), at);
            assertEquals(dw.path("punctuated_word").asString(null), mw.path("punctuated_word").asString(null), at);
            assertEquals(dw.get("start").asDouble(), mw.get("start").asDouble(), 0.002, at);
            assertEquals(dw.get("end").asDouble(), mw.get("end").asDouble(), 0.002, at);
        }
        // Sentences as Deepgram's; where its paragraphs break is its model's call, so only their shape compares.
        assertEquals(sentences(d), sentences(m), name + ": sentences");
        assertEquals(flat(d), flat(m), name + ": paragraphs' transcript");
        Set<String> expected = paths(deepgram, "");
        expected.removeAll(NOT_GIVEN);
        assertEquals(expected, paths(mauna, ""), name + ": the answer's fields");
    }

    private static List<String> sentences(JsonNode alternative) {
        List<String> out = new ArrayList<>();
        for (JsonNode p : alternative.path("paragraphs").path("paragraphs"))
            for (JsonNode s : p.get("sentences"))
                out.add(String.format("%.2f-%.2f %s", s.get("start").asDouble(), s.get("end").asDouble(),
                        s.get("text").asString()));
        return out;
    }

    /** The paragraphs' transcript and word count, paragraph breaks aside. */
    private static String flat(JsonNode alternative) {
        JsonNode paragraphs = alternative.path("paragraphs");
        int words = 0;
        for (JsonNode p : paragraphs.path("paragraphs")) words += p.get("num_words").asInt();
        return words + " " + paragraphs.path("transcript").asString("").replace("\n\n", " ");
    }

    private static Map<String, List<String>> query(String name) throws IOException {
        for (String line : read("requests.txt").split("\n")) {
            if (!line.startsWith(name + "|")) continue;
            Map<String, List<String>> q = new LinkedHashMap<>();
            for (String pair : line.substring(name.length() + 1).split("&")) {
                int eq = pair.indexOf('=');
                q.computeIfAbsent(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8), k -> new ArrayList<>())
                        .add(URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
            return q;
        }
        throw new IllegalArgumentException(name);
    }

    /** Every field's path, arrays as {@code []} and model ids as {@code *}, so shapes compare and values don't. */
    private static Set<String> paths(JsonNode node, String at) {
        Set<String> out = new TreeSet<>();
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                String key = at.equals("metadata.model_info") ? "*" : e.getKey();
                String p = at.isEmpty() ? key : at + "." + key;
                out.add(p);
                out.addAll(paths(e.getValue(), p));
            }
        } else if (node.isArray()) {
            for (JsonNode e : node) out.addAll(paths(e, at + "[]"));
        }
        return out;
    }

    private static String read(String file) throws IOException {
        try (InputStream in = GoldenTest.class.getResourceAsStream(DIR + file)) {
            if (in == null) throw new IOException("no " + DIR + file);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
