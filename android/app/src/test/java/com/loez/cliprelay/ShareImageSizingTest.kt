package com.loez.cliprelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareImageSizingTest {
    @Test
    fun reservesRoomForBase64AndJsonEnvelope() {
        val twoMiB = 2 * 1024 * 1024
        val pngCap = ShareImageSizing.maxPngBytes(twoMiB)
        assertTrue(pngCap < twoMiB)
        // Base64 expansion (~4/3) + JSON wrapper must stay under 2 MiB.
        assertTrue((pngCap * 4) / 3 + 256 <= twoMiB)
    }

    @Test
    fun computesPowerOfTwoSampleSizeForLargePhotos() {
        assertEquals(1, ShareImageSizing.sampleSize(1920, 1080, 2048))
        assertEquals(2, ShareImageSizing.sampleSize(4096, 3072, 2048))
        assertEquals(4, ShareImageSizing.sampleSize(8192, 6144, 2048))
    }

    @Test
    fun shrinksOversizeDimensionsAndStopsAtFloor() {
        val next = ShareImageSizing.nextDimensions(2000, 1500, 4_000_000, 1_500_000)
        assertNotNull(next)
        assertTrue(next!!.first < 2000 && next.second < 1500)
        assertNull(ShareImageSizing.nextDimensions(200, 180, 2_000_000, 1_500_000))
    }
}
