package com.loez.cliprelay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardImageSyncTest {
    @Test
    fun remoteImageUpdatesBaselineSoRecopyingEarlierLocalImageStillSyncs() {
        val filter = ClipChangeFilter()
        val imgA = ClipboardIO.hashBytes("image", byteArrayOf(1, 2, 3))
        val imgB = ClipboardIO.hashBytes("image", byteArrayOf(4, 5, 6))

        assertTrue("First copy of image A must sync", filter.acceptLocal(imgA, isOwnWrite = false))
        assertFalse("Duplicate copy of image A must be skipped", filter.acceptLocal(imgA, isOwnWrite = false))

        // Mac sends image B and Android applies it to the clipboard.
        filter.noteRemoteApplied(imgB)
        assertFalse("Echo of incoming image B must be ignored", filter.acceptLocal(imgB, isOwnWrite = true))

        // User re-copies image A on Android: must sync again instead of being dropped.
        assertTrue("Re-copying image A after receiving image B must sync", filter.acceptLocal(imgA, isOwnWrite = false))
    }

    @Test
    fun textThenImageAlternationAndOwnEchoSuppressionWorkTogether() {
        val filter = ClipChangeFilter()
        val text1 = ClipboardIO.hashText("hello")
        val img1 = ClipboardIO.hashBytes("image", byteArrayOf(9, 8, 7))

        filter.noteRemoteApplied(text1)
        assertFalse("Echo of remote text must be dropped", filter.acceptLocal(text1, isOwnWrite = true))
        assertTrue("Image copied immediately after remote text must sync", filter.acceptLocal(img1, isOwnWrite = false))
        assertTrue("Re-copying text1 after image must sync", filter.acceptLocal(text1, isOwnWrite = false))
    }
}
