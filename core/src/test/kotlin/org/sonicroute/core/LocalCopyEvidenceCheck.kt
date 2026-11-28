package org.sonicroute.core

/** All samples and playback heads are JVM fixtures. Physical AudioTrack and policy checks run separately. */
internal fun checkLocalCopyEvidence() {
    val pipe = NativeAppRoutingPipe
    check(setOf(pipe.COPY, pipe.APPLY, pipe.OBSERVE, pipe.RESTORE, pipe.STATE).size == 5)
    check(pipe.ongoing("waiting_playback") && pipe.ongoing("copy_verified"))
    check(!pipe.ongoing("released") && !pipe.ongoing("error"))
    check(pipe.acceptsResult(pipe.COPY, "waiting_playback"))
    check(pipe.acceptsResult(pipe.COPY, "copy_verified") && !pipe.acceptsResult(pipe.COPY, "verified"))
    check(pipe.acceptsResult(pipe.APPLY, "verified") && !pipe.acceptsResult(pipe.APPLY, "copy_verified"))
    check(pipe.acceptsResult(pipe.OBSERVE, "observed") && !pipe.acceptsResult(pipe.OBSERVE, "copy_verified"))
    check(!pipe.acceptsResult(pipe.COPY, "observed") && !pipe.acceptsResult(pipe.COPY, "restored"))
    check(pipe.acceptsResult(pipe.COPY, "error") && pipe.acceptsResult(pipe.COPY, "released"))
    check(!pipe.acceptsResult(pipe.COPY, "unknown"))

    // AudioTrack.write returns shorts. The playback head counts stereo frames and trails the writer.
    val samples = shortArrayOf(100, 200, 0, 0, 0, -300, 0, 0)
    val track = LocalCopyPcmEvidence()
    check(!track.consumed(0) && !track.sawSignal)
    track.written(samples, 0, 2, onTarget = false)
    check(!track.consumed(1) && track.sawSignal)
    track.written(samples, 2, 2, onTarget = true)
    check(!track.consumed(2)) // The nonzero right channel is still outside the accepted write.
    track.written(samples, 4, 4, onTarget = true)
    check(!track.consumed(2))
    check(track.consumed(3))

    val queued = LocalCopyPcmEvidence()
    queued.written(shortArrayOf(0, 0, 0, 0, Short.MIN_VALUE, 0), 0, 6, onTarget = true)
    check(!queued.consumed(0) && !queued.consumed(2))
    check(queued.consumed(3))
    val anotherTrack = LocalCopyPcmEvidence()
    anotherTrack.written(ShortArray(6), 0, 6, onTarget = true)
    check(!anotherTrack.consumed(3) && !anotherTrack.sawSignal)
    for ((offset, count) in listOf(-1 to 2, 1 to 2, 0 to -2, 0 to 0, 0 to 1, 6 to 4)) {
        check(runCatching { anotherTrack.written(samples, offset, count, onTarget = true) }
            .exceptionOrNull() is IllegalArgumentException)
    }
}
