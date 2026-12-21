package dev.dickey.hearth.feature.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import dev.dickey.hearth.model.ImageData
import java.io.ByteArrayOutputStream

sealed interface Prepared { data class Ok(val image: ImageData) : Prepared; data class Failed(val line: String) : Prepared }


object ImageLogic {
    const val MAX_SIDE = 1568
    const val MAX_BASE64 = 6_000_000
    /** Soft cap: more photos can be picked, but only this many go into the composer at once. */
    const val MAX_PICKS = 10

    /** How many photos of a pick fit under the soft cap when [existing] are already pending. */
    fun picksFitting(existing: Int): Int = (MAX_PICKS - existing.coerceAtLeast(0)).coerceAtLeast(0)

    /** The quiet notice shown after a pick of [picked] when [existing] are already pending; null when all fit. */
    fun pickNotice(existing: Int, picked: Int): String? {
        val room = picksFitting(existing)
        return when {
            picked <= room -> null
            room <= 0 -> "Up to $MAX_PICKS photos at a time"
            else -> "Only $room photo${if (room == 1) "" else "s"} can be attached at a time"
        }
    }

    /** Merge one pick's results into the pending list: order kept, soft cap applies, first failure or cap notice wins. */
    fun mergeBatch(existing: List<dev.dickey.hearth.model.ImageData>, batch: List<Prepared>): Pair<List<dev.dickey.hearth.model.ImageData>, String?> {
        if (batch.isEmpty()) return existing to null
        val room = picksFitting(existing.size)
        val fit = batch.take(room)
        val failed = fit.firstOrNull { it is Prepared.Failed } as? Prepared.Failed
        val ok = fit.mapNotNull { (it as? Prepared.Ok)?.image }
        val notice = failed?.line ?: if (batch.size - fit.size > 0) pickNotice(existing.size, batch.size) else null
        return existing + ok to notice
    }

    /** Scale so the longest side is at most [max]; never upscale. */
    fun target(w: Int, h: Int, max: Int = MAX_SIDE): Pair<Int, Int> {
        val longest = maxOf(w, h)
        if (longest <= max) return w to h
        val f = max.toDouble() / longest
        return maxOf(1, (w * f).toInt()) to maxOf(1, (h * f).toInt())
    }
}

object ImagePrep {
    /** Read a picked photo, shrink it, JPEG it, base64 it. Runs off the main thread. */
    fun prepare(ctx: Context, uri: Uri): Prepared = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0) Prepared.Failed("Couldn't read that photo")
        else {
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= ImageLogic.MAX_SIDE) sample *= 2
            val bmp = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
            if (bmp == null) Prepared.Failed("Couldn't read that photo") else {
                val (tw, th) = ImageLogic.target(bmp.width, bmp.height)
                val scaled = if (tw != bmp.width) Bitmap.createScaledBitmap(bmp, tw, th, true) else bmp
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
                val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                if (b64.length > ImageLogic.MAX_BASE64) Prepared.Failed("Too large") else Prepared.Ok(ImageData(b64, "image/jpeg"))
            }
        }
    } catch (_: Exception) { Prepared.Failed("Couldn't read that photo") }
}
