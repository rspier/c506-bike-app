package com.example.c506bridge

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the BLE link and notification forwarding alive in the background on Android 12–15.
 * Uses foregroundServiceType="connectedDevice". Still 100% offline.
 */
class C506ForegroundService : Service(), C506BleManager.Listener {

    companion object {
        const val CHANNEL_ID = "c506_bridge_connection"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.example.c506bridge.ACTION_START"
        const val ACTION_STOP = "com.example.c506bridge.ACTION_STOP"
        const val ACTION_GIVE_UP = "com.example.c506bridge.ACTION_GIVE_UP"
        const val EXTRA_AUTO_CONNECT = "extra_auto_connect"

        private val QUICK_BACKOFF_MS = longArrayOf(5_000L, 15_000L)
        private const val MAX_RECONNECT_WINDOW_MS = 20L * 60L * 1000L // 20 minutes
        private const val GIVE_UP_WINDOW_MS = 60_000L

        private val TERMINAL_DISCONNECT_REASONS = setOf(
            "Unsupported device",
            "Permission denied",
            "Magene service not found",
            "Bluetooth is off",
            "Bluetooth unavailable"
        )

        fun start(context: Context, autoConnect: Boolean = true) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val intent = Intent(context, C506ForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_AUTO_CONNECT, autoConnect)
            }
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
                // Ignore ForegroundServiceStartNotAllowedException on restricted backgrounds
            }
        }

        @Volatile private var userStopped = false

        fun stop(context: Context) {
            userStopped = true
            C506BleManager.disconnect()
            val intent = Intent(context, C506ForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
                context.stopService(Intent(context, C506ForegroundService::class.java))
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var reconnectAttempt = 0
    private var disconnectedSinceMs = 0L
    private var stoppedByUser = false
    private var passiveReconnectActive = false
    private var lastNotifUpdateMs = 0L
    private var lastNotifText = ""
    private var reconnectRunnable: Runnable? = null
    private var giveUpRunnable: Runnable? = null
    private lateinit var openPendingIntent: PendingIntent
    private lateinit var stopPendingIntent: PendingIntent
    private lateinit var giveUpPendingIntent: PendingIntent

    override fun onCreate() {
        super.onCreate()
        C506BleManager.init(applicationContext)
        createChannel()
        openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        stopPendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, C506ForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        giveUpPendingIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, C506ForegroundService::class.java).apply { action = ACTION_GIVE_UP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        C506BleManager.addListener(this, replayState = false)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdownService()
                return START_NOT_STICKY
            }
            ACTION_GIVE_UP -> {
                if (!stoppedByUser && !userStopped && C506BleManager.state != C506BleManager.ConnState.READY) {
                    shutdownService()
                }
                return START_NOT_STICKY
            }
        }

        cancelReconnect()
        userStopped = false
        stoppedByUser = false
        reconnectAttempt = 0
        disconnectedSinceMs = 0L
        passiveReconnectActive = false
        lastNotifText = ""
        C506BleManager.addListener(this, replayState = false)

        val notif = buildNotification(C506BleManager.statusDetail)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        } catch (_: Exception) {
            shutdownService()
            return START_NOT_STICKY
        }

        val shouldAutoConnect = intent?.getBooleanExtra(EXTRA_AUTO_CONNECT, true) ?: true
        if (C506BleManager.state == C506BleManager.ConnState.DISCONNECTED) {
            if (shouldAutoConnect) {
                disconnectedSinceMs = SystemClock.elapsedRealtime()
                armGiveUpTimer()
                C506BleManager.reconnectLast(this, autoConnect = true)
            } else {
                // Fast connect failure happened before the service started
                shutdownService()
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancelReconnect()
        C506BleManager.removeListener(this)
        super.onDestroy()
    }

    private fun shutdownService() {
        stoppedByUser = true
        userStopped = true
        cancelReconnect()
        C506BleManager.removeListener(this)
        C506BleManager.disconnect()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStateChanged(state: C506BleManager.ConnState, detail: String) {
        if (stoppedByUser || userStopped) return
        updateNotification(detail, force = true)
        when (state) {
            C506BleManager.ConnState.READY -> {
                reconnectAttempt = 0
                disconnectedSinceMs = 0L
                passiveReconnectActive = false
                cancelReconnect()
            }
            C506BleManager.ConnState.DISCONNECTED -> {
                if (detail in TERMINAL_DISCONNECT_REASONS) {
                    shutdownService()
                    return
                }
                if (!stoppedByUser && !userStopped && C506BleManager.getLastAddress(this) != null) {
                    if (disconnectedSinceMs == 0L) {
                        disconnectedSinceMs = SystemClock.elapsedRealtime()
                    }
                    scheduleReconnect()
                }
            }
            else -> {
                reconnectRunnable?.let { handler.removeCallbacks(it) }
                reconnectRunnable = null
            }
        }
    }

    override fun onLogLine(line: String) {
        // Not shown in persistent notification
    }

    override fun onDeviceFound(device: BluetoothDevice, name: String, rssi: Int) {
        // Handled by MainActivity
    }

    override fun onTransferProgress(label: String, current: Int, total: Int) {
        val text = if (total > 1) "$label ($current/$total)" else label
        updateNotification(text, force = false)
    }

    override fun onTransferComplete(label: String, savedUri: android.net.Uri?, savedName: String?, isReplay: Boolean) {
        if (!isReplay) updateNotification(label, force = true)
    }

    override fun onTransferError(error: String, isReplay: Boolean) {
        if (!isReplay) updateNotification("Transfer error: $error", force = true)
    }

    private fun armGiveUpTimer() {
        if (giveUpRunnable != null) return
        val remainingMs = if (disconnectedSinceMs > 0L) {
            (MAX_RECONNECT_WINDOW_MS - (SystemClock.elapsedRealtime() - disconnectedSinceMs)).coerceAtLeast(0L)
        } else {
            MAX_RECONNECT_WINDOW_MS
        }
        val r = Runnable {
            giveUpRunnable = null
            if (!stoppedByUser && !userStopped && C506BleManager.state != C506BleManager.ConnState.READY) {
                shutdownService()
            }
        }
        giveUpRunnable = r
        handler.postDelayed(r, remainingMs)

        // Handler delays pause in deep sleep; back it with ELAPSED_REALTIME_WAKEUP
        val am = getSystemService(AlarmManager::class.java) ?: return
        try {
            am.setWindow(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + remainingMs,
                GIVE_UP_WINDOW_MS,
                giveUpPendingIntent
            )
        } catch (_: Exception) {
        }
    }

    private fun scheduleReconnect() {
        if (reconnectRunnable != null) return
        val elapsed = SystemClock.elapsedRealtime() - disconnectedSinceMs
        if (elapsed >= MAX_RECONNECT_WINDOW_MS) {
            shutdownService()
            return
        }
        armGiveUpTimer()
        if (reconnectAttempt < QUICK_BACKOFF_MS.size) {
            val delay = QUICK_BACKOFF_MS[reconnectAttempt]
            reconnectAttempt++
            val r = Runnable {
                reconnectRunnable = null
                if (!stoppedByUser && !userStopped && C506BleManager.state == C506BleManager.ConnState.DISCONNECTED) {
                    C506BleManager.reconnectLast(applicationContext, autoConnect = false)
                }
            }
            reconnectRunnable = r
            handler.postDelayed(r, delay)
        } else {
            val delay = if (passiveReconnectActive) 30_000L else 0L
            passiveReconnectActive = true
            val r = Runnable {
                reconnectRunnable = null
                if (!stoppedByUser && !userStopped && C506BleManager.state == C506BleManager.ConnState.DISCONNECTED) {
                    updateNotification("Waiting for C506 (low-power)...", force = true)
                    C506BleManager.reconnectLast(applicationContext, autoConnect = true)
                }
            }
            reconnectRunnable = r
            if (delay == 0L) handler.post(r) else handler.postDelayed(r, delay)
        }
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectRunnable = null
        giveUpRunnable?.let { handler.removeCallbacks(it) }
        giveUpRunnable = null
        if (::giveUpPendingIntent.isInitialized) {
            getSystemService(AlarmManager::class.java)?.let { am ->
                try {
                    am.cancel(giveUpPendingIntent)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "C506 Connection Status",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the BLE connection to your Magene C506 active"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(detail: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("C506 Bridge")
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect", stopPendingIntent)
            .build()
    }

    private fun updateNotification(detail: String, force: Boolean = true) {
        if (stoppedByUser || userStopped) return
        if (detail == lastNotifText) return
        val now = SystemClock.elapsedRealtime()
        if (!force && (now - lastNotifUpdateMs) < 1_000L) return
        lastNotifUpdateMs = now
        lastNotifText = detail
        val nm = getSystemService(NotificationManager::class.java) ?: return
        try {
            nm.notify(NOTIFICATION_ID, buildNotification(detail))
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS may be denied on Android 13+
        }
    }
}
