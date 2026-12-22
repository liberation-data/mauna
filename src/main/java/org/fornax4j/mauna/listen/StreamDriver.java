package org.fornax4j.mauna.listen;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.ListenEvent;
import org.fornax4j.mauna.engine.ListenOptions;
import org.fornax4j.mauna.engine.Transcript;
import org.fornax4j.mauna.engine.TranscriptionStream;
import org.fornax4j.mauna.engine.VoiceEngines;
import org.fornax4j.mauna.socket.Serial;
import org.fornax4j.mauna.socket.Sink;
import org.fornax4j.mauna.stats.Stats;
import org.fornax4j.mauna.usage.Usage;

/**
 * A live transcription socket's stream, whatever its protocol: the engine's stream, opened, fed, finished and closed;
 * the queue its client's messages and the engine's events run on, one at a time and in order; its idle time-out; the
 * latencies, usage and summary every stream gives. A protocol ({@link ListenSession}, Deepgram's) reads its client's
 * messages, decodes their audio, and writes its own replies from the engine's events, which reach it through
 * {@link Handler}; this does the rest, the same for each.
 *
 * <p>Client messages are {@linkplain #fromClient called}: the socket's thread waits for each, which holds back a client
 * that sends faster than it is heard, and lets Jetty reuse the message's buffer once it returns. The engine's events and
 * a finish's completion are {@linkplain #post posted}: the engine never waits on the session, so the session may feed,
 * finish and close the stream from an event without the two waiting on each other. A posted event that throws closes
 * the socket with {@link #SERVER_ERROR}.
 *
 * <p>{@link #open}, {@link #fromClient}, {@link #post} and {@link #clientGone} queue their work themselves; its other
 * methods ({@link #feed}, {@link #finish}, {@link #closing}, {@link #end}, {@link #lag}, {@link #state} and the rest)
 * hold no lock: call them only on the queue, from a client's message, an event, a finish's {@code then} or a posted
 * task.
 *
 * <p>A final with no speech behind it ({@link StrayWords}: the "Thank you." Whisper writes for a hum or a breath)
 * reaches the protocol as an empty final, with the same times and end of speech, unless the client asked to
 * {@linkplain #keepStrayWords keep them}; the summary counts them.
 */
public final class StreamDriver {

    /** A normal close: the stream ended as the client asked. */
    public static final int NORMAL = 1000;
    /** The server couldn't go on: the engine failed. */
    public static final int SERVER_ERROR = 1011;

    /** How long a socket may go with no audio and no message, while it listens, before it is closed: by default. */
    public static final Duration IDLE = Duration.ofSeconds(10);

    /** The most arrival times it keeps. */
    static final int MAX_ARRIVALS = 4096;

    /** Audio after the last final shorter than this goes unmentioned: the tail of a turn, not audio lost. */
    private static final double UNFINISHED_MIN_SECONDS = 0.1;

    /** What a protocol does with the engine's events, on the queue, while the stream is open. */
    public interface Handler {
        /** An engine event other than {@link ListenEvent.Failed}, which ends the stream here. */
        void event(ListenEvent event);

        /**
         * The stream failed to open, or failed once open (the engine's {@link ListenEvent.Failed}, or an event that
         * threw): told once, on the queue, just before the socket closes, so a protocol whose clients read a failure
         * from a message rather than the close (OpenAI's {@code error}) can send one. What it throws is logged, and
         * the socket closes all the same. Nothing by default: Deepgram's clients read the close.
         *
         * @param error the engine's failure; an {@link EngineException}'s {@link EngineException#clientMessage()} is
         *              what its client may be told, and nothing else of it
         */
        default void failed(Throwable error) {}

        /**
         * Transcription has fallen {@code seconds} behind the audio ({@link #BEHIND}): told once, until it has
         * {@linkplain #caughtUp caught up}, so a client can say that listening is slow rather than show nothing. Nothing
         * by default: the server's log says it whatever the protocol.
         */
        default void behind(double seconds) {}

        /** Transcription is back within {@link #CAUGHT_UP} of the audio, after {@link #behind}. Nothing by default. */
        default void caughtUp() {}
    }

    /**
     * How far behind the audio transcription may fall before the protocol is told and the log says so: the engine reads
     * every 400 ms of speech, so seconds behind is a model starved of its GPU or CPU, not a slow word.
     */
    public static final Duration BEHIND = Duration.ofSeconds(3);

    /** How close to the audio transcription must come again, after falling {@link #BEHIND}, to have caught up. */
    public static final Duration CAUGHT_UP = Duration.ofSeconds(1);

    /**
     * How a stream ended, for its summary, so a stream with few finals or none explains itself. A protocol adds its own,
     * in its own terms (Deepgram's {@code CloseStream}, say), to these shared ones.
     *
     * @param words what the summary says, after the numbers
     * @param asked whether the client asked for the end and waited for its last finals: if not, the summary also says
     *              how much audio came after the last final, which no final covers
     */
    public record Ending(String words, boolean asked) {
        /** Failed to open. */
        public static final Ending OPEN_FAILED = new Ending("failed to open", false);
        /** Failed to finish. */
        public static final Ending FINISH_FAILED = new Ending("failed to finish", false);
        /** The engine's stream failed, or an event did. */
        public static final Ending FAILED = new Ending("transcription failed", false);
        /** Closed as idle. */
        public static final Ending IDLE = new Ending("closed as idle", false);
    }

    /** Where the stream is: each event moves it on, or leaves it as it is. */
    public enum State {
        /** The engine's stream is opening: nothing to feed yet. */
        OPENING,
        /** Audio in, results out. */
        LISTENING,
        /** The client asked it to end: no audio after it; waiting for the stream to finish. */
        CLOSING,
        /** Nothing more goes out. */
        ENDED
    }

    private final System.Logger log;
    private final VoiceEngines engines;
    /** The model its stats and summary name: the one given, or the one {@link #open} named. */
    private String model;
    /** The rate of the audio it is fed, as {@link #open}'s options give it; 0 before it opens. */
    private int sampleRate;
    private final Sink sink;
    private final Stats stats;
    private final String statsName;
    private final LongSupplier nanos;
    private final Usage.Meter meter;
    private final Serial events;
    private final ScheduledExecutorService idleClock;
    private final String idleReason;
    private final Duration idle;
    private final long opened;

    private Handler handler;
    private TranscriptionStream stream;
    private State state = State.OPENING;
    private ScheduledFuture<?> idleChecks;
    /** When the client's last message was handled, or the stream opened: the client could send from then. */
    private long lastHeard;
    /** When each fed stretch of audio arrived: its end, in samples, and the time; to time events against it. */
    private final ArrayDeque<long[]> arrivals = new ArrayDeque<>();
    private long samples;
    private int finals;
    /** Finals sent empty, as stray words ({@link StrayWords}). */
    private int strays;
    private boolean keepStrayWords;
    /** How the sound changes, for {@link StrayWords}; null before the stream opens, or when stray words are kept. */
    private SoundChange sound;
    /** Where the latest final ends, in seconds of the stream: the audio after it had no final yet. */
    private double finalEnd;
    /** How far into the audio the engine's events have come, in samples. */
    private long heardTo;
    /** Whether speech is under way: from {@code SpeechStarted} to its {@code SpeechEnded}, the engine reads as it goes. */
    private boolean inSpeech;
    /** Whether the engine sends Partials, as {@link #open}'s options ask: if not, it reads speech only once it ends. */
    private boolean interim;
    /** The silence that ends a turn, as {@link #open}'s options give it; null for none. */
    private Integer endpointingMs;
    /** Where the turn's endpoint falls, in samples, once its speech has ended: its final is owed from then; -1 if none. */
    private long endpoint = -1;
    /** When each finish not yet done was asked, in nanoseconds, oldest first: the engine owes each its finals. */
    private final ArrayDeque<Long> finishing = new ArrayDeque<>();
    /** Whether the protocol was told the stream is {@linkplain Handler#behind behind}, and not yet that it caught up. */
    private boolean behind;
    /** How often it fell behind, and the most it was behind, in seconds, for the summary. */
    private int fellBehind;
    private double mostBehind;

    /**
     * @param log        where its failures are logged: the protocol's own logger, so a log's settings name the protocol
     * @param model      the engine's model it streams with, which its stats and summary name, unless {@link #open}
     *                   names another
     * @param sink       where the socket is closed as the stream ends; the protocol sends its own messages to it
     * @param statsName  what its stats and summary are filed under ({@code listen.stream})
     * @param nanos      a monotonic clock in nanoseconds ({@code System::nanoTime})
     * @param events     runs the queue: {@code Runnable::run} makes a test step by step
     * @param meter      served once the stream opens (not if the engine refuses it); its audio counted once, as it ends
     * @param idleClock  where its idle checks are scheduled
     * @param idleReason the close reason an idle socket is given: each protocol words it as its own service does
     */
    public StreamDriver(System.Logger log, VoiceEngines engines, String model, Sink sink, Stats stats,
            String statsName, LongSupplier nanos, Executor events, Usage.Meter meter, ScheduledExecutorService idleClock,
            String idleReason) {
        this(log, engines, model, sink, stats, statsName, nanos, events, meter, idleClock, idleReason, IDLE);
    }

    /**
     * As above, with an idle limit of its own rather than {@link #IDLE}: a protocol whose clients may pause longer
     * between messages (OpenAI's, with push to talk) waits longer before it closes the socket.
     *
     * @param idle how long it may go with no audio and no message, while it listens, before it closes the socket
     */
    public StreamDriver(System.Logger log, VoiceEngines engines, String model, Sink sink, Stats stats,
            String statsName, LongSupplier nanos, Executor events, Usage.Meter meter, ScheduledExecutorService idleClock,
            String idleReason, Duration idle) {
        this.log = Objects.requireNonNull(log, "log");
        this.engines = Objects.requireNonNull(engines, "engines");
        this.model = Objects.requireNonNull(model, "model");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.stats = Objects.requireNonNull(stats, "stats");
        this.statsName = Objects.requireNonNull(statsName, "statsName");
        this.nanos = Objects.requireNonNull(nanos, "nanos");
        this.meter = Objects.requireNonNull(meter, "meter");
        this.events = new Serial(Objects.requireNonNull(events, "events"), this::failed);
        this.idleClock = Objects.requireNonNull(idleClock, "idleClock");
        this.idleReason = Objects.requireNonNull(idleReason, "idleReason");
        this.idle = Objects.requireNonNull(idle, "idle");
        if (idle.isNegative() || idle.isZero()) throw new IllegalArgumentException("idle must be positive, not " + idle);
        this.opened = nanos.getAsLong();
    }

    /**
     * Opens the engine's stream, on the queue, the caller waiting: a failure closes the socket with its reason. Its
     * events go to {@code handler}. Served (metered) once it opens, not if the engine refuses it. The audio it is fed
     * is at {@code options}' rate, which its seconds, lags and usage count in: a protocol whose client picks its format
     * after the socket opens (OpenAI's) knows the rate only then.
     */
    public void open(ListenOptions options, Handler handler) { open(model, options, handler); }

    /**
     * As above, with the model named now: a protocol whose client picks its model once the socket is open (OpenAI's,
     * in a {@code session.update}) opens the stream only then.
     */
    public void open(String model, ListenOptions options, Handler handler) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(options, "options");
        events.call(() -> {
            if (state != State.OPENING) return;
            this.model = model;
            this.sampleRate = options.sampleRate();
            this.handler = Objects.requireNonNull(handler, "handler");
            this.interim = options.interim();
            this.endpointingMs = options.endpointingMs();
            if (!keepStrayWords && sampleRate >= 8000) sound = new SoundChange(sampleRate);
            try {
                stream = engines.listen(model, options, e -> events.post(() -> event(e)));
            } catch (EngineException e) {
                if (e.serverSide()) log.log(System.Logger.Level.ERROR, "transcription failed to start", e);
                tell(e);
                end(SERVER_ERROR, e.clientMessage(), Ending.OPEN_FAILED);
                return;
            }
            state = State.LISTENING;
            meter.served();
            // Scheduled here, in turn with end(), so an end that comes as the checks start still cancels them. Timed
            // from now: the client waits on the open before it sends.
            lastHeard = nanos.getAsLong();
            idleChecks = idleClock.scheduleWithFixedDelay(() -> events.post(this::checkIdle), 1, 1, TimeUnit.SECONDS);
        });
    }

    /**
     * Handles a client's message on the queue, the caller waiting, then starts its idle time again: from when it was
     * handled, not when it came, as the client can't send its next one while an engine slow to take audio holds this one.
     */
    public void fromClient(Runnable message) {
        events.call(() -> {
            try {
                message.run();
            } finally {
                lastHeard = nanos.getAsLong();
            }
        });
    }

    /**
     * Runs {@code task} on the queue, later; the caller doesn't wait. For work that must follow what the queue holds now
     * (an event the engine sent within a feed, say). One that throws ends the stream with {@link #SERVER_ERROR}.
     */
    public void post(Runnable task) { events.post(task); }

    /**
     * Closes the socket with {@link #SERVER_ERROR}, once the client has sent nothing for its idle limit while it
     * listens. Not while the stream opens (the client waits on it) nor once it closes (the server owes the rest).
     */
    public void checkIdle() {
        if (state == State.LISTENING && nanos.getAsLong() - lastHeard >= idle.toNanos())
            end(SERVER_ERROR, idleReason, Ending.IDLE);
        else checkBehind();
    }

    /** Feeds decoded mono audio to the stream, while it listens, noting when it came. */
    public void feed(float[] mono) {
        if (state != State.LISTENING || mono.length == 0) return;
        samples += mono.length;
        arrivals.addLast(new long[] {samples, nanos.getAsLong()});
        // An event is about the last minute or so of audio: older arrivals can go.
        long keep = samples - 120L * sampleRate;
        while (arrivals.size() > 1 && arrivals.peekFirst()[0] < keep) arrivals.removeFirst();
        // A client sending tiny messages would otherwise add one per message: the oldest go first.
        while (arrivals.size() > MAX_ARRIVALS) arrivals.removeFirst();
        if (sound != null) sound.feed(mono);
        stream.feed(mono);
    }

    /**
     * Asks the stream for finals for all it has heard, going on after; {@code then} runs on the queue once it has, from
     * the thread that completes it, before the engine posts its next event, so a protocol can tell the finals a finish
     * brought from those after it. Only while the stream is open (listening or closing): before it opens or once it has
     * ended there is no stream to finish, and nothing happens.
     *
     * @param then given the failure, or null once the finish's finals have all come
     * @return whether it asked: false, and {@code then} never runs, if the stream wasn't open
     */
    public boolean finish(BiConsumer<Void, Throwable> then) {
        if (state != State.LISTENING && state != State.CLOSING) return false;
        CompletableFuture<Void> f = stream.finish();
        finishing.addLast(nanos.getAsLong());
        f.whenComplete((ok, failure) -> events.post(() -> {
            finished();
            then.accept(ok, failure);
        }));
        return true;
    }

    /**
     * A finish is done: the engine has read all the audio before it, so the time it took is how far behind it was. Only
     * a stream already behind is judged: one that finishes late has its finals now, and a client is better not told.
     * A turn whose end came before now ended before the finish, which settled it: an endpoint before the finish had its
     * final already, and one after it has none, as the engine closes the turn there (its end may come only after the
     * finish was asked, as the engine reads behind the client).
     */
    private void finished() {
        endpoint = -1;
        Long asked = finishing.pollFirst();
        if (asked != null && behind && state != State.ENDED) judge(nanos.getAsLong() - asked);
    }

    /** No audio after this: the stream is closing ({@link State#CLOSING}), if it listens. Returns whether it did. */
    public boolean closing() {
        if (state != State.LISTENING) return false;
        state = State.CLOSING;
        return true;
    }

    /**
     * Sends finals as the engine gives them, stray words and all ({@link StrayWords}), rather than empty: for a client
     * that judges them itself. Call it before the stream opens.
     */
    public void keepStrayWords() { keepStrayWords = true; }

    /** Where the stream is. */
    public State state() { return state; }

    /** Samples fed so far. */
    public long samples() { return samples; }

    /** Seconds of audio fed so far. */
    public double seconds() { return samples == 0 ? 0 : (double) samples / sampleRate; }

    /** The rate of the audio it is fed, from the options it opened with; 0 before it opens. */
    public int sampleRate() { return sampleRate; }

    /** A final ending at {@code end} seconds was sent: counted for the summary. */
    public void finalSent(double end) {
        finals++;
        finalEnd = Math.max(finalEnd, end);
    }

    /** Records under {@code metric} how long after the audio at {@code at} seconds arrived this moment is. */
    public void lag(String metric, double at) {
        long since = since(Math.round(at * sampleRate));
        if (since >= 0) stats.observe(statsName, model, metric, Duration.ofNanos(since));
    }

    /** How long ago, in nanoseconds, the audio up to {@code sample} arrived; -1 if it hasn't, or is too old to say. */
    private long since(long sample) {
        for (long[] a : arrivals)
            if (a[0] >= sample) return Math.max(0, nanos.getAsLong() - a[1]);
        return -1;
    }

    private void event(ListenEvent event) {
        if (state == State.ENDED) return;
        if (event instanceof ListenEvent.Failed f) {
            failed(f.error());
            return;
        }
        if (!keepStrayWords && event instanceof ListenEvent.Final f
                && StrayWords.stray(f.transcript(), StrayWords.change(f.transcript(), sound))) {
            strays++;
            event = new ListenEvent.Final(new Transcript("", f.transcript().language(), List.of()), f.start(), f.end(),
                    f.endOfSpeech());
        }
        handler.event(event);
        if (state != State.ENDED) heard(event);   // after the event, which a protocol may have ended the stream on
    }

    /**
     * Notes how far into the audio an event is, and whether transcription is behind: an event that came {@link #BEHIND}
     * or more after the engine could first have given it, or none for that long after one is owed ({@link #checkBehind}).
     * A turn's final is owed once the silence reaches its endpoint, not from its end, which comes before that silence;
     * other finals (a full window, a finish) are about audio read before, so they say nothing of how far it has come.
     */
    private void heard(ListenEvent event) {
        double at = switch (event) {
            case ListenEvent.SpeechStarted s -> {
                inSpeech = true;
                endpoint = -1;   // the turn goes on: its endpoint is the next silence's
                yield s.at();
            }
            case ListenEvent.SpeechEnded e -> {
                inSpeech = false;
                if (endpointingMs != null) endpoint = Math.round((e.at() + endpointingMs / 1000.0) * sampleRate);
                yield e.at();
            }
            case ListenEvent.Partial p -> p.end();
            case ListenEvent.Final f when f.endOfSpeech() -> {
                long due = Math.max(Math.round(f.end() * sampleRate), endpoint);
                endpoint = -1;
                judge(since(due));
                yield Double.NaN;
            }
            case ListenEvent.Final f -> Double.NaN;
            case ListenEvent.Failed f -> Double.NaN;
        };
        if (Double.isNaN(at)) return;
        long sample = Math.round(at * sampleRate);
        if (sample < heardTo) return;   // a final for audio the stream heard already says nothing of how far it is
        heardTo = sample;
        judge(since(sample));
    }

    /**
     * Whether transcription is behind with nothing heard, by what the engine owes: while speech is under way with
     * interim results, a Partial every 400 ms of audio, so audio that came {@link #BEHIND} ago with no event since is
     * audio it hasn't read; once speech has ended, the turn's final at its endpoint; and a finish's finals, from when it
     * was asked. Without interim results it reads nothing until speech ends, so speech alone owes nothing. Called each
     * second, while the stream is open (a closing one too: its client waits on the finish).
     */
    void checkBehind() {
        if (state != State.LISTENING && state != State.CLOSING) return;
        long lag = inSpeech ? (interim ? since(heardTo + 1) : -1) : endpoint >= 0 ? since(endpoint) : -1;
        if (!finishing.isEmpty()) lag = Math.max(lag, nanos.getAsLong() - finishing.peekFirst());
        judge(lag);
    }

    /** Tells the protocol, and the log, when transcription falls {@code lag} nanoseconds behind, and when it catches up. */
    private void judge(long lag) {
        if (lag < 0) return;
        double seconds = lag / 1e9;
        if (behind) mostBehind = Math.max(mostBehind, seconds);
        if (!behind && lag >= BEHIND.toNanos()) {
            behind = true;
            fellBehind++;
            mostBehind = Math.max(mostBehind, seconds);
            log.log(System.Logger.Level.WARNING, String.format(Locale.ROOT,
                    "%s %s: transcription is %.1f s behind the audio; the model may be short of its GPU or CPU",
                    statsName, model, seconds));
            handler.behind(Math.round(seconds * 10) / 10.0);
        } else if (behind && lag < CAUGHT_UP.toNanos()) {
            behind = false;
            log.log(System.Logger.Level.INFO, String.format(Locale.ROOT, "%s %s: transcription caught up with the audio",
                    statsName, model));
            handler.caughtUp();
        }
    }

    /**
     * Ends the stream once: no more messages, the audio metered, the stream closed, then the socket, even if metering
     * or the stream's close fails: a client would otherwise wait on an open socket that sends nothing more. Ended first,
     * so a failure here, handled by {@link #failed}, doesn't end it again and meter its audio twice.
     *
     * @param code   the close code, or null when the client went: its socket is gone already
     * @param reason the close reason
     * @param how    how, for the summary
     */
    public void end(Integer code, String reason, Ending how) {
        if (state == State.ENDED) return;
        state = State.ENDED;
        ScheduledFuture<?> checks = idleChecks;
        if (checks != null) checks.cancel(false);
        try {
            summarise(how);
        } finally {
            try {
                if (stream != null) stream.close();
            } finally {
                if (code != null) sink.close(code, reason);
            }
        }
    }

    /**
     * The client went away: ends the stream, on the queue, with no close (its socket is gone already). How it ended is
     * read on the queue, from the state the stream is in then: a stream closing as the client asked says so.
     */
    public void clientGone(Function<State, Ending> how) { events.post(() -> end(null, null, how.apply(state))); }

    /**
     * Logs the stream (numbers only, and how it ended), and counts its audio: called once, as it ends. A stream stopped
     * before it finished also says how much audio came after its last final, which no final covers.
     */
    private void summarise(Ending how) {
        double heard = seconds();
        meter.heard(heard);
        String summary = String.format(Locale.ROOT, "%s %s: %.1f s of audio over %d ms, %d finals%s %s",
                statsName, model, heard, (nanos.getAsLong() - opened) / 1_000_000, finals,
                (strays == 0 ? "" : String.format(Locale.ROOT, " (%d sent empty as no speech)", strays)) + ";",
                how.words());
        double unfinished = heard - finalEnd;
        if (!how.asked() && unfinished >= UNFINISHED_MIN_SECONDS)
            summary += String.format(Locale.ROOT, ", with the last %.1f s of audio not yet in a final", unfinished);
        if (fellBehind > 0)
            summary += String.format(Locale.ROOT, "; transcription fell behind the audio %d time%s, by up to %.1f s",
                    fellBehind, fellBehind == 1 ? "" : "s", mostBehind);
        stats.log(summary);
    }

    /**
     * The engine's stream failed, or an event from the engine or a finish threw: closes the socket rather than leave it
     * stuck. A client's message needs no such care: what it throws reaches the socket, which closes.
     */
    private void failed(Throwable t) {
        log.log(System.Logger.Level.ERROR, "transcription failed", t);
        tell(t);
        end(SERVER_ERROR, "transcription failed; the server's log says why", Ending.FAILED);
    }

    /** Tells the protocol of a failure, once, before the end: what it throws is logged, and the end comes anyway. */
    private void tell(Throwable t) {
        if (handler == null || state == State.ENDED) return;
        try {
            handler.failed(t);
        } catch (RuntimeException e) {
            e.addSuppressed(t);
            log.log(System.Logger.Level.ERROR, "telling the client of a failure failed", e);
        }
    }

    /** How many arrival times it holds now; for tests, between events. */
    int arrivalsHeld() { return arrivals.size(); }
}
