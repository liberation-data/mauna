package org.fornax4j.mauna.audio;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import org.fornax4j.mauna.engine.Audio;

/**
 * Turns the bytes a client sends into mono samples: a WAV file (PCM of 8, 16, 24 or 32 bits, or 32-bit float), raw
 * linear16 when the client names its encoding and rate, as Deepgram's API has it, or raw G.711 μ-law or A-law, as
 * OpenAI's Realtime API takes from telephony clients. Several channels are mixed to one, since the engines transcribe
 * one voice track. Compressed formats (MP3, Opus, FLAC) are the server's to decode ({@link HostAudio}), where it can.
 */
public final class AudioDecoder {

    private static final int FORMAT_PCM = 1, FORMAT_FLOAT = 3, FORMAT_EXTENSIBLE = 0xFFFE;

    /**
     * The most samples decoded from one body: 512 MiB of floats, about 2 hours at 16 kHz or 45 minutes at 48 kHz.
     * Checked before anything is allocated, so a small 8-bit file can't decode to four times its size unbounded.
     */
    static final int MAX_SAMPLES = 128 << 20;

    /** Each μ-law byte's sample: 256 values, so a lookup costs less than decoding each byte's bits again. */
    private static final float[] MULAW = new float[256];
    /** Each A-law byte's sample. */
    private static final float[] ALAW = new float[256];

    static {
        for (int code = 0; code < 256; code++) {
            MULAW[code] = mulawLinear(code) / 32768f;
            ALAW[code] = alawLinear(code) / 32768f;
        }
    }

    private AudioDecoder() {}

    /**
     * Raw little-endian 16-bit samples, interleaved when there are several channels.
     *
     * @throws AudioFormatException for a rate or channel count out of range, or bytes that aren't whole frames
     */
    public static Audio linear16(byte[] bytes, int sampleRate, int channels) {
        if (sampleRate < 8000 || sampleRate > 384000)
            throw new AudioFormatException("sample_rate must be 8000 to 384000, not " + sampleRate);
        if (channels < 1 || channels > 32) throw new AudioFormatException("channels must be 1 to 32, not " + channels);
        int frame = 2 * channels;
        if (bytes.length % frame != 0)
            throw new AudioFormatException("linear16 audio with " + channels + " channel(s) comes in " + frame
                    + "-byte frames, and " + bytes.length + " bytes isn't a whole number of them");
        return new Audio(mix(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), capped(bytes.length / frame),
                channels, FORMAT_PCM, 16), sampleRate);
    }

    /**
     * G.711 μ-law: one byte a sample, mono, as telephone networks and SIP carry voice, and as OpenAI's Realtime API
     * takes it ({@code audio/pcmu}). Each byte is a sign, a 3-bit segment and a 4-bit step, logarithmic so that 8 bits
     * keep about 14 bits' range for quiet speech. Decoded to the 16-bit value G.711 gives it, then scaled to -1..1.
     *
     * @throws AudioFormatException for a rate out of range
     */
    public static Audio mulaw(byte[] bytes, int sampleRate) { return companded(bytes, sampleRate, MULAW); }

    /**
     * G.711 A-law: as {@link #mulaw}, in the form used outside North America and Japan ({@code audio/pcma}). Its
     * segments differ a little, and its bits are sent with every other one inverted.
     *
     * @throws AudioFormatException for a rate out of range
     */
    public static Audio alaw(byte[] bytes, int sampleRate) { return companded(bytes, sampleRate, ALAW); }

    private static Audio companded(byte[] bytes, int sampleRate, float[] table) {
        if (sampleRate < 8000 || sampleRate > 384000)
            throw new AudioFormatException("sample_rate must be 8000 to 384000, not " + sampleRate);
        float[] out = new float[capped(bytes.length)];
        for (int i = 0; i < out.length; i++) out[i] = table[bytes[i] & 0xFF];
        return new Audio(out, sampleRate);
    }

    /** G.711's 16-bit value for a μ-law byte: its bits are sent inverted, and its segments are offset by 132. */
    static int mulawLinear(int code) {
        int u = ~code & 0xFF;
        int t = (((u & 0x0F) << 3) + 0x84) << ((u & 0x70) >> 4);
        return (u & 0x80) != 0 ? 0x84 - t : t - 0x84;
    }

    /** G.711's 16-bit value for an A-law byte: its even bits are sent inverted; its first segment is linear. */
    static int alawLinear(int code) {
        int a = code ^ 0x55;
        int t = (a & 0x0F) << 4;
        int segment = (a & 0x70) >> 4;
        t = segment == 0 ? t + 8 : (t + 0x108) << (segment - 1);
        return (a & 0x80) != 0 ? t : -t;
    }

    /**
     * The format the bytes start as, of those Mauna recognises but doesn't read, by its signature: {@code MP3},
     * {@code FLAC}, {@code Ogg} (Opus or Vorbis), {@code WebM} (or Matroska), {@code MP4} (M4A, AAC), {@code AAC}
     * (ADTS) or {@code AIFF}; null for none of these. It names what a client sent when it is refused.
     */
    public static String unread(byte[] b) {
        if (b.length >= 4 && ascii(b, 0).equals("fLaC")) return "FLAC";
        if (b.length >= 4 && ascii(b, 0).equals("OggS")) return "Ogg";
        if (b.length >= 4 && (b[0] & 0xFF) == 0x1A && (b[1] & 0xFF) == 0x45 && (b[2] & 0xFF) == 0xDF
                && (b[3] & 0xFF) == 0xA3) return "WebM";
        if (b.length >= 8 && ascii(b, 4).equals("ftyp")) return "MP4";
        if (b.length >= 12 && ascii(b, 0).equals("FORM") && (ascii(b, 8).equals("AIFF") || ascii(b, 8).equals("AIFC")))
            return "AIFF";
        if (b.length >= 3 && b[0] == 'I' && b[1] == 'D' && b[2] == '3') return "MP3";   // an ID3 tag before the frames
        if (isFrameSync(b)) return (b[1] & 0xF6) == 0xF0 ? "AAC" : "MP3";   // ADTS has layer 00, MPEG audio not
        return null;
    }

    /**
     * Whether the bytes start with a bare MPEG audio or ADTS frame's sync, which {@link #unread} names too. It is only
     * 11 bits, which raw samples can start with as well, so unlike a container's signature it doesn't outweigh a
     * client that says the audio is raw.
     */
    public static boolean isFrameSync(byte[] b) {
        if (b.length < 2 || (b[0] & 0xFF) != 0xFF || (b[1] & 0xE0) != 0xE0) return false;
        return (b[1] & 0xF6) == 0xF0 || ((b[1] >> 1) & 0x3) != 0;
    }

    /** A WAV format code's name, for a refusal: the telephone codecs and MP3 are the ones clients send. */
    private static String formatName(int format) {
        return switch (format) {
            case 6 -> "A-law";
            case 7 -> "mu-law";
            case 0x55 -> "MP3";
            default -> "format " + format;
        };
    }

    /** Whether the bytes start as a WAV file does. */
    public static boolean isWav(byte[] bytes) {
        return bytes.length >= 12 && ascii(bytes, 0).equals("RIFF") && ascii(bytes, 8).equals("WAVE");
    }

    /**
     * A WAV file's audio.
     *
     * @throws UnsupportedAudioException for a WAV holding a codec other than PCM or float, such as mu-law, which is
     *                                    answered with a 415 rather than a 400
     * @throws AudioFormatException       for a file that isn't WAV, is cut short, or is out of range
     */
    public static Audio wav(byte[] bytes) {
        if (!isWav(bytes)) throw new AudioFormatException("not a WAV file");
        ByteBuffer b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        b.position(12);
        int format = -1, channels = 0, rate = 0, bits = 0;
        while (b.remaining() >= 8) {
            String id = ascii(bytes, b.position());
            b.position(b.position() + 4);
            long size = Integer.toUnsignedLong(b.getInt());
            int start = b.position();
            if (id.equals("fmt ")) {
                if (size < 16 || size > b.remaining()) throw new AudioFormatException("the WAV file's format chunk is cut short");
                format = Short.toUnsignedInt(b.getShort());
                channels = Short.toUnsignedInt(b.getShort());
                rate = b.getInt();
                b.getInt();   // byte rate
                b.getShort(); // block align
                bits = Short.toUnsignedInt(b.getShort());
                if (format == FORMAT_EXTENSIBLE) {
                    if (size < 40) throw new AudioFormatException("the WAV file's extensible format chunk is cut short");
                    b.position(start + 24);
                    format = Short.toUnsignedInt(b.getShort());   // the first two bytes of the subformat GUID
                }
            } else if (id.equals("data")) {
                if (format < 0) throw new AudioFormatException("the WAV file has no format chunk before its data");
                if (format != FORMAT_PCM && format != FORMAT_FLOAT)
                    throw new UnsupportedAudioException("WAV holding " + formatName(format)
                            + " isn't read: send PCM or 32-bit float");
                if (format == FORMAT_FLOAT ? bits != 32 : bits != 8 && bits != 16 && bits != 24 && bits != 32)
                    throw new AudioFormatException("WAV audio of " + bits + " bits a sample isn't read");
                if (channels < 1 || channels > 32) throw new AudioFormatException("a WAV file of " + channels + " channels isn't read");
                if (rate < 8000 || rate > 384000) throw new AudioFormatException("a WAV rate of " + rate + " Hz isn't read");
                // A streamed WAV may give its data size as 0 or as more than there is: read what's there.
                long available = b.remaining();
                long length = size == 0 || size > available ? available : size;
                int frame = bits / 8 * channels;
                int frames = capped(length / frame);
                ByteBuffer data = b.slice(b.position(), frames * frame).order(ByteOrder.LITTLE_ENDIAN);
                return new Audio(mix(data, frames, channels, format, bits), rate);
            }
            long next = start + size + (size & 1);   // chunks are padded to an even size
            if (next > bytes.length) break;
            b.position((int) next);
        }
        throw new AudioFormatException("the WAV file has no audio data");
    }

    private static int capped(long frames) {
        if (frames > MAX_SAMPLES)
            throw new AudioFormatException("the audio is too long: at most " + MAX_SAMPLES + " samples a request");
        return (int) frames;
    }

    private static float[] mix(ByteBuffer b, int frames, int channels, int format, int bits) {
        float[] out = new float[frames];
        for (int f = 0; f < frames; f++) {
            float sum = 0;
            for (int c = 0; c < channels; c++) sum += sample(b, format, bits);
            out[f] = sum / channels;
        }
        return out;
    }

    private static float sample(ByteBuffer b, int format, int bits) {
        if (format == FORMAT_FLOAT) {
            float v = b.getFloat();
            return Float.isFinite(v) ? Math.max(-1f, Math.min(1f, v)) : 0f;
        }
        return switch (bits) {
            case 8 -> (Byte.toUnsignedInt(b.get()) - 128) / 128f;
            case 16 -> b.getShort() / 32768f;
            case 24 -> {
                int v = Byte.toUnsignedInt(b.get()) | Byte.toUnsignedInt(b.get()) << 8 | b.get() << 16;
                yield v / 8388608f;
            }
            default -> b.getInt() / 2147483648f;
        };
    }

    private static String ascii(byte[] bytes, int at) {
        return at + 4 <= bytes.length ? new String(bytes, at, 4, StandardCharsets.US_ASCII) : "";
    }
}
