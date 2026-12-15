package top.niunaijun.blackbox.core.system.pm;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/** Reconstructs allocation state from package settings when uid.conf is missing or damaged. */
final class AppIdRegistryRebuilder {
    static final class PackageRecord {
        final String packageName;
        final int appId;
        final String sharedUserName;

        PackageRecord(String packageName, int appId, String sharedUserName) {
            if (packageName == null || packageName.isEmpty() || appId < 0) {
                throw new IllegalArgumentException("Invalid persisted package identity");
            }
            this.packageName = packageName;
            this.appId = appId;
            this.sharedUserName = sharedUserName == null || sharedUserName.isEmpty()
                    ? null : sharedUserName;
        }
    }

    static final class Result {
        final Map<String, Integer> appIdCounters;
        final Map<String, Integer> sharedUserAppIds;
        final int maximumCounter;

        private Result(Map<String, Integer> appIdCounters,
                       Map<String, Integer> sharedUserAppIds, int maximumCounter) {
            this.appIdCounters = Collections.unmodifiableMap(new HashMap<>(appIdCounters));
            this.sharedUserAppIds = Collections.unmodifiableMap(new HashMap<>(sharedUserAppIds));
            this.maximumCounter = maximumCounter;
        }
    }

    private AppIdRegistryRebuilder() {
    }

    static Result rebuild(Iterable<PackageRecord> packages, int firstApplicationUid,
                          int lastApplicationUid) {
        if (packages == null) {
            throw new IllegalArgumentException("Package records are required");
        }
        Map<String, Integer> counters = new HashMap<>();
        Map<String, Integer> sharedUserAppIds = new HashMap<>();
        Map<Integer, PackageRecord> packageByAppId = new HashMap<>();
        int maximumCounter = 0;
        for (PackageRecord record : packages) {
            if (record == null) {
                throw new IllegalArgumentException("Package records must not contain null values");
            }
            int counter = AppIdUtils.counterFromApplicationUid(
                    record.appId, firstApplicationUid, lastApplicationUid);
            if (counter >= 0) {
                PackageRecord previousOwner = packageByAppId.get(record.appId);
                if (previousOwner != null
                        && (previousOwner.sharedUserName == null
                        || !previousOwner.sharedUserName.equals(record.sharedUserName))) {
                    throw new IllegalArgumentException(
                            "Persisted packages have colliding AppIds: "
                                    + previousOwner.packageName + " and " + record.packageName);
                }
                if (previousOwner == null) {
                    packageByAppId.put(record.appId, record);
                }
                counters.put(record.packageName, counter);
                maximumCounter = Math.max(maximumCounter, counter);
            }
            if (record.sharedUserName != null) {
                Integer previousAppId = sharedUserAppIds.get(record.sharedUserName);
                if (previousAppId != null && previousAppId != record.appId) {
                    throw new IllegalArgumentException(
                            "Persisted packages disagree on shared-user AppId: "
                                    + record.sharedUserName);
                }
                if (previousAppId == null) {
                    sharedUserAppIds.put(record.sharedUserName, record.appId);
                }
            }
        }
        return new Result(counters, sharedUserAppIds, maximumCounter);
    }

    static boolean isConsistent(Map<String, Integer> storedCounters, int currentCounter,
                                Iterable<PackageRecord> packages, int firstApplicationUid,
                                int lastApplicationUid) {
        if (storedCounters == null || currentCounter < 0) {
            return false;
        }
        Result expected = rebuild(packages, firstApplicationUid, lastApplicationUid);
        if (currentCounter < expected.maximumCounter) {
            return false;
        }
        for (Map.Entry<String, Integer> entry : expected.appIdCounters.entrySet()) {
            if (!entry.getValue().equals(storedCounters.get(entry.getKey()))) {
                return false;
            }
        }
        return true;
    }
}
