package com.onebitmonochrome.blacksbbox.view.install

internal data class ApkInstallBatchSummary(
    val totalCount: Int,
    val installedCount: Int,
    val lastError: String?
) {
    init {
        require(totalCount >= 0) { "totalCount must not be negative" }
        require(installedCount in 0..totalCount) { "installedCount must be within the attempted count" }
    }

    val failedCount: Int
        get() = totalCount - installedCount

    val status: Status
        get() = when {
            installedCount == 0 -> Status.FAILED
            installedCount < totalCount -> Status.PARTIAL
            else -> Status.COMPLETE
        }

    enum class Status {
        COMPLETE,
        PARTIAL,
        FAILED
    }
}
