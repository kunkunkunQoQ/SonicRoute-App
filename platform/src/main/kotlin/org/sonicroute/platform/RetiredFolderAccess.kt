package org.sonicroute.platform

import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import java.io.File

/** Earlier versions persisted document-tree grants only for sharing files with a PC. */
internal fun releaseRetiredFolderAccess(context: Context) {
    val settings = context.getSharedPreferences("media_sharing", Context.MODE_PRIVATE)
    val migrated = "retired_folder_access_v1"
    if (settings.getBoolean(migrated, false)) return

    val resolver = context.contentResolver
    for (grant in resolver.persistedUriPermissions) {
        if (!DocumentsContract.isTreeUri(grant.uri)) continue
        var flags = 0
        if (grant.isReadPermission) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
        if (grant.isWritePermission) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (flags != 0) resolver.releasePersistableUriPermission(grant.uri, flags)
    }
    val staging = File(context.cacheDir, "srap-incoming")
    val partial = Regex("upload[0-9]+\\.part")
    staging.listFiles()?.filter { it.isFile && partial.matches(it.name) }?.forEach { it.delete() }
    context.getSharedPreferences("shared_saf_tree", Context.MODE_PRIVATE).edit().clear().apply()
    context.getSharedPreferences("shared_saf_pending", Context.MODE_PRIVATE).edit().clear().apply()
    settings.edit().remove("foreground_clipboard").putBoolean(migrated, true).apply()
}
