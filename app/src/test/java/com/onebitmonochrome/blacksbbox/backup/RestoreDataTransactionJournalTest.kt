package com.onebitmonochrome.blacksbbox.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule
import java.io.File
import java.io.IOException

class RestoreDataTransactionJournalTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun readyMarkerRequiresTheApkInstallToHaveReturnedSuccessfully() {
        val journal = createJournal(rootsWithOriginalData())
        journal.swaps().forEach { assertTrue(it.staged.mkdirs()) }
        journal.markStaged()
        journal.markStaged()

        try {
            journal.markReady()
            throw AssertionError("Expected an unconfirmed install to be rejected")
        } catch (_: IOException) {
            assertFalse(journal.isReady)
        }
    }

    @Test
    fun emptyPhaseMarkerIsRejectedDuringRecoveryReads() {
        val journal = createJournal(rootsWithOriginalData())
        val stagedMarker = markerFile(journal, "staged")
        assertTrue(stagedMarker.createNewFile())

        try {
            journal.isStaged
            throw AssertionError("Expected an empty phase marker to be rejected")
        } catch (_: IOException) {
            assertTrue(stagedMarker.exists())
        }
    }

    @Test
    fun repeatedPhaseWriteDoesNotAcceptCorruptedExistingMarker() {
        val journal = createJournal(rootsWithOriginalData())
        val stagedMarker = markerFile(journal, "staged")
        stagedMarker.writeBytes(byteArrayOf(0))

        try {
            journal.markStaged()
            throw AssertionError("Expected a corrupted phase marker to be rejected")
        } catch (_: IOException) {
            assertTrue(stagedMarker.exists())
        }
    }

    @Test
    fun forwardRecoveryFinishesSwapsInterruptedAtDifferentRenames() {
        val roots = rootsWithOriginalData()
        val journal = createJournal(roots)
        val swaps = journal.swaps()
        swaps.forEachIndexed { index, swap ->
            assertTrue(swap.staged.mkdirs())
            swap.staged.resolve("restored.txt").writeText("restored-$index")
        }
        journal.markStaged()
        journal.markInstallCommitted()
        journal.markReady()

        assertTrue(swaps[0].target.renameTo(swaps[0].backup))
        assertTrue(swaps[1].target.renameTo(swaps[1].backup))
        assertTrue(swaps[1].staged.renameTo(swaps[1].target))

        val reloaded = RestoreDataTransactionJournal.read(journalFile(journal), roots)
        AppPackageRestorer.recoverDataSwaps(reloaded.swaps(), rollForward = true)

        swaps.forEachIndexed { index, swap ->
            assertEquals("restored-$index", swap.target.resolve("restored.txt").readText())
        }
        reloaded.markCommitted()
        val persistedJournal = journalFile(journal)
        reloaded.cleanup()
        assertFalse(persistedJournal.exists())
        assertTrue(swaps.none { it.backup.exists() || it.staged.exists() })
    }

    @Test
    fun committedSwapKeepsPreviousDataUntilJournalCleanup() {
        val roots = rootsWithOriginalData()
        val journal = createJournal(roots)
        val swaps = journal.swaps()
        swaps.forEachIndexed { index, swap ->
            assertTrue(swap.staged.mkdirs())
            swap.staged.resolve("restored.txt").writeText("restored-$index")
        }
        journal.markStaged()
        journal.markInstallCommitted()
        journal.markReady()

        AppPackageRestorer.applyDataSwaps(swaps)
        journal.markCommitted()

        swaps.forEachIndexed { index, swap ->
            assertEquals("restored-$index", swap.target.resolve("restored.txt").readText())
            assertEquals("original-$index", swap.backup.resolve("original.txt").readText())
        }
        assertTrue(swaps.all { it.backup.isDirectory })

        val persistedJournal = journalFile(journal)
        journal.cleanup()

        assertFalse(persistedJournal.exists())
        assertTrue(swaps.none { it.backup.exists() || it.staged.exists() })
    }

    @Test
    fun rollbackRestoresPreviousDataAfterSomeRootsWereReplaced() {
        val roots = rootsWithOriginalData()
        val journal = createJournal(roots)
        val swaps = journal.swaps()
        swaps.forEachIndexed { index, swap ->
            assertTrue(swap.staged.mkdirs())
            swap.staged.resolve("restored.txt").writeText("restored-$index")
        }
        journal.markStaged()
        journal.markInstallCommitted()
        journal.markReady()

        assertTrue(swaps[1].target.renameTo(swaps[1].backup))
        assertTrue(swaps[1].staged.renameTo(swaps[1].target))

        AppPackageRestorer.recoverDataSwaps(swaps, rollForward = false)

        roots.forEachIndexed { index, target ->
            assertEquals("original-$index", target.resolve("original.txt").readText())
            assertFalse(target.resolve("restored.txt").exists())
        }
        journal.markRolledBack()
        journal.cleanup()
    }

    @Test
    fun rollbackRemovesDataCreatedForAPreviouslyAbsentTarget() {
        val root = temporary.newFolder("new-app-data")
        val targets = (0 until 4).map { File(root, "target-$it") }
        val journal = createJournal(targets)
        val swaps = journal.swaps()
        swaps.forEachIndexed { index, swap ->
            assertTrue(swap.staged.mkdirs())
            swap.staged.resolve("restored.txt").writeText("restored-$index")
        }
        journal.markStaged()
        journal.markInstallCommitted()
        journal.markReady()
        swaps.forEach { swap ->
            assertTrue(swap.target.mkdirs()) // Package installation created an empty data root.
            assertTrue(swap.target.renameTo(swap.backup))
            assertTrue(swap.staged.renameTo(swap.target))
        }

        AppPackageRestorer.recoverDataSwaps(swaps, rollForward = false)

        assertTrue(targets.none { it.exists() })
        journal.markRolledBack()
        journal.cleanup()
    }

    @Test
    fun absentPackageRetiresRestoreWithoutRestoringUninstalledData() {
        val roots = rootsWithOriginalData()
        val journal = createJournal(roots)
        val swaps = journal.swaps()
        swaps.forEachIndexed { index, swap ->
            assertTrue(swap.staged.mkdirs())
            swap.staged.resolve("restored.txt").writeText("restored-$index")
        }
        journal.markStaged()
        journal.markInstallCommitted()
        journal.markReady()

        swaps.forEachIndexed { index, swap ->
            assertTrue(swap.target.renameTo(swap.backup))
            assertTrue(swap.staged.renameTo(swap.target))
            if (index != 3) {
                AppPackageRestorer.deleteTree(swap.target) // Uninstall removed CE, DE, and external data.
            }
            assertTrue(discardFor(swap).mkdirs())
            assertTrue(swap.backup.isDirectory)
        }
        assertTrue(swaps[3].target.resolve("restored.txt").isFile)
        val persistedJournal = journalFile(journal)

        AppPackageRestorer.retireUninstalledRestore(journal)
        journal.cleanup()

        assertTrue(roots.none { it.exists() })
        assertTrue(swaps.none { it.staged.exists() || it.backup.exists() || discardFor(it).exists() })
        assertFalse(persistedJournal.exists())
        assertTrue(RestoreDataTransactionJournal.pending(File(temporary.root, "journals")).isEmpty())
        assertTrue(File(temporary.root, "journals").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun journalRejectsTargetsOutsideExpectedVirtualDataRoots() {
        val roots = rootsWithOriginalData()
        val journal = createJournal(roots)
        val wrongRoots = roots.toMutableList().apply { this[0] = File(temporary.root, "other") }

        try {
            RestoreDataTransactionJournal.read(journalFile(journal), wrongRoots)
            throw AssertionError("Expected the changed target to be rejected")
        } catch (_: IOException) {
            assertTrue(journalFile(journal).exists())
        }
    }

    private fun rootsWithOriginalData(): List<File> {
        val root = temporary.newFolder("existing-app-data")
        return (0 until 4).map { index ->
            File(root, "target-$index").apply {
                assertTrue(mkdirs())
                resolve("original.txt").writeText("original-$index")
            }
        }
    }

    private fun createJournal(targets: List<File>) = RestoreDataTransactionJournal.create(
        File(temporary.root, "journals"), "example.app", 0, 7L, targets
    )

    private fun journalFile(journal: RestoreDataTransactionJournal): File {
        val journals = RestoreDataTransactionJournal.pending(File(temporary.root, "journals"))
        assertEquals(1, journals.size)
        return journals.single()
    }

    private fun markerFile(journal: RestoreDataTransactionJournal, suffix: String) =
        File(File(temporary.root, "journals"), "restore-${journal.restoreId}.$suffix")
}
