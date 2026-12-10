package org.liberationdata.mauna.data;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * A file in Mauna's data folder that a running Mauna and the {@code mauna} command may both change: keys, usage. Each
 * change re-reads the file under a lock, so neither undoes the other's, and writes it whole to a temporary file that
 * then replaces it, so a reader never sees half of one. The folder is made readable by its owner only, and so is the
 * file.
 */
public final class DataFile {

    /**
     * Held around the file lock: a second thread of one JVM asking for a lock its JVM holds is refused, not queued.
     * Changes are rare, so one for every file costs nothing.
     */
    private static final Object CHANGES = new Object();

    private final Path file;
    private final Path lock;

    /** @param file the file, in Mauna's data folder; {@code <file>.lock} beside it is the lock */
    public DataFile(Path file) {
        this.file = Objects.requireNonNull(file, "file");
        this.lock = file.resolveSibling(file.getFileName() + ".lock");
    }

    /** Where it is. */
    public Path path() { return file; }

    /**
     * Its text, or null if there is none.
     *
     * @throws IllegalStateException if it is there but can't be read
     */
    public String read() {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            throw new IllegalStateException("couldn't read " + file + ": " + e, e);
        }
    }

    /**
     * Changes it under the lock: {@code edit} is given the text as it is now (null if there is none) and returns the
     * new text, or null to leave it as it is. What {@code edit} throws is thrown here, and nothing is written.
     *
     * @return the text written, or the text left
     * @throws UncheckedIOException if the folder or the file can't be written
     */
    public String update(UnaryOperator<String> edit) {
        synchronized (CHANGES) {
            try {
                createFolder(file.getParent());
                try (FileChannel ch = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                    ch.lock();   // released when the channel closes
                    String now = read();
                    String next = edit.apply(now);
                    if (next == null) return now;
                    write(next);
                    return next;
                }
            } catch (IOException e) {
                throw new UncheckedIOException("couldn't write " + file + ": " + e, e);
            }
        }
    }

    /** Makes Mauna's data folder, readable by its owner only, unless it is there already. */
    static void createFolder(Path folder) throws IOException {
        if (Files.isDirectory(folder)) return;
        try {
            if (posix(folder)) Files.createDirectories(folder, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
            else Files.createDirectories(folder);
        } catch (FileAlreadyExistsException e) {
            // made meanwhile
        }
    }

    private static boolean posix(Path path) {
        return path.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    private void write(String text) throws IOException {
        Path temp = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
        try {
            if (posix(file)) Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------"));
            Files.writeString(temp, text);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
