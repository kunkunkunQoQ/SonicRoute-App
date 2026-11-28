package org.sonicroute.core

data class LocalCopyGain(val requestId: Long = 0, val percent: Int = 100) {
    init { require(requestId >= 0 && percent in 0..100) }

    /** Render the copy into reusable storage. Leave captured PCM available for source evidence. */
    fun render(source: ShortArray, count: Int, work: ShortArray, silence: ShortArray): ShortArray {
        require(count in 0..source.size && count <= work.size && count <= silence.size)
        if (percent == 100) return source
        if (percent == 0) return silence
        for (index in 0 until count) work[index] = (source[index].toInt() * percent / 100).toShort()
        return work
    }
}

data class LocalCopyVolumeChange(val from: LocalCopyGain, val toPercent: Int)

/** One copy lease can have one command awaiting playback and one newer slider position. */
class LocalCopyGainRequests {
    private var issued = LocalCopyGain()
    private var confirmed: LocalCopyGain? = null
    private var pending: LocalCopyGain? = null
    private var queuedPercent: Int? = null
    private var lastAudiblePercent = 100
    val awaitingReply get() = pending != null

    fun muteChange(): LocalCopyVolumeChange? {
        val from = confirmed ?: return null
        if (pending != null || queuedPercent != null) return null
        return LocalCopyVolumeChange(from, if (from.percent == 0) lastAudiblePercent else 0)
    }

    /** Relative keys accumulate on the last accepted intent even while the track is playing out an earlier change. */
    fun stepTarget(increase: Boolean): Int? {
        val played = confirmed ?: return null
        val base = queuedPercent ?: pending?.percent ?: played.percent
        val target = (base + if (increase) 10 else -10).coerceIn(0, 100)
        return target.takeIf { it != base }
    }

    fun request(percent: Int): LocalCopyGain? {
        require(percent in 0..100)
        val previous = pending
        if (previous != null) {
            queuedPercent = percent.takeIf { it != previous.percent }
            return null
        }
        if (confirmed?.percent == percent) return null
        issued = LocalCopyGain(issued.requestId + 1, percent)
        pending = issued
        return issued
    }

    fun confirm(gain: LocalCopyGain): Boolean {
        if (gain.requestId < (confirmed?.requestId ?: 0) || gain.requestId < (pending?.requestId ?: 0)) return false
        require(gain == issued || gain == confirmed)
        confirmed = gain
        if (gain.percent > 0) lastAudiblePercent = gain.percent
        pending = null
        return true
    }

    fun takeQueued(): Int? {
        val next = queuedPercent
        queuedPercent = null
        return next?.takeIf { it != confirmed?.percent }
    }

    fun clearPending(keepLatest: Boolean) {
        queuedPercent = if (keepLatest) queuedPercent ?: pending?.percent else null
        pending = null
    }
}

/** Pump-confined playback-head evidence for the first stereo frame written at a new gain. */
class LocalCopyGainReadback {
    private var framesWritten = 0L
    private var firstFrameEnd = 0L
    private var submitted: LocalCopyGain? = null
    private var reported: LocalCopyGain? = null
    val pending get() = submitted != null && submitted != reported

    fun written(gainOnTarget: LocalCopyGain?, acceptedShorts: Int) {
        require(acceptedShorts > 0 && acceptedShorts % 2 == 0)
        if (gainOnTarget != submitted) {
            firstFrameEnd = framesWritten + 1
            submitted = gainOnTarget
            reported = null
        }
        framesWritten += acceptedShorts / 2
    }

    fun consumed(playbackHead: Int): LocalCopyGain? {
        if (!pending) return null
        // The continuous AudioTrack head wraps every 2^32 frames. Only a bounded track buffer can be outstanding.
        val distance = (playbackHead.toLong() - firstFrameEnd) and 0xffffffffL
        if (distance >= 0x80000000L) return null
        return submitted.also { reported = it }
    }
}
