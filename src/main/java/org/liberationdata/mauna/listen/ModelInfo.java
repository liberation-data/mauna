package org.liberationdata.mauna.listen;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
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
}
