package com.miguelrochefort.eardrum

import android.content.Context
import android.os.Build
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.preference.PreferenceManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns every Telegram upload: it records a job per file, holds jobs back while the
 * network is one uploads may not use, splits what is too large to send, uploads the
 * pieces, and keeps enough state for the jobs screen to retry.
 *
 * Uploads are gated by [UploadPolicy]: on mobile data they wait unless the user has
 * switched "upload on mobile data" on. A waiting job stays PENDING on disk, so it
 * survives a restart and is sent when an unmetered network comes up.
 *
 * One drain loop runs at a time ([draining]), and every job runs under [lock], so a
 * retry or a new recording never races an upload already in flight.
 *
 * Uploading never deletes the recording itself. Only temporary split parts are removed,
 * so a failed or retried upload always still has something to send and retention, not
 * the uploader, decides when the audio goes away.
 */
object UploadQueue {

    private const val TAG = "Eardrum"

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val lock = Mutex()
    private val draining = AtomicBoolean(false)
    private val installed = AtomicBoolean(false)

    private val _jobs = MutableStateFlow<List<UploadJob>>(emptyList())

    /** Observable job list for the jobs screen. */
    val jobs: StateFlow<List<UploadJob>> = _jobs

    private fun filesDir(context: Context): File? = context.getExternalFilesDir(null)

    fun refresh(context: Context) {
        val dir = filesDir(context) ?: return
        _jobs.value = UploadJobStore.load(dir)
    }

    /**
     * Registers, once per process, a callback that retries the queue whenever a network
     * comes up. It is process-wide and survives the service being stopped, so a queued
     * upload still goes out when Wi-Fi returns with recording turned off. The system
     * delivers these events, so the app does not poll.
     */
    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: run {
            installed.set(false)
            return
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                drain(app)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                // Fires when the default network changes, so Wi-Fi replacing mobile data is
                // seen once Wi-Fi is actually the network uploads will use.
                cm.registerDefaultNetworkCallback(callback)
            } else {
                cm.registerNetworkCallback(
                    NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    callback
                )
            }
        } catch (e: RuntimeException) {
            // SecurityException without ACCESS_NETWORK_STATE, or too many callbacks.
            installed.set(false)
            Log.w(TAG, "Network callback unavailable; queue drains on app start only", e)
        }
    }

    /**
     * Queues a freshly finished recording. Does nothing without a token, chat id, or
     * the INTERNET permission: recording must never depend on uploads being set up.
     */
    fun enqueue(context: Context, file: File) {
        val app = context.applicationContext
        val prefs = PreferenceManager.getDefaultSharedPreferences(app)
        if (!TelegramClient.isConfigured(
                prefs.getString(Constants.PREF_TELEGRAM_TOKEN, null),
                prefs.getString(Constants.PREF_TELEGRAM_CHAT_ID, null)
            )
        ) {
            return
        }
        val dir = filesDir(app) ?: return

        scope.launch {
            lock.withLock {
                val jobs = UploadJobStore.load(dir).filterNot { it.id == file.name }.toMutableList()
                jobs += UploadJob(
                    id = file.name,
                    fileName = file.name,
                    sizeBytes = file.length(),
                    state = UploadState.PENDING,
                    attempts = 0,
                    updatedAt = System.currentTimeMillis(),
                    message = queuedMessage(app, "Queued")
                )
                persist(dir, jobs)
            }
            drain(app)
        }
    }

    /**
     * Re-queues a finished or failed job. Retry obeys the same network rule as a new
     * upload: on mobile data with the setting off it waits for Wi-Fi rather than
     * spending mobile data.
     */
    fun retry(context: Context, id: String) {
        val app = context.applicationContext
        val dir = filesDir(app) ?: return
        scope.launch {
            lock.withLock {
                val jobs = UploadJobStore.load(dir).toMutableList()
                val index = jobs.indexOfFirst { it.id == id }
                if (index < 0 || jobs[index].state == UploadState.RUNNING) return@withLock
                jobs[index] = jobs[index].copy(
                    state = UploadState.PENDING,
                    updatedAt = System.currentTimeMillis(),
                    message = queuedMessage(app, "Retrying")
                )
                persist(dir, jobs)
            }
            drain(app)
        }
    }

    /** Drops a job row without touching the recording. */
    fun forget(context: Context, id: String) {
        val app = context.applicationContext
        val dir = filesDir(app) ?: return
        scope.launch {
            lock.withLock {
                persist(dir, UploadJobStore.load(dir).filterNot { it.id == id })
            }
        }
    }

    /**
     * Starts sending queued work if the network allows it. Safe to call often: if a drain
     * is already running it picks up new work itself, and the check after it finishes
     * catches anything queued in between.
     */
    fun drain(context: Context) {
        val app = context.applicationContext
        scope.launch {
            if (!draining.compareAndSet(false, true)) return@launch
            try {
                sendPending(app)
            } finally {
                draining.set(false)
            }
            if (hasSendablePending(app)) drain(app)
        }
    }

    // ------------------------------------------------------------------ the work

    /** Sends PENDING jobs oldest-first until the queue empties or the network stops allowing it. */
    private suspend fun sendPending(app: Context) {
        val dir = filesDir(app) ?: return
        while (true) {
            // Recover interrupted jobs before the network check, so a job left RUNNING by a
            // killed process is shown as waiting even while mobile data is blocked. Any real
            // running job holds the lock, so nothing here is mid-upload.
            val next = lock.withLock {
                val loaded = UploadJobStore.load(dir)
                val recovered = UploadPolicy.resumable(loaded)
                if (recovered != loaded) persist(dir, recovered)
                recovered.filter { it.state == UploadState.PENDING }.minByOrNull { it.id }
            }
            if (next == null || !mayUploadNow(app)) return
            val deferred = lock.withLock { runJob(app, File(dir, next.id)) }
            if (deferred) return
        }
    }

    private fun hasSendablePending(app: Context): Boolean {
        val dir = filesDir(app) ?: return false
        return UploadJobStore.load(dir).any { it.state == UploadState.PENDING } && mayUploadNow(app)
    }

    private fun mobileDataAllowed(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(Constants.PREF_UPLOAD_ON_MOBILE, false)

    private fun mayUploadNow(context: Context): Boolean =
        UploadPolicy.mayUpload(UploadPolicy.currentLink(context), mobileDataAllowed(context))

    /** [base] when the upload may go now, otherwise the reason it is waiting. */
    private fun queuedMessage(context: Context, base: String): String {
        val link = UploadPolicy.currentLink(context)
        return if (UploadPolicy.mayUpload(link, mobileDataAllowed(context))) base
        else UploadPolicy.waitingMessage(link)
    }

    /** Identifies the endpoint a limit was measured against: server, bot and chat. */
    private fun endpointFingerprint(prefs: android.content.SharedPreferences): String {
        val base = prefs.getString(Constants.PREF_TELEGRAM_API_BASE, null)
            .orEmpty().trim().trimEnd('/').ifBlank { Constants.DEFAULT_TELEGRAM_API_BASE }
        // Only the numeric id of a token identifies the bot; the secret half must not
        // be written to prefs a second time.
        val bot = prefs.getString(Constants.PREF_TELEGRAM_TOKEN, null)
            .orEmpty().substringBefore(':')
        val chat = prefs.getString(Constants.PREF_TELEGRAM_CHAT_ID, null).orEmpty()
        return "$base|$bot|$chat"
    }

    /**
     * Effective upload ceiling for the configured endpoint: whatever Telegram last
     * refused on *this* server/bot/chat, otherwise the documented
     * [Constants.TELEGRAM_UPLOAD_LIMIT_BYTES].
     *
     * The limit is deliberately scoped to the endpoint. A ceiling learned against one
     * server (a test server, say) is meaningless for another, and a stale value splits
     * every upload into fragments that did not need splitting.
     */
    private fun currentLimit(context: Context): Long {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val learned = prefs.getLong(Constants.PREF_TELEGRAM_LEARNED_LIMIT, 0L)
        val measuredFor = prefs.getString(Constants.PREF_TELEGRAM_LEARNED_FOR, null)
        val applies = measuredFor == endpointFingerprint(prefs)
        return learned
            .takeIf { applies && it >= Constants.MIN_LEARNABLE_LIMIT_BYTES }
            ?.coerceAtMost(Constants.TELEGRAM_UPLOAD_LIMIT_BYTES)
            ?: Constants.TELEGRAM_UPLOAD_LIMIT_BYTES
    }

    /**
     * Records that Telegram refused a file of [size] as too large, so the next attempt
     * pre-splits instead of wasting an upload. The hardcoded constant is only a first
     * guess and Telegram reserves the right to change the real limit.
     *
     * The new ceiling is [size] / 2, not [size]: a file was refused because it is
     * *larger* than the limit, so storing [size] itself would leave every future file
     * of that size unsplittable and the retry would repeat forever. Halving guarantees
     * the next attempt is strictly smaller, and repeated refusals converge downward
     * onto the real limit.
     */
    private fun learnLimit(context: Context, size: Long) {
        val candidate = size / 2
        if (candidate < Constants.MIN_LEARNABLE_LIMIT_BYTES) return
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        // Only ever tighten for this endpoint, so a single stray rejection cannot lower
        // the ceiling, but never inherit a value measured somewhere else.
        if (candidate >= currentLimit(context)) return
        prefs.edit()
            .putLong(Constants.PREF_TELEGRAM_LEARNED_LIMIT, candidate)
            .putString(Constants.PREF_TELEGRAM_LEARNED_FOR, endpointFingerprint(prefs))
            .apply()
        Log.i(TAG, "Telegram refused $size bytes; lowering the upload limit to $candidate")
    }

    /**
     * Uploads one job. Returns true when it stopped because the network stopped being
     * allowed: the job is left PENDING and the caller must stop draining.
     */
    private fun runJob(context: Context, file: File): Boolean {
        val dir = filesDir(context) ?: return false
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val token = prefs.getString(Constants.PREF_TELEGRAM_TOKEN, null).orEmpty()
        val chatId = prefs.getString(Constants.PREF_TELEGRAM_CHAT_ID, null).orEmpty()
        val apiBase = prefs.getString(Constants.PREF_TELEGRAM_API_BASE, null).orEmpty()

        if (!TelegramClient.isConfigured(token, chatId)) {
            update(dir, file.name, UploadState.FAILED, "No Telegram token or chat id set")
            return false
        }
        if (!file.exists()) {
            update(dir, file.name, UploadState.FAILED, "Recording no longer on disk")
            return false
        }
        if (!mayUploadNow(context)) {
            update(dir, file.name, UploadState.PENDING, waitingFor(context))
            return true
        }

        deleteStaleParts(dir, file.name)

        // One pass at the current limit; if Telegram still refuses for size, split the
        // refused file further and try again. Bounded by MAX_SPLIT_DEPTH so a target that
        // is impossible (say the chat id is a channel that forbids uploads) cannot loop.
        var work = listOf(file)
        var pass = 0
        while (true) {
            update(dir, file.name, UploadState.RUNNING, "Preparing")
            val pieces = splitToFit(context, work)
            val client = TelegramClient(token, apiBase)
            var sent = 0
            var refusedSize: Long? = null

            for ((index, piece) in pieces.withIndex()) {
                if (!mayUploadNow(context)) {
                    // The link dropped mid-job. Keep the source and the parts so the next
                    // attempt starts clean, and wait rather than fail or fall back to mobile data.
                    update(dir, file.name, UploadState.PENDING, waitingFor(context))
                    return true
                }
                val caption = buildCaption(source = file, index = index, total = pieces.size)
                update(dir, file.name, UploadState.RUNNING, "Sending ${index + 1}/${pieces.size}")
                when (val result = client.sendDocument(chatId, piece, caption)) {
                    is TelegramResult.Ok -> sent++
                    is TelegramResult.Fail -> {
                        if (result.tooLarge && pass < Constants.MAX_SPLIT_DEPTH) {
                            // The server disagreed with our ceiling. Learn the real one and
                            // keep the unsent pieces; they are what the next pass splits,
                            // so deleting them here would leave nothing to retry with.
                            refusedSize = piece.length()
                            work = pieces.drop(sent)
                            break
                        }
                        deleteParts(pieces.drop(sent))
                        update(
                            dir, file.name, UploadState.FAILED,
                            "Piece ${index + 1}/${pieces.size}: ${result.description}"
                        )
                        return false
                    }
                }
            }

            if (refusedSize == null) {
                // Every piece accepted: drop only the temporary parts. The recording
                // stays on disk; retention deletes it, and a retry needs it present.
                val hadParts = pieces.size > 1
                deleteParts(pieces)
                update(dir, file.name, UploadState.SUCCESS, if (hadParts) "Sent $sent parts" else "Sent")
                return false
            }

            learnLimit(context, refusedSize)
            pass++
            update(dir, file.name, UploadState.RUNNING, "Too large for Telegram, splitting further")
        }
    }

    private fun waitingFor(context: Context): String =
        UploadPolicy.waitingMessage(UploadPolicy.currentLink(context))

    /**
     * Returns the files to upload: the original when it already fits the current limit,
     * otherwise encoded parts. If splitting fails the input is returned unchanged so the
     * attempt still happens and the failure is Telegram's to report, not a silent skip.
     * The original recording is never deleted here.
     */
    private fun splitToFit(context: Context, files: List<File>): List<File> {
        val limit = currentLimit(context)
        if (files.none { it.length() > limit }) return files

        val dir = filesDir(context) ?: return files
        update(dir, files.first().name, UploadState.RUNNING, "Splitting on silence")
        val splitter = AudioSplitter(limit)
        val result = mutableListOf<File>()
        for (piece in files) {
            if (piece.length() <= limit) {
                result += piece
                continue
            }
            val parts = try {
                splitter.split(piece)
            } catch (e: Exception) {
                Log.w(TAG, "Split failed for ${piece.name}", e)
                listOf(piece)
            }
            result += parts.filter { it.exists() && it.length() > 0 }.ifEmpty { listOf(piece) }
        }
        return result
    }

    /** Deletes leftover parts of an earlier failed attempt at the same recording. */
    private fun deleteStaleParts(dir: File, sourceName: String) {
        val base = sourceName.substringBeforeLast('.')
        dir.listFiles()?.filter { it.isFile && it.name.startsWith("$base-part") }?.forEach { it.delete() }
    }

    /** Removes temporary split parts; never touches the original recording. */
    private fun deleteParts(files: List<File>) {
        files.filter { it.name.contains("-part") }.forEach { it.delete() }
    }

    /** Caption so a chat of parts is readable: which recording, and which part. */
    private fun buildCaption(source: File, index: Int, total: Int): String {
        val base = source.nameWithoutExtension
        return buildString {
            append(base)
            if (total > 1) append(" — part ${index + 1}/$total")
            append("\n")
            append("${source.length() / 1024} KB, recorded by Eardrum")
        }
    }

    // ------------------------------------------------------------------ store helpers

    /**
     * Writes the job list, first dropping rows the user can no longer act on: a row whose
     * recording is gone, and completed rows beyond [Constants.MAX_SUCCESS_JOB_ROWS].
     * This keeps the file small without a separate cleanup pass.
     */
    private fun persist(dir: File, jobs: List<UploadJob>) {
        val present = jobs.filter { File(dir, it.id).exists() }
        val successes = present.filter { it.state == UploadState.SUCCESS }.sortedBy { it.updatedAt }
        val excess = (successes.size - Constants.MAX_SUCCESS_JOB_ROWS).coerceAtLeast(0)
        val dropped = successes.take(excess).map { it.id }.toSet()
        val kept = present.filterNot { it.id in dropped }
        UploadJobStore.save(dir, kept)
        _jobs.value = kept
    }

    private fun update(dir: File, id: String, state: UploadState, message: String) {
        val jobs = UploadJobStore.load(dir).toMutableList()
        val index = jobs.indexOfFirst { it.id == id }
        if (index < 0) {
            jobs += UploadJob(
                id = id, fileName = id, sizeBytes = File(dir, id).length(),
                state = state, attempts = 1, updatedAt = System.currentTimeMillis(), message = message
            )
        } else {
            val previous = jobs[index]
            jobs[index] = previous.copy(
                state = state,
                message = message,
                attempts = if (state == UploadState.RUNNING) previous.attempts + 1 else previous.attempts,
                updatedAt = System.currentTimeMillis()
            )
        }
        persist(dir, jobs)
    }
}
