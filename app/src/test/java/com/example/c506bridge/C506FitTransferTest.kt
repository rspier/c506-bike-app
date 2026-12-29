package com.example.c506bridge

import org.junit.Assert.assertEquals
import org.junit.Test

class C506FitTransferTest {

    @Test
    fun formatRideDisplayName_parsesCompactAndSeparatedDates() {
        assertEquals("2026-12-29 14:30", C506FitDownloader.formatRideDisplayName("20261229143045.fit"))
        assertEquals("2026-12-29 08:15", C506FitDownloader.formatRideDisplayName("ride_2026-12-29_08-15-00.fit"))
        assertEquals("morning_ride.fit", C506FitDownloader.formatRideDisplayName("morning_ride.fit"))
    }

    @Test
    fun sortRidesNewestFirst_ordersByExtractedTimestamp() {
        val sorted = C506FitDownloader.sortRidesNewestFirst(
            listOf(
                "20261201090000.fit",
                "20261229143000.fit",
                "20261215120000.fit"
            )
        )
        assertEquals(
            listOf("20261229143000.fit", "20261215120000.fit", "20261201090000.fit"),
            sorted
        )
    }

    @Test
    fun normalizeFitName_appendsExtensionAndStripsPath() {
        assertEquals("ride123.fit", C506FitDownloader.normalizeFitName("ride123"))
        assertEquals("ride123.fit", C506FitDownloader.normalizeFitName("../ride123.fit"))
    }
}
