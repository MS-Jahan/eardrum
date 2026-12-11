package com.miguelrochefort.eardrum

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * Decides whether an upload may start now, and which queued work survives a restart.
 *
 * The decision is split in two so it can be tested on the JVM: [currentNetwork] reads
 * the platform, and [mayUpload] / [resumable] are pure functions of what it found.
 */
object UploadPolicy {

    /** What the device is connected through, reduced to what the upload rule needs. */
    enum class Link { NONE, UNMETERED, METERED }

    /**
     * Unmetered means Wi-Fi or Ethernet. A phone hotspot or a cellular link is metered, so
     * it counts as mobile data even when Android labels the connection as Wi-Fi.
     */
    fun mayUpload(link: Link, mobileDataAllowed: Boolean): Boolean = when (link) {
        Link.UNMETERED -> true
        Link.METERED -> mobileDataAllowed
        Link.NONE -> false
    }

    /** Message shown on a job that is held back, so the reason is visible on the jobs screen. */
    fun waitingMessage(link: Link): String = when (link) {
        Link.NONE -> "Waiting for a network connection"
        else -> "Waiting for Wi-Fi (mobile data uploads are off)"
    }

    /**
     * Jobs left RUNNING by a process that was killed mid-upload. Nothing in this process
     * is running them, so they go back to PENDING and are sent again. Without this they
     * stay RUNNING forever, and the jobs screen hides Retry for a RUNNING row.
     */
    fun resumable(jobs: List<UploadJob>): List<UploadJob> = jobs.map {
        if (it.state == UploadState.RUNNING) {
            it.copy(state = UploadState.PENDING, message = "Interrupted, will send again")
        } else {
            it
        }
    }

    /** Reads the link that uploads would use right now. */
    fun currentLink(context: Context): Link {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return Link.NONE
        val active = cm.activeNetwork ?: return Link.NONE
        val caps = cm.getNetworkCapabilities(active) ?: return Link.NONE
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return Link.NONE
        return if (cm.isActiveNetworkMetered) Link.METERED else Link.UNMETERED
    }
}
