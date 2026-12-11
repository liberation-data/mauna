package org.liberationdata.mauna.auth;

import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * A caller let in ({@link Authenticator#authenticate}), and what says whether what let it in still does. That check is
 * fixed as the caller is let in, from the credential that did it, and is the only one asked again: a socket the caller
 * opens is shut once it says no, a token it mints works only while it says yes, and a route that changes state asks it
 * just before acting. Nothing downstream works it out again from the credential, so nothing revoked, expired or pruned
 * in between can make the two disagree.
 *
 * <ul>
 *   <li>a key whose answer can change (a Fornax4j server's, {@link KeyCheck#held}): that key's re-check;</li>
 *   <li>a per-user key: whether it is still live, as is the key that minted a token, and the key watch shuts its
 *       sockets by its id ({@link Principal#keyId});</li>
 *   <li>a token: what it was tied to when minted, if anything, even once the token itself has expired (a socket
 *       outlives its token), and its per-user key's liveness, if it has one;</li>
 *   <li>the master key, or anyone on a keyless Mauna: null, nothing can revoke it, so nothing is asked again.</li>
 * </ul>
 *
 * @param principal  who the caller is
 * @param stillValid whether what let it in still does, or null for nothing that can stop it
 */
public record Access(Principal principal, BooleanSupplier stillValid) {

    /** Anyone on a keyless Mauna. */
    public static final Access ANONYMOUS = new Access(Principal.ANONYMOUS, null);

    public Access { Objects.requireNonNull(principal, "principal"); }

    /** Whether what let the caller in still does: yes with nothing to ask, no for a check that fails. */
    public boolean holds() {
        try {
            return stillValid == null || stillValid.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }
}
