package top.niunaijun.blackbox.core.system.pm;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageParser;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;
import android.provider.OpenableColumns;
import android.util.AtomicFile;
import android.text.TextUtils;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.GmsCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.BProcessManagerService;
import top.niunaijun.blackbox.core.system.ISystemService;
import top.niunaijun.blackbox.core.system.ProcessRecord;
import top.niunaijun.blackbox.core.system.notification.BNotificationManagerService;
import top.niunaijun.blackbox.core.system.user.BUserHandle;
import top.niunaijun.blackbox.core.system.user.BUserInfo;
import top.niunaijun.blackbox.core.system.user.BUserManagerService;
import top.niunaijun.blackbox.entity.pm.InstallOption;
import top.niunaijun.blackbox.entity.pm.InstallResult;
import top.niunaijun.blackbox.entity.pm.InstalledPackage;
import top.niunaijun.blackbox.utils.AbiUtils;
import top.niunaijun.blackbox.utils.BzFileUtils;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.PackageParserCompat;


import static android.content.pm.PackageManager.MATCH_DIRECT_BOOT_UNAWARE;



public class BPackageManagerService extends IBPackageManagerService.Stub implements ISystemService {
    public static final String TAG = "BPackageManagerService";
    public static BPackageManagerService sService = new BPackageManagerService();
    private final Settings mSettings = new Settings();
    private final ComponentResolver mComponentResolver;
    private final PackageEnabledSettings mEnabledSettings = new PackageEnabledSettings();
    private final UninstallTransactionManager mUninstallTransactions =
            new UninstallTransactionManager(
                    new UninstallTransactionManager.DefaultFileOperations(),
                    new UninstallTransactionManager.FileJournalStore(BEnvironment.getUninstallJournalDir()),
                    this::validateUninstallJournal);
    private static final BUserManagerService sUserManager = BUserManagerService.get();
    private final List<PackageMonitor> mPackageMonitors = new ArrayList<>();
    private boolean mInstallRecoveryComplete;

    final Map<String, BPackageSettings> mPackages = mSettings.mPackages;
    final Object mInstallLock = new Object();

    public static BPackageManagerService get() {
        return sService;
    }

    public BPackageManagerService() {
        mComponentResolver = new ComponentResolver();
        IntentFilter filter = new IntentFilter();
        filter.addAction("android.intent.action.PACKAGE_ADDED");
        filter.addAction("android.intent.action.PACKAGE_REMOVED");
        filter.addDataScheme("package");
        BlackBoxCore.getContext()
                .registerReceiver(mPackageChangedHandler, filter);
    }

    private final BroadcastReceiver mPackageChangedHandler = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (!TextUtils.isEmpty(action)) {
                if ("android.intent.action.PACKAGE_ADDED".equals(action) || "android.intent.action.PACKAGE_REMOVED".equals(action)) {
                    synchronized (mInstallLock) {
                        recoverUninstallTransactions();
                        recoverInterruptedPackageInstalls();
                        mSettings.scanPackage();
                        recoverPendingEnabledStateTransaction();
                    }
                }
            }
        }
    };

    @Override
    public ApplicationInfo getApplicationInfo(String packageName, int flags, int userId) {
        if (!isValidUserId(userId)) return null;
        if (Objects.equals(packageName, BlackBoxCore.getHostPkg())) {
            try {
                return BlackBoxCore.getPackageManager().getApplicationInfo(packageName, flags);
            } catch (PackageManager.NameNotFoundException e) {
                e.printStackTrace();
            }
            return null;
        }
        flags = updateFlags(flags, userId);
        
        synchronized (mPackages) {
            
            BPackageSettings ps = mPackages.get(packageName);
            if (ps != null) {
                BPackage p = ps.pkg;
                return PackageManagerCompat.generateApplicationInfo(p, flags, ps.readUserState(userId), userId);
            }
        }
        return null;
    }

    @Override
    public void setApplicationEnabledSetting(String packageName, int newState, int flags, int userId) {
        synchronized (mInstallLock) {
            validateEnabledState(newState, userId, false);
            requireInstalledPackage(packageName, userId);
            int oldState = mEnabledSettings.getApplicationState(packageName, userId);
            if (!mEnabledSettings.setApplicationState(packageName, newState, userId)) {
                throw new IllegalStateException("Could not persist enabled state for " + packageName);
            }
            killPackageIfRequired(packageName, oldState, newState, flags, userId);
        }
    }

    @Override
    public int getApplicationEnabledSetting(String packageName, int userId) {
        validateEnabledState(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, userId, false);
        requireInstalledPackage(packageName, userId);
        return mEnabledSettings.getApplicationState(packageName, userId);
    }

    @Override
    public void setComponentEnabledSetting(ComponentName componentName, int newState, int flags, int userId) {
        synchronized (mInstallLock) {
            validateEnabledState(newState, userId, true);
            if (componentName == null) {
                throw new IllegalArgumentException("Component name is required");
            }
            requireInstalledPackage(componentName.getPackageName(), userId);
            synchronized (mPackages) {
                if (!componentExists(componentName)) {
                    throw new IllegalArgumentException("Unknown component " + componentName);
                }
            }
            int oldState = mEnabledSettings.getComponentState(componentName, userId);
            if (!mEnabledSettings.setComponentState(componentName, newState, userId)) {
                throw new IllegalStateException("Could not persist enabled state for " + componentName);
            }
            killPackageIfRequired(componentName.getPackageName(), oldState, newState, flags, userId);
        }
    }

    @Override
    public int getComponentEnabledSetting(ComponentName componentName, int userId) {
        validateEnabledState(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, userId, true);
        if (componentName == null) {
            throw new IllegalArgumentException("Component name is required");
        }
        requireInstalledPackage(componentName.getPackageName(), userId);
        synchronized (mPackages) {
            if (!componentExists(componentName)) {
                throw new IllegalArgumentException("Unknown component " + componentName);
            }
        }
        return mEnabledSettings.getComponentState(componentName, userId);
    }

    private void validateEnabledState(int newState, int userId, boolean componentState) {
        if (!PackageEnabledSettings.isValidState(newState)
                || (componentState
                && newState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED)) {
            throw new IllegalArgumentException("Invalid enabled state: " + newState);
        }
        if (userId == BUserHandle.USER_ALL || !isValidUserId(userId)) {
            throw new IllegalArgumentException("Invalid user id: " + userId);
        }
    }

    private void killPackageIfRequired(String packageName, int oldState, int newState,
                                       int flags, int userId) {
        if (oldState != newState && (flags & PackageManager.DONT_KILL_APP) == 0) {
            BProcessManagerService.get().killPackageAsUser(packageName, userId);
        }
    }

    private void requireInstalledPackage(String packageName, int userId) {
        if (TextUtils.isEmpty(packageName) || !isInstalled(packageName, userId)) {
            throw new IllegalArgumentException("Package is not installed for user " + userId
                    + ": " + packageName);
        }
    }

    private boolean componentExists(ComponentName componentName) {
        return mComponentResolver.getActivity(componentName) != null
                || mComponentResolver.getReceiver(componentName) != null
                || mComponentResolver.getService(componentName) != null
                || mComponentResolver.getProvider(componentName) != null;
    }

    int getApplicationEnabledStateOverride(String packageName, int userId) {
        return mEnabledSettings.getApplicationState(packageName, userId);
    }

    int getComponentEnabledStateOverride(ComponentName componentName, int userId) {
        return mEnabledSettings.getComponentState(componentName, userId);
    }

    @Override
    public ResolveInfo resolveService(Intent intent, int flags, String resolvedType, int userId) {
        if (!isValidUserId(userId)) return null;
        List<ResolveInfo> query = queryIntentServicesInternal(
                intent, resolvedType, flags, userId);
        if (query != null) {
            if (query.size() >= 1) {
                
                
                return query.get(0);
            }
        }
        ResolveInfo samsungHealthFallback = resolveSamsungHealthServiceFallback(intent, flags, userId);
        if (samsungHealthFallback != null) {
            return samsungHealthFallback;
        }
        return null;
    }

    private ResolveInfo resolveSamsungHealthServiceFallback(Intent intent, int flags, int userId) {
        if (intent == null || intent.getComponent() != null) {
            return null;
        }
        String packageName = intent.getPackage();
        String action = intent.getAction();
        if (!TextUtils.equals("com.sec.android.app.shealth", packageName)) {
            return null;
        }
        if (!TextUtils.equals("com.samsung.android.sdk.healthdata.IHealthDataStore", action)
                && !TextUtils.equals("com.samsung.android.sdk.healthdata.IPrivilegedHealth", action)) {
            return null;
        }
        ComponentName component = new ComponentName(
                "com.sec.android.app.shealth",
                "com.samsung.android.service.health.HealthService"
        );
        ServiceInfo serviceInfo = getServiceInfo(component, flags, userId);
        if (!PackageManagerCompat.isComponentEnabledForQuery(
                serviceInfo, component, flags, userId)) {
            return null;
        }
        ResolveInfo resolveInfo = new ResolveInfo();
        resolveInfo.serviceInfo = serviceInfo;
        return resolveInfo;
    }

    private List<ResolveInfo> queryIntentServicesInternal(Intent intent, String resolvedType, int flags, int userId) {
        ComponentName comp = intent.getComponent();
        if (comp == null) {
            if (intent.getSelector() != null) {
                intent = intent.getSelector();
                comp = intent.getComponent();
            }
        }
        if (comp != null) {
            final List<ResolveInfo> list = new ArrayList<>(1);
            final ServiceInfo si = getServiceInfo(comp, flags, userId);
            if (PackageManagerCompat.isComponentEnabledForQuery(si, comp, flags, userId)) {
                
                
                
                
                final ResolveInfo ri = new ResolveInfo();
                ri.serviceInfo = si;
                list.add(ri);
            }
            return list;
        }

        
        synchronized (mPackages) {
            String pkgName = intent.getPackage();
            if (pkgName != null) {
                BPackageSettings bPackageSettings = mPackages.get(pkgName);
                if (bPackageSettings != null) {
                    final BPackage pkg = bPackageSettings.pkg;
                    return mComponentResolver.queryServices(intent, resolvedType, flags, pkg.services,
                            userId);
                }
            } else {
               return mComponentResolver.queryServices(intent, resolvedType, flags, userId);
            }
            return Collections.emptyList();
        }
    }

    @Override
    public ResolveInfo resolveActivity(Intent intent, int flags, String resolvedType, int userId) {
        if (!isValidUserId(userId)) return null;
        List<ResolveInfo> resolves = queryIntentActivities(intent, resolvedType, flags, userId);
        return chooseBestActivity(intent, resolvedType, flags, resolves);
    }

    @Override
    public ProviderInfo resolveContentProvider(String authority, int flags, int userId) {
        if (!isValidUserId(userId)) return null;
        return mComponentResolver.queryProvider(authority, flags, userId);
    }

    @Override
    public ResolveInfo resolveIntent(Intent intent, String resolvedType, int flags, int userId) {
        if (!isValidUserId(userId)) return null;
        List<ResolveInfo> resolves = queryIntentActivities(intent, resolvedType, flags, userId);
        return chooseBestActivity(intent, resolvedType, flags, resolves);
    }

    private ResolveInfo chooseBestActivity(Intent intent, String resolvedType,
                                           int flags, List<ResolveInfo> query) {
        if (query != null) {
            final int N = query.size();
            if (N == 1) {
                return query.get(0);
            } else if (N > 1) {
                
                
                ResolveInfo r0 = query.get(0);
                ResolveInfo r1 = query.get(1);
                
                
                if (r0.priority != r1.priority
                        || r0.preferredOrder != r1.preferredOrder
                        || r0.isDefault != r1.isDefault) {
                    return query.get(0);
                }
            }
        }
        return null;
    }

    private List<ResolveInfo> queryIntentActivities(Intent intent,
                                                    String resolvedType, int flags, int userId) {
        ComponentName comp = intent.getComponent();
        if (comp == null) {
            if (intent.getSelector() != null) {
                intent = intent.getSelector();
                comp = intent.getComponent();
            }
        }

        if (comp != null) {
            final List<ResolveInfo> list = new ArrayList<>(1);
            final ActivityInfo ai = getActivity(comp, flags, userId);
            if (PackageManagerCompat.isComponentEnabledForQuery(ai, comp, flags, userId)) {
                
                
                
                
                final ResolveInfo ri = new ResolveInfo();
                ri.activityInfo = ai;
                list.add(ri);
            }
            return list;
        }

        
        synchronized (mPackages) {
            return mComponentResolver.queryActivities(intent, resolvedType, flags, userId);
        }
    }

    @Override
    public List<ResolveInfo> queryIntentServices(
            Intent intent, int flags, int userId) {
        if (!isValidUserId(userId)) {
            return Collections.emptyList();
        }
        final String resolvedType = intent.resolveTypeIfNeeded(BlackBoxCore.getContext().getContentResolver());
        return this.queryIntentServicesInternal(intent, resolvedType, flags, userId);
    }

    private ActivityInfo getActivity(ComponentName component, int flags,
                                     int userId) {
        flags = updateFlags(flags, userId);
        synchronized (mPackages) {
            BPackage.Activity a = mComponentResolver.getActivity(component);

            if (a != null) {
                BPackageSettings ps = mSettings.mPackages.get(component.getPackageName());
                if (ps == null) return null;
                return PackageManagerCompat.generateActivityInfo(a, flags, ps.readUserState(userId), userId);
            }
        }
        return null;
    }

    @Override
    public PackageInfo getPackageInfo(String packageName, int flags, int userId) {
        if (!isValidUserId(userId)) return null;
        if (Objects.equals(packageName, BlackBoxCore.getHostPkg())) {
            try {
                return BlackBoxCore.getPackageManager().getPackageInfo(packageName, flags);
            } catch (PackageManager.NameNotFoundException e) {
                e.printStackTrace();
            }
            return null;
        }

        flags = updateFlags(flags, userId);
        BPackageSettings ps = null;
        
        synchronized (mPackages) {
            
            ps = mPackages.get(packageName);
        }
        if (ps != null) {
            return PackageManagerCompat.generatePackageInfo(ps, flags, ps.readUserState(userId), userId);
        }
        return null;
    }

    @Override
    public ServiceInfo getServiceInfo(ComponentName component, int flags, int userId) {
        if (!isValidUserId(userId)) return null;
        synchronized (mPackages) {
            BPackage.Service s = mComponentResolver.getService(component);
            if (s != null) {
                BPackageSettings ps = mPackages.get(component.getPackageName());
                if (ps == null) return null;
                return PackageManagerCompat.generateServiceInfo(
                        s, flags, ps.readUserState(userId), userId);
            }
        }
        return null;
    }

    @Override
    public ActivityInfo getReceiverInfo(ComponentName component, int flags, int userId) {
        if (!isValidUserId(userId)) return null;
        synchronized (mPackages) {
            BPackage.Activity a = mComponentResolver.getReceiver(component);
            if (a != null) {
                BPackageSettings ps = mPackages.get(component.getPackageName());
                if (ps == null) return null;
                return PackageManagerCompat.generateActivityInfo(
                        a, flags, ps.readUserState(userId), userId);
            }
        }
        return null;
    }

    @Override
    public ActivityInfo getActivityInfo(ComponentName component, int flags, int userId) {
        if (!isValidUserId(userId)) return null;
        synchronized (mPackages) {
            BPackage.Activity a = mComponentResolver.getActivity(component);

            if (a != null) {
                BPackageSettings ps = mPackages.get(component.getPackageName());
                if (ps == null) return null;
                return PackageManagerCompat.generateActivityInfo(
                        a, flags, ps.readUserState(userId), userId);
            }
        }
        return null;
    }

    @Override
    public ProviderInfo getProviderInfo(ComponentName component, int flags, int userId) {
        if (!isValidUserId(userId)) return null;
        synchronized (mPackages) {
            BPackage.Provider p = mComponentResolver.getProvider(component);
            if (p != null) {
                BPackageSettings ps = mPackages.get(component.getPackageName());
                if (ps == null) return null;
                return PackageManagerCompat.generateProviderInfo(
                        p, flags, ps.readUserState(userId), userId);
            }
        }
        return null;
    }

    @Override
    public List<ApplicationInfo> getInstalledApplications(int flags, int userId) {
        return getInstalledApplicationsListInternal(flags, userId, Binder.getCallingUid());
    }

    @Override
    public List<PackageInfo> getInstalledPackages(int flags, int userId) {
        final int callingUid = Binder.getCallingUid();



        if (!isValidUserId(userId)) return Collections.emptyList();

        
        synchronized (mPackages) {
            ArrayList<PackageInfo> list;
            list = new ArrayList<>(mPackages.size());
            for (BPackageSettings ps : mPackages.values()) {






                PackageInfo pi = getPackageInfo(ps.pkg.packageName, flags, userId);
                if (pi != null) {
                    list.add(pi);
                }
            }
            return new ArrayList<>(list);
        }
    }

    private List<ApplicationInfo> getInstalledApplicationsListInternal(int flags, int userId,
                                                                       int callingUid) {
        if (!isValidUserId(userId)) return Collections.emptyList();

        
        synchronized (mPackages) {
            ArrayList<ApplicationInfo> list;
            list = new ArrayList<>(mPackages.size());
            Collection<BPackageSettings> packageSettings = mPackages.values();
            for (BPackageSettings ps : packageSettings) {








                ApplicationInfo ai = PackageManagerCompat.generateApplicationInfo(ps.pkg, flags,
                        ps.readUserState(userId), userId);
                if (ai != null) {
                    list.add(ai);
                }
            }
            return list;
        }
    }

    @Override
    public List<ResolveInfo> queryIntentActivities(Intent intent, int flags, String resolvedType, int userId) throws RemoteException {
        if (!isValidUserId(userId)) return Collections.emptyList();
        final String pkgName = intent.getPackage();
        ComponentName comp = intent.getComponent();
        if (comp == null) {
            if (intent.getSelector() != null) {
                intent = intent.getSelector();
                comp = intent.getComponent();
            }
        }

        if (comp != null) {
            final List<ResolveInfo> list = new ArrayList<>(1);
            final ActivityInfo ai = getActivityInfo(comp, flags, userId);
            if (PackageManagerCompat.isComponentEnabledForQuery(ai, comp, flags, userId)) {
                
                
                
                
                final ResolveInfo ri = new ResolveInfo();
                ri.activityInfo = ai;
                list.add(ri);
            }
            return list;
        }

        
        List<ResolveInfo> result;
        synchronized (mPackages) {
            if (pkgName != null) {
                BPackageSettings bPackageSettings = mPackages.get(pkgName);
                result = null;
                if (bPackageSettings != null) {
                    final BPackage pkg = bPackageSettings.pkg;

                    result = mComponentResolver.queryActivities(
                            intent, resolvedType, flags, pkg.activities, userId);
                }
                if (result == null || result.size() == 0) {
                    
                    
                    if (result == null) {
                        result = new ArrayList<>();
                    }
                }
                return result;
            }
            return mComponentResolver.queryActivities(intent, resolvedType, flags, userId);
        }
    }

    @Override
    public List<ResolveInfo> queryBroadcastReceivers(Intent intent, int flags, String resolvedType, int userId) throws RemoteException {
        if (!isValidUserId(userId)) return Collections.emptyList();

        ComponentName comp = intent.getComponent();
        if (comp == null) {
            if (intent.getSelector() != null) {
                intent = intent.getSelector();
                comp = intent.getComponent();
            }
        }
        if (comp != null) {
            final List<ResolveInfo> list = new ArrayList<>(1);
            final ActivityInfo ai = getReceiverInfo(comp, flags, userId);
            if (PackageManagerCompat.isComponentEnabledForQuery(ai, comp, flags, userId)) {
                
                
                
                
                ResolveInfo ri = new ResolveInfo();
                ri.activityInfo = ai;
                list.add(ri);
            }
            return list;
        }

        
        synchronized (mPackages) {
            String pkgName = intent.getPackage();
            BPackageSettings bPackageSettings = mPackages.get(pkgName);
            if (bPackageSettings != null) {
                final BPackage pkg = bPackageSettings.pkg;
                return mComponentResolver.queryReceivers(
                        intent, resolvedType, flags, pkg.receivers, userId);
            } else {
                return mComponentResolver.queryReceivers(intent, resolvedType, flags, userId);
            }
        }
    }

    @Override
    public List<ProviderInfo> queryContentProviders(String processName, int uid, int flags, int userId) throws RemoteException {
        if (!isValidUserId(userId)) return Collections.emptyList();

        List<ProviderInfo> providers = new ArrayList<>();
        if (TextUtils.isEmpty(processName))
            return providers;
        providers.addAll(mComponentResolver.queryProviders(processName, null, flags, userId));
        return providers;
    }

    @Override
    public InstallResult installPackageAsUser(String file, InstallOption option, int userId) {
        synchronized (mInstallLock) {
            synchronized (mSettings.mAppIdRegistryLock) {
                return installPackageAsUserLocked(file, option, userId, null);
            }
        }
    }

    @Override
    public InstallResult installPackageForRestore(String file, InstallOption option, int userId,
                                                  String restoreInstallId) {
        if (!BPackageSettings.isValidRestoreInstallId(restoreInstallId)) {
            return new InstallResult().installError("Invalid restore install UUID.");
        }
        synchronized (mInstallLock) {
            synchronized (mSettings.mAppIdRegistryLock) {
                return installPackageAsUserLocked(file, option, userId, restoreInstallId);
            }
        }
    }

    @Override
    public void uninstallPackageAsUser(String packageName, int userId) throws RemoteException {
        if (userId < 0) {
            return;
        }
        synchronized (mInstallLock) {
            recoverUninstallTransactions(packageName);
            synchronized (mPackages) {
                if (!uninstallPackageAsUserLocked(packageName, userId, false)) {
                    throw new IllegalStateException("Could not uninstall " + packageName
                            + " for user " + userId);
                }
            }
        }
    }

    private boolean uninstallPackageAsUserLocked(String packageName, int userId,
                                                   boolean allowDeletingUser) {
        BPackageSettings ps = mPackages.get(packageName);
        if (ps == null) {
            return true;
        }
        boolean installed = allowDeletingUser
                ? ps.getInstalled(userId)
                : isInstalled(packageName, userId);
        if (!installed) {
            return true;
        }

        BPackageUserState allUsersState = ps.userState.get(BUserHandle.USER_ALL);
        boolean installedForAllUsers = allUsersState != null && allUsersState.installed;
        boolean removeApp = !installedForAllUsers;
        for (Integer installedUserId : ps.getUserIds()) {
            if (installedUserId >= 0 && installedUserId != userId
                    && ps.getInstalled(installedUserId)) {
                removeApp = false;
                break;
            }
        }

        BProcessManagerService.get().killPackageAsUser(packageName, userId);
        List<Integer> trackedUsers = ps.getUserIds();
        List<UninstallTransactionManager.PathSpec> paths = userUninstallPaths(
                packageName, userId, removeApp);
        UninstallTransactionManager.Journal journal;
        try {
            journal = mUninstallTransactions.prepare(packageName,
                    UninstallTransactionManager.Kind.USER, userId, removeApp,
                    installedForAllUsers && !removeApp, trackedUsers, paths);
            journal = mUninstallTransactions.stage(journal);
        } catch (IOException error) {
            throw uninstallFailure("Could not stage uninstall data", packageName, userId, error);
        }

        if (removeApp) {
            try {
                journal = mUninstallTransactions.markCommitting(journal);
            } catch (IOException error) {
                rollbackUninstallBeforeCommit(journal, error, packageName, userId);
            }
            try {
                journal = mUninstallTransactions.markCommitted(journal);
            } catch (IOException error) {
                try {
                    recoverUninstallTransactions(packageName);
                } catch (RuntimeException recoveryError) {
                    error.addSuppressed(recoveryError);
                }
                throw uninstallFailure("Could not durably commit final-user uninstall; recovery is required",
                        packageName, userId, error);
            }
            finishCommittedUninstall(journal, packageName, true, userId);
            return true;
        }

        BPackageUserState oldState = ps.userState.get(userId);
        BPackageUserState oldStateCopy = oldState == null ? null : new BPackageUserState(oldState);
        try {
            journal = mUninstallTransactions.markCommitting(journal);
        } catch (IOException error) {
            rollbackUninstallBeforeCommit(journal, error, packageName, userId);
        }
        if (installedForAllUsers) {
            ps.setInstalled(false, userId);
            ps.setStopped(true, userId);
        } else {
            ps.removeUser(userId);
        }
        if (!ps.save()) {
            if (oldStateCopy != null) {
                ps.userState.put(userId, oldStateCopy);
            } else {
                ps.removeUser(userId);
            }
            boolean oldSettingsPersisted = ps.save();
            IOException rollbackError = null;
            try {
                mUninstallTransactions.handleSettingsSaveFailure(journal, oldSettingsPersisted);
            } catch (IOException error) {
                rollbackError = error;
            }
            IllegalStateException failure = uninstallFailure(
                    "Could not persist per-user uninstall state; recovery may be required",
                    packageName, userId, null);
            if (!oldSettingsPersisted) {
                failure.addSuppressed(new IOException("Could not persist restored package settings"));
            }
            if (rollbackError != null) {
                failure.addSuppressed(rollbackError);
            }
            throw failure;
        }
        try {
            journal = mUninstallTransactions.markCommitted(journal);
        } catch (IOException error) {
            try {
                recoverUninstallTransactions(packageName);
            } catch (RuntimeException recoveryError) {
                error.addSuppressed(recoveryError);
            }
            throw uninstallFailure("Package settings were saved but uninstall commit needs recovery",
                    packageName, userId, error);
        }
        finishCommittedUninstall(journal, packageName, false, userId);
        return true;
    }

    @Override
    public void uninstallPackage(String packageName) {
        synchronized (mInstallLock) {
            recoverUninstallTransactions(packageName);
            synchronized (mPackages) {
                BPackageSettings ps = mPackages.get(packageName);
                if (ps == null) {
                    return;
                }
                BProcessManagerService.get().killAllByPackageName(packageName);
                List<Integer> userIds = ps.getUserIds();
                List<UninstallTransactionManager.PathSpec> paths = new ArrayList<>();
                for (Integer userId : userIds) {
                    if (userId >= 0) {
                        paths.addAll(userUninstallPaths(packageName, userId, false));
                    }
                }
                paths.add(new UninstallTransactionManager.PathSpec(
                        UninstallTransactionManager.Role.APP, -1,
                        BEnvironment.getAppDir(packageName)));

                UninstallTransactionManager.Journal journal;
                try {
                    journal = mUninstallTransactions.prepare(packageName,
                            UninstallTransactionManager.Kind.FULL, -1, true, false,
                            userIds, paths);
                    journal = mUninstallTransactions.stage(journal);
                } catch (IOException error) {
                    throw uninstallFailure("Could not stage full uninstall", packageName, -1, error);
                }
                try {
                    journal = mUninstallTransactions.markCommitting(journal);
                } catch (IOException error) {
                    rollbackUninstallBeforeCommit(journal, error, packageName, -1);
                }
                try {
                    journal = mUninstallTransactions.markCommitted(journal);
                } catch (IOException error) {
                    try {
                        recoverUninstallTransactions(packageName);
                    } catch (RuntimeException recoveryError) {
                        error.addSuppressed(recoveryError);
                    }
                    throw uninstallFailure("Could not durably commit full uninstall; recovery is required",
                            packageName, -1, error);
                }
                finishCommittedUninstall(journal, packageName, true, -1);
            }
        }
    }

    private List<UninstallTransactionManager.PathSpec> userUninstallPaths(
            String packageName, int userId, boolean includeAppDirectory) {
        List<UninstallTransactionManager.PathSpec> paths = new ArrayList<>();
        paths.add(new UninstallTransactionManager.PathSpec(UninstallTransactionManager.Role.CE,
                userId, BEnvironment.getDataDir(packageName, userId)));
        paths.add(new UninstallTransactionManager.PathSpec(UninstallTransactionManager.Role.DE,
                userId, BEnvironment.getDeDataDir(packageName, userId)));
        paths.add(new UninstallTransactionManager.PathSpec(UninstallTransactionManager.Role.EXTERNAL,
                userId, BEnvironment.getExternalDataDir(packageName, userId)));
        paths.add(new UninstallTransactionManager.PathSpec(UninstallTransactionManager.Role.OBB,
                userId, BEnvironment.getExternalObbDir(packageName, userId)));
        if (includeAppDirectory) {
            paths.add(new UninstallTransactionManager.PathSpec(UninstallTransactionManager.Role.APP,
                    -1, BEnvironment.getAppDir(packageName)));
        }
        return paths;
    }

    private void rollbackUninstallBeforeCommit(UninstallTransactionManager.Journal journal,
                                              IOException cause, String packageName, int userId) {
        try {
            mUninstallTransactions.rollback(journal);
        } catch (IOException rollbackError) {
            cause.addSuppressed(rollbackError);
        }
        throw uninstallFailure("Could not prepare uninstall commit", packageName, userId, cause);
    }

    private IllegalStateException uninstallFailure(String action, String packageName, int userId,
                                                   Throwable cause) {
        String message = action + " for " + packageName
                + (userId >= 0 ? " user " + userId : "");
        return cause == null ? new IllegalStateException(message)
                : new IllegalStateException(message, cause);
    }

    private void finishCommittedUninstall(UninstallTransactionManager.Journal journal,
                                          String packageName, boolean removeApp, int userId) {
        applyCommittedUninstall(journal);
        try {
            mUninstallTransactions.finishAfterCommittedCallback(journal, () -> {
                if (journal.kind == UninstallTransactionManager.Kind.FULL) {
                    for (Integer installedUserId : journal.userIds) {
                        if (installedUserId >= 0) {
                            deletePackageNotifications(packageName, installedUserId);
                        }
                        onPackageUninstalled(packageName, true, installedUserId);
                    }
                } else {
                    onPackageUninstalled(packageName, removeApp, userId);
                }
            });
        } catch (IOException cleanupFailure) {
            throw uninstallFailure("Uninstall committed but quarantine cleanup will be retried",
                    packageName, userId, cleanupFailure);
        }
    }

    private void applyCommittedUninstall(UninstallTransactionManager.Journal journal) {
        String packageName = journal.packageName;
        if (journal.kind == UninstallTransactionManager.Kind.FULL || journal.removeApp) {
            synchronized (mPackages) {
                BPackageSettings packageSettings = mPackages.get(packageName);
                mSettings.removePackage(packageName);
                if (packageSettings != null) {
                    mComponentResolver.removeAllComponents(packageSettings.pkg);
                }
            }
            if (!mEnabledSettings.removePackage(packageName)) {
                throw new IllegalStateException("Uninstall committed but enabled-state cleanup failed for "
                        + packageName);
            }
            for (Integer userId : journal.userIds) {
                if (userId >= 0) {
                    deletePackageNotifications(packageName, userId);
                }
            }
        } else {
            if (!mEnabledSettings.removePackageForUser(packageName, journal.targetUserId)) {
                throw new IllegalStateException("Uninstall committed but enabled-state cleanup failed for "
                        + packageName + " user " + journal.targetUserId);
            }
            deletePackageNotifications(packageName, journal.targetUserId);
        }
    }

    private void recoverUninstallTransactions() {
        try {
            mUninstallTransactions.recover(this::isPersistedUninstallCommitted,
                    this::applyRecoveredUninstall);
        } catch (IOException error) {
            throw new IllegalStateException("Could not recover package uninstall transactions before package scan",
                    error);
        }
    }

    private void recoverUninstallTransactions(String packageName) {
        try {
            mUninstallTransactions.recoverPackage(packageName,
                    this::isPersistedUninstallCommitted, this::applyRecoveredUninstall);
            if (mUninstallTransactions.hasUnresolved(packageName)) {
                throw new IOException("Uninstall transaction remains unresolved for " + packageName);
            }
        } catch (IOException error) {
            throw new IllegalStateException("Could not recover uninstall transaction for "
                    + packageName + "; package operation is blocked", error);
        }
    }

    private void applyRecoveredUninstall(UninstallTransactionManager.Journal journal) {
        applyCommittedUninstall(journal);
        if (journal.kind == UninstallTransactionManager.Kind.FULL) {
            for (Integer userId : journal.userIds) {
                onPackageUninstalled(journal.packageName, true, userId);
            }
        } else {
            onPackageUninstalled(journal.packageName, journal.removeApp, journal.targetUserId);
        }
    }

    private boolean isPersistedUninstallCommitted(UninstallTransactionManager.Journal journal)
            throws IOException {
        File packageConf = BEnvironment.getPackageConf(journal.packageName);
        File packageBackup = new File(packageConf.getPath() + ".bak");
        if ((!packageConf.exists() && !packageBackup.exists())
                || (packageConf.exists() && !isRegularFileWithoutSymlinks(packageConf))
                || (packageBackup.exists() && !isRegularFileWithoutSymlinks(packageBackup))) {
            throw new IOException("Package settings are unavailable or unsafe during uninstall recovery: "
                    + journal.packageName);
        }
        Parcel parcel = Parcel.obtain();
        try {
            byte[] settingsBytes;
            try (InputStream settingsInput = new AtomicFile(packageConf).openRead()) {
                settingsBytes = BzFileUtils.toByteArray(settingsInput);
            }
            if (settingsBytes == null || settingsBytes.length == 0) {
                throw new IOException("Package settings are empty during uninstall recovery: "
                        + journal.packageName);
            }
            parcel.unmarshall(settingsBytes, 0, settingsBytes.length);
            parcel.setDataPosition(0);
            BPackageSettings packageSettings = new BPackageSettings(parcel);
            if (packageSettings.pkg == null
                    || !journal.packageName.equals(packageSettings.pkg.packageName)) {
                throw new IOException("Package settings do not match uninstall journal for "
                        + journal.packageName);
            }
            BPackageUserState persistedState = packageSettings.userState.get(journal.targetUserId);
            if (journal.disableUserState) {
                return persistedState != null && !persistedState.installed && persistedState.stopped;
            }
            return persistedState == null;
        } catch (RuntimeException error) {
            throw new IOException("Could not inspect persisted uninstall state for "
                    + journal.packageName, error);
        } finally {
            parcel.recycle();
        }
    }

    private void validateUninstallJournal(UninstallTransactionManager.Journal journal)
            throws IOException {
        UninstallTransactionManager.validateEntrySchema(journal.journalVersion, journal.kind,
                journal.targetUserId, journal.removeApp, journal.userIds, journal.entries);
        if (!isSafePackageName(journal.packageName)) {
            throw new IOException("Invalid package name in uninstall journal: " + journal.packageName);
        }
        Map<String, File> expected = new HashMap<>();
        if (journal.kind == UninstallTransactionManager.Kind.USER) {
            if (journal.targetUserId < 0 || journal.disableUserState && journal.removeApp) {
                throw new IOException("Invalid per-user uninstall journal for " + journal.packageName);
            }
            addExpectedUserPaths(expected, journal.packageName, journal.targetUserId,
                    journal.journalVersion);
            if (journal.removeApp) {
                expected.put(pathKey(UninstallTransactionManager.Role.APP, -1),
                        BEnvironment.getAppDir(journal.packageName));
            }
        } else {
            if (journal.targetUserId >= 0 || !journal.removeApp || journal.disableUserState) {
                throw new IOException("Invalid full uninstall journal for " + journal.packageName);
            }
            Set<Integer> users = new HashSet<>();
            for (Integer userId : journal.userIds) {
                if (userId >= 0) {
                    if (!users.add(userId)) {
                        throw new IOException("Duplicate user in uninstall journal: " + userId);
                    }
                    addExpectedUserPaths(expected, journal.packageName, userId,
                            journal.journalVersion);
                }
            }
            expected.put(pathKey(UninstallTransactionManager.Role.APP, -1),
                    BEnvironment.getAppDir(journal.packageName));
        }
        Set<Integer> trackedUsers = new HashSet<>();
        for (Integer userId : journal.userIds) {
            if (userId < BUserHandle.USER_ALL || !trackedUsers.add(userId)) {
                throw new IOException("Invalid or duplicate user in uninstall journal: " + userId);
            }
        }

        Set<String> found = new HashSet<>();
        for (UninstallTransactionManager.Entry entry : journal.entries) {
            String key = pathKey(entry.role, entry.userId);
            File source = expected.get(key);
            if (source == null || !found.add(key)) {
                throw new IOException("Unexpected uninstall path in journal for " + journal.packageName);
            }
            File absoluteSource = source.getAbsoluteFile();
            File quarantine = new File(absoluteSource.getParentFile(), ".blackbox-uninstall-"
                    + journal.transactionId + "-" + absoluteSource.getName());
            if (!entry.sourcePath.equals(absoluteSource.getPath())
                    || !entry.quarantinePath.equals(quarantine.getPath())
                    || !absoluteSource.getPath().equals(absoluteSource.getCanonicalPath())
                    || !quarantine.getPath().equals(quarantine.getCanonicalPath())) {
                throw new IOException("Unsafe uninstall journal path for " + journal.packageName);
            }
        }
        if (!found.equals(expected.keySet())) {
            throw new IOException("Incomplete uninstall journal paths for " + journal.packageName);
        }
    }

    private void addExpectedUserPaths(Map<String, File> expected, String packageName, int userId,
                                      int journalVersion) {
        expected.put(pathKey(UninstallTransactionManager.Role.CE, userId),
                BEnvironment.getDataDir(packageName, userId));
        expected.put(pathKey(UninstallTransactionManager.Role.DE, userId),
                BEnvironment.getDeDataDir(packageName, userId));
        expected.put(pathKey(UninstallTransactionManager.Role.EXTERNAL, userId),
                BEnvironment.getExternalDataDir(packageName, userId));
        if (journalVersion >= UninstallTransactionManager.JOURNAL_VERSION) {
            expected.put(pathKey(UninstallTransactionManager.Role.OBB, userId),
                    BEnvironment.getExternalObbDir(packageName, userId));
        }
    }

    private String pathKey(UninstallTransactionManager.Role role, int userId) {
        return role.name() + ":" + userId;
    }

    private boolean isSafePackageName(String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return false;
        }
        for (int i = 0; i < packageName.length(); i++) {
            char value = packageName.charAt(i);
            if (!(value >= 'a' && value <= 'z') && !(value >= 'A' && value <= 'Z')
                    && !(value >= '0' && value <= '9') && value != '.' && value != '_') {
                return false;
            }
        }
        return true;
    }

    @Override
    public void clearPackage(String packageName, int userId) {
        if (userId < 0) {
            return;
        }
        synchronized (mInstallLock) {
            recoverUninstallTransactions(packageName);
            if (!isInstalled(packageName, userId)) {
                return;
            }
            BProcessManagerService.get().killPackageAsUser(packageName, userId);
            BPackageSettings ps = mPackages.get(packageName);
            if (ps == null)
                return;
            int i = BPackageInstallerService.get().clearPackage(ps, userId);
            if (i < 0) {
                Slog.e(TAG, "Could not clear package data for " + packageName + " user " + userId);
                throw new IllegalStateException("Could not clear package data for " + packageName
                        + " user " + userId + " (result=" + i + ")");
            }
        }
    }

    @Override
    public void stopPackage(String packageName, int userId) {
        BProcessManagerService.get().killPackageAsUser(packageName, userId);
    }

    @Override
    public void deleteUser(int userId) throws RemoteException {
        if (userId < 0) {
            return;
        }
        synchronized (mInstallLock) {
            recoverUninstallTransactions();
            synchronized (mPackages) {
                for (BPackageSettings ps : new ArrayList<>(mPackages.values())) {
                    if (!uninstallPackageAsUserLocked(ps.pkg.packageName, userId, true)) {
                        throw new IllegalStateException("Could not remove package " + ps.pkg.packageName
                                + " for deleted user " + userId);
                    }
                    BPackageSettings current = mPackages.get(ps.pkg.packageName);
                    if (current != null && current.userState.containsKey(userId)) {
                        BPackageUserState removedState = current.userState.remove(userId);
                        if (!current.save()) {
                            current.userState.put(userId, removedState);
                            throw new IllegalStateException("Could not clear package state for deleted user "
                                    + userId + " package " + ps.pkg.packageName);
                        }
                    }
                }
                if (!mEnabledSettings.removeUser(userId)) {
                    throw new IllegalStateException("Could not clear enabled states for deleted user "
                            + userId);
                }
            }
        }
    }

    public boolean isPackageBlockedByUninstallTransaction(String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            return true;
        }
        try {
            return mUninstallTransactions.hasUnresolved(packageName);
        } catch (Exception error) {
            return true;
        }
    }

    @Override
    public String getPackageRestoreInstallId(String packageName, int userId) {
        if (!isValidUserId(userId) || isPackageBlockedByUninstallTransaction(packageName)) {
            return null;
        }
        synchronized (mPackages) {
            BPackageSettings settings = mPackages.get(packageName);
            if (settings == null || !settings.getInstalled(userId)) {
                return null;
            }
            String restoreInstallId = settings.getRestoreInstallId();
            return BPackageSettings.isValidRestoreInstallId(restoreInstallId)
                    ? restoreInstallId : null;
        }
    }

    @Override
    public boolean isInstalled(String packageName, int userId) {
        if (!isValidUserId(userId) || isPackageBlockedByUninstallTransaction(packageName)) {
            return false;
        }
        synchronized (mPackages) {
            BPackageSettings ps = mPackages.get(packageName);
            if (ps == null)
                return false;
            return ps.getInstalled(userId);
        }
    }

    @Override
    public List<InstalledPackage> getInstalledPackagesAsUser(int userId) {
        if (!isValidUserId(userId)) return Collections.emptyList();
        synchronized (mPackages) {
            List<InstalledPackage> installedPackages = new ArrayList<>();
            for (BPackageSettings ps : mPackages.values()) {
                if (ps.getInstalled(userId)
                        && !isPackageBlockedByUninstallTransaction(ps.pkg.packageName)
                        && !GmsCore.isGoogleAppOrService(ps.pkg.packageName)) {
                    InstalledPackage installedPackage = new InstalledPackage();
                    installedPackage.userId = userId;
                    installedPackage.packageName = ps.pkg.packageName;
                    installedPackages.add(installedPackage);
                }
            }
            return installedPackages;
        }
    }

    @Override
    public String[] getPackagesForUid(int uid, int userId) throws RemoteException {
        if (!isValidUserId(userId)) return new String[]{};
        if (uid < 0) return new String[]{};
        if (uid >= BUserHandle.PER_USER_RANGE && BUserHandle.getUserId(uid) != userId) {
            return new String[]{};
        }
        int appId = BUserHandle.getAppId(uid);
        synchronized (mPackages) {
            List<String> packages = new ArrayList<>();
            for (BPackageSettings ps : mPackages.values()) {
                String packageName = ps.pkg.packageName;
                if (ps.getInstalled(userId) && getAppId(packageName) == appId) {
                    packages.add(packageName);
                }
            }
            if (packages.isEmpty()) {
                ProcessRecord processByPid = BProcessManagerService.get().findProcessByPid(getCallingPid());
                if (processByPid != null && processByPid.userId == userId
                        && processByPid.buid == appId) {
                    packages.add(processByPid.getPackageName());
                }
            }
            return packages.toArray(new String[]{});
        }
    }

    private InstallResult installPackageAsUserLocked(String file, InstallOption option, int userId,
                                                      String restoreInstallId) {
        long l = System.currentTimeMillis();
        InstallResult result = new InstallResult();
        File apkFile = null;
        File stagedFile = null;
        File extractedDir = null;
        File packageToParse = null;
        File packageDir = null;
        File packageBackup = null;
        List<File> selectedSplits = null;
        String installingPackageName = null;
        BPackageSettings previousSettings = null;
        Map<Integer, BPackageUserState> previousUserStates = null;
        PackageEnabledStateSnapshot enabledStateSnapshot = null;
        BPackageSettings installingSettings = null;
        boolean packageBackupCreated = false;
        boolean installFilesTouched = false;
        boolean packageSettingsPublished = false;
        boolean componentResolverTouched = false;
        boolean packageInstallCommitted = false;
        boolean packageRollbackIncomplete = false;
        boolean enabledStateTransactionStarted = false;
        boolean appIdRegistryJournalActive = false;
        AppIdRegistrySnapshot<SharedUserSetting> appIdRegistrySnapshot = null;
        if (option == null) {
            return result.installError("Install options are required.");
        }
        if (TextUtils.isEmpty(file)) {
            return result.installError("Install source is empty.");
        }
        try {
            Slog.i(TAG, "installPackageAsUserLocked: userId=" + userId
                    + " uriFile=" + option.isFlag(InstallOption.FLAG_URI_FILE)
                    + " file=" + file);
            if (!isValidUserId(userId)) {
                sUserManager.createUser(userId);
            }
            if (option.isFlag(InstallOption.FLAG_URI_FILE)) {
                Uri uri = Uri.parse(file);
                String displayName = resolveDisplayName(uri);
                boolean isApks = displayName != null && displayName.toLowerCase().endsWith(".apks");
                String suffix = isApks ? ".apks" : ".apk";
                stagedFile = new File(BEnvironment.getCacheDir(), UUID.randomUUID().toString() + suffix);
                InputStream inputStream = BlackBoxCore.getContext().getContentResolver().openInputStream(uri);
                if (inputStream == null) {
                    return result.installError("openInputStream returned null for uri: " + file);
                }
                BzFileUtils.copyFileOrThrow(inputStream, stagedFile);
            } else {
                stagedFile = new File(file);
            }

            if (stagedFile == null) {
                return result.installError("install source is null");
            }

            if (ApksBundleExtractor.isBundle(stagedFile)) {
                if (option.isFlag(InstallOption.FLAG_SYSTEM)) {
                    return result.installError("Split APK bundles cannot be installed as system packages.");
                }
                extractedDir = new File(BEnvironment.getCacheDir(), "apks_" + UUID.randomUUID());
                BzFileUtils.mkdirs(extractedDir);

                List<File> extractedApks = ApksBundleExtractor.extract(stagedFile, extractedDir);
                if (extractedApks == null || extractedApks.isEmpty()) {
                    return result.installError("APKS bundle: no APK files found");
                }

                apkFile = pickBaseApk(extractedApks);
                if (apkFile == null || !apkFile.exists()) {
                    return result.installError("APKS bundle: could not find base APK");
                }

                selectedSplits = selectSplitApks(extractedApks, apkFile, BlackBoxCore.is64Bit());
                if (selectedSplits == null) {
                    return result.installError("APKS bundle: could not select compatible splits");
                }
                File selectedPackageDir = new File(extractedDir, "selected");
                BzFileUtils.mkdirs(selectedPackageDir);
                BzFileUtils.copyFile(apkFile, new File(selectedPackageDir, apkFile.getName()));
                for (File split : selectedSplits) {
                    if (split == null || !split.isFile()) {
                        return result.installError("APKS bundle: selected split is missing");
                    }
                    BzFileUtils.copyFile(split, new File(selectedPackageDir, split.getName()));
                }
                packageToParse = selectedPackageDir;
                // Parsed split paths point into the staging directory, so persist them with the app.
                option.flags |= InstallOption.FLAG_STORAGE;
                StringBuilder splitNames = new StringBuilder();
                if (selectedSplits != null) {
                    for (File s : selectedSplits) {
                        if (s == null) continue;
                        if (splitNames.length() > 0) splitNames.append(", ");
                        splitNames.append(s.getName());
                    }
                }
                Slog.i(TAG, "APKS bundle: base=" + apkFile.getName()
                        + " splits=" + (selectedSplits != null ? selectedSplits.size() : 0)
                        + " [" + splitNames + "]");
            } else {
                apkFile = stagedFile;
                packageToParse = apkFile;
            }


            PackageInfo packageArchiveInfo = BlackBoxCore.getPackageManager().getPackageArchiveInfo(apkFile.getAbsolutePath(), 0);
            if (packageArchiveInfo == null) {
                return result.installError("getPackageArchiveInfo error.Please check whether APK is normal.");
            }

            
            String packageName = packageArchiveInfo.packageName;
            installingPackageName = packageName;
            recoverUninstallTransactions(packageName);
            String hostPackageName = BlackBoxCore.getHostPkg();
            if (packageName.equals(hostPackageName)) {
                return result.installError("Cannot clone BlackBox app from within BlackBox. This would create infinite recursion and is not allowed for security reasons.");
            }
            if (!recoverInterruptedPackageInstall(packageName)) {
                return result.installError("Could not recover the previous installation for "
                        + packageName + "; its package files were left untouched. Retry after recovery succeeds.");
            }
            
            
            if (packageName.contains("blackbox") || packageName.contains("niunaijun") || 
                packageName.contains("vspace") || packageName.contains("virtual")) {
                
                Slog.w(TAG, "Installing potentially BlackBox-related app: " + packageName + ". Proceed with caution.");
            }

            ApplicationInfo hostApplicationInfo = null;
            String[] splitApkPaths = null;
            if (option.isFlag(InstallOption.FLAG_SYSTEM)) {
                try {
                    hostApplicationInfo = BlackBoxCore.getPackageManager()
                            .getApplicationInfo(packageName, 0);
                    splitApkPaths = hostApplicationInfo.splitSourceDirs;
                } catch (PackageManager.NameNotFoundException e) {
                    return result.installError(packageName,
                            "The host app is no longer installed; refresh the installed-app list and retry.");
                }
            } else if (selectedSplits != null && !selectedSplits.isEmpty()) {
                splitApkPaths = new String[selectedSplits.size()];
                for (int i = 0; i < selectedSplits.size(); i++) {
                    splitApkPaths[i] = selectedSplits.get(i).getAbsolutePath();
                }
            }

            boolean support = AbiUtils.isSupportPackage(apkFile, splitApkPaths);
            if (!support) {
                String msg = packageArchiveInfo.applicationInfo.loadLabel(BlackBoxCore.getPackageManager()) + "[" + packageArchiveInfo.packageName + "]";
                return result.installError(packageArchiveInfo.packageName,
                        msg + "\n" + (BlackBoxCore.is64Bit() ? "The box does not support 32-bit Application" : "The box does not support 64-bit Application"));
            }
            PackageParser.Package aPackage = parserApk(packageToParse.getAbsolutePath());
            if (aPackage == null) {
                return result.installError("parser apk error.");
            }
            if (aPackage.applicationInfo != null && selectedSplits != null
                    && !selectedSplits.isEmpty()) {
                int parserSplitCount = aPackage.applicationInfo.splitSourceDirs == null
                        ? 0 : aPackage.applicationInfo.splitSourceDirs.length;
                aPackage.applicationInfo.splitSourceDirs = ApksSplitSourcePaths.resolve(
                        selectedSplits, aPackage.applicationInfo.splitSourceDirs);
                aPackage.applicationInfo.splitPublicSourceDirs =
                        aPackage.applicationInfo.splitSourceDirs.clone();
                Slog.i(TAG, "APKS bundle split handoff: package=" + aPackage.packageName
                        + " selected=" + selectedSplits.size()
                        + " parser=" + parserSplitCount
                        + " nativeAndCodeInputs=" + aPackage.applicationInfo.splitSourceDirs.length);
            }
            result.packageName = aPackage.packageName;

            if (option.isFlag(InstallOption.FLAG_SYSTEM)) {
                aPackage.applicationInfo = hostApplicationInfo;
            }
            synchronized (mPackages) {
                previousSettings = mPackages.get(aPackage.packageName);
                if (previousSettings != null) {
                    previousUserStates = copyUserStates(previousSettings.userState);
                }
            }
            if (previousSettings == null) {
                enabledStateSnapshot = mEnabledSettings.snapshotPackageOverrides(
                        aPackage.packageName, null);
            } else if (!previousSettings.getInstalled(userId)) {
                enabledStateSnapshot = mEnabledSettings.snapshotPackageOverrides(
                        aPackage.packageName, userId);
            }
            if (enabledStateSnapshot != null) {
                if (!mEnabledSettings.beginInstallTransaction(enabledStateSnapshot, userId)) {
                    return result.installError("Could not persist enabled-state recovery data for "
                            + aPackage.packageName + "; installation was not started.");
                }
                enabledStateTransactionStarted = true;
            }
            BPackageSettings bPackageSettings;
            appIdRegistrySnapshot = mSettings.snapshotAppIdRegistryLPw();
            if (previousSettings == null) {
                    boolean packageDirectoryExistedBefore = BEnvironment.getAppDir(
                            aPackage.packageName).exists();
                mSettings.beginFirstInstallAppIdTransaction(
                        aPackage.packageName, aPackage.mSharedUserId, userId,
                        packageDirectoryExistedBefore);
                appIdRegistryJournalActive = true;
            }
            bPackageSettings = mSettings.getPackageLPw(aPackage.packageName, aPackage, option);
            bPackageSettings.setRestoreInstallId(restoreInstallId);
            installingSettings = bPackageSettings;

            
            BProcessManagerService.get().killPackageAsUser(aPackage.packageName, userId);

            packageDir = BEnvironment.getAppDir(aPackage.packageName);
            if (packageDir.exists()) {
                BzFileUtils.mkdirs(BEnvironment.getCacheDir());
                packageBackup = new File(BEnvironment.getCacheDir(),
                        "install_backup_" + aPackage.packageName + "_" + UUID.randomUUID());
                if (packageBackup.exists()) {
                    return result.installError("Could not preserve the existing package files.");
                }
                try {
                    packageDir.renameTo(packageBackup);
                } catch (Throwable renameError) {
                    Slog.w(TAG, "Could not move existing package files to backup: "
                            + packageBackup.getAbsolutePath(), renameError);
                }
                if (packageDir.exists() || !packageBackup.exists()) {
                    return result.installError("Could not preserve the existing package files.");
                }
                packageBackupCreated = true;
                mInstallRecoveryComplete = false;
                if (!packageBackup.setLastModified(System.currentTimeMillis())) {
                    Slog.w(TAG, "Could not record package backup ordering time: "
                            + packageBackup.getAbsolutePath());
                }
            }

            installFilesTouched = true;
            int i = BPackageInstallerService.get().installPackageAsUser(bPackageSettings, userId);
            if (i < 0) {
                return result.installError("install apk error.");
            }
            synchronized (mPackages) {
                bPackageSettings.setInstalled(true, userId);
                if (!bPackageSettings.save()) {
                    return result.installError("Could not persist installed package settings.");
                }
                mPackages.put(aPackage.packageName, bPackageSettings);
                packageSettingsPublished = true;
            }
            if (!bPackageSettings.getInstalled(userId)) {
                return result.installError("Installed package settings could not be loaded.");
            }
            if (!isUsablePackageDirectory(aPackage.packageName, packageDir)) {
                return result.installError("Installed package settings or code files could not be verified.");
            }
            componentResolverTouched = true;
            if (previousSettings != null) {
                mComponentResolver.removeAllComponents(previousSettings.pkg);
            }
            mComponentResolver.addAllComponents(bPackageSettings.pkg);
            if (!clearStaleEnabledStatesBeforeInstall(
                    aPackage.packageName, previousSettings, userId)) {
                return result.installError(
                        "Could not clear stale enabled settings for " + aPackage.packageName);
            }
            if (enabledStateTransactionStarted && !mEnabledSettings.finishInstallTransaction()) {
                return result.installError("Could not clear enabled-state recovery data for "
                        + aPackage.packageName);
            }
            enabledStateTransactionStarted = false;
            packageInstallCommitted = true;
            if (appIdRegistryJournalActive) {
                if (!mSettings.clearFirstInstallAppIdTransaction()) {
                    Slog.e(TAG, "Could not clear committed first-install AppId journal for "
                            + aPackage.packageName + "; startup recovery will verify package settings");
                } else {
                    appIdRegistryJournalActive = false;
                }
            }
            if (packageBackupCreated) {
                try {
                    BzFileUtils.deleteDir(packageBackup);
                } catch (Throwable cleanupError) {
                    Slog.w(TAG, "Package installed, but its previous files could not be cleaned up; startup recovery will retry: "
                            + packageBackup.getAbsolutePath(), cleanupError);
                }
                if (!packageBackup.exists()) {
                    packageBackupCreated = false;
                } else {
                    Slog.w(TAG, "Package installed, but its previous files remain for startup cleanup: "
                            + packageBackup.getAbsolutePath());
                }
            }
            try {
                onPackageInstalled(bPackageSettings.pkg.packageName, userId);
            } catch (Throwable monitorError) {
                Slog.w(TAG, "Package installed, but a package monitor failed", monitorError);
            }
            return result;
        } catch (Throwable t) {
            t.printStackTrace();
            result.installError(TextUtils.isEmpty(t.getMessage()) ? "Failed to install package." : t.getMessage());
        } finally {
            if (!packageInstallCommitted) {
                if (appIdRegistryJournalActive) {
                    try {
                        mSettings.markFirstInstallAppIdTransactionAborting();
                    } catch (Throwable journalError) {
                        Slog.e(TAG, "Could not mark first-install AppId journal as aborting for "
                                + installingPackageName, journalError);
                    }
                }
                try {
                    if (packageBackupCreated && packageBackup != null) {
                        if (!packageBackup.exists()) {
                            String backupPath = packageBackup.getAbsolutePath();
                            Slog.e(TAG, "Could not restore package files after failed install; old package backup is missing at "
                                    + backupPath);
                            packageRollbackIncomplete = true;
                        } else if (!deleteDirectoryAndVerify(packageDir)) {
                            String backupPath = packageBackup.getAbsolutePath();
                            Slog.e(TAG, "Could not remove partial package files after failed install; old package backup is retained at "
                                    + backupPath);
                            packageRollbackIncomplete = true;
                        } else {
                            if (InstallBackupRecovery.renameWithRetry(packageBackup, packageDir)) {
                                packageBackupCreated = false;
                            } else {
                                mInstallRecoveryComplete = false;
                                packageRollbackIncomplete = true;
                            }
                        }
                    } else if (installFilesTouched && packageDir != null
                            && !deleteDirectoryAndVerify(packageDir)) {
                        Slog.e(TAG, "Could not remove partial package files after failed install: " + packageDir);
                        packageRollbackIncomplete = true;
                        result.installError("Rollback was incomplete; partial package files remain at "
                                + packageDir.getAbsolutePath());
                    }

                    if (previousSettings != null && previousUserStates != null) {
                        previousSettings.userState = previousUserStates;
                        if (installingSettings != null) {
                            installingSettings.userState = previousUserStates;
                        }
                    }
                    if (packageSettingsPublished) {
                        synchronized (mPackages) {
                            if (previousSettings != null) {
                                mPackages.put(previousSettings.pkg.packageName, previousSettings);
                            } else if (installingPackageName != null) {
                                mPackages.remove(installingPackageName);
                            }
                        }
                    }
                    if (componentResolverTouched && installingSettings != null) {
                        mComponentResolver.removeAllComponents(installingSettings.pkg);
                        if (previousSettings != null) {
                            mComponentResolver.addAllComponents(previousSettings.pkg);
                        }
                    }
                } catch (Throwable rollbackError) {
                    if (packageBackup != null && packageBackup.exists()) {
                        String backupPath = packageBackup.getAbsolutePath();
                        Slog.e(TAG, "Could not fully roll back failed package install; old package backup is retained at "
                                + backupPath, rollbackError);
                        result.installError("Rollback was incomplete; the old package backup is retained at "
                                + backupPath);
                    } else {
                        Slog.e(TAG, "Could not fully roll back failed package install: " + installingPackageName,
                                rollbackError);
                    }
                }
                if (enabledStateTransactionStarted && enabledStateSnapshot != null) {
                    String rollbackFailure = "Could not restore enabled-state overrides for "
                            + installingPackageName;
                    try {
                        if (!mEnabledSettings.rollbackInstallTransaction(enabledStateSnapshot)) {
                            Slog.e(TAG, rollbackFailure);
                            result.installError(TextUtils.isEmpty(result.msg)
                                    ? rollbackFailure : result.msg + "\n" + rollbackFailure);
                        }
                    } catch (Throwable enabledStateRollbackError) {
                        Slog.e(TAG, rollbackFailure, enabledStateRollbackError);
                        result.installError(TextUtils.isEmpty(result.msg)
                                ? rollbackFailure : result.msg + "\n" + rollbackFailure);
                    }
                }
                if (packageRollbackIncomplete && packageBackup != null && packageBackup.exists()
                        && packageDir != null && !packageDir.exists()) {
                    try {
                        mInstallRecoveryComplete = false;
                        recoverInterruptedPackageInstalls();
                        if (!packageBackup.exists() && packageDir.exists()) {
                            packageBackupCreated = false;
                            packageRollbackIncomplete = false;
                        }
                    } catch (Throwable recoveryError) {
                        Slog.e(TAG, "Could not immediately recover package files after failed install: "
                                + installingPackageName, recoveryError);
                    }
                }
                try {
                    if (appIdRegistrySnapshot != null) {
                        boolean registryRestored = mSettings.restoreAppIdRegistryLPw(appIdRegistrySnapshot);
                        if (!registryRestored) {
                            Slog.e(TAG, "AppId registry rollback was not fully persisted after failed install: "
                                    + installingPackageName);
                        } else if (appIdRegistryJournalActive) {
                            if (packageRollbackIncomplete) {
                                Slog.e(TAG, "Retaining first-install AppId journal until package rollback completes for "
                                        + installingPackageName);
                            } else if (!mSettings.clearFirstInstallAppIdTransaction()) {
                                Slog.e(TAG, "Could not clear rolled-back first-install AppId journal for "
                                        + installingPackageName);
                            } else {
                                appIdRegistryJournalActive = false;
                            }
                        }
                    }
                } catch (Throwable registryRollbackError) {
                    Slog.e(TAG, "Could not fully roll back AppId registry after failed package install: "
                            + installingPackageName, registryRollbackError);
                }
                if (packageRollbackIncomplete) {
                    if (packageBackup == null && packageDir != null) {
                        Slog.e(TAG, "Could not remove partial package files after failed install: " + packageDir);
                        result.installError("Rollback was incomplete; partial package files may remain at "
                                + packageDir.getAbsolutePath());
                    } else if (packageBackup == null || !packageBackup.exists()) {
                        String backupPath = packageBackup == null
                                ? "unknown" : packageBackup.getAbsolutePath();
                        Slog.e(TAG, "Could not restore package files after failed install; backup is missing at "
                                + backupPath);
                        result.installError("Rollback was incomplete; the old package backup is missing at "
                                + backupPath);
                    } else {
                        String backupPath = packageBackup == null
                                ? "unknown" : packageBackup.getAbsolutePath();
                        Slog.e(TAG, "Could not fully restore package files after failed install; backup path: "
                                + backupPath);
                        result.installError("Rollback was incomplete; the old package backup is retained at "
                                + backupPath);
                    }
                }
            }
            if (stagedFile != null && option.isFlag(InstallOption.FLAG_URI_FILE)) {
                BzFileUtils.deleteDir(stagedFile);
            }
            if (extractedDir != null) {
                BzFileUtils.deleteDir(extractedDir);
            }
            Slog.d(TAG, "install finish: " + (System.currentTimeMillis() - l) + "ms");
        }
        return result;
    }

    private boolean deleteDirectoryAndVerify(File directory) {
        if (directory == null) {
            return true;
        }
        try {
            BzFileUtils.deleteDir(directory);
        } catch (Throwable deleteError) {
            Slog.w(TAG, "Could not delete package directory: " + directory, deleteError);
        }
        return !directory.exists() && !pathExistsAsSymlink(directory);
    }

    private boolean pathExistsAsSymlink(File path) {
        try {
            return BzFileUtils.isSymlink(path);
        } catch (Throwable statusError) {
            Slog.w(TAG, "Could not verify package path after cleanup: " + path, statusError);
            return true;
        }
    }

    private boolean clearStaleEnabledStatesBeforeInstall(String packageName,
                                                         BPackageSettings previousSettings,
                                                         int userId) {
        if (previousSettings == null) {
            return mEnabledSettings.removePackage(packageName);
        }
        if (!previousSettings.getInstalled(userId)) {
            return mEnabledSettings.removePackageForUser(packageName, userId);
        }
        return true;
    }

    private static Map<Integer, BPackageUserState> copyUserStates(Map<Integer, BPackageUserState> states) {
        Map<Integer, BPackageUserState> copy = new HashMap<>();
        for (Map.Entry<Integer, BPackageUserState> entry : states.entrySet()) {
            copy.put(entry.getKey(), new BPackageUserState(entry.getValue()));
        }
        return copy;
    }

    private String resolveDisplayName(Uri uri) {
        if (uri == null) {
            return null;
        }
        Cursor cursor = null;
        try {
            cursor = BlackBoxCore.getContext()
                    .getContentResolver()
                    .query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (cursor == null) {
                return null;
            }
            int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
            if (index < 0) {
                return null;
            }
            if (!cursor.moveToFirst()) {
                return null;
            }
            return cursor.getString(index);
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (cursor != null) {
                cursor.close();
            }
        }
    }

    private static File pickBaseApk(List<File> apks) {
        if (apks == null || apks.isEmpty()) {
            return null;
        }
        for (File f : apks) {
            if (f == null) continue;
            String n = f.getName();
            if (n == null) continue;
            String lower = n.toLowerCase();
            if (lower.equals("base.apk")) {
                return f;
            }
            if (lower.contains("base-master") || lower.contains("base_master") || lower.endsWith("base-master.apk")) {
                return f;
            }
        }
        File best = null;
        long bestSize = -1;
        for (File f : apks) {
            if (f == null) continue;
            long size = f.length();
            if (size > bestSize) {
                bestSize = size;
                best = f;
            }
        }
        return best;
    }

    private static List<File> selectSplitApks(List<File> apks, File baseApk, boolean is64Bit) {
        if (apks == null || apks.isEmpty() || baseApk == null) {
            return Collections.emptyList();
        }
        String targetAbi = getTargetAbi(is64Bit);
        String targetDensity = getTargetDensity();
        java.util.Locale locale = java.util.Locale.getDefault();
        String targetLocale = locale.toLanguageTag().replace('_', '-').toLowerCase(java.util.Locale.ROOT);

        ArrayList<File> result = new ArrayList<>();
        for (File split : apks) {
            if (split == null || split.equals(baseApk)) {
                continue;
            }
            String abi = findAbiToken(split.getName());
            String density = findDensityToken(split.getName());


            if (abi != null && (targetAbi == null || !targetAbi.equals(abi))) {
                continue;
            }
            if (density != null && targetDensity != null && !targetDensity.equals(density)) {
                continue;
            }
            if (!ApksLocaleSplitMatcher.matches(split.getName(), targetLocale)) {
                continue;
            }

            // Preserve feature and other non-ABI splits. PackageParser validates
            // the complete selected cluster and supplies their real split names.
            result.add(split);
        }
        return result;
    }

    private static String getTargetAbi(boolean is64Bit) {
        try {
            return ApksAbiSplitMatcher.selectTargetAbi(android.os.Build.SUPPORTED_ABIS, is64Bit);
        } catch (Throwable ignored) {
        }
        return is64Bit ? "arm64_v8a" : "armeabi_v7a";
    }

    private static String findAbiToken(String name) {
        String[] tokens = new String[]{
                "arm64_v8a", "armeabi_v7a", "armeabi", "x86_64", "x86", "mips64", "mips"
        };
        String normalizedSuffix = getSplitTargetingSuffix(name).toLowerCase(java.util.Locale.ROOT)
                .replace('-', '_').replace('.', '_');
        String searchableSuffix = "_" + normalizedSuffix + "_";
        for (String token : tokens) {
            if (searchableSuffix.contains("_" + token + "_")) {
                return token;
            }
        }
        return null;
    }

    private static String getTargetDensity() {
        try {
            int densityDpi = android.content.res.Resources.getSystem().getDisplayMetrics().densityDpi;
            if (densityDpi >= 560) return "xxxhdpi";
            if (densityDpi >= 400) return "xxhdpi";
            if (densityDpi >= 280) return "xhdpi";
            if (densityDpi >= 227) return "hdpi";
            if (densityDpi >= 187) return "tvdpi";
            if (densityDpi >= 140) return "mdpi";
            if (densityDpi > 0) return "ldpi";
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String findDensityToken(String name) {
        String[] tokens = new String[]{"xxxhdpi", "xxhdpi", "xhdpi", "tvdpi", "hdpi", "mdpi", "ldpi"};
        String[] suffixTokens = getSplitTargetingSuffix(name).toLowerCase(java.util.Locale.ROOT)
                .replace('-', '_').split("_");
        for (String token : tokens) {
            for (String suffixToken : suffixTokens) {
                if (token.equals(suffixToken)) {
                    return token;
                }
            }
        }
        return null;
    }

    private static String getSplitTargetingSuffix(String fileName) {
        if (TextUtils.isEmpty(fileName)) {
            return "";
        }
        String normalized = fileName.replace('\\', '/');
        int pathSeparator = normalized.lastIndexOf('/');
        if (pathSeparator >= 0) {
            normalized = normalized.substring(pathSeparator + 1);
        }
        normalized = normalized.toLowerCase(java.util.Locale.ROOT);
        if (normalized.endsWith(".apk")) {
            normalized = normalized.substring(0, normalized.length() - 4);
        }

        int marker = normalized.indexOf("config.");
        if (marker < 0) {
            marker = normalized.indexOf("config-");
        }
        if (marker >= 0) {
            return normalized.substring(marker + 7);
        }
        int suffixStart = normalized.indexOf('-');
        return suffixStart >= 0 ? normalized.substring(suffixStart + 1) : normalized;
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

    static String fixProcessName(String defProcessName, String processName) {
        if (processName == null) {
            return defProcessName;
        }
        return processName;
    }

    
    private int updateFlags(int flags, int userId) {
        if ((flags & (PackageManager.MATCH_DIRECT_BOOT_UNAWARE
                | PackageManager.MATCH_DIRECT_BOOT_AWARE)) != 0) {
            
            
            
        } else {
            
            flags |= PackageManager.MATCH_DIRECT_BOOT_AWARE | MATCH_DIRECT_BOOT_UNAWARE;
        }
        return flags;
    }

    private static boolean isValidUserId(int userId) {
        return userId == BUserHandle.USER_ALL
                || (userId >= 0 && sUserManager.exists(userId));
    }

    public int getAppId(String packageName) {
        synchronized (mPackages) {
            BPackageSettings bPackageSettings = mPackages.get(packageName);
            if (bPackageSettings != null) {
                return bPackageSettings.appId;
            }
            return -1;
        }
    }

    Settings getSettings() {
        return mSettings;
    }

    public void addPackageMonitor(PackageMonitor monitor) {
        mPackageMonitors.add(monitor);
    }

    public void removePackageMonitor(PackageMonitor monitor) {
        mPackageMonitors.remove(monitor);
    }

    void onPackageUninstalled(String packageName, boolean isRemove, int userId) {
        for (PackageMonitor packageMonitor : mPackageMonitors) {
            packageMonitor.onPackageUninstalled(packageName, isRemove, userId);
        }
        Slog.d(TAG, "onPackageUninstalled: " + packageName + ", userId: " + userId);
    }

    private void deletePackageNotifications(String packageName, int userId) {
        try {
            BNotificationManagerService.get().deletePackageNotification(packageName, userId);
        } catch (Throwable error) {
            Slog.w(TAG, "Could not clear notifications for " + packageName + " user " + userId,
                    error);
        }
    }

    void onPackageInstalled(String packageName, int userId) {
        for (PackageMonitor packageMonitor : mPackageMonitors) {
            packageMonitor.onPackageInstalled(packageName, userId);
        }
        Slog.d(TAG, "onPackageInstalled: " + packageName + ", userId: " + userId);
    }

    public BPackageSettings getBPackageSetting(String packageName) {
        return mPackages.get(packageName);
    }

    public List<BPackageSettings> getBPackageSettings() {
        return new ArrayList<>(mPackages.values());
    }

    private void recoverInterruptedPackageInstalls() {
        synchronized (mInstallLock) {
            synchronized (mSettings.mAppIdRegistryLock) {
                if (mInstallRecoveryComplete) {
                    return;
                }
                try {
                    List<InstallBackupRecovery.RecoveryIssue> issues = InstallBackupRecovery.recover(
                            BEnvironment.getCacheDir(), BEnvironment.getAppRootDir(),
                            new InstallBackupRecovery.DirectoryValidator() {
                                @Override
                                public boolean isUsable(String packageName, File directory) {
                                    return isUsablePackageDirectory(packageName, directory);
                                }
                            });
                    InstallStagingCleanup.Result stagingCleanup =
                            InstallStagingCleanup.cleanup(BEnvironment.getCacheDir());
                    for (String remainingPath : stagingCleanup.remainingPaths) {
                        issues.add(new InstallBackupRecovery.RecoveryIssue("",
                                "Could not remove interrupted APK staging artifact at " + remainingPath));
                    }
                    for (InstallBackupRecovery.RecoveryIssue issue : issues) {
                        Slog.e(TAG, "Incomplete install recovery for " + issue.packageName + ": " + issue.message);
                    }
                    mInstallRecoveryComplete = issues.isEmpty();
                } catch (Throwable recoveryError) {
                    Slog.e(TAG, "Could not scan interrupted install backups", recoveryError);
                }
            }
        }
    }

    private void recoverPendingEnabledStateTransaction() {
        PackageEnabledSettings.PendingInstallTransaction transaction =
                mEnabledSettings.getPendingInstallTransaction();
        if (transaction == null) {
            return;
        }
        boolean packageInstalled;
        synchronized (mPackages) {
            BPackageSettings packageSettings = mPackages.get(
                    transaction.snapshot.getPackageName());
            packageInstalled = packageSettings != null
                    && BEnvironment.getPackageConf(transaction.snapshot.getPackageName()).isFile()
                    && packageSettings.getInstalled(transaction.targetUserId);
        }
        if (!mEnabledSettings.recoverPendingInstallTransaction(packageInstalled)) {
            Slog.e(TAG, "Could not durably recover enabled-state transaction for "
                    + transaction.snapshot.getPackageName() + "; it will be retried after the next scan");
        }
    }

    private boolean recoverInterruptedPackageInstall(String packageName) {
        List<InstallBackupRecovery.RecoveryIssue> issues = InstallBackupRecovery.recoverPackage(
                BEnvironment.getCacheDir(), BEnvironment.getAppRootDir(), packageName,
                new InstallBackupRecovery.DirectoryValidator() {
                    @Override
                    public boolean isUsable(String candidatePackageName, File directory) {
                        return isUsablePackageDirectory(candidatePackageName, directory);
                    }
                });
        for (InstallBackupRecovery.RecoveryIssue issue : issues) {
            Slog.e(TAG, "Could not recover package before install for "
                    + issue.packageName + ": " + issue.message);
        }
        return issues.isEmpty();
    }

    private boolean isUsablePackageDirectory(String packageName, File directory) {
        Parcel parcel = Parcel.obtain();
        try {
            File packageConf = new File(directory, "package.conf");
            if (!isRegularFileWithoutSymlinks(packageConf)) {
                return false;
            }
            byte[] settingsBytes = BzFileUtils.toByteArray(packageConf);
            if (settingsBytes == null || settingsBytes.length == 0) {
                return false;
            }
            parcel.unmarshall(settingsBytes, 0, settingsBytes.length);
            parcel.setDataPosition(0);
            BPackageSettings packageSettings = new BPackageSettings(parcel);
            if (packageSettings.pkg == null
                    || !packageName.equals(packageSettings.pkg.packageName)
                    || packageSettings.installOption == null
                    || packageSettings.pkg.applicationInfo == null
                    || !isUsableCodePath(packageSettings.pkg.baseCodePath, packageName, directory,
                    packageSettings.installOption.isFlag(InstallOption.FLAG_STORAGE),
                    packageSettings.installOption.isFlag(InstallOption.FLAG_SYSTEM))) {
                return false;
            }

            String[] splitSourceDirs = packageSettings.pkg.applicationInfo.splitSourceDirs;
            if (splitSourceDirs != null) {
                for (String splitSourceDir : splitSourceDirs) {
                    if (!isUsableCodePath(splitSourceDir, packageName, directory,
                            packageSettings.installOption.isFlag(InstallOption.FLAG_STORAGE),
                            packageSettings.installOption.isFlag(InstallOption.FLAG_SYSTEM))) {
                        return false;
                    }
                }
            }
            return true;
        } catch (Throwable invalidSettings) {
            return false;
        } finally {
            parcel.recycle();
        }
    }

    private boolean isUsableCodePath(String path, String packageName, File directory,
                                     boolean requirePackageLocalPath, boolean systemPackage) {
        if (TextUtils.isEmpty(path)) {
            return false;
        }
        try {
            File appDirectory = BEnvironment.getAppDir(packageName).getAbsoluteFile();
            File codeFile = new File(path).getAbsoluteFile();
            String appDirectoryPath = appDirectory.getPath();
            String codePath = codeFile.getPath();
            String appDirectoryPrefix = appDirectoryPath + File.separator;
            if (codePath.equals(appDirectoryPath)) {
                codeFile = directory;
            } else if (codePath.startsWith(appDirectoryPrefix)) {
                codeFile = new File(directory, codePath.substring(appDirectoryPrefix.length()));
            } else if (requirePackageLocalPath) {
                return false;
            } else if (systemPackage) {
                // System package source paths may resolve through platform symlinks.
                return codeFile.isFile();
            } else {
                android.content.pm.PackageInfo archive = BlackBoxCore.getPackageManager()
                        .getPackageArchiveInfo(codeFile.getAbsolutePath(), 0);
                return archive != null && packageName.equals(archive.packageName);
            }
            return isRegularFileWithoutSymlinks(codeFile);
        } catch (Throwable invalidPath) {
            return false;
        }
    }

    private boolean isRegularFileWithoutSymlinks(File file) {
        try {
            File absoluteFile = file.getAbsoluteFile();
            return absoluteFile.isFile() && absoluteFile.getCanonicalFile().equals(absoluteFile);
        } catch (Throwable invalidPath) {
            return false;
        }
    }

    @Override
    public void systemReady() {
        synchronized (mInstallLock) {
            recoverUninstallTransactions();
            recoverInterruptedPackageInstalls();
            mSettings.scanPackage();
            recoverPendingEnabledStateTransaction();
            synchronized (mPackages) {
                for (BPackageSettings value : mPackages.values()) {
                    mComponentResolver.removeAllComponents(value.pkg);
                    mComponentResolver.addAllComponents(value.pkg);
                }
            }
        }
    }
}
