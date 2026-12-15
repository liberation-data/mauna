package org.fornax4j.mauna.golden;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.socket.Sink;
import tools.jackson.databind.JsonNode;

/**
 * Recorded answers and socket messages, and the shape of a JSON message. The recordings are kept outside this
 * repository: {@code MAUNA_RECORDED_FIXTURES} names their folder, which holds {@code golden/deepgram}. The tests that
 * compare with them are {@code @EnabledIf(Golden.PRESENT)}, so they skip without it.
 */
public final class Golden {

    private Golden() {}

    /** The environment variable naming the recordings' folder. */
    public static final String VARIABLE = "MAUNA_RECORDED_FIXTURES";

    /** For {@code @EnabledIf}: whether the recordings are here. */
    public static final String PRESENT = "org.fornax4j.mauna.golden.Golden#present";

    /** Whether {@link #VARIABLE} names a folder holding the recordings. */
    public static boolean present() {
        Path dir = folder();
        return dir != null && Files.isRegularFile(dir.resolve("requests.txt"));
    }

    /** {@code golden/deepgram} in the folder {@link #VARIABLE} names, or null where it names none. */
    private static Path folder() {
        String dir = System.getenv(VARIABLE);
        return dir == null || dir.isBlank() ? null : Path.of(dir, "golden", "deepgram");
    }

    /**
     * Every field's path, arrays as {@code []}, and the keys of an object keyed by model UUID as {@code *}: shapes
     * compare and values don't.
     */
    public static Set<String> paths(JsonNode node) { return paths(node, ""); }

    private static Set<String> paths(JsonNode node, String at) {
        Set<String> out = new TreeSet<>();
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                String key = at.endsWith("model_info") && e.getValue().isObject() && e.getValue().has("name")
                        && !e.getKey().equals("name") ? "*" : e.getKey();
                String p = at.isEmpty() ? key : at + "." + key;
                out.add(p);
                out.addAll(paths(e.getValue(), p));
            }
        } else if (node.isArray()) {
            for (JsonNode e : node) out.addAll(paths(e, at + "[]"));
        }
        return out;
    }

    /**
     * How {@code message} differs from {@code fields}, its kind's fields from {@link #shapes}: those it lacks, marked
     * {@code -}, and those it has besides, marked {@code +}. Fields within an empty list aren't lacking where
     * Deepgram's own messages have that list empty too, as a result with no words has no word's fields; anywhere
     * else, such as an empty list of alternatives, they are.
     */
    public static Set<String> differences(JsonNode message, Set<String> fields) {
        Set<String> has = paths(message), empty = new TreeSet<>();
        emptyLists(message, "", empty);
        Set<String> out = new TreeSet<>();
        for (String f : fields) {
            if (f.endsWith("[]") || has.contains(f)) continue;   // a list that may be empty is a mark, not a field
            if (empty.stream().noneMatch(e -> f.startsWith(e + "[]") && fields.contains(e + "[]"))) out.add("-" + f);
        }
        for (String f : has) if (!fields.contains(f)) out.add("+" + f);
        return out;
    }

    private static void emptyLists(JsonNode node, String at, Set<String> out) {
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> e : node.properties())
                emptyLists(e.getValue(), at.isEmpty() ? e.getKey() : at + "." + e.getKey(), out);
        } else if (node.isArray()) {
            if (node.isEmpty()) out.add(at);
            for (JsonNode e : node) emptyLists(e, at + "[]", out);
        }
    }

    /** A recorded file under {@code golden/deepgram}, as text. */
    public static String read(String file) {
        Path dir = folder();
        if (dir == null) throw new IllegalStateException(VARIABLE + " isn't set: the test should be @EnabledIf(Golden.PRESENT)");
        try {
            return Files.readString(dir.resolve(file), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The messages Deepgram sent on a socket, recorded in {@code streams/<name>.jsonl}, in order. */
    public static List<JsonNode> messages(String name) {
        return read("streams/" + name + ".jsonl").lines().map(l -> Reply.JSON.readTree(l)).toList();
    }

    /**
     * For each type of message, the paths of its fields across every one of that type sent, and each list some of them
     * sent empty, marked as its path and {@code []}: a path ending so is never a field's.
     */
    public static Map<String, Set<String>> shapes(List<JsonNode> messages) {
        Map<String, Set<String>> out = new TreeMap<>();
        for (JsonNode m : messages) {
            if (!m.has("type")) continue;
            Set<String> shape = out.computeIfAbsent(m.get("type").asString(), k -> new TreeSet<>());
            shape.addAll(paths(m));
            Set<String> empty = new TreeSet<>();
            emptyLists(m, "", empty);
            for (String e : empty) shape.add(e + "[]");
        }
        return out;
    }

    /** A socket that keeps the JSON messages a session sends, and drops its audio: what's compared with Deepgram's. */
    public static final class Recorder implements Sink {
        /** The messages sent, in order. */
        public final List<JsonNode> sent = new ArrayList<>();

        @Override public void text(String json) { sent.add(Reply.JSON.readTree(json)); }
        @Override public CompletableFuture<Void> binary(ByteBuffer data) { return CompletableFuture.completedFuture(null); }
        @Override public void close(int code, String reason) {}
    }

    /**
     * Asserts Mauna {@code sent} the kinds of message Deepgram did, its {@code shapes}, and each message with its
     * kind's fields, no fewer and no more.
     */
    public static void assertSameFields(Map<String, Set<String>> deepgram, List<JsonNode> sent) {
        assertEquals(deepgram.keySet(), shapes(sent).keySet(), "the kinds of message");
        for (JsonNode m : sent) {
            String type = m.get("type").asString();
            assertEquals(Set.of(), differences(m, deepgram.get(type)), type + ": " + m);
        }
    }
}
