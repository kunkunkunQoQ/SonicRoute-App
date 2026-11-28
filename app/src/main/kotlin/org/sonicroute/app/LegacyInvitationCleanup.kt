package org.sonicroute.app

import android.content.ClipboardManager
import android.content.Context

/** Older releases marked their temporary invitations with a random per-copy token. */
internal fun previousInvitationCleanup(context: Context): (() -> Unit)? {
    val prefs = context.getSharedPreferences("invitation_clip_owner", Context.MODE_PRIVATE)
    val owner = prefs.getString("marker", null) ?: return null
    return {
        if (prefs.getString("marker", null) == owner) {
            runCatching {
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                val description = clipboard.primaryClipDescription
                if (description?.label?.toString() == "SonicRoute" &&
                    description.extras?.getString("org.sonicroute.clip.owner") == owner) {
                    clipboard.clearPrimaryClip()
                }
            }.onSuccess { prefs.edit().remove("marker").remove("deadline").apply() }
        }
    }
}
