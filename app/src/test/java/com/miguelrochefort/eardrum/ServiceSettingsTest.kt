package com.miguelrochefort.eardrum

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Segment length and retention clamping. These bounds are what keep a bad settings
 * value from spinning the recorder or deleting everything, so they are pinned here.
 *
 * Run with `./gradlew :app:testDebugUnitTest`.
 */
class ServiceSettingsTest {

    @Test
    fun segmentLengthIsClampedToSupportedRange() {
        assertEquals(TimeUnit.MINUTES.toMillis(1), AudioRecorderService.segmentLengthMillis(0))
        assertEquals(TimeUnit.MINUTES.toMillis(1), AudioRecorderService.segmentLengthMillis(-5))
        assertEquals(TimeUnit.MINUTES.toMillis(5), AudioRecorderService.segmentLengthMillis(5))
        // The requested 2-hour maximum must survive untouched.
        assertEquals(TimeUnit.MINUTES.toMillis(120), AudioRecorderService.segmentLengthMillis(120))
        assertEquals(TimeUnit.MINUTES.toMillis(120), AudioRecorderService.segmentLengthMillis(999))
    }

    @Test
    fun retentionNeverDropsBelowOneDay() {
        assertEquals(TimeUnit.DAYS.toMillis(1), AudioRecorderService.retentionMillis(0))
        assertEquals(TimeUnit.DAYS.toMillis(1), AudioRecorderService.retentionMillis(-30))
        assertEquals(TimeUnit.DAYS.toMillis(7), AudioRecorderService.retentionMillis(7))
        assertEquals(TimeUnit.DAYS.toMillis(90), AudioRecorderService.retentionMillis(90))
    }

    @Test
    fun everyOfferedChoiceIsInsideTheSupportedRange() {
        assertTrue(Constants.SEGMENT_MINUTES_CHOICES.all { it in 1..Constants.MAX_SEGMENT_MINUTES })
        assertTrue(Constants.RETENTION_DAYS_CHOICES.all { it >= 1 })
        assertTrue("defaults must be offered as choices", Constants.DEFAULT_SEGMENT_MINUTES in Constants.SEGMENT_MINUTES_CHOICES)
        assertTrue(Constants.DEFAULT_RETENTION_DAYS in Constants.RETENTION_DAYS_CHOICES)
    }

    @Test
    fun labelsReadAsDurations() {
        assertEquals("5 min", Constants.segmentLabel(5))
        assertEquals("1 hour", Constants.segmentLabel(60))
        assertEquals("2 hours", Constants.segmentLabel(120))
        assertEquals("1 day", Constants.retentionLabel(1))
        assertEquals("7 days", Constants.retentionLabel(7))
    }

    @Test
    fun channelSettingMapsToChannelsAndBitrate() {
        assertEquals(1, Constants.channelCount(Constants.CHANNELS_MONO))
        assertEquals(2, Constants.channelCount(Constants.CHANNELS_STEREO))
        assertEquals(1, Constants.channelCount(null))
        assertEquals(1, Constants.channelCount("surround"))
        assertEquals(32_000, Constants.bitrateFor(stereo = false))
        assertEquals(64_000, Constants.bitrateFor(stereo = true))
        assertEquals(Constants.CHANNELS_MONO, Constants.DEFAULT_AUDIO_CHANNELS)
    }
}
