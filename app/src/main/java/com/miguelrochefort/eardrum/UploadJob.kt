package com.miguelrochefort.eardrum

/**
 * One upload attempt for one file, persisted so the jobs screen can show what
 * happened and retry what failed.
 *
 * [id] is the source file name, which is unique per recording (it carries a
 * timestamp), so a retry updates the existing row instead of queueing a duplicate.
 */
data class UploadJob(
    val id: String,
    val fileName: String,
    val sizeBytes: Long,
    val state: UploadState,
    val attempts: Int,
    val updatedAt: Long,
    val message: String
)

enum class UploadState { PENDING, RUNNING, SUCCESS, FAILED }

/**
 * Persists the upload jobs as one newline-delimited record per job:
 *
 *     id \t state \t attempts \t updatedAt \t sizeBytes \t message
 *
 * A tab/newline separated file rather than JSON because it needs no parser
 * dependency and can never fail to load; the columns are fixed and messages have
 * their tabs and newlines stripped on write.
 */
object UploadJobStore {

    private const val FILE = "upload_jobs.tsv"

    @Synchronized
    fun load(filesDir: java.io.File): List<UploadJob> {
        val file = java.io.File(filesDir, FILE)
        if (!file.exists()) return emptyList()
        return try {
            file.readLines().mapNotNull { parse(it) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun save(filesDir: java.io.File, jobs: List<UploadJob>) {
        try {
            java.io.File(filesDir, FILE).writeText(jobs.joinToString("\n") { format(it) })
        } catch (e: Exception) {
            android.util.Log.w("Eardrum", "Could not persist upload jobs", e)
        }
    }

    /** The stored file name of the recording a job belongs to. */
    fun fileName(id: String): String = id

    internal fun format(job: UploadJob): String = listOf(
        job.id,
        job.state.name,
        job.attempts.toString(),
        job.updatedAt.toString(),
        job.sizeBytes.toString(),
        sanitize(job.message)
    ).joinToString("\t")

    internal fun parse(line: String): UploadJob? {
        if (line.isBlank()) return null
        val parts = line.split("\t")
        if (parts.size < 5) return null
        val state = runCatching { UploadState.valueOf(parts[1]) }.getOrNull() ?: return null
        return UploadJob(
            id = parts[0],
            fileName = parts[0],
            sizeBytes = parts[4].toLongOrNull() ?: 0L,
            state = state,
            attempts = parts[2].toIntOrNull() ?: 0,
            updatedAt = parts[3].toLongOrNull() ?: 0L,
            message = parts.getOrElse(5) { "" }
        )
    }

    private fun sanitize(text: String): String = text.replace('\t', ' ').replace('\n', ' ')
}
