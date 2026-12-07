package com.miguelrochefort.eardrum

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure functions of the dontkillmyapp.com mapping. Run with `./gradlew :app:testDebugUnitTest`.
 */
class DkmaHelperTest {

    @Test
    fun mapsAggressiveVendors() {
        assertEquals("xiaomi", DkmaHelper.vendorFor("Xiaomi", "Xiaomi")?.key)
        assertEquals("huawei", DkmaHelper.vendorFor("HUAWEI", "HUAWEI")?.key)
        assertEquals("oneplus", DkmaHelper.vendorFor("OnePlus", "ONEPLUS A6013")?.key)
        assertEquals("samsung", DkmaHelper.vendorFor("samsung", "SM-G991B")?.key)
        assertTrue(DkmaHelper.vendorFor("Xiaomi", "M2101K6G")!!.scripted)
    }

    @Test
    fun unknownVendorFallsBackToGeneralGuide() {
        assertNull(DkmaHelper.vendorFor("SomeCorp", "SomeCorp"))
        assertEquals("general", DkmaHelper.slugFor("SomeCorp", ""))
        assertEquals("https://dontkillmyapp.com/general", "https://dontkillmyapp.com/${DkmaHelper.slugFor("SomeCorp")}")
    }

    @Test
    fun googleDevicesUseAospSlug() {
        assertEquals("google", DkmaHelper.slugFor("Google", "Pixel 7"))
    }

    @Test
    fun vendorsExposeAutostartCandidates() {
        assertNotNull(DkmaHelper.vendorFor("Xiaomi", "")!!.autostartComponents.firstOrNull())
        assertTrue(DkmaHelper.vendorFor("vivo", "")!!.scripted)
    }

    @Test
    fun segmentExtensionFollowsFormat() {
        assertEquals("mp4", AudioRecorderService.extensionFor("video/mpeg"))
        assertEquals("ogg", AudioRecorderService.extensionFor("audio/opus"))
        assertEquals("3gpp", AudioRecorderService.extensionFor("audio/3gpp"))
        assertEquals("3gpp", AudioRecorderService.extensionFor("unknown"))
    }

    @Test
    fun stateNeedsAttentionWhenOptimizationNotIgnored() {
        val state = DkmaHelper.State(
            manufacturer = "Xiaomi",
            vendor = DkmaHelper.vendorFor("Xiaomi", ""),
            batteryOptimizationIgnored = false,
            autostartAvailable = true,
            dkmaUrl = "https://dontkillmyapp.com/xiaomi",
        )
        assertTrue(state.needsAttention)
        assertFalse(state.copy(batteryOptimizationIgnored = true, vendor = null).needsAttention)
    }
}
