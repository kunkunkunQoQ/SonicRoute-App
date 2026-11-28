package org.sonicroute.platform

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Looper
import android.os.Process
import java.lang.reflect.InvocationTargetException

internal class AppRouteDenied(val reason: String, cause: Throwable? = null) : Exception(reason, cause)

/** A registered policy for exactly one application UID. Only a secondary player mix has a recording sink. */
internal class LocalAppAudioPolicy private constructor(
    private val audio: AudioManager, private val policy: Any, private val copyMix: Any?,
    val usages: Set<Int>, val sessions: Set<Int>
) : AutoCloseable {
    private val policyType get() = policy.javaClass

    override fun close() {
        AudioManager::class.java.getMethod("unregisterAudioPolicy", policyType).invoke(audio, policy)
        if (policyType.getMethod("getStatus").invoke(policy) != policyType.getField("POLICY_STATUS_UNREGISTERED").getInt(null))
            throw AppRouteDenied("policy_release_failed")
    }

    data class Capture(val record: AudioRecord, val requiredInputAddress: String?)

    fun openCapture(ctx: Context): Capture {
        val mix = checkNotNull(copyMix)
        val factory = policyType.getMethod("createAudioRecordSink", mix.javaClass)
        val record = try {
            factory.invoke(policy, mix) as? AudioRecord ?: throw AppRouteDenied("capture_access_denied")
        } catch (e: InvocationTargetException) {
            // Some app_process implementations have no Application for the factory's default
            // attribution. Only retry this construction failure, never a permission rejection.
            if (e.cause !is NullPointerException) throw e
            null
        }
        if (record?.state == AudioRecord.STATE_INITIALIZED) return Capture(record, null)
        record?.release()

        // Retry only the input address that Android assigned to THIS registered, UID-filtered
        // secondary mix. The reader also verifies that exact live input before reading any PCM.
        if (Build.VERSION.SDK_INT < 31) throw AppRouteDenied("capture_policy_unavailable")
        val address = mix.javaClass.getMethod("getRegistration").invoke(mix) as? String
        if (address.isNullOrBlank() || address == "0" || ';' in address || '\u0000' in address)
            throw AppRouteDenied("capture_policy_unavailable")
        val attrs = AudioAttributes.Builder()
        attrs.javaClass.getMethod("setInternalCapturePreset", Int::class.javaPrimitiveType)
            .invoke(attrs, MediaRecorder.AudioSource.REMOTE_SUBMIX)
        val addTag = attrs.javaClass.getMethod("addTag", String::class.java)
        addTag.invoke(attrs, "addr=$address")
        addTag.invoke(attrs, AudioRecord::class.java.getField("SUBMIX_FIXED_VOLUME").get(null))
        val port = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).singleOrNull {
            it.isSource && it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX && it.address == address
        } ?: throw AppRouteDenied("capture_policy_unavailable")
        val input = AudioFormat.Builder(pcmFormat()).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) throw AppRouteDenied("capture_policy_unavailable")
        val builder = AudioRecord.Builder().setAudioFormat(input).setBufferSizeInBytes(min)
        builder.javaClass.getMethod("setAudioAttributes", AudioAttributes::class.java).invoke(builder, attrs.build())
        shellAudioContext(ctx)?.let { builder.setContext(it) }
        val scoped = builder.build()
        try {
            if (scoped.state != AudioRecord.STATE_INITIALIZED || !scoped.setPreferredDevice(port))
                throw AppRouteDenied("capture_policy_unavailable")
        } catch (e: Exception) {
            scoped.release()
            throw e
        }
        return Capture(scoped, address)
    }

    companion object {
        const val RATE = 48_000
        fun shellAudioContext(ctx: Context): Context? {
            if (Build.VERSION.SDK_INT < 31 || Process.myUid() != 2000) return null
            return runCatching {
                if (ctx.packageManager.getPackageUid("com.android.shell", 0) != Process.myUid()) return null
                ctx.createPackageContext("com.android.shell", 0).takeIf {
                    it.attributionSource.uid == Process.myUid() && it.opPackageName == "com.android.shell"
                }
            }.getOrNull()
        }

        fun pcmFormat(): AudioFormat = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()

        fun render(ctx: Context, audio: AudioManager, looper: Looper, uid: Int, device: AudioDeviceInfo,
                   criteria: Map<Int, Set<Int>>): LocalAppAudioPolicy =
            register(ctx, audio, looper, uid, device, criteria.entries.groupBy { it.value }.map { (sessions, matches) ->
                matches.map { it.key }.toSet() to sessions
            })

        fun copy(ctx: Context, audio: AudioManager, looper: Looper, uid: Int, usages: Set<Int>, sessions: Set<Int>): LocalAppAudioPolicy {
            require(sessions.isNotEmpty() && sessions.all { it > 0 })
            require(usages.isNotEmpty())
            // Normal media and games stay scoped to the selected app across track replacement.
            // Only UNKNOWN needs an additional match on the positively identified music sessions.
            val legacy = AudioAttributes.USAGE_UNKNOWN in usages
            val allowed = setOf(AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME) + usages
            return register(ctx, audio, looper, uid, null, listOf(allowed to if (legacy) sessions else emptySet()))
        }

        private fun register(ctx: Context, audio: AudioManager, looper: Looper, uid: Int, target: AudioDeviceInfo?,
                             criteria: List<Pair<Set<Int>, Set<Int>>>): LocalAppAudioPolicy {
            require(uid % 100000 in Process.FIRST_APPLICATION_UID..Process.LAST_APPLICATION_UID &&
                uid != Process.myUid() && criteria.isNotEmpty())
            val ruleType = Class.forName("android.media.audiopolicy.AudioMixingRule")
            val mixType = Class.forName("android.media.audiopolicy.AudioMix")
            val pb = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder").getConstructor(Context::class.java).newInstance(ctx)
            pb.javaClass.getMethod("setLooper", Looper::class.java).invoke(pb, looper)
            val render = mixType.getField("ROUTE_FLAG_RENDER").getInt(null)
            // AOSP enforces both playback-capture opt-out flags on secondary LOOP_BACK|RENDER
            // mixes. A plain LOOP_BACK is a primary mix and lacks those protections.
            val flags = if (target == null) render or mixType.getField("ROUTE_FLAG_LOOP_BACK").getInt(null) else render
            var copyMix: Any? = null
            for ((usages, sessions) in criteria) {
                require(usages.isNotEmpty() && usages.all { it == AudioAttributes.USAGE_MEDIA || it == AudioAttributes.USAGE_GAME ||
                    it == AudioAttributes.USAGE_UNKNOWN && sessions.isNotEmpty() } && sessions.all { it > 0 })
                val rb = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder").getConstructor().newInstance()
                val add = rb.javaClass.getMethod("addMixRule", Int::class.javaPrimitiveType, Any::class.java)
                add.invoke(rb, ruleType.getField("RULE_MATCH_UID").getInt(null), uid)
                val matchUsage = ruleType.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
                for (usage in usages) add.invoke(rb, matchUsage, AudioAttributes.Builder().setUsage(usage).build())
                if (sessions.isNotEmpty()) {
                    val matchSession = ruleType.getField("RULE_MATCH_AUDIO_SESSION_ID").getInt(null)
                    for (id in sessions) add.invoke(rb, matchSession, id)
                }
                val mb = Class.forName("android.media.audiopolicy.AudioMix\$Builder").getConstructor(ruleType)
                    .newInstance(rb.javaClass.getMethod("build").invoke(rb))
                mb.javaClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mb, flags)
                if (target != null) mb.javaClass.getMethod("setDevice", AudioDeviceInfo::class.java).invoke(mb, target)
                mb.javaClass.getMethod("setFormat", AudioFormat::class.java).invoke(mb, pcmFormat())
                val mix = mb.javaClass.getMethod("build").invoke(mb)
                pb.javaClass.getMethod("addMix", mixType).invoke(pb, mix)
                if (target == null) copyMix = mix
            }
            val obj = pb.javaClass.getMethod("build").invoke(pb)
            val result = LocalAppAudioPolicy(audio, obj, copyMix, criteria.flatMap { it.first }.toSet(), criteria.flatMap { it.second }.toSet())
            // Resolve cleanup before a register call can cross Binder.
            AudioManager::class.java.getMethod("unregisterAudioPolicy", obj.javaClass)
            val register = AudioManager::class.java.getMethod("registerAudioPolicy", obj.javaClass)
            val status = try { register.invoke(audio, obj) } catch (failure: Exception) {
                // A server can own the policy even if this process did not receive the reply.
                try { result.close() } catch (cleanup: Exception) { throw AppRouteDenied("policy_release_failed", cleanup) }
                throw failure
            }
            if (status != 0)
                throw AppRouteDenied(if (target == null) "capture_policy_unavailable" else "policy_registration_refused")
            return result
        }
    }
}
