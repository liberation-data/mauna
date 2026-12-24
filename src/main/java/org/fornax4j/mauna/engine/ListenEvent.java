package org.fornax4j.mauna.engine;

import java.util.Objects;

/** What a {@link VoiceEngines#listen} stream hears, in order. Times are seconds from the start of the stream. */
public sealed interface ListenEvent {

    /** Voice activity began. */
    record SpeechStarted(double at) implements ListenEvent {}

    /** Text so far; it may still change. */
    record Partial(String text, double start, double end) implements ListenEvent {
        public Partial {
            Objects.requireNonNull(text, "text");
        }
    }

    /**
     * Text that won't change.
     *
     * @param endOfSpeech the endpointer heard the speaker stop
     */
    record Final(Transcript transcript, double start, double end, boolean endOfSpeech) implements ListenEvent {
        public Final {
            Objects.requireNonNull(transcript, "transcript");
        }
    }

    /** Voice activity stopped. */
    record SpeechEnded(double at) implements ListenEvent {}

    /**
     * The stream failed, and this is its last event: the model failed, the stream fell too far behind, or the server
     * Mauna runs in refused a decode, which is an {@link EngineException} told by its
     * {@link EngineException#clientMessage()}. Its {@link TranscriptionStream#finish()}es fail too; the stream still
     * wants closing.
     */
    record Failed(Throwable error) implements ListenEvent {
        public Failed {
            Objects.requireNonNull(error, "error");
        }
    }
}
