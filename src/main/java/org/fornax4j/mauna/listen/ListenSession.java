package org.fornax4j.mauna.listen;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.fornax4j.mauna.audio.AudioDecoder;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.ListenEvent;
import org.fornax4j.mauna.engine.ListenOptions;
import org.fornax4j.mauna.engine.TranscriptionStream;
import org.fornax4j.mauna.engine.VoiceEngines;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.socket.Protocol;
import org.fornax4j.mauna.socket.Serial;
import org.fornax4j.mauna.socket.Sink;
import org.fornax4j.mauna.socket.Timers;
import org.fornax4j.mauna.stats.Stats;
import org.fornax4j.mauna.usage.Usage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * One listen socket, in Deepgram's protocol: linear16 audio frames and control messages in; {@code Results},
 * {@code SpeechStarted}, {@code UtteranceEnd} and a closing {@code Metadata} out. Knows nothing of the socket itself:
 * what it sends goes to a {@link Sink}.
 *
 * <p>Client messages arrive on the socket's thread and engine events on the engine's. Both run as events on one
 * {@link Serial} queue, one at a time and in order, so its state needs no lock and what it sends goes out in order.
 * A client's message is {@linkplain Serial#call called}: the socket's thread waits for it, which holds back a client
 * that sends faster than it is heard, and lets Jetty reuse the message's buffer once it returns. The engine's events and
 * a finish's completion are {@linkplain Serial#post posted}: the engine never waits on this session, so the session may
 * feed, finish and close the stream from an event without the two waiting on each other. A posted event that throws
 * closes the socket with 1011.
 *
 * <p>{@code UtteranceEnd} is timed in audio, not on a clock: once the audio fed runs {@code utterance_end_ms} past the
 * last word heard, with no word since. Deepgram's is the same gap in its word timings, and audio time makes it the same
 * whether the client sends in real time or faster.
 */
public final class ListenSession implements Protocol {

    private static final System.Logger LOG = System.getLogger(ListenSession.class.getName());

    /** A normal close: the stream ended as the client asked. */
    public static final int NORMAL = 1000;
    /** The server couldn't go on: the engine failed. */
    public static final int SERVER_ERROR = 1011;

    /** How long a socket may go with no audio and no message before it is closed, as Deepgram closes one. */
    static final Duration IDLE = Duration.ofSeconds(10);

    /** Deepgram's reason for closing an idle socket (NET-0001), word for word. */
    static final String IDLE_REASON = "Deepgram did not receive audio data or a text message within the timeout window. "
            + "See https://dpgr.am/net0001";

    /** The most arrival times it keeps. */
    static final int MAX_ARRIVALS = 4096;

    private final VoiceEngines engines;
    private final String model;
    private final StreamParams params;
    private final Sink sink;
    private final String requestId = UUID.randomUUID().toString();
    private final String created;
    private final String modelUuid;
    private final MessageDigest sha256;
    private final int frameBytes;
    private final Stats stats;
    private final LongSupplier nanos;
    private final Serial events;
    private final long opened;
    /** When the client's last message was handled, or the stream opened: the client could send from then. */
    private long lastHeard;
    /** Where its idle checks are scheduled: {@link Timers#IDLE}, but for a test. */
    private final ScheduledExecutorService idleClock;
    private ScheduledFuture<?> idleChecks;
    /** When each fed stretch of audio arrived: its end, in samples, and the time; to time events against it. */
    private final ArrayDeque<long[]> arrivals = new ArrayDeque<>();
    private boolean awaitingFirstPartial;
    private double speechStartedAt;
    /** Where the latest speech stopped, as the detector heard it; NaN once speech starts again. */
    private double speechEndedAt = Double.NaN;
    private int finals;
    /** Where the latest final ends, in seconds of the stream: the audio after it had no final yet. */
    private double finalEnd;

    private TranscriptionStream stream;
    private byte[] leftover = new byte[0];
    private long samples;
    private final Usage.Meter meter;
    private double lastWordEnd = -1;
    private boolean wordsSinceUtteranceEnd;
    /** Finishes under way (Finalize or CloseStream): the finals they bring carry {@code from_finalize}. */
    private int finalizing;
    private State state = State.OPENING;

    /** Where the session is: each event moves it on, or leaves it as it is. */
    private enum State {
        /** The engine's stream is opening: nothing to feed yet. */
        OPENING,
        /** Audio in, results out. */
        LISTENING,
        /** The client sent CloseStream: no audio after it; waiting for the stream to finish, then the Metadata. */
        CLOSING,
        /** Nothing more goes out. */
        ENDED
    }

    /** How a stream ended, as its summary says it, so a stream with few finals or none explains itself. */
    private enum Ending {
        CLOSE_STREAM("ended by CloseStream"),
        CLIENT_CLOSED("the client closed before CloseStream"),
        CLIENT_CLOSED_CLOSING("the client closed after CloseStream, before its last results"),
        IDLE("closed as idle"),
        OPEN_FAILED("failed to open"),
        FINISH_FAILED("failed to finish"),
        FAILED("transcription failed");

        final String text;

        Ending(String text) { this.text = text; }
    }

    /** Audio after the last final shorter than this goes unmentioned: the tail of a turn, not audio lost. */
    private static final double UNFINISHED_MIN_SECONDS = 0.1;

    /**
     * @param stats where its latencies go: how far partials and finals trail the audio they cover, and how soon the
     *              first partial follows the start of speech
     * @param nanos a monotonic clock in nanoseconds ({@code System::nanoTime})
     */
    public ListenSession(VoiceEngines engines, String model, StreamParams params, Sink sink, InstantSource clock,
            Stats stats, LongSupplier nanos) {
        this(engines, model, params, sink, clock, stats, nanos, Usage.Meter.NONE);
    }

    /**
     * As above, metered: served once its stream opens (not if the engine refuses it), and the audio it hears counted
     * once, when it ends.
     */
    public ListenSession(VoiceEngines engines, String model, StreamParams params, Sink sink, InstantSource clock,
            Stats stats, LongSupplier nanos, Usage.Meter meter) {
        this(engines, model, params, sink, clock, stats, nanos, Thread::startVirtualThread, meter);
    }

    /** @param events runs the queue: {@code Runnable::run} makes a test step by step */
    ListenSession(VoiceEngines engines, String model, StreamParams params, Sink sink, InstantSource clock, Stats stats,
            LongSupplier nanos, Executor events) {
        this(engines, model, params, sink, clock, stats, nanos, events, Timers.IDLE);
    }

    /** @param idleClock where its idle checks are scheduled */
    ListenSession(VoiceEngines engines, String model, StreamParams params, Sink sink, InstantSource clock, Stats stats,
            LongSupplier nanos, Executor events, ScheduledExecutorService idleClock) {
        this(engines, model, params, sink, clock, stats, nanos, events, Usage.Meter.NONE, idleClock);
    }

    /** As above, with a meter too. */
    ListenSession(VoiceEngines engines, String model, StreamParams params, Sink sink, InstantSource clock,
            Stats stats, LongSupplier nanos, Executor events, Usage.Meter meter) {
        this(engines, model, params, sink, clock, stats, nanos, events, meter, Timers.IDLE);
    }

    private ListenSession(VoiceEngines engines, String model, StreamParams params, Sink sink, InstantSource clock,
            Stats stats, LongSupplier nanos, Executor events, Usage.Meter meter, ScheduledExecutorService idleClock) {
        this.idleClock = Objects.requireNonNull(idleClock, "idleClock");
        this.meter = Objects.requireNonNull(meter, "meter");
        this.events = new Serial(Objects.requireNonNull(events, "events"), this::failed);
        this.engines = Objects.requireNonNull(engines, "engines");
        this.model = Objects.requireNonNull(model, "model");
        this.params = Objects.requireNonNull(params, "params");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.created = clock.instant().toString();
        this.modelUuid = ModelInfo.uuid(model);
        this.frameBytes = 2 * params.common().channels();
        this.stats = Objects.requireNonNull(stats, "stats");
        this.nanos = Objects.requireNonNull(nanos, "nanos");
        this.opened = nanos.getAsLong();
        try {
            this.sha256 = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("every JDK has SHA-256", e);
        }
    }

    /**
     * Opens the engine's stream. A failure closes the socket with its reason. The socket's thread waits, so no audio
     * comes before the stream is there to take it.
     */
    @Override
    public void open() { events.call(this::onOpen); }

    /** A binary message: audio. An empty one ends the stream, as {@code CloseStream} does. */
    @Override
    public void binary(ByteBuffer data) { fromClient(() -> onAudio(data)); }

    /** A text message: {@code KeepAlive}, {@code Finalize} or {@code CloseStream}. */
    @Override
    public void text(String message) { fromClient(() -> onControl(message)); }

    /**
     * Handles a client's message, then starts its idle time again: from when it was handled, not when it came, as the
     * client can't send its next one while an engine slow to take audio holds this one.
     */
    private void fromClient(Runnable message) {
        events.call(() -> {
            try {
                message.run();
            } finally {
                lastHeard = nanos.getAsLong();
            }
        });
    }

    /**
     * Closes the socket with 1011, as Deepgram does, once the client has sent nothing for {@link #IDLE} while it
     * listens. Not while the stream opens (the client waits on it) nor after {@code CloseStream} (Mauna owes the rest).
     */
    void checkIdle() {
        if (state == State.LISTENING && nanos.getAsLong() - lastHeard >= IDLE.toNanos())
            end(SERVER_ERROR, IDLE_REASON, Ending.IDLE);
    }

    /** The client went away: stop transcribing. */
    @Override
    public void closed() {
        events.post(() -> end(null, null, state == State.CLOSING ? Ending.CLIENT_CLOSED_CLOSING : Ending.CLIENT_CLOSED));
    }

    private void onOpen() {
        if (state != State.OPENING) return;
        ListenParams common = params.common();
        try {
            stream = engines.listen(model, new ListenOptions(common.sampleRate(), common.languageFor(model),
                    common.keyterms(), params.endpointingMs(), params.interim()), e -> events.post(() -> event(e)));
        } catch (EngineException e) {
            if (e.serverSide()) LOG.log(System.Logger.Level.ERROR, "transcription failed to start", e);
            end(SERVER_ERROR, e.clientMessage(), Ending.OPEN_FAILED);
            return;
        }
        state = State.LISTENING;
        meter.served();
        // Scheduled here, in turn with end(), so an end that comes as the checks start still cancels them. Timed from
        // now: the client waits on the open before it sends.
        lastHeard = nanos.getAsLong();
        idleChecks = idleClock.scheduleWithFixedDelay(() -> events.post(this::checkIdle), 1, 1, TimeUnit.SECONDS);
    }

    private void onAudio(ByteBuffer data) {
        if (!data.hasRemaining()) {
            closeStream();
            return;
        }
        if (state != State.LISTENING) return;
        byte[] bytes = new byte[leftover.length + data.remaining()];
        System.arraycopy(leftover, 0, bytes, 0, leftover.length);
        data.get(bytes, leftover.length, data.remaining());
        int whole = bytes.length - bytes.length % frameBytes;
        leftover = java.util.Arrays.copyOfRange(bytes, whole, bytes.length);
        if (whole == 0) return;
        byte[] frames = java.util.Arrays.copyOf(bytes, whole);
        sha256.update(frames);
        float[] mono = AudioDecoder.linear16(frames, params.common().sampleRate(), params.common().channels()).samples();
        samples += mono.length;
        arrivals.addLast(new long[] {samples, nanos.getAsLong()});
        // An event is about the last minute or so of audio: older arrivals can go.
        long keep = samples - 120L * params.common().sampleRate();
        while (arrivals.size() > 1 && arrivals.peekFirst()[0] < keep) arrivals.removeFirst();
        // A client sending tiny messages would otherwise add one per message: the oldest go first.
        while (arrivals.size() > MAX_ARRIVALS) arrivals.removeFirst();
        stream.feed(mono);
        // Posted, after any event the engine sent within feed: words in this audio close the gap it would report.
        events.post(this::utteranceEndIfDue);
    }

    private void onControl(String text) {
        if (state == State.OPENING || state == State.ENDED) return;
        String type;
        try {
            JsonNode message = Reply.JSON.readTree(text);
            type = message.path("type").asString("");
        } catch (RuntimeException e) {
            schemaError("a text message must be JSON with a type", text);
            return;
        }
        switch (type) {
            case "KeepAlive" -> { }
            case "Finalize" -> finalizeNow();
            case "CloseStream" -> closeStream();
            default -> schemaError("unknown message type \"" + abbreviate(type)
                    + "\": send KeepAlive, Finalize or CloseStream", text);
        }
    }

    private void finalizeNow() {
        if (state == State.OPENING || state == State.ENDED) return;
        finalizing++;
        // Posted from the thread that completes it, before the engine posts its next event: a final after this finish
        // then isn't counted as its own.
        stream.finish().whenComplete((ok, failure) -> events.post(() -> finalizing--));
    }

    private void closeStream() {
        if (state != State.LISTENING) return;
        state = State.CLOSING;   // no audio after this
        finalizing++;
        stream.finish().whenComplete((ok, failure) -> events.post(() -> {
            if (failure != null) {
                end(SERVER_ERROR, "the stream failed to finish", Ending.FINISH_FAILED);
                return;
            }
            if (state == State.ENDED) return;
            sink.text(Reply.JSON.writeValueAsString(metadata()));   // nothing after the Metadata
            end(NORMAL, "", Ending.CLOSE_STREAM);
        }));
    }

    private void event(ListenEvent event) {
        if (state == State.ENDED) return;
        switch (event) {
            case ListenEvent.SpeechStarted s -> {
                awaitingFirstPartial = true;
                speechStartedAt = s.at();
                speechEndedAt = Double.NaN;
                if (params.vadEvents()) {
                    ObjectNode m = Reply.JSON.createObjectNode();
                    m.put("type", "SpeechStarted");
                    m.putArray("channel").add(0);
                    m.put("timestamp", s.at());
                    sink.text(Reply.JSON.writeValueAsString(m));
                }
            }
            case ListenEvent.Partial p -> {
                if (!params.interim()) return;
                lag("partial_lag", p.end());
                if (awaitingFirstPartial && !p.text().isBlank()) {
                    awaitingFirstPartial = false;
                    lag("speech_to_first_partial", speechStartedAt);
                }
                heard(p.text(), p.end());
                sink.text(results(p.text(), List.of(), p.start(), p.end(), false, false));
            }
            case ListenEvent.Final f -> {
                finals++;
                finalEnd = Math.max(finalEnd, f.end());
                // A turn's Final ends where the endpointing silence did: its lag is timed from where the speech
                // stopped, before that silence, as a caller waits from then; with no SpeechEnded, from its end.
                if (f.endOfSpeech())
                    lag("end_of_speech_to_final", Double.isNaN(speechEndedAt) ? f.end() : speechEndedAt);
                else
                    lag("final_lag", f.end());
                heard(f.transcript().text(), f.end());
                sink.text(results(f.transcript().text(), f.transcript().words(), f.start(), f.end(), true,
                        f.endOfSpeech()));
            }
            case ListenEvent.SpeechEnded e -> {
                speechEndedAt = e.at();
                utteranceEndIfDue();
            }
            case ListenEvent.Failed f -> failed(f.error());
        }
    }

    /** Records how long after the audio at {@code at} seconds arrived this moment is. */
    private void lag(String metric, double at) {
        long sample = Math.round(at * params.common().sampleRate());
        for (long[] a : arrivals) {
            if (a[0] >= sample) {
                stats.observe("listen.stream", model, metric, Duration.ofNanos(Math.max(0, nanos.getAsLong() - a[1])));
                return;
            }
        }
    }

    /**
     * Logs the stream (numbers only, and how it ended), and counts its audio: called once, as it ends. A stream stopped
     * before it finished also says how much audio came after its last final, which no final covers: a client that
     * closes without CloseStream while the engine is still reading gets none for it.
     */
    private void summarise(Ending how) {
        double heard = (double) samples / params.common().sampleRate();
        meter.heard(heard);
        String summary = String.format(Locale.ROOT, "listen.stream %s: %.1f s of audio over %d ms, %d finals; %s",
                model, heard, (nanos.getAsLong() - opened) / 1_000_000, finals, how.text);
        double unfinished = heard - finalEnd;
        if (how != Ending.CLOSE_STREAM && unfinished >= UNFINISHED_MIN_SECONDS)
            summary += String.format(Locale.ROOT, ", with the last %.1f s of audio not yet in a final", unfinished);
        stats.log(summary);
    }

    private void heard(String text, double end) {
        if (text.isBlank()) return;
        lastWordEnd = Math.max(lastWordEnd, end);
        wordsSinceUtteranceEnd = true;
    }

    private void utteranceEndIfDue() {
        if (state == State.ENDED || params.utteranceEndMs() == null || !wordsSinceUtteranceEnd) return;
        double now = (double) samples / params.common().sampleRate();
        if (now - lastWordEnd < params.utteranceEndMs() / 1000.0) return;
        wordsSinceUtteranceEnd = false;
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "UtteranceEnd");
        m.putArray("channel").add(0).add(1);
        m.put("last_word_end", lastWordEnd);
        sink.text(Reply.JSON.writeValueAsString(m));
    }

    private String results(String text, List<org.fornax4j.mauna.engine.Transcript.Word> words, double start,
            double end, boolean isFinal, boolean speechFinal) {
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "Results");
        m.putArray("channel_index").add(0).add(1);
        m.put("duration", Math.max(0, end - start));
        m.put("start", start);
        m.put("is_final", isFinal);
        m.put("speech_final", speechFinal);
        m.put("from_finalize", isFinal && finalizing > 0);   // on every Results, as Deepgram's: false but for those
        Alternatives.write(m.putObject("channel").putArray("alternatives").addObject(), text, words, params.common());
        ObjectNode meta = m.putObject("metadata");
        meta.put("request_id", requestId);
        ModelInfo.describe(meta.putObject("model_info"), model);
        meta.put("model_uuid", modelUuid);
        return Reply.JSON.writeValueAsString(m);
    }

    private ObjectNode metadata() {
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "Metadata");
        m.put("transaction_key", "deprecated");
        m.put("request_id", requestId);
        m.put("sha256", HexFormat.of().formatHex(sha256.digest()));
        m.put("created", created);
        m.put("duration", (double) samples / params.common().sampleRate());
        m.put("channels", params.common().channels());
        if (samples > 0) ModelInfo.list(m, model);   // as Deepgram's: the model, once it has heard some audio
        return m;
    }

    /** A message it can't read: told, as Deepgram tells it, with the message (cut short) it couldn't. */
    private void schemaError(String description, String message) {
        if (state == State.ENDED) return;   // the Metadata may have gone
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "Error");
        m.put("variant", "SchemaError");
        m.put("description", description);
        m.put("message", abbreviate(message));
        sink.text(Reply.JSON.writeValueAsString(m));
    }

    /**
     * Ends the session once: no more messages, the audio metered, the stream closed, then the socket, even if metering
     * or the stream's close fails: a client would otherwise wait on an open socket that sends nothing more. Ended
     * first, so a failure here, handled by {@link #failed}, doesn't end it again and meter its audio twice.
     *
     * @param reason why, or null when the client went: its socket is gone already
     * @param how    how, for the summary
     */
    private void end(Integer code, String reason, Ending how) {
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
     * The engine's stream failed ({@link ListenEvent.Failed}), or an event from the engine or a finish threw: closes
     * the socket rather than leave it stuck. A client's message needs no such care: what it throws reaches the socket,
     * which closes.
     */
    private void failed(Throwable t) {
        LOG.log(System.Logger.Level.ERROR, "transcription failed", t);
        end(SERVER_ERROR, "transcription failed; the server's log says why", Ending.FAILED);
    }

    /**
     * A client's text, cut short, so an error message can't be made to carry much of it back. Cut between characters:
     * half a surrogate pair would go out as {@code ?}.
     */
    private static String abbreviate(String s) {
        if (s.length() <= 32) return s;
        int end = Character.isHighSurrogate(s.charAt(31)) ? 31 : 32;
        return s.substring(0, end) + "…";
    }

    /** How many arrival times it holds now; for tests, between events. */
    int arrivalsHeld() { return arrivals.size(); }

    /** The request id its messages carry. */
    public String requestId() { return requestId; }
}
