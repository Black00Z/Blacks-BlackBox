package com.onebitmonochrome.blacksbbox.backup

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.env.BEnvironment
import top.niunaijun.blackbox.utils.BzFileUtils
import top.niunaijun.blackbox.entity.pm.InstallOption
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Collections
import java.util.HashSet
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class AppPackageRestoreResult(
    val packageName: String,
    val versionName: String,
    val includesData: Boolean,
    val splitCount: Int
)

/** Validates and restores a version 1 .00z archive created by [AppPackageExporter]. */
object AppPackageRestorer {
    private const val TAG = "AppPackageRestorer"
    private const val FORMAT = "blacks-blackbox-app-package"
    private const val FORMAT_VERSION = 1
    private const val MAX_ARCHIVE_BYTES = 4L * 1024 * 1024 * 1024
    private const val MAX_UNCOMPRESSED_BYTES = 8L * 1024 * 1024 * 1024
    private const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024
    private const val MAX_FILES = 50_000
    private const val MAX_ZIP_ENTRIES = 100_000
    private const val MAX_MANIFEST_BYTES = 4L * 1024 * 1024
    private val packageNamePattern = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*")
    private val digestPattern = Regex("[a-fA-F0-9]{64}")
    private val restoreInstallIdPattern = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    private val dataRoots = listOf(
        "data/credential",
        "data/device",
        "data/external",
        "data/obb"
    )
    private val scheduledRestoreCleanup = Collections.synchronizedSet(HashSet<String>())

    private data class ArchiveFile(val path: String, val size: Long, val sha256: String)
    private data class ArchiveSplit(val path: String, val originalName: String)
    private data class ArchiveManifest(
        val packageName: String,
        val versionCode: Long,
        val versionName: String,
        val includesData: Boolean,
        val splits: List<ArchiveSplit>,
        val files: Map<String, ArchiveFile>
    )
    private data class RestoreTarget(
        val archivePath: String,
        val trustedRoot: File,
        val target: File
    )
    internal data class DataSwap(
        val target: File,
        val staged: File,
        val backup: File,
        var oldMoved: Boolean = false,
        var newMoved: Boolean = false,
        val hadOriginalTarget: Boolean = target.exists(),
        val trustedRoot: File? = null
    )

    suspend fun restore(
        context: Context,
        source: Uri,
        userId: Int
    ): AppPackageRestoreResult {
        require(userId >= 0) { "Invalid profile" }
        recoverPending(context)
        val coroutine = currentCoroutineContext()
        val workDir = File(context.cacheDir, "bbx-restore-${UUID.randomUUID()}")
        if (!workDir.mkdirs()) throw IOException("Cannot create temporary restore directory")
        var installedNewPackage = false
        var packageWasInstalled = false
        var packageInstallCommitted = false
        var restoreIncludesData = false
        var packageName: String? = null
        var journal: RestoreDataTransactionJournal? = null

        try {
            val archive = File(workDir, "source.00z")
            copyUriToFile(context, source, archive) { coroutine.ensureActive() }
            val extracted = File(workDir, "validated")
            if (!extracted.mkdirs()) throw IOException("Cannot prepare archive validation")
            val manifest = readAndExtractArchive(archive, extracted) { coroutine.ensureActive() }
            packageName = manifest.packageName
            restoreIncludesData = manifest.includesData
            Log.i(
                TAG,
                "Validated package=${manifest.packageName} user=$userId " +
                    "includesData=${manifest.includesData} " +
                    "dataFiles=" + manifest.files.keys.count { it.startsWith("data/") } +
                    " apkSplits=${manifest.splits.size} " +
                    "splitNames=${manifest.splits.joinToString(",") { it.originalName }}"
            )

            val baseApk = safeFile(extracted, "apk/base.apk")
            validateBaseApk(context, baseApk, manifest)

            packageWasInstalled = PackageServiceAccess.call {
                it.isInstalled(manifest.packageName, userId)
            }

            val dataSwaps = if (manifest.includesData) {
                val targets = dataTargets(manifest.packageName, userId)
                journal = RestoreDataTransactionJournal.create(
                    File(context.filesDir, "bbx-restore-transactions"),
                    manifest.packageName,
                    userId,
                    manifest.versionCode,
                    targets.map { it.target },
                    targets.map { it.trustedRoot }
                )
                prepareDataSwaps(extracted, manifest, journal!!, coroutine::ensureActive).also {
                    journal!!.markStaged()
                }
            } else {
                emptyList()
            }

            coroutine.ensureActive()
            if (packageWasInstalled && manifest.includesData) {
                PackageServiceAccess.call { it.stopPackage(manifest.packageName, userId) }
            }

            val apksBundle = File(workDir, "restore.apks")
            writeApksBundle(apksBundle, extracted, manifest, coroutine::ensureActive)
            val activeJournal = journal
            val installOption = InstallOption.installByStorage()
            val installResult = if (activeJournal != null) {
                PackageServiceAccess.call {
                    it.installPackageForRestore(
                        apksBundle.absolutePath,
                        installOption,
                        userId,
                        activeJournal.restoreId
                    )
                }
            } else {
                PackageServiceAccess.call {
                    it.installPackageAsUser(apksBundle.absolutePath, installOption, userId)
                }
            }
            if (!installResult.success) {
                throw IOException(installResult.msg?.takeIf(String::isNotBlank) ?: "App installation failed")
            }
            installedNewPackage = !packageWasInstalled
            packageInstallCommitted = true
            if (manifest.includesData) journal!!.markInstallCommitted()

            if (manifest.includesData) {
                PackageServiceAccess.call { it.stopPackage(manifest.packageName, userId) }
                preserveGeneratedNativeLibraries(extracted, dataSwaps, coroutine::ensureActive)
                journal!!.markReady()
                applyDataSwaps(dataSwaps)
                journal!!.markCommitted()
                cleanupCommittedRestore(journal!!)
            }

            return AppPackageRestoreResult(
                packageName = manifest.packageName,
                versionName = manifest.versionName,
                includesData = manifest.includesData,
                splitCount = manifest.splits.size
            )
        } catch (error: CancellationException) {
            rollbackRestore(journal, error)
            if (installedNewPackage) {
                packageName?.let { installedPackage ->
                    runCatching { BlackBoxCore.get().uninstallPackageAsUser(installedPackage, userId) }
                    .onFailure { Log.w(TAG, "Could not roll back newly installed app", it) }
                }
            }
            if (packageInstallCommitted && packageWasInstalled && restoreIncludesData) {
                packageName?.let { installedPackage ->
                    Log.w(
                        TAG,
                        "APK update succeeded for $installedPackage, but app data restoration was cancelled; " +
                            "the restore rollback was attempted"
                    )
                }
            }
            throw error
        } catch (error: Exception) {
            rollbackRestore(journal, error)
            if (installedNewPackage) {
                packageName?.let { installedPackage ->
                    runCatching { BlackBoxCore.get().uninstallPackageAsUser(installedPackage, userId) }
                    .onFailure { Log.w(TAG, "Could not roll back newly installed app", it) }
                }
            }
            if (packageInstallCommitted && packageWasInstalled && restoreIncludesData) {
                val details = error.localizedMessage ?: error.toString()
                throw IOException(
                    "APK update succeeded for ${packageName ?: "unknown package"}, " +
                        "but app data restoration failed: $details",
                    error
                )
            }
            throw error
        } finally {
            if (!workDir.deleteRecursively()) {
                Log.w(TAG, "Could not remove temporary restore files: ${workDir.absolutePath}")
            }
        }
    }

    private fun readAndExtractArchive(
        archive: File,
        outputRoot: File,
        checkCancelled: () -> Unit
    ): ArchiveManifest {
        ZipFile(archive).use { zip ->
            val entriesByName = LinkedHashMap<String, ZipEntry>()
            val enumeration = zip.entries()
            var entryCount = 0
            var declaredTotal = 0L
            while (enumeration.hasMoreElements()) {
                checkCancelled()
                val entry = enumeration.nextElement()
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) throw IOException("Archive contains too many entries")
                if (entry.name in entriesByName) throw IOException("Archive contains duplicate entries")
                entriesByName[entry.name] = entry
                if (entry.name != "manifest.json") validateArchivePath(entry.name, entry.isDirectory)
                if (!entry.isDirectory) {
                    if (entry.size < 0 || entry.size > MAX_FILE_BYTES) {
                        throw IOException("Archive entry has an invalid size: ${entry.name}")
                    }
                    declaredTotal += entry.size
                    if (declaredTotal > MAX_UNCOMPRESSED_BYTES) {
                        throw IOException("Archive expands beyond the supported size")
                    }
                }
            }

            val manifestEntry = entriesByName["manifest.json"]
                ?: throw IOException("Package manifest is missing")
            if (manifestEntry.isDirectory || manifestEntry.size !in 1..MAX_MANIFEST_BYTES) {
                throw IOException("Package manifest is invalid")
            }
            val manifestText = zip.getInputStream(manifestEntry).use { input ->
                input.readBytesBounded(MAX_MANIFEST_BYTES)
            }.toString(Charsets.UTF_8)
            val manifest = parseManifest(manifestText)

            val actualFileNames = entriesByName.values
                .filterNot(ZipEntry::isDirectory)
                .map(ZipEntry::getName)
                .filterNot { it == "manifest.json" }
                .toSet()
            if (actualFileNames != manifest.files.keys) {
                throw IOException("Archive contents do not match the manifest")
            }
            entriesByName.values.filter(ZipEntry::isDirectory).forEach { entry ->
                if (entry.name != "manifest.json") {
                    val directory = safeFile(outputRoot, entry.name)
                    if (!directory.exists() && !directory.mkdirs()) {
                        throw IOException("Cannot create archive directory")
                    }
                }
            }

            var verifiedTotal = 0L
            manifest.files.values.forEach { item ->
                checkCancelled()
                val entry = entriesByName[item.path]
                    ?: throw IOException("Archive file is missing: ${item.path}")
                if (entry.isDirectory || entry.size != item.size) {
                    throw IOException("Archive file size does not match the manifest: ${item.path}")
                }
                verifiedTotal += item.size
                if (verifiedTotal > MAX_UNCOMPRESSED_BYTES) {
                    throw IOException("Archive expands beyond the supported size")
                }
                val target = safeFile(outputRoot, item.path)
                val parent = target.parentFile ?: throw IOException("Invalid archive path")
                if (!parent.exists() && !parent.mkdirs()) throw IOException("Cannot create restore directory")
                val digest = MessageDigest.getInstance("SHA-256")
                var size = 0L
                zip.getInputStream(entry).use { input ->
                    BufferedOutputStream(FileOutputStream(target)).use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            checkCancelled()
                            val count = input.read(buffer)
                            if (count < 0) break
                            size += count
                            if (size > item.size || size > MAX_FILE_BYTES) {
                                throw IOException("Archive file is larger than declared: ${item.path}")
                            }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                    }
                }
                if (size != item.size || digest.digest().toHex() != item.sha256) {
                    throw IOException("Archive checksum failed: ${item.path}")
                }
            }
            return manifest
        }
    }

    private fun parseManifest(text: String): ArchiveManifest {
        val json = try {
            JSONObject(text)
        } catch (error: Exception) {
            throw IOException("Package manifest is not valid JSON", error)
        }
        if (json.optString("format") != FORMAT || json.optInt("formatVersion", -1) != FORMAT_VERSION) {
            throw IOException("Unsupported package format")
        }
        val packageName = json.optString("packageName")
        if (!packageNamePattern.matches(packageName)) throw IOException("Invalid package name")
        val versionCode = json.optLong("versionCode", -1)
        if (versionCode < 0) throw IOException("Invalid app version")
        val includesData = json.optBoolean("includesAppData", false)
        if (!json.has("includesAppData")) throw IOException("Data selection is missing from manifest")

        val splitArray = json.optJSONArray("splitApks") ?: throw IOException("Split list is missing")
        if (splitArray.length() > 512) throw IOException("Archive contains too many split APKs")
        val splits = ArrayList<ArchiveSplit>(splitArray.length())
        val splitPaths = HashSet<String>()
        val splitNames = HashSet<String>()
        for (index in 0 until splitArray.length()) {
            val split = splitArray.optJSONObject(index) ?: throw IOException("Invalid split entry")
            val path = split.optString("path")
            val originalName = split.optString("originalName")
            if (!path.startsWith("apk/splits/") || !path.endsWith(".apk") ||
                originalName.isBlank() || originalName == "." || originalName == ".." ||
                originalName.contains('/') || originalName.contains('\\') ||
                originalName.any { it.code < 32 } || !originalName.endsWith(".apk", ignoreCase = true) ||
                originalName.equals("base.apk", ignoreCase = true) ||
                !splitPaths.add(path) || !splitNames.add(originalName)
            ) {
                throw IOException("Invalid split APK path")
            }
            validateArchivePath(path, false)
            splits.add(ArchiveSplit(path, originalName))
        }

        val filesArray = json.optJSONArray("files") ?: throw IOException("File list is missing")
        if (filesArray.length() == 0 || filesArray.length() > MAX_FILES) {
            throw IOException("Invalid archive file count")
        }
        val files = LinkedHashMap<String, ArchiveFile>(filesArray.length())
        var total = 0L
        for (index in 0 until filesArray.length()) {
            val file = filesArray.optJSONObject(index) ?: throw IOException("Invalid file entry")
            val path = file.optString("path")
            validateArchivePath(path, false)
            val size = file.optLong("size", -1)
            val sha256 = file.optString("sha256")
            if (size < 0 || size > MAX_FILE_BYTES || !digestPattern.matches(sha256)) {
                throw IOException("Invalid file metadata: $path")
            }
            total += size
            if (total > MAX_UNCOMPRESSED_BYTES) throw IOException("Archive is too large")
            if (files.put(path, ArchiveFile(path, size, sha256.lowercase())) != null) {
                throw IOException("Duplicate file path in manifest")
            }
        }
        if ("apk/base.apk" !in files || splits.any { it.path !in files }) {
            throw IOException("Base or split APK is missing from the file list")
        }
        if (files.keys.any { it.startsWith("apk/") && it != "apk/base.apk" && it !in splitPaths }) {
            throw IOException("Unexpected APK file in package archive")
        }
        if (includesData) {
            if (files.keys.any { it.startsWith("data/") && !isDataFilePath(it) }) {
                throw IOException("Unexpected app data path")
            }
        } else if (files.keys.any { it.startsWith("data/") }) {
            throw IOException("App-only package unexpectedly contains data")
        }
        if (files.keys.any { it.startsWith("data/credential/lib/") || it == "data/credential/lib" }) {
            throw IOException("Archive contains generated native library data")
        }
        return ArchiveManifest(
            packageName = packageName,
            versionCode = versionCode,
            versionName = json.optString("versionName"),
            includesData = includesData,
            splits = splits,
            files = files
        )
    }

    private fun validateBaseApk(context: Context, baseApk: File, manifest: ArchiveManifest) {
        val info = context.packageManager.getPackageArchiveInfo(baseApk.absolutePath, 0)
            ?: throw IOException("Cannot read the archived base APK")
        if (info.packageName != manifest.packageName) {
            throw IOException("The archived APK package does not match its manifest")
        }
        val versionCode = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        if (versionCode != manifest.versionCode) {
            throw IOException("The archived APK version does not match its manifest")
        }
    }

    private fun prepareDataSwaps(
        extracted: File,
        manifest: ArchiveManifest,
        journal: RestoreDataTransactionJournal,
        checkCancelled: () -> Unit
    ): List<DataSwap> {
        val targets = dataTargets(manifest.packageName, journal.userId)
        val journalSwaps = journal.swaps()
        if (targets.map { it.target.canonicalFile } != journalSwaps.map { it.target.canonicalFile }) {
            throw IOException("Restore transaction targets changed")
        }
        val swaps = mutableListOf<DataSwap>()
        try {
            targets.forEachIndexed { index, restoreTarget ->
                checkCancelled()
                val target = restoreTarget.target
                if (!BzFileUtils.isContainedWithoutSymlinks(restoreTarget.trustedRoot, target)) {
                    throw IOException("App data path is outside its trusted root")
                }
                if (isSymlink(target)) throw IOException("Cannot restore through a symbolic link")
                val parent = target.parentFile ?: throw IOException("Invalid app data path")
                if (!parent.exists() && !parent.mkdirs()) throw IOException("Cannot prepare app data directory")
                if (!parent.isDirectory || isSymlink(parent)) throw IOException("App data parent is invalid")
                val swap = journalSwaps[index]
                val staged = swap.staged
                val backup = swap.backup
                if (BzFileUtils.existsOrIsSymlink(staged) || BzFileUtils.existsOrIsSymlink(backup) || !staged.mkdirs()) {
                    throw IOException("Cannot stage app data")
                }
                swaps.add(swap)
                val archivedTree = File(extracted, restoreTarget.archivePath)
                if (archivedTree.exists()) copyTree(archivedTree, staged) { checkCancelled() }
            }
            return swaps
        } catch (error: Exception) {
            swaps.forEach { swap ->
                runCatching { deleteTree(swap.staged) }
                    .onFailure { Log.w(TAG, "Could not remove partial staged data", it) }
            }
            throw error
        }
    }

    private fun preserveGeneratedNativeLibraries(
        extracted: File,
        swaps: List<DataSwap>,
        checkCancelled: () -> Unit
    ) {
        val target = swaps.firstOrNull()?.target ?: return
        val staged = swaps.first().staged
        val archivedLib = File(extracted, "data/credential/lib")
        val stagedLib = File(staged, "lib")
        if (archivedLib.exists()) throw IOException("Archive contains unsupported native library data")
        if (isSymlink(target)) throw IOException("Cannot preserve app data through a symbolic link")
        val generatedLib = File(target, "lib")
        if (generatedLib.exists()) copyTree(generatedLib, stagedLib, checkCancelled)
    }

    /** Swaps staged trees into place but leaves old data for the durable journal to clean. */
    internal fun applyDataSwaps(
        swaps: List<DataSwap>,
        rename: (File, File) -> Boolean = { source, destination -> source.renameTo(destination) }
    ) {
        try {
            swaps.forEach { swap ->
                validateSwapPaths(swap)
                if (isSymlink(swap.target)) throw IOException("App data directory became a symbolic link")
                if (swap.target.exists()) {
                    if (!rename(swap.target, swap.backup)) {
                        throw IOException("Cannot preserve existing app data")
                    }
                    swap.oldMoved = true
                }
                if (!rename(swap.staged, swap.target)) {
                    throw IOException("Cannot install restored app data")
                }
                swap.newMoved = true
            }
        } catch (error: Exception) {
            val rollbackFailures = mutableListOf<Throwable>()
            swaps.asReversed().forEach { swap ->
                if (swap.newMoved && swap.target.exists()) {
                    try {
                        if (!rename(swap.target, swap.staged)) {
                            throw IOException("Cannot move newly installed app data back to staging")
                        }
                    } catch (renameError: Exception) {
                        try {
                            deleteTree(swap.target)
                        } catch (deleteError: Exception) {
                            deleteError.addSuppressed(renameError)
                            rollbackFailures.add(deleteError)
                        }
                    }
                }

                val targetStillExists = swap.target.exists()
                if (swap.oldMoved && swap.backup.exists()) {
                    if (targetStillExists) {
                        rollbackFailures.add(
                            IOException("Cannot restore previous app data because target still exists: ${swap.target.absolutePath}")
                        )
                    } else {
                        try {
                            if (!rename(swap.backup, swap.target)) {
                                throw IOException("Cannot roll back previous app data")
                            }
                        } catch (rollbackError: Exception) {
                            rollbackFailures.add(rollbackError)
                        }
                    }
                }
            }

            val retainedBackups = swaps
                .filter { it.oldMoved && it.backup.exists() }
                .map { it.backup.absolutePath }
            if (retainedBackups.isNotEmpty()) {
                val rollbackError = IOException(
                    "Previous app data backups remain at: ${retainedBackups.joinToString()}",
                    error
                )
                rollbackFailures.forEach(rollbackError::addSuppressed)
                throw rollbackError
            }
            rollbackFailures.forEach(error::addSuppressed)
            throw error
        }
    }

    /** Replays or reverses a swap after interruption, inferring the last atomic rename. */
    internal fun recoverDataSwaps(
        swaps: List<DataSwap>,
        rollForward: Boolean,
        rename: (File, File) -> Boolean = { source, destination -> source.renameTo(destination) }
    ) {
        fun exists(file: File) = BzFileUtils.existsOrIsSymlink(file)
        fun checkPath(file: File) {
            if (isSymlink(file)) throw IOException("Restore path became a symbolic link: ${file.absolutePath}")
        }

        swaps.forEach { swap ->
            validateSwapPaths(swap)
            val parent = swap.target.parentFile ?: throw IOException("Invalid restore target")
            checkPath(parent)
            listOf(swap.target, swap.staged, swap.backup, discardFor(swap)).forEach(::checkPath)
        }

        if (rollForward) {
            swaps.forEach { swap ->
                val stageExists = exists(swap.staged)
                val targetExists = exists(swap.target)
                val backupExists = exists(swap.backup)
                if (stageExists) {
                    if (backupExists && targetExists) {
                        throw IOException("Restore transaction has conflicting backup state")
                    }
                    if (targetExists) {
                        if (!rename(swap.target, swap.backup)) {
                            throw IOException("Cannot preserve app data during recovery")
                        }
                    }
                    if (!rename(swap.staged, swap.target)) {
                        throw IOException("Cannot finish app data recovery")
                    }
                } else if (!targetExists) {
                    throw IOException("Restore stage and target are both missing")
                }
            }
            return
        }

        swaps.asReversed().forEach { swap ->
            val discard = discardFor(swap)
            val targetExists = exists(swap.target)
            val backupExists = exists(swap.backup)
            if (backupExists) {
                if (targetExists) {
                    if (exists(discard) || !rename(swap.target, discard)) {
                        throw IOException("Cannot preserve interrupted restored data")
                    }
                }
                if (swap.hadOriginalTarget) {
                    if (!exists(swap.target) && !rename(swap.backup, swap.target)) {
                        throw IOException("Cannot restore previous app data")
                    }
                }
            } else if (swap.hadOriginalTarget) {
                if (!targetExists) throw IOException("Previous app data and its backup are missing")
            } else if (targetExists) {
                if (exists(discard) || !rename(swap.target, discard)) {
                    throw IOException("Cannot remove data created by the interrupted restore")
                }
            }
        }
    }

    private fun dataTargets(packageName: String, userId: Int): List<RestoreTarget> = listOf(
        RestoreTarget("data/credential", BEnvironment.getUserDir(userId), BEnvironment.getDataDir(packageName, userId)),
        RestoreTarget("data/device", BEnvironment.getDeUserDir(userId), BEnvironment.getDeDataDir(packageName, userId)),
        RestoreTarget("data/external", BEnvironment.getExternalUserDir(userId), BEnvironment.getExternalDataDir(packageName, userId)),
        RestoreTarget("data/obb", BEnvironment.getExternalUserDir(userId), BEnvironment.getExternalObbDir(packageName, userId))
    )

    private fun validateSwapPaths(swap: DataSwap) {
        val trustedRoot = swap.trustedRoot ?: return
        listOf(swap.target, swap.staged, swap.backup, discardFor(swap)).forEach { path ->
            if (!BzFileUtils.isContainedWithoutSymlinks(trustedRoot, path)) {
                throw IOException("Restore path escaped its trusted data root")
            }
        }
    }

    private fun rollbackRestore(journal: RestoreDataTransactionJournal?, cause: Throwable) {
        if (journal == null || journal.isCommitted || journal.isRolledBack) return
        try {
            journal.markRollbackRequested()
            recoverDataSwaps(journal.swaps(), rollForward = false)
            journal.markRolledBack()
            journal.cleanup()
        } catch (rollbackError: Exception) {
            cause.addSuppressed(rollbackError)
            Log.e(TAG, "Restore rollback was deferred to startup recovery", rollbackError)
        }
    }

    private fun cleanupCommittedRestore(journal: RestoreDataTransactionJournal) {
        try {
            journal.cleanup()
        } catch (cleanupError: Exception) {
            Log.w(TAG, "Committed restore cleanup will resume on the next startup", cleanupError)
        }
    }

    /** Replays any restore interrupted by process death before another restore starts. */
    @Synchronized
    fun recoverPending(context: Context) {
        val journalDirectory = File(context.filesDir, "bbx-restore-transactions")
        for (journalFile in RestoreDataTransactionJournal.pending(journalDirectory)) {
            val journalKey = journalFile.absolutePath
            if (!scheduledRestoreCleanup.add(journalKey)) continue
            var cleanupScheduled = false
            try {
                val targetsFromHeader = dataTargetsFromJournal(journalFile)
                val journal = RestoreDataTransactionJournal.read(
                    journalFile,
                    targetsFromHeader.map { it.target },
                    targetsFromHeader.map { it.trustedRoot }
                )
                if (targetsFromHeader.any {
                        !BzFileUtils.isContainedWithoutSymlinks(it.trustedRoot, it.target)
                    }
                ) {
                    throw IOException("Restore journal targets are no longer inside their data roots")
                }

                if (!journal.isCommitted && !journal.isRolledBack) {
                    val installed = PackageServiceAccess.call {
                        it.getPackageInfo(journal.packageName, 0, journal.userId)
                    }
                    if (installed == null) {
                        retireUninstalledRestore(journal)
                        Log.i(TAG, "Retired interrupted restore for uninstalled ${journal.packageName}")
                    } else {
                        PackageServiceAccess.call { it.stopPackage(journal.packageName, journal.userId) }
                        var installCommitted = journal.isInstallCommitted
                        if (!journal.isRollbackRequested && !installCommitted) {
                            val installedRestoreId = PackageServiceAccess.call {
                                it.getPackageRestoreInstallId(journal.packageName, journal.userId)
                            }
                            if (shouldRepairMissingInstallCommittedMarker(
                                    journal.restoreId,
                                    installedRestoreId
                                )
                            ) {
                                journal.markInstallCommitted()
                                installCommitted = true
                            }
                        }
                        val installedVersion = if (Build.VERSION.SDK_INT >= 28) {
                            installed.longVersionCode
                        } else {
                            @Suppress("DEPRECATION")
                            installed.versionCode.toLong()
                        }
                        if (journal.isRollbackRequested || !installCommitted) {
                            if (!journal.isRollbackRequested) journal.markRollbackRequested()
                            recoverDataSwaps(journal.swaps(), rollForward = false)
                            journal.markRolledBack()
                        } else {
                            var forward = installedVersion == journal.versionCode
                            if (!journal.isReady && forward && journal.isStaged) {
                                refreshGeneratedNativeLibraries(journal.swaps())
                                journal.markReady()
                            } else if (!journal.isReady) {
                                forward = false
                            }
                            if (!forward) journal.markRollbackRequested()
                            recoverDataSwaps(journal.swaps(), rollForward = forward)
                            if (forward) journal.markCommitted() else journal.markRolledBack()
                            Log.i(
                                TAG,
                                "Recovered ${if (forward) "completed" else "rolled back"} " +
                                    "data restore for ${journal.packageName}"
                            )
                        }
                    }
                }
                Thread({
                    try {
                        journal.cleanup()
                    } catch (cleanupError: Exception) {
                        Log.w(TAG, "Interrupted restore cleanup will retry on a later startup", cleanupError)
                    } finally {
                        scheduledRestoreCleanup.remove(journalKey)
                    }
                }, "bbx-restore-cleanup").apply {
                    isDaemon = true
                    start()
                }
                cleanupScheduled = true
            } finally {
                if (!cleanupScheduled) scheduledRestoreCleanup.remove(journalKey)
            }
        }
    }

    internal fun shouldRepairMissingInstallCommittedMarker(
        expectedRestoreId: String,
        installedRestoreId: String?
    ): Boolean = restoreInstallIdPattern.matches(expectedRestoreId) &&
        installedRestoreId != null && restoreInstallIdPattern.matches(installedRestoreId) &&
        installedRestoreId == expectedRestoreId

    internal fun retireUninstalledRestore(journal: RestoreDataTransactionJournal) {
        // dataTargets() journals credential, device, external, then OBB.
        val obbSwap = journal.swaps().lastOrNull()
            ?: throw IOException("Restore OBB swap is missing")
        if (obbSwap.trustedRoot == null) throw IOException("Restore OBB root is missing")
        validateSwapPaths(obbSwap)
        if (isSymlink(obbSwap.target)) throw IOException("Restore OBB target is a symbolic link")
        if (BzFileUtils.existsOrIsSymlink(obbSwap.target)) deleteTree(obbSwap.target)
        if (BzFileUtils.existsOrIsSymlink(obbSwap.target)) {
            throw IOException("Could not remove uninstalled OBB data: ${obbSwap.target.absolutePath}")
        }
        journal.markRolledBack()
    }

    private fun dataTargetsFromJournal(file: File): List<RestoreTarget> {
        // The journal header is validated against roots reconstructed from its package and profile.
        if (isSymlink(file) || !file.isFile || file.length() !in 1..16 * 1024L) {
            throw IOException("Restore journal is invalid")
        }
        val properties = java.util.Properties().apply { file.inputStream().use { load(it) } }
        val packageName = properties.getProperty("packageName")
            ?: throw IOException("Restore journal package is missing")
        val userId = properties.getProperty("userId")?.toIntOrNull()
            ?: throw IOException("Restore journal profile is invalid")
        if (!packageNamePattern.matches(packageName) || userId < 0) {
            throw IOException("Restore journal identity is invalid")
        }
        return dataTargets(packageName, userId)
    }

    private fun refreshGeneratedNativeLibraries(swaps: List<DataSwap>) {
        val swap = swaps.firstOrNull() ?: return
        if (isSymlink(swap.target) || isSymlink(swap.staged)) {
            throw IOException("Cannot recover generated native libraries through a symbolic link")
        }
        val stagedLib = File(swap.staged, "lib")
        if (BzFileUtils.existsOrIsSymlink(stagedLib)) deleteTree(stagedLib)
        val generatedLib = File(swap.target, "lib")
        if (BzFileUtils.existsOrIsSymlink(generatedLib)) {
            if (isSymlink(generatedLib)) throw IOException("Generated app libraries are a symbolic link")
            copyTree(generatedLib, stagedLib) {}
        }
    }

    private fun writeApksBundle(
        destination: File,
        extracted: File,
        manifest: ArchiveManifest,
        checkCancelled: () -> Unit
    ) {
        ZipOutputStream(BufferedOutputStream(FileOutputStream(destination))).use { zip ->
            writeBundleEntry(zip, safeFile(extracted, "apk/base.apk"), "splits/base.apk", checkCancelled)
            manifest.splits.forEach { split ->
                checkCancelled()
                writeBundleEntry(zip, safeFile(extracted, split.path), "splits/${split.originalName}", checkCancelled)
            }
        }
    }

    private fun writeBundleEntry(
        zip: ZipOutputStream,
        source: File,
        path: String,
        checkCancelled: () -> Unit
    ) {
        zip.putNextEntry(ZipEntry(path))
        BufferedInputStream(FileInputStream(source)).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                checkCancelled()
                val count = input.read(buffer)
                if (count < 0) break
                zip.write(buffer, 0, count)
            }
        }
        zip.closeEntry()
    }

    private fun copyUriToFile(
        context: Context,
        source: Uri,
        destination: File,
        checkCancelled: () -> Unit
    ) {
        val input = context.contentResolver.openInputStream(source)
            ?: throw IOException("Cannot open selected package")
        input.use { sourceStream ->
            BufferedOutputStream(FileOutputStream(destination)).use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    checkCancelled()
                    val count = sourceStream.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_ARCHIVE_BYTES) throw IOException("Package archive is too large")
                    output.write(buffer, 0, count)
                }
            }
        }
    }

    private fun copyTree(source: File, destination: File, checkCancelled: () -> Unit) {
        checkCancelled()
        if (isSymlink(source)) throw IOException("Symbolic link in restored app data")
        if (source.isDirectory) {
            if (!destination.exists() && !destination.mkdirs()) throw IOException("Cannot create app data directory")
            val children = source.listFiles() ?: throw IOException("Cannot read app data directory")
            children.sortedBy(File::getName).forEach { child ->
                copyTree(child, File(destination, child.name), checkCancelled)
            }
        } else if (source.isFile) {
            val parent = destination.parentFile ?: throw IOException("Invalid restored file path")
            if (!parent.exists() && !parent.mkdirs()) throw IOException("Cannot create app data directory")
            BufferedInputStream(FileInputStream(source)).use { input ->
                BufferedOutputStream(FileOutputStream(destination)).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        checkCancelled()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
        } else {
            throw IOException("Unsupported entry in app data")
        }
    }

    internal fun validateArchivePath(path: String, directory: Boolean) {
        val normalized = if (directory) path.removeSuffix("/") else path
        if (normalized.isBlank() || normalized.startsWith('/') || normalized.contains('\\') ||
            normalized.any { it.code < 32 }
        ) throw IOException("Unsafe path in package archive")
        val segments = normalized.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) {
            throw IOException("Unsafe path in package archive")
        }
        if (!directory && normalized in dataRoots) {
            throw IOException("Data root cannot be a file in package archive: $path")
        }
        val isDataPath = isDataFilePath(normalized) || isDataDirectoryPath(normalized)
        val isBase = normalized == "apk/base.apk"
        val isSplit = normalized.startsWith("apk/splits/") && normalized.endsWith(".apk") &&
            normalized.removePrefix("apk/splits/").contains('/').not()
        val isSplitDirectory = directory && normalized == "apk/splits"
        if (directory && (isBase || isSplit)) {
            throw IOException("APK payload cannot be a directory in package archive")
        }
        if (!isDataPath && !isBase && !isSplit && !isSplitDirectory) {
            throw IOException("Unsupported path in package archive: $path")
        }
        if (!directory && normalized.startsWith("apk/") && !isBase && !isSplit) {
            throw IOException("Invalid APK path in package archive")
        }
    }

    private fun isDataFilePath(path: String): Boolean = dataRoots.any { root ->
        path.startsWith("$root/") && path.length > root.length + 1 &&
            !(root == "data/credential" &&
                (path == "data/credential/lib" || path.startsWith("data/credential/lib/")))
    }

    private fun isDataDirectoryPath(path: String): Boolean = dataRoots.any { root ->
        path == root || path.startsWith("$root/") &&
            !(root == "data/credential" && (path == "data/credential/lib" || path.startsWith("data/credential/lib/")))
    }

    private fun safeFile(root: File, relativePath: String): File {
        val base = root.canonicalFile
        val result = File(base, relativePath).canonicalFile
        if (result.path != base.path && !result.path.startsWith(base.path + File.separator)) {
            throw IOException("Unsafe path in package archive")
        }
        return result
    }

    private fun isSymlink(file: File): Boolean {
        return BzFileUtils.isSymlink(file)
    }

    internal fun deleteTree(file: File) {
        if (!BzFileUtils.existsOrIsSymlink(file)) return
        if (isSymlink(file) || !file.isDirectory) {
            if (!file.delete()) throw IOException("Cannot remove temporary app data")
            return
        }
        val children = file.listFiles() ?: throw IOException("Cannot read temporary app data")
        children.forEach(::deleteTree)
        if (!file.delete()) throw IOException("Cannot remove temporary app data directory")
    }

    private fun java.io.InputStream.readBytesBounded(limit: Long): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            total += count
            if (total > limit) throw IOException("Package manifest is too large")
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
