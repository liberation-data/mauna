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
    void scopesAreWhatTheyAre() {
        assertTrue(Principal.MASTER.may(Scope.ADMIN));
        assertTrue(new Principal("t", java.util.Set.of()).scopes().isEmpty());
    }
}
