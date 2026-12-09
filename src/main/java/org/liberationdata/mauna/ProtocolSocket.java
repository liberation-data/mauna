package org.liberationdata.mauna;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import org.liberationdata.mauna.socket.Protocol;
import org.liberationdata.mauna.socket.Sink;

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

    private final Function<Sink, Protocol> protocols;
    private final String failure;
    private Protocol protocol;
    private Session session;

    /**
     * @param protocols makes the protocol once the socket is open, given where its messages go
     * @param failure   the close reason when something fails unexpectedly, such as "transcription failed": never the
     *                  exception's own message
     */
    ProtocolSocket(Function<Sink, Protocol> protocols, String failure) {
        this.protocols = protocols;
        this.failure = failure;
    }

    @Override
    public void onWebSocketOpen(Session session) {
        this.session = session;
        try {
            protocol = protocols.apply(new Sink() {
                @Override
                public void text(String json) { session.sendText(json, Callback.NOOP); }

                @Override
                public CompletableFuture<Void> binary(ByteBuffer data) {
                    CompletableFuture<Void> written = new CompletableFuture<>();
                    // Failed or not, it's done: a failed write ends the socket, which stops the protocol.
                    session.sendBinary(data, Callback.from(() -> written.complete(null), x -> written.complete(null)));
                    return written;
                }

                @Override
                public void close(int code, String reason) { session.close(code, fit(reason), Callback.NOOP); }
            });
            protocol.open();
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
        if (protocol != null) protocol.closed();
        callback.succeed();
    }

    @Override
    public void onWebSocketError(Throwable cause) {
        if (protocol != null) protocol.closed();
    }

    /** A reason cut to what a close frame holds, on a character's edge. */
    static String fit(String reason) {
        if (reason == null) return "";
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
