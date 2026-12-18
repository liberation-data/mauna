package org.fornax4j.mauna.speak;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.SplittableRandom;
import org.fornax4j.mauna.engine.Audio;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkingSoundsTest {

    /** {@code seconds} of noise at {@code rate}, at a quarter of full scale. */
    static Audio noise(double seconds, int rate) {
        SplittableRandom random = new SplittableRandom(1);
        float[] s = new float[(int) (seconds * rate)];
        for (int i = 0; i < s.length; i++) s[i] = (float) (random.nextDouble() * 0.5 - 0.25);
        return new Audio(s, rate);
    }

    /** {@code audio} as a WAV file. */
    static byte[] wav(Audio audio) {
        ByteBuffer pcm = SpeakSession.linear16(audio.samples());
        return SpeechRequest.wav(pcm, audio.sampleRate());
    }

    private static double rmsDb(short[] s) {
        double sum = 0;
        for (short x : s) sum += (x / 32768.0) * (x / 32768.0);
        return 20 * Math.log10(Math.sqrt(sum / s.length));
    }

    private static double peakDb(short[] s) {
        int peak = 0;
        for (short x : s) peak = Math.max(peak, Math.abs(x));
        return 20 * Math.log10(peak / 32768.0);
    }

    @ParameterizedTest
    @ValueSource(ints = {8000, 16000, 22050, 24000, 44100, 48000})
    void eachBuiltInSoundIsALoopAtTheRateAndLevel(int rate) {
        WorkingSounds sounds = WorkingSounds.DEFAULT;
        assertEquals(6 * rate, sounds.loop("typing", rate).length);
        assertEquals(8 * rate, sounds.loop("ambience", rate).length);
        assertEquals(8 * rate, sounds.loop("hum", rate).length);
        for (String name : WorkingSounds.BUILT_IN) {
            short[] loop = sounds.loop(name, rate);
            // At the level, or under it where a peak would pass PEAK_DB: never louder, never near silent.
            assertTrue(rmsDb(loop) <= WorkingSounds.DEFAULT_LEVEL_DB + 0.1, name + " " + rmsDb(loop));
            assertTrue(rmsDb(loop) > -45, name + " " + rmsDb(loop));
            assertTrue(peakDb(loop) <= WorkingSounds.PEAK_DB + 0.1, name + " " + peakDb(loop));
        }
        assertEquals(WorkingSounds.DEFAULT_LEVEL_DB, rmsDb(sounds.loop("hum", rate)), 0.2);
        assertEquals(WorkingSounds.DEFAULT_LEVEL_DB, rmsDb(sounds.loop("ambience", rate)), 0.2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ambience", "hum", "typing"})
    void aLoopRunsOnFromItsEndIntoItsStartWithNoStep(String name) {
        short[] loop = WorkingSounds.DEFAULT.loop(name, 24000);
        int largest = 0;
        for (int i = 1; i < loop.length; i++) largest = Math.max(largest, Math.abs(loop[i] - loop[i - 1]));
        int seam = Math.abs(loop[0] - loop[loop.length - 1]);
        assertTrue(seam <= largest, name + ": the seam's step " + seam + " is over the loop's largest " + largest);
    }

    @Test
    void theBuiltInSoundsAreTheSameEveryTimeAndKept() {
        assertArrayEquals(Synth.make("typing", 16000), Synth.make("typing", 16000));
        assertArrayEquals(Synth.make("ambience", 16000), Synth.make("ambience", 16000));
        assertSame(WorkingSounds.DEFAULT.loop("hum", 22050), WorkingSounds.DEFAULT.loop("hum", 22050));
        assertThrows(IllegalArgumentException.class, () -> WorkingSounds.DEFAULT.loop("cafe", 24000));
    }

    @Test
    void aLevelSetChangesEverySoundsLevel() {
        WorkingSounds quiet = WorkingSounds.of(null, "-40", null);
        assertEquals(-40, rmsDb(quiet.loop("ambience", 24000)), 0.2);
    }

    @Test
    void theDefaultsAreTypingAtMinus30WithNoneOfTheServersOwn() {
        WorkingSounds w = WorkingSounds.of(null, null, null);
        assertEquals("typing", w.defaultSound());
        assertEquals(-30, w.levelDb());
        assertTrue(w.server().isEmpty());
        assertTrue(w.on());
        assertEquals("typing, ambience, hum", w.names());
    }

    @Test
    void offTurnsThemOff() {
        WorkingSounds w = WorkingSounds.of("Off", null, null);
        assertFalse(w.on());
        assertNull(w.defaultSound());
    }

    @Test
    void aBadSettingIsRefusedByName() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> WorkingSounds.of("jingle", null, null))
                .getMessage().startsWith("MAUNA_WORKING_SOUND must be off, or one of typing, ambience, hum"));
        for (String level : new String[] {"loud", "-60", "-6", "NaN"})
            assertTrue(assertThrows(IllegalArgumentException.class, () -> WorkingSounds.of(null, level, null))
                    .getMessage().startsWith("MAUNA_WORKING_LEVEL must be -50 to -12"), level);
        assertThrows(IllegalArgumentException.class, () -> new WorkingSounds("typing", -30,
                Map.of("hum", noise(1, 8000))));
        assertThrows(IllegalArgumentException.class, () -> new WorkingSounds("cafe", -30, Map.of()));
    }

    @Test
    void aFolderOfWavFilesGivesTheServersOwnSounds(@TempDir Path dir) throws Exception {
        Files.write(dir.resolve("cafe.wav"), wav(noise(2, 16000)));
        Files.write(dir.resolve("Hold-Tune.WAV"), wav(noise(1, 8000)));
        Files.writeString(dir.resolve("notes.txt"), "not a sound");
        WorkingSounds w = WorkingSounds.of("cafe", null, dir.toString());
        assertEquals("cafe", w.defaultSound());
        assertEquals(java.util.Set.of("cafe", "hold-tune"), w.server().keySet());
        assertEquals("typing, ambience, hum, cafe, hold-tune", w.names());
        short[] loop = w.loop("cafe", 24000);
        // Resampled to the socket's rate, less the quarter-second crossfaded into its start.
        assertEquals(2 * 24000 - 6000, loop.length);
        assertEquals(-30, rmsDb(loop), 0.2);
    }

    @Test
    void aFileThatCantBeASoundIsRefusedAtStart(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("long.wav");
        Files.write(f, wav(noise(31, 8000)));
        assertTrue(refused(dir).endsWith("long.wav is over 30 seconds"), refused(dir));
        Files.delete(f);
        Files.write(dir.resolve("blip.wav"), wav(noise(0.2, 8000)));
        assertTrue(refused(dir).endsWith("blip.wav is under 0.5 seconds"), refused(dir));
        Files.delete(dir.resolve("blip.wav"));
        Files.write(dir.resolve("quiet.wav"), wav(new Audio(new float[8000], 8000)));
        assertTrue(refused(dir).endsWith("quiet.wav is silent"), refused(dir));
        Files.delete(dir.resolve("quiet.wav"));
        Files.write(dir.resolve("broken.wav"), "RIFF....WAVEjunk".getBytes());
        assertTrue(refused(dir).contains("broken.wav isn't read"), refused(dir));
        Files.delete(dir.resolve("broken.wav"));
        Files.write(dir.resolve("typing.wav"), wav(noise(1, 8000)));
        assertTrue(refused(dir).contains("typing.wav can't name a sound"), refused(dir));
        Files.delete(dir.resolve("typing.wav"));
        // "none" stops the sound, so a sound of that name could never play.
        Files.write(dir.resolve("none.wav"), wav(noise(1, 8000)));
        assertTrue(refused(dir).contains("none.wav can't name a sound"), refused(dir));
        Files.delete(dir.resolve("none.wav"));
        assertThrows(IllegalArgumentException.class,
                () -> new WorkingSounds(null, WorkingSounds.DEFAULT_LEVEL_DB, Map.of("none", noise(1, 8000))));
        Files.write(dir.resolve("cafe.wav"), wav(noise(1, 8000)));
        Files.write(dir.resolve("CAFE.wav"), wav(noise(1, 8000)));
        if (Files.list(dir).count() == 2)   // a file system that tells names apart by case
            assertTrue(refused(dir).contains("two files name the sound \"cafe\""), refused(dir));
        Files.delete(dir.resolve("cafe.wav"));
        Files.deleteIfExists(dir.resolve("CAFE.wav"));
        Files.write(dir.resolve("café.wav"), wav(noise(1, 8000)));
        assertTrue(refused(dir).contains("café.wav can't name a sound"), refused(dir));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> WorkingSounds.of(null, null, dir.resolve("none").toString())).getMessage()
                .startsWith("MAUNA_WORKING_SOUNDS must be a folder of WAV files"));
    }

    private static String refused(Path dir) {
        return assertThrows(IllegalArgumentException.class, () -> WorkingSounds.of(null, null, dir.toString()))
                .getMessage();
    }

    @Test
    void namesAreShortLowerCaseWords() {
        assertTrue(WorkingSounds.validName("cafe_2-b"));
        assertFalse(WorkingSounds.validName("Cafe"));
        assertFalse(WorkingSounds.validName(""));
        assertFalse(WorkingSounds.validName("a".repeat(33)));
        assertFalse(WorkingSounds.validName(null));
    }

    @Test
    void aCrossfadeBlendsTheEndIntoTheStart() {
        float[] s = {0, 0, 0, 0, 1, 1};
        float[] out = WorkingSounds.crossfaded(s, 2);
        assertEquals(4, out.length);
        assertEquals(1f, out[0], 1e-6);   // all end at the seam
        assertEquals(Math.sin(Math.PI / 4) * 0 + Math.cos(Math.PI / 4), out[1], 1e-6);
    }
}
