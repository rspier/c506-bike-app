package com.example.c506bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationFormatterTest {

    @Test
    fun shortSenderTag_singleAndMultiWordInitials() {
        assertEquals("A", NotificationFormatter.shortSenderTag("Alice"))
        assertEquals("AS", NotificationFormatter.shortSenderTag("Alice Smith"))
        assertEquals("RGC", NotificationFormatter.shortSenderTag("Ride Group Chat Extra"))
        assertEquals("", NotificationFormatter.shortSenderTag("   "))
    }

    @Test
    fun buildCompactBannerText_formatsSenderWithoutManglingColonsInBody() {
        assertEquals("A: Hey there", NotificationFormatter.buildCompactBannerText("Alice", "Hey there"))
        assertEquals("BS: See you at 5", NotificationFormatter.buildCompactBannerText("Bob Smith", "See you at 5"))
        // Colons in normal message bodies must NOT be mangled as fake inline senders
        assertEquals("C: 10:30 AM", NotificationFormatter.buildCompactBannerText("Calendar", "10:30 AM"))
        assertEquals("R: Reminder: Buy milk", NotificationFormatter.buildCompactBannerText("Reminders", "Reminder: Buy milk"))
        assertEquals("B: https://example.com", NotificationFormatter.buildCompactBannerText("Bob", "https://example.com"))
    }

    @Test
    fun buildCompactBannerText_handlesBlankFields() {
        assertEquals("Just body", NotificationFormatter.buildCompactBannerText("", "Just body"))
        assertEquals("A", NotificationFormatter.buildCompactBannerText("Alice", ""))
    }

    @Test
    fun isSelfMessagingReply_detectsNullKeyAndMatchingUser() {
        assertTrue(NotificationFormatter.isSelfMessagingReply(null, null, "me", "Me"))
        assertTrue(NotificationFormatter.isSelfMessagingReply(null, "  ", null, "Me"))
        assertTrue(NotificationFormatter.isSelfMessagingReply("user-1", "Me", "user-1", "Me"))
        assertTrue(NotificationFormatter.isSelfMessagingReply(null, "Me", null, "Me"))
        assertFalse(NotificationFormatter.isSelfMessagingReply("user-2", "Alice", "user-1", "Me"))
        assertFalse(NotificationFormatter.isSelfMessagingReply(null, "Alice", null, "Me"))
        assertFalse(NotificationFormatter.isSelfMessagingReply(null, "Me", "user-1", "Me"))
    }
}
