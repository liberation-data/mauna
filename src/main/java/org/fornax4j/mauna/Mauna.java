package org.fornax4j.mauna;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.InstantSource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.Fields;
import org.eclipse.jetty.util.thread.VirtualThreadPool;
import org.eclipse.jetty.websocket.server.ServerWebSocketContainer;
import org.fornax4j.api.plugin.AudioDecoder;
import org.fornax4j.mauna.audio.AudioReader;
import org.fornax4j.mauna.audio.HostAudio;
import org.fornax4j.mauna.auth.Access;
import org.fornax4j.mauna.auth.AccessTokens;
import org.fornax4j.mauna.auth.Authenticator;
import org.fornax4j.mauna.auth.Credential;
import org.fornax4j.mauna.auth.KeyCheck;
import org.fornax4j.mauna.auth.LocalOriginGuard;
import org.fornax4j.mauna.auth.OriginGuard;
import org.fornax4j.mauna.auth.Principal;
import org.fornax4j.mauna.auth.Scope;
import org.fornax4j.mauna.engine.PronouncingEngines;
import org.fornax4j.mauna.engine.VoiceEngines;
import org.fornax4j.mauna.http.Reply;
import org.fornax4j.mauna.engine.EngineException;
import org.fornax4j.mauna.engine.VoiceModel;
import org.fornax4j.mauna.listen.ListenSession;
import org.fornax4j.mauna.listen.ModelChoice;
import org.fornax4j.mauna.listen.ModelInfo;
import org.fornax4j.mauna.listen.Prerecorded;
import org.fornax4j.mauna.listen.StreamParams;
import org.fornax4j.mauna.data.DataFile;
import org.fornax4j.mauna.data.FolderLock;
import org.fornax4j.mauna.keys.KeyRoutes;
import org.fornax4j.mauna.keys.KeyStore;
import org.fornax4j.mauna.realtime.RealtimeSession;
import org.fornax4j.mauna.socket.Conversations;
import org.fornax4j.mauna.socket.Connections;
import org.fornax4j.mauna.socket.Protocol;
import org.fornax4j.mauna.socket.RefusalLog;
import org.fornax4j.mauna.socket.Sink;
import org.fornax4j.mauna.socket.SocketLimit;
import org.fornax4j.mauna.speak.SpeakParams;
import org.fornax4j.mauna.speak.SpeakSession;
import org.fornax4j.mauna.speak.SpeechRequest;
import org.fornax4j.mauna.speak.WorkingSounds;
import org.fornax4j.mauna.usage.Usage;
import org.fornax4j.mauna.stats.Stats;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Mauna's HTTP and WebSocket server: one Jetty listener, each request on its own virtual thread.
 *
 * <p>It binds to loopback unless configured otherwise, and refuses to start on any other address without a master
 * key: a voice server open to the network with no key would let anyone use the GPU and hear nothing of it.
 */
public final class Mauna implements AutoCloseable {

    private static final System.Logger LOG = System.getLogger(Mauna.class.getName());

    private final Server server;
    private final ServerConnector connector;
    private final VoiceEngines engines;
    private final Ticker watcher;
    private final Usage usage;
    /** Its hold on the data folder, or null for none. */
    private final FolderLock folder;

    private Mauna(Server server, ServerConnector connector, VoiceEngines engines, Ticker watcher, Usage usage,
            FolderLock folder) {
        this.server = server;
        this.connector = connector;
        this.engines = engines;
        this.watcher = watcher;
        this.usage = usage;
        this.folder = folder;
    }

    /** How often usage counted in memory is added to the usage file. */
    static final Duration USAGE_FLUSH = Duration.ofMinutes(1);

    /** How often the key file is checked for changes made elsewhere, and keys for expiry. */
    static final Duration KEY_CHECK = Duration.ofSeconds(1);

    /**
     * Watches the key file, so a key revoked by {@code mauna keys revoke}, or one that expires, shuts its sockets
     * within {@link #KEY_CHECK}, not when its holder hangs up. A file gone bad is logged and the keys last read kept:
     * dropping them would open a keyed Mauna to anyone. On the same tick, asks again of each socket whose caller was
     * let in by something else that can stop ({@link Access#stillValid}) whether it still does, shutting those it
     * doesn't (a Fornax4j server's key revoked in its keys file, or the token minted with one). Adds usage to its file
     * every {@link #USAGE_FLUSH} too.
     *
     * @param store the key file, or null for none (no data folder), nor usage then
     */
    private static Ticker watch(KeyStore store, Connections connections, Usage usage) {
        long flushEvery = USAGE_FLUSH.toMillis() / KEY_CHECK.toMillis();
        long[] tick = {0};
        return new Ticker("mauna-keys", KEY_CHECK, () -> {
            if (store != null) {
                try {
                    connections.close(store.refresh());
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.ERROR, "couldn't check the key file", e);
                }
            }
            connections.recheck();
            if (usage != null && ++tick[0] % flushEvery == 0) usage.flush();
        });
    }

    /**
     * A thread that does {@code work} every {@code every} until stopped. Stopped by a latch, not an interrupt: an
     * interrupt fails a file write under way ({@code ClosedByInterruptException}), so a usage flush as Mauna stops
     * would log a spurious error, and close's own flush would race it.
     */
    static final class Ticker {
        /** How long {@link #stop} waits for a tick under way: a flush takes far less. */
        static final Duration STOP_WAIT = Duration.ofSeconds(5);

        private final CountDownLatch stopped = new CountDownLatch(1);
        private final Thread thread;

        Ticker(String name, Duration every, Runnable work) {
            thread = Thread.ofVirtual().name(name).start(() -> {
                try {
                    while (!stopped.await(every.toNanos(), TimeUnit.NANOSECONDS)) work.run();
                } catch (InterruptedException e) {
                    // Nothing here interrupts it, but a thread interrupted should end.
                }
            });
        }

        /** Stops it, waiting up to {@link #STOP_WAIT} for a tick under way to finish. Safe to call more than once. */
        void stop() {
            stopped.countDown();
            try {
                thread.join(STOP_WAIT);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Binds and starts serving from {@code engines}, guarded by the master key and the Host and Origin rules in
     * {@code config}. One Mauna per data folder at a time: see {@link #start(MaunaConfig, VoiceEngines, KeyCheck,
     * OriginGuard)}.
     *
     * @throws IllegalArgumentException for a host that doesn't resolve, or a non-loopback host with no master key
     * @throws IllegalStateException    if another Mauna is using the data folder, or its key file can't be read
     * @throws IOException if the address can't be bound (a port in use, say)
     */
    public static Mauna start(MaunaConfig config, VoiceEngines engines) throws IOException {
        return start(config, engines, null, null);
    }

    /**
     * Binds and starts serving, with keys and a guard from whoever runs Mauna: a Fornax4j server passes its own, so a
     * key that opens the server opens Mauna. Nothing past here depends on which started it.
     *
     * <p>One Mauna per data folder at a time, in this process or any other: Mauna standalone and as a plugin share a
     * default folder, and two serving one set of keys and usage would each report only part of it. It holds the folder
     * until {@link #close}; a second refuses to start. The {@code mauna keys} command may still change keys meanwhile.
     *
     * @param keys  who holds a key besides {@code config}'s master key, which is never dropped: both are taken. Null for
     *              that key alone; with neither, loopback only
     * @param guard the Host and Origin rules, or null for Mauna's own ({@link LocalOriginGuard}) from {@code config}
     * @throws IllegalArgumentException for a host that doesn't resolve, or a non-loopback host with no keys
     * @throws IllegalStateException    if another Mauna is using the data folder, or its key file can't be read
     * @throws IOException if the address can't be bound (a port in use, say)
     */
    public static Mauna start(MaunaConfig config, VoiceEngines engines, KeyCheck keys, OriginGuard guard)
            throws IOException {
        return start(config, engines, keys, guard, Optional::empty);
    }

    /**
     * As {@link #start(MaunaConfig, VoiceEngines, KeyCheck, OriginGuard)}, with the decoder of the Fornax4j server
     * Mauna runs in, for compressed audio ({@link HostAudio}).
     *
     * @param decoder the server's decoder, asked each time it is needed: a server that can't yet say whether it decodes
     *                gives none, and may give one later
     */
    public static Mauna start(MaunaConfig config, VoiceEngines engines, KeyCheck keys, OriginGuard guard,
            Supplier<Optional<AudioDecoder>> decoder) throws IOException {
        java.util.Objects.requireNonNull(engines, "engines");
        java.util.Objects.requireNonNull(decoder, "decoder");
        if (config.masterKey() != null) {
            KeyCheck master = KeyCheck.master(config.masterKey());
            keys = keys == null ? master : keys.or(master);
        }
        InetAddress address = resolve(config.host());
        FolderLock folder = config.dataDir() == null ? null : FolderLock.take(config.dataDir());
        try {
            return start(config, engines, keys, guard, decoder, address, folder);
        } catch (IOException | RuntimeException | Error e) {
            if (folder != null) folder.close();   // free for the next try, once the operator has fixed what failed
            throw e;
        }
    }

    /** {@link #start(MaunaConfig, VoiceEngines, KeyCheck, OriginGuard, Supplier)} once the data folder, if any, is held. */
    private static Mauna start(MaunaConfig config, VoiceEngines engines, KeyCheck keys, OriginGuard guard,
            Supplier<Optional<AudioDecoder>> decoder, InetAddress address, FolderLock folder) throws IOException {
        KeyStore store = config.dataDir() == null ? null : new KeyStore(config.dataDir(), InstantSource.system());
        if (!address.isLoopbackAddress() && keys == null && (store == null || !store.inUse())) {
            throw new IllegalArgumentException("Mauna binds to " + config.host() + ", which isn't a loopback address, "
                    + "so it needs a key: a master key (MAUNA_API_KEY), or per-user keys (mauna keys create). "
                    + "Without one, anyone who can reach it could use it");
        }
        Connections connections = store == null ? Connections.none() : new Connections(store::live);
        // Without a data folder there is nowhere to keep it and no route to report it: not counted.
        Usage usage = config.dataDir() == null ? null
                : new Usage(new DataFile(config.dataDir().resolve("usage.json")), java.time.Clock.systemUTC());
        VirtualThreadPool threads = new VirtualThreadPool();
        threads.setName("mauna");
        Server server = new Server(threads);
        ServerConnector connector = new ServerConnector(server);
        connector.setHost(address.getHostAddress());
        connector.setPort(config.port());
        server.addConnector(connector);
        OriginGuard origins = guard != null ? guard
                : new LocalOriginGuard(address.isLoopbackAddress(), connector::getLocalPort, config.allowedOrigins());
        ServerWebSocketContainer sockets = ServerWebSocketContainer.ensure(server);
        // Jetty's default for a socket that sets no idle limit of its own. Each of Mauna's sets one once open
        // (LISTEN_IDLE, REALTIME_IDLE, SPEAK_IDLE); the handshake before that runs under the connector's own idle timeout.
        sockets.setIdleTimeout(Duration.ofSeconds(15));
        sockets.setMaxBinaryMessageSize(1 << 20);
        sockets.setMaxTextMessageSize(64 << 10);   // /v1/realtime and /v1/speak raise their own: maxText
        server.setHandler(new Routes(config, engines, new Authenticator(keys, new AccessTokens(InstantSource.system()),
                store), origins, sockets, store, connections, usage, decoder));
        server.setStopAtShutdown(false);
        try {
            server.start();
        } catch (IOException e) {
            stopQuietly(server);
            throw e;
        } catch (Exception e) {
            stopQuietly(server);
            throw new IOException("Mauna could not start on " + config.host() + ":" + config.port() + ": " + e.getMessage(), e);
        }
        Mauna mauna = new Mauna(server, connector, engines,
                store == null && keys == null ? null : watch(store, connections, usage), usage, folder);
        LOG.log(System.Logger.Level.INFO, "Mauna {0} listening on {1}", version(), mauna.url());
        return mauna;
    }

    /** The engines it serves from. */
    public VoiceEngines engines() { return engines; }

    /** The port it listens on: the configured one, or the one picked for port 0. */
    public int port() { return connector.getLocalPort(); }

    /** Its base URL, such as {@code http://127.0.0.1:54155}. */
    public String url() {
        String host = connector.getHost();
        return "http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + port();
    }

    /** Stops serving. Safe to call more than once. */
    @Override
    public void close() {
        if (watcher != null) watcher.stop();   // first, so no flush of its own runs beside close's
        stopQuietly(server);
        if (usage != null) usage.close();   // after the server, so nothing counted while it stops is lost
        if (folder != null) folder.close();   // last, once nothing more is written there
    }

    /**
     * The address {@code host} names, as Mauna binds it: also where {@code mauna} has its embedded Fornax4j server bind
     * Mauna ({@link EmbeddedSetup}), so the two agree on what is loopback.
     *
     * @throws IllegalArgumentException for a host that doesn't resolve
     */
    static InetAddress resolve(String host) {
        try {
            return InetAddress.getByName(host);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("Mauna can't bind to " + host + ": no such address", e);
        }
    }

    private static void stopQuietly(Server server) {
        try {
            server.stop();
        } catch (Exception e) {
            LOG.log(System.Logger.Level.WARNING, "Mauna did not stop cleanly", e);
        }
    }

    /** A backstop past a listen session's own idle close, at 10 s with Deepgram's 1011 (ListenSession.IDLE). */
    static final Duration LISTEN_IDLE = Duration.ofSeconds(15);
    /**
     * A backstop past a realtime session's own idle close ({@link RealtimeSession#IDLE}), which also holds a socket
     * that hasn't started transcribing: an OpenAI client may open its session well before its user first speaks.
     */
    static final Duration REALTIME_IDLE = RealtimeSession.IDLE.plusSeconds(5);
    /**
     * The longest text message {@code /v1/realtime} takes: an {@code input_audio_buffer.append} of 2 MiB of base64 (1.5
     * MiB of audio: about 32 s of PCM at 24 kHz, or 196 s of G.711 at 8 kHz), with room for the JSON around it. A
     * larger one is refused as Jetty refuses any message over the limit: the socket closes with 1009. OpenAI allows 15
     * MiB of audio in one, but taking a message costs several transient copies of it (the frames, the string, the
     * JSON, the decoded bytes, the samples), held per socket at once, times a key's sockets: 15 MiB measured at about
     * 150 MiB a message, over 1 GiB for a key's default 8 sockets and about 10 GiB for the master key's 64. Live
     * clients send a fraction of a second per event. Other sockets keep the server's 64 KiB: their audio comes as
     * binary, and their text is control messages.
     */
    static final long REALTIME_MAX_TEXT = (2L << 20) + (4 << 10);
    /**
     * How long a speak socket may sit with no traffic. A voice agent opens one before its reply is written and may
     * wait on a slow LLM. Deepgram held an idle one open for 20 minutes without a word (recorded 2026-12-10), so Mauna
     * keeps one that long too.
     */
    static final Duration SPEAK_IDLE = Duration.ofMinutes(20);
    /**
     * How long a socket may make no progress writing audio: a client that stops reading mid-utterance holds that
     * utterance in memory, so it gets the old 15 s rather than an idle socket's 20 minutes.
     */
    static final Duration SPEAK_WRITE_STALL = Duration.ofSeconds(15);

    /**
     * The routes: {@code GET /health}, {@code POST /v1/auth/grant} for a short-lived token (and
     * {@code POST /v1/realtime/client_secrets}, the same in OpenAI's shape), {@code POST /v1/listen}
     * for a whole recording, {@code GET /v1/models} for the models and voices here, {@code GET /v1/stats} for recent
     * timings, and Deepgram's key routes under {@code /v1/projects} ({@link KeyRoutes}); the last two for the master
     * key, an {@code admin} key, or anyone on a keyless loopback Mauna, never a token, but for the list of projects,
     * which any valid key or token gets, as it gets the models. Every
     * request passes the Host and Origin guard first; {@code /v1} ones then need a credential, when Mauna has keys,
     * and the scope for what they ask. Not {@code NonBlocking}: transcription blocks, and each request has a virtual
     * thread of its own to block on.
     */
    private static final class Routes extends Handler.Abstract {

        /** The largest body read: an hour of 16 kHz linear16 is 115 MB. Deepgram's own limit is 2 GB. */
        static final int MAX_BODY_BYTES = 256 << 20;

        /** A grant request's body: {@code {"ttl_seconds": 60}} at most. */
        static final int MAX_GRANT_BYTES = 4096;

        /**
         * A key request's body: room for the longest comment and every tag {@link KeyRoutes} allows, even with each
         * character escaped in JSON's six bytes, which the grant's cap isn't.
         */
        static final int MAX_KEY_BYTES = 16 << 10;
        /** The most a {@code POST /v1/speak} body holds: its text is at most 2000 characters, as JSON. */
        static final int MAX_SPEECH_BYTES = 64 << 10;

        private final Stats stats = new Stats();
        private final VoiceEngines engines;
        private final Prerecorded prerecorded;
        private final SpeechRequest speech;
        private final Authenticator auth;
        private final OriginGuard guard;

        private final ServerWebSocketContainer sockets;
        private final String listenModel;
        private final String speakModel;
        private final String speakVoice;
        private final KeyRoutes keyRoutes;
        private final Connections connections;
        private final SocketLimit limit;
        /** The sockets an app joined in conversations ({@code conversation=<id>}). */
        private final Conversations conversations = new Conversations();
        private final RefusalLog refusals = new RefusalLog();
        private final Usage usage;
        private final WorkingSounds workingSounds;
        /** The speed for a speak client that asks none, or 0 for the model's own pace. */
        private final float speakSpeed;
        /** Reads the working sounds a speak socket's client adds, as {@code POST /v1/listen} reads its audio. */
        private final AudioReader reader;

        Routes(MaunaConfig config, VoiceEngines engines, Authenticator auth, OriginGuard guard,
                ServerWebSocketContainer sockets, KeyStore store, Connections connections, Usage usage,
                Supplier<Optional<AudioDecoder>> decoder) {
            this.sockets = sockets;
            this.usage = usage;
            this.keyRoutes = store == null ? null : new KeyRoutes(store, connections::close, usage);
            this.connections = connections;
            this.limit = new SocketLimit(config.maxSocketsPerKey(), config.maxSocketsMaster());
            this.listenModel = config.listenModel();
            this.speakModel = config.speakModel();
            this.speakVoice = config.speakVoice();
            // speech says words as the config spells them (mauna#27); Mauna.engines() stays the engines it was given
            engines = PronouncingEngines.of(engines, config.pronunciations());
            this.engines = engines;
            HostAudio host = new HostAudio(decoder, MAX_BODY_BYTES);
            this.prerecorded = new Prerecorded(engines, config.listenModel(), InstantSource.system(), stats, host);
            this.reader = new AudioReader(host);
            this.workingSounds = config.workingSounds();
            this.speakSpeed = config.speakSpeed();
            this.speech = new SpeechRequest(engines, config.speakModel(), config.speakVoice(), config.speakSpeed(),
                    stats);
            this.auth = auth;
            this.guard = guard;
        }

        @Override
        public boolean handle(Request request, Response response, Callback callback) throws Exception {
            String path = Request.getPathInContext(request);
            String method = request.getMethod();
            HttpFields headers = request.getHeaders();
            OriginGuard.Admission admission = guard.admitOrigin(method, headers.get(HttpHeader.HOST),
                    headers.get(HttpHeader.ORIGIN), headers.get(HttpHeader.ACCESS_CONTROL_REQUEST_HEADERS));
            admission.cors().forEach(response.getHeaders()::put);
            if (admission.refusal() != null) {
                OriginGuard.Refusal r = admission.refusal();
                return send(response, callback, Reply.error(r.status(), r.code(), r.message()));
            }
            if (admission.preflight()) {
                response.setStatus(HttpStatus.NO_CONTENT_204);
                callback.succeeded();
                return true;
            }
            if (path.equals("/health")) {
                if (!method.equals("GET") && !method.equals("HEAD")) return notAllowed(response, callback, "GET, HEAD");
                return send(response, callback, new Reply(HttpStatus.OK_200,
                        "{\"status\":\"ok\",\"version\":\"" + version() + "\"}"));
            }
            Access access = null;
            Principal caller = null;
            if (path.startsWith("/v1/")) {
                Optional<Access> who = auth.authenticate(credential(request, path));
                if (who.isEmpty()) return send(response, callback, Reply.error(401, "INVALID_AUTH", "Invalid credentials."));
                access = who.get();
                caller = access.principal();
            }
            if (path.equals("/v1/stats")) {
                if (!method.equals("GET") && !method.equals("HEAD")) return notAllowed(response, callback, "GET, HEAD");
                if (!caller.may(Scope.ADMIN)) return send(response, callback, forbidden());
                ObjectNode snapshot = stats.snapshot();
                snapshot.put("mauna", version());
                snapshot.put("engine", engines.describe());
                return send(response, callback, Reply.ok(snapshot));
            }
            if (path.equals("/v1/auth/grant")) {
                if (!method.equals("POST")) return notAllowed(response, callback, "POST");
                return send(response, callback, grant(request, access));
            }
            if (path.equals("/v1/realtime/client_secrets")) {
                if (!method.equals("POST")) return notAllowed(response, callback, "POST");
                return send(response, callback, clientSecret(request, access));
            }
            if (opensSocket(request, path)) {
                boolean speak = path.equals("/v1/speak");
                if (!caller.may(speak ? Scope.SPEAK : Scope.LISTEN)) return send(response, callback, forbidden());
                return switch (path) {
                    case "/v1/listen" -> listenSocket(request, response, callback, access);
                    case "/v1/realtime" -> realtimeSocket(request, response, callback, access);
                    default -> speakSocket(request, response, callback, access);
                };
            }
            if (path.equals("/v1/realtime"))
                return send(response, callback, Reply.error(HttpStatus.UPGRADE_REQUIRED_426, "Upgrade Required",
                        "/v1/realtime is a WebSocket: open it with GET and an upgrade"));
            if (LISTINGS.contains(path) && (method.equals("GET") || method.equals("HEAD"))) {
                // Any valid key may list, as on Deepgram: clients check a key this way, and find what to ask for.
                if (path.equals("/v1/models")) return send(response, callback, models());
                if (keyRoutes != null) return send(response, callback, keyRoutes.projects());
                ObjectNode none = Reply.JSON.createObjectNode();
                none.putArray("projects");   // no data folder, so no project to manage keys in
                return send(response, callback, Reply.ok(none));
            }
            if (path.equals("/v1/models")) return notAllowed(response, callback, "GET, HEAD");
            if (KeyRoutes.routes(path)) {
                if (!caller.may(Scope.ADMIN)) return send(response, callback, forbidden());
                if (keyRoutes == null)
                    return send(response, callback, Reply.error(HttpStatus.NOT_FOUND_404, "NOT_FOUND",
                            "this Mauna keeps no per-user keys: it has no data folder (MAUNA_DATA_DIR)"));
                byte[] body = body(request, MAX_KEY_BYTES);
                if (body.length > MAX_KEY_BYTES) return send(response, callback,
                        Reply.badRequest("the body is over " + MAX_KEY_BYTES + " bytes"));
                // A key revoked while the body came in makes and revokes nothing: a key it made would outlive it.
                if (!access.holds())
                    return send(response, callback, Reply.error(401, "INVALID_AUTH", "Invalid credentials."));
                Reply reply;
                try {
                    reply = keyRoutes.handle(method, path, query(request), body, caller);
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.ERROR, "a key request failed", e);
                    reply = Reply.error(HttpStatus.INTERNAL_SERVER_ERROR_500, "Internal Server Error",
                            "the key request failed; the server's log says why");
                }
                // RFC 9110 requires a 405 to name the methods that would work.
                if (reply.status() == HttpStatus.METHOD_NOT_ALLOWED_405)
                    response.getHeaders().put(HttpHeader.ALLOW, KeyRoutes.allowed(path));
                return send(response, callback, reply);
            }
            if (path.equals("/v1/speak/working")) {
                if (!method.equals("GET") && !method.equals("HEAD")) return notAllowed(response, callback, "GET, HEAD");
                if (!caller.may(Scope.SPEAK)) return send(response, callback, forbidden());
                return answer(response, callback, SpeechRequest.working(query(request), workingSounds));
            }
            if (path.equals("/v1/speak")) {
                if (!method.equals("POST")) return notAllowed(response, callback, "POST");
                if (!caller.may(Scope.SPEAK)) return send(response, callback, forbidden());
                if (request.getLength() > MAX_SPEECH_BYTES) return tooLarge(response, callback, MAX_SPEECH_BYTES);
                byte[] body = body(request, MAX_SPEECH_BYTES);
                if (body.length > MAX_SPEECH_BYTES) return tooLarge(response, callback, MAX_SPEECH_BYTES);
                SpeechRequest.Answer answer;
                try {
                    answer = speech.handle(query(request), body, meter(caller, "speak"));
                } catch (RuntimeException | Error e) {
                    // An Error too (a native library failing to link): Jetty's error page would show its message.
                    LOG.log(System.Logger.Level.ERROR, "a speak request failed", e);
                    answer = new SpeechRequest.Refused(Reply.error(HttpStatus.INTERNAL_SERVER_ERROR_500,
                            "Internal Server Error", "speech failed; the server's log says why"));
                }
                return answer(response, callback, answer);
            }
            if (path.equals("/v1/listen")) {
                if (!method.equals("POST")) return notAllowed(response, callback, "POST");
                if (!caller.may(Scope.LISTEN)) return send(response, callback, forbidden());
                // A declared length over the cap is refused before a byte is read; a chunked body is cut off at it.
                if (request.getLength() > MAX_BODY_BYTES) return tooLarge(response, callback, MAX_BODY_BYTES);
                byte[] body = body(request, MAX_BODY_BYTES);
                if (body.length > MAX_BODY_BYTES) return tooLarge(response, callback, MAX_BODY_BYTES);
                Map<String, List<String>> query = query(request);
                Reply reply;
                try {
                    reply = prerecorded.handle(query, request.getHeaders().get(HttpHeader.CONTENT_TYPE), body,
                            meter(caller, "listen"));
                } catch (RuntimeException | Error e) {
                    // Jetty's error page would show the client the message, which may name paths on this machine;
                    // an Error too (a native library failing to link).
                    LOG.log(System.Logger.Level.ERROR, "a listen request failed", e);
                    reply = Reply.error(HttpStatus.INTERNAL_SERVER_ERROR_500, "Internal Server Error",
                            "transcription failed; the server's log says why");
                }
                return send(response, callback, reply);
            }
            return send(response, callback, new Reply(HttpStatus.NOT_FOUND_404, "{\"err_msg\":\"no such route\"}"));
        }

        /**
         * {@code POST /v1/auth/grant}: a short-lived token for a key's holder, as Deepgram's: optional JSON
         * {@code {"ttl_seconds": 60}}, 1 to 3600, default 30. A token can't mint another, so a {@code Bearer} caller
         * is refused unless it is a key presented that way.
         */
        private Reply grant(Request request, Access caller) throws IOException {
            Minted minted = mint(request, caller, "ttl_seconds", "{\"ttl_seconds\": 60}", body -> null);
            if (minted.refusal() != null) return minted.refusal();
            ObjectNode out = Reply.JSON.createObjectNode();
            out.put("access_token", minted.token());
            out.put("expires_in", minted.ttl());
            return Reply.ok(out);
        }

        /**
         * {@code POST /v1/realtime/client_secrets}, compatible with OpenAI's Realtime API: a token minted as
         * {@link #grant} mints one, under the same rules, answered in OpenAI's shape, {@code value},
         * {@code expires_at} (Unix seconds) and the {@code session} its optional body describes, as the socket would
         * show it, so a browser app written for OpenAI's short-lived secrets works unchanged. Its life is
         * {@code expires_after.seconds}, in grant's range. The socket doesn't keep the session: a client sends its
         * {@code session.update} there.
         */
        private Reply clientSecret(Request request, Access caller) throws IOException {
            ObjectNode[] session = new ObjectNode[1];
            Minted minted = mint(request, caller, "expires_after.seconds",
                    "{\"expires_after\": {\"anchor\": \"created_at\", \"seconds\": 60}}", body -> {
                        try {
                            session[0] = RealtimeSession.clientSecretSession(body.path("session"), engines);
                            return null;
                        } catch (IllegalArgumentException e) {
                            return Reply.badRequest(e);
                        } catch (EngineException e) {
                            return Reply.failure(e);
                        }
                    });
            if (minted.refusal() != null) return minted.refusal();
            ObjectNode out = Reply.JSON.createObjectNode();
            out.put("value", minted.token());
            out.put("expires_at", java.time.Instant.now().getEpochSecond() + minted.ttl());
            out.set("session", session[0]);
            return Reply.ok(out);
        }

        /** A token and its life in seconds, or the refusal of one. */
        private record Minted(Reply refusal, String token, long ttl) {}

        /**
         * Mints a token for a key's holder, as both token routes do: the caller must hold {@link Scope#GRANT}, and a
         * token can't mint another. The optional JSON body's ttl, at {@code ttlPath} (dots between names), is 1 to
         * 3600 seconds, default 30.
         *
         * @param example what a body looks like, for the refusal of one that isn't JSON
         * @param check   the refusal of the rest of the body, or null; run before a token is minted
         */
        private Minted mint(Request request, Access caller, String ttlPath, String example,
                java.util.function.Function<JsonNode, Reply> check) throws IOException {
            if (!caller.principal().may(Scope.GRANT)) return refused(forbidden());
            Optional<Credential> presented = Credential.fromHeader(request.getHeaders().get(HttpHeader.AUTHORIZATION));
            if (auth.keyed() && presented.map(c -> c.scheme() == Credential.Scheme.BEARER).orElse(false)
                    && auth.tokenHolder(presented.get().secret()).isPresent()) return refused(forbidden());
            byte[] body = body(request, MAX_GRANT_BYTES);
            if (body.length > MAX_GRANT_BYTES)
                return refused(Reply.badRequest("the body is over " + MAX_GRANT_BYTES + " bytes"));
            long ttl = AccessTokens.DEFAULT_TTL.toSeconds();
            JsonNode json = Reply.JSON.createObjectNode();
            if (!new String(body, StandardCharsets.UTF_8).isBlank()) {
                try {
                    json = Reply.JSON.readTree(body);
                } catch (RuntimeException e) {
                    return refused(Reply.badRequest("the body must be JSON, such as " + example));
                }
                JsonNode t = json;
                for (String name : ttlPath.split("\\.")) t = t.path(name);
                if (!t.isMissingNode() && !t.isNull()) {
                    if (!t.isIntegralNumber() || !t.canConvertToLong() || t.asLong() < 1
                            || t.asLong() > AccessTokens.MAX_TTL.toSeconds())
                        return refused(Reply.badRequest(ttlPath + " must be a whole number from 1 to "
                                + AccessTokens.MAX_TTL.toSeconds()));
                    ttl = t.asLong();
                }
            }
            Reply rest = check.apply(json);
            if (rest != null) return refused(rest);
            // A key revoked while the body came in gets no token: one minted now would be dead on arrival anyway.
            if (!caller.holds()) return refused(Reply.error(401, "INVALID_AUTH", "Invalid credentials."));
            try {
                return new Minted(null, auth.grant(caller, Duration.ofSeconds(ttl)), ttl);
            } catch (IllegalStateException e) {
                return refused(Reply.error(HttpStatus.TOO_MANY_REQUESTS_429, "TOO_MANY_REQUESTS", e.getMessage()));
            }
        }

        private static Minted refused(Reply reply) { return new Minted(reply, null, 0); }

        /** {@code GET /v1/models}: the models here, and each speech model's voices, as Deepgram lists its own. */
        private Reply models() {
            try {
                return Reply.ok(ModelInfo.listing(engines.models()));
            } catch (EngineException e) {
                return Reply.failure(e);
            } catch (RuntimeException e) {
                // Jetty's error page would show the client the message, which may name paths on this machine.
                LOG.log(System.Logger.Level.ERROR, "listing the models failed", e);
                return Reply.error(HttpStatus.INTERNAL_SERVER_ERROR_500, "Internal Server Error",
                        "listing the models failed; the server's log says why");
            }
        }

        /** The lists any valid key or token may read, as on Deepgram: what it may ask for, by name. */
        private static final Set<String> LISTINGS = Set.of("/v1/projects", "/v1/models");

        /**
         * Meters a request against who called: its per-user key, for a key's holder and the tokens it minted, or else
         * {@code master} or {@code anonymous}, as Deepgram's usage reports name an accessor. Nothing is counted without
         * a data folder.
         */
        private Usage.Meter meter(Principal caller, String endpoint) {
            if (usage == null) return Usage.Meter.NONE;
            return usage.start(caller.keyId() != null ? caller.keyId() : caller.name(), endpoint);
        }

        /** The routes that open a WebSocket: the only ones that take a credential as a subprotocol. */
        private static final Set<String> SOCKETS = Set.of("/v1/listen", "/v1/speak", "/v1/realtime");

        /** Whether a request opens one of Mauna's sockets: a GET to a socket route asking to upgrade. */
        private static boolean opensSocket(Request request, String path) {
            return request.getMethod().equals("GET") && SOCKETS.contains(path) && upgrade(request);
        }

        /** Whether a request asks to become a WebSocket. */
        private static boolean upgrade(Request request) {
            String upgrade = request.getHeaders().get(HttpHeader.UPGRADE);
            return upgrade != null && upgrade.equalsIgnoreCase("websocket");
        }

        /** The offered subprotocols, in order, from however many headers carry them. */
        private static List<String> subprotocols(Request request) {
            List<String> out = new java.util.ArrayList<>();
            for (String h : request.getHeaders().getValuesList(HttpHeader.SEC_WEBSOCKET_SUBPROTOCOL))
                for (String p : h.split(",")) if (!p.isBlank()) out.add(p.strip());
            return out;
        }

        /**
         * The credential a request presents: its {@code Authorization} header, or, for a WebSocket from a browser,
         * which can't set headers, its subprotocols ({@code token, <key>} or {@code bearer, <token>}; on
         * {@code /v1/realtime}, OpenAI's {@code realtime, openai-insecure-api-key.<token>}, a token only).
         */
        private static Optional<Credential> credential(Request request, String path) {
            Optional<Credential> header = Credential.fromHeader(request.getHeaders().get(HttpHeader.AUTHORIZATION));
            // Subprotocols only where a socket is opened: elsewhere they would be a second way in that nothing needs.
            if (header.isPresent() || !opensSocket(request, path)) return header;
            return subprotocolCredential(request, path);
        }

        /** A socket's credential offered as subprotocols, in the form its protocol's browser clients use. */
        private static Optional<Credential> subprotocolCredential(Request request, String path) {
            List<String> offered = subprotocols(request);
            return path.equals("/v1/realtime") ? Credential.fromRealtimeSubprotocols(offered)
                    : Credential.fromSubprotocols(offered);
        }

        /**
         * {@code GET /v1/listen} as a WebSocket: its parameters and model checked first, so what Mauna can't serve is
         * refused with an HTTP answer, as Deepgram's are, rather than a socket that opens and closes.
         */
        private boolean listenSocket(Request request, Response response, Callback callback, Access caller) {
            StreamParams params;
            String model;
            String conversation;
            try {
                Map<String, List<String>> query = query(request);
                params = StreamParams.of(query);
                conversation = Conversations.id(query);
                model = ModelChoice.choose(params.common().model(), listenModel, engines.models(),
                        VoiceModel.Kind.TRANSCRIPTION);
            } catch (RuntimeException e) {
                return refuse(response, callback, e, "the listen socket");
            }
            return openSocket(request, response, callback, sink -> {
                ListenSession s = new ListenSession(engines, model, params, sink, InstantSource.system(), stats,
                        System::nanoTime, meter(caller.principal(), "listen"));
                if (conversation != null) s.join(conversations, caller.principal(), conversation);
                return s;
            }, "transcription failed", caller, LISTEN_IDLE);
        }

        /**
         * {@code GET /v1/realtime} as a WebSocket, compatible with OpenAI's Realtime API as a transcription session,
         * whatever its {@code intent}: a model to transcribe with is checked first, as on the listen socket. Its
         * {@code model} parameter, OpenAI's conversation model, is ignored: the session picks its transcription model.
         */
        private boolean realtimeSocket(Request request, Response response, Callback callback, Access caller) {
            String model;
            String conversation;
            try {
                conversation = Conversations.id(query(request));
                model = ModelChoice.choose(null, listenModel, engines.models(), VoiceModel.Kind.TRANSCRIPTION);
            } catch (RuntimeException e) {
                return refuse(response, callback, e, "the realtime socket");
            }
            return openSocket(request, response, callback, sink -> {
                RealtimeSession s = new RealtimeSession(engines, model, sink, stats, System::nanoTime,
                        meter(caller.principal(), "realtime"));
                if (conversation != null) s.join(conversations, caller.principal(), conversation);
                return s;
            }, "transcription failed", caller, REALTIME_IDLE);
        }

        /** {@code GET /v1/speak} as a WebSocket, checked as the listen socket is. */
        private boolean speakSocket(Request request, Response response, Callback callback, Access caller) {
            SpeakParams params;
            ModelChoice.Speaker speaker;
            String conversation;
            try {
                Map<String, List<String>> query = query(request);
                params = SpeakParams.of(query).orSpeed(speakSpeed);
                conversation = Conversations.id(query);
                speaker = ModelChoice.speaker(params.model(), speakModel, speakVoice, engines.models());
            } catch (RuntimeException e) {
                return refuse(response, callback, e, "the speak socket");
            }
            return openSocket(request, response, callback, sink -> {
                SpeakSession s = new SpeakSession(engines, speaker.model(), speaker.voice(), params, sink, stats,
                        System::nanoTime, meter(caller.principal(), "speak"), workingSounds, reader);
                if (conversation != null) s.join(conversations, caller.principal(), conversation);
                return s;
            }, "speech failed", caller, SPEAK_IDLE);
        }

        /** Sends a speech answer: its error, or its audio with its headers. */
        private static boolean answer(Response response, Callback callback, SpeechRequest.Answer answer) {
            return switch (answer) {
                case SpeechRequest.Refused r -> send(response, callback, r.reply());
                case SpeechRequest.Spoken s -> {
                    response.setStatus(HttpStatus.OK_200);
                    s.headers().forEach((k, v) -> response.getHeaders().put(k, v));
                    response.getHeaders().put(HttpHeader.CONTENT_TYPE, s.contentType());
                    response.write(true, ByteBuffer.wrap(s.body()), callback);
                    yield true;
                }
            };
        }

        /**
         * A socket refused before its upgrade, with an HTTP answer as Deepgram's: 400 for what Mauna can't serve, the
         * engine's own answer, or a generic 500 that keeps an unexpected failure's message in the server's log.
         */
        private static boolean refuse(Response response, Callback callback, RuntimeException e, String what) {
            if (e instanceof IllegalArgumentException iae) return send(response, callback, Reply.badRequest(iae));
            if (e instanceof EngineException ee) return send(response, callback, Reply.failure(ee));
            // Jetty's error page would show the client the message, which may name paths on this machine.
            LOG.log(System.Logger.Level.ERROR, what + "'s handshake failed", e);
            return send(response, callback, Reply.error(HttpStatus.INTERNAL_SERVER_ERROR_500, "Internal Server Error",
                    what + " failed; the server's log says why"));
        }

        /**
         * The longest text message a socket at {@code path} takes, or 0 for the server's: Realtime's audio comes in
         * base64, as does a working sound a speak socket's client adds.
         */
        private static long maxText(String path) {
            return switch (path) {
                case "/v1/realtime" -> REALTIME_MAX_TEXT;
                case "/v1/speak" -> SpeakSession.MAX_TEXT_BYTES;
                default -> 0;
            };
        }

        /** Upgrades to a socket speaking {@code protocols}' protocol, accepting the subprotocol it authenticated by. */
        private boolean openSocket(Request request, Response response, Callback callback,
                java.util.function.Function<Sink, Protocol> protocols, String failure, Access access, Duration idle) {
            // A browser drops a socket whose handshake doesn't accept the subprotocol it authenticated with. OpenAI's
            // clients offer realtime whether or not they authenticate by it: it is accepted whenever offered.
            String path = Request.getPathInContext(request);
            Optional<String> accept = path.equals("/v1/realtime") ? Optional.of(Credential.REALTIME_PROTOCOL)
                    : Credential.fromHeader(request.getHeaders().get(HttpHeader.AUTHORIZATION)).isPresent()
                            ? Optional.empty() : subprotocolCredential(request, path).map(Credential::protocol);
            Principal caller = access.principal();
            Runnable slot = limit.take(caller.keyId(), caller.name());
            if (slot == null) {
                String who = caller.keyId() != null ? "key " + caller.keyId()
                        : caller == Principal.ANONYMOUS ? "anyone on this machine (no key)"
                        : "the " + caller.name() + " key";
                refusals.refused(who, who + " holds its limit of " + limit.limit(caller.keyId())
                        + " sockets; refused another (" + (caller.keyId() != null ? "MAUNA_MAX_SOCKETS_PER_KEY"
                                : "MAUNA_MAX_SOCKETS_MASTER") + "); more are summarised once a minute");
                return send(response, callback, Reply.error(HttpStatus.TOO_MANY_REQUESTS_429, "TOO_MANY_REQUESTS",
                        "This key has as many sockets open as it may; close one first."));
            }
            // A 101 that fails to write, as when the client left mid-handshake, upgrades nothing, and Jetty tells the
            // socket it made nothing either: its place comes back here, or the key would lose it for good.
            Callback answered = new Callback.Nested(callback) {
                @Override
                public void failed(Throwable x) {
                    slot.run();
                    super.failed(x);
                }
            };
            boolean upgraded;
            try {
                upgraded = sockets.upgrade((req, resp, cb) -> {
                    // No permessage-deflate: Node's built-in WebSocket sometimes drops a compressed message that
                    // arrives with the close, closing 1006 without the stream's last Results and Metadata.
                    resp.setExtensions(List.of());
                    // As the client spelt it: a browser matches the accepted name exactly.
                    accept.ifPresent(name -> subprotocols(request).stream().filter(p -> p.equalsIgnoreCase(name))
                            .findFirst().ifPresent(resp::setAcceptedSubProtocol));
                    return new ProtocolSocket(protocols, failure, access, connections, idle,
                            SPEAK_WRITE_STALL, slot, maxText(path));
                }, request, response, answered);
            } catch (RuntimeException | Error e) {
                slot.run();
                throw e;
            }
            if (upgraded) return true;
            slot.run();
            return send(response, callback, Reply.badRequest("not a WebSocket handshake Mauna can accept"));
        }

        private static Reply forbidden() {
            return Reply.error(403, "INSUFFICIENT_PERMISSIONS", "This credential can't do that.");
        }

        private static Map<String, List<String>> query(Request request) {
            Fields fields = Request.extractQueryParameters(request);
            Map<String, List<String>> query = new LinkedHashMap<>();
            for (String name : fields.getNames()) query.put(name, fields.getValues(name));
            return query;
        }

        /** A request's body, read up to one byte past {@code max}, so a longer one shows as longer. */
        private static byte[] body(Request request, int max) throws IOException {
            try (InputStream in = Content.Source.asInputStream(request)) {
                return in.readNBytes(max + 1);
            }
        }

        private static boolean tooLarge(Response response, Callback callback, int max) {
            String size = max >= 1 << 20 ? (max >> 20) + " MiB" : (max >> 10) + " KiB";
            return send(response, callback, Reply.error(413, "Payload Too Large", "the body is over " + size));
        }

        private static boolean notAllowed(Response response, Callback callback, String allow) {
            // RFC 9110 requires a 405 to name the methods that would work.
            response.getHeaders().put(HttpHeader.ALLOW, allow);
            return send(response, callback, Reply.error(HttpStatus.METHOD_NOT_ALLOWED_405, "Method Not Allowed",
                    "use " + allow.replace(", ", " or ")));
        }

        private static boolean send(Response response, Callback callback, Reply reply) {
            // A reply before the whole body is read (a refusal): Jetty closes the connection after it, and adds the
            // close header itself once consumeAvailable has run (it never blocks); we set it too so the intent is plain.
            if (!response.getRequest().consumeAvailable()) response.getHeaders().put(HttpHeader.CONNECTION, "close");
            response.setStatus(reply.status());
            response.getHeaders().put(HttpHeader.CONTENT_TYPE, "application/json");
            reply.headers().forEach(response.getHeaders()::put);
            response.write(true, ByteBuffer.wrap(reply.json().getBytes(StandardCharsets.UTF_8)), callback);
            return true;
        }
    }

    /** The version in the jar's manifest, or {@code dev} when run from classes. */
    static String version() {
        String v = Mauna.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }
}
