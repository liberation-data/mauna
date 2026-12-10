package org.liberationdata.mauna.engine;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A model Mauna can serve with.
 *
 * @param id     the engine's own id for it, as {@link VoiceEngines} calls take it
 * @param kinds  what it does: transcribe, speak, or both
 * @param loaded whether it's in memory now, so a call to it starts without loading it first
 * @param voices a speech model's own voices, its default first; empty where it has none or doesn't say
 */
public record VoiceModel(String id, Set<Kind> kinds, boolean loaded, List<Voice> voices) {

    /** What a model does. */
    public enum Kind { TRANSCRIPTION, SPEECH }

    /** @throws IllegalArgumentException for a blank id or no kinds */
    public VoiceModel {
        Objects.requireNonNull(id, "id");
        if (id.isBlank()) throw new IllegalArgumentException("id must not be blank");
        kinds = Set.copyOf(kinds);
        if (kinds.isEmpty()) throw new IllegalArgumentException("a model must transcribe or speak");
        voices = List.copyOf(voices);
    }

    /** A model of no voices known. */
    public VoiceModel(String id, Set<Kind> kinds, boolean loaded) {
        this(id, kinds, loaded, List.of());
    }

    /** Whether {@code voice} is one of its own voices. */
    public boolean hasVoice(String voice) {
        return voices.stream().anyMatch(v -> v.id().equals(voice));
    }
}
