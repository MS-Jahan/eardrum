package com.miguelrochefort.eardrum

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.preference.PreferenceManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Records audio continuously from a microphone foreground service.
 *
 * Coverage is built from back-to-back segments: MediaRecorder cannot produce one
 * infinite file, so the recorder is closed and reopened slightly before the
 * segment limit, with the next segment starting immediately ([Constants.SEGMENT_OVERLAP_MS]).
 * Settings are read from SharedPreferences on every start, so a service restart
 * with a null intent (START_STICKY) resumes with the user's current settings.
 */
class AudioRecorderService : Service() {

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private var wakeLock: PowerManager.WakeLock? = null

    private var recorder: MediaRecorder? = null
    private var isRecording = false
    private var currentPath: String? = null
    private var mediaString: String = MEDIA_3GPP

    private var segmentLengthMs: Long = TimeUnit.MINUTES.toMillis(1)

    private val prefs: SharedPreferences by lazy { PreferenceManager.getDefaultSharedPreferences(this) }

    private val rotateSegment = Runnable { rotate() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        thread = HandlerThread("eardrum-recorder").also { it.start() }
        handler = Handler(thread.looper)

        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "eardrum:recording")
        wakeLock?.setReferenceCounted(false)

        UploadQueue.install(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            Constants.ACTION_STOP_USER -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }

        // Promote before touching settings: applySettings() posts to the handler, and on
        // Android 14+ a restart from the background is refused here. Nothing may assume
        // the service is running past this point.
        if (!promoteToForeground()) return START_NOT_STICKY

        // Settings are re-read on every command, so a change pushed from the activity
        // (segment length, retention) is in force immediately.
        applySettings()
        startIfNeeded()
        // Resume any upload that was waiting for a network, e.g. after a restart.
        UploadQueue.drain(this)
        // START_STICKY: if the OS kills the process it restarts the service with a
        // null intent, and we resume with whatever settings are in effect.
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::handler.isInitialized) {
            handler.removeCallbacksAndMessages(null)
            handler.post { teardownRecorder() }
        } else {
            teardownRecorder()
        }
        if (::thread.isInitialized) thread.quitSafely()
        stopForegroundCompat()
    }

    // ------------------------------------------------------------------ recording

    private fun startIfNeeded() {
        if (isRecording) return
        handler.post {
            startSegment()
            scheduleRotation()
        }
    }

    /**
     * Re-applies the current settings to the running service. Called on every
     * [onStartCommand], so the activity can push a change through without a restart.
     */
    private fun applySettings() {
        segmentLengthMs = segmentLengthMillis(
            prefs.getInt(Constants.PREF_SEGMENT_MINUTES, Constants.DEFAULT_SEGMENT_MINUTES)
        )
        // Re-arm the wake lock against the current segment length; the old timeout was
        // sized for the length in force when this segment began.
        releaseWakeLock()
        acquireWakeLock(segmentLengthMs + WAKE_LOCK_SLACK_MS)
        handler.post { pruneOldRecords() }
    }

    private fun scheduleRotation() {
        handler.removeCallbacks(rotateSegment)
        // Close the current segment before it grows past the requested length.
        val delay = (segmentLengthMs - Constants.SEGMENT_OVERLAP_MS).coerceAtLeast(1_000L)
        handler.postDelayed(rotateSegment, delay)
    }

    private fun rotate() {
        stopSegment()
        startSegment()
        scheduleRotation()
    }

    private fun startSegment() {
        if (isRecording) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "RECORD_AUDIO not granted; stopping service")
            stopSelf()
            return
        }

        val format = prefs.getString(Constants.PREF_MEDIA_FORMAT, Constants.MEDIA_FORMAT) ?: Constants.MEDIA_FORMAT
        // AMR (3gpp) is mono-only, so stereo applies to Opus and mp4 only.
        val wantStereo = format != "3gpp" &&
            Constants.channelCount(prefs.getString(Constants.PREF_AUDIO_CHANNELS, Constants.DEFAULT_AUDIO_CHANNELS)) == 2
        if (startWith(format, wantStereo)) return
        // Some devices refuse stereo for a format. Try mono in the same format before
        // giving up on the format, so one stereo refusal does not change the user's format.
        if (wantStereo && startWith(format, stereo = false)) return
        // One retry with the format every device supports.
        if (format != "3gpp") {
            Log.e(TAG, "Could not start segment with format '$format'; falling back to 3gpp")
            prefs.edit().putString(Constants.PREF_MEDIA_FORMAT, "3gpp").apply()
            startSegment()
        } else {
            stopSelf()
        }
    }

    /** Prepares and starts one segment in [format]. Returns false, with nothing left running, on failure. */
    private fun startWith(format: String, stereo: Boolean): Boolean {
        val candidate = newRecorder()
        try {
            candidate.setAudioSource(MediaRecorder.AudioSource.MIC)
            if (format == "mp4") {
                candidate.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                candidate.setAudioEncoder(MediaRecorder.AudioEncoder.HE_AAC)
                mediaString = "video/mpeg"
            } else if (format == "3gpp") {
                candidate.setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP)
                candidate.setAudioEncoder(MediaRecorder.AudioEncoder.DEFAULT)
                mediaString = MEDIA_3GPP
            } else {
                candidate.setOutputFormat(MediaRecorder.OutputFormat.OGG)
                candidate.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
                mediaString = "audio/opus"
            }
            candidate.setAudioChannels(if (stereo) 2 else 1)
            candidate.setAudioEncodingBitRate(Constants.bitrateFor(stereo))
            candidate.setAudioSamplingRate(Constants.SAMPLING_RATE_HZ)
            val path = newFilePath()
            candidate.setOutputFile(path)
            candidate.prepare()
            candidate.start()
            recorder = candidate
            currentPath = path
            isRecording = true
            updateNotification(path)
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Could not start ${if (stereo) "stereo" else "mono"} segment in '$format'", e)
            candidate.release()
            return false
        }
    }

    private fun stopSegment() {
        if (!isRecording) return
        isRecording = false
        try {
            recorder?.stop()
        } catch (e: Exception) {
            // stop() throws when no valid data was written; the file is unusable then.
            Log.e(TAG, "Recorder stop failed", e)
            currentPath?.let { File(it).takeIf { f -> f.length() == 0L }?.delete() }
            currentPath = null
        }
        try {
            recorder?.reset()
            recorder?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Recorder release failed", e)
        }
        recorder = null
        currentPath?.let { onSegmentFinished(it) }
        currentPath = null
    }

    private fun teardownRecorder() {
        stopSegment()
        releaseWakeLock()
    }

    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(this) else MediaRecorder()

    private fun newFilePath(): String =
        File(getExternalFilesDir(null), "${timeStamp()}.${extensionFor(mediaString)}").absolutePath

    private fun timeStamp(): String {
        // Local device time, so a filename reads the same as the phone's clock.
        // ISO-8601 with the numeric offset (e.g. 2026-12-07T12:38:09+06:00) instead of
        // a literal 'Z', which would falsely claim UTC.
        val df = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
        return df.format(Date())
    }

    // ------------------------------------------------------------------ upload / retention

    private fun onSegmentFinished(path: String) {
        val file = File(path)
        if (!file.exists() || file.length() == 0L) {
            file.delete()
            return
        }
        // Hand it to Telegram when configured. The recorder never depends on this
        // succeeding: a failed or deferred upload keeps the file and shows up in Jobs.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.INTERNET) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            UploadQueue.enqueue(this, file)
        }
        pruneOldRecords()
    }

    /**
     * Enforces retention: deletes recordings older than the configured window, except
     * those still waiting to upload. Only recording files are considered, never the
     * upload job list or split parts.
     *
     * Called after every finished segment and once on service start, so lowering the
     * retention setting takes effect immediately rather than only when a new
     * recording completes.
     */
    private fun pruneOldRecords() {
        val dir = getExternalFilesDir(null) ?: return
        val cutoff = System.currentTimeMillis() - retentionMillis(
            prefs.getInt(Constants.PREF_RETENTION_DAYS, Constants.DEFAULT_RETENTION_DAYS)
        )
        // A recording still waiting for its upload is kept, even past the window: deleting
        // it would lose audio the user chose to send. Storage grows until Wi-Fi returns.
        val pending = UploadJobStore.load(dir)
            .filter { it.state == UploadState.PENDING || it.state == UploadState.RUNNING }
            .map { it.id }
            .toSet()
        dir.listFiles()?.forEach { file ->
            if (isRecording(file) && file.name !in pending && file.lastModified() < cutoff) file.delete()
        }
    }

    private fun isRecording(file: File): Boolean =
        file.isFile && file.extension.lowercase() in RECORDING_EXTENSIONS && !file.name.contains("-part")

    // ------------------------------------------------------------------ foreground

    /**
     * Promotes the service to the foreground. On Android 14+ this must happen with
     * the `microphone` type while the app still counts as in-use, otherwise the
     * platform throws; a failure is reported instead of crashing the app.
     */
    private fun promoteToForeground(): Boolean {
        return try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(null),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                else
                    0
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "Not allowed to start microphone foreground service", e)
            stopSelf()
            false
        }
    }

    private fun updateNotification(path: String?) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try {
            manager.notify(NOTIFICATION_ID, buildNotification(path))
        } catch (e: SecurityException) {
            Log.w(TAG, "Cannot update notification", e)
        }
    }

    private fun buildNotification(path: String?): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, AudioRecorderService::class.java).setAction(Constants.ACTION_STOP_USER),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setOngoing(true)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(path?.let { File(it).name } ?: getString(R.string.notification_text))
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(open)
            .addAction(0, getString(R.string.notification_stop), stop)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // IMPORTANCE_LOW keeps the ongoing notification visible without sound.
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    // ------------------------------------------------------------------ power

    private fun acquireWakeLock(timeoutMs: Long) {
        if (wakeLock?.isHeld == true) return
        try {
            wakeLock?.acquire(timeoutMs)
        } catch (e: Exception) {
            Log.w(TAG, "Wake lock unavailable", e)
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock?.isHeld == true) {
            try {
                wakeLock?.release()
            } catch (e: Exception) {
                Log.w(TAG, "Wake lock release failed", e)
            }
        }
    }

    companion object {
        private const val TAG = "Eardrum"
        private const val CHANNEL_ID = "com.miguelrochefort.channel.audiorecorderservice"
        private const val NOTIFICATION_ID = 2
        private const val MEDIA_3GPP = "audio/3gpp"
        private const val WAKE_LOCK_SLACK_MS = 60 * 1000L
        private val RECORDING_EXTENSIONS = setOf("ogg", "mp4", "3gpp")

        /**
         * Segment length in milliseconds. Clamped to [Constants.MAX_SEGMENT_MINUTES]:
         * MediaRecorder is not built for longer single files, so the stored value is
         * never trusted directly.
         */
        fun segmentLengthMillis(minutes: Int): Long =
            TimeUnit.MINUTES.toMillis(minutes.coerceIn(1, Constants.MAX_SEGMENT_MINUTES).toLong())

        /** Retention window in milliseconds; at least one day so cleanup never wipes everything. */
        fun retentionMillis(days: Int): Long = TimeUnit.DAYS.toMillis(days.coerceAtLeast(1).toLong())

        fun extensionFor(mediaString: String): String = when (mediaString) {
            "video/mpeg" -> "mp4"
            "audio/opus" -> "ogg"
            else -> "3gpp"
        }
    }
}
