package top.niunaijun.blackbox.core.system;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.IBActivityThread;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.pm.BPackageManagerService;
import top.niunaijun.blackbox.core.system.user.BUserHandle;
import top.niunaijun.blackbox.core.system.user.BUserManagerService;
import top.niunaijun.blackbox.entity.AppConfig;
import top.niunaijun.blackbox.proxy.ProxyManifest;
import top.niunaijun.blackbox.utils.BzFileUtils;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.ApplicationThreadCompat;
import top.niunaijun.blackbox.utils.compat.BundleCompat;
import top.niunaijun.blackbox.utils.provider.ProviderCall;


public class BProcessManagerService implements ISystemService {
    public static final String TAG = "BProcessManager";

    public static BProcessManagerService sBProcessManagerService = new BProcessManagerService();
    private final Map<Integer, Map<String, ProcessRecord>> mProcessMap = new HashMap<>();
    private final List<ProcessRecord> mPidsSelfLocked = new ArrayList<>();
    private final Object mProcessLock = new Object();

    public static BProcessManagerService get() {
        return sBProcessManagerService;
    }

    public ProcessRecord startProcessLocked(String packageName, String processName, int userId, int bpid, int callingPid) {
        if (userId < 0 || !BUserManagerService.get().exists(userId)) {
            return null;
        }
        ApplicationInfo info = BPackageManagerService.get().getApplicationInfo(packageName, 0, userId);
        if (info == null)
            return null;
        int appId = BPackageManagerService.get().getAppId(packageName);
        if (appId < 0) {
            return null;
        }
        ProcessRecord app;
        int buid = BUserHandle.getUid(userId, appId);
        int callingBUid = getBUidByPidOrPackageName(callingPid, packageName);
        synchronized (mProcessLock) {
            if (!BUserManagerService.get().exists(userId)) {
                return null;
            }
            Map<String, ProcessRecord> bProcess = mProcessMap.get(buid);
            String processKey = getProcessKey(packageName, processName);

            if (bProcess == null) {
                bProcess = new HashMap<>();
            }
            if (bpid == -1) {
                app = bProcess.get(processKey);
                if (app != null) {
                    if (app.initLock != null) {
                        app.initLock.block();
                    }
                    if (app.bActivityThread != null) {
                        return app;
                    }
                }
                bpid = getUsingBPidL();
                Slog.d(TAG, "init bUid = " + buid + ", bPid = " + bpid);
            }
            if (bpid == -1) {
                throw new RuntimeException("No processes available");
            }
            app = new ProcessRecord(info, processName);
            app.uid = Process.myUid();
            app.bpid = bpid;
            app.buid = appId;
            app.callingBUid = callingBUid;
            app.userId = userId;

            bProcess.put(processKey, app);
            mPidsSelfLocked.add(app);

            mProcessMap.put(buid, bProcess);
            if (!initAppProcessL(app)) {
                bProcess.remove(processKey);
                if (bProcess.isEmpty()) {
                    mProcessMap.remove(buid);
                }
                mPidsSelfLocked.remove(app);
                app = null;
            } else {
                app.pid = getPid(BlackBoxCore.getContext(), ProxyManifest.getProcessName(app.bpid));
            }
        }
        return app;
    }

    private int getUsingBPidL() {
        ActivityManager manager = (ActivityManager) BlackBoxCore.getContext().getSystemService(Context.ACTIVITY_SERVICE);
        Set<Integer> usingPs = new HashSet<>();
        for (ProcessRecord processRecord : mPidsSelfLocked) {
            usingPs.add(processRecord.bpid);
        }
        if (manager != null) {
            List<ActivityManager.RunningAppProcessInfo> runningAppProcesses = manager.getRunningAppProcesses();
            if (runningAppProcesses != null) {
                for (ActivityManager.RunningAppProcessInfo runningAppProcess : runningAppProcesses) {
                    int i = parseBPid(runningAppProcess.processName);
                    if (i >= 0) {
                        usingPs.add(i);
                    }
                }
            }
        }
        for (int i = 0; i < ProxyManifest.FREE_COUNT; i++) {
            if (usingPs.contains(i)) {
                continue;
            }
            return i;
        }
        return -1;
    }

    public void restartAppProcess(String packageName, String processName, int userId) {
        int callingPid = Binder.getCallingPid();
        if (findProcessByPid(callingPid) != null) {
            return;
        }
        String stubProcessName = getProcessName(BlackBoxCore.getContext(), callingPid);
        int bpid = parseBPid(stubProcessName);
        if (bpid >= 0) {
            startProcessLocked(packageName, processName, userId, bpid, callingPid);
        }
    }

    private int parseBPid(String stubProcessName) {
        String prefix;
        if (stubProcessName == null) {
            return -1;
        } else {
            prefix = BlackBoxCore.getHostPkg() + ":p";
        }
        if (stubProcessName.startsWith(prefix)) {
            try {
                return Integer.parseInt(stubProcessName.substring(prefix.length()));
            } catch (NumberFormatException e) {
                
            }
        }
        return -1;
    }

    private boolean initAppProcessL(ProcessRecord record) {
        Log.d(TAG, "initProcess: " + record.processName);
        AppConfig appConfig = record.getClientConfig();
        Bundle bundle = new Bundle();
        bundle.putParcelable(AppConfig.KEY, appConfig);
        Bundle init = ProviderCall.callSafely(record.getProviderAuthority(), "_Black_|_init_process_", null, bundle);
        IBinder appThread = BundleCompat.getBinder(init, "_Black_|_client_");
        record.pid = getPid(BlackBoxCore.getContext(), ProxyManifest.getProcessName(record.bpid));
        if (appThread == null || !appThread.isBinderAlive()) {
            record.kill();
            return false;
        }
        if (!attachClientL(record, appThread)) {
            return false;
        }

        createProc(record);
        return true;
    }

    private boolean attachClientL(final ProcessRecord app, final IBinder appThread) {
        IBActivityThread activityThread = IBActivityThread.Stub.asInterface(appThread);
        if (activityThread == null) {
            app.kill();
            return false;
        }
        try {
            appThread.linkToDeath(new IBinder.DeathRecipient() {
                @Override
                public void binderDied() {
                    Log.d(TAG, "App Died: " + app.processName);
                    appThread.unlinkToDeath(this, 0);
                    onProcessDie(app);
                }
            }, 0);
        } catch (RemoteException e) {
            Log.w(TAG, "Client binder died during process attach: " + app.processName, e);
            app.kill();
            return false;
        }
        app.bActivityThread = activityThread;
        try {
            IBinder activityThreadBinder = activityThread.getActivityThread();
            if (activityThreadBinder != null) {
                app.appThread = ApplicationThreadCompat.asInterface(activityThreadBinder);
            }
        } catch (RemoteException e) {
            Log.w(TAG, "Could not attach the Android application thread: " + app.processName, e);
            app.kill();
            return false;
        }
        if (app.appThread == null) {
            Log.w(TAG, "Client returned no Android application thread: " + app.processName);
            app.kill();
            return false;
        }
        app.initLock.open();
        return true;
    }

    public void onProcessDie(ProcessRecord record) {
        synchronized (mProcessLock) {
            record.kill();
            int processUid = BUserHandle.getUid(record.userId, record.buid);
            Map<String, ProcessRecord> process = mProcessMap.get(processUid);
            boolean wasCurrentProcess = false;
            if (process != null) {
                String processKey = getProcessKey(record.getPackageName(), record.processName);
                if (process.get(processKey) == record) {
                    process.remove(processKey);
                    wasCurrentProcess = true;
                    if (process.isEmpty()) {
                        mProcessMap.remove(processUid);
                    }
                }
            }
            mPidsSelfLocked.remove(record);
            if (wasCurrentProcess) {
                removeProc(record);
            }
        }
    }

    public ProcessRecord findProcessRecord(String packageName, String processName, int userId) {
        int appId = BPackageManagerService.get().getAppId(packageName);
        if (appId < 0) {
            return null;
        }
        int buid = BUserHandle.getUid(userId, appId);
        synchronized (mProcessLock) {
            Map<String, ProcessRecord> processRecordMap = mProcessMap.get(buid);
            if (processRecordMap == null)
                return null;
            return processRecordMap.get(getProcessKey(packageName, processName));
        }
    }

    public void killAllByPackageName(String packageName) {
        synchronized (mProcessLock) {
            for (ProcessRecord processRecord : new ArrayList<>(mPidsSelfLocked)) {
                if (!packageName.equals(processRecord.getPackageName())) {
                    continue;
                }
                int processUid = BUserHandle.getUid(processRecord.userId, processRecord.buid);
                Map<String, ProcessRecord> process = mProcessMap.get(processUid);
                if (process != null) {
                    process.remove(getProcessKey(packageName, processRecord.processName), processRecord);
                    if (process.isEmpty()) {
                        mProcessMap.remove(processUid);
                    }
                }
                mPidsSelfLocked.remove(processRecord);
                removeProc(processRecord);
                processRecord.kill();
            }
        }
    }

    public void killPackageAsUser(String packageName, int userId) {
        int appId = BPackageManagerService.get().getAppId(packageName);
        if (appId < 0) {
            return;
        }
        int processUid = BUserHandle.getUid(userId, appId);
        synchronized (mProcessLock) {
            Map<String, ProcessRecord> process = mProcessMap.get(processUid);
            if (process == null)
                return;
            for (ProcessRecord value : new ArrayList<>(process.values())) {
                if (!packageName.equals(value.getPackageName())) {
                    continue;
                }
                process.remove(getProcessKey(packageName, value.processName), value);
                removeProc(value);
                value.kill();
                mPidsSelfLocked.remove(value);
            }
            if (process.isEmpty()) {
                mProcessMap.remove(processUid);
            }
        }
    }

    public void killAllByUserId(int userId) {
        if (userId < 0) {
            return;
        }
        synchronized (mProcessLock) {
            for (ProcessRecord processRecord : new ArrayList<>(mPidsSelfLocked)) {
                if (processRecord.userId != userId) {
                    continue;
                }

                int processUid = BUserHandle.getUid(processRecord.userId, processRecord.buid);
                Map<String, ProcessRecord> process = mProcessMap.get(processUid);
                if (process != null) {
                    process.remove(getProcessKey(processRecord.getPackageName(), processRecord.processName), processRecord);
                    if (process.isEmpty()) {
                        mProcessMap.remove(processUid);
                    }
                }
                mPidsSelfLocked.remove(processRecord);
                removeProc(processRecord);
                processRecord.kill();
            }
        }
    }

    public List<ProcessRecord> getPackageProcessAsUser(String packageName, int userId) {
        int appId = BPackageManagerService.get().getAppId(packageName);
        if (appId < 0) {
            return new ArrayList<>();
        }
        int processUid = BUserHandle.getUid(userId, appId);
        synchronized (mProcessLock) {
            Map<String, ProcessRecord> process = mProcessMap.get(processUid);
            if (process == null)
                return new ArrayList<>();
            List<ProcessRecord> packageProcesses = new ArrayList<>();
            for (ProcessRecord processRecord : process.values()) {
                if (packageName.equals(processRecord.getPackageName())) {
                    packageProcesses.add(processRecord);
                }
            }
            return packageProcesses;
        }
    }

    private static String getProcessKey(String packageName, String processName) {
        return packageName.length() + ":" + packageName + processName;
    }

    public int getBUidByPidOrPackageName(int pid, String packageName) {
        ProcessRecord callingProcess = findProcessByPid(pid);
        if (callingProcess == null) {
            return BPackageManagerService.get().getAppId(packageName);
        }
        return BUserHandle.getAppId(callingProcess.buid);
    }

    public int getUserIdByCallingPid(int callingPid) {
        ProcessRecord callingProcess = findProcessByPid(callingPid);
        if (callingProcess == null) {
            return 0;
        }
        return callingProcess.userId;
    }

    public ProcessRecord findProcessByPid(int pid) {
        synchronized (mProcessLock) {
            for (ProcessRecord processRecord : mPidsSelfLocked) {
                if (processRecord.pid == pid)
                    return processRecord;
            }
            return null;
        }
    }

    private static String getProcessName(Context context, int pid) {
        if (context != null) {
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                List<ActivityManager.RunningAppProcessInfo> runningAppProcesses = am.getRunningAppProcesses();
                if (runningAppProcesses != null) {
                    for (ActivityManager.RunningAppProcessInfo info : runningAppProcesses) {
                        if (info.pid == pid) {
                            return info.processName;
                        }
                    }
                }
            }
        }
        ProcessRecord record = BProcessManagerService.get().findProcessByPid(pid);
        return record != null ? record.processName : null;
    }

    public static int getPid(Context context, String processName) {
        try {
            if (context == null || processName == null) {
                return -1;
            }
            ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager == null) {
                return -1;
            }
            List<ActivityManager.RunningAppProcessInfo> runningAppProcesses = manager.getRunningAppProcesses();
            if (runningAppProcesses == null) {
                return -1;
            }
            for (ActivityManager.RunningAppProcessInfo runningAppProcess : runningAppProcesses) {
                if (runningAppProcess.processName.equals(processName)) {
                    return runningAppProcess.pid;
                }
            }
        } catch (Throwable e) {
            e.printStackTrace();
        }
        return -1;
    }

    private static void createProc(ProcessRecord record) {
        File cmdline = new File(BEnvironment.getProcDir(record.bpid), "cmdline");
        try {
            BzFileUtils.writeToFile(record.processName.getBytes(), cmdline);
        } catch (IOException ignored) {
        }
    }

    private static void removeProc(ProcessRecord record) {
        BzFileUtils.deleteDir(BEnvironment.getProcDir(record.bpid));
    }

    @Override
    public void systemReady() {
        BzFileUtils.deleteDir(BEnvironment.getProcDir());
    }
}
