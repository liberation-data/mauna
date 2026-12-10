package org.liberationdata.mauna.keys;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.liberationdata.mauna.auth.Scope;

/**
 * A per-user key, as the store keeps it: never its secret, only the secret's SHA-256. The secret is shown once, when
 * the key is made.
 *
 * @param id      its id: Deepgram's {@code api_key_id}, and the name it is known by in logs and usage
 * @param comment what the operator said it is for
 * @param scopes  what it may do: {@link Scope#LISTEN}, {@link Scope#SPEAK}, {@link Scope#ADMIN}
 * @param tags    the operator's labels
 * @param created when it was made
 * @param expires when it stops working, or null for never
 * @param sha256  the secret's SHA-256, in lower-case hex
 */
public record ApiKey(String id, String comment, Set<Scope> scopes, List<String> tags, Instant created, Instant expires,
        String sha256) {

    public ApiKey {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(comment, "comment");
        scopes = scopes.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(scopes));
        tags = List.copyOf(tags);
        Objects.requireNonNull(created, "created");
        Objects.requireNonNull(sha256, "sha256");
    }

    /** Whether it works at {@code now}. */
    public boolean live(Instant now) { return expires == null || now.isBefore(expires); }
}
