package com.example.c506bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class C506AgnssUploaderTest {

    private fun buildTransformStartResp(readyStatus: Int, devMtu: Int?): ByteArray {
        val size = if (devMtu != null) 21 else 6
        return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x81.toByte())
            put(SrapProtocol.FN_RESPONSE)
            put(SrapProtocol.RES_SYSTEM)
            put(SrapProtocol.PAGE_FILE_TRANSFORM_CONTROL)
            put(SrapProtocol.TRANSFORM_START)
            put(readyStatus.toByte())
            if (devMtu != null) {
                put(ByteArray(13))
                putShort(devMtu.toShort())
            }
        }.array()
    }

    private fun buildTransformCompleteResp(status: Int): ByteArray = byteArrayOf(
        0x81.toByte(), SrapProtocol.FN_RESPONSE, SrapProtocol.RES_SYSTEM,
        SrapProtocol.PAGE_FILE_TRANSFORM_CONTROL, SrapProtocol.TRANSFORM_COMPLETE, status.toByte()
    )

    private fun buildFileInfoAck(errorCode: Int = 0, askType: Int = 0, window: Int = 0): ByteArray =
        ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x81.toByte())
            put(SrapProtocol.FN_RESPONSE)
            put(SrapProtocol.RES_SYSTEM)
            put(SrapProtocol.PAGE_COMMON_FILE_INFO)
            put(SrapProtocol.FILE_TYPE_OFFLINE_AGNSS)
            put(askType.toByte())
            put(window.toByte())
            put(errorCode.toByte())
        }.array()

    private fun buildPacketAck(index: Int, err: Int = 0): ByteArray =
        ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x81.toByte())
            put(SrapProtocol.FN_RESPONSE)
            put(SrapProtocol.RES_SYSTEM)
            put(SrapProtocol.PAGE_COMMON_FILE)
            putShort(index.toShort())
            putShort(1)
            put(err.toByte())
        }.array()

    @Test
    fun transformStart_clampsDevMtuToLinkMtu() {
        val controls = mutableListOf<ByteArray>()
        val uploader = C506AgnssUploader(
            log = {},
            sendControl = { controls.add(it) },
            sendBulk = { _, _ -> },
            onProgress = { _, _ -> },
            onComplete = {},
            onError = {},
            postDelayed = { _, _ -> },
            cancelDelayed = {},
            nowMs = { 0L }
        )
        uploader.startUpload(0x01, fallbackMtu = 100, name = "a.bin", bytes = ByteArray(200))
        // devMtu (512) > linkMtu (100) -> must clamp to 100 (chunk = 89, 3 packets)
        assertTrue(uploader.handlePacket(buildTransformStartResp(0, devMtu = 512)))
        val infoBuf = ByteBuffer.wrap(controls[1]).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(3, infoBuf.getShort(15).toInt() and 0xFFFF)

        uploader.cancel()
        controls.clear()

        uploader.startUpload(0x01, fallbackMtu = 247, name = "a.bin", bytes = ByteArray(200))
        // devMtu (51) < linkMtu (247) -> uses 51 (chunk = 40, 5 packets)
        assertTrue(uploader.handlePacket(buildTransformStartResp(0, devMtu = 51)))
        val infoBuf2 = ByteBuffer.wrap(controls[1]).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(5, infoBuf2.getShort(15).toInt() and 0xFFFF)
    }

    @Test
    fun transformStart_rejectsShortErrorFrameAndIgnoresWrongControlType() {
        val errors = mutableListOf<String>()
        val uploader = C506AgnssUploader(
            log = {},
            sendControl = {},
            sendBulk = { _, _ -> },
            onProgress = { _, _ -> },
            onComplete = {},
            onError = { errors.add(it) },
            postDelayed = { _, _ -> },
            cancelDelayed = {},
            nowMs = { 0L }
        )
        uploader.startUpload(0x01, fallbackMtu = 247, name = "a.bin", bytes = ByteArray(50))
        assertFalse(uploader.handlePacket(buildTransformCompleteResp(0)))
        assertTrue(uploader.isBusy)

        assertTrue(uploader.handlePacket(buildTransformStartResp(readyStatus = 2, devMtu = null)))
        assertEquals(1, errors.size)
        assertTrue(errors[0].contains("readyStatus=2"))
        assertFalse(uploader.isBusy)
    }

    @Test
    fun upload_pacesChunksOneAtATimeAndIgnoresDuplicateAck() {
        val controls = mutableListOf<ByteArray>()
        val bulkPackets = mutableListOf<ByteArray>()
        val bulkCallbacks = mutableListOf<(Boolean) -> Unit>()
        var completed = false
        val errors = mutableListOf<String>()

        val uploader = C506AgnssUploader(
            log = {},
            sendControl = { controls.add(it) },
            sendBulk = { pkt, onSent ->
                bulkPackets.add(pkt)
                bulkCallbacks.add(onSent)
            },
            onProgress = { _, _ -> },
            onComplete = { completed = true },
            onError = { errors.add(it) },
            postDelayed = { _, _ -> },
            cancelDelayed = {},
            nowMs = { 0L }
        )
        // MTU 23 -> chunkSize = 12, 30 bytes -> 3 packets
        uploader.startUpload(0x01, fallbackMtu = 23, name = "a.bin", bytes = ByteArray(30) { it.toByte() })
        assertTrue(uploader.handlePacket(buildTransformStartResp(0, devMtu = 23)))
        assertTrue(uploader.handlePacket(buildFileInfoAck(errorCode = 0, askType = 0, window = 2)))

        // Only 1 chunk queued before first write completion
        assertEquals(1, bulkPackets.size)
        bulkCallbacks.removeAt(0)(true)
        assertEquals(2, bulkPackets.size)
        bulkCallbacks.removeAt(0)(true)
        // Waiting for window ACK after 2 packets
        assertEquals(2, bulkPackets.size)

        // First ACK advances window to packet 3
        assertTrue(uploader.handlePacket(buildPacketAck(index = 2, err = 0)))
        assertEquals(3, bulkPackets.size)
        bulkCallbacks.removeAt(0)(true)

        // Duplicate ACK index 2 must be ignored
        assertTrue(uploader.handlePacket(buildPacketAck(index = 2, err = 0)))
        assertEquals(2, controls.size) // Start + FileInfo only (no duplicate Complete)

        // Final ACK triggers TransformComplete
        assertTrue(uploader.handlePacket(buildPacketAck(index = 3, err = 0)))
        assertEquals(3, controls.size)
        assertTrue(uploader.handlePacket(buildTransformCompleteResp(0)))
        assertTrue(completed)
        assertTrue(errors.isEmpty())
    }

    @Test
    fun upload_abortsOnPacketErrorOversizeAndSuppressesLateWriteAfterCancel() {
        val errors = mutableListOf<String>()
        val bulkCallbacks = mutableListOf<(Boolean) -> Unit>()
        val uploader = C506AgnssUploader(
            log = {},
            sendControl = {},
            sendBulk = { _, onSent -> bulkCallbacks.add(onSent) },
            onProgress = { _, _ -> },
            onComplete = {},
            onError = { errors.add(it) },
            postDelayed = { _, _ -> },
            cancelDelayed = {},
            nowMs = { 0L }
        )

        // > MAX_AGNSS_BYTES rejected immediately
        uploader.startUpload(0x01, 247, "big.bin", ByteArray(C506AgnssUploader.MAX_AGNSS_BYTES + 1))
        assertEquals(1, errors.size)
        errors.clear()

        // > 0xFFFF packages rejected at MTU 23 (chunk = 12)
        uploader.startUpload(0x01, 23, "many.bin", ByteArray(65536 * 12))
        assertTrue(uploader.handlePacket(buildTransformStartResp(0, devMtu = 23)))
        assertEquals(1, errors.size)
        assertTrue(errors[0].contains("16-bit limit"))
        errors.clear()

        // Cancel suppresses late write callbacks
        uploader.startUpload(0x01, 23, "a.bin", ByteArray(30))
        uploader.handlePacket(buildTransformStartResp(0, devMtu = 23))
        uploader.handlePacket(buildFileInfoAck(0, askType = 0, window = 0))
        assertEquals(1, bulkCallbacks.size)
        uploader.cancel()
        bulkCallbacks.removeAt(0)(false)
        assertTrue(errors.isEmpty())

        // Packet error code aborts
        uploader.startUpload(0x01, 23, "a.bin", ByteArray(30))
        uploader.handlePacket(buildTransformStartResp(0, devMtu = 23))
        uploader.handlePacket(buildFileInfoAck(0, askType = 0, window = 2))
        assertTrue(uploader.handlePacket(buildPacketAck(index = 1, err = 5)))
        assertEquals(1, errors.size)
        assertTrue(errors[0].contains("code=5"))
    }
}
