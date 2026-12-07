package com.miguelrochefort.eardrum

/**
 * Constants shared by the activity, the service and the boot receiver.
 */
object Constants {
    /** Upload is opt-in: an empty endpoint means "record locally only". */
    const val API_URL = ""
    const val MEDIA_FORMAT = "opus"

    /** Segment lengths offered in Settings, in minutes. */
    val SEGMENT_MINUTES_CHOICES = listOf(1, 2, 5, 10, 15, 30, 45, 60, 90, 120)

    /** Default segment length, in minutes. */
    const val DEFAULT_SEGMENT_MINUTES = 1

    /** Hard ceiling on segment length. MediaRecorder is not meant for longer runs. */
    const val MAX_SEGMENT_MINUTES = 120

    /** Retention choices offered in Settings, in days. */
    val RETENTION_DAYS_CHOICES = listOf(1, 3, 7, 14, 30, 90)

    /** Default retention: delete recordings older than this many days. */
    const val DEFAULT_RETENTION_DAYS = 7

    /**
     * Safety floor on the number of files kept regardless of age. `0` disables it,
     * which is the default — cleanup is driven by the retention setting the user can
     * see, not by a hidden file count.
     */
    const val MAX_STORED_FILES = 0

    const val UUID_PREF_KEY = "uuid"
    const val PREF_ENABLE_RECORDING = "enable_recording"
    const val PREF_RESUME_PENDING = "resume_pending"
    const val PREF_ON_DEVICE_PROCESSING = "on_device_processing"

    // SharedPreferences keys shared by the activity, the service and the settings UI.
    const val PREF_SEGMENT_MINUTES = "segment_minutes"
    const val PREF_RETENTION_DAYS = "retention_days"
    const val PREF_MEDIA_FORMAT = "media_format"
    const val PREF_API_ENDPOINT = "api_endpoint"

    // Service actions
    const val ACTION_START_SEGMENT = "com.miguelrochefort.eardrum.action.START_SEGMENT"
    const val ACTION_STOP_SEGMENT = "com.miguelrochefort.eardrum.action.STOP_SEGMENT"
    const val ACTION_STOP_USER = "com.miguelrochefort.eardrum.action.STOP_USER"

    /**
     * MediaRecorder cannot write a gap-free stream across alarm boundaries, so 24/7
     * coverage is built from back-to-back segments. Schedule the next segment this
     * many milliseconds before the current one ends to hide the seam.
     */
    const val SEGMENT_OVERLAP_MS = 5 * 1000L

    /** Label for a segment-length choice, e.g. "5 min" or "2 hours". */
    fun segmentLabel(minutes: Int): String = when {
        minutes < 60 -> "$minutes min"
        minutes == 60 -> "1 hour"
        minutes % 60 == 0 -> "${minutes / 60} hours"
        else -> "${minutes / 60} h ${minutes % 60} min"
    }

    /** Label for a retention choice, e.g. "1 day" or "7 days". */
    fun retentionLabel(days: Int): String = if (days == 1) "1 day" else "$days days"
}
