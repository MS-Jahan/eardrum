package com.miguelrochefort.eardrum

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Splits an oversized Ogg Opus recording into pieces small enough to upload.
 *
 * Ogg is a sequence of self-describing pages of about 35 ms each, each with its own
 * header and CRC, so a file cut at a page boundary is already a valid stream. That
 * makes splitting a byte copy: no decoding, no re-encoding, and nothing lost — the
 * pieces partition the pages of the original. Cutting a compressed file at an
 * arbitrary byte offset instead yields fragments no player can read.
 *
 * The cut is placed where the audio is quiet so a word is not torn in half. The byte
 * budget decides *which* page to cut at; a small window decoded around that point
 * moves the cut to the nearest silence. Only that window is decoded, so the cost does
 * not grow with the length of the recording.
 *
 * Every piece after the first re-emits the codec header pages and rebases granule
 * positions to zero, which is what makes it independently playable.
 *
 * Only Ogg Opus is split. An mp4/3gpp recording over the budget is returned unchanged
 * and its upload fails; set Media format to opus for long recordings to be split.
 * `ponytail:` a container-agnostic split needs sync-less framing (raw ADTS) or a
 * transcoding fallback — add one when someone actually records mp4 past the limit.
 */
class AudioSplitter(private val limitBytes: Long) {

    private var partCounter = 0

    /** One Ogg page: where it is, how long it is, and the time it ends at. */
    internal data class OggPage(val offset: Int, val length: Int, val granule: Long)

    /**
     * Returns upload-ready files. When the recording already fits it is returned
     * untouched; otherwise the returned files are its pieces. The original is never
     * deleted here: it is the recording, and retention owns its removal. Only the
     * intermediate parts this method creates while recursing are removed.
     */
    fun split(file: File): List<File> {
        if (file.length() <= limitBytes) return listOf(file)
        if (!file.extension.equals("ogg", ignoreCase = true)) {
            Log.w(TAG, "${file.name} is over the limit but not Ogg; not splitting it")
            return listOf(file)
        }
        return splitRecursive(file, 0)
    }

    private fun splitRecursive(file: File, depth: Int): List<File> {
        if (file.length() <= limitBytes) return listOf(file)
        if (depth >= Constants.MAX_SPLIT_DEPTH) {
            Log.w(TAG, "${file.name} still over the limit at the maximum split depth")
            return listOf(file)
        }

        val data = try {
            file.readBytes()
        } catch (e: Exception) {
            Log.w(TAG, "Cannot read ${file.name}", e)
            return listOf(file)
        }
        val pages = parsePages(data)
        val headerPages = headerPageCount(data, pages)
        // Leave headroom for the multipart envelope and a server limit that moves.
        val budget = (limitBytes * SAFETY_FACTOR).toLong()
        val cut = cutIndexFor(pages.map { it.length }, headerPages, budget) ?: return listOf(file)

        // Move the cut onto a quiet page boundary, but never to a page that would leave
        // either piece empty.
        val quiet = nearestSilence(file, pages, cut)
        val splitAt = if (quiet != null && quiet in (headerPages + 1)..(pages.size - 1)) quiet else cut

        val first = writePiece(data, pages, headerPages, 0, splitAt, base = 0L, file = pieceFile(file))
        val second = writePiece(
            data, pages, headerPages, splitAt, pages.size,
            base = granuleBefore(pages, splitAt), file = pieceFile(file)
        )
        if (first == null || second == null) {
            first?.delete()
            second?.delete()
            return listOf(file)
        }

        val pieces = splitRecursive(first, depth + 1) + splitRecursive(second, depth + 1)
        // An intermediate part (depth > 0) was created here and is superseded by its
        // pieces. The top-level recording (depth 0) is left alone.
        if (depth > 0) file.delete()
        return pieces
    }

    // ------------------------------------------------------------------ page plumbing

    /** Every page in the file, stopping at the first byte that is not a page header. */
    internal fun parsePages(data: ByteArray): List<OggPage> {
        val out = ArrayList<OggPage>()
        var pos = 0
        while (pos + 27 <= data.size) {
            if (data[pos] != 'O'.code.toByte() || data[pos + 1] != 'g'.code.toByte() ||
                data[pos + 2] != 'g'.code.toByte() || data[pos + 3] != 'S'.code.toByte()
            ) {
                break
            }
            val segments = data[pos + 26].toInt() and 0xFF
            if (pos + 27 + segments > data.size) break
            var payload = 0
            for (i in 0 until segments) payload += data[pos + 27 + i].toInt() and 0xFF
            val total = 27 + segments + payload
            if (pos + total > data.size) break
            val granule = ByteBuffer.wrap(data, pos + 6, 8).order(ByteOrder.LITTLE_ENDIAN).long
            out += OggPage(pos, total, granule)
            pos += total
        }
        return out
    }

    /**
     * How many leading pages hold the codec headers (OpusHead, then OpusTags). Counted
     * by walking the segment table: a packet ends at the first segment shorter than 255
     * bytes, and the second packet to finish is the last header page.
     */
    internal fun headerPageCount(data: ByteArray, pages: List<OggPage>): Int {
        var packets = 0
        pages.forEachIndexed { index, page ->
            val segments = data[page.offset + 26].toInt() and 0xFF
            for (i in 0 until segments) {
                if ((data[page.offset + 27 + i].toInt() and 0xFF) < 255) packets++
            }
            if (packets >= 2) return index + 1
        }
        return 1.coerceAtMost(pages.size)
    }

    /**
     * How many leading pages fit [budget], counting the header pages, or null when the
     * file cannot be split. Pure, so the budget arithmetic is testable off-device.
     */
    internal fun cutIndexFor(pageLengths: List<Int>, headerPages: Int, budget: Long): Int? {
        if (pageLengths.size <= headerPages + 1) return null
        var accumulated = 0L
        for (i in pageLengths.indices) {
            accumulated += pageLengths[i]
            if (accumulated >= budget) {
                // Never a first piece of headers only, and always leave a page behind.
                return (i + 1).coerceIn(headerPages + 1, pageLengths.size - 1)
            }
        }
        return null
    }

    /** Base granule for a piece starting at [index], so it plays from time zero. */
    internal fun granuleBefore(pages: List<OggPage>, index: Int): Long {
        val previous = pages.getOrNull(index - 1)?.granule ?: 0L
        return if (previous < 0) 0L else previous
    }

    internal fun writePiece(
        data: ByteArray,
        pages: List<OggPage>,
        headerPages: Int,
        start: Int,
        end: Int,
        base: Long,
        file: File
    ): File? {
        if (end <= start) return null
        val out = ByteArrayOutputStream()
        var sequence = 0
        val isFirst = start == 0

        if (!isFirst) {
            // Re-emit the codec headers so this piece decodes on its own.
            for (h in 0 until headerPages) {
                appendPage(
                    out, data, pages[h], sequence, granule = 0L,
                    flags = if (sequence == 0) FLAG_BOS else 0
                )
                sequence++
            }
        }
        for (i in start until end) {
            val page = pages[i]
            val granule = if (page.granule < 0) page.granule
            else (page.granule - base).coerceAtLeast(0L)
            val flags = (if (isFirst && i == start) FLAG_BOS else 0) or
                (if (i == end - 1) FLAG_EOS else 0)
            appendPage(out, data, page, sequence, granule, flags)
            sequence++
        }

        return try {
            file.writeBytes(out.toByteArray())
            file
        } catch (e: Exception) {
            Log.w(TAG, "Cannot write ${file.name}", e)
            null
        }
    }

    /** Copies one page, replacing its flags, granule, sequence number and CRC. */
    private fun appendPage(
        out: ByteArrayOutputStream,
        data: ByteArray,
        page: OggPage,
        sequence: Int,
        granule: Long,
        flags: Int
    ) {
        val buf = data.copyOfRange(page.offset, page.offset + page.length)
        buf[5] = flags.toByte()
        putLittleEndianLong(buf, 6, granule)
        putLittleEndianInt(buf, 18, sequence)
        putLittleEndianInt(buf, 22, 0)
        putLittleEndianInt(buf, 22, crc(buf))
        out.write(buf, 0, buf.size)
    }

    private fun putLittleEndianInt(target: ByteArray, at: Int, value: Int) {
        for (i in 0 until 4) target[at + i] = ((value ushr (8 * i)) and 0xFF).toByte()
    }

    private fun putLittleEndianLong(target: ByteArray, at: Int, value: Long) {
        for (i in 0 until 8) target[at + i] = ((value ushr (8 * i)) and 0xFF).toByte()
    }

    /** Ogg's CRC-32, over the whole page with the CRC field zeroed. */
    internal fun crc(page: ByteArray): Int = oggCrc32(page)

    companion object {
        private const val TAG = "Eardrum"
        private const val TIMEOUT_US = 10_000L
        private const val FLAG_BOS = 0x02
        private const val FLAG_EOS = 0x04

        /** Opus always decodes at 48 kHz, so granule positions count that rate. */
        private const val SAMPLE_RATE = 48_000L

        /** How far either side of the byte cut to look for silence. */
        private const val WINDOW_US = 2_000_000L

        /** Fraction of the limit a piece may reach, leaving multipart envelope headroom. */
        const val SAFETY_FACTOR = 0.95

        private val CRC_TABLE = IntArray(256).also { table ->
            for (i in 0 until 256) {
                var remainder = i shl 24
                repeat(8) {
                    remainder = if (remainder and 0x80000000.toInt() != 0)
                        (remainder shl 1) xor 0x04c11db7 else remainder shl 1
                }
                table[i] = remainder
            }
        }

        /** Ogg's CRC-32: polynomial 0x04c11db7, no reflection, no final inversion. */
        internal fun oggCrc32(bytes: ByteArray): Int {
            var remainder = 0
            for (byte in bytes) {
                remainder = (remainder shl 8) xor
                    CRC_TABLE[((remainder ushr 24) and 0xFF) xor (byte.toInt() and 0xFF)]
            }
            return remainder
        }
    }

    // ------------------------------------------------------------------ silence

    /**
     * Page index nearest the quietest moment in a small window around [cut], or null
     * when the audio cannot be decoded, in which case the byte-driven cut stands.
     */
    private fun nearestSilence(file: File, pages: List<OggPage>, cut: Int): Int? {
        val granule = pages.getOrNull(cut)?.granule ?: return null
        if (granule <= 0) return null
        val centerUs = granule * 1_000_000L / SAMPLE_RATE
        val quietestUs = quietestMomentUs(
            file,
            (centerUs - WINDOW_US).coerceAtLeast(0L),
            centerUs + WINDOW_US
        ) ?: return null

        val quietestGranule = quietestUs * SAMPLE_RATE / 1_000_000L
        return pages.indices
            .filter { pages[it].granule >= 0 }
            .minByOrNull { abs(pages[it].granule - quietestGranule) }
    }

    /** Decodes [fromUs]..[toUs] and returns the timestamp of the quietest buffer. */
    private fun quietestMomentUs(file: File, fromUs: Long, toUs: Long): Long? {
        val startUs = fromUs.coerceAtLeast(0L)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IllegalStateException("no audio track")
            val format = extractor.getTrackFormat(track)
            extractor.selectTrack(track)
            // Opus syncs at every page, so the seek lands on the window itself.
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw IllegalStateException("no mime")
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var quietestUs: Long? = null
            var quietestLevel = Double.MAX_VALUE
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index)!!
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0 || extractor.sampleTime > toUs) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (index >= 0) {
                    val buffer = codec.getOutputBuffer(index)
                    if (buffer != null && info.size > 0 && info.presentationTimeUs >= startUs) {
                        val level = rms(buffer)
                        if (level < quietestLevel) {
                            quietestLevel = level
                            quietestUs = info.presentationTimeUs
                        }
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
            quietestUs
        } catch (e: Exception) {
            Log.w(TAG, "Could not scan for silence in ${file.name}", e)
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** Root-mean-square level of one decoded PCM buffer (16-bit samples). */
    private fun rms(buffer: ByteBuffer): Double {
        val pcm = buffer.duplicate().order(ByteOrder.nativeOrder())
        val samples = pcm.remaining() / 2
        if (samples == 0) return Double.MAX_VALUE
        val start = pcm.position()
        var sum = 0.0
        for (i in 0 until samples) {
            val value = pcm.getShort(start + i * 2).toDouble()
            sum += value * value
        }
        return sqrt(sum / samples)
    }

    /**
     * A fresh name for a piece. The index is taken from the first slot that is not
     * already on disk, so reusing one splitter for several files — or a part left over
     * from an earlier attempt — cannot overwrite audio that is still to be uploaded.
     */
    private fun pieceFile(source: File): File {
        val stem = source.nameWithoutExtension.substringBefore("-part")
        while (true) {
            partCounter++
            val candidate = File(source.parentFile, "$stem-part$partCounter.${source.extension}")
            if (!candidate.exists()) return candidate
        }
    }
}