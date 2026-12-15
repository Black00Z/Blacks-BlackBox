package top.niunaijun.blackbox.core.system.user;

import org.junit.Test;
import org.junit.Rule;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class UserDeletionJournalTest {
    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void journalHasVersionedHeaderAndRoundTripsPendingIds() throws Exception {
        MemoryStore store = new MemoryStore();
        UserDeletionJournal journal = new UserDeletionJournal(store);
        journal.load();

        journal.begin(12);
        journal.begin(3);

        try (DataInputStream input = new DataInputStream(
                new java.io.ByteArrayInputStream(store.contents))) {
            assertEquals(UserDeletionJournal.MAGIC, input.readInt());
            assertEquals(UserDeletionJournal.VERSION, input.readInt());
            assertEquals(2, input.readInt());
            assertEquals(3, input.readInt());
            assertEquals(12, input.readInt());
            assertEquals(-1, input.read());
        }

        UserDeletionJournal reloaded = new UserDeletionJournal(store);
        reloaded.load();
        assertEquals(new java.util.LinkedHashSet<>(Arrays.asList(3, 12)),
                reloaded.getPendingUserIds());
        assertTrue(reloaded.contains(3));
        assertTrue(reloaded.contains(12));
    }

    @Test
    public void loadRejectsUnsupportedVersionAndInvalidEntries() throws Exception {
        assertInvalidJournal(rawJournal(UserDeletionJournal.MAGIC,
                UserDeletionJournal.VERSION + 1, new int[0]));
        assertInvalidJournal(rawJournal(UserDeletionJournal.MAGIC, UserDeletionJournal.VERSION,
                new int[]{-1}));
        assertInvalidJournal(rawJournal(UserDeletionJournal.MAGIC, UserDeletionJournal.VERSION,
                new int[]{4, 4}));
        assertInvalidJournal(rawJournal(0, UserDeletionJournal.VERSION, new int[0]));
    }

    @Test
    public void failedBeginStaysHiddenWithoutBeingAccidentallyCommittedByAnotherUser() throws Exception {
        MemoryStore store = new MemoryStore();
        UserDeletionJournal journal = new UserDeletionJournal(store);
        journal.load();
        store.failNextWrite = true;

        try {
            journal.begin(4);
            fail("Expected the tombstone write to fail");
        } catch (IOException expected) {
            assertTrue(journal.contains(4));
            assertTrue(journal.getPendingUserIds().isEmpty());
        }

        journal.begin(9);
        UserDeletionJournal reloaded = new UserDeletionJournal(store);
        reloaded.load();
        assertTrue(reloaded.contains(9));
        assertFalse(reloaded.contains(4));

        journal.begin(4);
        reloaded = new UserDeletionJournal(store);
        reloaded.load();
        assertTrue(reloaded.contains(4));
        assertTrue(reloaded.contains(9));
    }

    @Test
    public void failedCompletionLeavesDurableTombstoneForRetry() throws Exception {
        MemoryStore store = new MemoryStore();
        UserDeletionJournal journal = new UserDeletionJournal(store);
        journal.load();
        journal.begin(11);
        store.failNextWrite = true;

        try {
            journal.complete(11);
            fail("Expected journal completion to fail");
        } catch (IOException expected) {
            assertTrue(journal.contains(11));
        }

        UserDeletionJournal reloaded = new UserDeletionJournal(store);
        reloaded.load();
        assertTrue(reloaded.contains(11));
        reloaded.complete(11);

        UserDeletionJournal completed = new UserDeletionJournal(store);
        completed.load();
        assertFalse(completed.contains(11));
        assertEquals(Collections.emptySet(), completed.getPendingUserIds());
    }

    @Test
    public void atomicFileStoreRestoresBackupAfterInterruptedReplacement() throws Exception {
        File journalFile = new File(temporaryFolder.newFolder("atomic-journal"),
                "user-deletions.journal");
        UserDeletionJournal.AtomicFileStore store = new UserDeletionJournal.AtomicFileStore(journalFile);
        UserDeletionJournal journal = new UserDeletionJournal(store);
        journal.load();
        journal.begin(27);

        File backup = new File(journalFile.getPath() + ".bak");
        assertTrue("Expected the old journal to be movable to AtomicFile's backup path",
                journalFile.renameTo(backup));

        UserDeletionJournal recovered = new UserDeletionJournal(store);
        recovered.load();

        assertTrue(recovered.contains(27));
        assertTrue(journalFile.isFile());
        assertFalse(backup.exists());
    }

    @Test
    public void beginRejectsNegativeIds() throws Exception {
        UserDeletionJournal journal = new UserDeletionJournal(new MemoryStore());
        journal.load();
        try {
            journal.begin(-1);
            fail("Expected a negative user ID to be rejected");
        } catch (IOException expected) {
            assertTrue(journal.getPendingUserIds().isEmpty());
        }
    }

    private static void assertInvalidJournal(byte[] contents) throws Exception {
        UserDeletionJournal journal = new UserDeletionJournal(new MemoryStore(contents));
        try {
            journal.load();
            fail("Expected invalid journal data to be rejected");
        } catch (IOException expected) {
            assertFalse(journal.isLoaded());
        }
    }

    private static byte[] rawJournal(int magic, int version, int[] userIds) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            output.writeInt(magic);
            output.writeInt(version);
            output.writeInt(userIds.length);
            for (int userId : userIds) {
                output.writeInt(userId);
            }
        }
        return bytes.toByteArray();
    }

    private static final class MemoryStore implements UserDeletionJournal.Store {
        private byte[] contents;
        private boolean failNextWrite;

        MemoryStore() {
        }

        MemoryStore(byte[] contents) {
            this.contents = contents.clone();
        }

        @Override
        public byte[] read() {
            return contents == null ? null : contents.clone();
        }

        @Override
        public void write(byte[] nextContents) throws IOException {
            if (failNextWrite) {
                failNextWrite = false;
                throw new IOException("Simulated journal write failure");
            }
            contents = nextContents.clone();
        }
    }
}
