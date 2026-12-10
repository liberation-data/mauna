package org.liberationdata.mauna.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Speaker;
import org.liberationdata.fornax.api.Speech;

/**
 * {@link VoiceEngines} for protocol tests: fixed models (with any voices a test gives them), answers from functions, and
 * a record of each call, so a test can drive the sockets and REST routes without a GPU.
 */
public final class FakeVoiceEngines implements VoiceEngines {

    /** One call, as the engines saw it. */
    public record Call(String method, String model, Object input) {}

    private final List<VoiceModel> models;
    private volatile Function<float[], Transcript> transcribe = samples -> new Transcript("", null, List.of());
    private volatile Function<String, Audio> speak = text -> new Audio(new float[0], 24000);
    private final List<Call> calls = new CopyOnWriteArrayList<>();

    public FakeVoiceEngines(List<VoiceModel> models) { this.models = List.copyOf(models); }

    /** Answers transcriptions with this; it may throw an {@link EngineException}. */
    public FakeVoiceEngines transcribing(Function<float[], Transcript> answer) {
        this.transcribe = answer;
        return this;
    }

    /** Answers speech with this; it may throw an {@link EngineException}. */
    public FakeVoiceEngines speaking(Function<String, Audio> answer) {
        this.speak = answer;
        return this;
    }

    public List<Call> calls() { return new ArrayList<>(calls); }

    private final List<String> voices = new CopyOnWriteArrayList<>();

    private final List<Integer> rates = new CopyOnWriteArrayList<>();

    private final List<Float> speeds = new CopyOnWriteArrayList<>();

    private final List<Optional<String>> languages = new CopyOnWriteArrayList<>();

    /** The language each transcribe call asked for, in order: empty to detect it. */
    public List<Optional<String>> languages() { return new ArrayList<>(languages); }

    /** The voice each speech call asked for, null for the model's default, in order. */
    public List<String> voices() { return new ArrayList<>(voices); }

    /** A live stream a test drives: it records what it's fed, and the test sends its events. */
    public static final class FakeStream implements TranscriptionStream {
        public final ListenOptions options;
        private final Consumer<ListenEvent> onEvent;
        private final List<float[]> fed = new CopyOnWriteArrayList<>();
        private volatile Runnable onFinish = () -> {};
        private volatile Runnable onFeed = () -> {};
        private volatile Runnable onClose = () -> {};
        private volatile boolean closed;
        private volatile int finishes;

        FakeStream(ListenOptions options, Consumer<ListenEvent> onEvent) {
            this.options = options;
            this.onEvent = onEvent;
        }

        /** Sends an event, as the engine would, unless closed. */
        public void emit(ListenEvent event) {
            if (!closed) onEvent.accept(event);
        }

        private volatile java.util.function.Supplier<CompletableFuture<Void>> finishing =
                () -> CompletableFuture.completedFuture(null);

        /** What {@link #finish()} returns: a future the test completes, say. */
        public void finishing(java.util.function.Supplier<CompletableFuture<Void>> f) { this.finishing = f; }

        /** What {@link #finish()} does before it completes: emit the final it causes, say. */
        public void onFinish(Runnable action) { this.onFinish = action; }

        /** What {@link #feed} does first: emit an event as it takes the audio, or wait for the engine's lock. */
        public void onFeed(Runnable action) { this.onFeed = action; }

        /** What {@link #close()} does first: wait for the engine's lock, or throw as a broken engine would. */
        public void onClose(Runnable action) { this.onClose = action; }

        public int samplesFed() { return fed.stream().mapToInt(f -> f.length).sum(); }

        public List<float[]> fed() { return List.copyOf(fed); }

        public boolean closed() { return closed; }

        public int finishes() { return finishes; }

        @Override
        public void feed(float[] samples) {
            onFeed.run();
            if (!closed) fed.add(samples);
        }

        @Override
        public CompletableFuture<Void> finish() {
            finishes++;
            onFinish.run();
            return finishing.get();
        }

        @Override
        public void close() {
            onClose.run();
            closed = true;
        }
    }

    private final List<FakeStream> streams = new CopyOnWriteArrayList<>();
    private volatile RuntimeException listenFailure;
    private volatile Runnable onListen = () -> {};

    /** Runs this as each stream opens: a slow engine's open, say. */
    public FakeVoiceEngines onListen(Runnable action) {
        this.onListen = action;
        return this;
    }

    /** Makes {@link #listen} throw this: an {@link EngineException}, or anything else as an engine's bug would. */
    public FakeVoiceEngines failingToListen(RuntimeException failure) {
        this.listenFailure = failure;
        return this;
    }

    /** One streamed speech call a test drives: it sends chunks and completes it. */
    public static final class FakeSpeech {
        public final String text;
        public final VoiceEngines.Delivery future = new VoiceEngines.Delivery();
        private final Consumer<Audio> onChunk;

        FakeSpeech(String text, Consumer<Audio> onChunk) {
            this.text = text;
            this.onChunk = onChunk;
        }

        /** Hands over a chunk, as the engine would, unless cancelled. */
        public void chunk(Audio a) { future.deliver(() -> onChunk.accept(a)); }

        public void done() { future.complete(null); }
    }

    private final List<FakeSpeech> speeches = new CopyOnWriteArrayList<>();
    private volatile boolean scriptedSpeech;
    private volatile Throwable speakStreamFailure;

    /** Makes {@link #speakStream} throw this, unchecked, before it returns a future: an engine's bug, say. */
    public FakeVoiceEngines failingToStartSpeech(Throwable failure) {
        this.speakStreamFailure = failure;
        return this;
    }

    /** Makes {@link #speakStream} hand each call to the test ({@link #speeches()}) instead of speaking at once. */
    public FakeVoiceEngines scriptingSpeech() {
        this.scriptedSpeech = true;
        return this;
    }

    /** The streamed speech calls made, in order. */
    public List<FakeSpeech> speeches() { return List.copyOf(speeches); }

    @Override
    public CompletableFuture<Void> speakStream(String model, String text, String voice, float speed, int sampleRate,
            Consumer<Audio> onChunk) {
        if (speakStreamFailure instanceof RuntimeException e) throw e;
        if (speakStreamFailure instanceof Error e) throw e;
        if (!scriptedSpeech) return VoiceEngines.super.speakStream(model, text, voice, speed, sampleRate, onChunk);
        calls.add(new Call("speakStream", model, text));
        voices.add(voice);
        rates.add(sampleRate);
        speeds.add(speed);
        FakeSpeech s = new FakeSpeech(text, onChunk);
        speeches.add(s);
        return s.future;
    }

    /** The streams opened, in order. */
    public List<FakeStream> streams() { return List.copyOf(streams); }

    @Override
    public TranscriptionStream listen(String model, ListenOptions options, Consumer<ListenEvent> onEvent) {
        calls.add(new Call("listen", model, options));
        onListen.run();
        if (listenFailure != null) throw listenFailure;
        known(model, VoiceModel.Kind.TRANSCRIPTION);
        FakeStream s = new FakeStream(options, onEvent);
        streams.add(s);
        return s;
    }

    @Override
    public List<VoiceModel> models() { return models; }

    @Override
    public Transcript transcribe(String model, float[] samples, int sampleRate, String language) {
        calls.add(new Call("transcribe", model, samples));
        languages.add(Optional.ofNullable(language));
        known(model, VoiceModel.Kind.TRANSCRIPTION);
        return transcribe.apply(samples);
    }

    @Override
    public Audio speak(String model, String text, String voice, float speed, int sampleRate) {
        calls.add(new Call("speak", model, text));
        voices.add(voice);
        rates.add(sampleRate);
        speeds.add(speed);
        known(model, VoiceModel.Kind.SPEECH);
        Audio own = speak.apply(text);
        // Resampled as Fornax4j does it, through Speaker's own default, so the audio comes at the rate asked, as an
        // engine's must.
        Speaker speaker = new Speaker() {
            @Override public String id() { return model; }
            @Override public Set<Capability> capabilities() { return Set.of(Capability.SPEECH); }
            @Override public Speech speak(String t, String v, float s) { return new Speech(own.samples(), own.sampleRate()); }
        };
        Speech s = speaker.speak(text, voice, speed, sampleRate);
        return new Audio(s.samples(), s.sampleRate());
    }

    /** The sample rate each speak call asked for, in order: 0 for the model's own. */
    public List<Integer> rates() { return new ArrayList<>(rates); }

    /** The speed each speak call asked for, in order: 0 for the model's own pace. */
    public List<Float> speeds() { return new ArrayList<>(speeds); }

    private void known(String model, VoiceModel.Kind kind) {
        if (models.stream().noneMatch(m -> m.id().equals(model) && m.kinds().contains(kind))) {
            throw new EngineException(EngineException.Reason.UNKNOWN_MODEL, "no " + kind + " model " + model, null);
        }
    }
}
