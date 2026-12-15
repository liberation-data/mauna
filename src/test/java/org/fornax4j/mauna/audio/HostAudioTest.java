package org.fornax4j.mauna.audio;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.plugin.AudioDecodeException;
import org.fornax4j.api.plugin.DecodeOptions;
import org.fornax4j.api.plugin.DecodedAudio;
import org.fornax4j.mauna.engine.Audio;

class HostAudioTest {

    private static HostAudio host(FakeAudioDecoder d) { return new HostAudio(() -> Optional.of(d), 1234); }

    @Test
    void asksFor16kMonoAnHourAtMostAndOnlyTheFormatsMaunaPromises() {
        FakeAudioDecoder d = FakeAudioDecoder.silence();
        Audio a = host(d).decode(host(d).decoder().orElseThrow(), new byte[] {1});
        assertEquals(16000, a.sampleRate());
        assertEquals(16000, a.samples().length);
        DecodeOptions o = d.asked.get(0);
        assertEquals(16000, o.sampleRate());
        assertEquals(1, o.channels());
        assertEquals(Duration.ofHours(1), o.maxDuration());
        assertEquals(3600L * 16000 * 4, o.maxDecodedBytes());
        assertEquals(1234, o.maxInputBytes());
        assertEquals(Duration.ofMinutes(2), o.timeLimit());
        assertEquals(Set.of("ogg", "matroska", "mp3", "flac", "wav"), o.containers());
        // the server's PCM codecs are left out: Mauna reads WAV's PCM itself
        assertEquals(Set.of("opus", "vorbis", "flac", "mp3", "mp3float", "pcm_mulaw", "pcm_alaw"), o.codecs());
    }

    @Test
    void onlyWhatTheServerReadsIsAskedForSinceAnUnknownNameIsRefused() {
        FakeAudioDecoder d = new FakeAudioDecoder(() -> new DecodedAudio(new float[1], 16000, 1), Set.of("ogg", "avi"),
                Set.of("opus", "h264"));
        host(d).decode(d, new byte[] {1});
        assertEquals(Set.of("ogg"), d.asked.get(0).containers());
        assertEquals(Set.of("opus"), d.asked.get(0).codecs());
    }

    @Test
    void aDecoderOfNoneOfMaunasFormatsIsNoneSinceAskingForNoneWouldBeAskingForAll() {
        FakeAudioDecoder video = new FakeAudioDecoder(() -> { throw new AssertionError(); }, Set.of("avi"),
                Set.of("opus"));
        assertEquals(Optional.empty(), host(video).decoder());
        FakeAudioDecoder noCodec = new FakeAudioDecoder(() -> { throw new AssertionError(); }, Set.of("ogg"),
                Set.of("h264"));
        assertEquals(Optional.empty(), host(noCodec).decoder());
        assertEquals(Optional.empty(), HostAudio.none().decoder());
    }

    @Test
    void theServerIsAskedEachTimeSoADecoderItCouldntYetGiveComesLater() {
        FakeAudioDecoder d = FakeAudioDecoder.silence();
        boolean[] ready = {false};
        HostAudio h = new HostAudio(() -> ready[0] ? Optional.of(d) : Optional.empty(), 1);
        assertEquals(Optional.empty(), h.decoder());
        ready[0] = true;
        assertEquals(Optional.of(d), h.decoder());
    }

    @Test
    void eachRefusalBecomesMaunasOwn() {
        Map<AudioDecodeException.Reason, Class<? extends RuntimeException>> expected = Map.of(
                AudioDecodeException.Reason.UNSUPPORTED_FORMAT, UnsupportedAudioException.class,
                AudioDecodeException.Reason.CORRUPT, AudioFormatException.class,
                AudioDecodeException.Reason.DECODER_CRASHED, AudioFormatException.class,
                AudioDecodeException.Reason.TOO_LONG, AudioTooLongException.class,
                AudioDecodeException.Reason.TOO_LARGE, AudioTooLongException.class,
                AudioDecodeException.Reason.TIMED_OUT, AudioDecoderUnavailableException.class);
        assertEquals(AudioDecodeException.Reason.values().length, expected.size());
        expected.forEach((reason, type) -> {
            FakeAudioDecoder d = new FakeAudioDecoder(() -> { throw new AudioDecodeException(reason, "why"); });
            RuntimeException e = assertThrows(type, () -> host(d).decode(d, new byte[] {1}), reason.name());
            assertTrue(e.getMessage().endsWith("why"), e.getMessage());
        });
    }

    @Test
    void aClosedDecoderIsUnavailableNotABug() {
        FakeAudioDecoder d = new FakeAudioDecoder(() -> { throw new IllegalStateException("the server is stopping"); });
        AudioDecoderUnavailableException e = assertThrows(AudioDecoderUnavailableException.class,
                () -> host(d).decode(d, new byte[] {1}));
        assertEquals("the server is stopping", e.getMessage());
    }

    @Test
    void stereoTheDecoderGaveIsMixedToMono() {
        FakeAudioDecoder d = new FakeAudioDecoder(() -> new DecodedAudio(new float[] {1, 0, 0.5f, 0.5f}, 16000, 2));
        assertArrayEquals(new float[] {0.5f, 0.5f}, host(d).decode(d, new byte[] {1}).samples());
    }

    @Test
    void sendsTheContainersItAsksForAndNoOther() {
        for (String f : new String[] {"MP3", "FLAC", "Ogg", "WebM"}) assertTrue(HostAudio.sends(f), f);
        for (String f : new String[] {"MP4", "AAC", "AIFF"}) assertEquals(false, HostAudio.sends(f), f);
    }
}
