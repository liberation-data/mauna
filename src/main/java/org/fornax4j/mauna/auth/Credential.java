package org.fornax4j.mauna.auth;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * A secret a client presented, and how: {@code Token} for a key, {@code Bearer} for a short-lived token, as Deepgram's
 * API has them. A browser can't set headers on a WebSocket, so it offers them as subprotocols instead:
 * {@code ['token', key]} or {@code ['bearer', token]}; or, on OpenAI's Realtime socket, as OpenAI's browser clients do,
 * {@code ['realtime', 'openai-insecure-api-key.<token>']}.
 */
public record Credential(Scheme scheme, String secret) {

    /** How the secret was presented. */
    public enum Scheme {
        TOKEN,
        BEARER,
        /**
         * A short-lived token only, never a key: OpenAI's subprotocol form, which a web page sends where anyone using
         * the page can read it, as its name warns. A key there would outlive the page; a token expires.
         */
        TOKEN_ONLY
    }

    /** What starts a secret offered as a subprotocol in OpenAI's form. */
    static final String OPENAI_SECRET_PREFIX = "openai-insecure-api-key.";

    /** The subprotocol OpenAI's Realtime clients offer, which the handshake accepts back. */
    public static final String REALTIME_PROTOCOL = "realtime";

    public Credential {
        Objects.requireNonNull(scheme, "scheme");
        Objects.requireNonNull(secret, "secret");
    }

    /** From an {@code Authorization} header: {@code Token <key>} or {@code Bearer <token>}, the scheme in any case. */
    public static Optional<Credential> fromHeader(String header) {
        if (header == null) return Optional.empty();
        String h = header.strip();
        int space = h.indexOf(' ');
        if (space < 0) return Optional.empty();
        Scheme scheme = scheme(h.substring(0, space));
        String secret = h.substring(space + 1).strip();
        return scheme == null || secret.isEmpty() ? Optional.empty() : Optional.of(new Credential(scheme, secret));
    }

    /**
     * A WebSocket's offered subprotocols: the scheme's name, then the secret. The handshake must accept the scheme's
     * name ({@link #protocol()}), or the browser drops the socket.
     */
    public static Optional<Credential> fromSubprotocols(List<String> offered) {
        for (int i = 0; i + 1 < offered.size(); i++) {
            Scheme scheme = scheme(offered.get(i));
            String secret = offered.get(i + 1).strip();
            if (scheme != null && !secret.isEmpty()) return Optional.of(new Credential(scheme, secret));
        }
        return Optional.empty();
    }

    /**
     * OpenAI's Realtime form of the offered subprotocols: {@code openai-insecure-api-key.<secret>}, beside
     * {@code realtime}, which the handshake accepts back ({@link #protocol()}). Taken as {@link Scheme#TOKEN_ONLY}.
     */
    public static Optional<Credential> fromRealtimeSubprotocols(List<String> offered) {
        int n = OPENAI_SECRET_PREFIX.length();
        for (String p : offered) {
            if (!p.regionMatches(true, 0, OPENAI_SECRET_PREFIX, 0, n)) continue;
            String secret = p.substring(n).strip();
            if (!secret.isEmpty()) return Optional.of(new Credential(Scheme.TOKEN_ONLY, secret));
        }
        return Optional.empty();
    }

    /** The subprotocol name a handshake accepts for it: {@code token}, {@code bearer} or {@code realtime}. */
    public String protocol() {
        return scheme == Scheme.TOKEN_ONLY ? REALTIME_PROTOCOL : scheme.name().toLowerCase(Locale.ROOT);
    }

    private static Scheme scheme(String s) {
        return switch (s.strip().toLowerCase(Locale.ROOT)) {
            case "token" -> Scheme.TOKEN;
            case "bearer" -> Scheme.BEARER;
            default -> null;
        };
    }

    /** Never the secret. */
    @Override
    public String toString() { return "Credential[" + scheme + "]"; }
}
