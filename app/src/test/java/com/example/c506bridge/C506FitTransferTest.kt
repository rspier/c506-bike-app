package com.example.c506bridge

import org.junit.Assert.assertEquals
import org.junit.Test

class C506FitTransferTest {

    @Test
    fun formatRideDisplayName_parsesCompactAndSeparatedDates() {
        assertEquals("Dec 29, 2026 • 2:30 PM", C506FitDownloader.formatRideDisplayName("20261229143045.fit"))
        assertEquals("Dec 29, 2026 • 8:15 AM", C506FitDownloader.formatRideDisplayName("ride_2026-12-29_08-15-00.fit"))
        assertEquals("morning_ride.fit", C506FitDownloader.formatRideDisplayName("morning_ride.fit"))
    }

    @Test
    fun formatRideDisplayName_parsesUnixEpochSecondsAndMillis() {
        val epochSec = 1798554600L // 2026-12-29 14:30:00 UTC
        val expected = java.text.SimpleDateFormat("MMM d, yyyy • h:mm a", java.util.Locale.getDefault())
            .format(java.util.Date(epochSec * 1000L))
        assertEquals(expected, C506FitDownloader.formatRideDisplayName("ride_${epochSec}.fit"))
        assertEquals(expected, C506FitDownloader.formatRideDisplayName("${epochSec * 1000L}.fit"))
    }

    @Test
    fun sortRidesNewestFirst_ordersByExtractedTimestamp() {
        val sorted = C506FitDownloader.sortRidesNewestFirst(
            listOf(
                "20261201090000.fit",
                "20261229143000.fit",
                "20261215120000.fit"
            )
        )
        assertEquals(
            listOf("20261229143000.fit", "20261215120000.fit", "20261201090000.fit"),
            sorted
        )
    }

    @Test
    fun crc16Variants_matchStandardCheckValues() {
        val check = "123456789".toByteArray(Charsets.US_ASCII)
        assertEquals(0x31C3, C506FitDownloader.crc16Xmodem(check))
        assertEquals(0xBB3D, C506FitDownloader.crc16Arc(check))
        assertEquals(0x2189, C506FitDownloader.crc16Kermit(check))
    }

    @Test
    fun normalizeFitName_appendsExtensionAndStripsPath() {
        assertEquals("ride123.fit", C506FitDownloader.normalizeFitName("ride123"))
        assertEquals("ride123.fit", C506FitDownloader.normalizeFitName("../ride123.fit"))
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
