package org.fornax4j.mauna.speak;

import java.util.Arrays;

/**
 * A speak socket's working sound (mauna#40): whether one was asked for, whether it plays, and what of it is due. It
 * knows nothing of the socket: it hands back the frames to send, and {@link SpeakSession} sends every one it is given.
 * Sound and speech take turns: the sound plays only while speech is idle, and speech that begins fades it out under
 * its start, ending it or, for speech sent before the sound was asked for, pausing it. One sound taking over from
 * another fades the old one out under the new one's first frames, so a switch sends no more audio ahead than the
 * pacing does, and speech never waits behind more than that.
 *
 * <p>Not thread-safe: the session's queue runs it, one event at a time.
 */
final class WorkingPlayer {

    /** Where the sound is. */
    sealed interface Sound permits None, Waiting, Playing {}

    /** No sound asked for. */
    record None() implements Sound {}

    /**
     * Asked for, and waiting for the speech before it to be sent and played, or paused under speech.
     *
     * @param from  flushes from this sequence on end it: those sent before it are spoken first
     * @param until when it stops by itself, unless renewed
     */
    record Waiting(WorkingBed bed, int from, long until) implements Sound {}

    /**
     * Playing.
     *
     * @param started when it begins playing, where the speech before it ends: up to {@link SpeakSession#LEAD} after
     *                the tick that began it
     * @param sent    the samples of it sent since
     */
    record Playing(WorkingBed bed, int from, long until, long started, long sent) implements Sound {}

    private static final Sound NONE = new None();

    private final int rate, lead, most, fade, fadeIn;
    private Sound sound = NONE;
    /**
     * A fade-out still being mixed, and how much of it has been: under speech, or under the frames of a sound that took
     * over from another. Null once it all has.
     */
    private float[] fading;
    private int faded;
    /**
     * Whether any of the playing sound's bed has been sent: one never sent was never heard, so taking over from it owes
     * no fade, and switches made while a client stops reading don't pile their fades up, all to be mixed at once.
     */
    private boolean heard;

    /** @param rate the socket's sample rate */
    WorkingPlayer(int rate) {
        this.rate = rate;
        this.lead = SpeakSession.samples(SpeakSession.LEAD, rate);
        this.most = SpeakSession.samples(SpeakSession.LEAD.plus(SpeakSession.FRAME), rate);
        this.fade = SpeakSession.samples(SpeakSession.FADE, rate);
        this.fadeIn = SpeakSession.samples(SpeakSession.FADE_IN, rate);
    }

    /** Where the sound is. */
    Sound sound() { return sound; }

    /** Whether no sound is asked for. */
    boolean none() { return sound instanceof None; }

    /**
     * Asks for {@code loop}, until {@link SpeakSession#MAX_WORKING} from {@code now}. One playing plays on, renewed;
     * a playing one of another loop is faded out under the new one's first frames, which fade in where it left off.
     * The fade is mixed in, not sent ahead of them: sent ahead, it would put a fade's length more sound before the
     * next speech. One not yet playing is replaced, and waits for the speech before it.
     *
     * @param from the sequence of the next flush: it and those after end the sound
     */
    void start(short[] loop, int from, long now) {
        long until = now + SpeakSession.MAX_WORKING.toNanos();
        if (sound instanceof Playing p) {
            WorkingBed bed = p.bed();
            if (bed.loop() != loop) {
                if (heard) owe(bed.fadeOut(fade));
                heard = false;
                bed = new WorkingBed(loop);
                bed.fadeIn(fadeIn);
            }
            sound = new Playing(bed, from, until, p.started(), p.sent());
            return;
        }
        sound = new Waiting(new WorkingBed(loop), from, until);
    }

    /** Whether the sound asked for has run out its time, at {@code now}. */
    boolean expired(long now) {
        return switch (sound) {
            case None n -> false;
            case Waiting w -> now - w.until() >= 0;
            case Playing p -> now - p.until() >= 0;
        };
    }

    /**
     * A tick of the sound's pacing: a waiting sound begins once speech is idle and has played but for a
     * {@link SpeakSession#LEAD}, and a playing one hands back what is due, a lead ahead of where it plays, unless its
     * last frame still waits to be written.
     *
     * @param speechIdle whether the speech before it is all sent and written, and none is being spoken
     * @param toPlay     how long, in nanoseconds, until the audio sent so far has played: 0 if it has
     * @param written    whether the last frame of the sound sent has been written
     * @return the frame to send, or null
     */
    float[] tick(boolean speechIdle, long toPlay, boolean written, long now) {
        if (sound instanceof Waiting w) {
            // Sent sooner, it would only queue behind that speech at the client, and the next reply behind it.
            if (!speechIdle || toPlay >= SpeakSession.LEAD.toNanos()) return null;
            w.bed().fadeIn(fadeIn);
            sound = new Playing(w.bed(), w.from(), w.until(), now + toPlay, 0);
            heard = false;
        }
        if (!(sound instanceof Playing p) || !written) return null;
        // In whole seconds and the rest: nanoseconds times the rate would overflow after some days of renewals. Just
        // begun, before it plays, played is negative, under a lead, and only what plays by a lead from now is due.
        long played = now - p.started();
        long due = played / 1_000_000_000L * rate + played % 1_000_000_000L * rate / 1_000_000_000L + lead;
        long sent = p.sent();
        long behind = due - sent;
        if (behind <= 0) return null;
        // A client that fell behind reading lost that sound already: sent late, it would only pile up.
        if (behind > most) {
            sent = due - most;
            behind = most;
        }
        sound = new Playing(p.bed(), p.from(), p.until(), p.started(), sent + behind);
        heard = true;
        return mixFading(p.bed().next((int) behind));
    }

    /**
     * Speech of the flush {@code sequence} (-1 for a {@code Close}'s) is about to be sent. A playing sound fades out
     * under it, over {@link SpeakSession#FADE}: mixed into this chunk and, where it is shorter, the chunks after, so the
     * speech waits for none of it. Speech of a flush sent after the sound was asked for ends the sound; speech sent
     * before pauses it, to play on once that speech has played.
     *
     * @return the samples to send: {@code speech} itself where nothing is mixed in
     */
    float[] underSpeech(int sequence, float[] speech) {
        switch (sound) {
            case None n -> { }
            case Waiting w -> {
                if (sequence >= w.from() || sequence < 0) sound = NONE;
            }
            case Playing p -> {
                owe(p.bed().fadeOut(fade));
                sound = sequence >= p.from() || sequence < 0 ? NONE : new Waiting(p.bed(), p.from(), p.until());
            }
        }
        return fading == null ? speech : mixFading(speech.clone());
    }

    /** Mixes what is due of the fade still owed into {@code samples}, in place: they come back. */
    private float[] mixFading(float[] samples) {
        if (fading == null) return samples;
        int n = Math.min(samples.length, fading.length - faded);
        for (int i = 0; i < n; i++) samples[i] += fading[faded + i];
        faded += n;
        if (faded == fading.length) fading = null;
        return samples;
    }

    /**
     * Owes the fade {@code f}, with what is left of one still owed mixed into its start: a switch just before speech,
     * or two switches close together, still die away together rather than one cutting off the other.
     */
    private void owe(float[] f) {
        if (fading != null) {
            int left = fading.length - faded;
            float[] both = Arrays.copyOf(f, Math.max(f.length, left));
            for (int i = 0; i < left; i++) both[i] += fading[faded + i];
            f = both;
        }
        fading = f;
        faded = 0;
    }

    /**
     * The fade still owed where speech ended before it was all mixed in, to send just after that speech so the sound
     * still dies away to silence rather than stop on a step; null for none. Only speech shorter than the fade leaves
     * one. A fade owed while the sound plays is a switch's, still to be mixed under its next frames: none is handed
     * back then, so speech that brought no audio doesn't send it ahead of them.
     */
    float[] restOfFade() {
        if (fading == null || sound instanceof Playing) return null;
        float[] rest = Arrays.copyOfRange(fading, faded, fading.length);
        fading = null;
        return rest;
    }

    /**
     * Ends the sound with a fade: a playing one's fade, with what is left of a switch's, to send, or null where it
     * doesn't play. A fade still under speech carries on.
     */
    float[] fade() {
        float[] out = null;
        if (sound instanceof Playing p) {
            owe(p.bed().fadeOut(fade));
            out = fading;
            fading = null;
        }
        sound = NONE;
        return out;
    }

    /** Ends the sound at once, and any fade still under speech: the speech it was under was dropped. */
    void stop() {
        sound = NONE;
        fading = null;
    }
}
