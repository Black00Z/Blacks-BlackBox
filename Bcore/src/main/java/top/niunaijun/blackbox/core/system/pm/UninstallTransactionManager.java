package top.niunaijun.blackbox.core.system.pm;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import top.niunaijun.blackbox.utils.BzFileUtils;

/** Journaled, reversible filesystem staging for package uninstall recovery. */
public final class UninstallTransactionManager {
    private static final int JOURNAL_MAGIC = 0x554E494E;
    static final int JOURNAL_VERSION_V1 = 1;
    static final int JOURNAL_VERSION = 2;
    static final int MAX_JOURNAL_ENTRIES = 10000;

    public enum Kind {
        USER,
        FULL
    }

    public enum State {
        PREPARED("prepared"),
        COMMITTING("committing"),
        COMMITTED("committed");

        final String fileName;

        State(String fileName) {
            this.fileName = fileName;
        }
    }

    public enum Role {
        CE,
        DE,
        EXTERNAL,
        APP,
        OBB
    }

    public interface FileOperations {
        boolean exists(File file);
        boolean rename(File source, File destination);
        boolean deleteRecursively(File file);
        String canonicalPath(File file) throws IOException;
    }

    public interface JournalStore {
        void write(Journal journal) throws IOException;
        List<Journal> readAll() throws IOException;
        void delete(String transactionId) throws IOException;
    }

    public interface PathValidator {
        void validate(Journal journal) throws IOException;
    }

    public interface SettingsCommitResolver {
        boolean isCommitted(Journal journal) throws IOException;
    }

    public interface CommittedListener {
        void onCommitted(Journal journal) throws Exception;
    }

    public interface IdGenerator {
        String nextId();
    }

    public static final class PathSpec {
        public final Role role;
        public final int userId;
        public final File source;

        public PathSpec(Role role, int userId, File source) {
            this.role = role;
            this.userId = userId;
            this.source = source;
        }
    }

    public static final class Entry {
        public final Role role;
        public final int userId;
        public final String sourcePath;
        public final String quarantinePath;
        public final boolean sourceExisted;

        private Entry(Role role, int userId, String sourcePath, String quarantinePath,
                      boolean sourceExisted) {
            this.role = role;
            this.userId = userId;
            this.sourcePath = sourcePath;
            this.quarantinePath = quarantinePath;
            this.sourceExisted = sourceExisted;
        }
    }

    public static final class Journal {
        public final String transactionId;
        public final String packageName;
        public final Kind kind;
        public final int journalVersion;
        public final State state;
        public final int targetUserId;
        public final boolean removeApp;
        public final boolean disableUserState;
        public final List<Integer> userIds;
        public final List<Entry> entries;

        private Journal(String transactionId, String packageName, Kind kind, int journalVersion,
                        State state, int targetUserId, boolean removeApp, boolean disableUserState,
                        List<Integer> userIds, List<Entry> entries) {
            this.transactionId = transactionId;
            this.packageName = packageName;
            this.kind = kind;
            this.journalVersion = journalVersion;
            this.state = state;
            this.targetUserId = targetUserId;
            this.removeApp = removeApp;
            this.disableUserState = disableUserState;
            this.userIds = Collections.unmodifiableList(new ArrayList<>(userIds));
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
        }

        private Journal withState(State nextState) {
            return new Journal(transactionId, packageName, kind, journalVersion, nextState,
                    targetUserId, removeApp, disableUserState, userIds, entries);
        }
    }

    public static final class DefaultFileOperations implements FileOperations {
        @Override
        public boolean exists(File file) {
            return BzFileUtils.existsOrIsSymlink(file);
        }

        @Override
        public boolean rename(File source, File destination) {
            return source.renameTo(destination);
        }

        @Override
        public boolean deleteRecursively(File file) {
            if (!exists(file)) {
                return true;
            }
            try {
                if (BzFileUtils.isSymlink(file)) {
                    return file.delete() && !exists(file);
                }
                File absolute = file.getAbsoluteFile();
                if (!absolute.equals(absolute.getCanonicalFile())) {
                    return file.delete();
                }
            } catch (IOException error) {
                return false;
            }
            if (file.isDirectory()) {
                File[] children = file.listFiles();
                if (children == null) {
                    return false;
                }
                for (File child : children) {
                    if (!deleteRecursively(child)) {
                        return false;
                    }
                }
            }
            return file.delete() || !exists(file);
        }

        @Override
        public String canonicalPath(File file) throws IOException {
            return file.getCanonicalPath();
        }
    }

    /** Uses fsynced temporary files and same-directory renames; state records are append-only. */
    public static final class FileJournalStore implements JournalStore {
        private final File directory;

        public FileJournalStore(File directory) {
            this.directory = directory;
        }

        @Override
        public synchronized void write(Journal journal) throws IOException {
            validateJournalCounts(journal);
            validateDirectoryPath();
            if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory()) {
                throw new IOException("Could not create uninstall journal directory: " + directory);
            }
            if (!directory.isDirectory()) {
                throw new IOException("Uninstall journal path is not a directory: " + directory);
            }
            validateDirectoryPath();
            File destination = journalFile(journal.transactionId, journal.state);
            if (destination.exists()) {
                Journal existing = readJournal(destination);
                if (!sameJournal(existing, journal)) {
                    throw new IOException("Conflicting uninstall journal state: " + destination);
                }
                return;
            }

            File temporary = new File(directory, journal.transactionId + "."
                    + journal.state.fileName + ".tmp");
            if (temporary.exists() && (!temporary.delete() || temporary.exists())) {
                throw new IOException("Could not clear stale uninstall journal temp file: " + temporary);
            }
            FileOutputStream fileOutput = null;
            try {
                fileOutput = new FileOutputStream(temporary, false);
                DataOutputStream output = new DataOutputStream(new BufferedOutputStream(fileOutput));
                writeJournal(output, journal);
                output.flush();
                fileOutput.getFD().sync();
            } finally {
                if (fileOutput != null) {
                    fileOutput.close();
                }
            }
            if (!temporary.renameTo(destination)
                    || !destination.isFile() || temporary.exists()) {
                throw new IOException("Could not atomically publish uninstall journal: " + destination);
            }
            Journal verified = readJournal(destination);
            if (!sameJournal(verified, journal)) {
                throw new IOException("Uninstall journal verification failed: " + destination);
            }
        }

        @Override
        public synchronized List<Journal> readAll() throws IOException {
            validateDirectoryPath();
            if (!directory.exists()) {
                return Collections.emptyList();
            }
            if (!directory.isDirectory()) {
                throw new IOException("Uninstall journal path is not a directory: " + directory);
            }
            File[] files = directory.listFiles();
            if (files == null) {
                throw new IOException("Could not list uninstall journal directory: " + directory);
            }
            Map<String, Journal> latestById = new HashMap<>();
            for (File file : files) {
                String name = file.getName();
                if (!name.endsWith(".journal")) {
                    continue;
                }
                Journal journal = readJournal(file);
                String expectedName = journal.transactionId + "." + journal.state.fileName + ".journal";
                if (!name.equals(expectedName)) {
                    throw new IOException("Uninstall journal filename does not match its contents: " + file);
                }
                Journal old = latestById.get(journal.transactionId);
                if (old == null) {
                    latestById.put(journal.transactionId, journal);
                } else {
                    if (!sameOperation(old, journal)) {
                        throw new IOException("Conflicting uninstall journal states: " + file);
                    }
                    if (journal.state.ordinal() > old.state.ordinal()) {
                        latestById.put(journal.transactionId, journal);
                    }
                }
            }
            List<Journal> result = new ArrayList<>(latestById.values());
            result.sort(Comparator.comparing(journal -> journal.transactionId));
            return result;
        }

        @Override
        public synchronized void delete(String transactionId) throws IOException {
            validateDirectoryPath();
            if (!isValidId(transactionId)) {
                throw new IOException("Invalid uninstall transaction ID: " + transactionId);
            }
            List<File> stateFiles = new ArrayList<>();
            for (State state : State.values()) {
                File file = journalFile(transactionId, state);
                if (file.exists()) {
                    stateFiles.add(file);
                }
            }
            for (File file : stateFiles) {
                if (!file.delete() || file.exists()) {
                    throw new IOException("Could not remove uninstall journal: " + file);
                }
            }
            for (State state : State.values()) {
                File file = journalFile(transactionId, state);
                if (file.exists()) {
                    throw new IOException("Uninstall journal remains after deletion: " + file);
                }
            }
        }

        private void validateDirectoryPath() throws IOException {
            File absolute = directory.getAbsoluteFile();
            if (!absolute.equals(absolute.getCanonicalFile())) {
                throw new IOException("Unsafe uninstall journal directory: " + directory);
            }
        }

        private File journalFile(String id, State state) {
            return new File(directory, id + "." + state.fileName + ".journal");
        }

        private static void writeJournal(DataOutputStream output, Journal journal) throws IOException {
            if (journal.journalVersion != JOURNAL_VERSION_V1
                    && journal.journalVersion != JOURNAL_VERSION) {
                throw new IOException("Unsupported uninstall journal version: "
                        + journal.journalVersion);
            }
            if (journal.journalVersion == JOURNAL_VERSION_V1) {
                for (Entry entry : journal.entries) {
                    if (entry.role == Role.OBB) {
                        throw new IOException("Version 1 uninstall journal cannot contain OBB paths");
                    }
                }
            }
            output.writeInt(JOURNAL_MAGIC);
            output.writeInt(journal.journalVersion);
            output.writeUTF(journal.transactionId);
            output.writeUTF(journal.packageName);
            output.writeInt(journal.kind.ordinal());
            output.writeInt(journal.state.ordinal());
            output.writeInt(journal.targetUserId);
            output.writeBoolean(journal.removeApp);
            output.writeBoolean(journal.disableUserState);
            output.writeInt(journal.userIds.size());
            for (Integer userId : journal.userIds) {
                output.writeInt(userId);
            }
            output.writeInt(journal.entries.size());
            for (Entry entry : journal.entries) {
                output.writeInt(entry.role.ordinal());
                output.writeInt(entry.userId);
                output.writeUTF(entry.sourcePath);
                output.writeUTF(entry.quarantinePath);
                output.writeBoolean(entry.sourceExisted);
            }
        }

        private static Journal readJournal(File file) throws IOException {
            try (DataInputStream input = new DataInputStream(
                    new BufferedInputStream(new FileInputStream(file)))) {
                int magic = input.readInt();
                int journalVersion = input.readInt();
                if (magic != JOURNAL_MAGIC || (journalVersion != JOURNAL_VERSION_V1
                        && journalVersion != JOURNAL_VERSION)) {
                    throw new IOException("Unsupported uninstall journal format: " + file);
                }
                String id = input.readUTF();
                String packageName = input.readUTF();
                Kind kind = enumValue(Kind.values(), input.readInt(), "operation", file);
                State state = enumValue(State.values(), input.readInt(), "state", file);
                int targetUserId = input.readInt();
                boolean removeApp = input.readBoolean();
                boolean disableUserState = input.readBoolean();
                int userCount = boundedCount(input.readInt(), file);
                List<Integer> userIds = new ArrayList<>(userCount);
                for (int i = 0; i < userCount; i++) {
                    userIds.add(input.readInt());
                }
                int entryCount = boundedCount(input.readInt(), file);
                List<Entry> entries = new ArrayList<>(entryCount);
                for (int i = 0; i < entryCount; i++) {
                    Role role = enumValue(Role.values(), input.readInt(), "path role", file);
                    if (journalVersion == JOURNAL_VERSION_V1 && role == Role.OBB) {
                        throw new IOException("Version 1 uninstall journal contains OBB path: " + file);
                    }
                    int userId = input.readInt();
                    entries.add(new Entry(role, userId, input.readUTF(), input.readUTF(),
                            input.readBoolean()));
                }
                if (input.read() != -1 || !isValidId(id) || packageName.isEmpty()) {
                    throw new IOException("Invalid uninstall journal contents: " + file);
                }
                return new Journal(id, packageName, kind, journalVersion, state, targetUserId,
                        removeApp, disableUserState, userIds, entries);
            } catch (RuntimeException error) {
                throw new IOException("Invalid uninstall journal contents: " + file, error);
            }
        }

        private static <T> T enumValue(T[] values, int ordinal, String field, File file)
                throws IOException {
            if (ordinal < 0 || ordinal >= values.length) {
                throw new IOException("Invalid uninstall journal " + field + " in " + file);
            }
            return values[ordinal];
        }

        private static int boundedCount(int count, File file) throws IOException {
            if (count < 0 || count > MAX_JOURNAL_ENTRIES) {
                throw new IOException("Invalid uninstall journal entry count in " + file);
            }
            return count;
        }

        private static boolean sameJournal(Journal left, Journal right) {
            return left.state == right.state && sameOperation(left, right);
        }

        private static boolean sameOperation(Journal left, Journal right) {
            if (!left.transactionId.equals(right.transactionId)
                    || !left.packageName.equals(right.packageName)
                    || left.kind != right.kind
                    || left.journalVersion != right.journalVersion
                    || left.targetUserId != right.targetUserId
                    || left.removeApp != right.removeApp
                    || left.disableUserState != right.disableUserState
                    || !left.userIds.equals(right.userIds)
                    || left.entries.size() != right.entries.size()) {
                return false;
            }
            for (int i = 0; i < left.entries.size(); i++) {
                Entry a = left.entries.get(i);
                Entry b = right.entries.get(i);
                if (a.role != b.role || a.userId != b.userId
                        || !a.sourcePath.equals(b.sourcePath)
                        || !a.quarantinePath.equals(b.quarantinePath)
                        || a.sourceExisted != b.sourceExisted) {
                    return false;
                }
            }
            return true;
        }
    }

    static void validateEntrySchema(int journalVersion, Kind kind, int targetUserId,
                                    boolean removeApp, List<Integer> userIds,
                                    List<Entry> entries) throws IOException {
        if ((journalVersion != JOURNAL_VERSION_V1 && journalVersion != JOURNAL_VERSION)
                || kind == null) {
            throw new IOException("Unsupported uninstall journal schema");
        }
        Role[] userRoles = journalVersion == JOURNAL_VERSION_V1
                ? new Role[]{Role.CE, Role.DE, Role.EXTERNAL}
                : new Role[]{Role.CE, Role.DE, Role.EXTERNAL, Role.OBB};
        Set<String> expected = new HashSet<>();
        if (kind == Kind.USER) {
            addExpectedSchemaUserPaths(expected, userRoles, targetUserId);
            if (removeApp) {
                expected.add(schemaPathKey(Role.APP, -1));
            }
        } else {
            for (Integer userId : userIds) {
                if (userId == null) {
                    throw new IOException("Null user in uninstall journal schema");
                }
                if (userId >= 0) {
                    addExpectedSchemaUserPaths(expected, userRoles, userId);
                }
            }
            expected.add(schemaPathKey(Role.APP, -1));
        }

        Set<String> found = new HashSet<>();
        for (Entry entry : entries) {
            if (entry == null || !found.add(schemaPathKey(entry.role, entry.userId))) {
                throw new IOException("Duplicate or invalid uninstall journal schema path");
            }
        }
        if (!found.equals(expected)) {
            throw new IOException("Uninstall journal paths do not match version "
                    + journalVersion + " schema");
        }
    }

    private static void addExpectedSchemaUserPaths(Set<String> expected, Role[] roles, int userId) {
        for (Role role : roles) {
            expected.add(schemaPathKey(role, userId));
        }
    }

    private static String schemaPathKey(Role role, int userId) {
        return role == null ? "null:" + userId : role.name() + ":" + userId;
    }

    private final FileOperations files;
    private final JournalStore journals;
    private final PathValidator pathValidator;
    private final IdGenerator idGenerator;

    public UninstallTransactionManager(FileOperations files, JournalStore journals,
                                       PathValidator pathValidator) {
        this(files, journals, pathValidator, new IdGenerator() {
            @Override
            public String nextId() {
                return UUID.randomUUID().toString();
            }
        });
    }

    public UninstallTransactionManager(FileOperations files, JournalStore journals,
                                       PathValidator pathValidator, IdGenerator idGenerator) {
        this.files = files;
        this.journals = journals;
        this.pathValidator = pathValidator;
        this.idGenerator = idGenerator;
    }

    public Journal prepare(String packageName, Kind kind, int targetUserId,
                           boolean removeApp, boolean disableUserState, List<Integer> userIds,
                           List<PathSpec> pathSpecs) throws IOException {
        validateCollectionCounts(userIds.size(), pathSpecs.size());
        String id = idGenerator.nextId();
        if (!isValidId(id)) {
            throw new IOException("Generated invalid uninstall transaction ID: " + id);
        }
        List<Entry> entries = new ArrayList<>(pathSpecs.size());
        Set<String> sourcePaths = new HashSet<>();
        for (PathSpec spec : pathSpecs) {
            if (spec == null || spec.role == null || spec.source == null
                    || !sourcePaths.add(spec.source.getAbsolutePath())) {
                throw new IOException("Invalid or duplicate uninstall path for " + packageName);
            }
            File source = spec.source.getAbsoluteFile();
            File quarantine = new File(source.getParentFile(), ".blackbox-uninstall-"
                    + id + "-" + source.getName());
            if (files.exists(quarantine)) {
                throw new IOException("Uninstall quarantine path already exists: " + quarantine);
            }
            entries.add(new Entry(spec.role, spec.userId, source.getPath(), quarantine.getPath(),
                    files.exists(source)));
        }
        Journal journal = new Journal(id, packageName, kind, JOURNAL_VERSION, State.PREPARED,
                targetUserId, removeApp, disableUserState, userIds, entries);
        pathValidator.validate(journal);
        journals.write(journal);
        return journal;
    }

    public Journal stage(Journal journal) throws IOException {
        ensureJournalValid(journal);
        try {
            for (Entry entry : journal.entries) {
                ensureJournalValid(journal);
                File source = new File(entry.sourcePath);
                File quarantine = new File(entry.quarantinePath);
                if (!entry.sourceExisted) {
                    if (files.exists(source) || files.exists(quarantine)) {
                        throw new IOException("Uninstall source appeared before staging: " + source);
                    }
                    continue;
                }
                if (!files.exists(source) || files.exists(quarantine)) {
                    throw new IOException("Uninstall source changed before staging: " + source);
                }
                if (!files.rename(source, quarantine)
                        || files.exists(source) || !files.exists(quarantine)) {
                    throw new IOException("Could not stage uninstall path " + source
                            + " at " + quarantine);
                }
            }
            return journal;
        } catch (IOException stagingError) {
            try {
                rollback(journal);
            } catch (IOException rollbackError) {
                stagingError.addSuppressed(rollbackError);
            }
            throw stagingError;
        }
    }

    public Journal markCommitting(Journal journal) throws IOException {
        if (journal.state != State.PREPARED) {
            throw new IOException("Cannot enter committing state from " + journal.state);
        }
        Journal committing = journal.withState(State.COMMITTING);
        pathValidator.validate(committing);
        journals.write(committing);
        return committing;
    }

    public Journal markCommitted(Journal journal) throws IOException {
        if (journal.state != State.COMMITTING) {
            throw new IOException("Cannot commit uninstall from state " + journal.state);
        }
        Journal committed = journal.withState(State.COMMITTED);
        pathValidator.validate(committed);
        journals.write(committed);
        return committed;
    }

    public void rollbackPaths(Journal journal) throws IOException {
        if (journal.state == State.COMMITTED) {
            throw new IOException("Committed uninstall cannot be rolled back: " + journal.transactionId);
        }
        ensureJournalValid(journal);
        for (int i = journal.entries.size() - 1; i >= 0; i--) {
            ensureJournalValid(journal);
            Entry entry = journal.entries.get(i);
            File source = new File(entry.sourcePath);
            File quarantine = new File(entry.quarantinePath);
            boolean sourceExists = files.exists(source);
            boolean quarantineExists = files.exists(quarantine);
            if (!entry.sourceExisted) {
                if (quarantineExists) {
                    throw new IOException("Unexpected quarantine for originally absent path: " + quarantine);
                }
                continue;
            }
            if (sourceExists && !quarantineExists) {
                continue;
            }
            if (!sourceExists && quarantineExists) {
                File parent = source.getParentFile();
                if (parent != null && !parent.isDirectory()) {
                    throw new IOException("Uninstall source parent is unavailable: " + parent);
                }
                if (!files.rename(quarantine, source)
                        || files.exists(quarantine) || !files.exists(source)) {
                    throw new IOException("Could not restore uninstall path " + source);
                }
                continue;
            }
            throw new IOException("Ambiguous uninstall rollback state for " + source
                    + " and " + quarantine);
        }
    }

    public void rollback(Journal journal) throws IOException {
        rollbackPaths(journal);
        journals.delete(journal.transactionId);
    }

    /** Keeps staged data quarantined until recovery unless the old settings are durable. */
    void handleSettingsSaveFailure(Journal journal, boolean oldSettingsPersisted)
            throws IOException {
        if (journal == null || journal.state != State.COMMITTING) {
            throw new IOException("Settings save recovery requires a committing uninstall journal");
        }
        ensureJournalValid(journal);
        if (oldSettingsPersisted) {
            rollback(journal);
        }
    }

    public void finish(Journal journal) throws IOException {
        if (journal.state != State.COMMITTED) {
            throw new IOException("Cannot clean uncommitted uninstall " + journal.transactionId);
        }
        ensureJournalValid(journal);
        for (Entry entry : journal.entries) {
            ensureJournalValid(journal);
            File quarantine = new File(entry.quarantinePath);
            boolean existed = files.exists(quarantine);
            if (!entry.sourceExisted && existed) {
                throw new IOException("Unexpected committed quarantine for originally absent path: "
                        + quarantine);
            }
            if (existed && !files.deleteRecursively(quarantine)) {
                throw new IOException("Could not remove uninstall quarantine: " + quarantine);
            }
            if (files.exists(quarantine)) {
                throw new IOException("Uninstall quarantine remains after cleanup: " + quarantine);
            }
        }
        journals.delete(journal.transactionId);
    }

    public void finishAfterCommittedCallback(Journal journal, Runnable callback) throws IOException {
        if (journal == null || journal.state != State.COMMITTED) {
            throw new IOException("Cannot run uninstall callback before durable commit");
        }
        if (callback == null) {
            throw new IOException("Committed uninstall callback must not be null");
        }
        ensureJournalValid(journal);
        callback.run();
        finish(journal);
    }

    public void recover(SettingsCommitResolver settingsResolver,
                        CommittedListener committedListener) throws IOException {
        recoverMatching(null, settingsResolver, committedListener);
    }

    public void recoverPackage(String packageName, SettingsCommitResolver settingsResolver,
                               CommittedListener committedListener) throws IOException {
        recoverMatching(packageName, settingsResolver, committedListener);
    }

    private void recoverMatching(String packageName, SettingsCommitResolver settingsResolver,
                                 CommittedListener committedListener) throws IOException {
        List<Journal> pending = journals.readAll();
        IOException failure = null;
        for (Journal original : pending) {
            if (packageName != null && !packageName.equals(original.packageName)) {
                continue;
            }
            try {
                ensureJournalValid(original);
                Journal journal = original;
                if (journal.state == State.COMMITTED) {
                    committedListener.onCommitted(journal);
                    finish(journal);
                } else if (journal.state == State.PREPARED) {
                    rollback(journal);
                } else if (journal.kind == Kind.USER && !journal.removeApp
                        && settingsResolver.isCommitted(journal)) {
                    journal = markCommitted(journal);
                    committedListener.onCommitted(journal);
                    finish(journal);
                } else {
                    rollback(journal);
                }
            } catch (Exception error) {
                IOException wrapped = error instanceof IOException
                        ? (IOException) error
                        : new IOException("Could not recover uninstall transaction "
                        + original.transactionId + " for " + original.packageName, error);
                if (failure == null) {
                    failure = wrapped;
                } else {
                    failure.addSuppressed(wrapped);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    public boolean hasUnresolved(String packageName) throws IOException {
        boolean unresolved = false;
        for (Journal journal : journals.readAll()) {
            ensureJournalValid(journal);
            if (journal.packageName.equals(packageName)) {
                unresolved = true;
            }
        }
        return unresolved;
    }

    private static void validateJournalCounts(Journal journal) throws IOException {
        validateCollectionCounts(journal.userIds.size(), journal.entries.size());
    }

    private static void validateCollectionCounts(int userCount, int entryCount) throws IOException {
        if (userCount > MAX_JOURNAL_ENTRIES) {
            throw new IOException("Too many uninstall journal users: " + userCount);
        }
        if (entryCount > MAX_JOURNAL_ENTRIES) {
            throw new IOException("Too many uninstall journal entries: " + entryCount);
        }
    }

    private void ensureJournalValid(Journal journal) throws IOException {
        if (!isValidId(journal.transactionId)) {
            throw new IOException("Invalid uninstall transaction ID: " + journal.transactionId);
        }
        pathValidator.validate(journal);
    }

    private static boolean isValidId(String id) {
        if (id == null || id.length() != 36) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (i == 8 || i == 13 || i == 18 || i == 23) {
                if (c != '-') return false;
            } else if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }
}
