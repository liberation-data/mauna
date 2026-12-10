package org.liberationdata.mauna.keys;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.mauna.auth.Scope;

class KeysCommandTest {

    @TempDir
    Path dir;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();

    private int run(String... args) {
        out.reset();
        err.reset();
        return KeysCommand.run(List.of(args), dir, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    private String out() { return out.toString(StandardCharsets.UTF_8); }

    @Test
    void createsListsAndRevokes() {
        assertEquals(0, run("create", "--scope", "listen,speak", "--comment", "kiosk", "--expires-in", "30d"));
        String id = out().lines().filter(l -> l.startsWith("id:")).findFirst().orElseThrow().substring(3).strip();
        String secret = out().lines().filter(l -> l.startsWith("key:")).findFirst().orElseThrow().substring(4).strip();
        KeyStore store = new KeyStore(dir, InstantSource.system());
        assertEquals(id, store.holder(secret).orElseThrow().id());
        assertEquals(java.util.EnumSet.of(Scope.LISTEN, Scope.SPEAK), store.holder(secret).orElseThrow().scopes());
        assertEquals(0, run("list"));
        assertTrue(out().contains(id) && out().contains("kiosk") && out().contains("listen,speak"), out());
        assertTrue(!out().contains(secret));
        assertEquals(0, run("revoke", id));
        assertEquals(1, run("revoke", id));
        assertEquals(0, run("list"));
        assertTrue(out().contains("no keys"));
    }

    @Test
    void mistakesAreUsageErrors() {
        assertEquals(2, run());
        assertEquals(2, run("create", "--comment", "x"));
        assertEquals(2, run("create", "--scope", "everything", "--comment", "x"));
        assertEquals(2, run("create", "--scope", "listen"));
        assertEquals(2, run("create", "--scope"));
        assertEquals(2, run("frobnicate"));
        assertEquals(2, KeysCommand.run(List.of("list"), null, new PrintStream(out), new PrintStream(err)));
    }

    @Test
    void durations() {
        assertEquals(Duration.ofDays(30), KeysCommand.duration("30d"));
        assertEquals(Duration.ofMinutes(90), KeysCommand.duration("90m"));
        for (String bad : List.of("", "d", "0h", "-1d", "5w", "xh"))
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> KeysCommand.duration(bad), bad);
        // Too long is told as too long, in any unit, at the ten years the key routes allow.
        assertEquals(Duration.ofDays(3650), KeysCommand.duration("3650d"));
        for (String tooLong : List.of("3651d", "400000000s", "99999999999d"))
            assertTrue(org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> KeysCommand.duration(tooLong), tooLong).getMessage().contains("3650d"), tooLong);
    }

    @Test
    void aDataFolderItCantUseIsOneLineNotAStackTrace() throws Exception {
        Path notAFolder = java.nio.file.Files.writeString(dir.resolve("file"), "x");
        int status = KeysCommand.run(List.of("create", "--scope", "listen", "--comment", "x"), notAFolder,
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(2, status);   // as a key file it can't read
        assertTrue(err.toString(StandardCharsets.UTF_8).startsWith("mauna keys: "), err.toString());
        Path readOnly = java.nio.file.Files.createDirectory(dir.resolve("ro"),
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                        java.nio.file.attribute.PosixFilePermissions.fromString("r-x------")));
        err.reset();
        status = KeysCommand.run(List.of("create", "--scope", "listen", "--comment", "x"), readOnly,
                new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(1, status);
        assertTrue(err.toString(StandardCharsets.UTF_8).startsWith("mauna keys: "), err.toString());
    }
}
