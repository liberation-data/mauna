package org.liberationdata.mauna.speak;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;
import org.liberationdata.mauna.engine.Audio;
import org.liberationdata.mauna.engine.EngineException;
import org.liberationdata.mauna.engine.VoiceEngines;
import org.liberationdata.mauna.http.Reply;
import org.liberationdata.mauna.listen.ModelInfo;
import org.liberationdata.mauna.socket.Protocol;
import org.liberationdata.mauna.socket.Serial;
import org.liberationdata.mauna.socket.Sink;
import org.liberationdata.mauna.stats.Stats;
import org.liberationdata.mauna.stats.Timing;
import org.liberationdata.mauna.usage.Usage;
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
        this(engines, model, voice, params, sink, stats, nanos, Thread::startVirtualThread, meter);
    }

    /** @param events runs the queue: {@code Runnable::run} makes a test step by step */
    SpeakSession(VoiceEngines engines, String model, String voice, SpeakParams params, Sink sink, Stats stats,
            LongSupplier nanos, Executor events) {
        this(engines, model, voice, params, sink, stats, nanos, events, Usage.Meter.NONE);
    }

    SpeakSession(VoiceEngines engines, String model, String voice, SpeakParams params, Sink sink, Stats stats,
            LongSupplier nanos, Executor events, Usage.Meter meter) {
        this.meter = Objects.requireNonNull(meter, "meter");
        this.engines = Objects.requireNonNull(engines, "engines");
        this.model = Objects.requireNonNull(model, "model");
        this.voice = voice;
        this.params = Objects.requireNonNull(params, "params");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.stats = Objects.requireNonNull(stats, "stats");
        this.nanos = Objects.requireNonNull(nanos, "nanos");
        this.events = new Serial(Objects.requireNonNull(events, "events"), this::failed);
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

    /** A text message: {@code Speak}, {@code Flush}, {@code Clear} or {@code Close}. */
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
        switch (message.path("type").asString("")) {
            case "Speak" -> speak(message.path("text"));
            case "Flush" -> flush();
            case "Clear" -> clear();
            case "Close" -> close();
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
        List<String> left = pieces(pending.toString());
        pending.setLength(0);
        if (!left.isEmpty()) {
            for (String p : left) queued += p.length();
            flushes.addLast(new Flush(-1, left));
        }
        advance();
    }

    private void clear() {
        pending.setLength(0);
        flushes.clear();
        queued = 0;
        stop();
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

    /** Ends the session: nothing more is spoken or sent. */
    private void end() {
        if (state == State.ENDED) return;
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
            if (done && !closing) return;
            if (!lastWrite.isDone()) {
                state = State.WRITING;
                if (awaited != lastWrite) {
                    awaited = lastWrite;
                    lastWrite.whenComplete((ok, x) -> events.post(this::written));
                }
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
        lastWrite = sink.binary(linear16(audio.samples()));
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
        advance();   // waits, as WRITING, for the piece's audio to be written
    }

    /** The audio sent so far is written: on to the next. */
    private void written() {
        // Late for a wait a Clear ended, it finds the session idle; waiting again on the same write, it goes on.
        if (state != State.WRITING) return;
        state = State.IDLE;
        advance();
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
