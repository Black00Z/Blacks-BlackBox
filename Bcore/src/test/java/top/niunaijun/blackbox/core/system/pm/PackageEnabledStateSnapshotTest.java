package top.niunaijun.blackbox.core.system.pm;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PackageEnabledStateSnapshotTest {
    private static final String PACKAGE = "example.target";

    @Test
    public void allUserScopeRestoresPackageAndComponentOverrides() {
        Map<Integer, Map<String, Integer>> packages = new HashMap<>();
        Map<Integer, Map<String, Integer>> components = new HashMap<>();
        put(packages, 0, PACKAGE, 1);
        put(packages, 10, PACKAGE, 2);
        put(components, 0, PACKAGE + "/.MainActivity", 2);
        put(components, 10, PACKAGE + "/.WorkerService", 1);
        PackageEnabledStateSnapshot snapshot = PackageEnabledStateSnapshot.capture(
                packages, components, PACKAGE, null);

        packages.get(0).remove(PACKAGE);
        packages.get(10).remove(PACKAGE);
        components.get(0).clear();
        components.get(10).clear();

        assertTrue(snapshot.restore(packages, components));
        assertEquals(Integer.valueOf(1), packages.get(0).get(PACKAGE));
        assertEquals(Integer.valueOf(2), packages.get(10).get(PACKAGE));
        assertEquals(Integer.valueOf(2), components.get(0).get(PACKAGE + "/.MainActivity"));
        assertEquals(Integer.valueOf(1), components.get(10).get(PACKAGE + "/.WorkerService"));
    }

    @Test
    public void oneUserScopeRestoresOnlyThatUser() {
        Map<Integer, Map<String, Integer>> packages = new HashMap<>();
        Map<Integer, Map<String, Integer>> components = new HashMap<>();
        put(packages, 0, PACKAGE, 1);
        put(packages, 10, PACKAGE, 2);
        put(components, 0, PACKAGE + "/.MainActivity", 1);
        put(components, 10, PACKAGE + "/.MainActivity", 2);
        PackageEnabledStateSnapshot snapshot = PackageEnabledStateSnapshot.capture(
                packages, components, PACKAGE, 0);

        packages.get(0).remove(PACKAGE);
        components.get(0).remove(PACKAGE + "/.MainActivity");
        packages.get(10).put(PACKAGE, 3);
        components.get(10).put(PACKAGE + "/.MainActivity", 3);

        assertTrue(snapshot.restore(packages, components));
        assertEquals(Integer.valueOf(1), packages.get(0).get(PACKAGE));
        assertEquals(Integer.valueOf(1), components.get(0).get(PACKAGE + "/.MainActivity"));
        assertEquals(Integer.valueOf(3), packages.get(10).get(PACKAGE));
        assertEquals(Integer.valueOf(3), components.get(10).get(PACKAGE + "/.MainActivity"));
    }

    @Test
    public void restorePreservesUnrelatedPackagesAndComponents() {
        Map<Integer, Map<String, Integer>> packages = new HashMap<>();
        Map<Integer, Map<String, Integer>> components = new HashMap<>();
        put(packages, 0, PACKAGE, 1);
        put(packages, 0, "example.other", 2);
        put(components, 0, PACKAGE + "/.MainActivity", 1);
        put(components, 0, "example.other/.MainActivity", 2);
        PackageEnabledStateSnapshot snapshot = PackageEnabledStateSnapshot.capture(
                packages, components, PACKAGE, null);

        packages.get(0).remove(PACKAGE);
        components.get(0).remove(PACKAGE + "/.MainActivity");
        packages.get(0).put("example.other", 3);
        components.get(0).put("example.other/.MainActivity", 3);

        assertTrue(snapshot.restore(packages, components));
        assertEquals(Integer.valueOf(1), packages.get(0).get(PACKAGE));
        assertEquals(Integer.valueOf(1), components.get(0).get(PACKAGE + "/.MainActivity"));
        assertEquals(Integer.valueOf(3), packages.get(0).get("example.other"));
        assertEquals(Integer.valueOf(3), components.get(0).get("example.other/.MainActivity"));
    }

    @Test
    public void restoreRemovesMatchingOverridesIntroducedAfterSnapshot() {
        Map<Integer, Map<String, Integer>> packages = new HashMap<>();
        Map<Integer, Map<String, Integer>> components = new HashMap<>();
        PackageEnabledStateSnapshot snapshot = PackageEnabledStateSnapshot.capture(
                packages, components, PACKAGE, null);

        put(packages, 0, PACKAGE, 1);
        put(components, 0, PACKAGE + "/.MainActivity", 2);
        put(packages, 10, PACKAGE, 2);
        put(components, 10, PACKAGE + "/.WorkerService", 1);

        assertTrue(snapshot.restore(packages, components));
        assertFalse(packages.containsKey(0));
        assertFalse(components.containsKey(0));
        assertFalse(packages.containsKey(10));
        assertFalse(components.containsKey(10));
    }

    @Test
    public void restoreReportsNoChangeWhenCleanupHadNoEffect() {
        Map<Integer, Map<String, Integer>> packages = new HashMap<>();
        Map<Integer, Map<String, Integer>> components = new HashMap<>();
        put(packages, 0, "example.other", 1);
        put(components, 0, "example.other/.MainActivity", 2);
        PackageEnabledStateSnapshot snapshot = PackageEnabledStateSnapshot.capture(
                packages, components, PACKAGE, null);

        assertFalse(snapshot.restore(packages, components));
        assertEquals(Integer.valueOf(1), packages.get(0).get("example.other"));
        assertEquals(Integer.valueOf(2), components.get(0).get("example.other/.MainActivity"));
    }

    @Test
    public void snapshotRoundTripPreservesTransactionScopeAndOverrides() {
        Map<Integer, Map<String, Integer>> packages = new HashMap<>();
        Map<Integer, Map<String, Integer>> components = new HashMap<>();
        put(packages, 0, PACKAGE, 1);
        put(components, 0, PACKAGE + "/.MainActivity", 2);
        PackageEnabledStateSnapshot snapshot = PackageEnabledStateSnapshot.capture(
                packages, components, PACKAGE, 0);
        PackageEnabledStateSnapshot restored = PackageEnabledStateSnapshot.fromPersisted(
                snapshot.getPackageName(), snapshot.getUserId(), snapshot.getPackageStates(),
                snapshot.getComponentStates());

        packages.get(0).clear();
        components.get(0).clear();
        assertTrue(restored.restore(packages, components));
        assertEquals(Integer.valueOf(1), packages.get(0).get(PACKAGE));
        assertEquals(Integer.valueOf(2), components.get(0).get(PACKAGE + "/.MainActivity"));
    }

    @Test
    public void committedInstallRecoveryClearsStaleOverrides() {
        Map<Integer, Map<String, Integer>> packages = new HashMap<>();
        Map<Integer, Map<String, Integer>> components = new HashMap<>();
        put(packages, 0, PACKAGE, 1);
        put(packages, 10, PACKAGE, 2);
        put(packages, 0, "example.other", 2);
        put(components, 0, PACKAGE + "/.MainActivity", 1);
        put(components, 10, PACKAGE + "/.WorkerService", 2);
        put(components, 0, "example.other/.MainActivity", 1);
        PackageEnabledStateSnapshot snapshot = PackageEnabledStateSnapshot.capture(
                packages, components, PACKAGE, null);

        assertTrue(snapshot.recover(true, packages, components));
        assertFalse(packages.containsKey(0) && packages.get(0).containsKey(PACKAGE));
        assertFalse(packages.containsKey(10) && packages.get(10).containsKey(PACKAGE));
        assertFalse(components.containsKey(0) && components.get(0).containsKey(PACKAGE + "/.MainActivity"));
        assertFalse(components.containsKey(10) && components.get(10).containsKey(PACKAGE + "/.WorkerService"));
        assertEquals(Integer.valueOf(2), packages.get(0).get("example.other"));
        assertEquals(Integer.valueOf(1), components.get(0).get("example.other/.MainActivity"));
    }

    @Test
    public void uncommittedInstallRecoveryRestoresSnapshotAndPreservesOtherPackages() {
        Map<Integer, Map<String, Integer>> packages = new HashMap<>();
        Map<Integer, Map<String, Integer>> components = new HashMap<>();
        put(packages, 0, PACKAGE, 1);
        put(packages, 0, "example.other", 2);
        put(components, 0, PACKAGE + "/.MainActivity", 2);
        put(components, 0, "example.other/.MainActivity", 1);
        PackageEnabledStateSnapshot snapshot = PackageEnabledStateSnapshot.capture(
                packages, components, PACKAGE, null);
        packages.get(0).remove(PACKAGE);
        components.get(0).remove(PACKAGE + "/.MainActivity");
        put(packages, 10, PACKAGE, 2);
        put(components, 10, PACKAGE + "/.WorkerService", 1);
        packages.get(0).put("example.other", 3);

        assertTrue(snapshot.recover(false, packages, components));
        assertEquals(Integer.valueOf(1), packages.get(0).get(PACKAGE));
        assertEquals(Integer.valueOf(2), components.get(0).get(PACKAGE + "/.MainActivity"));
        assertFalse(packages.containsKey(10) && packages.get(10).containsKey(PACKAGE));
        assertFalse(components.containsKey(10) && components.get(10).containsKey(PACKAGE + "/.WorkerService"));
        assertEquals(Integer.valueOf(3), packages.get(0).get("example.other"));
        assertEquals(Integer.valueOf(1), components.get(0).get("example.other/.MainActivity"));
    }

    @Test
    public void committedPerUserRecoveryLeavesOtherUsersUntouched() {
        Map<Integer, Map<String, Integer>> packages = new HashMap<>();
        Map<Integer, Map<String, Integer>> components = new HashMap<>();
        put(packages, 0, PACKAGE, 1);
        put(packages, 10, PACKAGE, 2);
        put(packages, 10, "example.other", 1);
        put(components, 0, PACKAGE + "/.MainActivity", 1);
        put(components, 10, PACKAGE + "/.MainActivity", 2);
        PackageEnabledStateSnapshot snapshot = PackageEnabledStateSnapshot.capture(
                packages, components, PACKAGE, 0);

        assertTrue(snapshot.recover(true, packages, components));
        assertFalse(packages.containsKey(0) && packages.get(0).containsKey(PACKAGE));
        assertFalse(components.containsKey(0));
        assertEquals(Integer.valueOf(2), packages.get(10).get(PACKAGE));
        assertEquals(Integer.valueOf(2), components.get(10).get(PACKAGE + "/.MainActivity"));
        assertEquals(Integer.valueOf(1), packages.get(10).get("example.other"));
    }

    private static void put(Map<Integer, Map<String, Integer>> states, int userId,
                            String key, int state) {
        Map<String, Integer> userStates = states.get(userId);
        if (userStates == null) {
            userStates = new HashMap<>();
            states.put(userId, userStates);
        }
        userStates.put(key, state);
    }
}
