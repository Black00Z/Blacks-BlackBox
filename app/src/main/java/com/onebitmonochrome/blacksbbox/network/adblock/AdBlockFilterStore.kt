package com.onebitmonochrome.blacksbbox.network.adblock

import android.content.Context
import android.util.AtomicFile
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.Locale

internal class AdBlockFilterStore(context: Context) {
    private val directory = File(context.filesDir, FILTER_DIRECTORY)
    private val baseFile = File(directory, FILTER_FILE)
    private val atomicFile = AtomicFile(baseFile)

    fun readDomains(): Set<String> {
        if (!baseFile.isFile || baseFile.length() > MAX_STORED_FILTER_BYTES) return emptySet()
        return try {
            BufferedReader(InputStreamReader(atomicFile.openRead(), StandardCharsets.UTF_8)).useLines { lines ->
                lines.map(String::trim)
                    .filter(StevenBlackHostsParser::isValidDomain)
                    .toSet()
            }
        } catch (_: Exception) {
            emptySet()
        }
    }

    fun saveDomains(domains: Set<String>) {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IllegalStateException("Could not create ad filter directory")
        }

        val output = atomicFile.startWrite()
        try {
            val writer = BufferedWriter(OutputStreamWriter(output, StandardCharsets.UTF_8))
            domains.forEach { domain ->
                writer.write(domain)
                writer.newLine()
            }
            writer.flush()
            atomicFile.finishWrite(output)
        } catch (error: Exception) {
            atomicFile.failWrite(output)
            throw error
        }
    }

    companion object {
        private const val FILTER_DIRECTORY = "adblock"
        private const val FILTER_FILE = "stevenblack-domains.txt"
        private const val MAX_STORED_FILTER_BYTES = 16L * 1024L * 1024L
        const val MIN_DOMAIN_COUNT = 1_000
    }
}

internal object StevenBlackHostsParser {
    private val domainPattern = Regex(
        "(?i)^(?=.{1,253}$)(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+" +
            "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$"
    )

    fun parse(content: String): Set<String> {
        val domains = LinkedHashSet<String>()
        content.lineSequence().forEach { rawLine ->
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) return@forEach

            val columns = line.split(WHITESPACE, limit = 3)
            if (columns.size < 2 || !isBlockedAddress(columns[0])) return@forEach

            val domain = normalize(columns[1])
            if (isValidDomain(domain)) domains.add(domain)
        }
        return domains
    }

    fun isValidDomain(value: String): Boolean {
        val normalized = normalize(value)
        if (normalized.isEmpty() || normalized == "localhost" || normalized.endsWith(".localhost") ||
            normalized == "localdomain" || normalized.endsWith(".localdomain")
        ) return false
        return domainPattern.matches(normalized)
    }

    private fun isBlockedAddress(value: String): Boolean =
        value == "0.0.0.0" || value == "127.0.0.1" || value == "::" || value == "::1"

    private fun normalize(value: String): String =
        value.trim().trimEnd('.').lowercase(Locale.ROOT)

    private val WHITESPACE = Regex("\\s+")
}
