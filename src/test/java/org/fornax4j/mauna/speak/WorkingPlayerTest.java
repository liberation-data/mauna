package org.fornax4j.mauna.speak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/** The working sound's own states and pacing, apart from a socket (mauna#40). */
class WorkingPlayerTest {

    private static final int RATE = 24000;
    /** Samples in LEAD, FRAME and FADE at 24 kHz. */
    private static final int LEAD = 2400, FRAME = 480, FADE = 2880;
    private static final long MS = 1_000_000;

    private final WorkingPlayer player = new WorkingPlayer(RATE);

    /** A loop at half of full scale, so a fade's every sample is known. */
    private static short[] steady() {
        short[] loop = new short[1000];
        Arrays.fill(loop, (short) 16384);
        return loop;
    }

    private void playing(short[] loop) {
        assertNull(player.start(loop, 1, 0, true));
        assertEquals(LEAD, player.tick(true, 0, true, 0).length);
    }

    @Test
    void itWaitsForSpeechThenPlaysALeadAheadAndAFrameAtATime() {
        assertTrue(player.none());
        assertNull(player.start(steady(), 0, 0, true));
        assertInstanceOf(WorkingPlayer.Waiting.class, player.sound());
        assertNull(player.tick(false, 0, true, 0), "speech isn't idle");
        assertInstanceOf(WorkingPlayer.Waiting.class, player.sound());
        float[] lead = player.tick(true, 0, true, 5 * MS);
        assertEquals(LEAD, lead.length);
        assertEquals(0f, lead[0], "it fades in");
        assertInstanceOf(WorkingPlayer.Playing.class, player.sound());
        assertNull(player.tick(true, 0, true, 5 * MS), "nothing more is due");
        assertNull(player.tick(true, 0, false, 25 * MS), "not while its last frame waits to be written");
        assertEquals(FRAME, player.tick(true, 0, true, 25 * MS).length);
    }

    /** It begins a lead before the speech before it has played, and its pacing counts from there (mauna#88). */
    @Test
    void itBeginsALeadBeforeTheSpeechBeforeItHasPlayed() {
        player.start(steady(), 0, 0, true);
        assertNull(player.tick(true, 3000 * MS, true, 0), "speech plays for three seconds yet");
        assertNull(player.tick(true, 100 * MS, true, 2900 * MS), "only a lead from its end");
        assertInstanceOf(WorkingPlayer.Waiting.class, player.sound());
        float[] first = player.tick(true, 80 * MS, true, 2920 * MS);
        assertEquals(FRAME, first.length, "what plays by a lead from now: 20 ms of it");
        assertEquals(0f, first[0], "it fades in");
        assertInstanceOf(WorkingPlayer.Playing.class, player.sound());
        assertEquals(3000 * MS, ((WorkingPlayer.Playing) player.sound()).started());
        assertEquals(FRAME, player.tick(true, 0, true, 2940 * MS).length);
        // 20 ms into it, LEAD + FRAME sent in all: a lead ahead of where it plays, as ever.
        assertEquals(LEAD - FRAME, player.tick(true, 0, true, 3020 * MS).length);
        assertFalse(player.expired(14_999 * MS), "its fifteen seconds still count from when it was asked for");
        assertTrue(player.expired(15_000 * MS));
    }

    @Test
    void aClientThatFellBehindGetsOnlyWhatIsDueNow() {
        playing(steady());
        assertEquals(LEAD + FRAME, player.tick(true, 0, true, 1000 * MS).length);
        assertEquals(FRAME, player.tick(true, 0, true, 1020 * MS).length);
    }

    @Test
    void speechWithNoSoundIsSentAsItIs() {
        float[] speech = new float[100];
        assertSame(speech, player.underSpeech(0, speech));
        assertNull(player.restOfFade());
    }

    @Test
    void laterSpeechEndsItAndEarlierSpeechPausesIt() {
        player.start(steady(), 1, 0, true);
        player.underSpeech(0, new float[10]);
        assertInstanceOf(WorkingPlayer.Waiting.class, player.sound(), "waiting, it waits on");
        playing(steady());
        player.underSpeech(0, new float[FADE]);
        assertInstanceOf(WorkingPlayer.Waiting.class, player.sound(), "paused under speech sent before it");
        assertEquals(LEAD, player.tick(true, 0, true, 0).length, "and plays on once speech is idle");
        player.underSpeech(1, new float[FADE]);
        assertTrue(player.none(), "ended by speech sent after it");
        playing(steady());
        player.underSpeech(-1, new float[FADE]);
        assertTrue(player.none(), "and by a Close's");
    }

    @Test
    void theFadeUnderSpeechCarriesAcrossChunksToZero() {
        playing(steady());
        float[] a = player.underSpeech(1, new float[1000]);
        float[] b = player.underSpeech(1, new float[5000]);
        for (int i = 0; i < 1000; i++) assertEquals(0.5f * (1f - (float) (i + 1) / FADE), a[i], 1e-6f);
        for (int i = 0; i < FADE - 1000; i++) {
            assertEquals(0.5f * (1f - (float) (1000 + i + 1) / FADE), b[i], 1e-6f);
        }
        assertEquals(0f, b[FADE - 1000 - 1]);
        for (int i = FADE - 1000; i < 5000; i++) assertEquals(0f, b[i]);
        float[] c = new float[10];
        assertSame(c, player.underSpeech(2, c), "once all mixed in, speech goes as it is");
        assertNull(player.restOfFade());
    }

    @Test
    void theRestOfAFadeLongerThanTheSpeechIsHandedBack() {
        playing(steady());
        player.underSpeech(1, new float[1000]);
        float[] rest = player.restOfFade();
        assertEquals(FADE - 1000, rest.length);
        assertEquals(0f, rest[rest.length - 1]);
        assertNull(player.restOfFade());
    }

    @Test
    void stopDropsTheFadeStillUnderSpeech() {
        playing(steady());
        player.underSpeech(1, new float[1000]);
        player.stop();
        assertNull(player.restOfFade());
        assertTrue(player.none());
    }

    @Test
    void fadeEndsItWithAFadeOnlyWhereItPlays() {
        player.start(steady(), 0, 0, true);
        assertNull(player.fade());
        assertTrue(player.none());
        playing(steady());
        float[] fade = player.fade();
        assertEquals(FADE, fade.length);
        assertEquals(0f, fade[FADE - 1]);
        assertTrue(player.none());
        assertNull(player.fade());
    }

    @Test
    void anotherLoopTakesOverAfterAFadeTheSameOneIsRenewed() {
        short[] one = steady(), other = steady();
        playing(one);
        assertNull(player.start(one, 2, 10_000 * MS, true), "the same loop plays on");
        assertFalse(player.expired(24_999 * MS));
        assertTrue(player.expired(25_000 * MS), "renewed: fifteen seconds from then");
        assertEquals(FADE, player.start(other, 2, 10_000 * MS, true).length);
        assertNull(player.start(one, 2, 10_000 * MS, false), "no fade while the last frame waits to be written");
        assertInstanceOf(WorkingPlayer.Playing.class, player.sound());
    }

    @Test
    void itExpiresFifteenSecondsOnEvenWaiting() {
        assertFalse(player.expired(0));
        player.start(steady(), 0, 0, true);
        assertFalse(player.expired(14_999 * MS));
        assertTrue(player.expired(15_000 * MS));
    }
}
