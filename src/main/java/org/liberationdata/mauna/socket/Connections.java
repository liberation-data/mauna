package org.liberationdata.mauna.socket;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * The open sockets, by the per-user key that opened them, so revoking a key shuts its sockets too: a socket outlives
 * the check made when it opened, and a revoked key must stop working at once, not when its holder hangs up. A socket
 * whose caller was let in by something else that can stop, such as a Fornax4j server's key, is registered with that
 * check ({@link org.liberationdata.mauna.auth.Access#stillValid}, {@link #registerHeld}), asked again by
 * {@link #recheck}.
 */
public final class Connections {

    private static final System.Logger LOG = System.getLogger(Connections.class.getName());

    private final Map<String, Set<Runnable>> byKey = new ConcurrentHashMap<>();
    /** The sockets registered with a check of their own, each with what shuts it. */
    private final Map<Runnable, BooleanSupplier> checked = new ConcurrentHashMap<>();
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

    /**
     * Registers a socket whose caller was let in by something that can stop, such as a Fornax4j server's key:
     * {@code held} ({@link org.liberationdata.mauna.auth.Access#stillValid}) says whether it still does, asked again by
     * {@link #recheck}, and once registered, so one revoked between its check and here is caught as {@link #register}
     * catches a key.
     *
     * @return what unregisters it, when the socket closes
     */
    public Runnable registerHeld(BooleanSupplier held, Runnable close) {
        Objects.requireNonNull(held, "held");
        checked.put(close, held);
        Runnable unregister = () -> checked.remove(close);
        if (!holds(held)) {
            unregister.run();
            close.run();
        }
        return unregister;
    }

    /**
     * Shuts every socket registered with a check that no longer holds: run on the same tick as the key file's watch,
     * so a key revoked elsewhere shuts its sockets as soon as a per-user key's do.
     */
    public void recheck() {
        for (var e : checked.entrySet()) {
            if (holds(e.getValue()) || !checked.remove(e.getKey(), e.getValue())) continue;
            try {
                e.getKey().run();
            } catch (RuntimeException x) {
                LOG.log(System.Logger.Level.ERROR, "a socket of a key that stopped failed to close", x);
            }
        }
    }

    /** A check that fails is taken as a no: a socket whose key can't be checked is shut, never left open. */
    private static boolean holds(BooleanSupplier held) {
        try {
            return held.getAsBoolean();
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.ERROR, "couldn't check an open socket's key; closing it", e);
            return false;
        }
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
