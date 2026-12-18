package org.fornax4j.mauna.audio;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.fornax4j.api.plugin.AudioDecodeException;
import org.fornax4j.api.plugin.AudioDecoder;
import org.fornax4j.api.plugin.DecodeOptions;
import org.fornax4j.api.plugin.DecodedAudio;
import org.fornax4j.mauna.engine.Audio;

/**
 * Compressed audio (MP3, FLAC, Opus or Vorbis in Ogg or WebM, and WAV holding μ-law or A-law) decoded by the Fornax4j
 * server Mauna runs in, which decodes in a confined worker process of its own. Mauna embedded in {@code mauna}, or a
 * plugin of a {@code fornax server}, has one; Mauna over a remote server ({@code FORNAX_SERVER}) doesn't, nor does a
 * server that can't run the worker (any but Linux, for now), and there these formats stay a 415.
 *
 * <p>Only the containers and codecs above are asked for, whatever else the server's build reads, so a format added to
 * the build isn't taken unasked. They are asked for as two lists, which the decoder doesn't pair, so a pairing the docs
 * don't name (FLAC in Ogg, say) is decoded too, under the same bounds. Out comes 16 kHz mono, what the engines
 * transcribe, at most an hour of it.
 */
public final class HostAudio {

    /** The containers asked for, by ffmpeg's names: {@code matroska} reads WebM. */
    static final Set<String> CONTAINERS = Set.of("ogg", "matroska", "mp3", "flac", "wav");

    /** The codecs asked for: {@code mp3float} is MP3 too. WAV's PCM and float Mauna reads itself. */
    static final Set<String> CODECS = Set.of("opus", "vorbis", "flac", "mp3", "mp3float", "pcm_mulaw", "pcm_alaw");

    /** The formats {@link AudioDecoder#unread} names that go to the server's decoder; the rest stay a 415. */
    static final Set<String> SENT = Set.of("MP3", "FLAC", "Ogg", "WebM");

    /** The rate decoded to: what the engines transcribe. */
    static final int SAMPLE_RATE = 16_000;

    /** The longest audio decoded. */
    static final Duration MAX_DURATION = Duration.ofHours(1);

    /** An hour of 16 kHz mono floats: what {@link #MAX_DURATION} decodes to. */
    static final long MAX_DECODED_BYTES = MAX_DURATION.toSeconds() * SAMPLE_RATE * Float.BYTES;

    /**
     * How long one decode may take, waiting its turn included: the server decodes one input at a time. An hour of
     * Opus decodes in seconds.
     */
    static final Duration TIME_LIMIT = Duration.ofMinutes(2);

    private final Supplier<Optional<AudioDecoder>> decoder;
    private final long maxInputBytes;

    /**
     * @param decoder       the server's decoder, asked each time: a server that couldn't yet say whether it decodes
     *                      gives none, and may give one later
     * @param maxInputBytes the largest body Mauna reads
     */
    public HostAudio(Supplier<Optional<AudioDecoder>> decoder, long maxInputBytes) {
        this.decoder = java.util.Objects.requireNonNull(decoder, "decoder");
        this.maxInputBytes = maxInputBytes;
    }

    /** None: Mauna reads only what {@link org.fornax4j.mauna.audio.AudioDecoder} does. */
    public static HostAudio none() { return new HostAudio(Optional::empty, 1); }

    /** The server's decoder, if it decodes any format Mauna asks for. */
    public Optional<AudioDecoder> decoder() {
        return decoder.get().filter(d -> !asked(CONTAINERS, d.containers()).isEmpty()
                && !asked(CODECS, d.codecs()).isEmpty());
    }

    /**
     * Whether {@code format}, as {@link org.fornax4j.mauna.audio.AudioDecoder#unread} names it, is one this sends to
     * the server's decoder.
     */
    public static boolean sends(String format) { return SENT.contains(format); }

    /**
     * Decodes {@code body} with {@code d}, one of {@link #decoder()}'s, to 16 kHz mono.
     *
     * @throws UnsupportedAudioException      for a format or codec not asked for, or one the server doesn't read
     * @throws AudioFormatException           for audio that couldn't be decoded: corrupt, or one the decoder failed on
     * @throws AudioTooLongException          for audio over an hour, or input over {@code maxInputBytes}
     * @throws AudioDecoderUnavailableException if the decoder took too long, its turn included, or the server is
     *                                        stopping
     */
    public Audio decode(AudioDecoder d, byte[] body) { return decode(d, body, MAX_DURATION); }

    /**
     * As {@link #decode(AudioDecoder, byte[])}, no further than {@code longest}, up to {@link #MAX_DURATION}: audio
     * longer is refused as too long.
     */
    public Audio decode(AudioDecoder d, byte[] body, Duration longest) {
        Duration most = longest.compareTo(MAX_DURATION) < 0 ? longest : MAX_DURATION;
        long bytes = Math.min(MAX_DECODED_BYTES, Math.max(1, most.toMillis()) * SAMPLE_RATE / 1000 * Float.BYTES);
        DecodeOptions options = DecodeOptions.DEFAULT.withSampleRate(SAMPLE_RATE).withChannels(1)
                .withMaxDuration(most).withTimeLimit(TIME_LIMIT).withMaxInputBytes(maxInputBytes)
                .withMaxDecodedBytes(bytes)
                .withContainers(asked(CONTAINERS, d.containers()).toArray(String[]::new))
                .withCodecs(asked(CODECS, d.codecs()).toArray(String[]::new));
        DecodedAudio decoded;
        try {
            decoded = d.decode(body, options);
        } catch (AudioDecodeException e) {
            throw switch (e.reason()) {
                case UNSUPPORTED_FORMAT -> new UnsupportedAudioException(e.getMessage());
                case CORRUPT, DECODER_CRASHED -> new AudioFormatException("the audio couldn't be decoded: " + e.getMessage());
                case TOO_LONG, TOO_LARGE -> new AudioTooLongException(e.getMessage());
                case TIMED_OUT -> new AudioDecoderUnavailableException(e.getMessage());
            };
        } catch (IllegalStateException e) {   // closed: the server is stopping
            throw new AudioDecoderUnavailableException(e.getMessage());
        }
        return new Audio(mono(decoded), decoded.sampleRate());
    }

    /** {@code wanted}'s names that {@code offered} has: an empty set would ask for everything. */
    private static Set<String> asked(Set<String> wanted, Set<String> offered) {
        Set<String> both = new LinkedHashSet<>(wanted);
        both.retainAll(offered);
        return both;
    }

    /** The samples as one channel: asked for, but a decoder may give what the input has. */
    private static float[] mono(DecodedAudio a) {
        int channels = a.channels();
        if (channels == 1) return a.samples();
        float[] in = a.samples(), out = new float[in.length / channels];
        for (int f = 0; f < out.length; f++) {
            float sum = 0;
            for (int c = 0; c < channels; c++) sum += in[f * channels + c];
            out[f] = sum / channels;
        }
        return out;
    }
}
