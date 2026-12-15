package top.niunaijun.blackbox.core.system.pm;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/** A scoped snapshot of one package's enabled-state overrides. */
final class PackageEnabledStateSnapshot {
    private final String packageName;
    private final Integer userId;
    private final Map<Integer, Map<String, Integer>> packageStates;
    private final Map<Integer, Map<String, Integer>> componentStates;

    private PackageEnabledStateSnapshot(String packageName, Integer userId,
                                        Map<Integer, Map<String, Integer>> packageStates,
                                        Map<Integer, Map<String, Integer>> componentStates) {
        this.packageName = packageName;
        this.userId = userId;
        this.packageStates = copyStates(packageStates);
        this.componentStates = copyStates(componentStates);
    }

    static PackageEnabledStateSnapshot fromPersisted(String packageName, Integer userId,
                                                       Map<Integer, Map<String, Integer>> packageStates,
                                                       Map<Integer, Map<String, Integer>> componentStates) {
        if (!isValidPackageName(packageName) || (userId != null && userId < 0)
                || !containsOnlySnapshotEntries(packageStates, packageName, userId, false)
                || !containsOnlySnapshotEntries(componentStates, packageName, userId, true)) {
            throw new IllegalArgumentException("Invalid enabled-state snapshot");
        }
        return new PackageEnabledStateSnapshot(packageName, userId, packageStates, componentStates);
    }

    static PackageEnabledStateSnapshot capture(
            Map<Integer, Map<String, Integer>> packageStates,
            Map<Integer, Map<String, Integer>> componentStates,
            String packageName, Integer userId) {
        return new PackageEnabledStateSnapshot(packageName, userId,
                captureStates(packageStates, packageName, userId, false),
                captureStates(componentStates, packageName, userId, true));
    }

    String getPackageName() {
        return packageName;
    }

    Integer getUserId() {
        return userId;
    }

    boolean restore(Map<Integer, Map<String, Integer>> targetPackageStates,
                    Map<Integer, Map<String, Integer>> targetComponentStates) {
        boolean changed = restoreStates(targetPackageStates, packageStates, packageName, userId, false);
        changed |= restoreStates(targetComponentStates, componentStates, packageName, userId, true);
        return changed;
    }

    boolean recover(boolean packageInstalled,
                    Map<Integer, Map<String, Integer>> targetPackageStates,
                    Map<Integer, Map<String, Integer>> targetComponentStates) {
        if (!packageInstalled) {
            return restore(targetPackageStates, targetComponentStates);
        }
        boolean changed = removeMatchingStates(targetPackageStates, packageName, userId, false);
        changed |= removeMatchingStates(targetComponentStates, packageName, userId, true);
        return changed;
    }

    Map<Integer, Map<String, Integer>> getPackageStates() {
        return copyStates(packageStates);
    }

    Map<Integer, Map<String, Integer>> getComponentStates() {
        return copyStates(componentStates);
    }

    private static Map<Integer, Map<String, Integer>> captureStates(
            Map<Integer, Map<String, Integer>> states, String packageName, Integer userId,
            boolean componentStates) {
        Map<Integer, Map<String, Integer>> snapshot = new HashMap<>();
        for (Map.Entry<Integer, Map<String, Integer>> userEntry : states.entrySet()) {
            if (userId != null && !userId.equals(userEntry.getKey())) {
                continue;
            }
            Map<String, Integer> matchedStates = new HashMap<>();
            for (Map.Entry<String, Integer> stateEntry : userEntry.getValue().entrySet()) {
                if (matches(stateEntry.getKey(), packageName, componentStates)) {
                    matchedStates.put(stateEntry.getKey(), stateEntry.getValue());
                }
            }
            if (!matchedStates.isEmpty()) {
                snapshot.put(userEntry.getKey(), matchedStates);
            }
        }
        return snapshot;
    }

    private static boolean removeMatchingStates(Map<Integer, Map<String, Integer>> target,
                                                String packageName, Integer userId,
                                                boolean componentStates) {
        Set<Integer> users = new HashSet<>();
        if (userId == null) {
            users.addAll(target.keySet());
        } else {
            users.add(userId);
        }
        boolean changed = false;
        for (Integer currentUserId : users) {
            Map<String, Integer> userStates = target.get(currentUserId);
            if (userStates == null) {
                continue;
            }
            Iterator<String> keys = userStates.keySet().iterator();
            while (keys.hasNext()) {
                if (matches(keys.next(), packageName, componentStates)) {
                    keys.remove();
                    changed = true;
                }
            }
            if (userStates.isEmpty()) {
                target.remove(currentUserId);
            }
        }
        return changed;
    }

    private static boolean restoreStates(Map<Integer, Map<String, Integer>> target,
                                         Map<Integer, Map<String, Integer>> snapshot,
                                         String packageName, Integer userId,
                                         boolean componentStates) {
        Set<Integer> users = new HashSet<>();
        if (userId == null) {
            users.addAll(target.keySet());
            users.addAll(snapshot.keySet());
        } else {
            users.add(userId);
        }

        boolean changed = false;
        for (Integer currentUserId : users) {
            Map<String, Integer> userStates = target.get(currentUserId);
            Map<String, Integer> expectedStates = snapshot.get(currentUserId);
            Map<String, Integer> currentMatchingStates = new HashMap<>();
            if (userStates != null) {
                for (Map.Entry<String, Integer> stateEntry : userStates.entrySet()) {
                    if (matches(stateEntry.getKey(), packageName, componentStates)) {
                        currentMatchingStates.put(stateEntry.getKey(), stateEntry.getValue());
                    }
                }
            }
            if (currentMatchingStates.equals(expectedStates == null
                    ? java.util.Collections.<String, Integer>emptyMap() : expectedStates)) {
                continue;
            }

            changed = true;
            if (userStates != null) {
                Iterator<String> keys = userStates.keySet().iterator();
                while (keys.hasNext()) {
                    if (matches(keys.next(), packageName, componentStates)) {
                        keys.remove();
                    }
                }
            }
            if (expectedStates != null && !expectedStates.isEmpty()) {
                if (userStates == null) {
                    userStates = new HashMap<>();
                    target.put(currentUserId, userStates);
                }
                userStates.putAll(expectedStates);
            }
            if (userStates != null && userStates.isEmpty()) {
                target.remove(currentUserId);
            }
        }
        return changed;
    }

    private static Map<Integer, Map<String, Integer>> copyStates(
            Map<Integer, Map<String, Integer>> states) {
        Map<Integer, Map<String, Integer>> copy = new HashMap<>();
        for (Map.Entry<Integer, Map<String, Integer>> entry : states.entrySet()) {
            copy.put(entry.getKey(), new HashMap<>(entry.getValue()));
        }
        return copy;
    }

    private static boolean containsOnlySnapshotEntries(
            Map<Integer, Map<String, Integer>> states, String packageName, Integer userId,
            boolean componentStates) {
        for (Map.Entry<Integer, Map<String, Integer>> userEntry : states.entrySet()) {
            if (userEntry.getKey() == null || userEntry.getKey() < 0
                    || (userId != null && !userId.equals(userEntry.getKey()))) {
                return false;
            }
            for (Map.Entry<String, Integer> stateEntry : userEntry.getValue().entrySet()) {
                if (stateEntry.getKey() == null || stateEntry.getValue() == null
                        || stateEntry.getValue() < 1 || stateEntry.getValue() > 4
                        || !matches(stateEntry.getKey(), packageName, componentStates)
                        || stateEntry.getKey().length() > 4096) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isValidPackageName(String packageName) {
        return packageName != null && !packageName.isEmpty() && packageName.length() <= 255
                && packageName.indexOf('/') < 0;
    }

    private static boolean matches(String key, String packageName, boolean componentState) {
        return componentState
                ? key.startsWith(packageName + "/")
                : packageName.equals(key);
    }
}
