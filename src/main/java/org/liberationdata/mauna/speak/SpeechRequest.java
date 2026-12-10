package org.liberationdata.mauna.speak;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.liberationdata.mauna.engine.Audio;
import org.liberationdata.mauna.engine.EngineException;
import org.liberationdata.mauna.engine.VoiceEngines;
import org.liberationdata.mauna.http.Reply;
import org.liberationdata.mauna.listen.ModelChoice;
import org.liberationdata.mauna.listen.ModelInfo;
import org.liberationdata.mauna.stats.Stats;
import org.liberationdata.mauna.stats.Timing;
import org.liberationdata.mauna.usage.Usage;
import tools.jackson.databind.JsonNode;

/**
 * {@code POST /v1/speak}, as Deepgram's: the body is {@code {"text": "..."}}, and the answer is the text spoken, as
 * linear16 in a WAV file (or raw, with {@code container=none}) at the rate asked for. The model and voice are chosen as
 * the speak socket chooses them. Knows nothing of HTTP: the route sends what it answers.
 */
public final class SpeechRequest {

    /** What a request gets: an error, or the audio. */
    public sealed interface Answer permits Refused, Spoken {}

    /** An error, in Deepgram's shape. */
    public record Refused(Reply reply) implements Answer {}

    /**
     * The audio, with its type and Deepgram's headers that describe it: {@code dg-model-name}, {@code dg-model-uuid},
     * {@code dg-char-count} and {@code dg-request-id}.
     */
    public record Spoken(byte[] body, String contentType, Map<String, String> headers) implements Answer {}

    private final VoiceEngines engines;
    private final String speakModel;
    private final String speakVoice;
    private final Stats stats;

    /**
     * @param speakModel the configured model that speaks, or null to choose one
     * @param speakVoice its voice, or null for its default
     */
    public SpeechRequest(VoiceEngines engines, String speakModel, String speakVoice, Stats stats) {
        this.engines = Objects.requireNonNull(engines, "engines");
        this.speakModel = speakModel;
        this.speakVoice = speakVoice;
        this.stats = Objects.requireNonNull(stats, "stats");
    }

    /** Answers one request: its query and its body; the text's characters counted against {@code meter}. */
    public Answer handle(Map<String, List<String>> query, byte[] body, Usage.Meter meter) {
        long began = System.nanoTime();
        SpeakParams params;
        String text;
        ModelChoice.Speaker speaker;
        try {
            params = SpeakParams.rest(query);
            text = text(body);
            speaker = ModelChoice.speaker(params.model(), speakModel, speakVoice, engines.models());
        } catch (IllegalArgumentException e) {
            return new Refused(Reply.badRequest(e.getMessage()));
        } catch (EngineException e) {
            return new Refused(Reply.failure(e));
        }
        long engineStart = System.nanoTime();
        Audio audio;
        try {
            audio = engines.speak(speaker.model(), text, speaker.voice(), params.speed(), params.sampleRate());
        } catch (RuntimeException | Error e) {   // EngineException, and anything unexpected, which the route answers
            long now = System.nanoTime();
            stats.record(new Timing("speak", speaker.model(), 0, Duration.ofNanos(now - began),
                    Duration.ofNanos(now - engineStart), null, null, false));
            if (e instanceof EngineException ee) return new Refused(Reply.failure(ee));
            throw e;
        }
        if (audio.sampleRate() != params.sampleRate())   // the engine resamples: another rate is its bug
            throw new IllegalStateException("the engine spoke at " + audio.sampleRate() + " Hz, not the "
                    + params.sampleRate() + " Hz asked for");
        meter.served();
        int characters = SpeakSession.characters(text);
        meter.spoke(characters);
        long now = System.nanoTime();
        stats.record(new Timing("speak", speaker.model(), (double) audio.samples().length / audio.sampleRate(),
                Duration.ofNanos(now - began), Duration.ofNanos(now - engineStart), null, null, true));
        ByteBuffer pcm = SpeakSession.linear16(audio.samples());
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("dg-model-name", speaker.model());
        headers.put("dg-model-uuid", ModelInfo.uuid(speaker.model()));
        headers.put("dg-char-count", Integer.toString(characters));
        headers.put("dg-request-id", UUID.randomUUID().toString());
        return params.wav() ? new Spoken(wav(pcm, audio.sampleRate()), "audio/wav", headers)
                : new Spoken(bytes(pcm), "audio/l16;rate=" + audio.sampleRate(), headers);
    }

    /**
     * The text to speak, from the JSON body: not blank, and no longer than the speak socket takes in one message.
     *
     * @throws IllegalArgumentException for a body that isn't {@code {"text": "..."}}, or text it won't speak
     */
    static String text(byte[] body) {
        JsonNode root;
        try {
            root = Reply.JSON.readTree(body);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("the body must be JSON: {\"text\": \"what to say\"}");
        }
        JsonNode text = root == null ? null : root.get("text");
        if (text == null || !text.isString()) throw new IllegalArgumentException("the body needs \"text\", a string");
        String t = text.asString();
        if (t.isBlank()) throw new IllegalArgumentException("text is empty: there is nothing to say");
        if (SpeakSession.characters(t) > SpeakSession.MAX_SPEAK_CHARS)
            throw new IllegalArgumentException("text is over " + SpeakSession.MAX_SPEAK_CHARS + " characters");
        return t;
    }

    private static byte[] bytes(ByteBuffer b) {
        byte[] out = new byte[b.remaining()];
        b.get(out);
        return out;
    }

    /** linear16 mono in a WAV file's 44-byte header: the format a client can play as it is. */
    static byte[] wav(ByteBuffer pcm, int rate) {
        int n = pcm.remaining();
        ByteBuffer out = ByteBuffer.allocate(44 + n).order(ByteOrder.LITTLE_ENDIAN);
        out.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + n).put("WAVE".getBytes(StandardCharsets.US_ASCII));
        out.put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1);
        out.putInt(rate).putInt(2 * rate).putShort((short) 2).putShort((short) 16);
        out.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(n).put(pcm);
        return out.array();
    }
}
