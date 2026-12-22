package org.fornax4j.mauna.socket;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import org.fornax4j.mauna.auth.Principal;

/**
 * A conversation's sockets, joined (mauna#56): an app that opens its listen socket (or {@code /v1/realtime}) and its
 * speak socket with the same {@code conversation=<id>}, under the same key, has the caller's speech on the one cancel a
 * pending {@code EndAfterSpeech} on the other, and the conversation's end close the listen socket too. Without
 * {@code conversation}, a socket joins nothing and works as before.
 *
 * <p>A conversation is its owner's and its id's: the same id under two keys is two conversations, so one caller can
 * neither cancel nor end another's. A per-user key and the tokens it mints are one owner; so are the master key and
 * its tokens, every key of the Fornax4j server Mauna runs in (each is the master's), and anyone on a keyless Mauna.
 * A key's tokens carry nothing to tell their holders apart by, so an app that hands them to several callers keeps
 * their conversations apart by ids none of them can guess. A conversation has
 * any number of sockets of either kind: a client that reconnects its listen socket joins again before its old one has
 * gone, and each is told.
 *
 * <p>Safe from any thread. What a seat is told runs on the thread of the socket that told it, outside any lock: a
 * session's callbacks post onto its own queue.
 */
public final class Conversations {

    /** What a {@code conversation} id may be: a word an app makes up, no secret, short enough for a log line. */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    private final Map<Key, Members> conversations = new HashMap<>();

    private record Key(String owner, String id) {}

    private static final class Members {
        final Set<Seat> speakers = new LinkedHashSet<>();
        final Set<Seat> listeners = new LinkedHashSet<>();

        boolean empty() { return speakers.isEmpty() && listeners.isEmpty(); }
    }

    /**
     * A socket's {@code conversation}, from its query: null if it named none, or left it empty, as any empty parameter
     * is taken as not asked.
     *
     * @throws IllegalArgumentException for an id that isn't 1 to 128 letters, digits, {@code .}, {@code _}, {@code :}
     *                                  or {@code -}: refused with a 400 before the socket opens
     */
    public static String id(Map<String, List<String>> query) {
        List<String> values = query.get("conversation");
        if (values == null || values.isEmpty() || values.get(0).isBlank()) return null;
        String id = values.get(0);
        if (!ID.matcher(id).matches())
            throw new IllegalArgumentException("conversation must be 1 to 128 letters, digits, '.', '_', ':' or '-'");
        return id;
    }

    /**
     * Seats a speak socket: told {@code callerSpoke} when a listen socket of the conversation hears the caller.
     *
     * @param caller who opened the socket: its conversation is theirs alone
     */
    public Seat speaker(Principal caller, String id, Runnable callerSpoke) {
        Objects.requireNonNull(callerSpoke, "callerSpoke");
        return seat(caller, id, true, callerSpoke, null);
    }

    /** Seats a listen socket: told {@code ended}, with its reason, when a speak socket of the conversation ends it. */
    public Seat listener(Principal caller, String id, Consumer<String> ended) {
        Objects.requireNonNull(ended, "ended");
        return seat(caller, id, false, null, ended);
    }

    private Seat seat(Principal caller, String id, boolean speaker, Runnable callerSpoke, Consumer<String> ended) {
        Key key = new Key(owner(caller), Objects.requireNonNull(id, "id"));
        Seat seat = new Seat(key, speaker, callerSpoke, ended);
        synchronized (this) {
            Members m = conversations.computeIfAbsent(key, k -> new Members());
            (speaker ? m.speakers : m.listeners).add(seat);
        }
        return seat;
    }

    /**
     * Whose a conversation is: whose sockets count together against the socket limit ({@link SocketLimit#holder}), the
     * per-user key, which its tokens share, or the name of a caller with none.
     */
    private static String owner(Principal caller) { return SocketLimit.holder(caller.keyId(), caller.name()); }

    /** How many conversations have a socket in them: for tests, which check a socket leaves its own as it ends. */
    public synchronized int size() { return conversations.size(); }

    /** The others of the conversation to tell, copied under the lock, told outside it. */
    private synchronized List<Seat> others(Key key, boolean speakers) {
        Members m = conversations.get(key);
        if (m == null) return List.of();
        return new ArrayList<>(speakers ? m.speakers : m.listeners);
    }

    /** One socket's place in a conversation, until it {@linkplain #leave leaves}. */
    public final class Seat {
        private final Key key;
        private final boolean speaker;
        private final Runnable callerSpoke;
        private final Consumer<String> ended;
        private volatile boolean left;

        private Seat(Key key, boolean speaker, Runnable callerSpoke, Consumer<String> ended) {
            this.key = key;
            this.speaker = speaker;
            this.callerSpoke = callerSpoke;
            this.ended = ended;
        }

        /** A listen socket heard the caller: tells the conversation's speak sockets. */
        public void heardCaller() {
            if (speaker || left) return;
            for (Seat s : others(key, true)) if (!s.left) s.callerSpoke.run();
        }

        /** A speak socket ended the conversation, for {@code reason}: tells its listen sockets. */
        public void ended(String reason) {
            if (!speaker || left) return;
            for (Seat s : others(key, false)) if (!s.left) s.ended.accept(reason);
        }

        /** The socket has ended: told nothing more. Once is enough; more do nothing. */
        public void leave() {
            if (left) return;
            left = true;
            synchronized (Conversations.this) {
                Members m = conversations.get(key);
                if (m == null) return;
                (speaker ? m.speakers : m.listeners).remove(this);
                if (m.empty()) conversations.remove(key);
            }
        }
    }
}
