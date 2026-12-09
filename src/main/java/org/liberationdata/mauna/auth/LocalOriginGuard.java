package org.liberationdata.mauna.auth;

import java.net.InetAddress;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntSupplier;
import java.util.regex.Pattern;

/**
 * The Host and Origin rules the Fornax4j server keeps, for Mauna on its own. A server on loopback is still reachable
 * from the web pages open in the user's browser, and a WebSocket has no CORS to stop them:
 * <ul>
 *   <li>bound to loopback, a request whose {@code Host} isn't a loopback name with Mauna's port is refused, as it can
 *       only come through a name rebound to 127.0.0.1 (DNS rebinding);</li>
 *   <li>a request with an {@code Origin} (a browser sends one on every WebSocket, and every cross-origin request) is
 *       refused unless the origin is allowed ({@code MAUNA_ALLOWED_ORIGINS}); an allowed one gets CORS headers, and
 *       its preflight an answer.</li>
 * </ul>
 */
public final class LocalOriginGuard implements OriginGuard {

    /** Any address in 127.0.0.0/8, all of it loopback (a name can't be rebound to a literal address). */
    private static final Pattern V4 = Pattern.compile("127(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}");
    /** A header list a preflight may ask for and get back as is. */
    private static final Pattern HEADER_LIST = Pattern.compile("[A-Za-z0-9-]+(\\s*,\\s*[A-Za-z0-9-]+)*");

    private final boolean loopback;
    private final IntSupplier port;
    private final Set<String> origins;

    /**
     * @param loopback whether Mauna is bound to loopback, so the Host is checked
     * @param port     Mauna's port once bound
     * @param origins  the origins allowed ({@code https://app.example}), or {@code *} for any
     */
    public LocalOriginGuard(boolean loopback, IntSupplier port, Set<String> origins) {
        this.loopback = loopback;
        this.port = Objects.requireNonNull(port, "port");
        this.origins = Set.copyOf(origins);
    }

    @Override
    public Admission admitOrigin(String method, String host, String origin, String askedHeaders) {
        boolean preflight = "OPTIONS".equalsIgnoreCase(method) && origin != null;
        String allowed = origin == null ? null : allowed(origin);
        Map<String, String> cors = new LinkedHashMap<>();
        if (allowed != null) {
            cors.put("Access-Control-Allow-Origin", allowed);
            cors.put("Vary", "Origin");
            if (preflight) {
                cors.put("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
                cors.put("Access-Control-Allow-Headers", askedHeaders != null && HEADER_LIST.matcher(askedHeaders.strip()).matches()
                        ? askedHeaders.strip() : "Authorization, Content-Type");
                cors.put("Access-Control-Max-Age", "600");
            }
        }
        if (loopback && !loopbackHost(host, port.getAsInt()))
            return new Admission(new Refusal(403, "FORBIDDEN",
                    "this server only answers requests to its own loopback address"), Map.of(), false);
        if (origin != null && allowed == null)
            return new Admission(new Refusal(403, "FORBIDDEN",
                    "requests from web pages are refused unless their origin is allowed (MAUNA_ALLOWED_ORIGINS)"),
                    Map.of(), false);
        return new Admission(null, cors, preflight);
    }

    private String allowed(String origin) {
        String o = origin.strip();
        if (o.isEmpty()) return null;
        return origins.contains("*") || origins.contains(o) ? o : null;
    }

    /**
     * Whether a Host header is localhost, 127.x.y.z or a bracketed IPv6 loopback literal, with this port; on port 80
     * the port may be left out, as clients leave out the default.
     */
    static boolean loopbackHost(String host, int port) {
        if (host == null) return false;
        String h = host.strip().toLowerCase(Locale.ROOT), suffix = ":" + port;
        String name = h.endsWith(suffix) ? h.substring(0, h.length() - suffix.length()) : port == 80 ? h : null;
        if (name == null) return false;
        return name.equals("localhost") || V4.matcher(name).matches() || v6Loopback(name);
    }

    /** {@code [::1]} in any of its spellings ({@code [0:0:0:0:0:0:0:1]}); a literal, so no lookup. */
    private static boolean v6Loopback(String name) {
        if (name.length() < 4 || name.charAt(0) != '[' || name.charAt(name.length() - 1) != ']') return false;
        String literal = name.substring(1, name.length() - 1);
        if (!literal.matches("[0-9a-f:.]+")) return false;   // no zone ids, nothing to resolve
        try {
            return InetAddress.ofLiteral(literal).isLoopbackAddress();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
