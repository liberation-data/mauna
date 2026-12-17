package org.fornax4j.mauna.audio;

/**
 * Compressed audio longer, or larger, than Mauna decodes ({@link HostAudio}): answered with a 413, as a body over
 * Mauna's limit is.
 */
public final class AudioTooLongException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    public AudioTooLongException(String message) { super(message); }
}
