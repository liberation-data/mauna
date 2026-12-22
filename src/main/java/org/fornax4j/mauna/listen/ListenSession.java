package org.fornax4j.mauna.listen;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.InstantSource;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.LongSupplier;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.fornax4j.mauna.audio.AudioDecoder;
import org.fornax4j.mauna.engine.ListenEvent;
import org.fornax4j.mauna.engine.ListenOptions;
import org.fornax4j.mauna.engine.VoiceEngines;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.socket.Protocol;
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
 * <p>Its stream is a {@link StreamDriver}'s, which every live transcription protocol shares: client messages and engine
 * events run on one queue, one at a time and in order, so its state needs no lock and what it sends goes out in order;
 * the driver also opens, feeds, finishes and closes the engine's stream, closes an idle socket, and keeps the stream's
 * latencies, usage and summary. This class is Deepgram's wire format on top of it.
 *
 * <p>{@code UtteranceEnd} is timed in audio, not on a clock: once the audio fed runs {@code utterance_end_ms} past the
 * last word heard, with no word since. Deepgram's is the same gap in its word timings, and audio time makes it the same
 * whether the client sends in real time or faster. With endpointing on, only words a final kept count as heard: an
 * interim's words hold an {@code UtteranceEnd} back until their final comes, but don't bring one, so when that final is
 * sent empty, as words with no speech behind them ({@link StrayWords}), no {@code UtteranceEnd} follows that a client
 * could take as the end of an utterance the interim said. With endpointing off no final need come at the end of
 * speech, so an interim's words count as heard.
 */
public final class ListenSession implements Protocol {

    private static final System.Logger LOG = System.getLogger(ListenSession.class.getName());

    /** A normal close: the stream ended as the client asked. */
    public static final int NORMAL = StreamDriver.NORMAL;
    /** The server couldn't go on: the engine failed. */
    public static final int SERVER_ERROR = StreamDriver.SERVER_ERROR;

    /** How long a socket may go with no audio and no message before it is closed, as Deepgram closes one. */
    static final Duration IDLE = StreamDriver.IDLE;

    /** Deepgram's reason for closing an idle socket (NET-0001), word for word. */
    static final String IDLE_REASON = "Deepgram did not receive audio data or a text message within the timeout window. "
            + "See https://dpgr.am/net0001";

    /** The most arrival times it keeps. */
    static final int MAX_ARRIVALS = StreamDriver.MAX_ARRIVALS;

    /** How a stream ended, in Deepgram's terms, as its summary says it. */
    private static final StreamDriver.Ending CLOSE_STREAM = new StreamDriver.Ending("ended by CloseStream", true);
    private static final StreamDriver.Ending CLIENT_CLOSED =
            new StreamDriver.Ending("the client closed before CloseStream", false);
    private static final StreamDriver.Ending CLIENT_CLOSED_CLOSING =
            new StreamDriver.Ending("the client closed after CloseStream, before its last results", false);

    private final StreamDriver driver;
    private final String model;
    private final StreamParams params;
    private final Sink sink;
    private final String requestId = UUID.randomUUID().toString();
    private final String created;
    private final String modelUuid;
    private final MessageDigest sha256;
    private final int frameBytes;
    private boolean awaitingFirstPartial;
    private double speechStartedAt;
    /** Where the latest speech stopped, as the detector heard it; NaN once speech starts again. */
    private double speechEndedAt = Double.NaN;

    private byte[] leftover = new byte[0];
    /** The end of the last word heard: one a final kept, or with endpointing off an interim's too. */
    private double lastWordEnd = -1;
    /** Words heard since the last {@code UtteranceEnd}, as above: one is due once the gap after them is there. */
    private boolean wordsSinceUtteranceEnd;
    /** Interims sent words since the last final: no {@code UtteranceEnd} until that final comes. */
    private boolean interimWords;
    /** Finishes under way (Finalize or CloseStream): the finals they bring carry {@code from_finalize}. */
    private int finalizing;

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
        this.model = Objects.requireNonNull(model, "model");
        this.params = Objects.requireNonNull(params, "params");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.driver = new StreamDriver(LOG, engines, model, sink, stats, "listen.stream",
                nanos, events, meter, idleClock, IDLE_REASON);
        if (params.keepStrayWords()) driver.keepStrayWords();
        this.created = clock.instant().toString();
        this.modelUuid = ModelInfo.uuid(model);
        this.frameBytes = 2 * params.common().channels();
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
    public void open() {
        ListenParams common = params.common();
        driver.open(new ListenOptions(common.sampleRate(), common.languageFor(model), common.keyterms(),
                params.endpointingMs(), params.interim()), new StreamDriver.Handler() {
                    @Override public void event(ListenEvent e) { ListenSession.this.event(e); }
                    @Override public void behind(double seconds) { fallingBehind(seconds); }
                    @Override public void caughtUp() { lagEvent("CaughtUp", null); }
                });
    }

    /** A binary message: audio. An empty one ends the stream, as {@code CloseStream} does. */
    @Override
    public void binary(ByteBuffer data) { driver.fromClient(() -> onAudio(data)); }

    /** A text message: {@code KeepAlive}, {@code Finalize} or {@code CloseStream}. */
    @Override
    public void text(String message) { driver.fromClient(() -> onControl(message)); }

    /**
     * Closes the socket with 1011, as Deepgram does, once the client has sent nothing for {@link #IDLE} while it
     * listens. Not while the stream opens (the client waits on it) nor after {@code CloseStream} (Mauna owes the rest).
     */
    void checkIdle() { driver.checkIdle(); }

    /** The client went away: stop transcribing. */
    @Override
    public void closed() {
        driver.clientGone(state -> state == StreamDriver.State.CLOSING ? CLIENT_CLOSED_CLOSING : CLIENT_CLOSED);
    }

    private void onAudio(ByteBuffer data) {
        if (!data.hasRemaining()) {
            closeStream();
            return;
        }
        if (driver.state() != StreamDriver.State.LISTENING) return;
        byte[] bytes = new byte[leftover.length + data.remaining()];
        System.arraycopy(leftover, 0, bytes, 0, leftover.length);
        data.get(bytes, leftover.length, data.remaining());
        int whole = bytes.length - bytes.length % frameBytes;
        leftover = java.util.Arrays.copyOfRange(bytes, whole, bytes.length);
        if (whole == 0) return;
        byte[] frames = java.util.Arrays.copyOf(bytes, whole);
        sha256.update(frames);
        driver.feed(AudioDecoder.linear16(frames, params.common().sampleRate(), params.common().channels()).samples());
        // Posted, after any event the engine sent within feed: words in this audio close the gap it would report.
        driver.post(this::utteranceEndIfDue);
    }

    private void onControl(String text) {
        StreamDriver.State state = driver.state();
        if (state == StreamDriver.State.OPENING || state == StreamDriver.State.ENDED) return;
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
        StreamDriver.State state = driver.state();
        if (state == StreamDriver.State.OPENING || state == StreamDriver.State.ENDED) return;
        finalizing++;
        // Run from the thread that completes it, before the engine posts its next event: a final after this finish
        // then isn't counted as its own.
        driver.finish((ok, failure) -> finalizing--);
    }

    private void closeStream() {
        if (!driver.closing()) return;   // no audio after this
        finalizing++;
        driver.finish((ok, failure) -> {
            if (failure != null) {
                driver.end(SERVER_ERROR, "the stream failed to finish", StreamDriver.Ending.FINISH_FAILED);
                return;
            }
            if (driver.state() == StreamDriver.State.ENDED) return;
            sink.text(Reply.JSON.writeValueAsString(metadata()));   // nothing after the Metadata
            driver.end(NORMAL, "", CLOSE_STREAM);
        });
    }

    /** An engine event, on the queue, while the stream is open; {@link StreamDriver} handles a failure. */
    private void event(ListenEvent event) {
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
                driver.lag("partial_lag", p.end());
                if (awaitingFirstPartial && !p.text().isBlank()) {
                    awaitingFirstPartial = false;
                    driver.lag("speech_to_first_partial", speechStartedAt);
                }
                // With endpointing on, a final follows every turn and judges these words; with it off, none
                // may come until Finalize, so the interim's words count as heard, as Deepgram's do.
                if (params.endpointingMs() == null) heard(p.text(), p.end());
                else if (!p.text().isBlank()) interimWords = true;
                sink.text(results(p.text(), List.of(), p.start(), p.end(), false, false));
            }
            case ListenEvent.Final f -> {
                driver.finalSent(f.end());
                // A turn's Final ends where the endpointing silence did: its lag is timed from where the speech
                // stopped, before that silence, as a caller waits from then; with no SpeechEnded, from its end.
                if (f.endOfSpeech())
                    driver.lag("end_of_speech_to_final", Double.isNaN(speechEndedAt) ? f.end() : speechEndedAt);
                else
                    driver.lag("final_lag", f.end());
                // The final stands for its interims: their words count only if it kept them.
                interimWords = false;
                heard(f.transcript().text(), f.end());
                sink.text(results(f.transcript().text(), f.transcript().words(), f.start(), f.end(), true,
                        f.endOfSpeech()));
                utteranceEndIfDue();
            }
            case ListenEvent.SpeechEnded e -> {
                speechEndedAt = e.at();
                utteranceEndIfDue();
            }
            case ListenEvent.Failed f -> throw new IllegalStateException("StreamDriver handles a failure", f.error());
        }
    }

    private void heard(String text, double end) {
        if (text.isBlank()) return;
        lastWordEnd = Math.max(lastWordEnd, end);
        wordsSinceUtteranceEnd = true;
    }

    /** {@code FallingBehind}, if the client asked for lag events: how far behind, and words a client may show. */
    private void fallingBehind(double seconds) {
        lagEvent("FallingBehind", m -> {
            m.put("behind_seconds", seconds);
            m.put("message", "Transcription is falling behind the audio: the server is busy, so words will come late.");
        });
    }

    /** One of Mauna's own lag events, sent only to a client that asked for them ({@code lag_events=true}). */
    private void lagEvent(String type, java.util.function.Consumer<ObjectNode> fields) {
        if (!params.lagEvents()) return;
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", type);
        if (fields != null) fields.accept(m);
        sink.text(Reply.JSON.writeValueAsString(m));
    }

    private void utteranceEndIfDue() {
        if (driver.state() == StreamDriver.State.ENDED || params.utteranceEndMs() == null || !wordsSinceUtteranceEnd
                || interimWords)
            return;
        double now = driver.seconds();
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
        m.put("duration", driver.seconds());
        m.put("channels", params.common().channels());
        if (driver.samples() > 0) ModelInfo.list(m, model);   // as Deepgram's: the model, once it has heard some audio
        return m;
    }

    /** A message it can't read: told, as Deepgram tells it, with the message (cut short) it couldn't. */
    private void schemaError(String description, String message) {
        if (driver.state() == StreamDriver.State.ENDED) return;   // the Metadata may have gone
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", "Error");
        m.put("variant", "SchemaError");
        m.put("description", description);
        m.put("message", abbreviate(message));
        sink.text(Reply.JSON.writeValueAsString(m));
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
    int arrivalsHeld() { return driver.arrivalsHeld(); }

    /** The request id its messages carry. */
    public String requestId() { return requestId; }
}
