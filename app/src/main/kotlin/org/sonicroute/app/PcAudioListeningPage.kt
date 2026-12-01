package org.sonicroute.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import org.sonicroute.core.Capability
import org.sonicroute.core.CapabilityStatus
import org.sonicroute.core.PcAudioOffer
import org.sonicroute.core.PcAudioSource
import org.sonicroute.core.PcAudioSelection
import org.sonicroute.core.PcListenPhase
import org.sonicroute.core.SrapPcmInput
import org.sonicroute.platform.SonicRouteRuntime
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

internal fun canPlayPcAudio(snap: SonicRouteRuntimeSnapshot) = snap.permissions.entry(Capability.PLAY_AUDIO).let {
    it.status == CapabilityStatus.AVAILABLE && it.limits["pcm"] == SrapPcmInput.FORMAT
}

internal fun availablePcAudioSources(sources: List<PcAudioSource>) = sources.groupBy { it.peer }.values
    .mapNotNull { it.singleOrNull() }.filter { it.offer == PcAudioOffer.AVAILABLE || it.offer == PcAudioOffer.NEEDS_AUTHORIZATION }

internal fun Context.pcListeningDetail(selection: PcAudioSelection, name: String): String {
    val label = when (selection.phase) {
        PcListenPhase.WAITING -> if (selection.source.offer == PcAudioOffer.NEEDS_AUTHORIZATION)
            R.string.pc_listen_await_permission else R.string.pc_listen_waiting
        PcListenPhase.PLAYING -> R.string.pc_listen_playing
        PcListenPhase.STOPPED -> R.string.pc_listen_stopped
        PcListenPhase.DECLINED -> R.string.pc_listen_declined
        PcListenPhase.FAILED -> R.string.pc_listen_failed
        PcListenPhase.NO_AUDIO -> R.string.pc_listen_silent
        PcListenPhase.APPROVAL_TIMED_OUT -> R.string.pc_listen_permission_timeout
    }
    return getString(label, name)
}

internal class PcAudioListeningPage(private val page: Activity, private val runtime: SonicRouteRuntime,
                                   private val peerNames: PairedComputerNames) {
    private val button = page.findViewById<Button>(R.id.listen_pc_audio)
    private val status = page.findViewById<TextView>(R.id.listen_pc_audio_status)
    private var picker: AlertDialog? = null

    init {
        button.setOnClickListener {
            val snap = runtime.currentSnapshot()
            val current = snap.lan.pcListening.selection
            val token = current?.request
            if (token != null) {
                if (!runtime.stopPcAudio(current.source.session, token)) changed()
            } else choose(snap)
        }
    }

    fun render(snap: SonicRouteRuntimeSnapshot) {
        val selection = snap.lan.pcListening.selection
        val active = selection?.request != null
        val sources = snap.lan.pcListening.sources
        val eligible = availablePcAudioSources(sources)
        val canPlay = canPlayPcAudio(snap)
        val singleConnection = sources.groupBy { it.peer }.values.any { it.size == 1 }
        val unavailable = when {
            !canPlay -> R.string.pc_listen_output_unavailable
            eligible.isNotEmpty() -> null
            sources.isNotEmpty() && !singleConnection -> R.string.pc_listen_multiple
            sources.any { it.offer == PcAudioOffer.NEEDS_AUTHORIZATION } -> R.string.pc_listen_permission
            sources.isNotEmpty() && sources.all { it.offer == PcAudioOffer.UNSUPPORTED } -> R.string.pc_listen_unsupported
            else -> R.string.pc_listen_unknown
        }
        val detail = if (!active && unavailable != null) page.getString(unavailable) else selection?.let {
            page.pcListeningDetail(it, peerNames.label(snap.lan, it.source.peer))
        }
        if (button.isActivated != active) {
            button.isActivated = active
            button.setText(if (active) R.string.pc_listen_stop else R.string.pc_listen_action)
            button.setCompoundDrawablesRelativeWithIntrinsicBounds(if (active) R.drawable.ic_clear else R.drawable.ic_headphones,
                0, if (active) 0 else R.drawable.ic_next, 0)
        }
        button.isEnabled = active || unavailable == null
        status.visibility = if (detail == null) View.GONE else View.VISIBLE
        if (detail != null && status.text != detail) status.text = detail
        if (picker != null && eligible.isEmpty()) dismiss()
    }

    private fun choose(snap: SonicRouteRuntimeSnapshot) {
        val sources = availablePcAudioSources(snap.lan.pcListening.sources)
        if (sources.isEmpty()) { changed(); return }
        fun select(source: PcAudioSource) {
            if (!runtime.requestPcAudio(source.session, source.peer)) changed()
        }
        if (sources.size == 1 && snap.lan.connectedPeers.distinctBy { it.fingerprintSha256 }.size == 1) {
            select(sources.single())
            return
        }
        dismiss()
        picker = AlertDialog.Builder(page).setTitle(R.string.pc_listen_choose)
            .setItems(sources.map { peerNames.label(snap.lan, it.peer) }.toTypedArray()) { _, index -> select(sources[index]) }
            .setNegativeButton(android.R.string.cancel, null).show()
        picker?.setOnDismissListener { picker = null }
    }

    private fun changed() = Toast.makeText(page, R.string.pc_listen_changed, Toast.LENGTH_SHORT).show()
    fun dismiss() { picker?.dismiss(); picker = null }
}
