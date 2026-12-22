package org.fornax4j.mauna.speak;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.fornax4j.mauna.engine.Audio;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.VoiceEngines;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.listen.ModelChoice;
import org.fornax4j.mauna.listen.ModelInfo;
import org.fornax4j.mauna.stats.Stats;
import org.fornax4j.mauna.stats.Timing;
import org.fornax4j.mauna.usage.Usage;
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
    private final float speakSpeed;
    private final Stats stats;

    /**
     * @param speakModel the configured model that speaks, or null to choose one
     * @param speakVoice its voice, or null for its default
     * @param speakSpeed the configured speed for a request that asks none, or 0 for the model's own pace
     */
    public SpeechRequest(VoiceEngines engines, String speakModel, String speakVoice, float speakSpeed, Stats stats) {
        this.engines = Objects.requireNonNull(engines, "engines");
        this.speakModel = speakModel;
        this.speakVoice = speakVoice;
        this.speakSpeed = speakSpeed;
        this.stats = Objects.requireNonNull(stats, "stats");
    }

    /** With no configured speed: the model's own pace unless a request asks for one. */
    public SpeechRequest(VoiceEngines engines, String speakModel, String speakVoice, Stats stats) {
        this(engines, speakModel, speakVoice, 0, stats);
    }

    /** Answers one request: its query and its body; the text's characters counted against {@code meter}. */
    public Answer handle(Map<String, List<String>> query, byte[] body, Usage.Meter meter) {
        long began = System.nanoTime();
        SpeakParams params;
        String text;
        ModelChoice.Speaker speaker;
        try {
            params = SpeakParams.rest(query).orSpeed(speakSpeed);
            text = text(body);
            speaker = ModelChoice.speaker(params.model(), speakModel, speakVoice, engines.models());
        } catch (IllegalArgumentException e) {
            return new Refused(Reply.badRequest(e));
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

    /**
     * {@code GET /v1/speak/working}: a working sound, as a clip of {@code seconds} (0.1 to
     * {@link WorkingSounds#MAX_SECONDS}), for a client that stitches its audio itself. The {@code sound} is a built-in
     * or server sound's name, or the server's default for none; {@code encoding}, {@code sample_rate} and
     * {@code container} are as for {@code POST /v1/speak}. It begins with {@link SpeakSession#FADE_IN}'s fade in and
     * ends with {@link SpeakSession#FADE}'s fade out (over its second half, for a clip under twice that), so it can be
     * put between speech as it is. Nothing is metered: no model runs.
     */
    public static Answer working(Map<String, List<String>> query, WorkingSounds working) {
        SpeakParams params;
        try {
            params = SpeakParams.rest(query);
        } catch (IllegalArgumentException e) {
            return new Refused(Reply.badRequest(e));
        }
        if (!working.on())
            return new Refused(Reply.badRequest("this server plays no working sounds (MAUNA_WORKING_SOUND is off)"));
        List<String> sounds = query.getOrDefault("sound", List.of());
        String sound = sounds.isEmpty() ? working.defaultSound() : sounds.getFirst();
        if (!working.has(sound))
            return new Refused(Reply.badRequest("there is no working sound \"" + sound + "\": send " + working.names()));
        List<String> given = query.getOrDefault("seconds", List.of());
        double seconds;
        try {
            seconds = given.isEmpty() ? Double.NaN : Double.parseDouble(given.getFirst().strip());
        } catch (NumberFormatException e) {
            seconds = Double.NaN;
        }
        if (!(seconds >= 0.1 && seconds <= WorkingSounds.MAX_SECONDS))
            return new Refused(Reply.badRequest("seconds must be 0.1 to " + (int) WorkingSounds.MAX_SECONDS
                    + (given.isEmpty() ? "" : ", not \"" + given.getFirst() + "\"")));
        int rate = params.sampleRate();
        WorkingBed bed = new WorkingBed(working.loop(sound, rate));
        int n = (int) Math.round(seconds * rate);
        int fadeOut = Math.min(n / 2, SpeakSession.samples(SpeakSession.FADE, rate));
        bed.fadeIn(Math.min(n / 2, SpeakSession.samples(SpeakSession.FADE_IN, rate)));
        float[] clip = new float[n];
        System.arraycopy(bed.next(n - fadeOut), 0, clip, 0, n - fadeOut);
        System.arraycopy(bed.fadeOut(fadeOut), 0, clip, n - fadeOut, fadeOut);
        ByteBuffer pcm = SpeakSession.linear16(clip);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("dg-request-id", UUID.randomUUID().toString());
        return params.wav() ? new Spoken(wav(pcm, rate), "audio/wav", headers)
                : new Spoken(bytes(pcm), "audio/l16;rate=" + rate, headers);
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
