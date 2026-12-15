package top.niunaijun.blackbox.core.system.pm;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class AppIdRegistrySnapshotTest {
    @Test
    public void restoreRemovesFreshPackageAndSharedUserEntries() {
        Map<String, Integer> appIds = new HashMap<>();
        Map<String, String> sharedUsers = new HashMap<>();
        AppIdRegistrySnapshot<String> snapshot = AppIdRegistrySnapshot.capture(appIds, sharedUsers, 0);

        appIds.put("attempt.package", 1);
        sharedUsers.put("attempt.shared", "attempt value");
        int restoredCounter = snapshot.restore(appIds, sharedUsers);

        assertEquals(0, restoredCounter);
        assertTrue(appIds.isEmpty());
        assertTrue(sharedUsers.isEmpty());
    }

    @Test
    public void restorePreservesPreExistingEntriesAndCounter() {
        Map<String, Integer> appIds = new HashMap<>();
        appIds.put("existing.package", 17);
        Map<String, String> sharedUsers = new HashMap<>();
        String existingSharedUser = new String("existing value");
        sharedUsers.put("existing.shared", existingSharedUser);
        AppIdRegistrySnapshot<String> snapshot = AppIdRegistrySnapshot.capture(appIds, sharedUsers, 23);

        appIds.put("attempt.package", 24);
        sharedUsers.put("attempt.shared", "attempt value");
        int restoredCounter = snapshot.restore(appIds, sharedUsers);

        assertEquals(23, restoredCounter);
        assertEquals(1, appIds.size());
        assertEquals(Integer.valueOf(17), appIds.get("existing.package"));
        assertEquals(1, sharedUsers.size());
        assertSame(existingSharedUser, sharedUsers.get("existing.shared"));
    }

    @Test
    public void restoreReplacesOnlyChangesMadeAfterSnapshot() {
        Map<String, Integer> appIds = new HashMap<>();
        appIds.put("stable.package", 4);
        appIds.put("changed.package", 8);
        Map<String, String> sharedUsers = new HashMap<>();
        sharedUsers.put("stable.shared", "stable");
        sharedUsers.put("changed.shared", "before");
        AppIdRegistrySnapshot<String> snapshot = AppIdRegistrySnapshot.capture(appIds, sharedUsers, 12);

        appIds.put("changed.package", 99);
        appIds.remove("stable.package");
        appIds.put("new.package", 13);
        sharedUsers.put("changed.shared", "after");
        sharedUsers.remove("stable.shared");
        sharedUsers.put("new.shared", "attempt");
        int restoredCounter = snapshot.restore(appIds, sharedUsers);

        assertEquals(12, restoredCounter);
        assertEquals(Integer.valueOf(4), appIds.get("stable.package"));
        assertEquals(Integer.valueOf(8), appIds.get("changed.package"));
        assertFalse(appIds.containsKey("new.package"));
        assertEquals("stable", sharedUsers.get("stable.shared"));
        assertEquals("before", sharedUsers.get("changed.shared"));
        assertFalse(sharedUsers.containsKey("new.shared"));
    }

}
