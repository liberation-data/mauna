package org.liberationdata.mauna;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.liberationdata.mauna.listen.ListenSession;

/**
 * One listen WebSocket: Jetty's side of a {@link ListenSession}, which knows the protocol. Auto-demanding, so each
 * message is read once the one before has been handed over; audio is fed as it comes, which keeps the engine's pace.
 *
 * <p>Public only because Jetty calls its methods through method handles; only Mauna makes one.
 */
public final class ListenSocket implements Session.Listener.AutoDemanding {

    /** A close frame's reason holds at most 123 bytes. */
    private static final int MAX_REASON_BYTES = 123;
    private static final System.Logger LOG = System.getLogger(ListenSocket.class.getName());

    private final java.util.function.Function<ListenSession.Sink, ListenSession> sessions;
    private ListenSession listen;
    private Session session;

    /** @param sessions makes the protocol session once the socket is open, given where its messages go */
    ListenSocket(java.util.function.Function<ListenSession.Sink, ListenSession> sessions) {
        this.sessions = sessions;
    }

    @Override
    public void onWebSocketOpen(Session session) {
        this.session = session;
        try {
            listen = sessions.apply(new ListenSession.Sink() {
                @Override
                public void text(String json) { session.sendText(json, Callback.NOOP); }

                @Override
                public void close(int code, String reason) { session.close(code, fit(reason), Callback.NOOP); }
            });
            listen.open();
        } catch (RuntimeException e) {
            failed(e);
        }
    }

    @Override
    public void onWebSocketBinary(ByteBuffer payload, Callback callback) {
        try {
            listen.audio(payload);
        } catch (RuntimeException e) {
            failed(e);
        }
        callback.succeed();
    }

    @Override
    public void onWebSocketText(String message) {
        try {
            listen.control(message);
        } catch (RuntimeException e) {
            failed(e);
        }
    }

    /**
     * A bug, here or in the engine: logged, and the socket closed with 1011. Left to Jetty, the close reason would
     * carry the exception's class and message, which may name paths on this machine.
     */
    private void failed(RuntimeException e) {
        LOG.log(System.Logger.Level.ERROR, "a listen socket failed", e);
        session.close(ListenSession.SERVER_ERROR, "transcription failed; the server's log says why", Callback.NOOP);
    }

    @Override
    public void onWebSocketClose(int status, String reason, Callback callback) {
        if (listen != null) listen.closed();
        callback.succeed();
    }

    @Override
    public void onWebSocketError(Throwable cause) {
        if (listen != null) listen.closed();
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
