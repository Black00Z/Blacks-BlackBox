package top.niunaijun.blackbox.core.system.pm;

import android.os.Process;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AppIdUtilsTest {
    @Test
    public void persistedCounterMapsToApplicationUid() {
        assertEquals(Process.FIRST_APPLICATION_UID + 1,
                AppIdUtils.toApplicationUid(1, Process.FIRST_APPLICATION_UID));
        assertEquals(Process.FIRST_APPLICATION_UID + 37,
                AppIdUtils.toApplicationUid(37, Process.FIRST_APPLICATION_UID));
    }

    @Test
    public void lastValidCounterCanAllocateOneMoreAppId() {
        int lastValidCounter = Process.LAST_APPLICATION_UID - Process.FIRST_APPLICATION_UID - 1;

        assertTrue(AppIdUtils.canAllocateNextAppId(
                lastValidCounter, Process.FIRST_APPLICATION_UID, Process.LAST_APPLICATION_UID));
    }

    @Test
    public void exhaustedCounterCannotAllocateAnotherAppId() {
        int exhaustedCounter = Process.LAST_APPLICATION_UID - Process.FIRST_APPLICATION_UID;

        assertFalse(AppIdUtils.canAllocateNextAppId(
                exhaustedCounter, Process.FIRST_APPLICATION_UID, Process.LAST_APPLICATION_UID));
    }

    @Test
    public void invertedUidBoundsCannotAllocateAppId() {
        assertFalse(AppIdUtils.canAllocateNextAppId(0,
                Process.LAST_APPLICATION_UID, Process.FIRST_APPLICATION_UID));
    }

    @Test
    public void newAndPersistedCountersUseTheSameConversion() {
        int newlyAllocatedCounter = 4;
        int persistedCounter = 4;

        assertEquals(
                AppIdUtils.toApplicationUid(newlyAllocatedCounter, Process.FIRST_APPLICATION_UID),
                AppIdUtils.toApplicationUid(persistedCounter, Process.FIRST_APPLICATION_UID));
    }

    @Test
    public void persistedApplicationUidMapsBackToItsCounter() {
        assertEquals(37, AppIdUtils.counterFromApplicationUid(
                Process.FIRST_APPLICATION_UID + 37,
                Process.FIRST_APPLICATION_UID,
                Process.LAST_APPLICATION_UID));
    }

    @Test
    public void systemAndOutOfRangeUidsAreNotApplicationCounters() {
        assertEquals(-1, AppIdUtils.counterFromApplicationUid(
                Process.FIRST_APPLICATION_UID - 1,
                Process.FIRST_APPLICATION_UID,
                Process.LAST_APPLICATION_UID));
        assertEquals(-1, AppIdUtils.counterFromApplicationUid(
                Process.LAST_APPLICATION_UID + 1,
                Process.FIRST_APPLICATION_UID,
                Process.LAST_APPLICATION_UID));
    }
}
