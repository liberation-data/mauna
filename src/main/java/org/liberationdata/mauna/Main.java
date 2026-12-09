package org.liberationdata.mauna;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;

/** Runs Mauna on its own, configured from the environment ({@link MaunaConfig#fromEnvironment}). */
public final class Main {

    private Main() {}

    /**
     * Starts Mauna and serves until the JVM is told to stop (Ctrl-C, SIGTERM), then stops it cleanly. A configuration
     * the operator must fix exits with status 2, an address that can't be bound with status 1, each with one line on
     * stderr rather than a stack trace.
     */
    public static void main(String[] args) throws Exception {
        MaunaConfig config;
        Mauna mauna;
        try {
            config = MaunaConfig.fromEnvironment(System.getenv());
            mauna = Mauna.start(config);
        } catch (IllegalArgumentException e) {
            System.err.println("mauna: " + e.getMessage());
            System.exit(2);
            return;
        } catch (IOException e) {
            System.err.println("mauna: " + e.getMessage());
            System.exit(1);
            return;
        }
        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            mauna.close();
            stopped.countDown();
        }, "mauna-shutdown"));
        stopped.await();
    }
}
