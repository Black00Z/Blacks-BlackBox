package top.niunaijun.blackbox.core.system.am;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.Log;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.IEmpty;
import top.niunaijun.blackbox.core.system.BProcessManagerService;
import top.niunaijun.blackbox.core.system.ProcessRecord;
import top.niunaijun.blackbox.core.system.pm.BPackageManagerService;
import top.niunaijun.blackbox.entity.UnbindRecord;
import top.niunaijun.blackbox.entity.am.RunningServiceInfo;
import top.niunaijun.blackbox.proxy.ProxyManifest;
import top.niunaijun.blackbox.proxy.record.ProxyServiceRecord;


@SuppressLint("NewApi")
public class ActiveServices {
    public static final String TAG = "ActiveServices";

    private final Map<Intent.FilterComparison, RunningServiceRecord> mRunningServiceRecords = new HashMap<>();
    private final Map<IBinder, RunningServiceRecord> mRunningTokens = new HashMap<>();
    private final Map<IBinder, Map<Intent.FilterComparison, ConnectedServiceRecord>> mConnectedServices = new HashMap<>();

    public synchronized void clear() {
        mRunningServiceRecords.clear();
        mRunningTokens.clear();
        mConnectedServices.clear();
    }

    public ComponentName startService(Intent intent, String resolvedType, boolean requireForeground, int userId) {
        ResolveInfo resolveInfo = resolveService(intent, resolvedType, userId);
        if (resolveInfo == null)
            return null;

        ServiceInfo serviceInfo = resolveInfo.serviceInfo;
        ProcessRecord processRecord = BProcessManagerService.get().startProcessLocked(serviceInfo.packageName, serviceInfo.processName, userId, -1, Binder.getCallingPid());
        if (processRecord == null) {
            throw new RuntimeException("Unable to create " + serviceInfo.name);
        }
        final Intent stubServiceIntent;
        synchronized (this) {
            RunningServiceRecord runningServiceRecord = getOrCreateRunningServiceRecord(intent);
            runningServiceRecord.mServiceInfo = serviceInfo;
            runningServiceRecord.getAndIncrementStartId();
            stubServiceIntent = createStubServiceIntent(intent, serviceInfo, processRecord, runningServiceRecord);
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    BlackBoxCore.getContext().startService(stubServiceIntent);
                } catch (Throwable e) {
                    e.printStackTrace();
                }
            }
        }).start();
        return new ComponentName(serviceInfo.packageName, serviceInfo.name);
    }

    public int stopService(Intent intent, String resolvedType, int userId) {

        synchronized (this) {
            RunningServiceRecord runningServiceRecord = findRunningServiceRecord(intent);
            if (runningServiceRecord == null) {
                return 0;
            }
            if (runningServiceRecord.mBindCount.get() > 0) {
                Log.d(TAG, "There are also connections");
                return 0;
            }
            runningServiceRecord.mStartId.set(0);
            ResolveInfo resolveInfo = resolveService(intent, resolvedType, userId);
            if (resolveInfo == null)
                return 0;
            ServiceInfo serviceInfo = resolveInfo.serviceInfo;
            ProcessRecord processRecord = BProcessManagerService.get().startProcessLocked(serviceInfo.packageName, serviceInfo.processName, userId, -1, Binder.getCallingPid());
            if (processRecord == null) {
                return 0;
            }
            try {
                final ProcessRecord targetProcess = processRecord;
                new Thread(() -> {
                    try {
                        targetProcess.bActivityThread.stopService(intent);
                    } catch (RemoteException error) {
                        Log.w(TAG, "Failed to stop guest service " + serviceInfo.name, error);
                    }
                }, "BlackBox-StopService").start();
            } catch (RuntimeException error) {
                Log.w(TAG, "Failed to schedule guest service stop " + serviceInfo.name, error);
                return 0;
            }
            return 1;
        }
    }

    public Intent bindService(Intent intent, final IBinder binder, String resolvedType, int userId) {
        ResolveInfo resolveInfo = resolveService(intent, resolvedType, userId);
        if (resolveInfo == null)
            return intent;
        ServiceInfo serviceInfo = resolveInfo.serviceInfo;
        ProcessRecord processRecord = BProcessManagerService.get().startProcessLocked(
                serviceInfo.packageName,
                serviceInfo.processName,
                userId,
                -1, Binder.getCallingPid());

        if (processRecord == null) {
            throw new RuntimeException("Unable to create " + serviceInfo.name);
        }

        synchronized (this) {
            RunningServiceRecord runningServiceRecord = getOrCreateRunningServiceRecord(intent);
            runningServiceRecord.mServiceInfo = serviceInfo;

            if (binder != null) {
                Map<Intent.FilterComparison, ConnectedServiceRecord> connections = mConnectedServices.get(binder);
                if (connections == null) {
                    try {
                        binder.linkToDeath(new IBinder.DeathRecipient() {
                            @Override
                            public void binderDied() {
                                binder.unlinkToDeath(this, 0);
                                synchronized (ActiveServices.this) {
                                    Map<Intent.FilterComparison, ConnectedServiceRecord> disconnected =
                                            mConnectedServices.remove(binder);
                                    if (disconnected != null) {
                                        for (ConnectedServiceRecord connection : disconnected.values()) {
                                            RunningServiceRecord runningService = findRunningServiceRecord(connection.mIntent);
                                            if (runningService != null) {
                                                for (int i = 0; i < connection.mReferenceCount; i++) {
                                                    runningService.decrementBindCountAndGet();
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }, 0);
                    } catch (RemoteException e) {
                        Log.w(TAG, "Service connection binder is already dead", e);
                        return createStubServiceIntent(intent, serviceInfo, processRecord, runningServiceRecord);
                    }
                    connections = new HashMap<>();
                    mConnectedServices.put(binder, connections);
                }

                Intent.FilterComparison connectionKey = new Intent.FilterComparison(intent);
                ConnectedServiceRecord connectedService = connections.get(connectionKey);
                if (connectedService == null) {
                    connectedService = new ConnectedServiceRecord();
                    connectedService.mIntent = intent;
                    connections.put(connectionKey, connectedService);
                }
                connectedService.mReferenceCount++;
                runningServiceRecord.incrementBindCountAndGet();
            }
            return createStubServiceIntent(intent, serviceInfo, processRecord, runningServiceRecord);
        }
    }

    public void unbindService(IBinder binder, int userId) {
        synchronized (this) {
            Map<Intent.FilterComparison, ConnectedServiceRecord> connections = mConnectedServices.remove(binder);
            if (connections == null) {
                return;
            }
            for (ConnectedServiceRecord connection : connections.values()) {
                RunningServiceRecord runningServiceRecord = findRunningServiceRecord(connection.mIntent);
                if (runningServiceRecord == null) {
                    continue;
                }
                for (int i = 0; i < connection.mReferenceCount; i++) {
                    runningServiceRecord.decrementBindCountAndGet();
                }
            }
        }
    }

    public void stopServiceToken(ComponentName className, IBinder token, int userId) {
        RunningServiceRecord runningServiceByToken;
        synchronized (this) {
            runningServiceByToken = findRunningServiceByToken(token);
        }
        if (runningServiceByToken != null) {
            stopService(runningServiceByToken.mIntent, null, userId);
        }
    }

    public void onStartCommand(Intent proxyIntent, int userId) {
    }

    public void onServiceDestroy(Intent proxyIntent, int userId) {
        if (proxyIntent == null)
            return;
        synchronized (this) {
            ProxyServiceRecord proxyServiceRecord = ProxyServiceRecord.create(proxyIntent);
            if (proxyServiceRecord.mServiceIntent != null) {
                proxyIntent = proxyServiceRecord.mServiceIntent;
            }
            RunningServiceRecord remove = mRunningServiceRecords.remove(new Intent.FilterComparison(proxyIntent));
            if (remove != null) {
                mRunningTokens.remove(remove);
            }
        }
    }

    public synchronized UnbindRecord onServiceUnbind(Intent proxyIntent, int userId) throws RemoteException {
        if (proxyIntent == null)
            return null;
        ProxyServiceRecord proxyServiceRecord = ProxyServiceRecord.create(proxyIntent);
        ComponentName component = proxyServiceRecord.mServiceIntent.getComponent();

        RunningServiceRecord runningServiceRecord = findRunningServiceRecord(proxyServiceRecord.mServiceIntent);
        if (runningServiceRecord == null)
            return null;
        UnbindRecord record = new UnbindRecord();
        record.setComponentName(component);
        record.setBindCount(runningServiceRecord.mBindCount.get());
        record.setStartId(runningServiceRecord.mStartId.get());
        return record;
    }

    private Intent createStubServiceIntent(Intent targetIntent, ServiceInfo serviceInfo, ProcessRecord processRecord, RunningServiceRecord runningServiceRecord) {
        Intent stub = new Intent();
        ComponentName stubComp = new ComponentName(BlackBoxCore.getHostPkg(), ProxyManifest.getProxyService(processRecord.bpid));
        stub.setComponent(stubComp);
        stub.setAction(UUID.randomUUID().toString());
        ProxyServiceRecord.saveStub(stub, targetIntent, serviceInfo, runningServiceRecord, processRecord.userId, runningServiceRecord.mStartId.get());
        return stub;
    }

    private synchronized RunningServiceRecord getOrCreateRunningServiceRecord(Intent intent) {
        RunningServiceRecord runningServiceRecord = findRunningServiceRecord(intent);
        if (runningServiceRecord == null) {
            runningServiceRecord = new RunningServiceRecord();
            runningServiceRecord.mIntent = intent;
            mRunningServiceRecords.put(new Intent.FilterComparison(intent), runningServiceRecord);
            mRunningTokens.put(runningServiceRecord, runningServiceRecord);
        }
        return runningServiceRecord;
    }

    private synchronized RunningServiceRecord findRunningServiceRecord(Intent intent) {
        return mRunningServiceRecords.get(new Intent.FilterComparison(intent));
    }

    private synchronized RunningServiceRecord findRunningServiceByToken(IBinder token) {
        return mRunningTokens.get(token);
    }

    public synchronized RunningServiceInfo getRunningServiceInfo(String callerPackage, int userId) {
        RunningServiceInfo info = new RunningServiceInfo();
        ActivityManager manager = (ActivityManager)
                BlackBoxCore.getContext().getSystemService(Context.ACTIVITY_SERVICE);
        if (manager == null) {
            return info;
        }
        List<ActivityManager.RunningServiceInfo> runningServices = manager.getRunningServices(Integer.MAX_VALUE);
        if (runningServices == null) {
            return info;
        }
        Map<Integer, ActivityManager.RunningServiceInfo> serviceInfoMap = new HashMap<>();
        for (ActivityManager.RunningServiceInfo runningService : runningServices) {
            serviceInfoMap.put(runningService.pid, runningService);
        }

        for (RunningServiceRecord value : mRunningServiceRecords.values()) {
            ServiceInfo serviceInfo = value.mServiceInfo;
            ProcessRecord processRecord = BProcessManagerService.get().findProcessRecord(callerPackage, serviceInfo.processName, userId);
            if (processRecord == null)
                continue;
            ActivityManager.RunningServiceInfo runningServiceInfo = serviceInfoMap.get(processRecord.pid);
            if (runningServiceInfo != null) {
                runningServiceInfo.process = processRecord.processName;
                runningServiceInfo.service = new ComponentName(serviceInfo.packageName, serviceInfo.name);
                info.mRunningServiceInfoList.add(runningServiceInfo);
            }
        }
        return info;
    }

    public IBinder peekService(Intent intent, String resolvedType, int userId) {
        ResolveInfo resolveInfo = resolveService(intent, resolvedType, userId);
        if (resolveInfo == null)
            return null;
        ProcessRecord processRecord =
                BProcessManagerService.get().findProcessRecord(resolveInfo.serviceInfo.packageName, resolveInfo.serviceInfo.processName, userId);
        if (processRecord == null)
            return null;
        try {
            return processRecord.bActivityThread.peekService(intent);
        } catch (RemoteException e) {
            e.printStackTrace();
        }
        return null;
    }

    private ResolveInfo resolveService(Intent intent, String resolvedType, int userId) {
        return BPackageManagerService.get().resolveService(intent, 0, resolvedType, userId);
    }

    public static class RunningServiceRecord extends IEmpty.Stub {
        
        private final AtomicInteger mStartId = new AtomicInteger(1);
        private final AtomicInteger mBindCount = new AtomicInteger(0);
        
        private ServiceInfo mServiceInfo;
        private Intent mIntent;

        public int getAndIncrementStartId() {
            return mStartId.getAndIncrement();
        }

        public int decrementBindCountAndGet() {
            while (true) {
                int current = mBindCount.get();
                if (current <= 0 || mBindCount.compareAndSet(current, current - 1)) {
                    return Math.max(0, current - 1);
                }
            }
        }

        public int incrementBindCountAndGet() {
            return mBindCount.incrementAndGet();
        }
    }

    public static class ConnectedServiceRecord {
        private Intent mIntent;
        private int mReferenceCount;
    }
}
