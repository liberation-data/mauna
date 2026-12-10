package org.liberationdata.mauna.listen;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.liberationdata.mauna.engine.Voice;
import org.liberationdata.mauna.engine.VoiceModel;
import org.liberationdata.mauna.http.Reply;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A model as Deepgram's answers describe one: by a UUID, with its name, version and architecture. Mauna's models have
 * names, not UUIDs, so each name's UUID is derived from it and stays the same from one answer to the next.
 */
public final class ModelInfo {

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
     * the models that speak, by the names a client asks for them by ({@code canonical_name}). Only what Mauna knows is
     * listed; Deepgram's other fields (version, uuid, accent and the like) are optional, so they are left out rather
     * than made up.
     */
    public static ObjectNode listing(List<VoiceModel> models) {
        ObjectNode out = Reply.JSON.createObjectNode();
        ArrayNode stt = out.putArray("stt");
        ArrayNode tts = out.putArray("tts");
        for (VoiceModel m : models) {
            if (m.kinds().contains(VoiceModel.Kind.TRANSCRIPTION)) entry(stt, m.id(), m.id(), m.id());
            if (!m.kinds().contains(VoiceModel.Kind.SPEECH)) continue;
            // A model that doesn't say its voices is asked for by its id, for its default voice.
            if (m.voices().isEmpty()) entry(tts, m.id(), m.id(), m.id());
            for (Voice v : m.voices()) {
                ObjectNode e = entry(tts, v.id(), ModelChoice.voiceId(m, v), m.id());
                if (v.language() != null) e.putArray("languages").add(v.language());
                String tag = "female".equals(v.gender()) ? "feminine" : "male".equals(v.gender()) ? "masculine" : null;
                if (tag != null) e.putObject("metadata").putArray("tags").add(tag);
            }
        }
        return out;
    }

    private static ObjectNode entry(ArrayNode list, String name, String canonicalName, String architecture) {
        ObjectNode e = list.addObject();
        e.put("name", name);
        e.put("canonical_name", canonicalName);
        e.put("architecture", architecture);
        return e;
    }
}
