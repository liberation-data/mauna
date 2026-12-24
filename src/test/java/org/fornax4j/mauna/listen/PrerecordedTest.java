package org.fornax4j.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.plugin.AudioDecodeException;
import org.fornax4j.mauna.audio.FakeAudioDecoder;
import org.fornax4j.mauna.audio.HostAudio;
import org.fornax4j.mauna.audio.Wavs;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.FakeVoiceEngines;
import org.fornax4j.mauna.engine.Transcript;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.stats.Stats;
import org.fornax4j.mauna.usage.Usage;
import tools.jackson.databind.JsonNode;

class PrerecordedTest {

    private static final InstantSource CLOCK = InstantSource.fixed(Instant.parse("2026-12-10T00:00:00Z"));
    private static final byte[] WAV = Wavs.pcm16(16000, 1, new float[16000]);   // one second

    private static FakeVoiceEngines engines() {
        return new FakeVoiceEngines(List.of(new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)))
                .transcribing(samples -> new Transcript("Hello, Tierra.", "en", List.of(
                        new Transcript.Word("Hello,", 0.0, 0.4, null), new Transcript.Word("Tierra.", 0.5, 0.9, 0.5))));
    }

    private static JsonNode json(Reply r) { return Reply.JSON.readTree(r.json()); }

    @Test
    void answersInDeepgramsShape() {
        Reply r = new Prerecorded(engines(), null, CLOCK, new Stats()).handle(Map.of("model", List.of("nova-3"),
                "punctuate", List.of("true")), "audio/wav", WAV);
        assertEquals(200, r.status());
        JsonNode root = json(r);
        JsonNode meta = root.get("metadata");
        assertEquals("2026-12-10T00:00:00Z", meta.get("created").asString());
        assertEquals(1.0, meta.get("duration").asDouble(), 1e-9);
        assertEquals(1, meta.get("channels").asInt());
        String uuid = meta.get("models").get(0).asString();
        assertEquals(36, uuid.length());   // a UUID, as Deepgram's, the model's name under it
        assertEquals("whisper", meta.get("model_info").get(uuid).get("name").asString());
        assertEquals(64, meta.get("sha256").asString().length());
        JsonNode alt = root.get("results").get("channels").get(0).get("alternatives").get(0);
        assertEquals("Hello, Tierra.", alt.get("transcript").asString());
        assertEquals(0.75, alt.get("confidence").asDouble(), 1e-9);
        JsonNode w = alt.get("words").get(1);
        assertEquals("tierra", w.get("word").asString());
        assertEquals("Tierra.", w.get("punctuated_word").asString());
        assertEquals(0.5, w.get("start").asDouble());
        assertEquals(0.9, w.get("end").asDouble());
        assertEquals(1.0, alt.get("words").get(0).get("confidence").asDouble());
        assertFalse(root.get("results").get("channels").get(0).has("detected_language"));
    }

    @Test
    void withoutPunctuateTheTextIsPlain() {
        JsonNode alt = json(new Prerecorded(engines(), null, CLOCK, new Stats()).handle(Map.of(), "audio/wav", WAV))
                .get("results").get("channels").get(0).get("alternatives").get(0);
        assertEquals("hello tierra", alt.get("transcript").asString());
        assertFalse(alt.get("words").get(0).has("punctuated_word"));   // as Deepgram: none without punctuate
    }

    @Test
    void replacesInTheTranscriptAndWords() {
        JsonNode alt = json(new Prerecorded(engines(), null, CLOCK, new Stats()).handle(Map.of("replace", List.of("tierra:Terra"),
                "smart_format", List.of("true")), "audio/wav", WAV))
                .get("results").get("channels").get(0).get("alternatives").get(0);
        assertEquals("Hello, Terra.", alt.get("transcript").asString());
        assertEquals("Terra.", alt.get("words").get(1).get("punctuated_word").asString());
        assertEquals("terra", alt.get("words").get(1).get("word").asString());
    }

    @Test
    void withoutPunctuateTheWordsAreReplacedAsTheTranscriptIs() {
        // A find with capitals matches only that case; the plain transcript is lower case, so it mustn't match the
        // words either, or the two disagree.
        JsonNode alt = json(new Prerecorded(engines(), null, CLOCK, new Stats()).handle(Map.of("replace", List.of("Tierra:Terra")),
                "audio/wav", WAV)).get("results").get("channels").get(0).get("alternatives").get(0);
        assertEquals("hello tierra", alt.get("transcript").asString());
        assertEquals("tierra", alt.get("words").get(1).get("word").asString());
    }

    @Test
    void saysTheDetectedLanguageWhenAsked() {
        FakeVoiceEngines e = engines();
        JsonNode channel = json(new Prerecorded(e, null, CLOCK, new Stats()).handle(Map.of("detect_language", List.of("true"),
                "language", List.of("fr")), "audio/wav", WAV)).get("results").get("channels").get(0);
        assertEquals("en", channel.get("detected_language").asString());
    }

    @Test
    void readsRawLinear16() {
        Reply r = new Prerecorded(engines(), null, CLOCK, new Stats()).handle(Map.of("encoding", List.of("linear16"),
                "sample_rate", List.of("16000")), "application/octet-stream", new byte[32000]);
        assertEquals(200, r.status());
        assertEquals(1.0, json(r).get("metadata").get("duration").asDouble(), 1e-9);
    }

    @Test
    void aWavIsReadByItsHeaderEvenWithAnEncodingNamed() {
        // Clients written for the streaming API often send encoding and sample_rate along with a WAV.
        Reply r = new Prerecorded(engines(), null, CLOCK, new Stats()).handle(Map.of("encoding", List.of("linear16"),
                "sample_rate", List.of("16000")), "audio/wav", WAV);
        assertEquals(1.0, json(r).get("metadata").get("duration").asDouble(), 1e-9);
    }

    @Test
    void aConfiguredModelThatIsntThereIsTheServersFault() {
        // The client asked for nova-3; a typo in MAUNA_LISTEN_MODEL is not theirs to fix.
        assertEquals(500, new Prerecorded(engines(), "whsiper", CLOCK, new Stats()).handle(Map.of("model", List.of("nova-3")),
                "audio/wav", WAV).status());
    }

    @Test
    void refusesWhatItCantUse() {
        Prerecorded p = new Prerecorded(engines(), null, CLOCK, new Stats());
        assertEquals(400, p.handle(Map.of(), "application/json", "{\"url\":\"http://x\"}".getBytes()).status());
        assertEquals(400, p.handle(Map.of(), "audio/wav", new byte[0]).status());
        assertEquals(415, p.handle(Map.of(), "audio/mpeg", "ID3...".getBytes()).status());
        assertEquals(415, p.handle(Map.of("encoding", List.of("opus")), null, new byte[4]).status());
        assertEquals(400, p.handle(Map.of(), "audio/wav", new byte[] {1, 2, 3, 4}).status());   // no known format
        assertEquals(400, p.handle(Map.of("encoding", List.of("linear16")), null, new byte[4]).status());
        assertEquals(400, p.handle(Map.of("sample_rate", List.of("x")), "audio/wav", WAV).status());
        assertEquals(400, p.handle(Map.of(), "audio/wav", Wavs.pcm16(16000, 1)).status());
        JsonNode err = json(p.handle(Map.of(), "audio/wav", new byte[] {1, 2, 3, 4}));
        assertEquals("Bad Request", err.get("err_code").asString());
        assertTrue(err.has("err_msg") && err.has("request_id"));
    }

    @Test
    void engineFailuresBecomeStatuses() {
        for (var c : List.of(List.of(EngineException.Reason.NO_ROOM, 503), List.of(EngineException.Reason.NOT_LOADED, 409),
                List.of(EngineException.Reason.FAILED, 500), List.of(EngineException.Reason.BAD_REQUEST, 400),
                List.of(EngineException.Reason.UNKNOWN_MODEL, 400), List.of(EngineException.Reason.REFUSED, 403),
                List.of(EngineException.Reason.UNDECIDED, 503))) {
            FakeVoiceEngines e = engines().transcribing(s -> {
                throw new EngineException((EngineException.Reason) c.get(0), "no", null);
            });
            assertEquals(c.get(1), new Prerecorded(e, null, CLOCK, new Stats()).handle(Map.of(), "audio/wav", WAV).status());
        }
    }

    @Test
    void eachTranscriptionIsTimedFailuresToo() {
        Stats stats = new Stats();
        assertEquals(200, new Prerecorded(engines(), null, CLOCK, stats).handle(Map.of(), "audio/wav", WAV).status());
        FakeVoiceEngines busy = engines().transcribing(s -> {
            throw new EngineException(EngineException.Reason.NO_ROOM, "no", null);
        });
        assertEquals(503, new Prerecorded(busy, null, CLOCK, stats).handle(Map.of(), "audio/wav", WAV).status());
        FakeVoiceEngines broken = engines().transcribing(s -> {
            throw new IllegalStateException("bug");
        });
        Prerecorded p = new Prerecorded(broken, null, CLOCK, stats);
        assertThrows(IllegalStateException.class, () -> p.handle(Map.of(), "audio/wav", WAV));
        // Audio Mauna can't read never reached a model, so it says nothing of one's speed.
        assertEquals(415, p.handle(Map.of(), "audio/mpeg", "ID3...".getBytes()).status());
        JsonNode whisper = stats.snapshot().get("stats").get(0);
        assertEquals(3, whisper.get("requests").asLong());
        assertEquals(2, whisper.get("failed").asLong());
        assertEquals(1.0, whisper.get("audio_seconds").asDouble(), 1e-9);
    }

    @Test
    void noModelThatTranscribesIsABadRequest() {
        FakeVoiceEngines none = new FakeVoiceEngines(List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)));
        assertEquals(400, new Prerecorded(none, null, CLOCK, new Stats()).handle(Map.of(), "audio/wav", WAV).status());
    }

    /** What a meter was told. */
    private static final class Counted implements Usage.Meter {
        int served;
        double heard;

        @Override public void served() { served++; }
        @Override public void heard(double seconds) { heard += seconds; }
        @Override public void spoke(long characters) { throw new AssertionError("a transcription speaks nothing"); }
    }

    @Test
    void onlyARequestServedIsMeteredAsDeepgramBillsWhatItTranscribes() {
        Counted ok = new Counted();
        assertEquals(200, new Prerecorded(engines(), null, CLOCK, new Stats()).handle(Map.of(), "audio/wav", WAV, ok)
                .status());
        assertEquals(1, ok.served);
        assertEquals(1.0, ok.heard, 1e-9);
        Counted badAudio = new Counted();
        assertEquals(400, new Prerecorded(engines(), null, CLOCK, new Stats()).handle(Map.of(), "audio/wav",
                new byte[] {1, 2, 3}, badAudio).status());
        FakeVoiceEngines failing = engines().transcribing(samples -> {
            throw new EngineException(EngineException.Reason.FAILED, "out of memory", null);
        });
        Counted failed = new Counted();
        assertEquals(500, new Prerecorded(failing, null, CLOCK, new Stats()).handle(Map.of(), "audio/wav", WAV, failed)
                .status());
        for (Counted refused : List.of(badAudio, failed)) {
            assertEquals(0, refused.served);
            assertEquals(0, refused.heard);
        }
    }

    @Test
    void anErrorFromTheEngineIsRecordedAsAFailureAndRethrown() {
        org.fornax4j.mauna.engine.FakeVoiceEngines dying = new org.fornax4j.mauna.engine.FakeVoiceEngines(
                List.of(new org.fornax4j.mauna.engine.VoiceModel("whisper",
                        java.util.Set.of(org.fornax4j.mauna.engine.VoiceModel.Kind.TRANSCRIPTION), true)))
                .transcribing(s -> { throw new UnsatisfiedLinkError("libwhisper"); });
        Stats stats = new Stats();
        org.junit.jupiter.api.Assertions.assertThrows(UnsatisfiedLinkError.class,
                () -> new Prerecorded(dying, null, CLOCK, stats).handle(Map.of(), "audio/wav", WAV));
        assertTrue(stats.snapshot().toString().contains("\"failed\":1"), stats.snapshot().toString());
    }

    @Test
    void compressedAudioIsA415ThatNamesItAndWhatIsRead() {
        Prerecorded p = new Prerecorded(engines(), null, CLOCK, new Stats());
        java.util.Map<String, byte[]> samples = new java.util.LinkedHashMap<>();
        samples.put("MP3", new byte[] {'I', 'D', '3', 4, 0});
        samples.put("MP3 ", new byte[] {(byte) 0xFF, (byte) 0xFB, (byte) 0x90, 0});   // a bare MPEG-1 layer III frame
        samples.put("FLAC", "fLaC\0\0\0\"".getBytes());
        samples.put("Ogg", "OggS\0\2".getBytes());
        samples.put("WebM", new byte[] {0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 1});
        samples.put("MP4", new byte[] {0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'M', '4', 'A', ' '});
        samples.put("AAC", new byte[] {(byte) 0xFF, (byte) 0xF1, 0x50, (byte) 0x80});
        samples.put("AIFF", "FORM\0\0\0\0AIFF".getBytes());
        samples.forEach((name, bytes) -> {
            Reply r = p.handle(Map.of(), null, bytes);
            assertEquals(415, r.status(), name);
            assertTrue(r.json().contains(name.strip() + " audio isn't read") && r.json().contains("send WAV"), r.json());
        });
        // Raw linear16 that happens to start like a frame header is read as what the client says it is.
        Reply raw = p.handle(Map.of("encoding", List.of("linear16"), "sample_rate", List.of("16000")), null,
                new byte[] {(byte) 0xFF, (byte) 0xFB, 0, 0});
        assertEquals(200, raw.status(), raw.json());
        // A container's signature is no frame header: it wins over an encoding=linear16 sent out of habit, as WAV's does.
        Reply flac = p.handle(Map.of("encoding", List.of("linear16"), "sample_rate", List.of("16000")), null,
                "fLaC\0\0\0\"".getBytes());
        assertEquals(415, flac.status(), flac.json());
    }

    @Test
    void aWavHoldingATelephoneCodecIsA415ThatNamesIt() {
        Prerecorded p = new Prerecorded(engines(), null, CLOCK, new Stats());
        Reply r = p.handle(Map.of(), "audio/wav", org.fornax4j.mauna.audio.Wavs.wav(7, 8000, 1, 8, new byte[8]));
        assertEquals(415, r.status(), r.json());
        assertTrue(r.json().contains("WAV holding mu-law isn't read"), r.json());
    }

    /** A Prerecorded with the server's decoder {@code d}. */
    private static Prerecorded decoding(FakeAudioDecoder d) {
        return new Prerecorded(engines(), null, CLOCK, new Stats(), new HostAudio(() -> Optional.of(d), 1 << 20));
    }

    @Test
    void withTheServersDecoderMp3FlacOggAndWebmAreTranscribed() {
        java.util.Map<String, byte[]> samples = new java.util.LinkedHashMap<>();
        samples.put("MP3", new byte[] {'I', 'D', '3', 4, 0});
        samples.put("bare MP3", new byte[] {(byte) 0xFF, (byte) 0xFB, (byte) 0x90, 0});
        samples.put("FLAC", "fLaC\0\0\0\"".getBytes());
        samples.put("Ogg", "OggS\0\2".getBytes());
        samples.put("WebM", new byte[] {0x1A, 0x45, (byte) 0xDF, (byte) 0xA3, 1});
        samples.forEach((name, bytes) -> {
            FakeAudioDecoder d = FakeAudioDecoder.silence();
            Reply r = decoding(d).handle(Map.of(), null, bytes);
            assertEquals(200, r.status(), name + ": " + r.json());
            assertEquals(1, d.asked.size(), name);
            assertEquals(1.0, json(r).get("metadata").get("duration").asDouble(), 1e-9);
        });
    }

    @Test
    void withTheServersDecoderAWavHoldingATelephoneCodecGoesToIt() {
        FakeAudioDecoder d = FakeAudioDecoder.silence();
        Reply r = decoding(d).handle(Map.of(), "audio/wav", Wavs.wav(7, 8000, 1, 8, new byte[8]));
        assertEquals(200, r.status(), r.json());
        assertEquals(1, d.asked.size());
        // PCM it reads itself
        assertEquals(200, decoding(d).handle(Map.of(), "audio/wav", WAV).status());
        assertEquals(1, d.asked.size());
    }

    @Test
    void withTheServersDecoderWhatItDoesntReadStaysA415NamingWhatIsRead() {
        FakeAudioDecoder d = FakeAudioDecoder.silence();
        Prerecorded p = decoding(d);
        java.util.Map<String, byte[]> samples = new java.util.LinkedHashMap<>();
        samples.put("MP4", new byte[] {0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'M', '4', 'A', ' '});
        samples.put("AAC", new byte[] {(byte) 0xFF, (byte) 0xF1, 0x50, (byte) 0x80});
        samples.put("AIFF", "FORM\0\0\0\0AIFF".getBytes());
        samples.forEach((name, bytes) -> {
            Reply r = p.handle(Map.of(), null, bytes);
            assertEquals(415, r.status(), name);
            assertTrue(r.json().contains(name + " audio isn't read: send WAV, MP3, FLAC, Opus or Vorbis in Ogg or WebM"),
                    r.json());
        });
        assertEquals(415, p.handle(Map.of("encoding", List.of("opus")), null, new byte[4]).status());
        assertTrue(d.asked.isEmpty());
        // raw linear16 that starts like a frame header is still what the client says it is
        Reply raw = p.handle(Map.of("encoding", List.of("linear16"), "sample_rate", List.of("16000")), null,
                new byte[] {(byte) 0xFF, (byte) 0xFB, 0, 0});
        assertEquals(200, raw.status(), raw.json());
        assertTrue(d.asked.isEmpty());
    }

    @Test
    void aContainersSignatureWinsOverTheEncodingNamedAsAWavHeaderDoes() {
        // clients often send encoding with a file too: Ogg's signature is the file's own word, as a WAV header is
        FakeAudioDecoder d = FakeAudioDecoder.silence();
        for (String encoding : new String[] {"linear16", "opus"}) {
            Reply r = decoding(d).handle(Map.of("encoding", List.of(encoding), "sample_rate", List.of("16000")), null,
                    "OggS\0\2".getBytes());
            assertEquals(200, r.status(), encoding + ": " + r.json());
        }
        assertEquals(2, d.asked.size());
        // without the server's decoder it is refused as the Ogg it is, not read as raw linear16
        Reply none = new Prerecorded(engines(), null, CLOCK, new Stats()).handle(
                Map.of("encoding", List.of("linear16"), "sample_rate", List.of("16000")), null, "OggS\0\2".getBytes());
        assertEquals(415, none.status(), none.json());
        assertTrue(none.json().contains("Ogg audio isn't read: send WAV, or raw linear16"), none.json());
    }

    @Test
    void rawAudioOfAnotherEncodingThatStartsLikeAFrameHeaderIsntSentToTheServersDecoderAsMp3() {
        // μ-law silence is 0xFF bytes, which a bare MPEG frame's sync matches: the encoding the client names wins
        FakeAudioDecoder d = FakeAudioDecoder.silence();
        byte[] silence = new byte[64];
        java.util.Arrays.fill(silence, (byte) 0xFF);
        Reply r = decoding(d).handle(Map.of("encoding", List.of("mulaw"), "sample_rate", List.of("8000")), null,
                silence);
        assertEquals(415, r.status(), r.json());
        assertTrue(r.json().contains("encoding mulaw isn't read"), r.json());
        assertTrue(d.asked.isEmpty());
    }

    @Test
    void audioMaunaReadsItselfDoesntAskTheServerWhoseAnswerMayWaitOnItsCheck() {
        FakeAudioDecoder d = FakeAudioDecoder.silence();
        int[] asked = {0};
        Prerecorded p = new Prerecorded(engines(), null, CLOCK, new Stats(), new HostAudio(() -> {
            asked[0]++;
            return Optional.of(d);
        }, 1 << 20));
        assertEquals(200, p.handle(Map.of(), "audio/wav", WAV).status());
        assertEquals(200, p.handle(Map.of("encoding", List.of("linear16"), "sample_rate", List.of("16000")), null,
                new byte[4]).status());
        assertEquals(0, asked[0]);
        // a refusal asks, to name what is read
        Reply unknown = p.handle(Map.of(), null, new byte[4]);
        assertEquals(400, unknown.status(), unknown.json());
        assertTrue(unknown.json().contains("this audio isn't read: send WAV, MP3, FLAC"), unknown.json());
        Reply opus = p.handle(Map.of("encoding", List.of("opus")), null, new byte[4]);
        assertTrue(opus.json().contains("encoding opus isn't read: send WAV, MP3, FLAC"), opus.json());
        assertEquals(2, asked[0]);
        assertTrue(d.asked.isEmpty());
    }

    @Test
    void aFormatTheServersDecoderRefusesIsA415InMaunasWordsNotItsBuilds() {
        // the server names every format of its build, which isn't what Mauna takes
        FakeAudioDecoder d = new FakeAudioDecoder(() -> {
            throw new AudioDecodeException(AudioDecodeException.Reason.UNSUPPORTED_FORMAT,
                    "no codec; this build reads the containers ogg, matroska, mp3, flac, wav, with the codecs pcm_s16le");
        });
        Reply ogg = decoding(d).handle(Map.of(), null, "OggS\0\2".getBytes());
        assertEquals(415, ogg.status(), ogg.json());
        assertTrue(ogg.json().contains("Ogg audio isn't read: send WAV, MP3, FLAC, Opus or Vorbis in Ogg or WebM"),
                ogg.json());
        assertFalse(ogg.json().contains("this build"), ogg.json());
        Reply adpcm = decoding(d).handle(Map.of(), "audio/wav", Wavs.wav(2, 8000, 1, 4, new byte[8]));
        assertEquals(415, adpcm.status(), adpcm.json());
        assertTrue(adpcm.json().contains("WAV holding format 2 isn't read"), adpcm.json());
        assertFalse(adpcm.json().contains("this build"), adpcm.json());
    }

    @Test
    void theDecodersRefusalsBecomeStatuses() {
        Map<AudioDecodeException.Reason, Integer> expected = Map.of(
                AudioDecodeException.Reason.UNSUPPORTED_FORMAT, 415,
                AudioDecodeException.Reason.CORRUPT, 400,
                AudioDecodeException.Reason.DECODER_CRASHED, 400,
                AudioDecodeException.Reason.TOO_LONG, 413,
                AudioDecodeException.Reason.TOO_LARGE, 413,
                AudioDecodeException.Reason.TIMED_OUT, 503);
        expected.forEach((reason, status) -> {
            Reply r = decoding(new FakeAudioDecoder(() -> { throw new AudioDecodeException(reason, "why"); }))
                    .handle(Map.of(), null, "OggS\0\2".getBytes());
            assertEquals(status, r.status(), reason + ": " + r.json());
        });
        Reply closed = decoding(new FakeAudioDecoder(() -> { throw new IllegalStateException("stopping"); }))
                .handle(Map.of(), null, "OggS\0\2".getBytes());
        assertEquals(503, closed.status(), closed.json());
    }

    /** The language the engine was asked for, null to detect, when a client sends this query. */
    private static String languageAsked(Map<String, List<String>> query) {
        FakeVoiceEngines e = engines();
        assertEquals(200, new Prerecorded(e, null, CLOCK, new Stats()).handle(query, "audio/wav", WAV).status());
        return e.languages().get(0).orElse(null);
    }

    @Test
    void noLanguageIsEnglishForADeepgramModelOrNone() {
        // As Deepgram: English is its models' default; detecting could hear English as another language.
        assertEquals("en", languageAsked(Map.of("model", List.of("nova-3"))));
        assertEquals("en", languageAsked(Map.of()));
        assertEquals("en", languageAsked(Map.of("model", List.of("nova-3"), "detect_language", List.of("false"))));
    }

    @Test
    void aLocalModelNamedByItsIdKeepsItsOwnDefault() {
        assertNull(languageAsked(Map.of("model", List.of("whisper"))));
    }

    @Test
    void detectLanguageDetects() {
        assertNull(languageAsked(Map.of("model", List.of("nova-3"), "detect_language", List.of("true"))));
        assertNull(languageAsked(Map.of("language", List.of("multi"))));
    }

    @Test
    void anExplicitLanguageIsAskedFor() {
        assertEquals("fr", languageAsked(Map.of("model", List.of("nova-3"), "language", List.of("fr-FR"))));
        assertEquals("fr", languageAsked(Map.of("model", List.of("whisper"), "language", List.of("fr"))));
    }

    @Test
    void theConfiguredModelGetsEnglishForADeepgramNameButNotForItsOwnId() {
        FakeVoiceEngines e = new FakeVoiceEngines(List.of(
                new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true),
                new VoiceModel("parakeet", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)));
        Prerecorded p = new Prerecorded(e, "parakeet", CLOCK, new Stats());
        assertEquals(200, p.handle(Map.of("model", List.of("nova-3")), "audio/wav", WAV).status());
        assertEquals(200, p.handle(Map.of("model", List.of("parakeet")), "audio/wav", WAV).status());
        assertEquals(List.of(Optional.of("en"), Optional.empty()), e.languages());
        assertEquals(List.of("parakeet", "parakeet"), e.calls().stream().map(FakeVoiceEngines.Call::model).toList());
    }

    @Test
    void englishByDefaultIsntSaidToBeDetected() {
        // Deepgram's answer names detected_language only when asked to detect (golden plain.json has none).
        JsonNode channel = json(new Prerecorded(engines(), null, CLOCK, new Stats()).handle(Map.of(), "audio/wav", WAV))
                .get("results").get("channels").get(0);
        assertFalse(channel.has("detected_language"));
    }
}
