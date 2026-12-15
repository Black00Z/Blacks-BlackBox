package top.niunaijun.blackbox.core.system.pm;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class BPackageSettingsRestoreInstallIdTest {
    @Test
    public void acceptsCanonicalLowercaseUuid() {
        assertTrue(BPackageSettings.isValidRestoreInstallId(
                "d74dbb34-a89f-4410-8319-728e935c3298"));
    }

    @Test
    public void rejectsMissingMalformedAndNonCanonicalUuid() {
        assertFalse(BPackageSettings.isValidRestoreInstallId(null));
        assertFalse(BPackageSettings.isValidRestoreInstallId("not-a-uuid"));
        assertFalse(BPackageSettings.isValidRestoreInstallId(
                "D74DBB34-A89F-4410-8319-728E935C3298"));
        assertFalse(BPackageSettings.isValidRestoreInstallId(
                "d74dbb34-a89f-4410-8319-728e935c3298-extra"));
    }
}
