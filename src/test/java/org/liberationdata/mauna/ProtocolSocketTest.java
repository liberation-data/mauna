package org.liberationdata.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.junit.jupiter.api.Test;
import org.liberationdata.mauna.auth.Access;
import org.liberationdata.mauna.auth.Principal;
import org.liberationdata.mauna.socket.Connections;
import org.liberationdata.mauna.socket.Protocol;
import org.liberationdata.mauna.socket.Sink;
import org.liberationdata.mauna.socket.SocketLimit;

/**
 * The idle limit a socket holds as audio writes start and end, against a fake session: a write can end on another
 * thread, or inside the send itself, before it is counted, and the limit must still be short exactly while one is
 * outstanding.
 */
class ProtocolSocketTest {

    private static final Duration IDLE = Duration.ofMinutes(20);
    private static final Duration STALL = Duration.ofSeconds(15);

    /** A session that records its idle limit and holds each write's callback, or hands it to {@code onSend}. */
    private static final class FakeSession {
        final List<Duration> limits = new ArrayList<>();
        final List<Callback> writes = new ArrayList<>();
        Consumer<Callback> onSend = writes::add;
        final Session session = (Session) Proxy.newProxyInstance(Session.class.getClassLoader(),
                new Class<?>[] {Session.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "setIdleTimeout" -> {
                        limits.add((Duration) args[0]);
                        yield null;
                    }
                    case "sendBinary" -> {
                        onSend.accept((Callback) args[1]);
                        yield null;
                    }
                    case "isOpen" -> true;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });

        Duration limit() { return limits.getLast(); }
    }

    /** Opens a socket on {@code fake} and returns where its protocol sends. */
    private static Sink open(FakeSession fake) {
        Sink[] sink = new Sink[1];
        ProtocolSocket socket = new ProtocolSocket(s -> {
            sink[0] = s;
            return new Protocol() {
                @Override public void open() {}
                @Override public void binary(ByteBuffer data) {}
                @Override public void text(String message) {}
                @Override public void closed() {}
            };
        }, "failed", Access.ANONYMOUS, Connections.none(), IDLE, STALL, () -> {});
        socket.onWebSocketOpen(fake.session);
        return sink[0];
    }

    private static ByteBuffer audio() { return ByteBuffer.allocate(4); }

    @Test
    void theLimitIsShortWhileAnyWriteIsOutstanding() {
        FakeSession fake = new FakeSession();
        Sink sink = open(fake);
        assertEquals(IDLE, fake.limit());
        sink.binary(audio());
        sink.binary(audio());
        assertEquals(STALL, fake.limit());
        fake.writes.get(0).succeed();
        assertEquals(STALL, fake.limit(), "the second write is still going");
        fake.writes.get(1).fail(new RuntimeException("gone"));
        assertEquals(IDLE, fake.limit());
    }

    @Test
    void aWriteThatEndsWithinItsSendLeavesTheLimitLongAndALaterStallIsStillCaught() {
        FakeSession fake = new FakeSession();
        Sink sink = open(fake);
        fake.onSend = Callback::succeed;   // done before sendBinary returns, so before it is counted
        sink.binary(audio());
        assertEquals(IDLE, fake.limit());
        fake.onSend = fake.writes::add;
        sink.binary(audio());
        assertEquals(STALL, fake.limit(), "the count went back to 0, not stuck below it");
        fake.writes.getFirst().succeed();
        assertEquals(IDLE, fake.limit());
    }

    @Test
    void anEarlierWriteEndingBeforeTheNextIsCountedLeavesTheNextOnTheShortLimit() {
        FakeSession fake = new FakeSession();
        Sink sink = open(fake);
        sink.binary(audio());
        // As if Jetty's flusher, on another thread, finished the first while the second was being sent.
        fake.onSend = cb -> {
            fake.writes.getFirst().succeed();
            fake.writes.add(cb);
        };
        sink.binary(audio());
        assertEquals(STALL, fake.limit(), "the second write is outstanding");
        fake.writes.get(1).succeed();
        assertEquals(IDLE, fake.limit());
    }

    @Test
    void aLaterWriteEndingBeforeItIsCountedLeavesTheEarlierOnTheShortLimit() {
        FakeSession fake = new FakeSession();
        Sink sink = open(fake);
        sink.binary(audio());
        fake.onSend = Callback::succeed;
        sink.binary(audio());
        assertEquals(STALL, fake.limit(), "the first write is outstanding");
        fake.writes.getFirst().succeed();
        assertEquals(IDLE, fake.limit());
    }

    /** Jetty reports a broken socket by error and a closed one by close; either gives its place back. */
    @Test
    void anErrorOrACloseGivesItsPlaceBack() {
        for (boolean error : new boolean[] {true, false}) {
            SocketLimit limit = new SocketLimit(1, 1);
            ProtocolSocket socket = new ProtocolSocket(s -> new Protocol() {
                @Override public void open() {}
                @Override public void binary(ByteBuffer data) {}
                @Override public void text(String message) {}
                @Override public void closed() {}
            }, "failed", new Access(new Principal("k1", java.util.Set.of(), "k1"), null), Connections.none(), IDLE,
                    STALL, limit.take("k1", "k1"));
            socket.onWebSocketOpen(new FakeSession().session);
            assertNull(limit.take("k1", "k1"), "the socket holds the key's one place");
            if (error) socket.onWebSocketError(new java.io.IOException("reset"));
            else socket.onWebSocketClose(1000, "", Callback.NOOP);
            assertNotNull(limit.take("k1", "k1"), error ? "error" : "close");
        }
    }
}
