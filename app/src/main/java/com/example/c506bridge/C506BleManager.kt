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
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Offline BLE GATT client for the Magene C506 (SRAP over CC05 / CC06).
 * Deliberately performs zero network I/O and writes no notification contents to disk or logs.
 *
 * All mutable state and GATT callback handling are serialized onto [mainHandler].
 */
object C506BleManager {

    enum class ConnState { DISCONNECTED, SCANNING, CONNECTING, HANDSHAKING, READY }
    enum class ActionResult { STARTED, NOT_CONNECTED, BUSY }

    private enum class GattOpKind { CHARACTERISTIC_WRITE, DESCRIPTOR_WRITE }

    private data class GattOp(
        val kind: GattOpKind,
        val uuid: UUID,
        val tag: String? = null,
        val onComplete: ((Boolean) -> Unit)? = null,
        val execute: () -> Boolean
    )

    interface Listener {
        fun onStateChanged(state: ConnState, detail: String)
        fun onLogLine(line: String)
        fun onDeviceFound(device: BluetoothDevice, name: String, rssi: Int)
        fun onTransferProgress(label: String, current: Int, total: Int) {}
        fun onTransferComplete(label: String, savedUri: Uri?, savedName: String?, isReplay: Boolean = false) {}
        fun onTransferError(error: String, isReplay: Boolean = false) {}
    }

    private sealed class TransferState {
        object Idle : TransferState()
        data class Progress(val label: String, val current: Int, val total: Int) : TransferState()
        data class Complete(val label: String, val uri: Uri?, val fileName: String?) : TransferState()
        data class Error(val error: String) : TransferState()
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
    private const val HANDSHAKE_TIMEOUT_MS = 12_000L
    private const val GATT_OP_TIMEOUT_MS = 4_000L
    private const val TAG_AGNSS_BULK = "agnss_bulk"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val syncIoExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "c506-sync-io").apply { isDaemon = true }
    }
    private val listeners = mutableSetOf<Listener>()
    private val logHistory = ArrayDeque<String>(MAX_LOG_LINES)
    private val gattQueue = ArrayDeque<GattOp>()
    // Accessed exclusively on mainHandler
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private var gattQueueBusy = false
    private var activeGattOp: GattOp? = null
    private var gattOpTimeoutRunnable: Runnable? = null
    private var scanTimeoutRunnable: Runnable? = null
    private var mtuTimeoutRunnable: Runnable? = null
    private var handshakeTimeoutRunnable: Runnable? = null
    private var servicesDiscoveryStarted = false

    @Volatile private var bluetoothGatt: BluetoothGatt? = null
    @Volatile private var cc05: BluetoothGattCharacteristic? = null
    @Volatile private var cc06: BluetoothGattCharacteristic? = null
    private var activeScanCallback: ScanCallback? = null
    private var appContext: Context? = null
    private var fitDownloader: C506FitDownloader? = null
    private var agnssUploader: C506AgnssUploader? = null

    private val pendingRideQueue = ArrayDeque<String>()
    private var pendingRideType: Byte = SrapProtocol.FILE_TYPE_FIT
    private var batchTotal: Int = 1
    private var batchCurrent: Int = 1

    // In-memory prefs cache (avoids repeated disk/SharedPreferences reads on notification hot paths)
    private val prefsLock = Any()
    @Volatile private var prefsLoaded = false
    @Volatile private var cachedForwardEnabled = true
    @Volatile private var cachedAutoSyncTime = true
    @Volatile private var cachedLastAddress: String? = null
    @Volatile private var cachedMutedApps: Set<String> = emptySet()
    @Volatile private var cachedSeenApps: Set<String> = emptySet()

    @Volatile private var lastTransferState: TransferState = TransferState.Idle

    @Volatile var state: ConnState = ConnState.DISCONNECTED
        private set
    @Volatile var negotiatedMtu: Int = 23
        private set
    @Volatile var nodeInfo: SrapProtocol.NodeBasicInfo? = null
        private set
    @Volatile var statusDetail: String = "Not connected"
        private set

    val isTransferBusy: Boolean
        get() = fitDownloader?.isBusy == true || agnssUploader?.isBusy == true || pendingRideQueue.isNotEmpty()

    fun init(context: Context) {
        val ctx = context.applicationContext
        if (appContext == null) {
            appContext = ctx
        }
        ensurePrefsLoaded(ctx)
    }

    private fun ensurePrefsLoaded(context: Context) {
        if (prefsLoaded) return
        synchronized(prefsLock) {
            if (prefsLoaded) return
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            cachedForwardEnabled = prefs.getBoolean(KEY_FORWARD_ENABLED, true)
            cachedAutoSyncTime = prefs.getBoolean(KEY_AUTO_SYNC_TIME, true)
            cachedLastAddress = prefs.getString(KEY_LAST_ADDRESS, null)
            cachedMutedApps = prefs.getStringSet(KEY_MUTED_APPS, emptySet())?.toSet() ?: emptySet()
            cachedSeenApps = prefs.getStringSet(KEY_SEEN_APPS, emptySet())?.toSet() ?: emptySet()
            prefsLoaded = true
        }
    }

    fun isForwardingEnabled(context: Context): Boolean {
        ensurePrefsLoaded(context)
        return cachedForwardEnabled
    }

    fun setForwardingEnabled(context: Context, enabled: Boolean) {
        synchronized(prefsLock) {
            ensurePrefsLoaded(context)
            if (cachedForwardEnabled == enabled) return
            cachedForwardEnabled = enabled
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_FORWARD_ENABLED, enabled).apply()
        }
        log("Notification forwarding ${if (enabled) "enabled" else "paused"}")
    }

    fun isAutoSyncTimeEnabled(context: Context): Boolean {
        ensurePrefsLoaded(context)
        return cachedAutoSyncTime
    }

    fun setAutoSyncTimeEnabled(context: Context, enabled: Boolean) {
        synchronized(prefsLock) {
            ensurePrefsLoaded(context)
            if (cachedAutoSyncTime == enabled) return
            cachedAutoSyncTime = enabled
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_SYNC_TIME, enabled).apply()
        }
        log("Auto-sync time on connect ${if (enabled) "enabled" else "disabled"}")
    }

    fun getLastAddress(context: Context): String? {
        ensurePrefsLoaded(context)
        return cachedLastAddress
    }

    fun getMutedApps(context: Context): Set<String> {
        ensurePrefsLoaded(context)
        return cachedMutedApps
    }

    fun isAppMuted(context: Context, packageName: String): Boolean {
        ensurePrefsLoaded(context)
        return cachedMutedApps.contains(packageName)
    }

    fun setAppMuted(context: Context, packageName: String, muted: Boolean) {
        synchronized(prefsLock) {
            ensurePrefsLoaded(context)
            val current = cachedMutedApps
            if ((muted && current.contains(packageName)) || (!muted && !current.contains(packageName))) return
            val updated = current.toMutableSet()
            if (muted) updated.add(packageName) else updated.remove(packageName)
            cachedMutedApps = updated
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putStringSet(KEY_MUTED_APPS, updated).apply()
        }
    }

    fun setAppsMuted(context: Context, packages: Collection<String>, muted: Boolean) {
        if (packages.isEmpty()) return
        synchronized(prefsLock) {
            ensurePrefsLoaded(context)
            val updated = cachedMutedApps.toMutableSet()
            val changed = if (muted) updated.addAll(packages) else updated.removeAll(packages.toSet())
            if (!changed) return
            cachedMutedApps = updated
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putStringSet(KEY_MUTED_APPS, updated).apply()
        }
    }

    fun recordSeenApp(context: Context, packageName: String) {
        if (packageName.isBlank()) return
        ensurePrefsLoaded(context)
        if (cachedSeenApps.contains(packageName)) return
        synchronized(prefsLock) {
            if (cachedSeenApps.contains(packageName)) return
            val updated = cachedSeenApps.toMutableSet()
            updated.add(packageName)
            cachedSeenApps = updated
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putStringSet(KEY_SEEN_APPS, updated).apply()
        }
    }

    fun getSeenApps(context: Context): Set<String> {
        ensurePrefsLoaded(context)
        return cachedSeenApps
    }

    fun addListener(listener: Listener, replayState: Boolean = true) {
        val action = Runnable {
            listeners.add(listener)
            if (replayState) {
                listener.onStateChanged(state, statusDetail)
                when (val ts = lastTransferState) {
                    is TransferState.Progress -> listener.onTransferProgress(ts.label, ts.current, ts.total)
                    is TransferState.Complete -> listener.onTransferComplete(ts.label, ts.uri, ts.fileName, isReplay = true)
                    is TransferState.Error -> listener.onTransferError(ts.error, isReplay = true)
                    TransferState.Idle -> Unit
                }
            }
            if (logHistory.isNotEmpty()) {
                listener.onLogLine(logHistory.joinToString("\n"))
            }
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

    @SuppressLint("MissingPermission")
    fun startScan(context: Context) {
        init(context)
        val ctx = appContext ?: return
        stopScan()

        val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = bm.adapter
        if (adapter == null || !adapter.isEnabled) {
            log("ERROR: Bluetooth is turned off")
            updateState(ConnState.DISCONNECTED, "Bluetooth is off")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            log("ERROR: Bluetooth LE scanner unavailable")
            updateState(ConnState.DISCONNECTED, "Bluetooth unavailable")
            return
        }

        val seen = mutableSetOf<String>()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val dev = result.device ?: return
                val addr = dev.address ?: return
                if (seen.contains(addr)) return
                val name = try {
                    dev.name ?: result.scanRecord?.deviceName ?: "Unknown"
                } catch (_: SecurityException) {
                    result.scanRecord?.deviceName ?: "Unknown"
                }
                val serviceUuids = result.scanRecord?.serviceUuids
                var hasMageneUuid = false
                if (serviceUuids != null) {
                    for (pu in serviceUuids) {
                        if (pu.uuid == SrapProtocol.SERVICE_UUID) {
                            hasMageneUuid = true
                            break
                        }
                    }
                }
                val matchesMagene = hasMageneUuid ||
                    name.contains("C506", ignoreCase = true) ||
                    name.contains("Magene", ignoreCase = true)
                if (matchesMagene && seen.add(addr)) {
                    log("Found: $name ($addr) RSSI=${result.rssi}")
                    val scanCb = this
                    mainHandler.post {
                        if (activeScanCallback !== scanCb) return@post
                        listeners.forEach { it.onDeviceFound(dev, name, result.rssi) }
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                val scanCb = this
                mainHandler.post {
                    if (activeScanCallback !== scanCb) return@post
                    scanTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    scanTimeoutRunnable = null
                    activeScanCallback = null
                    log("Scan failed with errorCode=$errorCode")
                    updateState(ConnState.DISCONNECTED, "Scan failed ($errorCode)")
                }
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
        stopScanInternal(resetState = true)
    }

    @SuppressLint("MissingPermission")
    private fun stopScanInternal(resetState: Boolean) {
        scanTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        scanTimeoutRunnable = null
        val cb = activeScanCallback
        activeScanCallback = null
        if (cb != null) {
            val ctx = appContext
            if (ctx != null) {
                try {
                    val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                    bm.adapter?.bluetoothLeScanner?.stopScan(cb)
                    log("Scan stopped")
                } catch (e: SecurityException) {
                    log("stopScan SecurityException: ${e.message}")
                }
            }
        }
        if (resetState && state == ConnState.SCANNING) {
            updateState(ConnState.DISCONNECTED, "Not connected")
        }
    }

    @SuppressLint("MissingPermission")
    fun connect(context: Context, device: BluetoothDevice, autoConnect: Boolean = false) {
        init(context)
        val ctx = appContext ?: return
        val action = Runnable {
            stopScanInternal(resetState = false)
            val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            if (bm.adapter?.isEnabled != true) {
                log("Cannot connect: Bluetooth is off")
                updateState(ConnState.DISCONNECTED, "Bluetooth is off")
                return@Runnable
            }

            disconnectImmediate()
            if (cachedLastAddress != device.address) {
                synchronized(prefsLock) {
                    cachedLastAddress = device.address
                    ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit().putString(KEY_LAST_ADDRESS, device.address).apply()
                }
            }

            try {
                val label = device.name ?: device.address
                val modeNote = if (autoConnect) " (passive)" else ""
                updateState(ConnState.CONNECTING, "Connecting to $label$modeNote...")
                log("Connecting to $label (${device.address})$modeNote")
                servicesDiscoveryStarted = false
                val gatt = device.connectGatt(ctx, autoConnect, gattCallback, BluetoothDevice.TRANSPORT_LE)
                if (gatt == null) {
                    log("ERROR: connectGatt returned null")
                    updateState(ConnState.DISCONNECTED, "Connection failed")
                } else {
                    bluetoothGatt = gatt
                }
            } catch (e: SecurityException) {
                log("ERROR: Bluetooth connect permission denied (${e.message})")
                updateState(ConnState.DISCONNECTED, "Permission denied")
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else mainHandler.post(action)
    }

    @SuppressLint("MissingPermission")
    fun reconnectLast(context: Context, autoConnect: Boolean = false): Boolean {
        init(context)
        val ctx = appContext ?: return false
        val addr = getLastAddress(ctx) ?: return false
        return try {
            val bm = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter = bm.adapter
            if (adapter == null || !adapter.isEnabled) {
                updateState(ConnState.DISCONNECTED, "Bluetooth is off")
                return false
            }
            val dev = adapter.getRemoteDevice(addr) ?: return false
            connect(ctx, dev, autoConnect = autoConnect)
            true
        } catch (e: SecurityException) {
            log("reconnectLast SecurityException: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun disconnectImmediate() {
        val wasSaving = fitDownloader?.isSaving == true
        val wasBleTransfer = fitDownloader?.isBleTransferActive == true ||
            agnssUploader?.isBusy == true ||
            pendingRideQueue.isNotEmpty()
        val wasListing = fitDownloader?.isListing == true

        pendingRideQueue.clear()
        batchTotal = 1
        batchCurrent = 1
        if (!wasSaving) {
            fitDownloader?.cancel(sendAbort = false)
        }
        agnssUploader?.cancel()
        clearQueueLocked()
        mtuTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        mtuTimeoutRunnable = null
        handshakeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        handshakeTimeoutRunnable = null
        servicesDiscoveryStarted = false
        cc05 = null
        cc06 = null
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
        if (wasBleTransfer && !wasSaving) {
            notifyError("Disconnected during transfer")
        } else if (wasListing) {
            notifyError("Disconnected while loading rides")
        }
    }

    fun disconnect(reason: String = "Disconnected") {
        val action = Runnable {
            disconnectImmediate()
            updateState(ConnState.DISCONNECTED, reason)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else mainHandler.post(action)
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
        enqueueCharWrite(SrapProtocol.CC05_CONTROL_UUID) {
            // Never log raw notification payload bytes to memory or clipboard
            log("TX NOTIFY [origin=${SrapProtocol.originLabel(origin)}] (${pkt.size}B)")
            writeCharacteristicNoResp(cc05, pkt)
        }
        return true
    }

    fun sendPhoneIncoming(caller: String): Boolean {
        val info = nodeInfo
        if (state != ConnState.READY || info == null) return false
        val pkt = SrapProtocol.buildPhoneIncoming(info.primaryNodeAddress, caller, negotiatedMtu)
        enqueueCharWrite(SrapProtocol.CC05_CONTROL_UUID) {
            // Never log raw caller ID bytes to memory or clipboard
            log("TX CALL INCOMING (${pkt.size}B)")
            writeCharacteristicNoResp(cc05, pkt)
        }
        return true
    }

    fun sendPhoneHangup(): Boolean {
        val info = nodeInfo
        if (state != ConnState.READY || info == null) return false
        val pkt = SrapProtocol.buildPhoneHangup(info.primaryNodeAddress)
        enqueueCharWrite(SrapProtocol.CC05_CONTROL_UUID) {
            log("TX CALL HANGUP (${pkt.size}B)")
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
        enqueueCharWrite(SrapProtocol.CC05_CONTROL_UUID) {
            log("TX TIME: ${SrapProtocol.bytesToHex(ts)}")
            writeCharacteristicNoResp(cc05, ts)
        }
        enqueueCharWrite(SrapProtocol.CC05_CONTROL_UUID) {
            log("TX TZ:   ${SrapProtocol.bytesToHex(tz)}")
            writeCharacteristicNoResp(cc05, tz)
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun setHighSpeedTransfer(enabled: Boolean) {
        val gatt = bluetoothGatt ?: return
        try {
            val priority = if (enabled) {
                BluetoothGatt.CONNECTION_PRIORITY_HIGH
            } else {
                BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
            }
            val ok = gatt.requestConnectionPriority(priority)
            log("BLE priority -> ${if (enabled) "HIGH" else "LOW_POWER"} (ok=$ok)")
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

    private fun notifyComplete(label: String, uri: Uri?, fileName: String?) {
        lastTransferState = TransferState.Complete(label, uri, fileName)
        mainHandler.post { listeners.forEach { it.onTransferComplete(label, uri, fileName, isReplay = false) } }
    }

    private fun notifyError(error: String) {
        lastTransferState = TransferState.Error(error)
        mainHandler.post { listeners.forEach { it.onTransferError(error, isReplay = false) } }
    }

    private fun formatBatchLabel(baseLabel: String): String =
        if (batchTotal > 1) "Ride $batchCurrent/$batchTotal • $baseLabel" else baseLabel

    private fun ensureFitDownloader(): C506FitDownloader? {
        val ctx = appContext ?: return null
        return fitDownloader ?: C506FitDownloader(
            context = ctx,
            log = { log(it) },
            sendControl = { pkt ->
                if (bluetoothGatt == null || cc05 == null) {
                    false
                } else {
                    enqueueCharWrite(SrapProtocol.CC05_CONTROL_UUID) {
                        writeCharacteristicNoResp(cc05, pkt)
                    }
                    true
                }
            },
            onProgress = { label, cur, total -> notifyProgress(formatBatchLabel(label), cur, total) },
            onSaved = { path, uri, size ->
                log("DOWNLOAD COMPLETE: $path ($size bytes)")
                val fileName = File(path).name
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
        if (isTransferBusy) {
            log("Cannot list rides: transfer already in progress")
            return false
        }
        val dl = ensureFitDownloader() ?: return false
        dl.listRides(info.primaryNodeAddress, fileType) { files ->
            log("Found ${files.size} ride file(s): $files")
            mainHandler.post { onResult?.invoke(files) }
        }
        return true
    }

    fun syncNewRides(context: Context): ActionResult {
        init(context)
        val ctx = appContext ?: return ActionResult.NOT_CONNECTED
        if (state != ConnState.READY || nodeInfo == null) return ActionResult.NOT_CONNECTED
        if (isTransferBusy) return ActionResult.BUSY
        notifyProgress("Checking for new rides...", 0, 1)
        val started = requestRideList(SrapProtocol.FILE_TYPE_FIT) { files ->
            syncIoExecutor.execute {
                val localNames = C506FitDownloader.listDownloadedFileNames(ctx)
                val newFiles = C506FitDownloader.sortRidesNewestFirst(
                    files.filter { key -> !localNames.contains(C506FitDownloader.normalizeFitName(key)) }
                )
                mainHandler.post {
                    if (state != ConnState.READY) {
                        notifyError("Disconnected while checking rides")
                    } else if (newFiles.isEmpty()) {
                        notifyComplete("All caught up — no new rides", null, null)
                    } else if (!downloadRideQueue(newFiles, SrapProtocol.FILE_TYPE_FIT)) {
                        notifyError("Could not start ride downloads")
                    }
                }
            }
        }
        if (!started) {
            notifyError("Could not request ride list")
            return ActionResult.BUSY
        }
        return ActionResult.STARTED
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
        if (isTransferBusy) {
            log("Cannot download rides: transfer already in progress")
            return false
        }
        val dl = ensureFitDownloader() ?: return false
        pendingRideQueue.clear()
        pendingRideQueue.addAll(fileNames.drop(1))
        pendingRideType = fileType
        batchTotal = fileNames.size
        batchCurrent = 1
        setHighSpeedTransfer(true)
        val first = fileNames.first()
        notifyProgress(formatBatchLabel("Requesting $first..."), 0, 1)
        dl.downloadRide(info.primaryNodeAddress, first, fileType)
        return true
    }

    fun uploadAgnss(fileName: String, bytes: ByteArray): Boolean {
        val info = nodeInfo
        if (state != ConnState.READY || info == null) {
            log("Cannot upload AGNSS: not ready")
            return false
        }
        if (isTransferBusy) {
            log("Cannot upload AGNSS: transfer already in progress")
            return false
        }
        if (bytes.isEmpty()) {
            notifyError("Selected AGNSS file is empty")
            return false
        }
        if (bytes.size > C506AgnssUploader.MAX_AGNSS_BYTES) {
            notifyError("AGNSS file exceeds ${C506AgnssUploader.MAX_AGNSS_BYTES / (1024 * 1024)} MB limit")
            return false
        }
        batchTotal = 1
        batchCurrent = 1
        setHighSpeedTransfer(true)
        notifyProgress("Starting AGNSS upload...", 0, 1)
        val uploader = agnssUploader ?: C506AgnssUploader(
            log = { log(it) },
            sendControl = { pkt ->
                enqueueCharWrite(SrapProtocol.CC05_CONTROL_UUID) {
                    writeCharacteristicNoResp(cc05, pkt)
                }
            },
            sendBulk = { pkt, onSent ->
                val targetUuid = (cc06 ?: cc05)?.uuid ?: SrapProtocol.CC06_BULK_UUID
                enqueueGattOp(
                    GattOp(
                        kind = GattOpKind.CHARACTERISTIC_WRITE,
                        uuid = targetUuid,
                        tag = TAG_AGNSS_BULK,
                        onComplete = onSent,
                        execute = { writeCharacteristicNoResp(cc06 ?: cc05, pkt) }
                    )
                )
            },
            onProgress = { cur, total -> notifyProgress("Uploading AGNSS", cur, total) },
            onComplete = {
                setHighSpeedTransfer(false)
                log("AGNSS SYNC COMPLETE")
                notifyComplete("AGNSS upload complete", null, null)
            },
            onError = { err ->
                cancelQueuedOpsByTag(TAG_AGNSS_BULK)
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
        fitDownloader?.cancel(sendAbort = true)
        agnssUploader?.cancel()
        cancelQueuedOpsByTag(TAG_AGNSS_BULK)
        log("Transfer cancelled by user")
        notifyError("Cancelled")
    }

    private fun clearQueueLocked() {
        gattOpTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        gattOpTimeoutRunnable = null
        activeGattOp = null
        gattQueue.clear()
        gattQueueBusy = false
    }

    private fun cancelQueuedOpsByTag(tag: String) {
        val action = Runnable {
            val it = gattQueue.iterator()
            while (it.hasNext()) {
                if (it.next().tag == tag) it.remove()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) action.run() else mainHandler.post(action)
    }

    private fun enqueueCharWrite(uuid: UUID, execute: () -> Boolean) {
        enqueueGattOp(GattOp(GattOpKind.CHARACTERISTIC_WRITE, uuid, execute = execute))
    }

    private fun enqueueGattOp(op: GattOp) {
        mainHandler.post {
            gattQueue.addLast(op)
            drainQueueLocked()
        }
    }

    private fun drainQueueLocked() {
        if (gattQueueBusy) return
        val op = gattQueue.removeFirstOrNull() ?: return
        gattQueueBusy = true
        activeGattOp = op
        val started = try {
            op.execute()
        } catch (e: Exception) {
            log("GATT op error: ${e.message}")
            false
        }
        if (!started) {
            activeGattOp = null
            gattQueueBusy = false
            op.onComplete?.invoke(false)
            drainQueueLocked()
        } else {
            val timeout = Runnable {
                if (activeGattOp !== op) return@Runnable
                log("GATT op timeout — advancing queue")
                gattOpTimeoutRunnable = null
                activeGattOp = null
                gattQueueBusy = false
                op.onComplete?.invoke(false)
                drainQueueLocked()
            }
            gattOpTimeoutRunnable = timeout
            mainHandler.postDelayed(timeout, GATT_OP_TIMEOUT_MS)
        }
    }

    private fun completeActiveOpLocked(expectedKind: GattOpKind, uuid: UUID, success: Boolean) {
        val op = activeGattOp ?: return
        if (op.kind != expectedKind || op.uuid != uuid) return
        gattOpTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        gattOpTimeoutRunnable = null
        activeGattOp = null
        gattQueueBusy = false
        op.onComplete?.invoke(success)
        drainQueueLocked()
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristicNoResp(char: BluetoothGattCharacteristic?, data: ByteArray): Boolean {
        val gatt = bluetoothGatt ?: return false
        if (char == null) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(char, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) ==
                    android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                char.value = data
                char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(char)
            }
        } catch (e: SecurityException) {
            log("writeCharacteristic SecurityException: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotify(gatt: BluetoothGatt, char: BluetoothGattCharacteristic) {
        val charUuid = char.uuid
        enqueueGattOp(
            GattOp(
                kind = GattOpKind.DESCRIPTOR_WRITE,
                uuid = charUuid,
                onComplete = { ok ->
                    if (!ok && gatt === bluetoothGatt && state == ConnState.HANDSHAKING) {
                        log("ERROR: Failed to enable notifications on $charUuid")
                        disconnect("Notification setup failed")
                    }
                },
                execute = {
                    if (gatt !== bluetoothGatt) return@GattOp false
                    try {
                        gatt.setCharacteristicNotification(char, true)
                        val cccd = char.getDescriptor(SrapProtocol.CCCD_UUID) ?: return@GattOp false
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                                android.bluetooth.BluetoothStatusCodes.SUCCESS
                        } else {
                            @Suppress("DEPRECATION")
                            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            @Suppress("DEPRECATION")
                            gatt.writeDescriptor(cccd)
                        }
                    } catch (e: SecurityException) {
                        log("enableNotify SecurityException: ${e.message}")
                        false
                    }
                }
            )
        )
    }

    @SuppressLint("MissingPermission")
    private fun startServiceDiscoveryOnce(gatt: BluetoothGatt) {
        mainHandler.post {
            if (gatt !== bluetoothGatt || servicesDiscoveryStarted) return@post
            mtuTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            mtuTimeoutRunnable = null
            servicesDiscoveryStarted = true
            try {
                if (!gatt.discoverServices()) {
                    log("discoverServices returned false")
                    disconnect()
                }
            } catch (e: SecurityException) {
                log("discoverServices SecurityException: ${e.message}")
                disconnect()
            }
        }
    }

    private fun armHandshakeTimeout(gatt: BluetoothGatt) {
        handshakeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable {
            handshakeTimeoutRunnable = null
            if (gatt === bluetoothGatt && state == ConnState.HANDSHAKING) {
                log("Handshake timed out — disconnecting")
                disconnect("Handshake timeout")
            }
        }
        handshakeTimeoutRunnable = r
        mainHandler.postDelayed(r, HANDSHAKE_TIMEOUT_MS)
    }

    @SuppressLint("MissingPermission")
    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.post {
                if (gatt !== bluetoothGatt) {
                    try { gatt.close() } catch (_: SecurityException) {}
                    return@post
                }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("Connection state error: status=$status newState=$newState")
                    disconnectImmediate()
                    updateState(ConnState.DISCONNECTED, "Connection error ($status)")
                    return@post
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    log("Connected! Requesting MTU 512...")
                    updateState(ConnState.HANDSHAKING, "Negotiating MTU...")
                    armHandshakeTimeout(gatt)
                    try {
                        if (!gatt.requestMtu(512)) {
                            log("requestMtu returned false, discovering services...")
                            startServiceDiscoveryOnce(gatt)
                        } else {
                            val fallback = Runnable {
                                if (gatt === bluetoothGatt && !servicesDiscoveryStarted) {
                                    log("MTU callback timed out, proceeding with MTU=$negotiatedMtu")
                                    startServiceDiscoveryOnce(gatt)
                                }
                            }
                            mtuTimeoutRunnable = fallback
                            mainHandler.postDelayed(fallback, MTU_TIMEOUT_MS)
                        }
                    } catch (e: SecurityException) {
                        log("requestMtu SecurityException: ${e.message}")
                        disconnectImmediate()
                        updateState(ConnState.DISCONNECTED, "Permission denied")
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    log("Device disconnected")
                    disconnectImmediate()
                    updateState(ConnState.DISCONNECTED, "Disconnected")
                }
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            mainHandler.post {
                if (gatt !== bluetoothGatt) return@post
                negotiatedMtu = if (status == BluetoothGatt.GATT_SUCCESS) mtu else 23
                log("MTU changed: mtu=$negotiatedMtu (status=$status). Discovering services...")
                startServiceDiscoveryOnce(gatt)
            }
        }

        override fun onPhyUpdate(gatt: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            mainHandler.post {
                if (gatt !== bluetoothGatt) return@post
                log("BLE PHY updated: tx=${phyLabel(txPhy)} rx=${phyLabel(rxPhy)} (status=$status)")
            }
        }

        private fun phyLabel(phy: Int): String = when (phy) {
            BluetoothDevice.PHY_LE_1M -> "1M"
            BluetoothDevice.PHY_LE_2M -> "2M"
            BluetoothDevice.PHY_LE_CODED -> "Coded"
            else -> "$phy"
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            mainHandler.post {
                if (gatt !== bluetoothGatt) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("Service discovery failed: status=$status")
                    disconnectImmediate()
                    updateState(ConnState.DISCONNECTED, "Service discovery failed")
                    return@post
                }
                val svc = gatt.getService(SrapProtocol.SERVICE_UUID)
                if (svc == null) {
                    log("ERROR: Magene service ${SrapProtocol.SERVICE_UUID} not found")
                    disconnectImmediate()
                    updateState(ConnState.DISCONNECTED, "Magene service not found")
                    return@post
                }
                cc05 = svc.getCharacteristic(SrapProtocol.CC05_CONTROL_UUID)
                cc06 = svc.getCharacteristic(SrapProtocol.CC06_BULK_UUID)
                log("Found CC05=${cc05 != null} CC06=${cc06 != null}")

                if (cc05 == null) {
                    log("ERROR: CC05 characteristic missing (is this an older non-SRAP model?)")
                    disconnectImmediate()
                    updateState(ConnState.DISCONNECTED, "Unsupported device")
                    return@post
                }
                enableNotify(gatt, cc05!!)
                cc06?.let { enableNotify(gatt, it) }
                armHandshakeTimeout(gatt)
                enqueueCharWrite(SrapProtocol.CC05_CONTROL_UUID) {
                    if (gatt !== bluetoothGatt) return@enqueueCharWrite false
                    val req = SrapProtocol.buildReadNodeBasicInfo(0)
                    log("TX HANDSHAKE: ${SrapProtocol.bytesToHex(req)}")
                    writeCharacteristicNoResp(cc05, req)
                }
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            val uuid = descriptor.characteristic.uuid
            mainHandler.post {
                if (gatt !== bluetoothGatt) return@post
                log("Descriptor write ${uuid.toString().substring(4, 8)} status=$status")
                completeActiveOpLocked(GattOpKind.DESCRIPTOR_WRITE, uuid, status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            val uuid = characteristic.uuid
            mainHandler.post {
                if (gatt !== bluetoothGatt) return@post
                completeActiveOpLocked(GattOpKind.CHARACTERISTIC_WRITE, uuid, status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                val copy = characteristic.value?.copyOf() ?: return
                val uuid = characteristic.uuid
                mainHandler.post {
                    if (gatt !== bluetoothGatt) return@post
                    handleIncomingPacket(uuid, copy)
                }
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            val copy = value.copyOf()
            val uuid = characteristic.uuid
            mainHandler.post {
                if (gatt !== bluetoothGatt) return@post
                handleIncomingPacket(uuid, copy)
            }
        }
    }

    private fun handleIncomingPacket(uuid: UUID, data: ByteArray) {
        val shortUuid = uuid.toString().substring(4, 8).uppercase(Locale.US)
        val isBulk = data.size >= 4 && data[2] == SrapProtocol.RES_SYSTEM && data[3] == SrapProtocol.PAGE_COMMON_FILE
        if (!isBulk && listeners.size > 1) {
            log("RX $shortUuid (${data.size}B): ${SrapProtocol.bytesToHex(data)}")
        }
        if (fitDownloader?.handlePacket(data) == true) {
            return
        }
        if (agnssUploader?.handlePacket(data) == true) {
            return
        }
        if (state == ConnState.HANDSHAKING) {
            SrapProtocol.parseNodeBasicInfo(data)?.let { info ->
                handshakeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                handshakeTimeoutRunnable = null
                nodeInfo = info
                log("HANDSHAKE OK: nodeAddr=0x%02X nodeId=%d fw=%s mtu=%d".format(
                    Locale.US, info.primaryNodeAddress, info.nodeId, info.firmwareVersion, negotiatedMtu
                ))
                updateState(
                    ConnState.READY,
                    "Connected • addr=0x%02X • FW %s • MTU %d".format(
                        Locale.US, info.primaryNodeAddress, info.firmwareVersion, negotiatedMtu
                    )
                )
                // Use low-power connection interval while idle relaying notifications
                setHighSpeedTransfer(false)
                if (appContext?.let { isAutoSyncTimeEnabled(it) } == true) {
                    log("Auto-syncing time after connect")
                    syncTime()
                }
            }
        }
    }
}
