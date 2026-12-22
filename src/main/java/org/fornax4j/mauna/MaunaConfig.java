package org.fornax4j.mauna;

import org.fornax4j.mauna.engine.Pronunciations;
import org.fornax4j.mauna.http.Numbers;
import org.fornax4j.mauna.speak.SpeakParams;
import org.fornax4j.mauna.speak.WorkingSounds;
import org.fornax4j.mauna.socket.SocketLimit;

import java.nio.file.Path;
import java.util.Map;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Where Mauna listens, and the key that guards it.
 *
 * @param host      the address to bind: a loopback address by default, so only this machine can reach it
 * @param port      the port; 0 picks a free one
 * @param masterKey the long-lived key that mints short-lived ones, or null for none. Required to bind anywhere but
 *                  loopback. Never logged; {@link #toString()} hides it.
 * @param listenModel the local model that transcribes for clients naming a Deepgram model ({@code nova-3}), or null
 *                  for the first loaded one
 * @param allowedOrigins the web origins whose pages may call ({@code http://localhost:5173}), or {@code *} for any;
 *                  empty, the default, refuses every request a browser marks with an {@code Origin}
 * @param speakModel the local model that speaks for clients naming no voice, or null for the first loaded one
 * @param speakVoice the voice it speaks in ({@code af_heart} for Kokoro), or null for the model's default; a client
 *                  naming another local model gets that model's default, and one naming {@code <model>-<voice>} that
 *                  voice
 * @param dataDir   where Mauna keeps what outlives a run (per-user keys, usage), or null to keep nothing: no per-user
 *                  keys. One Mauna per data folder at a time: a second on the same folder refuses to start
 * @param maxSocketsPerKey how many sockets a per-user key, with the tokens it minted, may hold open at once, listen and
 *                  speak together; 0 for no limit
 * @param maxSocketsMaster the same for the master key and its tokens, or for anyone when Mauna has no key; 0 for none
 * @param pronunciations how to say words the speech models would say wrong, each spelled as the model is to say it
 *                  ({@link Pronunciations#DEFAULT}: Mauna's own name); null for the default
 * @param workingSounds the working sounds a speak socket may play while a voice agent is busy, or null for
 *                  {@link WorkingSounds#DEFAULT}
 * @param speakSpeed how fast speech is for a client that asks no {@code speed}, {@link SpeakParams#MIN_SPEED} to
 *                  {@link SpeakParams#MAX_SPEED}, 1 being the model's own pace; 0, the default, asks the model for
 *                  none. A client's {@code speed} wins
 */
public record MaunaConfig(String host, int port, String masterKey, String listenModel, Set<String> allowedOrigins,
        String speakModel, String speakVoice, Path dataDir, int maxSocketsPerKey, int maxSocketsMaster,
        Pronunciations pronunciations, WorkingSounds workingSounds, float speakSpeed) {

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
        if (speakModel != null && speakModel.isBlank()) throw new IllegalArgumentException("speakModel must not be blank");
        if (speakVoice != null && speakVoice.isBlank()) throw new IllegalArgumentException("speakVoice must not be blank");
        if (maxSocketsPerKey < 0)
            throw new IllegalArgumentException("maxSocketsPerKey must be 0 or more, not " + maxSocketsPerKey);
        if (maxSocketsMaster < 0)
            throw new IllegalArgumentException("maxSocketsMaster must be 0 or more, not " + maxSocketsMaster);
        if (pronunciations == null) pronunciations = Pronunciations.DEFAULT;
        if (workingSounds == null) workingSounds = WorkingSounds.DEFAULT;
        if (speakSpeed != 0 && !(speakSpeed >= SpeakParams.MIN_SPEED && speakSpeed <= SpeakParams.MAX_SPEED))
            throw new IllegalArgumentException("speakSpeed must be " + SpeakParams.MIN_SPEED + " to "
                    + SpeakParams.MAX_SPEED + ", or 0 for the model's own pace, not " + speakSpeed);
        // Browsers send an origin's scheme and host in lower case.
        allowedOrigins = allowedOrigins.stream().map(o -> o.toLowerCase(java.util.Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
        for (String o : allowedOrigins)
            if (!o.equals("*") && !o.matches("https?://[^/\\s]+"))
                throw new IllegalArgumentException("an allowed origin is * or scheme://host[:port], not \"" + o + "\"");
    }

    /** With no speed set: the model's own pace unless a client asks for one. */
    public MaunaConfig(String host, int port, String masterKey, String listenModel, Set<String> allowedOrigins,
            String speakModel, String speakVoice, Path dataDir, int maxSocketsPerKey, int maxSocketsMaster,
            Pronunciations pronunciations, WorkingSounds workingSounds) {
        this(host, port, masterKey, listenModel, allowedOrigins, speakModel, speakVoice, dataDir, maxSocketsPerKey,
                maxSocketsMaster, pronunciations, workingSounds, 0);
    }

    /** With the default working sounds ({@link WorkingSounds#DEFAULT}). */
    public MaunaConfig(String host, int port, String masterKey, String listenModel, Set<String> allowedOrigins,
            String speakModel, String speakVoice, Path dataDir, int maxSocketsPerKey, int maxSocketsMaster,
            Pronunciations pronunciations) {
        this(host, port, masterKey, listenModel, allowedOrigins, speakModel, speakVoice, dataDir, maxSocketsPerKey,
                maxSocketsMaster, pronunciations, WorkingSounds.DEFAULT);
    }

    /** With the default pronunciations ({@link Pronunciations#DEFAULT}). */
    public MaunaConfig(String host, int port, String masterKey, String listenModel, Set<String> allowedOrigins,
            String speakModel, String speakVoice, Path dataDir, int maxSocketsPerKey, int maxSocketsMaster) {
        this(host, port, masterKey, listenModel, allowedOrigins, speakModel, speakVoice, dataDir, maxSocketsPerKey,
                maxSocketsMaster, Pronunciations.DEFAULT);
    }

    /** With the default socket limits ({@link SocketLimit#DEFAULT_PER_KEY}, {@link SocketLimit#DEFAULT_MASTER}). */
    public MaunaConfig(String host, int port, String masterKey, String listenModel, Set<String> allowedOrigins,
            String speakModel, String speakVoice, Path dataDir) {
        this(host, port, masterKey, listenModel, allowedOrigins, speakModel, speakVoice, dataDir,
                SocketLimit.DEFAULT_PER_KEY, SocketLimit.DEFAULT_MASTER);
    }

    /** With no data folder. */
    public MaunaConfig(String host, int port, String masterKey, String listenModel, Set<String> allowedOrigins,
            String speakModel, String speakVoice) {
        this(host, port, masterKey, listenModel, allowedOrigins, speakModel, speakVoice, null);
    }

    /** With no speech model or voice configured. */
    public MaunaConfig(String host, int port, String masterKey, String listenModel, Set<String> allowedOrigins) {
        this(host, port, masterKey, listenModel, allowedOrigins, null, null);
    }

    /** With no web origins allowed. */
    public MaunaConfig(String host, int port, String masterKey, String listenModel) {
        this(host, port, masterKey, listenModel, Set.of());
    }

    /** With no listen model configured and no web origins allowed. */
    public MaunaConfig(String host, int port, String masterKey) { this(host, port, masterKey, null); }

    /** Loopback on the default port, with no key. */
    public static MaunaConfig defaults() { return new MaunaConfig(DEFAULT_HOST, DEFAULT_PORT, null); }

    /**
     * From environment variables: {@code MAUNA_HOST}, {@code MAUNA_PORT}, {@code MAUNA_API_KEY},
     * {@code MAUNA_LISTEN_MODEL}, {@code MAUNA_ALLOWED_ORIGINS} (comma-separated), {@code MAUNA_SPEAK_MODEL} and
     * {@code MAUNA_SPEAK_VOICE}, {@code MAUNA_DATA_DIR}, {@code MAUNA_MAX_SOCKETS_PER_KEY},
     * {@code MAUNA_MAX_SOCKETS_MASTER}, {@code MAUNA_SPEAK_PRONOUNCE} ({@link Pronunciations#parse}), and
     * {@code MAUNA_WORKING_SOUND}, {@code MAUNA_WORKING_LEVEL} and {@code MAUNA_WORKING_SOUNDS} ({@link WorkingSounds#of}),
     * and {@code MAUNA_SPEAK_SPEED}, each falling back to its default when unset or empty.
     * The data folder's default is the platform's place for an app's data ({@link #defaultDataDir}).
     *
     * @throws IllegalArgumentException for a {@code MAUNA_PORT} that isn't a port number, an origin that isn't one, or
     *         a socket limit that isn't a whole number from 0, pronunciations that aren't {@code word=spelling} pairs, or
     *         working sounds {@link WorkingSounds#of} refuses: an unknown default sound, a level out of range, or a
     *         sounds folder that isn't one or holds a file that can't be a sound, or a speed that isn't a number from
     *         {@link SpeakParams#MIN_SPEED} to {@link SpeakParams#MAX_SPEED}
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
        String origins = value(env, "MAUNA_ALLOWED_ORIGINS");
        Set<String> allowed = origins == null ? Set.of() : Arrays.stream(origins.split(",")).map(String::strip)
                .filter(o -> !o.isEmpty()).collect(Collectors.toUnmodifiableSet());
        String speak = value(env, "MAUNA_SPEAK_MODEL"), voice = value(env, "MAUNA_SPEAK_VOICE");
        return new MaunaConfig(host == null ? DEFAULT_HOST : host.strip(), p, value(env, "MAUNA_API_KEY"),
                listen == null ? null : listen.strip(), allowed, speak == null ? null : speak.strip(),
                voice == null ? null : voice.strip(), dataDir(env),
                limit(env, "MAUNA_MAX_SOCKETS_PER_KEY", SocketLimit.DEFAULT_PER_KEY),
                limit(env, "MAUNA_MAX_SOCKETS_MASTER", SocketLimit.DEFAULT_MASTER), pronunciations(env),
                WorkingSounds.of(value(env, "MAUNA_WORKING_SOUND"), value(env, "MAUNA_WORKING_LEVEL"),
                        value(env, "MAUNA_WORKING_SOUNDS")), speed(env));
    }

    private static float speed(Map<String, String> env) {
        String set = value(env, "MAUNA_SPEAK_SPEED");
        if (set == null) return 0;
        try {
            double speed = Numbers.decimal(set.strip());
            if (speed >= SpeakParams.MIN_SPEED && speed <= SpeakParams.MAX_SPEED) return (float) speed;
        } catch (NumberFormatException e) {
            // refused below, as one out of range is
        }
        throw new IllegalArgumentException("MAUNA_SPEAK_SPEED must be a number from " + SpeakParams.MIN_SPEED + " to "
                + SpeakParams.MAX_SPEED + ", 1 being the model's own pace, not \"" + set + "\"");
    }

    private static Pronunciations pronunciations(Map<String, String> env) {
        String set = value(env, "MAUNA_SPEAK_PRONOUNCE");
        if (set == null) return Pronunciations.DEFAULT;
        try {
            return Pronunciations.parse(set);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("MAUNA_SPEAK_PRONOUNCE: " + e.getMessage(), e);
        }
    }

    private static int limit(Map<String, String> env, String name, int otherwise) {
        String set = value(env, name);
        if (set == null) return otherwise;
        try {
            int n = Integer.parseInt(set.strip());
            if (n >= 0) return n;
        } catch (NumberFormatException e) {
            // refused below, as a negative is
        }
        throw new IllegalArgumentException(name + " must be a whole number from 0 (no limit), not \"" + set + "\"");
    }

    private static Path dataDir(Map<String, String> env) {
        String set = value(env, "MAUNA_DATA_DIR");
        return set != null ? Path.of(set.strip()) : defaultDataDir(env, System.getProperty("os.name", ""));
    }

    /**
     * Where an app keeps its data on this platform: {@code $XDG_DATA_HOME/mauna}, else {@code ~/.local/share/mauna}, on
     * Linux; {@code ~/Library/Application Support/Mauna} on macOS; {@code %LOCALAPPDATA%\Mauna} on Windows. Null
     * when the environment names no home, as in some containers: then Mauna keeps nothing unless told where.
     */
    static Path defaultDataDir(Map<String, String> env, String osName) {
        String os = osName.toLowerCase(java.util.Locale.ROOT);
        String home = value(env, "HOME");
        if (os.startsWith("windows")) {
            String local = value(env, "LOCALAPPDATA");
            return local == null ? null : Path.of(local, "Mauna");
        }
        if (os.startsWith("mac")) return home == null ? null : Path.of(home, "Library", "Application Support", "Mauna");
        String xdg = value(env, "XDG_DATA_HOME");
        if (xdg != null && Path.of(xdg).isAbsolute()) return Path.of(xdg, "mauna");
        return home == null ? null : Path.of(home, ".local", "share", "mauna");
    }

    private static String value(Map<String, String> env, String name) {
        String v = env.get(name);
        return v == null || v.isBlank() ? null : v;
    }

    @Override
    public String toString() {
        return "MaunaConfig[host=" + host + ", port=" + port + ", masterKey=" + (masterKey == null ? "none" : "set")
                + ", listenModel=" + listenModel + ", allowedOrigins=" + allowedOrigins.stream().sorted().toList()
                + ", speakModel=" + speakModel + ", speakVoice=" + speakVoice + ", dataDir=" + dataDir
                + ", maxSocketsPerKey=" + maxSocketsPerKey + ", maxSocketsMaster=" + maxSocketsMaster
                + ", pronunciations=" + pronunciations + ", workingSounds=" + workingSounds + ", speakSpeed=" + speakSpeed + "]";
    }
}
