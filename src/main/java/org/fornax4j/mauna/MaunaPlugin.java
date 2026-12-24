package org.fornax4j.mauna;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.plugin.Admission;
import org.fornax4j.api.plugin.AudioDecoder;
import org.fornax4j.api.plugin.PluginAuth;
import org.fornax4j.api.plugin.PluginContext;
import org.fornax4j.api.plugin.PluginGuard;
import org.fornax4j.api.plugin.ServerPlugin;
import org.fornax4j.mauna.auth.KeyCheck;
import org.fornax4j.mauna.auth.OriginGuard;
import org.fornax4j.mauna.engine.FornaxVoiceEngines;

/**
 * Mauna inside a Fornax4j server, as its plugin {@code mauna}: it speaks and listens with the server's own models, so
 * nothing loads twice and its work counts against the server's one memory budget. Its listener is its own (Jetty, for
 * the WebSockets the server's listener lacks), bound where the server says ({@code plugin.mauna.listen}, loopback by
 * default), and held to the server's request checks.
 *
 * <p>Its settings are the plugins file's {@code plugin.mauna.KEY} lines, under the names of Mauna's environment
 * variables ({@link #SETTINGS}), read as {@link MaunaConfig#fromEnvironment} reads those. Where it listens isn't one:
 * the server sets that. Nor are the web origins allowed: the server's own ({@code --cors}) are Mauna's. Nor is preloading: the server loads the models it is started with.
 *
 * <p>Keys: the server's, when it has any, each one a master key here, as a key that opens the server opens Mauna;
 * besides them a {@code MAUNA_API_KEY} if one is set, and the per-user keys in Mauna's data folder, as on its own.
 */
public final class MaunaPlugin implements ServerPlugin {

    /** The plugins file's settings Mauna takes, as {@code plugin.mauna.NAME}: its environment variables' names. */
    static final Set<String> SETTINGS = Set.of("MAUNA_API_KEY", "MAUNA_LISTEN_MODEL", "MAUNA_SPEAK_MODEL",
            "MAUNA_SPEAK_VOICE", "MAUNA_DATA_DIR", "MAUNA_MAX_SOCKETS_PER_KEY", "MAUNA_MAX_SOCKETS_MASTER",
            "MAUNA_SPEAK_PRONOUNCE", "MAUNA_SPEAK_SPEED", "MAUNA_WORKING_SOUND", "MAUNA_WORKING_LEVEL", "MAUNA_WORKING_SOUNDS");

    /** The environment variables the default data folder is found from ({@link MaunaConfig#defaultDataDir}). */
    private static final List<String> PLATFORM = List.of("HOME", "XDG_DATA_HOME", "LOCALAPPDATA");

    private volatile Mauna mauna;
    private volatile ServerLog serverLog;
    /** What {@link #start} threw, if it failed: see {@link #startFailure}. */
    private volatile Throwable startFailure;

    @Override
    public String name() { return "mauna"; }

    @Override
    public void start(PluginContext ctx) throws Exception {
        start(ctx, MaunaPlugin::serverHas);
    }

    /** {@link #start}, with whether the server's API has a class asked of {@code hasClass} ({@link #requireServer}). */
    void start(PluginContext ctx, Predicate<String> hasClass) throws Exception {
        serverLog = ServerLog.install(ctx.log());
        try {
            requireServer(hasClass);
            MaunaConfig config = config(ctx.config(), ctx.listenAddress(), System.getenv());
            Fornax fornax = ctx.fornax();
            Standalone.warnIfNoModels(fornax);
            mauna = Mauna.start(config, FornaxVoiceEngines.of(fornax), keys(ctx.auth()), origins(ctx.guard()),
                    decoder(ctx));
        } catch (IOException | RuntimeException | Error e) {
            startFailure = e;
            serverLog.remove();
            throw e;
        }
    }

    /** The oldest Fornax4j server this Mauna runs in, and the Maunas that run in older ones. */
    static final String TOO_OLD = "this Mauna runs in a Fornax4j 0.4.8 server or later, and this server is older: "
            + "update it, or for 0.4.4 to 0.4.7 run Mauna 0.3.0, for 0.4.0 to 0.4.3 Mauna 0.2.0, "
            + "and for 0.3 Mauna 0.1.0";

    /** A class Fornax4j 0.4.8 adds to its API, which Mauna uses: a server without it is older. */
    static final String SINCE_048 = "org.fornax4j.api.RefusedException";

    /**
     * Refuses a Fornax4j server older than 0.4.8 in Mauna's words, before anything that needs 0.4.8's API is loaded,
     * which would fail with a bare {@link NoClassDefFoundError}.
     *
     * @param hasClass whether the server's API has the named class ({@link #serverHas(String)})
     * @throws IllegalStateException in a server before 0.4.8, naming the Mauna that runs there
     */
    static void requireServer(Predicate<String> hasClass) {
        if (!hasClass.test(SINCE_048)) {
            throw new IllegalStateException(TOO_OLD);
        }
    }

    /** Whether the server's API, as Mauna's class loader sees it, has the named class: asked without initialising it. */
    static boolean serverHas(String className) {
        return serverHas(className, MaunaPlugin.class.getClassLoader());
    }

    /**
     * {@link #serverHas(String)}, as {@code loader} sees it. Only a class that isn't there is "no": a
     * {@link LinkageError} (a damaged jar, say) isn't an older server, so it is thrown, to be recorded and logged as it is.
     */
    static boolean serverHas(String className, ClassLoader loader) {
        try {
            Class.forName(className, false, loader);
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    /**
     * The server's audio decoder, for compressed uploads ({@link org.fornax4j.mauna.audio.HostAudio}), asked each time
     * it is needed: a server that can't yet say whether it can decode gives none, and asks again next time. Asked once
     * here too, so a server that can't decode says why in its log as Mauna starts, not at the first upload.
     *
     * @throws IllegalStateException in a Fornax4j server before 0.4.4, which has no decoder for plugins ({@link #TOO_OLD})
     */
    static Supplier<Optional<AudioDecoder>> decoder(PluginContext ctx) {
        try {
            ctx.audioDecoder();
        } catch (NoSuchMethodError | NoClassDefFoundError e) {
            throw new IllegalStateException(TOO_OLD, e);
        }
        return ctx::audioDecoder;
    }

    /**
     * What {@link #start} threw, if it failed, as Mauna threw it: the server wraps it in a failure of its own, naming
     * the plugin, which {@code mauna} unwraps ({@link EmbeddedServer}) to say what to fix in Mauna's words and pick
     * its exit status by it, as on its own, or throw an {@link Error} on as one, with its stack trace. Null if it hasn't
     * failed.
     */
    Throwable startFailure() { return startFailure; }

    @Override
    public URI url() {
        Mauna m = mauna;
        return m == null ? null : URI.create(m.url() + "/");
    }

    @Override
    public void stop() {
        Mauna m = mauna;
        try {
            if (m != null) m.close();
        } finally {
            if (serverLog != null) serverLog.remove();
        }
    }

    /**
     * Mauna's configuration from the plugin's settings: each one as the environment variable of its name would set it,
     * and the address from the server. The data folder's default is found from {@code env}, the server's environment,
     * as Mauna on its own finds it, so the per-user keys made with {@code mauna keys} are the same ones.
     *
     * @throws IllegalArgumentException for a setting Mauna doesn't take here, naming it, or one
     *                                  {@link MaunaConfig#fromEnvironment} refuses
     */
    static MaunaConfig config(Map<String, String> settings, InetSocketAddress listen, Map<String, String> env) {
        for (String key : settings.keySet()) {
            if (key.equals("MAUNA_HOST") || key.equals("MAUNA_PORT"))
                throw new IllegalArgumentException("plugin.mauna." + key + " isn't taken: the server says where "
                        + "Mauna listens, with plugin.mauna.listen = HOST:PORT");
            if (key.equals("MAUNA_ALLOWED_ORIGINS"))
                throw new IllegalArgumentException("plugin.mauna." + key + " isn't taken: the web origins the "
                        + "server allows (--cors) are the ones Mauna allows");
            if (key.equals("MAUNA_PRELOAD"))
                throw new IllegalArgumentException("plugin.mauna." + key + " isn't taken: the models the server "
                        + "loads at start are the ones it is started with (-m)");
            if (!SETTINGS.contains(key))
                throw new IllegalArgumentException("plugin.mauna." + key + " isn't a Mauna setting; they are "
                        + String.join(", ", new TreeSet<>(SETTINGS)));
        }
        Map<String, String> vars = new HashMap<>();
        for (String name : PLATFORM) {
            String v = env.get(name);
            if (v != null) vars.put(name, v);
        }
        vars.putAll(settings);
        vars.put("MAUNA_HOST", listen.getAddress() != null ? listen.getAddress().getHostAddress() : listen.getHostString());
        vars.put("MAUNA_PORT", Integer.toString(listen.getPort()));
        return MaunaConfig.fromEnvironment(vars);
    }

    /** The server's keys, each a master key here; null for a server that takes none, which lets in its callers. */
    static KeyCheck keys(PluginAuth auth) {
        return auth.required() ? KeyCheck.accepting(auth::accepts) : null;
    }

    /**
     * The server's Host, Origin and CORS checks, never the key's: Mauna's callers send theirs as Deepgram's are sent
     * ({@code Token}, {@code Bearer} for a token Mauna minted, or a WebSocket's subprotocol), which Mauna checks
     * itself. A refusal's code is written as Mauna's own are, in capitals ({@code FORBIDDEN}).
     */
    static OriginGuard origins(PluginGuard guard) {
        return (method, host, origin, askedHeaders) -> {
            Admission a = guard.admitOrigin(method, host, origin);
            Admission.Refusal r = a.refusal();
            return new OriginGuard.Admission(r == null ? null
                    : new OriginGuard.Refusal(r.status(), r.code().toUpperCase(Locale.ROOT), r.message()),
                    a.headers(), a.preflight());
        };
    }

    /**
     * Mauna's own log lines, sent to the server's log while the plugin runs. Mauna logs through
     * {@link System.Logger}, which the JDK writes through {@code java.util.logging} unless told otherwise: this takes
     * the lines under {@code org.fornax4j.mauna} there, and keeps them from going on to the JVM's own handlers
     * too. (A server whose JVM sends {@code System.Logger} elsewhere logs them its own way.)
     */
    static final class ServerLog extends Handler {
        /** Held while installed: {@code java.util.logging} keeps loggers by weak reference. */
        private final Logger logger = Logger.getLogger("org.fornax4j.mauna");
        private final System.Logger to;
        private final boolean wasUsingParents;

        private ServerLog(System.Logger to) {
            this.to = to;
            this.wasUsingParents = logger.getUseParentHandlers();
            setFormatter(new SimpleFormatter());
        }

        static ServerLog install(System.Logger to) {
            ServerLog log = new ServerLog(to);
            log.logger.addHandler(log);
            log.logger.setUseParentHandlers(false);
            return log;
        }

        void remove() {
            logger.removeHandler(this);
            logger.setUseParentHandlers(wasUsingParents);
        }

        @Override
        public void publish(LogRecord record) {
            if (!isLoggable(record)) return;
            to.log(level(record.getLevel()), getFormatter().formatMessage(record), record.getThrown());
        }

        static System.Logger.Level level(Level level) {
            int v = level.intValue();
            if (v >= Level.SEVERE.intValue()) return System.Logger.Level.ERROR;
            if (v >= Level.WARNING.intValue()) return System.Logger.Level.WARNING;
            if (v >= Level.INFO.intValue()) return System.Logger.Level.INFO;
            if (v >= Level.FINE.intValue()) return System.Logger.Level.DEBUG;
            return System.Logger.Level.TRACE;
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    }
}
