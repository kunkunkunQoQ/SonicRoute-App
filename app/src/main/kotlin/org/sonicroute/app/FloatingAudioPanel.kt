package org.sonicroute.app

import android.content.Context
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.AudioOutputKind
import org.sonicroute.core.OperationResult
import org.sonicroute.core.SystemVolumeSnapshot
import org.sonicroute.platform.LocalAudioState
import org.sonicroute.platform.NativeAppRoutingState
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

internal class FloatingAudioPanel(
    private val context: Context,
    private val runtime: SonicRouteRuntime,
    open: (String) -> Unit
) {
    val view: View = LayoutInflater.from(context).inflate(R.layout.floating_audio_panel, null)
    private val media = FloatingMediaVolume(view, runtime)
    private val sendVolume = CaptureSendVolumeControl(view.findViewById(R.id.capture_volume_row), runtime, R.string.floating_audio_to_pc)
    private val deviceToggle = view.findViewById<Button>(R.id.floating_audio_devices)
    private val deviceGroup = view.findViewById<View>(R.id.floating_audio_output_group)
    private val choices = view.findViewById<ActionStrip>(R.id.floating_audio_preview_outputs)
    private val appOutput = view.findViewById<Button>(R.id.floating_app_output)
    private val copySection = view.findViewById<View>(R.id.floating_copy_section)
    private val copyTitle = view.findViewById<TextView>(R.id.floating_copy_title)
    private val copyMute = view.findViewById<ImageButton>(R.id.floating_copy_mute)
    private val copySlider = ConfirmedVolumeSlider<String>(
        view.findViewById(R.id.floating_copy_line), view.findViewById(R.id.floating_copy_slider),
        view.findViewById(R.id.floating_copy_percent)
    ) { ticket, percent ->
        val route = runtime.currentSnapshot().nativeAppRoute
        if (observing && ticket == runtime.localCopyControlTicket && route.copyTargetsVerified &&
            !runtime.setLocalCopyGain(route.packageName, percent)) {
            Toast.makeText(context, R.string.quick_gain_unavailable, Toast.LENGTH_SHORT).show()
        }
    }
    private var observing = false
    private val observerOwner = Any()
    private var closed = false
    private var audio: LocalAudioState? = null
    private var lastRoute: NativeAppRoutingState? = null
    private var copySession: String? = null
    private var routeReady: Boolean? = null
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            if (closed || observing) return
            observing = true
            runtime.setFloatingAudioVisible(observerOwner, true)
            render(runtime.currentSnapshot())
        }

        override fun onViewDetachedFromWindow(v: View) = releaseAudio()
    }

    init {
        view.addOnAttachStateChangeListener(attachment)
        deviceToggle.setOnClickListener {
            val expand = deviceGroup.visibility != View.VISIBLE
            deviceToggle.setDisclosureExpanded(deviceGroup, expand)
            if (expand) showChoices(runtime.currentSnapshot().audio) else choices.removeAllViews()
        }
        view.findViewById<Button>(R.id.floating_audio_device_details).setOnClickListener { open(DEST_DEVICES) }
        appOutput.setOnClickListener {
            val snap = runtime.currentSnapshot()
            open(if (snap.nativeRouteReady() || snap.nativeAppRoute.active) DEST_ROUTE else DEST_ACCESS)
        }
        if (hasVendorAppVolumeSettings()) {
            view.findViewById<Button>(R.id.floating_vendor_volume).apply {
                visibility = View.VISIBLE
                setOnClickListener { open(DEST_VENDOR_VOLUME) }
            }
        }
        copyMute.setOnClickListener {
            val current = runtime.currentSnapshot().nativeAppRoute
            val previous = lastRoute ?: return@setOnClickListener
            val percent = previous.copyGainPercent ?: return@setOnClickListener
            if (observing && copySession != null && copySession == runtime.localCopyControlTicket &&
                current.confirmedCopyTarget() == previous.confirmedCopyTarget() &&
                !runtime.changeLocalCopyMute(previous.packageName, previous.targetId, percent)) {
                Toast.makeText(context, R.string.quick_gain_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun render(snap: SonicRouteRuntimeSnapshot) {
        if (!observing) return
        sendVolume.render(snap.playbackSharing)
        val state = snap.audio
        val previous = audio
        audio = state
        if (previous == null || state.volume != previous.volume || state.hasVolumeReading != previous.hasVolumeReading) {
            media.render(state)
        }
        val devicesChanged = previous?.outputs != state.outputs
        if (devicesChanged) {
            val actual = state.outputs.filter { it.isDefault && it.kind != AudioOutputKind.CURRENT }.joinToString(" · ") { it.name }
            deviceToggle.text = if (actual.isEmpty()) context.getString(R.string.device_page_title)
                else context.getString(R.string.device_actual, actual)
        }
        if (deviceGroup.visibility == View.VISIBLE && (devicesChanged || previous?.localPlayback?.targetKey != state.localPlayback.targetKey)) {
            showChoices(state)
        }
        val route = snap.nativeAppRoute
        val ready = snap.nativeRouteReady() || route.active
        if (ready != routeReady) {
            routeReady = ready
            appOutput.setText(if (ready) R.string.audio_app_output else R.string.audio_route_access)
        }
        val ticket = runtime.localCopyControlTicket
        if (route != lastRoute || ticket != copySession) {
            lastRoute = route
            copySession = ticket
            bindCopy(route, ticket)
        }
    }

    private fun showChoices(state: LocalAudioState) {
        choices.removeAllViews()
        for (sink in state.outputs) {
            val selected = sink.key.equals(state.localPlayback.targetKey, ignoreCase = true)
            choices.addView(context.rowButton(R.style.SonicRoute_ActionButton).apply {
                text = sink.name
                setBackgroundResource(R.drawable.home_quick_output_chip)
                isSelected = selected
                isActivated = selected
                if (selected) setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_check, 0, 0, 0)
                setOnClickListener {
                    val actual = runtime.currentSnapshot().audio
                    if (observing && actual.outputs.any { it.key == sink.key && it.androidDeviceId == sink.androidDeviceId } &&
                        !actual.localPlayback.targetKey.equals(sink.key, true)) {
                        runtime.selectOutputTarget(sink.key)
                    }
                }
            })
        }
    }

    private fun bindCopy(route: NativeAppRoutingState, ticket: String?) {
        val percent = route.copyGainPercent
        if (ticket == null || !route.copyTargetsVerified || percent == null) {
            copySection.visibility = View.GONE
            copySlider.bind(null, "", null)
            return
        }
        copySection.visibility = View.VISIBLE
        val app = runtime.localRouteAppLabel?.takeIf { it.isNotBlank() } ?: route.packageName
        val scope = context.getString(R.string.home_quick_copy_volume)
        val label = context.getString(R.string.home_quick_volume_named, app, scope)
        if (copyTitle.text != label) copyTitle.text = label
        copySlider.bind(ticket, label, percent, pending = route.copyGainPending)
        copyMute.isEnabled = !route.copyGainPending
        copyMute.showMute(percent == 0, context.getString(
            if (percent == 0) R.string.home_quick_unmute_named else R.string.home_quick_mute_named, app, scope))
    }

    private fun releaseAudio() {
        media.cancel()
        if (!observing) return
        observing = false
        audio = null
        runtime.setFloatingAudioVisible(observerOwner, false)
    }

    fun close() {
        closed = true
        view.removeOnAttachStateChangeListener(attachment)
        releaseAudio()
    }

    companion object {
        const val DEST_DEVICES = "audioDevices"
        const val DEST_ROUTE = "appOutput"
        const val DEST_ACCESS = "audioAccess"
        const val DEST_VENDOR_VOLUME = "vendorAppVolume"
    }
}

/** Render every gesture position locally. Only the latest requested system volume step needs a write. */
private class FloatingMediaVolume(private val view: View, private val runtime: SonicRouteRuntime) : SeekBar.OnSeekBarChangeListener {
    private val context = view.context
    private val slider = view.findViewById<SeekBar>(R.id.floating_media_slider)
    private val value = view.findViewById<TextView>(R.id.floating_media_percent)
    private val detail = view.findViewById<TextView>(R.id.floating_media_detail)
    private val mute = view.findViewById<ImageButton>(R.id.floating_media_mute)
    private var tracking = false
    private var writeFailed = false
    private var pending: Int? = null
    private var lastWrite = 0L
    private var scheduled = false
    private val send = Runnable { flush() }

    init {
        slider.setOnSeekBarChangeListener(this)
        mute.setOnClickListener {
            val state = runtime.currentSnapshot().audio
            val muted = state.volume.isMuted ?: return@setOnClickListener
            if (!state.hasVolumeReading || state.volume.isFixedVolume || mute.tag != muted) return@setOnClickListener
            cancel()
            if (runtime.setSystemMediaMuted(!muted) is OperationResult.Failure) failed()
        }
    }

    fun render(state: LocalAudioState) {
        val volume = state.volume
        val enabled = state.hasVolumeReading && !volume.isFixedVolume
        slider.isEnabled = enabled
        if (!enabled) cancel()
        if (!tracking || writeFailed) {
            if (slider.progress != volume.percent) slider.progress = volume.percent
            value.text = if (state.hasVolumeReading) percent(volume.percent) else ""
        }
        val muted = volume.isMuted
        mute.isEnabled = enabled && muted != null
        mute.showMute(muted == true, context.getString(if (muted == true) R.string.floating_audio_unmute else R.string.floating_audio_mute))
        val reason = when {
            !state.hasVolumeReading -> context.getString(R.string.state_unavailable)
            volume.isFixedVolume -> context.getString(R.string.system_volume_fixed)
            volume.dndRestricted -> context.getString(R.string.system_volume_dnd, volume.percent)
            else -> null
        }
        detail.visibility = if (reason == null) View.GONE else View.VISIBLE
        if (reason != null && detail.text != reason) detail.text = reason
    }

    override fun onStartTrackingTouch(seekBar: SeekBar) {
        tracking = true
        writeFailed = false
    }

    override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
        if (!fromUser || !slider.isEnabled || !slider.isShown || tracking && writeFailed) return
        value.text = percent(progress)
        pending = progress
        val wait = lastWrite + 100L - SystemClock.uptimeMillis()
        if (!tracking) {
            flush()
            render(runtime.currentSnapshot().audio)
        } else if (wait <= 0) flush()
        else if (!scheduled) {
            scheduled = true
            view.postDelayed(send, wait)
        }
    }

    override fun onStopTrackingTouch(seekBar: SeekBar) {
        if (!tracking) return
        tracking = false
        flush()
        render(runtime.currentSnapshot().audio)
    }

    private fun flush() {
        view.removeCallbacks(send)
        scheduled = false
        val target = pending ?: return
        pending = null
        val state = runtime.currentSnapshot().audio
        val volume = state.volume
        if (!slider.isShown || !state.hasVolumeReading || volume.isFixedVolume ||
            SystemVolumeSnapshot.indexFromPercent(target, volume.minIndex, volume.maxIndex) == volume.streamIndex) return
        lastWrite = SystemClock.uptimeMillis()
        if (runtime.setSystemMediaVolumePercent(target) is OperationResult.Failure) {
            writeFailed = true
            failed()
        }
    }

    private fun failed() {
        render(runtime.currentSnapshot().audio)
        Toast.makeText(context, R.string.feedback_volume, Toast.LENGTH_SHORT).show()
    }

    private fun percent(number: Int) = context.getString(R.string.volume_percent, number)

    fun cancel() {
        view.removeCallbacks(send)
        scheduled = false
        pending = null
        tracking = false
        writeFailed = false
    }
}

private fun ImageButton.showMute(muted: Boolean, label: String) {
    if (tag != muted) {
        tag = muted
        setImageResource(if (muted) R.drawable.home_quick_muted else R.drawable.ic_speaker)
    }
    if (contentDescription != label) contentDescription = label
}
