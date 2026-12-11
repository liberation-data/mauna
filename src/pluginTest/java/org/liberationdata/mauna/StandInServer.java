package org.liberationdata.mauna;

import java.util.Set;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Speaker;
import org.liberationdata.fornax.api.Speech;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.fornax.server.FornaxServer;

/**
 * A Fornax4j server on stand-in models ({@link FornaxServer.Builder#standIn}), so the plugin runs in a real server with
 * no GPU and no natives: a speech model {@code kokoro} that speaks a tenth of a second of silence at 24 kHz, and a
 * transcription model {@code whisper} that hears "Hello from the server.". Nothing else of the server is stood in for:
 * its plugins file, jar pinning, class loader, guard, keys and {@code /health} are the real ones.
 */
final class StandInServer {

    /** Spoken at 24 kHz: 0.1 s. */
    static final int SPOKEN_SAMPLES = 2400;
    static final String HEARD = "Hello from the server.";

    private StandInServer() {}

    /** {@code builder} on the stand-in models. */
    static FornaxServer.Builder on(FornaxServer.Builder builder) {
        return builder.standIn(new Speaker() {
                    @Override public String id() { return "kokoro"; }
                    @Override public Set<Capability> capabilities() { return Set.of(Capability.SPEECH); }
                    @Override public Speech speak(String text, String voice, float speed) {
                        return new Speech(new float[SPOKEN_SAMPLES], 24000);
                    }
                })
                .standIn(new Transcriber() {
                    @Override public String id() { return "whisper"; }
                    @Override public Set<Capability> capabilities() { return Set.of(Capability.TRANSCRIPTION); }
                    @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
                        return new Transcription(HEARD, "en");
                    }
                });
    }
}
