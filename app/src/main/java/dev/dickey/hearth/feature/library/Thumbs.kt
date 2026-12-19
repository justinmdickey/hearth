package dev.dickey.hearth.feature.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import dev.dickey.hearth.model.FileItem
import dev.dickey.hearth.net.LibraryApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Small pictures for the Files list. PNG comes ready from the server; a small other picture comes whole and is scaled here. */
class Thumbs(private val api: LibraryApi, private val px: Int = 160) {
    private val cache = object : android.util.LruCache<String, Bitmap>(80) {}
    private val none = HashSet<String>()

    suspend fun get(f: FileItem): Bitmap? {
        if (!f.isPicture) return null
        val key = "${f.path}|${f.modified}"
        cache.get(key)?.let { return it }
        if (key in none) return null
        val t = try { api.thumb(f.path, px) } catch (_: Exception) { return null }
        if (t == null) { none.add(key); return null }
        val bmp = withContext(Dispatchers.Default) { decode(t.bytes, px) } ?: run { none.add(key); return null }
        cache.put(key, bmp)
        return bmp
    }

    companion object {
        /** Decode [bytes] no bigger than [px] on the long edge (never enlarged). */
        fun decode(bytes: ByteArray, px: Int): Bitmap? {
            val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, b)
            if (b.outWidth <= 0 || b.outHeight <= 0) return null
            var sample = 1
            while (maxOf(b.outWidth, b.outHeight) / (sample * 2) >= px) sample *= 2
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val long = maxOf(bmp.width, bmp.height)
            return if (long <= px) bmp else Bitmap.createScaledBitmap(bmp, (bmp.width * px / long).coerceAtLeast(1), (bmp.height * px / long).coerceAtLeast(1), true)
        }
    }
}
