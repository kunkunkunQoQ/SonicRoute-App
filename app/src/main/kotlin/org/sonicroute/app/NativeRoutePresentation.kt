package org.sonicroute.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import org.sonicroute.core.Backend
import org.sonicroute.core.BackendStatus
import org.sonicroute.platform.NativeAppOutput
import org.sonicroute.platform.NativeAppRoutingState
import org.sonicroute.platform.SonicRouteRuntimeSnapshot

internal fun SonicRouteRuntimeSnapshot.nativeRouteReady() =
    permissions.active != Backend.STANDARD && permissions.backends[permissions.active]?.status == BackendStatus.READY &&
        nativeAppRoute.reason != "platform_routing_permission_denied"

internal fun hasVendorAppVolumeSettings() = listOf(Build.MANUFACTURER, Build.BRAND).any {
    it.lowercase() in setOf("xiaomi", "redmi", "poco")
}

internal fun Activity.openVendorAppVolumeSettings() {
    try { startActivity(Intent(Settings.ACTION_SOUND_SETTINGS)) }
    catch (_: ActivityNotFoundException) { Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_SHORT).show() }
    catch (_: SecurityException) { Toast.makeText(this, R.string.settings_unavailable, Toast.LENGTH_SHORT).show() }
}

internal fun Context.nativeOutputName(device: NativeAppOutput): String = when (device.type) {
    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> getString(R.string.native_route_earpiece)
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> getString(R.string.native_route_speaker)
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> getString(R.string.native_route_wired)
    else -> device.name.ifBlank { getString(R.string.native_route_external) }
}

internal fun Context.nativeRouteStatus(
    outcome: NativeAppRoutingState?, backend: Backend, devices: List<NativeAppOutput>, selectedOutputRemoved: Boolean = false
): String? {
    val route = outcome ?: return if (selectedOutputRemoved) getString(R.string.route_choose_replacement) else null
    val reason = route.reason
    val phase = route.phase
    if (phase == "copy_verified") {
        val output = devices.singleOrNull { it.id == route.targetId }?.let(::nativeOutputName)
        if (output == null) return getString(R.string.native_route_no_target)
        val playing = getString(R.string.native_copy_playing, output)
        return if (backend == Backend.DIRECT_ROOT)
            playing + "\n" + getString(R.string.native_copy_root_lease) else playing
    }
    if (reason == "target_readback_failed") {
        val actual = route.actualDeviceIds.distinct().singleOrNull()
        val previous = route.originalDeviceIds.distinct().singleOrNull()
        val device = devices.singleOrNull { it.id == actual }
        if (device != null && actual == previous && actual != route.targetId)
            return getString(R.string.native_route_output_unchanged, nativeOutputName(device))
    }
    val text = when {
        phase == "reading" -> R.string.quick_reading_output
        phase == "copying" -> R.string.native_copy_starting
        phase == "waiting_playback" && route.isLocalCopy -> R.string.native_copy_waiting
        phase == "restoring" && route.isLocalCopy -> R.string.native_copy_stopping
        reason == "local_copy_stopped" -> R.string.native_copy_stopped
        reason == "copy_same_output" -> R.string.native_copy_same_output
        reason == "copy_source_changed" -> R.string.native_copy_source_changed
        reason == "copy_audio_interrupted" -> R.string.native_copy_interrupted
        reason == "source_capture_blocked" -> R.string.native_copy_source_blocked
        reason == "capture_access_denied" || reason == "capture_policy_unavailable" -> R.string.native_copy_access
        reason == "capture_silent" -> R.string.native_copy_silent
        reason == "copy_output_unverified" || reason == "copy_stream_failed" -> R.string.native_copy_failed
        phase == "waiting_playback" -> R.string.native_route_wait_playback
        phase == "applying" -> R.string.native_route_checking
        phase == "restoring" -> R.string.native_route_restoring
        selectedOutputRemoved -> R.string.route_choose_replacement
        phase == "verified" -> R.string.native_route_verified
        phase == "restored" -> R.string.native_route_restored
        reason == "already_on_output" -> R.string.native_route_already
        reason == "no_active_media" -> R.string.native_route_playback_missing
        reason in setOf("ambiguous_app_identity", "app_removed") -> R.string.native_route_ident
        reason in setOf("unverified_caller", "direct_peer_identity_unverified", "backend_connection_timed_out") -> R.string.native_route_root_identity
        reason == "target_disconnected" -> R.string.native_route_no_target
        reason == "policy_release_failed" -> R.string.native_route_release_failed
        reason == "direct_lease_expired" -> R.string.native_route_root_expired
        reason == "platform_routing_permission_denied" -> if (backend == Backend.SHIZUKU_SHELL)
            R.string.native_route_shell_permission else R.string.native_route_system_permission
        reason in setOf("device_readback_unavailable", "target_readback_failed") -> R.string.native_route_no_readback
        reason in setOf("policy_released_readback_changed", "release_readback_unavailable") -> R.string.native_route_changed
        reason == "routing_permission_required" -> R.string.native_route_needs_backend
        phase == "error" -> R.string.native_route_platform
        phase == "released" -> R.string.native_route_released
        else -> return null
    }
    return buildString {
        append(getString(text))
        if (phase == "verified" && backend == Backend.DIRECT_ROOT) {
            append('\n')
            append(getString(R.string.native_route_root_lease))
        }
    }
}
