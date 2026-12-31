package com.loez.cliprelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferFilesTest {

    @Test
    fun resolveMimeTypePrefersValidProviderHintThenMap() {
        assertEquals("application/pdf", TransferFiles.resolveMimeType("notes.bin", "application/pdf"))
        assertEquals("video/mp4", TransferFiles.resolveMimeType("clip.mp4", "application/octet-stream"))
        assertEquals("image/png", TransferFiles.resolveMimeType("shot.PNG", null))
        assertEquals("application/vnd.android.package-archive", TransferFiles.resolveMimeType("app.apk", null))
        assertEquals("application/octet-stream", TransferFiles.resolveMimeType("noext", null))
    }

    @Test
    fun detectsPotentiallyExecutableExtensions() {
        assertTrue(TransferFiles.isPotentiallyExecutable("update.apk"))
        assertTrue(TransferFiles.isPotentiallyExecutable("script.SH"))
        assertFalse(TransferFiles.isPotentiallyExecutable("photo.jpg"))
        assertFalse(TransferFiles.isPotentiallyExecutable("report.pdf"))
    }

    @Test
    fun unknownRouteNeverDefaultsToLan2() {
        assertEquals("局域网加密直连", TransferFiles.routeDisplayLabel("lan2"))
        assertEquals("局域网兼容模式", TransferFiles.routeDisplayLabel("lan"))
        assertEquals("公网中转", TransferFiles.routeDisplayLabel("relay"))
        assertEquals("未知路径", TransferFiles.routeDisplayLabel(""))
        assertEquals("未知路径", TransferFiles.routeDisplayLabel("other"))
    }

    @Test
    fun pruneEntriesAppliesRetentionDaysAndMaxCap() {
        val now = 100L * 86_400_000L
        val entries = (0 until 25).map { idx ->
            TransferHistoryEntry(
                id = "id-$idx",
                name = "f$idx.txt",
                size = 100L,
                direction = "receive",
                route = "lan2",
                peer = "Mac",
                uri = "content://test/$idx",
                mime = "text/plain",
                timeMs = now - idx.toLong() * 86_400_000L,
            )
        }
        val d7 = TransferFiles.pruneEntries(entries, 7, now)
        assertEquals(8, d7.size) // age 0..7 inclusive
        val d30 = TransferFiles.pruneEntries(entries, 30, now)
        assertEquals(TransferFiles.MAX_HISTORY, d30.size)
        val forever = TransferFiles.pruneEntries(entries, 0, now)
        assertEquals(TransferFiles.MAX_HISTORY, forever.size)
    }
}
