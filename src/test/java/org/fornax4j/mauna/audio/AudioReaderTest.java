package org.fornax4j.mauna.audio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Duration;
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
}
