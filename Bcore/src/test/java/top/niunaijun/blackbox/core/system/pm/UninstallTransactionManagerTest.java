package top.niunaijun.blackbox.core.system.pm;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class UninstallTransactionManagerTest {
    @Test
    public void fileOperationsRemoveDanglingSymlinksInsideQuarantine() throws Exception {
        File directory = temporaryFolder.newFolder("dangling-quarantine").getCanonicalFile();
        File link = new File(directory, "broken-link");
        Files.createSymbolicLink(link.toPath(), new File(directory, "missing").toPath());
        UninstallTransactionManager.DefaultFileOperations files =
                new UninstallTransactionManager.DefaultFileOperations();

        assertTrue(files.exists(link));
        assertTrue(files.deleteRecursively(directory));
        assertFalse(Files.isSymbolicLink(link.toPath()));
        assertFalse(directory.exists());
    }
    private static final String PACKAGE_NAME = "com.example.app";
    private static final String TRANSACTION_ID = "00000000-0000-0000-0000-000000000001";

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void oversizedPrepareIsRejectedBeforePublishingAndRecoveryRemainsAvailable()
            throws Exception {
        File root = temporaryFolder.newFolder("oversized-journal");
        File journalDirectory = new File(root.getCanonicalFile(), "journals");
        UninstallTransactionManager manager = manager(root, new FailingFileOperations());
        List<UninstallTransactionManager.PathSpec> paths =
                Collections.nCopies(UninstallTransactionManager.MAX_JOURNAL_ENTRIES + 1,
                        (UninstallTransactionManager.PathSpec) null);

        try {
            prepare(manager, UninstallTransactionManager.Kind.FULL, -1, true, false,
                    Collections.<Integer>emptyList(), paths);
            fail("Expected an oversized uninstall journal to be rejected");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("entries"));
        }

        assertFalse(journalDirectory.exists());
        assertTrue(new UninstallTransactionManager.FileJournalStore(journalDirectory)
                .readAll().isEmpty());
        manager.recover(unused -> false, unused -> fail("No journal should need recovery"));
        assertFalse(journalDirectory.exists());
    }

    @Test
    public void stagingFailureRestoresPreviouslyMovedPaths() throws Exception {
        File root = temporaryFolder.newFolder("staging-failure");
        FailingFileOperations operations = new FailingFileOperations();
        operations.failRenameOnCall = 2;
        UninstallTransactionManager manager = manager(root, operations);
        File first = source(root, "user-0/ce");
        File second = source(root, "user-0/de");
        List<UninstallTransactionManager.PathSpec> paths = Arrays.asList(
                spec(UninstallTransactionManager.Role.CE, 0, first),
                spec(UninstallTransactionManager.Role.DE, 0, second));

        UninstallTransactionManager.Journal journal = prepare(manager,
                UninstallTransactionManager.Kind.USER, 0, false, false,
                Collections.singletonList(0), paths);
        try {
            manager.stage(journal);
            fail("Expected the second staging rename to fail");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Could not stage"));
        }

        assertTrue(first.isDirectory());
        assertTrue(second.isDirectory());
        assertFalse(manager.hasUnresolved(PACKAGE_NAME));
    }

    @Test
    public void failedSettingsCommitRollsBackStagedPaths() throws Exception {
        File root = temporaryFolder.newFolder("settings-failure");
        UninstallTransactionManager manager = manager(root, new FailingFileOperations());
        File data = source(root, "user-4/ce");
        UninstallTransactionManager.Journal journal = prepare(manager,
                UninstallTransactionManager.Kind.USER, 4, false, false,
                Collections.singletonList(4), Collections.singletonList(
                        spec(UninstallTransactionManager.Role.CE, 4, data)));
        journal = manager.stage(journal);
        journal = manager.markCommitting(journal);

        manager.rollback(journal);

        assertTrue(data.isDirectory());
        assertFalse(manager.hasUnresolved(PACKAGE_NAME));
    }

    @Test
    public void failedRollbackLeavesJournalRetryableForRecovery() throws Exception {
        File root = temporaryFolder.newFolder("rollback-retry");
        FailingFileOperations operations = new FailingFileOperations();
        operations.failRenameOnCall = 2;
        UninstallTransactionManager manager = manager(root, operations);
        File data = source(root, "user-6/ce");
        UninstallTransactionManager.Journal journal = prepare(manager,
                UninstallTransactionManager.Kind.USER, 6, false, false,
                Collections.singletonList(6), Collections.singletonList(
                        spec(UninstallTransactionManager.Role.CE, 6, data)));
        journal = manager.stage(journal);
        journal = manager.markCommitting(journal);
        File quarantine = new File(journal.entries.get(0).quarantinePath);

        try {
            manager.rollback(journal);
            fail("Expected rollback to fail while restoring the quarantined data");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Could not restore uninstall path"));
        }

        assertFalse(data.exists());
        assertTrue(quarantine.isDirectory());
        assertTrue(manager.hasUnresolved(PACKAGE_NAME));

        manager.recover(unused -> false, unused -> fail("Uncommitted settings must roll back"));

        assertTrue(data.isDirectory());
        assertFalse(quarantine.exists());
        assertFalse(manager.hasUnresolved(PACKAGE_NAME));
    }

    @Test
    public void recoveryUsesPersistedSettingsAcrossCommitCrashWindow() throws Exception {
        File rollbackRoot = temporaryFolder.newFolder("commit-window-rollback");
        UninstallTransactionManager rollbackManager = manager(rollbackRoot,
                new FailingFileOperations());
        File rollbackData = source(rollbackRoot, "user-2/external");
        UninstallTransactionManager.Journal rollbackJournal = prepare(rollbackManager,
                UninstallTransactionManager.Kind.USER, 2, false, false,
                Collections.singletonList(2), Collections.singletonList(
                        spec(UninstallTransactionManager.Role.EXTERNAL, 2, rollbackData)));
        rollbackJournal = rollbackManager.stage(rollbackJournal);
        rollbackManager.markCommitting(rollbackJournal);

        rollbackManager.recover(journal -> false, journal -> fail("Uncommitted settings must roll back"));
        assertTrue(rollbackData.isDirectory());
        assertFalse(rollbackManager.hasUnresolved(PACKAGE_NAME));

        File commitRoot = temporaryFolder.newFolder("commit-window-forward");
        UninstallTransactionManager commitManager = manager(commitRoot,
                new FailingFileOperations());
        File committedData = source(commitRoot, "user-3/de");
        UninstallTransactionManager.Journal commitJournal = prepare(commitManager,
                UninstallTransactionManager.Kind.USER, 3, false, false,
                Collections.singletonList(3), Collections.singletonList(
                        spec(UninstallTransactionManager.Role.DE, 3, committedData)));
        commitJournal = commitManager.stage(commitJournal);
        commitManager.markCommitting(commitJournal);
        AtomicInteger committedCallbacks = new AtomicInteger();

        commitManager.recover(journal -> true, journal -> committedCallbacks.incrementAndGet());

        assertFalse(committedData.exists());
        assertEquals(1, committedCallbacks.get());
        assertFalse(commitManager.hasUnresolved(PACKAGE_NAME));
    }

    @Test
    public void failedRestoreSettingsSaveDefersToPersistedSettingsRecovery() throws Exception {
        File committedRoot = temporaryFolder.newFolder("restore-save-committed");
        UninstallTransactionManager committedManager = manager(committedRoot,
                new FailingFileOperations());
        File committedData = source(committedRoot, "user-7/ce");
        UninstallTransactionManager.Journal committedJournal = prepare(committedManager,
                UninstallTransactionManager.Kind.USER, 7, false, false,
                Collections.singletonList(7), Collections.singletonList(
                        spec(UninstallTransactionManager.Role.CE, 7, committedData)));
        committedJournal = committedManager.stage(committedJournal);
        committedJournal = committedManager.markCommitting(committedJournal);
        File committedQuarantine = new File(committedJournal.entries.get(0).quarantinePath);

        committedManager.handleSettingsSaveFailure(committedJournal, false);

        assertFalse(committedData.exists());
        assertTrue(committedQuarantine.isDirectory());
        assertTrue(committedManager.hasUnresolved(PACKAGE_NAME));
        committedManager.recover(unused -> true, unused -> { });
        assertFalse(committedData.exists());
        assertFalse(committedQuarantine.exists());
        assertFalse(committedManager.hasUnresolved(PACKAGE_NAME));

        File rollbackRoot = temporaryFolder.newFolder("restore-save-rollback");
        UninstallTransactionManager rollbackManager = manager(rollbackRoot,
                new FailingFileOperations());
        File rollbackData = source(rollbackRoot, "user-8/de");
        UninstallTransactionManager.Journal rollbackJournal = prepare(rollbackManager,
                UninstallTransactionManager.Kind.USER, 8, false, false,
                Collections.singletonList(8), Collections.singletonList(
                        spec(UninstallTransactionManager.Role.DE, 8, rollbackData)));
        rollbackJournal = rollbackManager.stage(rollbackJournal);
        rollbackJournal = rollbackManager.markCommitting(rollbackJournal);
        File rollbackQuarantine = new File(rollbackJournal.entries.get(0).quarantinePath);

        rollbackManager.handleSettingsSaveFailure(rollbackJournal, false);

        assertFalse(rollbackData.exists());
        assertTrue(rollbackQuarantine.isDirectory());
        rollbackManager.recover(unused -> false, unused -> fail(
                "Uncommitted settings must roll back"));
        assertTrue(rollbackData.isDirectory());
        assertFalse(rollbackQuarantine.exists());
        assertFalse(rollbackManager.hasUnresolved(PACKAGE_NAME));

        File persistedRoot = temporaryFolder.newFolder("restore-save-persisted");
        UninstallTransactionManager persistedManager = manager(persistedRoot,
                new FailingFileOperations());
        File persistedData = source(persistedRoot, "user-9/external");
        UninstallTransactionManager.Journal persistedJournal = prepare(persistedManager,
                UninstallTransactionManager.Kind.USER, 9, false, false,
                Collections.singletonList(9), Collections.singletonList(
                        spec(UninstallTransactionManager.Role.EXTERNAL, 9, persistedData)));
        persistedJournal = persistedManager.stage(persistedJournal);
        persistedJournal = persistedManager.markCommitting(persistedJournal);

        persistedManager.handleSettingsSaveFailure(persistedJournal, true);

        assertTrue(persistedData.isDirectory());
        assertFalse(persistedManager.hasUnresolved(PACKAGE_NAME));
    }

    @Test
    public void committedCallbackFailureKeepsQuarantineUntilCallbackRetrySucceeds() throws Exception {
        File root = temporaryFolder.newFolder("callback-retry");
        UninstallTransactionManager manager = manager(root, new FailingFileOperations());
        File data = source(root, "user-11/ce");
        UninstallTransactionManager.Journal journal = prepare(manager,
                UninstallTransactionManager.Kind.USER, 11, false, false,
                Collections.singletonList(11), Collections.singletonList(
                        spec(UninstallTransactionManager.Role.CE, 11, data)));
        journal = manager.stage(journal);
        journal = manager.markCommitting(journal);
        AtomicInteger callbackCalls = new AtomicInteger();

        try {
            manager.finishAfterCommittedCallback(journal, callbackCalls::incrementAndGet);
            fail("Expected a callback on an uncommitted journal to be rejected");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("before durable commit"));
        }
        assertEquals(0, callbackCalls.get());

        journal = manager.markCommitted(journal);
        File quarantine = new File(journal.entries.get(0).quarantinePath);

        try {
            manager.finishAfterCommittedCallback(journal, () -> {
                callbackCalls.incrementAndGet();
                throw new IllegalStateException("monitor failed");
            });
            fail("Expected uninstall callback failure");
        } catch (IllegalStateException expected) {
            assertEquals("monitor failed", expected.getMessage());
        }

        assertEquals(1, callbackCalls.get());
        assertTrue(manager.hasUnresolved(PACKAGE_NAME));
        assertTrue(quarantine.isDirectory());

        manager.finishAfterCommittedCallback(journal, callbackCalls::incrementAndGet);

        assertEquals(2, callbackCalls.get());
        assertFalse(quarantine.exists());
        assertFalse(manager.hasUnresolved(PACKAGE_NAME));
    }

    @Test
    public void committedCleanupFailureRemainsRetryableWithoutRestoringData() throws Exception {
        File root = temporaryFolder.newFolder("cleanup-retry");
        FailingFileOperations operations = new FailingFileOperations();
        UninstallTransactionManager manager = manager(root, operations);
        File data = source(root, "user-5/ce");
        UninstallTransactionManager.Journal journal = prepare(manager,
                UninstallTransactionManager.Kind.USER, 5, false, false,
                Collections.singletonList(5), Collections.singletonList(
                        spec(UninstallTransactionManager.Role.CE, 5, data)));
        journal = manager.stage(journal);
        journal = manager.markCommitting(journal);
        journal = manager.markCommitted(journal);
        operations.failQuarantineDelete = true;
        try {
            manager.finish(journal);
            fail("Expected committed quarantine cleanup to fail");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Could not remove uninstall quarantine"));
        }

        assertFalse(data.exists());
        assertTrue(manager.hasUnresolved(PACKAGE_NAME));
        operations.failQuarantineDelete = false;
        AtomicInteger committedCallbacks = new AtomicInteger();
        manager.recover(unused -> false, unused -> committedCallbacks.incrementAndGet());

        assertFalse(data.exists());
        assertEquals(1, committedCallbacks.get());
        assertFalse(manager.hasUnresolved(PACKAGE_NAME));
    }

    @Test
    public void fullUninstallStagesEveryTrackedUsersDataAndAppDirectory() throws Exception {
        File root = temporaryFolder.newFolder("full-multi-user");
        UninstallTransactionManager manager = manager(root, new FailingFileOperations());
        List<Integer> users = Arrays.asList(0, 10);
        List<UninstallTransactionManager.PathSpec> paths = new ArrayList<>();
        List<File> sources = new ArrayList<>();
        for (int userId : users) {
            for (UninstallTransactionManager.Role role : Arrays.asList(
                    UninstallTransactionManager.Role.CE,
                    UninstallTransactionManager.Role.DE,
                    UninstallTransactionManager.Role.EXTERNAL,
                    UninstallTransactionManager.Role.OBB)) {
                File source = source(root, "user-" + userId + "/" + role.name().toLowerCase());
                paths.add(spec(role, userId, source));
                sources.add(source);
            }
        }
        File app = source(root, "app");
        paths.add(spec(UninstallTransactionManager.Role.APP, -1, app));
        sources.add(app);

        UninstallTransactionManager.Journal journal = prepare(manager,
                UninstallTransactionManager.Kind.FULL, -1, true, false, users, paths);
        journal = manager.stage(journal);
        for (File source : sources) {
            assertFalse(source.exists());
        }
        journal = manager.markCommitting(journal);
        journal = manager.markCommitted(journal);
        manager.finish(journal);

        for (File source : sources) {
            assertFalse(source.exists());
        }
        assertFalse(manager.hasUnresolved(PACKAGE_NAME));
    }

    @Test
    public void legacyCommittingJournalKeepsVersionWhenRecoveryCommitsIt() throws Exception {
        File root = temporaryFolder.newFolder("legacy-v1-journal").getCanonicalFile();
        File journalDirectory = new File(root, "journals");
        if (!journalDirectory.mkdirs()) {
            throw new IOException("Could not create journal directory");
        }
        File legacyJournal = new File(journalDirectory,
                TRANSACTION_ID + ".committing.journal");
        writeVersionOneCommittingJournal(legacyJournal, root);

        UninstallTransactionManager.FileJournalStore store =
                new UninstallTransactionManager.FileJournalStore(journalDirectory);
        UninstallTransactionManager.Journal loaded = store.readAll().get(0);
        assertEquals(UninstallTransactionManager.JOURNAL_VERSION_V1, loaded.journalVersion);
        UninstallTransactionManager.validateEntrySchema(loaded.journalVersion, loaded.kind,
                loaded.targetUserId, loaded.removeApp, loaded.userIds, loaded.entries);

        UninstallTransactionManager manager = manager(root, new FailingFileOperations());
        try {
            manager.recover(unused -> true,
                    unused -> { throw new IOException("stop before committed cleanup"); });
            fail("Expected the callback to keep the committed journal for inspection");
        } catch (IOException expected) {
            assertEquals("stop before committed cleanup", expected.getMessage());
        }

        UninstallTransactionManager.Journal transitioned = store.readAll().get(0);
        assertEquals(UninstallTransactionManager.State.COMMITTED, transitioned.state);
        assertEquals(UninstallTransactionManager.JOURNAL_VERSION_V1,
                transitioned.journalVersion);
    }

    @Test
    public void journalEntrySchemaRequiresObbOnlyForVersionTwo() throws Exception {
        File root = temporaryFolder.newFolder("journal-schema");
        UninstallTransactionManager manager = manager(root, new FailingFileOperations());
        List<UninstallTransactionManager.PathSpec> paths = new ArrayList<>();
        for (UninstallTransactionManager.Role role : Arrays.asList(
                UninstallTransactionManager.Role.CE,
                UninstallTransactionManager.Role.DE,
                UninstallTransactionManager.Role.EXTERNAL,
                UninstallTransactionManager.Role.OBB)) {
            paths.add(spec(role, 12, source(root, "user-12/" + role.name().toLowerCase())));
        }
        UninstallTransactionManager.Journal current = prepare(manager,
                UninstallTransactionManager.Kind.USER, 12, false, false,
                Collections.singletonList(12), paths);
        assertEquals(UninstallTransactionManager.JOURNAL_VERSION, current.journalVersion);
        List<UninstallTransactionManager.Entry> withoutObb = new ArrayList<>();
        for (UninstallTransactionManager.Entry entry : current.entries) {
            if (entry.role != UninstallTransactionManager.Role.OBB) {
                withoutObb.add(entry);
            }
        }

        try {
            UninstallTransactionManager.validateEntrySchema(
                    UninstallTransactionManager.JOURNAL_VERSION,
                    UninstallTransactionManager.Kind.USER, 12, false,
                    Collections.singletonList(12), withoutObb);
            fail("Expected version 2 schema to require OBB");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("version 2"));
        }
        try {
            UninstallTransactionManager.validateEntrySchema(
                    UninstallTransactionManager.JOURNAL_VERSION_V1,
                    UninstallTransactionManager.Kind.USER, 12, false,
                    Collections.singletonList(12), current.entries);
            fail("Expected version 1 schema to reject OBB");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("version 1"));
        }
    }

    private static void writeVersionOneCommittingJournal(File file, File root) throws IOException {
        try (DataOutputStream output = new DataOutputStream(new FileOutputStream(file))) {
            output.writeInt(0x554E494E);
            output.writeInt(UninstallTransactionManager.JOURNAL_VERSION_V1);
            output.writeUTF(TRANSACTION_ID);
            output.writeUTF(PACKAGE_NAME);
            output.writeInt(UninstallTransactionManager.Kind.USER.ordinal());
            output.writeInt(UninstallTransactionManager.State.COMMITTING.ordinal());
            output.writeInt(0);
            output.writeBoolean(false);
            output.writeBoolean(false);
            output.writeInt(1);
            output.writeInt(0);
            output.writeInt(3);
            for (UninstallTransactionManager.Role role : Arrays.asList(
                    UninstallTransactionManager.Role.CE,
                    UninstallTransactionManager.Role.DE,
                    UninstallTransactionManager.Role.EXTERNAL)) {
                int roleUser = 0;
                File source = new File(root, "user-0/" + role.name().toLowerCase());
                File quarantine = new File(source.getParentFile(), ".blackbox-uninstall-"
                        + TRANSACTION_ID + "-" + source.getName());
                output.writeInt(role.ordinal());
                output.writeInt(roleUser);
                output.writeUTF(source.getAbsolutePath());
                output.writeUTF(quarantine.getAbsolutePath());
                output.writeBoolean(false);
            }
        }
    }

    private UninstallTransactionManager manager(File root, FailingFileOperations operations)
            throws IOException {
        final File canonicalRoot = root.getCanonicalFile();
        File journalDirectory = new File(canonicalRoot, "journals");
        UninstallTransactionManager.JournalStore store =
                new UninstallTransactionManager.FileJournalStore(journalDirectory);
        UninstallTransactionManager.PathValidator validator = journal -> {
            for (UninstallTransactionManager.Entry entry : journal.entries) {
                File source = new File(entry.sourcePath);
                File quarantine = new File(entry.quarantinePath);
                if (!source.getCanonicalPath().equals(source.getAbsolutePath())
                        || !quarantine.getCanonicalPath().equals(quarantine.getAbsolutePath())
                        || !source.getParentFile().equals(quarantine.getParentFile())
                        || !quarantine.getName().equals(".blackbox-uninstall-"
                        + journal.transactionId + "-" + source.getName())
                        || !source.toPath().normalize().startsWith(canonicalRoot.toPath().normalize())) {
                    throw new IOException("Unsafe test transaction path");
                }
            }
        };
        return new UninstallTransactionManager(operations, store, validator,
                () -> TRANSACTION_ID);
    }

    private UninstallTransactionManager.Journal prepare(UninstallTransactionManager manager,
            UninstallTransactionManager.Kind kind, int targetUserId, boolean removeApp,
            boolean disableUserState, List<Integer> userIds,
            List<UninstallTransactionManager.PathSpec> paths) throws IOException {
        return manager.prepare(PACKAGE_NAME, kind, targetUserId, removeApp, disableUserState,
                userIds, paths);
    }

    private static UninstallTransactionManager.PathSpec spec(
            UninstallTransactionManager.Role role, int userId, File source) {
        return new UninstallTransactionManager.PathSpec(role, userId, source);
    }

    private static File source(File root, String relativePath) throws IOException {
        root = root.getCanonicalFile();
        File directory = new File(root, relativePath);
        if (!directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Could not create test source " + directory);
        }
        File marker = new File(directory, "marker");
        try (FileWriter writer = new FileWriter(marker)) {
            writer.write("data");
        }
        return directory;
    }

    private static final class FailingFileOperations
            implements UninstallTransactionManager.FileOperations {
        private final UninstallTransactionManager.DefaultFileOperations delegate =
                new UninstallTransactionManager.DefaultFileOperations();
        int renameCalls;
        int failRenameOnCall = -1;
        boolean failQuarantineDelete;

        @Override
        public boolean exists(File file) {
            return delegate.exists(file);
        }

        @Override
        public boolean rename(File source, File destination) {
            renameCalls++;
            if (renameCalls == failRenameOnCall) {
                return false;
            }
            return delegate.rename(source, destination);
        }

        @Override
        public boolean deleteRecursively(File file) {
            if (failQuarantineDelete && file.getName().startsWith(".blackbox-uninstall-")) {
                return false;
            }
            return delegate.deleteRecursively(file);
        }

        @Override
        public String canonicalPath(File file) throws IOException {
            return delegate.canonicalPath(file);
        }
    }
}
