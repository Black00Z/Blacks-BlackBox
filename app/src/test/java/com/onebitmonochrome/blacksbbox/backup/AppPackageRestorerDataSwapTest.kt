package com.onebitmonochrome.blacksbbox.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class AppPackageRestorerDataSwapTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun rejectsDanglingSymlinkAtRestoreTarget() {
        val parent = temporary.newFolder("dangling-target")
        val target = File(parent, "target")
        val staged = File(parent, "staged").apply { mkdirs() }
        val backup = File(parent, "backup")
        Files.createSymbolicLink(target.toPath(), File(parent, "missing").toPath())

        try {
            AppPackageRestorer.applyDataSwaps(listOf(AppPackageRestorer.DataSwap(target, staged, backup)))
            fail("Expected a symbolic link to be rejected")
        } catch (expected: IOException) {
            assertTrue(Files.isSymbolicLink(target.toPath()))
            assertTrue(staged.isDirectory)
        }
    }

    @Test
    fun restoresBothOriginalTargetsWhenInstallingSecondStageFails() {
        val parent = temporary.newFolder("app-data")
        val first = createSwap(parent, "first")
        val second = createSwap(parent, "second")

        try {
            AppPackageRestorer.applyDataSwaps(listOf(first, second)) { source, destination ->
                if (source == second.staged && destination == second.target) {
                    false
                } else {
                    source.renameTo(destination)
                }
            }
            fail("Expected installing the second staged tree to fail")
        } catch (error: IOException) {
            assertEquals("Cannot install restored app data", error.message)
        }

        assertEquals("original-first", first.target.resolve("original.txt").readText())
        assertEquals("original-second", second.target.resolve("original.txt").readText())
        assertFalse(first.backup.exists())
        assertFalse(second.backup.exists())
    }

    @Test
    fun reportsAndRetainsBackupWhenRestoringItFailsDuringRollback() {
        val parent = temporary.newFolder("app-data")
        val first = createSwap(parent, "first")
        val second = createSwap(parent, "second")

        try {
            AppPackageRestorer.applyDataSwaps(listOf(first, second)) { source, destination ->
                if ((source == second.staged && destination == second.target) ||
                    (source == second.backup && destination == second.target)
                ) {
                    false
                } else {
                    source.renameTo(destination)
                }
            }
            fail("Expected the stage install and backup restore to fail")
        } catch (error: IOException) {
            assertTrue(error.message!!.contains(second.backup.absolutePath))
        }

        assertTrue(second.backup.isDirectory)
        assertEquals("original-second", second.backup.resolve("original.txt").readText())
        assertEquals("original-first", first.target.resolve("original.txt").readText())
    }

    private fun createSwap(parent: File, name: String): AppPackageRestorer.DataSwap {
        val target = File(parent, "$name-target")
        val staged = File(parent, "$name-staged")
        val backup = File(parent, "$name-backup")
        assertTrue(target.mkdirs())
        assertTrue(staged.mkdirs())
        target.resolve("original.txt").writeText("original-$name")
        staged.resolve("restored.txt").writeText("restored-$name")
        return AppPackageRestorer.DataSwap(target, staged, backup)
    }
}
