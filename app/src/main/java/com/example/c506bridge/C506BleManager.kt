package com.example.c506bridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Offline BLE GATT client for the Magene C506 (SRAP over CC05 / CC06).
 * Deliberately performs zero network I/O and writes no notifications to disk.
 *
 * All mutable queue/listener state is serialized onto [mainHandler].
 */
@SuppressLint("MissingPermission")
object C506BleManager {

    enum class ConnState { DISCONNECTED, SCANNING, CONNECTING, HANDSHAKING, READY }

    interface Listener {
        fun onStateChanged(state: ConnState, detail: String)
        fun onLogLine(line: String)
        fun onDeviceFound(device: BluetoothDevice, name: String, rssi: Int)
        fun onTransferProgress(label: String, current: Int, total: Int) {}
        fun onTransferComplete(label: String, savedUri: android.net.Uri?, savedName: String?) {}
        fun onTransferError(error: String) {}
    }

    private const val PREFS_NAME = "c506_bridge_prefs"
    private const val KEY_FORWARD_ENABLED = "forward_enabled"
    private const val KEY_AUTO_SYNC_TIME = "auto_sync_time"
    private const val KEY_LAST_ADDRESS = "last_device_address"
    private const val KEY_MUTED_APPS = "muted_apps"
    private const val KEY_SEEN_APPS = "seen_apps"
    private const val MAX_LOG_LINES = 200
    private const val SCAN_TIMEOUT_MS = 12_000L
    private const val MTU_TIMEOUT_MS = 3_000L
    private const val GATT_OP_TIMEOUT_MS = 4_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<Listener>()
    private val logHistory = ArrayDeque<String>(MAX_LOG_LINES)
    private val gattQueue = ArrayDeque<() -> Boolean>()
    // Accessed exclusively on mainHandler
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var gattQueueBusy = false
    private var gattOpTimeoutRunnable: Runnable? = null
    private var scanTimeoutRunnable: Runnable? = null
    private var mtuTimeoutRunnable: Runnable? = null
    private var servicesDiscoveryStarted = false

    private var bluetoothGatt: BluetoothGatt? = null
    private var cc05: BluetoothGattCharacteristic? = null
    private var cc06: BluetoothGattCharacteristic? = null
    private var cc07: BluetoothGattCharacteristic? = null
    private var activeScanCallback: ScanCallback? = null
    private var appContext: Context? = null
    private var fitDownloader: C506FitDownloader? = null
    private var agnssUploader: C506AgnssUploader? = null

    @Volatile var state: ConnState = ConnState.DISCONNECTED
        private set
    @Volatile var negotiatedMtu: Int = 23
        private set
    @Volatile var nodeInfo: SrapProtocol.NodeBasicInfo? = null
        private set
    @Volatile var statusDetail: String = "Not connected"
        private set

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
    }

    fun isForwardingEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_FORWARD_ENABLED, true)

    fun setForwardingEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_FORWARD_ENABLED, enabled).apply()
        log("Notification forwarding ${if (enabled) "enabled" else "paused"}")
    }

    fun getLastAddress(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_ADDRESS, null)

    fun getMutedApps(context: Context): Set<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_MUTED_APPS, emptySet())
            ?.toSet() ?: emptySet()

    fun isAppMuted(context: Context, packageName: String): Boolean =
        getMutedApps(context).contains(packageName)

    fun setAppMuted(context: Context, packageName: String, muted: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val updated = prefs.getStringSet(KEY_MUTED_APPS, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (muted) updated.add(packageName) else updated.remove(packageName)
        prefs.edit().putStringSet(KEY_MUTED_APPS, updated).apply()
    }

    fun recordSeenApp(context: Context, packageName: String) {
        if (packageName.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val current = prefs.getStringSet(KEY_SEEN_APPS, emptySet()) ?: emptySet()
        if (!current.contains(packageName)) {
            val updated = current.toMutableSet()
            updated.add(packageName)
            prefs.edit().putStringSet(KEY_SEEN_APPS, updated).apply()
        }
    }

    fun getSeenApps(context: Context): Set<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_SEEN_APPS, emptySet())
            ?.toSet() ?: emptySet()

    fun addListener(listener: Listener) {
        val action = Runnable {
            listeners.add(listener)
            listener.onStateChanged(state, statusDetail)
            when (val ts = lastTransferState) {
                is TransferState.Progress -> listener.onTransferProgress(ts.label, ts.current, ts.total)
                is TransferState.Complete -> listener.onTransferComplete(ts.label, ts.uri, ts.fileName)
                is TransferState.Error -> listener.onTransferError(ts.error)
                TransferState.Idle -> Unit
            }
            logHistory.forEach { listener.onLogLine(it) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else mainHandler.post(action)
    }

    fun removeListener(listener: Listener) {
        val action = Runnable { listeners.remove(listener) }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else mainHandler.post(action)
    }

    fun clearLog() {
        mainHandler.post { logHistory.clear() }
    }

    private fun log(msg: String) {
        val now = Date()
        mainHandler.post {
            val line = "[${timeFmt.format(now)}] $msg"
            if (logHistory.size >= MAX_LOG_LINES) logHistory.removeFirst()
            logHistory.addLast(line)
            listeners.forEach { it.onLogLine(line) }
        }
    }

    private fun updateState(newState: ConnState, detail: String) {
        state = newState
        statusDetail = detail
        mainHandler.post {
            listeners.forEach { it.onStateChanged(newState, detail) }
        }
    }

    fun startScan(context: Context) {
        init(context)
        val ctx = appContext ?: return
        stopScan()

        val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val scanner = bm.adapter?.bluetoothLeScanner
        if (scanner == null) {
            log("ERROR: Bluetooth LE scanner unavailable (is Bluetooth on?)")
            updateState(ConnState.DISCONNECTED, "Bluetooth unavailable")
            return
        }

        val seen = mutableSetOf<String>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val name = try {
                    dev.name ?: result.scanRecord?.deviceName ?: "Unknown"
                } catch (_: SecurityException) {
                    result.scanRecord?.deviceName ?: "Unknown"
                }
                val uuids = result.scanRecord?.serviceUuids?.map { it.uuid } ?: emptyList()
                val matchesMagene = uuids.contains(SrapProtocol.SERVICE_UUID) ||
                    name.contains("C506", ignoreCase = true) ||
                    name.contains("Magene", ignoreCase = true)
                if (matchesMagene && seen.add(dev.address)) {
                    log("Found: $name (${dev.address}) RSSI=${result.rssi}")
                    mainHandler.post {
                        listeners.forEach { it.onDeviceFound(dev, name, result.rssi) }
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                log("Scan failed with errorCode=$errorCode")
                updateState(ConnState.DISCONNECTED, "Scan failed ($errorCode)")
            }
        }

        try {
            activeScanCallback = cb
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            updateState(ConnState.SCANNING, "Scanning for C506 / Magene...")
            log("Scanning for service ${SrapProtocol.SERVICE_UUID} or name C506/Magene")
            scanner.startScan(null, settings, cb)

            val timeout = Runnable {
                if (activeScanCallback === cb) {
                    stopScan()
                    if (state == ConnState.SCANNING) {
                        updateState(ConnState.DISCONNECTED, "Scan finished")
                    }
                }
            }
            scanTimeoutRunnable = timeout
            mainHandler.postDelayed(timeout, SCAN_TIMEOUT_MS)
        } catch (e: SecurityException) {
            activeScanCallback = null
            log("ERROR: Bluetooth scan permission denied (${e.message})")
            updateState(ConnState.DISCONNECTED, "Permission denied")
        }
    }

    fun stopScan() {
        scanTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        scanTimeoutRunnable = null
        val cb = activeScanCallback ?: return
        activeScanCallback = null
        val ctx = appContext ?: return
        try {
            val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            bm.adapter?.bluetoothLeScanner?.stopScan(cb)
            log("Scan stopped")
        } catch (e: SecurityException) {
            log("stopScan SecurityException: ${e.message}")
        }
    }

    fun connect(context: Context, device: BluetoothDevice, autoConnect: Boolean = false) {
        init(context)
        val ctx = appContext ?: return
        stopScan()
        mainHandler.post {
            disconnectImmediate()
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_LAST_ADDRESS, device.address).apply()

            try {
                val label = device.name ?: device.address
                val modeNote = if (autoConnect) " (passive)" else ""
                updateState(ConnState.CONNECTING, "Connecting to $label$modeNote...")
                log("Connecting to $label (${device.address})$modeNote")
                servicesDiscoveryStarted = false
                bluetoothGatt = device.connectGatt(ctx, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
            } catch (e: SecurityException) {
                log("ERROR: Bluetooth connect permission denied (${e.message})")
                updateState(ConnState.DISCONNECTED, "Permission denied")
            }
        }
    }

    fun reconnectLast(context: Context, autoConnect: Boolean = false): Boolean {
        init(context)
        val ctx = appContext ?: return false
        val addr = getLastAddress(ctx) ?: return false
        return try {
            val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val dev = bm.adapter?.getRemoteDevice(addr) ?: return false
            connect(ctx, dev, autoConnect = autoConnect)
            true
        } catch (e: SecurityException) {
            log("reconnectLast SecurityException: ${e.message}")
            false
        }
    }

    private fun disconnectImmediate() {
        clearQueueLocked()
        fitDownloader?.cancel()
        agnssUploader?.cancel()
        mtuTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        mtuTimeoutRunnable = null
        servicesDiscoveryStarted = false
        cc05 = null
        cc06 = null
        cc07 = null
        nodeInfo = null
        negotiatedMtu = 23
        val oldGatt = bluetoothGatt
        bluetoothGatt = null
        oldGatt?.let {
            try {
                it.disconnect()
                it.close()
            } catch (_: SecurityException) {
            }
        }
    }

    fun disconnect() {
        mainHandler.post {
            disconnectImmediate()
            updateState(ConnState.DISCONNECTED, "Disconnected")
        }
    }

    fun sendNotification(
        origin: Byte,
        title: String,
        message: String,
        sanitize: Boolean = true
    ): Boolean {
        val info = nodeInfo
        if (state != ConnState.READY || info == null) return false
        val pkt = SrapProtocol.buildNotification(
            info.primaryNodeAddress,
            negotiatedMtu,
            origin,
            title,
            message,
            sanitize = sanitize
        )
        enqueueGattOp {
            log("TX NOTIFY [$origin] (${pkt.size}B): ${SrapProtocol.bytesToHex(pkt)}")
            writeCharacteristicNoResp(cc05, pkt)
        }
        return true
    }

    fun sendPhoneIncoming(caller: String): Boolean {
        val info = nodeInfo
        if (state != ConnState.READY || info == null) return false
        val pkt = SrapProtocol.buildPhoneIncoming(info.primaryNodeAddress, caller)
        enqueueGattOp {
            log("TX CALL INCOMING (${pkt.size}B): ${SrapProtocol.bytesToHex(pkt)}")
            writeCharacteristicNoResp(cc05, pkt)
        }
        return true
    }

    fun sendPhoneHangup(): Boolean {
        val info = nodeInfo
        if (state != ConnState.READY || info == null) return false
        val pkt = SrapProtocol.buildPhoneHangup(info.primaryNodeAddress)
        enqueueGattOp {
            log("TX CALL HANGUP (${pkt.size}B): ${SrapProtocol.bytesToHex(pkt)}")
            writeCharacteristicNoResp(cc05, pkt)
        }
        return true
    }

    fun syncTime(): Boolean {
        val info = nodeInfo
        if (state != ConnState.READY || info == null) {
            log("Cannot sync time: not ready")
            return false
        }
        val ts = SrapProtocol.buildWriteTimestamp(info.primaryNodeAddress)
        val tz = SrapProtocol.buildWriteTimeZone(info.primaryNodeAddress)
        enqueueGattOp {
            log("TX TIME: ${SrapProtocol.bytesToHex(ts)}")
            writeCharacteristicNoResp(cc05, ts)
        }
        enqueueGattOp {
            log("TX TZ:   ${SrapProtocol.bytesToHex(tz)}")
            writeCharacteristicNoResp(cc05, tz)
        }
        return true
    }

    private sealed class TransferState {
        object Idle : TransferState()
        data class Progress(val label: String, val current: Int, val total: Int) : TransferState()
        data class Complete(val label: String, val uri: android.net.Uri?, val fileName: String?) : TransferState()
        data class Error(val error: String) : TransferState()
    }

    @Volatile private var lastTransferState: TransferState = TransferState.Idle
    private val pendingRideQueue = ArrayDeque<String>()
    private var pendingRideType: Byte = SrapProtocol.FILE_TYPE_FIT
    private var batchTotal: Int = 1
    private var batchCurrent: Int = 1

    fun isAutoSyncTimeEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_SYNC_TIME, true)

    fun setAutoSyncTimeEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_AUTO_SYNC_TIME, enabled).apply()
        log("Auto-sync time on connect ${if (enabled) "enabled" else "disabled"}")
    }

    private fun setHighSpeedTransfer(enabled: Boolean) {
        val gatt = bluetoothGatt ?: return
        try {
            val priority = if (enabled) {
                BluetoothGatt.CONNECTION_PRIORITY_HIGH
            } else {
                BluetoothGatt.CONNECTION_PRIORITY_BALANCED
            }
            val ok = gatt.requestConnectionPriority(priority)
            log("BLE priority -> ${if (enabled) "HIGH" else "BALANCED"} (ok=$ok)")
            if (enabled) {
                gatt.setPreferredPhy(
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_LE_2M_MASK,
                    BluetoothDevice.PHY_OPTION_NO_PREFERRED
                )
            }
        } catch (e: SecurityException) {
            log("BLE speed tuning skipped: ${e.message}")
        }
    }

    private fun notifyProgress(label: String, current: Int, total: Int) {
        lastTransferState = TransferState.Progress(label, current, total)
        mainHandler.post { listeners.forEach { it.onTransferProgress(label, current, total) } }
    }

    private fun notifyComplete(label: String, uri: android.net.Uri?, fileName: String?) {
        lastTransferState = TransferState.Complete(label, uri, fileName)
        mainHandler.post { listeners.forEach { it.onTransferComplete(label, uri, fileName) } }
    }

    private fun notifyError(error: String) {
        lastTransferState = TransferState.Error(error)
        mainHandler.post { listeners.forEach { it.onTransferError(error) } }
    }

    private fun formatBatchLabel(baseLabel: String): String =
        if (batchTotal > 1) "Ride $batchCurrent/$batchTotal • $baseLabel" else baseLabel

    private fun ensureFitDownloader(): C506FitDownloader? {
        val ctx = appContext ?: return null
        return fitDownloader ?: C506FitDownloader(
            context = ctx,
            log = { log(it) },
            sendControl = { pkt ->
                enqueueGattOp { writeCharacteristicNoResp(cc05, pkt) }
                true
            },
            onProgress = { label, cur, total -> notifyProgress(formatBatchLabel(label), cur, total) },
            onSaved = { path, uri, size ->
                log("DOWNLOAD COMPLETE: $path ($size bytes)")
                val fileName = java.io.File(path).name
                val next = pendingRideQueue.removeFirstOrNull()
                if (next != null && state == ConnState.READY) {
                    val info = nodeInfo
                    if (info != null) {
                        batchCurrent++
                        notifyProgress(formatBatchLabel("Downloading $next"), 0, 1)
                        ensureFitDownloader()?.downloadRide(info.primaryNodeAddress, next, pendingRideType)
                        return@C506FitDownloader
                    }
                }
                val doneLabel = if (batchTotal > 1) {
                    "Downloaded $batchTotal rides (last: $fileName)"
                } else {
                    "Saved $fileName (${size / 1024} KB)"
                }
                batchTotal = 1
                batchCurrent = 1
                setHighSpeedTransfer(false)
                notifyComplete(doneLabel, uri, fileName)
            },
            onError = { err ->
                pendingRideQueue.clear()
                batchTotal = 1
                batchCurrent = 1
                setHighSpeedTransfer(false)
                log("DOWNLOAD ERROR: $err")
                notifyError(err)
            }
        ).also { fitDownloader = it }
    }

    fun requestRideList(
        fileType: Byte = SrapProtocol.FILE_TYPE_FIT,
        onResult: ((List<String>) -> Unit)? = null
    ): Boolean {
        val info = nodeInfo
        if (state != ConnState.READY || info == null) {
            log("Cannot list rides: not ready")
            return false
        }
        if (agnssUploader?.isBusy == true) {
            log("Cannot list rides: AGNSS upload in progress")
            return false
        }
        val dl = ensureFitDownloader() ?: return false
        dl.listRides(info.primaryNodeAddress, fileType) { files ->
            log("Found ${files.size} ride file(s): $files")
            mainHandler.post { onResult?.invoke(files) }
        }
        return true
    }

    fun downloadRide(fileName: String, fileType: Byte = SrapProtocol.FILE_TYPE_FIT): Boolean =
        downloadRideQueue(listOf(fileName), fileType)

    fun downloadRideQueue(fileNames: List<String>, fileType: Byte = SrapProtocol.FILE_TYPE_FIT): Boolean {
        if (fileNames.isEmpty()) return false
        val info = nodeInfo
        if (state != ConnState.READY || info == null) {
            log("Cannot download rides: not ready")
            return false
        }
        if (agnssUploader?.isBusy == true || fitDownloader?.isBusy == true) {
            log("Cannot download rides: transfer already in progress")
            return false
        }
        pendingRideQueue.clear()
        pendingRideQueue.addAll(fileNames.drop(1))
        pendingRideType = fileType
        batchTotal = fileNames.size
        batchCurrent = 1
        setHighSpeedTransfer(true)
        val first = fileNames.first()
        notifyProgress(formatBatchLabel("Requesting $first..."), 0, 1)
        val dl = ensureFitDownloader() ?: return false
        dl.downloadRide(info.primaryNodeAddress, first, fileType)
        return true
    }

    fun uploadAgnss(fileName: String, bytes: ByteArray): Boolean {
        val info = nodeInfo
        if (state != ConnState.READY || info == null) {
            log("Cannot upload AGNSS: not ready")
            return false
        }
        if (fitDownloader?.isBusy == true) {
            log("Cannot upload AGNSS: FIT download in progress")
            return false
        }
        batchTotal = 1
        batchCurrent = 1
        setHighSpeedTransfer(true)
        notifyProgress("Starting AGNSS upload...", 0, 1)
        val uploader = agnssUploader ?: C506AgnssUploader(
            log = { log(it) },
            sendControl = { pkt -> enqueueGattOp { writeCharacteristicNoResp(cc05, pkt) } },
            sendBulk = { pkt -> enqueueGattOp { writeCharacteristicNoResp(cc06 ?: cc05, pkt) } },
            onProgress = { cur, total -> notifyProgress("Uploading AGNSS", cur, total) },
            onComplete = {
                setHighSpeedTransfer(false)
                log("AGNSS SYNC COMPLETE")
                notifyComplete("AGNSS upload complete", null, null)
            },
            onError = { err ->
                setHighSpeedTransfer(false)
                log("AGNSS ERROR: $err")
                notifyError(err)
            }
        ).also { agnssUploader = it }
        uploader.startUpload(info.primaryNodeAddress, negotiatedMtu, fileName, bytes)
        return true
    }

    fun cancelTransfer() {
        pendingRideQueue.clear()
        batchTotal = 1
        batchCurrent = 1
        setHighSpeedTransfer(false)
        fitDownloader?.cancel()
        agnssUploader?.cancel()
        log("Transfer cancelled by user")
        notifyError("Cancelled")
    }

    private fun clearQueueLocked() {
        gattOpTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        gattOpTimeoutRunnable = null
        gattQueue.clear()
        gattQueueBusy = false
    }

    private fun enqueueGattOp(op: () -> Boolean) {
        mainHandler.post {
            gattQueue.addLast(op)
            drainQueueLocked()
        }
    }

    private fun drainQueueLocked() {
        if (gattQueueBusy) return
        val next = gattQueue.removeFirstOrNull() ?: return
        gattQueueBusy = true
        val started = try {
            next()
        } catch (e: Exception) {
            log("GATT op error: ${e.message}")
            false
        }
        if (!started) {
            gattQueueBusy = false
            drainQueueLocked()
        } else {
            val timeout = Runnable {
                log("GATT op timeout — advancing queue")
                gattOpTimeoutRunnable = null
                gattQueueBusy = false
                drainQueueLocked()
            }
            gattOpTimeoutRunnable = timeout
            mainHandler.postDelayed(timeout, GATT_OP_TIMEOUT_MS)
        }
    }

    private fun completeQueueOp() {
        mainHandler.post {
            gattOpTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            gattOpTimeoutRunnable = null
            gattQueueBusy = false
            drainQueueLocked()
        }
    }

    private fun writeCharacteristicNoResp(ch: BluetoothGattCharacteristic?, bytes: ByteArray): Boolean {
        val gatt = bluetoothGatt ?: return false
        val char = ch ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val rc = gatt.writeCharacteristic(char, bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                if (rc != BluetoothGatt.GATT_SUCCESS) log("writeCharacteristic returned rc=$rc")
                rc == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                char.value = bytes
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(char)
            }
        } catch (e: SecurityException) {
            log("writeCharacteristic SecurityException: ${e.message}")
            false
        }
    }

    private fun enableNotify(gatt: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        enqueueGattOp {
            if (gatt !== bluetoothGatt) return@enqueueGattOp false
            try {
                gatt.setCharacteristicNotification(ch, true)
                val cccd = ch.getDescriptor(SrapProtocol.CCCD_UUID) ?: return@enqueueGattOp false
                val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val rc = gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                    if (rc != BluetoothGatt.GATT_SUCCESS) log("writeDescriptor returned rc=$rc")
                    rc == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    gatt.writeDescriptor(cccd)
                }
                log("Enabling notify on ${ch.uuid.toString().substring(4, 8)}: $started")
                started
            } catch (e: SecurityException) {
                log("enableNotify SecurityException: ${e.message}")
                false
            }
        }
    }

    private fun startServiceDiscoveryOnce(gatt: BluetoothGatt) {
        mainHandler.post {
            if (gatt !== bluetoothGatt || servicesDiscoveryStarted) return@post
            servicesDiscoveryStarted = true
            mtuTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            mtuTimeoutRunnable = null
            try {
                gatt.discoverServices()
            } catch (e: SecurityException) {
                log("discoverServices SecurityException: ${e.message}")
                disconnect()
            }
        }
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (gatt !== bluetoothGatt) {
                try { gatt.close() } catch (_: SecurityException) {}
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("Connection state error: status=$status newState=$newState")
                disconnect()
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("Connected! Requesting MTU 512...")
                updateState(ConnState.HANDSHAKING, "Negotiating MTU...")
                try {
                    if (!gatt.requestMtu(512)) {
                        log("requestMtu returned false, discovering services...")
                        startServiceDiscoveryOnce(gatt)
                    } else {
                        val fallback = Runnable {
                            log("MTU callback timed out, proceeding with MTU=$negotiatedMtu")
                            startServiceDiscoveryOnce(gatt)
                        }
                        mtuTimeoutRunnable = fallback
                        mainHandler.postDelayed(fallback, MTU_TIMEOUT_MS)
                    }
                } catch (e: SecurityException) {
                    log("requestMtu SecurityException: ${e.message}")
                    disconnect()
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("Device disconnected")
                disconnect()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (gatt !== bluetoothGatt) return
            negotiatedMtu = if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23
            log("MTU changed: mtu=$negotiatedMtu (status=$status). Discovering services...")
            startServiceDiscoveryOnce(gatt)
        }

        override fun onPhyUpdate(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            if (gatt !== bluetoothGatt) return
            log("BLE PHY updated: tx=${phyLabel(txPhy)} rx=${phyLabel(rxPhy)} (status=$status)")
        }

        private fun phyLabel(phy: Int): String = when (phy) {
            BluetoothDevice.PHY_LE_1M -> "1M"
            BluetoothDevice.PHY_LE_2M -> "2M"
            BluetoothDevice.PHY_LE_CODED -> "Coded"
            else -> "$phy"
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (gatt !== bluetoothGatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("Service discovery failed: status=$status")
                disconnect()
                return
            }
            val svc = gatt.getService(SrapProtocol.SERVICE_UUID)
            if (svc == null) {
                log("ERROR: Magene service ${SrapProtocol.SERVICE_UUID} not found")
                disconnect()
                return
            }
            cc05 = svc.getCharacteristic(SrapProtocol.CC05_CONTROL_UUID)
            cc06 = svc.getCharacteristic(SrapProtocol.CC06_BULK_UUID)
            cc07 = svc.getCharacteristic(SrapProtocol.CC07_RELAY_UUID)
            log("Found CC05=${cc05 != null} CC06=${cc06 != null} CC07=${cc07 != null}")

            if (cc05 == null) {
                log("ERROR: CC05 characteristic missing (is this an older non-SRAP model?)")
                disconnect()
                return
            }
            enableNotify(gatt, cc05!!)
            cc06?.let { enableNotify(gatt, it) }
            enqueueGattOp {
                val req = SrapProtocol.buildReadNodeBasicInfo(0)
                log("TX HANDSHAKE: ${SrapProtocol.bytesToHex(req)}")
                writeCharacteristicNoResp(cc05, req)
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (gatt !== bluetoothGatt) return
            log("Descriptor write ${descriptor.characteristic.uuid.toString().substring(4, 8)} status=$status")
            completeQueueOp()
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (gatt !== bluetoothGatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("Characteristic write ${characteristic.uuid.toString().substring(4, 8)} status=$status")
            }
            completeQueueOp()
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (gatt !== bluetoothGatt) return
            val shortUuid = characteristic.uuid.toString().substring(4, 8)
            val copy = value.copyOf()
            mainHandler.post {
                if (gatt === bluetoothGatt) handleIncoming(shortUuid, copy)
            }
        }

        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (gatt !== bluetoothGatt) return
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                val value = characteristic.value?.copyOf() ?: return
                val shortUuid = characteristic.uuid.toString().substring(4, 8)
                mainHandler.post {
                    if (gatt === bluetoothGatt) handleIncoming(shortUuid, value)
                }
            }
        }

        private fun handleIncoming(shortUuid: String, data: ByteArray) {
            val isBulkData = data.size >= 4 &&
                data[2] == SrapProtocol.RES_SYSTEM &&
                data[3] == SrapProtocol.PAGE_COMMON_FILE
            if (!isBulkData) {
                log("RX [$shortUuid] (${data.size}B): ${SrapProtocol.bytesToHex(data)}")
            }
            if (fitDownloader?.handlePacket(data) == true) {
                return
            }
            if (agnssUploader?.handlePacket(data) == true) {
                return
            }
            SrapProtocol.parseNodeBasicInfo(data)?.let { info ->
                nodeInfo = info
                log("HANDSHAKE OK: nodeAddr=0x%02X nodeId=%d fw=%s mtu=%d".format(
                    info.primaryNodeAddress, info.nodeId, info.firmwareVersion, negotiatedMtu
                ))
                updateState(
                    ConnState.READY,
                    "Connected • addr=0x%02X • FW %s • MTU %d".format(
                        info.primaryNodeAddress, info.firmwareVersion, negotiatedMtu
                    )
                )
                if (appContext?.let { isAutoSyncTimeEnabled(it) } == true) {
                    log("Auto-syncing time after connect")
                    syncTime()
                }
                return
            }
        }
    }
}
