package com.example.c506bridge

import android.app.Notification
import android.os.Build
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Forwards phone notifications and incoming calls directly over BLE to the Magene C506.
 * Contains zero network permissions, zero analytics, and zero disk logging of message content.
 */
class C506NotificationListenerService : NotificationListenerService() {

    private data class DedupEntry(val signatureHash: String, val timestampMs: Long)

    // Accessed on the listener binder thread pool; guard with lock for safety.
    private val filterLock = Any()
    private val lastByKey = LinkedHashMap<String, DedupEntry>(32, 0.75f, true)
    private val lastSentByPackage = HashMap<String, Long>()
    private var activeCallKey: String? = null

    override fun onListenerConnected() {
        super.onListenerConnected()
        C506BleManager.init(applicationContext)
    }

    override fun onListenerDisconnected() {
        synchronized(filterLock) {
            lastByKey.clear()
            lastSentByPackage.clear()
            activeCallKey = null
        }
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val ctx = applicationContext
        if (!C506BleManager.isForwardingEnabled(ctx)) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return

        val notif = sbn.notification ?: return
        val isCategoryCall = notif.category == Notification.CATEGORY_CALL
        val isOngoing = sbn.isOngoing || (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0

        // Ignore group summary notifications; ignore ongoing non-call notifications
        if ((notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (!isCategoryCall && isOngoing) return

        // Classify CATEGORY_CALL precisely so ongoing/answered/outgoing/missed calls don't trigger false alerts
        val treatAsIncomingCall = if (isCategoryCall) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val callType = try {
                    notif.extras?.getInt(Notification.EXTRA_CALL_TYPE, -1) ?: -1
                } catch (_: RuntimeException) {
                    -1
                }
                when (callType) {
                    Notification.CallStyle.CALL_TYPE_INCOMING -> true
                    Notification.CallStyle.CALL_TYPE_ONGOING,
                    Notification.CallStyle.CALL_TYPE_SCREENING -> {
                        val shouldHangup = synchronized(filterLock) {
                            if (activeCallKey != null && activeCallKey == sbn.key) {
                                activeCallKey = null
                                true
                            } else {
                                false
                            }
                        }
                        if (shouldHangup && C506BleManager.state == C506BleManager.ConnState.READY) {
                            C506BleManager.sendPhoneHangup()
                        }
                        return
                    }
                    else -> notif.fullScreenIntent != null || isOngoing
                }
            } else {
                notif.fullScreenIntent != null || isOngoing
            }
        } else {
            false
        }

        C506BleManager.recordSeenApp(ctx, pkg)
        if (C506BleManager.state != C506BleManager.ConnState.READY) return
        if (C506BleManager.isAppMuted(ctx, pkg)) return

        val formatted = NotificationFormatter.format(ctx, sbn, isCallOverride = treatAsIncomingCall) ?: return

        if (treatAsIncomingCall) {
            val caller = formatted.title.ifBlank { formatted.text }
            if (caller.isBlank()) return
            var prevCallKey: String? = null
            val claimed = synchronized(filterLock) {
                if (activeCallKey == sbn.key) {
                    false
                } else {
                    prevCallKey = activeCallKey
                    activeCallKey = sbn.key
                    true
                }
            }
            if (!claimed) return
            if (!C506BleManager.sendPhoneIncoming(caller)) {
                synchronized(filterLock) {
                    if (activeCallKey == sbn.key) {
                        activeCallKey = prevCallKey
                    }
                }
            }
            return
        }

        val now = SystemClock.elapsedRealtime()
        val sigHash = sha256Hex("${formatted.origin}|${formatted.title}|${formatted.text}")
        var prevKeyEntry: DedupEntry? = null
        var prevPkgTime: Long? = null
        val allow = synchronized(filterLock) {
            val prev = lastByKey[sbn.key]
            if (prev != null && prev.signatureHash == sigHash && (now - prev.timestampMs) < DEDUP_WINDOW_MS) {
                return@synchronized false
            }
            val lastPkgTime = lastSentByPackage[pkg]
            if (lastPkgTime != null && (now - lastPkgTime) < APP_THROTTLE_MS) {
                return@synchronized false
            }
            prevKeyEntry = prev
            prevPkgTime = lastPkgTime
            lastByKey[sbn.key] = DedupEntry(sigHash, now)
            lastSentByPackage[pkg] = now
            lastByKey.entries.removeAll { (now - it.value.timestampMs) >= DEDUP_WINDOW_MS }
            if (lastByKey.size > MAX_DEDUP_ENTRIES) {
                val it = lastByKey.entries.iterator()
                while (lastByKey.size > MAX_DEDUP_ENTRIES && it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
            if (lastSentByPackage.size > MAX_DEDUP_ENTRIES) {
                lastSentByPackage.entries.removeAll { (now - it.value) >= APP_THROTTLE_MS }
            }
            true
        }
        if (!allow) return

        if (!C506BleManager.sendNotification(formatted.origin, formatted.title, formatted.text)) {
            synchronized(filterLock) {
                val cur = lastByKey[sbn.key]
                if (cur != null && cur.signatureHash == sigHash && cur.timestampMs == now) {
                    if (prevKeyEntry != null) lastByKey[sbn.key] = prevKeyEntry!! else lastByKey.remove(sbn.key)
                }
                if (lastSentByPackage[pkg] == now) {
                    if (prevPkgTime != null) lastSentByPackage[pkg] = prevPkgTime!! else lastSentByPackage.remove(pkg)
                }
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        val shouldHangup = synchronized(filterLock) {
            lastByKey.remove(sbn.key)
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

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray(StandardCharsets.UTF_8))
        val hex = CharArray(digest.size * 2)
        val chars = "0123456789abcdef"
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            hex[i * 2] = chars[v ushr 4]
            hex[i * 2 + 1] = chars[v and 0x0F]
        }
        return String(hex)
    }

    companion object {
        private const val DEDUP_WINDOW_MS = 30_000L
        private const val APP_THROTTLE_MS = 2_000L
        private const val MAX_DEDUP_ENTRIES = 64
    }
}
