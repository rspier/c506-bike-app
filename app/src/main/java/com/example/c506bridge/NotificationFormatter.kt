package com.example.c506bridge

import android.app.Notification
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.service.notification.StatusBarNotification

/**
 * Extracts and formats Android notifications into concise title/message pairs
 * suited for the Magene C506's small screen and SRAP byte budget.
 */
object NotificationFormatter {

    data class Formatted(
        val origin: Byte,
        val title: String,
        val text: String,
        val isCall: Boolean
    )

    fun format(context: Context, sbn: StatusBarNotification): Formatted? {
        val notif = sbn.notification ?: return null
        val extras = notif.extras ?: return null
        val pkg = sbn.packageName ?: ""
        val origin = SrapProtocol.originForPackage(pkg)
        val isCall = notif.category == Notification.CATEGORY_CALL

        var title = extractTitle(extras)
        var text = extractBody(extras)

        if (title.isBlank() && text.isBlank()) return null

        val baseTitle = SrapProtocol.sanitizeForDevice(title)
        val cleanText = SrapProtocol.sanitizeForDevice(text)
        if (baseTitle.isBlank() && cleanText.isBlank()) return null

        val appLabel = if (!isCall && origin == SrapProtocol.ORIGIN_OTHER) {
            shortAppLabel(getAppLabel(context, pkg))
        } else {
            ""
        }

        // For the expanded notification view (title field)
        val displayTitle = if (appLabel.isNotBlank() && !baseTitle.startsWith(appLabel, ignoreCase = true)) {
            if (baseTitle.isBlank()) appLabel else "$appLabel - $baseTitle"
        } else {
            baseTitle
        }

        // The C506's short popup banner displays the hardcoded origin label (e.g. "OTHER")
        // instead of the title field, so put a compact 3-char sender tag at the front of message.
        val bannerText = if (isCall) {
            cleanText
        } else {
            buildCompactBannerText(baseTitle, cleanText)
        }

        return Formatted(origin = origin, title = displayTitle, text = bannerText, isCall = isCall)
    }

    private fun buildCompactBannerText(sender: String, body: String): String {
        // For group MessagingStyle bodies already formatted as "Alice: text", shorten "Alice" to "Ali"
        val colonIdx = body.indexOf(':')
        if (colonIdx in 2..24) {
            val inlineSender = body.substring(0, colonIdx).trim()
            val rest = body.substring(colonIdx + 1).trim()
            if (rest.isNotEmpty() && inlineSender.split(' ').size <= 2) {
                val tag = shortSenderTag(inlineSender)
                if (tag.isNotEmpty()) return "$tag: $rest"
            }
        }
        val tag = shortSenderTag(sender)
        return when {
            tag.isEmpty() -> body
            body.isEmpty() -> tag
            else -> "$tag: $body"
        }
    }

    private fun shortSenderTag(name: String): String {
        val initials = name.trim()
            .split(Regex("\\s+"))
            .mapNotNull { word -> word.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar() }
            .take(3)
            .joinToString("")
        return initials
    }

    private fun shortAppLabel(label: String): String {
        val trimmed = label.trim()
        return if (trimmed.startsWith("Google ", ignoreCase = true) && trimmed.length > 7) {
            trimmed.substring(7).trim()
        } else {
            trimmed
        }
    }

    private fun extractTitle(extras: Bundle): String {
        val convTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        val baseTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        if (!convTitle.isNullOrBlank()) return convTitle
        return baseTitle
    }

    private fun extractBody(extras: Bundle): String {
        // 1. MessagingStyle: show latest message (and sender if in a group conversation)
        val latestMsg = extractLatestMessagingStyleText(extras)
        if (!latestMsg.isNullOrBlank()) return latestMsg

        // 2. InboxStyle (e.g. Gmail summary): show up to 2 non-empty lines instead of "3 new messages"
        val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        if (!textLines.isNullOrEmpty()) {
            val joined = textLines.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                .take(2)
                .joinToString(" | ")
            if (joined.isNotBlank()) return joined
        }

        // 3. Prefer EXTRA_BIG_TEXT when it provides more detail than EXTRA_TEXT
        val shortText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim() ?: ""
        return when {
            bigText.length > shortText.length -> bigText
            shortText.isNotEmpty() -> shortText
            bigText.isNotEmpty() -> bigText
            else -> extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim() ?: ""
        }
    }

    @Suppress("DEPRECATION")
    private fun extractLatestMessagingStyleText(extras: Bundle): String? {
        val rawMessages: Array<Parcelable>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelableArray(Notification.EXTRA_MESSAGES, Parcelable::class.java)
        } else {
            extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        }
        if (rawMessages.isNullOrEmpty()) return null

        val last = rawMessages.lastOrNull() as? Bundle ?: return null
        val body = last.getCharSequence("text")?.toString()?.trim().orEmpty()
        if (body.isEmpty()) return null

        val convTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        val sender = last.getCharSequence("sender")?.toString()?.trim().orEmpty()
        return if (!convTitle.isNullOrBlank() && sender.isNotEmpty() && sender != convTitle) {
            "$sender: $body"
        } else {
            body
        }
    }

    fun getAppLabel(context: Context, packageName: String): String = try {
        val pm = context.packageManager
        val info = pm.getApplicationInfo(packageName, 0)
        pm.getApplicationLabel(info).toString()
    } catch (_: Exception) {
        ""
    }
}
