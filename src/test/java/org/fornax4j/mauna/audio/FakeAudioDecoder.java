package org.fornax4j.mauna.audio;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.fornax4j.api.plugin.AudioDecoder;
import org.fornax4j.api.plugin.DecodeOptions;
import org.fornax4j.api.plugin.DecodedAudio;

/**
 * A Fornax4j server's decoder, for tests: it answers each input with what {@code answer} gives, or throws what it
 * throws, and keeps the options it was asked with. It offers the formats of Fornax4j's LGPL ffmpeg build.
 */
public final class FakeAudioDecoder implements AudioDecoder {

    public static final Set<String> CONTAINERS = Set.of("ogg", "matroska", "mp3", "flac", "wav");
    public static final Set<String> CODECS = Set.of("opus", "vorbis", "flac", "mp3", "mp3float", "pcm_s16le",
            "pcm_mulaw", "pcm_alaw");

    private final Supplier<DecodedAudio> answer;
    private final Set<String> containers, codecs;
    public final List<DecodeOptions> asked = new ArrayList<>();

    public FakeAudioDecoder(Supplier<DecodedAudio> answer) { this(answer, CONTAINERS, CODECS); }

    public FakeAudioDecoder(Supplier<DecodedAudio> answer, Set<String> containers, Set<String> codecs) {
        this.answer = answer;
        this.containers = containers;
        this.codecs = codecs;
    }

    /** One second of 16 kHz mono silence, whatever the input. */
    public static FakeAudioDecoder silence() { return new FakeAudioDecoder(() -> new DecodedAudio(new float[16000], 16000, 1)); }

    @Override
    public DecodedAudio decode(byte[] input, DecodeOptions options) {
        asked.add(options);
        return answer.get();
    }

    @Override public Set<String> containers() { return containers; }
    @Override public Set<String> codecs() { return codecs; }
}
