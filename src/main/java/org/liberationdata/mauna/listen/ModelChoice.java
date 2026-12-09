package org.liberationdata.mauna.listen;

import java.util.Comparator;
import java.util.List;
import org.liberationdata.mauna.engine.EngineException;
import org.liberationdata.mauna.engine.VoiceModel;

/**
 * Which local model answers a request. Clients written for Deepgram name Deepgram's models ({@code nova-3}); those
 * mean "the default", so the client needs no change. A client may also name a local model by its id.
 */
public final class ModelChoice {

    private ModelChoice() {}

    /**
     * The model to use: {@code asked} when it's the id of a local model of that kind; otherwise {@code configured}
     * when set; otherwise a loaded model of that kind before one that would have to load, in the engines' order.
     *
     * @throws EngineException UNKNOWN_MODEL when there's no model of that kind at all; FAILED when {@code configured}
     *                         names none of them
     */
    public static String choose(String asked, String configured, List<VoiceModel> models, VoiceModel.Kind kind) {
        List<VoiceModel> able = models.stream().filter(m -> m.kinds().contains(kind)).toList();
        if (asked != null && able.stream().anyMatch(m -> m.id().equals(asked))) return asked;
        if (configured != null) {
            // A configured model that isn't there is the operator's mistake, not the client's: not a 400.
            if (able.stream().noneMatch(m -> m.id().equals(configured)))
                throw new EngineException(EngineException.Reason.FAILED, "the configured model " + configured
                        + " isn't a model here that " + (kind == VoiceModel.Kind.TRANSCRIPTION ? "transcribes" : "speaks"),
                        null);
            return configured;
        }
        return able.stream()
                .min(Comparator.comparing((VoiceModel m) -> !m.loaded()))
                .map(VoiceModel::id)
                .orElseThrow(() -> new EngineException(EngineException.Reason.UNKNOWN_MODEL,
                        "there is no model that " + (kind == VoiceModel.Kind.TRANSCRIPTION ? "transcribes" : "speaks")
                                + " (fetch one with fornax pull)", null));
    }

    /** The model that speaks and its voice: null for the model's own default. */
    public record Speaker(String model, String voice) {}

    /**
     * The model that speaks, chosen as {@link #choose} does, and its voice. The configured voice goes with the default
     * model, configured or else chosen for the client; a local model the client names that isn't the default gets its
     * own default voice, as it may not have the configured one.
     *
     * @throws EngineException as {@link #choose}
     */
    public static Speaker speaker(String asked, String configuredModel, String configuredVoice,
            List<VoiceModel> models) {
        String model = choose(asked, configuredModel, models, VoiceModel.Kind.SPEECH);
        if (!model.equals(asked)) return new Speaker(model, configuredVoice);
        // A local model the client named: the default only if it is the one configured, or else the one chosen. Not
        // choosing the default as choose(null, ...) would: a configured model that isn't there fails it, as it doesn't
        // fail a named one.
        String fallback = configuredModel != null ? configuredModel
                : choose(null, null, models, VoiceModel.Kind.SPEECH);
        return new Speaker(model, model.equals(fallback) ? configuredVoice : null);
    }
}
