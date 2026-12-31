package com.tscm.changedetection.seal

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** Conversions between Android bitmaps / encoded bytes and [PixelImage]. */
object SealPhoto {

    // Photos are decoded to between half this and this on the long side:
    // plenty for bead-level detail, and it keeps a 50 MP capture from needing
    // hundreds of megabytes as raw pixels.
    private const val MAX_SIDE = 2400

    /** Decodes a photo, upright as the camera saw it. Null if the bytes are not an image. */
    fun decode(encoded: ByteArray): PixelImage? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null

        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > MAX_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = BitmapFactory.decodeByteArray(encoded, 0, encoded.size, opts) ?: return@runCatching null
        val upright = applyExifRotation(encoded, raw)
        val image = fromBitmap(upright)
        if (upright !== raw) upright.recycle()
        raw.recycle()
        image
    }.getOrNull()

    fun fromBitmap(bitmap: Bitmap): PixelImage {
        val px = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(px, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return PixelImage(bitmap.width, bitmap.height, px)
    }

    fun toBitmap(image: PixelImage): Bitmap =
        Bitmap.createBitmap(image.pixels, image.width, image.height, Bitmap.Config.ARGB_8888)

    fun toPng(image: PixelImage): ByteArray {
        val bitmap = toBitmap(image)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    fun fromPng(bytes: ByteArray): PixelImage? = runCatching {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@runCatching null
        val image = fromBitmap(bitmap)
        bitmap.recycle()
        image
    }.getOrNull()

    /**
     * The canonical image is always square; the sealed window usually is not.
     * Stretches it back to roughly the shape it had in the reference photo so it
     * looks like the thing on the desk.
     */
    fun forDisplay(image: PixelImage, aspect: Double, longSide: Int = 960): Bitmap {
        val a = aspect.coerceIn(0.25, 4.0)
        val w = if (a >= 1) longSide else (longSide * a).roundToInt()
        val h = if (a >= 1) (longSide / a).roundToInt() else longSide
        val square = toBitmap(image)
        val shaped = Bitmap.createScaledBitmap(square, max(1, w), max(1, h), true)
        if (shaped !== square) square.recycle()
        return shaped
    }

    private fun applyExifRotation(encoded: ByteArray, bitmap: Bitmap): Bitmap = try {
        val orientation = ByteArrayInputStream(encoded).use { stream ->
            ExifInterface(stream).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> null
        }?.let { Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true) } ?: bitmap
    } catch (e: Exception) {
        bitmap
    }
}
