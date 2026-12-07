package com.miguelrochefort.eardrum

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.MediaRecorder
import android.os.BatteryManager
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Response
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

    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + job)

    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private var wakeLock: PowerManager.WakeLock? = null

    private var recorder: MediaRecorder? = null
    private var isRecording = false
    private var currentPath: String? = null
    private var mediaString: String = MEDIA_3GPP

    private var segmentLengthMs: Long = TimeUnit.MINUTES.toMillis(1)

    private val prefs: SharedPreferences by lazy { PreferenceManager.getDefaultSharedPreferences(this) }

    private var locationManager: LocationManager? = null
    private var currentLocation: Location? = null
    private val locationListener = LocationListener { currentLocation = it }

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

        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager?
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
        // START_STICKY: if the OS kills the process it restarts the service with a
        // null intent, and we resume with whatever settings are in effect.
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        job.cancelChildren()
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
        registerLocationUpdates()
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
            try {
                candidate.setAudioChannels(2)
            } catch (e: Exception) {
                Log.w(TAG, "Stereo not supported, continuing in mono", e)
            }
            candidate.setAudioEncodingBitRate(128_000)
            candidate.setAudioSamplingRate(48_000)
            val path = newFilePath()
            candidate.setOutputFile(path)
            candidate.prepare()
            candidate.start()
            recorder = candidate
            currentPath = path
            isRecording = true
            updateNotification(path)
        } catch (e: Exception) {
            Log.e(TAG, "Could not start segment with format '$format'", e)
            candidate.release()
            // One retry with the format every device supports.
            if (format != "3gpp") {
                prefs.edit().putString(Constants.PREF_MEDIA_FORMAT, "3gpp").apply()
                startSegment()
            } else {
                stopSelf()
            }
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
        locationManager?.removeUpdates(locationListener)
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
        val endpoint = prefs.getString(Constants.PREF_API_ENDPOINT, Constants.API_URL).orEmpty()
        val file = File(path)
        if (!file.exists() || file.length() == 0L) {
            file.delete()
            return
        }
        if (endpoint.isNotBlank() && ContextCompat.checkSelfPermission(
                this, Manifest.permission.INTERNET
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            uploadSegment(file, endpoint)
        }
        pruneOldRecords()
    }

    /**
     * Uploads one finished segment. The local file is deleted only after a
     * successful response, so a dead endpoint never costs a recording.
     */
    private fun uploadSegment(file: File, endpoint: String) {
        val status = captureStatus(file)
        val mediaType = mediaString.toMediaType()
        scope.launch {
            try {
                val body = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("sensor_id", status.sensorID)
                    .addFormDataPart("timestamp", status.timestamp)
                    .addFormDataPart("lat", status.lat.toString())
                    .addFormDataPart("lon", status.lon.toString())
                    .addFormDataPart("accuracy", status.accuracy.toString())
                    .addFormDataPart("battery", status.battery.toString())
                    .addFormDataPart("temperature", status.temperature.toString())
                    .addFormDataPart("audio_file", file.name, file.asRequestBody(mediaType))
                    .build()
                val request = Request.Builder()
                    .url(endpoint)
                    .addHeader("accept", "application/json")
                    .addHeader("Accept-Encoding", "identity")
                    .post(body)
                    .build()
                OkHttpClient().newCall(request).execute().use { response: Response ->
                    if (response.isSuccessful) {
                        file.delete()
                    } else {
                        Log.e(TAG, "Upload failed with ${response.code}; keeping ${file.name}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Upload failed; keeping ${file.name}", e)
            }
        }
    }

    /**
     * Enforces retention: deletes recordings older than the configured window, plus
     * the [Constants.MAX_STORED_FILES] count guard when it is enabled.
     *
     * Called after every finished segment and once on service start, so lowering the
     * retention setting takes effect immediately rather than only when a new
     * recording completes.
     */
    private fun pruneOldRecords() {
        val dir = getExternalFilesDir(null) ?: return
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        val cutoff = System.currentTimeMillis() - retentionMillis(
            prefs.getInt(Constants.PREF_RETENTION_DAYS, Constants.DEFAULT_RETENTION_DAYS)
        )
        files.filter { it.lastModified() < cutoff }.forEach { it.delete() }

        if (Constants.MAX_STORED_FILES > 0) {
            val remaining = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
            val excess = remaining.size - Constants.MAX_STORED_FILES
            if (excess > 0) remaining.take(excess).forEach { it.delete() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun captureStatus(file: File): Status {
        var lat = 0f
        var lon = 0f
        var accuracy = 0f
        val granted = hasLocationPermission()
        val location = if (granted) {
            runCatching {
                locationManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    ?: locationManager?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            }.getOrNull()
        } else {
            null
        } ?: currentLocation
        location?.let {
            lat = it.latitude.toFloat()
            lon = it.longitude.toFloat()
            accuracy = it.accuracy
        }

        val batteryStatus = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val battery = batteryStatus?.let {
            val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (scale > 0) level * 100f / scale else 0f
        } ?: 0f
        val temperature = batteryStatus
            ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
            ?.takeIf { it > 0 }?.div(10.0) ?: 0.0

        return Status(
            sensorID = prefs.getString(Constants.UUID_PREF_KEY, "unknown") ?: "unknown",
            timestamp = file.nameWithoutExtension,
            lat = lat,
            lon = lon,
            accuracy = accuracy,
            battery = battery,
            temperature = temperature
        )
    }

    @SuppressLint("MissingPermission")
    private fun registerLocationUpdates() {
        if (!hasLocationPermission()) return
        try {
            if (locationManager?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true) {
                locationManager?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 60_000L, 0f, locationListener)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Location updates unavailable", e)
        }
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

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
