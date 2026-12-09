package org.liberationdata.mauna.auth;

import java.time.Duration;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Turns a presented credential into who's calling. With no key configured, Mauna listens on loopback only and
 * everyone is {@link Principal#ANONYMOUS}; with keys, a {@code Token} must be a key ({@link KeyCheck}) and a
 * {@code Bearer} a token this server minted ({@link AccessTokens}), or a key, as Mauna accepted before tokens.
 */
public final class Authenticator {

    /** What a grant may carry at most: using the voice, never minting more tokens or seeing the server's state. */
    private static final Set<Scope> GRANTABLE = EnumSet.of(Scope.LISTEN, Scope.SPEAK);

    private final KeyCheck keys;
    private final AccessTokens tokens;

    /**
     * @param keys   who holds a key, or null when Mauna has none
     * @param tokens the tokens it mints and checks
     */
    public Authenticator(KeyCheck keys, AccessTokens tokens) {
        this.keys = keys;
        this.tokens = Objects.requireNonNull(tokens, "tokens");
    }

    /** Whether a caller needs a credential at all. */
    public boolean keyed() { return keys != null; }

    /** The caller, or empty when its credential (or the lack of one) isn't accepted. */
    public Optional<Principal> authenticate(Optional<Credential> credential) {
        if (keys == null) return Optional.of(Principal.ANONYMOUS);
        if (credential.isEmpty()) return Optional.empty();
        Credential c = credential.get();
        return switch (c.scheme()) {
            case TOKEN -> keys.holder(c.secret());
            case BEARER -> tokens.verify(c.secret()).or(() -> keys.holder(c.secret()));
        };
    }

    /** The holder of a token this server minted, or empty: tells a token from a key presented as {@code Bearer}. */
    public Optional<Principal> tokenHolder(String secret) { return tokens.verify(secret); }

    /**
     * A token for {@code holder}, who must hold a key ({@code Token}): a token can't mint another, or one leaked token
     * would live forever. It carries the holder's voice scopes and no more.
     *
     * @throws IllegalArgumentException for a ttl out of range
     */
    public String grant(Principal holder, Duration ttl) {
        Set<Scope> scopes = EnumSet.noneOf(Scope.class);
        for (Scope s : holder.scopes()) if (GRANTABLE.contains(s)) scopes.add(s);
        return tokens.mint(holder.name(), scopes, ttl);
    }
}
