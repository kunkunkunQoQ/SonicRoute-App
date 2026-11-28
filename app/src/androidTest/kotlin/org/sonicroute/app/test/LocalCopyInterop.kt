package org.sonicroute.app.test

import android.app.Instrumentation
import android.app.NotificationManager
import android.app.PendingIntent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.TextView
import org.sonicroute.app.MainActivity
import org.sonicroute.app.R
import org.sonicroute.core.Backend
import org.sonicroute.core.NativeAppRoutingPipe
import org.sonicroute.platform.HomeQuickAppStore
import org.sonicroute.platform.NativeAppOutput
import org.sonicroute.platform.NativeAppRoutingState
import org.sonicroute.platform.SonicRouteConnectionService
import org.sonicroute.platform.R as PlatformR
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot
import java.util.concurrent.CopyOnWriteArrayList

/** Optional device test. The test APK owns the source track. The product UID owns the competing tone. */
internal class LocalCopyInterop(private val instrument: Instrumentation, private val runtime: SonicRouteRuntime,
    private val page: MainActivity, private val evidence: PhoneUiEvidence?) {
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

    private fun notificationButton(manager: NotificationManager, label: String, previous: PendingIntent? = null): PendingIntent {
        var button: PendingIntent? = null
        await("notification button missing: $label", 15000) {
            val notification = manager.activeNotifications.singleOrNull {
                it.id == SonicRouteConnectionService.NOTIFICATION_ID && it.packageName == page.packageName
            }?.notification
            button = notification?.actions.orEmpty().singleOrNull { it.title.toString() == label }?.actionIntent
            button != null && button != previous
        }
        return checkNotNull(button)
    }

    private fun cancelBeforeForegroundDelivery(pkg: String, uid: Int, target: NativeAppOutput) {
        val store = HomeQuickAppStore(page)
        val pin = store.pins().single { it.packageName == pkg }
        val app = checkNotNull(store.resolve(pin)).also { check(it.uid == uid) }
        var canceled = false
        val cancel: (SonicRouteRuntimeSnapshot) -> Unit = { snap ->
            if (!canceled && snap.nativeAppRoute.let { it.phase == "copying" && it.packageName == pkg && it.targetId == target.id } &&
                runtime.isForegroundServiceStarting()) {
                canceled = true
                runtime.restoreLocalAppRoute()
            }
        }
        // Starting and canceling in a single main-loop dispatch puts cancellation before Service.onStartCommand.
        instrument.onMain {
            check(!runtime.isForegroundServiceRunning() && !runtime.isForegroundServiceStarting())
            runtime.attachUi(cancel)
            try {
                check(runtime.routePinnedApp(pin, app, target, copy = true) && canceled)
                check(runtime.currentSnapshot().nativeAppRoute.reason == "operation_canceled" && runtime.isForegroundServiceStarting())
            } finally { runtime.detachUi(cancel) }
        }
        val notifications = page.getSystemService(NotificationManager::class.java)
        await("canceled foreground start did not finish") {
            instrument.onMain { !runtime.isForegroundServiceStarting() && !runtime.isForegroundServiceRunning() } &&
                notifications.activeNotifications.none { it.id == SonicRouteConnectionService.NOTIFICATION_ID }
        }
    }

    fun run(scenario: String, pkg: String, targetId: Int, result: Bundle) {
        require(scenario in homeRouteScenarios || scenario in setOf("home_copy", "allow", "silent", "protected", "system_only", "cancel", "idle_cancel", "revoke", "disconnect", "same_output", "backend_denied"))
        val homeCopy = scenario == "home_copy"
        val allowedCopy = homeCopy || scenario == "allow"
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
        val entry = CopyEntryScreen(instrument, runtime, page, pkg, homeCopy)
        var competing: AudioTrack? = null
        var ownsSource = false
        instrument.onMain { runtime.attachUi(observe) }
        try {
            fun sample(method: String, arg: String? = null) = checkNotNull(client.call(method, arg, null))
            val signal = when (scenario) {
                "protected", "system_only" -> scenario
                "home_renew" -> "renewal_tone"
                "home_copy", "allow", "disconnect", "same_output", "backend_denied", "idle_cancel" -> "tone"
                in homeRouteScenarios -> "tone"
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
            val requestedPort = if (sameOutput || backendDenied || idleCancel || scenario == "home_output") {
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
            if (scenario in homeRouteScenarios) {
                val target = instrument.onMain { runtime.nativeAppOutputs().single { it.id == requestedPort } }
                HomeExclusiveOutputInterop(instrument, runtime, page, evidence).run(
                    pkg, scenario, before, target, { sample("read") }, history, result)
                check(history.none { it.isLocalCopy }) { "exclusive selection started local copy" }
                return
            }
            if (idleCancel) check(!sample("stop").containsKey("session"))
            if (negativeControl || allowedCopy) {
                val other = CopySample.playTone(960, AudioAttributes.ALLOW_CAPTURE_BY_ALL)
                competing = other
                await("competing_uid_inactive") { other.playbackHeadPosition > 0 && other.routedDevice != null }
                if (allowedCopy) {
                    check(other.routedDevice?.id == sourcePort && other.audioSessionId != session)
                    result.putInt("controlUid", Process.myUid())
                    result.putInt("controlSession", other.audioSessionId)
                }
            }
            if (allowedCopy) entry.requireUnpinned()
            if (homeCopy) entry.pin(uid)
            val target = instrument.onMain {
                val target = runtime.nativeAppOutputs().single { it.id == requestedPort }
                if (homeCopy) return@onMain target
                check(runtime.currentSnapshot().audio.appCatalog.entries.single { it.packageName == pkg }.uid == uid)
                if (!backendDenied) {
                    check(!runtime.copyLocalAppAudio(pkg, Process.myUid(), target))
                    check(!runtime.copyLocalAppAudio(instrument.targetContext.packageName, uid, target))
                    for (stale in listOf(target.copy(id = Int.MAX_VALUE), target.copy(address = target.address + "#retired"))) {
                        check(runtime.copyLocalAppAudio(pkg, uid, stale))
                        check(runtime.currentSnapshot().nativeAppRoute.let { !it.active && it.reason == "target_disconnected" })
                    }
                }
                target
            }
            if (!homeCopy) entry.selectDialogSource()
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
            if (sameOutput || idleCancel) {
                // The chooser excludes a confirmed original port. These exercise the backend guard and idle cancellation.
                instrument.onMain { check(runtime.copyLocalAppAudio(pkg, uid, target)) }
            } else {
                result.putString("firstLevelAction", entry.start(target, sourcePort, allowedCopy, evidence))
            }
            val generation = instrument.onMain {
                if (runtime.currentSnapshot().nativeAppRoute.active) check(!runtime.copyLocalAppAudio(pkg, uid, target))
                runtime.currentSnapshot().permissions.generation
            }
            fun stopThroughUi() = entry.stop()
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
            } else if (allowedCopy || scenario == "disconnect") {
                requireVerifiedCopy()
                val during = sample("read")
                check(during.getInt("session") == session && during.getInt("output") == before.getInt("output"))
                await("original_track_stalled_during_copy", 2000) {
                    sample("read").getInt("head") != during.getInt("head") && route().phase == "copy_verified"
                }
                check(instrument.onMain { rows(R.id.route_output).filterIsInstance<RadioButton>().none { it.isChecked } })
                if (allowedCopy) {
                    val audio = instrument.targetContext.getSystemService(AudioManager::class.java)
                    val systemVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                    await("initial_copy_gain_missing") { route().let { it.copyGainPercent == 100 && !it.copyGainPending } }
                    entry.requireNativeChoicesHidden()
                    fun measureGain(percent: Int) {
                        val other = checkNotNull(competing)
                        val otherHead = other.playbackHeadPosition
                        val start = sample("read")
                        // Allow six whole 100 ms windows at the independent Bluetooth receiver.
                        SystemClock.sleep(720)
                        val end = sample("read")
                        check(start.getInt("session") == session && end.getInt("session") == session &&
                            end.getInt("head") != start.getInt("head") && end.getInt("output") == sourcePort &&
                            other.routedDevice?.id == sourcePort && other.playbackHeadPosition != otherHead &&
                            route().let { it.phase == "copy_verified" && it.copyGainPercent == percent && !it.copyGainPending })
                        result.putString("tracksAt${percent}Percent", "source $uid/$session port $sourcePort heads ${start.getInt("head")}->${end.getInt("head")}; " +
                            "control ${Process.myUid()}/${other.audioSessionId} port ${other.routedDevice?.id} heads $otherHead->${other.playbackHeadPosition}")
                    }
                    measureGain(100)
                    instrument.onMain {
                        check(!runtime.setLocalCopyGain(instrument.targetContext.packageName, 15))
                        check(!runtime.setLocalCopyGain(pkg, 101))
                    }
                    fun requireGain(gain: Int) {
                        await("copy_gain_unconfirmed_$gain") { route().let {
                            it.phase == "copy_verified" && it.packageName == pkg && it.actualDeviceIds == listOf(target.id) &&
                                it.copyGainPercent == gain && !it.copyGainPending
                        } }
                        await("copy_slider_unconfirmed_$gain") { instrument.onMain {
                            (entry.view(entry.sliderId) as? SeekBar)?.progress == gain &&
                                (entry.view(entry.valueId) as? TextView)?.text?.toString() == page.getString(R.string.volume_percent, gain)
                        } }
                        requireSourceContinues()
                        check(audio.getStreamVolume(AudioManager.STREAM_MUSIC) == systemVolume)
                    }
                    for ((index, gain) in listOf(37, 0, 37).withIndex()) {
                        if (homeCopy && index > 0) entry.tapMute() else {
                            entry.revealSlider()
                            instrument.onMain {
                                val slider = entry.view(entry.sliderId) as SeekBar
                                val args = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, gain.toFloat()) }
                                check(slider.performAccessibilityAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args))
                            }
                        }
                        requireGain(gain)
                        measureGain(gain)
                        if (index == 0) entry.saveGain(evidence)
                    }
                    val notifications = page.getSystemService(NotificationManager::class.java)
                    val notificationsEnabled = notifications.areNotificationsEnabled() &&
                        notifications.getNotificationChannel(SonicRouteConnectionService.CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
                    if (homeCopy && notificationsEnabled) {
                        val mute = page.getString(PlatformR.string.notification_local_copy_mute)
                        val first = notificationButton(notifications, mute)
                        first.send()
                        requireGain(0)
                        entry.tapMute()
                        requireGain(37)
                        notificationButton(notifications, mute, previous = first).send()
                        requireGain(0)
                        notificationButton(notifications, page.getString(PlatformR.string.notification_local_copy_unmute, 37)).send()
                        requireGain(37)
                        notificationButton(notifications, page.getString(PlatformR.string.notification_local_copy_stop)).send()
                        result.putString("notificationCopy", "notification mute; home restored 37%; notification mute and restore to 37%; notification stop")
                        if (!instrument.onMain { runtime.currentSnapshot().lifecycle.lanEnabled }) {
                            await("local playback notification remained after stop") {
                                !instrument.onMain { runtime.isForegroundServiceRunning() } &&
                                    notifications.activeNotifications.none { it.id == SonicRouteConnectionService.NOTIFICATION_ID }
                            }
                            result.putString("notificationAfterStop", "cleared with local playback; PC access off")
                        }
                    } else {
                        if (homeCopy) result.putString("notificationCopy", "skipped: app or channel notifications disabled")
                        stopThroughUi()
                    }
                } else {
                    instrument.sendStatus(1, Bundle().apply { putInt("disconnectTestOutput", target.id) })
                }
                await("copy_did_not_stop", if (allowedCopy) 9000 else 50000) { !route().active }
                check(route().phase == "released" && route().reason == if (allowedCopy) "local_copy_stopped" else "target_disconnected")
                if (allowedCopy) {
                    check(route().copyGainPercent == null && instrument.onMain { !runtime.setLocalCopyGain(pkg, 50) })
                    entry.requireNativeChoicesRestored(sourcePort, target.id, evidence)
                    result.putString("nativeChoices", "hidden during verified playback; both $sourcePort and ${target.id} enabled after stop")
                    val other = checkNotNull(competing)
                    val headAfterStop = other.playbackHeadPosition
                    await("control_stalled_after_stopping_copy", 2000) { other.routedDevice?.id == sourcePort && other.playbackHeadPosition != headAfterStop }
                    result.putString("copyGain", "first-level ${if (homeCopy) "home slider + mute/unmute" else "dialog slider"} confirmed 100/37/0/37; both original sessions continued on $sourcePort; system media index held")
                }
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
            if (!allowedCopy && scenario != "disconnect") check(history.none { it.phase == "copy_verified" })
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
            if (allowedCopy) {
                if (homeCopy && !instrument.onMain { runtime.currentSnapshot().lifecycle.lanEnabled }) {
                    cancelBeforeForegroundDelivery(pkg, uid, target)
                    requireSourceContinues()
                    result.putString("foregroundStartCancel", "canceled before service callback; pending start finished, notification removed, original track continued")
                }
                check(!sample("stop").containsKey("session"))
                val since = history.size
                result.putInt("canceledChoicesWithoutSource", entry.cancelWithoutSource())
                check(history.drop(since).none { it.isLocalCopy && it.active } && !sample("read").containsKey("session"))
                val other = checkNotNull(competing)
                val head = other.playbackHeadPosition
                await("control_stalled_during_cancel", 2000) { other.routedDevice?.id == sourcePort && other.playbackHeadPosition != head }
            }
            result.putString("routeReason", final.reason)
        } finally {
            try {
                competing?.release()
                if (ownsSource) client.call("stop", null, null)
            } finally {
                client.close()
                if (homeCopy) {
                    if (route().active) {
                        instrument.onMain { runtime.restoreLocalAppRoute() }
                        await("test copy cleanup did not stop") { !route().active }
                    }
                    entry.close()
                }
                instrument.onMain { runtime.detachUi(observe) }
            }
        }
    }

}
