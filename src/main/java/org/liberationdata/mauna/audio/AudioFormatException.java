package org.liberationdata.mauna.audio;

/** Audio Mauna can't read: a format it doesn't decode, or a file that isn't what it says. The client's to fix. */
public final class AudioFormatException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    public AudioFormatException(String message) { super(message); }
}
