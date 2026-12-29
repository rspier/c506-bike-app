package com.example.c506bridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator

class MainActivity : AppCompatActivity(), C506BleManager.Listener {

    private lateinit var toolbar: MaterialToolbar
    private lateinit var cardSetup: MaterialCardView
    private lateinit var btnBlePerms: MaterialButton
    private lateinit var btnNotifAccess: MaterialButton
    private lateinit var viewStatusDot: View
    private lateinit var tvStatusHeadline: TextView
    private lateinit var tvStatusDetail: TextView
    private lateinit var btnConnectToggle: MaterialButton
    private lateinit var switchForward: MaterialSwitch
    private lateinit var switchAutoSyncTime: MaterialSwitch
    private lateinit var layoutTransferProgress: View
    private lateinit var tvTransferStatus: TextView
    private lateinit var progressTransfer: LinearProgressIndicator
    private lateinit var btnShareRide: MaterialButton
    private lateinit var btnCancelTransfer: MaterialButton
    private lateinit var cardDebugLog: MaterialCardView
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView
    private var lastSavedRideUri: Uri? = null
    private var lastSavedRideName: String? = null

    private val foundDevices = mutableListOf<BluetoothDevice>()
    private val foundLabels = mutableListOf<String>()
    private var deviceAdapter: ArrayAdapter<String>? = null
    private var deviceDialog: AlertDialog? = null
    private var rideListDialog: AlertDialog? = null
    private var appFilterDialog: AlertDialog? = null
    private var iconProbeDialog: AlertDialog? = null
    private var nextProbeOrigin: Int = 1

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        Toast.makeText(
            this,
            if (allGranted) "Bluetooth permissions granted" else "Some permissions denied",
            Toast.LENGTH_SHORT
        ).show()
        refreshSetupCard()
    }

    private val agnssPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@registerForActivityResult
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@registerForActivityResult
            val name = "${System.currentTimeMillis()}__agnss.bin"
            val started = C506BleManager.uploadAgnss(name, bytes)
            Toast.makeText(
                this,
                if (started) "Uploading AGNSS (${bytes.size} B)..." else "Connect to C506 first",
                Toast.LENGTH_SHORT
            ).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Failed to read file: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        C506BleManager.init(applicationContext)

        toolbar = findViewById(R.id.toolbar)
        cardSetup = findViewById(R.id.cardSetup)
        btnBlePerms = findViewById(R.id.btnBlePerms)
        btnNotifAccess = findViewById(R.id.btnNotifAccess)
        viewStatusDot = findViewById(R.id.viewStatusDot)
        tvStatusHeadline = findViewById(R.id.tvStatusHeadline)
        tvStatusDetail = findViewById(R.id.tvStatusDetail)
        btnConnectToggle = findViewById(R.id.btnConnectToggle)
        switchForward = findViewById(R.id.switchForward)
        switchAutoSyncTime = findViewById(R.id.switchAutoSyncTime)
        layoutTransferProgress = findViewById(R.id.layoutTransferProgress)
        tvTransferStatus = findViewById(R.id.tvTransferStatus)
        progressTransfer = findViewById(R.id.progressTransfer)
        btnShareRide = findViewById(R.id.btnShareRide)
        btnCancelTransfer = findViewById(R.id.btnCancelTransfer)
        cardDebugLog = findViewById(R.id.cardDebugLog)
        tvLog = findViewById(R.id.tvLog)
        scrollLog = findViewById(R.id.scrollLog)

        scrollLog.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }

        val rootLayout = findViewById<View>(R.id.rootLayout)
        val tvBuildFooter = findViewById<TextView>(R.id.tvBuildFooter)
        tvBuildFooter.text =
            "v${BuildConfig.VERSION_NAME} (${BuildConfig.GIT_HASH}) • ${BuildConfig.BUILD_TIME}"

        val baseFooterBottom = tvBuildFooter.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(bars.left, 0, bars.right, 0)
            toolbar.setPadding(toolbar.paddingLeft, bars.top, toolbar.paddingRight, toolbar.paddingBottom)
            tvBuildFooter.setPadding(
                tvBuildFooter.paddingLeft,
                tvBuildFooter.paddingTop,
                tvBuildFooter.paddingRight,
                baseFooterBottom + bars.bottom
            )
            windowInsets
        }

        setupToolbarMenu()

        switchForward.setOnCheckedChangeListener { _, isChecked ->
            C506BleManager.setForwardingEnabled(this, isChecked)
        }
        switchAutoSyncTime.setOnCheckedChangeListener { _, isChecked ->
            C506BleManager.setAutoSyncTimeEnabled(this, isChecked)
        }
        btnShareRide.setOnClickListener {
            shareLastRide()
        }
        btnCancelTransfer.setOnClickListener {
            C506BleManager.cancelTransfer()
        }

        btnBlePerms.setOnClickListener { requestBlePermissions() }
        btnNotifAccess.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        btnConnectToggle.setOnClickListener {
            when (C506BleManager.state) {
                C506BleManager.ConnState.DISCONNECTED -> {
                    if (!hasBlePermissions()) {
                        requestBlePermissions()
                        return@setOnClickListener
                    }
                    foundDevices.clear()
                    foundLabels.clear()
                    deviceAdapter?.notifyDataSetChanged()
                    deviceDialog?.dismiss()
                    deviceDialog = null
                    C506BleManager.startScan(this)
                }
                C506BleManager.ConnState.SCANNING -> {
                    C506BleManager.stopScan()
                }
                else -> {
                    C506ForegroundService.stop(this)
                }
            }
        }

        findViewById<MaterialButton>(R.id.btnAppFilter).setOnClickListener {
            showAppFilterDialog()
        }
        findViewById<MaterialButton>(R.id.btnSyncTime).setOnClickListener {
            if (C506BleManager.syncTime()) {
                Toast.makeText(this, "Time synced to C506", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Connect to your C506 first", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.btnListRides).setOnClickListener {
            val started = C506BleManager.requestRideList(SrapProtocol.FILE_TYPE_FIT) { files ->
                if (isFinishing || isDestroyed) return@requestRideList
                if (files.isEmpty()) {
                    Toast.makeText(this, "No rides found on C506", Toast.LENGTH_SHORT).show()
                    return@requestRideList
                }
                val localNames = C506FitDownloader.listDownloadedFileNames(this)
                val newFiles = files.filter { key ->
                    !localNames.contains(C506FitDownloader.normalizeFitName(key))
                }
                val labels = files.map { key ->
                    val saved = localNames.contains(C506FitDownloader.normalizeFitName(key))
                    if (saved) "$key  (saved)" else key
                }.toTypedArray()

                rideListDialog?.dismiss()
                val builder = AlertDialog.Builder(this)
                    .setTitle("Download Rides (.fit)")
                    .setItems(labels) { _, which ->
                        val name = files[which]
                        Toast.makeText(this, "Downloading $name...", Toast.LENGTH_SHORT).show()
                        C506BleManager.downloadRide(name, SrapProtocol.FILE_TYPE_FIT)
                    }
                    .setNegativeButton("Close", null)
                    .setOnDismissListener { rideListDialog = null }
                if (newFiles.isNotEmpty()) {
                    builder.setNeutralButton("Download New (${newFiles.size})") { _, _ ->
                        Toast.makeText(this, "Downloading ${newFiles.size} new ride(s)...", Toast.LENGTH_SHORT).show()
                        C506BleManager.downloadRideQueue(newFiles, SrapProtocol.FILE_TYPE_FIT)
                    }
                }
                rideListDialog = builder.show()
            }
            if (!started) {
                Toast.makeText(this, "Connect to your C506 first", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<MaterialButton>(R.id.btnCopyLog).setOnClickListener {
            val text = tvLog.text?.toString().orEmpty()
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("C506 Debug Log", text))
            Toast.makeText(this, "Debug log copied", Toast.LENGTH_SHORT).show()
        }
        findViewById<MaterialButton>(R.id.btnClearLog).setOnClickListener {
            C506BleManager.clearLog()
            tvLog.text = ""
        }
        findViewById<MaterialButton>(R.id.btnHideLog).setOnClickListener {
            setDebugLogVisible(false)
        }
    }

    private fun setupToolbarMenu() {
        toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.menu_test_notify -> {
                    val ok = C506BleManager.sendNotification(
                        SrapProtocol.ORIGIN_OTHER,
                        "C506 Bridge",
                        "CB: Test alert OK"
                    )
                    Toast.makeText(
                        this,
                        if (ok) "Test notification sent" else "Connect to your C506 first",
                        Toast.LENGTH_SHORT
                    ).show()
                    true
                }
                R.id.menu_probe_icons -> {
                    if (C506BleManager.state != C506BleManager.ConnState.READY) {
                        Toast.makeText(this, "Connect to your C506 first", Toast.LENGTH_SHORT).show()
                    } else {
                        showIconProbeDialog()
                    }
                    true
                }
                R.id.menu_upload_agnss -> {
                    if (C506BleManager.state != C506BleManager.ConnState.READY) {
                        Toast.makeText(this, "Connect to your C506 first", Toast.LENGTH_SHORT).show()
                    } else {
                        agnssPickerLauncher.launch(arrayOf("*/*"))
                    }
                    true
                }
                R.id.menu_notif_access -> {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                    true
                }
                R.id.menu_ble_perms -> {
                    requestBlePermissions()
                    true
                }
                R.id.menu_toggle_log -> {
                    setDebugLogVisible(cardDebugLog.visibility != View.VISIBLE)
                    true
                }
                R.id.menu_clear_log -> {
                    C506BleManager.clearLog()
                    tvLog.text = ""
                    Toast.makeText(this, "Debug log cleared", Toast.LENGTH_SHORT).show()
                    true
                }
                else -> false
            }
        }
    }

    private fun setDebugLogVisible(visible: Boolean) {
        cardDebugLog.visibility = if (visible) View.VISIBLE else View.GONE
        toolbar.menu.findItem(R.id.menu_toggle_log)?.title =
            if (visible) "Hide Debug Log" else "Show Debug Log"
        if (visible) {
            scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun refreshSetupCard() {
        val btOk = hasBlePermissions()
        val notifOk = hasNotificationAccess()
        cardSetup.visibility = if (btOk && notifOk) View.GONE else View.VISIBLE
        btnBlePerms.isEnabled = !btOk
        btnBlePerms.text = if (btOk) "Bluetooth OK" else "Bluetooth"
        btnNotifAccess.isEnabled = !notifOk
        btnNotifAccess.text = if (notifOk) "Notifications OK" else "Notifications"
    }

    private fun hasNotificationAccess(): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)

    override fun onStart() {
        super.onStart()
        switchForward.isChecked = C506BleManager.isForwardingEnabled(this)
        switchAutoSyncTime.isChecked = C506BleManager.isAutoSyncTimeEnabled(this)
        refreshSetupCard()
        tvLog.text = ""
        C506BleManager.addListener(this)
    }

    override fun onResume() {
        super.onResume()
        refreshSetupCard()
    }

    override fun onStop() {
        deviceDialog?.dismiss()
        deviceDialog = null
        rideListDialog?.dismiss()
        rideListDialog = null
        appFilterDialog?.dismiss()
        appFilterDialog = null
        iconProbeDialog?.dismiss()
        iconProbeDialog = null
        C506BleManager.removeListener(this)
        super.onStop()
    }

    override fun onStateChanged(state: C506BleManager.ConnState, detail: String) {
        val (dotColor, headline, subtitle, buttonLabel) = when (state) {
            C506BleManager.ConnState.DISCONNECTED -> Quad(
                Color.parseColor("#9CA3AF"),
                "Not connected",
                "Tap Connect to pair with your Magene C506.",
                "Connect"
            )
            C506BleManager.ConnState.SCANNING -> Quad(
                Color.parseColor("#F59E0B"),
                "Searching...",
                "Make sure your C506 is awake and nearby.",
                "Cancel"
            )
            C506BleManager.ConnState.CONNECTING -> Quad(
                Color.parseColor("#F59E0B"),
                "Connecting...",
                detail,
                "Disconnect"
            )
            C506BleManager.ConnState.HANDSHAKING -> Quad(
                Color.parseColor("#F59E0B"),
                "Setting up...",
                "Reading device info from C506.",
                "Disconnect"
            )
            C506BleManager.ConnState.READY -> {
                val info = C506BleManager.nodeInfo
                val sub = if (info != null) {
                    "Firmware ${info.firmwareVersion} • Auto-reconnect active"
                } else {
                    detail
                }
                Quad(Color.parseColor("#10B981"), "Connected", sub, "Disconnect")
            }
        }
        viewStatusDot.background?.mutate()?.let { DrawableCompat.setTint(it, dotColor) }
        tvStatusHeadline.text = headline
        tvStatusDetail.text = subtitle
        btnConnectToggle.text = buttonLabel
    }

    override fun onLogLine(line: String) {
        if (tvLog.text.isEmpty()) {
            tvLog.text = line
        } else {
            tvLog.append("\n$line")
        }
        if (cardDebugLog.visibility == View.VISIBLE) {
            scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
        }
    }

    override fun onTransferProgress(label: String, current: Int, total: Int) {
        layoutTransferProgress.visibility = View.VISIBLE
        btnShareRide.visibility = View.GONE
        btnCancelTransfer.visibility = View.VISIBLE
        tvTransferStatus.text = if (total > 0) "$label ($current/$total)" else label
        progressTransfer.visibility = View.VISIBLE
        if (total > 1) {
            progressTransfer.isIndeterminate = false
            progressTransfer.max = total
            progressTransfer.setProgressCompat(current.coerceIn(0, total), true)
        } else {
            progressTransfer.isIndeterminate = true
        }
    }

    override fun onTransferComplete(label: String, savedUri: Uri?, savedName: String?) {
        layoutTransferProgress.visibility = View.VISIBLE
        progressTransfer.visibility = View.GONE
        btnCancelTransfer.visibility = View.GONE
        tvTransferStatus.text = label
        if (savedUri != null) {
            lastSavedRideUri = savedUri
            lastSavedRideName = savedName
            btnShareRide.text = if (!savedName.isNullOrBlank()) "Share $savedName" else "Share Ride (.fit)"
            btnShareRide.visibility = View.VISIBLE
        }
        Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
    }

    override fun onTransferError(error: String) {
        layoutTransferProgress.visibility = View.VISIBLE
        progressTransfer.visibility = View.GONE
        btnCancelTransfer.visibility = View.GONE
        btnShareRide.visibility = View.GONE
        tvTransferStatus.text = "Transfer failed: $error"
        Toast.makeText(this, error, Toast.LENGTH_LONG).show()
    }

    private fun shareLastRide() {
        val uri = lastSavedRideUri ?: return
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/octet-stream"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, lastSavedRideName ?: "Ride.fit")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(shareIntent, "Share Ride (.fit)"))
        } catch (e: Exception) {
            Toast.makeText(this, "No app available to share: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("MissingPermission")
    override fun onDeviceFound(device: BluetoothDevice, name: String, rssi: Int) {
        if (isFinishing || isDestroyed) return
        foundDevices.add(device)
        foundLabels.add("$name (${device.address})  [$rssi dBm]")

        if (deviceDialog == null) {
            val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, foundLabels)
            deviceAdapter = adapter
            deviceDialog = AlertDialog.Builder(this)
                .setTitle("Select Your C506")
                .setAdapter(adapter) { dialog, which ->
                    dialog.dismiss()
                    deviceDialog = null
                    foundDevices.getOrNull(which)?.let {
                        C506BleManager.connect(this, it)
                        C506ForegroundService.start(this, autoConnect = false)
                    }
                }
                .setNegativeButton("Cancel") { dialog, _ ->
                    dialog.dismiss()
                    deviceDialog = null
                    C506BleManager.stopScan()
                }
                .setOnCancelListener {
                    deviceDialog = null
                }
                .show()
        } else {
            deviceAdapter?.notifyDataSetChanged()
        }
    }

    private fun requiredBlePermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS
        )
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT
        )
        else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    private fun hasBlePermissions(): Boolean =
        requiredBlePermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun showAppFilterDialog() {
        val pm = packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val pkgSet = linkedSetOf<String>()
        pkgSet.addAll(C506BleManager.getSeenApps(this))
        pkgSet.addAll(C506BleManager.getMutedApps(this))
        pm.queryIntentActivities(launcherIntent, 0).forEach { ri ->
            ri.activityInfo?.packageName?.let { pkgSet.add(it) }
        }
        pkgSet.remove(packageName)

        if (pkgSet.isEmpty()) {
            Toast.makeText(this, "No apps found yet", Toast.LENGTH_SHORT).show()
            return
        }

        val muted = C506BleManager.getMutedApps(this)
        val entries = pkgSet.map { pkg ->
            val label = NotificationFormatter.getAppLabel(this, pkg).ifBlank { pkg }
            pkg to label
        }.sortedBy { it.second.lowercase() }

        val labels = entries.map { it.second }.toTypedArray()
        val checked = entries.map { !muted.contains(it.first) }.toBooleanArray()

        appFilterDialog?.dismiss()
        appFilterDialog = AlertDialog.Builder(this)
            .setTitle("Forward Notifications From")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                val pkg = entries[which].first
                C506BleManager.setAppMuted(this, pkg, !isChecked)
            }
            .setPositiveButton("Done", null)
            .setOnDismissListener { appFilterDialog = null }
            .show()
    }

    private fun showIconProbeDialog() {
        val maxOrigin = 20
        val items = mutableListOf<String>()
        for (i in 1..maxOrigin) {
            items.add("$i: ${SrapProtocol.originLabel(i.toByte())}")
        }
        items.add("Incoming Call Test")
        items.add("Call Hangup Test")
        items.add("Test Emoji (raw)")

        iconProbeDialog?.dismiss()
        iconProbeDialog = AlertDialog.Builder(this)
            .setTitle("Probe C506 Icons & Call Banner")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    maxOrigin -> {
                        C506BleManager.sendPhoneIncoming("Test Caller")
                        Toast.makeText(this, "Sent incoming call test", Toast.LENGTH_SHORT).show()
                    }
                    maxOrigin + 1 -> {
                        C506BleManager.sendPhoneHangup()
                        Toast.makeText(this, "Sent hangup test", Toast.LENGTH_SHORT).show()
                    }
                    maxOrigin + 2 -> {
                        C506BleManager.sendNotification(
                            SrapProtocol.ORIGIN_OTHER,
                            "Emoji",
                            "Hi 😀🚴❤️👍🔥🎉",
                            sanitize = false
                        )
                        Toast.makeText(this, "Sent raw emoji test", Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        val originId = (which + 1).toByte()
                        val label = SrapProtocol.originLabel(originId)
                        C506BleManager.sendNotification(
                            originId,
                            "Origin $originId",
                            "Testing icon: $label"
                        )
                        nextProbeOrigin = if (originId >= maxOrigin) 1 else originId + 1
                    }
                }
            }
            .setNeutralButton("Send #$nextProbeOrigin") { _, _ ->
                val originId = nextProbeOrigin.toByte()
                val label = SrapProtocol.originLabel(originId)
                C506BleManager.sendNotification(
                    originId,
                    "Origin $originId",
                    "Testing icon: $label"
                )
                nextProbeOrigin = if (nextProbeOrigin >= maxOrigin) 1 else nextProbeOrigin + 1
                showIconProbeDialog()
            }
            .setNegativeButton("Close", null)
            .setOnDismissListener { iconProbeDialog = null }
            .show()
    }

    private fun requestBlePermissions() {
        permLauncher.launch(requiredBlePermissions())
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
