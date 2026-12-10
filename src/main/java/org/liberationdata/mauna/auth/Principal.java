package org.liberationdata.mauna.auth;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * Who a request comes from, once its credential is checked, and what it may do.
 *
 * @param name   a name for logs and usage, never the secret: {@code master}, {@code anonymous}, or a key's id
 * @param scopes what it may do
 * @param keyId  the per-user key it holds, or that minted its token: revoking that key shuts it out, open sockets
 *               included. Null for the master key and for anyone on a keyless Mauna.
 */
public record Principal(String name, Set<Scope> scopes, String keyId) {

    /** The master key's holder: everything. */
    public static final Principal MASTER = new Principal("master", EnumSet.allOf(Scope.class));

    /**
     * Anyone on this machine, when Mauna has no master key and so listens on loopback only: everything, as there is
     * nothing to tell callers apart by.
     */
    public static final Principal ANONYMOUS = new Principal("anonymous", EnumSet.allOf(Scope.class));

    public Principal {
        Objects.requireNonNull(name, "name");
        scopes = scopes.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(scopes));
    }

    /** Holding no per-user key. */
    public Principal(String name, Set<Scope> scopes) { this(name, scopes, null); }

    /** Whether it may do this. */
    public boolean may(Scope scope) { return scopes.contains(scope); }
}
