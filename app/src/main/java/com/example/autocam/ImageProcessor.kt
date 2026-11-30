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
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

data class ShotResult(val uri: Uri, val thumb: Bitmap)

object ImageProcessor {

    // Runs in the background: merge the burst, apply the look, save to the gallery
    fun processShot(context: Context, frames: List<File>, rotation: Int): ShotResult {
        val merged = averageFrames(frames, rotation)
        val finished = enhance(merged)
        merged.recycle()

        val uri = saveJpeg(context, finished)
        val thumb = Bitmap.createScaledBitmap(finished, 240, 320, true)
        finished.recycle()

        return ShotResult(uri, thumb)
    }

    // Running average: frame i is blended in with weight 1/(i+1),
    // so the final result is the plain average of all frames.
    // This uses little memory because frames are drawn one at a time.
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

    // A natural, iPhone-leaning finish:
    // - no extra saturation (Android phones often add too much)
    // - gentle contrast with a slight lift in the shadows
    // - very slight warmth so skin and whites look natural
    private fun enhance(source: Bitmap): Bitmap {
        val contrast = 1.05f
        val shadowLift = 6f
        val offset = (1f - contrast) * 128f + shadowLift

        val contrastMatrix = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, offset,
                0f, contrast, 0f, 0f, offset,
                0f, 0f, contrast, 0f, offset,
                0f, 0f, 0f, 1f, 0f
            )
        )

        val warmthMatrix = ColorMatrix(
            floatArrayOf(
                1.02f, 0f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f, 0f,
                0f, 0f, 0.98f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
        )

        val combined = ColorMatrix()
        combined.postConcat(contrastMatrix)
        combined.postConcat(warmthMatrix)

        val result = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(combined) }
        Canvas(result).drawBitmap(source, 0f, 0f, paint)
        return result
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
