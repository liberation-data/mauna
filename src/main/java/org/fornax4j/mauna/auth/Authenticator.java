package org.fornax4j.mauna.auth;

import org.fornax4j.mauna.keys.KeyStore;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Turns a presented credential into who's calling. With no key configured, Mauna listens on loopback only and
 * everyone is {@link Principal#ANONYMOUS}; with keys, a {@code Token} must be a key (the master's, {@link KeyCheck}, or
 * a per-user one, {@link KeyStore}) and a {@code Bearer} a token this server minted ({@link AccessTokens}), or a key,
 * as Mauna accepted before tokens. A {@link Credential.Scheme#TOKEN_ONLY} must be a token.
 */
public final class Authenticator {

    /** What a grant may carry at most: using the voice, never minting more tokens or seeing the server's state. */
    private static final Set<Scope> GRANTABLE = EnumSet.of(Scope.LISTEN, Scope.SPEAK);

    private final KeyCheck keys;
    private final AccessTokens tokens;
    private final KeyStore store;

    /**
     * @param keys   who holds a key, or null when Mauna has none
     * @param tokens the tokens it mints and checks
     */
    public Authenticator(KeyCheck keys, AccessTokens tokens) { this(keys, tokens, null); }

    /**
     * @param keys   who holds the master key (or the server's keys, inside a Fornax4j server), or null for none
     * @param tokens the tokens it mints and checks
     * @param store  per-user keys, or null for none
     */
    public Authenticator(KeyCheck keys, AccessTokens tokens, KeyStore store) {
        this.keys = keys;
        this.tokens = Objects.requireNonNull(tokens, "tokens");
        this.store = store;
    }

    /**
     * Whether a caller needs a credential at all: with a master key, or once per-user keys have been made, even if
     * every one has since been revoked.
     */
    public boolean keyed() { return keys != null || (store != null && store.inUse()); }

    /**
     * The caller, and what says whether what let it in still does ({@link Access}), or empty when its credential (or
     * the lack of one) isn't accepted.
     */
    public Optional<Access> authenticate(Optional<Credential> credential) {
        if (!keyed()) return Optional.of(Access.ANONYMOUS);
        if (credential.isEmpty()) return Optional.empty();
        Credential c = credential.get();
        return switch (c.scheme()) {
            case TOKEN -> keyHolder(c.secret());
            case BEARER -> tokens.verify(c.secret()).flatMap(this::withItsKey).or(() -> keyHolder(c.secret()));
            case TOKEN_ONLY -> tokens.verify(c.secret()).flatMap(this::withItsKey);
        };
    }

    /** A token minted from a per-user key dies with it: let in only while it lives, and asked again of it too. */
    private Optional<Access> withItsKey(Access token) {
        String kid = token.principal().keyId();
        if (kid == null) return Optional.of(token);
        if (store == null || !store.live(kid)) return Optional.empty();
        BooleanSupplier tie = token.stillValid();
        return Optional.of(new Access(token.principal(),
                tie == null ? () -> store.live(kid) : () -> tie.getAsBoolean() && store.live(kid)));
    }

    /** The holder of a long-lived key: the master's, or a per-user key's, which may also mint tokens. */
    private Optional<Access> keyHolder(String secret) {
        Optional<Principal> master = keys == null ? Optional.empty() : keys.holder(secret);
        if (master.isPresent()) return Optional.of(new Access(master.get(), keys.held(secret)));
        if (store == null) return Optional.empty();
        return store.holder(secret).map(k -> {
            Set<Scope> scopes = EnumSet.copyOf(k.scopes().isEmpty() ? EnumSet.noneOf(Scope.class) : k.scopes());
            scopes.add(Scope.GRANT);
            return new Access(new Principal(k.id(), scopes, k.id()), () -> store.live(k.id()));
        });
    }

    /** The holder of a token this server minted, or empty: tells a token from a key presented as {@code Bearer}. */
    public Optional<Principal> tokenHolder(String secret) { return tokens.verify(secret).map(Access::principal); }

    /**
     * A token for {@code holder}, who must hold a key ({@code Token}): a token can't mint another, or one leaked token
     * would live forever. It carries the holder's voice scopes and no more, and works only while what let the holder
     * in still does: tied to {@link Access#stillValid}, or, for a per-user key, to that key by its id.
     *
     * @throws IllegalArgumentException for a ttl out of range
     * @throws IllegalStateException    with too many tokens tied to keys alive ({@link AccessTokens#MAX_HELD})
     */
    public String grant(Access holder, Duration ttl) {
        Principal p = holder.principal();
        Set<Scope> scopes = EnumSet.noneOf(Scope.class);
        for (Scope s : p.scopes()) if (GRANTABLE.contains(s)) scopes.add(s);
        // A per-user key's token carries its id, which verifying asks of the key file: nothing to keep per token.
        return tokens.mint(p.name(), scopes, p.keyId(), p.keyId() == null ? holder.stillValid() : null, ttl);
    }
}
