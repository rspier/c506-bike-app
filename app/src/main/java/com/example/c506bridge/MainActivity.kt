package com.example.c506bridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.ArrayAdapter
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch

class MainActivity : AppCompatActivity(), C506BleManager.Listener {

    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView
    private lateinit var switchForward: MaterialSwitch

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

        tvStatus = findViewById(R.id.tvStatus)
        tvLog = findViewById(R.id.tvLog)
        scrollLog = findViewById(R.id.scrollLog)
        switchForward = findViewById(R.id.switchForward)
        findViewById<TextView>(R.id.tvBuildFooter).text =
            "v${BuildConfig.VERSION_NAME} (${BuildConfig.GIT_HASH}) • ${BuildConfig.BUILD_TIME}"

        switchForward.setOnCheckedChangeListener { _, isChecked ->
            C506BleManager.setForwardingEnabled(this, isChecked)
        }

        findViewById<MaterialButton>(R.id.btnBlePerms).setOnClickListener {
            requestBlePermissions()
        }
        findViewById<MaterialButton>(R.id.btnNotifAccess).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        findViewById<MaterialButton>(R.id.btnScan).setOnClickListener {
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
        findViewById<MaterialButton>(R.id.btnDisconnect).setOnClickListener {
            C506ForegroundService.stop(this)
        }
        findViewById<MaterialButton>(R.id.btnTestNotify).setOnClickListener {
            val ok = C506BleManager.sendNotification(
                SrapProtocol.ORIGIN_OTHER,
                "C506 Bridge",
                "Offline test notification OK"
            )
            if (!ok) {
                Toast.makeText(this, "Connect to C506 first", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.btnSyncTime).setOnClickListener {
            if (!C506BleManager.syncTime()) {
                Toast.makeText(this, "Connect to C506 first", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.btnListRides).setOnClickListener {
            val started = C506BleManager.requestRideList(SrapProtocol.FILE_TYPE_FIT) { files ->
                if (isFinishing || isDestroyed) return@requestRideList
                if (files.isEmpty()) {
                    Toast.makeText(this, "No FIT rides found on C506", Toast.LENGTH_SHORT).show()
                    return@requestRideList
                }
                rideListDialog?.dismiss()
                rideListDialog = AlertDialog.Builder(this)
                    .setTitle("Download Ride (.fit)")
                    .setItems(files.toTypedArray()) { _, which ->
                        val name = files[which]
                        Toast.makeText(this, "Downloading $name...", Toast.LENGTH_SHORT).show()
                        C506BleManager.downloadRide(name, SrapProtocol.FILE_TYPE_FIT)
                    }
                    .setNegativeButton("Close", null)
                    .setOnDismissListener { rideListDialog = null }
                    .show()
            }
            if (!started) {
                Toast.makeText(this, "Connect to C506 first (or wait for transfer)", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.btnUploadAgnss).setOnClickListener {
            if (C506BleManager.state != C506BleManager.ConnState.READY) {
                Toast.makeText(this, "Connect to C506 first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            agnssPickerLauncher.launch(arrayOf("*/*"))
        }
        findViewById<MaterialButton>(R.id.btnAppFilter).setOnClickListener {
            showAppFilterDialog()
        }
        findViewById<MaterialButton>(R.id.btnProbeIcons).setOnClickListener {
            if (C506BleManager.state != C506BleManager.ConnState.READY) {
                Toast.makeText(this, "Connect to C506 first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            showIconProbeDialog()
        }
        findViewById<MaterialButton>(R.id.btnClearLog).setOnClickListener {
            C506BleManager.clearLog()
            tvLog.text = ""
        }
    }

    override fun onStart() {
        super.onStart()
        switchForward.isChecked = C506BleManager.isForwardingEnabled(this)
        tvLog.text = ""
        C506BleManager.addListener(this)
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
        tvStatus.text = detail
    }

    override fun onLogLine(line: String) {
        if (tvLog.text.isEmpty()) {
            tvLog.text = line
        } else {
            tvLog.append("\n$line")
        }
        scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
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
                .setTitle("Select C506 / Magene Device")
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
            pkg to "$label"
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
}
