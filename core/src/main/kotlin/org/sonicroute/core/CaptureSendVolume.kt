package org.sonicroute.core

/** Sender gain for one locally authorized playback capture. Its single PCM writer owns the sent readback. */
class CaptureSendVolume(private val onSentLevelChanged: () -> Unit) {
    @Volatile var requestedPercent = 100
        private set
    @Volatile var sentPercent: Int? = null
        private set

    fun request(percent: Int) {
        require(percent in 0..100)
        requestedPercent = percent
    }

    /** Scale only the populated stereo PCM16LE payload. The packet header and unused tail stay intact. */
    internal fun applyTo(packet: ByteArray, offset: Int, bytes: Int): Int {
        require(bytes > 0 && bytes % 4 == 0 && offset >= 0 && offset <= packet.size - bytes)
        val percent = requestedPercent
        if (percent == 100) return percent
        val end = offset + bytes
        if (percent == 0) {
            packet.fill(0, offset, end)
        } else {
            for (i in offset until end step 2) {
                val sample = (packet[i + 1].toInt() shl 8) or (packet[i].toInt() and 0xff)
                val scaled = sample * percent / 100
                packet[i] = scaled.toByte()
                packet[i + 1] = (scaled shr 8).toByte()
            }
        }
        return percent
    }

    internal fun sent(percent: Int) {
        if (sentPercent == percent) return
        sentPercent = percent
        onSentLevelChanged()
    }
}
