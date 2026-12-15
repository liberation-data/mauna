package org.fornax4j.mauna.audio;

/**
 * The server's decoder ({@link HostAudio}) didn't decode in time, its turn included, or the server is stopping: answered
 * with a 503, since the same request may well be decoded later.
 */
public final class AudioDecoderUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public AudioDecoderUnavailableException(String message) { super(message); }
}
