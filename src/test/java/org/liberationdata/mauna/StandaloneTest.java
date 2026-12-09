package org.liberationdata.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.FornaxConfig;
import org.liberationdata.mauna.engine.FornaxVoiceEngines;

class StandaloneTest {

    @Test
    void startsOverAFornaxWithNoEnginesAndServes() throws Exception {
        // Only fornax-api is on the test classpath: no engine, no model. Mauna still starts, and says so in the log.
        try (Fornax fornax = Fornax.open(FornaxConfig.local());
             Mauna mauna = Standalone.start(new MaunaConfig("127.0.0.1", 0, null), fornax)) {
            assertInstanceOf(FornaxVoiceEngines.class, mauna.engines());
            assertEquals(List.of(), mauna.engines().models());
            HttpResponse<String> r = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(mauna.url() + "/health")).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode());
        }
    }

    /** The warnings Standalone logs while {@code body} runs, as the formatted messages. */
    private static List<String> warningsDuring(Runnable body) {
        Logger logger = Logger.getLogger(Standalone.class.getName());
        List<String> messages = new ArrayList<>();
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) {
                if (record.getLevel() == Level.WARNING) messages.add(new java.util.logging.SimpleFormatter().formatMessage(record));
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(handler);
        try {
            body.run();
        } finally {
            logger.removeHandler(handler);
        }
        return messages;
    }

    @Test
    void saysSoInTheLogWhenNothingTranscribesOrSpeaks() throws Exception {
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            List<String> warnings = warningsDuring(() -> {
                try {
                    Standalone.start(new MaunaConfig("127.0.0.1", 0, null), fornax).close();
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            assertEquals(2, warnings.size(), warnings.toString());
            assertTrue(warnings.get(0).contains("transcribes"), warnings.get(0));
            assertTrue(warnings.get(1).contains("speaks"), warnings.get(1));
        }
    }
}
