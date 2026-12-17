package org.fornax4j.mauna;

import org.fornax4j.mauna.keys.KeysCommand;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;

/**
 * Runs Mauna, configured from the environment: Mauna's own variables ({@link MaunaConfig#fromEnvironment}) and
 * Fornax4j's ({@code FORNAX_*}, and the {@code fornax.*} system properties, as {@link Fornax#open()} reads them).
 *
 * <p>Two ways, by where Fornax4j's settings put the models. On this machine, the default, Mauna runs in a Fornax4j
 * server of its own, in this process ({@link EmbeddedServer}), as it would in any, once the models it is set to listen
 * and speak with are downloaded ({@link ConfiguredModels}). Set to a remote Fornax4j server
 * ({@code FORNAX_SERVER}, or a model's own {@code FORNAX_MODEL_<ID>_SERVER}), it runs on its own over
 * {@link Fornax#open()}, which calls that server ({@link Standalone}): a server embedded here would serve this
 * machine's models alone.
 */
public final class Main {

    /** A model's own server, as an environment variable: {@code FORNAX_MODEL_QWEN3_4B_SERVER}. */
    private static final Pattern MODEL_SERVER_ENV = Pattern.compile("FORNAX_MODEL_.+_SERVER");
    /** The same as a system property: {@code fornax.model.qwen3-4b.server}. */
    private static final Pattern MODEL_SERVER_PROPERTY = Pattern.compile("fornax\\.model\\..+\\.server");

    private Main() {}

    /**
     * Starts Mauna ({@link #start}) and serves until the JVM is told to stop (Ctrl-C, SIGTERM), then stops it. A start
     * refused ({@link Refused}) exits with its status, saying why on one line on stderr rather than in a stack trace.
     * With {@code keys} first, it runs {@link KeysCommand} on the data folder instead, starting nothing, and exits with
     * its status.
     */
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("keys")) {
            MaunaConfig config;
            try {
                config = MaunaConfig.fromEnvironment(System.getenv());
            } catch (IllegalArgumentException e) {
                System.err.println("mauna: " + e.getMessage());
                System.exit(2);
                return;
            }
            System.exit(KeysCommand.run(java.util.List.of(args).subList(1, args.length), config.dataDir(), System.out,
                    System.err));
            return;
        }
        Running running;
        try {
            running = start(System.getenv(), properties(), EmbeddedServer::start);
        } catch (Refused e) {
            System.err.println(e.line());
            System.exit(e.status());
            return;
        }
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            running.close();
            stopped.countDown();
        }, "mauna-shutdown"));
        stopped.await();
    }

    /** Mauna, running, as {@link #start} started it. */
    interface Running extends AutoCloseable {
        /** Stops Mauna and what it runs on. */
        @Override
        void close();
    }

    /** How Mauna starts in a Fornax4j server of its own: {@link EmbeddedServer#start(EmbeddedSetup)}, but for tests. */
    @FunctionalInterface
    interface Embedded {
        /** @throws Refused for a start refused before Mauna runs: a download of its models that failed */
        Running start(EmbeddedSetup setup) throws IOException, Refused;
    }

    /**
     * A start refused for a reason the operator must hear: the exit status, 2 for a configuration they must fix, 1 for
     * an address that can't be bound or a download worth trying again as it is, and the reason.
     */
    static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;
        private final int status;

        Refused(int status, String message) {
            super(message);
            this.status = status;
        }

        int status() { return status; }

        /** The one line said on stderr. */
        String line() { return "mauna: " + getMessage(); }
    }

    /**
     * Starts Mauna as {@code env} and {@code properties} (the system properties) say: in a Fornax4j server of its own,
     * through {@code embedded}, unless Fornax4j's settings put a model on a remote server ({@link #remote}); then on
     * its own over {@link Fornax#open}.
     *
     * @throws Refused as {@link #refused} says, having closed whatever it opened, or as {@code embedded} throws it
     */
    static Running start(Map<String, String> env, Map<String, String> properties, Embedded embedded) throws Refused {
        Fornax fornax = null;
        try {
            MaunaConfig config = MaunaConfig.fromEnvironment(env);
            UnaryOperator<String> fornaxSettings = fornaxSettings(env, properties);
            if (!remote(fornaxSettings, env, properties)) return embedded.start(EmbeddedSetup.of(config, env));
            EmbeddedSetup.preload(config, env.get("MAUNA_PRELOAD"));   // checked here too: a remote server loads its own models
            fornax = Fornax.open(FornaxConfig.fromSettings(fornaxSettings));
            Mauna mauna = Standalone.start(config, fornax);
            Fornax opened = fornax;
            return () -> {
                mauna.close();
                opened.close();
            };
        } catch (IOException | RuntimeException e) {
            closeQuietly(fornax);
            Refused r = refused(e);
            if (r == null) throw (RuntimeException) e;   // a bug, with its stack trace: refused takes every IOException
            throw r;
        } catch (Error e) {
            closeQuietly(fornax);
            throw e;
        }
    }

    /**
     * How a failure to start is told to the operator, or null for one that is a bug, thrown on as it is. Exit status 2
     * for what they must fix: a setting refused ({@link IllegalArgumentException}), or a data folder another Mauna is
     * using or a key file this one can't read ({@link IllegalStateException}). Status 1 for an address that can't be
     * bound ({@link IOException}). The reason is the failure's own message, which names what to change.
     */
    static Refused refused(Exception e) {
        if (e instanceof IllegalArgumentException || e instanceof IllegalStateException)
            return new Refused(2, e.getMessage());
        return e instanceof IOException ? new Refused(1, e.getMessage()) : null;
    }

    /**
     * Whether Fornax4j's settings put any model on a remote server: {@code FORNAX_SERVER} ({@code fornax.server}), or
     * a model's own {@code FORNAX_MODEL_<ID>_SERVER} ({@code fornax.model.<id>.server}), as {@link FornaxConfig} reads
     * them, other than {@code local}.
     *
     * @throws IllegalArgumentException for a server setting {@link FornaxConfig} refuses
     */
    static boolean remote(UnaryOperator<String> fornaxSettings, Map<String, String> env, Map<String, String> properties) {
        if (FornaxConfig.fromSettings(fornaxSettings).server() != null) return true;
        return names(env, MODEL_SERVER_ENV) || names(properties, MODEL_SERVER_PROPERTY);
    }

    /** Whether {@code settings} sets a server other than {@code local} under a name {@code pattern} matches. */
    private static boolean names(Map<String, String> settings, Pattern pattern) {
        return settings.entrySet().stream().anyMatch(e -> pattern.matcher(e.getKey()).matches()
                && e.getValue() != null && !e.getValue().isBlank() && !e.getValue().strip().equalsIgnoreCase("local"));
    }

    /** Fornax4j's settings as {@link FornaxConfig#fromEnvironment()} reads them, from these maps rather than the JVM's. */
    static UnaryOperator<String> fornaxSettings(Map<String, String> env, Map<String, String> properties) {
        return name -> name.startsWith("FORNAX_") ? env.get(name) : properties.get(name);
    }

    private static Map<String, String> properties() {
        Map<String, String> properties = new HashMap<>();
        System.getProperties().stringPropertyNames().forEach(n -> properties.put(n, System.getProperty(n)));
        return properties;
    }

    /** Closes what was opened before a failure, so a failure to close can't hide the one that matters. */
    private static void closeQuietly(Fornax fornax) {
        if (fornax == null) return;
        try {
            fornax.close();
        } catch (RuntimeException e) {
            System.err.println("mauna: Fornax4j did not close cleanly: " + e.getMessage());
        }
    }
}
