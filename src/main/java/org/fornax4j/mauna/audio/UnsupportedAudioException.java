package org.fornax4j.mauna.audio;

/**
 * Audio in a format Mauna recognises but doesn't decode, such as AAC, or MP3 where the server doesn't decode
 * ({@link HostAudio}): answered with a 415, which names what it
 * reads, rather than the 400 of audio that is simply wrong.
 */
public final class UnsupportedAudioException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    public UnsupportedAudioException(String message) { super(message); }
}
