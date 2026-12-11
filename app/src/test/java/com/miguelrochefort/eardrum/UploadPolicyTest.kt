package com.miguelrochefort.eardrum

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Wi-Fi-only rule and what survives a restart. Pure logic, no device needed. */
class UploadPolicyTest {

    @Test
    fun unmeteredNetworkAlwaysUploads() {
        assertTrue(UploadPolicy.mayUpload(UploadPolicy.Link.UNMETERED, mobileDataAllowed = false))
        assertTrue(UploadPolicy.mayUpload(UploadPolicy.Link.UNMETERED, mobileDataAllowed = true))
    }

    @Test
    fun meteredLinkWaitsUnlessMobileDataIsAllowed() {
        assertFalse(UploadPolicy.mayUpload(UploadPolicy.Link.METERED, mobileDataAllowed = false))
        assertTrue(UploadPolicy.mayUpload(UploadPolicy.Link.METERED, mobileDataAllowed = true))
    }

    @Test
    fun noNetworkNeverUploads() {
        assertFalse(UploadPolicy.mayUpload(UploadPolicy.Link.NONE, mobileDataAllowed = true))
        assertFalse(UploadPolicy.mayUpload(UploadPolicy.Link.NONE, mobileDataAllowed = false))
    }

    @Test
    fun waitingMessageSaysWhy() {
        assertTrue(UploadPolicy.waitingMessage(UploadPolicy.Link.METERED).contains("Wi-Fi"))
        assertTrue(UploadPolicy.waitingMessage(UploadPolicy.Link.NONE).contains("network"))
    }

    @Test
    fun jobKilledMidUploadIsSentAgain() {
        val running = job("a.ogg", UploadState.RUNNING)
        val done = job("b.ogg", UploadState.SUCCESS)
        val failed = job("c.ogg", UploadState.FAILED)

        val resumed = UploadPolicy.resumable(listOf(running, done, failed))

        assertEquals(UploadState.PENDING, resumed[0].state)
        assertEquals(UploadState.SUCCESS, resumed[1].state)
        assertEquals(UploadState.FAILED, resumed[2].state)
    }

    @Test
    fun pendingJobsSurviveTheJobStoreRoundTrip() {
        val dir = createTempDir("eardrum-policy")
        try {
            val jobs = listOf(job("2026-12-11T08:00:00+06:00.ogg", UploadState.PENDING))
            UploadJobStore.save(dir, jobs)
            assertEquals(jobs, UploadPolicy.resumable(UploadJobStore.load(dir)))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun job(name: String, state: UploadState) = UploadJob(
        id = name, fileName = name, sizeBytes = 1L, state = state,
        attempts = 1, updatedAt = 0L, message = ""
    )

}
