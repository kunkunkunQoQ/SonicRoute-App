package org.sonicroute.core

/** A local choice and permission to recheck su. Only PermissionState owns the live identity. */
class BackendPreference(
    savedMode: String?,
    restoreDirect: Boolean,
    private val save: (Backend, Boolean) -> Unit
) {
    var mode = Backend.entries.firstOrNull { it.wireId == savedMode } ?: Backend.STANDARD
        private set
    private var mayRecheckDirect = mode == Backend.DIRECT_ROOT && restoreDirect
    private var lastDirectCheckMs: Long? = null

    fun choose(backend: Backend) {
        if (mode == backend) return
        mode = backend
        mayRecheckDirect = false
        save(mode, false)
    }

    fun observeShizuku(state: PermissionState, shell: BackendReading, root: BackendReading, foreground: Boolean) {
        state.observe(Backend.SHIZUKU_SHELL, shell)
        state.observe(Backend.SHIZUKU_ROOT, root)
        if (foreground && (mode == Backend.SHIZUKU_SHELL || mode == Backend.SHIZUKU_ROOT)) state.activate(mode)
    }

    fun startDirectCheck(automatic: Boolean, alreadyActive: Boolean, nowMs: Long): Boolean {
        if (mode != Backend.DIRECT_ROOT) return false
        val last = lastDirectCheckMs
        if (automatic && (!mayRecheckDirect || alreadyActive && last != null && nowMs - last < 30_000)) return false
        lastDirectCheckMs = nowMs
        // An interrupted, timed-out or refused request must not prompt again at the next launch.
        allowDirectRecheck(false)
        return true
    }

    fun directResult(reading: BackendReading) {
        if (mode == Backend.DIRECT_ROOT) allowDirectRecheck(reading.status == BackendStatus.READY && reading.uid == 0)
    }

    private fun allowDirectRecheck(allow: Boolean) {
        if (mayRecheckDirect == allow) return
        mayRecheckDirect = allow
        save(mode, allow)
    }
}
