package org.liberationdata.mauna.engine;

import java.util.concurrent.CompletableFuture;

/** One live transcription: audio fed in, {@link ListenEvent}s out to the callback it was opened with. */
public interface TranscriptionStream extends AutoCloseable {

    /** More samples, at the stream's rate. Buffered: never blocks. */
    void feed(float[] samples);

    /** Decodes what's buffered now as a final; completes after the last {@link ListenEvent.Final} it causes. */
    CompletableFuture<Void> finish();

    /** Stops it: no event comes after this returns. Safe to call more than once. */
    @Override
    void close();
}
