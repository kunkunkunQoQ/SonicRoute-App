package org.sonicroute.app.test

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.FileObserver
import android.os.SystemClock
import android.util.Base64
import android.view.View
import org.sonicroute.app.MainActivity
import org.sonicroute.app.R
import org.sonicroute.platform.SonicRouteRuntime
import java.io.File
import java.security.KeyFactory
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.FutureTask
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/** Test APK only. The host retains the private key used to unwrap the single-use invitation. */
class LanInteropRunner : Instrumentation() {
    private lateinit var args: Bundle
    private var eventFile: File? = null

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        args = arguments
        start()
    }

    private fun <T> ui(action: () -> T): T {
        val work = FutureTask(action)
        runOnMainSync(work)
        return work.get()
    }

    private fun status(name: String, value: String) {
        eventFile?.appendText("INSTRUMENTATION_STATUS: $name=$value\n")
        sendStatus(1, Bundle().apply { putString(name, value) })
    }

    private fun receiverState() {
        val receipt = Bundle()
        val pages = InteropActivity(this)
        try {
            val desired = args.getString("desired")
            require(desired in setOf("on", "off"))
            pages.launch()
            val runtime = SonicRouteRuntime.getInstance(targetContext)
            val trusted = ui { runtime.currentSnapshot().lan.trustedPeers.map { it.fingerprintSha256 }.toSet() }
            ui {
                if (desired == "on") runtime.startLanByUser(openPairing = false)
                else runtime.stopLanByUser()
            }
            val until = SystemClock.elapsedRealtime() + 8000
            while (ui { runtime.currentSnapshot().let { it.lan.listening != (desired == "on") || it.lifecycle.lanEnabled != (desired == "on") } }
                && SystemClock.elapsedRealtime() < until) SystemClock.sleep(140)
            check(ui { runtime.currentSnapshot().let {
                it.lifecycle.lanEnabled == (desired == "on") && it.lan.listening == (desired == "on") &&
                    it.lan.trustedPeers.map { peer -> peer.fingerprintSha256 }.toSet() == trusted
            } })
            receipt.putString("receiver", desired)
        } catch (e: Exception) { receipt.putString("failure", e.javaClass.simpleName) }
        finally { pages.close(); finish(if (receipt.containsKey("receiver")) Activity.RESULT_OK else Activity.RESULT_CANCELED, receipt) }
    }

    override fun onStart() {
        if (args.getString("mode") == "receiver-state") { receiverState(); return }
        if (args.getString("mode") == "navigation-ui") {
            NavigationUiInterop(this, args.getString("evidence")).run()
            return
        }
        if (args.getString("mode") == "business-ui") {
            BusinessUiInterop(this, args.getString("evidence")).run()
            return
        }
        if (args.getString("mode") == "owned-focus") {
            OwnedFocusInterop(this).run()
            return
        }
        if (args.getString("mode") == "media-session") {
            MediaSessionInterop(this, args.getString("evidence")).run()
            return
        }
        if (args.getString("mode") == "saf-restore") {
            SharedFolderRestoreInterop(this, args.getString("phase")).run()
            return
        }
        if (args.getString("mode") == "appearance") {
            AppearanceInterop(this, args.getString("evidence")).run()
            return
        }
        if (args.getString("mode") == "route") {
            NativeRouteInterop(this, args).run()
            return
        }
        val result = Bundle()
        val pages = InteropActivity(this)
        var cleanup: (() -> Unit)? = null
        var testMedia: OwnedWavSession? = null
        var stage = "prepare"
        try {
            val pin = requireNotNull(args.getString("pin")).also { require(it.matches(Regex("[A-F0-9]{64}"))) }
            val run = requireNotNull(args.getString("run")).also { require(it.matches(Regex("[a-f0-9]{32}"))) }
            val roaming = args.getString("wifiReturn") == "yes"
            if (roaming) eventFile = File(targetContext.cacheDir, "interop-$run.events").also { check(it.createNewFile()) }
            val nearby = args.getString("nearby") == "yes"
            val cipher = if (nearby) null else {
                val key = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(
                    Base64.decode(requireNotNull(args.getString("wrap")), Base64.URL_SAFE or Base64.NO_WRAP)))
                Cipher.getInstance("RSA/ECB/OAEPPadding").apply {
                    init(Cipher.ENCRYPT_MODE, key, OAEPParameterSpec("SHA-256", "MGF1",
                        MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
                }
            }
            val approveNearby = File(targetContext.cacheDir, "interop-$run.nearby")
            var displayedNearby: String? = null
            val completed = File(targetContext.cacheDir, "interop-$run.done")
            val lookup = File(targetContext.cacheDir, "interop-$run.media-lookup")
            val keyReceipt = File(targetContext.cacheDir, "interop-$run.media-key")
            val liveFrames = args.getString("liveUi") == "yes"
            val captureUiMedia = args.getString("uiMedia") == "yes"
            val liveRequest = File(targetContext.cacheDir, "interop-$run.ui")
            val verifyWindowMedia = File(targetContext.cacheDir, "interop-$run.ui-verify")
            var liveGallery: PhoneUiEvidence? = null
            var restoreMediaOff = false
            var originalMediaOn = false
            check(!completed.exists())
            stage = "launch-window"
            pages.launch()
            waitForIdleSync()
            val runtime = SonicRouteRuntime.getInstance(targetContext)
            val visibleBy = SystemClock.elapsedRealtime() + 8_000
            fun readyPage() = ui { pages.current?.takeIf { p ->
                val computer = p.findViewById<View>(R.id.nav_pc)
                !p.isFinishing && !p.isDestroyed && p.hasWindowFocus() && computer != null && computer.isShown && computer.isEnabled
            } }
            var foreground = readyPage()
            while (foreground == null && SystemClock.elapsedRealtime() < visibleBy) {
                SystemClock.sleep(80)
                foreground = readyPage()
            }
            if (foreground == null) {
                stage = ui {
                    val p = pages.current ?: return@ui "launch-no-resumed-product"
                    val control = p.findViewById<View>(R.id.nav_pc)
                    val named = p.resources.getIdentifier("nav_pc", "id", p.packageName)
                    "launch-focus${p.hasWindowFocus()}-attached${p.window.decorView.isAttachedToWindow}" +
                        "-shown${control?.isShown}-enabled${control?.isEnabled}-matched${named == R.id.nav_pc}"
                }
            }
            val page = requireNotNull(foreground) { "no_resumed_focused_product_navigation" }
            fun press(id: Int) {
                val view = page.findViewById<View>(id)
                check(view.isShown && view.isEnabled)
                view.performClick()
            }
            stage = "initial-state"
            ui {
                val original = runtime.currentSnapshot()
                check(!original.lifecycle.lanEnabled && original.lan.trustedPeers.none { it.fingerprintSha256 == pin })
            }
            stage = "navigate"
            ui {
                press(R.id.nav_pc)
                check(page.findViewById<View>(R.id.panel_pc).isShown)
            }
            cleanup = {
                ui {
                    if (runtime.currentSnapshot().lan.trustedPeers.any { it.fingerprintSha256 == pin }) runtime.revokePeer(pin)
                    runtime.stopLanByUser()
                    if (restoreMediaOff) {
                        runtime.setPublishedMediaEnabled(false)
                        check(!runtime.currentSnapshot().publishedMediaEnabled)
                        result.putString("media_sharing", "restored_off")
                    } else if (originalMediaOn) {
                        check(runtime.currentSnapshot().publishedMediaEnabled)
                        result.putString("media_sharing", "preserved_on")
                    }
                }
                lookup.delete()
                keyReceipt.delete()
                completed.delete()
                liveRequest.delete()
                verifyWindowMedia.delete()
                approveNearby.delete()
                File(targetContext.cacheDir, "interop-$run.qq.png").delete()
                File(targetContext.cacheDir, "interop-$run.qq.json").delete()
                liveGallery?.discardLiveFrames()
            }
            liveGallery = if (liveFrames) PhoneUiEvidence(this, run) else null
            val mediaCheck = args.getString("media") == "yes"
            val mayPublishFixture = ui { runtime.currentSnapshot().let { it.media.accessGranted &&
                (it.publishedMediaEnabled || args.getString("temporaryMediaConsent") == "yes") } }
            if (captureUiMedia && !mayPublishFixture && !mediaCheck) result.putString("media_sharing", "untouched")
            if (mediaCheck || (captureUiMedia && mayPublishFixture)) {
                stage = "phone-media-consent"
                ui {
                    check(runtime.currentSnapshot().media.accessGranted)
                    originalMediaOn = runtime.currentSnapshot().publishedMediaEnabled
                    if (args.getString("temporaryMediaConsent") == "yes" && !runtime.currentSnapshot().publishedMediaEnabled) {
                        press(R.id.nav_settings)
                        restoreMediaOff = true
                        if (page.findViewById<View>(R.id.media_share)?.isShown != true) {
                            press(R.id.settings_sharing_toggle)
                        }
                        press(R.id.media_share)
                        press(R.id.nav_pc)
                    }
                    check(runtime.currentSnapshot().publishedMediaEnabled)
                }
                stage = "owned-wav"
                val owned = OwnedWavSession(this)
                testMedia = owned
                owned.prepare(startPlaying = true)
                check(ui { owned.playing })
                status("media", "owned_wav_ready")
            }
            stage = "open-invitation"
            ui {
                if (page.findViewById<View>(R.id.btn_lan_pair)?.isShown == true) press(R.id.btn_lan_pair)
                else {
                    if (page.findViewById<View>(R.id.pc_pair_new)?.isShown != true) press(R.id.pc_details_toggle)
                    press(R.id.pc_pair_new)
                }
            }
            var issued = false
            var approved = false
            var aliasApproved = false
            var fixtureFileApproved = false
            val captureSource = args.getString("captureSource").orEmpty()
            val captureMarker = File(targetContext.cacheDir, "interop-$run.capture")
            var captureRequested = false
            var scopeNotice = false
            var pairedFrameSaved = false
            var suppliedIcon = false
            var fallbackGrant: Long? = null
            var observed = false
            var connected = false
            var restartStage = 0
            var previousPort = 0
            var stoppedAt = 0L
            var roamStage = 0
            var roamReturnedAt = 0L
            val roamArm = File(targetContext.cacheDir, "interop-$run.roam")
            val restartMarker = File(targetContext.cacheDir, "interop-$run.restart")
            val idleMarker = File(targetContext.cacheDir, "interop-$run.soak-idle")
            val clipboard = if (args.getString("clipboard") == "yes") ClipboardInterop(page, runtime, run, pin) {
                status("clipboard", it)
            } else null
            val start = SystemClock.elapsedRealtime()
            val timeoutMs = (args.getString("seconds")?.toLongOrNull() ?: 360L).coerceIn(60L, 44160L) * 1000L
            try { while (SystemClock.elapsedRealtime() - start < timeoutMs) {
                val lan = ui { runtime.currentSnapshot().lan }
                val advertisedName = lan.nsdServiceName
                if (nearby && !issued && lan.activeInvite != null && lan.nsdRegistered && advertisedName != null) {
                    issued = true
                    if (args.getString("productWindow") == "yes")
                        status("nearby_endpoint", "${requireNotNull(lan.localIp)}:${lan.port}")
                    status("nearby_service", advertisedName)
                }
                lan.activeInvite?.takeIf { !nearby && !issued }?.let { invite ->
                    val encoded = invite.toCopyableText().toByteArray(Charsets.UTF_8)
                    val wrapped = try { checkNotNull(cipher).doFinal(encoded) } finally { encoded.fill(0) }
                    issued = true
                    status("wrapped", Base64.encodeToString(wrapped, Base64.NO_WRAP))
                }
                if (!approved && lan.pendingPairing != null) {
                    stage = "confirm"
                    ui {
                        val pending = requireNotNull(runtime.currentSnapshot().lan.pendingPairing)
                        check(pending.peerFingerprintSha256 == pin)
                        val name = args.getString("peerName64")?.let { String(Base64.decode(it, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8) }
                            ?: "SonicRoute Interop"
                        check(pending.displayName == name)
                        if (nearby) {
                            val code = requireNotNull(pending.verificationCode)
                            val label = page.findViewById<android.widget.TextView>(R.id.lan_verification_code)
                            check(page.hasWindowFocus() && label.isShown && code.matches(Regex("[0-9]{8}"))
                                && label.text.filter { it in '0'..'9' }.toString() == code)
                            val digest = org.sonicroute.core.SrapCrypto.toHexLower(org.sonicroute.core.SrapCrypto.sha256(code.toByteArray(Charsets.US_ASCII)))
                            if (displayedNearby != digest) {
                                displayedNearby = digest
                                status("nearby_compare", digest)
                            }
                            if (!approveNearby.isFile) return@ui
                            check(approveNearby.readText().trim() == digest && approveNearby.delete())
                        }
                        press(R.id.btn_pair_confirm)
                        approved = true
                    }
                    if (approved) stage = "observe"
                }
                val now = lan.connectedPeers.any { it.fingerprintSha256 == pin }
                if (now && !suppliedIcon && args.getString("qqIcon") == "yes") {
                    suppliedIcon = true
                    status("qq_icon", if (runCatching { SingleLauncherInterop.write(targetContext, run) }.isSuccess) "ready" else "unavailable")
                }
                val ownedMedia = testMedia
                fun soleOwnedPlaying(): Boolean = ui {
                    val current = runtime.currentSnapshot()
                    ownedMedia != null && ownedMedia.playing && current.publishedMediaEnabled &&
                        current.lan.connectedPeers.count { it.fingerprintSha256 == pin } == 1 &&
                        current.media.players.filter { it.playing }.singleOrNull()?.let(ownedMedia::owns) == true
                }
                if (liveFrames && verifyWindowMedia.isFile && verifyWindowMedia.delete())
                    status("windows_media_verified", if (soleOwnedPlaying()) "yes" else "no")
                val gallery = liveGallery
                if (now && gallery != null && liveRequest.isFile && liveRequest.delete()) {
                    stage = "live-ui"
                    val livePage = ui { requireNotNull(pages.current) }
                    fun samePeer(): Boolean = runtime.currentSnapshot().lan.let { state ->
                        state.activeInvite == null && state.pendingPairing == null &&
                            state.connectedPeers.count { it.fingerprintSha256 == pin } == 1
                    }
                    ui {
                        fun pressLive(id: Int) = livePage.findViewById<View>(id).let { check(it.isShown && it.isEnabled && it.performClick()) }
                        pressLive(R.id.nav_pc)
                        val state = runtime.currentSnapshot().lan
                        if (approved && state.activeInvite != null && state.pendingPairing == null &&
                            state.connectedPeers.any { it.fingerprintSha256 == pin } && state.trustedPeers.any { it.fingerprintSha256 == pin }) {
                            pressLive(R.id.pc_close_pairing)
                        }
                        if (livePage.findViewById<View>(R.id.pc_management)?.isShown == true) pressLive(R.id.pc_details_toggle)
                    }
                    gallery.saveActivity("connected-peer", livePage) {
                        val state = runtime.currentSnapshot().lan
                        val active = state.connectedPeers.distinctBy { it.fingerprintSha256 }
                        val peer = active.singleOrNull { it.fingerprintSha256 == pin }
                        if (!samePeer() || peer == null || state.trustedPeers.none { it.fingerprintSha256 == pin }) null else {
                            val status = livePage.findViewById<android.widget.TextView>(R.id.lan_status)
                            if (active.size == 1 && status.isShown &&
                                status.text.contains(livePage.getString(R.string.pc_connected_to, peer.displayName))) return@saveActivity status
                            val rows = livePage.findViewById<android.view.ViewGroup>(R.id.lan_peers_container)
                            val online = livePage.getString(R.string.lan_peer_online)
                            fun find(view: View): View? {
                                if (view is android.widget.TextView) {
                                    val lines = view.text.toString().lines()
                                    if (lines.drop(1).any { it == online } && (active.size == 1 ||
                                            lines.firstOrNull() == peer.displayName && active.count { it.displayName == peer.displayName } == 1)) return view
                                }
                                if (view is android.view.ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
                                return null
                            }
                            find(rows)
                        }
                    }
                    var gotMedia = false
                    if (captureUiMedia && ownedMedia != null) {
                        ui { press(R.id.nav_audio) }
                        gotMedia = runCatching {
                            gallery.saveMediaCard("connected-owned-wav", page) {
                                if (samePeer()) mediaCard(page, runtime, ownedMedia, true) else null
                            }
                        }.isSuccess
                    }
                    check(ui { samePeer() })
                    status("windows_media_ready", if (gotMedia && soleOwnedPlaying()) "yes" else "no")
                    status("phone_ui", if (gotMedia) "peer_and_owned_wav" else "peer")
                    pairedFrameSaved = true
                    stage = "observe"
                }
                if (now && ownedMedia != null && lookup.isFile) {
                    val own = ui { runtime.currentSnapshot().media.players.singleOrNull(ownedMedia::owns) }
                    if (own != null && lookup.delete()) {
                        val tempKey = File(targetContext.cacheDir, "interop-$run.media-key.tmp")
                        try { tempKey.writeText(own.sessionKey); check(tempKey.renameTo(keyReceipt)) }
                        finally { tempKey.delete() }
                    }
                }
                if (roaming) when (roamStage) {
                    0 -> if (now && roamArm.isFile) { roamArm.delete(); roamStage = 1; status("roam", "armed") }
                    1 -> if (!now && lan.waitingForLan && !lan.listening) { roamStage = 2; status("roam", "offline") }
                    2 -> if (now && lan.listening && lan.activeInvite == null && lan.pendingPairing == null) {
                        roamStage = 3; roamReturnedAt = SystemClock.elapsedRealtime(); status("roam", "pinned_peer_returned")
                    }
                    3 -> if (SystemClock.elapsedRealtime() - roamReturnedAt > 12_000) completed.createNewFile()
                }
                if (args.getString("restart") == "yes") when (restartStage) {
                    0 -> if (now && restartMarker.isFile) {
                        restartMarker.delete(); previousPort = lan.port
                        check(lan.trustedPeers.count { it.fingerprintSha256 == pin } == 1)
                        ui { runtime.stopLanByUser() }
                        restartStage = 1
                    }
                    1 -> if (!lan.listening && !now) {
                        stoppedAt = SystemClock.elapsedRealtime(); restartStage = 2; status("restart", "stopped")
                    }
                    2 -> if (SystemClock.elapsedRealtime() - stoppedAt >= 1800) {
                        ui { check(page.hasWindowFocus()); runtime.startLanByUser(false) }
                        restartStage = 3
                    }
                    3 -> if (lan.listening && lan.port in 1..65535) {
                        check(lan.activeInvite == null && lan.pendingPairing == null)
                        restartStage = 4
                        status("restart", if (previousPort == lan.port) "same_port" else "new_port")
                    }
                    4 -> if (now) {
                        check(lan.activeInvite == null && lan.trustedPeers.count { it.fingerprintSha256 == pin } == 1)
                        restartStage = 5; status("restart", "reconnected")
                    }
                }
                if (now && !captureRequested && captureSource in setOf("bin.mt.plus", "cn.wenyu.bodian") &&
                    captureMarker.isFile && ui { pages.current?.hasWindowFocus() == true }) {
                    stage = "audio-system-consent"
                    captureRequested = true
                    captureMarker.delete()
                    val picker = CaptureDialogInterop(this)
                    picker.observeChooser(run, {
                        val picked = ui {
                            val activePage = pages.current ?: return@ui null
                            val snap = runtime.currentSnapshot()
                            val sid = runtime.captureSessionForPeer(pin) ?: return@ui null
                            if (!activePage.hasWindowFocus() || snap.lan.connectedPeers.count { it.fingerprintSha256 == pin } != 1) return@ui null
                            val nav = activePage.findViewById<View>(R.id.nav_pc)
                            if (!nav.isShown || !nav.isEnabled || !nav.performClick()) return@ui null
                            val action = activePage.findViewById<View>(R.id.capture_playback)
                            if (!action.isShown || !action.isEnabled || !action.performClick()) return@ui null
                            sid to (snap.lan.connectedPeers.distinctBy { it.fingerprintSha256 }.size > 1)
                        }
                        if (picked?.second == true) check(picker.selectPeer(pin) { ui { runtime.captureSessionForPeer(pin) == picked.first } })
                        picked != null
                    }) { state -> status("capture", state) }
                    stage = "audio-consent-result"
                }
                if (now && captureRequested && fallbackGrant == null) {
                    val capture = ui { runtime.currentSnapshot().playbackSharing }
                    if (capture?.peer == pin && capture.needsAudioScope) {
                        stage = "explicit-audio-scope"
                        if (!scopeNotice) { scopeNotice = true; status("capture", "scope_waiting_for_app_ui") }
                        val resumed = pages.current
                        if (resumed != null && uiAutomation.rootInActiveWindow?.packageName == targetContext.packageName) {
                            CaptureDialogInterop(this).chooseApprovedSource(resumed, runtime, pin, captureSource, capture.grantId, run)
                            fallbackGrant = capture.grantId
                            status("capture", "explicit_fixture_app_selected")
                        }
                    } else if (capture?.peer == pin && capture.ready) {
                        if (capture.app != captureSource) {
                            ui { if (runtime.currentSnapshot().playbackSharing?.grantId == capture.grantId) runtime.stopSharingPlayback() }
                            error("projection_selected_other_source")
                        }
                        fallbackGrant = capture.grantId
                        status("capture", "verified_fixture_app_selected")
                    }
                }
                val alias = lan.aliasBinding
                if (!aliasApproved && args.getString("alias") == "yes" && alias != null && !alias.awaitingProof) {
                    ui {
                        val current = requireNotNull(runtime.currentSnapshot().lan.aliasBinding)
                        check(current.confirmationId == alias.confirmationId && current.peerFingerprintSha256 == pin &&
                            current.displayName == "SonicRoute Interop" && !current.awaitingProof)
                        press(R.id.alias_allow)
                    }
                    aliasApproved = true
                }
                if (!fixtureFileApproved && args.getString("confirmFixtureFile") == "yes") {
                    val offer = ui { runtime.currentSnapshot().files.offer }
                    if (offer != null && offer.name.matches(Regex("SonicRoute-transfer-[a-f0-9]{12}\\.bin")) &&
                        offer.size == 1_048_593L && offer.fingerprint == pin && offer.peer == "SonicRoute Interop") {
                        val marker = File(targetContext.cacheDir, "interop-$run.${offer.name}")
                        if (marker.isFile) {
                            ui {
                                check(runtime.currentSnapshot().files.offer == offer && page.hasWindowFocus())
                                press(R.id.file_offer_accept)
                            }
                            fixtureFileApproved = true
                            marker.delete()
                            status("file", "confirmed_test_receipt")
                        }
                    }
                }
                if (now != connected) {
                    connected = now
                    if (now) observed = true
                    status("peer", if (now) "connected" else "disconnected")
                }
                if (clipboard != null && clipboard.result == null) ui { clipboard.step() }
                if (now && args.getString("pcListenFixture") == "yes" && (!liveFrames || pairedFrameSaved) && !result.containsKey("pc_listen"))
                    result.putString("pc_listen", PcListeningInterop(this, page, runtime, run, pin, ::status).run())
                if (completed.exists()) break
                if (now && idleMarker.isFile) {
                    idleMarker.delete()
                    if (args.getString("backgroundSoak") == "yes") {
                        if (ui { page.hasWindowFocus() }) ui { check(page.moveTaskToBack(true)) }
                        val hiddenBy = SystemClock.elapsedRealtime() + 5000
                        while (ui { page.hasWindowFocus() } && SystemClock.elapsedRealtime() < hiddenBy) SystemClock.sleep(160)
                        check(ui { !page.hasWindowFocus() && runtime.currentSnapshot().lan.connectedPeers.any { it.fingerprintSha256 == pin } })
                        result.putString("soak_visibility", "background_event_wait")
                    }
                    val done = CountDownLatch(1)
                    val watcher = object : FileObserver(targetContext.cacheDir, FileObserver.CREATE or FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE) {
                        override fun onEvent(event: Int, path: String?) { if (path == completed.name) done.countDown() }
                    }
                    watcher.startWatching()
                    try {
                        if (!completed.exists()) done.await(timeoutMs - (SystemClock.elapsedRealtime() - start), TimeUnit.MILLISECONDS)
                    } finally { watcher.stopWatching() }
                    if (completed.exists()) break
                }
                if (!approved && SystemClock.elapsedRealtime() - start > 110_000) error("pair timeout")
                SystemClock.sleep(180)
            } } finally {
                if (clipboard != null) {
                    ui { clipboard.close() }
                    result.putString("clipboard", clipboard.result ?: "not_observed")
                }
            }
            check(issued && approved && observed && completed.exists())
            testMedia?.let { owned ->
                if (args.getString("temporaryMediaConsent") == "yes" && args.getString("media") == "yes") {
                    check(ui { owned.plays > 0 && owned.pauses > 0 && owned.playing }) { "remote_player_callbacks_missing" }
                    result.putString("remote_media", "pause_and_resume_callbacks_confirmed")
                }
            }
            result.putString("interop", "passed")
        } catch (failure: Exception) {
            val problem = failure.cause ?: failure
            val frame = problem.stackTrace.firstOrNull { it.className.startsWith("org.sonicroute.app.test.") }
            val line = frame?.lineNumber ?: 0
            if (stage.startsWith("audio-") || stage == "explicit-audio-scope")
                status("capture_failure", "${frame?.fileName?.substringBefore('.')}-$line-${problem.javaClass.simpleName}")
            result.putString("interop", "failed-$stage-${problem.javaClass.simpleName}-$line")
        } finally {
            runCatching { testMedia?.close() }.onFailure { result.putString("interop", "media-cleanup-failed") }
            runCatching { cleanup?.invoke() }.onFailure { result.putString("interop", "cleanup-failed") }
            runCatching { pages.close() }
            eventFile?.let { file ->
                val safe = file.readLines().filter { it.startsWith("INSTRUMENTATION_STATUS: roam=") }
                val resultLine = "INSTRUMENTATION_RESULT: interop=${result.getString("interop")}"
                file.writeText((safe + resultLine).joinToString("\n", postfix = "\n"))
            }
            finish(if (result.getString("interop") == "passed") Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
        }
    }
}
