package org.sonicroute.platform

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import org.sonicroute.core.OperationResult
import org.sonicroute.core.ProtocolError

/** Test APK only. Run with adb shell am instrument -w org.sonicroute.platform.test/org.sonicroute.platform.SharingAdmissionChecks. */
class SharingAdmissionChecks : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        var failure: Throwable? = null
        runOnMainSync { failure = runCatching { checkAdmissions(Handler(Looper.getMainLooper())) }.exceptionOrNull() }
        finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("stream", failure?.stackTraceToString() ?: "Sharing admission checks passed.")
        })
    }
}

internal fun checkAdmissions(main: Handler) {
    val prompts = LocalSharingRequests(main) { }
    fun offer(id: String) = prompts.offer("session", "peer", "screen", "PC", id)
    fun admitted(id: String) = (offer(id) as OperationResult.Done).value
    fun canceled(id: String) = (offer(id) as? OperationResult.Failure)?.error == ProtocolError.CANCELED

    val first = admitted("original")
    val request = prompts.snapshot.single()
    check(prompts.claim(request))
    admitted("original").close() // Late duplicate must not withdraw the successful earlier admission.
    check(prompts.isReviewing(request.localId, "session", "peer", "screen"))
    val alias = admitted("alias")
    alias.close(); alias.close()
    check(canceled("alias") && prompts.snapshot.single() === request)
    val survivor = admitted("survivor")
    first.close()
    check(canceled("original") && prompts.isReviewing(request.localId, "session", "peer", "screen"))
    survivor.close()
    check(canceled("survivor") && prompts.snapshot.isEmpty() && prompts.reviewing == null)

    // If the only admission finishes after the deadline, there is no prompt left to approve.
    val late = prompts.offer("other-session", "other-peer", "audio", "Other PC", "late") as OperationResult.Done
    late.value.close()
    check(prompts.snapshot.isEmpty())
}
