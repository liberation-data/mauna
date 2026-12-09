package org.liberationdata.mauna;

import java.io.IOException;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.mauna.engine.FornaxVoiceEngines;

/**
 * Mauna on its own: its engines are a {@link Fornax} it opened itself, rather than the one a Fornax4j server gives its
 * plugins.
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
        warnIfNone(fornax, Capability.TRANSCRIPTION, "transcribes");
        warnIfNone(fornax, Capability.SPEECH, "speaks");
        return Mauna.start(config, FornaxVoiceEngines.of(fornax));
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
