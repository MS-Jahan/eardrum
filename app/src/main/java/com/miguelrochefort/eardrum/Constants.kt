package com.miguelrochefort.eardrum

/**
 * Constants shared by the activity, the service and the boot receiver.
 */
object Constants {
    /** Upload is opt-in: an empty endpoint means "record locally only". */
    const val API_URL = ""
    const val RECORDING_LENGTH = 1.0f
    const val RECORDING_INTERVAL = 10.0f
    const val MEDIA_FORMAT = "opus"
    const val RECORDING_PERMISSIONS = 1

    /** Keep at most this many finished recordings on disk. */
    const val MAX_STORED_FILES = 96

    const val UUID_PREF_KEY = "uuid"
    const val PREF_ENABLE_RECORDING = "enable_recording"
    const val PREF_RESUME_PENDING = "resume_pending"
    const val PREF_ON_DEVICE_PROCESSING = "on_device_processing"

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

    /** Guard against a settings value that would make the app spin. */
    const val MIN_SEGMENT_MINUTES = 0.5f
}
