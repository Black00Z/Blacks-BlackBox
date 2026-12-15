package com.onebitmonochrome.blacksbbox.backup

import top.niunaijun.blackbox.utils.BzFileUtils
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Properties
import java.util.UUID

/** Durable intent for the multi-directory data swap performed by a package restore. */
internal class RestoreDataTransactionJournal private constructor(
    private val directory: File,
    private val file: File,
    val restoreId: String,
    val packageName: String,
    val userId: Int,
    val versionCode: Long,
    private val targets: List<File>,
    private val originalTargets: List<Boolean>,
    private val trustedRoots: List<File>
) {
    private fun marker(suffix: String) = File(directory, "restore-$restoreId.$suffix")

    val isStaged: Boolean get() = hasMarker("staged")
    val isInstallCommitted: Boolean get() = hasMarker("install-committed")
    val isReady: Boolean get() = hasMarker("ready")
    val isCommitted: Boolean get() = hasMarker("committed")
    val isRollbackRequested: Boolean get() = hasMarker("rollback-requested")
    val isRolledBack: Boolean get() = hasMarker("rolled-back")

    fun swaps(): List<AppPackageRestorer.DataSwap> = targets.mapIndexed { index, target ->
        val parent = target.parentFile ?: throw IOException("Invalid restore target")
        AppPackageRestorer.DataSwap(
            target = target,
            staged = File(parent, ".bbx-restore-stage-$restoreId-$index"),
            backup = File(parent, ".bbx-restore-backup-$restoreId-$index"),
            hadOriginalTarget = originalTargets[index],
            trustedRoot = trustedRoots[index]
        )
    }

    fun markStaged() = writeMarker("staged")
    fun markInstallCommitted() {
        if (!isStaged) throw IOException("Cannot commit an unstaged app install")
        writeMarker("install-committed")
    }
    fun markReady() {
        if (!isInstallCommitted) throw IOException("Cannot ready an uncommitted app install")
        if (swaps().any { BzFileUtils.isSymlink(it.staged) || !it.staged.isDirectory }) {
            throw IOException("Cannot ready an incomplete data stage")
        }
        writeMarker("ready")
    }
    fun markCommitted() {
        if (!isReady) throw IOException("Cannot commit an unready restore")
        if (swaps().any { BzFileUtils.isSymlink(it.target) || !it.target.isDirectory }) {
            throw IOException("Cannot commit an incomplete data swap")
        }
        writeMarker("committed")
    }
    fun markRollbackRequested() = writeMarker("rollback-requested")
    fun markRolledBack() = writeMarker("rolled-back")

    /** Removes transaction-owned sibling trees first, then its durable journal. */
    fun cleanup() {
        swaps().forEach { swap ->
            val discard = discardFor(swap)
            val trustedRoot = swap.trustedRoot ?: throw IOException("Restore root is missing")
            listOf(swap.staged, swap.backup, discard).forEach { path ->
                if (!BzFileUtils.isContainedWithoutSymlinks(trustedRoot, path)) {
                    throw IOException("Restore artifact escaped its trusted data root")
                }
                if (!BzFileUtils.existsOrIsSymlink(path)) return@forEach
                if (BzFileUtils.isSymlink(path)) throw IOException("Refusing to clean a symbolic link")
                AppPackageRestorer.deleteTree(path)
                if (BzFileUtils.existsOrIsSymlink(path)) {
                    throw IOException("Could not remove restore artifact: ${path.absolutePath}")
                }
            }
        }
        if (BzFileUtils.existsOrIsSymlink(file) && (BzFileUtils.isSymlink(file) || !file.delete())) {
            throw IOException("Could not remove restore journal: ${file.absolutePath}")
        }
        listOf("staged", "install-committed", "ready", "committed", "rollback-requested", "rolled-back").forEach { suffix ->
            val marker = marker(suffix)
            if (BzFileUtils.existsOrIsSymlink(marker)) {
                if (BzFileUtils.isSymlink(marker) || !marker.delete()) {
                    throw IOException("Could not remove restore marker: ${marker.absolutePath}")
                }
            }
        }
    }

    private fun writeMarker(suffix: String) = writeDurable(marker(suffix), byteArrayOf(1))

    private fun hasMarker(suffix: String): Boolean {
        val path = marker(suffix)
        if (!BzFileUtils.existsOrIsSymlink(path)) return false
        if (BzFileUtils.isSymlink(path) || !path.isFile || path.length() != 1L) {
            throw IOException("Restore marker is invalid: ${path.absolutePath}")
        }
        val valid = path.inputStream().use { input ->
            input.read() == 1 && input.read() == -1
        }
        if (!valid) throw IOException("Restore marker is invalid: ${path.absolutePath}")
        return true
    }

    companion object {
        private const val FORMAT_VERSION = 1
        private val packagePattern = Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*")
        private val idPattern = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        private val journalNamePattern = Regex("restore-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\\.txn")
        private const val MAX_JOURNAL_BYTES = 16 * 1024L

        fun create(
            directory: File,
            packageName: String,
            userId: Int,
            versionCode: Long,
            targets: List<File>,
            trustedRoots: List<File> = targets.map {
                it.parentFile ?: throw IOException("Invalid restore target")
            }
        ): RestoreDataTransactionJournal {
            validateArguments(packageName, userId, versionCode, targets, trustedRoots)
            ensureDirectory(directory)
            val originalTargets = targets.mapIndexed { index, target ->
                if (BzFileUtils.isSymlink(target)) throw IOException("Cannot journal a symbolic-link data target")
                if (target.exists() && !target.isDirectory) throw IOException("App data target is not a directory")
                if (!BzFileUtils.isContainedWithoutSymlinks(trustedRoots[index], target)) {
                    throw IOException("Restore target escaped its trusted data root")
                }
                target.exists()
            }
            val id = UUID.randomUUID().toString()
            val file = File(directory, "restore-$id.txn")
            val properties = Properties().apply {
                setProperty("formatVersion", FORMAT_VERSION.toString())
                setProperty("restoreId", id)
                setProperty("packageName", packageName)
                setProperty("userId", userId.toString())
                setProperty("versionCode", versionCode.toString())
                setProperty("rootCount", targets.size.toString())
                targets.forEachIndexed { index, target ->
                    setProperty("target.$index", target.absoluteFile.canonicalPath)
                    setProperty("root.$index", trustedRoots[index].absoluteFile.canonicalPath)
                    setProperty("original.$index", originalTargets[index].toString())
                }
            }
            writeProperties(file, properties)
            return RestoreDataTransactionJournal(
                directory, file, id, packageName, userId, versionCode, targets, originalTargets, trustedRoots
            )
        }

        fun pending(directory: File): List<File> {
            if (!BzFileUtils.existsOrIsSymlink(directory)) return emptyList()
            if (BzFileUtils.isSymlink(directory) || !directory.isDirectory) {
                throw IOException("Restore journal directory is invalid")
            }
            return (directory.listFiles() ?: throw IOException("Cannot list restore journals"))
                .filter { journalNamePattern.matches(it.name) }
                .sortedBy(File::getName)
        }

        fun read(
            file: File,
            expectedTargets: List<File>,
            expectedTrustedRoots: List<File> = expectedTargets.map {
                it.parentFile ?: throw IOException("Invalid restore target")
            }
        ): RestoreDataTransactionJournal {
            if (BzFileUtils.isSymlink(file) || !file.isFile || file.length() !in 1..MAX_JOURNAL_BYTES) {
                throw IOException("Restore journal is invalid")
            }
            validateArguments("placeholder.package", 0, 0, expectedTargets, expectedTrustedRoots)
            val properties = Properties()
            file.inputStream().use { properties.load(it) }
            if (properties.getProperty("formatVersion") != FORMAT_VERSION.toString()) {
                throw IOException("Unsupported restore journal version")
            }
            val id = properties.getProperty("restoreId") ?: throw IOException("Restore id is missing")
            if (!idPattern.matches(id) || file.name != "restore-$id.txn") {
                throw IOException("Restore journal name is invalid")
            }
            val packageName = properties.getProperty("packageName") ?: throw IOException("Package is missing")
            val userId = properties.getProperty("userId")?.toIntOrNull()
                ?: throw IOException("Profile id is invalid")
            val versionCode = properties.getProperty("versionCode")?.toLongOrNull()
                ?: throw IOException("Package version is invalid")
            val rootCount = properties.getProperty("rootCount")?.toIntOrNull()
                ?: throw IOException("Restore root count is invalid")
            validateArguments(packageName, userId, versionCode, expectedTargets, expectedTrustedRoots)
            if (rootCount != expectedTargets.size) throw IOException("Restore root count does not match")

            val originalTargets = expectedTargets.mapIndexed { index, target ->
                val recordedPath = properties.getProperty("target.$index")
                    ?: throw IOException("Restore target is missing")
                if (recordedPath != target.absoluteFile.canonicalPath) {
                    throw IOException("Restore target does not match the virtual app data root")
                }
                val recordedRoot = properties.getProperty("root.$index")
                    ?: throw IOException("Restore root is missing")
                if (recordedRoot != expectedTrustedRoots[index].absoluteFile.canonicalPath) {
                    throw IOException("Restore root does not match the virtual app data root")
                }
                properties.getProperty("original.$index")?.toBooleanStrictOrNull()
                    ?: throw IOException("Restore target state is invalid")
            }
            val directory = file.parentFile ?: throw IOException("Restore journal has no parent")
            return RestoreDataTransactionJournal(
                directory, file, id, packageName, userId, versionCode, expectedTargets,
                originalTargets, expectedTrustedRoots
            )
        }

        private fun validateArguments(
            packageName: String,
            userId: Int,
            versionCode: Long,
            targets: List<File>,
            trustedRoots: List<File>
        ) {
            if (!packagePattern.matches(packageName) || userId < 0 || versionCode < 0 ||
                targets.size != 4 || trustedRoots.size != targets.size ||
                targets.any { it.parentFile == null }
            ) {
                throw IOException("Restore transaction parameters are invalid")
            }
        }

        private fun ensureDirectory(directory: File) {
            val parent = directory.parentFile ?: throw IOException("Restore journal path is invalid")
            if (BzFileUtils.isSymlink(directory) || BzFileUtils.isSymlink(parent)) {
                throw IOException("Restore journal path contains a symbolic link")
            }
            if (!directory.exists() && !directory.mkdirs()) {
                throw IOException("Cannot create restore journal directory")
            }
            if (!directory.isDirectory) throw IOException("Restore journal path is not a directory")
        }

        private fun writeProperties(file: File, properties: Properties) {
            val temporary = File(file.parentFile, "${file.name}.tmp")
            if (BzFileUtils.existsOrIsSymlink(file) || BzFileUtils.existsOrIsSymlink(temporary)) {
                throw IOException("Restore journal path already exists")
            }
            try {
                FileOutputStream(temporary).use { output ->
                    properties.store(output, "BlackBox restore transaction")
                    output.fd.sync()
                }
                if (!temporary.renameTo(file)) throw IOException("Cannot publish restore journal")
            } catch (error: Exception) {
                temporary.delete()
                throw error
            }
        }

        private fun writeDurable(file: File, bytes: ByteArray) {
            if (BzFileUtils.existsOrIsSymlink(file)) {
                if (BzFileUtils.isSymlink(file) || !file.isFile || file.length() != bytes.size.toLong()) {
                    throw IOException("Restore marker is invalid: ${file.absolutePath}")
                }
                val existingBytes = file.inputStream().use { it.readBytes() }
                if (!existingBytes.contentEquals(bytes)) {
                    throw IOException("Restore marker is invalid: ${file.absolutePath}")
                }
                return
            }
            val temporary = File(file.parentFile, "${file.name}.tmp")
            if (BzFileUtils.existsOrIsSymlink(temporary)) {
                if (BzFileUtils.isSymlink(temporary) || !temporary.delete()) {
                    throw IOException("Cannot replace temporary restore marker")
                }
            }
            try {
                FileOutputStream(temporary).use { output ->
                    output.write(bytes)
                    output.fd.sync()
                }
                if (!temporary.renameTo(file)) throw IOException("Cannot publish restore marker")
            } catch (error: Exception) {
                temporary.delete()
                throw error
            }
        }
    }
}

internal fun discardFor(swap: AppPackageRestorer.DataSwap): File {
    val backupPrefix = ".bbx-restore-backup-"
    if (!swap.backup.name.startsWith(backupPrefix)) throw IOException("Restore backup name is invalid")
    return File(swap.backup.parentFile, ".bbx-restore-discard-${swap.backup.name.removePrefix(backupPrefix)}")
}
