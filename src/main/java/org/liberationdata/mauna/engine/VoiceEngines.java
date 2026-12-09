package org.liberationdata.mauna.engine;

import java.util.List;

/**
 * The speech engines Mauna serves from: what models there are, whole-clip transcription, and speech. Thread-safe.
 *
 * <p>{@link #listen} is Fornax4j's streaming transcription (fornax4j#679); until a Fornax4j release has it, the listen
 * socket is built and tested on a fake. Streamed speech joins this interface the same way.
 *
 * <p>Every failure the caller can act on is an {@link EngineException} whose {@link EngineException.Reason} says which;
 * anything else is a bug.
 */
public interface VoiceEngines {

    /** The models that transcribe or speak, loaded or not. */
    List<VoiceModel> models();

    /** What does the work, and its version, such as {@code Fornax4j 0.3.10}; for stats and bench results. */
    default String describe() { return "unknown"; }

    /**
     * What is said in the audio.
     *
     * @param model      a model id from {@link #models()} that transcribes
     * @param samples    mono samples from -1 to 1
     * @param sampleRate their rate; the engine resamples
     * @param language   such as {@code en}, or null to detect it
     * @throws EngineException for an unknown model, bad audio or language, no memory to load the model, a model not
     *                         loaded where models load only when told to, or a failure in the model or its server
     */
    Transcript transcribe(String model, float[] samples, int sampleRate, String language);

    /**
     * The text, spoken.
     *
     * @param model a model id from {@link #models()} that speaks
     * @param voice one of the model's voices, or null for its default
     * @param speed from 0.25 to 4 times its pace, or 0 for the model's own
     * @throws EngineException as {@link #transcribe}, and for text the model refuses (blank, or too long)
     */
    Audio speak(String model, String text, String voice, float speed);

    /**
     * Opens a live transcription; its events go to {@code onEvent}, in order, on one thread.
     *
     * @throws EngineException as {@link #transcribe}, and UNSUPPORTED where the engines can't stream
     */
    TranscriptionStream listen(String model, ListenOptions options, java.util.function.Consumer<ListenEvent> onEvent);
}
