package org.liberationdata.mauna.keys;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.liberationdata.mauna.auth.Scope;
import org.liberationdata.mauna.data.DataFile;
import org.liberationdata.mauna.http.Hashes;
import org.liberationdata.mauna.http.Reply;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Per-user keys, kept in {@code keys.json} in Mauna's data folder. A running Mauna and the {@code mauna keys} command
 * share the file: each change re-reads it under a lock, so neither undoes the other's, and is written whole to a
 * temporary file that then replaces it, so a reader never sees half of one. A running Mauna notices another's change
 * when it {@linkplain #refresh refreshes}.
 *
 * <p>The file holds each key's SHA-256, never its secret: a secret is 160 random bits, so a hash with no salt can't be
 * reversed, and a lookup by hash needs no secret kept anywhere.
 */
public final class KeyStore {

    /** The file's format: one that can move to a database later without changing what a key is. */
    static final int VERSION = 1;

    private static final System.Logger LOG = System.getLogger(KeyStore.class.getName());
    private static final HexFormat HEX = HexFormat.of();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final DataFile data;
    private final InstantSource clock;
    private final String derived;

    /** What was last read: the project, the keys by id and by hash, and the file's text then. */
    private Snapshot snapshot;
    /**
     * Whether keys were ever made here, as far as this store has seen: kept even if the file goes, since a keyed
     * Mauna made keyless by a deleted file would let anyone in.
     */
    private boolean used;
    /** Why the file was last refused, so a file gone bad is logged once, not every second. */
    private String complaint;
    /**
     * The keys live at the last refresh: kept, not worked out again, or a key that expired since would be missed, being
     * already dead by the clock when asked about.
     */
    private Set<String> lastLive;

    /**
     * @param text the file as read, null for none: compared whole, as a change can keep the file's size and, on a
     *             file system with a coarse clock, its time
     */
    private record Snapshot(String projectId, Map<String, ApiKey> byId, Map<String, ApiKey> byHash, String text) {
        static final Snapshot EMPTY = new Snapshot(null, Map.of(), Map.of(), null);
    }

    /** A key just made: the only time its secret is known. */
    public record Created(ApiKey key, String secret) {}

    /**
     * @param folder Mauna's data folder; made, readable by its owner only, when a key is first made
     */
    public KeyStore(Path folder, InstantSource clock) {
        this.data = new DataFile(folder.resolve("keys.json"));
        this.clock = Objects.requireNonNull(clock, "clock");
        this.derived = UUID.nameUUIDFromBytes(("mauna:" + folder.toAbsolutePath().normalize())
                .getBytes(StandardCharsets.UTF_8)).toString();
        this.snapshot = read();
        this.used = snapshot.projectId() != null;
        this.lastLive = liveIds(snapshot);
    }

    /**
     * Whether keys have ever been made here. Once they have, Mauna asks every caller for a key, even after the last
     * one is revoked or the file is deleted: revoking keys must never open a server to anyone.
     */
    public synchronized boolean inUse() { return used; }

    /**
     * The project id Deepgram's key routes name: one per store. Before its first key it is worked out from the
     * folder, and kept with that key, so a client can learn it, and make the first key, without the store being
     * written, and so {@linkplain #inUse in use}, by merely asking.
     */
    public synchronized String projectId() { return snapshot.projectId() != null ? snapshot.projectId() : derived; }

    /** The live key whose secret this is, or empty. */
    public synchronized Optional<ApiKey> holder(String secret) {
        ApiKey k = snapshot.byHash().get(hash(secret));
        return k != null && k.live(clock.instant()) ? Optional.of(k) : Optional.empty();
    }

    /** Whether a key is there and hasn't expired. */
    public synchronized boolean live(String id) {
        ApiKey k = snapshot.byId().get(id);
        return k != null && k.live(clock.instant());
    }

    /** Every key, oldest first. */
    public synchronized List<ApiKey> list() {
        return snapshot.byId().values().stream().sorted((a, b) -> a.created().compareTo(b.created())).toList();
    }

    /** One key. */
    public synchronized Optional<ApiKey> get(String id) { return Optional.ofNullable(snapshot.byId().get(id)); }

    /**
     * Makes a key; its secret is in the result, and nowhere else.
     *
     * @throws IllegalArgumentException for no scopes, or an expiry already past
     */
    public Created create(String comment, Set<Scope> scopes, List<String> tags, Instant expires) {
        return create(comment, scopes, tags, expires, null);
    }

    /**
     * Makes a key for the holder of another, {@code maker}, which must still work, checked in the file under the lock:
     * a server learns of a revocation made elsewhere only at its next {@link #refresh}, and a key revoked meanwhile
     * mustn't leave behind one that lives on. Nor may the new key outlive its maker: lifetime is a privilege, as scope
     * is, and a key that expires could otherwise make itself one that never does.
     *
     * @param maker the key making it, or null for the operator (the command line, the master key, a keyless Mauna)
     * @throws IllegalArgumentException for no scopes, an expiry already past, or one after the maker's
     * @throws Revoked                  if {@code maker} is gone or has expired
     */
    public Created create(String comment, Set<Scope> scopes, List<String> tags, Instant expires, String maker) {
        if (scopes.isEmpty()) throw new IllegalArgumentException("a key needs at least one scope");
        if (scopes.contains(Scope.GRANT))
            throw new IllegalArgumentException("grant isn't a key's scope: every key grants");
        Instant now = clock.instant();
        if (expires != null && !expires.isAfter(now)) throw new IllegalArgumentException("the expiry is already past");
        byte[] bytes = new byte[20];
        RANDOM.nextBytes(bytes);
        String secret = HEX.formatHex(bytes);   // 40 hex characters, as Deepgram's keys are
        ApiKey key = new ApiKey(UUID.randomUUID().toString(), comment, scopes, tags, now, expires, hash(secret));
        change(keys -> {
            if (maker != null) {
                ApiKey by = stillWorks(keys, maker);
                if (by.expires() != null && (expires == null || expires.isAfter(by.expires())))
                    throw new IllegalArgumentException("a key that expires can't make one that outlives it: give an"
                            + " expiry at or before " + by.expires());
            }
            keys.put(key.id(), key);
        });
        return new Created(key, secret);
    }

    /** The key asking for a change no longer works: revoked elsewhere, or expired, since it was checked. */
    public static final class Revoked extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Revoked(String message) { super(message); }
    }

    /** Removes a key; true if it was there. A Mauna holding it shuts its holder out at its next {@link #refresh}. */
    public boolean revoke(String id) { return revoke(id, null); }

    /**
     * Removes a key for the holder of another, {@code maker}, which must still work, checked in the file under the
     * lock, as for {@link #create(String, Set, List, Instant, String) create}: a key revoked elsewhere mustn't revoke
     * others before the server notices.
     *
     * @param maker the key asking, or null for the operator (the command line, the master key, a keyless Mauna)
     * @return true if the key was there
     * @throws Revoked if {@code maker} is gone or has expired
     */
    public boolean revoke(String id, String maker) {
        boolean[] there = {false};
        change(keys -> {
            if (maker != null) stillWorks(keys, maker);
            there[0] = keys.remove(id) != null;
        });
        return there[0];
    }

    /** The key asking for a change, as the file has it under the lock. */
    private ApiKey stillWorks(Map<String, ApiKey> keys, String maker) {
        ApiKey by = keys.get(maker);
        if (by == null || !by.live(clock.instant())) throw new Revoked("the key asking was revoked or has expired");
        return by;
    }

    /**
     * Re-reads the file if it changed, and says which keys stopped working since the last refresh: revoked here or
     * elsewhere, or expired. A file gone bad is logged and the keys last read kept, still expiring as they would:
     * dropping them would open a keyed Mauna to anyone.
     */
    public synchronized Set<String> refresh() {
        try {
            String text = text();
            if (!Objects.equals(text, snapshot.text())) {
                snapshot = parse(text);
                used |= snapshot.projectId() != null;
            }
            complaint = null;
        } catch (IllegalStateException e) {
            if (!e.getMessage().equals(complaint))
                LOG.log(System.Logger.Level.ERROR, "keeping the keys last read: " + e.getMessage());
            complaint = e.getMessage();
        }
        Set<String> live = liveIds(snapshot);
        Set<String> stopped = new HashSet<>(lastLive);
        stopped.removeAll(live);
        lastLive = live;
        return stopped;
    }

    private Set<String> liveIds(Snapshot s) {
        Instant now = clock.instant();
        Set<String> out = new HashSet<>();
        for (ApiKey k : s.byId().values()) if (k.live(now)) out.add(k.id());
        return out;
    }

    /** A change made under the lock, to what is on disk now, then written back. */
    private void change(java.util.function.Consumer<Map<String, ApiKey>> edit) {
        data.update(text -> {
            Snapshot current = parse(text);
            Map<String, ApiKey> keys = new HashMap<>(current.byId());
            edit.accept(keys);
            return serialize(current.projectId() != null ? current.projectId() : derived, keys);
        });
        synchronized (this) {
            snapshot = read();
            used |= snapshot.projectId() != null;
            // Live now, so the refresh after it is revoked says it stopped.
            lastLive.addAll(liveIds(snapshot));
        }
    }

    private static String serialize(String project, Map<String, ApiKey> keys) {
        ObjectNode root = Reply.JSON.createObjectNode();
        root.put("version", VERSION);
        root.put("project_id", project);
        ArrayNode list = root.putArray("keys");
        keys.values().stream().sorted((a, b) -> a.created().compareTo(b.created())).forEach(k -> {
            ObjectNode o = list.addObject();
            o.put("id", k.id());
            o.put("comment", k.comment());
            ArrayNode scopes = o.putArray("scopes");
            k.scopes().stream().map(s -> s.name().toLowerCase(Locale.ROOT)).sorted().forEach(scopes::add);
            ArrayNode tags = o.putArray("tags");
            k.tags().forEach(tags::add);
            o.put("created", k.created().toString());
            if (k.expires() != null) o.put("expires", k.expires().toString());
            o.put("sha256", k.sha256());
        });
        return Reply.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(root);
    }

    /**
     * The file as it is now: empty if there is none.
     *
     * @throws IllegalStateException for a file Mauna can't read: a newer format, or one edited by hand into nonsense.
     *                               Refusing to start beats starting with no keys, which would let anyone in
     */
    private Snapshot read() { return parse(text()); }

    /** The file's text, or null if there is none. */
    private String text() { return data.read(); }

    private Snapshot parse(String text) {
        if (text == null) return Snapshot.EMPTY;
        try {
            JsonNode root = Reply.JSON.readTree(text);
            int version = root.path("version").asInt(0);
            if (version != VERSION)
                throw new IllegalStateException(data.path() + " is format " + version + "; this Mauna reads " + VERSION);
            Map<String, ApiKey> byId = new HashMap<>(), byHash = new HashMap<>();
            for (JsonNode o : root.path("keys")) {
                Set<Scope> scopes = EnumSet.noneOf(Scope.class);
                for (JsonNode s : o.path("scopes")) scopes.add(Scope.valueOf(s.asString().toUpperCase(Locale.ROOT)));
                List<String> tags = new ArrayList<>();
                for (JsonNode t : o.path("tags")) tags.add(t.asString());
                String expires = o.path("expires").asString(null);
                ApiKey k = new ApiKey(o.path("id").asString(), o.path("comment").asString(""), scopes, tags,
                        Instant.parse(o.path("created").asString()), expires == null ? null : Instant.parse(expires),
                        o.path("sha256").asString());
                byId.put(k.id(), k);
                byHash.put(k.sha256(), k);
            }
            String project = root.path("project_id").asString(null);
            if (project == null) throw new IllegalStateException(data.path() + " has no project_id");
            return new Snapshot(project, Map.copyOf(byId), Map.copyOf(byHash), text);
        } catch (IllegalStateException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalStateException(data.path() + " isn't a key file Mauna can read: " + e.getMessage(), e);
        }
    }

    static String hash(String secret) {
        return HEX.formatHex(Hashes.sha256(secret.strip().getBytes(StandardCharsets.UTF_8)));
    }
}
