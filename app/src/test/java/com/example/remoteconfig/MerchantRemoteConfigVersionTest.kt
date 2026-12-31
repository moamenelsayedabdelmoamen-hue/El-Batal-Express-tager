package com.example.remoteconfig

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MerchantRemoteConfigVersionTest {

    @Test
    fun olderInstalledVersionRequiresUpdate() {
        assertTrue(MerchantRemoteConfig.isVersionLowerThan("8.0", "15.0"))
    }

    @Test
    fun sameVersionDoesNotRequireUpdate() {
        assertFalse(MerchantRemoteConfig.isVersionLowerThan("15.0", "15.0"))
    }

    @Test
    fun newerPatchVersionDoesNotRequireUpdate() {
        assertFalse(MerchantRemoteConfig.isVersionLowerThan("15.0.1", "15.0"))
    }

    @Test
    fun versionPrefixesAreIgnored() {
        assertTrue(MerchantRemoteConfig.isVersionLowerThan("v14.9", "15.0"))
    }

    @Test
    fun emptyMinimumVersionDoesNotBlockTheApp() {
        assertFalse(MerchantRemoteConfig.isVersionLowerThan("15.0", ""))
    }
}
