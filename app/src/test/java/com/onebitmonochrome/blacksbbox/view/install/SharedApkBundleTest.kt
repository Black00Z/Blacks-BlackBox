package com.onebitmonochrome.blacksbbox.view.install

import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SharedApkBundleTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun recognizesBaseAndConfigurationSplitNames() {
        val sources = listOf(
            source("base.apk", byteArrayOf(1)),
            source("split_config.arm64_v8a.apk", byteArrayOf(2))
        )

        assertTrue(SharedApkBundle.isSplitApkSet(sources))
    }

    @Test
    fun doesNotGroupIndependentApksOrIncompleteSets() {
        assertFalse(
            SharedApkBundle.isSplitApkSet(
                listOf(source("app-a.apk", byteArrayOf(1)), source("app-b.apk", byteArrayOf(2)))
            )
        )
        assertFalse(
            SharedApkBundle.isSplitApkSet(
                listOf(source("base.apk", byteArrayOf(1)), source("base-master.apk", byteArrayOf(2)))
            )
        )
    }

    @Test
    fun archiveKeepsSafeBasenamesAndApkContents() {
        val sources = listOf(
            source("/picked/base.apk", byteArrayOf(1, 2)),
            source("/picked/split_config.arm64_v8a.apk", byteArrayOf(3, 4))
        )
        val archive = File(temporaryFolder.root, "shared.apks")

        SharedApkBundle.writeArchive(sources, archive)

        ZipFile(archive).use { zip ->
            assertEquals(2, zip.size())
            assertArrayEquals(byteArrayOf(1, 2), zip.getInputStream(zip.getEntry("splits/base.apk")).readBytes())
            assertArrayEquals(
                byteArrayOf(3, 4),
                zip.getInputStream(zip.getEntry("splits/split_config.arm64_v8a.apk")).readBytes()
            )
        }
    }

    @Test
    fun duplicateNamesFailAndRemoveStaleArchive() {
        val sources = listOf(
            source("base.apk", byteArrayOf(1)),
            source("split_config.arm64_v8a.apk", byteArrayOf(2)),
            source("split_config.arm64_v8a.apk", byteArrayOf(3))
        )
        val archive = File(temporaryFolder.root, "duplicate.apks")
        archive.writeBytes(byteArrayOf(9))

        try {
            SharedApkBundle.writeArchive(sources, archive)
            throw AssertionError("Expected duplicate split names to be rejected")
        } catch (expected: java.io.IOException) {
            assertFalse(archive.exists())
        }
    }

    @Test
    fun unreadableSourceFailsAndRemovesPartialArchive() {
        val sources = listOf(
            source("base.apk", byteArrayOf(1)),
            SharedApkSource("split_config.arm64_v8a.apk") { null }
        )
        val archive = File(temporaryFolder.root, "unreadable.apks")

        try {
            SharedApkBundle.writeArchive(sources, archive)
            throw AssertionError("Expected an unreadable split source to fail")
        } catch (expected: java.io.IOException) {
            assertFalse(archive.exists())
        }
    }

    @Test
    fun expandedBytesOverLimitFailAndRemovePartialArchive() {
        val sources = listOf(
            source("base.apk", byteArrayOf(1, 2)),
            source("split_config.arm64_v8a.apk", byteArrayOf(3, 4))
        )
        val archive = File(temporaryFolder.root, "too-large.apks")

        try {
            SharedApkBundle.writeArchive(sources, archive, maxEntryBytes = 3, maxTotalBytes = 3)
            throw AssertionError("Expected the aggregate APK size limit to be enforced")
        } catch (expected: java.io.IOException) {
            assertFalse(archive.exists())
        }
    }

    private fun source(name: String, bytes: ByteArray) =
        SharedApkSource(name) { ByteArrayInputStream(bytes) }
}
