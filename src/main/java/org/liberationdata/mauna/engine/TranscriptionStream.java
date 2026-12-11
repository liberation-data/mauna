package org.liberationdata.mauna.engine;

import java.util.concurrent.CompletableFuture;

/** One live transcription: audio fed in, {@link ListenEvent}s out to the callback it was opened with. */
public interface TranscriptionStream extends AutoCloseable {

    /** More samples, at the stream's rate. Buffered: never blocks. */
    void feed(float[] samples);

    /**
     * Decodes what's buffered now as a final; completes after the last {@link ListenEvent.Final} it causes, on the
     * callback's thread, so the callback must not wait for it. Fails once the stream has failed.
     */
    CompletableFuture<Void> finish();

    /**
     * Stops it: no event comes after this returns. Safe to call more than once, and from the callback, where it returns
     * at once; from another thread it waits for a callback under way to return.
     */
    @Override
    void close();
}
