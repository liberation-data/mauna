package org.liberationdata.mauna.keys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.mauna.auth.Scope;

class KeyStoreTest {

    @TempDir
    Path dir;

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-10T00:00:00Z"));
    private final InstantSource clock = () -> now.get();

    @Test
    void aKeyIsFoundByItsSecretAndTheFileHoldsOnlyItsHash() throws Exception {
        KeyStore s = new KeyStore(dir.resolve("data"), clock);
        assertFalse(s.inUse());
        KeyStore.Created k = s.create("kiosk", EnumSet.of(Scope.LISTEN), List.of("lobby"), null);
        assertEquals(40, k.secret().length());
        assertTrue(s.inUse());
        assertEquals(k.key(), s.holder(k.secret()).orElseThrow());
        assertTrue(s.holder("not-it").isEmpty());
        String file = Files.readString(dir.resolve("data/keys.json"));
        assertFalse(file.contains(k.secret()));
        assertTrue(file.contains(KeyStore.hash(k.secret())));
        assertEquals(PosixFilePermissions.fromString("rw-------"),
                Files.getPosixFilePermissions(dir.resolve("data/keys.json")));
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(dir.resolve("data")));
    }

    @Test
    void anotherStoreOnTheSameFolderSeesChangesOnRefreshAndSaysWhatStopped() {
        KeyStore server = new KeyStore(dir, clock), cli = new KeyStore(dir, clock);
        KeyStore.Created a = cli.create("a", EnumSet.of(Scope.SPEAK), List.of(), null);
        KeyStore.Created b = cli.create("b", EnumSet.of(Scope.SPEAK), List.of(), now.get().plusSeconds(60));
        assertTrue(server.holder(a.secret()).isEmpty());   // not read yet
        assertEquals(Set.of(), server.refresh());
        assertTrue(server.holder(a.secret()).isPresent());
        cli.revoke(a.key().id());
        assertEquals(Set.of(a.key().id()), server.refresh());
        now.set(now.get().plusSeconds(61));
        assertEquals(Set.of(b.key().id()), server.refresh());   // expired
        assertTrue(server.holder(b.secret()).isEmpty());
        assertEquals(Set.of(), server.refresh());
    }

    @Test
    void aKeyMadeAndRevokedHereBetweenRefreshesIsSaidToHaveStopped() {
        KeyStore s = new KeyStore(dir, clock);
        KeyStore.Created a = s.create("a", EnumSet.of(Scope.LISTEN), List.of(), null);
        s.revoke(a.key().id());
        assertEquals(Set.of(a.key().id()), s.refresh());
    }

    @Test
    void theProjectIdIsKnownBeforeTheFirstKeyAndKeptWithIt() {
        KeyStore s = new KeyStore(dir, clock);
        String before = s.projectId();
        assertFalse(s.inUse());   // asking wrote nothing
        s.create("a", EnumSet.of(Scope.LISTEN), List.of(), null);
        assertEquals(before, s.projectId());
        assertEquals(before, new KeyStore(dir, clock).projectId());
    }

    @Test
    void revokingTheLastKeyLeavesTheStoreInUse() {
        KeyStore s = new KeyStore(dir, clock);
        KeyStore.Created a = s.create("a", EnumSet.of(Scope.LISTEN), List.of(), null);
        assertTrue(s.revoke(a.key().id()));
        assertFalse(s.revoke(a.key().id()));
        assertTrue(s.inUse());
        assertTrue(new KeyStore(dir, clock).inUse());
    }

    @Test
    void refusesWhatIsntAKey() {
        KeyStore s = new KeyStore(dir, clock);
        assertThrows(IllegalArgumentException.class, () -> s.create("a", Set.of(), List.of(), null));
        assertThrows(IllegalArgumentException.class, () -> s.create("a", EnumSet.of(Scope.GRANT), List.of(), null));
        assertThrows(IllegalArgumentException.class, () -> s.create("a", EnumSet.of(Scope.LISTEN), List.of(),
                now.get()));
    }

    @Test
    void aFileItCantReadStopsItRatherThanLetEveryoneIn() throws Exception {
        Files.writeString(dir.resolve("keys.json"), "{\"version\": 2}");
        assertThrows(IllegalStateException.class, () -> new KeyStore(dir, clock));
        Files.writeString(dir.resolve("keys.json"), "nonsense");
        assertThrows(IllegalStateException.class, () -> new KeyStore(dir, clock));
    }

    @Test
    void changesFromManyThreadsAreAllKept() throws Exception {
        KeyStore s = new KeyStore(dir, clock);
        List<Thread> threads = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++)
            threads.add(Thread.ofVirtual().start(() -> s.create("x", EnumSet.of(Scope.LISTEN), List.of(), null)));
        for (Thread t : threads) t.join(Duration.ofSeconds(10));
        assertEquals(8, new KeyStore(dir, clock).list().size());
    }

    @Test
    void aKeyFileDeletedWhileRunningLeavesTheStoreInUse() throws Exception {
        KeyStore s = new KeyStore(dir, clock);
        KeyStore.Created a = s.create("a", EnumSet.of(Scope.LISTEN), List.of(), null);
        Files.delete(dir.resolve("keys.json"));
        assertEquals(Set.of(a.key().id()), s.refresh());
        assertTrue(s.inUse());   // else a keyed Mauna would let anyone in
        assertTrue(s.holder(a.secret()).isEmpty());
    }

    @Test
    void aChangeThatKeepsTheFilesSizeAndTimeIsStillSeen() throws Exception {
        KeyStore server = new KeyStore(dir, clock), cli = new KeyStore(dir, clock);
        KeyStore.Created a = cli.create("a", EnumSet.of(Scope.LISTEN), List.of(), null);
        server.refresh();
        Path file = dir.resolve("keys.json");
        FileTime stamp = Files.getLastModifiedTime(file);
        long size = Files.size(file);
        cli.revoke(a.key().id());
        cli.create("b", EnumSet.of(Scope.LISTEN), List.of(), null);
        assertEquals(size, Files.size(file));
        Files.setLastModifiedTime(file, stamp);   // as a file system with a coarse clock would leave it
        assertEquals(Set.of(a.key().id()), server.refresh());
        assertTrue(server.holder(a.secret()).isEmpty());
    }

    @Test
    void aFileGoneBadKeepsTheKeysLastReadAndStillSaysWhichExpired() throws Exception {
        KeyStore s = new KeyStore(dir, clock);
        KeyStore.Created a = s.create("a", EnumSet.of(Scope.LISTEN), List.of(), now.get().plusSeconds(60));
        KeyStore.Created b = s.create("b", EnumSet.of(Scope.LISTEN), List.of(), null);
        Files.writeString(dir.resolve("keys.json"), "nonsense");
        assertEquals(Set.of(), s.refresh());
        assertTrue(s.holder(b.secret()).isPresent());
        now.set(now.get().plusSeconds(61));
        assertEquals(Set.of(a.key().id()), s.refresh());
    }

    @Test
    void aKeyThatExpiresMakesNoneThatOutlivesIt() {
        KeyStore s = new KeyStore(dir, clock);
        Instant limit = now.get().plusSeconds(60);
        String admin = s.create("ops", EnumSet.of(Scope.ADMIN), List.of(), limit).key().id();
        IllegalArgumentException never = assertThrows(IllegalArgumentException.class,
                () -> s.create("x", EnumSet.of(Scope.LISTEN), List.of(), null, admin));
        assertTrue(never.getMessage().contains(limit.toString()), never.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> s.create("x", EnumSet.of(Scope.LISTEN), List.of(), limit.plusSeconds(1), admin));
        assertEquals(limit, s.create("x", EnumSet.of(Scope.LISTEN), List.of(), limit, admin).key().expires());
        // A key that never expires, and the operator, are unaffected.
        String forever = s.create("root", EnumSet.of(Scope.ADMIN), List.of(), null).key().id();
        assertEquals(null, s.create("y", EnumSet.of(Scope.LISTEN), List.of(), null, forever).key().expires());
        assertEquals(4, s.list().size());
    }

    @Test
    void aKeyRevokedElsewhereMakesNoneBeforeTheServerNotices() {
        KeyStore server = new KeyStore(dir, clock), cli = new KeyStore(dir, clock);
        String admin = cli.create("ops", EnumSet.of(Scope.ADMIN), List.of(), null).key().id();
        server.refresh();
        cli.revoke(admin);
        // The server hasn't refreshed, so it still takes the key; the file under the lock says no.
        assertTrue(server.live(admin));
        assertThrows(KeyStore.Revoked.class, () -> server.create("x", EnumSet.of(Scope.LISTEN), List.of(), null,
                admin));
        assertEquals(List.of(), cli.list().stream().filter(k -> !k.id().equals(admin)).toList());
        // Nor one that has expired since it was checked.
        String brief = cli.create("brief", EnumSet.of(Scope.ADMIN), List.of(), now.get().plusSeconds(5)).key().id();
        now.set(now.get().plusSeconds(6));
        assertThrows(KeyStore.Revoked.class, () -> server.create("y", EnumSet.of(Scope.LISTEN), List.of(), null,
                brief));
    }

    @Test
    void aKeyRevokedElsewhereRevokesNoneBeforeTheServerNotices() {
        KeyStore server = new KeyStore(dir, clock), cli = new KeyStore(dir, clock);
        String admin = cli.create("ops", EnumSet.of(Scope.ADMIN), List.of(), null).key().id();
        String other = cli.create("kiosk", EnumSet.of(Scope.LISTEN), List.of(), null).key().id();
        server.refresh();
        cli.revoke(admin);
        // The server hasn't refreshed, so it still takes the key; the file under the lock says no.
        assertTrue(server.live(admin));
        assertThrows(KeyStore.Revoked.class, () -> server.revoke(other, admin));
        assertTrue(cli.get(other).isPresent());
        // Nor one that has expired since it was checked.
        String brief = cli.create("brief", EnumSet.of(Scope.ADMIN), List.of(), now.get().plusSeconds(5)).key().id();
        now.set(now.get().plusSeconds(6));
        assertThrows(KeyStore.Revoked.class, () -> server.revoke(other, brief));
        assertTrue(cli.get(other).isPresent());
        // A live key may, its own included; the operator always may.
        String root = cli.create("root", EnumSet.of(Scope.ADMIN), List.of(), null).key().id();
        assertTrue(server.revoke(other, root));
        assertTrue(server.revoke(root, root));
        assertFalse(server.revoke(root, null));
    }
}
