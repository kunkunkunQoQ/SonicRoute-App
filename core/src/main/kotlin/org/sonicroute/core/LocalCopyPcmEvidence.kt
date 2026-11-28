package org.sonicroute.core

/** One new, never-flushed stereo PCM16 output track, during its bounded startup window. */
class LocalCopyPcmEvidence {
    private var framesWritten = 0L
    private var firstSignalEnd = Long.MAX_VALUE
    var sawSignal = false
        private set

    fun written(pcm: ShortArray, offset: Int, count: Int, onTarget: Boolean) {
        require(offset >= 0 && count > 0 && offset % 2 == 0 && count % 2 == 0 && offset <= pcm.size - count)
        if (!sawSignal || onTarget && firstSignalEnd == Long.MAX_VALUE) {
            for (i in offset until offset + count step 2) {
                if (pcm[i] == 0.toShort() && pcm[i + 1] == 0.toShort()) continue
                sawSignal = true
                if (onTarget) firstSignalEnd = framesWritten + (i - offset) / 2 + 1
                break
            }
        }
        framesWritten += count / 2
    }

    fun consumed(playbackHead: Int): Boolean = (playbackHead.toLong() and 0xffffffffL) >= firstSignalEnd
}
