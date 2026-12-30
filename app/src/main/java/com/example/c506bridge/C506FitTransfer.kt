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
import java.io.IOException
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors

/**
 * State machine for downloading recorded .fit ride files from the Magene C506
 * over SRAP (CC05 control + CC06 bulk data).
 * All state mutations run on mainHandler; disk I/O runs on a background executor.
 */
class C506FitDownloader(
    private val context: Context?,
    private val log: (String) -> Unit,
    private val sendControl: (ByteArray) -> Boolean,
    private val onProgress: (label: String, current: Int, total: Int) -> Unit = { _, _, _ -> },
    private val onSaved: (path: String, uri: android.net.Uri?, sizeBytes: Int) -> Unit,
    private val onError: (String) -> Unit,
    private val postMain: (() -> Unit) -> Unit = { block -> defaultMainHandler.post(block) },
    private val postDelayed: (Runnable, Long) -> Unit = { r, ms -> defaultMainHandler.postDelayed(r, ms) },
    private val cancelDelayed: (Runnable) -> Unit = { r -> defaultMainHandler.removeCallbacks(r) },
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val runIo: (() -> Unit) -> Unit = { block -> defaultIoExecutor.execute(block) }
) {
    private enum class Phase { IDLE, AWAIT_LIST, AWAIT_INFO, RECEIVING, SAVING }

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
    private var receivedBytes: Long = 0L
    private var timeoutRunnable: Runnable? = null

    val isBusy: Boolean get() = phase != Phase.IDLE
    val isSaving: Boolean get() = phase == Phase.SAVING
    val isListing: Boolean get() = phase == Phase.AWAIT_LIST
    val isBleTransferActive: Boolean get() = phase == Phase.AWAIT_INFO || phase == Phase.RECEIVING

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
        postDelayed(r, timeoutMs)
    }

    private fun clearTimeout() {
        timeoutRunnable?.let { cancelDelayed(it) }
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
            listCallback = null
            listFramesByIndex.clear()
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
        receivedBytes = 0L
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
        receivedCount = 0
        receivedBytes = 0L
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
        if (info.errorCode != 0 || info.fileLength <= 0 || info.fileLength > MAX_FIT_FILE_BYTES || info.totalPackages <= 0) {
            clearTimeout()
            log("FILE_INFO rejected: err=${info.errorCode} len=${info.fileLength} pkgs=${info.totalPackages}")
            sendControl(SrapProtocol.buildFileDoneAck(nodeAddress, 0x01))
            sendControl(SrapProtocol.buildSyncEnd(nodeAddress))
            phase = Phase.IDLE
            val msg = if (info.fileLength > MAX_FIT_FILE_BYTES) {
                "FIT file too large (${info.fileLength} bytes exceeds ${MAX_FIT_FILE_BYTES / (1024 * 1024)} MB cap)"
            } else {
                "FileInfo error (code=${info.errorCode}, len=${info.fileLength}, pkgs=${info.totalPackages})"
            }
            onError(msg)
            return true
        }
        expectedLength = info.fileLength
        expectedPackages = info.totalPackages
        expectedCrc = info.crc
        chunks = arrayOfNulls(expectedPackages)
        receivedCount = 0
        receivedBytes = 0L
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
        if (chunks[idx0] == null) {
            val nextBytes = receivedBytes + pkt.payload.size.toLong()
            if (nextBytes > expectedLength || nextBytes > MAX_FIT_FILE_BYTES) {
                clearTimeout()
                val node = nodeAddress
                phase = Phase.IDLE
                chunks = emptyArray()
                receivedCount = 0
                receivedBytes = 0L
                sendControl(SrapProtocol.buildFileDoneAck(node, 0x01))
                sendControl(SrapProtocol.buildSyncEnd(node))
                onError("FIT file exceeded expected size ($nextBytes > $expectedLength bytes)")
                return true
            }
            chunks[idx0] = pkt.payload
            receivedCount++
            receivedBytes = nextBytes
        }
        armTimeout()
        val now = nowMs()
        if (receivedCount == 1 || receivedCount >= expectedPackages || (now - lastProgressEmitMs) >= 100L) {
            lastProgressEmitMs = now
            val display = context?.let { formatRideDisplayName(it, currentKey) } ?: formatRideDisplayName(currentKey)
            onProgress("Downloading $display", receivedCount, expectedPackages)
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
        val safeCap = expectedLength.coerceIn(0L, MAX_FIT_FILE_BYTES).toInt()
        val out = ByteArrayOutputStream(safeCap)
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
        receivedCount = 0
        receivedBytes = 0L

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

        val srapXmodem = crc16Xmodem(bytes)
        if (crc != 0 && srapXmodem != crc) {
            phase = Phase.IDLE
            sendControl(SrapProtocol.buildFileDoneAck(node, 0x01))
            sendControl(SrapProtocol.buildSyncEnd(node))
            onError("SRAP CRC-16/XMODEM mismatch: got 0x%04X, expected 0x%04X".format(srapXmodem, crc))
            return
        }
        val srapNote = if (crc != 0) {
            "CRC-16/XMODEM=0x%04X OK".format(srapXmodem)
        } else {
            "device CRC=0x0000"
        }

        sendControl(SrapProtocol.buildFileDoneAck(node, 0x00))
        sendControl(SrapProtocol.buildSyncEnd(node))

        val safeName = normalizeFitName(key)
        val saveGen = transferGen
        phase = Phase.SAVING

        runIo {
            try {
                val (savedPath, savedUri) = saveFitToDownloads(safeName, bytes)
                postMain {
                    if (saveGen != transferGen) return@postMain
                    phase = Phase.IDLE
                    log("FIT saved (CRC OK): $savedPath (${bytes.size} bytes; expected=$expectedLen, $srapNote)")
                    onSaved(savedPath, savedUri, bytes.size)
                }
            } catch (e: Exception) {
                postMain {
                    if (saveGen != transferGen) return@postMain
                    phase = Phase.IDLE
                    onError("Failed to save FIT file '$safeName': ${e.message}")
                }
            }
        }
    }

    private fun saveFitToDownloads(fileName: String, bytes: ByteArray): Pair<String, android.net.Uri?> {
        val ctx = context ?: throw IllegalStateException("Storage context unavailable")
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = ctx.contentResolver
            val relPath = "${Environment.DIRECTORY_DOWNLOADS}/C506Bridge"
            val relPathSlash = "$relPath/"
            // Remove any prior app-owned copy with the same name so MediaStore doesn't create "ride (1).fit"
            try {
                resolver.delete(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} IN (?, ?)",
                    arrayOf(fileName, relPathSlash, relPath)
                )
            } catch (_: Exception) {
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Downloads.RELATIVE_PATH, relPath)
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
            val actualName = try {
                resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            } catch (_: Exception) {
                null
            } ?: fileName
            "Downloads/C506Bridge/$actualName" to uri
        } else {
            val extDownloads = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: throw IOException("External storage unavailable")
            val dir = File(extDownloads, "C506Bridge")
            if (!dir.exists() && !dir.mkdirs()) {
                throw IOException("Failed to create downloads directory")
            }
            val target = File(dir, fileName)
            val canonDir = dir.canonicalFile
            if (target.canonicalFile.parentFile != canonDir) {
                throw IOException("Invalid output path")
            }
            val tmp = File(dir, "$fileName.tmp")
            if (tmp.canonicalFile.parentFile != canonDir) {
                throw IOException("Invalid temporary output path")
            }
            try {
                FileOutputStream(tmp).use { it.write(bytes) }
                if (!tmp.renameTo(target)) {
                    if (target.exists() && !target.delete()) {
                        throw IOException("Failed to replace existing file")
                    }
                    if (!tmp.renameTo(target)) {
                        throw IOException("Failed to finalize downloaded file")
                    }
                }
            } catch (e: Exception) {
                tmp.delete()
                throw e
            }
            val uri = androidx.core.content.FileProvider.getUriForFile(
                ctx,
                "${ctx.packageName}.fileprovider",
                target
            )
            target.absolutePath to uri
        }
    }

    companion object {
        private const val TRANSFER_TIMEOUT_MS = 10_000L
        const val MAX_FIT_FILE_BYTES = 25L * 1024L * 1024L
        private const val MAX_FIT_STEM_LENGTH = 116
        private val defaultMainHandler by lazy { Handler(Looper.getMainLooper()) }
        private val defaultIoExecutor by lazy {
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "c506-fit-io").apply { isDaemon = true }
            }
        }

        private val CONTROL_OR_BIDI_REGEX = Regex("[\\u0000-\\u001F\\u007F\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]")
        private val UNSAFE_FILENAME_CHAR_REGEX = Regex("[^A-Za-z0-9._-]")

        fun normalizeFitName(key: String): String {
            val cleanedKey = key
                .replace('\\', '/')
                .substringAfterLast('/')
                .replace(CONTROL_OR_BIDI_REGEX, "")
            val withoutExt = if (cleanedKey.endsWith(".fit", ignoreCase = true)) {
                cleanedKey.dropLast(4)
            } else {
                cleanedKey
            }
            val sanitizedStem = withoutExt
                .replace(UNSAFE_FILENAME_CHAR_REGEX, "_")
                .trimStart('.', ' ')
                .trimEnd('.', ' ')
                .take(MAX_FIT_STEM_LENGTH)
                .trimEnd('.', ' ')
            val hasAlnum = sanitizedStem.any { it.isLetterOrDigit() }
            val stem = if (hasAlnum) sanitizedStem else "ride_${System.currentTimeMillis()}"
            return "$stem.fit"
        }

        fun listDownloadedFileNames(context: Context): Set<String> =
            listDownloadedFiles(context).keys

        fun listDownloadedFiles(context: Context): Map<String, android.net.Uri> {
            val map = linkedMapOf<String, android.net.Uri>()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val relPath = "${Environment.DIRECTORY_DOWNLOADS}/C506Bridge"
                    val projection = arrayOf(
                        MediaStore.Downloads._ID,
                        MediaStore.Downloads.DISPLAY_NAME
                    )
                    val selection = "${MediaStore.Downloads.RELATIVE_PATH} IN (?, ?)"
                    val args = arrayOf("$relPath/", relPath)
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
                                if (!name.endsWith(".fit", ignoreCase = true)) continue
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
                val extDownloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return emptyMap()
                val dir = File(extDownloads, "C506Bridge")
                dir.listFiles()?.forEach { file ->
                    if (!file.isFile || !file.name.endsWith(".fit", ignoreCase = true)) return@forEach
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

        private val SEP_DATE_REGEX = Regex("(?<!\\d)(19\\d{2}|20\\d{2}|21\\d{2})-(\\d{2})-(\\d{2})[_T\\s-](\\d{2})[:\\-_](\\d{2})(?:[:\\-_](\\d{2}))?(?!\\d)")
        private val EPOCH_MILLIS_REGEX = Regex("(?<!\\d)(1[4-9]\\d{11}|2[0-1]\\d{11})(?!\\d)")
        private val COMPACT_DATE_REGEX = Regex("(?<!\\d)(19\\d{2}|20\\d{2}|21\\d{2})(\\d{2})(\\d{2})[_-]?(\\d{2})(\\d{2})(\\d{2})?(?!\\d)")
        private val EPOCH_SECS_REGEX = Regex("(?<!\\d)(1[4-9]\\d{8}|2[0-1]\\d{8})(?!\\d)")

        private fun parseLocalDateMillis(
            yearStr: String,
            monthStr: String,
            dayStr: String,
            hourStr: String,
            minuteStr: String,
            secondStr: String?,
            zoneId: ZoneId
        ): Long? {
            return try {
                val dt = LocalDateTime.of(
                    yearStr.toInt(),
                    monthStr.toInt(),
                    dayStr.toInt(),
                    hourStr.toInt(),
                    minuteStr.toInt(),
                    secondStr?.ifEmpty { "0" }?.toInt() ?: 0
                )
                dt.atZone(zoneId).toInstant().toEpochMilli()
            } catch (_: DateTimeException) {
                null
            } catch (_: NumberFormatException) {
                null
            }
        }

        fun extractRideTimestampMillis(
            fileName: String,
            zoneId: ZoneId = ZoneId.systemDefault()
        ): Long? {
            val base = fileName.removeSuffix(".fit").removeSuffix(".FIT")
            SEP_DATE_REGEX.find(base)?.let { m ->
                val (y, mo, d, h, mi) = m.destructured
                parseLocalDateMillis(y, mo, d, h, mi, m.groupValues.getOrNull(6), zoneId)?.let { return it }
            }
            // Check 13-digit epoch millis before compact YYYYMMDDHHMM dates so values like 1762011214300 aren't misread as 1762.
            EPOCH_MILLIS_REGEX.find(base)?.value?.toLongOrNull()?.let { return it }
            COMPACT_DATE_REGEX.find(base)?.let { m ->
                val (y, mo, d, h, mi) = m.destructured
                parseLocalDateMillis(y, mo, d, h, mi, m.groupValues.getOrNull(6), zoneId)?.let { return it }
            }
            EPOCH_SECS_REGEX.find(base)?.value?.toLongOrNull()?.let { return it * 1000L }
            return null
        }

        fun extractRideSortKey(
            fileName: String,
            zoneId: ZoneId = ZoneId.systemDefault()
        ): String {
            extractRideTimestampMillis(fileName, zoneId)?.let { ms ->
                return "1_%016d".format(Locale.US, ms)
            }
            return "0_$fileName"
        }

        fun formatRideDisplayName(
            context: Context,
            fileName: String
        ): String = formatRideDisplayName(
            fileName = fileName,
            is24Hour = android.text.format.DateFormat.is24HourFormat(context)
        )

        fun formatRideDisplayName(
            fileName: String,
            is24Hour: Boolean = false,
            locale: Locale = Locale.getDefault(),
            zoneId: ZoneId = ZoneId.systemDefault()
        ): String {
            val ms = extractRideTimestampMillis(fileName, zoneId) ?: return fileName
            val pattern = if (is24Hour) "MMM d, yyyy • HH:mm" else "MMM d, yyyy • h:mm a"
            val fmt = DateTimeFormatter.ofPattern(pattern, locale)
            return Instant.ofEpochMilli(ms).atZone(zoneId).format(fmt)
        }

        fun sortRidesNewestFirst(
            fileNames: List<String>,
            zoneId: ZoneId = ZoneId.systemDefault()
        ): List<String> =
            fileNames.sortedWith(
                compareByDescending<String> { extractRideTimestampMillis(it, zoneId) ?: Long.MIN_VALUE }
                    .thenByDescending { it }
            )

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

        /** CRC-16/XMODEM (poly 0x1021, init 0x0000, no reflect, xorout 0x0000) — matches C506 SRAP FileInfo CRC. */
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
    }
}
