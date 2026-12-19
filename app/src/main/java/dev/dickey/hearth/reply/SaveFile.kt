package dev.dickey.hearth.reply

import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import dev.dickey.hearth.net.FilesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Saves a file the assistant wrote into the phone's Downloads folder (no storage permission needed). Returns false if it can't. */
suspend fun saveToDownloads(ctx: Context, files: FilesApi?, path: String, name: String): Boolean {
    val bytes = files?.bytes(path, maxBytes = 100_000_000) ?: return false
    return withContext(Dispatchers.IO) {
        try {
            val ext = name.substringAfterLast('.', "").lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name.substringAfterLast('/')); put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@withContext false
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return@withContext false
            ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            true
        } catch (_: Exception) { false }
    }
}
