package com.onebitmonochrome.blacksbbox.network.adblock

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdBlockDomainFilterTest {
    @Test
    fun matchesExactAndSubdomainsCaseInsensitively() {
        assertTrue(AdBlockDomainFilter.isBlocked("doubleclick.net"))
        assertTrue(AdBlockDomainFilter.isBlocked("ADS.DOUBLECLICK.NET."))
    }

    @Test
    fun doesNotMatchLookalikeDomains() {
        assertFalse(AdBlockDomainFilter.isBlocked("notdoubleclick.net"))
        assertFalse(AdBlockDomainFilter.isBlocked("doubleclick.net.example.org"))
        assertFalse(AdBlockDomainFilter.isBlocked("example.org"))
    }

    @Test
    fun handlesEmptyAndRootNames() {
        assertFalse(AdBlockDomainFilter.isBlocked(""))
        assertFalse(AdBlockDomainFilter.isBlocked("."))
    }
}
