package org.liberationdata.mauna.audio;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

/** WAV files built in tests. */
public final class Wavs {

    private Wavs() {}

    /** A 16-bit PCM WAV of these samples (-1 to 1), interleaved when there are several channels. */
    public static byte[] pcm16(int rate, int channels, float... samples) {
        ByteBuffer data = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (float s : samples) data.putShort((short) Math.round(s * 32767));
        return wav(1, rate, channels, 16, data.array());
    }

    /** A WAV with this format tag, rate, channels, bits and data. */
    public static byte[] wav(int format, int rate, int channels, int bits, byte[] data) {
        ByteBuffer b = ByteBuffer.allocate(44 + data.length + (data.length & 1)).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + data.length).put("WAVE".getBytes(StandardCharsets.US_ASCII));
        b.put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) format).putShort((short) channels)
                .putInt(rate).putInt(rate * channels * bits / 8).putShort((short) (channels * bits / 8)).putShort((short) bits);
        b.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(data.length).put(data);
        return b.array();
    }
}
