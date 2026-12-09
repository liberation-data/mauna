package org.liberationdata.mauna.engine;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * {@link VoiceEngines} for protocol tests: fixed models, answers from functions, and a record of each call, so a test
 * can drive the sockets and REST routes without a GPU.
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

    @Override
    public List<VoiceModel> models() { return models; }

    @Override
    public Transcript transcribe(String model, float[] samples, int sampleRate, String language) {
        calls.add(new Call("transcribe", model, samples));
        known(model, VoiceModel.Kind.TRANSCRIPTION);
        return transcribe.apply(samples);
    }

    @Override
    public Audio speak(String model, String text, String voice, float speed) {
        calls.add(new Call("speak", model, text));
        known(model, VoiceModel.Kind.SPEECH);
        return speak.apply(text);
    }

    private void known(String model, VoiceModel.Kind kind) {
        if (models.stream().noneMatch(m -> m.id().equals(model) && m.kinds().contains(kind))) {
            throw new EngineException(EngineException.Reason.UNKNOWN_MODEL, "no " + kind + " model " + model, null);
        }
    }
}
