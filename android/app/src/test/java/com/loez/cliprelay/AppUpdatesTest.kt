package com.loez.cliprelay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdatesTest {
    @Test
    fun comparesStableTagsNumerically() {
        assertTrue(AppUpdates.isNewer("v0.1.10", "0.1.4"))
        assertTrue(AppUpdates.isNewer("v1.0.0", "0.9.9"))
        assertFalse(AppUpdates.isNewer("v0.1.4", "0.1.4"))
        assertFalse(AppUpdates.isNewer("v0.1.3", "0.1.4"))
    }
}
