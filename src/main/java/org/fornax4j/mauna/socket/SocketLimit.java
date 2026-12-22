package org.fornax4j.mauna.socket;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * How many sockets each key may hold open at once, listen and speak together. An idle speak socket stays open 20
 * minutes, as Deepgram's does, so without a limit one key could hold any number. Set by the operator only.
 */
public final class SocketLimit {

    /** The limit for a per-user key unless the operator sets another. */
    public static final int DEFAULT_PER_KEY = 8;

    /** The limit for the master key, the tokens it mints and, with no key, anyone on this machine. */
    public static final int DEFAULT_MASTER = 64;

    private final int perKey;
    private final int master;
    private final Map<String, Integer> open = new ConcurrentHashMap<>();

    /**
     * @param perKey a per-user key's limit, with the tokens it minted; 0 for none
     * @param master the master key's, with the tokens it minted, or anyone's when Mauna has no key; 0 for none
     * @throws IllegalArgumentException for a negative limit
     */
    public SocketLimit(int perKey, int master) {
        if (perKey < 0 || master < 0)
            throw new IllegalArgumentException("a socket limit is 0 (none) or more, not " + Math.min(perKey, master));
        this.perKey = perKey;
        this.master = master;
    }

    /** No limits. */
    public static SocketLimit none() { return new SocketLimit(0, 0); }

    /**
     * A slot for one more socket of this holder, or null when it holds its limit already.
     *
     * @param keyId the per-user key, its own or the one that minted its token; null for the master key's holders
     * @param name  who holds it when {@code keyId} is null ({@code master}, {@code anonymous})
     * @return what gives the slot back, once only however often it runs
     */
    public Runnable take(String keyId, String name) {
        int limit = keyId != null ? perKey : master;
        String holder = holder(keyId, name);
        boolean[] taken = {false};
        open.compute(holder, (k, n) -> {
            int now = n == null ? 0 : n;
            if (limit != 0 && now >= limit) return n;
            taken[0] = true;
            return now + 1;
        });
        if (!taken[0]) return null;
        AtomicBoolean given = new AtomicBoolean();
        return () -> {
            if (given.compareAndSet(false, true)) open.computeIfPresent(holder, (k, n) -> n <= 1 ? null : n - 1);
        };
    }

    /** The limit {@link #take} applies to this holder. */
    public int limit(String keyId) { return keyId != null ? perKey : master; }

    /** How many sockets a holder has open: for tests. */
    int open(String keyId, String name) { return open.getOrDefault(holder(keyId, name), 0); }

    /**
     * Who holds a socket: its per-user key, which the tokens it minted share, or else its name ({@code master},
     * {@code anonymous}). A name is never {@code key:}-prefixed, so the two can't collide.
     */
    static String holder(String keyId, String name) { return keyId != null ? "key:" + keyId : name; }
}
