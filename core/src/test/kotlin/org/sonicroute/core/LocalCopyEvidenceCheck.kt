package org.sonicroute.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** All samples and playback heads are JVM fixtures. Physical AudioTrack and policy checks run separately. */
internal fun checkLocalCopyEvidence() {
    val pipe = NativeAppRoutingPipe
    check(setOf(pipe.COPY, pipe.APPLY, pipe.OBSERVE, pipe.RESTORE, pipe.STATE, pipe.SET_COPY_GAIN, pipe.COPY_GAIN_APPLIED).size == 7)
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
    checkCopyGain()
}

private fun checkCopyGain() {
    val source = shortArrayOf(Short.MIN_VALUE, Short.MAX_VALUE, -1235, 1235, 0, 1)
    val original = source.copyOf()
    val work = ShortArray(source.size) { 9 }
    val silence = ShortArray(source.size)
    val full = LocalCopyGain()
    val half = LocalCopyGain(1, 50)
    val mute = LocalCopyGain(2, 0)
    check(full.render(source, source.size, work, silence) === source)
    check(half.render(source, 4, work, silence).contentEquals(shortArrayOf(-16384, 16383, -617, 617, 9, 9)))
    check(mute.render(source, source.size, work, silence).all { it == 0.toShort() })
    check(source.contentEquals(original))

    // The writer accepts arbitrary partial stereo chunks. Replies require the head to pass a frame on the chosen target.
    val head = LocalCopyGainReadback()
    head.written(null, 4)
    check(!head.pending && head.consumed(2) == null)
    head.written(full, 4)
    check(head.pending && head.consumed(2) == null && head.consumed(3) == full)
    check(!head.pending && head.consumed(4) == null)
    head.written(half, 2)
    head.written(mute, 2)
    check(head.consumed(5) == null && head.consumed(6) == mute)
    check(head.consumed(6) == null)
    val wrapped = LocalCopyGainReadback()
    repeat(4) { wrapped.written(null, Int.MAX_VALUE - 1) }
    wrapped.written(null, 8)
    wrapped.written(half, 4)
    check(wrapped.consumed(-1) == null && wrapped.consumed(0) == null && wrapped.consumed(1) == half)

    val requests = LocalCopyGainRequests()
    check(requests.confirm(full) && requests.request(100) == null)
    check(requests.request(50) == half && requests.awaitingReply)
    check(requests.request(75) == null && requests.request(0) == null)
    check(!requests.confirm(full))
    check(runCatching { requests.confirm(LocalCopyGain(1, 54)) }.isFailure)
    check(runCatching { requests.confirm(LocalCopyGain(7, 50)) }.isFailure)

    val wire = NativeAppRoutingPipe
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use {
        it.writeByte(wire.SET_COPY_GAIN)
        wire.copyGain(it, 7, half)
        it.writeByte(wire.SET_COPY_GAIN)
        wire.copyGain(it, 7, mute)
        it.writeByte(wire.RESTORE)
    }
    val replies = ByteArrayOutputStream()
    val deviceHead = LocalCopyGainReadback()
    DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { commands ->
        val reply = DataOutputStream(replies)
        for (frame in 1..2) {
            check(commands.read() == wire.SET_COPY_GAIN)
            val (target, gain) = wire.copyGain(commands)
            check(target == 7 && gain == if (frame == 1) half else mute)
            val rendered = gain.render(source, 2, work, silence)
            check(rendered[0] == if (gain == half) (-16384).toShort() else 0.toShort())
            deviceHead.written(gain, 2)
            check(deviceHead.consumed(frame - 1) == null)
            val applied = checkNotNull(deviceHead.consumed(frame))
            reply.writeByte(wire.COPY_GAIN_APPLIED)
            wire.copyGain(reply, target, applied)
        }
        check(commands.read() == wire.RESTORE && commands.read() == -1)
    }
    DataInputStream(ByteArrayInputStream(replies.toByteArray())).use {
        check(it.read() == wire.COPY_GAIN_APPLIED)
        val (target, appliedHalf) = wire.copyGain(it)
        check(target == 7 && requests.confirm(appliedHalf) && !requests.awaitingReply)
        check(requests.request(checkNotNull(requests.takeQueued())) == mute)
        check(it.read() == wire.COPY_GAIN_APPLIED)
        val (_, appliedMute) = wire.copyGain(it)
        check(requests.confirm(appliedMute) && requests.takeQueued() == null && it.read() == -1)
    }
    // A source pause can precede the readback. Retain the newest slider choice only for this same lease.
    val quiet = checkNotNull(requests.request(15))
    requests.request(25)
    requests.clearPending(keepLatest = true)
    check(!requests.awaitingReply && requests.confirm(mute) && requests.takeQueued() == 25)
    val restored = checkNotNull(requests.request(60))
    check(restored.requestId > quiet.requestId)
    requests.request(90)
    requests.clearPending(keepLatest = false)
    check(!requests.awaitingReply && requests.takeQueued() == null)
    for ((id, percent) in listOf(-1L to 50, 1L to -1, 1L to 101)) {
        check(runCatching { LocalCopyGain(id, percent) }.exceptionOrNull() is IllegalArgumentException)
    }
    val badTarget = bytes.toByteArray().copyOfRange(1, 14).apply { fill(0, 0, 4) }
    val badGain = bytes.toByteArray().copyOfRange(1, 14).apply { this[lastIndex] = 101 }
    for (invalid in listOf(badTarget, badGain)) {
        check(runCatching { wire.copyGain(DataInputStream(ByteArrayInputStream(invalid))) }.exceptionOrNull() is IllegalArgumentException)
    }
}
