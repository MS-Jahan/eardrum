package com.miguelrochefort.eardrum

import android.content.Context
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

/**
 * Owns every Telegram upload: it records a job per file, splits what is too large to
 * send, uploads the pieces, and keeps enough state for the jobs screen to retry.
 *
 * Runs on IO off the recorder thread. A single mutex serialises the queue, so a retry
 * tapped while an upload is in flight waits its turn instead of racing it.
 *
 * Uploading never deletes the recording itself; only the temporary split parts are
 * removed, so a failed or retried upload always still has something to send and
 * retention — not the uploader — decides when the audio goes away.
 */
object UploadQueue {

    private const val TAG = "Eardrum"

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val lock = Mutex()

    private val _jobs = MutableStateFlow<List<UploadJob>>(emptyList())

    /** Observable job list for the jobs screen. */
    val jobs: StateFlow<List<UploadJob>> = _jobs

    private fun filesDir(context: Context): File? = context.getExternalFilesDir(null)

    fun refresh(context: Context) {
        val dir = filesDir(context) ?: return
        _jobs.value = UploadJobStore.load(dir)
    }

    /**
     * Queues a freshly finished recording. Does nothing without a token, chat id, or
     * the INTERNET permission — recording must never depend on uploads being set up.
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
                val jobs = UploadJobStore.load(dir).toMutableList()
                jobs.removeAll { it.id == file.name }
                jobs += UploadJob(
                    id = file.name,
                    fileName = file.name,
                    sizeBytes = file.length(),
                    state = UploadState.PENDING,
                    attempts = 0,
                    updatedAt = System.currentTimeMillis(),
                    message = "Queued"
                )
                persist(dir, jobs)
                runJob(app, file)
            }
        }
    }

    /** Re-runs a finished or failed job. */
    fun retry(context: Context, id: String) {
        val app = context.applicationContext
        val dir = filesDir(app) ?: return
        scope.launch {
            lock.withLock {
                val file = File(dir, id)
                val jobs = UploadJobStore.load(dir).toMutableList()
                val index = jobs.indexOfFirst { it.id == id }
                if (index < 0) return@withLock
                jobs[index] = jobs[index].copy(
                    state = UploadState.PENDING,
                    updatedAt = System.currentTimeMillis(),
                    message = "Retrying"
                )
                persist(dir, jobs)
                runJob(app, file)
            }
        }
    }

    /** Drops a job row without touching the recording. */
    fun forget(context: Context, id: String) {
        val dir = filesDir(context) ?: return
        val jobs = UploadJobStore.load(dir).filterNot { it.id == id }
        persist(dir, jobs)
    }

    // ------------------------------------------------------------------ the work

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
     * pre-splits instead of wasting an upload — the hardcoded constant is only a first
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
        // the ceiling — but never inherit a value measured somewhere else.
        if (candidate >= currentLimit(context)) return
        prefs.edit()
            .putLong(Constants.PREF_TELEGRAM_LEARNED_LIMIT, candidate)
            .putString(Constants.PREF_TELEGRAM_LEARNED_FOR, endpointFingerprint(prefs))
            .apply()
        Log.i(TAG, "Telegram refused $size bytes; lowering the upload limit to $candidate")
    }

    private fun runJob(context: Context, file: File) {
        val dir = filesDir(context) ?: return
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val token = prefs.getString(Constants.PREF_TELEGRAM_TOKEN, null).orEmpty()
        val chatId = prefs.getString(Constants.PREF_TELEGRAM_CHAT_ID, null).orEmpty()
        val apiBase = prefs.getString(Constants.PREF_TELEGRAM_API_BASE, null).orEmpty()

        if (!TelegramClient.isConfigured(token, chatId)) {
            update(dir, file.name, UploadState.FAILED, "No Telegram token or chat id set")
            return
        }
        if (!file.exists()) {
            update(dir, file.name, UploadState.FAILED, "Recording no longer on disk")
            return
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
                val caption = buildCaption(source = file, index = index, total = pieces.size)
                update(dir, file.name, UploadState.RUNNING, "Sending ${index + 1}/${pieces.size}")
                when (val result = client.sendDocument(chatId, piece, caption)) {
                    is TelegramResult.Ok -> sent++
                    is TelegramResult.Fail -> {
                        if (result.tooLarge && pass < Constants.MAX_SPLIT_DEPTH) {
                            // The server disagreed with our ceiling. Learn the real one and
                            // keep the unsent pieces — they are what the next pass splits,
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
                        return
                    }
                }
            }

            if (refusedSize == null) {
                // Every piece accepted: drop only the temporary parts. The recording
                // stays on disk — retention deletes it, and a retry needs it present.
                val hadParts = pieces.size > 1
                deleteParts(pieces)
                update(dir, file.name, UploadState.SUCCESS, if (hadParts) "Sent $sent parts" else "Sent")
                return
            }

            learnLimit(context, refusedSize)
            pass++
            update(dir, file.name, UploadState.RUNNING, "Too large for Telegram — splitting further")
        }
    }

    /**
     * Returns the files to upload: the original when it already fits the current limit,
     * otherwise encoded parts. If splitting fails the input is returned unchanged so the
     * attempt still happens and the failure is Telegram's to report, not a silent skip.
     */
    private fun splitToFit(context: Context, files: List<File>): List<File> {
        val limit = currentLimit(context)
        val oversized = files.filter { it.length() > limit }
        if (oversized.isEmpty()) return files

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
            val usable = parts.filter { it.exists() && it.length() > 0 }
            result += usable.ifEmpty { listOf(piece) }
            // The file that was split is superseded by its parts.
            if (usable.isNotEmpty() && usable.none { it == piece }) piece.delete()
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

    private fun persist(dir: File, jobs: List<UploadJob>) {
        UploadJobStore.save(dir, jobs)
        _jobs.value = jobs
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
