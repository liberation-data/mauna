package org.liberationdata.mauna.engine;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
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
import org.liberationdata.fornax.api.UnsupportedByServerException;
import org.liberationdata.fornax.api.UnsupportedCapabilityException;

/**
 * {@link VoiceEngines} on Fornax4j: a {@link Fornax} Mauna opened itself, or the one a Fornax4j server gives its
 * plugins. Either way its models, and the memory they hold, are Fornax4j's.
 */
public final class FornaxVoiceEngines implements VoiceEngines {

    private static final System.Logger LOG = System.getLogger(FornaxVoiceEngines.class.getName());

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
        return call(Asked.LISTING, () -> models.get().stream()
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
        return call(Asked.transcribing(model), () -> {
            Transcriber transcriber = transcribers.apply(model);
            // A model without LANGUAGE detects the language itself and refuses any; clients of Deepgram's API send one
            // by habit, so it is left out rather than answered with a 400. An older server lists LANGUAGE for no model:
            // detecting then is better than refusing. A language a model that takes one doesn't know is still refused.
            String hint = transcriber.capabilities().contains(Capability.LANGUAGE) ? language : null;
            return transcript(transcriber.transcribe(samples, sampleRate, hint));
        });
    }

    @Override
    public Audio speak(String model, String text, String voice, float speed, int sampleRate) {
        return call(Asked.speaking(model), () -> {
            // Fornax4j resamples the whole utterance, which is clean, as a chunk at a time wouldn't be; 0 is the
            // model's own rate, for it as for Mauna.
            Speech s = speakers.apply(model).speak(text, voice, speed, sampleRate);
            return new Audio(s.samples(), s.sampleRate());
        });
    }

    /** Fornax4j's transcription as Mauna's: a word's probability where the model gives one, else none. */
    private static Transcript transcript(Transcription t) {
        return new Transcript(t.text(), t.language(), t.words().stream()
                .map(w -> new Transcript.Word(w.text(), w.start(), w.end(), w.probability()))
                .toList());
    }

    /**
     * What a client is told when Fornax4j refuses a call as the client's to fix: Mauna's words and the model's id,
     * which {@code GET /v1/models} lists. Not Fornax4j's words: they are written for a developer, and may name a file
     * on the server (a model refused as it loaded, or a model named by its path).
     */
    private record Asked(String unknown, String refused, String bad) {

        /**
         * Listing the models asks nothing of the client's, so a refusal there is none the client can fix: it is
         * {@code FAILED}, Fornax4j's words logged with it as the server's failure.
         */
        static final Asked LISTING = new Asked(null, null, null);

        static Asked transcribing(String model) {
            return of(model, "transcribe", "its audio, sample rate and language");
        }

        static Asked speaking(String model) { return of(model, "speak", "its text, voice, speed and sample rate"); }

        private static Asked of(String model, String verb, String check) {
            return new Asked("no model " + model + " here (GET /v1/models lists them)",
                    "model " + model + " can't " + verb + " here (GET /v1/models lists the models that can)",
                    "model " + model + " refused the request; check " + check);
        }
    }

    /**
     * Runs a call into Fornax4j, turning the failures it documents into {@link EngineException}s. Fornax4j's own
     * exceptions extend {@link IllegalArgumentException} and {@link IllegalStateException}, so the specific ones are
     * caught before those. A refusal the client can fix is told in {@code asked}'s words; Fornax4j's go to the log,
     * below ERROR, as a client's mistake is no fault of the server's. A refusal where {@code asked} has no words is
     * none the client can fix, so {@code FAILED}.
     */
    private static <T> T call(Asked asked, Supplier<T> work) {
        try {
            return work.get();
        } catch (UnknownModelException e) {
            throw refusal(EngineException.Reason.UNKNOWN_MODEL, asked.unknown(), e);
        } catch (NoRoomException e) {
            throw new EngineException(EngineException.Reason.NO_ROOM, e.getMessage(), e);
        } catch (NotLoadedException e) {
            throw new EngineException(EngineException.Reason.NOT_LOADED, e.getMessage(), e);
        } catch (ModelFailedException | ServerFailedException | ServerRefusedException | ServerUnreachableException
                 | UnexpectedReplyException e) {
            throw new EngineException(EngineException.Reason.FAILED, e.getMessage(), e);
        } catch (ModelRefusedException | UnsupportedCapabilityException e) {
            // A model of another kind (a speech model named to transcribe): the name is wrong, not the audio.
            throw refusal(EngineException.Reason.UNKNOWN_MODEL, asked.refused(), e);
        } catch (IllegalArgumentException e) {
            throw refusal(EngineException.Reason.BAD_REQUEST, asked.bad(), e);
        }
    }

    /**
     * A refusal the client can fix, told in {@code clientText}, Fornax4j's own words logged; with no
     * {@code clientText}, the server's failure, which its caller logs.
     */
    private static EngineException refusal(EngineException.Reason reason, String clientText, RuntimeException e) {
        if (clientText == null) return new EngineException(EngineException.Reason.FAILED, e.getMessage(), e);
        LOG.log(System.Logger.Level.INFO, "Fornax4j refused a request: {0}", e.getMessage());
        return new EngineException(reason, e.getMessage(), clientText, e);
    }

    /**
     * Live transcription on Fornax4j's {@link Transcriber#listen}. Its events are handed on as Mauna's, on Fornax4j's
     * callback thread, their times as it gives them: seconds of audio fed.
     *
     * <ul>
     *   <li><b>Language</b> goes to a model that takes one, as in {@link #transcribe}.</li>
     *   <li><b>Vocabulary</b>: the first terms, in the order given, that fit Fornax4j's {@value #MAX_VOCABULARY}
     *       characters in all; the rest are left out, as it is a hint, not a request a client can be refused.</li>
     *   <li><b>Endpointing</b> is held within Fornax4j's 100 to 10000 ms: Deepgram's default of 10 ms is 100.</li>
     * </ul>
     *
     * @throws EngineException UNSUPPORTED for a model, or a Fornax4j server, that doesn't transcribe live; otherwise as
     *                         {@link #transcribe}
     */
    @Override
    public TranscriptionStream listen(String model, ListenOptions options, Consumer<ListenEvent> onEvent) {
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(onEvent, "onEvent");
        return call(Asked.transcribing(model), () -> {
            Transcriber transcriber = transcribers.apply(model);
            String language = transcriber.capabilities().contains(Capability.LANGUAGE) ? options.language() : null;
            var fornaxOptions = new org.liberationdata.fornax.api.ListenOptions(options.sampleRate(), language,
                    vocabulary(options.vocabulary()), endpointing(options.endpointingMs()), options.interim());
            try {
                return new FornaxStream(transcriber.listen(fornaxOptions, e -> onEvent.accept(event(e))));
            } catch (UnsupportedCapabilityException | UnsupportedByServerException e) {
                // The model transcribes, but not live (every model's default), or not from a server: no model by this
                // name will, so the stream is refused as one the engines can't give, not as a wrong name.
                throw new EngineException(EngineException.Reason.UNSUPPORTED,
                        model + " doesn't transcribe live audio here", e);
            }
        });
    }

    /** The most characters of vocabulary Fornax4j's {@code ListenOptions} takes, its terms counted together. */
    static final int MAX_VOCABULARY = 500;

    /**
     * The terms Fornax4j is given: trimmed, each once, without blanks or NULs (which it refuses), and the first that
     * fit in {@link #MAX_VOCABULARY} characters. A client lists the terms it cares most for first, as Deepgram's
     * keyterm limit makes it.
     */
    static List<String> vocabulary(List<String> terms) {
        Set<String> wanted = new LinkedHashSet<>();
        for (String t : terms) {
            String term = t.strip();
            if (!term.isEmpty() && term.indexOf('\0') < 0) wanted.add(term);
        }
        List<String> kept = new ArrayList<>();
        int length = 0;
        for (String term : wanted) {
            if (length + term.length() > MAX_VOCABULARY) break;
            kept.add(term);
            length += term.length();
        }
        if (kept.size() < wanted.size())
            LOG.log(System.Logger.Level.INFO, "a live stream asked for {0} terms; the first {1} fit Fornax4j''s {2} "
                    + "characters of vocabulary, the rest are left out", wanted.size(), kept.size(), MAX_VOCABULARY);
        return kept;
    }

    /** Endpointing within Fornax4j's bounds; null, none, stays none. */
    static Integer endpointing(Integer ms) {
        if (ms == null) return null;
        return Math.clamp(ms, org.liberationdata.fornax.api.ListenOptions.MIN_ENDPOINTING_MS,
                org.liberationdata.fornax.api.ListenOptions.MAX_ENDPOINTING_MS);
    }

    /** Fornax4j's event as Mauna's: the same event, with the same times. */
    private static ListenEvent event(org.liberationdata.fornax.api.ListenEvent e) {
        return switch (e) {
            case org.liberationdata.fornax.api.ListenEvent.SpeechStarted s -> new ListenEvent.SpeechStarted(s.at());
            case org.liberationdata.fornax.api.ListenEvent.Partial p ->
                    new ListenEvent.Partial(p.text(), p.start(), p.end());
            case org.liberationdata.fornax.api.ListenEvent.Final f ->
                    new ListenEvent.Final(transcript(f.transcription()), f.start(), f.end(), f.endOfSpeech());
            case org.liberationdata.fornax.api.ListenEvent.SpeechEnded s -> new ListenEvent.SpeechEnded(s.at());
            case org.liberationdata.fornax.api.ListenEvent.Failed f -> new ListenEvent.Failed(f.error());
        };
    }

    /**
     * Fornax4j's stream, as Mauna's. Its own rules hold, and Mauna keeps to them: {@link #finish()}'s future completes
     * on the callback's thread, so nothing waits for it there; {@link #close()} from the callback returns at once, and
     * from any other thread waits for a callback under way to return, so a callback never waits on the thread closing.
     */
    private record FornaxStream(org.liberationdata.fornax.api.TranscriptionStream stream)
            implements TranscriptionStream {

        @Override public void feed(float[] samples) { stream.feed(samples); }

        @Override public CompletableFuture<Void> finish() { return stream.finish(); }

        @Override public void close() { stream.close(); }
    }
}
