package org.fornax4j.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MaunaConfigTest {

    @Test
    void defaultsAreLoopbackWithNoKey() {
        assertEquals(new MaunaConfig("127.0.0.1", 54155, null), MaunaConfig.defaults());
        assertEquals(MaunaConfig.defaults(), MaunaConfig.fromEnvironment(Map.of()));
    }

    @Test
    void readsTheEnvironment() {
        MaunaConfig c = MaunaConfig.fromEnvironment(Map.of("MAUNA_HOST", " 0.0.0.0 ", "MAUNA_PORT", " 9000 ", "MAUNA_API_KEY", "k",
                "MAUNA_LISTEN_MODEL", " whisper "));
        assertEquals(new MaunaConfig("0.0.0.0", 9000, "k", "whisper"), c);
    }

    @Test
    void readsTheSpeechModelAndVoice() {
        MaunaConfig c = MaunaConfig.fromEnvironment(Map.of("MAUNA_SPEAK_MODEL", " kokoro ", "MAUNA_SPEAK_VOICE", " af_heart "));
        assertEquals("kokoro", c.speakModel());
        assertEquals("af_heart", c.speakVoice());
        MaunaConfig unset = MaunaConfig.fromEnvironment(Map.of("MAUNA_SPEAK_MODEL", "", "MAUNA_SPEAK_VOICE", " "));
        assertNull(unset.speakModel());
        assertNull(unset.speakVoice());
    }

    @Test
    void emptyVariablesMeanTheDefault() {
        MaunaConfig c = MaunaConfig.fromEnvironment(Map.of("MAUNA_HOST", "", "MAUNA_PORT", " ", "MAUNA_API_KEY", ""));
        assertEquals(MaunaConfig.defaults(), c);
        assertNull(c.masterKey());
    }

    @Test
    void refusesABadPort() {
        assertThrows(IllegalArgumentException.class, () -> MaunaConfig.fromEnvironment(Map.of("MAUNA_PORT", "http")));
        assertThrows(IllegalArgumentException.class, () -> new MaunaConfig("127.0.0.1", 65536, null));
        assertThrows(IllegalArgumentException.class, () -> new MaunaConfig("127.0.0.1", -1, null));
    }

    @Test
    void refusesABlankHostOrKey() {
        assertThrows(IllegalArgumentException.class, () -> new MaunaConfig(" ", 0, null));
        assertThrows(IllegalArgumentException.class, () -> new MaunaConfig("127.0.0.1", 0, " "));
        assertThrows(IllegalArgumentException.class, () -> new MaunaConfig("127.0.0.1", 0, null, " "));
        assertThrows(IllegalArgumentException.class,
                () -> new MaunaConfig("127.0.0.1", 0, null, null, java.util.Set.of(), " ", null));
        assertThrows(IllegalArgumentException.class,
                () -> new MaunaConfig("127.0.0.1", 0, null, null, java.util.Set.of(), null, " "));
    }

    @Test
    void toStringHidesTheKey() {
        String s = new MaunaConfig("127.0.0.1", 0, "secret-key").toString();
        assertFalse(s.contains("secret-key"), s);
        assertEquals("MaunaConfig[host=127.0.0.1, port=0, masterKey=set, listenModel=null, allowedOrigins=[], "
                + "speakModel=null, speakVoice=null, dataDir=null, maxSocketsPerKey=8, maxSocketsMaster=64, pronunciations=Mauna=Mau-na, workingSounds=WorkingSounds[default=typing, level=-30.0 dB, server=[]], speakSpeed=0.0]", s);
    }

    @Test
    void theDataFolderIsTheOperatorsOrThePlatformsPlaceForAppData() {
        assertEquals(Path.of("/srv/mauna"), MaunaConfig.fromEnvironment(Map.of("MAUNA_DATA_DIR", " /srv/mauna ",
                "HOME", "/home/u")).dataDir());
        Map<String, String> home = Map.of("HOME", "/home/u", "LOCALAPPDATA", "C:\\Users\\u\\AppData\\Local");
        assertEquals(Path.of("/home/u/.local/share/mauna"), MaunaConfig.defaultDataDir(home, "Linux"));
        assertEquals(Path.of("/xdg/mauna"), MaunaConfig.defaultDataDir(Map.of("HOME", "/home/u", "XDG_DATA_HOME",
                "/xdg"), "Linux"));
        // XDG says a relative XDG_DATA_HOME is to be ignored.
        assertEquals(Path.of("/home/u/.local/share/mauna"), MaunaConfig.defaultDataDir(Map.of("HOME", "/home/u",
                "XDG_DATA_HOME", "rel"), "Linux"));
        assertEquals(Path.of("/home/u/Library/Application Support/Mauna"), MaunaConfig.defaultDataDir(home,
                "Mac OS X"));
        assertEquals(Path.of("C:\\Users\\u\\AppData\\Local", "Mauna"), MaunaConfig.defaultDataDir(home,
                "Windows 11"));
        // No home, as in some containers: no data folder, so no per-user keys, unless told where.
        assertNull(MaunaConfig.defaultDataDir(Map.of(), "Linux"));
        assertNull(MaunaConfig.defaultDataDir(Map.of("HOME", "/home/u"), "Windows 11"));
    }

    @Test
    void socketLimitsComeFromTheEnvironmentAndDefaultLow() {
        MaunaConfig unset = MaunaConfig.fromEnvironment(Map.of());
        assertEquals(8, unset.maxSocketsPerKey());
        assertEquals(64, unset.maxSocketsMaster());
        MaunaConfig set = MaunaConfig.fromEnvironment(Map.of("MAUNA_MAX_SOCKETS_PER_KEY", " 2 ", "MAUNA_MAX_SOCKETS_MASTER", "0"));
        assertEquals(2, set.maxSocketsPerKey());
        assertEquals(0, set.maxSocketsMaster());
        for (String bad : new String[] {"-1", "many", "1.5"})
            assertThrows(IllegalArgumentException.class,
                    () -> MaunaConfig.fromEnvironment(Map.of("MAUNA_MAX_SOCKETS_PER_KEY", bad)), bad);
    }

    @Test
    void pronunciations_default_to_maunas_own_name_and_are_set_or_turned_off() {
        assertEquals(org.fornax4j.mauna.engine.Pronunciations.DEFAULT, MaunaConfig.fromEnvironment(Map.of()).pronunciations());
        assertEquals(Map.of("Kea", "Kay-ah"),
                MaunaConfig.fromEnvironment(Map.of("MAUNA_SPEAK_PRONOUNCE", "Kea=Kay-ah")).pronunciations().spellings());
        assertTrue(MaunaConfig.fromEnvironment(Map.of("MAUNA_SPEAK_PRONOUNCE", "none")).pronunciations().isEmpty());
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> MaunaConfig.fromEnvironment(Map.of("MAUNA_SPEAK_PRONOUNCE", "Mauna")));
        assertTrue(e.getMessage().startsWith("MAUNA_SPEAK_PRONOUNCE: "), e.getMessage());
    }

    @Test
    void workingSoundsComeFromTheirThreeSettings() {
        assertEquals(org.fornax4j.mauna.speak.WorkingSounds.DEFAULT, MaunaConfig.fromEnvironment(Map.of()).workingSounds());
        var w = MaunaConfig.fromEnvironment(Map.of("MAUNA_WORKING_SOUND", "hum", "MAUNA_WORKING_LEVEL", "-36"))
                .workingSounds();
        assertEquals("hum", w.defaultSound());
        assertEquals(-36, w.levelDb());
        assertTrue(MaunaConfig.fromEnvironment(Map.of("MAUNA_WORKING_SOUND", "off")).toString()
                .contains("workingSounds=WorkingSounds[default=off, level=-30.0 dB, server=[]]"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> MaunaConfig.fromEnvironment(Map.of("MAUNA_WORKING_SOUNDS", "/no/such/folder")));
        assertTrue(e.getMessage().startsWith("MAUNA_WORKING_SOUNDS must be a folder of WAV files"), e.getMessage());
    }

    @Test
    void readsTheSpeakSpeedWithinItsRange() {
        assertEquals(0f, MaunaConfig.defaults().speakSpeed());
        assertEquals(1.15f, MaunaConfig.fromEnvironment(Map.of("MAUNA_SPEAK_SPEED", " 1.15 ")).speakSpeed());
        assertEquals(0.7f, MaunaConfig.fromEnvironment(Map.of("MAUNA_SPEAK_SPEED", "0.7")).speakSpeed());
        assertEquals(1.5f, MaunaConfig.fromEnvironment(Map.of("MAUNA_SPEAK_SPEED", "1.5")).speakSpeed());
        assertEquals(0f, MaunaConfig.fromEnvironment(Map.of("MAUNA_SPEAK_SPEED", " ")).speakSpeed());
        // what speed= takes, read as a float, the setting takes too
        assertEquals(1.5f, MaunaConfig.fromEnvironment(Map.of("MAUNA_SPEAK_SPEED", "1.500000001")).speakSpeed());
        assertEquals(1.5f, org.fornax4j.mauna.speak.SpeakParams.of(Map.of("speed", java.util.List.of("1.500000001")))
                .speed());
        for (String bad : java.util.List.of("0.69", "1.51", "0", "fast", "NaN")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> MaunaConfig.fromEnvironment(Map.of("MAUNA_SPEAK_SPEED", bad)), bad);
            assertTrue(e.getMessage().contains("MAUNA_SPEAK_SPEED") && e.getMessage().contains("0.7 to 1.5"),
                    e.getMessage());
        }
        assertThrows(IllegalArgumentException.class, () -> new MaunaConfig("127.0.0.1", 0, null, null,
                java.util.Set.of(), null, null, null, 8, 64, null, null, 2f));
    }
}
