package com.onebitmonochrome.blacksbbox.view.install

import org.junit.Assert.assertEquals
import org.junit.Test

class ApkInstallBatchSummaryTest {

    @Test
    fun allApksInstalled_isComplete() {
        val summary = ApkInstallBatchSummary(totalCount = 3, installedCount = 3, lastError = null)

        assertEquals(ApkInstallBatchSummary.Status.COMPLETE, summary.status)
        assertEquals(0, summary.failedCount)
    }

    @Test
    fun mixedResults_areReportedAsPartial() {
        val summary = ApkInstallBatchSummary(totalCount = 3, installedCount = 1, lastError = "bad APK")

        assertEquals(ApkInstallBatchSummary.Status.PARTIAL, summary.status)
        assertEquals(2, summary.failedCount)
    }

    @Test
    fun noSuccessfulApks_isReportedAsFailure() {
        val summary = ApkInstallBatchSummary(totalCount = 2, installedCount = 0, lastError = "package parse failed")

        assertEquals(ApkInstallBatchSummary.Status.FAILED, summary.status)
        assertEquals(2, summary.failedCount)
        assertEquals("package parse failed", summary.lastError)
    }

    @Test(expected = IllegalArgumentException::class)
    fun installedCountCannotExceedAttemptedCount() {
        ApkInstallBatchSummary(totalCount = 1, installedCount = 2, lastError = null)
    }
}
