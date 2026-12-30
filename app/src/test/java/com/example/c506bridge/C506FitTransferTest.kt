package com.example.c506bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class C506FitTransferTest {

    private val laZone: ZoneId = ZoneId.of("America/Los_Angeles")
    private val utcZone: ZoneId = ZoneId.of("UTC")

    @Test
    fun formatRideDisplayName_parsesCompactAndSeparatedDates() {
        assertEquals(
            "Dec 29, 2026 • 2:30 PM",
            C506FitDownloader.formatRideDisplayName("20261229143045.fit", is24Hour = false, locale = Locale.US, zoneId = laZone)
        )
        assertEquals(
            "Dec 29, 2026 • 08:15",
            C506FitDownloader.formatRideDisplayName("ride_2026-12-29_08-15-00.fit", is24Hour = true, locale = Locale.US, zoneId = laZone)
        )
        assertEquals("morning_ride.fit", C506FitDownloader.formatRideDisplayName("morning_ride.fit", locale = Locale.US, zoneId = laZone))
    }

    @Test
    fun formatRideDisplayName_doesNotMisparseEpochMillisAsYear17xxAndRejectsInvalidDates() {
        val epoch1 = 1762011214300L
        val expected1 = Instant.ofEpochMilli(epoch1).atZone(utcZone)
            .format(DateTimeFormatter.ofPattern("MMM d, yyyy • h:mm a", Locale.US))
        assertEquals(expected1, C506FitDownloader.formatRideDisplayName("${epoch1}.fit", false, Locale.US, utcZone))

        val epoch2 = 1770011214300L
        val expected2 = Instant.ofEpochMilli(epoch2).atZone(utcZone)
            .format(DateTimeFormatter.ofPattern("MMM d, yyyy • h:mm a", Locale.US))
        assertEquals(expected2, C506FitDownloader.formatRideDisplayName("${epoch2}.fit", false, Locale.US, utcZone))

        assertEquals("20260230120000.fit", C506FitDownloader.formatRideDisplayName("20260230120000.fit", false, Locale.US, utcZone))
    }

    @Test
    fun formatRideDisplayName_parsesUnixEpochSecondsAndMillis() {
        val epochSec = 1798554600L // 2026-12-29 14:30:00 UTC
        val expected = Instant.ofEpochSecond(epochSec).atZone(utcZone)
            .format(DateTimeFormatter.ofPattern("MMM d, yyyy • h:mm a", Locale.US))
        assertEquals(expected, C506FitDownloader.formatRideDisplayName("ride_${epochSec}.fit", false, Locale.US, utcZone))
        assertEquals(expected, C506FitDownloader.formatRideDisplayName("${epochSec * 1000L}.fit", false, Locale.US, utcZone))
    }

    @Test
    fun sortRidesNewestFirst_ordersMixedTimestampsAndNonTimestampedInLocalZone() {
        // 2026-12-29 10:00 AM PST = 18:00 UTC = 1798567200s
        val tenAmPstEpoch = 1798567200L
        val sorted = C506FitDownloader.sortRidesNewestFirst(
            listOf(
                "morning_ride.fit",
                "${tenAmPstEpoch * 1000L}.fit",
                "20261229140000.fit", // 2:00 PM PST (newer than 10:00 AM PST!)
                "20261201090000.fit",
                "1798554600.fit"      // 2026-12-29 06:30 AM PST
            ),
            zoneId = laZone
        )
        assertEquals(
            listOf(
                "20261229140000.fit",
                "${tenAmPstEpoch * 1000L}.fit",
                "1798554600.fit",
                "20261201090000.fit",
                "morning_ride.fit"
            ),
            sorted
        )
    }

    @Test
    fun crc16Xmodem_matchesStandardCheckValue() {
        val check = "123456789".toByteArray(Charsets.US_ASCII)
        assertEquals(0x31C3, C506FitDownloader.crc16Xmodem(check))
    }

    @Test
    fun normalizeFitName_sanitizesTraversalControlCharsAndLength() {
        assertEquals("ride123.fit", C506FitDownloader.normalizeFitName("ride123"))
        assertEquals("ride123.fit", C506FitDownloader.normalizeFitName("../ride123.fit"))
        assertEquals("ride123.fit", C506FitDownloader.normalizeFitName("a\\b\\ride123.fit"))

        val dotFallback = C506FitDownloader.normalizeFitName("../../")
        assertNotEquals(".fit", dotFallback)
        assertTrue(dotFallback.matches(Regex("ride_\\d+\\.fit")))

        val hiddenDotFit = C506FitDownloader.normalizeFitName("../.fit")
        assertTrue(hiddenDotFit.matches(Regex("ride_\\d+\\.fit")))

        assertEquals("a_b_c_.fit", C506FitDownloader.normalizeFitName("a\n\r\u202E:b*c?.fit"))

        val longName = C506FitDownloader.normalizeFitName("x".repeat(250) + ".fit")
        assertTrue(longName.endsWith(".fit"))
        assertTrue(longName.length <= 120)
    }

    private fun buildValidFit(headerSize: Int = 14, dataSize: Int = 8): ByteArray {
        val total = headerSize + dataSize + 2
        val bytes = ByteArray(total)
        bytes[0] = headerSize.toByte()
        bytes[1] = 0x20 // protocol version
        bytes[2] = 0x00 // profile version LSB
        bytes[3] = 0x00 // profile version MSB
        bytes[4] = dataSize.toByte()
        bytes[8] = '.'.code.toByte()
        bytes[9] = 'F'.code.toByte()
        bytes[10] = 'I'.code.toByte()
        bytes[11] = 'T'.code.toByte()
        if (headerSize == 14) {
            val hCrc = C506FitDownloader.fitCrc16(bytes, 0, 12)
            bytes[12] = (hCrc and 0xFF).toByte()
            bytes[13] = ((hCrc ushr 8) and 0xFF).toByte()
        }
        for (i in 0 until dataSize) {
            bytes[headerSize + i] = (i + 1).toByte()
        }
        val fCrc = C506FitDownloader.fitCrc16(bytes, 0, total - 2)
        bytes[total - 2] = (fCrc and 0xFF).toByte()
        bytes[total - 1] = ((fCrc ushr 8) and 0xFF).toByte()
        return bytes
    }

    private fun buildFileInfoFrame(fileLen: Long, totalPkgs: Int, crc: Int, err: Int = 0): ByteArray =
        ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x81.toByte())
            put(SrapProtocol.FN_RESPONSE)
            put(SrapProtocol.RES_SYSTEM)
            put(SrapProtocol.PAGE_COMMON_FILE_INFO)
            put(SrapProtocol.FILE_TYPE_FIT)
            put(0x10.toByte())
            put(10.toByte())
            put(err.toByte())
            put(ByteArray(3))
            putInt(fileLen.toInt())
            putShort(totalPkgs.toShort())
            putShort(crc.toShort())
        }.array()

    private fun buildFilePacketFrame(index: Int, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x81.toByte())
            put(SrapProtocol.FN_WRITE)
            put(SrapProtocol.RES_SYSTEM)
            put(SrapProtocol.PAGE_COMMON_FILE)
            putShort(index.toShort())
            putShort(payload.size.toShort())
            put(payload)
        }.array()

    private fun buildListFrame(fn: Byte, totalFiles: Int, totalFrames: Int, frameIdx: Int, names: List<String>): ByteArray {
        val body = names.joinToString("\u0000", postfix = "\u0000").toByteArray(StandardCharsets.UTF_8)
        return ByteBuffer.allocate(9 + body.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x81.toByte())
            put(fn)
            put(SrapProtocol.RES_SYSTEM)
            put(SrapProtocol.PAGE_FILE_LIST_GET)
            put(SrapProtocol.FILE_TYPE_FIT)
            putShort(totalFiles.toShort())
            put(totalFrames.toByte())
            put(frameIdx.toByte())
            put(body)
        }.array()
    }

    private fun makeDownloader(errors: MutableList<String>, saved: MutableList<String> = mutableListOf()): C506FitDownloader =
        C506FitDownloader(
            context = null,
            log = {},
            sendControl = { true },
            onSaved = { path, _, _ -> saved.add(path) },
            onError = { errors.add(it) },
            postMain = { it() },
            postDelayed = { _, _ -> },
            cancelDelayed = {},
            nowMs = { 1000L },
            runIo = { it() }
        )

    @Test
    fun downloader_rejectsOversizedFileLength() {
        val errors = mutableListOf<String>()
        val dl = makeDownloader(errors)
        dl.downloadRide(0x01, "huge.fit")
        assertTrue(dl.handlePacket(buildFileInfoFrame(0x7FFF_FFFFL, 1, 0)))
        assertEquals(1, errors.size)
        assertTrue(errors[0].contains("too large"))
        assertFalse(dl.isBusy)
    }

    @Test
    fun downloader_rejectsCumulativeOverflowDuringReceive() {
        val errors = mutableListOf<String>()
        val dl = makeDownloader(errors)
        dl.downloadRide(0x01, "overflow.fit")
        assertTrue(dl.handlePacket(buildFileInfoFrame(10L, 2, 0)))
        assertTrue(dl.handlePacket(buildFilePacketFrame(1, ByteArray(8))))
        assertTrue(errors.isEmpty())
        assertTrue(dl.handlePacket(buildFilePacketFrame(2, ByteArray(8))))
        assertEquals(1, errors.size)
        assertTrue(errors[0].contains("exceeded expected size"))
        assertFalse(dl.isBusy)
    }

    @Test
    fun downloader_rejectsSrapCrcXmodemMismatch() {
        val errors = mutableListOf<String>()
        val dl = makeDownloader(errors)
        val validFit = buildValidFit(14, 8)
        val wrongCrc = C506FitDownloader.crc16Xmodem(validFit) xor 0xFFFF
        dl.downloadRide(0x01, "badcrc.fit")
        assertTrue(dl.handlePacket(buildFileInfoFrame(validFit.size.toLong(), 1, wrongCrc)))
        assertTrue(dl.handlePacket(buildFilePacketFrame(1, validFit)))
        assertEquals(1, errors.size)
        assertTrue(errors[0].contains("XMODEM mismatch"))
        assertFalse(dl.isBusy)
    }

    @Test
    fun downloader_reordersMultiFrameFileListAndIgnoresPassiveNotify() {
        val errors = mutableListOf<String>()
        var listed: List<String>? = null
        val dl = makeDownloader(errors)
        dl.listRides(0x01) { listed = it }

        assertFalse(dl.handlePacket(buildListFrame(SrapProtocol.FN_NOTIFY, 1, 1, 1, listOf("ignore.fit"))))
        assertTrue(dl.handlePacket(buildListFrame(SrapProtocol.FN_RESPONSE, 2, 2, 2, listOf("second.fit"))))
        assertEquals(null, listed)
        assertTrue(dl.handlePacket(buildListFrame(SrapProtocol.FN_RESPONSE, 2, 2, 1, listOf("first.fit"))))
        assertEquals(listOf("first.fit", "second.fit"), listed)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun verifyFitCrc16_acceptsValid14And12ByteHeaders() {
        assertEquals(true, C506FitDownloader.verifyFitCrc16(buildValidFit(14)).valid)
        assertEquals(true, C506FitDownloader.verifyFitCrc16(buildValidFit(12)).valid)
    }

    @Test
    fun verifyFitCrc16_rejectsCorruptBodyHeaderAndMagic() {
        val badBody = buildValidFit(14)
        badBody[15] = (badBody[15].toInt() xor 0xFF).toByte()
        assertEquals(false, C506FitDownloader.verifyFitCrc16(badBody).valid)

        val badHeader = buildValidFit(14)
        badHeader[12] = (badHeader[12].toInt() xor 0xFF).toByte()
        assertEquals(false, C506FitDownloader.verifyFitCrc16(badHeader).valid)

        val badMagic = buildValidFit(14)
        badMagic[8] = 'X'.code.toByte()
        assertEquals(false, C506FitDownloader.verifyFitCrc16(badMagic).valid)
    }

    @Test
    fun verifyFitCrc16_handlesZeroHeaderCrcAndTruncatedInputs() {
        assertEquals(false, C506FitDownloader.verifyFitCrc16(ByteArray(10)).valid)

        val zeroHdr = buildValidFit(14)
        zeroHdr[12] = 0
        zeroHdr[13] = 0
        // Recompute trailing file CRC over the updated header bytes
        val fCrc = C506FitDownloader.fitCrc16(zeroHdr, 0, zeroHdr.size - 2)
        zeroHdr[zeroHdr.size - 2] = (fCrc and 0xFF).toByte()
        zeroHdr[zeroHdr.size - 1] = ((fCrc ushr 8) and 0xFF).toByte()
        assertEquals(true, C506FitDownloader.verifyFitCrc16(zeroHdr).valid)
    }
}
