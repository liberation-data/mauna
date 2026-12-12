package org.liberationdata.mauna;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * What {@code mauna} gives the Fornax4j server it embeds ({@link EmbeddedServer}), from Mauna's environment: where
 * Mauna listens, its settings, the server's key and the web origins. Apart from the server's own types, so that it is
 * worked out, and refused, before any server is made, and tested without one.
 *
 * @param listen      where Mauna's own listener binds: {@code MAUNA_HOST} and {@code MAUNA_PORT}, resolved
 * @param settings    the plugin's settings: Mauna's other variables it takes, under their own names, those set alone;
 *                    never {@code MAUNA_API_KEY}, which is {@code apiKey}
 * @param apiKey      the server's key, {@code MAUNA_API_KEY}, or null for none: every key the server takes opens Mauna
 *                    as its master key, so this one opens both. Hidden by {@link #toString()}
 * @param corsOrigins the web origins the server allows, {@code MAUNA_ALLOWED_ORIGINS}, which are Mauna's too
 */
record EmbeddedSetup(InetSocketAddress listen, Map<String, String> settings, String apiKey, List<String> corsOrigins) {

    /** The plugin's settings that come from the environment as they are: all but the key, which the server holds. */
    static final List<String> PASSED = MaunaPlugin.SETTINGS.stream().filter(s -> !s.equals("MAUNA_API_KEY")).sorted()
            .toList();

    EmbeddedSetup {
        Objects.requireNonNull(listen, "listen");
        settings = Map.copyOf(settings);
        corsOrigins = List.copyOf(corsOrigins);
    }

    /**
     * From {@code env}, already read into {@code config} (which checked every value), the settings passed through as
     * set so the plugin reads them as {@code config} did.
     *
     * @throws IllegalArgumentException for a {@code MAUNA_HOST} that doesn't resolve, or one past loopback without a
     *                                  {@code MAUNA_API_KEY}: the server refuses a plugin listening past loopback
     *                                  unless the server has a key, and its only key is {@code MAUNA_API_KEY}. Said
     *                                  here, in Mauna's words, before the server is made
     */
    static EmbeddedSetup of(MaunaConfig config, Map<String, String> env) {
        InetAddress address = Mauna.resolve(config.host());
        if (!address.isLoopbackAddress() && config.masterKey() == null)
            throw new IllegalArgumentException("Mauna binds to " + config.host() + ", which isn't a loopback address, "
                    + "so it needs MAUNA_API_KEY, which then opens its Fornax4j server too. Without one, anyone who "
                    + "can reach it could use it");
        Map<String, String> settings = new TreeMap<>();
        for (String name : PASSED) {
            String v = env.get(name);
            if (v != null && !v.isBlank()) settings.put(name, v);
        }
        return new EmbeddedSetup(new InetSocketAddress(address, config.port()), settings, config.masterKey(),
                config.allowedOrigins().stream().sorted().toList());
    }

    @Override
    public String toString() {
        return "EmbeddedSetup[listen=" + listen + ", settings=" + new TreeMap<>(settings) + ", apiKey="
                + (apiKey == null ? "none" : "set") + ", corsOrigins=" + corsOrigins + "]";
    }
}
