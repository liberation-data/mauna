package org.liberationdata.mauna.engine;

import java.util.Objects;

/**
 * One of a speech model's own voices, so a client can be offered a choice of voice ({@code GET /v1/models}) and name
 * one ({@code model=<model>-<voice>}) without speaking first. Language and gender are what the model says of the voice,
 * never a guess.
 *
 * @param id       the voice's name, as {@link VoiceEngines#speak} takes it
 * @param language its language as a BCP 47 tag ({@code en-US}), or null where the model doesn't say
 * @param gender   {@code female} or {@code male}, or null where the model doesn't say
 */
public record Voice(String id, String language, String gender) {

    /** @throws IllegalArgumentException for a blank id */
    public Voice {
        Objects.requireNonNull(id, "id");
        if (id.isBlank()) throw new IllegalArgumentException("a voice's id must not be blank");
    }
}
