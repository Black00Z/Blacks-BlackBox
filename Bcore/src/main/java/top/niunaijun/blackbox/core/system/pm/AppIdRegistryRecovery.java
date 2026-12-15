package top.niunaijun.blackbox.core.system.pm;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.CRC32;

/** Durable write-ahead state for one first-install AppId registry transaction. */
final class AppIdRegistryRecovery {
    private static final int MAGIC = 0x42414944;
    private static final int VERSION = 2;
    private static final int MAX_ENTRIES = 100000;

    private AppIdRegistryRecovery() {
    }

    static final class SharedUserState {
        final String name;
        final int userId;
        final int seInfoTargetSdkVersion;

        SharedUserState(String name, int userId, int seInfoTargetSdkVersion) {
            if (name == null || name.length() == 0) {
                throw new IllegalArgumentException("Shared-user name is required");
            }
            this.name = name;
            this.userId = userId;
            this.seInfoTargetSdkVersion = seInfoTargetSdkVersion;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof SharedUserState)) return false;
            SharedUserState that = (SharedUserState) other;
            return userId == that.userId
                    && seInfoTargetSdkVersion == that.seInfoTargetSdkVersion
                    && name.equals(that.name);
        }

        @Override
        public int hashCode() {
            int result = name.hashCode();
            result = 31 * result + userId;
            result = 31 * result + seInfoTargetSdkVersion;
            return result;
        }
    }

    static final class State {
        final int currentCounter;
        final Map<String, Integer> appIds;
        final Map<String, SharedUserState> sharedUsers;

        State(int currentCounter, Map<String, Integer> appIds,
              Map<String, SharedUserState> sharedUsers) {
            if (currentCounter < 0) {
                throw new IllegalArgumentException("Negative AppId counter");
            }
            this.currentCounter = currentCounter;
            this.appIds = new HashMap<>();
            for (Map.Entry<String, Integer> entry : appIds.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null || entry.getValue() < 0) {
                    throw new IllegalArgumentException("Invalid AppId registry entry");
                }
                this.appIds.put(entry.getKey(), entry.getValue());
            }
            this.sharedUsers = new HashMap<>();
            for (Map.Entry<String, SharedUserState> entry : sharedUsers.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null
                        || !entry.getKey().equals(entry.getValue().name)) {
                    throw new IllegalArgumentException("Invalid shared-user registry entry");
                }
                this.sharedUsers.put(entry.getKey(), entry.getValue());
            }
        }

        State copy() {
            return new State(currentCounter, appIds, sharedUsers);
        }
    }

    static final class Journal {
        final String packageName;
        final String sharedUserName;
        final int userId;
        final int expectedAppId;
        final String packageConfBeforeFingerprint;
        final boolean packageDirectoryExistedBefore;
        final boolean aborting;
        final State before;
        final State after;

        Journal(String packageName, String sharedUserName, int userId, int expectedAppId,
                String packageConfBeforeFingerprint, boolean packageDirectoryExistedBefore,
                boolean aborting,
                State before, State after) {
            if (packageName == null || packageName.length() == 0 || before == null || after == null) {
                throw new IllegalArgumentException("Incomplete AppId transaction journal");
            }
            this.packageName = packageName;
            this.sharedUserName = sharedUserName;
            this.userId = userId;
            this.expectedAppId = expectedAppId;
            this.packageConfBeforeFingerprint = packageConfBeforeFingerprint;
            this.packageDirectoryExistedBefore = packageDirectoryExistedBefore;
            this.aborting = aborting;
            this.before = before.copy();
            this.after = after.copy();
        }

        Journal markAborting() {
            return new Journal(packageName, sharedUserName, userId, expectedAppId,
                    packageConfBeforeFingerprint, packageDirectoryExistedBefore, true, before, after);
        }
    }

    static Journal prepare(String packageName, String sharedUserName, int userId,
                           String packageConfBeforeFingerprint, State before,
                           Set<String> installedPackages, int firstApplicationUid,
                           int lastApplicationUid) {
        return prepare(packageName, sharedUserName, userId, packageConfBeforeFingerprint,
                true, before, installedPackages, firstApplicationUid, lastApplicationUid);
    }

    static Journal prepare(String packageName, String sharedUserName, int userId,
                           String packageConfBeforeFingerprint, boolean packageDirectoryExistedBefore,
                           State before, Set<String> installedPackages,
                           int firstApplicationUid, int lastApplicationUid) {
        Map<String, Integer> afterAppIds = new HashMap<>(before.appIds);
        Map<String, SharedUserState> afterSharedUsers = new HashMap<>(before.sharedUsers);
        int afterCounter = before.currentCounter;

        SharedUserState sharedUser = sharedUserName == null
                ? null : before.sharedUsers.get(sharedUserName);
        int appId;
        if (sharedUser != null) {
            appId = sharedUser.userId;
        } else {
            Integer packageCounter = before.appIds.get(packageName);
            if (packageCounter != null) {
                appId = AppIdUtils.toApplicationUid(packageCounter, firstApplicationUid);
            } else if (firstApplicationUid <= lastApplicationUid
                    && (long) before.currentCounter
                    < (long) lastApplicationUid - firstApplicationUid) {
                afterCounter++;
                afterAppIds.put(packageName, afterCounter);
                appId = AppIdUtils.toApplicationUid(afterCounter, firstApplicationUid);
            } else {
                appId = -1;
            }
            if (sharedUserName != null) {
                afterSharedUsers.put(sharedUserName,
                        new SharedUserState(sharedUserName, appId, 0));
            }
        }

        for (String registeredPackage : new HashSet<>(afterAppIds.keySet())) {
            if (!installedPackages.contains(registeredPackage)
                    && !packageName.equals(registeredPackage)) {
                afterAppIds.remove(registeredPackage);
            }
        }
        State after = new State(afterCounter, afterAppIds, afterSharedUsers);
        return new Journal(packageName, sharedUserName, userId, appId,
                packageConfBeforeFingerprint, packageDirectoryExistedBefore, false, before, after);
    }

    static boolean hasPackageConfChanged(String beforeFingerprint, String currentFingerprint) {
        return !sameString(beforeFingerprint, currentFingerprint);
    }

    static boolean hasCommittedPackageSettings(Journal journal,
                                                String currentPackageConfFingerprint,
                                                String packageName, String sharedUserName,
                                                int appId, boolean installedForUser) {
        return !journal.aborting
                && currentPackageConfFingerprint != null
                && !currentPackageConfFingerprint.equals(journal.packageConfBeforeFingerprint)
                && journal.packageName.equals(packageName)
                && sameString(journal.sharedUserName, sharedUserName)
                && journal.expectedAppId >= 0
                && journal.expectedAppId == appId
                && installedForUser;
    }

    static State recover(Journal journal, State current, boolean committed) {
        if (committed) {
            return current.copy();
        }
        Map<String, Integer> restoredAppIds = new HashMap<>(current.appIds);
        Map<String, SharedUserState> restoredSharedUsers = new HashMap<>(current.sharedUsers);
        rollbackMap(journal.before.appIds, journal.after.appIds, restoredAppIds);
        rollbackMap(journal.before.sharedUsers, journal.after.sharedUsers, restoredSharedUsers);
        int restoredCounter = current.currentCounter;
        if (current.currentCounter == journal.after.currentCounter) {
            restoredCounter = journal.before.currentCounter;
        }
        return new State(restoredCounter, restoredAppIds, restoredSharedUsers);
    }

    private static <V> void rollbackMap(Map<String, V> before, Map<String, V> after,
                                        Map<String, V> current) {
        Set<String> keys = new HashSet<>(before.keySet());
        keys.addAll(after.keySet());
        for (String key : keys) {
            boolean beforeContains = before.containsKey(key);
            boolean afterContains = after.containsKey(key);
            V beforeValue = before.get(key);
            V afterValue = after.get(key);
            if (beforeContains == afterContains && equal(beforeValue, afterValue)) {
                continue;
            }

            boolean currentContains = current.containsKey(key);
            V currentValue = current.get(key);
            if (currentContains == beforeContains && equal(currentValue, beforeValue)) {
                continue;
            }
            if (currentContains != afterContains || !equal(currentValue, afterValue)) {
                continue;
            }
            if (beforeContains) {
                current.put(key, beforeValue);
            } else {
                current.remove(key);
            }
        }
    }

    private static boolean sameString(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }

    private static boolean equal(Object left, Object right) {
        return left == null ? right == null : left.equals(right);
    }

    static byte[] encode(Journal journal) throws IOException {
        ByteArrayOutputStream payloadBytes = new ByteArrayOutputStream();
        DataOutputStream payload = new DataOutputStream(payloadBytes);
        payload.writeInt(MAGIC);
        payload.writeInt(VERSION);
        payload.writeUTF(journal.packageName);
        payload.writeBoolean(journal.sharedUserName != null);
        if (journal.sharedUserName != null) {
            payload.writeUTF(journal.sharedUserName);
        }
        payload.writeInt(journal.userId);
        payload.writeInt(journal.expectedAppId);
        payload.writeBoolean(journal.packageConfBeforeFingerprint != null);
        if (journal.packageConfBeforeFingerprint != null) {
            payload.writeUTF(journal.packageConfBeforeFingerprint);
        }
        payload.writeBoolean(journal.packageDirectoryExistedBefore);
        payload.writeBoolean(journal.aborting);
        writeState(payload, journal.before);
        writeState(payload, journal.after);
        payload.flush();

        byte[] content = payloadBytes.toByteArray();
        CRC32 crc = new CRC32();
        crc.update(content);
        ByteArrayOutputStream encoded = new ByteArrayOutputStream(content.length + 8);
        encoded.write(content);
        DataOutputStream result = new DataOutputStream(encoded);
        result.writeLong(crc.getValue());
        result.flush();
        return encoded.toByteArray();
    }

    static Journal decode(byte[] encoded) throws IOException {
        if (encoded == null || encoded.length < 16) {
            throw new IOException("Incomplete AppId transaction journal");
        }
        int contentLength = encoded.length - 8;
        DataInputStream checksumInput = new DataInputStream(
                new ByteArrayInputStream(encoded, contentLength, 8));
        long storedChecksum = checksumInput.readLong();
        CRC32 crc = new CRC32();
        crc.update(encoded, 0, contentLength);
        if (crc.getValue() != storedChecksum) {
            throw new IOException("AppId transaction journal checksum mismatch");
        }

        DataInputStream input = new DataInputStream(
                new ByteArrayInputStream(encoded, 0, contentLength));
        try {
            int magic = input.readInt();
            int version = input.readInt();
            if (magic != MAGIC || (version != 1 && version != VERSION)) {
                throw new IOException("Unsupported AppId transaction journal");
            }
            String packageName = input.readUTF();
            String sharedUserName = input.readBoolean() ? input.readUTF() : null;
            int userId = input.readInt();
            int expectedAppId = input.readInt();
            String packageConfFingerprint = input.readBoolean() ? input.readUTF() : null;
            // Version one did not record this fact. Preserve unknown pre-existing data safely.
            boolean packageDirectoryExistedBefore = version == 1 || input.readBoolean();
            boolean aborting = input.readBoolean();
            State before = readState(input);
            State after = readState(input);
            if (input.available() != 0) {
                throw new IOException("Unexpected AppId transaction journal data");
            }
            return new Journal(packageName, sharedUserName, userId, expectedAppId,
                    packageConfFingerprint, packageDirectoryExistedBefore, aborting, before, after);
        } catch (IllegalArgumentException error) {
            throw new IOException("Invalid AppId transaction journal", error);
        }
    }

    private static void writeState(DataOutputStream output, State state) throws IOException {
        output.writeInt(state.currentCounter);
        output.writeInt(state.appIds.size());
        for (String key : new TreeSet<>(state.appIds.keySet())) {
            output.writeUTF(key);
            output.writeInt(state.appIds.get(key));
        }
        output.writeInt(state.sharedUsers.size());
        for (String key : new TreeSet<>(state.sharedUsers.keySet())) {
            SharedUserState sharedUser = state.sharedUsers.get(key);
            output.writeUTF(key);
            output.writeInt(sharedUser.userId);
            output.writeInt(sharedUser.seInfoTargetSdkVersion);
        }
    }

    private static State readState(DataInputStream input) throws IOException {
        int counter = input.readInt();
        int appIdCount = readCount(input);
        Map<String, Integer> appIds = new HashMap<>();
        for (int i = 0; i < appIdCount; i++) {
            String name = input.readUTF();
            int appId = input.readInt();
            if (appIds.put(name, appId) != null) {
                throw new IOException("Duplicate package in AppId transaction journal");
            }
        }
        int sharedUserCount = readCount(input);
        Map<String, SharedUserState> sharedUsers = new HashMap<>();
        for (int i = 0; i < sharedUserCount; i++) {
            String name = input.readUTF();
            SharedUserState sharedUser = new SharedUserState(name, input.readInt(), input.readInt());
            if (sharedUsers.put(name, sharedUser) != null) {
                throw new IOException("Duplicate shared user in AppId transaction journal");
            }
        }
        try {
            return new State(counter, appIds, sharedUsers);
        } catch (IllegalArgumentException error) {
            throw new IOException("Invalid AppId transaction registry state", error);
        }
    }

    private static int readCount(DataInputStream input) throws IOException {
        int count = input.readInt();
        if (count < 0 || count > MAX_ENTRIES) {
            throw new IOException("Invalid AppId transaction journal entry count");
        }
        return count;
    }
}
