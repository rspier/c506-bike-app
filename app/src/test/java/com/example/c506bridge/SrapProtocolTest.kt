package com.example.c506bridge

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.TimeZone

class SrapProtocolTest {

    @Test
    fun sanitizeForDevice_stripsEmojisAndCollapsesWhitespace() {
        val cleaned = SrapProtocol.sanitizeForDevice("Hey 😀\n\n  on my\tway 🚴❤️!")
        assertEquals("Hey on my way !", cleaned)
    }

    @Test
    fun truncateUtf8_addsEllipsisWithinByteLimit() {
        val result = SrapProtocol.truncateUtf8("Hello wonderful cycling world", 12, addEllipsis = true)
        assertTrue(result.size <= 12)
        val str = String(result, StandardCharsets.UTF_8)
        assertTrue(str.endsWith("..."))
    }

    @Test
    fun buildNotification_sanitizesByDefaultAndAllowsRaw() {
        val pktClean = SrapProtocol.buildNotification(0x01, 247, SrapProtocol.ORIGIN_OTHER, "Title", "Hi 😀")
        val pktRaw = SrapProtocol.buildNotification(0x01, 247, SrapProtocol.ORIGIN_OTHER, "Title", "Hi 😀", sanitize = false)
        assertEquals(0x81.toByte(), pktClean[0])
        assertEquals(SrapProtocol.FN_WRITE, pktClean[1])
        assertEquals(SrapProtocol.RES_SYSTEM, pktClean[2])
        assertEquals(SrapProtocol.PAGE_NOTIFICATION, pktClean[3])
        assertTrue(pktRaw.size > pktClean.size)
    }

    @Test
    fun buildWriteTimeZone_encodesNegativeOffsetAsAbsPlus54000() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("GMT-08:00"))
            val pkt = SrapProtocol.buildWriteTimeZone(0x01)
            val buf = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(11, pkt.size)
            assertEquals(5.toByte(), pkt[4])
            assertEquals(8 * 3600 + 54_000, buf.getInt(5))
            assertEquals(0xFF.toByte(), pkt[9])
            assertEquals(0xFF.toByte(), pkt[10])
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    fun parseNodeBasicInfo_decodesHeaderAndFirmware() {
        val pkt = byteArrayOf(
            0x81.toByte(), SrapProtocol.FN_RESPONSE, SrapProtocol.RES_SYSTEM, SrapProtocol.PAGE_NODE_BASIC_INFO,
            0x02, // primaryAddr = 2, isBoot = false
            0x34, 0x12, // nodeId = 0x1234
            0x78, 0x56, // manufacturer = 0x5678
            0x00, // config code
            0x03, // hw version = 3
            0x05, // fwMinor = 5
            0x01  // fwMajor = 1
        )
        val info = SrapProtocol.parseNodeBasicInfo(pkt)
        assertNotNull(info)
        assertEquals(0x02.toByte(), info!!.primaryNodeAddress)
        assertEquals(0x1234, info.nodeId)
        assertEquals(3, info.hardwareVersion)
        assertEquals("0.105", info.firmwareVersion)
    }

    @Test
    fun parseFilePacket_preservesOneBasedIndexAndPayload() {
        val pkt = byteArrayOf(
            0x81.toByte(), SrapProtocol.FN_WRITE, SrapProtocol.RES_SYSTEM, SrapProtocol.PAGE_COMMON_FILE,
            0x03, 0x00, // index = 3 (1-based)
            0x04, 0x00, // len = 4
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()
        )
        val parsed = SrapProtocol.parseFilePacket(pkt)
        assertNotNull(parsed)
        assertEquals(3, parsed!!.index)
        assertEquals(4, parsed.dataLength)
        assertArrayEquals(
            byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()),
            parsed.payload
        )
    }

    @Test
    fun buildPhoneIncoming_respectsAttMtu() {
        val pkt = SrapProtocol.buildPhoneIncoming(0x01, "Very Long Caller Name That Exceeds Default MTU", mtu = 23)
        // ATT write-without-response payload limit is MTU - 3 = 20 bytes
        assertTrue(pkt.size <= 20)
    }
}
