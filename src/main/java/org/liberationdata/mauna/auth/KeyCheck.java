package org.liberationdata.mauna.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.liberationdata.mauna.http.Hashes;

/**
 * Who holds a long-lived key. Standalone, that's the master key; inside a Fornax4j server, its keys. Per-user keys are
 * the {@link org.liberationdata.mauna.keys.KeyStore}'s, found by their hash.
 */
public interface KeyCheck {

    /** The holder of {@code key}, or empty for a key that isn't one. Must take the same time whatever the key. */
    Optional<Principal> holder(String key);

    /**
     * For a key this check let in: what says whether it still does, as this check's answer can change (a Fornax4j
     * server's keys file). {@link Authenticator} asks it once, as it lets the key's holder in, for
     * {@link Access#stillValid}. Null for one whose answer can't change (the master key's): nothing to ask again. Never
     * null just because the key isn't held now: one revoked since its check then says no, rather than going unasked.
     */
    default BooleanSupplier held(String key) {
        return () -> holder(key).isPresent();
    }

    /** The master key alone, compared by hash in constant time. */
    static KeyCheck master(String masterKey) {
        // Stripped as a presented key is: HTTP trims header values, so space around it could never be sent.
        byte[] hash = Hashes.sha256(Objects.requireNonNull(masterKey, "masterKey").strip().getBytes(StandardCharsets.UTF_8));
        return new KeyCheck() {
            @Override
            public Optional<Principal> holder(String key) {
                return MessageDigest.isEqual(hash, Hashes.sha256(key.getBytes(StandardCharsets.UTF_8)))
                        ? Optional.of(Principal.MASTER) : Optional.empty();
            }

            /** Never: it comes from the configuration, which nothing changes while Mauna runs. */
            @Override
            public BooleanSupplier held(String key) { return null; }
        };
    }

    /** Keys some other check accepts, such as a Fornax4j server's: each one is the master's. */
    static KeyCheck accepting(Predicate<String> accepts) {
        Objects.requireNonNull(accepts, "accepts");
        return key -> accepts.test(key) ? Optional.of(Principal.MASTER) : Optional.empty();
    }

    /**
     * This check's keys and {@code other}'s, this one's holder first. Both are asked every time, so the time taken
     * doesn't say which one holds a key, or whether either does.
     */
    default KeyCheck or(KeyCheck other) {
        Objects.requireNonNull(other, "other");
        KeyCheck mine = this;
        return new KeyCheck() {
            @Override
            public Optional<Principal> holder(String key) {
                Optional<Principal> a = mine.holder(key), b = other.holder(key);
                return a.isPresent() ? a : b;
            }

            /**
             * Asked again of both, so a key one of them still holds isn't shut when the other stops holding it; null
             * for one that a check whose answer can't change holds.
             */
            @Override
            public BooleanSupplier held(String key) {
                BooleanSupplier a = mine.held(key), b = other.held(key);
                if (a == null && b == null || a == null && mine.holder(key).isPresent()
                        || b == null && other.holder(key).isPresent()) return null;
                return () -> holder(key).isPresent();
            }
        };
    }
}
