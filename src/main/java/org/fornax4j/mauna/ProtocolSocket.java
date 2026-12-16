package org.fornax4j.mauna;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.fornax4j.mauna.auth.Access;
import org.fornax4j.mauna.socket.Connections;
import org.fornax4j.mauna.socket.Protocol;
import org.fornax4j.mauna.socket.Sink;

/**
 * One WebSocket: Jetty's side of a {@link Protocol} (listen or speak), which knows what the messages mean.
 * Auto-demanding, so each message is read once the one before has been handed over; audio is fed as it comes, which
 * keeps the engine's pace.
 *
 * <p>Public only because Jetty calls its methods through method handles; only Mauna makes one.
 */
public final class ProtocolSocket implements Session.Listener.AutoDemanding {

    /** A close frame's reason holds at most 123 bytes. */
    private static final int MAX_REASON_BYTES = 123;
    private static final System.Logger LOG = System.getLogger(ProtocolSocket.class.getName());

    /** Close code 1011: the server couldn't go on. */
    private static final int SERVER_ERROR = 1011;

    /** Close code 1008: the key it opened with was revoked or has expired. */
    private static final int POLICY = 1008;

    /**
     * The most text, in bytes, sent and not yet written to a client before its socket is closed. Replies are small
     * (a Warning, a Flushed, a Results), so a client that reads never comes near it; one that keeps sending and never
     * reads would otherwise grow the server's queue without limit. Audio is bounded apart: a speak session speaks no
     * more until the audio it sent is written, so it holds at most one piece's audio for a client.
     */
    static final long MAX_UNWRITTEN_BYTES = 4 << 20;

    private final Function<Sink, Protocol> protocols;
    private final Duration idle;
    private final Duration whileWriting;
    /** The longest text message it takes, in bytes, or 0 for the server's. */
    private final long maxText;
    /** Audio writes not yet done; guarded by itself, so the idle limit is set in the order writes start and end. */
    private final int[] writing = {0};
    private final String failure;
    private final Access access;
    private final Connections connections;
    private final AtomicLong unwritten = new AtomicLong();
    private final AtomicBoolean overflowed = new AtomicBoolean();
    private volatile Runnable unregister = () -> {};
    private final Runnable slot;
    private Protocol protocol;
    private Session session;

    /**
     * @param protocols makes the protocol once the socket is open, given where its messages go
     * @param failure   the close reason when something fails unexpectedly, such as "transcription failed": never the
     *                  exception's own message
     */
    ProtocolSocket(Function<Sink, Protocol> protocols, String failure) {
        this(protocols, failure, Access.ANONYMOUS, Connections.none(), null, null, () -> {});
    }

    /**
     * @param access       the caller that opened it: shut by its per-user key's id, if it has one, or else once its
     *                     {@link Access#stillValid} says no (the key watch asks a per-user key the same)
     * @param connections  where it is registered under that key, or that check, so revoking the key shuts it
     * @param idle         how long the socket may go with no traffic before Jetty drops it, or null for the server's
     * @param whileWriting the limit instead while audio is being written, or null for {@code idle}: a client that stops
     *                     reading mid-utterance holds that audio in memory until it is dropped, so it gets less time
     *                     than one that is merely quiet
     * @param slot         what gives back its place under its key's socket limit, run once it ends
     */
    ProtocolSocket(Function<Sink, Protocol> protocols, String failure, Access access, Connections connections,
            Duration idle, Duration whileWriting, Runnable slot) {
        this(protocols, failure, access, connections, idle, whileWriting, slot, 0);
    }

    /**
     * As above, with a limit of its own on a text message, for a protocol that sends audio as text (OpenAI's, in
     * base64), rather than the server's, which suits control messages.
     *
     * @param maxText the longest text message it takes, in bytes, or 0 for the server's limit
     */
    ProtocolSocket(Function<Sink, Protocol> protocols, String failure, Access access, Connections connections,
            Duration idle, Duration whileWriting, Runnable slot, long maxText) {
        if (maxText < 0) throw new IllegalArgumentException("maxText must be 0 or more, not " + maxText);
        this.maxText = maxText;
        this.slot = slot;
        this.idle = idle;
        this.whileWriting = whileWriting;
        this.protocols = protocols;
        this.failure = failure;
        this.access = access;
        this.connections = connections;
    }

    @Override
    public void onWebSocketOpen(Session session) {
        this.session = session;
        if (idle != null) session.setIdleTimeout(idle);
        if (maxText > 0) session.setMaxTextMessageSize(maxText);
        try {
            protocol = protocols.apply(new Sink() {
                @Override
                public void text(String json) {
                    if (overflowed.get()) return;
                    long n = json.getBytes(StandardCharsets.UTF_8).length;
                    if (unwritten.addAndGet(n) > MAX_UNWRITTEN_BYTES) {
                        stopReading();
                        return;
                    }
                    session.sendText(json, Callback.from(() -> unwritten.addAndGet(-n), x -> unwritten.addAndGet(-n)));
                }

                @Override
                public CompletableFuture<Void> binary(ByteBuffer data) {
                    CompletableFuture<Void> written = new CompletableFuture<>();
                    // Failed or not, it's done: a failed write ends the socket, which stops the protocol.
                    session.sendBinary(data, Callback.from(() -> {
                        writing(-1);
                        written.complete(null);
                    }, x -> {
                        writing(-1);
                        written.complete(null);
                    }));
                    // Counted once sent, not before: Jetty's idle clock runs from the last bytes moved, and sending
                    // has just moved some, unless the client already stopped reading or the audio only queued behind
                    // an earlier write still going, which holds the shorter limit already. Shortened before, the limit
                    // would count the quiet while the audio was made, and drop a socket whose speech took longer.
                    writing(+1);
                    return written;
                }

                @Override
                public void close(int code, String reason) { session.close(code, fit(reason), Callback.NOOP); }
            });
            protocol.open();
            Runnable revoked = () -> {
                protocol.closed();
                session.close(POLICY, "the key was revoked or has expired", Callback.NOOP);
            };
            String keyId = access.principal().keyId();
            unregister = keyId != null ? connections.register(keyId, revoked)
                    : access.stillValid() != null ? connections.registerHeld(access.stillValid(), revoked) : () -> {};
        } catch (RuntimeException e) {
            failed(e);
        }
    }

    @Override
    public void onWebSocketBinary(ByteBuffer payload, Callback callback) {
        try {
            protocol.binary(payload);
        } catch (RuntimeException e) {
            failed(e);
        }
        callback.succeed();
    }

    @Override
    public void onWebSocketText(String message) {
        try {
            protocol.text(message);
        } catch (RuntimeException e) {
            failed(e);
        }
    }

    /**
     * Counts an audio write starting (+1) or ending (-1), moving to the shorter limit while any is outstanding. A write
     * that ends before it is counted takes the count to -1 and back, leaving the limit as it was.
     */
    private void writing(int delta) {
        if (whileWriting == null) return;
        synchronized (writing) {
            int before = writing[0];
            writing[0] += delta;
            if (before == 0 && writing[0] == 1) session.setIdleTimeout(whileWriting);
            else if (before == 1 && writing[0] == 0 && idle != null) session.setIdleTimeout(idle);
        }
    }

    /** The client stopped reading what it is sent: dropped, once, rather than queued for without limit. */
    private void stopReading() {
        if (!overflowed.compareAndSet(false, true)) return;
        LOG.log(System.Logger.Level.WARNING, "a client stopped reading its socket; closed it");
        if (protocol != null) protocol.closed();
        // Not a close frame: it would wait behind everything the client hasn't read.
        session.disconnect();
    }

    /**
     * A bug, here or in the engine: logged, and the socket closed with 1011. Left to Jetty, the close reason would
     * carry the exception's class and message, which may name paths on this machine.
     */
    private void failed(RuntimeException e) {
        LOG.log(System.Logger.Level.ERROR, "a socket failed: " + failure, e);
        if (protocol != null) protocol.closed();
        session.close(SERVER_ERROR, failure + "; the server's log says why", Callback.NOOP);
    }

    @Override
    public void onWebSocketClose(int status, String reason, Callback callback) {
        unregister.run();
        slot.run();
        if (protocol != null) protocol.closed();
        callback.succeed();
    }

    @Override
    public void onWebSocketError(Throwable cause) {
        unregister.run();
        slot.run();
        if (protocol != null) protocol.closed();
    }

    /**
     * A reason cut to what a close frame holds: its last clauses (after {@code "; "}) dropped whole while it is too
     * long, so that a figure in one is never cut short into another; then, where the first is still too long, cut on a
     * character's edge, with {@code …}.
     */
    static String fit(String reason) {
        if (reason == null) return "";
        while (reason.getBytes(StandardCharsets.UTF_8).length > MAX_REASON_BYTES && reason.lastIndexOf("; ") > 0)
            reason = reason.substring(0, reason.lastIndexOf("; "));
        if (reason.getBytes(StandardCharsets.UTF_8).length <= MAX_REASON_BYTES) return reason;
        StringBuilder out = new StringBuilder();
        int bytes = 0;
        for (int i = 0; i < reason.length(); ) {
            int cp = reason.codePointAt(i);
            int n = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8).length;
            if (bytes + n > MAX_REASON_BYTES - 3) break;
            out.appendCodePoint(cp);
            bytes += n;
            i += Character.charCount(cp);
        }
        return out.append('…').toString();
    }
}
