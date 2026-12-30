package com.example.c506bridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.TimeZone
import java.util.UUID

/**
 * Pure Kotlin codec for Magene / Onelap SRAP (Smart Riding Accessory Protocol)
 * extracted from OnelapFit v1.9.4 (com.onelap.fitness, versionCode=66).
 *
 * All multi-byte integers are little-endian.
 */
object SrapProtocol {

    // GATT UUIDs
    val SERVICE_UUID: UUID = UUID.fromString("8CE5CC01-0A4D-11E9-AB14-D663BD873D93")
    val CC05_CONTROL_UUID: UUID = UUID.fromString("8CE5CC05-0A4D-11E9-AB14-D663BD873D93")
    val CC06_BULK_UUID: UUID = UUID.fromString("8CE5CC06-0A4D-11E9-AB14-D663BD873D93")
    val CC07_RELAY_UUID: UUID = UUID.fromString("8CE5CC07-0A4D-11E9-AB14-D663BD873D93")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

    // Function codes (byte[1])
    const val FN_HOLD: Byte = 0xF0.toByte()
    const val FN_READ: Byte = 0xF1.toByte()
    const val FN_WRITE: Byte = 0xF2.toByte()
    const val FN_DELETE: Byte = 0xF3.toByte()
    const val FN_NOTIFY: Byte = 0xF4.toByte()
    const val FN_RESPONSE: Byte = 0xF5.toByte()

    // Resource types (byte[2])
    const val RES_SYSTEM: Byte = 0x01
    const val RES_CONTROL: Byte = 0x10
    const val RES_FEC: Byte = 0x11
    const val RES_SHFT: Byte = 0x22
    const val RES_LGT: Byte = 0x23
    const val RES_RDR: Byte = 0x28

    // Page IDs (byte[3])
    const val PAGE_NODE_BASIC_INFO: Byte = 0x01
    const val PAGE_FILE_TRANSFORM_CONTROL: Byte = 0x24
    const val PAGE_COMMON_FILE_INFO: Byte = 0x25
    const val PAGE_COMMON_FILE: Byte = 0x26
    const val PAGE_FILE_LIST_GET: Byte = 0x42
    const val PAGE_FILES_VERSION: Byte = 0x43
    const val PAGE_NOTIFICATION: Byte = 0x44
    const val PAGE_E1: Byte = 0xE1.toByte()
    const val PAGE_DEVICE_STATUS: Byte = 0xF0.toByte()

    // File types (ConstFileType)
    const val FILE_TYPE_FIT: Byte = 4
    const val FILE_TYPE_OFFLINE_AGNSS: Byte = 8
    const val FILE_TYPE_PREPARE_UPLOAD_FIT: Byte = 9

    // Notification types & origins
    const val NOTIFY_TYPE_PHONE: Byte = 1
    const val NOTIFY_TYPE_MESSAGE: Byte = 2

    const val ORIGIN_SMS: Byte = 1
    const val ORIGIN_QQ: Byte = 2
    const val ORIGIN_WECHAT: Byte = 3
    const val ORIGIN_OTHER: Byte = 4
    const val ORIGIN_SKYPE: Byte = 5
    const val ORIGIN_WHATSAPP: Byte = 6
    const val ORIGIN_EMAIL: Byte = 7
    const val ORIGIN_LINE: Byte = 8

    const val PHONE_STATE_INCOMING: Byte = 1
    const val PHONE_STATE_HANGUP: Byte = 2

    // File transfer control
    const val TRANSFORM_START: Byte = 1
    const val TRANSFORM_COMPLETE: Byte = 2

    data class NodeBasicInfo(
        val primaryNodeAddress: Byte,
        val isBoot: Boolean,
        val nodeId: Int,
        val manufacturer: Int,
        val hardwareVersion: Int,
        val firmwareMajor: Int,
        val firmwareMinor: Int
    ) {
        val firmwareVersion: String
            get() = String.format(java.util.Locale.US, "%.3f", (firmwareMajor * 100.0 + firmwareMinor) / 1000.0)
    }

    data class FileInfoResponse(
        val fileType: Int,
        val responseType: Int,
        val direction: Int,
        val sendPackageNumber: Int,
        val errorCode: Int,
        val fileLength: Long,
        val totalPackages: Int,
        val crc: Int,
        val fileName: String
    )

    data class FilePacket(
        val index: Int,
        val dataLength: Int,
        val payload: ByteArray
    )

    private fun header(nodeAddress: Byte, fn: Byte, res: Byte, page: Byte): ByteArray =
        byteArrayOf((nodeAddress.toInt() or 0x80).toByte(), fn, res, page)

    /** Step 1 handshake: read PAGE_ID_1_NODE_BASIC_INFO to discover primaryNodeAddress. */
    fun buildReadNodeBasicInfo(initialNodeAddress: Byte = 0): ByteArray {
        val buf = ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(header(initialNodeAddress, FN_READ, RES_SYSTEM, PAGE_NODE_BASIC_INFO))
        buf.put(ByteArray(9))
        return buf.array()
    }

    fun parseNodeBasicInfo(packet: ByteArray): NodeBasicInfo? {
        if (packet.size < 13) return null
        if (packet[2] != RES_SYSTEM || packet[3] != PAGE_NODE_BASIC_INFO) return null
        val buf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val rawAddr = buf.get(4).toInt() and 0xFF
        val isBoot = (rawAddr and 0x80) != 0
        val primaryAddr = (rawAddr and 0x7F).toByte()
        val nodeId = buf.getShort(5).toInt() and 0xFFFF
        val manufacturer = buf.getShort(7).toInt() and 0xFFFF
        val hw = buf.get(10).toInt() and 0xFF
        val fwMinor = buf.get(11).toInt() and 0xFF
        val fwMajor = buf.get(12).toInt() and 0xFF
        return NodeBasicInfo(primaryAddr, isBoot, nodeId, manufacturer, hw, fwMajor, fwMinor)
    }

    /** App notification or SMS packet sent on CC05 (PAGE_ID_44_NOTIFICATION). */
    fun buildNotification(
        nodeAddress: Byte,
        mtu: Int,
        origin: Byte,
        title: String,
        message: String,
        maxTitleCap: Int = 40,
        sanitize: Boolean = true
    ): ByteArray {
        val cleanTitle = if (sanitize) sanitizeForDevice(title) else title
        val cleanMsg = if (sanitize) sanitizeForDevice(message) else message
        val totalBudget = (mtu - 11).coerceAtLeast(0)
        val reservedForMsg = if (cleanMsg.isNotEmpty()) minOf(totalBudget, 12) else 0
        val maxTitleBytes = (totalBudget - reservedForMsg).coerceIn(0, maxTitleCap.coerceIn(0, 255))
        val titleBytes = truncateUtf8(cleanTitle, maxTitleBytes, addEllipsis = true)
        val maxMsgBytes = (totalBudget - titleBytes.size).coerceIn(0, 255)
        val msgBytes = truncateUtf8(cleanMsg, maxMsgBytes, addEllipsis = true)
        val hdr = header(nodeAddress, FN_WRITE, RES_SYSTEM, PAGE_NOTIFICATION)
        val buf = ByteBuffer.allocate(hdr.size + 4 + titleBytes.size + msgBytes.size)
        buf.put(hdr)
        buf.put(NOTIFY_TYPE_MESSAGE)
        buf.put(origin)
        buf.put(titleBytes.size.toByte())
        buf.put(titleBytes)
        buf.put(msgBytes.size.toByte())
        buf.put(msgBytes)
        return buf.array()
    }

    fun buildPhoneIncoming(nodeAddress: Byte, caller: String, mtu: Int = 247): ByteArray {
        val maxCallerBytes = (mtu - 3 - 7).coerceIn(0, 48)
        val callerBytes = truncateUtf8(sanitizeForDevice(caller), maxCallerBytes, addEllipsis = true)
        val hdr = header(nodeAddress, FN_WRITE, RES_SYSTEM, PAGE_NOTIFICATION)
        val buf = ByteBuffer.allocate(hdr.size + 3 + callerBytes.size)
        buf.put(hdr)
        buf.put(NOTIFY_TYPE_PHONE)
        buf.put(PHONE_STATE_INCOMING)
        buf.put(callerBytes.size.toByte())
        buf.put(callerBytes)
        return buf.array()
    }

    fun buildPhoneHangup(nodeAddress: Byte): ByteArray {
        val hdr = header(nodeAddress, FN_WRITE, RES_SYSTEM, PAGE_NOTIFICATION)
        return hdr + byteArrayOf(NOTIFY_TYPE_PHONE, PHONE_STATE_HANGUP, 0)
    }

    /** Write Unix timestamp (seconds) to C506. */
    fun buildWriteTimestamp(nodeAddress: Byte, epochSeconds: Long = System.currentTimeMillis() / 1000L): ByteArray {
        val buf = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(header(nodeAddress, FN_WRITE, RES_CONTROL, PAGE_E1))
        buf.put(4.toByte()) // sub-index 4 = timestamp
        buf.putInt(epochSeconds.toInt())
        buf.put(0xFF.toByte()) // ScanSettings.PHY_LE_ALL_SUPPORTED (255)
        buf.put(0xFF.toByte())
        return buf.array()
    }

    /** Write timezone offset matching TimeUtil.getCurrentTimeZoneOffsetAbove12():
     *  positive/zero offsets in seconds; negative offsets as abs(seconds) + 54000. */
    fun buildWriteTimeZone(nodeAddress: Byte): ByteArray {
        val offsetSeconds = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000
        val encoded = if (offsetSeconds < 0) kotlin.math.abs(offsetSeconds) + 54_000 else offsetSeconds
        val buf = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(header(nodeAddress, FN_WRITE, RES_CONTROL, PAGE_E1))
        buf.put(5.toByte()) // sub-index 5 = timezone
        buf.putInt(encoded)
        buf.put(0xFF.toByte()) // ScanSettings.PHY_LE_ALL_SUPPORTED (255)
        buf.put(0xFF.toByte())
        return buf.array()
    }

    fun buildSyncStart(nodeAddress: Byte): ByteArray {
        val buf = ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(header(nodeAddress, FN_WRITE, RES_CONTROL, PAGE_E1))
        buf.put(6.toByte()) // sub-index 6 = sync control
        buf.putInt(0) // 0 = start
        buf.putShort(0)
        return buf.array()
    }

    fun buildSyncEnd(nodeAddress: Byte): ByteArray {
        val buf = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(header(nodeAddress, FN_WRITE, RES_CONTROL, PAGE_E1))
        buf.put(6.toByte()) // sub-index 6 = sync control
        buf.putInt(1) // 1 = end
        return buf.array()
    }

    /** Request list of files by type (4 = FIT, 9 = PREPARE_UPLOAD_FIT). */
    fun buildReadFileList(nodeAddress: Byte, fileType: Byte): ByteArray =
        header(nodeAddress, FN_READ, RES_SYSTEM, PAGE_FILE_LIST_GET) + byteArrayOf(fileType)

    /** Start or complete a file transfer session (PAGE_ID_24_FILE_TRANSFORM_CONTROL). */
    fun buildTransformControl(
        nodeAddress: Byte,
        control: Byte,
        fileNames: List<String>,
        spuVersion: Int = 0,
        totalFiles: Int = fileNames.size,
        currentPos: Int = 0
    ): ByteArray {
        val encodedNames = fileNames.map { it.toByteArray(StandardCharsets.UTF_8) }
        val namesSize = encodedNames.sumOf { it.size + 1 }
        val buf = ByteBuffer.allocate(4 + 17 + namesSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(header(nodeAddress, FN_WRITE, RES_SYSTEM, PAGE_FILE_TRANSFORM_CONTROL))
        buf.put(control)
        buf.put(ByteArray(4))
        buf.put(totalFiles.toByte())
        buf.put(currentPos.toByte())
        buf.putInt(spuVersion)
        buf.put(ByteArray(6))
        for (nameBytes in encodedNames) {
            buf.put(nameBytes)
            buf.put(0.toByte())
        }
        return buf.array()
    }

    /** Request metadata for a ride (.fit) file before downloading packets on CC06. */
    fun buildReadFileInfo(nodeAddress: Byte, fileType: Byte, keyBytes: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(4 + 19 + keyBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(header(nodeAddress, FN_READ, RES_SYSTEM, PAGE_COMMON_FILE_INFO))
        buf.put(fileType)
        buf.put(0x10.toByte()) // transformType = read
        buf.put(10.toByte())   // TRANSPORT_PACKET_NUMBER window size
        buf.put(ByteArray(4))
        buf.putInt(0)          // fileSize
        buf.putShort(0)        // packageNumber
        buf.putShort(0)        // crc
        buf.put(ByteArray(4))
        buf.put(keyBytes)
        return buf.array()
    }

    /** Announce file metadata before uploading (e.g., fileType = 8 for Allystar AGNSS). */
    fun buildWriteFileInfo(
        nodeAddress: Byte,
        fileType: Byte,
        fileSize: Long,
        packageNumber: Int,
        crc: Int,
        fileName: String
    ): ByteArray {
        val nameBytes = fileName.toByteArray(StandardCharsets.UTF_8)
        val buf = ByteBuffer.allocate(4 + 19 + nameBytes.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(header(nodeAddress, FN_WRITE, RES_SYSTEM, PAGE_COMMON_FILE_INFO))
        buf.put(fileType)
        buf.put(0x00.toByte()) // TRANSFORM_WRITE
        buf.put(ByteArray(5))
        buf.putInt(fileSize.toInt())
        buf.putShort(packageNumber.toShort())
        buf.putShort(crc.toShort())
        buf.put(ByteArray(4))
        buf.put(nameBytes)
        return buf.array()
    }

    /** Bulk file chunk sent on CC06 when uploading (e.g., AGNSS ephemeris). */
    fun buildFilePacketData(nodeAddress: Byte, index: Int, chunk: ByteArray): ByteArray {
        val buf = ByteBuffer.allocate(8 + chunk.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(header(nodeAddress, FN_WRITE, RES_SYSTEM, PAGE_COMMON_FILE))
        buf.putShort(index.toShort())
        buf.putShort(chunk.size.toShort())
        buf.put(chunk)
        return buf.array()
    }

    data class FileListFrame(
        val functionCode: Byte,
        val fileType: Int,
        val totalFiles: Int,
        val totalFrames: Int,
        val frameIndex: Int, // 1-based
        val fileNames: List<String>
    )

    /** Parse PAGE_ID_42_FILE_LIST_GET (0x42) response frame. */
    fun parseFileListFrame(packet: ByteArray): FileListFrame? {
        if (packet.size < 9) return null
        if (packet[2] != RES_SYSTEM || packet[3] != PAGE_FILE_LIST_GET) return null
        val fn = packet[1]
        val buf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val fileType = buf.get(4).toInt() and 0xFF
        val totalFiles = buf.getShort(5).toInt() and 0xFFFF
        val totalFrames = buf.get(7).toInt() and 0xFF
        val frameIndex = buf.get(8).toInt() and 0xFF

        val names = mutableListOf<String>()
        var i = 9
        while (i < packet.size) {
            val start = i
            while (i < packet.size && packet[i] != 0.toByte()) i++
            if (i > start) {
                names.add(String(packet, start, i - start, StandardCharsets.UTF_8))
            }
            i++ // skip trailing 0x00
        }
        return FileListFrame(fn, fileType, totalFiles, totalFrames, frameIndex, names)
    }

    /** Per-file / window ACK sent on CC05 (func=0xF2, page=0x26, index=0, status: 0=OK, 1=fail, 0x20=cancel). */
    fun buildFileDoneAck(nodeAddress: Byte, status: Byte = 0): ByteArray {
        val buf = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(header(nodeAddress, FN_WRITE, RES_SYSTEM, PAGE_COMMON_FILE))
        buf.putShort(0) // index = 0
        buf.putShort(1) // data.length = 1
        buf.put(status)
        return buf.array()
    }

    fun parseFileInfoResponse(packet: ByteArray): FileInfoResponse? {
        if (packet.size < 19) return null
        if (packet[2] != RES_SYSTEM || packet[3] != PAGE_COMMON_FILE_INFO) return null
        val buf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val fileType = buf.get(4).toInt() and 0xFF
        val txByte = buf.get(5).toInt() and 0xFF
        val sendPkgNum = buf.get(6).toInt() and 0xFF
        val errCode = buf.get(7).toInt() and 0xFF
        val fileLen = buf.getInt(11).toLong() and 0xFFFFFFFFL
        val pkgAll = buf.getShort(15).toInt() and 0xFFFF
        val crc = buf.getShort(17).toInt() and 0xFFFF
        val nameLen = (packet.size - 19).coerceAtMost(64).coerceAtLeast(0)
        val fileName = if (nameLen > 0) String(packet, 19, nameLen, StandardCharsets.UTF_8).trimEnd('\u0000') else ""
        return FileInfoResponse(fileType, txByte and 0x0F, txByte and 0xF0, sendPkgNum, errCode, fileLen, pkgAll, crc, fileName)
    }

    fun parseFilePacket(packet: ByteArray): FilePacket? {
        if (packet.size < 8) return null
        if (packet[2] != RES_SYSTEM || packet[3] != PAGE_COMMON_FILE) return null
        val buf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val index = buf.getShort(4).toInt() and 0xFFFF // 1-based on wire
        val len = buf.getShort(6).toInt() and 0xFFFF
        val avail = (packet.size - 8).coerceAtMost(len).coerceAtLeast(0)
        val payload = packet.copyOfRange(8, 8 + avail)
        return FilePacket(index, len, payload)
    }

    fun originForPackage(packageName: String): Byte = when (packageName) {
        "com.tencent.mm" -> ORIGIN_WECHAT
        "com.tencent.mobileqq" -> ORIGIN_QQ
        "com.skype.raider" -> ORIGIN_SKYPE
        "com.whatsapp" -> ORIGIN_WHATSAPP
        "com.google.android.gm",
        "com.microsoft.office.outlook",
        "com.yahoo.mobile.client.android.mail" -> ORIGIN_EMAIL
        "jp.naver.line.android" -> ORIGIN_LINE
        else -> if (packageName.contains("sms", ignoreCase = true) ||
            packageName.contains("messaging", ignoreCase = true)
        ) ORIGIN_SMS else ORIGIN_OTHER
    }

    fun originLabel(origin: Byte): String = when (origin) {
        ORIGIN_SMS -> "SMS"
        ORIGIN_QQ -> "QQ"
        ORIGIN_WECHAT -> "WeChat"
        ORIGIN_OTHER -> "Other"
        ORIGIN_SKYPE -> "Skype"
        ORIGIN_WHATSAPP -> "WhatsApp"
        ORIGIN_EMAIL -> "Email"
        ORIGIN_LINE -> "Line"
        else -> "Origin #${origin.toInt() and 0xFF}"
    }

    private val MULTI_SPACE_REGEX = Regex("\\s{2,}")

    /**
     * Strips emojis, pictographs, variation selectors, and zero-width joiners that
     * bike-computer fonts typically render as blank boxes and that waste UTF-8 bytes.
     * Collapses newlines and repeated whitespace into single spaces.
     */
    fun sanitizeForDevice(text: String): String {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val isEmojiOrUnsupported =
                cp in 0x1F000..0x1FFFF || // Supplementary pictographs, emoticons, symbols, flags
                cp in 0x2300..0x23FF ||   // Misc technical (e.g., watch, alarm clock)
                cp in 0x2600..0x27BF ||   // Misc symbols & dingbats
                cp in 0x2B00..0x2BFF ||   // Misc symbols & arrows (e.g., star)
                cp in 0x200B..0x200F ||   // Zero-width spaces, joiners, LRM/RLM
                cp in 0x202A..0x202E ||   // BiDi embedding & override marks
                cp in 0x2066..0x2069 ||   // BiDi isolate marks
                cp in 0xFE00..0xFE0F ||   // Variation selectors
                cp == 0x20E3 ||           // Combining enclosing keycap
                cp == 0xFEFF              // BOM
            if (isEmojiOrUnsupported) {
                i += charCount
                continue
            }
            if (cp == '\n'.code || cp == '\r'.code || cp == '\t'.code) {
                sb.append(' ')
            } else {
                sb.appendCodePoint(cp)
            }
            i += charCount
        }
        return sb.toString().replace(MULTI_SPACE_REGEX, " ").trim()
    }

    fun truncateUtf8(text: String, maxBytes: Int, addEllipsis: Boolean = false): ByteArray {
        if (maxBytes <= 0 || text.isEmpty()) return ByteArray(0)
        val full = text.toByteArray(StandardCharsets.UTF_8)
        if (full.size <= maxBytes) return full
        val useEllipsis = addEllipsis && maxBytes >= 4
        val ellipsis = if (useEllipsis) "..." else ""
        val limit = maxBytes - ellipsis.length
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charStr = String(Character.toChars(cp))
            val len = charStr.toByteArray(StandardCharsets.UTF_8).size
            if (used + len > limit) break
            sb.append(charStr)
            used += len
            i += Character.charCount(cp)
        }
        if (useEllipsis && sb.isEmpty()) {
            // Avoid returning bare "..." with zero content characters on tight multi-byte budgets
            return truncateUtf8(text, maxBytes, addEllipsis = false)
        }
        return (sb.toString().trimEnd() + ellipsis).toByteArray(StandardCharsets.UTF_8)
    }

    fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("-") { "%02X".format(it) }
}
