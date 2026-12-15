package top.niunaijun.blackbox.core.system.am;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.RemoteException;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import black.android.app.job.BRJobInfo;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.system.BProcessManagerService;
import top.niunaijun.blackbox.core.system.ISystemService;
import top.niunaijun.blackbox.core.system.ProcessRecord;
import top.niunaijun.blackbox.core.system.pm.BPackageManagerService;
import top.niunaijun.blackbox.core.system.user.BUserManagerService;
import top.niunaijun.blackbox.entity.JobRecord;
import top.niunaijun.blackbox.proxy.ProxyManifest;
import top.niunaijun.blackbox.utils.Slog;


public class BJobManagerService extends IBJobManagerService.Stub implements ISystemService {
    private static final BJobManagerService sService = new BJobManagerService();
    private static final String TAG = "BJobManagerService";
    private final Map<String, JobRecord> mJobRecords = new HashMap<>();

    public static BJobManagerService get() {
        return sService;
    }

    @Override
    public JobInfo schedule(JobInfo info, int userId) throws RemoteException {
        if (info == null || info.getService() == null
                || !BUserManagerService.get().exists(userId)) {
            return null;
        }
        ComponentName componentName = info.getService();
        Intent intent = new Intent();
        intent.setComponent(componentName);
        ResolveInfo resolveInfo = BPackageManagerService.get().resolveService(intent, PackageManager.GET_META_DATA, null, userId);
        if (resolveInfo == null) {
            return null;
        }
        ServiceInfo serviceInfo = resolveInfo.serviceInfo;
        ProcessRecord processRecord = BProcessManagerService.get().findProcessRecord(serviceInfo.packageName, serviceInfo.processName, userId);
        if (processRecord == null) {
            processRecord = BProcessManagerService.get().
                    startProcessLocked(serviceInfo.packageName, serviceInfo.processName, userId, -1, Binder.getCallingPid());
            if (processRecord == null) {
                throw new RuntimeException(
                        "Unable to create Process " + serviceInfo.processName);
            }
        }
        return scheduleJob(processRecord, info, serviceInfo);
    }

    @Override
    public JobRecord queryJobRecord(String processName, int jobId, int userId) throws RemoteException {
        synchronized (mJobRecords) {
            return mJobRecords.get(formatKey(processName, jobId, userId));
        }
    }

    public JobInfo scheduleJob(ProcessRecord processRecord, JobInfo info, ServiceInfo serviceInfo) {
        JobRecord jobRecord = new JobRecord();
        jobRecord.mJobInfo = info;
        jobRecord.mServiceInfo = serviceInfo;

        BRJobInfo.get(info)._set_service(new ComponentName(BlackBoxCore.getHostPkg(), ProxyManifest.getProxyJobService(processRecord.bpid)));
        synchronized (mJobRecords) {
            if (!BUserManagerService.get().exists(processRecord.userId)) {
                return null;
            }
            mJobRecords.put(formatKey(processRecord.processName, info.getId(), processRecord.userId), jobRecord);
        }
        return info;
    }

    @Override
    public void cancelAll(String processName, int userId) throws RemoteException {
        if (TextUtils.isEmpty(processName)) return;
        cancelMatchingJobs(processName, userId);
    }

    public void cancelUserJobs(int userId) {
        cancelMatchingJobs(null, userId);
    }

    private void cancelMatchingJobs(String processName, int userId) {
        String prefix = processName == null
                ? userId + ":"
                : formatProcessPrefix(processName, userId);
        List<JobRecord> recordsToCancel = new ArrayList<>();
        synchronized (mJobRecords) {
            Iterator<Map.Entry<String, JobRecord>> records = mJobRecords.entrySet().iterator();
            while (records.hasNext()) {
                Map.Entry<String, JobRecord> entry = records.next();
                if (!entry.getKey().startsWith(prefix)) {
                    continue;
                }
                recordsToCancel.add(entry.getValue());
                records.remove();
            }
        }
        for (JobRecord record : recordsToCancel) {
            cancelHostJob(record);
        }
    }

    @Override
    public int cancel(String processName, int jobId, int userId) throws RemoteException {
        JobRecord record;
        synchronized (mJobRecords) {
            record = mJobRecords.remove(formatKey(processName, jobId, userId));
        }
        return record != null && cancelHostJob(record) ? jobId : -1;
    }

    private static String formatProcessPrefix(String processName, int userId) {
        return userId + ":" + processName.length() + ":" + processName + ":";
    }

    private static String formatKey(String processName, int jobId, int userId) {
        return formatProcessPrefix(processName, userId) + jobId;
    }

    private static boolean cancelHostJob(JobRecord record) {
        if (record == null || record.mJobInfo == null || record.mJobInfo.getService() == null) {
            return false;
        }
        int jobId = record.mJobInfo.getId();
        try {
            Context context = BlackBoxCore.getContext();
            JobScheduler scheduler = context == null ? null
                    : (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler == null) {
                Slog.w(TAG, "Cannot cancel host job " + jobId + ": JobScheduler is unavailable");
                return false;
            }
            List<JobInfo> pendingJobs = scheduler.getAllPendingJobs();
            for (JobInfo pendingJob : pendingJobs) {
                if (pendingJob.getId() == jobId) {
                    if (!record.mJobInfo.getService().equals(pendingJob.getService())) {
                        return false;
                    }
                    scheduler.cancel(jobId);
                    return true;
                }
            }
            return false;
        } catch (RuntimeException error) {
            Slog.w(TAG, "Could not cancel host job " + jobId, error);
            return false;
        }
    }

    @Override
    public void systemReady() {

    }
}
