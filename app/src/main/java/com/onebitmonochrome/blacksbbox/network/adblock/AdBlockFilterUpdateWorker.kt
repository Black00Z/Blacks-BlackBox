package com.onebitmonochrome.blacksbbox.network.adblock

import android.content.Context
import android.util.Log
import androidx.work.Data
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

class AdBlockFilterUpdateWorker(
    context: Context,
    workerParameters: WorkerParameters
) : Worker(context, workerParameters) {

    override fun doWork(): Result {
        val generation = inputData.getLong(AdBlockFilterUpdateScheduler.INPUT_GENERATION, -1L)
        if (generation < 0L || !AdBlockFilterUpdateScheduler.isCurrentGeneration(applicationContext, generation)) {
            return Result.success()
        }
        AdBlockFilterUpdateScheduler.onWorkerStarted(applicationContext, generation)

        if (!AdBlockPreferences.isEnabled(applicationContext) ||
            !AdBlockFilterUpdateScheduler.isInteractiveSession()
        ) {
            AdBlockFilterUpdateScheduler.onWorkerSkipped(applicationContext, generation)
            return Result.success()
        }

        var connection: HttpURLConnection? = null
        return try {
            reportProgress(0)
            val store = AdBlockFilterStore(applicationContext)
            val existingDomains = store.readDomains()
            connection = openConnection(existingDomains.size >= AdBlockFilterStore.MIN_DOMAIN_COUNT)
            val responseCode = connection.responseCode

            if (responseCode == HttpURLConnection.HTTP_NOT_MODIFIED) {
                if (existingDomains.size < AdBlockFilterStore.MIN_DOMAIN_COUNT) {
                    throw IOException("Filter server returned not-modified without a valid local filter")
                }
                AdBlockDomainFilter.replaceDownloadedDomains(existingDomains)
                reportProgress(100)
                AdBlockFilterUpdateScheduler.onWorkerSucceeded(
                    applicationContext,
                    generation,
                    connection.getHeaderField("ETag"),
                    connection.getHeaderField("Last-Modified")
                )
                Result.success(successOutput())
            } else {
                if (responseCode !in 200..299) {
                    throw IOException("Filter server returned HTTP $responseCode")
                }
                val contentType = connection.contentType.orEmpty()
                if (contentType.isNotEmpty() && !contentType.contains("text/plain", ignoreCase = true)) {
                    throw IOException("Unexpected filter content type")
                }

                val content = readResponse(connection)
                ensureActive(generation)
                val domains = StevenBlackHostsParser.parse(content)
                if (domains.size < AdBlockFilterStore.MIN_DOMAIN_COUNT) {
                    throw IOException("Downloaded filter did not contain enough valid domains")
                }

                ensureActive(generation)
                store.saveDomains(domains)
                AdBlockDomainFilter.replaceDownloadedDomains(domains)
                reportProgress(100)
                AdBlockFilterUpdateScheduler.onWorkerSucceeded(
                    applicationContext,
                    generation,
                    connection.getHeaderField("ETag"),
                    connection.getHeaderField("Last-Modified")
                )
                Result.success(successOutput())
            }
        } catch (error: IOException) {
            if (isStopped || !AdBlockPreferences.isEnabled(applicationContext) ||
                !AdBlockFilterUpdateScheduler.isCurrentGeneration(applicationContext, generation)
            ) {
                AdBlockFilterUpdateScheduler.onWorkerSkipped(applicationContext, generation)
                Result.success()
            } else if (runAttemptCount < MAX_RETRIES) {
                Log.w(TAG, "Filter update will retry (${error.javaClass.simpleName})")
                Result.retry()
            } else {
                Log.w(TAG, "Filter update failed; retaining the last valid list", error)
                AdBlockFilterUpdateScheduler.onWorkerFailed(applicationContext, generation)
                Result.failure(
                    Data.Builder()
                        .putBoolean(AdBlockFilterUpdateScheduler.RESULT_FAILED, true)
                        .putLong(AdBlockFilterUpdateScheduler.RESULT_FINISHED_AT, System.currentTimeMillis())
                        .build()
                )
            }
        } catch (error: Exception) {
            Log.w(TAG, "Filter update failed; retaining the last valid list", error)
            AdBlockFilterUpdateScheduler.onWorkerFailed(applicationContext, generation)
            Result.failure(
                Data.Builder()
                    .putBoolean(AdBlockFilterUpdateScheduler.RESULT_FAILED, true)
                    .putLong(AdBlockFilterUpdateScheduler.RESULT_FINISHED_AT, System.currentTimeMillis())
                    .build()
            )
        } finally {
            connection?.disconnect()
        }
    }

    private fun openConnection(hasLocalFilter: Boolean): HttpURLConnection {
        val connection = (URL(FILTER_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("Accept", "text/plain")
            setRequestProperty("User-Agent", USER_AGENT)
        }

        if (hasLocalFilter) {
            AdBlockFilterUpdateScheduler.getEtag(applicationContext)
                ?.takeIf(String::isNotBlank)
                ?.let { connection.setRequestProperty("If-None-Match", it) }
            AdBlockFilterUpdateScheduler.getLastModified(applicationContext)
                ?.takeIf(String::isNotBlank)
                ?.let { connection.setRequestProperty("If-Modified-Since", it) }
        }
        return connection
    }

    private fun readResponse(connection: HttpURLConnection): String {
        val expectedBytes = connection.contentLengthLong
        if (expectedBytes <= 0L || expectedBytes > MAX_FILTER_BYTES) {
            throw IOException("Filter size is missing or exceeds the supported limit")
        }

        val output = ByteArrayOutputStream(expectedBytes.toInt())
        val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
        var downloadedBytes = 0L
        var lastReportedPercent = 0
        connection.inputStream.buffered().use { input ->
            while (true) {
                ensureActive(inputData.getLong(AdBlockFilterUpdateScheduler.INPUT_GENERATION, -1L))
                val count = input.read(buffer)
                if (count < 0) break
                downloadedBytes += count
                if (downloadedBytes > MAX_FILTER_BYTES) throw IOException("Filter is too large")
                output.write(buffer, 0, count)

                val percent = ((downloadedBytes * 100L) / expectedBytes).toInt().coerceIn(0, 99)
                if (percent > lastReportedPercent) {
                    reportProgress(percent)
                    lastReportedPercent = percent
                }
            }
        }
        if (downloadedBytes != expectedBytes) {
            throw IOException("Filter download was incomplete")
        }
        return String(output.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun ensureActive(generation: Long) {
        if (isStopped || !AdBlockPreferences.isEnabled(applicationContext) ||
            !AdBlockFilterUpdateScheduler.isCurrentGeneration(applicationContext, generation)
        ) {
            throw IOException("Filter update was cancelled")
        }
    }

    private fun reportProgress(percent: Int) {
        setProgressAsync(
            Data.Builder()
                .putInt(AdBlockFilterUpdateScheduler.PROGRESS_PERCENT, percent.coerceIn(0, 100))
                .build()
        )
    }

    private fun successOutput(): Data = Data.Builder()
        .putBoolean(AdBlockFilterUpdateScheduler.RESULT_UPDATED, true)
        .putLong(AdBlockFilterUpdateScheduler.RESULT_FINISHED_AT, System.currentTimeMillis())
        .build()

    companion object {
        private const val TAG = "AdBlockFilterUpdate"
        private const val FILTER_URL = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts"
        private const val USER_AGENT = "BlackBox-DNS-Filter"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 45_000
        private const val DOWNLOAD_BUFFER_BYTES = 16 * 1024
        private const val MAX_FILTER_BYTES = 16L * 1024L * 1024L
        private const val MAX_RETRIES = 3
    }
}
