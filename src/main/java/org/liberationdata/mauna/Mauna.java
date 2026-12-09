package org.liberationdata.mauna;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.thread.VirtualThreadPool;
import org.liberationdata.mauna.engine.VoiceEngines;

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
        server.setHandler(new Routes());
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

    /** The routes. Only {@code /health} for now; anything else is a 404. */
    private static final class Routes extends Handler.Abstract.NonBlocking {
        @Override
        public boolean handle(Request request, Response response, Callback callback) {
            String path = Request.getPathInContext(request);
            if (path.equals("/health")) {
                if (!request.getMethod().equals("GET") && !request.getMethod().equals("HEAD")) {
                    // RFC 9110 requires a 405 to name the methods that would work.
                    response.getHeaders().put(HttpHeader.ALLOW, "GET, HEAD");
                    return json(response, callback, HttpStatus.METHOD_NOT_ALLOWED_405, "{\"err_msg\":\"use GET or HEAD\"}");
                }
                return json(response, callback, HttpStatus.OK_200, "{\"status\":\"ok\",\"version\":\"" + version() + "\"}");
            }
            return json(response, callback, HttpStatus.NOT_FOUND_404, "{\"err_msg\":\"no such route\"}");
        }

        private static boolean json(Response response, Callback callback, int status, String body) {
            response.setStatus(status);
            response.getHeaders().put(HttpHeader.CONTENT_TYPE, "application/json");
            response.write(true, ByteBuffer.wrap(body.getBytes(StandardCharsets.UTF_8)), callback);
            return true;
        }
    }

    /** The version in the jar's manifest, or {@code dev} when run from classes. */
    static String version() {
        String v = Mauna.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }
}
