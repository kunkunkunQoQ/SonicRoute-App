package org.sonicroute.app.test

import android.app.Instrumentation
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.SeekBar
import org.sonicroute.app.MainActivity
import org.sonicroute.app.R
import org.sonicroute.platform.SonicRouteRuntime
import java.io.File

/** The isolated emulator sends a test APK's generated tone to its paired measuring receiver. */
internal class CaptureSendVolumeInterop(private val instrument: Instrumentation) {
    private fun await(message: String, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 18_000
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < until) { message }
            SystemClock.sleep(70)
        }
    }

    fun run(page: MainActivity, runtime: SonicRouteRuntime, pin: String, run: String, status: (String, String) -> Unit) {
        check(Build.HARDWARE == "ranchu" && Build.VERSION.SDK_INT == 29)
        val app = instrument.targetContext
        val audio = app.getSystemService(AudioManager::class.java)
        val originalVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        check(originalVolume > 0)
        val source = requireNotNull(app.contentResolver.acquireContentProviderClient(Uri.parse("content://org.sonicroute.app.test.copy-sample")))
        var started = false
        var grant: Long? = null
        try {
            val sample = requireNotNull(source.call("start", "tone", null))
            started = true
            val sourceUid = sample.getInt("uid")
            check(sourceUid != Process.myUid())
            await("test_source_not_playing") { source.call("read", null, null)?.getInt("head")?.let { it > 0 } == true }
            instrument.onMain {
                val connected = runtime.currentSnapshot()
                check(connected.lan.connectedPeers.single().fingerprintSha256 == pin && connected.playbackSharing == null)
                page.findViewById<View>(R.id.capture_playback).let { check(it.isShown && it.isEnabled && it.performClick()) }
            }
            status("send_gain", "consent")
            await("grant_not_ready") { instrument.onMain { runtime.currentSnapshot().playbackSharing?.let { it.ready && it.peer == pin } == true } }
            grant = instrument.onMain { runtime.currentSnapshot().playbackSharing!!.grantId }
            val id = grant
            val slider = page.findViewById<SeekBar>(R.id.capture_volume_slider)
            check(instrument.onMain { !runtime.setPlaybackSharingVolume(id - 1, 0) })
            for ((index, percent) in listOf(100, 50, 0, 100).withIndex()) {
                instrument.onMain {
                    check(slider.isShown && slider.isEnabled)
                    if (index != 0) check(slider.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                        Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, percent.toFloat()) }))
                }
                await("packet_volume_not_confirmed_$percent") { instrument.onMain { runtime.currentSnapshot().playbackSharing?.let {
                    it.grantId == id && it.sentVolume == percent && it.requestedVolume == percent && slider.progress == percent
                } == true } }
                status("send_gain", "sent_${index}_$percent")
                val measured = File(app.cacheDir, "interop-$run.volume-$index")
                await("receiver_did_not_measure_$percent") { measured.isFile }
                check(measured.delete() && audio.getStreamVolume(AudioManager.STREAM_MUSIC) == originalVolume)
            }
            check(source.call("read", null, null)?.getInt("output")?.let { it > 0 } == true)
            instrument.onMain {
                runtime.stopSharingPlayback()
                check(!runtime.setPlaybackSharingVolume(id, 50) && !slider.isShown)
            }
            status("send_gain", "source_uid_${sourceUid}_media_index_${originalVolume}_preserved")
        } finally {
            instrument.onMain { if (grant != null && runtime.currentSnapshot().playbackSharing?.grantId == grant) runtime.stopSharingPlayback() }
            if (started) source.call("stop", null, null)
            source.close()
        }
    }
}
