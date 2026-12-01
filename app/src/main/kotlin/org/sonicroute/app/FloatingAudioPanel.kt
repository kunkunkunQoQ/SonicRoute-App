package org.sonicroute.app

import android.content.Context
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.OperationResult
import org.sonicroute.core.SystemVolumeSnapshot
import org.sonicroute.platform.LocalAudioState
import org.sonicroute.platform.NativeAppRoutingState
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

internal class FloatingAudioPanel(
    private val context: Context,
    private val runtime: SonicRouteRuntime,
    onCollapse: () -> Unit
) {
    val view: View = LayoutInflater.from(context).inflate(R.layout.floating_audio_panel, null)
    private val media = FloatingMediaVolume(view, runtime)
    private val sendVolume = CaptureSendVolumeControl(
        view.findViewById<View>(R.id.capture_volume_row).apply {
            setPadding(0, context.floatingDp(6), 0, 0)
            findViewById<SeekBar>(R.id.capture_volume_slider)?.let { bar ->
                bar.layoutParams = bar.layoutParams.apply { height = context.floatingDp(36) }
            }
        },
        runtime,
        R.string.floating_audio_to_pc
    )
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
    private val quickApps = FloatingQuickApps(
        context = context,
        runtime = runtime,
        list = view.findViewById<LinearLayout>(R.id.floating_quick_apps_list),
        empty = view.findViewById<TextView>(R.id.floating_quick_apps_empty),
        onCollapse = onCollapse
    )
    private var observing = false
    private val observerOwner = Any()
    private var closed = false
    private var audio: LocalAudioState? = null
    private var lastRoute: NativeAppRoutingState? = null
    private var copySession: String? = null
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            if (closed || observing) return
            observing = true
            runtime.setFloatingAudioVisible(observerOwner, true)
            quickApps.setActive(true)
            render(runtime.currentSnapshot())
        }

        override fun onViewDetachedFromWindow(v: View) = releaseAudio()
    }

    init {
        view.addOnAttachStateChangeListener(attachment)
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
        val route = snap.nativeAppRoute
        val ticket = runtime.localCopyControlTicket
        if (route != lastRoute || ticket != copySession) {
            lastRoute = route
            copySession = ticket
            bindCopy(route, ticket)
        }
        quickApps.render(snap)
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
        quickApps.setActive(false)
        if (!observing) return
        observing = false
        audio = null
        runtime.setFloatingAudioVisible(observerOwner, false)
    }

    fun close() {
        closed = true
        view.removeOnAttachStateChangeListener(attachment)
        releaseAudio()
        quickApps.close()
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
