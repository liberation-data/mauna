package org.fornax4j.mauna.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FolderLockTest {

    @TempDir
    Path dir;

    @Test
    void aSecondHoldInThisProcessIsRefusedNamingTheFolder() {
        try (FolderLock _ = FolderLock.take(dir)) {
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> FolderLock.take(dir));
            assertTrue(e.getMessage().contains("another Mauna is using the data folder " + dir), e.getMessage());
            assertTrue(e.getMessage().contains("MAUNA_DATA_DIR"), e.getMessage());
        }
    }

    @Test
    void theFolderIsFreeOnceClosed() {
        FolderLock first = FolderLock.take(dir);
        first.close();
        first.close();
        try (FolderLock _ = FolderLock.take(dir)) {
            first.close();   // a hold closed again doesn't let go of the next
            assertThrows(IllegalStateException.class, () -> FolderLock.take(dir));
        }
    }

    @Test
    void makesTheFolderForItsOwnerOnly() throws Exception {
        Path folder = dir.resolve("made");
        try (FolderLock _ = FolderLock.take(folder)) {
            assertTrue(Files.isRegularFile(folder.resolve(FolderLock.FILE)));
            if (folder.getFileSystem().supportedFileAttributeViews().contains("posix"))
                assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(folder)));
        }
    }

    @Test
    void aFolderAnotherProcessHoldsIsRefusedUntilItLetsGo() throws Exception {
        Process other = anotherProcess(Holder.class, dir);
        try {
            BufferedReader said =
                    new BufferedReader(new InputStreamReader(other.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("held", said.readLine());
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> FolderLock.take(dir));
            assertTrue(e.getMessage().contains("another Mauna is using the data folder " + dir), e.getMessage());
            assertEquals(1, kept().size());   // the refused try's channel is kept, not closed
            other.getOutputStream().close();   // tells it to let go and end
            assertTrue(other.waitFor(30, TimeUnit.SECONDS));
            assertEquals(0, other.exitValue());
            FolderLock.take(dir).close();
            assertEquals(0, kept().size());   // the kept channel was reused
        } finally {
            other.destroyForcibly();
        }
    }

    @Test
    void aRefusedSecondHoldInThisProcessKeepsTheFirst() throws Exception {
        try (FolderLock _ = FolderLock.take(dir)) {
            assertThrows(IllegalStateException.class, () -> FolderLock.take(dir));
            assertEquals("refused", tryFromAnotherProcess(dir));
        }
    }

    @Test
    void aFolderItCantWriteIsRefusedSayingWhy() throws Exception {
        Assumptions.assumeTrue(dir.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-x------"));
        try {
            Assumptions.assumeFalse(Files.isWritable(dir), "writable all the same (root?)");
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> FolderLock.take(dir));
            assertTrue(e.getMessage().contains("couldn't lock the data folder " + dir), e.getMessage());
            assertTrue(e.getMessage().contains("AccessDeniedException"), e.getMessage());
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void anotherPathToAHeldFolderIsRefused() throws Exception {
        Path link = Files.createSymbolicLink(dir.resolveSibling(dir.getFileName() + "-link"), dir);
        try {
            try (FolderLock _ = FolderLock.take(dir)) {
                assertThrows(IllegalStateException.class, () -> FolderLock.take(link));
                assertEquals("refused", tryFromAnotherProcess(link));
            }
            FolderLock.take(link).close();
        } finally {
            Files.delete(link);
        }
    }

    @Test
    void aRefusedHoldFromAnotherClassLoaderKeepsTheFirst() throws Exception {
        // A Fornax4j server loads each plugin in a class loader of its own, so a second Mauna there has HELD of its own.
        URL classes = FolderLock.class.getProtectionDomain().getCodeSource().getLocation();
        try (FolderLock _ = FolderLock.take(dir);
                URLClassLoader other = new URLClassLoader(new URL[] {classes}, ClassLoader.getPlatformClassLoader())) {
            Class<?> theirs = other.loadClass(FolderLock.class.getName());
            InvocationTargetException e = assertThrows(InvocationTargetException.class,
                    () -> theirs.getMethod("take", Path.class).invoke(null, dir));
            assertTrue(e.getCause().getMessage().contains("another Mauna is using the data folder " + dir),
                    e.getCause().getMessage());
            assertEquals("refused", tryFromAnotherProcess(dir));
        }
    }

    @Test
    void refusalsFromAnotherClassLoaderKeepOneChannelPerFolder() throws Exception {
        // A plugin that a server restarts while the folder is held mustn't keep a channel open per try.
        URL classes = FolderLock.class.getProtectionDomain().getCodeSource().getLocation();
        try (FolderLock _ = FolderLock.take(dir);
                URLClassLoader other = new URLClassLoader(new URL[] {classes}, ClassLoader.getPlatformClassLoader())) {
            Class<?> theirs = other.loadClass(FolderLock.class.getName());
            for (int i = 0; i < 3; i++)
                assertThrows(InvocationTargetException.class,
                        () -> theirs.getMethod("take", Path.class).invoke(null, dir));
            Field kept = theirs.getDeclaredField("KEPT");
            kept.setAccessible(true);
            assertEquals(1, ((Map<?, ?>) kept.get(null)).size());
            assertEquals("refused", tryFromAnotherProcess(dir));
        }
    }

    @Test
    void aFolderAnotherClassLoaderLetGoCanBeTakenThere() throws Exception {
        URL classes = FolderLock.class.getProtectionDomain().getCodeSource().getLocation();
        try (URLClassLoader other = new URLClassLoader(new URL[] {classes}, ClassLoader.getPlatformClassLoader())) {
            Class<?> theirs = other.loadClass(FolderLock.class.getName());
            try (FolderLock _ = FolderLock.take(dir)) {
                assertThrows(InvocationTargetException.class,
                        () -> theirs.getMethod("take", Path.class).invoke(null, dir));
            }
            try (AutoCloseable _ = (AutoCloseable) theirs.getMethod("take", Path.class).invoke(null, dir)) {
                assertEquals("refused", tryFromAnotherProcess(dir));
                assertThrows(IllegalStateException.class, () -> FolderLock.take(dir));
            }
            FolderLock.take(dir).close();
        }
    }

    private static Map<?, ?> kept() throws Exception {
        Field kept = FolderLock.class.getDeclaredField("KEPT");
        kept.setAccessible(true);
        return (Map<?, ?>) kept.get(null);
    }

    /**
     * Starts {@code main} in another JVM on this test's class path, given {@code folder}. Like the test run's own
     * workers, it keeps no perf data and its temporary files in the run's folder: killed with the run, it leaves
     * nothing in the shared {@code /tmp} (#72).
     */
    private static Process anotherProcess(Class<?> main, Path folder) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        return new ProcessBuilder(java, "-XX:-UsePerfData", "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"),
                        "-cp", System.getProperty("java.class.path"), main.getName(), folder.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
    }

    /** Has another process try to take {@code folder} and let it go: "took" or "refused". */
    private static String tryFromAnotherProcess(Path folder) throws Exception {
        Process other = anotherProcess(Trier.class, folder);
        try {
            BufferedReader said =
                    new BufferedReader(new InputStreamReader(other.getInputStream(), StandardCharsets.UTF_8));
            String answer = said.readLine();
            assertTrue(other.waitFor(30, TimeUnit.SECONDS));
            return answer;
        } finally {
            other.destroyForcibly();
        }
    }

    /** Another process: tries to take the folder named, lets it go, and says whether it took it. */
    static final class Trier {
        public static void main(String[] args) {
            try {
                FolderLock.take(Path.of(args[0])).close();
                System.out.println("took");
            } catch (IllegalStateException e) {
                System.out.println("refused");
            }
        }
    }

    /** Another process: holds the folder named, says so, and lets go when its input ends. */
    static final class Holder {
        public static void main(String[] args) throws Exception {
            try (FolderLock _ = FolderLock.take(Path.of(args[0]))) {
                System.out.println("held");
                System.out.flush();
                while (System.in.read() != -1) {
                    // waits for the end of its input
                }
            }
        }
    }
}
