package org.liberationdata.mauna.audio;

/**
 * Audio Mauna can't read: a file that isn't what it says, or out of range. The client's to fix. A format Mauna
 * recognises but doesn't decode is an {@link UnsupportedAudioException} instead.
 */
public final class AudioFormatException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    public AudioFormatException(String message) { super(message); }
}
