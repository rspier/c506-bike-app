package com.example.c506bridge

import org.junit.Assert.assertEquals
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
    fun buildCompactBannerText_formatsDirectAndGroupMessages() {
        assertEquals("A: Hey there", NotificationFormatter.buildCompactBannerText("Alice", "Hey there"))
        assertEquals("BS: See you at 5", NotificationFormatter.buildCompactBannerText("Bob Smith", "See you at 5"))
        assertEquals("A: Running late", NotificationFormatter.buildCompactBannerText("Ride Group", "Alice: Running late"))
        assertEquals("AS: On my way", NotificationFormatter.buildCompactBannerText("Ride Group", "Alice Smith: On my way"))
    }

    @Test
    fun buildCompactBannerText_handlesBlankFields() {
        assertEquals("Just body", NotificationFormatter.buildCompactBannerText("", "Just body"))
        assertEquals("A", NotificationFormatter.buildCompactBannerText("Alice", ""))
    }
}
