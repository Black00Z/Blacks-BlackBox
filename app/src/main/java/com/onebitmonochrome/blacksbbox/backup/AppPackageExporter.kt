package com.onebitmonochrome.blacksbbox.backup

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.util.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import top.niunaijun.blackbox.core.env.BEnvironment

/** Exports one virtual app to a versioned, unencrypted BlackBox archive. */
object AppPackageExporter {
    private const val TAG = "AppPackageExporter"

    suspend fun export(context: Context, destination: Uri, packageName: String, userId: Int, includeData: Boolean) {
        var completed = false
        try {
            require(userId >= 0 && packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*"))) {
                "Invalid package or user"
            }
            val cancellation = currentCoroutineContext()
            val isInstalled = PackageServiceAccess.call { it.isInstalled(packageName, userId) }
            if (!isInstalled) {
                throw IOException("The app is no longer installed in this profile")
            }
            if (includeData) PackageServiceAccess.call { it.stopPackage(packageName, userId) }
            val info = PackageServiceAccess.call { it.getPackageInfo(packageName, 0, userId) }
                ?: throw IOException("Cannot read the virtual app's package information")
            val appInfo = info.applicationInfo ?: throw IOException("App information is missing")
            val base = File(appInfo.sourceDir ?: throw IOException("Base APK is missing"))
            val parsed = context.packageManager.getPackageArchiveInfo(base.absolutePath, 0)
                ?: throw IOException("Cannot read the app's base APK")
            if (parsed.packageName != packageName) throw IOException("The APK belongs to a different app")
            val versionCode = if (Build.VERSION.SDK_INT >= 28) parsed.longVersionCode else {
                @Suppress("DEPRECATION")
                parsed.versionCode.toLong()
            }
            val localBase = BEnvironment.getBaseApkDir(packageName)
            val splits = if (base.canonicalFile == localBase.canonicalFile) {
                val dir = BEnvironment.getSplitApkDir(packageName)
                if (!dir.exists()) emptyList() else {
                    (dir.listFiles() ?: throw IOException("Cannot read split APK directory"))
                        .filter { it.name.endsWith(".apk", ignoreCase = true) }
                }
            } else {
                appInfo.splitSourceDirs?.map { File(it) } ?: emptyList()
            }.sortedBy { it.name }

            val temporary = File.createTempFile("blackbox-export-", ".00z", context.cacheDir)
            try {
                ZipOutputStream(temporary.outputStream().buffered()).use { zip ->
                    val writer = PackageArchiveWriter(zip) { cancellation.ensureActive() }
                    writer.writeFile("apk/base.apk", base)
                    val splitEntries = JSONArray()
                    splits.forEachIndexed { index, split ->
                        val path = "apk/splits/" + index.toString().padStart(4, '0') + ".apk"
                        writer.writeFile(path, split)
                        splitEntries.put(JSONObject().put("path", path).put("originalName", split.name))
                    }
                    if (includeData) {
                        writer.writeTree(BEnvironment.getDataDir(packageName, userId), "data/credential", setOf("lib"))
                        writer.writeTree(BEnvironment.getDeDataDir(packageName, userId), "data/device")
                        writer.writeTree(BEnvironment.getExternalDataDir(packageName, userId), "data/external")
                        writer.writeTree(BEnvironment.getExternalObbDir(packageName, userId), "data/obb")
                    }
                    val files = JSONArray()
                    writer.files.forEach {
                        files.put(JSONObject().put("path", it.path).put("size", it.size).put("sha256", it.sha256))
                    }
                    val manifest = JSONObject()
                        .put("format", "blacks-blackbox-app-package")
                        .put("formatVersion", 1)
                        .put("packageName", packageName)
                        .put("versionCode", versionCode)
                        .put("versionName", parsed.versionName ?: "")
                        .put("createdAtMillis", System.currentTimeMillis())
                        .put("includesAppData", includeData)
                        .put("baseApk", "apk/base.apk")
                        .put("splitApks", splitEntries)
                        .put("files", files)
                    Log.i(
                        TAG,
                        "Export package=$packageName user=$userId includesData=$includeData " +
                            "dataFiles=" + writer.files.count { it.path.startsWith("data/") } +
                            " apkSplits=${splits.size} " +
                            "splitNames=${splits.joinToString(",") { it.name }}"
                    )
                    if (writer.skippedRuntimeEntries.isNotEmpty()) {
                        Log.i(TAG, "Skipped ${writer.skippedRuntimeEntries.size} transient lock entries")
                    }
                    zip.putNextEntry(ZipEntry("manifest.json"))
                    zip.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                cancellation.ensureActive()
                val output = context.contentResolver.openOutputStream(destination, "w")
                    ?: throw IOException("Cannot open the selected destination")
                output.buffered().use { target ->
                    temporary.inputStream().buffered().use { input ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            cancellation.ensureActive()
                            val count = input.read(buffer)
                            if (count == -1) break
                            target.write(buffer, 0, count)
                        }
                    }
                    target.flush()
                }
                completed = true
            } finally {
                temporary.delete()
            }
        } finally {
            if (!completed) deleteDestination(context, destination)
        }
    }

    private fun deleteDestination(context: Context, destination: Uri) {
        val resolver = context.contentResolver
        val documentsFailure = try {
            if (DocumentsContract.deleteDocument(resolver, destination)) return
            null
        } catch (failure: Throwable) {
            failure
        }

        try {
            if (resolver.delete(destination, null, null) > 0) return
            if (documentsFailure != null) {
                Log.w(TAG, "Could not delete failed export destination", documentsFailure)
            } else {
                Log.w(TAG, "Could not delete failed export destination: no document was deleted")
            }
        } catch (failure: Throwable) {
            Log.w(TAG, "Could not delete failed export destination", failure)
            if (documentsFailure != null) {
                Log.w(TAG, "DocumentsContract.deleteDocument also failed", documentsFailure)
            }
        }
    }
}
