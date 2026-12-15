package com.onebitmonochrome.blacksbbox.data

import org.junit.Assert.assertEquals
import org.junit.Test

class AppsRepositoryTest {
    private val repository = AppsRepository()

    @Test
    fun normalizesApkSourceUrisAndPassesThroughValidSources() {
        val cases = listOf(
            "" to "",
            "   \t  " to "",
            "com.example.app" to "com.example.app",
            "/storage/emulated/0/app.apk" to "/storage/emulated/0/app.apk",
            "  /storage/emulated/0/app.apk  " to "/storage/emulated/0/app.apk",
            "content:/authority/document/1" to "content://authority/document/1",
            "/content:/authority/document/1" to "content://authority/document/1",
            "file:/storage/emulated/0/app.apk" to "file:///storage/emulated/0/app.apk",
            "/file:/storage/emulated/0/app.apk" to "file:///storage/emulated/0/app.apk",
            "file://authority/path/app.apk" to "file://authority/path/app.apk",
            "file:///storage/emulated/0/app.apk" to "file:///storage/emulated/0/app.apk",
            "content://authority/document/1" to "content://authority/document/1"
        )

        cases.forEach { (source, expected) ->
            assertEquals("source: '$source'", expected, repository.normalizeApkSource(source))
        }
    }
}
