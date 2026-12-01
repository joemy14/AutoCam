package com.example.autocam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

data class ShotResult(val uri: Uri, val thumb: Bitmap)

object ImageProcessor {

    // Runs in the background: merge the burst, grade the look, save to the gallery
    fun processShot(context: Context, frames: List<File>, rotation: Int): ShotResult {
        val merged = averageFrames(frames, rotation)
        grade(merged)

        val uri = saveJpeg(context, merged)
        val thumb = Bitmap.createScaledBitmap(merged, 240, 320, true)
        merged.recycle()

        return ShotResult(uri, thumb)
    }

    // Running average of all frames, drawn one at a time to keep memory low
    private fun averageFrames(files: List<File>, rotation: Int): Bitmap {
        val first = decodeUpright(files[0], rotation)
        val acc = Bitmap.createBitmap(first.width, first.height, Bitmap.Config.ARGB_8888)
        Canvas(acc).drawBitmap(first, 0f, 0f, null)
        first.recycle()

        val paint = Paint()
        val canvas = Canvas(acc)
        for (i in 1 until files.size) {
            val frame = decodeUpright(files[i], rotation)
            paint.alpha = 255 / (i + 1)
            canvas.drawBitmap(frame, 0f, 0f, paint)
            frame.recycle()
        }
        return acc
    }

    private fun decodeUpright(file: File, rotation: Int): Bitmap {
        val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            ?: throw IllegalStateException("Could not read frame")
        if (rotation == 0) return bitmap

        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        bitmap.recycle()
        return rotated
    }

    // Histogram-based grading, edited in place:
    // 1. Read the photo's brightness and color balance from a small copy (fast)
    // 2. Neutralize color tint (gray-world, limited to about 8%)
    // 3. Stretch the levels so blacks go deep and the range is used fully
    // 4. Soft highlight shoulder so bright areas keep detail
    // 5. Gentle midtone contrast and a slight saturation boost
    private fun grade(bitmap: Bitmap) {
        val w = bitmap.width
        val h = bitmap.height

        // 1. Analyze a quarter-size copy
        val small = Bitmap.createScaledBitmap(bitmap, max(1, w / 4), max(1, h / 4), true)
        val sw = small.width
        val sh = small.height
        val px = IntArray(sw * sh)
        small.getPixels(px, 0, sw, 0, 0, sw, sh)
        small.recycle()

        val lumaHist = IntArray(256)
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        for (p in px) {
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            sumR += r
            sumG += g
            sumB += b
            lumaHist[(r * 299 + g * 587 + b * 114) / 1000]++
        }
        val n = px.size.toDouble()

        fun percentile(p: Double): Int {
            val target = n * p
            var acc = 0.0
            for (i in 0..255) {
                acc += lumaHist[i]
                if (acc >= target) return i
            }
            return 255
        }

        val p1 = percentile(0.01) / 255f
        val p99 = percentile(0.99) / 255f

        // 2. Gray-world white balance, limited so it can't overcorrect
        val avgR = sumR / n
        val avgG = sumG / n
        val avgB = sumB / n
        val gray = (avgR + avgG + avgB) / 3.0
        val gainR = (gray / max(avgR, 1.0)).coerceIn(0.92, 1.08).toFloat()
        val gainG = (gray / max(avgG, 1.0)).coerceIn(0.92, 1.08).toFloat()
        val gainB = (gray / max(avgB, 1.0)).coerceIn(0.92, 1.08).toFloat()

        // 3. Levels: the darkest 1% becomes black, the brightest 1% becomes near-white
        val lo = p1.coerceIn(0f, 0.25f)
        val hi = max(p99, lo + 0.2f)

        val lutR = buildLut(gainR, lo, hi)
        val lutG = buildLut(gainG, lo, hi)
        val lutB = buildLut(gainB, lo, hi)

        // 4 and 5: apply the curves and a small saturation boost, in row chunks
        val saturation = 1.05f
        val chunkRows = 256
        val row = IntArray(w * chunkRows)
        var y = 0
        while (y < h) {
            val rows = min(chunkRows, h - y)
            bitmap.getPixels(row, 0, w, 0, y, w, rows)
            for (i in 0 until w * rows) {
                val p = row[i]
                val r0 = lutR[(p shr 16) and 0xFF]
                val g0 = lutG[(p shr 8) and 0xFF]
                val b0 = lutB[p and 0xFF]

                val l = 0.299f * r0 + 0.587f * g0 + 0.114f * b0
                val r = (l + (r0 - l) * saturation).coerceIn(0f, 255f).toInt()
                val g = (l + (g0 - l) * saturation).coerceIn(0f, 255f).toInt()
                val b = (l + (b0 - l) * saturation).coerceIn(0f, 255f).toInt()

                row[i] = ((p ushr 24) shl 24) or (r shl 16) or (g shl 8) or b
            }
            bitmap.setPixels(row, 0, w, 0, y, w, rows)
            y += rows
        }
    }

    // Build a 256-entry lookup table for one color channel
    private fun buildLut(gain: Float, lo: Float, hi: Float): FloatArray {
        return FloatArray(256) { x ->
            val n = min(1f, x / 255f * gain)
            val v = (n - lo) / (hi - lo)
            toneCurve(v) * 255f
        }
    }

    // The tone curve: highlight shoulder, then a gentle S-curve for midtone contrast
    private fun toneCurve(input: Float): Float {
        var v = input.coerceIn(0f, 1f)

        if (v > 0.8f) {
            val t = ((v - 0.8f) / 0.2f).coerceIn(0f, 1f)
            v = 0.8f + 0.2f * (t * (2f - t))
        }

        val s = v * v * (3f - 2f * v)
        return v * 0.6f + s * 0.4f
    }

    private fun saveJpeg(context: Context, bitmap: Bitmap): Uri {
        val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
            .format(System.currentTimeMillis())

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "AutoCam_$name.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AutoCam")
            }
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create file")

        resolver.openOutputStream(uri)?.use { stream ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 95, stream)
        }
        return uri
    }
}
