package top.niunaijun.blackbox.core.system.pm;

import java.util.HashMap;
import java.util.Map;

final class AppIdRegistrySnapshot<T> {
    private final Map<String, Integer> appIds;
    private final Map<String, T> sharedUsers;
    private final int currentCounter;

    private AppIdRegistrySnapshot(Map<String, Integer> appIds, Map<String, T> sharedUsers,
                                  int currentCounter) {
        this.appIds = new HashMap<>(appIds);
        this.sharedUsers = new HashMap<>(sharedUsers);
        this.currentCounter = currentCounter;
    }

    static <T> AppIdRegistrySnapshot<T> capture(Map<String, Integer> appIds,
                                                Map<String, T> sharedUsers,
                                                int currentCounter) {
        return new AppIdRegistrySnapshot<>(appIds, sharedUsers, currentCounter);
    }

    int restore(Map<String, Integer> targetAppIds, Map<String, T> targetSharedUsers) {
        targetAppIds.clear();
        targetAppIds.putAll(appIds);
        targetSharedUsers.clear();
        targetSharedUsers.putAll(sharedUsers);
        return currentCounter;
    }
}
