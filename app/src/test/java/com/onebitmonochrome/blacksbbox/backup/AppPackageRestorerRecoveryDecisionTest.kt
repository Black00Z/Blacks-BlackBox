package com.onebitmonochrome.blacksbbox.backup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPackageRestorerRecoveryDecisionTest {
    private val restoreId = "d74dbb34-a89f-4410-8319-728e935c3298"

    @Test
    fun matchingPersistedRestoreIdRepairsMissingInstallMarker() {
        assertTrue(
            AppPackageRestorer.shouldRepairMissingInstallCommittedMarker(
                restoreId,
                restoreId
            )
        )
    }

    @Test
    fun mismatchedPersistedRestoreIdDoesNotRepairMissingInstallMarker() {
        assertFalse(
            AppPackageRestorer.shouldRepairMissingInstallCommittedMarker(
                restoreId,
                "79869b91-1bf6-47b1-b9df-b4f832a8d91e"
            )
        )
    }

    @Test
    fun legacyPackageWithoutPersistedRestoreIdDoesNotRepairMissingInstallMarker() {
        assertFalse(
            AppPackageRestorer.shouldRepairMissingInstallCommittedMarker(restoreId, null)
        )
    }

    @Test
    fun malformedRestoreIdsCannotRepairMissingInstallMarker() {
        assertFalse(
            AppPackageRestorer.shouldRepairMissingInstallCommittedMarker(
                "not-a-restore-id",
                "not-a-restore-id"
            )
        )
    }
}
