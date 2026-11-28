package org.sonicroute.app.test

import android.app.Instrumentation
import android.media.AudioAttributes
import android.media.AudioTrack
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import org.sonicroute.app.R
import org.sonicroute.core.Backend
import org.sonicroute.core.NativeAppRoutingPipe
import org.sonicroute.platform.NativeAppRoutingState
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot
import java.util.concurrent.CopyOnWriteArrayList

/** Optional device test. The test APK owns the source track. The product UID owns the competing tone. */
internal class LocalCopyInterop(private val instrument: Instrumentation, private val runtime: SonicRouteRuntime) {
    private fun view(id: Int): View? = WindowInspector.getGlobalWindowViews().asSequence()
        .mapNotNull { it.findViewById<View>(id) }.firstOrNull { it.isShown }

    private fun rows(id: Int): List<View> {
        val layout = view(id) as? LinearLayout ?: return emptyList()
        return (0 until layout.childCount).map(layout::getChildAt)
    }

    private fun click(control: View?) = check(control != null && control.isShown && control.isEnabled && control.performClick())
    private fun route() = instrument.onMain { runtime.currentSnapshot().nativeAppRoute }
    private fun await(message: String, ms: Long = 9000, ready: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + ms
        do {
            if (ready()) return
            SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("$message (${route().phase}, ${route().reason})")
    }

    fun run(scenario: String, pkg: String, targetId: Int, result: Bundle) {
        require(scenario in setOf("allow", "silent", "protected", "system_only", "cancel", "idle_cancel", "revoke", "disconnect", "same_output", "backend_denied"))
        val sameOutput = scenario == "same_output"
        val backendDenied = scenario == "backend_denied"
        val idleCancel = scenario == "idle_cancel"
        val userCancel = scenario == "cancel" || idleCancel
        val protectedSource = scenario == "protected" || scenario == "system_only"
        val negativeControl = scenario == "silent" || protectedSource
        val uri = Uri.parse("content://$pkg.copy-sample")
        val client = requireNotNull(instrument.targetContext.contentResolver.acquireContentProviderClient(uri))
        val history = CopyOnWriteArrayList<NativeAppRoutingState>()
        val observe: (SonicRouteRuntimeSnapshot) -> Unit = { snapshot ->
            if (history.lastOrNull() != snapshot.nativeAppRoute) history.add(snapshot.nativeAppRoute)
        }
        var competing: AudioTrack? = null
        var ownsSource = false
        instrument.onMain { runtime.attachUi(observe) }
        try {
            fun sample(method: String, arg: String? = null) = checkNotNull(client.call(method, arg, null))
            val signal = when (scenario) {
                "protected", "system_only" -> scenario
                "allow", "disconnect", "same_output", "backend_denied", "idle_cancel" -> "tone"
                else -> "silent"
            }
            val source = sample("start", signal)
            ownsSource = true
            val uid = source.getInt("uid")
            val session = source.getInt("session")
            check(uid != Process.myUid() && session > 0)
            val expectedPolicy = when (signal) {
                "protected" -> AudioAttributes.ALLOW_CAPTURE_BY_NONE
                "system_only" -> AudioAttributes.ALLOW_CAPTURE_BY_SYSTEM
                else -> AudioAttributes.ALLOW_CAPTURE_BY_ALL
            }
            check(source.getInt("policy") == expectedPolicy)
            await("source_inactive") { sample("read").let { it.getInt("head") > 0 && it.getInt("output") > 0 } }
            val before = sample("read")
            val sourcePort = before.getInt("output")
            val requestedPort = if (sameOutput || backendDenied || idleCancel) {
                check(targetId == 0 || targetId == sourcePort) { "target_must_be_current_source_output" }
                sourcePort
            } else {
                check(sourcePort != targetId) { "choose_a_second_physical_output" }
                targetId
            }
            result.putString("scenario", scenario)
            result.putInt("sourceUid", uid)
            result.putInt("sourceSession", session)
            result.putInt("sourceOutput", sourcePort)
            result.putInt("requestedOutput", requestedPort)
            fun requireSourceContinues() {
                val after = sample("read")
                check(after.getInt("session") == session && after.getInt("output") == sourcePort)
                await("original_track_stalled", 2000) { sample("read").getInt("head") != after.getInt("head") }
            }
            if (idleCancel) check(!sample("stop").containsKey("session"))
            if (negativeControl) {
                val other = CopySample.play(false, AudioAttributes.ALLOW_CAPTURE_BY_ALL)
                competing = other
                await("competing_uid_inactive") { other.playbackHeadPosition > 0 && other.routedDevice != null }
            }
            val target = instrument.onMain {
                val target = runtime.nativeAppOutputs().single { it.id == requestedPort }
                check(runtime.currentSnapshot().audio.appCatalog.entries.single { it.packageName == pkg }.uid == uid)
                if (!backendDenied) {
                    check(!runtime.copyLocalAppAudio(pkg, Process.myUid(), target))
                    check(!runtime.copyLocalAppAudio(instrument.targetContext.packageName, uid, target))
                    for (stale in listOf(target.copy(id = Int.MAX_VALUE), target.copy(address = target.address + "#retired"))) {
                        check(runtime.copyLocalAppAudio(pkg, uid, stale))
                        check(runtime.currentSnapshot().nativeAppRoute.let { !it.active && it.reason == "target_disconnected" })
                    }
                }
                (view(R.id.route_app_search) as EditText).setText(pkg)
                target
            }
            fun sourceChoice() = rows(R.id.route_app_results).filterIsInstance<Button>().singleOrNull {
                it.text.toString().substringAfterLast('\n') == pkg
            }
            await("source_row_missing") { instrument.onMain { sourceChoice() != null } }
            instrument.onMain { click(sourceChoice()) }
            if (backendDenied) {
                await("platform_permission_denial_missing", 16000) { route().let {
                    it.phase == "error" && it.reason == "platform_routing_permission_denied" && it.packageName == pkg && it.targetId == 0
                } }
                instrument.onMain {
                    val outputs = rows(R.id.route_output).filterIsInstance<RadioButton>()
                    check(outputs.any { it.tag == target } && outputs.none { it.isEnabled })
                    view(R.id.route_more_options)?.let { click(it) }
                    check(view(R.id.route_copy) == null && view(R.id.route_permissions)?.isEnabled == true)
                }
                requireSourceContinues()
                check(history.none { it.phase == "verified" || it.phase == "copy_verified" })
                result.putString("routeReason", route().reason)
                return
            }
            await("source_options_missing") { instrument.onMain { view(R.id.route_more_options) != null } }
            val generation = instrument.onMain {
                click(view(R.id.route_more_options))
                click(view(R.id.route_copy))
                check(!runtime.currentSnapshot().nativeAppRoute.active)
                click(rows(R.id.route_output).single { it.tag == target })
                check(!runtime.copyLocalAppAudio(pkg, uid, target))
                runtime.currentSnapshot().permissions.generation
            }
            fun stopThroughUi() = instrument.onMain {
                val stop = view(android.R.id.button1) as Button
                check(stop.text == instrument.targetContext.getString(R.string.native_copy_stop))
                click(stop)
            }
            fun requireVerifiedCopy() {
                await("no_verified_copy", NativeAppRoutingPipe.PLAYBACK_WAIT_MS + 8000) {
                    route().let { it.phase == "copy_verified" || !it.active }
                }
                val verified = route()
                check(verified.phase == "copy_verified" && verified.reason == "local_copy_verified" && verified.isLocalCopy) {
                    "copy_unavailable (${verified.phase}, ${verified.reason})"
                }
                check(verified.packageName == pkg && verified.targetId == target.id && verified.actualDeviceIds == listOf(target.id))
            }
            if (sameOutput) {
                await("same_output_not_released", NativeAppRoutingPipe.PLAYBACK_WAIT_MS + 8000) { !route().active }
                val ended = route()
                check(ended.isLocalCopy && ended.packageName == pkg && ended.targetId == sourcePort &&
                    ended.phase == "released" && ended.reason == "copy_same_output") {
                    "same_output_result (${ended.phase}, ${ended.reason})"
                }
            } else if (scenario == "allow" || scenario == "disconnect") {
                requireVerifiedCopy()
                val during = sample("read")
                check(during.getInt("session") == session && during.getInt("output") == before.getInt("output"))
                await("original_track_stalled_during_copy", 2000) {
                    sample("read").getInt("head") != during.getInt("head") && route().phase == "copy_verified"
                }
                check(instrument.onMain { rows(R.id.route_output).filterIsInstance<RadioButton>().none { it.isChecked } })
                if (scenario == "allow") stopThroughUi() else {
                    instrument.sendStatus(1, Bundle().apply { putInt("disconnectTestOutput", target.id) })
                }
                await("copy_did_not_stop", if (scenario == "allow") 9000 else 50000) { !route().active }
                check(route().phase == "released" && route().reason == if (scenario == "allow") "local_copy_stopped" else "target_disconnected")
            } else if (userCancel || scenario == "revoke") {
                await("copy_not_waiting") { route().let { it.phase == "waiting_playback" && it.reason == "waiting_copy_audio" } }
                if (idleCancel) check(!sample("read").containsKey("session"))
                if (userCancel) stopThroughUi() else instrument.onMain { runtime.selectBackend(Backend.STANDARD) }
                await("copy_did_not_stop") { !route().active }
                check(route().phase == "released")
                if (userCancel) check(route().reason == "operation_canceled")
                if (scenario == "revoke") {
                    check(instrument.onMain { runtime.currentSnapshot().permissions.let { it.active == Backend.STANDARD && it.generation > generation } })
                    check(route().reason == "backend_closed")
                    instrument.onMain { check(runtime.copyLocalAppAudio(pkg, uid, target)) }
                    check(route().phase == "error" && route().reason == "routing_permission_required")
                }
            } else {
                await("capture_did_not_end", NativeAppRoutingPipe.PLAYBACK_WAIT_MS + 8000) { !route().active }
                check(route().phase == "error" && (route().reason == "capture_silent" ||
                    protectedSource && route().reason == "source_capture_blocked"))
                val other = checkNotNull(competing)
                val otherHead = other.playbackHeadPosition
                await("competing_uid_stalled", 2000) { other.routedDevice != null && other.playbackHeadPosition != otherHead }
            }
            val final = route()
            if (idleCancel) check(!sample("read").containsKey("session")) else requireSourceContinues()
            check(history.none { it.isLocalCopy && it.phase == "verified" })
            if (scenario != "allow" && scenario != "disconnect") check(history.none { it.phase == "copy_verified" })
            if (scenario == "revoke" || userCancel) {
                // A fresh player in the same UID must not reactivate the retired binding.
                if (!idleCancel) sample("stop")
                val next = sample("start", "tone")
                val replacement = next.getInt("session")
                check(replacement > 0 && replacement != session)
                await("replacement_track_inactive") {
                    sample("read").let { it.getInt("session") == replacement && it.getInt("head") > 0 && it.getInt("output") == sourcePort }
                }
                instrument.waitForIdleSync()
                check(route() == final && history.none { it.phase == "copy_verified" })
                result.putInt("replacementSession", replacement)
            }
            if (negativeControl) {
                // A build or ROM with no functioning capture path cannot pass the negative controls.
                sample("stop")
                val allowed = sample("start", "tone")
                check(allowed.getInt("uid") == uid && allowed.getInt("session") != session)
                await("control_track_inactive") { sample("read").getInt("head") > 0 }
                instrument.onMain { check(runtime.copyLocalAppAudio(pkg, uid, target)) }
                requireVerifiedCopy()
                stopThroughUi()
                await("control_copy_did_not_stop") { !route().active }
                check(route().reason == "local_copy_stopped")
                result.putString("permittedControl", "copy_verified")
            }
            result.putString("routeReason", final.reason)
        } finally {
            try {
                competing?.release()
                if (ownsSource) client.call("stop", null, null)
            } finally {
                client.close()
                instrument.onMain { runtime.detachUi(observe) }
            }
        }
    }
}
