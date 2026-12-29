package org.fornax4j.mauna.speak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.fornax4j.api.plugin.AudioDecodeException;
import org.fornax4j.api.plugin.DecodedAudio;
import org.fornax4j.mauna.audio.AudioReader;
import org.fornax4j.mauna.audio.FakeAudioDecoder;
import org.fornax4j.mauna.audio.HostAudio;
import org.fornax4j.mauna.engine.Audio;
import org.fornax4j.mauna.engine.FakeVoiceEngines;
import org.fornax4j.mauna.engine.FakeVoiceEngines.FakeSpeech;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.socket.Sink;
import org.fornax4j.mauna.stats.Stats;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** A speak socket's working sounds (mauna#40): when they play, how they're paced, and what ends them. */
class WorkingSessionTest {

    private static final int RATE = 24000;
    /**
     * Samples in {@link SpeakSession#LEAD}, {@link SpeakSession#FRAME}, {@link SpeakSession#FADE} and
     * {@link SpeakSession#FADE_IN} at 24 kHz.
     */
    private static final int LEAD = 2400, FRAME = 480, FADE = 2880, FADE_IN = 480;

    /** What a session sent: JSON, and audio as samples. */
    private static final class Recorder implements Sink {
        final List<Object> sent = new ArrayList<>();
        int closeCode = -1;
        /** Set to hold writes back, as a client that stops reading does. */
        CompletableFuture<Void> writes = CompletableFuture.completedFuture(null);

        @Override public void text(String json) { sent.add(Reply.JSON.readTree(json)); }

        @Override public CompletableFuture<Void> binary(ByteBuffer audio) {
            ByteBuffer b = audio.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            short[] s = new short[b.remaining() / 2];
            b.asShortBuffer().get(s);
            sent.add(s);
            return writes;
        }

        @Override public void close(int code, String reason) { closeCode = code; }

        List<short[]> audio() { return sent.stream().filter(short[].class::isInstance).map(short[].class::cast).toList(); }

        List<String> warnings() {
            return sent.stream().filter(JsonNode.class::isInstance).map(JsonNode.class::cast)
                    .filter(j -> j.get("type").asString().equals("Warning"))
                    .map(j -> j.get("description").asString()).toList();
        }

        List<String> kinds() {
            return sent.stream().map(o -> o instanceof JsonNode j ? j.get("type").asString() : "audio").toList();
        }

        void forget() { sent.clear(); }
    }

    /** Runs ticks by hand; knows whether they're running. */
    private static final class Ticks implements SpeakSession.Ticker {
        Runnable tick;
        int started;

        @Override
        public Runnable every(java.time.Duration period, Runnable tick) {
            assertEquals(SpeakSession.FRAME, period);
            this.tick = tick;
            started++;
            return () -> this.tick = null;
        }

        void run() { if (tick != null) tick.run(); }
    }

    private final FakeVoiceEngines engines = new FakeVoiceEngines(
            List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true))).scriptingSpeech();
    private final Recorder sink = new Recorder();
    private final AtomicLong nanos = new AtomicLong();
    private final Ticks ticks = new Ticks();

    private SpeakSession open(WorkingSounds working) { return open(working, AudioReader.none()); }

    private SpeakSession open(WorkingSounds working, AudioReader reader) {
        SpeakSession s = new SpeakSession(engines, "kokoro", "af_heart",
                SpeakParams.of(Map.of("encoding", List.of("linear16"), "sample_rate", List.of("" + RATE))), sink,
                new Stats(), nanos::get, Runnable::run, org.fornax4j.mauna.usage.Usage.Meter.NONE, working,
                reader, ticks);
        s.open();
        sink.forget();
        return s;
    }

    private SpeakSession open() { return open(WorkingSounds.DEFAULT); }

    private void at(long millis) {
        nanos.set(millis * 1_000_000);
        ticks.run();
    }

    private FakeSpeech speech(int i) { return engines.speeches().get(i); }

    private static String speak(String text) { return "{\"type\":\"Speak\",\"text\":\"" + text + "\"}"; }

    private static int peak(short[] s, int from, int to) {
        int p = 0;
        for (int i = from; i < to; i++) p = Math.max(p, Math.abs(s[i]));
        return p;
    }

    @Test
    void aSoundRenewedForDaysIsStillPaced() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        // Renewed all along, 200 hours on: nanoseconds times the rate are past a long's range by then.
        nanos.set(200L * 3600 * 1_000_000_000L);
        sink.forget();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        assertEquals(List.of(LEAD + FRAME), sink.audio().stream().map(a -> a.length).toList());
    }

    @Test
    void startWorkingSendsTheSoundALeadAheadThenAFrameAtATime() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        assertEquals(List.of(LEAD), sink.audio().stream().map(a -> a.length).toList());
        assertTrue(peak(sink.audio().get(0), 0, LEAD) > 0);
        at(0);
        assertEquals(1, sink.audio().size(), "nothing is due yet");
        at(20);
        assertEquals(FRAME, sink.audio().get(1).length);
        at(60);
        assertEquals(2 * FRAME, sink.audio().get(2).length);
        // The hum loops on from where each frame left off.
        short[] loop = WorkingSounds.DEFAULT.loop("hum", RATE);
        assertEquals(loop[LEAD], sink.audio().get(1)[0]);
        assertTrue(sink.warnings().isEmpty());
    }

    @Test
    void theNextSpeechFadesItOutUnderItsStartAndEndsIt() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\"}");   // the server's default: typing
        s.text(speak("Here it is."));
        s.text("{\"type\":\"Flush\"}");
        at(40);   // still playing while the reply is made: no gap
        assertEquals(2, sink.audio().size());
        speech(0).chunk(new Audio(new float[4800], RATE));
        short[] first = sink.audio().get(2);
        assertEquals(4800, first.length);
        assertEquals(0, peak(first, FADE, 4800), "the sound ends with its fade");
        speech(0).done();
        at(200);
        assertEquals(3, sink.audio().size(), "it sends no more");
        assertNull(ticks.tick);
        assertEquals(List.of("WorkingStarted", "audio", "audio", "WorkingStopped", "audio", "Flushed"), sink.kinds());
    }

    @Test
    void theFadeUnderSpeechFallsAway() {
        // Hum is steady, so its fade is seen: loud at the start of the speech, gone by the fade's end.
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text(speak("Here."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(new Audio(new float[FADE], RATE));
        short[] fade = sink.audio().get(1);
        assertTrue(peak(fade, 0, 480) > 4 * peak(fade, FADE - 480, FADE));
    }

    @Test
    void theFadeUnderAShortFirstChunkCarriesOnIntoTheNext() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text(speak("Here."));
        s.text("{\"type\":\"Flush\"}");
        int first = FADE / 2;
        speech(0).chunk(new Audio(new float[first], RATE));
        speech(0).chunk(new Audio(new float[4800], RATE));
        short[] a = sink.audio().get(1), b = sink.audio().get(2);
        assertEquals(first, a.length);
        assertEquals(4800, b.length);
        int rest = FADE - first;
        assertTrue(peak(b, 0, 480) > 0, "the fade goes on into the second chunk");
        assertTrue(peak(a, 0, 480) > 4 * peak(b, rest - 480, rest), "falling");
        assertEquals(0, b[rest - 1], "and ends at zero");
        assertEquals(0, peak(b, rest, 4800), "then the speech is alone");
        speech(0).done();
        assertEquals(List.of("WorkingStarted", "audio", "WorkingStopped", "audio", "audio", "Flushed"), sink.kinds());
    }

    @Test
    void speechShorterThanTheFadeIsFollowedByTheRestOfIt() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text(speak("Ok."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(new Audio(new float[480], RATE));
        speech(0).done();
        assertEquals(List.of("WorkingStarted", "audio", "WorkingStopped", "audio", "audio", "Flushed"), sink.kinds());
        short[] rest = sink.audio().get(2);
        assertEquals(FADE - 480, rest.length);
        assertTrue(peak(rest, 0, 480) > 0);
        assertEquals(0, rest[rest.length - 1], "the fade ends at zero, not cut");
    }

    @Test
    void flushedWaitsForTheRestOfTheFadeToBeWrittenAndThePausedSoundAfterIt() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text(speak("Ok."));
        s.text("{\"type\":\"Flush\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");   // renewed: the reply pauses it
        speech(0).chunk(new Audio(new float[480], RATE));
        CompletableFuture<Void> rest = new CompletableFuture<>();
        sink.writes = rest;
        speech(0).done();
        at(60);
        assertEquals(List.of("WorkingStarted", "audio", "WorkingStopped", "audio", "audio"), sink.kinds(), "the rest of the fade, then nothing yet");
        sink.writes = CompletableFuture.completedFuture(null);
        rest.complete(null);
        at(80);
        assertEquals(List.of("WorkingStarted", "audio", "WorkingStopped", "audio", "audio", "Flushed"), sink.kinds(), "the sound waits for what is before it to play");
        at(140);   // all sent before it plays by 220 ms: a lead before then, and a tick
        assertEquals(List.of("WorkingStarted", "audio", "WorkingStopped", "audio", "audio", "Flushed", "WorkingStarted", "audio"), sink.kinds());
    }

    @Test
    void clearDropsTheFadeStillUnderSpeech() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text(speak("Here."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(new Audio(new float[480], RATE));
        s.text("{\"type\":\"Clear\"}");
        s.text(speak("Again."));
        s.text("{\"type\":\"Flush\"}");
        speech(1).chunk(new Audio(new float[FADE], RATE));
        speech(1).done();
        assertEquals(List.of("WorkingStarted", "audio", "WorkingStopped", "audio", "Cleared", "audio", "Flushed"), sink.kinds());
        assertEquals(0, peak(sink.audio().get(2), 0, FADE), "the next speech goes as it is");
    }

    @Test
    void closeWhileTheFadeIsUnderSpeechStillSendsItsRest() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text(speak("Bye."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(new Audio(new float[480], RATE));
        s.text("{\"type\":\"Close\"}");
        speech(0).done();
        assertEquals(List.of("WorkingStarted", "audio", "WorkingStopped", "audio", "audio", "Flushed"), sink.kinds());
        assertEquals(FADE - 480, sink.audio().get(2).length);
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
    }

    @Test
    void speechFlushedBeforeStartWorkingIsSpokenFirstThenTheSoundPlays() {
        SpeakSession s = open();
        s.text(speak("Let me check."));
        s.text("{\"type\":\"Flush\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        at(40);
        assertTrue(sink.audio().isEmpty(), "it waits for the speech before it");
        speech(0).chunk(new Audio(new float[2400], RATE));
        assertEquals(0, peak(sink.audio().get(0), 0, 2400), "that speech isn't faded into: the sound hasn't begun");
        speech(0).done();
        assertEquals(List.of("audio", "Flushed"), sink.kinds());
        at(60);
        assertEquals(List.of("audio", "Flushed", "WorkingStarted", "audio"), sink.kinds());
        // The speech, sent at 40 ms, plays until 140 ms: the sound is due a lead ahead of where it plays after it.
        assertEquals(FRAME, sink.audio().get(1).length, "its pacing starts where it begins playing");
    }

    /**
     * Speech sent faster than it plays, and then {@code StartWorking}: the sound is sent from a lead before that speech
     * has played, not as soon as it is sent, so the reply after it waits behind a lead of sound, not the rest of the
     * speech's length too (mauna#88).
     */
    @Test
    void aSoundAfterSpeechStartsWhereThatSpeechHasPlayedNotWhereItWasSent() {
        SpeakSession s = open();
        s.text(speak("Let me look that up."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(new Audio(new float[3 * RATE], RATE));   // three seconds of it, sent at once
        speech(0).done();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        for (int t = 20; t <= 2900; t += 20) at(t);
        assertEquals(List.of("audio", "Flushed"), sink.kinds(), "nothing of the sound before a lead from the speech's end");
        at(2920);
        assertEquals(List.of("audio", "Flushed", "WorkingStarted", "audio"), sink.kinds());
        assertEquals(FRAME, sink.audio().get(1).length, "what plays by a lead from now, from three seconds on");
        for (int t = 2940; t <= 5000; t += 20) at(t);
        // The reply comes at five seconds: all sent so far less what has played is what it waits behind.
        int sent = sink.audio().stream().mapToInt(a -> a.length).sum();
        assertEquals(LEAD, sent - 5 * RATE, "a lead of sound, sent ahead");
        s.text(speak("Found it."));
        s.text("{\"type\":\"Flush\"}");
        speech(1).chunk(new Audio(new float[4800], RATE));
        speech(1).done();
        List<String> kinds = sink.kinds();
        assertEquals(List.of("audio", "WorkingStopped", "audio", "Flushed"), kinds.subList(kinds.size() - 4, kinds.size()));
        assertTrue(peak(sink.audio().getLast(), 0, 480) > 0, "the sound fades out under the reply's start");
    }

    @Test
    void aReplyFlushedBeforeTheSpeechBeforeTheSoundHasPlayedGetsNoSound() {
        SpeakSession s = open();
        s.text(speak("Let me look that up."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(new Audio(new float[3 * RATE], RATE));
        speech(0).done();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        at(1000);
        s.text(speak("Found it."));
        s.text("{\"type\":\"Flush\"}");
        speech(1).chunk(new Audio(new float[4800], RATE));
        speech(1).done();
        assertEquals(List.of("audio", "Flushed", "audio", "Flushed"), sink.kinds());
        assertNull(ticks.tick);
    }

    @Test
    void aSoundAfterAClearDoesntWaitForTheSpeechItDropped() {
        SpeakSession s = open();
        s.text(speak("Let me look that up."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(new Audio(new float[3 * RATE], RATE));
        speech(0).done();
        s.text("{\"type\":\"Clear\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        assertEquals(List.of("audio", "Flushed", "Cleared", "WorkingStarted", "audio"), sink.kinds());
        assertEquals(LEAD, sink.audio().get(1).length);
    }

    @Test
    void stopWorkingFadesItOut() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text("{\"type\":\"StopWorking\"}");
        short[] fade = sink.audio().get(1);
        assertEquals(FADE, fade.length);
        assertTrue(peak(fade, 0, 480) > 4 * peak(fade, FADE - 480, FADE));
        assertNull(ticks.tick);
        at(100);
        assertEquals(2, sink.audio().size());
    }

    @Test
    void soundNoneStopsItToo() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"none\"}");
        assertEquals(FADE, sink.audio().get(1).length);
        assertNull(ticks.tick);
    }

    @Test
    void stopWorkingBeforeItPlaysSendsNothing() {
        SpeakSession s = open();
        s.text(speak("One moment."));
        s.text("{\"type\":\"Flush\"}");
        s.text("{\"type\":\"StartWorking\"}");
        s.text("{\"type\":\"StopWorking\"}");
        speech(0).chunk(new Audio(new float[480], RATE));
        speech(0).done();
        at(100);
        assertEquals(List.of("audio", "Flushed"), sink.kinds());
    }

    @Test
    void clearStopsItAtOnce() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text("{\"type\":\"Clear\"}");
        assertEquals(List.of("WorkingStarted", "audio", "WorkingStopped", "Cleared"), sink.kinds());
        assertNull(ticks.tick);
    }

    @Test
    void closeFadesItOutThenCloses() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text("{\"type\":\"Close\"}");
        assertEquals(List.of("WorkingStarted", "audio", "audio", "WorkingStopped"), sink.kinds());
        assertEquals(FADE, sink.audio().get(1).length);
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
    }

    @Test
    void closeWaitsForTheFadeToBeWritten() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        CompletableFuture<Void> fade = new CompletableFuture<>();
        sink.writes = fade;
        s.text("{\"type\":\"Close\"}");
        assertEquals(-1, sink.closeCode);
        fade.complete(null);
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
    }

    @Test
    void itStopsByItselfAfterFifteenSecondsUnlessRenewed() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        at(10_000);
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");   // renewed: fifteen seconds from now
        at(24_980);
        assertNotNull(ticks.tick);
        int before = sink.audio().size();
        at(25_000);
        assertEquals(before + 1, sink.audio().size());
        assertEquals(FADE, sink.audio().getLast().length);
        assertNull(ticks.tick);
        assertEquals(1, ticks.started, "renewing doesn't start a second timer");
    }

    @Test
    void aClientThatStopsReadingGetsNoMoreAndThenOnlyWhatIsDueNow() {
        SpeakSession s = open();
        CompletableFuture<Void> stuck = new CompletableFuture<>();
        sink.writes = stuck;
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        at(20);
        at(1000);
        assertEquals(1, sink.audio().size());
        sink.writes = CompletableFuture.completedFuture(null);
        stuck.complete(null);
        at(2000);
        assertEquals(LEAD + FRAME, sink.audio().get(1).length, "what it missed isn't sent late");
        at(2020);
        assertEquals(FRAME, sink.audio().get(2).length);
    }

    @Test
    void speechDoesntWaitForTheSoundsFramesToBeWritten() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        sink.writes = new CompletableFuture<>();   // the client is slow to read the sound
        at(20);
        s.text(speak("Done."));
        s.text("{\"type\":\"Flush\"}");
        assertEquals(1, engines.speeches().size());
    }

    /** Another sound takes over under the old one's fade, and fades in as it does (mauna#90). */
    @Test
    void anotherSoundTakesOverUnderTheOldOnesFade() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"ambience\"}");
        assertEquals(1, sink.audio().size(), "no fade is sent ahead of the new sound");
        at(200);
        short[] hum = WorkingSounds.DEFAULT.loop("hum", RATE);
        short[] ambience = WorkingSounds.DEFAULT.loop("ambience", RATE);
        short[] first = sink.audio().get(1);
        assertTrue(peak(first, 0, 48) > peak(hum, 0, hum.length) / 4,
                "the old sound dies away under it while the new one is still near silence");
        for (int at = 220; at <= 340; at += 20) at(at);
        short[] later = sink.audio().getLast();
        assertTrue(peak(later, 0, later.length) <= peak(ambience, 0, ambience.length) + 1,
                "the fade all mixed in, the new sound plays alone");
    }

    /**
     * A switch while a reply is spoken that brings no audio: the old sound's fade stays under the new one's first
     * frames, not sent ahead of them as the rest of a fade under speech (mauna#90).
     */
    @Test
    void aSwitchDuringSpeechWithNoAudioKeepsTheFadeUnderTheNewSound() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text(speak("..."));
        s.text("{\"type\":\"Flush\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"ambience\"}");
        speech(0).done();
        assertEquals(List.of("WorkingStarted", "audio", "Flushed"), sink.kinds(), "no fade sent ahead");
        at(20);
        assertEquals(List.of("WorkingStarted", "audio", "Flushed", "WorkingStarted", "audio"), sink.kinds());
        short[] hum = WorkingSounds.DEFAULT.loop("hum", RATE);
        assertTrue(peak(sink.audio().getLast(), 0, 48) > peak(hum, 0, hum.length) / 4, "the old sound's fade is in it");
    }

    @Test
    void itFadesInWhereItStartsAndWhereItPlaysOnAfterAPause() {
        // Ambience's loop starts mid-waveform: sent as it is, its first sample would be a step out of silence, a click.
        short[] ambience = WorkingSounds.DEFAULT.loop("ambience", RATE);
        assertTrue(Math.abs(ambience[0]) > 100, "ambience starts at " + ambience[0]);
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"ambience\"}");
        short[] lead = sink.audio().get(0);
        assertEquals(0, lead[0]);
        assertTrue(Math.abs(lead[FADE_IN / 4]) < Math.abs(ambience[FADE_IN / 4]) / 2 + 1, "rising");
        assertEquals(ambience[FADE_IN], lead[FADE_IN], "and whole once the fade in is done");
        // Paused under speech flushed before a renewal, it fades in again where it plays on.
        s.text(speak("Still looking."));
        s.text("{\"type\":\"Flush\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"ambience\"}");
        speech(0).chunk(new Audio(new float[FADE], RATE));
        speech(0).done();
        at(140);   // the lead and the speech, sent at once, play until 220 ms
        assertEquals(List.of("WorkingStarted", "audio", "WorkingStopped", "audio", "Flushed", "WorkingStarted", "audio"), sink.kinds());
        assertEquals(0, sink.audio().get(2)[0]);
    }

    @Test
    void anUnknownSoundOrABadOneIsWarnedOf() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"jingle\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":3}");
        assertEquals(List.of("there is no working sound \"jingle\": send typing, ambience, hum, or add one with"
                + " AddWorkingSound", "StartWorking's sound is a name, as a string"), sink.warnings());
        assertTrue(sink.audio().isEmpty());
        assertNull(ticks.tick);
    }

    @Test
    void aServerWithThemOffRefusesThem() {
        SpeakSession s = open(WorkingSounds.of("off", null, null));
        s.text("{\"type\":\"StartWorking\"}");
        s.text("{\"type\":\"AddWorkingSound\",\"name\":\"cafe\",\"audio\":\"\"}");
        assertEquals(2, sink.warnings().size());
        assertEquals("this server plays no working sounds (MAUNA_WORKING_SOUND is off)", sink.warnings().get(0));
        assertTrue(sink.audio().isEmpty());
    }

    private static String add(String name, Audio audio) {
        return "{\"type\":\"AddWorkingSound\",\"name\":\"" + name + "\",\"audio\":\""
                + Base64.getEncoder().encodeToString(WorkingSoundsTest.wav(audio)) + "\"}";
    }

    @Test
    void aClientsOwnSoundPlaysByItsName() {
        SpeakSession s = open();
        s.text(add("cafe", WorkingSoundsTest.noise(2, 16000)));
        assertTrue(sink.sent.isEmpty(), "an added sound is answered only if refused");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"cafe\"}");
        assertEquals(1, sink.audio().size());
        assertTrue(peak(sink.audio().get(0), 0, LEAD) > 0);
        s.text("{\"type\":\"StartWorking\",\"sound\":\"jingle\"}");
        assertEquals("there is no working sound \"jingle\": send typing, ambience, hum, cafe, or add one with"
                + " AddWorkingSound", sink.warnings().getFirst());
    }

    @Test
    void anAddedSoundIsCheckedBeforeItsKept() {
        SpeakSession s = open();
        s.text("{\"type\":\"AddWorkingSound\",\"name\":\"Cafe\",\"audio\":\"\"}");
        s.text(add("hum", WorkingSoundsTest.noise(1, 8000)));
        s.text(add("none", WorkingSoundsTest.noise(1, 8000)));
        s.text("{\"type\":\"AddWorkingSound\",\"name\":\"cafe\"}");
        s.text("{\"type\":\"AddWorkingSound\",\"name\":\"cafe\",\"audio\":\"not base64!\"}");
        s.text("{\"type\":\"AddWorkingSound\",\"name\":\"cafe\",\"audio\":\""
                + Base64.getEncoder().encodeToString("plain text".getBytes()) + "\"}");
        s.text(add("cafe", WorkingSoundsTest.noise(0.2, 8000)));
        s.text(add("cafe", new Audio(new float[8000], 8000)));
        s.text(add("cafe", WorkingSoundsTest.noise(31, 8000)));
        s.text("{\"type\":\"AddWorkingSound\",\"name\":\"cafe\",\"audio\":\""
                + Base64.getEncoder().encodeToString(new byte[SpeakSession.MAX_SOUND_BYTES + 1]) + "\"}");
        assertEquals(List.of(
                "AddWorkingSound's name is 1 to 32 lower-case letters, digits, - or _",
                "\"hum\" is one of the server's sounds: name yours another way",
                "\"none\" stops the working sound: name yours another way",
                "AddWorkingSound's audio is an audio file, in base64",
                "AddWorkingSound's audio isn't base64",
                "the working sound \"cafe\" isn't read: this isn't an audio file Mauna reads: send a WAV file",
                "the working sound \"cafe\" is under 0.5 seconds",
                "the working sound \"cafe\" is silent",
                "the working sound \"cafe\" is over 30 seconds",
                "a working sound's file is at most 1 MB"), sink.warnings());
        s.text("{\"type\":\"StartWorking\",\"sound\":\"cafe\"}");
        assertTrue(sink.audio().isEmpty());
    }

    @Test
    void aCompressedSoundGoesToTheServersDecoderAndOneTooLongIsRefusedAsAWavIs() {
        byte[] ogg = "OggS\0\2\0\0\0\0\0\0\0\0".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
        String add = "{\"type\":\"AddWorkingSound\",\"name\":\"cafe\",\"audio\":\""
                + Base64.getEncoder().encodeToString(ogg) + "\"}";
        List<SpeakSession> refusing = new ArrayList<>();   // opened first: opening one forgets what was sent
        for (var reason : List.of(AudioDecodeException.Reason.TOO_LONG, AudioDecodeException.Reason.TIMED_OUT)) {
            refusing.add(open(WorkingSounds.DEFAULT, decoding(new FakeAudioDecoder(() -> {
                throw new AudioDecodeException(reason, "the decoder's own words");
            }))));
        }
        refusing.forEach(r -> r.text(add));
        assertEquals(List.of("the working sound \"cafe\" is over 30 seconds",
                "the working sound \"cafe\" isn't read: the decoder's own words"), sink.warnings());
        sink.forget();
        SpeakSession s = open(WorkingSounds.DEFAULT, decoding(new FakeAudioDecoder(
                () -> new DecodedAudio(WorkingSoundsTest.noise(1, 16000).samples(), 16000, 1))));
        s.text(add);
        s.text("{\"type\":\"StartWorking\",\"sound\":\"cafe\"}");
        assertEquals(List.of("WorkingStarted", "audio"), sink.kinds());
    }

    private static AudioReader decoding(FakeAudioDecoder d) {
        return new AudioReader(new HostAudio(() -> java.util.Optional.of(d), 1 << 20));
    }

    @Test
    void aSocketHoldsEightSoundsAndSixtySecondsOfThem() {
        SpeakSession s = open();
        for (int i = 0; i < 8; i++) s.text(add("s" + i, WorkingSoundsTest.noise(1, 8000)));
        s.text(add("s8", WorkingSoundsTest.noise(1, 8000)));
        assertEquals(List.of("a socket holds at most 8 added working sounds"), sink.warnings());
        s.text(add("s0", WorkingSoundsTest.noise(1.5, 8000)));   // replacing one is no more
        assertEquals(1, sink.warnings().size());
        sink.forget();
        SpeakSession t = open();
        t.text(add("a", WorkingSoundsTest.noise(30, 8000)));
        t.text(add("b", WorkingSoundsTest.noise(30, 8000)));
        t.text(add("c", WorkingSoundsTest.noise(1, 8000)));
        assertEquals(List.of("a socket's added working sounds hold at most 60 seconds in all"), sink.warnings());
        t.text(add("a", WorkingSoundsTest.noise(20, 8000)));   // a, replaced, makes room
        t.text(add("c", WorkingSoundsTest.noise(1, 8000)));
        assertEquals(1, sink.warnings().size());
    }

    @Test
    void speechFlushedBeforeARenewalPausesTheSoundUntilItHasPlayed() {
        // Playing, a reply is flushed, and then StartWorking comes again before the reply speaks: the reply is speech
        // sent before that StartWorking, so it's spoken first, the sound fading under it, and the sound plays on after.
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text(speak("Still looking."));
        s.text("{\"type\":\"Flush\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        speech(0).chunk(new Audio(new float[FADE], RATE));
        short[] reply = sink.audio().get(1);
        assertTrue(peak(reply, 0, 480) > 4 * peak(reply, FADE - 480, FADE), "the sound fades under the reply");
        at(40);
        assertEquals(List.of("WorkingStarted", "audio", "WorkingStopped", "audio"), sink.kinds(), "no sound goes between the reply's audio");
        speech(0).done();
        at(60);
        assertEquals(List.of("WorkingStarted", "audio", "WorkingStopped", "audio", "Flushed"), sink.kinds(), "sent, the reply hasn't played yet");
        at(140);   // the lead and the reply, sent at once, play until 220 ms
        assertEquals(List.of("WorkingStarted", "audio", "WorkingStopped", "audio", "Flushed", "WorkingStarted", "audio"), sink.kinds());
        assertEquals(FRAME, sink.audio().get(2).length, "it plays on where the reply has played, a lead ahead");
        assertNotNull(ticks.tick);
    }

    @Test
    void switchesWhileTheClientStopsReadingPileNoFadesUp() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        var held = new CompletableFuture<Void>();
        sink.writes = held;   // the client stops reading
        for (int i = 0; i < 10; i++) {
            s.text("{\"type\":\"StartWorking\",\"sound\":\"ambience\"}");
            s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        }
        assertEquals(1, sink.audio().size(), "nothing is sent until the client reads: " + sink.kinds());
        int one = peak(sink.audio().getFirst(), 0, sink.audio().getFirst().length);
        sink.writes = CompletableFuture.completedFuture(null);
        for (int at = 20; at <= 200; at += 20) at(at);
        for (short[] frame : sink.audio()) {
            assertTrue(peak(frame, 0, frame.length) <= 2 * one + 1, "the switches' fades didn't pile up");
        }
    }

    /** A switch made while the last frame waits to be written is announced by the new name once it is (mauna#82). */
    @Test
    void aSwitchWhileTheLastWaitsToBeWrittenIsAnnouncedOnceItIs() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        var held = new CompletableFuture<Void>();
        sink.writes = held;   // the client stops reading
        at(20);
        s.text("{\"type\":\"StartWorking\",\"sound\":\"ambience\"}");
        at(40);
        assertEquals(List.of("WorkingStarted hum"), said(), "no fade, and nothing of ambience yet");
        sink.writes = CompletableFuture.completedFuture(null);
        held.complete(null);
        at(60);
        assertEquals(List.of("WorkingStarted hum", "WorkingStarted ambience"), said());
        assertEquals("audio", sink.kinds().getLast());
    }

    /**
     * {@code sound: "none"} fades the sound out and says so after the fade; a refused {@code StartWorking} changes
     * nothing, and says only its {@code Warning}.
     */
    @Test
    void noneAndARefusedStartWorkingSayOnlyWhatTheyDo() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"nothing-here\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"none\"}");
        assertEquals(List.of("WorkingStarted", "audio", "Warning", "audio", "WorkingStopped"), sink.kinds());
        assertEquals(FADE, sink.audio().getLast().length);
    }

    /** The socket failing while the sound plays sends no {@code WorkingStopped}: it closes, 1011, and that is all. */
    @Test
    void failingWhileItPlaysSaysNoMore() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text(speak("Found it."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).future.completeExceptionally(new IllegalStateException("boom"));
        assertEquals(SpeakSession.SERVER_ERROR, sink.closeCode);
        assertEquals(List.of("WorkingStarted", "audio"), sink.kinds());
    }

    @Test
    void aSoundStillWaitingAfterFifteenSecondsIsDroppedUnheard() {
        SpeakSession s = open();
        s.text(speak("Let me check."));
        s.text("{\"type\":\"Flush\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        at(15_000);
        assertNull(ticks.tick);
        speech(0).chunk(new Audio(new float[480], RATE));
        speech(0).done();
        at(15_100);
        assertEquals(List.of("audio", "Flushed"), sink.kinds());
    }

    @Test
    void speechFailingWhileItPlaysStopsTheTicks() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text(speak("Found it."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).future.completeExceptionally(new IllegalStateException("boom"));
        assertEquals(SpeakSession.SERVER_ERROR, sink.closeCode);
        assertNull(ticks.tick);
    }

    @Test
    void theSocketEndingStopsTheTicks() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.closed();
        assertNull(ticks.tick);
        assertFalse(sink.kinds().contains("Warning"));
    }

    /** The text messages sent, in order, with their fields: {@code WorkingStarted} with its sound, and the rest by type. */
    private List<String> said() {
        return sink.sent.stream().filter(JsonNode.class::isInstance).map(JsonNode.class::cast)
                .map(j -> j.get("type").asString() + (j.has("sound") ? " " + j.get("sound").asString() : "")).toList();
    }

    /**
     * {@code WorkingStarted}, naming the sound, comes just before its first frame, and {@code WorkingStopped} just
     * before the reply's first, the fade mixed under it: the frames between are the sound alone (mauna#82).
     */
    @Test
    void theClientIsToldWhereTheSoundAloneStartsAndStops() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        at(20);
        at(40);
        assertEquals(List.of("WorkingStarted", "audio", "audio", "audio"), sink.kinds());
        assertEquals(List.of("WorkingStarted hum"), said());
        s.text(speak("Here."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(new Audio(new float[4800], RATE));
        speech(0).done();
        at(200);
        assertEquals(List.of("WorkingStarted", "audio", "audio", "audio", "WorkingStopped", "audio", "Flushed"),
                sink.kinds());
    }

    /** The server's default, asked for by no name, is named. */
    @Test
    void theDefaultSoundIsNamed() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\"}");
        assertEquals(List.of("WorkingStarted typing"), said());
    }

    /**
     * Another sound taking over: it is announced before its first frame, with the old one's fade mixed under it, and
     * no fade is sent ahead of it (mauna#90).
     */
    @Test
    void anotherSoundTakingOverIsAnnounced() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"ambience\"}");
        at(200);
        assertEquals(List.of("WorkingStarted", "audio", "WorkingStarted", "audio"), sink.kinds());
        assertEquals(List.of("WorkingStarted hum", "WorkingStarted ambience"), said());
        // Renewing the sound playing announces nothing more.
        s.text("{\"type\":\"StartWorking\",\"sound\":\"ambience\"}");
        at(220);
        assertEquals(List.of("WorkingStarted hum", "WorkingStarted ambience"), said());
    }

    /** Stopping by itself after fifteen seconds: its fade, then {@code WorkingStopped}. */
    @Test
    void stoppingByItselfIsSaidAfterTheFade() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");
        at(15_000);
        assertNull(ticks.tick);
        assertEquals("WorkingStopped", sink.kinds().getLast());
        assertEquals("audio", sink.kinds().get(sink.kinds().size() - 2));
        assertEquals(FADE, sink.audio().getLast().length);
    }

    /** A sound that never played, stopped or dropped before it began, is never announced. */
    @Test
    void aSoundThatNeverPlayedIsNeverAnnounced() {
        SpeakSession s = open();
        s.text(speak("One moment."));
        s.text("{\"type\":\"Flush\"}");
        s.text("{\"type\":\"StartWorking\"}");
        s.text("{\"type\":\"Clear\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"nothing-here\"}");
        assertEquals(List.of("Cleared", "Warning"), said());
    }

    /**
     * A client that never asks for a working sound, as Deepgram's never do, gets exactly what it did before: speech,
     * {@code Flushed}, {@code Cleared}, and no message of Mauna's own (mauna#82).
     */
    @Test
    void aClientThatNeverAsksForOneSeesNoChange() {
        SpeakSession s = open();
        s.text(speak("Hello there."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(new Audio(new float[4800], RATE));
        speech(0).done();
        at(100);
        s.text(speak("And again."));
        s.text("{\"type\":\"Flush\"}");
        speech(1).chunk(new Audio(new float[480], RATE));
        s.text("{\"type\":\"Clear\"}");
        s.text("{\"type\":\"Close\"}");
        assertEquals(List.of("audio", "Flushed", "audio", "Cleared"), sink.kinds());
    }
}
