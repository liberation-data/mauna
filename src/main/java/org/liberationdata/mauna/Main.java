package org.liberationdata.mauna;

import org.liberationdata.mauna.keys.KeysCommand;
import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import org.liberationdata.fornax.api.Fornax;

/**
 * Runs Mauna on its own, configured from the environment: Mauna's own variables ({@link MaunaConfig#fromEnvironment})
 * and Fornax4j's ({@code FORNAX_*}, as {@link Fornax#open()} reads them).
 */
public final class Main {

    private Main() {}

    /**
     * Opens Fornax4j, starts Mauna over it, and serves until the JVM is told to stop (Ctrl-C, SIGTERM), then stops
     * Mauna and closes Fornax4j, in that order. A configuration the operator must fix exits with status 2, an address
     * that can't be bound with status 1, each with one line on stderr rather than a stack trace. With {@code keys}
     * first, it runs {@link KeysCommand} on the data folder instead, opening neither, and exits with its status.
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
        Fornax fornax = null;
        Mauna mauna;
        try {
            MaunaConfig config = MaunaConfig.fromEnvironment(System.getenv());
            fornax = Fornax.open();
            mauna = Standalone.start(config, fornax);
        } catch (IllegalArgumentException | IllegalStateException e) {
            // IllegalStateException: a key file this Mauna can't read, or a data folder another Mauna is using,
            // which the operator must fix.
            closeQuietly(fornax);
            System.err.println("mauna: " + e.getMessage());
            System.exit(2);
            return;
        } catch (IOException e) {
            closeQuietly(fornax);
            System.err.println("mauna: " + e.getMessage());
            System.exit(1);
            return;
        } catch (RuntimeException | Error e) {
            closeQuietly(fornax);
            throw e;
        }
        Fornax opened = fornax;
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            mauna.close();
            opened.close();
            stopped.countDown();
        }, "mauna-shutdown"));
        stopped.await();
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
