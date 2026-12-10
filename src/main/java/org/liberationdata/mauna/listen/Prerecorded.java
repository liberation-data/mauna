package org.liberationdata.mauna.listen;

import java.time.Duration;
import java.time.InstantSource;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.liberationdata.mauna.audio.AudioDecoder;
import org.liberationdata.mauna.audio.AudioFormatException;
import org.liberationdata.mauna.engine.Audio;
import org.liberationdata.mauna.engine.EngineException;
import org.liberationdata.mauna.engine.Transcript;
import org.liberationdata.mauna.engine.VoiceEngines;
import org.liberationdata.mauna.engine.VoiceModel;
import org.liberationdata.mauna.http.Hashes;
import org.liberationdata.mauna.http.Reply;
import org.liberationdata.mauna.stats.Stats;
import org.liberationdata.mauna.stats.Timing;
import org.liberationdata.mauna.usage.Usage;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code POST /v1/listen}: a whole recording in, its transcript out, in the shape of Deepgram's pre-recorded response.
 *
 * <p>The body is the audio itself: a WAV file (its header wins over any {@code encoding} given), or raw linear16 named
 * by the {@code encoding}, {@code sample_rate} and {@code channels} parameters. A JSON body asking Mauna to fetch a URL
 * is refused: a server that fetches what it's told to can be turned on the network it sits in.
 *
 * <p>Word confidences are 1.0 until the engines give them.
 */
public final class Prerecorded {

    private final VoiceEngines engines;
    private final String configuredModel;
    private final InstantSource clock;
    private final Stats stats;

    /**
     * @param configuredModel the model to answer requests that name a Deepgram model, or null for the engines' first
     *                        loaded model that transcribes
     * @param stats           where each transcription's timing goes
     */
    public Prerecorded(VoiceEngines engines, String configuredModel, InstantSource clock, Stats stats) {
        this.engines = Objects.requireNonNull(engines, "engines");
        this.configuredModel = configuredModel;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.stats = Objects.requireNonNull(stats, "stats");
    }

    /** Answers one request: its query (each name to its values), its Content-Type (or null), and its body. */
    public Reply handle(Map<String, List<String>> query, String contentType, byte[] body) {
        return handle(query, contentType, body, Usage.Meter.NONE);
    }

    /** Answers one request, counting it and the audio it transcribes against {@code meter} if it is answered. */
    public Reply handle(Map<String, List<String>> query, String contentType, byte[] body, Usage.Meter meter) {
        long began = System.nanoTime();
        ListenParams params;
        Audio audio;
        try {
            params = ListenParams.of(query);
            if (isJson(contentType)) {
                return Reply.badRequest("Mauna doesn't fetch audio from a URL: send the audio itself as the body");
            }
            if (body.length == 0) return Reply.badRequest("the body is empty: send the audio as the body");
            audio = decode(params, body);
        } catch (IllegalArgumentException e) {
            return Reply.badRequest(e.getMessage());
        }
        if (audio.samples().length == 0) return Reply.badRequest("the audio holds no samples");
        String model;
        try {
            model = ModelChoice.choose(params.model(), configuredModel, engines.models(), VoiceModel.Kind.TRANSCRIPTION);
        } catch (EngineException e) {
            return failure(e);
        }
        double seconds = (double) audio.samples().length / audio.sampleRate();
        long engineStart = System.nanoTime();
        Transcript transcript;
        try {
            transcript = engines.transcribe(model, audio.samples(), audio.sampleRate(), params.language());
        } catch (RuntimeException e) {   // EngineException, and anything unexpected, which the route answers
            long now = System.nanoTime();
            stats.record(new Timing("listen", model, seconds, Duration.ofNanos(now - began),
                    Duration.ofNanos(now - engineStart), null, null, false));
            if (e instanceof EngineException ee) return failure(ee);
            throw e;
        }
        Duration engine = Duration.ofNanos(System.nanoTime() - engineStart);
        Reply reply = Reply.ok(response(params, model, audio, transcript, body));
        meter.served();
        meter.heard(seconds);
        stats.record(new Timing("listen", model, seconds, Duration.ofNanos(System.nanoTime() - began), engine, null,
                null, true));
        return reply;
    }

    private static boolean isJson(String contentType) {
        return contentType != null && contentType.toLowerCase(Locale.ROOT).strip().startsWith("application/json");
    }

    private static Audio decode(ListenParams params, byte[] body) {
        // A WAV's own header wins over encoding and sample_rate, which clients of the streaming API often send too:
        // read as raw linear16, the header would be heard as a click, or refused as part of a frame.
        if (AudioDecoder.isWav(body)) return AudioDecoder.wav(body);
        if (params.encoding() != null) {
            if (!params.encoding().equals("linear16"))
                throw new AudioFormatException("encoding " + params.encoding() + " isn't read: send linear16, or WAV");
            if (params.sampleRate() == 0) throw new AudioFormatException("linear16 audio needs its sample_rate");
            return AudioDecoder.linear16(body, params.sampleRate(), params.channels());
        }
        throw new AudioFormatException("this audio isn't read: send WAV, or raw linear16 with encoding=linear16 and "
                + "sample_rate");
    }

    /** An engine's failure as Deepgram's API would say it. */
    public static Reply failure(EngineException e) {
        return switch (e.reason()) {
            case UNKNOWN_MODEL, BAD_REQUEST -> Reply.badRequest(e.getMessage());
            case NO_ROOM, NOT_LOADED -> Reply.error(503, "Service Unavailable", e.getMessage());
            case FAILED -> Reply.error(500, "Internal Server Error", "the model failed: " + e.getMessage());
            case UNSUPPORTED -> Reply.error(501, "Not Implemented", e.getMessage());
        };
    }

    private ObjectNode response(ListenParams params, String model, Audio audio, Transcript transcript, byte[] body) {
        ObjectNode root = Reply.JSON.createObjectNode();
        ObjectNode metadata = root.putObject("metadata");
        metadata.put("transaction_key", "deprecated");
        metadata.put("request_id", UUID.randomUUID().toString());
        metadata.put("sha256", HexFormat.of().formatHex(Hashes.sha256(body)));
        metadata.put("created", clock.instant().toString());
        metadata.put("duration", (double) audio.samples().length / audio.sampleRate());
        metadata.put("channels", 1);
        // Deepgram names a model by a UUID, and keeps its name in model_info under it.
        String uuid = UUID.nameUUIDFromBytes(model.getBytes(StandardCharsets.UTF_8)).toString();
        metadata.putArray("models").add(uuid);
        ObjectNode info = metadata.putObject("model_info").putObject(uuid);
        info.put("name", model);
        info.put("version", "");
        info.put("arch", "fornax4j");

        ObjectNode channel = root.putObject("results").putArray("channels").addObject();
        if (params.detectLanguage() && transcript.language() != null)
            channel.put("detected_language", transcript.language());
        Alternatives.write(channel.putArray("alternatives").addObject(), transcript.text(), transcript.words(), params);
        return root;
    }

}
