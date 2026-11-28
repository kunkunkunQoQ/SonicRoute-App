package org.sonicroute.app.test

import android.app.Instrumentation
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioRouting
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.view.View
import org.sonicroute.app.MainActivity
import org.sonicroute.app.R
import org.sonicroute.core.Backend
import org.sonicroute.platform.HomeQuickAppStore
import org.sonicroute.platform.NativeAppOutput
import org.sonicroute.platform.NativeAppRoutingState
import org.sonicroute.platform.SonicRouteRuntime
import java.util.concurrent.CopyOnWriteArrayList

internal val homeRouteScenarios = setOf("home_output", "home_split", "home_rejected", "home_unplug", "home_renew")

/** Reads both real AudioTracks independently of the routing service. Neither sets a preferred device. */
internal class HomeExclusiveOutputInterop(private val instrument: Instrumentation, private val runtime: SonicRouteRuntime,
    private val page: MainActivity, private val evidence: PhoneUiEvidence?) {
    fun run(pkg: String, scenario: String, before: Bundle, target: NativeAppOutput,
            sample: () -> Bundle, history: List<NativeAppRoutingState>, result: Bundle) {
        val sourceUid = before.getInt("uid")
        val sourceSession = before.getInt("session")
        val originalPort = before.getInt("output")
        val control = CopySample.playTone(960, AudioAttributes.ALLOW_CAPTURE_BY_ALL)
        val controlEvents = CopyOnWriteArrayList<Int>()
        val listener = AudioRouting.OnRoutingChangedListener { controlEvents.add(it.routedDevice?.id ?: 0) }
        val screen = HomeQuickAppsScreen(instrument) { page }
        val store = HomeQuickAppStore(page)
        val pins = store.pins().map { it.packageName }
        val audio = page.getSystemService(AudioManager::class.java)
        val originalVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        try {
            check(pkg !in pins && sourceUid != Process.myUid() && sourceSession != control.audioSessionId)
            control.addOnRoutingChangedListener(listener, Handler(Looper.getMainLooper()))
            screen.awaitUi("control did not start on the same output as the target app") {
                control.playbackHeadPosition > 0 && control.routedDevice?.id == originalPort
            }
            result.putInt("controlUid", Process.myUid())
            result.putInt("controlSession", control.audioSessionId)
            val outputs = instrument.onMain { runtime.nativeAppOutputs() }
            val original = outputs.single { it.id == originalPort }
            result.putString("outputs", outputs.joinToString { "${it.id}/type=${it.type}" })
            fun observe(stage: String, expectedSource: Int) {
                val firstSourceHead = sample().getInt("head")
                val firstControlHead = control.playbackHeadPosition
                repeat(4) {
                    SystemClock.sleep(180)
                    val live = sample()
                    check(live.getInt("uid") == sourceUid && live.getInt("session") == sourceSession &&
                        live.getInt("output") == expectedSource && control.routedDevice?.id == originalPort) {
                        "$stage expected source/control $expectedSource/$originalPort, got ${live.getInt("output")}/${control.routedDevice?.id}"
                    }
                }
                val sourceHead = sample().getInt("head")
                val controlHead = control.playbackHeadPosition
                check(sourceHead != firstSourceHead && controlHead != firstControlHead) { "$stage playback stopped" }
                val measurement = "source $sourceUid/$sourceSession port $expectedSource heads $firstSourceHead->$sourceHead; " +
                    "control ${Process.myUid()}/${control.audioSessionId} port $originalPort heads $firstControlHead->$controlHead"
                result.putString(stage, measurement)
                instrument.sendStatus(1, Bundle().apply { putString(stage, measurement) })
            }
            observe("baseline", originalPort)
            screen.openPicker()
            screen.query(pkg)
            screen.awaitUi("test source missing from Add application") { screen.choices().any { it.packageName == pkg && it.uid == sourceUid } }
            val app = instrument.onMain { screen.choices().single { it.packageName == pkg && it.uid == sourceUid } }
            screen.choose(app)
            screen.expand(pkg)
            fun chip(device: NativeAppOutput) = screen.row(pkg)?.findViewWithTag<View>(device)
            fun observed() = runtime.currentSnapshot().nativeAppRoute.let { it.phase == "observed" &&
                it.packageName == pkg && it.actualDeviceIds == listOf(originalPort) && chip(original)?.isSelected == true }
            screen.awaitUi("current output missing from home row", 15000, ::observed)
            screen.openPicker()
            screen.cancelPicker()
            screen.awaitUi("canceling Add lost the actual output", 15000) { screen.expanded(pkg) && observed() }
            check(instrument.onMain {
                screen.row(pkg)?.findViewById<View>(R.id.home_quick_remove)?.isShown != true
            }) { "remove visible before More" }
            screen.click { chip(target) }
            screen.awaitUi("exclusive switch did not finish", 25000) {
                runtime.currentSnapshot().nativeAppRoute.let { it.packageName == pkg && it.targetId == target.id &&
                    it.phase in setOf("verified", "released", "error") }
            }
            val state = instrument.onMain { runtime.currentSnapshot().nativeAppRoute }
            result.putString("routeReason", state.reason)
            check(!state.isLocalCopy)
            when (scenario) {
                "home_output" -> {
                    check(state.phase == "released" && state.reason == "already_on_output" && target.id == originalPort &&
                        state.originalDeviceIds == listOf(originalPort) && state.actualDeviceIds == listOf(originalPort))
                    check(instrument.onMain { chip(target)?.isSelected == true })
                    observe("sameOutput", originalPort)
                }
                "home_split", "home_unplug", "home_renew" -> {
                    check(state.phase == "verified" && originalPort != target.id && state.originalDeviceIds == listOf(originalPort) &&
                        state.actualDeviceIds == listOf(target.id)) { "switch failed: ${state.phase} ${state.reason}" }
                    check(instrument.onMain { chip(target)?.isSelected == true && chip(original)?.isSelected == false })
                    observe("exclusive", target.id)
                    if (scenario == "home_renew") {
                        val started = SystemClock.elapsedRealtime()
                        for ((mark, age) in listOf("beforeLeaseLimit" to 250_000L, "afterLeaseLimit" to 310_000L)) {
                            SystemClock.sleep((started + age - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                            val snapshot = instrument.onMain { runtime.currentSnapshot() }
                            check(snapshot.permissions.active == Backend.DIRECT_ROOT &&
                                snapshot.nativeAppRoute == state) { "route changed before $mark: ${snapshot.nativeAppRoute}" }
                            observe(mark, target.id)
                            result.putLong("${mark}ElapsedMs", SystemClock.elapsedRealtime() - started)
                        }
                    }
                }
                "home_rejected" -> {
                    check(!state.active && state.phase == "error" && state.reason in setOf(
                        "other_output_changed", "other_output_unverified", "target_readback_failed", "device_readback_unavailable",
                        "platform_route_unavailable", "policy_registration_refused")) {
                        "expected a failed attempt on an available second output: ${state.phase} ${state.reason}"
                    }
                    check(instrument.onMain { chip(target)?.isSelected != true })
                    observe("rollback", originalPort)
                }
            }
            check(instrument.onMain {
                val row = checkNotNull(screen.row(pkg))
                row.findViewById<View>(R.id.home_quick_volume)?.isShown != true &&
                    row.findViewById<View>(R.id.home_quick_mute)?.isShown != true && !runtime.setLocalCopyGain(pkg, 39)
            }) { "exclusive output exposed copy gain" }
            evidence?.saveActivity("home-quick-output", page) { chip(target) }
            if (scenario == "home_unplug") {
                instrument.sendStatus(1, Bundle().apply { putInt("disconnectTestOutput", target.id) })
                screen.awaitUi("disconnect did not release the app route", 40000) {
                    val route = runtime.currentSnapshot().nativeAppRoute
                    !route.active && route.reason == "target_disconnected" && runtime.nativeAppOutputs().none { it.id == target.id }
                }
                observe("disconnected", originalPort)
            } else if (scenario == "home_split" || scenario == "home_renew") {
                val beforeRestore = history.size
                screen.click { screen.row(pkg)?.findViewById(R.id.home_quick_default) }
                try {
                    screen.awaitUi("default did not restore the source's original device", 15000) {
                        history.drop(beforeRestore).any { it.phase == "restored" && it.actualDeviceIds == listOf(originalPort) }
                    }
                } finally {
                    val ended = instrument.onMain { runtime.currentSnapshot().nativeAppRoute }
                    result.putString("restoreState", "${ended.phase}/${ended.reason} ${ended.actualDeviceIds}")
                    result.putString("restoreEvents", history.drop(beforeRestore).joinToString { "${it.phase}/${it.reason}" })
                    result.putInt("sourceAfterRestore", sample().getInt("output"))
                    result.putInt("controlAfterRestore", control.routedDevice?.id ?: 0)
                }
                observe("restored", originalPort)
            }
            val events = controlEvents.toList()
            result.putString("controlRoutingEvents", events.toString())
            if (scenario != "home_rejected") check(events.all { it == originalPort }) { "unrelated app rerouted: $events" }
            check(audio.getStreamVolume(AudioManager.STREAM_MUSIC) == originalVolume) { "system media volume changed" }
            val pin = store.pins().single { it.packageName == pkg }
            instrument.onMain {
                val stale = target.copy(id = Int.MAX_VALUE)
                check(runtime.routePinnedApp(pin, app, stale, copy = false))
                check(runtime.currentSnapshot().nativeAppRoute.let { it.phase == "error" && it.reason == "target_disconnected" && !it.active })
                check(chip(target)?.isSelected != true || target.id == originalPort)
            }
            observe("staleTarget", originalPort)
            screen.click { screen.row(pkg)?.findViewWithTag(R.string.native_route_recheck) }
            screen.awaitUi("recheck after release did not confirm the original output", 15000, ::observed)
            result.putInt("recheckedOutput", originalPort)
        } finally {
            control.removeOnRoutingChangedListener(listener)
            control.release()
            if (instrument.onMain { runtime.currentSnapshot().nativeAppRoute.active }) instrument.onMain { runtime.restoreLocalAppRoute() }
            if (pkg in screen.added && instrument.onMain { screen.row(pkg) != null }) screen.remove(pkg)
        }
        check(instrument.onMain { screen.pins() == pins }) { "unrelated pins changed" }
    }
}
