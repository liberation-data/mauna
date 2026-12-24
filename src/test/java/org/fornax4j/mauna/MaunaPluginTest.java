package org.fornax4j.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;
import org.fornax4j.api.plugin.Admission;
import org.fornax4j.api.plugin.PluginAuth;
import org.fornax4j.api.plugin.PluginGuard;
import org.fornax4j.mauna.auth.KeyCheck;
import org.fornax4j.mauna.auth.OriginGuard;
import org.fornax4j.mauna.auth.Principal;
import org.fornax4j.mauna.socket.SocketLimit;

/** The plugin's wiring, apart from a server: its settings, and the server's keys and guard as Mauna's. */
class MaunaPluginTest {

    private static final InetSocketAddress LOOPBACK = new InetSocketAddress("127.0.0.1", 0);

    @Test
    void itsNameIsMauna() {
        assertEquals("mauna", new MaunaPlugin().name());
    }

    @Test
    void settingsAreTheEnvironmentsNamesAndTheAddressIsTheServers() {
        MaunaConfig c = MaunaPlugin.config(Map.of("MAUNA_API_KEY", "k", "MAUNA_LISTEN_MODEL", " whisper ",
                "MAUNA_SPEAK_MODEL", "kokoro", "MAUNA_SPEAK_VOICE", "af_heart", "MAUNA_DATA_DIR", "/srv/mauna",
                "MAUNA_MAX_SOCKETS_PER_KEY", "2", "MAUNA_MAX_SOCKETS_MASTER", "0"),
                new InetSocketAddress("127.0.0.1", 8095), Map.of());
        assertEquals(new MaunaConfig("127.0.0.1", 8095, "k", "whisper", Set.of(), "kokoro", "af_heart",
                Path.of("/srv/mauna"), 2, 0), c);
    }

    @Test
    void pronunciationsAreASetting() {
        MaunaConfig c = MaunaPlugin.config(Map.of("MAUNA_SPEAK_PRONOUNCE", "Kea=Kay-ah"), LOOPBACK, Map.of());
        assertEquals(Map.of("Kea", "Kay-ah"), c.pronunciations().spellings());
        assertTrue(MaunaPlugin.config(Map.of("MAUNA_SPEAK_PRONOUNCE", "none"), LOOPBACK, Map.of()).pronunciations()
                .isEmpty());
    }

    @Test
    void theSpeakSpeedIsASetting() {
        assertEquals(1.2f, MaunaPlugin.config(Map.of("MAUNA_SPEAK_SPEED", "1.2"), LOOPBACK, Map.of()).speakSpeed());
        assertEquals(0f, MaunaPlugin.config(Map.of(), LOOPBACK, Map.of()).speakSpeed());
        var e = assertThrows(IllegalArgumentException.class,
                () -> MaunaPlugin.config(Map.of("MAUNA_SPEAK_SPEED", "2"), LOOPBACK, Map.of()));
        assertTrue(e.getMessage().startsWith("MAUNA_SPEAK_SPEED must be a number from 0.7 to 1.5"), e.getMessage());
    }

    @Test
    void workingSoundsAreSettings() {
        MaunaConfig c = MaunaPlugin.config(Map.of("MAUNA_WORKING_SOUND", "hum", "MAUNA_WORKING_LEVEL", "-40"),
                LOOPBACK, Map.of());
        assertEquals("hum", c.workingSounds().defaultSound());
        assertEquals(-40, c.workingSounds().levelDb());
        assertFalse(MaunaPlugin.config(Map.of("MAUNA_WORKING_SOUND", "off"), LOOPBACK, Map.of()).workingSounds().on());
        var e = assertThrows(IllegalArgumentException.class, () -> MaunaPlugin.config(
                Map.of("MAUNA_WORKING_SOUNDS", "/no/such/folder"), LOOPBACK, Map.of()));
        assertTrue(e.getMessage().startsWith("MAUNA_WORKING_SOUNDS must be a folder of WAV files"), e.getMessage());
    }

    @Test
    void noSettingsAreMaunasDefaultsOnTheServersAddress() {
        MaunaConfig c = MaunaPlugin.config(Map.of(), LOOPBACK, Map.of());
        assertEquals("127.0.0.1", c.host());
        assertEquals(0, c.port());
        assertNull(c.masterKey());
        assertTrue(c.allowedOrigins().isEmpty());
        assertEquals(SocketLimit.DEFAULT_PER_KEY, c.maxSocketsPerKey());
        assertEquals(SocketLimit.DEFAULT_MASTER, c.maxSocketsMaster());
    }

    @Test
    void anIpv6AddressIsTakenAsGiven() {
        assertEquals("0:0:0:0:0:0:0:1",
                MaunaPlugin.config(Map.of(), new InetSocketAddress("::1", 9000), Map.of()).host());
    }

    @Test
    void theDataFoldersDefaultIsFoundAsOnItsOwn() {
        // from the server's environment, so the keys made with `mauna keys` are the same ones; nothing else of it
        Map<String, String> env = Map.of("HOME", "/home/a", "XDG_DATA_HOME", "/data/a", "LOCALAPPDATA", "C:/a",
                "MAUNA_API_KEY", "from-the-environment", "MAUNA_SPEAK_MODEL", "from-the-environment");
        MaunaConfig c = MaunaPlugin.config(Map.of(), LOOPBACK, env);
        assertEquals(MaunaConfig.fromEnvironment(Map.of("HOME", "/home/a", "XDG_DATA_HOME", "/data/a",
                "LOCALAPPDATA", "C:/a")).dataDir(), c.dataDir());
        assertNull(c.masterKey());
        assertNull(c.speakModel());
        assertEquals(Path.of("/elsewhere"),
                MaunaPlugin.config(Map.of("MAUNA_DATA_DIR", "/elsewhere"), LOOPBACK, env).dataDir());
    }

    @Test
    void theAddressAndOriginsAreTheServersSoTheirSettingsAreRefused() {
        for (String key : List.of("MAUNA_HOST", "MAUNA_PORT")) {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> MaunaPlugin.config(Map.of(key, "1"), LOOPBACK, Map.of()));
            assertTrue(e.getMessage().startsWith("plugin.mauna." + key + " isn't taken"), e.getMessage());
            assertTrue(e.getMessage().contains("plugin.mauna.listen"), e.getMessage());
        }
        var e = assertThrows(IllegalArgumentException.class,
                () -> MaunaPlugin.config(Map.of("MAUNA_ALLOWED_ORIGINS", "*"), LOOPBACK, Map.of()));
        assertTrue(e.getMessage().contains("--cors"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class,
                () -> MaunaPlugin.config(Map.of("MAUNA_PRELOAD", "off"), LOOPBACK, Map.of()));
        assertTrue(e.getMessage().startsWith("plugin.mauna.MAUNA_PRELOAD isn't taken"), e.getMessage());
        assertTrue(e.getMessage().contains("-m"), e.getMessage());
    }

    @Test
    void anUnknownSettingIsRefusedNotIgnored() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> MaunaPlugin.config(Map.of("MAUNA_SPEAK_MODLE", "kokoro"), LOOPBACK, Map.of()));
        assertTrue(e.getMessage().startsWith("plugin.mauna.MAUNA_SPEAK_MODLE isn't a Mauna setting"), e.getMessage());
        assertTrue(e.getMessage().contains("MAUNA_SPEAK_MODEL"), e.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> MaunaPlugin.config(Map.of("speak-model", "kokoro"), LOOPBACK, Map.of()));
    }

    @Test
    void aValueIsReadAsTheEnvironmentsIs() {
        var e = assertThrows(IllegalArgumentException.class,
                () -> MaunaPlugin.config(Map.of("MAUNA_MAX_SOCKETS_PER_KEY", "-1"), LOOPBACK, Map.of()));
        assertTrue(e.getMessage().startsWith("MAUNA_MAX_SOCKETS_PER_KEY"), e.getMessage());
    }

    /** The server's keys: {@code server-key}, when it takes any. */
    private static PluginAuth auth(boolean required) {
        return new PluginAuth() {
            @Override public boolean accepts(String key) { return required && "server-key".equals(key); }
            @Override public boolean required() { return required; }
        };
    }

    @Test
    void theServersKeysAreMasterKeys() {
        KeyCheck keys = MaunaPlugin.keys(auth(true));
        assertEquals(Optional.of(Principal.MASTER), keys.holder("server-key"));
        assertTrue(keys.holder("other").isEmpty());
    }

    @Test
    void aServerWithoutKeysGivesNone() {
        assertNull(MaunaPlugin.keys(auth(false)));
    }

    @Test
    void theGuardIsTheServersWithoutItsKeyCheck() {
        List<String> asked = new ArrayList<>();
        PluginGuard guard = new PluginGuard() {
            @Override public Admission admit(String method, String host, String origin, String authorization) {
                throw new AssertionError("Mauna checks its callers' credentials itself");
            }
            @Override public Admission admitOrigin(String method, String host, String origin) {
                asked.add(method + " " + host + " " + origin);
                if ("https://evil.example".equals(origin))
                    return new Admission(new Admission.Refusal(403, "forbidden", "not from there"), Map.of(), false);
                return new Admission(null, origin == null ? Map.of() : Map.of("Access-Control-Allow-Origin", origin),
                        "OPTIONS".equals(method) && origin != null);
            }
        };
        OriginGuard origins = MaunaPlugin.origins(guard);

        OriginGuard.Admission plain = origins.admitOrigin("GET", "127.0.0.1:1", null, null);
        assertNull(plain.refusal());
        assertTrue(plain.cors().isEmpty());
        assertFalse(plain.preflight());

        OriginGuard.Admission preflight = origins.admitOrigin("OPTIONS", "127.0.0.1:1", "https://app.example", "x-y");
        assertNull(preflight.refusal());
        assertTrue(preflight.preflight());
        assertEquals(Map.of("Access-Control-Allow-Origin", "https://app.example"), preflight.cors());

        OriginGuard.Admission refused = origins.admitOrigin("GET", "127.0.0.1:1", "https://evil.example", null);
        assertEquals(new OriginGuard.Refusal(403, "FORBIDDEN", "not from there"), refused.refusal());

        assertEquals(List.of("GET 127.0.0.1:1 null", "OPTIONS 127.0.0.1:1 https://app.example",
                "GET 127.0.0.1:1 https://evil.example"), asked);
    }

    @Test
    void maunasLogLinesGoToTheServersWhileItRuns() {
        List<String> told = new ArrayList<>();
        System.Logger server = new System.Logger() {
            @Override public String getName() { return "plugin mauna"; }
            @Override public boolean isLoggable(System.Logger.Level level) { return true; }
            @Override public void log(System.Logger.Level level, java.util.ResourceBundle bundle, String msg,
                    Throwable thrown) {
                told.add(level + " " + msg + (thrown == null ? "" : " (" + thrown.getMessage() + ")"));
            }
            @Override public void log(System.Logger.Level level, java.util.ResourceBundle bundle, String format,
                    Object... params) {
                told.add(level + " " + java.text.MessageFormat.format(format, params));
            }
        };
        Logger mauna = Logger.getLogger("org.fornax4j.mauna.Somewhere");
        MaunaPlugin.ServerLog log = MaunaPlugin.ServerLog.install(server);
        try {
            mauna.log(Level.WARNING, "a {0} went wrong", "thing");
            mauna.log(Level.SEVERE, "failed", new IllegalStateException("why"));
            mauna.log(Level.FINE, "detail");   // under the logger's level: not logged at all
            // Fornax4j's own loggers share Mauna's prefix, org.fornax4j: theirs stay the server's to handle
            Logger.getLogger("org.fornax4j.server.FornaxServer").log(Level.WARNING, "the server's own");
            Logger.getLogger("org.fornax4j").log(Level.WARNING, "Fornax4j's own");
        } finally {
            log.remove();
        }
        mauna.log(Level.INFO, "after it stopped");
        assertEquals(List.of("WARNING a thing went wrong", "ERROR failed (why)"), told);
        assertTrue(Logger.getLogger("org.fornax4j.mauna").getUseParentHandlers());
    }

    @Test
    void aStartThatFailsLeavesTheLogAsItWas() {
        Logger mauna = Logger.getLogger("org.fornax4j.mauna");
        int handlers = mauna.getHandlers().length;
        MaunaPlugin plugin = new MaunaPlugin();
        org.fornax4j.api.plugin.PluginContext ctx = new org.fornax4j.api.plugin.PluginContext() {
            @Override public org.fornax4j.api.Fornax fornax() { throw new AssertionError("not reached"); }
            @Override public Map<String, String> config() { return Map.of("MAUNA_PORT", "8080"); }
            @Override public System.Logger log() { return System.getLogger("plugin mauna"); }
            @Override public PluginAuth auth() { return MaunaPluginTest.auth(true); }
            @Override public InetSocketAddress listenAddress() { return LOOPBACK; }
            @Override public PluginGuard guard() { throw new AssertionError("not reached"); }
        };
        assertThrows(IllegalArgumentException.class, () -> plugin.start(ctx));
        assertEquals(handlers, mauna.getHandlers().length);
        assertTrue(mauna.getUseParentHandlers());
        assertNull(plugin.url());
        plugin.stop();   // as the server may, after a start that failed
        assertTrue(mauna.getUseParentHandlers());
    }

    /** A context whose {@code audioDecoder()} answers with {@code decoder}, or throws what it throws. */
    private static org.fornax4j.api.plugin.PluginContext decoding(
            java.util.function.Supplier<java.util.Optional<org.fornax4j.api.plugin.AudioDecoder>> decoder) {
        return new org.fornax4j.api.plugin.PluginContext() {
            @Override public org.fornax4j.api.Fornax fornax() { throw new AssertionError("not reached"); }
            @Override public Map<String, String> config() { return Map.of(); }
            @Override public System.Logger log() { return System.getLogger("plugin mauna"); }
            @Override public PluginAuth auth() { return MaunaPluginTest.auth(true); }
            @Override public InetSocketAddress listenAddress() { return LOOPBACK; }
            @Override public PluginGuard guard() { throw new AssertionError("not reached"); }
            @Override public java.util.Optional<org.fornax4j.api.plugin.AudioDecoder> audioDecoder() {
                return decoder.get();
            }
        };
    }

    @Test
    void theServersDecoderIsAskedAtStartSoItsLogSaysWhyNotThenEachTimeAfter() {
        java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
        var decoder = org.fornax4j.mauna.audio.FakeAudioDecoder.silence();
        var found = MaunaPlugin.decoder(decoding(() -> {
            asked.incrementAndGet();
            return java.util.Optional.of(decoder);
        }));
        assertEquals(1, asked.get());
        assertEquals(java.util.Optional.of(decoder), found.get());
        assertEquals(java.util.Optional.of(decoder), found.get());
        assertEquals(3, asked.get());
    }

    @Test
    void aServerBefore044HasNoDecoderToAskAndIsRefusedSayingWhatRuns() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> MaunaPlugin.decoder(decoding(() -> { throw new NoSuchMethodError("audioDecoder"); })));
        assertEquals(MaunaPlugin.TOO_OLD, e.getMessage());
        assertThrows(IllegalStateException.class, () -> MaunaPlugin.decoder(decoding(() -> {
            throw new NoClassDefFoundError("org/fornax4j/api/plugin/AudioDecoder");
        })));
    }

    @Test
    void aServerBefore048IsRefusedAtStartSayingWhichMaunaRunsThere() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> MaunaPlugin.requireServer(name -> !name.equals("org.fornax4j.api.RefusedException")));
        assertTrue(e.getMessage().contains("Fornax4j 0.4.8 server or later")
                && e.getMessage().contains("for 0.4.4 to 0.4.7 run Mauna 0.3.0")
                && e.getMessage().contains("for 0.4.0 to 0.4.3 Mauna 0.2.0")
                && e.getMessage().contains("for 0.3 Mauna 0.1.0"), e.getMessage());
        MaunaPlugin.requireServer(name -> true);
    }

    @Test
    void theServerCheckFindsWhat048AddsAndNotWhatIsMissing() {
        assertTrue(MaunaPlugin.serverHas(MaunaPlugin.SINCE_048));
        assertTrue(MaunaPlugin.serverHas(org.fornax4j.api.RefusedException.class.getName()));
        assertFalse(MaunaPlugin.serverHas("org.fornax4j.api.NoSuchThing"));
        MaunaPlugin.requireServer(MaunaPlugin::serverHas);
    }

    @Test
    void aClassThatFailsToLinkIsNotTakenForAnOlderServer() {
        var broken = new ClassLoader(null) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) {
                throw new ClassFormatError(name);
            }
        };
        assertThrows(ClassFormatError.class, () -> MaunaPlugin.serverHas(MaunaPlugin.SINCE_048, broken));
    }

    @Test
    void aServerBefore048IsRefusedBeforeAnythingElseIsAsked() {
        // A context that answers nothing: start must refuse before it asks for the config, the models or the decoder.
        // The real 0.4.7 check is in a real server (the class is on the test class path here); this asks the order.
        var plugin = new MaunaPlugin();
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> plugin.start(decoding(() -> { throw new AssertionError("not reached"); }),
                        name -> false));
        assertEquals(MaunaPlugin.TOO_OLD, e.getMessage());
        assertSame(e, plugin.startFailure());
    }

    @Test
    void levelsMapAsTheyMean() {
        assertEquals(System.Logger.Level.ERROR, MaunaPlugin.ServerLog.level(Level.SEVERE));
        assertEquals(System.Logger.Level.WARNING, MaunaPlugin.ServerLog.level(Level.WARNING));
        assertEquals(System.Logger.Level.INFO, MaunaPlugin.ServerLog.level(Level.INFO));
        assertEquals(System.Logger.Level.DEBUG, MaunaPlugin.ServerLog.level(Level.CONFIG));
        assertEquals(System.Logger.Level.DEBUG, MaunaPlugin.ServerLog.level(Level.FINE));
        assertEquals(System.Logger.Level.TRACE, MaunaPlugin.ServerLog.level(Level.FINEST));
    }
}
