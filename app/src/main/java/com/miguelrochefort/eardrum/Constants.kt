package com.miguelrochefort.eardrum

/**
 * Constants shared by the activity, the service and the boot receiver.
 */
object Constants {
    const val MEDIA_FORMAT = "opus"

    /**
     * Capture layout, chosen in Settings. Mono is the default: one channel is what a
     * phone microphone gives, and it halves the bytes. Stereo doubles the bitrate.
     */
    const val CHANNELS_MONO = "mono"
    const val CHANNELS_STEREO = "stereo"
    val AUDIO_CHANNEL_CHOICES = listOf(CHANNELS_MONO, CHANNELS_STEREO)
    const val DEFAULT_AUDIO_CHANNELS = CHANNELS_MONO

    const val SAMPLING_RATE_HZ = 48_000

    /** Opus bitrate for a layout: 32 kbps mono, 64 kbps stereo (same quality per channel). */
    fun bitrateFor(stereo: Boolean): Int = if (stereo) 64_000 else 32_000

    /** Channel count for a stored setting; anything unrecognised is mono. */
    fun channelCount(choice: String?): Int = if (choice == CHANNELS_STEREO) 2 else 1

    /** Label for a layout in Settings. */
    fun channelsLabel(choice: String): String = when (choice) {
        CHANNELS_STEREO -> "Stereo: 2x storage and upload data, slightly more battery"
        else -> "Mono: lowest storage, upload data and battery use"
    }

    /** Segment lengths offered in Settings, in minutes. */
    val SEGMENT_MINUTES_CHOICES = listOf(1, 2, 5, 10, 15, 30, 45, 60, 90, 120)

    /**
     * Default segment length, in minutes. Longer segments mean fewer recorder re-opens,
     * fewer directory scans and fewer uploads, which is what keeps the radio and the CPU
     * quiet. Speech at 32 kbps makes a 30-minute segment about 7 MB.
     */
    const val DEFAULT_SEGMENT_MINUTES = 30

    /** Hard ceiling on segment length. MediaRecorder is not meant for longer runs. */
    const val MAX_SEGMENT_MINUTES = 120

    /** Retention choices offered in Settings, in days. */
    val RETENTION_DAYS_CHOICES = listOf(1, 3, 7, 14, 30, 90)

    /** Default retention: delete recordings older than this many days. */
    const val DEFAULT_RETENTION_DAYS = 7

    const val PREF_ENABLE_RECORDING = "enable_recording"
    const val PREF_RESUME_PENDING = "resume_pending"

    // SharedPreferences keys shared by the activity, the service and the settings UI.
    const val PREF_SEGMENT_MINUTES = "segment_minutes"
    const val PREF_RETENTION_DAYS = "retention_days"
    const val PREF_MEDIA_FORMAT = "media_format"
    const val PREF_TELEGRAM_TOKEN = "telegram_bot_token"
    const val PREF_TELEGRAM_CHAT_ID = "telegram_chat_id"

    /**
     * Whether uploads may use mobile data. Off by default: recordings then wait in the
     * queue and go out as soon as an unmetered (Wi-Fi) network is available.
     */
    const val PREF_UPLOAD_ON_MOBILE = "upload_on_mobile_data"

    /** Mono or stereo capture, see [CHANNELS_MONO]. */
    const val PREF_AUDIO_CHANNELS = "audio_channels"

    /** Completed upload rows kept in the jobs list; older ones are dropped. */
    const val MAX_SUCCESS_JOB_ROWS = 50

    /**
     * Bot API base URL. Defaults to Telegram's own host; point it at a self-hosted
     * `telegram-bot-api` server to lift the 50 MB upload ceiling to 2000 MB. It is also
     * the seam that lets the upload path be exercised against a local server.
     */
    const val PREF_TELEGRAM_API_BASE = "telegram_api_base"
    const val DEFAULT_TELEGRAM_API_BASE = "https://api.telegram.org"

    // Service actions
    const val ACTION_START_SEGMENT = "com.miguelrochefort.eardrum.action.START_SEGMENT"
    const val ACTION_STOP_USER = "com.miguelrochefort.eardrum.action.STOP_USER"

    /**
     * MediaRecorder cannot write a gap-free stream across alarm boundaries, so 24/7
     * coverage is built from back-to-back segments. Schedule the next segment this
     * many milliseconds before the current one ends to hide the seam.
     */
    const val SEGMENT_OVERLAP_MS = 5 * 1000L

    // ---------------------------------------------------------------- Telegram upload

    /**
     * Upload budget per file, in bytes: 50 MB, the documented `multipart/form-data`
     * ceiling for `sendDocument`.
     *
     * Telegram reserves the right to change it, so this is only an initial estimate.
     * When Telegram rejects a file as too large the app splits it and retries, and
     * tightens [PREF_TELEGRAM_LEARNED_LIMIT] to the size it just rejected — so the
     * effective limit is learned from the server rather than trusted from this
     * constant. See [UploadQueue].
     */
    const val TELEGRAM_UPLOAD_LIMIT_BYTES = 50L * 1024 * 1024

    /**
     * The largest size Telegram has actually refused, learned whenever it answers 413.
     * Unset until a rejection happens; never trusted above [TELEGRAM_UPLOAD_LIMIT_BYTES].
     */
    const val PREF_TELEGRAM_LEARNED_LIMIT = "telegram_learned_limit"

    /**
     * Which token/chat/server the learned limit was measured against. A ceiling is a
     * property of the endpoint, not of the app: the limit learned from one bot or from
     * a test server says nothing about another, so a mismatch invalidates it rather
     * than letting a stale value split every later upload.
     */
    const val PREF_TELEGRAM_LEARNED_FOR = "telegram_learned_for"

    /**
     * Floor on how small the upload limit may be learned or split down to. It exists to
     * stop a pathological loop, not to set a sensible target, so it is small: a limit
     * anywhere above this is honoured, which is what lets the app converge on a real
     * ceiling that is far below the documented one.
     */
    const val MIN_LEARNABLE_LIMIT_BYTES = 64L * 1024

    /** How many times one file may be split further in response to a 413. */
    const val MAX_SPLIT_DEPTH = 8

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
