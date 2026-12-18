package org.fornax4j.mauna.audio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
import java.util.Optional;
import org.fornax4j.api.plugin.AudioDecodeException;
import org.fornax4j.mauna.engine.Audio;
import org.junit.jupiter.api.Test;

/** {@link AudioReader#readFile}: an audio file, as a speak socket's client adds a working sound. */
class AudioReaderTest {

    @Test
    void aWavIsReadHere() {
        Audio a = AudioReader.none().readFile(Wavs.pcm16(8000, 1, 0.5f, -0.5f), Duration.ofSeconds(31));
        assertEquals(8000, a.sampleRate());
        assertEquals(2, a.samples().length);
    }

    @Test
    void bytesThatArentAFileAreRefusedSayingWhatIsRead() {
        assertEquals("this isn't an audio file Mauna reads: send a WAV file", assertThrows(AudioFormatException.class,
                () -> AudioReader.none().readFile(new byte[] {1, 2, 3, 4}, Duration.ofSeconds(31))).getMessage());
    }

    @Test
    void aCompressedFileWithNoDecoderIsRefused() {
        byte[] ogg = "OggS\0\2\0\0\0\0\0\0\0\0".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        assertEquals("Ogg audio isn't read: send a WAV file", assertThrows(UnsupportedAudioException.class,
                () -> AudioReader.none().readFile(ogg, Duration.ofSeconds(31))).getMessage());
    }

    private static final byte[] OGG = "OggS\0\2\0\0\0\0\0\0\0\0".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);

    private static AudioReader decoding(FakeAudioDecoder d) { return new AudioReader(new HostAudio(() -> Optional.of(d), 1 << 20)); }

    @Test
    void aCompressedFileGoesToTheServersDecoderNoFurtherThanTheLongestAsked() {
        FakeAudioDecoder d = FakeAudioDecoder.silence();
        Audio a = decoding(d).readFile(OGG, Duration.ofSeconds(31));
        assertEquals(16000, a.samples().length);
        assertEquals(Duration.ofSeconds(31), d.asked.get(0).maxDuration());
        assertEquals(31L * 16000 * 4, d.asked.get(0).maxDecodedBytes(), "31 s of 16 kHz floats, not an hour's");
    }

    @Test
    void withTheServersDecoderARefusalNamesWhatItReads() {
        FakeAudioDecoder refusing = new FakeAudioDecoder(() -> {
            throw new AudioDecodeException(AudioDecodeException.Reason.UNSUPPORTED_FORMAT, "the server's own words");
        });
        assertEquals("Ogg audio isn't read: send WAV, MP3, FLAC, or Opus or Vorbis in Ogg or WebM",
                assertThrows(UnsupportedAudioException.class,
                        () -> decoding(refusing).readFile(OGG, Duration.ofSeconds(31))).getMessage());
        assertEquals("this isn't an audio file Mauna reads: send WAV, MP3, FLAC, or Opus or Vorbis in Ogg or WebM",
                assertThrows(AudioFormatException.class, () -> decoding(FakeAudioDecoder.silence())
                        .readFile(new byte[] {1, 2, 3, 4}, Duration.ofSeconds(31))).getMessage());
    }
}
