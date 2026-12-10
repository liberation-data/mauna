package org.liberationdata.mauna.engine;

import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.api.Fornax;
import org.liberationdata.fornax.api.ModelFailedException;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.ModelRefusedException;
import org.liberationdata.fornax.api.NoRoomException;
import org.liberationdata.fornax.api.NotLoadedException;
import org.liberationdata.fornax.api.ServerFailedException;
import org.liberationdata.fornax.api.ServerRefusedException;
import org.liberationdata.fornax.api.ServerUnreachableException;
import org.liberationdata.fornax.api.Speaker;
import org.liberationdata.fornax.api.Speech;
import org.liberationdata.fornax.api.Transcriber;
import org.liberationdata.fornax.api.Transcription;
import org.liberationdata.fornax.api.UnexpectedReplyException;
import org.liberationdata.fornax.api.UnknownModelException;
import org.liberationdata.fornax.api.UnsupportedCapabilityException;

/**
 * {@link VoiceEngines} on Fornax4j: a {@link Fornax} Mauna opened itself, or the one a Fornax4j server gives its
 * plugins. Either way its models, and the memory they hold, are Fornax4j's.
 */
public final class FornaxVoiceEngines implements VoiceEngines {

    private final Supplier<List<ModelInfo>> models;
    private final Function<String, Transcriber> transcribers;
    private final Function<String, Speaker> speakers;

    /** Over a {@link Fornax}, which stays its owner's to close. */
    public static FornaxVoiceEngines of(Fornax fornax) {
        return new FornaxVoiceEngines(fornax::models, fornax::transcriber, fornax::speaker);
    }

    /** Over the three things it uses from Fornax4j; {@link #of} is the usual way in, this the one tests use. */
    FornaxVoiceEngines(Supplier<List<ModelInfo>> models, Function<String, Transcriber> transcribers,
            Function<String, Speaker> speakers) {
        this.models = Objects.requireNonNull(models, "models");
        this.transcribers = Objects.requireNonNull(transcribers, "transcribers");
        this.speakers = Objects.requireNonNull(speakers, "speakers");
    }

    @Override
    public String describe() {
        String v = Fornax.class.getPackage().getImplementationVersion();
        return "Fornax4j " + (v == null ? "dev" : v);
    }

    @Override
    public List<VoiceModel> models() {
        return call(() -> models.get().stream()
                .map(FornaxVoiceEngines::voiceModel)
                .filter(m -> m != null)
                .toList());
    }

    private static VoiceModel voiceModel(ModelInfo info) {
        Set<VoiceModel.Kind> kinds = EnumSet.noneOf(VoiceModel.Kind.class);
        if (info.capabilities().contains(Capability.TRANSCRIPTION)) kinds.add(VoiceModel.Kind.TRANSCRIPTION);
        if (info.capabilities().contains(Capability.SPEECH)) kinds.add(VoiceModel.Kind.SPEECH);
        if (kinds.isEmpty()) return null;
        // A server's reply is anyone's: a voice without a name could never be asked for, so it isn't listed.
        List<Voice> voices = info.voices() == null ? List.of() : info.voices().stream()
                .filter(v -> v != null && !v.id().isBlank())
                .map(v -> new Voice(v.id(), v.language(), v.gender()))
                .toList();
        return new VoiceModel(info.id(), kinds, info.state() == ModelInfo.State.LOADED, voices);
    }

    @Override
    public Transcript transcribe(String model, float[] samples, int sampleRate, String language) {
        return call(() -> {
            Transcriber transcriber = transcribers.apply(model);
            // A model without LANGUAGE detects the language itself and refuses any; clients of Deepgram's API send one
            // by habit, so it is left out rather than answered with a 400. An older server lists LANGUAGE for no model:
            // detecting then is better than refusing. A language a model that takes one doesn't know is still refused.
            String hint = transcriber.capabilities().contains(Capability.LANGUAGE) ? language : null;
            Transcription t = transcriber.transcribe(samples, sampleRate, hint);
            return new Transcript(t.text(), t.language(), t.words().stream()
                    .map(w -> new Transcript.Word(w.text(), w.start(), w.end(), null))
                    .toList());
        });
    }

    @Override
    public Audio speak(String model, String text, String voice, float speed, int sampleRate) {
        return call(() -> {
            // Fornax4j resamples the whole utterance, which is clean, as a chunk at a time wouldn't be; 0 is the
            // model's own rate, for it as for Mauna.
            Speech s = speakers.apply(model).speak(text, voice, speed, sampleRate);
            return new Audio(s.samples(), s.sampleRate());
        });
    }

    /**
     * Runs a call into Fornax4j, turning the failures it documents into {@link EngineException}s. Fornax4j's own
     * exceptions extend {@link IllegalArgumentException} and {@link IllegalStateException}, so the specific ones are
     * caught before those.
     */
    private static <T> T call(Supplier<T> work) {
        try {
            return work.get();
        } catch (UnknownModelException e) {
            throw new EngineException(EngineException.Reason.UNKNOWN_MODEL, e.getMessage(), e);
        } catch (NoRoomException e) {
            throw new EngineException(EngineException.Reason.NO_ROOM, e.getMessage(), e);
        } catch (NotLoadedException e) {
            throw new EngineException(EngineException.Reason.NOT_LOADED, e.getMessage(), e);
        } catch (ModelFailedException | ServerFailedException | ServerRefusedException | ServerUnreachableException
                 | UnexpectedReplyException e) {
            throw new EngineException(EngineException.Reason.FAILED, e.getMessage(), e);
        } catch (ModelRefusedException | UnsupportedCapabilityException e) {
            // A model of another kind (a speech model named to transcribe): the name is wrong, not the audio.
            throw new EngineException(EngineException.Reason.UNKNOWN_MODEL, e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            throw new EngineException(EngineException.Reason.BAD_REQUEST, e.getMessage(), e);
        }
    }

    /** Fornax4j has no streaming transcription yet (0.3.13 included); it arrives with fornax4j#679. */
    @Override
    public TranscriptionStream listen(String model, ListenOptions options,
            java.util.function.Consumer<ListenEvent> onEvent) {
        throw new EngineException(EngineException.Reason.UNSUPPORTED,
                "live transcription needs a Fornax4j release with streaming transcription", null);
    }
}
