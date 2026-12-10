package org.liberationdata.mauna.listen;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayDeque;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.liberationdata.mauna.audio.AudioDecoder;
import org.liberationdata.mauna.engine.EngineException;
import org.liberationdata.mauna.engine.ListenEvent;
import org.liberationdata.mauna.engine.ListenOptions;
import org.liberationdata.mauna.engine.TranscriptionStream;
import org.liberationdata.mauna.engine.VoiceEngines;
import org.liberationdata.mauna.http.Reply;
import org.liberationdata.mauna.socket.Protocol;
import org.liberationdata.mauna.socket.Sink;
import org.liberationdata.mauna.stats.Stats;
import org.liberationdata.mauna.usage.Usage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * One listen socket, in Deepgram's protocol: linear16 audio frames and control messages in; {@code Results},
 * {@code SpeechStarted}, {@code UtteranceEnd} and a closing {@code Metadata} out. Knows nothing of the socket itself:
 * what it sends goes to a {@link Sink}.
 *
 * <p>Client messages arrive on the socket's thread and engine events on the engine's, so state and sending are under
 * this session's lock, and what it sends goes out in order. The stream's {@code finish} and {@code close} are called
 * outside it: the engine may hold its own delivery lock while it waits on this one to deliver an event, and the other
 * order would deadlock.
 *
 * <p>{@code UtteranceEnd} is timed in audio, not on a clock: once the audio fed runs {@code utterance_end_ms} past the
 * last word heard, with no word since. Deepgram's is the same gap in its word timings, and audio time makes it the same
 * whether the client sends in real time or faster.
 */
public final class ListenSession implements Protocol {

    /** A normal close: the stream ended as the client asked. */
    public static final int NORMAL = 1000;
    /** The server couldn't go on: the engine failed. */
    public static final int SERVER_ERROR = 1011;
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
    private final Executor completions;
    private final long opened;
    /** When each fed stretch of audio arrived: its end, in samples, and the time; to time events against it. */
    private final ArrayDeque<long[]> arrivals = new ArrayDeque<>();
    private boolean awaitingFirstPartial;
    private double speechStartedAt;
    private int finals;

    private TranscriptionStream stream;
    private byte[] leftover = new byte[0];
    private long samples;
    private final Usage.Meter meter;
    private double lastWordEnd = -1;
    private boolean wordsSinceUtteranceEnd;
    /** Finishes under way (Finalize or CloseStream): the finals they bring carry {@code from_finalize}. */
    private int finalizing;
    private boolean closing;
    private boolean ended;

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

    /** As above, with what runs a CloseStream's completion: tests run it at once. */
    ListenSession(VoiceEngines engines, String model, StreamParams params, Sink sink, InstantSource clock, Stats stats,
            LongSupplier nanos, Executor completions) {
        this(engines, model, params, sink, clock, stats, nanos, completions, Usage.Meter.NONE);
    }

    /** As above, with a meter too. */
    ListenSession(VoiceEngines engines, String model, StreamParams params, Sink sink, InstantSource clock,
            Stats stats, LongSupplier nanos, Executor completions, Usage.Meter meter) {
        this.meter = Objects.requireNonNull(meter, "meter");
        this.completions = Objects.requireNonNull(completions, "completions");
        this.engines = Objects.requireNonNull(engines, "engines");
        this.model = Objects.requireNonNull(model, "model");
        this.params = Objects.requireNonNull(params, "params");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.created = clock.instant().toString();
        this.modelUuid = UUID.nameUUIDFromBytes(model.getBytes(StandardCharsets.UTF_8)).toString();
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

    /** Opens the engine's stream. A failure closes the socket with its reason. */
    public void open() {
        ListenParams common = params.common();
        TranscriptionStream opened;
        try {
            opened = engines.listen(model, new ListenOptions(common.sampleRate(), common.language(), common.keyterms(),
                    params.endpointingMs(), params.interim()), this::event);
        } catch (EngineException e) {
            end(SERVER_ERROR, e.getMessage());
            return;
        }
        boolean late;
        synchronized (this) {
            late = ended;
            if (!late) {
                stream = opened;
                meter.served();
            }
        }
        if (late) opened.close();   // the client left while it opened
    }

    /** A binary message: audio. An empty one ends the stream, as {@code CloseStream} does. */
    public void audio(ByteBuffer data) {
        if (!data.hasRemaining()) {
            closeStream();
            return;
        }
        feed(data);
    }

    private synchronized void feed(ByteBuffer data) {
        if (ended || closing || stream == null) return;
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
        utteranceEndIfDue();
    }

    /** A text message: {@code KeepAlive}, {@code Finalize} or {@code CloseStream}. */
    public void control(String text) {
        synchronized (this) {
            if (ended || stream == null) return;
        }
        String type;
        try {
            JsonNode message = Reply.JSON.readTree(text);
            type = message.path("type").asString("");
        } catch (RuntimeException e) {
            synchronized (this) {
                schemaError("a text message must be JSON with a type");
            }
            return;
        }
        switch (type) {
            case "KeepAlive" -> { }
            case "Finalize" -> finalizeNow();
            case "CloseStream" -> closeStream();
            default -> {
                synchronized (this) {
                    schemaError("unknown message type \"" + abbreviate(type) + "\": send KeepAlive, Finalize or CloseStream");
                }
            }
        }
    }

    /** The client went away: stop transcribing. */
    public void closed() {
        TranscriptionStream toClose;
        synchronized (this) {
            if (!ended) summarise();
            ended = true;
            toClose = stream;
        }
        if (toClose != null) toClose.close();
    }

    private void finalizeNow() {
        TranscriptionStream s;
        synchronized (this) {
            if (ended || stream == null) return;
            finalizing++;
            s = stream;
        }
        // On the thread that completes it, before the engine's next event: run later, a final after this finish would
        // still be counted as its own. Only this session's lock, which the engine's events take too.
        s.finish().whenComplete((ok, failure) -> {
            synchronized (this) {
                finalizing--;
            }
        });
    }

    private void closeStream() {
        TranscriptionStream s;
        synchronized (this) {
            if (ended || closing || stream == null) return;
            closing = true;   // no audio after this
            finalizing++;
            s = stream;
        }
        // Not on the thread that completes finish(), which may be the engine's own: closing the stream from there could
        // wait on itself.
        s.finish().whenCompleteAsync((ok, failure) -> {
            if (failure != null) {
                end(SERVER_ERROR, "the stream failed to finish");
                return;
            }
            synchronized (this) {
                if (ended) return;
                sink.text(Reply.JSON.writeValueAsString(metadata()));
                summarise();
                ended = true;   // nothing after the Metadata
            }
            s.close();
            sink.close(NORMAL, "");
        }, completions);
    }

    private synchronized void event(ListenEvent event) {
        if (ended) return;
        switch (event) {
            case ListenEvent.SpeechStarted s -> {
                awaitingFirstPartial = true;
                speechStartedAt = s.at();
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
                lag(f.endOfSpeech() ? "end_of_speech_to_final" : "final_lag", f.end());
                heard(f.transcript().text(), f.end());
                sink.text(results(f.transcript().text(), f.transcript().words(), f.start(), f.end(), true,
                        f.endOfSpeech()));
            }
            case ListenEvent.SpeechEnded e -> utteranceEndIfDue();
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

    /** Logs the stream (numbers only), and counts its audio: called once, as it ends. */
    private void summarise() {
        meter.heard((double) samples / params.common().sampleRate());
        stats.log(String.format("listen.stream %s: %.1f s of audio over %d ms, %d finals", model,
                (double) samples / params.common().sampleRate(), (nanos.getAsLong() - opened) / 1_000_000, finals));
    }

    private void heard(String text, double end) {
        if (text.isBlank()) return;
        lastWordEnd = Math.max(lastWordEnd, end);
        wordsSinceUtteranceEnd = true;
    }

    private void utteranceEndIfDue() {
        if (params.utteranceEndMs() == null || !wordsSinceUtteranceEnd) return;
        double now = (double) samples / params.common().sampleRate();
        if (now - lastWordEnd < params.utteranceEndMs() / 1000.0) return;
        wordsSinceUtteranceEnd = false;
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "UtteranceEnd");
        m.putArray("channel").add(0).add(1);
        m.put("last_word_end", lastWordEnd);
        sink.text(Reply.JSON.writeValueAsString(m));
    }

    private String results(String text, List<org.liberationdata.mauna.engine.Transcript.Word> words, double start,
            double end, boolean isFinal, boolean speechFinal) {
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "Results");
        m.putArray("channel_index").add(0).add(1);
        m.put("duration", Math.max(0, end - start));
        m.put("start", start);
        m.put("is_final", isFinal);
        m.put("speech_final", speechFinal);
        if (isFinal && finalizing > 0) m.put("from_finalize", true);
        Alternatives.write(m.putObject("channel").putArray("alternatives").addObject(), text, words, params.common());
        ObjectNode meta = m.putObject("metadata");
        meta.put("request_id", requestId);
        ObjectNode info = meta.putObject("model_info");
        info.put("name", model);
        info.put("version", "");
        info.put("arch", "fornax4j");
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
        return m;
    }

    private void schemaError(String description) {
        if (ended) return;   // the Metadata may have gone while the message was read
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "Error");
        m.put("variant", "SchemaError");
        m.put("description", description);
        sink.text(Reply.JSON.writeValueAsString(m));
    }

    /** Ends the session once: no more messages, the stream closed (outside the lock), then the socket. */
    private void end(int code, String reason) {
        TranscriptionStream toClose;
        synchronized (this) {
            if (ended) return;
            summarise();
            ended = true;
            toClose = stream;
        }
        if (toClose != null) toClose.close();
        sink.close(code, reason);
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

    /** How many arrival times it holds now; for tests. */
    synchronized int arrivalsHeld() { return arrivals.size(); }

    @Override
    public void binary(ByteBuffer data) { audio(data); }

    @Override
    public void text(String message) { control(message); }

    /** The request id its messages carry. */
    public String requestId() { return requestId; }
}
