package com.example.autocam

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.ImageView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

// Shows a saved shot inside the app, so you never leave AutoCam
class PhotoViewActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_photo_view)

        findViewById<Button>(R.id.closeButton).setOnClickListener { finish() }

        val uriString = intent.getStringExtra(EXTRA_URI)
        if (uriString == null) {
            finish()
            return
        }
        val uri = Uri.parse(uriString)
        val imageView = findViewById<ImageView>(R.id.photoImage)

        // Decode in the background so the screen opens instantly
        Thread {
            try {
                val options = BitmapFactory.Options().apply { inSampleSize = 2 }
                val bitmap: Bitmap? = contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, options)
                }
                runOnUiThread {
                    if (bitmap != null) {
                        imageView.setImageBitmap(bitmap)
                    } else {
                        Toast.makeText(this, "Could not open photo", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (exc: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Could not open photo", Toast.LENGTH_SHORT).show()
                }
            }
        }.start()
    }

    companion object {
        const val EXTRA_URI = "extra_uri"
    }
}