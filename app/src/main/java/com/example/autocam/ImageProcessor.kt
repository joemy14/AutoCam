package com.example.autocam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

data class ShotResult(val uri: Uri, val thumb: Bitmap)

object ImageProcessor {

    private const val HEIC_QUALITY = 90
    private const val JPEG_QUALITY = 95

    // How strongly the two non-sharpest frames are blended in (0 to 255).
    // Kept low so the sharpest frame dominates and ghosting stays small.
    private const val OTHER_FRAME_ALPHA = 64

    // Runs in the background: pick the sharpest frame, merge lightly, grade, save
    fun processShot(context: Context, frames: List<File>, rotation: Int, mirror: Boolean): ShotResult {
        val bestIndex = pickSharpest(frames, rotation)
        val merged = lightMerge(frames, bestIndex, rotation, mirror)
        grade(merged)

        val encoded = encode(merged)
        val uri = save(context, encoded)
        val thumb = Bitmap.createScaledBitmap(merged, 240, 320, true)
        merged.recycle()

        return ShotResult(uri, thumb)
    }

    // Score each frame on a small copy and return the index of the sharpest one
    private fun pickSharpest(files: List<File>, rotation: Int): Int {
        var best = 0
        var bestScore = -1.0
        for ((i, file) in files.withIndex()) {
            val options = BitmapFactory.Options().apply { inSampleSize = 4 }
            val small = BitmapFactory.decodeFile(file.absolutePath, options) ?: continue
            val upright = orient(small, rotation, mirror = false)
            val score = sharpness(upright)
            upright.recycle()
            if (score > bestScore) {
                bestScore = score
                best = i
            }
        }
        return best
    }

    // Variance of the Laplacian: higher means more edge detail, so a sharper image
    private fun sharpness(src: Bitmap): Double {
        val w = src.width
        val h = src.height
        if (w < 3 || h < 3) return 0.0

        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)

        val luma = IntArray(w * h)
        for (i in px.indices) {
            val p = px[i]
            luma[i] = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
        }

        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val c = y * w + x
                val lap = (4 * luma[c] - luma[c - 1] - luma[c + 1] - luma[c - w] - luma[c + w]).toDouble()
                sum += lap
                sumSq += lap * lap
                count++
            }
        }
        if (count == 0) return 0.0
        val mean = sum / count
        return sumSq / count - mean * mean
    }

    // Start from the sharpest frame, then blend the others in lightly
    private fun lightMerge(files: List<File>, bestIndex: Int, rotation: Int, mirror: Boolean): Bitmap {
        val base = decodeOriented(files[bestIndex], rotation, mirror)
        val acc = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(acc)
        canvas.drawBitmap(base, 0f, 0f, null)
        base.recycle()

        val paint = Paint().apply { alpha = OTHER_FRAME_ALPHA }
        for ((i, file) in files.withIndex()) {
            if (i == bestIndex) continue
            val frame = decodeOriented(file, rotation, mirror)
            canvas.drawBitmap(frame, 0f, 0f, paint)
            frame.recycle()
        }
        return acc
    }

    private fun decodeOriented(file: File, rotation: Int, mirror: Boolean): Bitmap {
        val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            ?: throw IllegalStateException("Could not read frame")
        return orient(bitmap, rotation, mirror)
    }

    // Rotate to upright and, for the front camera, mirror to match the preview
    private fun orient(source: Bitmap, rotation: Int, mirror: Boolean): Bitmap {
        if (rotation == 0 && !mirror) return source

        val matrix = Matrix()
        if (rotation != 0) matrix.postRotate(rotation.toFloat())
        if (mirror) matrix.postScale(-1f, 1f)

        val out = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
        source.recycle()
        return out
    }

    // Histogram-based grading, edited in place:
    // 1. Read the photo's brightness and color balance from a small copy
    // 2. Neutralize color tint (gray-world, limited to about 8%)
    // 3. Stretch the levels so blacks go deep and the range is used fully
    // 4. Soft highlight shoulder so bright areas keep detail
    // 5. Gentle midtone contrast and a slight saturation boost
    private fun grade(bitmap: Bitmap) {
        val w = bitmap.width
        val h = bitmap.height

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

        val avgR = sumR / n
        val avgG = sumG / n
        val avgB = sumB / n
        val gray = (avgR + avgG + avgB) / 3.0
        val gainR = (gray / max(avgR, 1.0)).coerceIn(0.92, 1.08).toFloat()
        val gainG = (gray / max(avgG, 1.0)).coerceIn(0.92, 1.08).toFloat()
        val gainB = (gray / max(avgB, 1.0)).coerceIn(0.92, 1.08).toFloat()

        val lo = p1.coerceIn(0f, 0.25f)
        val hi = max(p99, lo + 0.2f)

        val lutR = buildLut(gainR, lo, hi)
        val lutG = buildLut(gainG, lo, hi)
        val lutB = buildLut(gainB, lo, hi)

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

    private fun buildLut(gain: Float, lo: Float, hi: Float): FloatArray {
        return FloatArray(256) { x ->
            val n = min(1f, x / 255f * gain)
            val v = (n - lo) / (hi - lo)
            toneCurve(v) * 255f
        }
    }

    private fun toneCurve(input: Float): Float {
        var v = input.coerceIn(0f, 1f)

        if (v > 0.8f) {
            val t = ((v - 0.8f) / 0.2f).coerceIn(0f, 1f)
            v = 0.8f + 0.2f * (t * (2f - t))
        }

        val s = v * v * (3f - 2f * v)
        return v * 0.6f + s * 0.4f
    }

    private data class Encoded(val bytes: ByteArray, val mime: String, val extension: String)

    // HEIC when the phone can encode it (Android 11 and newer), otherwise JPEG
    private fun encode(bitmap: Bitmap): Encoded {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val out = ByteArrayOutputStream()
            val ok = bitmap.compress(Bitmap.CompressFormat.HEIF, HEIC_QUALITY, out)
            if (ok && out.size() > 0) {
                return Encoded(out.toByteArray(), "image/heic", "heic")
            }
        }
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
        return Encoded(out.toByteArray(), "image/jpeg", "jpg")
    }

    private fun save(context: Context, encoded: Encoded): Uri {
        val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
            .format(System.currentTimeMillis())

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "AutoCam_$name.${encoded.extension}")
            put(MediaStore.MediaColumns.MIME_TYPE, encoded.mime)
            if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AutoCam")
            }
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Could not create file")

        resolver.openOutputStream(uri)?.use { stream ->
            stream.write(encoded.bytes)
        } ?: throw IllegalStateException("Could not write file")

        return uri
    }
}