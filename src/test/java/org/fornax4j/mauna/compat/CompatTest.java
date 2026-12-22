package org.fornax4j.mauna.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.mauna.Mauna;
import org.fornax4j.mauna.MaunaConfig;
import org.fornax4j.mauna.engine.Audio;
import org.fornax4j.mauna.engine.ListenEvent;
import org.fornax4j.mauna.engine.ListenOptions;
import org.fornax4j.mauna.engine.Transcript;
import org.fornax4j.mauna.engine.TranscriptionStream;
import org.fornax4j.mauna.engine.VoiceEngines;
import org.fornax4j.mauna.engine.VoiceModel;

/**
 * Deepgram's and OpenAI's own SDKs, Python and JavaScript, run against a Mauna: each script under {@code compat/} uses
 * the SDK as a client of that provider would, and fails on any answer the SDK can't read or that isn't what Mauna was
 * scripted to say. Deepgram's drive {@code /v1/listen}, {@code /v1/speak} and the management API; OpenAI's drive the
 * Realtime transcription session at {@code /v1/realtime} and its {@code client_secrets}. Mauna runs on
 * {@link ScriptedEngines}, so what is tested is the API, not a model, and nothing reaches either provider: the scripts'
 * base URLs are the Mauna on loopback.
 *
 * <p>Tagged {@code compat}: it needs uv and Node, and downloads the SDKs the first time, so it runs as
 * {@code ./gradlew compatTest} rather than in the build.
 */
@Tag("compat")
class CompatTest {

    /** The master key the scripts are given. */
    static final String MASTER = "compat-master-key";
    /** What the scripted engine hears in any audio: the scripts check for it. */
    static final String HEARD = "hello from mauna";

    @TempDir
    Path data;

    private static final Path ROOT = Path.of(System.getProperty("user.dir"));

    @Test
    void deepgramsPythonSdk() throws Exception {
        Path dir = ROOT.resolve("compat/python");
        run(dir, List.of("uv", "run", "--frozen", "--quiet", "python", "-I", "check.py"));
    }

    @Test
    void deepgramsJavaScriptSdk() throws Exception {
        Path dir = ROOT.resolve("compat/js");
        // --ignore-scripts: nothing the SDK's dependencies ship runs at install.
        exec(dir, List.of("npm", "ci", "--ignore-scripts", "--no-audit", "--no-fund", "--silent"), Map.of());
        run(dir, List.of("node", "check.mjs"));
    }

    @Test
    void openaisPythonSdk() throws Exception {
        Path dir = ROOT.resolve("compat/openai-python");
        run(dir, List.of("uv", "run", "--frozen", "--quiet", "python", "-I", "check.py"));
    }

    @Test
    void openaisJavaScriptSdk() throws Exception {
        Path dir = ROOT.resolve("compat/openai-js");
        exec(dir, List.of("npm", "ci", "--ignore-scripts", "--no-audit", "--no-fund", "--silent"), Map.of());
        run(dir, List.of("node", "check.mjs"));
    }

    private void run(Path dir, List<String> command) throws Exception {
        try (Mauna m = Mauna.start(new MaunaConfig("127.0.0.1", 0, MASTER, null, Set.of(), null, null, data),
                new ScriptedEngines())) {
            exec(dir, command, Map.of("MAUNA_URL", m.url(), "MAUNA_KEY", MASTER, "MAUNA_HEARD", HEARD));
        }
    }

    private static void exec(Path dir, List<String> command, Map<String, String> env) throws Exception {
        // To a file, not a pipe: reading a pipe to its end would wait out a hung script, and the timeout never come.
        Path log = Files.createTempFile("compat", ".log");
        try {
            exec(dir, command, env, log);
        } finally {
            Files.deleteIfExists(log);   // a script that fails to start leaves no log behind either
        }
    }

    private static void exec(Path dir, List<String> command, Map<String, String> env, Path log) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile());
        // Only what the script is given: never a real key, token or base URL, which the SDKs would read from these.
        pb.environment().keySet().removeIf(name -> name.startsWith("DEEPGRAM_") || name.startsWith("OPENAI_"));
        pb.environment().putAll(env);
        Process p = pb.start();
        boolean done = p.waitFor(5, TimeUnit.MINUTES);
        if (!done) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);   // uv's python, npm's node
            p.destroyForcibly().waitFor();
        }
        String out = Files.readString(log, StandardCharsets.UTF_8);
        if (!done) throw new IOException(command + " timed out:\n" + out);
        System.out.println(out);
        assertEquals(0, p.exitValue(), command + " failed:\n" + out);
    }

    /**
     * Engines that hear {@link #HEARD} in any audio and speak a short tone, so the scripts can check what comes back.
     * A stream gives a partial result for each stretch of audio fed and a final one when it finishes.
     */
    static final class ScriptedEngines implements VoiceEngines {

        private static final Transcript TRANSCRIPT = new Transcript(HEARD, "en", List.of(
                new Transcript.Word("hello", 0.0, 0.3, 0.99), new Transcript.Word("from", 0.3, 0.5, 0.98),
                new Transcript.Word("mauna", 0.5, 0.9, 0.97)));

        @Override
        public List<VoiceModel> models() {
            return List.of(new VoiceModel("nova-3", Set.of(VoiceModel.Kind.TRANSCRIPTION), true),
                    new VoiceModel("kokoro", Set.of(VoiceModel.Kind.SPEECH), true,
                            List.of(new org.fornax4j.mauna.engine.Voice("af_heart", "en-US", "female"))));
        }

        @Override
        public Transcript transcribe(String model, float[] samples, int sampleRate, String language) {
            return TRANSCRIPT;
        }

        @Override
        public Audio speak(String model, String text, String voice, float speed, int sampleRate) {
            int rate = sampleRate == 0 ? 24_000 : sampleRate;
            float[] tone = new float[rate / 4];
            for (int i = 0; i < tone.length; i++) tone[i] = (float) (0.2 * Math.sin(2 * Math.PI * 440 * i / rate));
            return new Audio(tone, rate);
        }

        @Override
        public TranscriptionStream listen(String model, ListenOptions options, Consumer<ListenEvent> onEvent) {
            return new TranscriptionStream() {
                private long samples;
                private boolean started;

                private double now() { return (double) samples / options.sampleRate(); }

                @Override
                public void feed(float[] fed) {
                    samples += fed.length;
                    if (!started) {
                        started = true;
                        onEvent.accept(new ListenEvent.SpeechStarted(0));
                    }
                    onEvent.accept(new ListenEvent.Partial("hello", 0, now()));
                }

                @Override
                public CompletableFuture<Void> finish() {
                    onEvent.accept(new ListenEvent.Final(TRANSCRIPT, 0, now(), true));
                    return CompletableFuture.completedFuture(null);
                }

                @Override
                public void close() {}
            };
        }
    }
}
