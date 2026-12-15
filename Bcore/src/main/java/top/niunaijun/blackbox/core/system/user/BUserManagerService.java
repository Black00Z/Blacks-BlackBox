package top.niunaijun.blackbox.core.system.user;

import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

import androidx.core.util.AtomicFile;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.BProcessManagerService;
import top.niunaijun.blackbox.core.system.ISystemService;
import top.niunaijun.blackbox.core.system.am.BActivityManagerService;
import top.niunaijun.blackbox.core.system.am.BJobManagerService;
import top.niunaijun.blackbox.core.system.accounts.BAccountManagerService;
import top.niunaijun.blackbox.core.system.pm.BPackageManagerService;
import top.niunaijun.blackbox.utils.CloseUtils;
import top.niunaijun.blackbox.utils.BzFileUtils;


public class BUserManagerService extends IBUserManagerService.Stub implements ISystemService {
    private static final String TAG = "BUserManagerService";
    private static BUserManagerService sService = new BUserManagerService();
    public final HashMap<Integer, BUserInfo> mUsers = new HashMap<>();
    public final Object mUserLock = new Object();
    private final Set<Integer> mDeletingUsers = new HashSet<>();
    private boolean mUserInfoLoaded;
    private final UserDeletionJournal mDeletionJournal = new UserDeletionJournal(
            new UserDeletionJournal.AtomicFileStore(BEnvironment.getUserDeletionJournalFile()));

    public static BUserManagerService get() {
        return sService;
    }

    @Override
    public void systemReady() {
        scanUserL();
        try {
            mDeletionJournal.load();
        } catch (IOException error) {
            Log.e(TAG, "Could not load user deletion journal; user access remains fail-closed", error);
            throw new IllegalStateException("Could not load user deletion journal", error);
        }
    }

    @Override
    public BUserInfo getUserInfo(int userId) {
        synchronized (mUserLock) {
            if (!mUserInfoLoaded || !mDeletionJournal.isLoaded()
                    || mDeletionJournal.contains(userId)) {
                return null;
            }
            return mUsers.get(userId);
        }
    }

    @Override
    public boolean exists(int userId) {
        synchronized (mUserLock) {
            return mUserInfoLoaded && mDeletionJournal.isLoaded()
                    && !mDeletingUsers.contains(userId)
                    && !mDeletionJournal.contains(userId)
                    && mUsers.get(userId) != null;
        }
    }

    @Override
    public BUserInfo createUser(int userId) throws RemoteException {
        if (userId < 0) {
            throw new IllegalArgumentException("A real user ID must be non-negative: " + userId);
        }
        synchronized (mUserLock) {
            requireUserInfoLoaded();
            requireDeletionJournalLoaded();
            if (mDeletingUsers.contains(userId) || mDeletionJournal.contains(userId)) {
                throw new IllegalStateException("User is pending deletion: " + userId);
            }
            if (exists(userId)) {
                return getUserInfo(userId);
            }
            return createUserLocked(userId);
        }
    }

    @Override
    public List<BUserInfo> getUsers() {
        synchronized (mUserLock) {
            ArrayList<BUserInfo> bUsers = new ArrayList<>();
            if (!mUserInfoLoaded || !mDeletionJournal.isLoaded()) {
                return bUsers;
            }
            for (BUserInfo value : mUsers.values()) {
                if (value.id >= 0 && !mDeletingUsers.contains(value.id)
                        && !mDeletionJournal.contains(value.id)) {
                    bUsers.add(value);
                }
            }
            return bUsers;
        }
    }

    public List<BUserInfo> getAllUsers() {
        synchronized (mUserLock) {
            ArrayList<BUserInfo> users = new ArrayList<>();
            if (!mUserInfoLoaded || !mDeletionJournal.isLoaded()) {
                return users;
            }
            for (BUserInfo user : mUsers.values()) {
                if (!mDeletingUsers.contains(user.id) && !mDeletionJournal.contains(user.id)) {
                    users.add(user);
                }
            }
            return users;
        }
    }

    @Override
    public void deleteUser(int userId) throws RemoteException {
        if (userId < 0) {
            throw new IllegalArgumentException("A real user ID must be non-negative: " + userId);
        }
        synchronized (mUserLock) {
            requireUserInfoLoaded();
            requireDeletionJournalLoaded();
            if (!mUsers.containsKey(userId) && !mDeletionJournal.contains(userId)) {
                return;
            }
            if (!mDeletingUsers.add(userId)) {
                throw new IllegalStateException("User deletion is already in progress: " + userId);
            }
            try {
                mDeletionJournal.begin(userId);
            } catch (IOException | RuntimeException error) {
                mDeletingUsers.remove(userId);
                throw new IllegalStateException("Could not persist user deletion for " + userId, error);
            }
        }
        try {
            BActivityManagerService.get().removeUserSpace(userId);
            BJobManagerService.get().cancelUserJobs(userId);
            BProcessManagerService.get().killAllByUserId(userId);
            BPackageManagerService.get().deleteUser(userId);
            BAccountManagerService.get().removeUser(userId);
            deleteUserRootOrThrow(BEnvironment.getVirtualRoot(), BEnvironment.getUserDir(userId));
            deleteUserRootOrThrow(BEnvironment.getVirtualRoot(), BEnvironment.getDeUserDir(userId));
            deleteUserRootOrThrow(BEnvironment.getExternalVirtualRoot(),
                    BEnvironment.getExternalUserDir(userId));

            synchronized (mUserLock) {
                BUserInfo removedUser = mUsers.remove(userId);
                if (!saveUserInfoLocked()) {
                    if (removedUser != null) {
                        mUsers.put(userId, removedUser);
                    }
                    throw new IllegalStateException("Could not persist deleted user " + userId);
                }
            }
            try {
                mDeletionJournal.complete(userId);
            } catch (IOException | RuntimeException error) {
                throw new IllegalStateException("Could not complete user deletion journal for "
                        + userId, error);
            }
        } finally {
            synchronized (mUserLock) {
                mDeletingUsers.remove(userId);
            }
        }
    }

    /** Retries every durable tombstone after all system services have loaded their state. */
    public void recoverPendingDeletions() {
        final Set<Integer> pendingUserIds;
        synchronized (mUserLock) {
            if (!mUserInfoLoaded) {
                Log.e(TAG, "Cannot recover user deletions before user info is loaded");
                return;
            }
            if (!mDeletionJournal.isLoaded()) {
                Log.e(TAG, "Cannot recover user deletions before the journal is loaded");
                return;
            }
            pendingUserIds = mDeletionJournal.getPendingUserIds();
        }

        for (int userId : pendingUserIds) {
            try {
                deleteUser(userId);
            } catch (Exception error) {
                Log.e(TAG, "User deletion recovery remains pending for user " + userId, error);
            }
        }
    }

    private BUserInfo createUserLocked(int userId) {
        BUserInfo bUserInfo = new BUserInfo();
        bUserInfo.id = userId;
        bUserInfo.status = BUserStatus.ENABLE;
        mUsers.put(userId, bUserInfo);
        if (!saveUserInfoLocked()) {
            mUsers.remove(userId);
            throw new IllegalStateException("Could not persist new user " + userId);
        }
        return bUserInfo;
    }

    private boolean saveUserInfoLocked() {
        Parcel parcel = Parcel.obtain();
        AtomicFile atomicFile = new AtomicFile(BEnvironment.getUserInfoConf());
        FileOutputStream fileOutputStream = null;
        boolean success = false;
        try {
            ArrayList<BUserInfo> bUsers = new ArrayList<>(mUsers.values());
            parcel.writeTypedList(bUsers);
            fileOutputStream = atomicFile.startWrite();
            BzFileUtils.writeParcelToOutput(parcel, fileOutputStream);
            atomicFile.finishWrite(fileOutputStream);
            fileOutputStream = null;
            success = true;
        } catch (Throwable error) {
            error.printStackTrace();
            if (fileOutputStream != null) {
                try {
                    atomicFile.failWrite(fileOutputStream);
                    fileOutputStream = null;
                } catch (Throwable failError) {
                    error.addSuppressed(failError);
                }
            }
        } finally {
            CloseUtils.close(fileOutputStream);
            parcel.recycle();
        }
        return success;
    }

    private void requireUserInfoLoaded() {
        if (!mUserInfoLoaded) {
            throw new IllegalStateException("User info has not loaded");
        }
    }

    private void requireDeletionJournalLoaded() {
        if (!mDeletionJournal.isLoaded()) {
            throw new IllegalStateException("User deletion journal has not loaded");
        }
    }

    private static void deleteUserRootOrThrow(File trustedRoot, File root) {
        try {
            if (!BzFileUtils.isContainedWithoutSymlinks(trustedRoot, root)) {
                throw new IOException("User data path escapes its trusted root or contains a symlink: "
                        + root);
            }
            BzFileUtils.deleteDir(root);
            if (BzFileUtils.existsOrIsSymlink(root)
                    || !BzFileUtils.isContainedWithoutSymlinks(trustedRoot, root)) {
                throw new IOException("User data still exists after cleanup: " + root);
            }
        } catch (IOException error) {
            throw new IllegalStateException("Could not clean user data: " + root, error);
        }
    }

    private void scanUserL() {
        synchronized (mUserLock) {
            mUserInfoLoaded = false;
            List<BUserInfo> loadUsers;
            try {
                loadUsers = UserInfoFile.read(BEnvironment.getUserInfoConf(), bytes -> {
                    Parcel parcel = Parcel.obtain();
                    try {
                        parcel.unmarshall(bytes, 0, bytes.length);
                        parcel.setDataPosition(0);
                        ArrayList<BUserInfo> decodedUsers =
                                parcel.createTypedArrayList(BUserInfo.CREATOR);
                        if (decodedUsers == null) {
                            throw new IOException("User info parcel did not contain a user list");
                        }
                        if (parcel.dataAvail() != 0) {
                            throw new IOException("User info parcel contains trailing data");
                        }
                        for (BUserInfo decodedUser : decodedUsers) {
                            if (decodedUser == null) {
                                throw new IOException("User info parcel contains a null user");
                            }
                        }
                        return decodedUsers;
                    } finally {
                        parcel.recycle();
                    }
                });
            } catch (IOException error) {
                Log.e(TAG, "Could not load user info; user deletion recovery is disabled", error);
                throw new IllegalStateException("Could not load user info", error);
            }

            mUsers.clear();
            boolean removedInvalidUsers = false;
            for (BUserInfo loadUser : loadUsers) {
                if (loadUser.id < 0) {
                    removedInvalidUsers = true;
                    continue;
                }
                mUsers.put(loadUser.id, loadUser);
            }
            mUserInfoLoaded = true;
            if (removedInvalidUsers && !saveUserInfoLocked()) {
                Log.w(TAG, "Could not persist removal of invalid user IDs");
            }
        }
    }
}
