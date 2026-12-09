package org.liberationdata.mauna.socket;

import java.nio.ByteBuffer;

/**
 * A WebSocket's protocol, without the socket: what to do when it opens, for each message, and when the client goes.
 * {@link org.liberationdata.mauna.ProtocolSocket} is Jetty's side of one.
 */
public interface Protocol {

    /** The socket is open. */
    void open();

    /** A binary message. */
    void binary(ByteBuffer data);

    /** A text message. */
    void text(String message);

    /** The client went away, or the socket failed: stop. */
    void closed();
}
