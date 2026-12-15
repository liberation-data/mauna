package org.fornax4j.mauna.listen;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.fornax4j.mauna.engine.Voice;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.http.Reply;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A model as Deepgram's answers describe one: by a UUID, with its name, version and architecture. Mauna's models have
 * names, not UUIDs, so each name's UUID is derived from it and stays the same from one answer to the next.
 */
public final class ModelInfo {

    /**
     * A Kokoro-style voice id: a letter for the language and {@code f} or {@code m} for the gender ({@code af},
     * {@code bm}), then the voice's own name in lower case, its words parted by {@code _}. Only ids of this shape are
     * made readable; any other has no display name, as nothing else says where its name starts: a Piper
     * {@code en_US-lessac-medium} is not one.
     */
    private static final Pattern KOKORO_ID = Pattern.compile("[a-z][fm]_([a-z][a-z0-9]*(?:_[a-z0-9]+)*)");

    /**
     * The accent Deepgram's {@code metadata.accent} names for a language tag, lower-cased. Only English, whose regional
     * tags each name one accent as Deepgram's own voices word it; another language's region says less of how a voice
     * sounds, so those voices have no accent rather than a guessed one.
     */
    private static final Map<String, String> ACCENTS = Map.of(
            "en-us", "American", "en-gb", "British", "en-au", "Australian", "en-in", "Indian");

    private ModelInfo() {}

    /** The model's UUID: the same for the same name. */
    public static String uuid(String model) {
        return UUID.nameUUIDFromBytes(model.getBytes(StandardCharsets.UTF_8)).toString();
    }

    /** Its name, version and architecture, into {@code info}: a {@code model_info} object, or the entry under a UUID. */
    static void describe(ObjectNode info, String model) {
        info.put("name", model);
        info.put("version", "");
        info.put("arch", "fornax4j");
    }

    /** The {@code models} list and the {@code model_info} keyed by UUID, as a {@code metadata} object has them. */
    static void list(ObjectNode metadata, String model) {
        String uuid = uuid(model);
        metadata.putArray("models").add(uuid);
        describe(metadata.putObject("model_info").putObject(uuid), model);
    }

    /**
     * {@code GET /v1/models}, as Deepgram's: {@code stt} for the models that transcribe, {@code tts} for each voice of
     * the models that speak, by the names a client asks for them by ({@code canonical_name}). A voice's {@code name}
     * is its id, as Deepgram's are ({@code thalia}); its {@code metadata.display_name} is the readable name its id says
     * ({@link #readableName}), as Deepgram gives one for some voices, and its {@code metadata.accent} what its
     * language says ({@link #accent}). The metadata keys are in Deepgram's order, then Mauna's own {@code loaded}
     * ({@link #loaded}). Only what Mauna knows is listed;
     * Deepgram's other fields (version, uuid, age and the like) are optional, so they are left out rather than made
     * up.
     */
    public static ObjectNode listing(List<VoiceModel> models) {
        ObjectNode out = Reply.JSON.createObjectNode();
        ArrayNode stt = out.putArray("stt");
        ArrayNode tts = out.putArray("tts");
        for (VoiceModel m : models) {
            if (m.kinds().contains(VoiceModel.Kind.TRANSCRIPTION))
                loaded(entry(stt, m.id(), m.id(), m.id()).putObject("metadata"), m);
            if (!m.kinds().contains(VoiceModel.Kind.SPEECH)) continue;
            // A model that doesn't say its voices is asked for by its id, for its default voice.
            if (m.voices().isEmpty()) loaded(entry(tts, m.id(), m.id(), m.id()).putObject("metadata"), m);
            for (Voice v : m.voices()) {
                ObjectNode e = entry(tts, v.id(), ModelChoice.voiceId(m, v), m.id());
                if (v.language() != null) e.putArray("languages").add(v.language());
                String accent = accent(v.language());
                String displayName = readableName(v.id());
                String tag = "female".equals(v.gender()) ? "feminine" : "male".equals(v.gender()) ? "masculine" : null;
                ObjectNode metadata = e.putObject("metadata");
                if (accent != null) metadata.put("accent", accent);
                if (displayName != null) metadata.put("display_name", displayName);
                if (tag != null) metadata.putArray("tags").add(tag);
                loaded(metadata, m);
            }
        }
        return out;
    }

    /**
     * Mauna's own {@code metadata.loaded}, after Deepgram's keys: whether the model is in memory now. Where the server
     * loads models only when told to, a call to one not loaded is refused until it is, so a client can leave those out
     * or say so; elsewhere a call loads it first, and takes longer.
     */
    private static void loaded(ObjectNode metadata, VoiceModel m) { metadata.put("loaded", m.loaded()); }

    /**
     * The name a voice picker shows for a voice: a Kokoro-style id's own name, each word capitalised ({@code af_heart}
     * is {@code Heart}, {@code em_santa_claus} {@code Santa Claus}), so that a list of voices doesn't read as a list of
     * codes; null for any other id. The model says no more of a voice's name than its id.
     */
    static String readableName(String voiceId) {
        Matcher k = KOKORO_ID.matcher(voiceId);
        if (!k.matches()) return null;
        StringBuilder name = new StringBuilder();
        for (String word : k.group(1).split("_")) {
            if (!name.isEmpty()) name.append(' ');
            name.append(word.substring(0, 1).toUpperCase(Locale.ROOT)).append(word.substring(1));
        }
        return name.toString();
    }

    /** The accent a voice's language says ({@link #ACCENTS}), or null where it says none or it has no language. */
    static String accent(String language) {
        return language == null ? null : ACCENTS.get(language.toLowerCase(Locale.ROOT));
    }

    private static ObjectNode entry(ArrayNode list, String name, String canonicalName, String architecture) {
        ObjectNode e = list.addObject();
        e.put("name", name);
        e.put("canonical_name", canonicalName);
        e.put("architecture", architecture);
        return e;
    }
}
