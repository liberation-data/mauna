package org.fornax4j.mauna.speak;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.fornax4j.mauna.audio.AudioDecoderUnavailableException;
import org.fornax4j.mauna.audio.AudioReader;
import org.fornax4j.mauna.audio.AudioTooLongException;
import org.fornax4j.mauna.auth.Principal;
import org.fornax4j.mauna.engine.Audio;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.VoiceEngines;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.listen.ModelInfo;
import org.fornax4j.mauna.socket.Conversations;
import org.fornax4j.mauna.socket.Protocol;
import org.fornax4j.mauna.socket.Serial;
import org.fornax4j.mauna.socket.Sink;
import org.fornax4j.mauna.socket.Timers;
import org.fornax4j.mauna.stats.Stats;
import org.fornax4j.mauna.stats.Timing;
import org.fornax4j.mauna.usage.Usage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * One speak socket, in Deepgram's protocol: {@code Speak} text gathers until {@code Flush}, which speaks it and answers
 * with its audio, as linear16, and then {@code Flushed}; {@code Clear} drops what is pending or being spoken and answers
 * {@code Cleared}; {@code Close} speaks what is left and then closes the socket. Flushes are spoken one after another,
 * in order, each answered even when there was nothing to say, because clients wait for {@code Flushed} before sending
 * more. Knows nothing of the socket itself: what it sends, audio included, goes to a {@link Sink}.
 *
 * <p>Every event, the client's, the engine's and a write's, runs on one {@link Serial} queue, so the state below is
 * touched by one event at a time and needs no lock. The session is {@linkplain State IDLE}, {@code SPEAKING} a piece,
 * {@code WRITING} a piece's audio, or {@code ENDED}. Each piece of speech has a number; output and completions carry
 * theirs, and those of a piece cleared or ended meanwhile are dropped.
 *
 * <p>Mauna's own messages fill a voice agent's pauses with a working sound (mauna#40); stock clients never send them.
 * {@code StartWorking} plays a sound, looped, once the speech sent before it has played, until the speech of a later
 * flush begins, when it fades out under that speech's start; {@code StopWorking}, {@code Clear}, {@code Close} and
 * {@link #MAX_WORKING} end it too. It is sent paced, {@link #FRAME} at a time and {@link #LEAD} ahead of when it
 * plays, so speech never queues behind a long stretch of it. {@code AddWorkingSound} adds a client's own sound for the
 * socket ({@link WorkingSounds}). {@code WorkingStarted} and {@code WorkingStopped}, in order with the audio, bracket the
 * frames that are the sound alone, so a client can tell them from speech.
 *
 * <p>{@code EndAfterSpeech} ends the conversation for an app whose agent decided to hang up (mauna#47): what is left is
 * spoken, as for {@code Close} but answered with {@code Flushed}, and once it has played and a grace window has passed
 * with nothing cancelling it, the socket sends {@code ConversationEnded} and closes, 1000. {@code CancelEnd}, or any
 * {@code Speak}, {@code Flush}, {@code Clear} or {@code StartWorking}, takes it back, answered with
 * {@code EndCancelled}. The speak socket hears nothing of the caller: an app whose listen socket hears the caller in the
 * grace window sends {@code CancelEnd}, or joins its sockets in a conversation ({@link Conversations}, mauna#56), so
 * that the caller's speech on its listen socket cancels the end by itself ({@code EndCancelled} with the cause
 * {@code caller_speech}), and the conversation's end closes its listen socket too.
 */
public final class SpeakSession implements Protocol {

    /** A normal close. */
    public static final int NORMAL = 1000;
    /** The server couldn't go on. */
    public static final int SERVER_ERROR = 1011;
    /** Deepgram's limit on one {@code Speak} message's text. */
    static final int MAX_SPEAK_CHARS = 2000;
    /** The most text held unspoken, flushed or not: a client that never flushes, or never waits, can't fill memory. */
    static final int MAX_PENDING_CHARS = 64 << 10;
    /** The most sent to the engine in one call: Fornax4j's speakers take up to 4096 characters. */
    static final int MAX_CALL_CHARS = 4000;
    /** The longest text message the socket takes: an {@code AddWorkingSound}'s audio, in base64. */
    public static final long MAX_TEXT_BYTES = 1_500_000;

    /** The working sound's frames: each tick sends what is due, about this much. */
    static final Duration FRAME = Duration.ofMillis(20);
    /** How far ahead of its playing the working sound is sent: enough to ride out a late tick, little to wait behind. */
    static final Duration LEAD = Duration.ofMillis(100);
    /** The fade that ends a working sound. */
    static final Duration FADE = Duration.ofMillis(120);
    /** The fade that begins one, or begins it again after a pause or a switch: no click where it starts. */
    static final Duration FADE_IN = Duration.ofMillis(20);
    /**
     * How long after a {@code StartWorking} a working sound stops by itself, unless another renews it, its wait for
     * earlier speech included: a lost stop doesn't loop forever.
     */
    static final Duration MAX_WORKING = Duration.ofSeconds(15);
    /** The grace window an {@code EndAfterSpeech} naming none gives the caller to speak before the conversation ends. */
    static final Duration DEFAULT_GRACE = Duration.ofSeconds(2);
    /** The longest grace window a client may ask for. */
    static final Duration MAX_GRACE = Duration.ofSeconds(10);
    /** The longest {@code reason} an {@code EndAfterSpeech} may give, in characters. */
    static final int MAX_REASON_CHARS = 64;
    /** The largest audio file a client may add as a working sound. */
    static final int MAX_SOUND_BYTES = 1 << 20;
    /** How many working sounds a client may add to one socket. */
    static final int MAX_SOUNDS = 8;
    /** The most seconds of added working sounds one socket holds. */
    static final double MAX_SOUNDS_SECONDS = 60;

    private static final System.Logger LOG = System.getLogger(SpeakSession.class.getName());

    /** Where the session is. */
    private enum State {
        /** Nothing being spoken: the next Flush starts at once. */
        IDLE,
        /** The engine is speaking a piece. */
        SPEAKING,
        /**
         * Audio sent earlier waits to be written, and nothing more is spoken until it is: a client that stops reading
         * stops the speaking, and the server never holds more than a piece's audio for it, Clear or not.
         */
        WRITING,
        /** Closed: nothing more is sent. */
        ENDED
    }

    private final VoiceEngines engines;
    private final String model;
    private final String voice;
    private final SpeakParams params;
    private final Sink sink;
    private final Stats stats;
    private final LongSupplier nanos;
    private final Serial events;
    private final Usage.Meter meter;
    private final WorkingSounds working;
    private final AudioReader reader;
    private final Ticker ticker;
    private final String requestId = UUID.randomUUID().toString();

    private State state = State.IDLE;
    /**
     * A {@code Close} came: what is left is spoken, and then the socket closes. Deepgram does that, rather than drop
     * the audio not yet sent, as recorded in {@code golden/deepgram/streams/speak-close*.jsonl}.
     */
    private boolean closing;
    private final StringBuilder pending = new StringBuilder();
    private final ArrayDeque<Flush> flushes = new ArrayDeque<>();
    private int nextSequence;
    /** Characters flushed but not yet handed to the engine. */
    private int queued;
    /** The flush being spoken or written, if any. */
    private Flush current;
    /** The piece's number: output and completions carrying another are stale. */
    private long piece;
    /** The engine's call for the piece being spoken, to cancel. */
    private CompletableFuture<Void> call;
    /** The last audio sent, for any flush: Jetty writes in order, so when it is written, all audio sent before is. */
    private CompletableFuture<Void> lastWrite = CompletableFuture.completedFuture(null);
    /** The write a {@link #written} event is due for: one each, however often a client clears and flushes. */
    private CompletableFuture<Void> awaited;
    /**
     * When the audio sent so far will have played, on {@link #nanos}' clock, taking each send to start playing when it
     * is sent, or once the audio before it has played, at real time. {@code Clear} forgets it: a client clears when the
     * caller talks over the agent, and stops playing what it had, so a goodbye after it isn't held back for that.
     */
    private long playedBy = Long.MIN_VALUE;
    /** An {@code EndAfterSpeech} waiting to end the conversation, or null. */
    private Ending ending;
    /** Its place in a conversation ({@link #join}), or null for none. */
    private Conversations.Seat seat;

    /**
     * A conversation's end, asked for: its reason, echoed in {@code ConversationEnded}, its grace window, and once all
     * its speech is written, the timer that ends it, to cancel.
     */
    private static final class Ending {
        final String reason;
        final Duration grace;
        Runnable timer;

        Ending(String reason, Duration grace) {
            this.reason = reason;
            this.grace = grace;
        }
    }

    /** The client's own working sounds, by name, as loops at this socket's rate. */
    private final Map<String, short[]> added = new HashMap<>();
    /** Their files' lengths, in seconds, by name. */
    private final Map<String, Double> addedSeconds = new HashMap<>();
    /** The working sound: asked for, playing, or none. */
    private final WorkingPlayer player;
    /**
     * The working sound's name, as the client is told it in {@code WorkingStarted}: the one asked for last. Null until a
     * {@code StartWorking} names one.
     */
    private String soundName;
    /**
     * The working sound the client was last told of with {@code WorkingStarted}, while the frames being sent are that
     * sound alone; null once {@code WorkingStopped} has said they no longer are, or before any.
     */
    private String announced;
    /** The ticks that send it, to stop: running while one is asked for. */
    private Runnable ticks;
    /** The last of its frames sent: no more is sent while one waits to be written. */
    private CompletableFuture<Void> bedWrite = CompletableFuture.completedFuture(null);

    /** Runs a working sound's ticks, and the timer of a conversation's end. */
    @FunctionalInterface
    interface Ticker {
        /** Runs {@code tick} every {@code period} until the returned stop is run. */
        Runnable every(Duration period, Runnable tick);

        /**
         * Runs {@code task} once, after {@code delay}, unless the returned cancel is run first. By default on Mauna's
         * pacing timer, as {@link #TIMERS} runs ticks.
         */
        default Runnable after(Duration delay, Runnable task) {
            var f = Timers.PACING.schedule(task, delay.toNanos(), TimeUnit.NANOSECONDS);
            return () -> f.cancel(false);
        }

        /** Mauna's pacing timer. */
        Ticker TIMERS = (period, tick) -> {
            var f = Timers.PACING.scheduleAtFixedRate(tick, period.toNanos(), period.toNanos(), TimeUnit.NANOSECONDS);
            return () -> f.cancel(false);
        };
    }

    /** One {@code Flush}: its sequence number and the text it speaks, in calls the engine can take. */
    private static final class Flush {
        /** Its sequence number, or -1 for the text a {@code Close} speaks, which Deepgram answers with no Flushed. */
        final int sequence;
        final ArrayDeque<String> pieces;
        /** Its text's length, counted as spoken once it all is. */
        final long characters;
        long started, firstAudio = -1;
        long samples;
        /**
         * Time in the engine's calls, kept apart from {@code started}'s span: that also holds the waits for a client to
         * read the audio, which would pass a slow reader off as a slow model.
         */
        long engineNanos, pieceStarted;

        Flush(int sequence, List<String> pieces) {
            this.sequence = sequence;
            this.pieces = new ArrayDeque<>(pieces);
            this.characters = pieces.stream().mapToLong(SpeakSession::characters).sum();
        }
    }

    /**
     * @param model the local model that speaks
     * @param voice its voice, or null for its default
     * @param nanos a monotonic clock in nanoseconds ({@code System::nanoTime})
     */
    public SpeakSession(VoiceEngines engines, String model, String voice, SpeakParams params, Sink sink, Stats stats,
            LongSupplier nanos) {
        this(engines, model, voice, params, sink, stats, nanos, Usage.Meter.NONE);
    }

    /** As above, metered: served once it opens, and the characters of each flush counted once it is all spoken. */
    public SpeakSession(VoiceEngines engines, String model, String voice, SpeakParams params, Sink sink, Stats stats,
            LongSupplier nanos, Usage.Meter meter) {
        this(engines, model, voice, params, sink, stats, nanos, meter, WorkingSounds.DEFAULT, AudioReader.none());
    }

    /**
     * As above, with working sounds.
     *
     * @param working the server's working sounds
     * @param reader  reads the sounds a client adds
     */
    public SpeakSession(VoiceEngines engines, String model, String voice, SpeakParams params, Sink sink, Stats stats,
            LongSupplier nanos, Usage.Meter meter, WorkingSounds working, AudioReader reader) {
        this(engines, model, voice, params, sink, stats, nanos, Thread::startVirtualThread, meter, working, reader,
                Ticker.TIMERS);
    }

    /** @param events runs the queue: {@code Runnable::run} makes a test step by step */
    SpeakSession(VoiceEngines engines, String model, String voice, SpeakParams params, Sink sink, Stats stats,
            LongSupplier nanos, Executor events) {
        this(engines, model, voice, params, sink, stats, nanos, events, Usage.Meter.NONE);
    }

    SpeakSession(VoiceEngines engines, String model, String voice, SpeakParams params, Sink sink, Stats stats,
            LongSupplier nanos, Executor events, Usage.Meter meter) {
        this(engines, model, voice, params, sink, stats, nanos, events, meter, WorkingSounds.DEFAULT,
                AudioReader.none(), Ticker.TIMERS);
    }

    /** @param ticker runs the working sound's ticks and the end's timer: a test runs them by hand */
    SpeakSession(VoiceEngines engines, String model, String voice, SpeakParams params, Sink sink, Stats stats,
            LongSupplier nanos, Executor events, Usage.Meter meter, WorkingSounds working, AudioReader reader,
            Ticker ticker) {
        this.working = Objects.requireNonNull(working, "working");
        this.reader = Objects.requireNonNull(reader, "reader");
        this.ticker = Objects.requireNonNull(ticker, "ticker");
        this.meter = Objects.requireNonNull(meter, "meter");
        this.engines = Objects.requireNonNull(engines, "engines");
        this.model = Objects.requireNonNull(model, "model");
        this.voice = voice;
        this.params = Objects.requireNonNull(params, "params");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.stats = Objects.requireNonNull(stats, "stats");
        this.nanos = Objects.requireNonNull(nanos, "nanos");
        this.events = new Serial(Objects.requireNonNull(events, "events"), this::failed);
        this.player = new WorkingPlayer(params.sampleRate());
    }

    /** Sends the opening {@code Metadata}, as Deepgram does, and meters the session as served. */
    @Override
    public void open() {
        events.call(() -> {
            meter.served();
            ObjectNode m = Reply.JSON.createObjectNode();
            m.put("type", "Metadata");
            m.put("request_id", requestId);
            m.put("model_name", model);
            m.put("model_version", "");
            m.put("model_uuid", ModelInfo.uuid(model));
            m.putArray("additional_model_uuids");   // Deepgram's, for the models a voice uses besides; none here
            sink.text(Reply.JSON.writeValueAsString(m));
        });
    }

    /**
     * A text message: {@code Speak}, {@code Flush}, {@code Clear} or {@code Close}, or one of Mauna's own:
     * {@code StartWorking}, {@code StopWorking}, {@code AddWorkingSound}, {@code EndAfterSpeech} or
     * {@code CancelEnd}.
     */
    @Override
    public void text(String text) { events.call(() -> onText(text)); }

    /** A binary message: a speak socket takes none. Ignored after {@code Close}, as any message is. */
    @Override
    public void binary(ByteBuffer data) {
        events.call(() -> {
            if (!closing) warn("a speak socket takes text messages only");
        });
    }

    /** The client went away: stop speaking. */
    @Override
    public void closed() { events.post(this::end); }

    private void onText(String text) {
        // After Close the client has said all it will: what it sends besides, a Clear too, can't change what is left.
        if (state == State.ENDED || closing) return;
        JsonNode message;
        try {
            message = Reply.JSON.readTree(text);
        } catch (RuntimeException e) {
            warn("a text message must be JSON with a type");
            return;
        }
        String type = message.path("type").asString("");
        // A pending end is taken back before the message's own effect. Speak and StartWorking take it back in their
        // own handlers, once taken: one refused with a Warning changes nothing, the end included.
        if (ending != null) {
            switch (type) {
                case "Flush" -> cancelEnd("speech");
                case "Clear" -> cancelEnd("clear");
                case "Close" -> dropEnd();   // closes as asked, with no ConversationEnded: the client chose to
                default -> { }
            }
        }
        switch (type) {
            case "Speak" -> speak(message.path("text"));
            case "Flush" -> flush();
            case "Clear" -> clear();
            case "Close" -> close();
            case "StartWorking" -> startWorking(message.path("sound"));
            case "StopWorking" -> stopWorking();
            case "AddWorkingSound" -> addWorkingSound(message.path("name"), message.path("audio"));
            case "EndAfterSpeech" -> endAfterSpeech(message.path("reason"), message.path("grace_ms"));
            case "CancelEnd" -> {
                if (ending == null) warn("no conversation end is pending: CancelEnd follows an EndAfterSpeech");
                else cancelEnd("client");
            }
            default -> warn("send Speak, Flush, Clear or Close");
        }
    }

    private void speak(JsonNode text) {
        if (!text.isString()) {
            warn("Speak needs its text as a string");
            return;
        }
        String t = text.asString();
        if (characters(t) > MAX_SPEAK_CHARS) {
            warn("a Speak message holds at most " + MAX_SPEAK_CHARS + " characters");
            return;
        }
        if (pending.length() + queued + t.length() > MAX_PENDING_CHARS) {
            warn("over " + MAX_PENDING_CHARS + " characters wait unspoken: send Flush and wait for Flushed");
            return;
        }
        if (ending != null) cancelEnd("speech");
        pending.append(t);
    }

    private void flush() {
        List<String> pieces = pieces(pending.toString());
        for (String p : pieces) queued += p.length();
        flushes.addLast(new Flush(nextSequence++, pieces));
        pending.setLength(0);
        advance();
    }

    /**
     * Speaks what is left, as Deepgram does: flushes waiting or being spoken are spoken, written and answered with
     * {@code Flushed}, and text never flushed is spoken too, with none; then the socket closes, 1000. The socket's own
     * bounds still hold while it does: the text left is at most {@link #MAX_PENDING_CHARS}, and a client that stops
     * reading is dropped once its audio's writes stall, as at any other time.
     */
    private void close() {
        closing = true;
        fadeBed();
        List<String> left = pieces(pending.toString());
        pending.setLength(0);
        if (!left.isEmpty()) {
            for (String p : left) queued += p.length();
            flushes.addLast(new Flush(-1, left));
        }
        advance();
    }

    private void clear() {
        stopBed();
        bedStopped();
        pending.setLength(0);
        flushes.clear();
        queued = 0;
        stop();
        playedBy = Long.MIN_VALUE;
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "Cleared");
        m.put("sequence_id", Math.max(0, nextSequence - 1));
        sink.text(Reply.JSON.writeValueAsString(m));
    }

    /** Drops the flush being spoken or written: its output and completions, still to come, are stale. */
    private void stop() {
        piece++;
        current = null;
        if (call != null) call.cancel(true);
        call = null;
        if (state != State.ENDED) state = State.IDLE;
    }

    /**
     * Joins the socket to a conversation ({@link Conversations}): before it opens, as its route makes it. The caller's
     * speech a listen socket of the conversation hears cancels a pending end; the end, once it comes, closes them.
     */
    public void join(Conversations conversations, Principal caller, String id) {
        seat = conversations.speaker(caller, id, () -> events.post(this::callerSpoke));
    }

    /** A listen socket of its conversation heard the caller: a pending end is taken back, as {@code CancelEnd} does. */
    private void callerSpoke() {
        if (state != State.ENDED && ending != null) cancelEnd("caller_speech");
    }

    /** Ends the session: nothing more is spoken or sent. */
    private void end() {
        if (state == State.ENDED) return;
        if (seat != null) seat.leave();
        dropEnd();
        stopBed();
        announced = null;
        stop();
        flushes.clear();
        state = State.ENDED;
    }

    /**
     * While idle: once the audio sent so far is written, answers flushes with nothing left to say and starts the next
     * piece if there is one; closing, with nothing left, closes the socket.
     */
    private void advance() {
        while (state == State.IDLE) {
            boolean done = current == null && flushes.isEmpty();
            if (done && !closing && (ending == null || ending.timer != null)) return;
            if (!lastWrite.isDone()) {
                state = State.WRITING;
                if (awaited != lastWrite) {
                    awaited = lastWrite;
                    lastWrite.whenComplete((ok, x) -> events.post(this::written));
                }
                return;
            }
            if (done && !closing) {
                // An end asked for: all its speech written, it waits for that to play, then the grace window.
                long now = nanos.getAsLong();
                long wait = toPlay(now) + ending.grace.toNanos();
                Ending e = ending;   // a timer that fires after its end was taken back, or replaced, ends nothing
                e.timer = ticker.after(Duration.ofNanos(wait), () -> events.post(() -> conversationEnded(e)));
                return;
            }
            if (done) {
                end();
                sink.close(NORMAL, "");
                return;
            }
            if (current == null) {
                // Its times start here, past the wait for earlier audio: another flush's slow reader isn't its own.
                current = flushes.pollFirst();
                current.started = nanos.getAsLong();
            }
            String text = current.pieces.pollFirst();
            if (text == null) {
                flushed(current);
                current = null;
                continue;
            }
            queued -= text.length();
            start(text);
        }
    }

    /** Starts the engine on a piece; its output and completion come back as events carrying the piece's number. */
    private void start(String text) {
        long number = ++piece;
        Flush f = current;
        f.pieceStarted = nanos.getAsLong();
        state = State.SPEAKING;
        CompletableFuture<Void> c;
        try {
            c = engines.speakStream(model, text, voice, params.speed(), params.sampleRate(),
                    audio -> events.post(() -> audio(number, audio)));
        } catch (Throwable e) {
            // An Error too: it fails this piece like any other failure.
            c = CompletableFuture.failedFuture(e);
        }
        call = c;
        c.whenComplete((ok, failure) -> events.post(() -> spoken(number, failure)));
    }

    /** Audio from the engine, sent on as linear16 at the asked rate. */
    private void audio(long number, Audio audio) {
        if (number != piece || state != State.SPEAKING) return;
        if (audio.sampleRate() != params.sampleRate()) {
            // The engine resamples to the rate asked for: audio at another would play at the wrong pitch.
            fail("the engine spoke at " + audio.sampleRate() + " Hz, not the " + params.sampleRate() + " Hz asked for",
                    null);
            return;
        }
        Flush f = current;
        if (f.firstAudio < 0) {
            f.firstAudio = nanos.getAsLong();
            stats.observe("speak", model, "first_audio", Duration.ofNanos(f.firstAudio - f.started));
        }
        f.samples += audio.samples().length;
        // Speech fades a playing working sound out under its start. That of a flush sent after StartWorking ends it;
        // that of one sent before a StartWorking renewing it, which is spoken first, pauses it until that has played.
        float[] samples = player.underSpeech(f.sequence, audio.samples());
        if (player.none()) stopTicks();
        bedStopped();
        lastWrite = play(samples);
    }

    /** The engine's call for a piece ended: on to the next once its audio is written, or close if it failed. */
    private void spoken(long number, Throwable failure) {
        if (number != piece || state != State.SPEAKING) return;
        Flush f = current;
        f.engineNanos += nanos.getAsLong() - f.pieceStarted;
        call = null;
        Throwable cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause()
                : failure;
        if (cause != null && !(cause instanceof CancellationException)) {
            if (cause instanceof EngineException e) {
                fail(e.clientMessage(), e.serverSide() ? e : null);
            } else {
                // Its message may name paths on this machine: the log has it, the client a generic reason.
                fail("speech failed; the server's log says why", cause);
            }
            return;
        }
        state = State.IDLE;
        // Speech shorter than the working sound's fade under it: the rest of the fade follows it, so it ends silent.
        float[] rest = player.restOfFade();
        if (rest != null) lastWrite = play(rest);
        advance();   // waits, as WRITING, for the piece's audio to be written
    }

    /** The audio sent so far is written: on to the next. */
    private void written() {
        // Late for a wait a Clear ended, it finds the session idle; waiting again on the same write, it goes on.
        if (state != State.WRITING) return;
        state = State.IDLE;
        advance();
    }

    /**
     * Starts the working sound named, or the server's default for none; {@code none} stops it. Asked for again, it
     * renews {@link #MAX_WORKING}, and a sound of another name takes over from the one playing after a fade.
     */
    private void startWorking(JsonNode sound) {
        if (!working.on()) {
            warn("this server plays no working sounds (MAUNA_WORKING_SOUND is off)");
            return;
        }
        if (!sound.isMissingNode() && !sound.isNull() && !sound.isString()) {
            warn("StartWorking's sound is a name, as a string");
            return;
        }
        String name = sound.isString() ? sound.asString() : working.defaultSound();
        if (name.equals(WorkingSounds.NONE)) {
            stopWorking();
            return;
        }
        short[] loop = added.get(name);
        if (loop == null) {
            if (!working.has(name)) {
                warn("there is no working sound \"" + name + "\": send " + working.names()
                        + (added.isEmpty() ? "" : ", " + String.join(", ", new java.util.TreeSet<>(added.keySet())))
                        + ", or add one with AddWorkingSound");
                return;
            }
            loop = working.loop(name, params.sampleRate());
        }
        if (ending != null) cancelEnd("working");
        float[] fade = player.start(loop, nextSequence, nanos.getAsLong(), bedWrite.isDone());
        if (fade != null) sendBed(fade);
        soundName = name;
        if (ticks == null) ticks = ticker.every(FRAME, () -> events.post(this::tick));
        tick();
    }

    /** Fades out the working sound, if it plays. */
    private void stopWorking() { fadeBed(); }

    /**
     * Adds a client's own working sound for this socket: an audio file, in base64, of a format {@code POST /v1/listen}
     * reads, from {@link WorkingSounds#MIN_SECONDS} to {@link WorkingSounds#MAX_SECONDS} long. Read here, on the
     * socket's queue, so a {@code StartWorking} after it finds it.
     */
    private void addWorkingSound(JsonNode nameNode, JsonNode audioNode) {
        if (!working.on()) {
            warn("this server plays no working sounds (MAUNA_WORKING_SOUND is off)");
            return;
        }
        String name = nameNode.isString() ? nameNode.asString() : null;
        if (!WorkingSounds.validName(name)) {
            warn("AddWorkingSound's name is 1 to 32 lower-case letters, digits, - or _");
            return;
        }
        if (working.has(name)) {
            warn("\"" + name + "\" is one of the server's sounds: name yours another way");
            return;
        }
        if (name.equals(WorkingSounds.NONE)) {
            warn("\"none\" stops the working sound: name yours another way");
            return;
        }
        if (!added.containsKey(name) && added.size() >= MAX_SOUNDS) {
            warn("a socket holds at most " + MAX_SOUNDS + " added working sounds");
            return;
        }
        if (!audioNode.isString()) {
            warn("AddWorkingSound's audio is an audio file, in base64");
            return;
        }
        byte[] file;
        try {
            file = Base64.getDecoder().decode(audioNode.asString());
        } catch (IllegalArgumentException e) {
            warn("AddWorkingSound's audio isn't base64");
            return;
        }
        if (file.length > MAX_SOUND_BYTES) {
            warn("a working sound's file is at most " + (MAX_SOUND_BYTES >> 20) + " MB");
            return;
        }
        Audio audio;
        try {
            audio = reader.readFile(file, Duration.ofSeconds((long) WorkingSounds.MAX_SECONDS + 1));
        } catch (AudioTooLongException e) {
            // A compressed file is decoded no further than the longest a sound may be: say so, as for a WAV, rather
            // than in the server's decoder's words.
            warn("the working sound \"" + name + "\" is over " + (int) WorkingSounds.MAX_SECONDS + " seconds");
            return;
        } catch (IllegalArgumentException | AudioDecoderUnavailableException e) {
            warn("the working sound \"" + name + "\" isn't read: " + e.getMessage());
            return;
        }
        String refused = WorkingSounds.refusal(audio);
        if (refused != null) {
            warn("the working sound \"" + name + "\" " + refused);
            return;
        }
        double seconds = (double) audio.samples().length / audio.sampleRate();
        double others = addedSeconds.values().stream().mapToDouble(Double::doubleValue).sum()
                - addedSeconds.getOrDefault(name, 0.0);
        if (others + seconds > MAX_SOUNDS_SECONDS) {
            warn("a socket's added working sounds hold at most " + (int) MAX_SOUNDS_SECONDS + " seconds in all");
            return;
        }
        added.put(name, WorkingSounds.loop(audio, params.sampleRate(), working.levelDb()));
        addedSeconds.put(name, seconds);
    }

    /**
     * A tick of the working sound's pacing: stops it at {@link #MAX_WORKING}; starts it once the speech before it has
     * been sent and written, and has played but for a {@link #LEAD}; and sends what is due, unless its last frame
     * still waits to be written.
     */
    private void tick() {
        if (player.none() || state == State.ENDED) return;
        long now = nanos.getAsLong();
        if (player.expired(now)) {
            fadeBed();
            return;
        }
        boolean idle = state == State.IDLE && current == null && flushes.isEmpty() && lastWrite.isDone();
        float[] frame = player.tick(idle, toPlay(now), bedWrite.isDone(), now);
        if (frame != null) sendBed(frame);
    }

    /**
     * Sends a frame of the working sound. Speech doesn't wait for it to be written, as it does for earlier speech: the
     * pacing already keeps it to {@link #LEAD} ahead, and a tick's frame landing just before each write ends would
     * hold speech back for as long as the sound plays.
     */
    private void sendBed(float[] samples) {
        if (!soundName.equals(announced)) {
            // The frames from here are this sound alone: the client is told before the first of them.
            announced = soundName;
            ObjectNode m = Reply.JSON.createObjectNode();
            m.put("type", "WorkingStarted");
            m.put("sound", soundName);
            sink.text(Reply.JSON.writeValueAsString(m));
        }
        bedWrite = play(samples);
    }

    /**
     * Tells the client, with {@code WorkingStopped}, that the frames from here are no longer the working sound alone:
     * speech follows, with the sound's fade mixed under its start, or nothing more of the sound. Once only, and only
     * after a {@code WorkingStarted}: a client that never asked for a working sound never hears of one.
     */
    private void bedStopped() {
        if (announced == null) return;
        announced = null;
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "WorkingStopped");
        sink.text(Reply.JSON.writeValueAsString(m));
    }

    /**
     * Ends the working sound with a fade, if it plays; else just ends it. What comes after waits for the fade to be
     * written, as for speech: a {@code Close} closes the socket only once it is.
     *
     * <p>{@code lastWrite = bedWrite} drops the speech write {@code lastWrite} held, and relies on this rule: while the
     * sound plays, no speech audio has been sent since it began. It begins only when speech is idle and all its audio
     * written ({@link #tick}), and the first speech chunk after that ends or pauses it before that chunk is sent
     * ({@link #audio}). So the write dropped was done before the sound began, and the fade is all there is to wait for.
     * Speech sent while the sound plays would break that, and would also play out of turn with it.
     */
    private void fadeBed() {
        float[] fade = player.fade();
        if (fade != null && state != State.ENDED) {
            sendBed(fade);
            lastWrite = bedWrite;
        }
        if (state != State.ENDED) bedStopped();
        stopTicks();
    }

    /** Ends the working sound at once, and its ticks. */
    private void stopBed() {
        player.stop();
        stopTicks();
    }

    /** Stops the working sound's ticks, if they run. */
    private void stopTicks() {
        if (ticks != null) ticks.run();
        ticks = null;
    }

    /** {@code d} in samples at {@code rate}. */
    static int samples(Duration d, int rate) { return (int) (d.toNanos() * rate / 1_000_000_000L); }

    /** How long until the audio sent so far has played, from {@code now}: 0 if it has, or none was sent. */
    private long toPlay(long now) { return playedBy == Long.MIN_VALUE ? 0 : Math.max(0, playedBy - now); }

    /**
     * Sends audio, and counts it toward {@link #playedBy}: what is sent plays once the audio before it has, or from
     * now if that has.
     */
    private CompletableFuture<Void> play(float[] samples) {
        long now = nanos.getAsLong();
        playedBy = Math.max(playedBy, now) + samples.length * 1_000_000_000L / params.sampleRate();
        return sink.binary(linear16(samples));
    }

    /**
     * Asks for the conversation to end once what is left has been spoken and played and the grace window has passed:
     * {@code reason}, the app's own short word, is echoed in {@code ConversationEnded}; {@code grace_ms} is 0 to
     * {@link #MAX_GRACE}, {@link #DEFAULT_GRACE} if left out. Text not yet flushed is flushed, and answered with
     * {@code Flushed}; a working sound fades out.
     */
    private void endAfterSpeech(JsonNode reasonNode, JsonNode graceNode) {
        if (ending != null) {
            warn("a conversation end is already pending: send CancelEnd first to change it");
            return;
        }
        String reason = "ended";
        if (!reasonNode.isMissingNode() && !reasonNode.isNull()) {
            if (!reasonNode.isString() || reasonNode.asString().isBlank()
                    || characters(reasonNode.asString()) > MAX_REASON_CHARS) {
                warn("EndAfterSpeech's reason is a word or two, as a string of at most " + MAX_REASON_CHARS
                        + " characters");
                return;
            }
            reason = reasonNode.asString();
        }
        Duration grace = DEFAULT_GRACE;
        if (!graceNode.isMissingNode() && !graceNode.isNull()) {
            if (!graceNode.isIntegralNumber() || graceNode.asLong() < 0 || graceNode.asLong() > MAX_GRACE.toMillis()) {
                warn("EndAfterSpeech's grace_ms is a whole number of milliseconds from 0 to " + MAX_GRACE.toMillis());
                return;
            }
            grace = Duration.ofMillis(graceNode.asLong());
        }
        ending = new Ending(reason, grace);
        fadeBed();
        if (pending.length() > 0) flush();
        else advance();
    }

    /** Takes back a pending end, telling the client why: {@code EndCancelled} with {@code cause}. */
    private void cancelEnd(String cause) {
        dropEnd();
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "EndCancelled");
        m.put("cause", cause);
        sink.text(Reply.JSON.writeValueAsString(m));
    }

    /** Forgets a pending end, and its timer if it has one. */
    private void dropEnd() {
        if (ending != null && ending.timer != null) ending.timer.run();
        ending = null;
    }

    /** {@code e}'s timer ran out: if it is still the end asked for, {@code ConversationEnded}, then the socket closes. */
    private void conversationEnded(Ending e) {
        if (ending != e || state == State.ENDED) return;
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "ConversationEnded");
        m.put("reason", ending.reason);
        sink.text(Reply.JSON.writeValueAsString(m));
        if (seat != null) seat.ended(ending.reason);
        end();
        sink.close(NORMAL, "");
    }

    /** Closes with 1011: the flush being spoken is recorded as failed. */
    private void fail(String reason, Throwable logged) {
        if (logged != null) LOG.log(System.Logger.Level.ERROR, "speech failed", logged);
        Flush f = current;
        if (f != null) {
            long now = nanos.getAsLong();
            stats.record(new Timing("speak", model, (double) f.samples / params.sampleRate(),
                    Duration.ofNanos(now - f.started), Duration.ofNanos(f.engineNanos), null, null, false));
        }
        end();
        sink.close(SERVER_ERROR, reason);
    }

    /** Answers a flush whose speech is all written. */
    private void flushed(Flush f) {
        meter.spoke(f.characters);
        if (f.firstAudio >= 0) {
            long now = nanos.getAsLong();
            stats.record(new Timing("speak", model, (double) f.samples / params.sampleRate(),
                    Duration.ofNanos(now - f.started), Duration.ofNanos(f.engineNanos), null, null, true));
        }
        if (f.sequence < 0) return;
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "Flushed");
        m.put("sequence_id", f.sequence);
        sink.text(Reply.JSON.writeValueAsString(m));
    }

    private void warn(String description) {
        if (state == State.ENDED) return;
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "Warning");
        m.put("description", description);
        m.put("code", "INVALID_MESSAGE");
        sink.text(Reply.JSON.writeValueAsString(m));
    }

    /** An event from the engine or a write threw: closes the socket rather than leave it stuck. */
    private void failed(Throwable t) {
        if (state != State.ENDED) fail("speech failed; the server's log says why", t);
    }

    /** Text cut into calls the engine can take, at sentence ends where it can be, else at spaces, else anywhere. */
    static List<String> pieces(String text) {
        List<String> out = new ArrayList<>();
        String rest = text.strip();
        while (rest.length() > MAX_CALL_CHARS) {
            int cut = -1;
            for (int i = MAX_CALL_CHARS; i > MAX_CALL_CHARS / 2 && cut < 0; i--) {
                char c = rest.charAt(i - 1);
                if ((c == '.' || c == '!' || c == '?') && Character.isWhitespace(rest.charAt(i))) cut = i;
            }
            if (cut < 0) cut = rest.lastIndexOf(' ', MAX_CALL_CHARS);
            if (cut <= 0) cut = Character.isHighSurrogate(rest.charAt(MAX_CALL_CHARS - 1)) ? MAX_CALL_CHARS - 1
                    : MAX_CALL_CHARS;
            out.add(rest.substring(0, cut).strip());
            rest = rest.substring(cut).strip();
        }
        if (!rest.isEmpty()) out.add(rest);
        return out;
    }

    /** Characters as Deepgram counts and bills them: an emoji is one, though Java holds it in two UTF-16 units. */
    static int characters(String text) { return text.codePointCount(0, text.length()); }

    /** Samples as 16-bit little-endian PCM, clipped. */
    static ByteBuffer linear16(float[] samples) {
        ByteBuffer out = ByteBuffer.allocate(samples.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (float s : samples) out.putShort((short) Math.round(Math.max(-1f, Math.min(1f, s)) * 32767f));
        return out.flip();
    }

    /** The request id its messages carry. */
    public String requestId() { return requestId; }
}
