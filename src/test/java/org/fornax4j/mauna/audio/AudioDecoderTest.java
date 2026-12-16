package org.fornax4j.mauna.audio;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.fornax4j.mauna.engine.Audio;

class AudioDecoderTest {

    private static final float EPS = 1e-3f;

    @Test
    void readsPcm16Mono() {
        Audio a = AudioDecoder.wav(Wavs.pcm16(16000, 1, 0f, 0.5f, -0.5f));
        assertEquals(16000, a.sampleRate());
        assertArrayEquals(new float[] {0f, 0.5f, -0.5f}, a.samples(), EPS);
    }

    @Test
    void mixesStereoToMono() {
        Audio a = AudioDecoder.wav(Wavs.pcm16(44100, 2, 0.5f, -0.5f, 1f, 0f));
        assertArrayEquals(new float[] {0f, 0.5f}, a.samples(), EPS);
    }

    @Test
    void readsFloat32() {
        ByteBuffer b = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.25f).putFloat(Float.NaN).putFloat(2f);
        Audio a = AudioDecoder.wav(Wavs.wav(3, 24000, 1, 32, b.array()));
        assertArrayEquals(new float[] {0.25f, 0f, 1f}, a.samples(), EPS);
    }

    @Test
    void readsEightAndTwentyFourBits() {
        assertArrayEquals(new float[] {0f, -1f}, AudioDecoder.wav(Wavs.wav(1, 8000, 1, 8, new byte[] {(byte) 128, 0})).samples(), EPS);
        byte[] s24 = {0, 0, 0x40, 0, 0, (byte) 0xC0};   // +0.5, -0.5
        assertArrayEquals(new float[] {0.5f, -0.5f}, AudioDecoder.wav(Wavs.wav(1, 8000, 1, 24, s24)).samples(), EPS);
    }

    @Test
    void readsAStreamedWavWhoseDataSizeIsZero() {
        byte[] wav = Wavs.pcm16(16000, 1, 0.5f, 0.5f);
        ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).putInt(40, 0);
        assertEquals(2, AudioDecoder.wav(wav).samples().length);
    }

    @Test
    void readsAWavWithAChunkBeforeItsData() {
        byte[] plain = Wavs.pcm16(16000, 1, 0.5f);
        ByteBuffer b = ByteBuffer.allocate(plain.length + 10).order(ByteOrder.LITTLE_ENDIAN);
        b.put(plain, 0, 36).put("LIST".getBytes()).putInt(1).put((byte) 'x').put((byte) 0).put(plain, 36, plain.length - 36);
        assertArrayEquals(new float[] {0.5f}, AudioDecoder.wav(b.array()).samples(), EPS);
    }

    @Test
    void refusesWhatItCantRead() {
        assertThrows(AudioFormatException.class, () -> AudioDecoder.wav("ID3 not a wav".getBytes()));
        assertThrows(UnsupportedAudioException.class, () -> AudioDecoder.wav(Wavs.wav(85, 16000, 1, 16, new byte[4])));   // MP3 in WAV
        assertThrows(AudioFormatException.class, () -> AudioDecoder.wav(Wavs.wav(1, 16000, 1, 12, new byte[4])));
        assertThrows(AudioFormatException.class, () -> AudioDecoder.wav(Arrays.copyOf(Wavs.pcm16(16000, 1, 0f), 20)));
        assertThrows(AudioFormatException.class, () -> AudioDecoder.wav(Wavs.wav(1, 4000, 1, 16, new byte[4])));
    }

    @Test
    void namesTheCodecAWavHolds() {
        java.util.Map.of(6, "A-law", 7, "mu-law", 0x55, "MP3", 2, "format 2").forEach((format, name) -> {
            String m = assertThrows(UnsupportedAudioException.class,
                    () -> AudioDecoder.wav(Wavs.wav(format, 8000, 1, 8, new byte[4]))).getMessage();
            assertTrue(m.startsWith("WAV holding " + name + " isn't read"), m);
        });
    }

    @Test
    void aFrameSyncNeedsALayerOrADTS() {
        assertEquals("AAC", AudioDecoder.unread(new byte[] {(byte) 0xFF, (byte) 0xF9}));   // MPEG-2 ADTS
        assertEquals("MP3", AudioDecoder.unread(new byte[] {(byte) 0xFF, (byte) 0xE3}));   // MPEG 2.5 layer III
        assertEquals("AIFF", AudioDecoder.unread("FORM\0\0\0\0AIFC".getBytes()));
        assertFalse(AudioDecoder.isFrameSync(new byte[] {(byte) 0xFF, (byte) 0xE0}));   // MPEG 2.5, reserved layer
        assertFalse(AudioDecoder.isFrameSync(new byte[] {(byte) 0xFF, (byte) 0xC0}));   // only 10 bits of sync
        assertFalse(AudioDecoder.isFrameSync(new byte[] {(byte) 0xFF}));
        assertEquals(null, AudioDecoder.unread(new byte[] {(byte) 0xFF, (byte) 0xE0}));
    }

    @Test
    void readsRawLinear16() {
        byte[] raw = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putShort((short) 16384).putShort((short) -16384).array();
        Audio a = AudioDecoder.linear16(raw, 16000, 1);
        assertArrayEquals(new float[] {0.5f, -0.5f}, a.samples(), EPS);
        assertEquals(1, AudioDecoder.linear16(raw, 16000, 2).samples().length);
    }

    @Test
    void refusesRawLinear16ThatIsntWholeFrames() {
        assertThrows(AudioFormatException.class, () -> AudioDecoder.linear16(new byte[3], 16000, 1));
        assertThrows(AudioFormatException.class, () -> AudioDecoder.linear16(new byte[2], 16000, 2));
        assertThrows(AudioFormatException.class, () -> AudioDecoder.linear16(new byte[2], 100, 1));
        assertThrows(AudioFormatException.class, () -> AudioDecoder.linear16(new byte[2], 16000, 0));
    }

    @Test
    void decodesMuLawAsG711Has() {
        assertEquals(0, AudioDecoder.mulawLinear(0xFF));
        assertEquals(0, AudioDecoder.mulawLinear(0x7F));   // negative zero
        assertEquals(-32124, AudioDecoder.mulawLinear(0x00));
        assertEquals(32124, AudioDecoder.mulawLinear(0x80));
        assertEquals(-8, AudioDecoder.mulawLinear(0x7E));   // the smallest step
        for (int code = 0; code < 256; code++)
            assertEquals(g711MuLaw(code), AudioDecoder.mulawLinear(code), "code " + code);
    }

    @Test
    void decodesALawAsG711Has() {
        assertEquals(8, AudioDecoder.alawLinear(0xD5));
        assertEquals(-8, AudioDecoder.alawLinear(0x55));
        assertEquals(-32256, AudioDecoder.alawLinear(0x2A));
        assertEquals(32256, AudioDecoder.alawLinear(0xAA));
        for (int code = 0; code < 256; code++)
            assertEquals(g711ALaw(code), AudioDecoder.alawLinear(code), "code " + code);
    }

    @Test
    void readsRawG711AsFloats() {
        byte[] codes = new byte[256];
        for (int i = 0; i < 256; i++) codes[i] = (byte) i;
        Audio mu = AudioDecoder.mulaw(codes, 8000);
        Audio a = AudioDecoder.alaw(codes, 8000);
        assertEquals(8000, mu.sampleRate());
        assertEquals(8000, a.sampleRate());
        for (int code = 0; code < 256; code++) {
            assertEquals(g711MuLaw(code) / 32768f, mu.samples()[code], 0f, "mu-law code " + code);
            assertEquals(g711ALaw(code) / 32768f, a.samples()[code], 0f, "A-law code " + code);
        }
        assertArrayEquals(new float[] {0f, -32124 / 32768f}, AudioDecoder.mulaw(new byte[] {(byte) 0xFF, 0}, 8000).samples(), 0f);
        assertEquals(0, AudioDecoder.mulaw(new byte[0], 8000).samples().length);
    }

    @Test
    void refusesG711AtARateOutOfRange() {
        assertThrows(AudioFormatException.class, () -> AudioDecoder.mulaw(new byte[2], 100));
        assertThrows(AudioFormatException.class, () -> AudioDecoder.alaw(new byte[2], 100));
        assertThrows(AudioFormatException.class, () -> AudioDecoder.mulaw(new byte[2], 400000));
        assertThrows(AudioFormatException.class, () -> AudioDecoder.alaw(new byte[2], 400000));
    }

    /**
     * μ-law as G.711's tables describe it, worked out another way than the decoder's: the byte inverted is a sign, a
     * 3-bit exponent and a 4-bit mantissa, for a 14-bit magnitude of (2m + 33) * 2^e - 33, shifted to 16 bits.
     */
    private static int g711MuLaw(int code) {
        int inverted = ~code & 0xFF;
        boolean negative = (inverted & 0x80) != 0;
        int exponent = (inverted >> 4) & 7;
        int mantissa = inverted & 0xF;
        int magnitude = ((2 * mantissa + 33) * (1 << exponent) - 33) * 4;
        return negative ? -magnitude : magnitude;
    }

    /**
     * A-law as G.711's tables describe it: the byte with its even bits inverted is a sign (set for positive), a 3-bit
     * exponent and a 4-bit mantissa, for a 13-bit magnitude of 2m + 1 in the first segment and (2m + 33) * 2^(e - 1)
     * after, each the middle of its step, shifted to 16 bits.
     */
    private static int g711ALaw(int code) {
        int a = code ^ 0x55;
        boolean positive = (a & 0x80) != 0;
        int exponent = (a >> 4) & 7;
        int mantissa = a & 0xF;
        int magnitude = (exponent == 0 ? 2 * mantissa + 1 : (2 * mantissa + 33) * (1 << (exponent - 1))) * 8;
        return positive ? magnitude : -magnitude;
    }

    @Test
    void knowsAWav() {
        assertTrue(AudioDecoder.isWav(Wavs.pcm16(16000, 1, 0f)));
        assertFalse(AudioDecoder.isWav(new byte[] {1, 2, 3}));
    }

    @Test
    void refusesAudioOverTheSampleCapBeforeDecodingIt() {
        // 8-bit mono: one byte a sample, so a body just over the cap would decode to four times its size
        byte[] wav = Wavs.wav(1, 8000, 1, 8, new byte[AudioDecoder.MAX_SAMPLES + 1]);
        AudioFormatException e = assertThrows(AudioFormatException.class, () -> AudioDecoder.wav(wav));
        assertTrue(e.getMessage().contains("too long"), e.getMessage());
    }

    @Test
    void readsAnExtensibleWavByItsSubformat() {
        ByteBuffer b = ByteBuffer.allocate(12 + 48 + 8 + 2).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes()).putInt(b.capacity() - 8).put("WAVE".getBytes());
        b.put("fmt ".getBytes()).putInt(40).putShort((short) 0xFFFE).putShort((short) 1).putInt(16000).putInt(32000)
                .putShort((short) 2).putShort((short) 16).putShort((short) 22).putShort((short) 16).putInt(4)
                .putShort((short) 1).put(new byte[14]);   // KSDATAFORMAT_SUBTYPE_PCM: the rest of the GUID isn't read
        b.put("data".getBytes()).putInt(2).putShort((short) 16384);
        assertArrayEquals(new float[] {0.5f}, AudioDecoder.wav(b.array()).samples(), EPS);
        byte[] cut = Arrays.copyOf(b.array(), 12 + 8 + 16);
        ByteBuffer.wrap(cut).order(ByteOrder.LITTLE_ENDIAN).putInt(16, 16);   // extensible, but a 16-byte chunk
        assertThrows(AudioFormatException.class, () -> AudioDecoder.wav(cut));
    }
}
