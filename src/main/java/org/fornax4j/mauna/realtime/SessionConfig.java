package org.fornax4j.mauna.realtime;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.fornax4j.mauna.audio.AudioDecoder;
import org.fornax4j.mauna.http.Reply;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A Realtime transcription session's input settings, as {@code session.update} sets them: the audio's format, the
 * transcription's model, language and prompt, turn detection and noise reduction. Immutable: an update makes a new
 * one, so a refused update changes nothing.
 *
 * <p>The GA field names ({@code session.audio.input.*}) are read, and the beta's too ({@code input_audio_format},
 * {@code input_audio_transcription}, {@code turn_detection} and {@code input_audio_noise_reduction} at the session's
 * top level), since clients still send them; where both are sent, the GA one wins. Only the GA shape goes out.
 */
final class SessionConfig {

    /**
     * The audio formats OpenAI's Realtime API takes, each at one rate: PCM at 24 kHz, 16-bit little-endian, and G.711
     * μ-law and A-law at 8 kHz, telephony's rate, one byte a sample. All are mono.
     */
    enum Format {
        PCM("audio/pcm", "pcm16", 24000),
        PCMU("audio/pcmu", "g711_ulaw", 8000),
        PCMA("audio/pcma", "g711_alaw", 8000);

        /** Its GA {@code type}. */
        final String type;
        /** Its beta {@code input_audio_format}. */
        final String beta;
        /** Its samples a second. */
        final int rate;

        Format(String type, String beta, int rate) {
            this.type = type;
            this.beta = beta;
            this.rate = rate;
        }

        /** The bytes' samples, mono, at its rate. */
        float[] decode(byte[] bytes) {
            return switch (this) {
                case PCM -> AudioDecoder.linear16(bytes, rate, 1).samples();
                case PCMU -> AudioDecoder.mulaw(bytes, rate).samples();
                case PCMA -> AudioDecoder.alaw(bytes, rate).samples();
            };
        }

        /** Bytes a sample: a PCM append can end inside one, which is kept for the next. */
        int sampleBytes() { return this == PCM ? 2 : 1; }
    }

    /** The silence that ends a turn when {@code server_vad} gives none, and always for {@code semantic_vad}. */
    static final int DEFAULT_SILENCE_MS = 500;

    /** OpenAI's names for its transcription models: they mean the configured model here, as {@code nova-3} does. */
    private static final Pattern OPENAI_MODEL = Pattern.compile("whisper-1|gpt-4o.*-transcribe.*");

    /** The most local models a refusal names. */
    private static final int MAX_NAMED = 20;

    /** The audio the client appends: how its bytes decode, and the stream's rate. */
    final Format format;
    /** The model as the client named it, for the session it is shown; null for none. */
    final String model;
    /** The local model it means, or null for the configured one. */
    final String engineModel;
    final String language;
    final String prompt;
    /** As shown, with its defaults filled in; null for manual turns ({@code turn_detection: null}). */
    final ObjectNode turnDetection;
    /** As given, or null for none: accepted, and not acted on. */
    final JsonNode noiseReduction;

    private SessionConfig(Format format, String model, String engineModel, String language, String prompt,
            ObjectNode turnDetection, JsonNode noiseReduction) {
        this.format = format;
        this.model = model;
        this.engineModel = engineModel;
        this.language = language;
        this.prompt = prompt;
        this.turnDetection = turnDetection;
        this.noiseReduction = noiseReduction;
    }

    /** A new session's: PCM at 24 kHz, the configured model, the language detected, server VAD. */
    static SessionConfig initial() {
        return new SessionConfig(Format.PCM, null, null, null, null,
                serverVad(Reply.JSON.createObjectNode(), "turn_detection"), null);
    }

    /**
     * This with a {@code session.update}'s {@code session} applied: fields it doesn't send keep their values.
     *
     * @param localModels the ids of the local models that transcribe, asked only when the update names a model
     * @throws Refusal.Refused for a session type other than transcription, a format Mauna doesn't take, a model that
     *                         isn't here, or a field of the wrong kind
     */
    SessionConfig update(JsonNode session, Supplier<List<String>> localModels) {
        if (!session.isObject())
            throw Refusal.invalid("invalid_type", "session must be an object", "session").thrown();
        JsonNode type = session.path("type");
        if (!type.isMissingNode() && !type.isNull() && !"transcription".equals(type.asString(null)))
            throw new Refusal("invalid_request_error", "unsupported_session_type",
                    "only transcription sessions are served here: send session.type \"transcription\"", "session.type")
                    .thrown();
        Format format = this.format;
        String model = this.model;
        String language = this.language;
        String prompt = this.prompt;
        ObjectNode turnDetection = this.turnDetection;
        JsonNode noiseReduction = this.noiseReduction;
        // The beta's names first, so the GA's win where both are sent.
        if (session.has("input_audio_format")) format = betaFormat(session.get("input_audio_format"));
        JsonNode betaTranscription = session.path("input_audio_transcription");
        if (betaTranscription.isObject()) {
            model = string(betaTranscription, "model", model, "session.input_audio_transcription.model");
            language = string(betaTranscription, "language", language, "session.input_audio_transcription.language");
            prompt = string(betaTranscription, "prompt", prompt, "session.input_audio_transcription.prompt");
        }
        if (session.has("turn_detection")) turnDetection = turnDetection(session.get("turn_detection"), "turn_detection");
        if (session.has("input_audio_noise_reduction"))
            noiseReduction = noiseReduction(session.get("input_audio_noise_reduction"),
                    "session.input_audio_noise_reduction");
        JsonNode input = session.path("audio").path("input");
        if (input.isObject()) {
            if (input.has("format")) format = format(input.get("format"), format);
            JsonNode t = input.path("transcription");
            if (t.isObject()) {
                model = string(t, "model", model, "session.audio.input.transcription.model");
                language = string(t, "language", language, "session.audio.input.transcription.language");
                prompt = string(t, "prompt", prompt, "session.audio.input.transcription.prompt");
            }
            if (input.has("turn_detection"))
                turnDetection = turnDetection(input.get("turn_detection"), "audio.input.turn_detection");
            if (input.has("noise_reduction"))
                noiseReduction = noiseReduction(input.get("noise_reduction"), "session.audio.input.noise_reduction");
        }
        String engineModel = Objects.equals(model, this.model) ? this.engineModel : engineModel(model, localModels);
        return new SessionConfig(format, model, engineModel, language, prompt, turnDetection, noiseReduction);
    }

    /** Whether {@code other} streams as this does: the same format, model, language, prompt and turns. */
    boolean sameStream(SessionConfig other) {
        return format == other.format && Objects.equals(model, other.model) && Objects.equals(language, other.language)
                && Objects.equals(prompt, other.prompt) && Objects.equals(turnDetection, other.turnDetection);
    }

    /** The silence that ends a turn, or null for manual turns, which end only when the client commits. */
    Integer endpointingMs() {
        if (turnDetection == null) return null;
        if (!"server_vad".equals(turnDetection.path("type").asString())) return DEFAULT_SILENCE_MS;
        return turnDetection.path("silence_duration_ms").asInt(DEFAULT_SILENCE_MS);
    }

    /** Whether turns end on silence, as the engine hears it, rather than on the client's commit. */
    boolean vad() { return turnDetection != null; }

    /** The language for the engine, without a region ({@code en-US} is {@code en}); null to detect it. */
    String engineLanguage() {
        if (language == null || language.isBlank()) return null;
        return language.strip().split("[-_]", 2)[0].toLowerCase(Locale.ROOT);
    }

    /**
     * The prompt as vocabulary, as Deepgram's {@code keyterm} is: its words, in order, each once. The engine takes the
     * first that fit its limit.
     */
    List<String> vocabulary() {
        if (prompt == null || prompt.isBlank()) return List.of();
        return List.copyOf(new LinkedHashSet<>(Arrays.stream(prompt.strip().split("[\\s,;]+"))
                .filter(w -> !w.isBlank()).toList()));
    }

    /** The session's {@code audio.input}, as {@code session.created} and {@code session.updated} show it. */
    ObjectNode audioInput() {
        ObjectNode input = Reply.JSON.createObjectNode();
        // As OpenAI shows them: only PCM's has a rate, as G.711's can be only 8 kHz.
        ObjectNode f = input.putObject("format");
        f.put("type", format.type);
        if (format == Format.PCM) f.put("rate", format.rate);
        ObjectNode t = input.putObject("transcription");
        if (model != null) t.put("model", model);
        if (language != null) t.put("language", language);
        if (prompt != null) t.put("prompt", prompt);
        if (turnDetection == null) input.putNull("turn_detection");
        else input.set("turn_detection", turnDetection.deepCopy());
        if (noiseReduction == null) input.putNull("noise_reduction");
        else input.set("noise_reduction", noiseReduction.deepCopy());
        return input;
    }

    /** The format a GA {@code format} names, or {@code current} for null. */
    private static Format format(JsonNode format, Format current) {
        String at = "session.audio.input.format";
        if (format == null || format.isNull()) return current;
        if (!format.isObject()) throw Refusal.invalid("invalid_type", at + " must be an object", at).thrown();
        String type = format.path("type").asString("audio/pcm");
        Format f = Arrays.stream(Format.values()).filter(v -> v.type.equals(type)).findFirst()
                .orElseThrow(() -> Refusal.invalid("invalid_value",
                        "format type must be audio/pcm, audio/pcmu or audio/pcma", at + ".type").thrown());
        // OpenAI's G.711 formats have no rate field; one sent anyway is taken if it is theirs.
        JsonNode rate = format.path("rate");
        if (!rate.isMissingNode() && !rate.isNull() && (!rate.isNumber() || rate.asDouble() != f.rate))
            throw Refusal.invalid("invalid_value", f.type + " is taken at " + f.rate + " Hz only", at + ".rate")
                    .thrown();
        return f;
    }

    /** The format a beta {@code input_audio_format} names. */
    private static Format betaFormat(JsonNode format) {
        String at = "session.input_audio_format";
        String type = format == null ? null : format.asString(null);
        if (type == null) throw Refusal.invalid("invalid_type", at + " must be a string", at).thrown();
        return Arrays.stream(Format.values()).filter(v -> v.beta.equals(type)).findFirst()
                .orElseThrow(() -> Refusal.invalid("invalid_value",
                        "input_audio_format must be pcm16, g711_ulaw or g711_alaw", at).thrown());
    }

    private static ObjectNode turnDetection(JsonNode td, String name) {
        String at = "session." + name;
        if (td == null || td.isNull()) return null;
        if (!td.isObject()) throw Refusal.invalid("invalid_type", at + " must be an object or null", at).thrown();
        String type = td.path("type").asString("server_vad");
        return switch (type) {
            case "server_vad" -> serverVad(td, at);
            case "semantic_vad" -> {
                ObjectNode out = Reply.JSON.createObjectNode();
                out.put("type", "semantic_vad");
                out.put("eagerness", td.path("eagerness").asString("auto"));
                yield out;
            }
            default -> throw Refusal.invalid("invalid_value", "turn_detection type must be server_vad or semantic_vad",
                    at + ".type").thrown();
        };
    }

    /** Server VAD as shown, OpenAI's defaults filled in; only {@code silence_duration_ms} changes what is heard. */
    private static ObjectNode serverVad(JsonNode td, String at) {
        ObjectNode out = Reply.JSON.createObjectNode();
        out.put("type", "server_vad");
        JsonNode threshold = td.path("threshold");
        out.put("threshold", threshold.isNumber() ? threshold.asDouble() : 0.5);
        JsonNode padding = td.path("prefix_padding_ms");
        out.put("prefix_padding_ms", padding.isIntegralNumber() ? padding.asInt() : 300);
        JsonNode silence = td.path("silence_duration_ms");
        if (!silence.isMissingNode() && !silence.isNull()
                && (!silence.isIntegralNumber() || !silence.canConvertToInt() || silence.asInt() < 0))
            throw Refusal.invalid("invalid_value", "silence_duration_ms must be a whole number of milliseconds, 0 or more",
                    at + ".silence_duration_ms").thrown();
        out.put("silence_duration_ms", silence.isIntegralNumber() ? silence.asInt() : DEFAULT_SILENCE_MS);
        return out;
    }

    private static JsonNode noiseReduction(JsonNode nr, String at) {
        if (nr == null || nr.isNull()) return null;
        if (!nr.isObject()) throw Refusal.invalid("invalid_type", at + " must be an object or null", at).thrown();
        return nr.deepCopy();
    }

    /** A string field: as given, null when sent as null, {@code current} when not sent. */
    private static String string(JsonNode object, String field, String current, String at) {
        if (!object.has(field)) return current;
        JsonNode v = object.get(field);
        if (v.isNull()) return null;
        if (!v.isString()) throw Refusal.invalid("invalid_type", at + " must be a string", at).thrown();
        return v.asString();
    }

    /**
     * The local model a name means: a local model by its id, or the configured one (null) for none or one of OpenAI's
     * names, so a client written for OpenAI needs no change. A local id wins over OpenAI's name for it.
     */
    static String engineModel(String asked, Supplier<List<String>> localModels) {
        if (asked == null) return null;
        List<String> local = localModels.get();
        if (local.contains(asked)) return asked;
        if (OPENAI_MODEL.matcher(asked).matches()) return null;
        String named = String.join(", ", local.subList(0, Math.min(local.size(), MAX_NAMED)));
        if (local.size() > MAX_NAMED) named += " and " + (local.size() - MAX_NAMED) + " more";
        throw Refusal.invalid("invalid_value", "model " + abbreviate(asked) + " isn't a transcription model here; ask "
                + "for " + (local.isEmpty() ? "" : "one of " + named + ", or ")
                + "an OpenAI transcription model's name (gpt-4o-transcribe) for the default",
                "session.audio.input.transcription.model").thrown();
    }

    /** A client's text, cut short, so a message can't be made to carry much of it back. */
    static String abbreviate(String s) {
        if (s.length() <= 64) return s;
        int end = Character.isHighSurrogate(s.charAt(63)) ? 63 : 64;
        return s.substring(0, end) + "…";
    }
}
