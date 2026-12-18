package org.fornax4j.mauna.audio;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.fornax4j.mauna.engine.Audio;

/**
 * Reads audio a client sent, as {@code POST /v1/listen} takes it: a WAV file (its header wins over any
 * {@code encoding} given), or raw linear16 named by an encoding, rate and channel count. Where the Fornax4j server
 * Mauna runs in decodes ({@link HostAudio}), MP3, FLAC, Opus or Vorbis in Ogg or WebM, or WAV holding μ-law or A-law
 * too; these, like any format Mauna recognises but doesn't read, are refused elsewhere.
 */
public final class AudioReader {

    /** What a refusal says Mauna reads, without the server's decoder. */
    private static final String READ = "send WAV, or raw linear16 with encoding=linear16 and sample_rate";

    /** What a refusal says Mauna reads, with the server's decoder. */
    private static final String READ_DECODED = "send WAV, MP3, FLAC, Opus or Vorbis in Ogg or WebM, "
            + "or raw linear16 with encoding=linear16 and sample_rate";

    /** What a refusal says a file may be, without the server's decoder. */
    private static final String FILES = "send a WAV file";

    /** What a refusal says a file may be, with the server's decoder. */
    private static final String FILES_DECODED = "send WAV, MP3, FLAC, or Opus or Vorbis in Ogg or WebM";

    private final HostAudio host;

    /** @param host the server's decoder, for compressed audio: {@link HostAudio#none()} for none */
    public AudioReader(HostAudio host) { this.host = Objects.requireNonNull(host, "host"); }

    /** Reads only what Mauna reads itself. */
    public static AudioReader none() { return new AudioReader(HostAudio.none()); }

    /**
     * {@code body} as audio: a file in a format with a header, or raw audio as {@code encoding} names it. The server's
     * decoder is asked only for audio Mauna doesn't read itself: asking may wait on the server's check of whether it
     * can decode, which a WAV of PCM or raw linear16 has no need of.
     *
     * @param encoding   the raw audio's encoding ({@code linear16}), or null for a file
     * @param sampleRate the raw audio's rate, or 0 when unsaid
     * @param channels   the raw audio's channels
     * @throws UnsupportedAudioException      for a format or encoding not read
     * @throws AudioFormatException           for audio that couldn't be read
     * @throws AudioTooLongException          for audio longer than the server's decoder takes
     * @throws AudioDecoderUnavailableException if the server's decoder took too long, or the server is stopping
     */
    public Audio read(byte[] body, String encoding, int sampleRate, int channels) {
        // A WAV's own header wins over encoding and sample_rate, which clients of the streaming API often send too:
        // read as raw linear16, the header would be heard as a click, or refused as part of a frame.
        if (AudioDecoder.isWav(body)) return wav(body, HostAudio.MAX_DURATION);
        // So does a container's signature. A bare frame's sync is weaker: raw audio of the encoding named can start like
        // one (μ-law silence is 0xFF bytes), so it isn't sent to the server's decoder as MP3.
        String format = AudioDecoder.unread(body);
        if (format != null && (encoding == null || !AudioDecoder.isFrameSync(body)))
            return decoded(body, format, read(host.decoder()), HostAudio.MAX_DURATION);
        if (encoding != null) {
            if (!encoding.equals("linear16"))
                throw new UnsupportedAudioException("encoding " + encoding + " isn't read: " + read(host.decoder()));
            if (sampleRate == 0) throw new AudioFormatException("linear16 audio needs its sample_rate");
            return AudioDecoder.linear16(body, sampleRate, channels);
        }
        throw new AudioFormatException("this audio isn't read: " + read(host.decoder()));
    }

    /**
     * {@code body} as an audio file, in a format with a header: WAV, or one the server's decoder reads. A compressed
     * file is decoded no further than {@code longest}, so a small file can't decode to hours of samples.
     *
     * @throws UnsupportedAudioException      for a format not read
     * @throws AudioFormatException           for a file that couldn't be read, or bytes that aren't one
     * @throws AudioTooLongException          for a compressed file longer than {@code longest}
     * @throws AudioDecoderUnavailableException if the server's decoder took too long, or the server is stopping
     */
    public Audio readFile(byte[] body, Duration longest) {
        Objects.requireNonNull(longest, "longest");
        if (AudioDecoder.isWav(body)) return wav(body, longest);
        String format = AudioDecoder.unread(body);
        String files = host.decoder().isPresent() ? FILES_DECODED : FILES;
        if (format == null) throw new AudioFormatException("this isn't an audio file Mauna reads: " + files);
        return decoded(body, format, files, longest);
    }

    /** A WAV: read here, or by the server's decoder if it holds μ-law or A-law. */
    private Audio wav(byte[] body, Duration longest) {
        try {
            return AudioDecoder.wav(body);
        } catch (UnsupportedAudioException e) {   // μ-law, A-law: the server's decoder may read them
            var decoder = host.decoder();
            if (decoder.isEmpty()) throw e;
            return hostDecoded(decoder.get(), body, e.getMessage(), longest);
        }
    }

    /** A format Mauna recognises but doesn't read: the server's decoder's, if it has one for it. */
    private Audio decoded(byte[] body, String format, String readable, Duration longest) {
        var decoder = host.decoder();
        String refusal = format + " audio isn't read: " + readable;
        if (decoder.isPresent() && HostAudio.sends(format)) return hostDecoded(decoder.get(), body, refusal, longest);
        throw new UnsupportedAudioException(refusal);
    }

    /** What a refusal says Mauna reads, with the server's {@code decoder} or without one. */
    private static String read(Optional<org.fornax4j.api.plugin.AudioDecoder> decoder) {
        return decoder.isPresent() ? READ_DECODED : READ;
    }

    /**
     * {@code body} decoded by the server's decoder, a format it refuses refused with {@code refusal}: the server's own
     * words name every format of its build, which isn't what Mauna takes.
     */
    private Audio hostDecoded(org.fornax4j.api.plugin.AudioDecoder d, byte[] body, String refusal, Duration longest) {
        try {
            return host.decode(d, body, longest);
        } catch (UnsupportedAudioException e) {
            throw new UnsupportedAudioException(refusal);
        }
    }
}
