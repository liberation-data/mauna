package org.liberationdata.mauna;

import java.util.Map;
import java.util.Objects;

/**
 * Where Mauna listens, and the key that guards it.
 *
 * @param host      the address to bind: a loopback address by default, so only this machine can reach it
 * @param port      the port; 0 picks a free one
 * @param masterKey the long-lived key that mints short-lived ones, or null for none. Required to bind anywhere but
 *                  loopback. Never logged; {@link #toString()} hides it.
 * @param listenModel the local model that transcribes for clients naming a Deepgram model ({@code nova-3}), or null
 *                  for the first loaded one
 */
public record MaunaConfig(String host, int port, String masterKey, String listenModel) {

    /** Loopback, so nothing beyond this machine can connect unless the operator says so. */
    public static final String DEFAULT_HOST = "127.0.0.1";

    /** Mauna's port unless told otherwise. */
    public static final int DEFAULT_PORT = 54155;

    /** @throws IllegalArgumentException for a port outside 0 to 65535, or a blank host or key */
    public MaunaConfig {
        Objects.requireNonNull(host, "host");
        if (host.isBlank()) throw new IllegalArgumentException("host must not be blank");
        if (port < 0 || port > 65535) throw new IllegalArgumentException("port must be 0 to 65535, not " + port);
        if (masterKey != null && masterKey.isBlank()) throw new IllegalArgumentException("masterKey must not be blank");
        if (listenModel != null && listenModel.isBlank()) throw new IllegalArgumentException("listenModel must not be blank");
    }

    /** With no listen model configured. */
    public MaunaConfig(String host, int port, String masterKey) { this(host, port, masterKey, null); }

    /** Loopback on the default port, with no key. */
    public static MaunaConfig defaults() { return new MaunaConfig(DEFAULT_HOST, DEFAULT_PORT, null); }

    /**
     * From environment variables: {@code MAUNA_HOST}, {@code MAUNA_PORT}, {@code MAUNA_API_KEY} and
     * {@code MAUNA_LISTEN_MODEL}, each falling back to its default when unset or empty.
     *
     * @throws IllegalArgumentException for a {@code MAUNA_PORT} that isn't a port number
     */
    public static MaunaConfig fromEnvironment(Map<String, String> env) {
        String host = value(env, "MAUNA_HOST");
        String port = value(env, "MAUNA_PORT");
        int p;
        try {
            p = port == null ? DEFAULT_PORT : Integer.parseInt(port.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("MAUNA_PORT must be a port number, not \"" + port + "\"");
        }
        String listen = value(env, "MAUNA_LISTEN_MODEL");
        return new MaunaConfig(host == null ? DEFAULT_HOST : host.strip(), p, value(env, "MAUNA_API_KEY"),
                listen == null ? null : listen.strip());
    }

    private static String value(Map<String, String> env, String name) {
        String v = env.get(name);
        return v == null || v.isBlank() ? null : v;
    }

    @Override
    public String toString() {
        return "MaunaConfig[host=" + host + ", port=" + port + ", masterKey=" + (masterKey == null ? "none" : "set")
                + ", listenModel=" + listenModel + "]";
    }
}
