package org.liberationdata.mauna.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;
import org.liberationdata.mauna.http.Hashes;

/**
 * Who holds a long-lived key. Standalone, that's the master key; inside a Fornax4j server, its keys. Per-user keys are
 * the {@link org.liberationdata.mauna.keys.KeyStore}'s, found by their hash.
 */
public interface KeyCheck {

    /** The holder of {@code key}, or empty for a key that isn't one. Must take the same time whatever the key. */
    Optional<Principal> holder(String key);

    /** The master key alone, compared by hash in constant time. */
    static KeyCheck master(String masterKey) {
        // Stripped as a presented key is: HTTP trims header values, so space around it could never be sent.
        byte[] hash = Hashes.sha256(Objects.requireNonNull(masterKey, "masterKey").strip().getBytes(StandardCharsets.UTF_8));
        return key -> MessageDigest.isEqual(hash, Hashes.sha256(key.getBytes(StandardCharsets.UTF_8)))
                ? Optional.of(Principal.MASTER) : Optional.empty();
    }

    /** Keys some other check accepts, such as a Fornax4j server's: each one is the master's. */
    static KeyCheck accepting(Predicate<String> accepts) {
        Objects.requireNonNull(accepts, "accepts");
        return key -> accepts.test(key) ? Optional.of(Principal.MASTER) : Optional.empty();
    }
}
