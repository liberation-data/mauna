package org.liberationdata.mauna.audio;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.engine.Audio;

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
