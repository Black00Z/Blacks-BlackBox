package top.niunaijun.blackbox.core.system.user;

import androidx.core.util.AtomicFile;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;

/** Durable tombstones for virtual-user deletions that must be retried after failure or restart. */
public final class UserDeletionJournal {
    static final int MAGIC = 0x5553444A;
    static final int VERSION = 1;
    static final int MAX_PENDING_USERS = 4096;
    static final int MAX_JOURNAL_BYTES = 16 * 1024 + 16;

    public interface Store {
        byte[] read() throws IOException;
        void write(byte[] contents) throws IOException;
    }

    /** Stores the complete journal through AndroidX AtomicFile. */
    public static final class AtomicFileStore implements Store {
        private final File mFile;

        public AtomicFileStore(File file) {
            if (file == null) {
                throw new NullPointerException("Journal file must not be null");
            }
            mFile = file;
        }

        @Override
        public byte[] read() throws IOException {
            AtomicFile atomicFile = new AtomicFile(mFile);
            try (FileInputStream input = atomicFile.openRead()) {
                return readBounded(input);
            } catch (FileNotFoundException error) {
                File backup = new File(mFile.getPath() + ".bak");
                if (!mFile.exists() && !backup.exists()) {
                    return null;
                }
                throw error;
            }
        }

        @Override
        public void write(byte[] contents) throws IOException {
            if (contents == null || contents.length > MAX_JOURNAL_BYTES) {
                throw new IOException("User deletion journal exceeds its size limit");
            }
            File parent = mFile.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                throw new IOException("Could not create user deletion journal directory: " + parent);
            }

            AtomicFile atomicFile = new AtomicFile(mFile);
            FileOutputStream output = null;
            try {
                output = atomicFile.startWrite();
                output.write(contents);
                atomicFile.finishWrite(output);
                output = null;
            } catch (IOException | RuntimeException error) {
                if (output != null) {
                    try {
                        atomicFile.failWrite(output);
                    } catch (Throwable rollbackError) {
                        error.addSuppressed(rollbackError);
                    }
                }
                throw error;
            }
        }

        private static byte[] readBounded(InputStream input) throws IOException {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int total = 0;
            int count;
            while ((count = input.read(buffer)) != -1) {
                total += count;
                if (total > MAX_JOURNAL_BYTES) {
                    throw new IOException("User deletion journal exceeds its size limit");
                }
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private final Store mStore;
    private final Set<Integer> mDurableUserIds = new LinkedHashSet<>();
    // Failed writes stay hidden in this process, but are never included in a later user's commit.
    private final Set<Integer> mUnpersistedUserIds = new LinkedHashSet<>();
    private boolean mLoaded;

    public UserDeletionJournal(Store store) {
        if (store == null) {
            throw new NullPointerException("Journal store must not be null");
        }
        mStore = store;
    }

    public synchronized void load() throws IOException {
        byte[] contents = mStore.read();
        Set<Integer> loaded = decode(contents);
        mDurableUserIds.clear();
        mDurableUserIds.addAll(loaded);
        mUnpersistedUserIds.clear();
        mLoaded = true;
    }

    public synchronized boolean isLoaded() {
        return mLoaded;
    }

    public synchronized boolean contains(int userId) {
        requireLoaded();
        return mDurableUserIds.contains(userId) || mUnpersistedUserIds.contains(userId);
    }

    /** Returns only IDs known to be durably recorded and therefore safe to recover automatically. */
    public synchronized Set<Integer> getPendingUserIds() {
        requireLoaded();
        return Collections.unmodifiableSet(new LinkedHashSet<>(mDurableUserIds));
    }

    /** Persists the tombstone before the caller starts destructive cleanup. */
    public synchronized void begin(int userId) throws IOException {
        requireValidId(userId);
        requireLoaded();
        if (mDurableUserIds.contains(userId)) {
            return;
        }

        Set<Integer> next = new LinkedHashSet<>(mDurableUserIds);
        next.add(userId);
        try {
            mStore.write(encode(next));
            mDurableUserIds.clear();
            mDurableUserIds.addAll(next);
            mUnpersistedUserIds.remove(userId);
        } catch (IOException | RuntimeException error) {
            // Fail closed in memory. A later delete attempt retries this write before cleanup.
            mUnpersistedUserIds.add(userId);
            throw error;
        }
    }

    /** Removes the tombstone only after all cleanup and user.conf persistence have succeeded. */
    public synchronized void complete(int userId) throws IOException {
        requireValidId(userId);
        requireLoaded();
        if (!mDurableUserIds.contains(userId)) {
            throw new IOException("User deletion is not durably pending: " + userId);
        }

        Set<Integer> next = new LinkedHashSet<>(mDurableUserIds);
        next.remove(userId);
        mStore.write(encode(next));
        mDurableUserIds.clear();
        mDurableUserIds.addAll(next);
    }

    private static byte[] encode(Set<Integer> userIds) throws IOException {
        if (userIds.size() > MAX_PENDING_USERS) {
            throw new IOException("Too many pending user deletions: " + userIds.size());
        }
        TreeSet<Integer> sortedUserIds = new TreeSet<>();
        for (Integer userId : userIds) {
            if (userId == null || userId < 0) {
                throw new IOException("Invalid user ID in deletion journal: " + userId);
            }
            sortedUserIds.add(userId);
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(12 + userIds.size() * 4);
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(MAGIC);
            output.writeInt(VERSION);
            output.writeInt(userIds.size());
            for (Integer userId : sortedUserIds) {
                output.writeInt(userId);
            }
        }
        byte[] result = bytes.toByteArray();
        if (result.length > MAX_JOURNAL_BYTES) {
            throw new IOException("User deletion journal exceeds its size limit");
        }
        return result;
    }

    private static Set<Integer> decode(byte[] contents) throws IOException {
        Set<Integer> userIds = new LinkedHashSet<>();
        if (contents == null) {
            return userIds;
        }
        if (contents.length < 12 || contents.length > MAX_JOURNAL_BYTES) {
            throw new IOException("Invalid user deletion journal size: " + contents.length);
        }

        try (DataInputStream input = new DataInputStream(new java.io.ByteArrayInputStream(contents))) {
            if (input.readInt() != MAGIC) {
                throw new IOException("Invalid user deletion journal signature");
            }
            int version = input.readInt();
            if (version != VERSION) {
                throw new IOException("Unsupported user deletion journal version: " + version);
            }
            int count = input.readInt();
            if (count < 0 || count > MAX_PENDING_USERS || contents.length != 12 + count * 4) {
                throw new IOException("Invalid user deletion journal entry count: " + count);
            }
            for (int index = 0; index < count; index++) {
                int userId = input.readInt();
                if (userId < 0 || !userIds.add(userId)) {
                    throw new IOException("Invalid or duplicate user ID in deletion journal: " + userId);
                }
            }
            if (input.read() != -1) {
                throw new IOException("Unexpected trailing bytes in user deletion journal");
            }
        }
        return userIds;
    }

    private void requireLoaded() {
        if (!mLoaded) {
            throw new IllegalStateException("User deletion journal has not been loaded");
        }
    }

    private static void requireValidId(int userId) throws IOException {
        if (userId < 0) {
            throw new IOException("A real user ID must be non-negative: " + userId);
        }
    }
}
