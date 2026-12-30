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

    @Test
    fun buildNotification_reservesMessageBytesAtMinimumMtu() {
        val pkt = SrapProtocol.buildNotification(
            nodeAddress = 0x01,
            mtu = 23,
            origin = SrapProtocol.ORIGIN_OTHER,
            title = "Very Long Notification Title",
            message = "A: Hello world"
        )
        assertTrue(pkt.size <= 20)
        val titleLen = pkt[6].toInt() and 0xFF
        val msgLen = pkt[7 + titleLen].toInt() and 0xFF
        assertTrue("Expected message field to be non-empty at MTU=23", msgLen > 0)
        assertEquals(0, titleLen)
    }

    @Test
    fun truncateUtf8_avoidsBareEllipsisOnTightMultiByteBudget() {
        // Each CJK char is 3 UTF-8 bytes; maxBytes=4 would leave 1 byte before "..." -> must fill without ellipsis
        val out = SrapProtocol.truncateUtf8("你好世界", 4, addEllipsis = true)
        assertTrue(out.size <= 4)
        assertEquals("你", String(out, StandardCharsets.UTF_8))
    }

    @Test
    fun sanitizeForDevice_stripsBmpEmojiAndBidiMarks() {
        val cleaned = SrapProtocol.sanitizeForDevice("Call \u202A+1 555\u200E ⌚⭐ done")
        assertEquals("Call +1 555 done", cleaned)
    }

    @Test
    fun parseFileListFrame_handlesMultipleNamesAndShortPackets() {
        assertEquals(null, SrapProtocol.parseFileListFrame(ByteArray(8)))
        val payload = "a.fit\u0000b.fit\u0000".toByteArray(StandardCharsets.UTF_8)
        val pkt = ByteBuffer.allocate(9 + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x81.toByte())
            put(SrapProtocol.FN_RESPONSE)
            put(SrapProtocol.RES_SYSTEM)
            put(SrapProtocol.PAGE_FILE_LIST_GET)
            put(SrapProtocol.FILE_TYPE_FIT)
            putShort(4) // totalFiles
            put(2)      // totalFrames
            put(1)      // frameIndex
            put(payload)
        }.array()
        val frame = SrapProtocol.parseFileListFrame(pkt)
        assertNotNull(frame)
        assertEquals(SrapProtocol.FILE_TYPE_FIT.toInt(), frame!!.fileType)
        assertEquals(4, frame.totalFiles)
        assertEquals(2, frame.totalFrames)
        assertEquals(1, frame.frameIndex)
        assertEquals(listOf("a.fit", "b.fit"), frame.fileNames)
    }

    @Test
    fun parseFileInfoResponse_decodesUnsignedFieldsAndRejectsShortPackets() {
        assertEquals(null, SrapProtocol.parseFileInfoResponse(ByteArray(18)))
        val name = "ride.fit".toByteArray(StandardCharsets.UTF_8)
        val pkt = ByteBuffer.allocate(19 + name.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x81.toByte())
            put(SrapProtocol.FN_RESPONSE)
            put(SrapProtocol.RES_SYSTEM)
            put(SrapProtocol.PAGE_COMMON_FILE_INFO)
            put(SrapProtocol.FILE_TYPE_FIT)
            put(0x12.toByte()) // direction=0x10, responseType=0x02
            put(10.toByte())   // sendPackageNumber
            put(0.toByte())    // errorCode
            put(ByteArray(3))  // reserved
            putInt(0x8000_0001.toInt()) // unsigned fileLen > Int.MAX_VALUE
            putShort(0x8002.toShort())  // unsigned totalPackages
            putShort(0xBEEF.toShort())  // unsigned crc
            put(name)
        }.array()
        val info = SrapProtocol.parseFileInfoResponse(pkt)
        assertNotNull(info)
        assertEquals(0x8000_0001L, info!!.fileLength)
        assertEquals(0x8002, info.totalPackages)
        assertEquals(0xBEEF, info.crc)
        assertEquals(0x02, info.responseType)
        assertEquals(0x10, info.direction)
        assertEquals("ride.fit", info.fileName)
    }

    @Test
    fun fileTransferBuilders_encodeExpectedHeadersAndFields() {
        val tc = SrapProtocol.buildTransformControl(0x01, SrapProtocol.TRANSFORM_START, listOf("r1.fit"), totalFiles = 1, currentPos = 0)
        assertEquals(SrapProtocol.PAGE_FILE_TRANSFORM_CONTROL, tc[3])
        assertEquals(SrapProtocol.TRANSFORM_START, tc[4])
        assertEquals(1.toByte(), tc[9])

        val readInfo = SrapProtocol.buildReadFileInfo(0x01, SrapProtocol.FILE_TYPE_FIT, "r1.fit".toByteArray(StandardCharsets.UTF_8))
        assertEquals(SrapProtocol.FN_READ, readInfo[1])
        assertEquals(SrapProtocol.PAGE_COMMON_FILE_INFO, readInfo[3])
        assertEquals(0x10.toByte(), readInfo[5])

        val writeInfo = SrapProtocol.buildWriteFileInfo(0x01, SrapProtocol.FILE_TYPE_OFFLINE_AGNSS, 1024L, 5, 0x31C3, "a.bin")
        assertEquals(SrapProtocol.FN_WRITE, writeInfo[1])
        assertEquals(SrapProtocol.PAGE_COMMON_FILE_INFO, writeInfo[3])
        val wb = ByteBuffer.wrap(writeInfo).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1024, wb.getInt(11))
        assertEquals(5, wb.getShort(15).toInt() and 0xFFFF)
        assertEquals(0x31C3, wb.getShort(17).toInt() and 0xFFFF)

        val dataPkt = SrapProtocol.buildFilePacketData(0x01, 7, byteArrayOf(1, 2, 3))
        val parsed = SrapProtocol.parseFilePacket(dataPkt)
        assertNotNull(parsed)
        assertEquals(7, parsed!!.index)
        assertArrayEquals(byteArrayOf(1, 2, 3), parsed.payload)

        val ack = SrapProtocol.buildFileDoneAck(0x01, 0x20)
        assertEquals(9, ack.size)
        assertEquals(SrapProtocol.PAGE_COMMON_FILE, ack[3])
        assertEquals(0x20.toByte(), ack[8])
    }
}
