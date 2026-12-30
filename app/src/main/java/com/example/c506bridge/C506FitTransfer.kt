package com.example.c506bridge

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * State machine for downloading recorded .fit ride files from the Magene C506
 * over SRAP (CC05 control + CC06 bulk data).
 * All state mutations run on mainHandler; disk I/O runs on a background executor.
 */
class C506FitDownloader(
    private val context: Context,
    private val log: (String) -> Unit,
    private val sendControl: (ByteArray) -> Boolean,
    private val onProgress: (label: String, current: Int, total: Int) -> Unit = { _, _, _ -> },
    private val onSaved: (path: String, uri: android.net.Uri?, sizeBytes: Int) -> Unit,
    private val onError: (String) -> Unit
) {
    private enum class Phase { IDLE, AWAIT_LIST, AWAIT_INFO, RECEIVING, SAVING }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "c506-fit-io").apply { isDaemon = true }
    }

    private var phase = Phase.IDLE
    private var transferGen = 0L
    private var nodeAddress: Byte = 0
    private var currentFileType: Byte = SrapProtocol.FILE_TYPE_FIT
    private var currentKey: String = ""
    private var listCallback: ((List<String>) -> Unit)? = null
    private val listFramesByIndex = linkedMapOf<Int, List<String>>()

    private var expectedLength: Long = 0
    private var expectedPackages: Int = 0
    private var expectedCrc: Int = 0
    private var chunks: Array<ByteArray?> = emptyArray()
    private var receivedCount: Int = 0
    private var timeoutRunnable: Runnable? = null

    val isBusy: Boolean get() = phase != Phase.IDLE

    private fun armTimeout(timeoutMs: Long = TRANSFER_TIMEOUT_MS) {
        clearTimeout()
        val r = Runnable {
            if (phase == Phase.IDLE || phase == Phase.SAVING) return@Runnable
            val stuckPhase = phase
            log("TIMEOUT waiting for C506 in state $stuckPhase")
            cancel(sendAbort = true)
            onError("Transfer timed out ($stuckPhase)")
        }
        timeoutRunnable = r
        mainHandler.postDelayed(r, timeoutMs)
    }

    private fun clearTimeout() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
    }

    fun listRides(
        nodeAddr: Byte,
        fileType: Byte = SrapProtocol.FILE_TYPE_FIT,
        onResult: (List<String>) -> Unit
    ) {
        if (phase != Phase.IDLE) {
            onError("Another transfer is already in progress")
            return
        }
        nodeAddress = nodeAddr
        currentFileType = fileType
        listCallback = onResult
        listFramesByIndex.clear()
        transferGen++
        phase = Phase.AWAIT_LIST
        armTimeout()
        val pkt = SrapProtocol.buildReadFileList(nodeAddr, fileType)
        log("TX FILE_LIST(type=$fileType): ${SrapProtocol.bytesToHex(pkt)}")
        if (!sendControl(pkt)) {
            clearTimeout()
            phase = Phase.IDLE
            onError("Failed to send FileList request")
        }
    }

    fun downloadRide(nodeAddr: Byte, fileName: String, fileType: Byte = SrapProtocol.FILE_TYPE_FIT) {
        if (phase != Phase.IDLE) {
            onError("Another transfer is already in progress")
            return
        }
        nodeAddress = nodeAddr
        currentFileType = fileType
        currentKey = fileName
        expectedLength = 0
        expectedPackages = 0
        expectedCrc = 0
        chunks = emptyArray()
        receivedCount = 0
        transferGen++
        phase = Phase.AWAIT_INFO
        armTimeout()

        sendControl(SrapProtocol.buildSyncStart(nodeAddr))
        val infoReq = SrapProtocol.buildReadFileInfo(nodeAddr, fileType, fileName.toByteArray(Charsets.UTF_8))
        log("TX FILE_INFO($fileName): ${SrapProtocol.bytesToHex(infoReq)}")
        if (!sendControl(infoReq)) {
            clearTimeout()
            phase = Phase.IDLE
            onError("Failed to send FileInfo request")
        }
    }

    fun cancel(sendAbort: Boolean = true) {
        clearTimeout()
        transferGen++
        if (sendAbort && (phase == Phase.RECEIVING || phase == Phase.AWAIT_INFO)) {
            sendControl(SrapProtocol.buildFileDoneAck(nodeAddress, 0x20))
            sendControl(SrapProtocol.buildSyncEnd(nodeAddress))
        }
        phase = Phase.IDLE
        listCallback = null
        listFramesByIndex.clear()
        chunks = emptyArray()
    }

    /** Returns true if this packet was consumed by the downloader. */
    fun handlePacket(data: ByteArray): Boolean {
        if (data.size < 4 || data[2] != SrapProtocol.RES_SYSTEM) return false
        return when (data[3]) {
            SrapProtocol.PAGE_FILE_LIST_GET -> handleFileListFrame(data)
            SrapProtocol.PAGE_COMMON_FILE_INFO -> handleFileInfo(data)
            SrapProtocol.PAGE_COMMON_FILE -> handleFilePacket(data)
            else -> false
        }
    }

    private fun handleFileListFrame(data: ByteArray): Boolean {
        if (phase != Phase.AWAIT_LIST) return false
        val frame = SrapProtocol.parseFileListFrame(data) ?: return false
        // Ignore passive device-initiated notifications (0xF4) during active list read
        if (frame.functionCode == SrapProtocol.FN_NOTIFY) return false
        if (frame.fileType != (currentFileType.toInt() and 0xFF)) return false
        listFramesByIndex[frame.frameIndex] = frame.fileNames
        log("FILE_LIST frame ${frame.frameIndex}/${frame.totalFrames}: ${frame.fileNames}")
        if (frame.totalFiles == 0 && frame.totalFrames <= 1) {
            clearTimeout()
            val cb = listCallback
            listCallback = null
            listFramesByIndex.clear()
            phase = Phase.IDLE
            cb?.invoke(emptyList())
            return true
        }
        if (frame.totalFrames > 0 && listFramesByIndex.size >= frame.totalFrames) {
            clearTimeout()
            val result = listFramesByIndex.entries.sortedBy { it.key }.flatMap { it.value }
            val cb = listCallback
            listCallback = null
            listFramesByIndex.clear()
            phase = Phase.IDLE
            cb?.invoke(result)
        } else {
            armTimeout()
        }
        return true
    }

    private fun handleFileInfo(data: ByteArray): Boolean {
        if (phase != Phase.AWAIT_INFO) return false
        val info = SrapProtocol.parseFileInfoResponse(data) ?: return false
        if (info.errorCode != 0 || info.fileLength <= 0 || info.totalPackages <= 0) {
            clearTimeout()
            log("FILE_INFO error: err=${info.errorCode} len=${info.fileLength} pkgs=${info.totalPackages}")
            sendControl(SrapProtocol.buildFileDoneAck(nodeAddress, 0x01))
            sendControl(SrapProtocol.buildSyncEnd(nodeAddress))
            phase = Phase.IDLE
            onError("FileInfo error (code=${info.errorCode}, len=${info.fileLength}, pkgs=${info.totalPackages})")
            return true
        }
        expectedLength = info.fileLength
        expectedPackages = info.totalPackages
        expectedCrc = info.crc
        chunks = arrayOfNulls(expectedPackages)
        receivedCount = 0
        phase = Phase.RECEIVING
        armTimeout()
        log("FIT metadata: name=$currentKey len=$expectedLength bytes, pkgs=$expectedPackages, crc=0x%04X".format(expectedCrc))
        return true
    }

    private var lastProgressEmitMs: Long = 0L

    private fun handleFilePacket(data: ByteArray): Boolean {
        if (phase != Phase.RECEIVING) return false
        val pkt = SrapProtocol.parseFilePacket(data) ?: return false
        val idx0 = pkt.index - 1 // 1-based on wire
        if (idx0 !in chunks.indices) return false
        if (pkt.payload.size != pkt.dataLength) {
            log("Ignoring truncated FIT packet idx=${pkt.index}: got ${pkt.payload.size}/${pkt.dataLength}B")
            return true
        }
        armTimeout()
        if (chunks[idx0] == null) {
            chunks[idx0] = pkt.payload
            receivedCount++
        }
        val nowMs = android.os.SystemClock.elapsedRealtime()
        if (receivedCount == 1 || receivedCount >= expectedPackages || (nowMs - lastProgressEmitMs) >= 100L) {
            lastProgressEmitMs = nowMs
            onProgress("Downloading ${C506FitDownloader.formatRideDisplayName(currentKey)}", receivedCount, expectedPackages)
        }
        if (receivedCount % 10 == 0 || receivedCount == expectedPackages) {
            log("FIT progress: $receivedCount / $expectedPackages packets (last idx=${pkt.index})")
        }
        if (receivedCount >= expectedPackages) {
            finishDownload()
        }
        return true
    }

    private fun finishDownload() {
        clearTimeout()
        val out = ByteArrayOutputStream(expectedLength.toInt().coerceAtLeast(0))
        var missing = 0
        for (c in chunks) {
            if (c != null) out.write(c) else missing++
        }
        val bytes = out.toByteArray()
        val key = currentKey
        val expectedLen = expectedLength
        val crc = expectedCrc
        val node = nodeAddress
        chunks = emptyArray()

        if (missing > 0) {
            phase = Phase.IDLE
            sendControl(SrapProtocol.buildFileDoneAck(node, 0x01))
            sendControl(SrapProtocol.buildSyncEnd(node))
            onError("Incomplete download: missing $missing / $expectedPackages packets")
            return
        }

        if (expectedLen > 0 && bytes.size.toLong() != expectedLen) {
            phase = Phase.IDLE
            sendControl(SrapProtocol.buildFileDoneAck(node, 0x01))
            sendControl(SrapProtocol.buildSyncEnd(node))
            onError("Size mismatch: got ${bytes.size} bytes, expected $expectedLen")
            return
        }

        val fitCheck = verifyFitCrc16(bytes)
        if (!fitCheck.valid) {
            phase = Phase.IDLE
            sendControl(SrapProtocol.buildFileDoneAck(node, 0x01))
            sendControl(SrapProtocol.buildSyncEnd(node))
            onError("FIT CRC check failed: ${fitCheck.reason}")
            return
        }

        val srapCcitt = crc16CcittFalse(bytes)
        val srapModbus = crc16Modbus(bytes)
        val srapXmodem = crc16Xmodem(bytes)
        val srapArc = crc16Arc(bytes)
        val srapKermit = crc16Kermit(bytes)
        val srapNote = if (crc != 0) {
            val match = when (crc) {
                srapCcitt -> "MATCH: CCITT-FALSE"
                srapModbus -> "MATCH: MODBUS"
                srapXmodem -> "MATCH: XMODEM"
                srapArc -> "MATCH: ARC"
                srapKermit -> "MATCH: KERMIT"
                else -> "no match (ccitt=0x%04X modbus=0x%04X xmodem=0x%04X arc=0x%04X kermit=0x%04X)".format(
                    srapCcitt, srapModbus, srapXmodem, srapArc, srapKermit
                )
            }
            "device CRC=0x%04X [%s]".format(crc, match)
        } else {
            "device CRC=0x0000"
        }

        sendControl(SrapProtocol.buildFileDoneAck(node, 0x00))
        sendControl(SrapProtocol.buildSyncEnd(node))

        val safeName = normalizeFitName(key)
        val saveGen = transferGen
        phase = Phase.SAVING

        ioExecutor.execute {
            try {
                val (savedPath, savedUri) = saveFitToDownloads(safeName, bytes)
                mainHandler.post {
                    if (saveGen != transferGen) return@post
                    phase = Phase.IDLE
                    log("FIT saved (CRC OK): $savedPath (${bytes.size} bytes; expected=$expectedLen, $srapNote)")
                    onSaved(savedPath, savedUri, bytes.size)
                }
            } catch (e: Exception) {
                mainHandler.post {
                    if (saveGen != transferGen) return@post
                    phase = Phase.IDLE
                    onError("Failed to save FIT file '$safeName': ${e.message}")
                }
            }
        }
    }

    private fun saveFitToDownloads(fileName: String, bytes: ByteArray): Pair<String, android.net.Uri?> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/C506Bridge")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert returned null")
            try {
                resolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw IllegalStateException("Failed to open output stream")
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (e: Exception) {
                try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                throw e
            }
            "Downloads/C506Bridge/$fileName" to uri
        } else {
            val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "C506Bridge")
            dir.mkdirs()
            val file = File(dir, fileName)
            FileOutputStream(file).use { it.write(bytes) }
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            file.absolutePath to uri
        }
    }

    companion object {
        private const val TRANSFER_TIMEOUT_MS = 10_000L

        fun normalizeFitName(key: String): String {
            val rawName = key.ifBlank { "ride_${System.currentTimeMillis()}.fit" }
                .let { if (it.endsWith(".fit", ignoreCase = true)) it else "$it.fit" }
            return File(rawName).name
        }

        fun listDownloadedFileNames(context: Context): Set<String> =
            listDownloadedFiles(context).keys

        fun listDownloadedFiles(context: Context): Map<String, android.net.Uri> {
            val map = linkedMapOf<String, android.net.Uri>()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val projection = arrayOf(
                        MediaStore.Downloads._ID,
                        MediaStore.Downloads.DISPLAY_NAME
                    )
                    val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
                    val args = arrayOf("%C506Bridge%")
                    context.contentResolver.query(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        projection,
                        selection,
                        args,
                        null
                    )?.use { cursor ->
                        val idCol = cursor.getColumnIndex(MediaStore.Downloads._ID)
                        val nameCol = cursor.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME)
                        while (cursor.moveToNext()) {
                            if (idCol >= 0 && nameCol >= 0) {
                                val id = cursor.getLong(idCol)
                                val name = cursor.getString(nameCol) ?: continue
                                val uri = android.content.ContentUris.withAppendedId(
                                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                                    id
                                )
                                map[name] = uri
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            } else {
                val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "C506Bridge")
                dir.listFiles()?.forEach { file ->
                    try {
                        val uri = androidx.core.content.FileProvider.getUriForFile(
                            context,
                            "${context.packageName}.fileprovider",
                            file
                        )
                        map[file.name] = uri
                    } catch (_: Exception) {
                    }
                }
            }
            return map
        }

        private val COMPACT_DATE_REGEX = Regex("(\\d{4})(\\d{2})(\\d{2})[_-]?(\\d{2})(\\d{2})(\\d{2})?")
        private val SEP_DATE_REGEX = Regex("(\\d{4})-(\\d{2})-(\\d{2})[_T\\s-](\\d{2})[:\\-_](\\d{2})(?:[:\\-_](\\d{2}))?")
        private val EPOCH_MILLIS_REGEX = Regex("(?<!\\d)(1[4-9]\\d{11}|2[0-1]\\d{11})(?!\\d)")
        private val EPOCH_SECS_REGEX = Regex("(?<!\\d)(1[4-9]\\d{8}|2[0-1]\\d{8})(?!\\d)")

        private fun formatHumanDate(year: Int, month: Int, day: Int, hour: Int, minute: Int): String {
            val cal = java.util.Calendar.getInstance().apply {
                set(year, month - 1, day, hour, minute, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            return java.text.SimpleDateFormat("MMM d, yyyy • h:mm a", java.util.Locale.getDefault()).format(cal.time)
        }

        private fun formatEpochMillis(epochMs: Long): String =
            java.text.SimpleDateFormat("MMM d, yyyy • h:mm a", java.util.Locale.getDefault())
                .format(java.util.Date(epochMs))

        private fun extractEpochMillis(fileName: String): Long? {
            EPOCH_MILLIS_REGEX.find(fileName)?.value?.toLongOrNull()?.let { return it }
            EPOCH_SECS_REGEX.find(fileName)?.value?.toLongOrNull()?.let { return it * 1000L }
            return null
        }

        fun extractRideSortKey(fileName: String): String {
            SEP_DATE_REGEX.find(fileName)?.let { m ->
                val (y, mo, d, h, mi) = m.destructured
                val s = m.groupValues.getOrNull(6)?.ifEmpty { "00" } ?: "00"
                return "$y$mo$d$h$mi$s"
            }
            COMPACT_DATE_REGEX.find(fileName)?.let { m ->
                val (y, mo, d, h, mi) = m.destructured
                val s = m.groupValues.getOrNull(6)?.ifEmpty { "00" } ?: "00"
                return "$y$mo$d$h$mi$s"
            }
            extractEpochMillis(fileName)?.let { ms ->
                val fmt = java.text.SimpleDateFormat("yyyyMMddHHmmss", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }
                return fmt.format(java.util.Date(ms))
            }
            return fileName
        }

        fun formatRideDisplayName(fileName: String): String {
            val base = fileName.removeSuffix(".fit").removeSuffix(".FIT")
            SEP_DATE_REGEX.find(base)?.let { m ->
                val (y, mo, d, h, mi) = m.destructured
                val moInt = mo.toIntOrNull() ?: 0
                val dInt = d.toIntOrNull() ?: 0
                val hInt = h.toIntOrNull() ?: -1
                val miInt = mi.toIntOrNull() ?: -1
                if (moInt in 1..12 && dInt in 1..31 && hInt in 0..23 && miInt in 0..59) {
                    return formatHumanDate(y.toInt(), moInt, dInt, hInt, miInt)
                }
            }
            COMPACT_DATE_REGEX.find(base)?.let { m ->
                val (y, mo, d, h, mi) = m.destructured
                val moInt = mo.toIntOrNull() ?: 0
                val dInt = d.toIntOrNull() ?: 0
                val hInt = h.toIntOrNull() ?: -1
                val miInt = mi.toIntOrNull() ?: -1
                if (moInt in 1..12 && dInt in 1..31 && hInt in 0..23 && miInt in 0..59) {
                    return formatHumanDate(y.toInt(), moInt, dInt, hInt, miInt)
                }
            }
            extractEpochMillis(base)?.let { ms ->
                return formatEpochMillis(ms)
            }
            return fileName
        }

        fun sortRidesNewestFirst(fileNames: List<String>): List<String> =
            fileNames.sortedByDescending { extractRideSortKey(it) }

        data class FitCrcResult(val valid: Boolean, val reason: String = "OK")

        private val FIT_CRC_TABLE = intArrayOf(
            0x0000, 0xCC01, 0xD801, 0x1400, 0xF001, 0x3C00, 0x2800, 0xE401,
            0xA001, 0x6C00, 0x7800, 0xB401, 0x5000, 0x9C01, 0x8801, 0x4400
        )

        /**
         * Standard ANT+/Garmin FIT CRC-16 over bytes[start until endExclusive].
         */
        fun fitCrc16(bytes: ByteArray, start: Int = 0, endExclusive: Int = bytes.size): Int {
            var crc = 0
            for (i in start until endExclusive) {
                val b = bytes[i].toInt() and 0xFF
                var tmp = FIT_CRC_TABLE[crc and 0x0F]
                crc = (crc ushr 4) and 0x0FFF
                crc = crc xor tmp xor FIT_CRC_TABLE[b and 0x0F]

                tmp = FIT_CRC_TABLE[crc and 0x0F]
                crc = (crc ushr 4) and 0x0FFF
                crc = crc xor tmp xor FIT_CRC_TABLE[(b ushr 4) and 0x0F]
            }
            return crc and 0xFFFF
        }

        /**
         * Verifies a .fit file's header magic, optional 14-byte header CRC-16, and trailing 2-byte file CRC-16.
         */
        fun verifyFitCrc16(bytes: ByteArray): FitCrcResult {
            if (bytes.size < 14) {
                return FitCrcResult(false, "file too short (${bytes.size} bytes)")
            }
            val headerSize = bytes[0].toInt() and 0xFF
            if (headerSize != 12 && headerSize != 14) {
                return FitCrcResult(false, "invalid header size ($headerSize)")
            }
            if (bytes.size < headerSize + 2) {
                return FitCrcResult(false, "truncated FIT file (${bytes.size} bytes)")
            }
            val magic = String(bytes, 8, 4, Charsets.US_ASCII)
            if (magic != ".FIT") {
                return FitCrcResult(false, "missing .FIT magic header (got '$magic')")
            }
            if (headerSize == 14) {
                val storedHeaderCrc = (bytes[12].toInt() and 0xFF) or ((bytes[13].toInt() and 0xFF) shl 8)
                // Some encoders leave the 14-byte header CRC as 0x0000; only fail when non-zero and mismatched
                if (storedHeaderCrc != 0) {
                    val computedHeaderCrc = fitCrc16(bytes, 0, 12)
                    if (computedHeaderCrc != storedHeaderCrc) {
                        return FitCrcResult(
                            false,
                            "header CRC mismatch (got 0x%04X, expected 0x%04X)".format(computedHeaderCrc, storedHeaderCrc)
                        )
                    }
                }
            }
            val crcOffset = bytes.size - 2
            val storedFileCrc = (bytes[crcOffset].toInt() and 0xFF) or ((bytes[crcOffset + 1].toInt() and 0xFF) shl 8)
            val computedFileCrc = fitCrc16(bytes, 0, crcOffset)
            if (computedFileCrc != storedFileCrc) {
                return FitCrcResult(
                    false,
                    "file CRC mismatch (got 0x%04X, expected 0x%04X)".format(computedFileCrc, storedFileCrc)
                )
            }
            return FitCrcResult(true)
        }

        fun crc16CcittFalse(data: ByteArray): Int {
            var crc = 0xFFFF
            for (b in data) {
                crc = crc xor ((b.toInt() and 0xFF) shl 8)
                repeat(8) {
                    crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x1021) and 0xFFFF else (crc shl 1) and 0xFFFF
                }
            }
            return crc and 0xFFFF
        }

        fun crc16Modbus(data: ByteArray): Int {
            var crc = 0xFFFF
            for (b in data) {
                crc = crc xor (b.toInt() and 0xFF)
                repeat(8) {
                    crc = if ((crc and 0x0001) != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
                }
            }
            return crc and 0xFFFF
        }

        fun crc16Xmodem(data: ByteArray): Int {
            var crc = 0x0000
            for (b in data) {
                crc = crc xor ((b.toInt() and 0xFF) shl 8)
                repeat(8) {
                    crc = if ((crc and 0x8000) != 0) ((crc shl 1) xor 0x1021) and 0xFFFF else (crc shl 1) and 0xFFFF
                }
            }
            return crc and 0xFFFF
        }

        fun crc16Arc(data: ByteArray): Int {
            var crc = 0x0000
            for (b in data) {
                crc = crc xor (b.toInt() and 0xFF)
                repeat(8) {
                    crc = if ((crc and 0x0001) != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
                }
            }
            return crc and 0xFFFF
        }

        fun crc16Kermit(data: ByteArray): Int {
            var crc = 0x0000
            for (b in data) {
                crc = crc xor (b.toInt() and 0xFF)
                repeat(8) {
                    crc = if ((crc and 0x0001) != 0) (crc ushr 1) xor 0x8408 else crc ushr 1
                }
            }
            return crc and 0xFFFF
        }
    }
}
