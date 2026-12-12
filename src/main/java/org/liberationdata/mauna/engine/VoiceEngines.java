package org.liberationdata.mauna.engine;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/**
 * The speech engines Mauna serves from: what models there are, whole-clip transcription, and speech. Thread-safe.
 *
 * <p>{@link #listen} is Fornax4j's live transcription ({@code Transcriber.listen}), and {@link #speakStream} its
 * streamed speech ({@code Speaker.speakAsync}).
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
     * Failures complete it exceptionally with an {@link EngineException}; an exception {@code onChunk} throws, with that
     * exception as it is, and stops the speech. Each chunk comes at {@code sampleRate}, as {@link #speak}'s audio does.
     *
     * <p>By default the whole text's audio comes as one chunk, for an engine that can't stream: correct, only slower to
     * the first sound.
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

    /**
     * A future whose {@code cancel} waits for a chunk being handed over, so none comes after it returns; and then
     * cancels the engine's own call ({@link #cancels}), outside its lock: that call's cancel may wait for a chunk the
     * engine is giving, which waits for this lock.
     */
    final class Delivery extends CompletableFuture<Void> {
        private volatile Future<?> call;

        /** Hands over a chunk unless cancelled. */
        public synchronized void deliver(Runnable handOver) {
            if (!isDone()) handOver.run();
        }

        /**
         * Makes cancelling this cancel {@code call} too, the engine's call that hands this its chunks; at once if this
         * is cancelled already.
         */
        public void cancels(Future<?> call) {
            this.call = call;
            if (isCancelled()) call.cancel(true);
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            boolean cancelled;
            synchronized (this) {
                cancelled = super.cancel(mayInterruptIfRunning);
            }
            // Outside the lock: an engine's cancel may wait for its callback, which may be waiting for the lock.
            Future<?> c = call;
            if (cancelled && c != null) c.cancel(mayInterruptIfRunning);
            return cancelled;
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
