package org.liberationdata.mauna.engine;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * The speech engines Mauna serves from: what models there are, whole-clip transcription, and speech. Thread-safe.
 *
 * <p>{@link #listen} is Fornax4j's live transcription ({@code Transcriber.listen}). Streamed speech joins this
 * interface the same way.
 *
 * <p>Every failure the caller can act on is an {@link EngineException} whose {@link EngineException.Reason} says which;
 * anything else is a bug.
 */
public interface VoiceEngines {

    /** The models that transcribe or speak, loaded or not. */
    List<VoiceModel> models();

    /** What does the work, and its version, such as {@code Fornax4j 0.3.13}; for stats and bench results. */
    default String describe() { return "unknown"; }

    /**
     * What is said in the audio.
     *
     * @param model      a model id from {@link #models()} that transcribes
     * @param samples    mono samples from -1 to 1
     * @param sampleRate their rate; the engine resamples
     * @param language   such as {@code en}, or null to detect it: a hint, given to a model that takes one and left out
     *                   for one that detects the language itself, as clients send one by habit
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
     * @param sampleRate the rate wanted, from 8000 to 48000, or 0 for the model's own: the engine resamples, so the
     *                   audio comes at it
     * @throws EngineException as {@link #transcribe}, and for text the model refuses (blank, or too long) or a rate
     *                         outside 8000 to 48000 other than 0
     */
    Audio speak(String model, String text, String voice, float speed, int sampleRate);

    /**
     * Speaks {@code text}, handing its audio to {@code onChunk} as it is made, in order, on one thread. The future
     * completes after the last chunk; cancelling it stops the speech, and no chunk comes after {@code cancel} returns.
     * Failures complete it exceptionally with an {@link EngineException}. Each chunk comes at {@code sampleRate}, as
     * {@link #speak}'s audio does.
     *
     * <p>An engine that can't stream hands the whole text's audio as one chunk, as Fornax4j's does until it streams
     * speech: correct, only slower to the first sound.
     */
    default CompletableFuture<Void> speakStream(String model, String text, String voice, float speed, int sampleRate,
            Consumer<Audio> onChunk) {
        Delivery delivery = new Delivery();
        Thread.startVirtualThread(() -> {
            try {
                Audio audio = speak(model, text, voice, speed, sampleRate);
                delivery.deliver(() -> onChunk.accept(audio));
                delivery.complete(null);
            } catch (Throwable e) {
                // An Error too (a native library failing to link, say): left uncompleted, a socket would wait forever.
                delivery.completeExceptionally(e);
            }
        });
        return delivery;
    }

    /** A future whose {@code cancel} waits for a chunk being handed over, so none comes after it returns. */
    final class Delivery extends CompletableFuture<Void> {
        /** Hands over a chunk unless cancelled. */
        public synchronized void deliver(Runnable handOver) {
            if (!isDone()) handOver.run();
        }

        @Override
        public synchronized boolean cancel(boolean mayInterruptIfRunning) {
            return super.cancel(mayInterruptIfRunning);
        }
    }

    /**
     * Opens a live transcription; its events go to {@code onEvent}, in order, on one thread of the stream's own. The
     * callback should return quickly, and must not wait for the stream's {@link TranscriptionStream#finish()}, whose
     * future completes on that thread. A {@link ListenEvent.Failed} is the last event.
     *
     * @throws EngineException as {@link #transcribe}, and UNSUPPORTED for a model, or engines, that can't stream
     */
    TranscriptionStream listen(String model, ListenOptions options, Consumer<ListenEvent> onEvent);
}
