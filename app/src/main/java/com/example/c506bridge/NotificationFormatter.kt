package com.example.c506bridge

import android.app.Notification
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import java.util.concurrent.ConcurrentHashMap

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

    internal data class BodyResult(
        val inlineSender: String?,
        val body: String,
        val isSelfReply: Boolean = false
    )

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val appLabelCache = ConcurrentHashMap<String, String>()

    fun format(
        context: Context,
        sbn: StatusBarNotification,
        isCallOverride: Boolean? = null
    ): Formatted? {
        return try {
            val notif = sbn.notification ?: return null
            val extras = notif.extras ?: return null
            val pkg = sbn.packageName ?: ""
            val origin = SrapProtocol.originForPackage(pkg)
            val isCall = isCallOverride ?: (notif.category == Notification.CATEGORY_CALL)

            val rawTitle = extractTitle(extras, isCall)
            val bodyResult = extractBody(notif, extras)
            if (bodyResult.isSelfReply) return null

            if (rawTitle.isBlank() && bodyResult.body.isBlank()) return null

            val baseTitle = SrapProtocol.sanitizeForDevice(rawTitle)
            val cleanText = SrapProtocol.sanitizeForDevice(bodyResult.body)
            val cleanInlineSender = bodyResult.inlineSender?.let { SrapProtocol.sanitizeForDevice(it) }?.takeIf { it.isNotBlank() }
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
            // instead of the title field, so put uppercase sender initials at the front of message.
            val bannerText = if (isCall) {
                cleanText
            } else {
                buildCompactBannerText(cleanInlineSender ?: baseTitle, cleanText)
            }

            Formatted(origin = origin, title = displayTitle, text = bannerText, isCall = isCall)
        } catch (_: RuntimeException) {
            // Guard against third-party BadParcelableException when unparceling custom extras
            null
        }
    }

    internal fun buildCompactBannerText(sender: String, body: String): String {
        val tag = shortSenderTag(sender)
        return when {
            tag.isEmpty() -> body
            body.isEmpty() -> tag
            else -> "$tag: $body"
        }
    }

    internal fun shortSenderTag(name: String): String =
        name.trim()
            .split(WHITESPACE_REGEX)
            .mapNotNull { word -> word.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar() }
            .take(3)
            .joinToString("")

    internal fun isSelfMessagingReply(
        msgPersonKey: String?,
        msgPersonName: String?,
        selfKey: String?,
        selfName: String?
    ): Boolean {
        if (msgPersonKey == null && msgPersonName.isNullOrBlank()) return true
        if (msgPersonKey != null && msgPersonKey == selfKey) return true
        if (msgPersonKey == null && selfKey == null && !msgPersonName.isNullOrBlank() && msgPersonName == selfName) {
            return true
        }
        return false
    }

    private fun shortAppLabel(label: String): String {
        val trimmed = label.trim()
        return if (trimmed.startsWith("Google ", ignoreCase = true) && trimmed.length > 7) {
            trimmed.substring(7).trim()
        } else {
            trimmed
        }
    }

    private fun extractTitle(extras: Bundle, isCall: Boolean): String {
        if (isCall && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val person = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extras.getParcelable(Notification.EXTRA_CALL_PERSON, android.app.Person::class.java)
            } else {
                @Suppress("DEPRECATION")
                extras.getParcelable(Notification.EXTRA_CALL_PERSON) as? android.app.Person
            }
            val personName = person?.name?.toString()
            if (!personName.isNullOrBlank()) return personName
        }
        val convTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        val baseTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        if (!convTitle.isNullOrBlank()) return convTitle
        return baseTitle
    }

    private fun extractBody(notif: Notification, extras: Bundle): BodyResult {
        // 1. MessagingStyle: return structured sender/body so colons in normal messages aren't mangled
        extractLatestMessagingStyle(notif, extras)?.let { return it }

        // 2. InboxStyle (e.g. Gmail summary): show up to 2 non-empty lines instead of "3 new messages"
        val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        if (!textLines.isNullOrEmpty()) {
            val joined = textLines.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
                .take(2)
                .joinToString(" | ")
            if (joined.isNotBlank()) return BodyResult(null, joined)
        }

        // 3. Prefer EXTRA_BIG_TEXT when it provides more detail than EXTRA_TEXT
        val shortText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: ""
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim() ?: ""
        val body = when {
            bigText.length > shortText.length -> bigText
            shortText.isNotEmpty() -> shortText
            bigText.isNotEmpty() -> bigText
            else -> extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim() ?: ""
        }
        return BodyResult(null, body)
    }

    @Suppress("DEPRECATION")
    private fun extractLatestMessagingStyle(notif: Notification, extras: Bundle): BodyResult? {
        val style = try {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(notif)
        } catch (_: RuntimeException) {
            null
        }
        if (style != null) {
            val last = style.messages.lastOrNull() ?: return null
            val selfPerson = style.user
            if (isSelfMessagingReply(
                    msgPersonKey = last.person?.key,
                    msgPersonName = last.person?.name?.toString(),
                    selfKey = selfPerson?.key,
                    selfName = selfPerson?.name?.toString()
                )
            ) {
                return BodyResult(null, "", isSelfReply = true)
            }
            val body = last.text?.toString()?.trim().orEmpty()
            if (body.isEmpty()) return null
            val convTitle = style.conversationTitle?.toString()
                ?: extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
            val sender = last.person?.name?.toString()?.trim().orEmpty()
            val inlineSender = if (!convTitle.isNullOrBlank() && sender.isNotEmpty() && sender != convTitle) {
                sender
            } else {
                null
            }
            return BodyResult(inlineSender, body)
        }

        val rawMessages: Array<out android.os.Parcelable>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelableArray(Notification.EXTRA_MESSAGES, Bundle::class.java)
        } else {
            extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        }
        if (rawMessages.isNullOrEmpty()) return null

        val last = rawMessages.lastOrNull() as? Bundle ?: return null
        val body = last.getCharSequence("text")?.toString()?.trim().orEmpty()
        if (body.isEmpty()) return null

        val convTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        val sender = last.getCharSequence("sender")?.toString()?.trim().orEmpty()
        val inlineSender = if (!convTitle.isNullOrBlank() && sender.isNotEmpty() && sender != convTitle) {
            sender
        } else {
            null
        }
        return BodyResult(inlineSender, body)
    }

    fun getAppLabel(context: Context, packageName: String): String {
        appLabelCache[packageName]?.let { return it }
        val label = try {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            ""
        }
        appLabelCache[packageName] = label
        return label
    }
}
