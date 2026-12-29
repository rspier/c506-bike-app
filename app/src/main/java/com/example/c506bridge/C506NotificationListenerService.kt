package com.example.c506bridge

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Forwards phone notifications directly over BLE to the Magene C506.
 * Contains zero network permissions, zero analytics, and zero disk logging.
 */
class C506NotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        C506BleManager.init(applicationContext)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val ctx = applicationContext
        if (!C506BleManager.isForwardingEnabled(ctx)) return
        if (sbn.packageName == packageName) return

        val notif = sbn.notification ?: return
        // Ignore group summary and ongoing/persistent notifications
        if (sbn.isOngoing ||
            (notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0 ||
            (notif.flags and Notification.FLAG_ONGOING_EVENT) != 0
        ) return

        val extras = notif.extras ?: return
        val title = extras.getString(Notification.EXTRA_TITLE)
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?.takeIf { it.isNotBlank() }
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: ""

        if (title.isBlank() && text.isBlank()) return

        val origin = SrapProtocol.originForPackage(sbn.packageName ?: "")
        C506BleManager.sendNotification(origin, title, text)
    }
}
