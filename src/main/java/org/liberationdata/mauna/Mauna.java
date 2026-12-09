package org.liberationdata.mauna;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.InstantSource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.liberationdata.mauna.engine.VoiceEngines;
import org.liberationdata.mauna.http.Hashes;
import org.liberationdata.mauna.http.Reply;
import org.liberationdata.mauna.listen.Prerecorded;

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

    private Mauna(Server server, ServerConnector connector, VoiceEngines engines) {
        this.server = server;
        this.connector = connector;
        this.engines = engines;
    }

    /**
     * Binds and starts serving from {@code engines}.
     *
     * @throws IllegalArgumentException for a host that doesn't resolve, or a non-loopback host with no master key
     * @throws IOException if the address can't be bound (a port in use, say)
     */
    public static Mauna start(MaunaConfig config, VoiceEngines engines) throws IOException {
        java.util.Objects.requireNonNull(engines, "engines");
        InetAddress address = resolve(config.host());
        if (!address.isLoopbackAddress() && config.masterKey() == null) {
            throw new IllegalArgumentException("Mauna binds to " + config.host() + ", which isn't a loopback address, "
                    + "so it needs a master key (MAUNA_API_KEY): without one, anyone who can reach it could use it");
        }
        VirtualThreadPool threads = new VirtualThreadPool();
        threads.setName("mauna");
        Server server = new Server(threads);
        ServerConnector connector = new ServerConnector(server);
        connector.setHost(address.getHostAddress());
        connector.setPort(config.port());
        server.addConnector(connector);
        server.setHandler(new Routes(config, engines));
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
        Mauna mauna = new Mauna(server, connector, engines);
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
    public void close() { stopQuietly(server); }

    private static InetAddress resolve(String host) {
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

    /**
     * The routes: {@code GET /health}, and {@code POST /v1/listen} for a whole recording. Not {@code NonBlocking}:
     * transcription blocks, and each request has a virtual thread of its own to block on.
     */
    private static final class Routes extends Handler.Abstract {

        /** The largest body read: an hour of 16 kHz linear16 is 115 MB. Deepgram's own limit is 2 GB. */
        static final int MAX_BODY_BYTES = 256 << 20;

        private final Prerecorded prerecorded;
        private final byte[] masterKeyHash;

        Routes(MaunaConfig config, VoiceEngines engines) {
            this.prerecorded = new Prerecorded(engines, config.listenModel(), InstantSource.system());
            // Stripped as the header's key is: HTTP trims a header value, so space around the key could never be sent.
            this.masterKeyHash = config.masterKey() == null ? null
                    : Hashes.sha256(config.masterKey().strip().getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public boolean handle(Request request, Response response, Callback callback) throws Exception {
            String path = Request.getPathInContext(request);
            String method = request.getMethod();
            if (path.equals("/health")) {
                if (!method.equals("GET") && !method.equals("HEAD")) return notAllowed(response, callback, "GET, HEAD");
                return send(response, callback, new Reply(HttpStatus.OK_200,
                        "{\"status\":\"ok\",\"version\":\"" + version() + "\"}"));
            }
            if (path.startsWith("/v1/") && !authorized(request))
                return send(response, callback, Reply.error(401, "INVALID_AUTH", "Invalid credentials."));
            if (path.equals("/v1/listen")) {
                if (!method.equals("POST")) return notAllowed(response, callback, "POST");
                // A declared length over the cap is refused before a byte is read; a chunked body is cut off at it.
                if (request.getLength() > MAX_BODY_BYTES) return tooLarge(response, callback);
                byte[] body;
                try (InputStream in = Content.Source.asInputStream(request)) {
                    body = in.readNBytes(MAX_BODY_BYTES + 1);
                }
                if (body.length > MAX_BODY_BYTES) return tooLarge(response, callback);
                Map<String, List<String>> query = query(request);
                Reply reply;
                try {
                    reply = prerecorded.handle(query, request.getHeaders().get(HttpHeader.CONTENT_TYPE), body);
                } catch (RuntimeException e) {
                    // Jetty's error page would show the client the message, which may name paths on this machine.
                    LOG.log(System.Logger.Level.ERROR, "a listen request failed", e);
                    reply = Reply.error(HttpStatus.INTERNAL_SERVER_ERROR_500, "Internal Server Error",
                            "transcription failed; the server's log says why");
                }
                return send(response, callback, reply);
            }
            return send(response, callback, new Reply(HttpStatus.NOT_FOUND_404, "{\"err_msg\":\"no such route\"}"));
        }

        /**
         * Until short-lived tokens (#5): with a master key, a {@code /v1} request needs it, as {@code Token} or
         * {@code Bearer}, compared by hash in constant time. With none, Mauna listens on loopback only, and anyone on
         * this machine may call.
         */
        private boolean authorized(Request request) {
            if (masterKeyHash == null) return true;
            String header = request.getHeaders().get(HttpHeader.AUTHORIZATION);
            if (header == null) return false;
            String h = header.strip();
            int space = h.indexOf(' ');
            if (space < 0) return false;
            String scheme = h.substring(0, space);
            if (!scheme.equalsIgnoreCase("Token") && !scheme.equalsIgnoreCase("Bearer")) return false;
            byte[] key = h.substring(space + 1).strip().getBytes(StandardCharsets.UTF_8);
            return MessageDigest.isEqual(masterKeyHash, Hashes.sha256(key));
        }

        private static Map<String, List<String>> query(Request request) {
            Fields fields = Request.extractQueryParameters(request);
            Map<String, List<String>> query = new LinkedHashMap<>();
            for (String name : fields.getNames()) query.put(name, fields.getValues(name));
            return query;
        }

        private static boolean tooLarge(Response response, Callback callback) {
            return send(response, callback, Reply.error(413, "Payload Too Large",
                    "the body is over " + (MAX_BODY_BYTES >> 20) + " MiB"));
        }

        private static boolean notAllowed(Response response, Callback callback, String allow) {
            // RFC 9110 requires a 405 to name the methods that would work.
            response.getHeaders().put(HttpHeader.ALLOW, allow);
            return send(response, callback, Reply.error(HttpStatus.METHOD_NOT_ALLOWED_405, "Method Not Allowed",
                    "use " + allow.replace(", ", " or ")));
        }

        private static boolean send(Response response, Callback callback, Reply reply) {
            response.setStatus(reply.status());
            response.getHeaders().put(HttpHeader.CONTENT_TYPE, "application/json");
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
