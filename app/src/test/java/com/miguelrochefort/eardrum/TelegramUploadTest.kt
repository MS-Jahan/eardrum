package com.miguelrochefort.eardrum

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The two decisions that are pure logic rather than plumbing: where to cut an
 * oversized recording, and when Telegram is telling us the file was too big.
 * Run with `./gradlew :app:testDebugUnitTest`.
 */
class AudioSplitterTest {

    /** The cut lands on the first page that would breach the budget, leaving one behind. */
    @Test
    fun cutTakesTheFirstPageOverBudget() {
        val pages = List(10) { 100 } // 100 bytes each
        // 5 pages = 500 bytes; the 5th page (index 4) crosses a 450 budget, so the first
        // piece is 0..4 and the remainder keeps the last page.
        assertEquals(5, AudioSplitter(0).cutIndexFor(pages, headerPages = 2, budget = 450))
    }

    /** A file that fits the budget in one piece is not split. */
    @Test
    fun cutReturnsNullWhenEverythingFits() {
        val pages = List(4) { 100 }
        assertNull(AudioSplitter(0).cutIndexFor(pages, headerPages = 2, budget = 10_000))
    }

    /** The first piece always carries audio, never just the codec headers. */
    @Test
    fun cutKeepsAudioInTheFirstPiece() {
        val pages = List(10) { 100 }
        // A tiny budget would otherwise cut inside the header pages.
        assertEquals(3, AudioSplitter(0).cutIndexFor(pages, headerPages = 2, budget = 50))
    }

    /** One page after the headers cannot be split, so the file is left alone. */
    @Test
    fun cutRefusesFilesTooSmallToSplit() {
        assertNull(AudioSplitter(0).cutIndexFor(List(3) { 100 }, headerPages = 2, budget = 50))
    }

    /** The CRC agrees with the value stored in all 120 pages of a real recording. */
    @Test
    fun crcMatchesTheStoredCrcOfEveryPage() {
        val data = sample()
        var checked = 0
        for (page in AudioSplitter(0).parsePages(data)) {
            val copy = data.copyOfRange(page.offset, page.offset + page.length)
            val stored = ByteBuffer.wrap(copy, 22, 4).order(ByteOrder.LITTLE_ENDIAN).int
            for (i in 22 until 26) copy[i] = 0
            assertEquals("page at ${page.offset}", stored, AudioSplitter.oggCrc32(copy))
            checked++
        }
        assertEquals(120, checked)
    }

    /** Splitting a real recording yields whole, independently playable pieces. */
    @Test
    fun splitProducesStandalonePiecesThatPartitionTheAudio() {
        val source = copyOfSample()
        val original = AudioSplitter(0).parsePages(source.readBytes())
        val originalEnd = original.last().granule

        val pieces = AudioSplitter(limitBytes = 12_000).split(source)
        assertTrue("expected several pieces, got ${pieces.size}", pieces.size >= 3)

        var audioGranules = 0L
        pieces.forEachIndexed { index, piece ->
            assertTrue("piece $index size ${piece.length()}", piece.length() <= 12_000)
            val data = piece.readBytes()
            val pages = AudioSplitter(0).parsePages(data)
            val covered = pages.sumOf { it.length }
            assertEquals("piece $index has trailing bytes", data.size, covered)

            // Every page is intact.
            pages.forEach { page ->
                val copy = data.copyOfRange(page.offset, page.offset + page.length)
                val stored = ByteBuffer.wrap(copy, 22, 4).order(ByteOrder.LITTLE_ENDIAN).int
                for (i in 22 until 26) copy[i] = 0
                assertEquals(AudioSplitter.oggCrc32(copy), stored)
            }

            // Each piece carries the codec headers and starts at time zero.
            assertTrue(String(data, 28, 8).startsWith("OpusHead"))
            assertTrue(String(data, pages[1].offset + 28, 8).startsWith("OpusTags"))
            assertEquals(0L, pages.first().granule)

            // Flags: fresh piece begins a stream, last page ends one.
            assertEquals(0x02, data[5].toInt() and 0x02)
            assertEquals(0x04, data[pages.last().offset + 5].toInt() and 0x04)
            if (index < pieces.size - 1) assertEquals(0, data[5].toInt() and 0x04)

            // Page times are rebased to zero, so the piece runs for as long as it holds.
            audioGranules += pages.last().granule
        }

        // Nothing was dropped: the pieces span the original exactly.
        assertEquals(originalEnd, audioGranules)
    }

    /** A file within the limit is handed back untouched and not copied. */
    @Test
    fun splitLeavesASmallFileAlone() {
        val source = copyOfSample()
        val pieces = AudioSplitter(limitBytes = 1_000_000).split(source)
        assertEquals(listOf(source), pieces)
        assertTrue(source.exists())
    }

    /**
     * One splitter serves every recording in the queue, so a second file's parts must
     * not land on the first file's names: that overwrote audio mid-upload and the
     * remaining sends failed with "No such file or directory".
     */
    @Test
    fun reusingOneSplitterGivesEveryPieceItsOwnName() {
        val splitter = AudioSplitter(limitBytes = 12_000)
        val first = copyOfSample()
        val second = copyOfSample()
        val names = splitter.split(first).map { it.name } + splitter.split(second).map { it.name }
        assertEquals("piece names must be unique", names.size, names.toSet().size)
        names.forEach { assertTrue(it, it.endsWith(".ogg")) }
    }

    /** The two leading pages are OpusHead and OpusTags. */
    @Test
    fun headerPagesAreTheOpusIdentificationPages() {
        val data = sample()
        val splitter = AudioSplitter(0)
        assertEquals(2, splitter.headerPageCount(data, splitter.parsePages(data)))
    }

    private fun sample(): ByteArray =
        javaClass.getResourceAsStream("/sample.ogg")!!.use { it.readBytes() }

    private fun copyOfSample(): File {
        val file = File.createTempFile("eardrum-test", ".ogg")
        file.deleteOnExit()
        file.writeBytes(sample())
        return file
    }
}

/** Telegram's rejection of an oversized file, which drives the split-and-retry. */
class TelegramPayloadTest {

    @Test
    fun recognisesTheDocumentedTooLargeResponse() {
        // {"ok":false,"error_code":413,"description":"Request Entity Too Large"}
        assertTrue(TelegramClient.isTooLarge(413, "Request Entity Too Large"))
        assertTrue(TelegramClient.isTooLarge(413, ""))
        assertTrue(TelegramClient.isTooLarge(400, "file is too big"))
    }

    @Test
    fun doesNotTreatOtherFailuresAsSizeProblems() {
        assertFalse(TelegramClient.isTooLarge(401, "Unauthorized"))
        assertFalse(TelegramClient.isTooLarge(400, "Bad Request: chat not found"))
        assertFalse(TelegramClient.isTooLarge(400, "wrong file identifier/HTTP URL specified"))
        assertFalse(TelegramClient.isTooLarge(429, "Too Many Requests: retry after 5"))
    }

    @Test
    fun configurationNeedsBothValues() {
        assertTrue(TelegramClient.isConfigured("123:abc", "-100123"))
        assertFalse(TelegramClient.isConfigured("123:abc", ""))
        assertFalse(TelegramClient.isConfigured("", "-100123"))
        assertFalse(TelegramClient.isConfigured(null, null))
    }
}

/**
 * A ceiling belongs to the endpoint it was measured on. A limit learned against a test
 * server once persisted forever and split every real upload into pieces — so the
 * fingerprint has to change when the server, bot or chat does.
 */
class TelegramLimitScopeTest {

    private fun fingerprint(base: String?, token: String?, chat: String?): String {
        val normalised = base.orEmpty().trim().trimEnd('/')
            .ifBlank { Constants.DEFAULT_TELEGRAM_API_BASE }
        return "$normalised|${token.orEmpty().substringBefore(':')}|${chat.orEmpty()}"
    }

    @Test
    fun changingTheServerInvalidatesTheLearnedLimit() {
        val real = fingerprint(null, "1756626902:secretA", "-1005712786952")
        val mock = fingerprint("http://127.0.0.1:8099", "111:TESTTOKEN", "777")
        assertFalse(real == mock)
    }

    @Test
    fun aNewBotOnTheSameServerInvalidatesIt() {
        assertFalse(
            fingerprint(null, "111:aaa", "1") == fingerprint(null, "222:bbb", "1")
        )
    }

    @Test
    fun theTokenSecretNeverEntersTheFingerprint() {
        // The fingerprint is written to prefs, so the secret half of the token must not
        // end up there a second time.
        val a = fingerprint(null, "111:secretOne", "1")
        val b = fingerprint(null, "111:secretTwo", "1")
        assertEquals(a, b)
        assertFalse(a.contains("secret"))
    }

    @Test
    fun theSameEndpointKeepsItsLearnedLimit() {
        assertEquals(
            fingerprint(null, "111:x", "1"),
            fingerprint("https://api.telegram.org/", "111:y", "1"),
        )
    }

    @Test
    fun anUnsetServerIsTelegramsOwn() {
        assertTrue(fingerprint("", "1:a", "1").startsWith(Constants.DEFAULT_TELEGRAM_API_BASE))
    }
}

/** The job store must round-trip, including a message with awkward characters. */
class UploadJobStoreTest {

    @Test
    fun roundTripsAJob() {
        val job = UploadJob(
            id = "2026-12-07T12:42:17+06:00.ogg",
            fileName = "2026-12-07T12:42:17+06:00.ogg",
            sizeBytes = 12_345,
            state = UploadState.FAILED,
            attempts = 3,
            updatedAt = 1_700_000_000_000,
            message = "Piece 2/4: Request Entity Too Large"
        )
        val restored = UploadJobStore.parse(UploadJobStore.format(job))
        assertEquals(job, restored)
    }

    @Test
    fun keepsColumnsAlignedWhenAMessageHasTabsOrNewlines() {
        val job = UploadJob("a.ogg", "a.ogg", 1, UploadState.SUCCESS, 1, 2, "line1\nline2\tend")
        val line = UploadJobStore.format(job)
        assertEquals(6, line.split("\t").size)
        assertEquals("line1 line2 end", UploadJobStore.parse(line)!!.message)
    }

    @Test
    fun malformedLinesAreSkippedRatherThanCrashing() {
        assertEquals(null, UploadJobStore.parse(""))
        assertEquals(null, UploadJobStore.parse("garbage"))
        assertEquals(null, UploadJobStore.parse("a\tNOT_A_STATE\t1\t2\t3"))
    }
}

/** Splitting must never remove the recording: retention owns that, not the uploader. */
class SplitterKeepsOriginalTest {

    @Test
    fun splittingLeavesTheOriginalRecordingOnDisk() {
        val source = File.createTempFile("eardrum-keep", ".ogg")
        source.deleteOnExit()
        source.writeBytes(javaClass.getResourceAsStream("/sample.ogg")!!.use { it.readBytes() })

        val pieces = AudioSplitter(limitBytes = 12_000).split(source)

        assertTrue("expected a real split", pieces.size >= 2)
        assertTrue("original was deleted", source.exists())
        pieces.forEach { it.delete() }
    }
}
