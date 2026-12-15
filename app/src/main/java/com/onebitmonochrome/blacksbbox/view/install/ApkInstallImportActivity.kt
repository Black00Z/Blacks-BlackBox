package com.onebitmonochrome.blacksbbox.view.install

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import androidx.lifecycle.lifecycleScope
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.util.toast
import com.onebitmonochrome.blacksbbox.view.base.LoadingActivity
import com.onebitmonochrome.blacksbbox.view.gallery.BlackBoxGalleryUserPicker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.niunaijun.blackbox.BlackBoxCore
import java.io.File

class ApkInstallImportActivity : LoadingActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_apk_install_import)

        val uris = extractApkUris(intent)
        if (uris.isEmpty()) {
            toast(R.string.apk_install_import_empty)
            finish()
            return
        }

        Log.i(TAG, "Received APK install intent: action=${intent.action} type=${intent.type} uris=${uris.joinToString()}")

        chooseUserAndInstall(uris)
    }

    private fun chooseUserAndInstall(uris: List<Uri>) {
        val shown = BlackBoxGalleryUserPicker.show(
            context = this,
            onSelected = { userId ->
                installApks(userId, uris)
            },
            onCancelled = { finish() }
        )
        if (!shown) {
            toast(R.string.apk_install_import_failed)
            finish()
        }
    }

    private fun installApks(userId: Int, uris: List<Uri>) {
        showLoading()
        lifecycleScope.launch {
            val summary = withContext(Dispatchers.IO) {
                val sharedSources = uris.mapIndexed { index, uri ->
                    SharedApkSource(
                        displayName = resolveDisplayName(uri) ?: "shared_$index.apk",
                        openInputStream = { contentResolver.openInputStream(uri) }
                    )
                }
                if (SharedApkBundle.isSplitApkSet(sharedSources)) {
                    return@withContext installSharedSplitApkSet(userId, sharedSources)
                }

                var ok = 0
                var error: String? = null
                uris.forEach { uri ->
                    runCatching {
                        Log.i(TAG, "Installing APK: userId=$userId uri=$uri")
                        val result = BlackBoxCore.get().installPackageAsUser(uri, userId)
                        if (result.success) {
                            ok += 1
                        } else {
                            error = result.msg
                            Log.w(TAG, "Install failed: userId=$userId uri=$uri msg=${result.msg}")
                        }
                    }.onFailure {
                        error = it.message
                        Log.e(TAG, "Install exception: userId=$userId uri=$uri", it)
                    }
                }
                ApkInstallBatchSummary(
                    totalCount = uris.size,
                    installedCount = ok,
                    lastError = error
                )
            }

            hideLoading()

            when (summary.status) {
                ApkInstallBatchSummary.Status.FAILED -> {
                    if (summary.lastError.isNullOrBlank()) {
                        toast(R.string.install_fail_no_msg)
                    } else {
                        toast(getString(R.string.install_fail, summary.lastError))
                    }
                }
                ApkInstallBatchSummary.Status.PARTIAL -> {
                    toast(
                        getString(
                            R.string.apk_install_imported_partial,
                            summary.installedCount,
                            summary.totalCount,
                            summary.failedCount
                        )
                    )
                }
                ApkInstallBatchSummary.Status.COMPLETE -> {
                    toast(getString(R.string.apk_install_imported_count, summary.installedCount))
                }
            }
            finish()
        }
    }

    private fun installSharedSplitApkSet(
        userId: Int,
        sources: List<SharedApkSource>
    ): ApkInstallBatchSummary {
        var archive: File? = null
        return try {
            val tempArchive = File.createTempFile("blackbox-shared-splits-", ".apks", cacheDir)
            archive = tempArchive
            SharedApkBundle.writeArchive(sources, tempArchive)
            val result = BlackBoxCore.get().installPackageAsUser(tempArchive, userId)
            if (result.success) {
                ApkInstallBatchSummary(sources.size, sources.size, null)
            } else {
                Log.w(TAG, "Shared split APK install failed for userId=$userId: ${result.msg}")
                ApkInstallBatchSummary(sources.size, 0, result.msg)
            }
        } catch (error: Exception) {
            Log.e(TAG, "Could not install shared split APK set for userId=$userId", error)
            ApkInstallBatchSummary(sources.size, 0, error.message)
        } finally {
            archive?.let { file ->
                if (file.exists() && !file.delete()) {
                    Log.w(TAG, "Could not delete temporary shared APK archive: ${file.absolutePath}")
                }
            }
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameColumn >= 0 && cursor.moveToFirst()) cursor.getString(nameColumn) else null
                }
                ?: uri.lastPathSegment
        } catch (error: Exception) {
            Log.w(TAG, "Could not resolve shared APK display name for uri=$uri", error)
            uri.lastPathSegment
        }
    }

    @Suppress("DEPRECATION")
    private fun extractApkUris(intent: Intent): List<Uri> {
        val result = linkedSetOf<Uri>()

        intent.data?.let(result::add)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)?.let(result::add)
            intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)?.forEach(result::add)
        } else {
            (intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)?.let(result::add)
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.forEach(result::add)
        }

        val clipData = intent.clipData
        if (clipData != null) {
            for (index in 0 until clipData.itemCount) {
                clipData.getItemAt(index)?.uri?.let(result::add)
            }
        }

        return result.toList()
    }

    companion object {
        private const val TAG = "ApkInstallImport"
    }
}
