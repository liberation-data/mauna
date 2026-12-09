package org.liberationdata.mauna;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
        assertEquals("MaunaConfig[host=127.0.0.1, port=0, masterKey=set, listenModel=null, allowedOrigins=[], speakModel=null, speakVoice=null]", s);
    }
}
