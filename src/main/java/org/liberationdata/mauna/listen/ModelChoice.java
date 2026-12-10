package org.liberationdata.mauna.listen;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.liberationdata.mauna.engine.EngineException;
import org.liberationdata.mauna.engine.Voice;
import org.liberationdata.mauna.engine.VoiceModel;

/**
 * Which local model answers a request. Clients written for Deepgram name Deepgram's models ({@code nova-3}); those
 * mean "the default", so the client needs no change. A client may also name a local model by its id, and to speak, one
 * of its voices as {@code <model>-<voice>}.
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

    /**
     * Whether the client named {@code chosen}, a local model, by its id, rather than a Deepgram name or none: by
     * {@link #choose}'s rule, which answers with the name asked for only when it is a local model's id.
     */
    static boolean namedLocal(String asked, String chosen) { return asked != null && asked.equals(chosen); }

    /** The model that speaks and its voice: null for the model's own default. */
    public record Speaker(String model, String voice) {}

    /** What a Deepgram voice's id starts with ({@code aura-2-thalia-en}, {@code aura-asteria-en}). */
    static final String DEEPGRAM_VOICE = "aura-";

    /** The most voices a refusal names: a model may have dozens, and the listing has them all. */
    static final int MAX_NAMED = 20;

    /** A local voice's id, as a client asks for it and {@code GET /v1/models} lists it. */
    static String voiceId(VoiceModel model, Voice voice) { return model.id() + "-" + voice.id(); }

    /**
     * The model that speaks, chosen as {@link #choose} does, and its voice. The configured voice goes with the default
     * model, configured or else chosen for the client; a local model the client names that isn't the default gets its
     * own default voice, as it may not have the configured one. {@code <model>-<voice>} names one of a local model's
     * voices; a Deepgram voice gets the default.
     *
     * @throws EngineException as {@link #choose}, and UNKNOWN_MODEL, naming the voices on offer, for an id that is none
     *                         of these: a typo would otherwise speak in a voice the client never asked for
     */
    public static Speaker speaker(String asked, String configuredModel, String configuredVoice,
            List<VoiceModel> models) {
        List<VoiceModel> able = models.stream().filter(m -> m.kinds().contains(VoiceModel.Kind.SPEECH)).toList();
        // With no model that speaks there is nothing to offer: choose says so.
        if (asked != null && !able.isEmpty() && able.stream().noneMatch(m -> m.id().equals(asked))) {
            // Model ids hold hyphens too (qwen3-tts): of the models the id starts with, the longest whose rest is one
            // of its voices.
            VoiceModel owner = able.stream()
                    .filter(m -> asked.startsWith(m.id() + "-")
                            && m.hasVoice(asked.substring(m.id().length() + 1)))
                    .max(Comparator.comparingInt(m -> m.id().length()))
                    .orElse(null);
            if (owner != null) return new Speaker(owner.id(), asked.substring(owner.id().length() + 1));
            if (!asked.startsWith(DEEPGRAM_VOICE)) throw unknown(asked, able);
        }
        String model = choose(asked, configuredModel, models, VoiceModel.Kind.SPEECH);
        if (!namedLocal(asked, model)) return new Speaker(model, configuredVoice);
        // A local model the client named: the default only if it is the one configured, or else the one chosen. Not
        // choosing the default as choose(null, ...) would: a configured model that isn't there fails it, as it doesn't
        // fail a named one.
        String fallback = configuredModel != null ? configuredModel
                : choose(null, null, models, VoiceModel.Kind.SPEECH);
        return new Speaker(model, model.equals(fallback) ? configuredVoice : null);
    }

    /** The refusal of a voice that isn't here, naming those that are, up to {@link #MAX_NAMED}. */
    private static EngineException unknown(String asked, List<VoiceModel> able) {
        List<String> offered = new ArrayList<>();
        for (VoiceModel m : able) {
            if (m.voices().isEmpty()) offered.add(m.id());
            for (Voice v : m.voices()) offered.add(voiceId(m, v));
        }
        String named = String.join(", ", offered.subList(0, Math.min(offered.size(), MAX_NAMED)));
        if (offered.size() > MAX_NAMED) named += " and " + (offered.size() - MAX_NAMED) + " more";
        return new EngineException(EngineException.Reason.UNKNOWN_MODEL, "model " + asked
                + " is neither a Deepgram voice (aura-...) nor a voice here; ask for one of " + named
                + " (GET /v1/models lists them)", null);
    }
}
