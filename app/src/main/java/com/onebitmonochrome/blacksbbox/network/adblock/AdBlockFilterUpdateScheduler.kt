package com.onebitmonochrome.blacksbbox.network.adblock

import android.content.Context
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

internal object AdBlockFilterUpdateScheduler {
    const val WORK_TAG = "blackbox-adblock-filter-update"
    const val PROGRESS_PERCENT = "progress_percent"
    const val RESULT_UPDATED = "filter_updated"
    const val RESULT_FAILED = "filter_update_failed"
    const val RESULT_FINISHED_AT = "filter_update_finished_at"
    const val INPUT_GENERATION = "filter_update_generation"

    private const val PREFS_FILE = "adblock_filter_update"
    private const val KEY_LAST_SUCCESS_AT = "last_success_at"
    private const val KEY_LAST_FAILURE_AT = "last_failure_at"
    private const val KEY_NEXT_UPDATE_AT = "next_update_at"
    private const val KEY_GENERATION = "generation"
    private const val KEY_ETAG = "etag"
    private const val KEY_LAST_MODIFIED = "last_modified"
    private const val UPDATE_EVERY_HOURS = 4L
    private const val UPDATE_INTERVAL_MS = UPDATE_EVERY_HOURS * 60L * 60L * 1_000L
    private const val BACKOFF_MINUTES = 15L

    private val lock = Any()

    @Volatile
    private var appWasUsedInThisProcess = false

    @Volatile
    private var workQueuedInThisProcess = false

    @Volatile
    private var workerRunningInThisProcess = false

    fun onAppForegrounded(context: Context) {
        appWasUsedInThisProcess = true
        if (!AdBlockPreferences.isEnabled(context)) return

        val now = System.currentTimeMillis()
        val preferences = updatePreferences(context)
        val lastSuccess = preferences.getLong(KEY_LAST_SUCCESS_AT, 0L)
        val lastFailure = preferences.getLong(KEY_LAST_FAILURE_AT, 0L)
        if (lastSuccess == 0L || lastFailure > lastSuccess || now - lastSuccess >= UPDATE_INTERVAL_MS) {
            requestImmediateUpdate(context, force = true)
            return
        }

        val nextUpdate = preferences.getLong(KEY_NEXT_UPDATE_AT, 0L)
            .takeIf { it > now }
            ?: (lastSuccess + UPDATE_INTERVAL_MS)
        ensureScheduledUpdate(context, nextUpdate)
    }

    fun onEnabled(context: Context) {
        appWasUsedInThisProcess = true
        requestImmediateUpdate(context, force = true)
    }

    fun onDisabled(context: Context) {
        synchronized(lock) {
            val preferences = updatePreferences(context)
            preferences.edit {
                putLong(KEY_GENERATION, preferences.getLong(KEY_GENERATION, 0L) + 1L)
                putLong(KEY_NEXT_UPDATE_AT, 0L)
            }
            workQueuedInThisProcess = false
            workerRunningInThisProcess = false
        }
        WorkManager.getInstance(context).cancelAllWorkByTag(WORK_TAG)
    }

    fun isInteractiveSession(): Boolean = appWasUsedInThisProcess

    fun isCurrentGeneration(context: Context, generation: Long): Boolean =
        updatePreferences(context).getLong(KEY_GENERATION, 0L) == generation

    fun onWorkerStarted(context: Context, generation: Long) {
        synchronized(lock) {
            if (!isCurrentGeneration(context, generation)) return
            workQueuedInThisProcess = true
            workerRunningInThisProcess = true
            val preferences = updatePreferences(context)
            if (preferences.getLong(KEY_NEXT_UPDATE_AT, 0L) > 0L) {
                preferences.edit { putLong(KEY_NEXT_UPDATE_AT, 0L) }
            }
        }
    }

    fun getEtag(context: Context): String? =
        updatePreferences(context).getString(KEY_ETAG, null)

    fun getLastModified(context: Context): String? =
        updatePreferences(context).getString(KEY_LAST_MODIFIED, null)

    fun onWorkerSucceeded(
        context: Context,
        generation: Long,
        etag: String?,
        lastModified: String?
    ) {
        synchronized(lock) {
            if (!isCurrentGeneration(context, generation)) return
            val now = System.currentTimeMillis()
            updatePreferences(context).edit {
                putLong(KEY_LAST_SUCCESS_AT, now)
                putLong(KEY_LAST_FAILURE_AT, 0L)
                putString(KEY_ETAG, etag ?: getEtag(context))
                putString(KEY_LAST_MODIFIED, lastModified ?: getLastModified(context))
            }
            if (AdBlockPreferences.isEnabled(context) && isInteractiveSession()) {
                enqueueNextUpdate(context, generation, now + UPDATE_INTERVAL_MS)
            } else {
                updatePreferences(context).edit { putLong(KEY_NEXT_UPDATE_AT, 0L) }
                workQueuedInThisProcess = false
            }
            workerRunningInThisProcess = false
        }
    }

    fun onWorkerFailed(context: Context, generation: Long) {
        synchronized(lock) {
            if (!isCurrentGeneration(context, generation)) return
            val now = System.currentTimeMillis()
            updatePreferences(context).edit {
                putLong(KEY_LAST_FAILURE_AT, now)
                putLong(KEY_NEXT_UPDATE_AT, 0L)
            }
            workerRunningInThisProcess = false
            if (AdBlockPreferences.isEnabled(context) && isInteractiveSession()) {
                enqueueNextUpdate(context, generation, now + UPDATE_INTERVAL_MS)
            } else {
                workQueuedInThisProcess = false
            }
        }
    }

    fun onWorkerSkipped(context: Context, generation: Long) {
        synchronized(lock) {
            if (!isCurrentGeneration(context, generation)) return
            updatePreferences(context).edit { putLong(KEY_NEXT_UPDATE_AT, 0L) }
            workQueuedInThisProcess = false
            workerRunningInThisProcess = false
        }
    }

    private fun requestImmediateUpdate(context: Context, force: Boolean) {
        synchronized(lock) {
            if (!AdBlockPreferences.isEnabled(context) || workerRunningInThisProcess ||
                (workQueuedInThisProcess && !force)
            ) return

            val preferences = updatePreferences(context)
            val previousGeneration = preferences.getLong(KEY_GENERATION, 0L)
            val generation = previousGeneration + 1L
            preferences.edit {
                putLong(KEY_GENERATION, generation)
                putLong(KEY_NEXT_UPDATE_AT, System.currentTimeMillis())
            }
            workQueuedInThisProcess = true
            workerRunningInThisProcess = false
            WorkManager.getInstance(context)
                .cancelUniqueWork(workName(previousGeneration))
            WorkManager.getInstance(context).enqueueUniqueWork(
                workName(generation),
                ExistingWorkPolicy.REPLACE,
                buildRequest(generation, initialDelayMillis = 0L)
            )
        }
    }

    private fun ensureScheduledUpdate(context: Context, dueAt: Long) {
        synchronized(lock) {
            if (!AdBlockPreferences.isEnabled(context) || workQueuedInThisProcess) return

            val preferences = updatePreferences(context)
            val storedDueAt = preferences.getLong(KEY_NEXT_UPDATE_AT, 0L)
            val generation = if (storedDueAt == dueAt &&
                preferences.getLong(KEY_GENERATION, 0L) > 0L
            ) {
                preferences.getLong(KEY_GENERATION, 0L)
            } else {
                (preferences.getLong(KEY_GENERATION, 0L) + 1L).also { nextGeneration ->
                    preferences.edit {
                        putLong(KEY_GENERATION, nextGeneration)
                        putLong(KEY_NEXT_UPDATE_AT, dueAt)
                    }
                }
            }

            workQueuedInThisProcess = true
            WorkManager.getInstance(context).enqueueUniqueWork(
                workName(generation),
                ExistingWorkPolicy.KEEP,
                buildRequest(generation, initialDelayMillis = (dueAt - System.currentTimeMillis()).coerceAtLeast(0L))
            )
        }
    }

    private fun enqueueNextUpdate(context: Context, completedGeneration: Long, dueAt: Long) {
        val nextGeneration = completedGeneration + 1L
        updatePreferences(context).edit {
            putLong(KEY_GENERATION, nextGeneration)
            putLong(KEY_NEXT_UPDATE_AT, dueAt)
        }
        workQueuedInThisProcess = true
        WorkManager.getInstance(context).enqueueUniqueWork(
            workName(nextGeneration),
            ExistingWorkPolicy.REPLACE,
            buildRequest(nextGeneration, initialDelayMillis = UPDATE_INTERVAL_MS)
        )
    }

    private fun buildRequest(generation: Long, initialDelayMillis: Long): OneTimeWorkRequest {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        return OneTimeWorkRequest.Builder(AdBlockFilterUpdateWorker::class.java)
            .setInputData(Data.Builder().putLong(INPUT_GENERATION, generation).build())
            .setConstraints(constraints)
            .setInitialDelay(initialDelayMillis, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                BACKOFF_MINUTES,
                TimeUnit.MINUTES
            )
            .addTag(WORK_TAG)
            .build()
    }

    private fun workName(generation: Long): String =
        if (generation % 2L == 0L) WORK_NAME_EVEN else WORK_NAME_ODD

    private fun updatePreferences(context: Context) =
        context.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE)

    private const val WORK_NAME_EVEN = "blackbox-adblock-filter-even"
    private const val WORK_NAME_ODD = "blackbox-adblock-filter-odd"
}
