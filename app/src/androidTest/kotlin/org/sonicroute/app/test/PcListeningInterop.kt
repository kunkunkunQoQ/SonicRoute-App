package org.sonicroute.app.test

import android.app.Activity
import android.app.Instrumentation
import android.os.FileObserver
import android.os.SystemClock
import android.text.BidiFormatter
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.TextView
import org.sonicroute.app.R
import org.sonicroute.core.PcAudioOffer
import org.sonicroute.core.PcListenPhase
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

internal class PcListeningInterop(private val test: Instrumentation, private val page: Activity,
    private val runtime: SonicRouteRuntime, private val runId: String, private val pin: String,
    private val status: (String, String) -> Unit) {

    private fun <T> onPage(action: () -> T): T = FutureTask(action).also(test::runOnMainSync).get()

    private fun awaitUi(seconds: Long, condition: (SonicRouteRuntimeSnapshot) -> Boolean) {
        val ready = CountDownLatch(1)
        val listener: (SonicRouteRuntimeSnapshot) -> Unit = { snap -> if (condition(snap)) ready.countDown() }
        onPage { runtime.attachUi(listener) }
        try { check(ready.await(seconds, TimeUnit.SECONDS)) { "pc_listen_state_timeout" } }
        finally { onPage { runtime.detachUi(listener) } }
    }

    private fun awaitHost() {
        val directory = test.targetContext.cacheDir
        val accept = File(directory, "interop-$runId.pc-listen")
        val abort = File(directory, "interop-$runId.done")
        val ready = CountDownLatch(1)
        val watch = object : FileObserver(directory, CREATE or MOVED_TO or CLOSE_WRITE) {
            override fun onEvent(event: Int, path: String?) {
                if (path == accept.name || path == abort.name) ready.countDown()
            }
        }
        watch.startWatching()
        try {
            if (!accept.exists() && !abort.exists()) check(ready.await(70, TimeUnit.SECONDS))
            check(!abort.exists() && accept.isFile && accept.delete()) { "pc_listen_host_did_not_authorize_fixture" }
        } finally { watch.stopWatching() }
    }

    fun run(): String {
        check(Regex("[a-f0-9]{32}").matches(runId))
        awaitHost()
        awaitUi(16) { snap -> snap.lan.connectedPeers.any { it.fingerprintSha256 == pin } &&
            snap.lan.pcListening.sources.singleOrNull { it.peer == pin }?.offer == PcAudioOffer.NEEDS_AUTHORIZATION }
        val (sid, choice) = onPage {
            check(page.hasWindowFocus())
            val nav = page.findViewById<View>(R.id.nav_pc)
            check(nav.isShown && nav.isEnabled && nav.performClick())
            val lan = runtime.currentSnapshot().lan
            val peers = lan.connectedPeers.distinctBy { it.fingerprintSha256 }
            val source = lan.pcListening.sources.single { it.peer == pin }
            check(source.offer == PcAudioOffer.NEEDS_AUTHORIZATION && lan.pcListening.selection?.request == null)
            val peer = peers.single { it.fingerprintSha256 == pin }
            val label = if (peers.count { it.displayName == peer.displayName } > 1) "${peer.displayName} · ${pin.take(12)}" else peer.displayName
            val button = page.findViewById<Button>(R.id.listen_pc_audio)
            check(button.isShown && button.isEnabled && button.text == page.getText(R.string.pc_listen_action))
            check(button.performClick())
            source.session to BidiFormatter.getInstance().unicodeWrap(label).takeIf { peers.size > 1 }
        }
        if (choice != null) {
            val until = SystemClock.elapsedRealtime() + 5000
            var selected = false
            do {
                val active = test.uiAutomation.rootInActiveWindow
                if (active?.packageName == test.targetContext.packageName && onPage {
                        runtime.currentSnapshot().lan.pcListening.sources.singleOrNull { it.peer == pin }?.session == sid
                    }) {
                    var entry = active.findAccessibilityNodeInfosByText(choice).singleOrNull { it.text?.toString() == choice }
                    while (entry != null && !entry.isClickable) entry = entry.parent
                    selected = entry?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                }
                if (!selected) SystemClock.sleep(120)
            } while (!selected && SystemClock.elapsedRealtime() < until)
            check(selected) { "matched_computer_picker_missing" }
        }
        var token: String? = null
        try {
            awaitUi(5) { it.lan.pcListening.selection?.let { s ->
                s.source.peer == pin && s.source.session == sid && s.request != null } == true }
            token = onPage { checkNotNull(runtime.currentSnapshot().lan.pcListening.selection?.request) }
            check(token.matches(Regex("[a-f0-9]{32}")))
            status("pc_listen", "requested")
            awaitUi(35) { snap -> snap.lan.pcListening.selection?.let {
                it.request == token && it.source.peer == pin && it.source.session == sid && it.phase == PcListenPhase.PLAYING
            } == true }
            onPage {
                check(page.hasWindowFocus() && runtime.currentSnapshot().lan.pcListening.selection?.request == token)
                val message = page.findViewById<TextView>(R.id.listen_pc_audio_status)
                check(message.isShown && message.text.isNotEmpty())
                val button = page.findViewById<Button>(R.id.listen_pc_audio)
                check(button.isShown && button.isEnabled && button.text == page.getText(R.string.pc_listen_stop))
                status("pc_listen", "playing")
                check(button.performClick())
            }
            awaitUi(8) { snap -> snap.lan.connectedPeers.any { it.fingerprintSha256 == pin } &&
                snap.lan.pcListening.selection?.let { it.phase == PcListenPhase.STOPPED && it.request == null &&
                    it.source.session == sid } == true && snap.audio.playback.state == org.sonicroute.core.OwnedPlaybackState.IDLE }
            status("pc_listen", "stopped")
            status("pc_listen_receipt", token)
            return token
        } finally {
            onPage {
                val remaining = runtime.currentSnapshot().lan.pcListening.selection
                if (remaining?.source?.session == sid && remaining.source.peer == pin && remaining.request != null &&
                    (token == null || token == remaining.request)) runtime.stopPcAudio(sid, remaining.request!!)
            }
        }
    }
}
