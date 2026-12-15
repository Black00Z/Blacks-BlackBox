package top.niunaijun.blackbox.core.system.pm;

final class AppIdUtils {
    private AppIdUtils() {
    }

    static int toApplicationUid(int appIdCounter, int firstApplicationUid) {
        return firstApplicationUid + appIdCounter;
    }

    static int counterFromApplicationUid(int appId, int firstApplicationUid,
                                         int lastApplicationUid) {
        if (firstApplicationUid > lastApplicationUid
                || appId < firstApplicationUid || appId > lastApplicationUid) {
            return -1;
        }
        return appId - firstApplicationUid;
    }

    static boolean canAllocateNextAppId(int currentCounter, int firstApplicationUid, int lastApplicationUid) {
        return firstApplicationUid <= lastApplicationUid
                && (long) currentCounter < (long) lastApplicationUid - firstApplicationUid;
    }
}
