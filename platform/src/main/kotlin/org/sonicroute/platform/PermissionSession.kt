package org.sonicroute.platform

import android.os.Process
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.sonicroute.core.Backend
import org.sonicroute.core.BackendPreference
import org.sonicroute.core.BackendReading
import org.sonicroute.core.BackendStatus
import org.sonicroute.core.Capability
import org.sonicroute.core.CapabilityEntry
import org.sonicroute.core.CapabilityStatus
import org.sonicroute.core.PermissionSnapshot
import org.sonicroute.core.PermissionState

/** A UI or connection can own the observers. Only the unlocked phone UI can restore a choice. */
class PermissionSession(
    private val preference: BackendPreference,
    private val canShowRequest: () -> Boolean,
    private val onChange: (PermissionSnapshot) -> Unit,
    private val canRestoreSaved: () -> Boolean = canShowRequest
) : AutoCloseable {
    private val state = PermissionState(Process.myUid(), ::baselineCapabilities)
    private val shizuku = ShizukuAccess(canShowRequest, ::onShizukuChanged)
    private val main = Handler(Looper.getMainLooper())
    private var rootProbe: DirectRootProbe? = null
    private var directReturnUntil = 0L
    private val expireReturn = Runnable {
        directReturnUntil = 0L
        publish()
    }
    private var foreground = false
    private var closed = false

    val awaitingAuthorization: Boolean get() = rootProbe != null || directReturnUntil != 0L || shizuku.selectionPending

    fun start() {
        shizuku.start()
        publish()
    }

    fun refresh() {
        if (!closed) shizuku.refresh()
    }

    fun enterForeground() {
        if (closed || !canRestoreSaved()) return
        val returning = !foreground
        foreground = true
        when (preference.mode) {
            Backend.SHIZUKU_SHELL, Backend.SHIZUKU_ROOT -> if (returning || state.snapshot().active != preference.mode) {
                shizuku.refresh()
            }
            Backend.DIRECT_ROOT -> if (directReturnUntil > SystemClock.elapsedRealtime()) {
                clearDirectReturn()
                state.activate(Backend.DIRECT_ROOT)
                publish()
            } else if (returning || state.snapshot().active != Backend.DIRECT_ROOT) {
                clearDirectReturn()
                checkDirect(automatic = true)
            }
            Backend.STANDARD -> Unit
        }
    }

    fun leaveForeground() {
        foreground = false
    }

    fun currentSnapshot(): PermissionSnapshot = state.snapshot()

    fun directRootLost(generation: Long, reading: BackendReading) {
        val active = state.snapshot()
        if (closed || active.active != Backend.DIRECT_ROOT || active.generation != generation ||
            reading.status == BackendStatus.READY) return
        preference.directResult(reading)
        cancelRoot()
        state.observe(Backend.DIRECT_ROOT, reading)
        publish()
    }

    fun sessionLimitsChanged() {
        if (closed) return
        state.sessionLimitsChanged()
        publish()
    }

    fun updateCapabilities(
        expectedGeneration: Long,
        updates: Map<Capability, CapabilityEntry>
    ): Boolean {
        if (closed) return false
        val changed = state.updateCapabilities(expectedGeneration, updates)
        if (changed) publish()
        return changed
    }

    fun select(backend: Backend) {
        if (closed || !foreground || !canShowRequest()) return
        preference.choose(backend)
        val active = state.snapshot().active
        if (backend != Backend.DIRECT_ROOT) cancelRoot()
        if (active != backend) state.activate(Backend.STANDARD)
        when (backend) {
            Backend.STANDARD -> shizuku.cancelSelection()
            Backend.SHIZUKU_SHELL, Backend.SHIZUKU_ROOT -> shizuku.select(backend)
            Backend.DIRECT_ROOT -> {
                shizuku.cancelSelection()
                if (active != backend) checkDirect(automatic = false)
            }
        }
        publish()
    }

    private fun checkDirect(automatic: Boolean) {
        val active = state.snapshot().active == Backend.DIRECT_ROOT
        if (rootProbe != null || !preference.startDirectCheck(automatic, active, SystemClock.elapsedRealtime())) return
        if (!active) {
            state.observe(Backend.DIRECT_ROOT, BackendReading(BackendStatus.VERIFYING))
        }
        rootProbe = DirectRootProbe { reading ->
            rootProbe = null
            if (closed || preference.mode != Backend.DIRECT_ROOT) return@DirectRootProbe
            preference.directResult(reading)
            state.observe(Backend.DIRECT_ROOT, reading)
            if (foreground && canRestoreSaved()) state.activate(Backend.DIRECT_ROOT) else {
                // A full-screen su manager can stop the Activity before returning this exact probe's result.
                directReturnUntil = SystemClock.elapsedRealtime() + 5_000
                main.postDelayed(expireReturn, 5_000)
            }
            publish()
        }.also { it.start() }
        if (automatic) publish()
    }

    private fun cancelRoot() {
        clearDirectReturn()
        val hadProbe = rootProbe != null
        rootProbe?.close()
        rootProbe = null
        if (hadProbe || state.snapshot().active == Backend.DIRECT_ROOT) {
            state.observe(Backend.DIRECT_ROOT, BackendReading(BackendStatus.UNCHECKED))
        }
    }

    private fun clearDirectReturn() {
        if (directReturnUntil == 0L) return
        directReturnUntil = 0L
        main.removeCallbacks(expireReturn)
    }

    private fun onShizukuChanged(shell: BackendReading, root: BackendReading) {
        if (closed) return
        preference.observeShizuku(state, shell, root, foreground && canRestoreSaved())
        publish()
    }

    private fun publish() = onChange(state.snapshot())

    override fun close() {
        if (closed) return
        closed = true
        shizuku.close()
        cancelRoot()
        state.activate(Backend.STANDARD)
    }

    companion object {
        fun initialStandardSnapshot(): PermissionSnapshot =
            PermissionState(Process.myUid(), ::baselineCapabilities).snapshot()

        internal fun baselineCapabilities(backend: Backend): Map<Capability, CapabilityEntry> {
            val isStandard = backend == Backend.STANDARD
            return mapOf(
                Capability.FORGET_SELF to CapabilityEntry(CapabilityStatus.AVAILABLE, scope = "current_peer"),
                Capability.ADB_ALIAS to CapabilityEntry(
                    CapabilityStatus.AVAILABLE, scope = "paired_profile",
                    limits = mapOf("appUid" to Process.myUid().toString())
                ),
                Capability.AUDIO_DEVICES to CapabilityEntry(
                    CapabilityStatus.AVAILABLE,
                    reason = "public_audio_manager",
                    scope = "local_outputs"
                ),
                Capability.PLAY_AUDIO to CapabilityEntry(
                    CapabilityStatus.AVAILABLE,
                    reason = "public_audio_track",
                    scope = "owned_track",
                    limits = mapOf("pcm" to org.sonicroute.core.SrapPcmInput.FORMAT)
                ),
                Capability.ROUTE_PLAYBACK to CapabilityEntry(
                    CapabilityStatus.AVAILABLE,
                    reason = "audio_track_preferred_device",
                    scope = "owned_track"
                ),
                Capability.PHONE_VOLUME to CapabilityEntry(
                    CapabilityStatus.AVAILABLE,
                    reason = "stream_music_api",
                    scope = "system_media"
                ),
                Capability.APP_CATALOG to CapabilityEntry(
                    CapabilityStatus.UNAVAILABLE,
                    reason = "catalog_loading",
                    scope = "launcher_intents"
                ),
                Capability.BLUETOOTH_CONTROL to CapabilityEntry(
                    CapabilityStatus.UNAVAILABLE,
                    reason = "awaiting_runtime_check",
                    scope = "bluetooth_audio"
                ),
                Capability.ROUTE_OTHER_APPS to if (isStandard) {
                    CapabilityEntry(
                        CapabilityStatus.UNSUPPORTED,
                        reason = "no_public_per_app_route_api",
                        scope = "other_app"
                    )
                } else {
                    CapabilityEntry(
                        CapabilityStatus.NOT_IMPLEMENTED,
                        reason = "other_app_route_phone_local_only",
                        scope = "other_app"
                    )
                },
                Capability.VOLUME_OTHER_APPS to if (isStandard) {
                    CapabilityEntry(
                        CapabilityStatus.UNSUPPORTED,
                        reason = "no_public_per_app_volume_api",
                        scope = "other_app"
                    )
                } else {
                    CapabilityEntry(
                        CapabilityStatus.UNAVAILABLE,
                        reason = "no_restorable_application_volume_api",
                        scope = "other_app"
                    )
                },
                Capability.CAPTURE_APP to if (isStandard) {
                    CapabilityEntry(
                        CapabilityStatus.NEEDS_AUTHORIZATION,
                        reason = "local_playback_capture_consent",
                        scope = "same_user_allowed_apps"
                    )
                } else {
                    CapabilityEntry(
                        CapabilityStatus.NEEDS_AUTHORIZATION,
                        reason = "local_playback_capture_consent",
                        scope = "same_user_allowed_apps"
                    )
                },
                Capability.VIRTUAL_DISPLAY to CapabilityEntry(
                    CapabilityStatus.UNSUPPORTED, reason = "dedicated_app_display_requires_system_role", scope = "isolated_app"
                ),
                Capability.REMOTE_INPUT to CapabilityEntry(
                    CapabilityStatus.UNSUPPORTED, reason = "no_uid_scoped_input_display", scope = "isolated_app"
                ),
                Capability.EXCLUSIVE_CAPTURE to if (isStandard) {
                    CapabilityEntry(
                        CapabilityStatus.UNSUPPORTED,
                        reason = "no_public_exclusive_capture",
                        scope = "uid_loopback"
                    )
                } else {
                    CapabilityEntry(
                        CapabilityStatus.NOT_IMPLEMENTED,
                        reason = "stage4_exclusive_capture_pending",
                        scope = "uid_loopback"
                    )
                }
            )
        }
    }
}
