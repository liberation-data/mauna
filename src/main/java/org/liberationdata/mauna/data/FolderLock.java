package org.liberationdata.mauna.data;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Mauna's hold on its data folder: one Mauna per folder at a time. Mauna standalone and Mauna as a Fornax4j server's
 * plugin default to the same folder, so both running would serve one set of keys and one usage file, each reporting
 * usage without what the other holds in memory, and an operator couldn't tell which served what. The second to start
 * refuses instead, naming the folder. The {@code mauna keys} command takes no hold: it is meant to change keys under a
 * running Mauna, and each of its changes is made under the file's own lock ({@link DataFile}).
 *
 * <p>The hold is an OS lock on {@code mauna.lock} in the folder, so it ends with the process that took it, however that
 * process ends: a Mauna killed leaves nothing for the next one to clear.
 */
public final class FolderLock implements AutoCloseable {

    /** The file locked, in the data folder. */
    static final String FILE = "mauna.lock";

    /**
     * The folders held in this JVM through this class (one per class loader), by file key (or real path where there is
     * none). The OS lock is per process, and closing any channel on the file lets it go, so a second try here is refused
     * before it opens one.
     */
    private static final Set<Object> HELD = new HashSet<>();

    /**
     * Channels a refused try opened, by folder key: the file was locked in this JVM but not through {@link #HELD} (by a
     * FolderLock in another class loader: a Fornax4j server loads each plugin in one of its own), or by another
     * process, which one of this JVM's other class loaders may take over at any moment. Closing one would let such a
     * lock go, so it is kept open, and the next try on that folder uses it rather than open another: one per folder.
     */
    private static final Map<Object, FileChannel> KEPT = new HashMap<>();

    private final FileChannel channel;
    private final Object key;
    private boolean closed;

    private FolderLock(FileChannel channel, Object key) {
        this.channel = channel;
        this.key = key;
    }

    /**
     * Takes the folder, making it, readable by its owner only, if it isn't there.
     *
     * @throws IllegalStateException if another Mauna holds it, in this process or another, or it can't be locked: the
     *                               operator must stop that Mauna or give this one a folder of its own
     */
    public static FolderLock take(Path folder) {
        FileChannel channel = null;
        synchronized (HELD) {
            try {
                DataFile.createFolder(folder);
                Object key = key(folder);
                if (HELD.contains(key)) throw inUse(folder);   // a Mauna in this JVM holds it
                channel = KEPT.remove(key);
                if (channel == null)
                    channel = FileChannel.open(folder.resolve(FILE), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock lock;
                try {
                    lock = channel.tryLock();
                } catch (OverlappingFileLockException e) {
                    KEPT.put(key, channel);   // locked in this JVM other than by this class's FolderLocks: see KEPT
                    channel = null;
                    throw inUse(folder);
                }
                if (lock == null) {
                    // Another process holds it. Kept, not closed: should one of this JVM's other class loaders take
                    // the lock between that answer and a close, the close would drop that lock.
                    KEPT.put(key, channel);
                    channel = null;
                    throw inUse(folder);
                }
                HELD.add(key);
                FolderLock held = new FolderLock(channel, key);
                channel = null;
                return held;
            } catch (IOException e) {
                throw new IllegalStateException("couldn't lock the data folder " + folder + ": " + e, e);
            } finally {
                closeQuietly(channel);   // not held nor kept: a channel opened is closed whatever went wrong
            }
        }
    }

    private static IllegalStateException inUse(Path folder) {
        return new IllegalStateException("another Mauna is using the data folder " + folder + ": stop it, or give this "
                + "one a folder of its own with MAUNA_DATA_DIR");
    }

    /** What names the folder whichever path reaches it: its file key, or its real path where there is none. */
    private static Object key(Path folder) throws IOException {
        Object key = Files.readAttributes(folder, BasicFileAttributes.class).fileKey();
        return key != null ? key : folder.toRealPath();
    }

    /** Lets the folder go. Safe to call more than once. */
    @Override
    public void close() {
        synchronized (HELD) {
            if (closed) return;
            closed = true;
            closeQuietly(channel);   // closing the channel releases its lock
            HELD.remove(key);
        }
    }

    private static void closeQuietly(FileChannel channel) {
        if (channel == null) return;
        try {
            channel.close();
        } catch (IOException e) {
            // Nothing to do: the lock ends with the process at the latest.
        }
    }
}
