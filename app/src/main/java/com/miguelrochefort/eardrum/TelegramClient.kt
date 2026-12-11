package com.miguelrochefort.eardrum

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/** Result of one Telegram API call. */
sealed interface TelegramResult {
    data class Ok(val fileId: String?) : TelegramResult

    /**
     * [description] is Telegram's own error text, empty when the call never left the
     * device. [tooLarge] marks the one failure the caller can act on by splitting and
     * retrying, which is why it is parsed here rather than pattern-matched at the call
     * site.
     */
    data class Fail(val description: String, val code: Int, val tooLarge: Boolean) : TelegramResult
}

/**
 * Sends recordings to a Telegram chat through the Bot API.
 *
 * Only `sendDocument` is used: `sendAudio` asks Telegram clients to show a music
 * player and requires a supported container, whereas a document is delivered
 * verbatim and accepts any of the formats this app records.
 */
class TelegramClient(
    private val token: String,
    baseUrl: String = Constants.DEFAULT_TELEGRAM_API_BASE
) {

    /** Trailing slashes are stripped so a hand-typed base URL still forms a valid path. */
    private val base = baseUrl.trim().trimEnd('/').ifBlank { Constants.DEFAULT_TELEGRAM_API_BASE }

    /**
     * Uploads one file as a document, with [caption] describing where it came from.
     * Chunked encoding is avoided (`Accept-Encoding: identity`, known body length) so
     * Telegram sees a plain multipart upload.
     */
    fun sendDocument(chatId: String, file: File, caption: String): TelegramResult {
        val type = mediaStringFor(file).toMediaType()
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("chat_id", chatId)
            .addFormDataPart("caption", caption)
            .addFormDataPart("document", file.name, file.asRequestBody(type))
            .build()
        val request = Request.Builder()
            .url("$base/bot$token/sendDocument")
            .addHeader("Accept-Encoding", "identity")
            .post(body)
            .build()

        return try {
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    TelegramResult.Ok(fileIdFrom(text))
                } else {
                    // Telegram puts the real reason in "description", not the status line.
                    val code = errorCodeFrom(text) ?: response.code
                    val description = descriptionFrom(text) ?: "HTTP ${response.code}"
                    TelegramResult.Fail(
                        description = description,
                        code = code,
                        tooLarge = isTooLarge(code, description)
                    )
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Telegram upload failed for ${file.name}", e)
            TelegramResult.Fail(e.message ?: e.javaClass.simpleName, 0, tooLarge = false)
        }
    }

    private fun mediaStringFor(file: File): String = when (file.extension.lowercase()) {
        "mp4" -> "video/mp4"
        "ogg" -> "audio/ogg"
        "3gpp" -> "audio/3gpp"
        else -> "application/octet-stream"
    }

    private fun fileIdFrom(json: String): String? =
        Regex("\"file_id\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.get(1)

    private fun descriptionFrom(json: String): String? =
        Regex("\"description\"\\s*:\\s*\"([^\"]*)\"").find(json)?.groupValues?.get(1)

    private fun errorCodeFrom(json: String): Int? =
        Regex("\"error_code\"\\s*:\\s*(\\d+)").find(json)?.groupValues?.get(1)?.toIntOrNull()

    companion object {
        private const val TAG = "Eardrum"

        /**
         * One client for the whole process. OkHttp pools connections per client, so a new
         * client per upload pass threw away the TLS session and connection every time.
         */
        private val http: OkHttpClient = OkHttpClient.Builder()
            // A 20 MB body over a slow mobile link needs more than the default timeouts.
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.MINUTES)
            .readTimeout(2, TimeUnit.MINUTES)
            .build()

        fun isConfigured(token: String?, chatId: String?): Boolean =
            !token.isNullOrBlank() && !chatId.isNullOrBlank()

        /**
         * Whether a failure means "this file is too big", the one case worth reacting to.
         *
         * Telegram answers 413 "Request Entity Too Large" for a file over the upload
         * ceiling (400/`wrong file identifier` is the other documented error, but that
         * one is not fixable by retrying smaller). The description is checked as well so
         * a proxy in front of the API, which may use its own status line, still matches.
         *
         * Pure so the response handling is testable without a server.
         */
        fun isTooLarge(code: Int, description: String): Boolean {
            if (code == 413) return true
            val text = description.lowercase()
            return text.contains("request entity too large") ||
                text.contains("too large") ||
                text.contains("file is too big")
        }
    }
}
