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

    @Test
    fun urisToReleaseRespectsSharedHistoryFolderAndInFlightTasks() {
        val e1 = TransferHistoryEntry("1", "a.pdf", 10, "receive", "lan2", "Mac", "content://doc/shared", "application/pdf", 1)
        val e2 = TransferHistoryEntry("2", "b.pdf", 20, "receive", "lan2", "Mac", "content://doc/shared", "application/pdf", 2)
        val e3 = TransferHistoryEntry("3", "c.txt", 30, "receive", "lan2", "Mac", "content://doc/unique", "text/plain", 1)
        val e4 = TransferHistoryEntry("4", "d.txt", 40, "receive", "lan2", "Mac", "content://doc/inflight", "text/plain", 1)
        val e5 = TransferHistoryEntry("5", "e.txt", 50, "receive", "lan2", "Mac", "content://tree/default", "text/plain", 1)
        val e6 = TransferHistoryEntry("6", "f.txt", 60, "send", "lan2", "Mac", "", "text/plain", 1)

        val old = listOf(e1, e2, e3, e4, e5, e6)
        // Remove e1, e3, e4, e5; keep e2 (shares URI with e1).
        val released = TransferFiles.urisToRelease(
            oldEntries = old,
            keptEntries = listOf(e2),
            activeFolderUri = "content://tree/default",
            inFlightUris = setOf("content://doc/inflight"),
        )
        assertEquals(setOf("content://doc/unique"), released)

        // Clear all with no active folder or in-flight tasks releases unique receive URIs only.
        val releasedAll = TransferFiles.urisToRelease(oldEntries = old, keptEntries = emptyList())
        assertEquals(
            setOf("content://doc/shared", "content://doc/unique", "content://doc/inflight", "content://tree/default"),
            releasedAll,
        )
    }

    @Test
    fun executableCheckCoversInstallersAndScriptsWithoutFlaggingDocs() {
        assertTrue(TransferFiles.isPotentiallyExecutable("installer.apk"))
        assertTrue(TransferFiles.isPotentiallyExecutable("bundle.XAPK"))
        assertTrue(TransferFiles.isPotentiallyExecutable("run.sh"))
        assertTrue(TransferFiles.isPotentiallyExecutable("tool.exe"))
        assertTrue(TransferFiles.isPotentiallyExecutable("pkg.dmg"))
        assertFalse(TransferFiles.isPotentiallyExecutable("notes.txt"))
        assertFalse(TransferFiles.isPotentiallyExecutable("video.mp4"))
        assertFalse(TransferFiles.isPotentiallyExecutable("sheet.xlsx"))
    }

    @Test
    fun ackWaitBudgetScalesAndCapsForSlowSaves() {
        assertEquals(30_000L, ackWaitBudgetMs(0L))
        assertEquals(42_000L, ackWaitBudgetMs(100L * 1024L * 1024L))
        assertEquals(158_000L, ackWaitBudgetMs(1024L * 1024L * 1024L))
        assertEquals(180_000L, ackWaitBudgetMs(10L * 1024L * 1024L * 1024L))
    }

    @Test
    fun treeFolderPermissionKeptWhileAnyChildHistoryRemains() {
        val treeA = "content://com.android.externalstorage.documents/tree/primary%3AFolderA"
        val doc1 = TransferHistoryEntry(
            "1", "a1.pdf", 10, "receive", "lan2", "Mac",
            "content://com.android.externalstorage.documents/tree/primary%3AFolderA/document/1",
            "application/pdf", 1, treeUri = treeA
        )
        val doc2 = TransferHistoryEntry(
            "2", "a2.pdf", 20, "receive", "lan2", "Mac",
            "content://com.android.externalstorage.documents/tree/primary%3AFolderA/document/2",
            "application/pdf", 2, treeUri = treeA
        )
        val treeB = "content://com.android.externalstorage.documents/tree/primary%3AFolderB"

        // Switching default folder to B keeps treeA while doc1 and doc2 exist.
        assertTrue(TransferFiles.folderIsStillReferenced(treeA, listOf(doc1, doc2), activeFolderUri = treeB))
        // Deleting doc1 keeps treeA because doc2 still references it.
        assertEquals(
            emptySet<String>(),
            TransferFiles.urisToRelease(listOf(doc1, doc2), listOf(doc2), activeFolderUri = treeB)
        )
        // Deleting the last child doc2 releases treeA.
        assertEquals(
            setOf(treeA),
            TransferFiles.urisToRelease(listOf(doc2), emptyList(), activeFolderUri = treeB)
        )
    }

    @Test
    fun pendingDoneQueueKeepsMultipleEntriesAndDeduplicates() {
        val now = 1_000_000L
        var q = TransferFiles.enqueuePendingDone(emptyList(), "id-a", "a.bin", now)
        q = TransferFiles.enqueuePendingDone(q, "id-b", "b.bin", now + 10)
        q = TransferFiles.enqueuePendingDone(q, "id-a", "a.bin", now + 20) // duplicate ignored
        assertEquals(2, q.size)
        assertEquals(setOf("id-a", "id-b"), q.map { it.id }.toSet())

        // Backoff increments attempts on failure and drops after MAX_PENDING_DONE_ATTEMPTS.
        var failing = q
        repeat(TransferFiles.MAX_PENDING_DONE_ATTEMPTS) {
            failing = TransferFiles.recordPendingDoneFailure(failing, "id-a", now + 100)
        }
        assertEquals(listOf("id-b"), failing.map { it.id })

        // Expired entries are pruned on enqueue.
        val afterTtl = TransferFiles.enqueuePendingDone(
            failing, "id-c", "c.bin", now + TransferFiles.PENDING_DONE_TTL_MS + 1000L
        )
        assertEquals(listOf("id-c"), afterTtl.map { it.id })
    }
}
