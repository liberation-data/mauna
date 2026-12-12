package org.liberationdata.mauna;

import java.io.IOException;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.mauna.engine.FornaxVoiceEngines;

/**
 * Mauna on its own: its engines are a {@link Fornax} it opened itself, rather than the one a Fornax4j server gives its
 * plugins. {@code mauna} runs it so over a remote Fornax4j server ({@code FORNAX_SERVER}), which a server embedded in
 * {@code mauna} ({@link EmbeddedServer}) couldn't serve from: it serves this machine's models alone.
 */
final class Standalone {

    private static final System.Logger LOG = System.getLogger(Standalone.class.getName());

    private Standalone() {}

    /**
     * Starts Mauna over {@code fornax}, which stays the caller's to close once Mauna is closed. A Fornax with no model
     * that transcribes, or none that speaks, is said in the log rather than refused: the models may be on a Fornax4j
     * server that isn't up yet, and the requests that need them say so too.
     *
     * @throws IllegalArgumentException as {@link Mauna#start}
     * @throws IOException as {@link Mauna#start}
     */
    static Mauna start(MaunaConfig config, Fornax fornax) throws IOException {
        warnIfNoModels(fornax);
        return Mauna.start(config, FornaxVoiceEngines.of(fornax));
    }

    /**
     * Says in the log if {@code fornax} has no model that transcribes, or none that speaks: here, and for the
     * {@link MaunaPlugin}, whose server's models are listed the same way.
     */
    static void warnIfNoModels(Fornax fornax) {
        warnIfNone(fornax, Capability.TRANSCRIPTION, "transcribes");
        warnIfNone(fornax, Capability.SPEECH, "speaks");
    }

    private static void warnIfNone(Fornax fornax, Capability capability, String does) {
        try {
            if (fornax.models(capability).isEmpty()) {
                LOG.log(System.Logger.Level.WARNING, "Fornax4j has no model that {0}, so requests that need one "
                        + "will be refused (see fornax pull)", does);
            }
        } catch (RuntimeException e) {
            // A Fornax4j server that can't be reached yet: the first request will say why.
            LOG.log(System.Logger.Level.WARNING, "Fornax4j''s models couldn''t be listed: {0}", e.getMessage());
        }
    }
}
