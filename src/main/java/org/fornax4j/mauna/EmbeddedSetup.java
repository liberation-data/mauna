package org.fornax4j.mauna;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.fornax4j.hub.ModelSet;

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
 * @param preload     the models the server loads before Mauna starts listening ({@code MAUNA_PRELOAD}): the ones
 *                    {@code MAUNA_LISTEN_MODEL} and {@code MAUNA_SPEAK_MODEL} name, each once, so that the first
 *                    caller doesn't wait for a model to load; none with {@code MAUNA_PRELOAD=off}, or where neither
 *                    is set (Mauna then uses whichever model is loaded first, as it always has)
 */
record EmbeddedSetup(InetSocketAddress listen, Map<String, String> settings, String apiKey, List<String> corsOrigins,
                     List<String> preload) {

    /** The plugin's settings that come from the environment as they are: all but the key, which the server holds. */
    static final List<String> PASSED = MaunaPlugin.SETTINGS.stream().filter(s -> !s.equals("MAUNA_API_KEY")).sorted()
            .toList();

    EmbeddedSetup {
        Objects.requireNonNull(listen, "listen");
        settings = Map.copyOf(settings);
        corsOrigins = List.copyOf(corsOrigins);
        preload = List.copyOf(preload);
    }

    /** With nothing to preload. */
    EmbeddedSetup(InetSocketAddress listen, Map<String, String> settings, String apiKey, List<String> corsOrigins) {
        this(listen, settings, apiKey, corsOrigins, List.of());
    }

    /**
     * From {@code env}, already read into {@code config} (which checked every value), the settings passed through as
     * set so the plugin reads them as {@code config} did.
     *
     * @throws IllegalArgumentException for a {@code MAUNA_PRELOAD} other than {@code on} or {@code off}, a
     *                                  {@code MAUNA_HOST} that doesn't resolve, or one past loopback without a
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
                config.allowedOrigins().stream().sorted().toList(), preload(config, env.get("MAUNA_PRELOAD")));
    }

    /**
     * The models to load before Mauna listens: {@code config}'s listen and speak models, each once, unless
     * {@code setting} ({@code MAUNA_PRELOAD}) is {@code off}. Unset or blank is {@code on}. A catalogue model of a kind
     * Mauna can't use there (a chat model to listen with) is left out, as {@link ConfiguredModels} leaves it.
     *
     * @throws IllegalArgumentException for a {@code setting} other than {@code on} or {@code off}
     */
    static List<String> preload(MaunaConfig config, String setting) {
        String v = setting == null ? "" : setting.strip().toLowerCase(Locale.ROOT);
        if (v.equals("off")) return List.of();
        if (!v.isEmpty() && !v.equals("on"))
            throw new IllegalArgumentException("MAUNA_PRELOAD must be on or off, not \"" + setting + "\"");
        return Stream.of(ConfiguredModels.usable(config.listenModel(), ModelSet.Kind.TRANSCRIPTION),
                ConfiguredModels.usable(config.speakModel(), ModelSet.Kind.SPEECH)).filter(Objects::nonNull).distinct()
                .toList();
    }

    @Override
    public String toString() {
        return "EmbeddedSetup[listen=" + listen + ", settings=" + new TreeMap<>(settings) + ", apiKey="
                + (apiKey == null ? "none" : "set") + ", corsOrigins=" + corsOrigins + ", preload=" + preload + "]";
    }
}
