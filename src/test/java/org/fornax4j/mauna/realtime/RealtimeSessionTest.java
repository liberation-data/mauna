package org.fornax4j.mauna.realtime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.concurrent.atomic.AtomicInteger;
import org.fornax4j.mauna.socket.Conversations;
import org.fornax4j.mauna.auth.Scope;
import org.fornax4j.mauna.auth.Principal;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.FakeVoiceEngines;
import org.fornax4j.mauna.engine.FakeVoiceEngines.FakeStream;
import org.fornax4j.mauna.engine.ListenEvent;
import org.fornax4j.mauna.engine.Transcript;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.listen.StreamDriver;
import org.fornax4j.mauna.socket.Sink;
import org.fornax4j.mauna.stats.Stats;
import org.fornax4j.mauna.usage.Usage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** A Realtime transcription session, driven event by event, its queue run at once. */
class RealtimeSessionTest {

    /** What a session sent. */
    private static final class Recorder implements Sink {
        final List<JsonNode> messages = new ArrayList<>();
        int closeCode = -1;
        String closeReason;

        @Override public synchronized void text(String json) { messages.add(Reply.JSON.readTree(json)); }
        @Override public synchronized void close(int code, String reason) {
            closeCode = code;
            closeReason = reason;
        }

        List<String> types() { return messages.stream().map(m -> m.get("type").asString()).toList(); }

        JsonNode last() { return messages.get(messages.size() - 1); }

        /** The messages of this type. */
        List<JsonNode> of(String type) { return messages.stream().filter(m -> m.get("type").asString().equals(type)).toList(); }
    }

    /** What a meter was told. */
    private static final class Counted implements Usage.Meter {
        final List<Double> heard = new ArrayList<>();
        int served;

        @Override public synchronized void served() { served++; }
        @Override public synchronized void heard(double seconds) { heard.add(seconds); }
        @Override public synchronized void spoke(long characters) { throw new AssertionError("a stream only hears"); }
    }

    private final FakeVoiceEngines engines = new FakeVoiceEngines(List.of(
            new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true),
            new VoiceModel("parakeet", Set.of(VoiceModel.Kind.TRANSCRIPTION), true),
            new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true)));
    private final Recorder sink = new Recorder();
    private final Stats stats = new Stats();
    private final Counted meter = new Counted();
    private final AtomicLong clockNanos = new AtomicLong();
    /** Schedules nothing that runs: a test checks idleness by hand, on its own clock. */
    private final ScheduledThreadPoolExecutor idleClock = new ScheduledThreadPoolExecutor(1) {
        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable r, long first, long delay, TimeUnit unit) {
            return super.scheduleWithFixedDelay(() -> { }, 1, 1, TimeUnit.HOURS);
        }
    };

    @AfterEach
    void stopIdleClock() { idleClock.shutdownNow(); }

    private RealtimeSession open() {
        RealtimeSession s = new RealtimeSession(engines, "whisper", sink, stats, clockNanos::get, Runnable::run, meter,
                idleClock);
        s.open();
        return s;
    }

    private FakeStream stream() { return engines.streams().get(0); }

    /** An append of this many seconds of 24 kHz silence. */
    private static String append(double seconds) {
        return append(new byte[(int) Math.round(seconds * 24000) * 2]);
    }

    private static String append(byte[] pcm) {
        return "{\"type\":\"input_audio_buffer.append\",\"audio\":\"" + Base64.getEncoder().encodeToString(pcm) + "\"}";
    }

    private static String update(String session) { return "{\"type\":\"session.update\",\"session\":" + session + "}"; }

    private static final String MANUAL = update("{\"type\":\"transcription\",\"audio\":{\"input\":{\"turn_detection\":null}}}");
    private static final String COMMIT = "{\"type\":\"input_audio_buffer.commit\"}";
    private static final String CLEAR = "{\"type\":\"input_audio_buffer.clear\"}";

    private static ListenEvent.Final fin(String text, double start, double end, boolean endOfSpeech) {
        return new ListenEvent.Final(new Transcript(text, "en", List.of()), start, end, endOfSpeech);
    }

    /** The error's body, checked to be one. */
    private static JsonNode error(JsonNode m) {
        assertEquals("error", m.get("type").asString());
        return m.get("error");
    }

    @Test
    void itSaysTheSessionIsThereAsItOpensWithTheDefaults() {
        open();
        assertEquals(List.of("session.created"), sink.types());
        JsonNode created = sink.messages.get(0);
        assertTrue(created.get("event_id").asString().startsWith("event_"));
        JsonNode session = created.get("session");
        assertEquals("transcription", session.get("type").asString());
        assertEquals("realtime.transcription_session", session.get("object").asString());
        assertTrue(session.get("id").asString().startsWith("sess_"));
        assertTrue(session.get("include").isNull());
        JsonNode input = session.get("audio").get("input");
        assertEquals("audio/pcm", input.get("format").get("type").asString());
        assertEquals(24000, input.get("format").get("rate").asInt());
        assertEquals("server_vad", input.get("turn_detection").get("type").asString());
        assertEquals(500, input.get("turn_detection").get("silence_duration_ms").asInt());
        assertTrue(input.get("noise_reduction").isNull());
        assertTrue(engines.streams().isEmpty(), "no stream until audio comes");
        assertEquals(0, meter.served);
    }

    @Test
    void anUpdateIsAnsweredWithTheSessionAndTheStreamOpensWithItAtTheFirstAudio() {
        RealtimeSession s = open();
        s.text(update("{\"type\":\"transcription\",\"audio\":{\"input\":{\"format\":{\"type\":\"audio/pcm\","
                + "\"rate\":24000},\"transcription\":{\"model\":\"gpt-4o-transcribe\",\"language\":\"en-US\","
                + "\"prompt\":\"Fornax4j, Mauna Fornax4j\"},\"turn_detection\":{\"type\":\"server_vad\","
                + "\"silence_duration_ms\":800,\"threshold\":0.6},\"noise_reduction\":{\"type\":\"near_field\"}}}}"));
        assertEquals(List.of("session.created", "session.updated"), sink.types());
        JsonNode input = sink.last().get("session").get("audio").get("input");
        assertEquals("gpt-4o-transcribe", input.get("transcription").get("model").asString());
        assertEquals("en-US", input.get("transcription").get("language").asString());
        assertEquals(800, input.get("turn_detection").get("silence_duration_ms").asInt());
        assertEquals(0.6, input.get("turn_detection").get("threshold").asDouble(), 1e-9);
        assertEquals("near_field", input.get("noise_reduction").get("type").asString());
        assertEquals(sink.messages.get(0).get("session").get("id"), sink.last().get("session").get("id"));
        assertTrue(engines.streams().isEmpty());

        s.text(append(0.1));
        assertEquals("whisper", engines.calls().get(0).model(), "OpenAI's name means the configured model");
        assertEquals(24000, stream().options.sampleRate());
        assertEquals("en", stream().options.language());
        assertEquals(List.of("Fornax4j", "Mauna"), stream().options.vocabulary());
        assertEquals(800, stream().options.endpointingMs());
        assertTrue(stream().options.interim());
        assertEquals(2400, stream().samplesFed());
        assertEquals(1, meter.served);
    }

    @Test
    void theBetasFieldNamesAreRead() {
        RealtimeSession s = open();
        s.text("{\"type\":\"transcription_session.update\",\"session\":{\"input_audio_format\":\"pcm16\","
                + "\"input_audio_transcription\":{\"model\":\"parakeet\",\"language\":\"fr\"},"
                + "\"turn_detection\":null,\"input_audio_noise_reduction\":{\"type\":\"far_field\"}}}");
        JsonNode input = sink.last().get("session").get("audio").get("input");
        assertEquals("session.updated", sink.last().get("type").asString());
        assertEquals("parakeet", input.get("transcription").get("model").asString());
        assertTrue(input.get("turn_detection").isNull(), "shown in the GA shape");
        assertEquals("far_field", input.get("noise_reduction").get("type").asString());
        s.text(append(0.1));
        assertEquals("parakeet", engines.calls().get(0).model(), "a local id is used as given");
        assertEquals("fr", stream().options.language());
        assertNull(stream().options.endpointingMs(), "manual turns: no end of turn on silence");
    }

    @Test
    void theGaFieldsWinOverTheBetasWhereBothAreSent() {
        RealtimeSession s = open();
        s.text(update("{\"input_audio_transcription\":{\"language\":\"fr\"},\"turn_detection\":null,"
                + "\"audio\":{\"input\":{\"transcription\":{\"language\":\"de\"},"
                + "\"turn_detection\":{\"type\":\"semantic_vad\",\"eagerness\":\"high\"}}}}"));
        JsonNode input = sink.last().get("session").get("audio").get("input");
        assertEquals("de", input.get("transcription").get("language").asString());
        assertEquals("semantic_vad", input.get("turn_detection").get("type").asString());
        assertEquals("high", input.get("turn_detection").get("eagerness").asString());
        s.text(append(0.1));
        assertEquals(500, stream().options.endpointingMs(), "semantic_vad is taken as server_vad");

        RealtimeSession g711 = open();
        g711.text(update("{\"input_audio_format\":\"g711_ulaw\",\"audio\":{\"input\":{\"format\":"
                + "{\"type\":\"audio/pcma\"}}}}"));
        assertEquals("audio/pcma", sink.last().get("session").get("audio").get("input").get("format").get("type")
                .asString(), "the GA format wins");
        g711.text(update("{\"input_audio_format\":\"g711_ulaw\",\"audio\":{\"input\":{\"format\":"
                + "null}}}"));
        assertEquals("audio/pcmu", sink.last().get("session").get("audio").get("input").get("format").get("type")
                .asString(), "a GA format of null leaves the beta's");
        g711.text(append(new byte[] {(byte) 0x80}));
        assertArrayEquals(new float[] {32124 / 32768f}, engines.streams().getLast().fed().get(0), 0f);
    }

    @Test
    void noLanguageIsDetectedAndOpenAIsModelNamesMeanTheConfiguredModel() {
        for (String name : List.of("whisper-1", "gpt-4o-mini-transcribe", "gpt-4o-transcribe-latest")) {
            assertNull(SessionConfig.engineModel(name, () -> List.of("whisper")), name);
        }
        assertEquals("whisper", SessionConfig.engineModel("whisper", () -> List.of("whisper")));
        assertEquals("whisper-1", SessionConfig.engineModel("whisper-1", () -> List.of("whisper-1")),
                "a local id wins");
        RealtimeSession s = open();
        s.text(append(0.1));
        assertNull(stream().options.language());
        assertEquals(List.of(), stream().options.vocabulary());
        assertEquals(500, stream().options.endpointingMs());
    }

    @Test
    void aModelThatIsntHereIsRefusedNamingTheLocalOnesAndChangesNothing() {
        RealtimeSession s = open();
        s.text("{\"type\":\"session.update\",\"event_id\":\"evt_9\",\"session\":{\"audio\":{\"input\":"
                + "{\"transcription\":{\"model\":\"gpt-5\"},\"turn_detection\":null}}}}");
        JsonNode e = error(sink.last());
        assertEquals("invalid_request_error", e.get("type").asString());
        assertEquals("invalid_value", e.get("code").asString());
        assertEquals("session.audio.input.transcription.model", e.get("param").asString());
        assertEquals("evt_9", e.get("event_id").asString());
        assertTrue(e.get("message").asString().contains("whisper, parakeet"), e.toString());
        assertFalse(e.get("message").asString().contains("kokoro"), "only those that transcribe");
        s.text(append(0.1));
        assertEquals(500, stream().options.endpointingMs(), "the refused update's turn detection wasn't taken");
        assertEquals(-1, sink.closeCode);
    }

    @Test
    void aSessionOfAnotherTypeIsRefusedAndTheSocketStaysOpen() {
        RealtimeSession s = open();
        s.text("{\"type\":\"session.update\",\"event_id\":\"evt_1\",\"session\":{\"type\":\"realtime\"}}");
        JsonNode e = error(sink.last());
        assertEquals("unsupported_session_type", e.get("code").asString());
        assertEquals("evt_1", e.get("event_id").asString());
        assertTrue(e.get("message").asString().contains("only transcription sessions"));
        assertEquals(-1, sink.closeCode);
        s.text(update("{\"type\":\"transcription\"}"));
        assertEquals("session.updated", sink.last().get("type").asString());
    }

    @Test
    void aFormatOutsideOpenAIsIsRefused() {
        RealtimeSession s = open();
        s.text(update("{\"audio\":{\"input\":{\"format\":{\"type\":\"audio/pcm\",\"rate\":16000}}}}"));
        assertEquals("session.audio.input.format.rate", error(sink.last()).get("param").asString());
        s.text(update("{\"audio\":{\"input\":{\"format\":{\"type\":\"audio/opus\"}}}}"));
        assertEquals("invalid_value", error(sink.last()).get("code").asString());
        assertEquals("session.audio.input.format.type", error(sink.last()).get("param").asString());
        s.text(update("{\"input_audio_format\":\"g722\"}"));
        assertEquals("invalid_value", error(sink.last()).get("code").asString());
        assertEquals("session.input_audio_format", error(sink.last()).get("param").asString());
    }

    @Test
    void g711IsTakenAt8kHzOnly() {
        RealtimeSession s = open();
        for (String type : List.of("audio/pcmu", "audio/pcma")) {
            for (String rate : List.of("24000", "16000", "\"8000\"")) {
                s.text(update("{\"audio\":{\"input\":{\"format\":{\"type\":\"" + type + "\",\"rate\":" + rate
                        + "}}}}"));
                JsonNode e = error(sink.last());
                assertEquals("invalid_value", e.get("code").asString());
                assertEquals("session.audio.input.format.rate", e.get("param").asString());
                assertTrue(e.get("message").asString().contains(type + " is taken at 8000 Hz only"), e.toString());
            }
        }
        s.text(update("{\"audio\":{\"input\":{\"format\":{\"type\":\"audio/pcmu\",\"rate\":8000}}}}"));
        assertEquals("session.updated", sink.last().get("type").asString(), "its own rate, sent anyway, is taken");
        s.text(append(new byte[8]));
        assertEquals(8000, stream().options.sampleRate());
    }

    @Test
    void aMuLawSessionFeedsTheEngine8kHzSamplesAndTimesItsTurnsAt8kHz() {
        RealtimeSession s = open();
        s.text(update("{\"type\":\"transcription\",\"audio\":{\"input\":{\"format\":{\"type\":\"audio/pcmu\"}}}}"));
        JsonNode format = sink.last().get("session").get("audio").get("input").get("format");
        assertEquals("audio/pcmu", format.get("type").asString());
        assertFalse(format.has("rate"), "shown as OpenAI shows it: G.711 has no rate field");
        g711Turn(s, new byte[] {(byte) 0xFF, 0x7F, 0x00, (byte) 0x80, 0x7E},
                new float[] {0f, 0f, -32124 / 32768f, 32124 / 32768f, -8 / 32768f});
    }

    @Test
    void anALawSessionFeedsTheEngine8kHzSamplesAndTimesItsTurnsAt8kHz() {
        RealtimeSession s = open();
        s.text(update("{\"audio\":{\"input\":{\"format\":{\"type\":\"audio/pcma\"}}}}"));
        assertEquals("audio/pcma", sink.last().get("session").get("audio").get("input").get("format").get("type")
                .asString());
        g711Turn(s, new byte[] {(byte) 0xD5, 0x55, 0x2A, (byte) 0xAA, (byte) 0xD4},
                new float[] {8 / 32768f, -8 / 32768f, -32256 / 32768f, 32256 / 32768f, 24 / 32768f});
    }

    @Test
    void theBetasG711NamesAreRead() {
        for (String beta : List.of("g711_ulaw", "g711_alaw")) {
            RealtimeSession s = open();
            s.text("{\"type\":\"transcription_session.update\",\"session\":{\"input_audio_format\":\"" + beta
                    + "\"}}");
            String type = beta.equals("g711_ulaw") ? "audio/pcmu" : "audio/pcma";
            assertEquals(type, sink.last().get("session").get("audio").get("input").get("format").get("type")
                    .asString(), "shown in the GA shape");
            boolean mu = beta.equals("g711_ulaw");
            s.text(append(mu ? new byte[] {(byte) 0xFF, (byte) 0x80} : new byte[] {(byte) 0xD5, (byte) 0xAA}));
            FakeStream stream = engines.streams().getLast();
            assertEquals(8000, stream.options.sampleRate());
            assertArrayEquals(mu ? new float[] {0f, 32124 / 32768f} : new float[] {8 / 32768f, 32256 / 32768f},
                    stream.fed().get(0), 0f, beta);
        }
    }

    /**
     * Feeds a G.711 session the codes, checks the engine got their samples at 8 kHz, then a second of audio (8000
     * bytes, which at 24 kHz PCM would be a sixth of one) times its turn and its usage in seconds at 8 kHz.
     */
    private void g711Turn(RealtimeSession s, byte[] codes, float[] samples) {
        s.text(append(Arrays.copyOf(codes, 3)));   // no byte left over: one byte is one sample
        s.text(append(Arrays.copyOfRange(codes, 3, codes.length)));
        assertEquals(8000, stream().options.sampleRate());
        assertEquals(codes.length, stream().samplesFed());
        float[] fed = new float[codes.length];
        System.arraycopy(stream().fed().get(0), 0, fed, 0, 3);
        System.arraycopy(stream().fed().get(1), 0, fed, 3, codes.length - 3);
        assertArrayEquals(samples, fed, 0f);
        s.text(append(new byte[8000 - codes.length]));
        sink.messages.clear();
        stream().emit(new ListenEvent.SpeechStarted(0.25));
        stream().emit(fin("Hello.", 0.25, 0.75, true));
        assertEquals(250, sink.of("input_audio_buffer.speech_started").get(0).get("audio_start_ms").asLong());
        assertEquals(0.75, sink.last().get("usage").get("seconds").asDouble(), 1e-9);
        s.text(COMMIT);
        assertEquals(0.25, sink.last().get("usage").get("seconds").asDouble(), 1e-9,
                "the rest of the second, as 8 kHz counts it");
        List<String> summaries = summaries(s::closed);
        assertEquals(List.of(1.0), meter.heard);
        assertTrue(summaries.get(0).startsWith("realtime.stream whisper: 1.0 s of audio"), summaries.get(0));
    }

    @Test
    void fieldsOfTheWrongKindAreRefused() {
        RealtimeSession s = open();
        s.text(update("{\"audio\":{\"input\":{\"turn_detection\":{\"type\":\"server_vad\",\"silence_duration_ms\":-1}}}}"));
        assertEquals("session.audio.input.turn_detection.silence_duration_ms", error(sink.last()).get("param").asString());
        s.text(update("{\"audio\":{\"input\":{\"turn_detection\":{\"type\":\"push_to_talk\"}}}}"));
        assertEquals("invalid_value", error(sink.last()).get("code").asString());
        s.text(update("{\"audio\":{\"input\":{\"transcription\":{\"language\":7}}}}"));
        assertEquals("invalid_type", error(sink.last()).get("code").asString());
        s.text(update("[]"));
        assertEquals("invalid_type", error(sink.last()).get("code").asString());
        s.text("{\"type\":\"session.update\"}");
        assertEquals("missing_required_parameter", error(sink.last()).get("code").asString());
        assertEquals(-1, sink.closeCode);
    }

    @Test
    void onceAudioHasStartedOnlyWhatDoesntChangeTheStreamMayChange() {
        RealtimeSession s = open();
        s.text(update("{\"audio\":{\"input\":{\"transcription\":{\"language\":\"en\"}}}}"));
        s.text(append(0.1));
        s.text("{\"type\":\"session.update\",\"event_id\":\"evt_2\",\"session\":{\"audio\":{\"input\":"
                + "{\"transcription\":{\"language\":\"fr\"}}}}}");
        JsonNode e = error(sink.last());
        assertEquals("session_update_after_audio", e.get("code").asString());
        assertEquals("evt_2", e.get("event_id").asString());
        s.text(update("{\"audio\":{\"input\":{\"turn_detection\":null}}}"));
        assertEquals("session_update_after_audio", error(sink.last()).get("code").asString());
        // The same again, or noise reduction, which changes nothing heard: taken.
        s.text(update("{\"audio\":{\"input\":{\"transcription\":{\"language\":\"en\"},\"noise_reduction\":"
                + "{\"type\":\"far_field\"}}}}"));
        assertEquals("session.updated", sink.last().get("type").asString());
        assertEquals("en", sink.last().get("session").get("audio").get("input").get("transcription").get("language")
                .asString());
        assertEquals(1, engines.streams().size());
    }

    @Test
    void theFormatCantChangeOnceAudioHasStarted() {
        RealtimeSession s = open();
        s.text(update("{\"audio\":{\"input\":{\"format\":{\"type\":\"audio/pcmu\"}}}}"));
        s.text(append(new byte[80]));
        for (String update : List.of("{\"audio\":{\"input\":{\"format\":{\"type\":\"audio/pcm\"}}}}",
                "{\"audio\":{\"input\":{\"format\":{\"type\":\"audio/pcma\"}}}}", "{\"input_audio_format\":\"pcm16\"}")) {
            s.text(update(update));
            assertEquals("session_update_after_audio", error(sink.last()).get("code").asString(), update);
        }
        s.text(update("{\"input_audio_format\":\"g711_ulaw\"}"));
        assertEquals("session.updated", sink.last().get("type").asString(), "the same format again is taken");
        s.text(append(new byte[80]));
        assertEquals(160, stream().samplesFed(), "still fed as mu-law");
    }

    @Test
    void anyOtherEventIsAnErrorEchoingItsIdAndTheSocketStaysOpen() {
        RealtimeSession s = open();
        s.text("{\"type\":\"response.create\",\"event_id\":\"evt_7\"}");
        JsonNode e = error(sink.last());
        assertEquals("invalid_request_error", e.get("type").asString());
        assertEquals("unknown_event", e.get("code").asString());
        assertEquals("evt_7", e.get("event_id").asString());
        assertEquals("type", e.get("param").asString());
        assertTrue(e.get("message").asString().contains("response.create"));
        s.text("{\"type\":\"conversation.item.create\"}");
        assertTrue(error(sink.last()).get("event_id").isNull());
        s.text("not json");
        assertEquals("invalid_json", error(sink.last()).get("code").asString());
        s.text("[1]");
        assertEquals("invalid_json", error(sink.last()).get("code").asString());
        assertEquals(-1, sink.closeCode);
        assertTrue(engines.streams().isEmpty());
    }

    @Test
    void aBinaryMessageIsAnErrorTheProtocolIsJsonOnly() {
        RealtimeSession s = open();
        s.binary(ByteBuffer.wrap(new byte[320]));
        JsonNode e = error(sink.last());
        assertEquals("invalid_message", e.get("code").asString());
        assertTrue(e.get("message").asString().contains("input_audio_buffer.append"));
        assertEquals(-1, sink.closeCode);
        assertTrue(engines.streams().isEmpty());
    }

    @Test
    void appendsAreFedAsSamplesKeepingAPartSampleForTheNext() {
        RealtimeSession s = open();
        ByteBuffer b = ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN).putShort((short) 16384).putShort((short) 0);
        b.put((byte) 0x00);
        s.text(append(b.array()));
        assertEquals(2, stream().samplesFed());
        s.text(append(new byte[] {(byte) 0xC0}));   // completes -16384
        assertEquals(3, stream().samplesFed());
        assertEquals(-0.5f, stream().fed().get(1)[0], 1e-4);
        s.text("{\"type\":\"input_audio_buffer.append\",\"audio\":\"not base64!\"}");
        assertEquals("invalid_value", error(sink.last()).get("code").asString());
        s.text("{\"type\":\"input_audio_buffer.append\"}");
        assertEquals("missing_required_parameter", error(sink.last()).get("code").asString());
        assertEquals(3, stream().samplesFed());
    }

    @Test
    void aCommitWithNoAudioIsAnErrorAndOpensNothing() {
        RealtimeSession s = open();
        s.text("{\"type\":\"input_audio_buffer.commit\",\"event_id\":\"evt_3\"}");
        JsonNode e = error(sink.last());
        assertEquals("input_audio_buffer_commit_empty", e.get("code").asString());
        assertEquals("evt_3", e.get("event_id").asString());
        assertTrue(engines.streams().isEmpty());
    }

    @Test
    void aVadTurnStartsStopsAndCompletesWithItsFinals() {
        RealtimeSession s = open();
        s.text(append(2.0));
        sink.messages.clear();
        stream().emit(new ListenEvent.SpeechStarted(0.25));
        stream().emit(new ListenEvent.Partial("hello wor", 0.25, 0.7));
        stream().emit(fin("hello world", 0.25, 0.9, false));
        stream().emit(new ListenEvent.Partial("how are", 1.0, 1.2));
        stream().emit(new ListenEvent.SpeechEnded(1.4));
        stream().emit(fin("how are you", 1.0, 1.9, true));
        String delta = "conversation.item.input_audio_transcription.delta";
        assertEquals(List.of("input_audio_buffer.speech_started", delta, delta,
                "input_audio_buffer.speech_stopped", "input_audio_buffer.committed",
                "conversation.item.input_audio_transcription.completed"), sink.types());
        String item = sink.messages.get(0).get("item_id").asString();
        assertTrue(item.startsWith("item_"));
        assertEquals(250, sink.messages.get(0).get("audio_start_ms").asLong());
        // a partial alone sends nothing: no second guess agrees with it before its final
        assertEquals(List.of("hello world", " how are you"), sink.of(delta).stream()
                .map(m -> m.get("delta").asString()).toList());
        for (JsonNode d : sink.of(delta)) assertEquals(item, d.get("item_id").asString());
        JsonNode stopped = sink.messages.get(3);
        assertEquals(1400, stopped.get("audio_end_ms").asLong(), "where the speech stopped, not the silence after");
        assertEquals(item, stopped.get("item_id").asString());
        JsonNode committed = sink.messages.get(4);
        assertTrue(committed.get("previous_item_id").isNull());
        assertEquals(item, committed.get("item_id").asString());
        JsonNode completed = sink.messages.get(5);
        assertEquals(item, completed.get("item_id").asString());
        assertEquals(0, completed.get("content_index").asInt());
        assertEquals("hello world how are you", completed.get("transcript").asString());
        assertEquals("duration", completed.get("usage").get("type").asString());
        assertEquals(1.9, completed.get("usage").get("seconds").asDouble(), 1e-9);

        sink.messages.clear();
        stream().emit(new ListenEvent.SpeechStarted(2.0));
        stream().emit(fin("Bye.", 2.0, 2.5, true));
        JsonNode next = sink.of("input_audio_buffer.committed").get(0);
        assertNotEquals(item, next.get("item_id").asString());
        assertEquals(item, next.get("previous_item_id").asString());
        assertEquals(0.6, sink.of("conversation.item.input_audio_transcription.completed").get(0).get("usage")
                .get("seconds").asDouble(), 1e-9);
    }

    @Test
    void aVadTurnOfNoiseCompletesWithNoTranscript() {
        RealtimeSession s = open();
        s.text(append(2.0));
        sink.messages.clear();
        stream().emit(new ListenEvent.SpeechStarted(0.5));
        stream().emit(new ListenEvent.SpeechEnded(0.72));
        // Whisper's "Thank you." for a hum, as it came through the listen socket
        stream().emit(new ListenEvent.Final(new Transcript("Thank you.", "en", List.of(
                new Transcript.Word("thank", 0.70, 0.70, 0.185), new Transcript.Word("you", 0.70, 0.72, 0.977))),
                0.5, 1.22, true));
        assertEquals(List.of("input_audio_buffer.speech_started", "input_audio_buffer.speech_stopped",
                "input_audio_buffer.committed", "conversation.item.input_audio_transcription.completed"), sink.types());
        assertEquals("", sink.last().get("transcript").asString());
    }

    @Test
    void deltasOnlyEverExtendWhatWasSent() {
        RealtimeSession s = open();
        s.text(append(1.0));
        sink.messages.clear();
        stream().emit(new ListenEvent.Partial("the cat", 0, 0.3));
        stream().emit(new ListenEvent.Partial("the hat sat", 0, 0.5));   // agrees on "the" only
        stream().emit(new ListenEvent.Partial("the cat", 0, 0.5));       // "the" sent already: nothing
        stream().emit(new ListenEvent.Partial("the cat sat", 0, 0.6));
        stream().emit(fin("the cat sat on", 0, 0.7, false));
        stream().emit(new ListenEvent.Partial("the", 0.7, 0.8));
        stream().emit(new ListenEvent.Partial("", 0.7, 0.8));
        assertEquals(List.of("the", " cat", " sat on"), sink.of(
                "conversation.item.input_audio_transcription.delta").stream().map(m -> m.get("delta").asString())
                .toList());
        for (JsonNode d : sink.messages) assertEquals(0, d.get("content_index").asInt());
    }

    @Test
    void deltasGoOnAfterAFinalPartWayThroughAnItemRewritesTheirWords() {
        // the 30 s window ends a final before the commit, and the final hears "hat": "on" was sent already
        assertEquals(List.of("the cat sat on", " on the mat", " today.", "completed: the hat sat on the mat today."),
                heard(true, par("the cat sat on"), par("the cat sat on the"), fin("the hat sat", 0, 1, false),
                        par("on the mat"), par("on the mat today"), "on the mat today."));
    }

    @Test
    void aFinalPartWayThroughAnItemSendsTheWordsItAddsPastTheDeltas() {
        assertEquals(List.of("the cat", " sat down", " again", " now.", "completed: the hat sat down again now."),
                heard(true, par("the cat"), par("the cat sat"), fin("the hat sat down", 0, 1, false), par("again"),
                        par("again now"), "again now."));
    }

    @Test
    void deltasGoOnAfterAFinalSentEmptyPartWayThroughAnItem() {
        // a hum's "Thank you." as partials, its final sent empty while no speech is under way
        assertEquals(List.of("Thank", " how are", " you", "completed: how are you"), heard(false, par("Thank you."),
                par("Thank you."), fin("", 0, 1, false), new ListenEvent.SpeechStarted(1.0), par("how are"),
                par("how are you"), new ListenEvent.SpeechEnded(1.6), fin("how are you", 1, 2, true)));
    }

    @Test
    void aFinalAfterOneSentEmptyCountsOnlyTheWordsTheDeltasStandFor() {
        // the final rewrites the partial too: "Thank" stands for nothing, so "you" is past what the deltas sent
        assertEquals(List.of("Thank", " how are", " you", "completed: who are you"), heard(false, par("Thank you."),
                par("Thank you."), fin("", 0, 1, false), new ListenEvent.SpeechStarted(1.0), par("how are"),
                par("how are you"), new ListenEvent.SpeechEnded(1.6), fin("who are you", 1, 2, true)));
    }

    @Test
    void theItemAfterOneAFinalRewroteSendsItsDeltasFromNothing() {
        assertEquals(List.of("the cat", " sat", "completed: the hat sat", "a dog", " ran.", "completed: a dog ran."),
                heard(true, par("the cat"), par("the cat sat"), "the hat sat", par("a dog"), par("a dog ran"),
                        "a dog ran."));
    }

    @Test
    void manualTurnsEndAtACommitWithTheFinalsItsFinishBrings() {
        RealtimeSession s = open();
        s.text(MANUAL);
        s.text(append(0.5));
        s.text(append(0.5));
        sink.messages.clear();
        stream().emit(new ListenEvent.SpeechStarted(0.1));   // no VAD events with manual turns
        stream().emit(fin("One.", 0.1, 0.4, false));
        stream().onFinish(() -> stream().emit(fin("Two.", 0.5, 0.9, false)));
        s.text(COMMIT);
        assertEquals(List.of("conversation.item.input_audio_transcription.delta",
                "conversation.item.input_audio_transcription.delta", "input_audio_buffer.committed",
                "conversation.item.input_audio_transcription.completed"), sink.types());
        JsonNode completed = sink.last();
        assertEquals("One. Two.", completed.get("transcript").asString());
        assertEquals(1.0, completed.get("usage").get("seconds").asDouble(), 1e-9);
        String first = completed.get("item_id").asString();

        s.text(COMMIT);
        assertEquals("input_audio_buffer_commit_empty", error(sink.last()).get("code").asString());
        stream().onFinish(() -> stream().emit(fin("Three.", 1.0, 1.2, false)));
        s.text(append(0.25));
        s.text(COMMIT);
        assertEquals(first, sink.of("input_audio_buffer.committed").get(1).get("previous_item_id").asString());
        assertEquals("Three.", sink.last().get("transcript").asString());
        assertEquals(0.25, sink.last().get("usage").get("seconds").asDouble(), 1e-9);
        assertEquals(2, stream().finishes());
    }

    @Test
    void aCommitWithVadWhoseFinishEndsTheTurnCommitsItOnce() {
        RealtimeSession s = open();
        s.text(append(1.0));
        stream().emit(new ListenEvent.SpeechStarted(0.1));
        sink.messages.clear();
        // The finish's final ends the turn on its own, a little before the audio committed.
        stream().onFinish(() -> stream().emit(fin("Hi.", 0.1, 0.9, true)));
        s.text(COMMIT);
        assertEquals(1, sink.of("input_audio_buffer.committed").size(), sink.types().toString());
        List<JsonNode> completed = sink.of("conversation.item.input_audio_transcription.completed");
        assertEquals(1, completed.size());
        assertEquals("Hi.", completed.get(0).get("transcript").asString());
    }

    @Test
    void anEndOfSpeechAfterACommitTookItsSpeechIsNoItemOfItsOwn() {
        RealtimeSession s = open();
        s.text(append(1.0));
        stream().emit(new ListenEvent.SpeechStarted(0.1));
        stream().onFinish(() -> stream().emit(fin("Hi.", 0.1, 1.0, false)));
        s.text(COMMIT);
        sink.messages.clear();
        // The engine's endpointing ends the speech the commit took, with nothing left to say.
        s.text(append(0.6));
        stream().emit(new ListenEvent.SpeechEnded(1.0));
        stream().emit(fin("", 1.0, 1.5, true));
        assertEquals(List.of(), sink.types());
        // The next turn is whole, its audio from the commit on.
        stream().emit(new ListenEvent.SpeechStarted(1.55));
        stream().emit(fin("Bye.", 1.55, 1.6, true));
        assertEquals(List.of("input_audio_buffer.speech_started", "conversation.item.input_audio_transcription.delta",
                "input_audio_buffer.speech_stopped", "input_audio_buffer.committed",
                "conversation.item.input_audio_transcription.completed"), sink.types());
        assertEquals(0.6, sink.last().get("usage").get("seconds").asDouble(), 1e-9);
    }

    @Test
    void aCommitWithVadWhoseFinishEndsSilenceWithNoTextStillCommitsTheAudio() {
        RealtimeSession s = open();
        s.text(append(1.0));
        sink.messages.clear();
        stream().onFinish(() -> stream().emit(fin("", 0, 1.0, true)));
        s.text(COMMIT);
        assertEquals(List.of("input_audio_buffer.committed", "conversation.item.input_audio_transcription.completed"),
                sink.types());
        assertEquals("", sink.last().get("transcript").asString());
    }

    @Test
    void anEventOtherThanAnAppendIsTakenUpToTheControlMessageLimit() {
        RealtimeSession s = open();
        String prompt = "w ".repeat(RealtimeSession.MAX_EVENT_CHARS / 2);
        s.text("{\"type\":\"session.update\",\"event_id\":\"evt_9\",\"session\":{\"audio\":{\"input\":"
                + "{\"transcription\":{\"prompt\":\"" + prompt + "\"}}}}}");
        JsonNode e = error(sink.last());
        assertEquals("event_too_large", e.get("code").asString());
        assertEquals("evt_9", e.get("event_id").asString());
        assertTrue(sink.of("session.updated").isEmpty(), "never echoed back");
        // An append may be far longer: its audio is base64.
        s.text(append(2.0));
        assertEquals(48000, stream().samplesFed());
        assertEquals(-1, sink.closeCode);
    }

    @Test
    void aClearDropsTheFinalsAndPartialsItsFinishBringsAndStartsANewItem() {
        RealtimeSession s = open();
        s.text(MANUAL);
        s.text(append(1.0));
        stream().emit(new ListenEvent.Partial("dropped", 0, 0.4));
        stream().emit(fin("Dropped too.", 0, 0.5, false));
        String dropped = sink.of("conversation.item.input_audio_transcription.delta").get(0).get("item_id").asString();
        sink.messages.clear();
        stream().onFinish(() -> {
            stream().emit(new ListenEvent.Partial("and this", 0.5, 0.8));
            stream().emit(fin("And this.", 0.5, 1.0, false));
        });
        List<String> summaries = summaries(() -> {
            s.text(CLEAR);
            assertEquals(List.of("input_audio_buffer.cleared"), sink.types());
            stream().onFinish(() -> stream().emit(fin("Kept.", 1.0, 1.4, false)));
            s.text(append(0.5));
            s.text(COMMIT);
            s.closed();
        });
        JsonNode completed = sink.last();
        assertEquals("conversation.item.input_audio_transcription.completed", completed.get("type").asString());
        assertEquals("Kept.", completed.get("transcript").asString());
        assertNotEquals(dropped, completed.get("item_id").asString());
        assertEquals(0.5, completed.get("usage").get("seconds").asDouble(), 1e-9, "the cleared audio isn't counted");
        assertEquals(1, summaries.size());
        assertTrue(summaries.get(0).contains(", 2 finals;"), "the cleared final isn't counted: " + summaries);
    }

    @Test
    void theItemAfterAClearSendsItsDeltasFromNothing() {
        RealtimeSession s = open();
        s.text(MANUAL);
        s.text(append(1.0));
        stream().emit(new ListenEvent.Partial("the cat", 0, 0.4));
        stream().emit(new ListenEvent.Partial("the cat sat", 0, 0.8));
        s.text(CLEAR);
        s.text(append(1.0));
        sink.messages.clear();
        stream().emit(new ListenEvent.Partial("a dog", 1.0, 1.4));
        stream().emit(new ListenEvent.Partial("a dog ran", 1.0, 1.8));
        assertEquals(List.of("a dog"), sink.of("conversation.item.input_audio_transcription.delta").stream()
                .map(m -> m.get("delta").asString()).toList());
    }

    @Test
    void aClearBeforeAnyAudioIsClearedAtOnce() {
        RealtimeSession s = open();
        s.text(CLEAR);
        assertEquals("input_audio_buffer.cleared", sink.last().get("type").asString());
        assertTrue(engines.streams().isEmpty());
    }

    @Test
    void anEngineThatRefusesTheStreamIsAnErrorThenTheClose() {
        engines.failingToListen(new EngineException(EngineException.Reason.UNSUPPORTED,
                "no listen in /srv/models/whisper.bin", "whisper doesn't transcribe live", null));
        RealtimeSession s = open();
        s.text(append(0.1));
        assertEquals(List.of("session.created", "error"), sink.types());
        JsonNode e = error(sink.last());
        assertEquals("invalid_request_error", e.get("type").asString());
        assertEquals("transcription_failed", e.get("code").asString());
        assertEquals("whisper doesn't transcribe live", e.get("message").asString());
        assertEquals(StreamDriver.SERVER_ERROR, sink.closeCode);
        assertEquals("whisper doesn't transcribe live", sink.closeReason);
        assertEquals(0, meter.served);
        s.text(append(0.1));   // after the close: nothing
        assertEquals(2, sink.messages.size());
    }

    /**
     * The server Mauna runs in refusing the stream as it opens (mauna#66): OpenAI's error in Mauna's fixed words, a
     * refusal the client's and an undecided call the server's, then the close.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "REFUSED, invalid_request_error, the server refused this request",
            "UNDECIDED, server_error, the server couldn't decide on this request just now; try again"})
    void aStreamTheServerRefusesIsAnErrorInMaunasWordsThenTheClose(EngineException.Reason reason, String type,
            String message) {
        engines.failingToListen(new EngineException(reason, "/srv/models/whisper.bin isn't the file decided on",
                null));
        RealtimeSession s = open();
        s.text(append(0.1));
        assertEquals(List.of("session.created", "error"), sink.types());
        JsonNode e = error(sink.last());
        assertEquals(type, e.get("type").asString());
        assertEquals(message, e.get("message").asString());
        assertEquals(StreamDriver.SERVER_ERROR, sink.closeCode);
        assertEquals(message, sink.closeReason);
    }

    /** One the server refuses part-way through: the error, then a close in the same words (mauna#66). */
    @Test
    void aStreamTheServerRefusesPartWayIsAnErrorThenACloseInMaunasWords() {
        RealtimeSession s = open();
        s.text(append(0.5));
        sink.messages.clear();
        stream().emit(new ListenEvent.Failed(new EngineException(EngineException.Reason.REFUSED,
                "/srv/models/whisper.bin has changed", null)));
        JsonNode e = error(sink.last());
        assertEquals("invalid_request_error", e.get("type").asString());
        assertEquals("the server refused this request", e.get("message").asString());
        assertEquals(StreamDriver.SERVER_ERROR, sink.closeCode);
        assertEquals("the server refused this request", sink.closeReason);
    }

    @Test
    void aStreamThatFailsFailsItsItemThenErrsThenCloses() {
        RealtimeSession s = open();
        s.text(append(0.5));
        stream().emit(new ListenEvent.Partial("half", 0, 0.2));
        stream().emit(new ListenEvent.Partial("half way", 0, 0.3));
        String item = sink.last().get("item_id").asString();
        sink.messages.clear();
        logged(RealtimeSession.class.getName(), () -> stream().emit(new ListenEvent.Failed(
                new IllegalStateException("fell behind in /srv/models"))));
        assertEquals(List.of("conversation.item.input_audio_transcription.failed", "error"), sink.types());
        JsonNode failed = sink.messages.get(0);
        assertEquals(item, failed.get("item_id").asString());
        assertEquals(0, failed.get("content_index").asInt());
        assertEquals("server_error", failed.get("error").get("type").asString());
        JsonNode e = error(sink.messages.get(1));
        assertEquals("server_error", e.get("type").asString());
        assertFalse(e.get("message").asString().contains("/srv"), "never the engine's own words");
        assertEquals(StreamDriver.SERVER_ERROR, sink.closeCode);
        assertTrue(stream().closed());
    }

    @Test
    void aFinishThatFailsFailsItsItemThenErrsThenCloses() {
        RealtimeSession s = open();
        s.text(MANUAL);
        s.text(append(0.5));
        sink.messages.clear();
        stream().finishing(() -> CompletableFuture.failedFuture(new IllegalStateException("broken")));
        logged(RealtimeSession.class.getName(), () -> s.text(COMMIT));
        assertEquals(List.of("conversation.item.input_audio_transcription.failed", "error"), sink.types());
        assertEquals(StreamDriver.SERVER_ERROR, sink.closeCode);
        assertEquals("the stream failed to finish", sink.closeReason);
    }

    @Test
    void itIsIdleOnlyOnceItListens() {
        RealtimeSession s = open();
        clockNanos.addAndGet(RealtimeSession.IDLE.toNanos());
        s.checkIdle();
        assertEquals(-1, sink.closeCode, "no stream yet: the socket's own idle limit holds it");
        s.text(append(0.1));
        clockNanos.addAndGet(RealtimeSession.IDLE.toNanos() - 1);
        s.checkIdle();
        assertEquals(-1, sink.closeCode);
        clockNanos.addAndGet(1);
        s.checkIdle();
        assertEquals(StreamDriver.SERVER_ERROR, sink.closeCode);
        assertEquals(RealtimeSession.IDLE_REASON, sink.closeReason);
    }

    @Test
    void aPushToTalkClientMayPauseBetweenTurnsFarLongerThanListensIdleLimit() {
        RealtimeSession s = open();
        s.text(MANUAL);
        s.text(append(0.5));
        stream().onFinish(() -> stream().emit(fin("One.", 0, 0.4, false)));
        s.text(COMMIT);
        clockNanos.addAndGet(Duration.ofMinutes(5).toNanos());   // the user is quiet: nothing is sent
        s.checkIdle();
        assertEquals(-1, sink.closeCode, "closed after a pause of " + Duration.ofMinutes(5));
        stream().onFinish(() -> stream().emit(fin("Two.", 0.5, 0.9, false)));
        s.text(append(0.5));
        s.text(COMMIT);
        assertEquals("Two.", sink.last().get("transcript").asString());
        assertTrue(RealtimeSession.IDLE.compareTo(Duration.ofMinutes(5)) >= 0, RealtimeSession.IDLE.toString());
        assertTrue(RealtimeSession.IDLE.compareTo(Duration.ofHours(1)) <= 0, "still bounded");
    }

    @Test
    void theClientGoingEndsTheStreamMeteredAndSummarisedWithoutAClose() {
        RealtimeSession s = open();
        s.text(append(0.5));
        s.text(append(0.25));
        List<String> summaries = summaries(s::closed);
        assertTrue(stream().closed());
        assertEquals(-1, sink.closeCode);
        assertEquals(List.of(0.75), meter.heard);
        assertEquals(1, summaries.size());
        assertTrue(summaries.get(0).startsWith("realtime.stream whisper: 0.8 s of audio"), summaries.get(0));
        assertTrue(summaries.get(0).contains("the client closed"), summaries.get(0));
    }

    @Test
    void aSessionThatHeardNothingIsSummarisedAndMeteredAsNothing() {
        RealtimeSession s = open();
        List<String> summaries = summaries(s::closed);
        assertEquals(List.of(0.0), meter.heard);
        assertEquals(0, meter.served);
        assertEquals(1, summaries.size());
    }

    @Test
    void itsLagsGoUnderItsOwnName() {
        RealtimeSession s = open();
        s.text(append(1.0));
        clockNanos.addAndGet(Duration.ofMillis(100).toNanos());
        stream().emit(new ListenEvent.SpeechStarted(0.1));
        stream().emit(new ListenEvent.Partial("hi", 0.1, 0.3));
        stream().emit(fin("Hi.", 0.1, 0.4, false));
        stream().emit(new ListenEvent.SpeechEnded(0.4));
        stream().emit(fin("", 0.4, 0.9, true));
        Set<String> metrics = new HashSet<>();
        for (JsonNode l : stats.snapshot().get("latency")) {
            assertEquals("realtime.stream", l.get("kind").asString());
            metrics.add(l.get("metric").asString());
        }
        assertEquals(Set.of("partial_lag", "speech_to_first_partial", "final_lag", "end_of_speech_to_final"), metrics);
    }

    @Test
    void everyServerEventHasItsOwnId() {
        RealtimeSession s = open();
        s.text(append(1.0));
        stream().emit(new ListenEvent.SpeechStarted(0.1));
        stream().emit(new ListenEvent.Partial("a", 0.1, 0.3));
        stream().emit(fin("A b.", 0.1, 0.9, true));
        s.text("{\"type\":\"nope\"}");
        Set<String> ids = new HashSet<>();
        for (JsonNode m : sink.messages) assertTrue(ids.add(m.get("event_id").asString()), m.toString());
        assertEquals(sink.messages.size(), ids.size());
    }

    @Test
    void aClientSecretsSessionIsShownAsTheSocketWouldShowIt() {
        JsonNode body = Reply.JSON.readTree("{\"type\":\"transcription\",\"audio\":{\"input\":{\"transcription\":"
                + "{\"model\":\"gpt-4o-mini-transcribe\"},\"turn_detection\":null}}}");
        JsonNode session = RealtimeSession.clientSecretSession(body, engines);
        assertEquals("transcription", session.get("type").asString());
        assertEquals("gpt-4o-mini-transcribe", session.get("audio").get("input").get("transcription").get("model")
                .asString());
        assertTrue(session.get("audio").get("input").get("turn_detection").isNull());
        assertEquals("server_vad", RealtimeSession.clientSecretSession(Reply.JSON.missingNode(), engines).get("audio")
                .get("input").get("turn_detection").get("type").asString());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RealtimeSession
                .clientSecretSession(Reply.JSON.readTree("{\"type\":\"realtime\"}"), engines));
        assertTrue(e.getMessage().contains("only transcription sessions"), e.getMessage());
    }

    /** The stream summaries Stats logged while {@code body} ran. */
    private static List<String> summaries(Runnable body) {
        return logged(Stats.class.getName(), body).stream().map(LogRecord::getMessage)
                .filter(m -> m.startsWith("realtime.stream ")).toList();
    }

    private static List<LogRecord> logged(String name, Runnable body) {
        Logger logger = Logger.getLogger(name);
        List<LogRecord> records = Collections.synchronizedList(new ArrayList<>());
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) { records.add(record); }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(handler);
        try {
            body.run();
        } finally {
            logger.removeHandler(handler);
        }
        return List.copyOf(records);
    }

    private static ListenEvent.Partial par(String text) { return new ListenEvent.Partial(text, 0, 0.1); }

    /**
     * The deltas a stream of engine events sends, then {@code completed} and its transcript, on a socket with manual
     * turns or VAD; a string among the events is a commit whose finish brings that final.
     */
    private List<String> heard(boolean manual, Object... events) {
        RealtimeSession s = open();
        if (manual) s.text(MANUAL);
        s.text(append(30.0));
        sink.messages.clear();
        for (Object e : events) {
            FakeStream stream = engines.streams().getLast();   // this socket's: a test may open several
            if (e instanceof String last) {
                stream.onFinish(() -> stream.emit(fin(last, 0, 1, false)));
                s.text(COMMIT);
                s.text(append(1.0));   // the next item's audio
            } else stream.emit((ListenEvent) e);
        }
        List<String> out = new ArrayList<>();
        for (JsonNode m : sink.messages) {
            String type = m.get("type").asString();
            if (type.endsWith(".delta")) out.add(m.get("delta").asString());
            if (type.endsWith(".completed")) out.add("completed: " + m.get("transcript").asString());
        }
        return out;
    }

    @Test
    void aGuessThatChangesItsLastWordsHoldsBackOnlyThoseWords() {
        assertEquals(List.of("Hello", " there, how are", " you doing", " today?",
                "completed: Hello there, how are you doing today?"), heard(true, par("Hello there."),
                par("Hello there, how are"), par("Hello there, how are you doing"),
                par("Hello there, how are you doing today"), "Hello there, how are you doing today?"));
        assertEquals(List.of("the cat", " sat on", " the", " mat.", "completed: the cat sat on the mat."),
                heard(true, par("the cat sad"), par("the cat sat on"), par("the cat sat on the"),
                        par("the cat sat on the mat"), "the cat sat on the mat."));
    }

    @Test
    void wordsAGuessMadeUpAtItsEndAreNeverSent() {
        assertEquals(List.of("I went to the", " store and bought", " milk.",
                "completed: I went to the store and bought milk."), heard(true, par("I went to the"),
                par("I went to the store. Thank you."), par("I went to the store and bought"),
                par("I went to the store and bought milk"), "I went to the store and bought milk."));
        assertEquals(List.of("we need", " to go now", " please.", "completed: we need to go now, please."),
                heard(true, par("we need"), par("we need two"), par("we need to go"), par("we need two go"),
                        par("we need to go now"), par("we need to go now please"), "we need to go now, please."));
    }

    @Test
    void aWordCutOffAlikeTwiceWaitsAndAPauseSendsNothingTwice() {
        assertEquals(List.of("the", " weather is", " nice.", "completed: the weather is nice."), heard(true,
                par("the wea"), par("the wea"), par("the weather is"), par("the weather is nice"),
                "the weather is nice."));
        assertEquals(List.of("so I", " think", " we should.", "completed: so I think we should."), heard(true,
                par("so I"), par("so I think"), par("so I think"), par("so I think"), par("so I think we should"),
                "so I think we should."));
    }

    @Test
    void textWithNoSpacesBetweenWordsGoesOutByTheCharacter() {
        assertEquals(List.of("今天天气", "很", "好。", "completed: 今天天气很好。"), heard(true, par("今天天气"),
                par("今天天气很"), par("今天天气很好"), "今天天气很好。"));
        // Thai: a vowel or tone mark stays with its consonant
        assertEquals(List.of("สวัสดี", "completed: สวัสดี"), heard(true, par("สวัสดี"), par("สวัสดีค"), "สวัสดี"));
    }

    @Test
    void wordsInOtherScriptsAmongTextWithNoSpacesKeepTheirSpacing() {
        // a Latin word inside Chinese is one word, with no space either side
        assertEquals(List.of("我用", "iPhone", "拍照", "。", "completed: 我用iPhone拍照。"), heard(true, par("我用iPh"),
                par("我用iPhone"), par("我用iPhone拍照"), par("我用iPhone拍照。"), "我用iPhone拍照。"));
        // Japanese kanji and kana alike, by the character; Korean puts spaces between words
        assertEquals(List.of("東京", "に", "行", "きます。", "completed: 東京に行きます。"), heard(true, par("東京"),
                par("東京に"), par("東京に行"), par("東京に行き"), "東京に行きます。"));
        assertEquals(List.of("안녕하세요", " 반갑습니다.", "completed: 안녕하세요 반갑습니다."), heard(true,
                par("안녕하세요 반갑"), par("안녕하세요 반갑습니다."), "안녕하세요 반갑습니다."));
    }

    @Test
    void anIdeographicSpaceAtTheStartOfADeltaIsKept() {
        assertEquals(List.of("你好", "\u3000世", "界", "completed: 你好\u3000世界"), heard(true, par("你好"),
                par("你好\u3000世"), par("你好\u3000世界"), "你好\u3000世界"));
    }

    @Test
    void deltasKeepTheTranscriptsSpacingAsItIs() {
        assertEquals(List.of("one  two", " three\nfour", "completed: one  two three\nfour"), heard(true,
                par("one  two"), par("one  two three"), "one  two three\nfour"));
    }

    @Test
    void windowCutsInTextWithNoSpacesSendNoCharacterTwice() {
        // the finals are joined with spaces, which the guesses before them didn't have
        assertEquals(List.of("我们走吧", "了。", "completed: 我们 走 吧了。"), heard(true, par("我们走吧"),
                par("我们走吧了"), fin("我们", 0, 1, false), par("走吧了"), fin("走", 0, 1, false), par("吧了"),
                par("吧了"), "吧了。"));
    }

    @Test
    void aWindowCutOnItsCommittedWordsSendsNoWordTwice() {
        assertEquals(List.of("a b c d", " e", " f g", " h i", "completed: a b c d e f g h i"), heard(true,
                par("a b c d"), par("a b c d e"), par("a b c d e f"), fin("a b c d", 0, 1, false), par("e f g"),
                par("e f g h"), "e f g h i"));
        assertEquals(List.of("the cat sat.", " the dog", " ran", "completed: the cat sat the dog ran"),
                heard(true, par("the cat sat."), par("the cat sat. The"), fin("the cat sat", 0, 1, false),
                        par("the dog"), par("the dog ran"), "the dog ran"));
    }

    @Test
    void theDeltasOfAnItemThatOnlyGrowsAddUpToItsTranscript() {
        // Partials growing a code point at a time to the final, each once or twice, then the final, in a manual turn
        // and with VAD, two items a socket: outside a final changing what was sent, the deltas add up to completed.
        List<String> texts = List.of("", "   ", "\u3000", "hello", "Hello there, how are you doing today?",
                "one  two   three", "line one\nline two\n\nthree", "tab\there \t mixed", "今天天气很好。", "你好\u3000世界",
                "你好 \u3000世界", "a\u3000 b", "x\u2003y \u2003z", "สวัสดีครับ ไปไหนมา", "ລາວ ພາສາ", "ខ្មែរ", "မြန်မာ",
                "東京に行きます。コーヒーを", "我用iPhone拍照。", "안녕하세요 반갑습니다.", "e\u0301te\u0301 cafe\u0301!",
                "字\u0301 字", "👍🏽 ok 👨‍👩‍👧 fine 🎉🎉", "𠀋𠀌 is Han", "(quoted) — \"yes\"... ok?!", "mixed 中文 and English, ภาษาไทย too.");
        for (String text : texts)
            for (int times = 1; times <= 2; times++)
                for (boolean manual : new boolean[] {true, false}) {
                    List<Object> item = new ArrayList<>();
                    if (!manual) item.add(new ListenEvent.SpeechStarted(0));
                    for (int i = 0; i < text.length(); ) {
                        i = text.offsetByCodePoints(i, 1);
                        for (int t = 0; t < times; t++) item.add(par(text.substring(0, i)));
                    }
                    if (manual) item.add(text);
                    else {
                        item.add(new ListenEvent.SpeechEnded(0.9));
                        item.add(fin(text, 0, 1, true));
                    }
                    List<Object> events = new ArrayList<>(item);
                    events.addAll(item);   // a second item, the same: its deltas start from nothing
                    List<String> out = heard(manual, events.toArray());
                    String what = (manual ? "manual " : "VAD ") + times + "x " + text + ": " + out;
                    StringBuilder deltas = new StringBuilder();
                    int items = 0;
                    for (String o : out) {
                        if (!o.startsWith("completed: ")) { deltas.append(o); continue; }
                        assertEquals(text.strip(), o.substring("completed: ".length()), what);
                        assertEquals(text.strip(), deltas.toString(), what);
                        deltas.setLength(0);
                        items++;
                    }
                    assertEquals(2, items, what);
                }
    }

    @Test
    void aRealtimeSocketJoinsAConversationAsAListenSocketDoes() {
        Conversations conversations = new Conversations();
        Principal caller = new Principal("k1", Set.of(Scope.LISTEN, Scope.SPEAK), "k1");
        AtomicInteger spoke = new AtomicInteger();
        Conversations.Seat speak = conversations.speaker(caller, "c1", spoke::incrementAndGet);
        RealtimeSession s = new RealtimeSession(engines, "whisper", sink, stats, clockNanos::get, Runnable::run, meter,
                idleClock);
        s.join(conversations, caller, "c1");
        s.open();
        s.text(append(1));
        stream().emit(new ListenEvent.SpeechStarted(0.25));
        assertEquals(1, spoke.get());
        speak.ended("caller_done");
        assertEquals("ConversationEnded", sink.last().get("type").asString());
        assertEquals("caller_done", sink.last().get("reason").asString());
        assertEquals(1000, sink.closeCode);
    }

    @Test
    void aRealtimeSocketLeavesItsConversationAsItEnds() {
        Conversations conversations = new Conversations();
        Principal caller = new Principal("k1", Set.of(Scope.LISTEN), "k1");
        RealtimeSession s = new RealtimeSession(engines, "whisper", sink, stats, clockNanos::get, Runnable::run, meter,
                idleClock);
        s.join(conversations, caller, "c1");
        s.open();
        assertEquals(1, conversations.size());
        s.closed();
        assertEquals(0, conversations.size());
    }
}
