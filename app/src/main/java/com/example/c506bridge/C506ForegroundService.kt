package com.example.c506bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
        const val EXTRA_AUTO_CONNECT = "extra_auto_connect"

        private val QUICK_BACKOFF_MS = longArrayOf(5_000L, 15_000L)
        private const val MAX_RECONNECT_WINDOW_MS = 20L * 60L * 1000L // 20 minutes

        fun start(context: Context, autoConnect: Boolean = true) {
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

        fun stop(context: Context) {
            C506BleManager.disconnect()
            context.stopService(Intent(context, C506ForegroundService::class.java))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var reconnectAttempt = 0
    private var disconnectedSinceMs = 0L
    private var stoppedByUser = false
    private var reconnectRunnable: Runnable? = null
    private var giveUpRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        C506BleManager.init(applicationContext)
        createChannel()
        C506BleManager.addListener(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stoppedByUser = true
            cancelReconnect()
            C506BleManager.disconnect()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        stoppedByUser = false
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
            stopSelf()
            return START_NOT_STICKY
        }

        val shouldAutoConnect = intent?.getBooleanExtra(EXTRA_AUTO_CONNECT, true) ?: true
        if (shouldAutoConnect && C506BleManager.state == C506BleManager.ConnState.DISCONNECTED) {
            C506BleManager.reconnectLast(this, autoConnect = true)
            armGiveUpTimer()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        cancelReconnect()
        C506BleManager.removeListener(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStateChanged(state: C506BleManager.ConnState, detail: String) {
        updateNotification(detail)
        when (state) {
            C506BleManager.ConnState.READY -> {
                reconnectAttempt = 0
                disconnectedSinceMs = 0L
                cancelReconnect()
            }
            C506BleManager.ConnState.DISCONNECTED -> {
                if (!stoppedByUser && C506BleManager.getLastAddress(this) != null) {
                    if (disconnectedSinceMs == 0L) {
                        disconnectedSinceMs = android.os.SystemClock.elapsedRealtime()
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
        updateNotification(text)
    }

    override fun onTransferComplete(label: String, savedUri: android.net.Uri?, savedName: String?) {
        updateNotification(label)
    }

    override fun onTransferError(error: String) {
        updateNotification("Transfer error: $error")
    }

    private fun armGiveUpTimer() {
        if (giveUpRunnable != null) return
        val r = Runnable {
            giveUpRunnable = null
            if (!stoppedByUser && C506BleManager.state != C506BleManager.ConnState.READY) {
                stoppedByUser = true
                reconnectRunnable?.let { handler.removeCallbacks(it) }
                reconnectRunnable = null
                C506BleManager.disconnect()
                updateNotification("Disconnected (stopped auto-reconnect after 20m)")
            }
        }
        giveUpRunnable = r
        handler.postDelayed(r, MAX_RECONNECT_WINDOW_MS)
    }

    private fun scheduleReconnect() {
        if (reconnectRunnable != null) return
        val elapsed = android.os.SystemClock.elapsedRealtime() - disconnectedSinceMs
        if (elapsed >= MAX_RECONNECT_WINDOW_MS) {
            stoppedByUser = true
            cancelReconnect()
            updateNotification("Disconnected (stopped auto-reconnect after 20m)")
            return
        }
        armGiveUpTimer()
        if (reconnectAttempt < QUICK_BACKOFF_MS.size) {
            val delay = QUICK_BACKOFF_MS[reconnectAttempt]
            reconnectAttempt++
            val r = Runnable {
                reconnectRunnable = null
                if (!stoppedByUser && C506BleManager.state == C506BleManager.ConnState.DISCONNECTED) {
                    C506BleManager.reconnectLast(applicationContext, autoConnect = false)
                }
            }
            reconnectRunnable = r
            handler.postDelayed(r, delay)
        } else {
            // Hand off to low-power BLE controller passive auto-reconnect until the 20m cutoff
            updateNotification("Waiting for C506 (low-power)...")
            C506BleManager.reconnectLast(applicationContext, autoConnect = true)
        }
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { handler.removeCallbacks(it) }
        reconnectRunnable = null
        giveUpRunnable?.let { handler.removeCallbacks(it) }
        giveUpRunnable = null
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
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, C506ForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("C506 Bridge")
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Disconnect", stopIntent)
            .build()
    }

    private fun updateNotification(detail: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(detail))
    }
}
