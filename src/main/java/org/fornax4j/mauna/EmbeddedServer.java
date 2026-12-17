package org.fornax4j.mauna;

import java.io.IOException;
import java.util.function.UnaryOperator;
import org.fornax4j.server.FornaxServer;

/**
 * Mauna in one process with its models: a Fornax4j server embedded in {@code mauna}, with Mauna as its plugin
 * ({@link MaunaPlugin}), given to it as the app's own code rather than from a jar. Mauna then runs as it does in any
 * Fornax4j server, on the server's model pool and memory budget, and the server's own API is there beside it.
 *
 * <p>The server's own listener is on {@code 127.0.0.1}, on a free port, so it never takes the port of a
 * {@code fornax server} the user runs, and is said in the log. Its API is as a {@code fornax server}'s, with the same
 * key: open to any program on this machine without {@code MAUNA_API_KEY}, so it downloads no model a request names,
 * as a {@code fornax server} doesn't. Mauna's own models are downloaded before it is made instead
 * ({@link ConfiguredModels}). Fornax4j's own {@code FORNAX_*} and {@code HF_*} variables are read by its engines in
 * this JVM, as anywhere.
 *
 * <p>The models Mauna listens and speaks with ({@link EmbeddedSetup#preload}) are loaded as the server starts, before
 * Mauna listens, unless {@code MAUNA_PRELOAD} is {@code off}: so "listening" in the log means ready, and a model that
 * can't load stops the start, saying why.
 */
final class EmbeddedServer implements Main.Running {

    private static final System.Logger LOG = System.getLogger(EmbeddedServer.class.getName());

    private final FornaxServer server;

    private EmbeddedServer(FornaxServer server) { this.server = server; }

    /**
     * What {@code mauna} runs: Mauna's configured models downloaded where need be ({@link ConfiguredModels}), then
     * {@link #start(EmbeddedSetup, UnaryOperator)} with the server's own engines.
     *
     * @throws Main.Refused for a download that fails, as {@link ConfiguredModels#pull} says, before any server is made
     */
    static Main.Running start(EmbeddedSetup setup) throws IOException, Main.Refused {
        ConfiguredModels.pull(setup, ConfiguredModels.Hub::standard);
        return start(setup, UnaryOperator.identity());
    }

    /**
     * Makes and starts the server, with Mauna as its plugin as {@code setup} says, and serves until closed.
     *
     * @param builder the server's builder, changed before it is built: for tests, which give it stand-in models. Left
     *                as it is, downloads are off, as for a {@code fornax server}
     * @throws IOException as {@link Mauna#start} throws it, for an address Mauna can't bind, or as the server does
     *                     for its own
     * @throws IllegalArgumentException as {@link Mauna#start} throws it, for a setting it refuses, or as the server
     *                     does for its own
     * @throws IllegalStateException as {@link Mauna#start} throws it, for a data folder another Mauna is using or a
     *                     key file it can't read
     * @throws Error       as Mauna's start throws it: a bug, or a broken library, never a setting to fix
     */
    static EmbeddedServer start(EmbeddedSetup setup, UnaryOperator<FornaxServer.Builder> builder) throws IOException {
        MaunaPlugin plugin = new MaunaPlugin();
        FornaxServer.Builder b = FornaxServer.builder().host("127.0.0.1").port(0).apiKey(setup.apiKey())
                .plugin(plugin, setup.listen(), setup.settings());
        setup.corsOrigins().forEach(b::corsOrigin);
        // loaded before Mauna starts listening, so the first caller doesn't wait for a load (#41); the server logs each
        setup.preload().forEach(b::model);
        FornaxServer server = builder.apply(b).build();
        LOG.log(System.Logger.Level.INFO, "Fornax4j''s own API, beside Mauna: {0}", server.url());
        try {
            server.start();
        } catch (IllegalStateException e) {
            // The server wraps what Mauna threw in its own failure, naming the plugin; Mauna's own says what to fix,
            // and its type the exit status, as on its own. The server is closed already.
            switch (plugin.startFailure()) {
                case IOException io -> throw io;
                case RuntimeException r -> throw r;
                case Error err -> throw err;
                case null, default -> throw e;
            }
        }
        return new EmbeddedServer(server);
    }

    /** The server's own API's base URL ({@code http://127.0.0.1:PORT/v1}). */
    String url() { return server.url(); }

    /** The server's own port. */
    int port() { return server.port(); }

    /** Stops Mauna, then the server, unloading its models. */
    @Override
    public void close() { server.close(); }
}
