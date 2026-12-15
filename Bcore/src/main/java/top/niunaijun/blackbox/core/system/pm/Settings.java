package top.niunaijun.blackbox.core.system.pm;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageParser;
import android.os.Parcel;
import android.os.Process;
import android.util.ArrayMap;
import android.util.AtomicFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.BProcessManagerService;
import top.niunaijun.blackbox.core.system.user.BUserHandle;
import top.niunaijun.blackbox.entity.pm.InstallOption;
import top.niunaijun.blackbox.utils.BzFileUtils;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.PackageParserCompat;


 class Settings {
    public static final String TAG = "Settings";

    final ArrayMap<String, BPackageSettings> mPackages = new ArrayMap<>();
    private final Map<String, Integer> mAppIds = new HashMap<>();
    private final Map<String, SharedUserSetting> mSharedUsers = SharedUserSetting.sSharedUsers;
    // Serializes whole registry transactions with package installs and package rescans.
    final Object mAppIdRegistryLock = new Object();
    private int mCurrUid = 0;
    private boolean mAppIdRegistryNeedsRebuild;
    private boolean mAppIdRegistrySafe = true;

    public Settings() {
        try {
            recoverAppIdRegistryTransactionFromDisk();
        } catch (IOException error) {
            throw new IllegalStateException("Could not recover the AppId registry transaction", error);
        }
        synchronized (mPackages) {
            loadUidLP();
            SharedUserSetting.loadSharedUsers();
        }
    }

    void beginFirstInstallAppIdTransaction(String packageName, String sharedUserName, int userId,
                                           boolean packageDirectoryExistedBefore) throws IOException {
        synchronized (mAppIdRegistryLock) {
            synchronized (mPackages) {
                synchronized (mSharedUsers) {
                    File journalFile = BEnvironment.getAppIdRegistryJournal();
                    if (hasAppIdRegistryJournal(journalFile)) {
                        throw new IOException("An AppId registry transaction is already pending");
                    }
                    AppIdRegistryRecovery.State before = captureAppIdRegistryState();
                    String packageConfFingerprint = fingerprint(readAtomicFileBytes(
                            BEnvironment.getPackageConf(packageName)));
                    AppIdRegistryRecovery.Journal journal = AppIdRegistryRecovery.prepare(
                            packageName, sharedUserName, userId, packageConfFingerprint,
                            packageDirectoryExistedBefore, before,
                            new HashSet<>(mPackages.keySet()), Process.FIRST_APPLICATION_UID,
                            Process.LAST_APPLICATION_UID);
                    writeAppIdRegistryJournal(journal);
                }
            }
        }
    }

    void markFirstInstallAppIdTransactionAborting() throws IOException {
        synchronized (mAppIdRegistryLock) {
            File journalFile = BEnvironment.getAppIdRegistryJournal();
            if (!hasAppIdRegistryJournal(journalFile)) {
                return;
            }
            AppIdRegistryRecovery.Journal journal = readAppIdRegistryJournal();
            writeAppIdRegistryJournal(journal.markAborting());
        }
    }

    boolean clearFirstInstallAppIdTransaction() {
        synchronized (mAppIdRegistryLock) {
            File journalFile = BEnvironment.getAppIdRegistryJournal();
            new AtomicFile(journalFile).delete();
            return !hasAppIdRegistryJournal(journalFile);
        }
    }

    private static void recoverAppIdRegistryTransactionFromDisk() throws IOException {
        File journalFile = BEnvironment.getAppIdRegistryJournal();
        if (!hasAppIdRegistryJournal(journalFile)) {
            return;
        }

        AppIdRegistryRecovery.Journal journal = readAppIdRegistryJournal();
        AppIdRegistryRecovery.State current = readAppIdRegistryState();
        byte[] packageConfBytes = readAtomicFileBytes(BEnvironment.getPackageConf(journal.packageName));
        String packageConfFingerprint = fingerprint(packageConfBytes);
        boolean committed = isCommittedPackageSettings(journal, packageConfBytes,
                packageConfFingerprint);
        if (!committed && !InstallBackupRecovery.cleanupUncommittedCanonicalDirectory(
                BEnvironment.getAppRootDir(), journal.packageName,
                journal.packageConfBeforeFingerprint, packageConfFingerprint,
                journal.packageDirectoryExistedBefore)) {
            throw new IOException("Could not remove uncommitted package files for "
                    + journal.packageName + "; AppId transaction journal was retained");
        }
        AppIdRegistryRecovery.State recovered = AppIdRegistryRecovery.recover(
                journal, current, committed);
        if (!committed) {
            writeRecoveredAppIdRegistry(recovered);
        }

        new AtomicFile(journalFile).delete();
        if (hasAppIdRegistryJournal(journalFile)) {
            throw new IOException("Could not clear recovered AppId registry transaction");
        }
        Slog.i(TAG, committed
                ? "Recovered committed first-install AppId registry transaction for " + journal.packageName
                : "Rolled back interrupted first-install AppId registry transaction for " + journal.packageName);
    }

    private static boolean isCommittedPackageSettings(AppIdRegistryRecovery.Journal journal,
                                                       byte[] packageConfBytes,
                                                       String packageConfFingerprint) {
        if (packageConfBytes == null || packageConfBytes.length == 0) {
            return false;
        }
        Parcel parcel = Parcel.obtain();
        try {
            parcel.unmarshall(packageConfBytes, 0, packageConfBytes.length);
            parcel.setDataPosition(0);
            BPackageSettings settings = new BPackageSettings(parcel);
            settings.setRestoreInstallId(BPackageSettings.readOptionalRestoreInstallIdTrailer(parcel));
            return settings.pkg != null
                    && settings.installOption != null
                    && AppIdRegistryRecovery.hasCommittedPackageSettings(journal,
                    packageConfFingerprint, settings.pkg.packageName,
                    settings.pkg.mSharedUserId, settings.appId,
                    settings.getInstalled(journal.userId));
        } catch (Throwable malformedSettings) {
            return false;
        } finally {
            parcel.recycle();
        }
    }

    private static AppIdRegistryRecovery.State readAppIdRegistryState() throws IOException {
        Map<String, Integer> appIds = new HashMap<>();
        int currentCounter = 0;
        byte[] uidBytes = readAtomicFileBytes(BEnvironment.getUidConf());
        if (uidBytes != null && uidBytes.length > 0) {
            Parcel parcel = Parcel.obtain();
            try {
                parcel.unmarshall(uidBytes, 0, uidBytes.length);
                parcel.setDataPosition(0);
                currentCounter = parcel.readInt();
                HashMap<?, ?> storedAppIds = parcel.readHashMap(HashMap.class.getClassLoader());
                if (storedAppIds == null) {
                    throw new IOException("Missing UID registry map");
                }
                for (Map.Entry<?, ?> entry : storedAppIds.entrySet()) {
                    if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof Integer)) {
                        throw new IOException("Malformed UID registry entry");
                    }
                    appIds.put((String) entry.getKey(), (Integer) entry.getValue());
                }
            } catch (RuntimeException malformedRegistry) {
                throw new IOException("Could not read UID registry for AppId recovery", malformedRegistry);
            } finally {
                parcel.recycle();
            }
        }

        Map<String, AppIdRegistryRecovery.SharedUserState> sharedUsers = new HashMap<>();
        byte[] sharedUserBytes = readAtomicFileBytes(BEnvironment.getSharedUserConf());
        if (sharedUserBytes != null && sharedUserBytes.length >= 100) {
            Parcel parcel = Parcel.obtain();
            try {
                parcel.unmarshall(sharedUserBytes, 0, sharedUserBytes.length);
                parcel.setDataPosition(0);
                HashMap<?, ?> storedSharedUsers = parcel.readHashMap(
                        SharedUserSetting.class.getClassLoader());
                if (storedSharedUsers == null) {
                    throw new IOException("Missing shared-user registry map");
                }
                for (Map.Entry<?, ?> entry : storedSharedUsers.entrySet()) {
                    if (!(entry.getKey() instanceof String)
                            || !(entry.getValue() instanceof SharedUserSetting)) {
                        throw new IOException("Malformed shared-user registry entry");
                    }
                    SharedUserSetting sharedUser = (SharedUserSetting) entry.getValue();
                    sharedUsers.put((String) entry.getKey(), new AppIdRegistryRecovery.SharedUserState(
                            sharedUser.name, sharedUser.userId, sharedUser.seInfoTargetSdkVersion));
                }
            } catch (RuntimeException malformedRegistry) {
                throw new IOException("Could not read shared-user registry for AppId recovery",
                        malformedRegistry);
            } finally {
                parcel.recycle();
            }
        }
        try {
            return new AppIdRegistryRecovery.State(currentCounter, appIds, sharedUsers);
        } catch (IllegalArgumentException malformedRegistry) {
            throw new IOException("Malformed AppId registry for recovery", malformedRegistry);
        }
    }

    private AppIdRegistryRecovery.State captureAppIdRegistryState() {
        Map<String, AppIdRegistryRecovery.SharedUserState> sharedUsers = new HashMap<>();
        for (Map.Entry<String, SharedUserSetting> entry : mSharedUsers.entrySet()) {
            SharedUserSetting sharedUser = entry.getValue();
            sharedUsers.put(entry.getKey(), new AppIdRegistryRecovery.SharedUserState(
                    sharedUser.name, sharedUser.userId, sharedUser.seInfoTargetSdkVersion));
        }
        return new AppIdRegistryRecovery.State(mCurrUid, mAppIds, sharedUsers);
    }

    private static void writeRecoveredAppIdRegistry(AppIdRegistryRecovery.State state)
            throws IOException {
        Parcel uidParcel = Parcel.obtain();
        try {
            uidParcel.writeInt(state.currentCounter);
            uidParcel.writeMap(state.appIds);
            writeParcelAtomically(BEnvironment.getUidConf(), uidParcel);
        } finally {
            uidParcel.recycle();
        }

        Map<String, SharedUserSetting> sharedUsers = new HashMap<>();
        for (Map.Entry<String, AppIdRegistryRecovery.SharedUserState> entry
                : state.sharedUsers.entrySet()) {
            AppIdRegistryRecovery.SharedUserState saved = entry.getValue();
            SharedUserSetting sharedUser = new SharedUserSetting(saved.name);
            sharedUser.userId = saved.userId;
            sharedUser.seInfoTargetSdkVersion = saved.seInfoTargetSdkVersion;
            sharedUsers.put(entry.getKey(), sharedUser);
        }
        Parcel sharedUserParcel = Parcel.obtain();
        try {
            sharedUserParcel.writeMap(sharedUsers);
            writeParcelAtomically(BEnvironment.getSharedUserConf(), sharedUserParcel);
        } finally {
            sharedUserParcel.recycle();
        }
    }

    private static void writeParcelAtomically(File destination, Parcel parcel) throws IOException {
        AtomicFile atomicFile = new AtomicFile(destination);
        FileOutputStream output = null;
        try {
            output = atomicFile.startWrite();
            BzFileUtils.writeParcelToOutput(parcel, output);
            atomicFile.finishWrite(output);
        } catch (Exception error) {
            if (output != null) {
                try {
                    atomicFile.failWrite(output);
                } catch (RuntimeException failError) {
                    error.addSuppressed(failError);
                }
            }
            if (error instanceof IOException) {
                throw (IOException) error;
            }
            throw new IOException("Could not persist recovered AppId registry", error);
        }
    }

    private static void writeAppIdRegistryJournal(AppIdRegistryRecovery.Journal journal)
            throws IOException {
        File journalFile = BEnvironment.getAppIdRegistryJournal();
        File parent = journalFile.getParentFile();
        if (parent != null) {
            BzFileUtils.mkdirs(parent);
        }
        AtomicFile atomicFile = new AtomicFile(journalFile);
        FileOutputStream output = null;
        try {
            output = atomicFile.startWrite();
            output.write(AppIdRegistryRecovery.encode(journal));
            atomicFile.finishWrite(output);
        } catch (Exception error) {
            if (output != null) {
                try {
                    atomicFile.failWrite(output);
                } catch (RuntimeException failError) {
                    error.addSuppressed(failError);
                }
            }
            if (error instanceof IOException) {
                throw (IOException) error;
            }
            throw new IOException("Could not persist AppId transaction journal", error);
        }
    }

    private static AppIdRegistryRecovery.Journal readAppIdRegistryJournal() throws IOException {
        File journalFile = BEnvironment.getAppIdRegistryJournal();
        try (FileInputStream input = new AtomicFile(journalFile).openRead()) {
            return AppIdRegistryRecovery.decode(BzFileUtils.toByteArray(input));
        }
    }

    private static boolean hasAppIdRegistryJournal(File journalFile) {
        return journalFile.exists() || new File(journalFile.getPath() + ".bak").exists();
    }

    private static byte[] readAtomicFileBytes(File file) throws IOException {
        if (!hasAppIdRegistryJournal(file)) {
            return null;
        }
        try (FileInputStream input = new AtomicFile(file).openRead()) {
            return BzFileUtils.toByteArray(input);
        }
    }

    private static String fingerprint(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder fingerprint = new StringBuilder(digest.length * 2);
            for (byte value : digest) {
                fingerprint.append(String.format(java.util.Locale.ROOT, "%02x", value & 0xff));
            }
            return fingerprint.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    BPackageSettings getPackageLPw(String name, PackageParser.Package aPackage, InstallOption installOption) {
        BPackageSettings pkgSettings;
        BPackageSettings origSettings = new BPackageSettings();
        origSettings.pkg = new BPackage(aPackage);
        origSettings.pkg.installOption = installOption;
        origSettings.installOption = installOption;
        origSettings.pkg.mExtras = origSettings;
        origSettings.pkg.applicationInfo = PackageManagerCompat.generateApplicationInfo(origSettings.pkg, 0, BPackageUserState.create(), 0);
        synchronized (mAppIdRegistryLock) {
            synchronized (mPackages) {
                synchronized (mSharedUsers) {
                    pkgSettings = mPackages.get(name);
                    if (pkgSettings != null) {
                        origSettings.appId = pkgSettings.appId;
                        origSettings.userState = pkgSettings.userState;
                    } else {
                        boolean b = registerAppIdLPw(origSettings);
                        if (!b) {
                            throw new RuntimeException("registerAppIdLPw err.");
                        }
                    }
                }
            }
        }
        return origSettings;
    }

    AppIdRegistrySnapshot<SharedUserSetting> snapshotAppIdRegistryLPw() {
        synchronized (mAppIdRegistryLock) {
            synchronized (mPackages) {
                synchronized (mSharedUsers) {
                    return AppIdRegistrySnapshot.capture(mAppIds, mSharedUsers, mCurrUid);
                }
            }
        }
    }

    boolean restoreAppIdRegistryLPw(AppIdRegistrySnapshot<SharedUserSetting> snapshot) {
        synchronized (mAppIdRegistryLock) {
            synchronized (mPackages) {
                synchronized (mSharedUsers) {
                    mCurrUid = snapshot.restore(mAppIds, mSharedUsers);
                    boolean uidRegistrySaved = saveUidLPWithoutPruning();
                    boolean sharedUsersSaved = SharedUserSetting.saveSharedUsers();
                    if (uidRegistrySaved && sharedUsersSaved) {
                        mAppIdRegistryNeedsRebuild = !mAppIdRegistrySafe;
                    }
                    return uidRegistrySaved && sharedUsersSaved;
                }
            }
        }
    }

    boolean registerAppIdLPw(BPackageSettings p) {
        synchronized (mAppIdRegistryLock) {
            synchronized (mPackages) {
                synchronized (mSharedUsers) {
                    if (!mAppIdRegistrySafe) {
                        Slog.e(TAG, "Refusing AppId allocation while persisted package identities "
                                + "cannot be reconciled: " + p.pkg.packageName);
                        return false;
                    }
                    boolean createdNew = false;
                    String sharedUserId = p.pkg.mSharedUserId;
                    SharedUserSetting sharedUserSetting = null;
                    if (sharedUserId != null) {
                        sharedUserSetting = mSharedUsers.get(sharedUserId);
                        if (sharedUserSetting == null) {
                            sharedUserSetting = new SharedUserSetting(sharedUserId);
                            sharedUserSetting.userId = acquireAndRegisterNewAppIdLPw(p);
                            mSharedUsers.put(sharedUserId, sharedUserSetting);
                        }
                    }
                    if (sharedUserSetting != null) {
                        p.appId = sharedUserSetting.userId;
                        Slog.d(TAG, p.pkg.packageName + " sharedUserId = " + sharedUserId + ", setAppId = " + p.appId);
                    }
                    if (p.appId == 0) {
                        p.appId = acquireAndRegisterNewAppIdLPw(p);
                    }
                    if (p.appId < 0) {
                        createdNew = false;
                    } else {
                        createdNew = true;
                    }
                    boolean uidRegistrySaved = saveUidLP(p.pkg.packageName);
                    boolean sharedUsersSaved = SharedUserSetting.saveSharedUsers();
                    if (!uidRegistrySaved || !sharedUsersSaved) {
                        mAppIdRegistryNeedsRebuild = true;
                        return false;
                    }
                    mAppIdRegistryNeedsRebuild = false;
                    return createdNew;
                }
            }
        }
    }

    private int acquireAndRegisterNewAppIdLPw(BPackageSettings obj) {
        
        Integer integer = mAppIds.get(obj.pkg.packageName);
        if (integer != null)
            return AppIdUtils.toApplicationUid(integer, Process.FIRST_APPLICATION_UID);

        if (!AppIdUtils.canAllocateNextAppId(
                mCurrUid, Process.FIRST_APPLICATION_UID, Process.LAST_APPLICATION_UID)) {
            return -1;
        }
        mCurrUid++;
        mAppIds.put(obj.pkg.packageName, mCurrUid);
        return AppIdUtils.toApplicationUid(mCurrUid, Process.FIRST_APPLICATION_UID);
    }

    private boolean saveUidLP(String pendingPackageName) {
        return saveUidLP(pendingPackageName, true);
    }

    private boolean saveUidLPWithoutPruning() {
        return saveUidLP(null, false);
    }

    private boolean saveUidLP(String pendingPackageName, boolean pruneStaleEntries) {
        Parcel parcel = Parcel.obtain();
        FileOutputStream fileOutputStream = null;
        AtomicFile atomicFile = new AtomicFile(BEnvironment.getUidConf());
        try {
            if (pruneStaleEntries) {
                Set<String> pkgName = mPackages.keySet();
                for (String s : new HashSet<>(mAppIds.keySet())) {
                    if (!pkgName.contains(s) && (s == null || !s.equals(pendingPackageName))) {
                        mAppIds.remove(s);
                    }
                }
            }
            parcel.writeInt(mCurrUid);
            parcel.writeMap(mAppIds);

            fileOutputStream = atomicFile.startWrite();
            BzFileUtils.writeParcelToOutput(parcel, fileOutputStream);
            atomicFile.finishWrite(fileOutputStream);
            return true;
        } catch (Exception e) {
            e.printStackTrace();
            if (fileOutputStream != null) {
                try {
                    atomicFile.failWrite(fileOutputStream);
                } catch (RuntimeException failError) {
                    e.addSuppressed(failError);
                }
            }
            return false;
        } finally {
            parcel.recycle();
        }
    }

    private void loadUidLP() {
        Parcel parcel = Parcel.obtain();
        try {
            byte[] uidBytes = readAtomicFileBytes(BEnvironment.getUidConf());
            if (uidBytes == null || uidBytes.length == 0) {
                mCurrUid = 0;
                mAppIds.clear();
                mAppIdRegistryNeedsRebuild = true;
                mAppIdRegistrySafe = false;
                return;
            }
            parcel.unmarshall(uidBytes, 0, uidBytes.length);
            parcel.setDataPosition(0);

            int currentCounter = parcel.readInt();
            int maximumCounter = Process.LAST_APPLICATION_UID - Process.FIRST_APPLICATION_UID;
            if (currentCounter < 0 || currentCounter > maximumCounter) {
                throw new IOException("UID registry counter is out of range");
            }
            HashMap<?, ?> storedAppIds = parcel.readHashMap(HashMap.class.getClassLoader());
            if (storedAppIds == null || parcel.dataAvail() != 0) {
                throw new IOException("UID registry is incomplete");
            }
            Map<String, Integer> validatedAppIds = new HashMap<>();
            int maximumStoredCounter = 0;
            for (Map.Entry<?, ?> entry : storedAppIds.entrySet()) {
                if (!(entry.getKey() instanceof String) || !(entry.getValue() instanceof Integer)) {
                    throw new IOException("UID registry contains an invalid entry");
                }
                int counter = (Integer) entry.getValue();
                if (counter < 0 || counter > maximumCounter) {
                    throw new IOException("UID registry contains an out-of-range AppId");
                }
                validatedAppIds.put((String) entry.getKey(), counter);
                maximumStoredCounter = Math.max(maximumStoredCounter, counter);
            }
            if (currentCounter < maximumStoredCounter) {
                throw new IOException("UID registry counter is below a registered AppId");
            }
            mCurrUid = currentCounter;
            mAppIds.clear();
            mAppIds.putAll(validatedAppIds);
            mAppIdRegistryNeedsRebuild = false;
            mAppIdRegistrySafe = true;
        } catch (Exception e) {
            Slog.w(TAG, "UID registry is unreadable; it will be reconciled from package settings", e);
            mCurrUid = 0;
            mAppIds.clear();
            mAppIdRegistryNeedsRebuild = true;
            mAppIdRegistrySafe = false;
        } finally {
            parcel.recycle();
        }
    }

    public void scanPackage() {
        synchronized (mAppIdRegistryLock) {
            synchronized (mPackages) {
                File appRootDir = BEnvironment.getAppRootDir();
                BzFileUtils.mkdirs(appRootDir);
                File[] apps = appRootDir.listFiles();
                if (apps == null) {
                    Slog.w(TAG, "Unable to list app root directory: " + appRootDir);
                    mAppIdRegistrySafe = false;
                    return;
                }
                reconcileAppIdRegistryFromPackageSettings(apps);
                for (File app : apps) {
                    if (!app.isDirectory()) {
                        continue;
                    }
                    scanPackage(app.getName());
                }
            }
        }
    }

    private void reconcileAppIdRegistryFromPackageSettings(File[] appDirectories) {
        List<AppIdRegistryRebuilder.PackageRecord> packageRecords = new ArrayList<>();
        try {
            for (File appDirectory : appDirectories) {
                if (!appDirectory.isDirectory()) {
                    continue;
                }
                File absoluteDirectory = appDirectory.getAbsoluteFile();
                if (!absoluteDirectory.equals(absoluteDirectory.getCanonicalFile())) {
                    throw new IOException("Package directory is a symbolic link: " + appDirectory);
                }
                File packageConf = new File(absoluteDirectory, "package.conf");
                File absoluteConf = packageConf.getAbsoluteFile();
                if (!absoluteConf.isFile() || !absoluteConf.equals(absoluteConf.getCanonicalFile())) {
                    throw new IOException("Package settings are missing or unsafe: " + packageConf);
                }
                byte[] settingsBytes = BzFileUtils.toByteArray(absoluteConf);
                if (settingsBytes == null || settingsBytes.length == 0) {
                    throw new IOException("Package settings are empty: " + packageConf);
                }
                Parcel parcel = Parcel.obtain();
                try {
                    parcel.unmarshall(settingsBytes, 0, settingsBytes.length);
                    parcel.setDataPosition(0);
                    BPackageSettings settings = new BPackageSettings(parcel);
                    settings.setRestoreInstallId(
                            BPackageSettings.readOptionalRestoreInstallIdTrailer(parcel));
                    if (parcel.dataAvail() != 0 || settings.pkg == null
                            || !absoluteDirectory.getName().equals(settings.pkg.packageName)) {
                        throw new IOException("Package settings do not match directory: " + packageConf);
                    }
                    packageRecords.add(new AppIdRegistryRebuilder.PackageRecord(
                            settings.pkg.packageName, settings.appId, settings.pkg.mSharedUserId));
                } catch (RuntimeException malformedSettings) {
                    throw new IOException("Could not read package identity: " + packageConf,
                            malformedSettings);
                } finally {
                    parcel.recycle();
                }
            }

            AppIdRegistryRebuilder.Result rebuilt = AppIdRegistryRebuilder.rebuild(
                    packageRecords, Process.FIRST_APPLICATION_UID, Process.LAST_APPLICATION_UID);
            boolean consistent = !mAppIdRegistryNeedsRebuild
                    && AppIdRegistryRebuilder.isConsistent(mAppIds, mCurrUid, packageRecords,
                    Process.FIRST_APPLICATION_UID, Process.LAST_APPLICATION_UID)
                    && sharedUserRegistryMatches(rebuilt.sharedUserAppIds);
            if (consistent) {
                mAppIdRegistrySafe = true;
                return;
            }

            mAppIds.clear();
            mAppIds.putAll(rebuilt.appIdCounters);
            mCurrUid = Math.max(mCurrUid, rebuilt.maximumCounter);
            synchronized (mSharedUsers) {
                for (Map.Entry<String, Integer> entry : rebuilt.sharedUserAppIds.entrySet()) {
                    SharedUserSetting sharedUser = mSharedUsers.get(entry.getKey());
                    if (sharedUser == null) {
                        sharedUser = new SharedUserSetting(entry.getKey());
                        mSharedUsers.put(entry.getKey(), sharedUser);
                    }
                    sharedUser.name = entry.getKey();
                    sharedUser.userId = entry.getValue();
                }
            }

            boolean uidRegistrySaved = saveUidLPWithoutPruning();
            boolean sharedUsersSaved = SharedUserSetting.saveSharedUsers();
            mAppIdRegistrySafe = true;
            mAppIdRegistryNeedsRebuild = !uidRegistrySaved || !sharedUsersSaved;
            if (mAppIdRegistryNeedsRebuild) {
                Slog.w(TAG, "Rebuilt AppId state in memory from package settings, but could not "
                        + "persist every registry file; a later package operation will retry");
            } else {
                Slog.w(TAG, "Rebuilt AppId registry from persisted package identities; counter="
                        + mCurrUid + ", packages=" + packageRecords.size());
            }
        } catch (Exception error) {
            mAppIdRegistrySafe = false;
            Slog.e(TAG, "Could not safely reconcile AppId registry from package settings; "
                    + "new AppId allocations are blocked", error);
        }
    }

    private boolean sharedUserRegistryMatches(Map<String, Integer> expectedSharedUsers) {
        synchronized (mSharedUsers) {
            for (Map.Entry<String, Integer> expected : expectedSharedUsers.entrySet()) {
                SharedUserSetting current = mSharedUsers.get(expected.getKey());
                if (current == null || !expected.getKey().equals(current.name)
                        || current.userId != expected.getValue()) {
                    return false;
                }
            }
        }
        return true;
    }

    public void scanPackage(String packageName) {
        synchronized (mAppIdRegistryLock) {
            synchronized (mPackages) {
                updatePackageLP(BEnvironment.getAppDir(packageName));
            }
        }
    }

    private void updatePackageLP(File app) {
        String packageName = app.getName();
        Parcel packageSettingsIn = Parcel.obtain();
        File packageConf = BEnvironment.getPackageConf(packageName);
        AppIdRegistrySnapshot<SharedUserSetting> registrySnapshot = null;
        try {
            byte[] bPackageSettingsBytes = BzFileUtils.toByteArray(packageConf);

            packageSettingsIn.unmarshall(bPackageSettingsBytes, 0, bPackageSettingsBytes.length);
            packageSettingsIn.setDataPosition(0);

            BPackageSettings bPackageSettings = new BPackageSettings(packageSettingsIn);
            bPackageSettings.setRestoreInstallId(
                    BPackageSettings.readOptionalRestoreInstallIdTrailer(packageSettingsIn));
            if (!bPackageSettings.installOption.isFlag(InstallOption.FLAG_SYSTEM)
                    && !PackageCodePathValidator.areUsableCodeFiles(
                    bPackageSettings.pkg.baseCodePath,
                    bPackageSettings.pkg.applicationInfo == null ? null
                            : bPackageSettings.pkg.applicationInfo.splitSourceDirs)) {
                throw new IOException("Package code files are missing or unsafe: " + packageName);
            }
            bPackageSettings.pkg.mExtras = bPackageSettings;
            if (bPackageSettings.installOption.isFlag(InstallOption.FLAG_SYSTEM)) {
                PackageInfo packageInfo = BlackBoxCore.getPackageManager().getPackageInfo(packageName, PackageManager.GET_META_DATA);
                String currPackageSourcePath = packageInfo.applicationInfo.sourceDir;
                if (!currPackageSourcePath.equals(bPackageSettings.pkg.baseCodePath)) {
                    
                    BProcessManagerService.get().killAllByPackageName(bPackageSettings.pkg.packageName);
                    registrySnapshot = snapshotAppIdRegistryLPw();
                    BPackageSettings newPkg = reInstallBySystem(packageInfo, bPackageSettings.installOption);
                    bPackageSettings.pkg = newPkg.pkg;
                }
            } else {
                bPackageSettings.pkg.applicationInfo = PackageManagerCompat.generateApplicationInfo(bPackageSettings.pkg, 0, BPackageUserState.create(), 0);
            }
            if (!bPackageSettings.save()) {
                throw new RuntimeException("Could not persist reinstalled system package settings: " + packageName);
            }
            mPackages.put(bPackageSettings.pkg.packageName, bPackageSettings);
            registrySnapshot = null;
            Slog.d(TAG, "loaded Package: " + packageName);
        } catch (Throwable e) {
            Slog.w(TAG, "Failed loading package: " + packageName + "; preserving package files", e);
        } finally {
            if (registrySnapshot != null) {
                try {
                    if (!restoreAppIdRegistryLPw(registrySnapshot)) {
                        Slog.e(TAG, "AppId registry rollback was not fully persisted for system package: "
                                + packageName);
                    }
                } catch (Throwable rollbackError) {
                    Slog.w(TAG, "Could not roll back AppId registry after failed system package reinstall: "
                            + packageName, rollbackError);
                }
            }
            packageSettingsIn.recycle();
        }
    }

    private BPackageSettings reInstallBySystem(PackageInfo systemPackageInfo, InstallOption option) throws Exception {
        Slog.d(TAG, "reInstallBySystem: " + systemPackageInfo.packageName);
        PackageParser.Package aPackage = parserApk(systemPackageInfo.applicationInfo.sourceDir);
        if (aPackage == null) {
            throw new RuntimeException("parser apk error.");
        }
        aPackage.applicationInfo = BlackBoxCore.getPackageManager().getPackageInfo(aPackage.packageName, 0).applicationInfo;
        return getPackageLPw(aPackage.packageName, aPackage, option);
    }

    public void removePackage(String packageName) {
        mPackages.remove(packageName);
    }

    private PackageParser.Package parserApk(String file) {
        try {
            PackageParser parser = PackageParserCompat.createParser(new File(file));
            PackageParser.Package aPackage = PackageParserCompat.parsePackage(parser, new File(file), 0);
            PackageParserCompat.collectCertificates(parser, aPackage, 0);
            return aPackage;
        } catch (Throwable t) {
            t.printStackTrace();
        }
        return null;
    }
}
