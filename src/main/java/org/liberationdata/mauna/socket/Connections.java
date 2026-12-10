package org.liberationdata.mauna.socket;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * The open sockets, by the per-user key that opened them, so revoking a key shuts its sockets too: a socket outlives
 * the check made when it opened, and a revoked key must stop working at once, not when its holder hangs up.
 */
public final class Connections {

    private static final System.Logger LOG = System.getLogger(Connections.class.getName());

    private final Map<String, Set<Runnable>> byKey = new ConcurrentHashMap<>();
    private final Predicate<String> live;

    /** @param live whether a key still works: checked again once a socket is registered, see {@link #register} */
    public Connections(Predicate<String> live) { this.live = Objects.requireNonNull(live, "live"); }

    /** None to shut: for a Mauna without per-user keys. */
    public static Connections none() { return new Connections(id -> true); }

    /**
     * Registers a socket opened by {@code keyId}; {@code close} shuts it. A key revoked between its check and here is
     * caught by checking again after registering, so no socket slips between the two.
     *
     * @param keyId the key, or null for a caller holding none: nothing to register
     * @return what unregisters it, when the socket closes
     */
    public Runnable register(String keyId, Runnable close) {
        if (keyId == null) return () -> {};
        byKey.computeIfAbsent(keyId, k -> ConcurrentHashMap.newKeySet()).add(close);
        Runnable unregister = () -> byKey.computeIfPresent(keyId, (k, set) -> {
            set.remove(close);
            return set.isEmpty() ? null : set;
        });
        if (!live.test(keyId)) {
            unregister.run();
            close.run();
        }
        return unregister;
    }

    /** Shuts every socket these keys opened: each one, even if another fails to close, as it is never asked again. */
    public void close(Set<String> keyIds) {
        for (String id : keyIds) {
            Set<Runnable> sockets = byKey.remove(id);
            if (sockets == null) continue;
            for (Runnable close : sockets) {
                try {
                    close.run();
                } catch (RuntimeException e) {
                    LOG.log(System.Logger.Level.ERROR, "a socket of a key that stopped failed to close", e);
                }
            }
        }
    }
}
