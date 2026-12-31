package com.loez.cliprelay

/** Shared policy helpers across ordinary, Shizuku, and USB clipboard channels. */
internal object SensitiveClipPolicy {
    const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

    fun shouldSkip(skipSensitiveEnabled: Boolean, markedSensitive: Boolean): Boolean =
        skipSensitiveEnabled && markedSensitive
}

/** Control-byte protocol shared between UsbSync and ClipRelayUsb. */
internal object UsbProtocol {
    const val MAGIC = 0x43524231
    const val HANDSHAKE_READY = -2
    const val EVENT_CHECK = 0
    const val EVENT_IMAGE = -1

    const val FLAG_DENY = 0
    const val FLAG_ALLOW_SKIP_SENSITIVE = 1
    const val FLAG_EXPLICIT_STOP = 2
    const val FLAG_ALLOW_INCLUDE_SENSITIVE = 3

    fun replyFlag(allowed: Boolean, skipSensitive: Boolean): Int = when {
        !allowed -> FLAG_DENY
        skipSensitive -> FLAG_ALLOW_SKIP_SENSITIVE
        else -> FLAG_ALLOW_INCLUDE_SENSITIVE
    }

    /** True when the recorded boot count matches the current boot (update / process restart). */
    fun isSameBoot(savedBoot: Int, currentBoot: Int): Boolean =
        savedBoot != -2 && currentBoot != -2 && savedBoot == currentBoot
}

/** Outcome of a Quick Settings tile focused clipboard sync attempt. */
sealed class TileSyncResult {
    data object Sent : TileSyncResult()
    data object Paused : TileSyncResult()
    data object Initializing : TileSyncResult()
    data object SensitiveSkipped : TileSyncResult()
    data object AlreadySynced : TileSyncResult()
    data object Unavailable : TileSyncResult()
}

/** Pure retry backoff policy for Shizuku UserService binding on OEM ROMs. */
internal object EnhancementBackoff {
    private val delaysMs = longArrayOf(1_000L, 3_000L, 10_000L)

    fun delayForAttempt(attemptIndex: Int): Long? =
        if (attemptIndex in delaysMs.indices) delaysMs[attemptIndex] else null
}
