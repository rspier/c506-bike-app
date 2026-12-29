package com.example.c506bridge

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Uploads an Allystar offline AGNSS ephemeris file (fileType = 8) to the Magene C506
 * using the exact SRAP multi-file upload flow extracted from BaseFairTransformFileToDevice:
 *   1. SRAPTransformStartCommand (CC05, page 0x24, control=1, totalFiles=1, pos=0)
 *   2. WriteSRAPFileInfoCommand (CC05, page 0x25, fileType=8, write=0)
 *   3. SRAPFilePacketResponseCommand (CC06, page 0x26, 1-based index, chunkSize = mtu - 8)
 *   4. SRAPTransformCompleteCommand (CC05, page 0x24, control=2, totalFiles=1, pos=2)
 */
class C506AgnssUploader(
    private val log: (String) -> Unit,
    private val sendControl: (ByteArray) -> Unit,
    private val sendBulk: (ByteArray) -> Unit,
    private val onProgress: (Int, Int) -> Unit,
    private val onComplete: () -> Unit,
    private val onError: (String) -> Unit
) {
    private enum class Phase { IDLE, AWAIT_START, AWAIT_INFO, SENDING_CHUNKS, AWAIT_WINDOW_ACK, AWAIT_COMPLETE }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var timeoutRunnable: Runnable? = null

    private var phase = Phase.IDLE
    private var nodeAddress: Byte = 0
    private var negotiatedMtu: Int = 23
    private var fileName: String = ""
    private var fileBytes: ByteArray = ByteArray(0)
    private var chunkSize: Int = 12
    private var totalPackages: Int = 0
    private var nextIndex1Based: Int = 1
    private var responseAskType: Int = 0
    private var windowSize: Int = 0
    private var sentInBatch: Int = 0
    private var lastProgressEmitMs: Long = 0L

    val isBusy: Boolean get() = phase != Phase.IDLE

    private fun armTimeout() {
        clearTimeout()
        val r = Runnable {
            if (phase == Phase.IDLE) return@Runnable
            val stuckPhase = phase
            log("AGNSS timeout waiting for C506 in state $stuckPhase")
            cancel()
            onError("AGNSS upload timed out ($stuckPhase)")
        }
        timeoutRunnable = r
        mainHandler.postDelayed(r, UPLOAD_TIMEOUT_MS)
    }

    private fun clearTimeout() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
    }

    fun startUpload(nodeAddr: Byte, fallbackMtu: Int, name: String, bytes: ByteArray) {
        if (phase != Phase.IDLE) {
            onError("Another AGNSS upload is already in progress")
            return
        }
        if (bytes.isEmpty()) {
            onError("Selected AGNSS file is empty")
            return
        }
        nodeAddress = nodeAddr
        negotiatedMtu = fallbackMtu
        fileName = name.ifBlank { "${System.currentTimeMillis()}__agnss.bin" }
        fileBytes = bytes
        lastProgressEmitMs = 0L
        phase = Phase.AWAIT_START
        armTimeout()

        val startCmd = SrapProtocol.buildTransformControl(
            nodeAddress = nodeAddr,
            control = SrapProtocol.TRANSFORM_START,
            fileNames = emptyList(),
            spuVersion = 0,
            totalFiles = 1,
            currentPos = 0
        )
        log("TX AGNSS TransformStart: ${SrapProtocol.bytesToHex(startCmd)}")
        sendControl(startCmd)
    }

    fun cancel() {
        clearTimeout()
        phase = Phase.IDLE
        fileBytes = ByteArray(0)
    }

    /** Returns true if this packet was consumed by the uploader. */
    fun handlePacket(data: ByteArray): Boolean {
        if (phase == Phase.IDLE || data.size < 4 || data[2] != SrapProtocol.RES_SYSTEM) return false
        return when (data[3]) {
            SrapProtocol.PAGE_FILE_TRANSFORM_CONTROL -> handleTransformControlResp(data)
            SrapProtocol.PAGE_COMMON_FILE_INFO -> handleFileInfoResp(data)
            SrapProtocol.PAGE_COMMON_FILE -> handlePacketResp(data)
            else -> false
        }
    }

    private fun handleTransformControlResp(data: ByteArray): Boolean {
        if (phase == Phase.AWAIT_START) {
            if (data.size >= 21) {
                val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                val readyStatus = buf.get(5).toInt() and 0xFF
                val devMtu = buf.getShort(19).toInt() and 0xFFFF
                if (devMtu >= 23) negotiatedMtu = devMtu
                log("AGNSS TransformStart resp: ready=$readyStatus devMtu=$devMtu usingMtu=$negotiatedMtu")
                if (readyStatus != 0) {
                    clearTimeout()
                    phase = Phase.IDLE
                    fileBytes = ByteArray(0)
                    onError("Device not ready for upload (readyStatus=$readyStatus)")
                    return true
                }
            }
            // Reserve 3 bytes for BLE ATT header + 8 bytes for SRAP PAGE_COMMON_FILE header
            chunkSize = (negotiatedMtu - 3 - 8).coerceAtLeast(12)
            totalPackages = (fileBytes.size + chunkSize - 1) / chunkSize
            if (totalPackages > 0xFFFF) {
                clearTimeout()
                phase = Phase.IDLE
                fileBytes = ByteArray(0)
                onError("AGNSS file too large ($totalPackages packets exceeds 16-bit limit)")
                return true
            }
            val crc = C506FitDownloader.crc16CcittFalse(fileBytes)
            phase = Phase.AWAIT_INFO
            armTimeout()
            val infoCmd = SrapProtocol.buildWriteFileInfo(
                nodeAddress = nodeAddress,
                fileType = SrapProtocol.FILE_TYPE_OFFLINE_AGNSS,
                fileSize = fileBytes.size.toLong(),
                packageNumber = totalPackages,
                crc = crc,
                fileName = fileName
            )
            log("TX AGNSS FileInfo: name=$fileName len=${fileBytes.size}B pkgs=$totalPackages chunk=$chunkSize crc=0x%04X (NOTE: CRC-16/CCITT-FALSE; verify against libcrc.so if device rejects)".format(crc))
            sendControl(infoCmd)
            return true
        }
        if (phase == Phase.AWAIT_COMPLETE) {
            clearTimeout()
            phase = Phase.IDLE
            fileBytes = ByteArray(0)
            if (data.size >= 6) {
                val status = data[5].toInt() and 0xFF
                if (status != 0) {
                    onError("AGNSS TransformComplete rejected (status=$status)")
                    return true
                }
            }
            log("AGNSS upload complete!")
            onComplete()
            return true
        }
        return false
    }

    private fun handleFileInfoResp(data: ByteArray): Boolean {
        if (phase != Phase.AWAIT_INFO) return false
        val info = SrapProtocol.parseFileInfoResponse(data) ?: return false
        if (info.errorCode != 0) {
            clearTimeout()
            phase = Phase.IDLE
            fileBytes = ByteArray(0)
            onError("AGNSS FileInfo rejected (errorCode=${info.errorCode})")
            return true
        }
        responseAskType = info.responseType
        windowSize = info.sendPackageNumber
        val rawResume = info.fileLength.toInt()
        val resumeByteOffset = if (rawResume in 1 until fileBytes.size) rawResume else 0
        nextIndex1Based = (resumeByteOffset / chunkSize) + 1
        sentInBatch = 0
        log("AGNSS FileInfo OK: askType=$responseAskType window=$windowSize resumeOffset=$resumeByteOffset startIdx=$nextIndex1Based")
        phase = Phase.SENDING_CHUNKS
        armTimeout()
        sendNextChunks()
        return true
    }

    private fun handlePacketResp(data: ByteArray): Boolean {
        if (phase != Phase.AWAIT_WINDOW_ACK && phase != Phase.SENDING_CHUNKS) return false
        if (data.size >= 9) {
            val err = data[8].toInt() and 0xFF
            if (err != 0) {
                clearTimeout()
                phase = Phase.IDLE
                fileBytes = ByteArray(0)
                onError("AGNSS packet error from device (code=$err)")
                return true
            }
        }
        armTimeout()
        if (nextIndex1Based > totalPackages) {
            sendComplete()
        } else {
            sentInBatch = 0
            phase = Phase.SENDING_CHUNKS
            sendNextChunks()
        }
        return true
    }

    private fun sendNextChunks() {
        while (phase == Phase.SENDING_CHUNKS && nextIndex1Based <= totalPackages) {
            val idx = nextIndex1Based
            val offset = (idx - 1) * chunkSize
            val end = (offset + chunkSize).coerceAtMost(fileBytes.size)
            val chunk = fileBytes.copyOfRange(offset, end)
            val pkt = SrapProtocol.buildFilePacketData(nodeAddress, idx, chunk)
            sendBulk(pkt)
            nextIndex1Based++
            sentInBatch++
            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (idx == 1 || idx == totalPackages || (nowMs - lastProgressEmitMs) >= 100L) {
                lastProgressEmitMs = nowMs
                onProgress(idx, totalPackages)
            }
            if (idx % 10 == 0 || idx == totalPackages) {
                log("AGNSS TX: $idx / $totalPackages packets")
            }
            val needAck = (responseAskType == 1) ||
                (windowSize > 0 && sentInBatch >= windowSize) ||
                (idx == totalPackages)
            if (needAck) {
                phase = Phase.AWAIT_WINDOW_ACK
                armTimeout()
                return
            }
        }
        if (phase == Phase.SENDING_CHUNKS && nextIndex1Based > totalPackages) {
            sendComplete()
        }
    }

    private fun sendComplete() {
        phase = Phase.AWAIT_COMPLETE
        armTimeout()
        val completeCmd = SrapProtocol.buildTransformControl(
            nodeAddress = nodeAddress,
            control = SrapProtocol.TRANSFORM_COMPLETE,
            fileNames = emptyList(),
            spuVersion = 0,
            totalFiles = 1,
            currentPos = 2 // matches BaseFairTransformFileToDevice
        )
        log("TX AGNSS TransformComplete: ${SrapProtocol.bytesToHex(completeCmd)}")
        sendControl(completeCmd)
    }

    companion object {
        private const val UPLOAD_TIMEOUT_MS = 10_000L
    }
}
