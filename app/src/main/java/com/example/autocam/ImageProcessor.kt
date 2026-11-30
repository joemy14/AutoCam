package com.example.autocam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import androidx.camera.core.ImageProxy

object ImageProcessor {

    // Decode a captured JPEG into a Bitmap, rotated upright.
    // inSampleSize = 2 halves the resolution to keep memory safe on phones like the Redmi 14C.
    fun decode(image: ImageProxy): Bitmap? {
        val buffer = image.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)

        val options = BitmapFactory.Options().apply { inSampleSize = 2 }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null

        val rotation = image.imageInfo.rotationDegrees
        if (rotation == 0) return bitmap

        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    // Average several frames to reduce grain and sensor noise.
    fun average(frames: List<Bitmap>): Bitmap {
        val first = frames.first()
        val width = first.width
        val height = first.height
        val same = frames.filter { it.width == width && it.height == height }
        val count = same.size

        val sumR = IntArray(width * height)
        val sumG = IntArray(width * height)
        val sumB = IntArray(width * height)
        val pixels = IntArray(width * height)

        for (frame in same) {
            frame.getPixels(pixels, 0, width, 0, 0, width, height)
            for (i in pixels.indices) {
                val p = pixels[i]
                sumR[i] += (p shr 16) and 0xFF
                sumG[i] += (p shr 8) and 0xFF
                sumB[i] += p and 0xFF
            }
        }

        val out = IntArray(width * height)
        for (i in out.indices) {
            out[i] = (0xFF shl 24) or
                ((sumR[i] / count) shl 16) or
                ((sumG[i] / count) shl 8) or
                (sumB[i] / count)
        }
        return Bitmap.createBitmap(out, width, height, Bitmap.Config.ARGB_8888)
    }

    // A gentle, natural-looking finish: slight contrast, a little more color,
    // and a touch of warmth so skin looks less cold.
    fun enhance(source: Bitmap): Bitmap {
        val result = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)

        val color = ColorMatrix().apply { setSaturation(1.06f) }

        val contrastValue = 1.08f
        val offset = (1f - contrastValue) * 128f
        val contrast = ColorMatrix(
            floatArrayOf(
                contrastValue, 0f, 0f, 0f, offset,
                0f, contrastValue, 0f, 0f, offset,
                0f, 0f, contrastValue, 0f, offset,
                0f, 0f, 0f, 1f, 0f
            )
        )

        val warmth = ColorMatrix(
            floatArrayOf(
                1.03f, 0f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f, 0f,
                0f, 0f, 0.97f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
        )

        color.postConcat(contrast)
        color.postConcat(warmth)

        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(color) }
        canvas.drawBitmap(source, 0f, 0f, paint)
        return result
    }
}
