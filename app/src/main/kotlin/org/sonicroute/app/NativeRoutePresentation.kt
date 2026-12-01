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

internal fun List<NativeAppOutput>.mediaFirst() = sortedBy { device ->
    when (device.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID -> 0
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> 2
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> 3
        else -> 1
    }
}

internal fun nativeDeviceIcon(type: Int): Int = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> R.drawable.ic_speaker
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_HEARING_AID -> R.drawable.ic_bt
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET -> R.drawable.ic_headphones
    else -> R.drawable.ic_devices
}

internal fun Context.nativeOutputLabels(devices: List<NativeAppOutput>): List<String> {
    val names = devices.map(::nativeOutputName)
    val counts = names.groupingBy { it }.eachCount()
    return names.mapIndexed { index, name ->
        if (counts[name] == 1) name else getString(R.string.native_route_target, name, devices[index].id)
    }
}

internal fun NativeAppRoutingState.confirmedAppOutputs(): List<Int> = when {
    isLocalCopy -> emptyList()
    phase == "observed" || phase == "verified" || phase == "restored" ||
        phase == "released" && reason == "already_on_output" -> actualDeviceIds
    else -> emptyList()
}

internal data class LocalCopyTarget(val packageName: String, val deviceId: Int)

internal fun NativeAppRoutingState.canRecheckAfterRelease(): Boolean = !isLocalCopy && !active && targetId > 0 && when (reason) {
    "target_readback_failed", "device_readback_unavailable", "other_output_changed", "other_output_unverified",
    "policy_released_readback_changed", "release_readback_unavailable", "policy_release_failed",
    "platform_route_unavailable", "policy_registration_refused", "target_disconnected" -> true
    else -> false
}

internal fun NativeAppRoutingState.confirmedCopyTarget(): LocalCopyTarget? =
    if (copyTargetsVerified && targetId > 0) LocalCopyTarget(packageName, targetId) else null

internal fun Context.nativeRouteStatus(
    outcome: NativeAppRoutingState?, backend: Backend, devices: List<NativeAppOutput>, selectedOutputRemoved: Boolean = false,
    copyVolumeVisible: Boolean = false
): String? {
    val route = outcome ?: return if (selectedOutputRemoved) getString(R.string.route_choose_replacement) else null
    val reason = route.reason
    val phase = route.phase
    val labels = nativeOutputLabels(devices)
    val activeTargetIds = route.targetIds.ifEmpty { listOfNotNull(route.targetId.takeIf { it > 0 }) }
    val targetNames = devices.mapIndexedNotNull { index, device -> labels[index].takeIf { device.id in activeTargetIds } }
    val target = targetNames.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        ?: devices.singleOrNull { it.id == route.targetId }?.let(::nativeOutputName)
    if (phase == "copy_verified") {
        if (target == null) return getString(R.string.native_route_no_target)
        return if (copyVolumeVisible) {
            val sourceIds = route.originalDeviceIds.distinct()
            val sources = devices.mapIndexedNotNull { index, device -> labels[index].takeIf { device.id in sourceIds } }
            if (sources.isNotEmpty() && sources.size == sourceIds.size)
                getString(R.string.native_copy_source_playing, sources.joinToString(" · "))
            else getString(R.string.native_copy_original_playing)
        } else getString(R.string.native_copy_playing, target)
    }
    if (phase == "applying" && target != null) return getString(R.string.native_route_switch_to, target)
    if (phase == "waiting_playback" && !route.isLocalCopy && target != null)
        return getString(R.string.native_route_wait_for_target, target)
    if (phase == "restored") {
        val actual = route.confirmedAppOutputs().distinct().singleOrNull()
        devices.singleOrNull { it.id == actual }?.let { return getString(R.string.native_route_back_on, nativeOutputName(it)) }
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
        reason == "bluetooth_address_unavailable" -> R.string.native_route_bluetooth_identity
        reason == "media_session_rule_unavailable" -> R.string.native_route_session_unsupported
        reason == "other_output_changed" -> R.string.native_route_other_changed
        reason == "other_output_unverified" -> R.string.native_route_other_unknown
        reason == "operation_canceled" -> R.string.native_route_canceled
        reason == "playback_ended" -> R.string.native_route_playback_ended
        reason == "backend_closed" -> R.string.native_route_backend_lost
        reason == "local_playback_foreground_denied" -> org.sonicroute.platform.R.string.notification_local_unavailable
        reason == "local_rule_foreground_denied" -> org.sonicroute.platform.R.string.notification_local_rule_unavailable
        reason == "policy_registration_refused" || reason == "platform_route_unavailable" -> R.string.native_route_split_unavailable
        reason == "policy_release_failed" -> R.string.native_route_release_failed
        reason == "direct_lease_expired" || reason == "direct_authorization_unconfirmed" -> R.string.native_route_root_expired
        reason == "platform_routing_permission_denied" -> if (backend == Backend.SHIZUKU_SHELL)
            R.string.native_route_shell_permission else R.string.native_route_system_permission
        reason in setOf("device_readback_unavailable", "target_readback_failed") -> R.string.native_route_no_readback
        reason in setOf("policy_released_readback_changed", "release_readback_unavailable") -> R.string.native_route_changed
        reason == "routing_permission_required" -> R.string.native_route_needs_backend
        phase == "error" -> R.string.native_route_platform
        phase == "released" -> R.string.native_route_released
        else -> return null
    }
    return getString(text)
}
