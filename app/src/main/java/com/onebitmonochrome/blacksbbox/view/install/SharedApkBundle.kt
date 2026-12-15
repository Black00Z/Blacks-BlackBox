package com.onebitmonochrome.blacksbbox.view.install

import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class SharedApkSource(
    val displayName: String,
    val openInputStream: () -> InputStream?
)

internal object SharedApkBundle {
    private const val MAX_ENTRY_BYTES = 2L * 1024 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 4L * 1024 * 1024 * 1024

    fun isSplitApkSet(sources: List<SharedApkSource>): Boolean {
        if (sources.size < 2) return false
        val names = sources.map { safeApkName(it.displayName)?.lowercase() ?: return false }
        val baseCount = names.count(::isBaseApkName)
        return baseCount == 1 && names.any(::isSplitApkName)
    }

    @Throws(IOException::class)
    fun writeArchive(sources: List<SharedApkSource>, destination: File) =
        writeArchive(sources, destination, MAX_ENTRY_BYTES, MAX_TOTAL_BYTES)

    @Throws(IOException::class)
    internal fun writeArchive(
        sources: List<SharedApkSource>,
        destination: File,
        maxEntryBytes: Long,
        maxTotalBytes: Long
    ) {
        try {
            if (maxEntryBytes <= 0 || maxTotalBytes <= 0) {
                throw IOException("Shared split APK limits must be positive")
            }
            if (!isSplitApkSet(sources)) {
                throw IOException("The shared files do not look like a base-plus-split APK set")
            }

            val names = sources.map { safeApkName(it.displayName)!! }
            if (names.toSet().size != names.size) {
                throw IOException("The shared split APK set contains duplicate file names")
            }

            ZipOutputStream(BufferedOutputStream(destination.outputStream())).use { zip ->
                zip.setLevel(Deflater.NO_COMPRESSION)
                var totalBytes = 0L
                sources.forEachIndexed { index, source ->
                    val entryName = names[index]
                    zip.putNextEntry(ZipEntry("splits/$entryName"))
                    val input = source.openInputStream()
                        ?: throw IOException("Could not open shared APK: ${source.displayName}")
                    val copiedBytes = input.use { stream ->
                        copyBounded(stream, zip, maxEntryBytes, maxTotalBytes - totalBytes)
                    }
                    totalBytes += copiedBytes
                    zip.closeEntry()
                }
            }
        } catch (error: Exception) {
            destination.delete()
            if (error is IOException) throw error
            throw IOException("Could not package the shared split APK set", error)
        }
    }

    private fun copyBounded(
        input: InputStream,
        output: OutputStream,
        entryLimit: Long,
        totalRemaining: Long
    ): Long {
        val limit = minOf(entryLimit, totalRemaining)
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var copied = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            if (copied > limit - read) {
                throw IOException("Shared split APK data exceeds the staging limit")
            }
            output.write(buffer, 0, read)
            copied += read
        }
        return copied
    }

    private fun safeApkName(displayName: String): String? {
        val fileName = displayName.trim().replace('\\', '/').substringAfterLast('/')
        if (fileName.isBlank() || fileName == "." || fileName == "..") return null
        if (!fileName.lowercase().endsWith(".apk")) return null
        return fileName
    }

    private fun isBaseApkName(name: String): Boolean =
        name == "base.apk" || name == "base-master.apk" || name == "base_master.apk"

    private fun isSplitApkName(name: String): Boolean =
        name.startsWith("split_") || name.startsWith("split-") || name.startsWith("split.")
}
