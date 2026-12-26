package dev.aah.lab

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Process
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val archiveId = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
private val archiveName = Regex("[0-9a-f]{64}")

/** FileProvider still validates/resolves the URI and owns the bytes, names, grants and anonymous type. */
class StudioShareFileProvider : FileProvider() {
    override fun getType(uri: Uri): String? {
        val fallback = super.getType(uri)
        val app = context ?: return fallback
        val caller = Binder.getCallingUid()
        if (caller != Process.myUid() && app.checkUriPermission(uri, Binder.getCallingPid(), caller,
                Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED) return fallback
        return archivedFileMimeType(File(app.filesDir, "library"), uri.pathSegments) ?: fallback
    }
}

/** Resolve only this version's indexed delivery names, never the URI's caller-supplied displayName. */
internal fun archivedFileMimeType(root: File, segments: List<String>): String? {
    if (segments.size != 4 || segments[0] != "versions" || segments[2] != "files") return null
    val id = segments[1]
    val name = segments[3]
    if (!archiveId.matches(id) || !archiveName.matches(name)) return null
    val folder = File(root, id)
    if (!File(File(folder, "files"), name).isFile) return null
    val index = try {
        Json.parseToJsonElement(File(folder, "version.json").readText()) as? JsonObject
    } catch (_: IOException) {
        null
    } catch (_: SerializationException) {
        null
    } ?: return null
    if ((index["id"] as? JsonPrimitive)?.content != id) return null
    val files = index["files"] as? JsonObject ?: return null
    // Only hash short logical names in one version, not contents or source snapshots.
    val path = files.keys.firstOrNull { studioDigest(it) == name } ?: return null
    return archiveTextMimeType(path)
}
