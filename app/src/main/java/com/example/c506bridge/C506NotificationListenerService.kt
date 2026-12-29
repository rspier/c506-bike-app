package com.example.c506bridge

import android.app.Notification
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Forwards phone notifications and incoming calls directly over BLE to the Magene C506.
 * Contains zero network permissions, zero analytics, and zero disk logging of message content.
 */
class C506NotificationListenerService : NotificationListenerService() {

    private data class DedupEntry(val signature: String, val timestampMs: Long)

    // Accessed on the listener binder thread; guard with lock for safety.
    private val filterLock = Any()
    private val lastByKey = LinkedHashMap<String, DedupEntry>(32, 0.75f, true)
    private val lastSentByPackage = HashMap<String, Long>()
    private var activeCallKey: String? = null

    override fun onListenerConnected() {
        super.onListenerConnected()
        C506BleManager.init(applicationContext)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val ctx = applicationContext
        if (!C506BleManager.isForwardingEnabled(ctx)) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return

        val notif = sbn.notification ?: return
        val isCall = notif.category == Notification.CATEGORY_CALL

        // Ignore group summary notifications; ignore ongoing non-call notifications
        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (!isCall && (sbn.isOngoing || (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0)) return

        C506BleManager.recordSeenApp(ctx, pkg)
        if (C506BleManager.isAppMuted(ctx, pkg)) return

        val formatted = NotificationFormatter.format(ctx, sbn) ?: return

        if (isCall) {
            val caller = formatted.title.ifBlank { formatted.text }
            if (caller.isBlank()) return
            val shouldSend = synchronized(filterLock) {
                if (activeCallKey == sbn.key) {
                    false
                } else {
                    activeCallKey = sbn.key
                    true
                }
            }
            if (shouldSend) {
                C506BleManager.sendPhoneIncoming(caller)
            }
            return
        }

        val now = SystemClock.elapsedRealtime()
        val sig = "${formatted.origin}|${formatted.title}|${formatted.text}"
        val allow = synchronized(filterLock) {
            val prev = lastByKey[sbn.key]
            if (prev != null && prev.signature == sig && (now - prev.timestampMs) < DEDUP_WINDOW_MS) {
                return@synchronized false
            }
            val lastPkgTime = lastSentByPackage[pkg]
            if (lastPkgTime != null && (now - lastPkgTime) < APP_THROTTLE_MS) {
                return@synchronized false
            }
            lastByKey[sbn.key] = DedupEntry(sig, now)
            if (lastByKey.size > MAX_DEDUP_ENTRIES) {
                val it = lastByKey.entries.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
            lastSentByPackage[pkg] = now
            true
        }
        if (!allow) return

        C506BleManager.sendNotification(formatted.origin, formatted.title, formatted.text)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        val shouldHangup = synchronized(filterLock) {
            if (activeCallKey != null && activeCallKey == sbn.key) {
                activeCallKey = null
                true
            } else {
                false
            }
        }
        if (shouldHangup) {
            C506BleManager.sendPhoneHangup()
        }
    }

    companion object {
        private const val DEDUP_WINDOW_MS = 30_000L
        private const val APP_THROTTLE_MS = 2_000L
        private const val MAX_DEDUP_ENTRIES = 64
    }
}
