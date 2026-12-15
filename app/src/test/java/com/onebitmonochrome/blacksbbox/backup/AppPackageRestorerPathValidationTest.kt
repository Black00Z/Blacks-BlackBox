package com.onebitmonochrome.blacksbbox.backup

import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class AppPackageRestorerPathValidationTest {
    @Test
    fun acceptsApkFilesAndSupportedDataPathsAndDirectories() {
        val validPaths = listOf(
            "apk/base.apk" to false,
            "apk/splits/abi.apk" to false,
            "apk/splits/density.apk" to false,
            "apk/splits" to true,
            "data/credential" to true,
            "data/credential/shared_prefs" to true,
            "data/credential/shared_prefs/settings.xml" to false,
            "data/device" to true,
            "data/device/files/cache" to true,
            "data/external/media/photo.jpg" to false,
            "data/obb" to true,
            "data/obb/main.obb" to false
        )

        validPaths.forEach { (path, directory) ->
            try {
                AppPackageRestorer.validateArchivePath(path, directory)
            } catch (error: IOException) {
                fail("Expected path '$path' (directory=$directory) to be accepted: ${error.message}")
            }
        }
    }

    @Test
    fun rejectsDataRootsAsFilesAndAcceptsThemAsDirectories() {
        val dataRoots = listOf(
            "data/credential",
            "data/device",
            "data/external",
            "data/obb"
        )

        dataRoots.forEach { path ->
            assertRejected(path, directory = false)
            try {
                AppPackageRestorer.validateArchivePath(path, directory = true)
            } catch (error: IOException) {
                fail("Expected path '$path' to be accepted as a directory: ${error.message}")
            }
        }
    }

    @Test
    fun rejectsUnsafeAndUnsupportedPaths() {
        val invalidPaths = listOf(
            "data/credential/../secret" to false,
            "../data/credential/file" to false,
            "/data/credential/file" to false,
            "data/credential\\secret" to false,
            "data//credential/file" to false,
            "data/credential//file" to false,
            "other/file" to false,
            "apk/other.apk" to false,
            "data/credential/lib" to true,
            "data/credential/lib/generated.so" to false,
            "data/credential/lib/nested" to true
        )

        invalidPaths.forEach { (path, directory) ->
            assertRejected(path, directory)
        }
    }

    @Test
    fun rejectsApkPayloadsAsDirectoryEntries() {
        listOf("apk/base.apk/", "apk/splits/abi.apk/", "apk/splits/density.apk/").forEach { path ->
            assertRejected(path, directory = true)
        }
    }

    private fun assertRejected(path: String, directory: Boolean) {
        try {
            AppPackageRestorer.validateArchivePath(path, directory)
            fail("Expected path '$path' (directory=$directory) to be rejected")
        } catch (_: IOException) {
            // Expected: invalid archive paths are rejected with IOException.
        }
    }
}
