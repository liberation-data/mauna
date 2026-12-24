package org.fornax4j.mauna.listen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.FakeVoiceEngines;
import org.fornax4j.mauna.engine.FakeVoiceEngines.FakeStream;
import org.fornax4j.mauna.engine.ListenEvent;
import org.fornax4j.mauna.engine.ListenOptions;
import org.fornax4j.mauna.engine.Transcript;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.socket.Sink;
import org.fornax4j.mauna.stats.Stats;
import org.fornax4j.mauna.usage.Usage;

/** The stream every live protocol shares, driven as a protocol would, with no protocol's wire format on top. */
class StreamDriverTest {

    private static final String LOG_NAME = StreamDriverTest.class.getName();
    private static final ListenOptions OPTIONS = new ListenOptions(16000, "en", List.of(), null, true);
    private static final StreamDriver.Ending ASKED = new StreamDriver.Ending("ended as asked", true);
    private static final StreamDriver.Ending GONE = new StreamDriver.Ending("the client went", false);

    /** How the socket was closed. */
    private static final class Closes implements Sink {
        int code = -1;
        String reason;
        int times;

        @Override public synchronized void text(String json) { throw new AssertionError("the driver sends no messages"); }
        @Override public synchronized void close(int code, String reason) {
            this.code = code;
            this.reason = reason;
            times++;
        }
    }

    /** What a meter was told. */
    private static final class Counted implements Usage.Meter {
        final List<Double> heard = new ArrayList<>();
        int served;

        @Override public synchronized void served() { served++; }
        @Override public synchronized void heard(double seconds) { heard.add(seconds); }
        @Override public synchronized void spoke(long characters) { throw new AssertionError("a stream only hears"); }
    }

    /** Runs the queue at once, unless held: then a test can change the state before what it posted runs. */
    private static final class Holdable implements Executor {
        final List<Runnable> held = new ArrayList<>();
        boolean holding;

        @Override public void execute(Runnable r) {
            if (holding) held.add(r);
            else r.run();
        }

        void release() {
            holding = false;
            List<Runnable> now = List.copyOf(held);
            held.clear();
            now.forEach(Runnable::run);
        }
    }

    private final FakeVoiceEngines engines = new FakeVoiceEngines(List.of(
            new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)));
    private final Closes sink = new Closes();
    private final Stats stats = new Stats();
    private final Counted meter = new Counted();
    private final AtomicLong clockNanos = new AtomicLong();
    private final Holdable queue = new Holdable();
    private final List<ListenEvent> handled = new ArrayList<>();
    /** Schedules nothing that runs: a test checks idleness by hand, on its own clock. */
    private final ScheduledThreadPoolExecutor idleClock = new ScheduledThreadPoolExecutor(1) {
        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable r, long first, long delay, TimeUnit unit) {
            return super.scheduleWithFixedDelay(() -> { }, 1, 1, TimeUnit.HOURS);
        }
    };

    @AfterEach
    void stopIdleClock() { idleClock.shutdownNow(); }

    private StreamDriver driver() {
        return new StreamDriver(System.getLogger(LOG_NAME), engines, "whisper", sink, stats, "test.stream",
                clockNanos::get, queue, meter, idleClock, "idle, in the protocol's words");
    }

    private StreamDriver opened() {
        StreamDriver d = driver();
        d.open(OPTIONS, handled::add);
        return d;
    }

    private FakeStream stream() { return engines.streams().get(0); }

    private static ListenEvent.Final fin(double start, double end) {
        return new ListenEvent.Final(new Transcript("words", "en", List.of()), start, end, true);
    }

    @Test
    void anEngineThatRefusesWithTheClientsFaultClosesWithItsClientMessageUnlogged() {
        engines.failingToListen(new EngineException(EngineException.Reason.UNSUPPORTED,
                "no listen in /srv/models/whisper.bin", "no streaming here", null));
        StreamDriver[] d = new StreamDriver[1];
        assertEquals(List.of(), thrownLogged(LOG_NAME, () -> d[0] = opened()));
        assertEquals(StreamDriver.SERVER_ERROR, sink.code);
        assertEquals("no streaming here", sink.reason);
        assertEquals(StreamDriver.State.ENDED, d[0].state());
        assertEquals(0, meter.served, "not served: the engine refused it");
    }

    @Test
    void anEngineThatFailsToOpenIsLoggedThroughTheProtocolsLoggerAndClosesWithAFixedReason() {
        EngineException failure = new EngineException(EngineException.Reason.FAILED,
                "can't load /srv/models/whisper.bin", null);
        engines.failingToListen(failure);
        assertEquals(List.of(failure), thrownLogged(LOG_NAME, this::opened));
        assertEquals(StreamDriver.SERVER_ERROR, sink.code);
        assertEquals("the model failed; the server's log says why", sink.reason);
    }

    @Test
    void aStreamThatOpensIsServedOnceAndPassesItsEventsOn() {
        opened();
        assertEquals(1, meter.served);
        assertEquals(16000, stream().options.sampleRate());
        ListenEvent partial = new ListenEvent.Partial("wor", 0, 0.5);
        stream().emit(partial);
        assertEquals(List.of(partial), handled);
    }

    @Test
    void aFailedEventEndsTheStreamWith1011AndIsntPassedOn() {
        StreamDriver d = opened();
        IllegalStateException cause = new IllegalStateException("fell behind");
        assertEquals(List.of(cause), thrownLogged(LOG_NAME, () -> stream().emit(new ListenEvent.Failed(cause))));
        assertEquals(StreamDriver.SERVER_ERROR, sink.code);
        assertEquals("transcription failed; the server's log says why", sink.reason);
        assertEquals(StreamDriver.State.ENDED, d.state());
        assertTrue(stream().closed());
        assertEquals(List.of(), handled);
    }

    /**
     * A stream the server Mauna runs in refuses part-way (mauna#66): closed in Mauna's fixed words, a refusal, decided,
     * not logged as a failure, and one it couldn't decide on logged as the server's.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "REFUSED, false, the server refused this request",
            "UNDECIDED, true, the server couldn't decide on this request just now; try again"})
    void aStreamTheServerRefusesPartWayClosesInMaunasWordsLoggedOnlyWhenUndecided(EngineException.Reason reason,
            boolean logged, String message) {
        StreamDriver d = opened();
        EngineException refused = new EngineException(reason, "/srv/models/whisper.bin has changed", null);
        assertEquals(logged ? List.of(refused) : List.of(),
                thrownLogged(LOG_NAME, () -> stream().emit(new ListenEvent.Failed(refused))));
        assertEquals(StreamDriver.SERVER_ERROR, sink.code);
        assertEquals(message, sink.reason);
        assertEquals(StreamDriver.State.ENDED, d.state());
    }

    @Test
    void aHandlerThatThrowsEndsTheStreamWith1011() {
        StreamDriver d = driver();
        d.open(OPTIONS, e -> { throw new IllegalStateException("a protocol's bug"); });
        thrownLogged(LOG_NAME, () -> stream().emit(new ListenEvent.Partial("wor", 0, 0.5)));
        assertEquals(StreamDriver.SERVER_ERROR, sink.code);
        assertTrue(stream().closed());
    }

    /** A protocol that records what it was told of a failure, and whether the socket was still open then. */
    private final class Telling implements StreamDriver.Handler {
        final List<Throwable> told = new ArrayList<>();
        final List<Integer> closeCodeWhenTold = new ArrayList<>();
        final List<StreamDriver.State> stateWhenTold = new ArrayList<>();
        StreamDriver driver;

        @Override public void event(ListenEvent event) { handled.add(event); }

        @Override public void failed(Throwable error) {
            told.add(error);
            closeCodeWhenTold.add(sink.code);
            stateWhenTold.add(driver.state());
        }
    }

    @Test
    void aFailedStreamTellsTheProtocolOnceBeforeTheSocketCloses() {
        StreamDriver d = driver();
        Telling t = new Telling();
        t.driver = d;
        d.open(OPTIONS, t);
        IllegalStateException cause = new IllegalStateException("fell behind");
        thrownLogged(LOG_NAME, () -> stream().emit(new ListenEvent.Failed(cause)));
        assertEquals(List.of(cause), t.told);
        assertEquals(List.of(-1), t.closeCodeWhenTold, "told while the socket was open, so it can still send");
        assertEquals(List.of(StreamDriver.State.LISTENING), t.stateWhenTold);
        assertEquals(StreamDriver.SERVER_ERROR, sink.code);
        stream().emit(new ListenEvent.Failed(cause));
        assertEquals(1, t.told.size(), "once");
    }

    @Test
    void aStreamThatFailsToOpenTellsTheProtocolBeforeTheSocketCloses() {
        EngineException refusal = new EngineException(EngineException.Reason.UNSUPPORTED, "no listen", "no streaming",
                null);
        engines.failingToListen(refusal);
        StreamDriver d = driver();
        Telling t = new Telling();
        t.driver = d;
        d.open(OPTIONS, t);
        assertEquals(List.of(refusal), t.told);
        assertEquals(List.of(-1), t.closeCodeWhenTold);
        assertEquals("no streaming", sink.reason);
    }

    @Test
    void aProtocolThatThrowsWhenToldStillHasItsSocketClosed() {
        StreamDriver d = driver();
        d.open(OPTIONS, new StreamDriver.Handler() {
            @Override public void event(ListenEvent event) {}
            @Override public void failed(Throwable error) { throw new IllegalStateException("can't send"); }
        });
        List<Throwable> logged = thrownLogged(LOG_NAME,
                () -> stream().emit(new ListenEvent.Failed(new IllegalStateException("fell behind"))));
        assertEquals(2, logged.size(), "the failure, and the telling's: " + logged);
        assertEquals(StreamDriver.SERVER_ERROR, sink.code);
        assertEquals(StreamDriver.State.ENDED, d.state());
        assertTrue(stream().closed());
    }

    @Test
    void aProtocolNotToldOfAFailureNeedsNoHandlerOfItsOwn() {
        StreamDriver d = opened();   // handled::add: a lambda, with failed() left as it is
        thrownLogged(LOG_NAME, () -> stream().emit(new ListenEvent.Failed(new IllegalStateException("x"))));
        assertEquals(StreamDriver.SERVER_ERROR, sink.code);
        assertEquals(StreamDriver.State.ENDED, d.state());
    }

    @Test
    void theModelNamedAtTheOpenIsTheOneStreamedAndSummarised() {
        FakeVoiceEngines two = new FakeVoiceEngines(List.of(
                new VoiceModel("whisper", Set.of(VoiceModel.Kind.TRANSCRIPTION), true),
                new VoiceModel("parakeet", Set.of(VoiceModel.Kind.TRANSCRIPTION), true)));
        StreamDriver d = new StreamDriver(System.getLogger(LOG_NAME), two, "whisper", sink, stats,
                "test.stream", clockNanos::get, queue, meter, idleClock, "idle");
        d.open("parakeet", OPTIONS, handled::add);
        assertEquals("parakeet", two.calls().get(0).model());
        List<String> summaries = summariesLogged(() -> d.end(StreamDriver.NORMAL, "", ASKED));
        assertTrue(summaries.get(0).startsWith("test.stream parakeet: "), summaries.toString());
    }

    @Test
    void itIsIdleOnlyWhileItListens() {
        StreamDriver d = driver();
        clockNanos.addAndGet(StreamDriver.IDLE.toNanos());
        d.checkIdle();
        assertEquals(-1, sink.code, "the client waits on the open");
        d.open(OPTIONS, handled::add);
        clockNanos.addAndGet(StreamDriver.IDLE.toNanos() - 1);
        d.checkIdle();
        assertEquals(-1, sink.code, "not quite ten seconds since the open");
        d.fromClient(() -> { });
        clockNanos.addAndGet(StreamDriver.IDLE.toNanos() - 1);
        d.checkIdle();
        assertEquals(-1, sink.code, "a client's message starts the time again");
        clockNanos.addAndGet(1);
        d.checkIdle();
        assertEquals(StreamDriver.SERVER_ERROR, sink.code);
        assertEquals("idle, in the protocol's words", sink.reason);
        assertTrue(stream().closed());
    }

    @Test
    void aClosingStreamIsntIdle() {
        StreamDriver d = opened();
        assertTrue(d.closing());
        assertFalse(d.closing(), "closing once");
        clockNanos.addAndGet(Duration.ofSeconds(60).toNanos());
        d.checkIdle();
        assertEquals(-1, sink.code, "the client is owed the rest of its stream");
    }

    @Test
    void itCountsItsAudioAtTheRateItOpensWith() {
        StreamDriver d = driver();
        assertEquals(0, d.sampleRate(), "no rate until it opens");
        assertEquals(0.0, d.seconds());
        d.open(new ListenOptions(8000, null, List.of(), null, true), handled::add);
        assertEquals(8000, d.sampleRate());
        d.feed(new float[4000]);
        assertEquals(0.5, d.seconds(), 1e-9);
        d.end(StreamDriver.NORMAL, "", ASKED);
        assertEquals(List.of(0.5), meter.heard);
    }

    @Test
    void audioFedBeforeTheOpenOrAfterTheEndOrOnceClosingIsIgnored() {
        StreamDriver d = driver();
        d.feed(new float[160]);
        assertEquals(0, d.samples());
        d.open(OPTIONS, handled::add);
        d.feed(new float[1600]);
        assertEquals(1600, d.samples());
        assertEquals(0.1, d.seconds(), 1e-9);
        d.closing();
        d.feed(new float[160]);
        d.end(StreamDriver.NORMAL, "", ASKED);
        d.feed(new float[160]);
        assertEquals(1600, d.samples());
        assertEquals(1600, stream().samplesFed());
    }

    @Test
    void aFinishThenRunsOnTheQueueOnlyWhileTheStreamIsOpen() {
        StreamDriver d = driver();
        List<String> ran = new ArrayList<>();
        assertFalse(d.finish((ok, failure) -> ran.add("before")), "no stream yet");
        d.open(OPTIONS, handled::add);
        assertTrue(d.finish((ok, failure) -> ran.add("listening")));
        d.closing();
        assertTrue(d.finish((ok, failure) -> ran.add("closing")));
        d.end(StreamDriver.NORMAL, "", ASKED);
        assertFalse(d.finish((ok, failure) -> ran.add("after")), "the stream has gone");
        assertEquals(List.of("listening", "closing"), ran);
        assertEquals(2, stream().finishes());
    }

    @Test
    void eventsAfterTheEndAreIgnoredAndItEndsOnce() {
        StreamDriver d = opened();
        queue.holding = true;
        stream().emit(fin(0, 1));   // sent as the stream ends: queued behind the end
        stream().emit(new ListenEvent.Failed(new IllegalStateException("late")));
        d.post(() -> d.end(StreamDriver.NORMAL, "", ASKED));
        queue.holding = false;
        d.end(StreamDriver.NORMAL, "", ASKED);
        queue.release();
        d.end(StreamDriver.SERVER_ERROR, "again", GONE);
        assertEquals(List.of(), handled);
        assertEquals(1, sink.times, "a late failure doesn't close it again");
        assertEquals(StreamDriver.NORMAL, sink.code);
        assertEquals(1, meter.heard.size(), "metered once");
    }

    @Test
    void aClientGoneIsToldHowFromTheStateOnTheQueueAndNotClosed() {
        StreamDriver d = opened();
        d.feed(new float[16000]);
        queue.holding = true;
        List<StreamDriver.State> seen = new ArrayList<>();
        d.clientGone(state -> {
            seen.add(state);
            return GONE;
        });
        d.closing();   // as a CloseStream ahead of it on the queue would
        queue.release();
        assertEquals(List.of(StreamDriver.State.CLOSING), seen);
        assertEquals(-1, sink.code, "its socket is gone already");
        assertTrue(stream().closed());
        assertEquals(List.of(1.0), meter.heard);
    }

    @Test
    void theSummaryCountsFinalsAndNotesAudioNoFinalCoveredUnlessTheClientAskedForTheEnd() {
        List<String> notAsked = summariesLogged(() -> {
            StreamDriver d = opened();
            d.feed(new float[32000]);
            d.finalSent(0.8);
            clockNanos.addAndGet(Duration.ofMillis(2100).toNanos());
            d.end(null, null, GONE);
        });
        assertEquals(List.of("test.stream whisper: 2.0 s of audio over 2100 ms, 1 finals; the client went, with the "
                + "last 1.2 s of audio not yet in a final"), notAsked);
        List<String> asked = summariesLogged(() -> {
            StreamDriver d = opened();
            d.feed(new float[32000]);
            d.finalSent(0.8);
            d.end(StreamDriver.NORMAL, "", ASKED);
        });
        assertEquals(List.of("test.stream whisper: 2.0 s of audio over 0 ms, 1 finals; ended as asked"), asked);
    }

    /** Whisper's "Thank you." for a hum, as it came through the listen socket. */
    private static ListenEvent.Final hum() {
        return new ListenEvent.Final(new Transcript("Thank you.", "en", List.of(
                new Transcript.Word("thank", 0.70, 0.70, 0.185), new Transcript.Word("you", 0.70, 0.72, 0.977))),
                0.0, 0.74, true);
    }

    @Test
    void aFinalWithNoSpeechBehindItReachesTheProtocolEmptyWithItsTimesAndIsCounted() {
        List<String> summaries = summariesLogged(() -> {
            StreamDriver d = opened();
            d.feed(new float[16000]);
            stream().emit(hum());
            d.finalSent(0.74);
            d.end(StreamDriver.NORMAL, "", ASKED);
        });
        assertEquals(List.of(new ListenEvent.Final(new Transcript("", "en", List.of()), 0.0, 0.74, true)), handled);
        assertEquals(List.of("test.stream whisper: 1.0 s of audio over 0 ms, 1 finals (1 sent empty as no speech); "
                + "ended as asked"), summaries);
    }

    /** A steady 110 Hz hum, as a fan makes: the first seven harmonics. */
    private static float[] humming(double seconds) {
        float[] x = new float[(int) (seconds * 16000)];
        for (int i = 0; i < x.length; i++)
            for (int k = 1; k <= 7; k++) x[i] += (float) (0.03 * Math.sin(2 * Math.PI * 110 * k * i / 16000.0) / k);
        return x;
    }

    /** Noise, which changes all the time, as speech does. */
    private static float[] noise(double seconds) {
        java.util.Random random = new java.util.Random(1);
        float[] x = new float[(int) (seconds * 16000)];
        for (int i = 0; i < x.length; i++) x[i] = (float) (0.05 * random.nextGaussian());
        return x;
    }

    /** Whisper's "and" for that hum: a word it was sure of, over 400 ms. */
    private static ListenEvent.Final and() {
        return new ListenEvent.Final(new Transcript("and", "en", List.of(new Transcript.Word("and", 0.63, 1.03, 0.876))),
                0.17, 1.03, true);
    }

    @Test
    void aShortFinalOverASteadySoundIsSentEmptyAndOverChangingSoundIsNot() {
        StreamDriver d = opened();
        d.feed(humming(1.2));
        stream().emit(and());
        d.feed(noise(1.2));
        ListenEvent.Final later = new ListenEvent.Final(new Transcript("and", "en",
                List.of(new Transcript.Word("and", 1.5, 1.9, 0.876))), 1.3, 2.3, true);
        stream().emit(later);
        assertEquals(List.of(new ListenEvent.Final(new Transcript("", "en", List.of()), 0.17, 1.03, true), later),
                handled);
    }

    @Test
    void audioTooSlowToMeasureIsJudgedOnItsWordsAlone() {
        StreamDriver d = driver();
        d.open(new ListenOptions(4000, "en", List.of(), null, true), handled::add);
        d.feed(new float[4000]);
        stream().emit(and());   // sure of, over plenty of time: kept, with no sound to call it steady
        stream().emit(hum());   // no word heard: sent empty
        assertEquals(List.of(and(), new ListenEvent.Final(new Transcript("", "en", List.of()), 0.0, 0.74, true)),
                handled);
    }

    @Test
    void aClientThatKeepsStrayWordsGetsTheFinalAsTheEngineGaveIt() {
        List<String> summaries = summariesLogged(() -> {
            StreamDriver d = driver();
            d.keepStrayWords();
            d.open(OPTIONS, handled::add);
            d.feed(humming(1.2));
            stream().emit(hum());
            d.end(StreamDriver.NORMAL, "", ASKED);
        });
        assertEquals(List.of(hum()), handled);
        assertEquals(List.of("test.stream whisper: 1.2 s of audio over 0 ms, 0 finals; ended as asked"), summaries);
    }

    @Test
    void aFinalWithSpeechAndPartialsGoThroughAsTheyCame() {
        StreamDriver d = opened();
        ListenEvent.Partial partial = new ListenEvent.Partial("Thank", 0, 0.5);
        ListenEvent.Final yes = new ListenEvent.Final(new Transcript("Yes.", "en",
                List.of(new Transcript.Word("yes", 0.38, 0.78, 0.691))), 0, 1.13, false);
        stream().emit(partial);
        stream().emit(yes);
        assertEquals(List.of(partial, yes), handled);
    }

    @Test
    void theTailOfATurnGoesUnmentioned() {
        List<String> summaries = summariesLogged(() -> {
            StreamDriver d = opened();
            d.feed(new float[16000]);
            d.finalSent(0.95);
            d.end(null, null, GONE);
        });
        assertEquals(List.of("test.stream whisper: 1.0 s of audio over 0 ms, 1 finals; the client went"), summaries);
    }

    @Test
    void lagsAreTimedFromWhenTheirAudioArrivedUnderTheStatsName() {
        StreamDriver d = opened();
        d.feed(new float[16000]);
        clockNanos.addAndGet(Duration.ofMillis(300).toNanos());
        d.feed(new float[16000]);
        clockNanos.addAndGet(Duration.ofMillis(200).toNanos());
        d.lag("final_lag", 0.5);
        var latency = stats.snapshot().get("latency").get(0);
        assertEquals("test.stream", latency.get("kind").asString());
        assertEquals("final_lag", latency.get("metric").asString());
        assertEquals(500.0, latency.get("ms").get("p50").asDouble(), 1e-6, "its audio came in the first feed");
    }

    /** The throwables the named log got while {@code body} ran. */
    private static List<Throwable> thrownLogged(String name, Runnable body) {
        return logged(name, body).stream().map(LogRecord::getThrown).filter(t -> t != null).toList();
    }

    /** The stream summaries Stats logged while {@code body} ran. */
    private static List<String> summariesLogged(Runnable body) {
        return logged(Stats.class.getName(), body).stream().map(LogRecord::getMessage)
                .filter(m -> m.startsWith("test.stream ")).toList();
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
}
