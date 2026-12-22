package no.lionflow.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface

/** The photo of the car chosen in the phone app, read for showing. */
object CarPhoto {
    /**
     * The photo at [path], turned the right way: a phone camera often saves a picture on its side with a note (EXIF)
     * saying how to turn it, and BitmapFactory doesn't read that note. Read at [sample] (2: half the width and height),
     * or, with [maxSide], small enough that its longest side is about that many pixels. Null if it can't be read.
     */
    fun load(path: String, sample: Int = 2, maxSide: Int? = null): Bitmap? = try {
        val inSample = if (maxSide == null) sample else {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            var n = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (n * 2) >= maxSide) n *= 2
            n
        }
        val b = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = inSample })
        val turn = when (ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
            ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270f
            else -> 0f
        }
        if (b != null && turn != 0f) Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(turn) }, true) else b
    } catch (_: Exception) { null }
}
