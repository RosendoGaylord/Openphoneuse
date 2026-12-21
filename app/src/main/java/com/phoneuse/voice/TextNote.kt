package com.phoneuse.voice

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import java.util.UUID

/** Voice-only, explicit save command. Create a new public file, never overwrite another note. */
internal suspend fun saveTextNote(context: Context, body: String): String? = withContext(Dispatchers.IO) {
    val resolver = context.contentResolver
    val name = "Luimas-" + UUID.randomUUID().toString().take(8) + ".txt"
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }) ?: return@withContext null
    var published = false
    try {
        val bytes = body.toByteArray(Charsets.UTF_8)
        resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return@withContext null
        val copy = resolver.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext null
        if (!copy.contentEquals(bytes)) return@withContext null
        ensureActive()
        published = resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1
        name.takeIf { published }
    } catch (_: java.io.IOException) {
        null
    } finally {
        if (!published) runCatching { resolver.delete(uri, null, null) }
    }
}
