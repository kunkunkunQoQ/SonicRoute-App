package org.sonicroute.core

/** One direct-root playback helper. All times come from the same monotonic clock. */
class DirectPlaybackLease(startedMs: Long) {
    companion object {
        const val WINDOW_MS = 5 * 60_000L
        const val CHECK_AFTER_MS = WINDOW_MS - 30_000L
    }

    private var verifiedFrom = startedMs
    private var requestedAt: Long? = null
    private var sequence = 0L

    fun expired(now: Long) = now < verifiedFrom || now - verifiedFrom >= WINDOW_MS

    fun nextDelay(now: Long, playing: Boolean = true): Long {
        val after = if (playing && requestedAt == null) CHECK_AFTER_MS else WINDOW_MS
        return (after - (now - verifiedFrom)).coerceAtLeast(0L)
    }

    fun request(now: Long): Long? {
        if (requestedAt != null || expired(now) || nextDelay(now) > 0) return null
        requestedAt = now
        return ++sequence
    }

    fun confirm(ticket: Long, now: Long, playing: Boolean = true): Boolean {
        val start = requestedAt ?: return false
        if (ticket != sequence || now < start || expired(now)) return false
        // Count from the challenge, so a delayed reply adds no extra authorization time.
        if (playing) verifiedFrom = start
        requestedAt = null
        return true
    }
}
