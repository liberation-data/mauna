package org.fornax4j.mauna.auth;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.time.InstantSource;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.mauna.keys.KeyStore;

class AuthenticatorTest {

    /** Who {@code header} lets in. */
    private static Access access(Authenticator auth, String header) {
        return auth.authenticate(Credential.fromHeader(header)).orElseThrow();
    }

    @Test
    void aKeyChecksKeyIsAskedAgainAndAnythingElseIsnt() {
        Set<String> accepted = ConcurrentHashMap.newKeySet();
        accepted.add("server-key");
        AccessTokens tokens = new AccessTokens(InstantSource.system());
        Authenticator auth = new Authenticator(KeyCheck.accepting(accepted::contains), tokens);
        String token = tokens.mint("master", EnumSet.of(Scope.LISTEN), Duration.ofMinutes(1));

        BooleanSupplier held = access(auth, "Token server-key").stillValid();
        // a key sent as Bearer, as Mauna took before tokens, too
        BooleanSupplier asBearer = access(auth, "Bearer server-key").stillValid();
        assertTrue(held.getAsBoolean());
        assertTrue(asBearer.getAsBoolean());
        accepted.clear();
        assertFalse(held.getAsBoolean());
        assertFalse(asBearer.getAsBoolean());

        // nothing to ask again: a token tied to nothing, nor anyone on a Mauna without keys
        assertNull(access(auth, "Bearer " + token).stillValid());
        assertNull(new Authenticator(null, tokens).authenticate(Optional.empty()).orElseThrow().stillValid());
        assertNull(new Authenticator(null, tokens).authenticate(Credential.fromHeader("Token server-key"))
                .orElseThrow().stillValid());
    }

    @Test
    void aTokenOnlyCredentialTakesATokenAndNeverAKey() {
        AccessTokens tokens = new AccessTokens(InstantSource.system());
        Authenticator auth = new Authenticator(KeyCheck.master("sekrit"), tokens);
        String token = auth.grant(access(auth, "Token sekrit"), Duration.ofMinutes(1));
        assertTrue(auth.authenticate(Optional.of(new Credential(Credential.Scheme.TOKEN_ONLY, token))).isPresent());
        assertTrue(auth.authenticate(Optional.of(new Credential(Credential.Scheme.TOKEN_ONLY, "sekrit"))).isEmpty());
        assertTrue(auth.authenticate(Optional.of(new Credential(Credential.Scheme.TOKEN_ONLY, "nonsense"))).isEmpty());
    }

    @Test
    void aTokenMintedWithAKeyChecksKeyDiesWithTheKeyAndShutsWhatItOpened() {
        Set<String> accepted = ConcurrentHashMap.newKeySet();
        accepted.add("server-key");
        AccessTokens tokens = new AccessTokens(InstantSource.system());
        Authenticator auth = new Authenticator(KeyCheck.accepting(accepted::contains).or(KeyCheck.master("sekrit")),
                tokens);
        String token = auth.grant(access(auth, "Token server-key"), Duration.ofMinutes(1));
        String byMaster = auth.grant(access(auth, "Token sekrit"), Duration.ofMinutes(1));
        assertTrue(auth.authenticate(Credential.fromHeader("Bearer " + token)).isPresent());
        // a socket's credential, sent as a header or as a browser's subprotocols
        BooleanSupplier header = access(auth, "Bearer " + token).stillValid();
        BooleanSupplier subprotocol = auth.authenticate(Credential.fromSubprotocols(List.of("bearer", token)))
                .orElseThrow().stillValid();
        assertTrue(header.getAsBoolean());
        assertTrue(subprotocol.getAsBoolean());
        accepted.clear();
        assertTrue(auth.authenticate(Credential.fromHeader("Bearer " + token)).isEmpty());
        assertFalse(header.getAsBoolean());
        assertFalse(subprotocol.getAsBoolean());
        // the master key's can't be revoked: its token isn't tied to anything, as before
        assertTrue(auth.authenticate(Credential.fromHeader("Bearer " + byMaster)).isPresent());
        assertNull(access(auth, "Bearer " + byMaster).stillValid());
        assertNull(access(auth, "Token sekrit").stillValid());
        // nor is a per-user key's, which dies with that key's id
        String byUser = auth.grant(new Access(new Principal("k1", Set.of(Scope.LISTEN, Scope.GRANT), "k1"), () -> true),
                Duration.ofMinutes(1));
        assertNull(tokens.verify(byUser).orElseThrow().stillValid());
    }

    @Test
    void aKeyRevokedBetweenItsCheckAndTheSocketOrGrantIsStillAskedAgain() {
        Set<String> accepted = ConcurrentHashMap.newKeySet();
        accepted.add("server-key");
        Authenticator auth = new Authenticator(KeyCheck.accepting(accepted::contains).or(KeyCheck.master("sekrit")),
                new AccessTokens(InstantSource.system()));
        Access caller = access(auth, "Token server-key");
        // revoked after the caller was let in, before its socket is registered or its token minted
        accepted.clear();
        BooleanSupplier held = caller.stillValid();
        assertTrue(held != null && !held.getAsBoolean());
        assertFalse(caller.holds());
        String token = auth.grant(caller, Duration.ofMinutes(1));
        assertTrue(auth.authenticate(Credential.fromHeader("Bearer " + token)).isEmpty());
    }

    /**
     * What each kind of caller's socket and token is asked again with, inside a Fornax4j server (its keys, with a
     * MAUNA_API_KEY besides) and on its own: only what the server's keys file let in, and a per-user key's own
     * liveness, and nothing else; and while that file can't be read, no socket but those is shut.
     */
    @Test
    void eachCallerIsAskedAgainOnlyForWhatTheServerLetIn(@TempDir Path dir) {
        Set<String> accepted = ConcurrentHashMap.newKeySet();
        accepted.addAll(Set.of("server-key", "both"));
        boolean[] unreadable = {false};
        KeyCheck server = KeyCheck.accepting(k -> {
            if (unreadable[0]) throw new IllegalStateException("the keys file can't be read");
            return accepted.contains(k);
        });
        AccessTokens tokens = new AccessTokens(InstantSource.system());
        KeyStore store = new KeyStore(dir, InstantSource.system());
        KeyStore.Created userKey = store.create("user", EnumSet.of(Scope.LISTEN), List.of(), null);
        Authenticator plugin = new Authenticator(server.or(KeyCheck.master("sekrit")), tokens, store);
        // MAUNA_API_KEY one of the server's keys too
        Authenticator shared = new Authenticator(server.or(KeyCheck.master("both")), tokens);
        Authenticator standalone = new Authenticator(KeyCheck.master("both"), tokens);
        Access user = access(plugin, "Token " + userKey.secret());
        String userToken = plugin.grant(user, Duration.ofMinutes(1));
        String serverToken = plugin.grant(access(plugin, "Token server-key"), Duration.ofMinutes(1));
        String masterToken = plugin.grant(access(plugin, "Token sekrit"), Duration.ofMinutes(1));
        String bothToken = shared.grant(access(shared, "Token both"), Duration.ofMinutes(1));

        // asked again: what the server's keys let in, as a key or through a token minted with one
        BooleanSupplier serverKey = access(plugin, "Token server-key").stillValid();
        BooleanSupplier serverKeyToken = access(plugin, "Bearer " + serverToken).stillValid();
        assertTrue(serverKey.getAsBoolean() && serverKeyToken.getAsBoolean());
        // not asked: the MAUNA_API_KEY, a key that is both it and the server's, their tokens, and anyone on a keyless
        // Mauna
        Access master = access(plugin, "Token sekrit");
        assertNull(master.stillValid());
        assertNull(access(shared, "Token both").stillValid());
        assertNull(access(plugin, "Bearer " + masterToken).stillValid());
        assertNull(access(shared, "Bearer " + bothToken).stillValid());
        assertNull(new Authenticator(null, tokens).authenticate(Optional.empty()).orElseThrow().stillValid());
        // a per-user key, and its token, asked of that key alone (its sockets shut by its id); its token keeps nothing
        Access userByToken = access(plugin, "Bearer " + userToken);
        assertTrue(user.principal().keyId().equals(userByToken.principal().keyId()));
        assertTrue(user.holds() && userByToken.holds());
        assertNull(tokens.verify(userToken).orElseThrow().stillValid());
        // on its own, the master key isn't asked again, nor its tokens
        Access alone = access(standalone, "Token both");
        assertNull(alone.stillValid());
        assertNull(tokens.verify(standalone.grant(alone, Duration.ofMinutes(1))).orElseThrow().stillValid());

        // the server's keys file unreadable: only what it let in is asked, and can't say yes
        unreadable[0] = true;
        assertNull(master.stillValid());
        assertTrue(user.holds() && userByToken.holds());
        assertThrows(IllegalStateException.class, serverKey::getAsBoolean);
        unreadable[0] = false;
        // the server's key revoked: what it let in says no; the key it shares with MAUNA_API_KEY still opens Mauna
        accepted.clear();
        assertFalse(serverKey.getAsBoolean() || serverKeyToken.getAsBoolean());
        assertTrue(shared.authenticate(Credential.fromHeader("Bearer " + bothToken)).isPresent());
        assertTrue(user.holds() && userByToken.holds());
        // the per-user key revoked: it and its token say no
        store.revoke(userKey.key().id());
        assertFalse(user.holds() || userByToken.holds());
    }

    @Test
    void aTokenThatExpiresAsItsSocketOpensIsAskedWhatItWasTiedTo() {
        java.time.Instant[] now = {java.time.Instant.parse("2026-12-11T00:00:00Z")};
        AccessTokens tokens = new AccessTokens(() -> now[0]);
        Set<String> accepted = ConcurrentHashMap.newKeySet();
        accepted.add("server-key");
        Authenticator auth = new Authenticator(KeyCheck.accepting(accepted::contains).or(KeyCheck.master("sekrit")),
                tokens);
        String token = auth.grant(access(auth, "Token sekrit"), Duration.ofSeconds(1));
        Access caller = access(auth, "Bearer " + token);
        // expired after the caller was let in, before its socket is registered: a socket outlives its token
        String tied = auth.grant(access(auth, "Token server-key"), Duration.ofSeconds(1));
        Access tiedCaller = access(auth, "Bearer " + tied);
        now[0] = now[0].plusSeconds(2);
        // its tie dropped from the tokens kept, by the next one minted
        auth.grant(access(auth, "Token server-key"), Duration.ofSeconds(1));
        assertNull(caller.stillValid());
        // one tied to a server's key is still asked of that key, not of itself as a key
        assertTrue(tiedCaller.stillValid().getAsBoolean());
        accepted.clear();
        assertFalse(tiedCaller.holds());
    }
}
