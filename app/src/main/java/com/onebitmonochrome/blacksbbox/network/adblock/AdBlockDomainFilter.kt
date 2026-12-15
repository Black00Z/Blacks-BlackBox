package com.onebitmonochrome.blacksbbox.network.adblock

import android.content.Context
import java.util.Locale

/** Bundled fallback domains plus the latest successfully downloaded hosts list. */
internal object AdBlockDomainFilter {
    private val bundledDomains = setOf(
        "doubleclick.net",
        "googleadservices.com",
        "googlesyndication.com",
        "adservice.google.com",
        "amazon-adsystem.com",
        "applovin.com",
        "applvn.com",
        "inmobi.com",
        "inmobi.net",
        "im-apps.net",
        "chartboost.com",
        "chartboosts.com",
        "unityads.unity3d.com",
        "ads.unity3d.com",
        "vungle.com",
        "ironsrc.com"
    )

    @Volatile
    private var downloadedDomains: Set<String> = emptySet()

    @Volatile
    private var loadedFromDisk = false

    fun loadDownloadedDomains(context: Context) {
        if (loadedFromDisk) return
        synchronized(this) {
            if (loadedFromDisk) return
            downloadedDomains = AdBlockFilterStore(context).readDomains()
            loadedFromDisk = true
        }
    }

    fun replaceDownloadedDomains(domains: Set<String>) {
        downloadedDomains = domains
        loadedFromDisk = true
    }

    fun isBlocked(host: String): Boolean {
        val normalized = host.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        var candidate = normalized
        while (candidate.isNotEmpty()) {
            if (bundledDomains.contains(candidate) || downloadedDomains.contains(candidate)) {
                return true
            }
            val firstDot = candidate.indexOf('.')
            if (firstDot < 0 || firstDot == candidate.lastIndex) return false
            candidate = candidate.substring(firstDot + 1)
        }
        return false
    }
}
