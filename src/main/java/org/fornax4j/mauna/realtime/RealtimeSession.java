package org.fornax4j.mauna.realtime;

import org.fornax4j.mauna.socket.Conversations;
import org.fornax4j.mauna.auth.Principal;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.ListenEvent;
import org.fornax4j.mauna.engine.ListenOptions;
import org.fornax4j.mauna.engine.VoiceEngines;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.listen.StreamDriver;
import org.fornax4j.mauna.socket.Protocol;
import org.fornax4j.mauna.socket.Sink;
import org.fornax4j.mauna.socket.Timers;
import org.fornax4j.mauna.stats.Stats;
import org.fornax4j.mauna.usage.Usage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * One {@code /v1/realtime} socket, compatible with OpenAI's Realtime API as a transcription session: JSON events in
 * ({@code session.update}, {@code input_audio_buffer.append}, {@code commit} and {@code clear}), and OpenAI's server
 * events out, with each turn's transcript as deltas and then whole. There is no conversation and no response: speech to
 * speech is not served.
 *
 * <p>Its stream is a {@link StreamDriver}'s, as Deepgram's {@code ListenSession}'s is: client events and engine events
 * run on one queue, one at a time, so its state needs no lock and what it sends goes out in order. Unlike Deepgram's,
 * the stream opens at the first audio, not with the socket: the client picks the model, language and turns in its
 * {@code session.update}s first, and those can't change once audio has started.
 *
 * <p>Turns are items, each with an id. With turn detection on, the engine's endpointing ends one: its finals so far are
 * the item's transcript. With it off ({@code turn_detection: null}) the client's {@code commit} ends one, by finishing
 * the stream for what it has heard. OpenAI's deltas only ever add, but the engine's partials are whole guesses that
 * may rewrite their last words, so a delta sends only words two partials in a row agree on: those a guess has settled
 * on. A word waits one partial for it, and the last word of a guess waits for the next, as it may be cut off alike in
 * both. A final fixes its words for good, so the deltas go on from it (see {@link #settle}). The {@code completed}
 * event carries the whole transcript, which clients are told to trust.
 */
public final class RealtimeSession implements Protocol {

    /** The scripts that don't put spaces between words. */
    private static final String UNSPACED =
            "\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\p{IsThai}\\p{IsLao}\\p{IsKhmer}\\p{IsMyanmar}";
    /**
     * A word, with the whitespace before it as it is, so the deltas keep the transcript's: a run of anything but
     * whitespace, or in an unspaced script one character with its marks.
     */
    private static final Pattern WORD =
            Pattern.compile("\\s*(?:[" + UNSPACED + "]\\p{M}*|[^\\s" + UNSPACED + "]+)");

    private static final System.Logger LOG = System.getLogger(RealtimeSession.class.getName());

    /**
     * How long a socket may go with no audio and no event, once it has started transcribing, before it is closed. Far
     * longer than {@code /v1/listen}'s 10 s: a push-to-talk client ({@code turn_detection: null}) sends nothing
     * between turns, for as long as its user is quiet, and OpenAI keeps such a session open. Still bounded, so a socket
     * a client has left behind gives back its stream.
     */
    public static final Duration IDLE = Duration.ofMinutes(10);

    /** What an idle socket's close says: the client sent no audio and no event while it listened. */
    static final String IDLE_REASON = "no audio or event within the timeout";

    /**
     * The longest event other than {@code input_audio_buffer.append}, in characters: 64 KiB, as every other socket's
     * text message. Only an append's base64 audio needs the socket's larger limit; a session's settings are shown back
     * in {@code session.updated}, so a larger one would be sent back whole, and its prompt split into words.
     */
    static final int MAX_EVENT_CHARS = 64 << 10;

    /** The client closed the socket. */
    private static final StreamDriver.Ending GONE = new StreamDriver.Ending("the client closed", false);

    /** A finish under way, and why: a commit's finals make its item; a clear's are dropped. */
    private enum Finish { COMMIT, CLEAR }

    private final StreamDriver driver;
    private final Sink sink;
    private final String defaultModel;
    private final Supplier<List<String>> localModels;
    private final String sessionId = id("sess_");

    /** Changed by updates, on the queue; read by the socket's thread only after its own call returns. */
    private volatile SessionConfig config = SessionConfig.initial();
    /** Whether the stream has been asked to open: the socket's thread alone reads and sets it. */
    private boolean opened;

    private byte[] leftover = new byte[0];
    /** Finishes asked for and not yet done, oldest first: the events before the first's end are its own. */
    private final ArrayDeque<Finish> finishes = new ArrayDeque<>();
    private String itemId = id("item_");
    private String previousItemId;
    /** Where the item's audio starts, in seconds of the stream. */
    private double itemStart;
    /** The item's finals so far. */
    private final List<String> finals = new ArrayList<>();
    /** The text its deltas have sent. */
    private String sent = "";
    /**
     * The words the item's deltas stand for: what they sent, or the item's finals once a final rewrote or dropped what
     * they sent. Later deltas send the words past these.
     */
    private List<String> heard = List.of();
    /** The words of the item's last guess: its finals with the last partial's, or its finals alone after a final. */
    private List<String> previous = List.of();
    /** Whether {@code speech_started} went out for the item, and its {@code speech_stopped} not yet. */
    private boolean speaking;
    private boolean awaitingFirstPartial;
    private double speechStartedAt;
    /** How many turns the engine's endpointing has ended: a commit whose finish ends one has no item left to end. */
    private int endpointedTurns;
    /** Where the latest speech stopped, as the detector heard it; NaN once speech starts again. */
    private double speechEndedAt = Double.NaN;

    /**
     * @param defaultModel the configured transcription model: OpenAI's model names mean it, and so does no name
     * @param meter        served once its stream opens, not before nor if the engine refuses it; its audio counted
     *                     once, as it ends
     */
    public RealtimeSession(VoiceEngines engines, String defaultModel, Sink sink, Stats stats, LongSupplier nanos,
            Usage.Meter meter) {
        this(engines, defaultModel, sink, stats, nanos, Thread::startVirtualThread, meter, Timers.IDLE);
    }

    /**
     * @param events    runs the queue: {@code Runnable::run} makes a test step by step
     * @param idleClock where its idle checks are scheduled
     */
    RealtimeSession(VoiceEngines engines, String defaultModel, Sink sink, Stats stats, LongSupplier nanos,
            Executor events, Usage.Meter meter, ScheduledExecutorService idleClock) {
        this.sink = Objects.requireNonNull(sink, "sink");
        this.defaultModel = Objects.requireNonNull(defaultModel, "defaultModel");
        this.localModels = () -> localModels(engines);
        this.driver = new StreamDriver(LOG, engines, defaultModel, sink, stats,
                "realtime.stream", nanos, events, meter, idleClock, IDLE_REASON, IDLE);
    }

    /** The ids of the models here that transcribe: a local id names one of them. */
    static List<String> localModels(VoiceEngines engines) {
        return engines.models().stream().filter(m -> m.kinds().contains(VoiceModel.Kind.TRANSCRIPTION))
                .map(VoiceModel::id).toList();
    }

    /** Says the session is there: {@code session.created}, as OpenAI's first event. */
    @Override
    public void open() { driver.post(() -> send(sessionEvent("session.created"))); }

    /** OpenAI's protocol is JSON text alone: a binary message is answered with an {@code error}. */
    @Override
    public void binary(ByteBuffer data) {
        driver.fromClient(() -> error(Refusal.invalid("invalid_message", "messages are JSON text: send audio as "
                + "base64 in input_audio_buffer.append", null), null));
    }

    /**
     * A client event. The first {@code input_audio_buffer.append} opens the engine's stream, with the session as it
     * stands, here on the socket's thread, before the event is queued: opening waits on the queue, so it can't be
     * done from it.
     */
    @Override
    public void text(String message) {
        JsonNode event;
        try {
            event = Reply.JSON.readTree(message);
        } catch (RuntimeException e) {
            event = null;
        }
        if (event == null || !event.isObject()) {
            driver.fromClient(() -> error(Refusal.invalid("invalid_json", "an event must be a JSON object with a type",
                    null), null));
            return;
        }
        String type = event.path("type").asString("");
        if (message.length() > MAX_EVENT_CHARS && !type.equals("input_audio_buffer.append")) {
            String eventId = eventId(event);
            driver.fromClient(() -> error(Refusal.invalid("event_too_large", "an event other than "
                    + "input_audio_buffer.append may be at most " + MAX_EVENT_CHARS + " characters", null), eventId));
            return;
        }
        if (!opened && type.equals("input_audio_buffer.append")) {
            opened = true;
            SessionConfig c = config;
            driver.open(c.engineModel != null ? c.engineModel : defaultModel, new ListenOptions(c.format.rate,
                    c.engineLanguage(), c.vocabulary(), c.endpointingMs(), true), new Events());
        }
        JsonNode e = event;
        driver.fromClient(() -> onEvent(type, e));
    }

    /**
     * Joins the socket to a conversation ({@link Conversations}): before it opens, as its route makes it. The caller's
     * speech it hears cancels a pending end on the conversation's speak sockets; the conversation's end closes it.
     */
    public void join(Conversations conversations, Principal caller, String id) {
        driver.join(conversations, caller, id);
    }

    /** Closes the socket as idle, once the client has sent nothing for {@link #IDLE} while it listens. */
    void checkIdle() { driver.checkIdle(); }

    /** The client went away: stop transcribing. */
    @Override
    public void closed() { driver.clientGone(state -> GONE); }

    private void onEvent(String type, JsonNode event) {
        if (driver.state() == StreamDriver.State.ENDED) return;
        String eventId = eventId(event);
        try {
            switch (type) {
                case "session.update", "transcription_session.update" -> update(event);
                case "input_audio_buffer.append" -> append(event);
                case "input_audio_buffer.commit" -> commit();
                case "input_audio_buffer.clear" -> clear();
                default -> throw Refusal.invalid("unknown_event", "event type \"" + SessionConfig.abbreviate(type)
                        + "\" isn't served: a transcription session takes session.update and input_audio_buffer's "
                        + "append, commit and clear", "type").thrown();
            }
        } catch (Refusal.Refused r) {
            error(r.refusal(), eventId);
        }
    }

    /** The client's id for its event, or null for none. */
    private static String eventId(JsonNode event) {
        JsonNode id = event.path("event_id");
        return id.isString() ? id.asString() : null;
    }

    private void update(JsonNode event) {
        JsonNode session = event.path("session");
        if (session.isMissingNode()) throw Refusal.invalid("missing_required_parameter", "session is missing",
                "session").thrown();
        SessionConfig next;
        try {
            next = config.update(session, localModels);
        } catch (EngineException e) {
            if (e.serverSide()) LOG.log(System.Logger.Level.ERROR, "listing the models failed", e);
            throw new Refusal(e.serverSide() ? "server_error" : "invalid_request_error", "model_list_failed",
                    e.clientMessage(), "session.audio.input.transcription.model").thrown();
        }
        if (driver.state() != StreamDriver.State.OPENING && !next.sameStream(config))
            throw Refusal.invalid("session_update_after_audio", "the format, transcription and turn detection can't "
                    + "change once audio has started: open a new session for new ones", "session").thrown();
        config = next;
        send(sessionEvent("session.updated"));
    }

    private void append(JsonNode event) {
        JsonNode audio = event.path("audio");
        if (!audio.isString())
            throw Refusal.invalid("missing_required_parameter", "audio must be a base64 string", "audio").thrown();
        byte[] data;
        try {
            data = Base64.getDecoder().decode(audio.asString());
        } catch (IllegalArgumentException e) {
            throw Refusal.invalid("invalid_value", "audio must be base64", "audio").thrown();
        }
        if (driver.state() != StreamDriver.State.LISTENING || data.length == 0) return;
        // The format can't change once the stream is open: it is the one the stream opened with, at its rate.
        SessionConfig.Format format = config.format;
        // An append can be megabytes: joined to a byte left over, or cut to whole samples, only when it must be.
        byte[] bytes = data;
        if (leftover.length > 0) {
            bytes = new byte[leftover.length + data.length];
            System.arraycopy(leftover, 0, bytes, 0, leftover.length);
            System.arraycopy(data, 0, bytes, leftover.length, data.length);
        }
        int whole = bytes.length - bytes.length % format.sampleBytes();
        leftover = Arrays.copyOfRange(bytes, whole, bytes.length);
        if (whole == 0) return;
        driver.feed(format.decode(whole == bytes.length ? bytes : Arrays.copyOf(bytes, whole)));
    }

    /** Ends the item: the stream finishes all it has heard, and its finals make the transcript. */
    private void commit() {
        if (driver.state() != StreamDriver.State.LISTENING || driver.seconds() <= itemStart)
            throw Refusal.invalid("input_audio_buffer_commit_empty", "the input audio buffer has no audio to commit",
                    null).thrown();
        double end = driver.seconds();
        int endpointed = endpointedTurns;
        finishes.addLast(Finish.COMMIT);
        driver.finish((ok, failure) -> {
            finishes.pollFirst();
            if (failure != null) {
                finishFailed(failure);
                return;
            }
            if (driver.state() == StreamDriver.State.ENDED) return;
            // A turn the engine ended within the finish has taken this audio already: what is left of it, past where
            // that turn's final ended, is the silence that ended it, not an item of its own.
            if (finals.isEmpty() && (end <= itemStart || endpointedTurns != endpointed)) return;
            complete(end, end);
        });
    }

    /** Drops what isn't committed: the stream finishes what it has heard, and the finals that brings are dropped. */
    private void clear() {
        if (driver.state() != StreamDriver.State.LISTENING) {
            send(event("input_audio_buffer.cleared"));
            return;
        }
        double at = driver.seconds();
        leftover = new byte[0];
        finishes.addLast(Finish.CLEAR);
        driver.finish((ok, failure) -> {
            finishes.pollFirst();
            if (failure != null) {
                finishFailed(failure);
                return;
            }
            if (driver.state() == StreamDriver.State.ENDED) return;
            startItem(at);
            send(event("input_audio_buffer.cleared"));
        });
    }

    /** The engine's events, and its failure, on the queue. */
    private final class Events implements StreamDriver.Handler {
        @Override
        public void event(ListenEvent event) { onEngine(event); }

        @Override
        public void failed(Throwable error) { tellFailure(error); }
    }

    private void onEngine(ListenEvent event) {
        // Within a clear's finish: the audio it is about was cleared.
        if (finishes.peekFirst() == Finish.CLEAR) return;
        switch (event) {
            case ListenEvent.SpeechStarted s -> {
                awaitingFirstPartial = true;
                speechStartedAt = s.at();
                speechEndedAt = Double.NaN;
                if (config.vad() && !speaking) {
                    speaking = true;
                    ObjectNode m = event("input_audio_buffer.speech_started");
                    m.put("audio_start_ms", ms(s.at()));
                    m.put("item_id", itemId);
                    send(m);
                }
            }
            case ListenEvent.Partial p -> {
                driver.lag("partial_lag", p.end());
                if (awaitingFirstPartial && !p.text().isBlank()) {
                    awaitingFirstPartial = false;
                    driver.lag("speech_to_first_partial", speechStartedAt);
                }
                List<String> h = words(join(finals, p.text()));
                List<String> agreed = common(previous, h);
                previous = h;
                advance(agreed);
            }
            case ListenEvent.Final f -> {
                driver.finalSent(f.end());
                // A turn's final ends where the endpointing silence did: its lag is timed from where the speech
                // stopped, before that silence, as a caller waits from then; with no SpeechEnded, from its end.
                if (f.endOfSpeech())
                    driver.lag("end_of_speech_to_final", Double.isNaN(speechEndedAt) ? f.end() : speechEndedAt);
                else
                    driver.lag("final_lag", f.end());
                String text = f.transcript().text().strip();
                if (!text.isEmpty()) finals.add(text);
                settle(words(join(finals, "")), !text.isEmpty());
                // An end of speech with no speech heard for this item and no text ends speech a commit took already:
                // no item of its own.
                if (f.endOfSpeech() && config.vad() && (speaking || !finals.isEmpty())) {
                    endpointedTurns++;
                    complete(Double.isNaN(speechEndedAt) ? f.end() : speechEndedAt, f.end());
                }
            }
            case ListenEvent.SpeechEnded e -> speechEndedAt = e.at();
            case ListenEvent.Failed f -> throw new IllegalStateException("StreamDriver handles a failure", f.error());
        }
    }

    /** Sends the words of {@code stable} past as many as the deltas stand for; they then stand for {@code stable}. */
    private void advance(List<String> stable) {
        if (stable.size() <= heard.size()) return;
        String words = String.join("", stable.subList(heard.size(), stable.size()));
        if (words.startsWith(" ")) words = words.substring(1);   // only the space words() keeps: not an ideographic one
        // the space before them, if the text has one there; after a final sent empty, one from what was sent for it
        boolean space = !sent.isEmpty() && (heard.isEmpty() || stable.get(heard.size()).startsWith(" "));
        heard = stable;
        delta(space ? " " + words : words);
    }

    /**
     * Takes the item's finals so far, {@code f}, which no later event changes. The deltas can't take back what they
     * sent, so they go on from {@code f}, in the first way that fits:
     * <ul>
     * <li>a final sent empty (a hum's stray words, #58): what its partials sent stands for none of {@code f};
     * <li>{@code f} only starts what the deltas stand for, as when the model's window fills part way through a guess:
     * nothing changes, as the rest is heard again after it;
     * <li>{@code f} rewrote words the deltas sent and has no more than they stand for: they stand for {@code f}, with
     * nothing sent, rather than drop a word later;
     * <li>otherwise its words past the deltas' go out.
     * </ul>
     *
     * @param added whether this final had words of its own
     */
    private void settle(List<String> f, boolean added) {
        previous = f;
        if (!added) { heard = f; return; }   // sent empty: the words sent since the last final stand for none
        if (heard.size() > f.size() && agreeing(heard, f) == f.size()) return;   // a cut: the rest heard again
        if (f.size() <= heard.size()) { heard = f; return; }
        advance(f);
    }

    /**
     * The words two guesses agree on, from the start; never the last word of both, when that is all of each, as a word
     * cut off by the end of the audio may be cut off alike twice ("the wea").
     */
    private static List<String> common(List<String> a, List<String> b) {
        int i = agreeing(a, b);
        if (i == a.size() && i == b.size() && i > 0) i--;   // the last word of both: it may be cut off alike in both
        return List.copyOf(b.subList(0, i));
    }

    /**
     * How many words {@code a} and {@code b} share from the start, whatever space is before each: finals are joined with
     * spaces that a guess in an unspaced script doesn't have.
     */
    private static int agreeing(List<String> a, List<String> b) {
        int i = 0;
        while (i < a.size() && i < b.size() && a.get(i).strip().equals(b.get(i).strip())) i++;
        return i;
    }

    /** The words of {@code text}, each with the whitespace before it, if any. */
    private static List<String> words(String text) {
        return WORD.matcher(text.strip()).results().map(MatchResult::group).toList();
    }

    private void delta(String text) {
        ObjectNode m = event("conversation.item.input_audio_transcription.delta");
        m.put("item_id", itemId);
        m.put("content_index", 0);
        m.put("delta", text);
        send(m);
        sent += text;
    }

    /**
     * Ends the item: {@code speech_stopped} if its speech started, then {@code committed} and {@code completed} with
     * its finals; the next item starts at {@code end}.
     *
     * @param stoppedAt where its speech stopped, in seconds of the stream
     * @param end       where its audio ends
     */
    private void complete(double stoppedAt, double end) {
        if (speaking) {
            ObjectNode stopped = event("input_audio_buffer.speech_stopped");
            stopped.put("audio_end_ms", ms(stoppedAt));
            stopped.put("item_id", itemId);
            send(stopped);
        }
        ObjectNode committed = event("input_audio_buffer.committed");
        if (previousItemId == null) committed.putNull("previous_item_id");
        else committed.put("previous_item_id", previousItemId);
        committed.put("item_id", itemId);
        send(committed);
        ObjectNode completed = event("conversation.item.input_audio_transcription.completed");
        completed.put("item_id", itemId);
        completed.put("content_index", 0);
        completed.put("transcript", join(finals, ""));
        ObjectNode usage = completed.putObject("usage");
        usage.put("type", "duration");
        usage.put("seconds", Math.round(Math.max(0, end - itemStart) * 1000) / 1000.0);
        send(completed);
        previousItemId = itemId;
        startItem(end);
    }

    /** A new item, its audio from {@code at}, with no text yet. */
    private void startItem(double at) {
        itemId = id("item_");
        itemStart = at;
        finals.clear();
        sent = "";
        heard = List.of();
        previous = List.of();
        speaking = false;
    }

    /** A finish that failed without the engine's failure ending the stream first: told, then the socket closed. */
    private void finishFailed(Throwable failure) {
        if (driver.state() == StreamDriver.State.ENDED) return;
        LOG.log(System.Logger.Level.ERROR, "the stream failed to finish", failure);
        tellFailure(failure);
        driver.end(StreamDriver.SERVER_ERROR, "the stream failed to finish", StreamDriver.Ending.FINISH_FAILED);
    }

    /**
     * The stream failed: the item under way, if it has audio, gets {@code failed}, then the session an {@code error};
     * the socket then closes. An engine's failure is told only in its client message, as everywhere in Mauna.
     */
    private void tellFailure(Throwable failure) {
        boolean clients = failure instanceof EngineException e && !e.serverSide();
        String message = failure instanceof EngineException e ? e.clientMessage()
                : "transcription failed; the server's log says why";
        Refusal r = new Refusal(clients ? "invalid_request_error" : "server_error", "transcription_failed", message,
                null);
        if (driver.state() != StreamDriver.State.OPENING && (driver.seconds() > itemStart || !finals.isEmpty())) {
            ObjectNode m = event("conversation.item.input_audio_transcription.failed");
            m.put("item_id", itemId);
            m.put("content_index", 0);
            ObjectNode err = m.putObject("error");
            err.put("type", r.type());
            err.put("code", r.code());
            err.put("message", r.message());
            err.putNull("param");
            send(m);
        }
        error(r, null);
    }

    /** OpenAI's {@code error}: what was refused, and the client's event it answers, if it gave one an id. */
    private void error(Refusal r, String clientEventId) {
        ObjectNode m = event("error");
        ObjectNode err = m.putObject("error");
        err.put("type", r.type());
        err.put("code", r.code());
        err.put("message", r.message());
        if (r.param() == null) err.putNull("param");
        else err.put("param", r.param());
        if (clientEventId == null) err.putNull("event_id");
        else err.put("event_id", clientEventId);
        send(m);
    }

    private ObjectNode sessionEvent(String type) {
        ObjectNode m = event(type);
        m.set("session", session(sessionId, config));
        return m;
    }

    /** The session, as OpenAI shows a transcription session. */
    static ObjectNode session(String id, SessionConfig config) {
        ObjectNode s = Reply.JSON.createObjectNode();
        s.put("type", "transcription");
        s.put("object", "realtime.transcription_session");
        s.put("id", id);
        s.putObject("audio").set("input", config.audioInput());
        s.putNull("include");
        return s;
    }

    /**
     * The session a {@code client_secrets} request's {@code session} describes, as {@code session.created} would show
     * it: a client checks what it asked for. The socket starts from the defaults, whatever the secret said.
     *
     * @param session the request's {@code session}, or a missing node for none
     * @throws IllegalArgumentException for what a {@code session.update} would refuse
     */
    public static ObjectNode clientSecretSession(JsonNode session, VoiceEngines engines) {
        SessionConfig config = SessionConfig.initial();
        if (!session.isMissingNode() && !session.isNull()) {
            try {
                config = config.update(session, () -> localModels(engines));
            } catch (Refusal.Refused r) {
                throw new IllegalArgumentException(r.refusal().message()
                        + (r.refusal().param() == null ? "" : " (" + r.refusal().param() + ")"));
            }
        }
        return session(id("sess_"), config);
    }

    private static ObjectNode event(String type) {
        ObjectNode m = Reply.JSON.createObjectNode();
        m.put("type", type);
        m.put("event_id", id("event_"));
        return m;
    }

    private void send(ObjectNode m) {
        if (driver.state() == StreamDriver.State.ENDED) return;
        sink.text(Reply.JSON.writeValueAsString(m));
    }

    /** Texts joined by single spaces, blanks left out. */
    private static String join(List<String> texts, String last) {
        StringBuilder out = new StringBuilder();
        for (String t : texts) append(out, t);
        append(out, last.strip());
        return out.toString();
    }

    private static void append(StringBuilder out, String t) {
        if (t.isEmpty()) return;
        if (!out.isEmpty()) out.append(' ');
        out.append(t);
    }

    private static long ms(double seconds) { return Math.round(seconds * 1000); }

    private static final char[] ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();

    /** A unique id, in OpenAI's style: the prefix, then 22 letters and digits (131 bits). Not a secret. */
    static String id(String prefix) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        StringBuilder out = new StringBuilder(prefix);
        for (int i = 0; i < 22; i++) out.append(ALPHABET[r.nextInt(ALPHABET.length)]);
        return out.toString();
    }
}
