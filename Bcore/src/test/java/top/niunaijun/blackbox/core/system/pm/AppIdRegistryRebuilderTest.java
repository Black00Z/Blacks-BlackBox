package top.niunaijun.blackbox.core.system.pm;

import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class AppIdRegistryRebuilderTest {
    private static final int FIRST_UID = 10000;
    private static final int LAST_UID = 19999;

    @Test
    public void rebuildUsesTheHighestPersistedPackageUidAndKeepsSharedUserIds() {
        List<AppIdRegistryRebuilder.PackageRecord> packages = new ArrayList<>();
        packages.add(new AppIdRegistryRebuilder.PackageRecord("example.one", 10003, null));
        packages.add(new AppIdRegistryRebuilder.PackageRecord("example.two", 10018, "example.shared"));
        packages.add(new AppIdRegistryRebuilder.PackageRecord("example.three", 10018, "example.shared"));
        packages.add(new AppIdRegistryRebuilder.PackageRecord("android.system", 1000, null));

        AppIdRegistryRebuilder.Result result = AppIdRegistryRebuilder.rebuild(
                packages, FIRST_UID, LAST_UID);

        assertEquals(Integer.valueOf(3), result.appIdCounters.get("example.one"));
        assertEquals(Integer.valueOf(18), result.appIdCounters.get("example.two"));
        assertEquals(Integer.valueOf(18), result.appIdCounters.get("example.three"));
        assertFalse(result.appIdCounters.containsKey("android.system"));
        assertEquals(Integer.valueOf(10018), result.sharedUserAppIds.get("example.shared"));
        assertEquals(18, result.maximumCounter);
    }

    @Test
    public void registryIsInconsistentWhenAnInstalledPackageCouldReuseAnExistingUid() {
        List<AppIdRegistryRebuilder.PackageRecord> packages = new ArrayList<>();
        packages.add(new AppIdRegistryRebuilder.PackageRecord("example.one", 10007, null));
        Map<String, Integer> incompleteRegistry = new HashMap<>();

        assertFalse(AppIdRegistryRebuilder.isConsistent(
                incompleteRegistry, 0, packages, FIRST_UID, LAST_UID));
    }

    @Test
    public void counterAboveEveryInstalledUidRemainsConsistent() {
        List<AppIdRegistryRebuilder.PackageRecord> packages = new ArrayList<>();
        packages.add(new AppIdRegistryRebuilder.PackageRecord("example.one", 10007, null));
        Map<String, Integer> registry = new HashMap<>();
        registry.put("example.one", 7);

        assertTrue(AppIdRegistryRebuilder.isConsistent(
                registry, 23, packages, FIRST_UID, LAST_UID));
    }

    @Test
    public void conflictingPersistedIdsForOneSharedUserAreRejected() {
        List<AppIdRegistryRebuilder.PackageRecord> packages = new ArrayList<>();
        packages.add(new AppIdRegistryRebuilder.PackageRecord("example.one", 10007, "example.shared"));
        packages.add(new AppIdRegistryRebuilder.PackageRecord("example.two", 10008, "example.shared"));

        try {
            AppIdRegistryRebuilder.rebuild(packages, FIRST_UID, LAST_UID);
            fail("Expected inconsistent shared-user settings to be rejected");
        } catch (IllegalArgumentException expected) {
            // Do not guess which persisted package identity is correct.
        }
    }

    @Test
    public void duplicateApplicationUidWithoutTheSameSharedUserIsRejected() {
        List<AppIdRegistryRebuilder.PackageRecord> packages = new ArrayList<>();
        packages.add(new AppIdRegistryRebuilder.PackageRecord("example.one", 10007, null));
        packages.add(new AppIdRegistryRebuilder.PackageRecord("example.two", 10007, null));

        try {
            AppIdRegistryRebuilder.rebuild(packages, FIRST_UID, LAST_UID);
            fail("Expected a duplicate application UID to be rejected");
        } catch (IllegalArgumentException expected) {
            // A collided UID cannot be repaired without guessing which package owns it.
        }
    }
}
