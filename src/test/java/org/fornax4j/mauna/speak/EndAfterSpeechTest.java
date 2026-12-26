package org.fornax4j.mauna.speak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.fornax4j.mauna.audio.AudioReader;
import org.fornax4j.mauna.engine.Audio;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.FakeVoiceEngines;
import org.fornax4j.mauna.engine.FakeVoiceEngines.FakeSpeech;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.auth.Principal;
import org.fornax4j.mauna.auth.Scope;
import org.fornax4j.mauna.socket.Conversations;
import org.fornax4j.mauna.socket.Sink;
import org.fornax4j.mauna.stats.Stats;
import org.fornax4j.mauna.usage.Usage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** A speak socket ending its conversation when the app's agent hangs up (mauna#47). */
class EndAfterSpeechTest {

    private static final int RATE = 24000;

    /** What a session sent: JSON, and audio as a sample count. */
    private static final class Recorder implements Sink {
        final List<Object> sent = new ArrayList<>();
        int closeCode = -1;
        CompletableFuture<Void> writes = CompletableFuture.completedFuture(null);

        @Override public void text(String json) { sent.add(Reply.JSON.readTree(json)); }

        @Override public CompletableFuture<Void> binary(ByteBuffer audio) {
            sent.add(audio.remaining() / 2);
            return writes;
        }

        @Override public void close(int code, String reason) { closeCode = code; }

        List<String> kinds() {
            return sent.stream().map(o -> o instanceof JsonNode j ? j.get("type").asString() : "audio").toList();
        }

        JsonNode last(String type) {
            for (int i = sent.size() - 1; i >= 0; i--)
                if (sent.get(i) instanceof JsonNode j && j.get("type").asString().equals(type)) return j;
            return null;
        }

        void forget() { sent.clear(); }
    }

    /** Runs timers by hand: the working sound's ticks, and the end's one-shot timer. */
    private static final class Timers implements SpeakSession.Ticker {
        Runnable tick;
        Runnable task;
        Duration delay;
        int cancelled;

        @Override
        public Runnable every(Duration period, Runnable tick) {
            this.tick = tick;
            return () -> this.tick = null;
        }

        @Override
        public Runnable after(Duration delay, Runnable task) {
            this.delay = delay;
            this.task = task;
            return () -> {
                cancelled++;
                this.task = null;
            };
        }

        /** Runs the end's timer, if one is set, as if it ran out. */
        void fire() {
            Runnable t = task;
            task = null;
            if (t != null) t.run();
        }
    }

    private final FakeVoiceEngines engines = new FakeVoiceEngines(
            List.of(new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true))).scriptingSpeech();
    private final Recorder sink = new Recorder();
    private final AtomicLong nanos = new AtomicLong();
    private final Timers timers = new Timers();

    private SpeakSession open() {
        SpeakSession s = new SpeakSession(engines, "kokoro", "af_heart",
                SpeakParams.of(Map.of("encoding", List.of("linear16"), "sample_rate", List.of("" + RATE))), sink,
                new Stats(), nanos::get, Runnable::run, Usage.Meter.NONE, WorkingSounds.DEFAULT, AudioReader.none(),
                timers);
        s.open();
        sink.forget();
        return s;
    }

    private FakeSpeech speech(int i) { return engines.speeches().get(i); }

    private static String speak(String text) { return "{\"type\":\"Speak\",\"text\":\"" + text + "\"}"; }

    private static final String END = "{\"type\":\"EndAfterSpeech\",\"reason\":\"caller_done\"}";

    private static long millis(Duration d) { return d.toMillis(); }

    @Test
    void itSpeaksWhatIsLeftWaitsForItToPlayAndTheGraceThenEnds() {
        SpeakSession s = open();
        s.text(speak("Thanks for calling, goodbye."));
        s.text(END);   // the text was never flushed: EndAfterSpeech flushes it
        speech(0).chunk(new Audio(new float[RATE], RATE));   // a second of speech, sent at once
        assertNull(timers.task, "nothing is timed while speech is still being made");
        speech(0).done();
        assertEquals(List.of("audio", "Flushed"), sink.kinds());
        assertNotNull(timers.task);
        assertEquals(3000, millis(timers.delay), "a second to play, then the default two-second grace");
        timers.fire();
        assertEquals(List.of("audio", "Flushed", "ConversationEnded"), sink.kinds());
        assertEquals("caller_done", sink.last("ConversationEnded").get("reason").asString());
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
    }

    @Test
    void playingCountsFromWhenEachAudioWasSentAtRealTime() {
        SpeakSession s = open();
        s.text(speak("One."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(new Audio(new float[RATE], RATE));   // plays from 0 s to 1 s
        speech(0).done();
        nanos.set(5_000_000_000L);   // long played out by now
        s.text(speak("Bye."));
        s.text("{\"type\":\"EndAfterSpeech\",\"grace_ms\":500}");
        speech(1).chunk(new Audio(new float[RATE / 2], RATE));   // plays from 5 s to 5.5 s
        nanos.set(5_100_000_000L);
        speech(1).done();
        assertEquals(900, millis(timers.delay), "0.4 s still to play, then the grace");
    }

    @Test
    void audioClearedIsNotWaitedFor() {
        SpeakSession s = open();
        s.text(speak("A long answer."));
        s.text("{\"type\":\"Flush\"}");
        speech(0).chunk(new Audio(new float[RATE * 30], RATE));   // 30 s of speech, sent at once
        speech(0).done();
        s.text("{\"type\":\"Clear\"}");   // the caller talked over it: the client stops playing it
        s.text(speak("Bye."));
        s.text("{\"type\":\"EndAfterSpeech\",\"grace_ms\":500}");
        speech(1).chunk(new Audio(new float[RATE / 2], RATE));
        speech(1).done();
        assertEquals(1000, millis(timers.delay), "the goodbye's half second and the grace, not the cleared 30 s");
    }

    @Test
    void withNothingLeftToSayTheGraceStartsAtOnce() {
        SpeakSession s = open();
        s.text("{\"type\":\"EndAfterSpeech\",\"grace_ms\":0}");
        assertEquals(0, millis(timers.delay));
        timers.fire();
        assertEquals("ended", sink.last("ConversationEnded").get("reason").asString(), "the reason unless given");
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
    }

    @Test
    void cancelEndTakesItBackAndALateTimerEndsNothing() {
        SpeakSession s = open();
        s.text(END);
        Runnable timer = timers.task;
        s.text("{\"type\":\"CancelEnd\"}");
        assertEquals("client", sink.last("EndCancelled").get("cause").asString());
        assertEquals(1, timers.cancelled);
        timer.run();   // it had already run out, its event queued
        assertNull(sink.last("ConversationEnded"));
        assertEquals(-1, sink.closeCode);
        s.text(speak("Something else?"));
        s.text("{\"type\":\"Flush\"}");
        assertEquals(1, engines.speeches().size(), "the socket carries on as before");
    }

    @Test
    void anEndTakenBackAndAskedForAgainIsEndedOnlyByItsOwnTimer() {
        SpeakSession s = open();
        s.text(END);
        Runnable first = timers.task;
        s.text("{\"type\":\"CancelEnd\"}");
        s.text("{\"type\":\"EndAfterSpeech\",\"reason\":\"second\"}");
        first.run();
        assertNull(sink.last("ConversationEnded"));
        timers.fire();
        assertEquals("second", sink.last("ConversationEnded").get("reason").asString());
    }

    @Test
    void speakingAgainClearingOrStartingAWorkingSoundTakesItBack() {
        for (String[] c : new String[][] {{speak("Oh, one more thing."), "speech"}, {"{\"type\":\"Flush\"}", "speech"},
                {"{\"type\":\"Clear\"}", "clear"}, {"{\"type\":\"StartWorking\"}", "working"}}) {
            sink.forget();
            SpeakSession s = open();
            s.text(END);
            s.text(c[0]);
            assertEquals(c[1], sink.last("EndCancelled").get("cause").asString(), c[0]);
            assertEquals("EndCancelled", sink.kinds().getFirst(), "said before what the message does: " + c[0]);
            assertEquals(-1, sink.closeCode, c[0]);
            s.closed();
        }
    }

    @Test
    void closeWhileAnEndIsPendingClosesAsAskedWithNoEndMessages() {
        SpeakSession s = open();
        s.text(END);
        s.text("{\"type\":\"Close\"}");
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
        assertEquals(List.of(), sink.kinds());
        assertEquals(1, timers.cancelled);
    }

    @Test
    void theClientLeavingStopsTheTimer() {
        SpeakSession s = open();
        s.text(END);
        s.closed();
        assertEquals(1, timers.cancelled);
        assertNull(timers.task);
    }

    @Test
    void aWorkingSoundFadesOutAndItsFadeIsPlayedBeforeTheGrace() {
        SpeakSession s = open();
        s.text("{\"type\":\"StartWorking\",\"sound\":\"hum\"}");   // its lead, 100 ms, is sent at once
        s.text(END);   // its 120 ms fade follows
        assertEquals(List.of("WorkingStarted", "audio", "audio", "WorkingStopped"), sink.kinds());
        assertNull(timers.tick, "the sound's ticks stop");
        assertEquals(2220, millis(timers.delay), "220 ms of sound to play, then the grace");
    }

    @Test
    void theEndWaitsForItsSpeechToBeWritten() {
        SpeakSession s = open();
        CompletableFuture<Void> slow = new CompletableFuture<>();
        sink.writes = slow;
        s.text(speak("Bye."));
        s.text(END);
        speech(0).chunk(new Audio(new float[2400], RATE));
        speech(0).done();
        assertNull(timers.task, "the client hasn't read the speech yet");
        slow.complete(null);
        assertNotNull(timers.task);
        assertEquals("Flushed", sink.last("Flushed").get("type").asString());
    }

    @Test
    void badAsksAreWarnedOfAndEndNothing() {
        SpeakSession s = open();
        s.text("{\"type\":\"CancelEnd\"}");
        s.text("{\"type\":\"EndAfterSpeech\",\"reason\":3}");
        s.text("{\"type\":\"EndAfterSpeech\",\"reason\":\" \"}");
        s.text("{\"type\":\"EndAfterSpeech\",\"reason\":\"" + "x".repeat(65) + "\"}");
        s.text("{\"type\":\"EndAfterSpeech\",\"grace_ms\":-1}");
        s.text("{\"type\":\"EndAfterSpeech\",\"grace_ms\":10001}");
        s.text("{\"type\":\"EndAfterSpeech\",\"grace_ms\":1.5}");
        s.text("{\"type\":\"EndAfterSpeech\",\"grace_ms\":\"2000\"}");
        List<String> warnings = sink.sent.stream().filter(JsonNode.class::isInstance).map(JsonNode.class::cast)
                .filter(j -> j.get("type").asString().equals("Warning")).map(j -> j.get("description").asString())
                .toList();
        assertEquals(8, warnings.size(), warnings.toString());
        assertEquals("no conversation end is pending: CancelEnd follows an EndAfterSpeech", warnings.get(0));
        assertTrue(warnings.get(1).startsWith("EndAfterSpeech's reason is a word or two"));
        assertTrue(warnings.get(4).startsWith("EndAfterSpeech's grace_ms is a whole number of milliseconds from 0 to 10000"));
        assertNull(timers.task);
        s.text("{\"type\":\"EndAfterSpeech\",\"grace_ms\":10000}");
        s.text(END);
        assertEquals("a conversation end is already pending: send CancelEnd first to change it",
                sink.last("Warning").get("description").asString());
        assertEquals(10000, millis(timers.delay));
    }

    @Test
    void aRefusedMessageOrOneThatIsntSpeechOrWorkLeavesItPending() {
        SpeakSession s = open();
        s.text(END);
        s.text("{\"type\":\"Speak\",\"text\":3}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"no-such-sound\"}");
        s.text("{\"type\":\"StartWorking\",\"sound\":\"none\"}");
        s.text("{\"type\":\"StopWorking\"}");
        s.text("{\"type\":\"AddWorkingSound\",\"name\":\"mine\",\"audio\":\"not base64!\"}");
        s.text("{\"type\":\"Nonsense\"}");
        s.binary(ByteBuffer.allocate(2));
        assertNull(sink.last("EndCancelled"), sink.kinds().toString());
        assertEquals(0, timers.cancelled);
        timers.fire();
        assertEquals("caller_done", sink.last("ConversationEnded").get("reason").asString());
    }

    @Test
    void flushesQueuedBeforeItAreSpokenAndAnsweredFirst() {
        SpeakSession s = open();
        s.text(speak("One."));
        s.text("{\"type\":\"Flush\"}");
        s.text(speak("Two."));
        s.text("{\"type\":\"Flush\"}");
        s.text(speak("Bye."));
        s.text(END);
        for (int i = 0; i < 3; i++) {
            assertNull(timers.task, "flush " + i + " is still to be spoken");
            speech(i).chunk(new Audio(new float[RATE / 10], RATE));
            speech(i).done();
        }
        assertEquals(List.of("audio", "Flushed", "audio", "Flushed", "audio", "Flushed"), sink.kinds());
        assertEquals(2, sink.last("Flushed").get("sequence_id").asInt());
        assertEquals(2300, millis(timers.delay), "all three tenths sent at once, played one after another");
    }

    @Test
    void clearingTheGoodbyeMidSpeechTakesItBackAndDropsIt() {
        SpeakSession s = open();
        s.text(speak("Goodbye."));
        s.text(END);
        speech(0).chunk(new Audio(new float[RATE / 10], RATE));
        s.text("{\"type\":\"Clear\"}");
        speech(0).done();
        assertEquals(List.of("audio", "EndCancelled", "Cleared"), sink.kinds());
        assertNull(timers.task, "nothing is timed");
        assertEquals(-1, sink.closeCode);
    }

    @Test
    void aGoodbyeThatFailsClosesAsAnyFailedSpeechDoesWithNoEnd() {
        SpeakSession s = open();
        s.text(speak("Goodbye."));
        s.text(END);
        speech(0).future.completeExceptionally(new EngineException(EngineException.Reason.NO_ROOM, "no room", null));
        assertEquals(SpeakSession.SERVER_ERROR, sink.closeCode);
        assertNull(sink.last("ConversationEnded"));
        assertNull(timers.task);
    }

    @Test
    void anEndAfterSpeechAfterCloseIsIgnored() {
        SpeakSession s = open();
        s.text(speak("Bye."));
        s.text("{\"type\":\"Close\"}");
        s.text(END);
        speech(0).chunk(new Audio(new float[RATE / 10], RATE));
        speech(0).done();
        assertEquals(List.of("audio"), sink.kinds(), "no Warning, no Flushed, nothing timed");
        assertNull(timers.task);
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
    }

    private final Conversations conversations = new Conversations();
    private static final Principal CALLER = new Principal("k1", Set.of(Scope.SPEAK, Scope.LISTEN), "k1");

    /** A speak socket joined to conversation {@code c1}, and the place of a listen socket in it, with what it's told. */
    private Conversations.Seat joined(SpeakSession s, List<String> ended) {
        s.join(conversations, CALLER, "c1");
        return conversations.listener(CALLER, "c1", ended::add);
    }

    @Test
    void theCallerHeardOnAJoinedListenSocketCancelsAPendingEnd() {
        SpeakSession s = open();
        List<String> ended = new ArrayList<>();
        Conversations.Seat listen = joined(s, ended);
        listen.heardCaller();   // no end is pending: nothing to cancel, nothing said
        assertEquals(List.of(), sink.kinds());
        s.text(speak("Goodbye."));
        s.text(END);
        speech(0).chunk(new Audio(new float[RATE], RATE));
        speech(0).done();
        assertNotNull(timers.task);
        listen.heardCaller();   // "wait, one more thing"
        assertEquals("caller_speech", sink.last("EndCancelled").get("cause").asString());
        assertNull(timers.task, "the end's timer is cancelled");
        assertEquals(1, timers.cancelled);
        listen.heardCaller();
        assertEquals(1, sink.kinds().stream().filter("EndCancelled"::equals).count(), "cancelled once");
        assertEquals(-1, sink.closeCode);
        assertEquals(List.of(), ended);
    }

    @Test
    void theConversationsEndTellsItsListenSockets() {
        SpeakSession s = open();
        List<String> ended = new ArrayList<>();
        joined(s, ended);
        s.text(speak("Goodbye."));
        s.text(END);
        speech(0).chunk(new Audio(new float[RATE], RATE));
        speech(0).done();
        timers.fire();
        assertEquals(List.of("caller_done"), ended);
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
    }

    @Test
    void aSocketThatClosesWithoutEndingTheConversationEndsNothingElse() {
        SpeakSession s = open();
        List<String> ended = new ArrayList<>();
        Conversations.Seat listen = joined(s, ended);
        s.text(END);
        s.text("{\"type\":\"Close\"}");   // closed as asked: no ConversationEnded, here or on the listen socket
        assertEquals(List.of(), ended);
        listen.heardCaller();
        assertTrue(sink.kinds().stream().noneMatch("EndCancelled"::equals), sink.kinds().toString());
    }

    @Test
    void anotherKeysConversationOfTheSameIdIsAnotherConversation() {
        SpeakSession s = open();
        s.join(conversations, CALLER, "c1");
        List<String> ended = new ArrayList<>();
        Conversations.Seat other = conversations.listener(new Principal("k2", Set.of(Scope.LISTEN), "k2"), "c1",
                ended::add);
        s.text(speak("Goodbye."));
        s.text(END);
        speech(0).chunk(new Audio(new float[RATE], RATE));
        speech(0).done();
        other.heardCaller();
        assertTrue(sink.kinds().stream().noneMatch("EndCancelled"::equals), "another key's caller cancels nothing");
        timers.fire();
        assertEquals(List.of(), ended, "and isn't told of this one's end");
    }

    @Test
    void aSocketLeavesItsConversationHoweverItEnds() {
        SpeakSession gone = open();
        gone.join(conversations, CALLER, "c1");
        gone.closed();   // the client went
        assertEquals(0, conversations.size());
        SpeakSession failed = open();
        failed.join(conversations, CALLER, "c1");
        failed.text(speak("Hello."));
        failed.text("{\"type\":\"Flush\"}");
        speech(0).future.completeExceptionally(new EngineException(EngineException.Reason.NO_ROOM, "no room", null));
        assertEquals(SpeakSession.SERVER_ERROR, sink.closeCode);
        assertEquals(0, conversations.size());
        SpeakSession ended = open();
        ended.join(conversations, CALLER, "c1");
        ended.text(END);
        timers.fire();   // nothing to say: the grace runs out, and the conversation ends
        assertEquals(SpeakSession.NORMAL, sink.closeCode);
        assertEquals(0, conversations.size());
    }
    @Test
    void anEndRefusedWithAWarningIsNotCancelledByTheCaller() {
        SpeakSession s = open();
        Conversations.Seat listen = joined(s, new ArrayList<>());
        s.text("{\"type\":\"EndAfterSpeech\",\"grace_ms\":-1}");
        assertEquals(List.of("Warning"), sink.kinds());
        listen.heardCaller();
        assertEquals(List.of("Warning"), sink.kinds(), "no end was pending: nothing to cancel");
    }

    @Test
    void anEndsTimerThatFiresAfterTheCallerCancelledItEndsNothing() {
        SpeakSession s = open();
        List<String> ended = new ArrayList<>();
        Conversations.Seat listen = joined(s, ended);
        s.text(END);
        Runnable late = timers.task;   // the grace ran out on the pacing thread as the caller spoke
        assertNotNull(late);
        listen.heardCaller();
        late.run();
        assertEquals(List.of("EndCancelled"), sink.kinds());
        assertEquals(-1, sink.closeCode);
        assertEquals(List.of(), ended);
    }
}
