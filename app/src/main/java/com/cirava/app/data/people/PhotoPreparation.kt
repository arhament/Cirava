package com.cirava.app.data.people

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream

/**
 * A picked picture made into what Cirava uploads (2026-11-29): decoded with its orientation applied, cropped to a
 * centred square, scaled to at most [SIDE] pixels and written as a fresh JPEG, so nothing the camera wrote (place,
 * time, device) leaves the phone. Null when it cannot be read.
 */
object PhotoPreparation {
    const val SIDE = 512

    fun prepare(context: Context, uri: Uri): ByteArray? = runCatching {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        val decoded = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > 2 * SIDE) {
                val k = 2f * SIDE / longest
                decoder.setTargetSize((info.size.width * k).toInt().coerceAtLeast(1), (info.size.height * k).toInt().coerceAtLeast(1))
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        val side = minOf(decoded.width, decoded.height)
        val square = Bitmap.createBitmap(decoded, (decoded.width - side) / 2, (decoded.height - side) / 2, side, side)
        val target = minOf(SIDE, side)
        val scaled = if (side == target) square else square.scale(target, target)
        ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }.getOrNull()
}
