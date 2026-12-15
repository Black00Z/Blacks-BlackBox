package com.onebitmonochrome.blacksbbox.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class PackageArchiveWriterTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun writesDataAndDigestWithoutGeneratedLibDirectory() {
        val root = temporary.newFolder("data")
        root.resolve("shared_prefs").mkdir()
        root.resolve("shared_prefs/settings.xml").writeText("hello")
        root.resolve("lib").mkdir()
        root.resolve("lib/generated.so").writeText("generated")
        val output = ByteArrayOutputStream()
        lateinit var saved: List<ArchivedFile>
        ZipOutputStream(output).use { zip ->
            val writer = PackageArchiveWriter(zip) {}
            writer.writeTree(root, "data/credential", setOf("lib"))
            saved = writer.files.toList()
        }
        val entries = readEntries(output.toByteArray())
        assertEquals("hello", entries["data/credential/shared_prefs/settings.xml"])
        assertFalse(entries.keys.any { it.contains("generated.so") })
        assertEquals(1, saved.size)
        assertEquals(5L, saved[0].size)
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824", saved[0].sha256)
    }

    @Test
    fun refusesLinksToFilesOutsideTheAppData() {
        val root = temporary.newFolder("data")
        val secret = temporary.newFile("outside").apply { writeText("secret") }
        Files.createSymbolicLink(root.resolve("link").toPath(), secret.toPath())
        ZipOutputStream(ByteArrayOutputStream()).use { zip ->
            try {
                PackageArchiveWriter(zip) {}.writeTree(root, "data/credential")
                fail("A symbolic link must not be followed")
            } catch (error: IOException) {
                assertTrue(error.message!!.contains("Symbolic link"))
            }
        }
    }

    @Test
    fun refusesDataRootThatIsASymbolicLink() {
        val target = temporary.newFolder("target")
        target.resolve("secret").writeText("secret")
        val rootLink = temporary.root.toPath().resolve("data-link")
        Files.createSymbolicLink(rootLink, target.toPath())
        val output = ByteArrayOutputStream()

        ZipOutputStream(output).use { zip ->
            try {
                PackageArchiveWriter(zip) {}.writeTree(rootLink.toFile(), "data/credential")
                fail("A symbolic-link data root must not be followed")
            } catch (error: IOException) {
                assertTrue(error.message!!.contains("symbolic link", ignoreCase = true))
            }
        }

        assertTrue(readEntryNames(output.toByteArray()).isEmpty())
    }

    @Test
    fun refusesNestedSymbolicLinkToOutsideDirectory() {
        val root = temporary.newFolder("data")
        val outside = temporary.newFolder("outside")
        outside.resolve("secret").writeText("secret")
        Files.createSymbolicLink(root.resolve("linked").toPath(), outside.toPath())
        val output = ByteArrayOutputStream()

        ZipOutputStream(output).use { zip ->
            try {
                PackageArchiveWriter(zip) {}.writeTree(root, "data/credential")
                fail("A symbolic link to an outside directory must not be followed")
            } catch (error: IOException) {
                assertTrue(error.message!!.contains("Symbolic link"))
            }
        }

        assertFalse(readEntryNames(output.toByteArray()).any { it.contains("secret") })
    }

    @Test
    fun cancellationBeforeFirstEntryProducesNoRecordsOrEntries() {
        val root = temporary.newFolder("data")
        root.resolve("file").writeText("contents")
        val output = ByteArrayOutputStream()
        val cancellation = CancellationException("cancelled")
        lateinit var writer: PackageArchiveWriter

        ZipOutputStream(output).use { zip ->
            writer = PackageArchiveWriter(zip) { throw cancellation }
            try {
                writer.writeTree(root, "data/credential")
                fail("Cancellation must propagate")
            } catch (error: CancellationException) {
                assertTrue(error === cancellation)
            }
        }

        assertTrue(writer.files.isEmpty())
        assertTrue(readEntryNames(output.toByteArray()).isEmpty())
    }

    @Test
    fun preservesEmptyDirectoriesExcludesOnlyRootLibAndIncludesNestedLib() {
        val root = temporary.newFolder("data")
        root.resolve("empty").mkdir()
        root.resolve("lib").mkdir()
        root.resolve("lib/generated.so").writeText("generated")
        root.resolve("nested/lib").mkdirs()
        root.resolve("nested/lib/kept.so").writeText("kept")
        val output = ByteArrayOutputStream()

        ZipOutputStream(output).use { zip ->
            PackageArchiveWriter(zip) {}.writeTree(root, "data/credential", setOf("lib"))
        }

        val entries = readEntryNames(output.toByteArray())
        assertTrue(entries.contains("data/credential/empty/"))
        assertFalse(entries.any { it == "data/credential/lib/" || it.startsWith("data/credential/lib/") })
        assertTrue(entries.contains("data/credential/nested/lib/"))
        assertTrue(entries.contains("data/credential/nested/lib/kept.so"))
    }

    @Test
    fun refusesFilenameContainingBackslash() {
        val root = temporary.newFolder("data")
        Files.createFile(root.toPath().resolve("unsupported\\name"))

        ZipOutputStream(ByteArrayOutputStream()).use { zip ->
            try {
                PackageArchiveWriter(zip) {}.writeTree(root, "data/credential")
                fail("A filename containing a backslash must be rejected")
            } catch (_: IOException) {
                // Expected: backslashes are not supported in archived filenames.
            }
        }
    }

    @Test
    fun skipsNonRegularRuntimeLockEntriesButKeepsRegularData() {
        val root = temporary.newFolder("data")
        root.resolve("places.sqlite").writeText("history")
        val lock = root.resolve("lock")
        val process = ProcessBuilder("mkfifo", lock.absolutePath).start()
        assertEquals(0, process.waitFor())
        assertTrue(lock.exists())
        assertFalse(lock.isFile)
        assertFalse(lock.isDirectory)

        val output = ByteArrayOutputStream()
        lateinit var skipped: List<String>
        ZipOutputStream(output).use { zip ->
            val writer = PackageArchiveWriter(zip) {}
            writer.writeTree(root, "data/credential")
            skipped = writer.skippedRuntimeEntries.toList()
        }

        assertEquals(listOf("data/credential/lock"), skipped)
        assertEquals("history", readEntries(output.toByteArray())["data/credential/places.sqlite"])
    }

    @Test
    fun exportsRegularLockFilesAsAppData() {
        val root = temporary.newFolder("data")
        root.resolve("places.sqlite").writeText("history")
        root.resolve("lock").writeText("persistent app data")

        val output = ByteArrayOutputStream()
        lateinit var skipped: List<String>
        ZipOutputStream(output).use { zip ->
            val writer = PackageArchiveWriter(zip) {}
            writer.writeTree(root, "data/credential")
            skipped = writer.skippedRuntimeEntries.toList()
        }

        assertTrue(skipped.isEmpty())
        val entries = readEntries(output.toByteArray())
        assertEquals("persistent app data", entries["data/credential/lock"])
        assertEquals("history", entries["data/credential/places.sqlite"])
    }

    @Test
    fun exportsDirectoryNamedLockAndItsContents() {
        val root = temporary.newFolder("data")
        val lockDirectory = root.resolve("lock")
        assertTrue(lockDirectory.mkdir())
        lockDirectory.resolve("state.bin").writeText("persistent directory data")

        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            PackageArchiveWriter(zip) {}.writeTree(root, "data/credential")
        }

        val entries = readEntries(output.toByteArray())
        assertEquals("persistent directory data", entries["data/credential/lock/state.bin"])
    }

    @Test
    fun refusesFileThatChangesWhileBeingCopied() {
        val source = temporary.newFile("changing").apply { writeText("old") }
        var checks = 0
        ZipOutputStream(ByteArrayOutputStream()).use { zip ->
            try {
                PackageArchiveWriter(zip) {
                    checks++
                    if (checks == 2) source.writeText("changed content")
                }.writeFile("data/file", source)
                fail("An unstable file must not produce a successful export")
            } catch (error: IOException) {
                assertTrue(error.message!!.contains("changed during export"))
            }
        }
    }

    private fun readEntries(bytes: ByteArray): Map<String, String> {
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
                zip.closeEntry()
            }
        }
        return entries
    }

    private fun readEntryNames(bytes: ByteArray): Set<String> {
        val entries = mutableSetOf<String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries += entry.name
                zip.closeEntry()
            }
        }
        return entries
    }
}
