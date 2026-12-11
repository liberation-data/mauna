package org.liberationdata.mauna.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class KeyCheckTest {

    @Test
    void theMasterKeyIsTheMasters() {
        KeyCheck k = KeyCheck.master("sekrit");
        assertEquals(Optional.of(Principal.MASTER), k.holder("sekrit"));
        assertTrue(k.holder("sekrit ").isEmpty());
        assertTrue(k.holder("").isEmpty());
    }

    @Test
    void anotherChecksKeysAreTheMasters() {
        KeyCheck k = KeyCheck.accepting("a"::equals);
        assertEquals(Optional.of(Principal.MASTER), k.holder("a"));
        assertTrue(k.holder("b").isEmpty());
    }

    @Test
    void eitherChecksKeysAreTaken() {
        java.util.List<String> asked = new java.util.ArrayList<>();
        KeyCheck server = KeyCheck.accepting(k -> asked.add("server " + k) && k.equals("a"));
        KeyCheck own = KeyCheck.accepting(k -> asked.add("own " + k) && k.equals("b"));
        KeyCheck k = server.or(own);
        assertEquals(Optional.of(Principal.MASTER), k.holder("a"));
        assertEquals(Optional.of(Principal.MASTER), k.holder("b"));
        assertTrue(k.holder("c").isEmpty());
        // both asked every time, so the time taken doesn't say which one holds a key
        assertEquals(java.util.List.of("server a", "own a", "server b", "own b", "server c", "own c"), asked);
    }

    @Test
    void scopesAreWhatTheyAre() {
        assertTrue(Principal.MASTER.may(Scope.ADMIN));
        assertTrue(new Principal("t", java.util.Set.of()).scopes().isEmpty());
    }

    @Test
    void aKeyWhoseAnswerCanChangeIsAskedAgainAndTheMastersIsnt() {
        java.util.Set<String> accepted = java.util.concurrent.ConcurrentHashMap.newKeySet();
        accepted.addAll(java.util.List.of("a", "both"));
        KeyCheck server = KeyCheck.accepting(accepted::contains), master = KeyCheck.master("both");
        assertEquals(null, master.held("both"));
        // a key not held now is still asked again, so one revoked since its check is shut
        assertTrue(!server.held("other").getAsBoolean());
        KeyCheck k = server.or(master);
        java.util.function.BooleanSupplier a = k.held("a");
        assertTrue(!k.held("other").getAsBoolean());
        // the master holds it for good: nothing to ask again
        assertEquals(null, k.held("both"));
        assertEquals(null, master.or(KeyCheck.master("x")).held("x"));
        accepted.clear();
        assertTrue(!a.getAsBoolean());
    }
}
