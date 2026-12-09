package org.liberationdata.mauna.socket;

import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;

/** Where a socket protocol's messages go: a WebSocket, or a test. */
public interface Sink {

    /** Sends one JSON text message. */
    void text(String json);

    /**
     * Sends a binary message: audio. Only protocols that send audio call it. The future completes once the message is
     * written, or failed to be: a protocol waits on it before making more, so a client that stops reading can't make
     * the server queue audio without limit.
     */
    default CompletableFuture<Void> binary(ByteBuffer data) {
        throw new UnsupportedOperationException("this socket sends no audio");
    }

    /** Closes the socket with this code and reason. */
    void close(int code, String reason);
}
