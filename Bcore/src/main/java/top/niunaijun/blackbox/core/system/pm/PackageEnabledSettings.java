package top.niunaijun.blackbox.core.system.pm;

import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.os.Parcel;
import android.util.AtomicFile;

import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.utils.BzFileUtils;
import top.niunaijun.blackbox.utils.Slog;

/** Persists PackageManager enabled-state overrides per virtual user. */
final class PackageEnabledSettings {
    private static final String TAG = "PackageEnabledSettings";
    private static final int VERSION = 2;
    private static final int LEGACY_VERSION = 1;
    private static final int MAX_ENTRIES = 100000;
    private static final int MAX_KEY_LENGTH = 4096;

    private final AtomicFile mFile = new AtomicFile(BEnvironment.getPackageEnabledConf());
    private final Map<Integer, Map<String, Integer>> mPackageStates = new HashMap<>();
    private final Map<Integer, Map<String, Integer>> mComponentStates = new HashMap<>();
    private PendingInstallTransaction mPendingInstallTransaction;
    private boolean mPersistenceBlocked;

    PackageEnabledSettings() {
        load();
    }

    static boolean isValidState(int state) {
        return state >= PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                && state <= PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
    }

    synchronized int getApplicationState(String packageName, int userId) {
        return getState(mPackageStates, packageName, userId);
    }

    synchronized int getComponentState(ComponentName componentName, int userId) {
        return componentName == null
                ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                : getState(mComponentStates, componentName.flattenToString(), userId);
    }

    synchronized boolean setApplicationState(String packageName, int state, int userId) {
        return setState(mPackageStates, packageName, state, userId);
    }

    synchronized boolean setComponentState(ComponentName componentName, int state, int userId) {
        return componentName != null
                && setState(mComponentStates, componentName.flattenToString(), state, userId);
    }

    synchronized boolean removePackageForUser(String packageName, int userId) {
        Map<String, Integer> oldPackageStates = copyUserStates(mPackageStates, userId);
        Map<String, Integer> oldComponentStates = copyUserStates(mComponentStates, userId);
        boolean changed = removePackageForUser(mPackageStates, packageName, userId);
        changed |= removeComponentsForPackage(mComponentStates, packageName, userId);
        if (!changed || persist()) {
            return true;
        }
        restoreUserStates(mPackageStates, userId, oldPackageStates);
        restoreUserStates(mComponentStates, userId, oldComponentStates);
        return false;
    }

    synchronized boolean removePackage(String packageName) {
        Map<Integer, Map<String, Integer>> oldPackageStates = copyStates(mPackageStates);
        Map<Integer, Map<String, Integer>> oldComponentStates = copyStates(mComponentStates);
        boolean changed = false;
        for (Integer userId : new ArrayList<>(mPackageStates.keySet())) {
            changed |= removePackageForUser(mPackageStates, packageName, userId);
        }
        for (Integer userId : new ArrayList<>(mComponentStates.keySet())) {
            changed |= removeComponentsForPackage(mComponentStates, packageName, userId);
        }
        if (!changed || persist()) {
            return true;
        }
        restoreStates(mPackageStates, oldPackageStates);
        restoreStates(mComponentStates, oldComponentStates);
        return false;
    }

    synchronized PackageEnabledStateSnapshot snapshotPackageOverrides(String packageName,
                                                                       Integer userId) {
        return PackageEnabledStateSnapshot.capture(
                mPackageStates, mComponentStates, packageName, userId);
    }

    synchronized boolean restorePackageOverrides(PackageEnabledStateSnapshot snapshot) {
        PackageEnabledStateSnapshot currentSnapshot = PackageEnabledStateSnapshot.capture(
                mPackageStates, mComponentStates,
                snapshot.getPackageName(), snapshot.getUserId());
        if (!snapshot.restore(mPackageStates, mComponentStates)) {
            return true;
        }
        if (persist()) {
            return true;
        }
        currentSnapshot.restore(mPackageStates, mComponentStates);
        return false;
    }

    synchronized boolean beginInstallTransaction(PackageEnabledStateSnapshot snapshot,
                                                   int targetUserId) {
        if (snapshot == null || targetUserId < 0 || mPendingInstallTransaction != null
                || mPersistenceBlocked) {
            return false;
        }
        PendingInstallTransaction transaction = new PendingInstallTransaction(snapshot, targetUserId);
        mPendingInstallTransaction = transaction;
        if (persist()) {
            return true;
        }
        mPendingInstallTransaction = null;
        return false;
    }

    synchronized PendingInstallTransaction getPendingInstallTransaction() {
        return mPendingInstallTransaction;
    }

    synchronized boolean finishInstallTransaction() {
        if (mPendingInstallTransaction == null) {
            return true;
        }
        PendingInstallTransaction transaction = mPendingInstallTransaction;
        mPendingInstallTransaction = null;
        if (persist()) {
            return true;
        }
        mPendingInstallTransaction = transaction;
        return false;
    }

    synchronized boolean rollbackInstallTransaction(PackageEnabledStateSnapshot snapshot) {
        if (mPendingInstallTransaction == null) {
            return true;
        }
        if (!matchesTransaction(mPendingInstallTransaction, snapshot)) {
            return false;
        }
        Map<Integer, Map<String, Integer>> oldPackageStates = copyStates(mPackageStates);
        Map<Integer, Map<String, Integer>> oldComponentStates = copyStates(mComponentStates);
        PendingInstallTransaction oldTransaction = mPendingInstallTransaction;
        snapshot.restore(mPackageStates, mComponentStates);
        mPendingInstallTransaction = null;
        if (persist()) {
            return true;
        }
        restoreStates(mPackageStates, oldPackageStates);
        restoreStates(mComponentStates, oldComponentStates);
        mPendingInstallTransaction = oldTransaction;
        return false;
    }

    synchronized boolean recoverPendingInstallTransaction(boolean packageInstalled) {
        if (mPendingInstallTransaction == null) {
            return true;
        }
        Map<Integer, Map<String, Integer>> oldPackageStates = copyStates(mPackageStates);
        Map<Integer, Map<String, Integer>> oldComponentStates = copyStates(mComponentStates);
        PendingInstallTransaction oldTransaction = mPendingInstallTransaction;
        oldTransaction.snapshot.recover(packageInstalled, mPackageStates, mComponentStates);
        mPendingInstallTransaction = null;
        if (persist()) {
            return true;
        }
        restoreStates(mPackageStates, oldPackageStates);
        restoreStates(mComponentStates, oldComponentStates);
        mPendingInstallTransaction = oldTransaction;
        return false;
    }

    private static boolean matchesTransaction(PendingInstallTransaction transaction,
                                              PackageEnabledStateSnapshot snapshot) {
        return snapshot != null
                && transaction.snapshot.getPackageName().equals(snapshot.getPackageName())
                && java.util.Objects.equals(transaction.snapshot.getUserId(), snapshot.getUserId());
    }

    static final class PendingInstallTransaction {
        final PackageEnabledStateSnapshot snapshot;
        final int targetUserId;

        PendingInstallTransaction(PackageEnabledStateSnapshot snapshot, int targetUserId) {
            this.snapshot = snapshot;
            this.targetUserId = targetUserId;
        }
    }

    synchronized boolean removeUser(int userId) {
        Map<String, Integer> oldPackageStates = copyUserStates(mPackageStates, userId);
        Map<String, Integer> oldComponentStates = copyUserStates(mComponentStates, userId);
        boolean changed = mPackageStates.remove(userId) != null;
        changed |= mComponentStates.remove(userId) != null;
        if (!changed || persist()) {
            return true;
        }
        restoreUserStates(mPackageStates, userId, oldPackageStates);
        restoreUserStates(mComponentStates, userId, oldComponentStates);
        return false;
    }

    private static Map<String, Integer> copyUserStates(
            Map<Integer, Map<String, Integer>> states, int userId) {
        Map<String, Integer> userStates = states.get(userId);
        return userStates == null ? null : new HashMap<>(userStates);
    }

    private static void restoreUserStates(Map<Integer, Map<String, Integer>> states, int userId,
                                          Map<String, Integer> oldUserStates) {
        if (oldUserStates == null) {
            states.remove(userId);
        } else {
            states.put(userId, oldUserStates);
        }
    }

    private static Map<Integer, Map<String, Integer>> copyStates(
            Map<Integer, Map<String, Integer>> states) {
        Map<Integer, Map<String, Integer>> copy = new HashMap<>();
        for (Map.Entry<Integer, Map<String, Integer>> entry : states.entrySet()) {
            copy.put(entry.getKey(), new HashMap<>(entry.getValue()));
        }
        return copy;
    }

    private static void restoreStates(Map<Integer, Map<String, Integer>> states,
                                      Map<Integer, Map<String, Integer>> oldStates) {
        states.clear();
        states.putAll(oldStates);
    }

    private int getState(Map<Integer, Map<String, Integer>> states, String key, int userId) {
        Map<String, Integer> userStates = states.get(userId);
        if (userStates == null) {
            return PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
        }
        Integer state = userStates.get(key);
        return state != null ? state : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
    }

    private boolean setState(Map<Integer, Map<String, Integer>> states, String key,
                             int state, int userId) {
        Map<String, Integer> userStates = states.get(userId);
        Integer oldState = userStates != null ? userStates.get(key) : null;
        if (state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && oldState == null) {
            return true;
        }
        if (state != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                && oldState != null && oldState == state) {
            return true;
        }

        if (userStates == null && state != PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) {
            userStates = new HashMap<>();
            states.put(userId, userStates);
        }
        if (state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) {
            if (userStates != null) {
                userStates.remove(key);
                removeEmptyUserState(states, userId, userStates);
            }
        } else {
            userStates.put(key, state);
        }

        if (persist()) {
            return true;
        }
        restoreState(states, key, userId, oldState);
        return false;
    }

    private static boolean removePackageForUser(Map<Integer, Map<String, Integer>> states,
                                                String packageName, int userId) {
        Map<String, Integer> userStates = states.get(userId);
        if (userStates == null || userStates.remove(packageName) == null) {
            return false;
        }
        removeEmptyUserState(states, userId, userStates);
        return true;
    }

    private static boolean removeComponentsForPackage(Map<Integer, Map<String, Integer>> states,
                                                      String packageName, int userId) {
        Map<String, Integer> userStates = states.get(userId);
        if (userStates == null) {
            return false;
        }
        boolean changed = false;
        Iterator<String> keys = userStates.keySet().iterator();
        while (keys.hasNext()) {
            ComponentName componentName = ComponentName.unflattenFromString(keys.next());
            if (componentName != null && packageName.equals(componentName.getPackageName())) {
                keys.remove();
                changed = true;
            }
        }
        if (changed) {
            removeEmptyUserState(states, userId, userStates);
        }
        return changed;
    }

    private static void removeEmptyUserState(Map<Integer, Map<String, Integer>> states,
                                             int userId, Map<String, Integer> userStates) {
        if (userStates.isEmpty()) {
            states.remove(userId);
        }
    }

    private static void restoreState(Map<Integer, Map<String, Integer>> states, String key,
                                     int userId, Integer oldState) {
        Map<String, Integer> userStates = states.get(userId);
        if (oldState == null) {
            if (userStates != null) {
                userStates.remove(key);
                removeEmptyUserState(states, userId, userStates);
            }
            return;
        }
        if (userStates == null) {
            userStates = new HashMap<>();
            states.put(userId, userStates);
        }
        userStates.put(key, oldState);
    }

    private void load() {
        Parcel parcel = Parcel.obtain();
        try {
            if (!BEnvironment.getPackageEnabledConf().exists()
                    && !new java.io.File(BEnvironment.getPackageEnabledConf().getPath() + ".bak").exists()) {
                return;
            }
            byte[] bytes;
            try (InputStream inputStream = mFile.openRead()) {
                bytes = BzFileUtils.toByteArray(inputStream);
            }
            if (bytes == null || bytes.length == 0) {
                mPersistenceBlocked = true;
                Slog.e(TAG, "Could not load package enabled states from an empty file; preserving it");
                return;
            }
            parcel.unmarshall(bytes, 0, bytes.length);
            parcel.setDataPosition(0);
            int version = parcel.readInt();
            if (version != VERSION && version != LEGACY_VERSION) {
                throw new IllegalStateException("Unsupported enabled-state file version");
            }
            Map<Integer, Map<String, Integer>> packageStates = new HashMap<>();
            Map<Integer, Map<String, Integer>> componentStates = new HashMap<>();
            readStates(parcel, packageStates, false);
            readStates(parcel, componentStates, true);

            PendingInstallTransaction pendingTransaction = null;
            if (version == VERSION) {
                try {
                    int hasPendingTransaction = parcel.readInt();
                    if (hasPendingTransaction != 0 && hasPendingTransaction != 1) {
                        throw new IllegalStateException("Invalid enabled-state transaction marker");
                    }
                    if (hasPendingTransaction == 1) {
                        String packageName = parcel.readString();
                        int scopeUserId = parcel.readInt();
                        int targetUserId = parcel.readInt();
                        if (targetUserId < 0 || scopeUserId < -1
                                || (scopeUserId >= 0 && scopeUserId != targetUserId)) {
                            throw new IllegalStateException("Invalid enabled-state transaction user");
                        }
                        Map<Integer, Map<String, Integer>> snapshotPackageStates = new HashMap<>();
                        Map<Integer, Map<String, Integer>> snapshotComponentStates = new HashMap<>();
                        readStates(parcel, snapshotPackageStates, false);
                        readStates(parcel, snapshotComponentStates, true);
                        Integer userId = scopeUserId == -1 ? null : scopeUserId;
                        PackageEnabledStateSnapshot snapshot = PackageEnabledStateSnapshot.fromPersisted(
                                packageName, userId, snapshotPackageStates, snapshotComponentStates);
                        validateSnapshotComponents(snapshotComponentStates, packageName);
                        pendingTransaction = new PendingInstallTransaction(snapshot, targetUserId);
                    }
                    if (parcel.dataAvail() != 0) {
                        throw new IllegalStateException("Unexpected trailing enabled-state data");
                    }
                } catch (Throwable invalidTransaction) {
                    mPackageStates.putAll(packageStates);
                    mComponentStates.putAll(componentStates);
                    mPersistenceBlocked = true;
                    Slog.e(TAG, "Could not load pending package enabled-state transaction; preserving enabled states",
                            invalidTransaction);
                    return;
                }
            } else if (parcel.dataAvail() != 0) {
                throw new IllegalStateException("Unexpected trailing legacy enabled-state data");
            }
            mPackageStates.putAll(packageStates);
            mComponentStates.putAll(componentStates);
            mPendingInstallTransaction = pendingTransaction;
        } catch (Throwable e) {
            mPersistenceBlocked = true;
            Slog.e(TAG, "Could not load package enabled states; preserving the existing file", e);
        } finally {
            parcel.recycle();
        }
    }

    private static void readStates(Parcel parcel, Map<Integer, Map<String, Integer>> destination,
                                   boolean componentStates) {
        int count = parcel.readInt();
        if (count < 0 || count > MAX_ENTRIES) {
            throw new IllegalStateException("Invalid enabled-state entry count: " + count);
        }
        for (int i = 0; i < count; i++) {
            int userId = parcel.readInt();
            String key = parcel.readString();
            int state = parcel.readInt();
            if (userId < 0 || key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH
                    || !isValidState(state)
                    || state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                    || (componentStates && ComponentName.unflattenFromString(key) == null)) {
                throw new IllegalStateException("Invalid enabled-state entry");
            }
            Map<String, Integer> userStates = destination.get(userId);
            if (userStates == null) {
                userStates = new HashMap<>();
                destination.put(userId, userStates);
            }
            if (userStates.put(key, state) != null) {
                throw new IllegalStateException("Duplicate enabled-state entry");
            }
        }
    }

    private static void validateSnapshotComponents(
            Map<Integer, Map<String, Integer>> componentStates, String packageName) {
        for (Map<String, Integer> userStates : componentStates.values()) {
            for (String key : userStates.keySet()) {
                ComponentName componentName = ComponentName.unflattenFromString(key);
                if (componentName == null || !packageName.equals(componentName.getPackageName())) {
                    throw new IllegalStateException("Invalid component in enabled-state snapshot");
                }
            }
        }
    }

    private boolean persist() {
        if (mPersistenceBlocked) {
            return false;
        }
        Parcel parcel = Parcel.obtain();
        FileOutputStream outputStream = null;
        try {
            parcel.writeInt(VERSION);
            writeStates(parcel, mPackageStates);
            writeStates(parcel, mComponentStates);
            PendingInstallTransaction transaction = mPendingInstallTransaction;
            parcel.writeInt(transaction == null ? 0 : 1);
            if (transaction != null) {
                PackageEnabledStateSnapshot snapshot = transaction.snapshot;
                parcel.writeString(snapshot.getPackageName());
                parcel.writeInt(snapshot.getUserId() == null ? -1 : snapshot.getUserId());
                parcel.writeInt(transaction.targetUserId);
                writeStates(parcel, snapshot.getPackageStates());
                writeStates(parcel, snapshot.getComponentStates());
            }
            outputStream = mFile.startWrite();
            BzFileUtils.writeParcelToOutput(parcel, outputStream);
            mFile.finishWrite(outputStream);
            return true;
        } catch (Throwable e) {
            if (outputStream != null) {
                try {
                    mFile.failWrite(outputStream);
                } catch (Throwable failError) {
                    e.addSuppressed(failError);
                }
            }
            Slog.e(TAG, "Could not persist package enabled states", e);
            return false;
        } finally {
            parcel.recycle();
        }
    }

    private static void writeStates(Parcel parcel, Map<Integer, Map<String, Integer>> states) {
        int count = 0;
        for (Map<String, Integer> userStates : states.values()) {
            count += userStates.size();
        }
        parcel.writeInt(count);
        for (Map.Entry<Integer, Map<String, Integer>> userEntry : states.entrySet()) {
            for (Map.Entry<String, Integer> stateEntry : userEntry.getValue().entrySet()) {
                parcel.writeInt(userEntry.getKey());
                parcel.writeString(stateEntry.getKey());
                parcel.writeInt(stateEntry.getValue());
            }
        }
    }
}
