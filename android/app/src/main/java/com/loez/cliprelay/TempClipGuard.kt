package com.loez.cliprelay

import java.util.LinkedHashMap

/**
 * M3-5: Source-isolation guard preventing content copied from a temporary room
 * from being re-broadcast to the user's persistent room by ANY Android capture
 * path (listener, logcat, overlay, USB helper, Shizuku, or background poller).
 *
 * Stores ONLY SHA-256 hashes (never plaintext), bounded in size and TTL.
 */
object TempClipGuard {
    private const val MAX_ENTRIES = 64
    private const val DEFAULT_TTL_MS = 120_000L

    private val lock = Any()
    private val suppressedHashes = object : LinkedHashMap<String, Long>(MAX_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean {
            return size > MAX_ENTRIES
        }
    }

    /**
     * Marks a clipboard content hash as originating from an explicit user copy
     * inside a temporary session. Call immediately BEFORE writing to ClipboardManager.
     */
    fun markTempCopy(hash: String, nowMs: Long = System.currentTimeMillis(), ttlMs: Long = DEFAULT_TTL_MS) {
        if (hash.isBlank()) return
        synchronized(lock) {
            pruneLocked(nowMs)
            suppressedHashes[hash] = nowMs + ttlMs
        }
    }

    /**
     * Checks whether [hash] originated from a recent temporary-room copy.
     * Does NOT consume immediately because multiple capture paths (listener + USB +
     * Shizuku + overlay) may observe the same OS clipboard change within seconds;
     * the entry expires naturally after [DEFAULT_TTL_MS].
     */
    fun isSuppressed(hash: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (hash.isBlank()) return false
        synchronized(lock) {
            pruneLocked(nowMs)
            val exp = suppressedHashes[hash] ?: return false
            return exp > nowMs
        }
    }

    fun clear() {
        synchronized(lock) {
            suppressedHashes.clear()
        }
    }

    private fun pruneLocked(nowMs: Long) {
        val it = suppressedHashes.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value <= nowMs) it.remove()
        }
    }
}
