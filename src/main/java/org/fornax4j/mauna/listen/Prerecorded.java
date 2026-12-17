package org.fornax4j.mauna.listen;

import java.time.Duration;
import java.time.InstantSource;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.fornax4j.mauna.audio.AudioDecoder;
import org.fornax4j.mauna.audio.AudioDecoderUnavailableException;
import org.fornax4j.mauna.audio.AudioFormatException;
import org.fornax4j.mauna.audio.AudioTooLongException;
import org.fornax4j.mauna.audio.HostAudio;
import org.fornax4j.mauna.audio.UnsupportedAudioException;
import org.fornax4j.mauna.engine.Audio;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.Transcript;
import org.fornax4j.mauna.engine.VoiceEngines;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.http.Hashes;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.stats.Stats;
import org.fornax4j.mauna.stats.Timing;
import org.fornax4j.mauna.usage.Usage;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code POST /v1/listen}: a whole recording in, its transcript out, in the shape of Deepgram's pre-recorded response.
 *
 * <p>The body is the audio itself: a WAV file (its header wins over any {@code encoding} given), or raw linear16 named
 * by the {@code encoding}, {@code sample_rate} and {@code channels} parameters. Where the Fornax4j server Mauna runs
 * in decodes ({@link HostAudio}), it may be MP3, FLAC, Opus or Vorbis in Ogg or WebM, or WAV holding μ-law or A-law
 * too; these, like any format Mauna recognises but doesn't read, are a 415 elsewhere. A JSON body asking Mauna to fetch a URL
 * is refused: a server that fetches what it's told to can be turned on the network it sits in.
 *
 * <p>Word confidences are 1.0 until the engines give them.
 */
public final class Prerecorded {

    private final VoiceEngines engines;
    private final String configuredModel;
    private final InstantSource clock;
    private final Stats stats;
    private final HostAudio host;

    /**
     * @param configuredModel the model to answer requests that name a Deepgram model, or null for the engines' first
     *                        loaded model that transcribes
     * @param stats           where each transcription's timing goes
     */
    public Prerecorded(VoiceEngines engines, String configuredModel, InstantSource clock, Stats stats) {
        this(engines, configuredModel, clock, stats, HostAudio.none());
    }

    /** @param host the server's decoder, for compressed audio: {@link HostAudio#none()} for none */
    public Prerecorded(VoiceEngines engines, String configuredModel, InstantSource clock, Stats stats, HostAudio host) {
        this.host = Objects.requireNonNull(host, "host");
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
        } catch (UnsupportedAudioException e) {
            return Reply.error(415, "Unsupported Media Type", e.getMessage());
        } catch (AudioTooLongException e) {
            return Reply.error(413, "Payload Too Large", e.getMessage());
        } catch (AudioDecoderUnavailableException e) {
            return Reply.error(503, "Service Unavailable", e.getMessage());
        } catch (IllegalArgumentException e) {
            return Reply.badRequest(e.getMessage());
        }
        if (audio.samples().length == 0) return Reply.badRequest("the audio holds no samples");
        String model;
        try {
            model = ModelChoice.choose(params.model(), configuredModel, engines.models(), VoiceModel.Kind.TRANSCRIPTION);
        } catch (EngineException e) {
            return Reply.failure(e);
        }
        double seconds = (double) audio.samples().length / audio.sampleRate();
        long engineStart = System.nanoTime();
        Transcript transcript;
        try {
            transcript = engines.transcribe(model, audio.samples(), audio.sampleRate(), params.languageFor(model));
        } catch (RuntimeException | Error e) {   // EngineException, and anything unexpected, which the route answers
            long now = System.nanoTime();
            stats.record(new Timing("listen", model, seconds, Duration.ofNanos(now - began),
                    Duration.ofNanos(now - engineStart), null, null, false));
            if (e instanceof EngineException ee) return Reply.failure(ee);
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

    /** What a refusal says Mauna reads, without the server's decoder. */
    private static final String READ = "send WAV, or raw linear16 with encoding=linear16 and sample_rate";

    /** What a refusal says Mauna reads, with the server's decoder. */
    private static final String READ_DECODED = "send WAV, MP3, FLAC, Opus or Vorbis in Ogg or WebM, "
            + "or raw linear16 with encoding=linear16 and sample_rate";

    /**
     * The server's decoder is asked only for audio Mauna doesn't read itself: asking may wait on the server's check of
     * whether it can decode, which a WAV of PCM or raw linear16 has no need of.
     */
    private Audio decode(ListenParams params, byte[] body) {
        // A WAV's own header wins over encoding and sample_rate, which clients of the streaming API often send too:
        // read as raw linear16, the header would be heard as a click, or refused as part of a frame.
        if (AudioDecoder.isWav(body)) {
            try {
                return AudioDecoder.wav(body);
            } catch (UnsupportedAudioException e) {   // μ-law, A-law: the server's decoder may read them
                var decoder = host.decoder();
                if (decoder.isEmpty()) throw e;
                return hostDecoded(decoder.get(), body, e.getMessage());
            }
        }
        // So does a container's signature. A bare frame's sync is weaker: raw audio of the encoding named can start like
        // one (μ-law silence is 0xFF bytes), so it isn't sent to the server's decoder as MP3.
        String format = AudioDecoder.unread(body);
        if (format != null && (params.encoding() == null || !AudioDecoder.isFrameSync(body))) {
            var decoder = host.decoder();
            String refusal = format + " audio isn't read: " + read(decoder);
            if (decoder.isPresent() && HostAudio.sends(format)) return hostDecoded(decoder.get(), body, refusal);
            throw new UnsupportedAudioException(refusal);
        }
        if (params.encoding() != null) {
            if (!params.encoding().equals("linear16"))
                throw new UnsupportedAudioException("encoding " + params.encoding() + " isn't read: "
                        + read(host.decoder()));
            if (params.sampleRate() == 0) throw new AudioFormatException("linear16 audio needs its sample_rate");
            return AudioDecoder.linear16(body, params.sampleRate(), params.channels());
        }
        throw new AudioFormatException("this audio isn't read: " + read(host.decoder()));
    }

    /** What a refusal says Mauna reads, with the server's {@code decoder} or without one. */
    private static String read(Optional<org.fornax4j.api.plugin.AudioDecoder> decoder) {
        return decoder.isPresent() ? READ_DECODED : READ;
    }

    /**
     * {@code body} decoded by the server's decoder, a format it refuses refused with {@code refusal}: the server's own
     * words name every format of its build, which isn't what Mauna takes.
     */
    private Audio hostDecoded(org.fornax4j.api.plugin.AudioDecoder d, byte[] body, String refusal) {
        try {
            return host.decode(d, body);
        } catch (UnsupportedAudioException e) {
            throw new UnsupportedAudioException(refusal);
        }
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
        ModelInfo.list(metadata, model);

        ObjectNode channel = root.putObject("results").putArray("channels").addObject();
        if (params.detectLanguage() && transcript.language() != null)
            channel.put("detected_language", transcript.language());
        Alternatives.write(channel.putArray("alternatives").addObject(), transcript.text(), transcript.words(), params);
        return root;
    }

}
