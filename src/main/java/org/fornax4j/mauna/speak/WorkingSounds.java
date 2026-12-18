package org.fornax4j.mauna.speak;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.fornax4j.mauna.audio.AudioDecoder;
import org.fornax4j.mauna.audio.Resampler;
import org.fornax4j.mauna.engine.Audio;

/**
 * The working sounds a speak socket may play while a voice agent is busy (mauna#40): the built-in ones, generated in
 * code ({@code typing}, {@code ambience}, {@code hum}), and the server's own, read from a folder of WAV files at start.
 * Each is a loop that repeats without a seam, at one level. A socket's client may add its own for that socket
 * ({@link #loop(Audio, int, double)}). Loops are made at the rate a socket asks for, and the latest few are kept.
 *
 * @param defaultSound the sound a {@code StartWorking} naming none plays, or null when the server plays none: then
 *                     {@code StartWorking} is refused
 * @param levelDb      the level every sound plays at, as RMS in dB below full scale
 * @param server       the server's own sounds, by name, each at the rate its file had
 */
public record WorkingSounds(String defaultSound, double levelDb, Map<String, Audio> server) {

    /** Keystrokes on a quiet keyboard. */
    public static final String TYPING = "typing";
    /** A quiet room's tone. */
    public static final String AMBIENCE = "ambience";
    /** A soft, low two-note hum. */
    public static final String HUM = "hum";
    /** The built-in sounds. */
    public static final Set<String> BUILT_IN = Set.of(TYPING, AMBIENCE, HUM);
    /** Not a sound: {@code StartWorking} naming it stops the sound, so no sound may take it as its name. */
    public static final String NONE = "none";

    /** The level unless set: quiet under speech, which is usually 10 to 20 dB louder. */
    public static final double DEFAULT_LEVEL_DB = -30;
    /** The quietest level that may be set. */
    static final double MIN_LEVEL_DB = -50;
    /** The loudest level that may be set: louder would compete with the speech it fills in for. */
    static final double MAX_LEVEL_DB = -12;
    /** No peak goes above this, whatever the level: sparse sounds such as keystrokes have high peaks for their RMS. */
    static final double PEAK_DB = -6;

    /** The longest a sound's file or clip may be. */
    public static final double MAX_SECONDS = 30;
    /** The shortest: a loop shorter than this is heard as a buzz or a stutter. */
    public static final double MIN_SECONDS = 0.5;
    /** The largest file the server reads for one sound. */
    static final long MAX_FILE_BYTES = 16 << 20;

    /** The server's defaults: typing, at {@link #DEFAULT_LEVEL_DB}, with none of its own. */
    public static final WorkingSounds DEFAULT = new WorkingSounds(TYPING, DEFAULT_LEVEL_DB, Map.of());

    /** How many loops are kept made, each a sound at one rate. */
    private static final int KEPT = 24;

    /**
     * A loop made: a sound's name, its source (null for a built-in one; a server's {@link Audio}, which equals only
     * itself, as its samples are an array), the rate and the level.
     */
    private record Made(String name, Audio source, int rate, double levelDb) {}

    /** Loops made, the latest {@link #KEPT}. Shared, so a busy server makes each once. */
    private static final Map<Made, short[]> MADE = new LinkedHashMap<>(KEPT, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Made, short[]> eldest) { return size() > KEPT; }
    };

    /**
     * @throws IllegalArgumentException for a level outside {@link #MIN_LEVEL_DB} to {@link #MAX_LEVEL_DB}, a server
     *                                  sound named as a built-in one, {@link #NONE} or not as {@link #validName} allows,
     *                                  or a default
     *                                  sound that is neither built in nor the server's
     */
    public WorkingSounds {
        if (!(levelDb >= MIN_LEVEL_DB && levelDb <= MAX_LEVEL_DB))
            throw new IllegalArgumentException("the working sounds' level must be " + (int) MIN_LEVEL_DB + " to "
                    + (int) MAX_LEVEL_DB + " dB, not " + levelDb);
        server = Map.copyOf(new TreeMap<>(server));
        for (String name : server.keySet()) {
            if (!validName(name))
                throw new IllegalArgumentException("a working sound's name is 1 to 32 lower-case letters, digits, - or _,"
                        + " not \"" + name + "\"");
            if (BUILT_IN.contains(name)) throw new IllegalArgumentException("\"" + name + "\" is a built-in sound");
            if (name.equals(NONE)) throw new IllegalArgumentException("\"none\" stops the sound: it can't name one");
        }
        if (defaultSound != null && !BUILT_IN.contains(defaultSound) && !server.containsKey(defaultSound))
            throw new IllegalArgumentException("there is no working sound \"" + defaultSound + "\": "
                    + String.join(", ", names(server)));
    }

    /**
     * From the environment's settings, any of them null for its default.
     *
     * @param sound  the default sound's name, or {@code off} for none
     * @param level  the level in dB, from {@link #MIN_LEVEL_DB} to {@link #MAX_LEVEL_DB}
     * @param folder a folder of WAV files, each a sound named by its file's name without {@code .wav}
     * @throws IllegalArgumentException naming the setting, for any value refused, or a file that can't be read as a
     *                                  sound
     */
    public static WorkingSounds of(String sound, String level, String folder) {
        double db = DEFAULT_LEVEL_DB;
        if (level != null) {
            try {
                db = Double.parseDouble(level.strip());
            } catch (NumberFormatException e) {
                db = Double.NaN;
            }
            if (!(db >= MIN_LEVEL_DB && db <= MAX_LEVEL_DB))
                throw new IllegalArgumentException("MAUNA_WORKING_LEVEL must be " + (int) MIN_LEVEL_DB + " to "
                        + (int) MAX_LEVEL_DB + " (dB), not \"" + level + "\"");
        }
        Map<String, Audio> server = folder == null ? Map.of() : read(Path.of(folder.strip()));
        String chosen = sound == null ? TYPING : sound.strip().toLowerCase(Locale.ROOT);
        if (chosen.equals("off")) chosen = null;
        else if (!BUILT_IN.contains(chosen) && !server.containsKey(chosen))
            throw new IllegalArgumentException("MAUNA_WORKING_SOUND must be off, or one of "
                    + String.join(", ", names(server)) + ", not \"" + sound + "\"");
        return new WorkingSounds(chosen, db, server);
    }

    /** The server's sounds in {@code folder}: its {@code .wav} files, each checked as a sound. */
    private static Map<String, Audio> read(Path folder) {
        if (!Files.isDirectory(folder))
            throw new IllegalArgumentException("MAUNA_WORKING_SOUNDS must be a folder of WAV files: " + folder
                    + " isn't one");
        Map<String, Audio> sounds = new TreeMap<>();
        try (Stream<Path> files = Files.list(folder)) {
            for (Path f : files.sorted().toList()) {
                String file = f.getFileName().toString();
                if (!file.toLowerCase(Locale.ROOT).endsWith(".wav") || !Files.isRegularFile(f)) continue;
                String name = file.substring(0, file.length() - 4).toLowerCase(Locale.ROOT);
                if (!validName(name) || BUILT_IN.contains(name) || name.equals(NONE))
                    throw new IllegalArgumentException("MAUNA_WORKING_SOUNDS: " + file + " can't name a sound: a name is"
                            + " 1 to 32 lower-case letters, digits, - or _, and not typing, ambience, hum or none");
                if (sounds.containsKey(name))
                    throw new IllegalArgumentException("MAUNA_WORKING_SOUNDS: two files name the sound \"" + name
                            + "\": names are taken in lower case");
                if (Files.size(f) > MAX_FILE_BYTES)
                    throw new IllegalArgumentException("MAUNA_WORKING_SOUNDS: " + file + " is over "
                            + (MAX_FILE_BYTES >> 20) + " MB");
                Audio audio;
                try {
                    audio = AudioDecoder.wav(Files.readAllBytes(f));
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("MAUNA_WORKING_SOUNDS: " + file + " isn't read: "
                            + e.getMessage(), e);
                }
                String refused = refusal(audio);
                if (refused != null) throw new IllegalArgumentException("MAUNA_WORKING_SOUNDS: " + file + " " + refused);
                sounds.put(name, audio);
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("MAUNA_WORKING_SOUNDS: " + folder + " can't be read: " + e.getMessage(), e);
        }
        return sounds;
    }

    /** Why {@code audio} can't be a working sound, as the end of a sentence naming it, or null if it can. */
    static String refusal(Audio audio) {
        double seconds = (double) audio.samples().length / audio.sampleRate();
        if (seconds > MAX_SECONDS) return "is over " + (int) MAX_SECONDS + " seconds";
        if (seconds < MIN_SECONDS) return "is under " + MIN_SECONDS + " seconds";
        double peak = 0;
        for (float s : audio.samples()) peak = Math.max(peak, Math.abs(s));
        if (peak < 1e-4) return "is silent";
        return null;
    }

    /** Whether {@code name} may name a sound: 1 to 32 lower-case letters, digits, {@code -} or {@code _}. */
    public static boolean validName(String name) { return name != null && name.matches("[a-z0-9_-]{1,32}"); }

    /** Whether the server plays working sounds at all. */
    public boolean on() { return defaultSound != null; }

    /** Whether {@code name} is built in or the server's. */
    public boolean has(String name) { return BUILT_IN.contains(name) || server.containsKey(name); }

    /** The sounds' names, built-in first, for a refusal to list. */
    public String names() { return String.join(", ", names(server)); }

    private static java.util.List<String> names(Map<String, Audio> server) {
        java.util.List<String> all = new java.util.ArrayList<>(java.util.List.of(TYPING, AMBIENCE, HUM));
        all.addAll(new TreeMap<>(server).keySet());
        return all;
    }

    /**
     * A built-in or server sound's loop at {@code rate}, as 16-bit samples, at this server's level.
     *
     * @throws IllegalArgumentException for a name that is neither
     */
    public short[] loop(String name, int rate) {
        if (!has(name)) throw new IllegalArgumentException("there is no working sound \"" + name + "\"");
        Made key = new Made(name, server.get(name), rate, levelDb);
        synchronized (MADE) {
            short[] made = MADE.get(key);
            if (made != null) return made;
        }
        short[] made = BUILT_IN.contains(name) ? pcm(level(Synth.make(name, rate), levelDb))
                : loop(server.get(name), rate, levelDb);
        synchronized (MADE) {
            MADE.put(key, made);
        }
        return made;
    }

    /**
     * {@code audio} as a loop at {@code rate} and {@code levelDb}: resampled, its end crossfaded into its start so it
     * repeats without a click, and evened to the level.
     */
    static short[] loop(Audio audio, int rate, double levelDb) {
        float[] at = Resampler.resample(audio.samples(), audio.sampleRate(), rate);
        int fade = Math.min(rate / 4, at.length / 4);
        return pcm(level(crossfaded(at, fade), levelDb));
    }

    /**
     * {@code samples} shortened by {@code fade}, their last {@code fade} samples blended into their first with equal
     * power, so the end runs on into the start: the loop's seam is where the original's end was.
     */
    static float[] crossfaded(float[] samples, int fade) {
        if (fade <= 0) return samples;
        int n = samples.length - fade;
        float[] out = java.util.Arrays.copyOf(samples, n);
        for (int i = 0; i < fade; i++) {
            double w = (double) i / fade;
            out[i] = (float) (samples[i] * Math.sin(w * Math.PI / 2) + samples[n + i] * Math.cos(w * Math.PI / 2));
        }
        return out;
    }

    /** {@code samples} scaled to {@code levelDb} RMS, or less where that would put a peak over {@link #PEAK_DB}. */
    static float[] level(float[] samples, double levelDb) {
        double sum = 0, peak = 0;
        for (float s : samples) {
            sum += (double) s * s;
            peak = Math.max(peak, Math.abs(s));
        }
        if (peak == 0) return samples;
        double rms = Math.sqrt(sum / samples.length);
        double gain = Math.min(Math.pow(10, levelDb / 20) / rms, Math.pow(10, PEAK_DB / 20) / peak);
        float[] out = new float[samples.length];
        for (int i = 0; i < out.length; i++) out[i] = (float) (samples[i] * gain);
        return out;
    }

    /** Samples as 16-bit, clipped. */
    static short[] pcm(float[] samples) {
        short[] out = new short[samples.length];
        for (int i = 0; i < out.length; i++)
            out[i] = (short) Math.round(Math.max(-1f, Math.min(1f, samples[i])) * 32767f);
        return out;
    }

    @Override
    public String toString() {
        return "WorkingSounds[default=" + (defaultSound == null ? "off" : defaultSound) + ", level=" + levelDb
                + " dB, server=" + server.keySet() + "]";
    }
}
