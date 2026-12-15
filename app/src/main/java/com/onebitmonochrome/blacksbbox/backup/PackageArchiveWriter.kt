package com.onebitmonochrome.blacksbbox.backup

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class ArchivedFile(val path: String, val size: Long, val sha256: String)

/**
 * Writes regular files only. In particular, never follow a link out of an app's data directory.
 */
internal class PackageArchiveWriter(
    private val zip: ZipOutputStream,
    private val checkCancelled: () -> Unit
) {
    val files = mutableListOf<ArchivedFile>()
    val skippedRuntimeEntries = mutableListOf<String>()

    fun writeFile(path: String, source: File) {
        checkCancelled()
        if (isSymlink(source) || !source.isFile || !source.canRead()) {
            throw IOException("Cannot read regular file: " + source.name)
        }
        val expectedSize = source.length()
        val expectedModified = source.lastModified()
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        val entry = ZipEntry(path)
        if (expectedModified > 0) entry.time = expectedModified
        zip.putNextEntry(entry)
        source.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                checkCancelled()
                val count = input.read(buffer)
                if (count == -1) break
                zip.write(buffer, 0, count)
                digest.update(buffer, 0, count)
                size += count
            }
        }
        zip.closeEntry()
        if (size != expectedSize || source.length() != expectedSize ||
            source.lastModified() != expectedModified
        ) {
            throw IOException("File changed during export: " + source.name)
        }
        files.add(ArchivedFile(path, size, digest.digest().joinToString("") {
            "%02x".format(it.toInt() and 0xff)
        }))
    }

    fun writeTree(root: File, archiveRoot: String, excludeRootNames: Set<String> = emptySet()) {
        checkCancelled()
        if (isSymlink(root)) throw IOException("Data directory is a symbolic link: " + root.name)
        if (!root.exists()) return
        if (!root.isDirectory) throw IOException("Data directory is invalid: " + root.name)
        writeDirectory(root, archiveRoot.trimEnd('/') + "/", excludeRootNames)
    }

    private fun writeDirectory(directory: File, path: String, excluded: Set<String>) {
        checkCancelled()
        zip.putNextEntry(ZipEntry(path))
        zip.closeEntry()
        val children = directory.listFiles()
            ?: throw IOException("Cannot read data directory: " + directory.name)
        for (child in children.sortedBy { it.name }) {
            checkCancelled()
            if (child.name in excluded) continue
            if (child.name == "." || child.name == ".." ||
                child.name.any { it == '\\' || it.code < 32 }
            ) {
                throw IOException("Unsupported filename in app data")
            }
            if (isSymlink(child)) throw IOException("Symbolic link in app data: " + child.name)
            val childPath = path + child.name
            when {
                child.isDirectory -> writeDirectory(child, childPath + "/", emptySet())
                child.isFile -> writeFile(childPath, child)
                child.name == "lock" -> skippedRuntimeEntries.add(childPath)
                else -> throw IOException("Unsupported file in app data: " + child.name)
            }
        }
    }

    private fun isSymlink(file: File): Boolean {
        val parent = file.parentFile ?: return false
        return File(parent.canonicalFile, file.name).absoluteFile != file.canonicalFile
    }
}
