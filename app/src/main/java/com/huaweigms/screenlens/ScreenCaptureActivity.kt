package com.huaweigms.screenlens

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.DisplayMetrics
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class ScreenCaptureActivity : AppCompatActivity() {

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val (w, h) = getRealScreenSize()
            CaptureSession.resultCode = result.resultCode
            CaptureSession.data = data
            CaptureSession.width = w
            CaptureSession.height = h
            CaptureSession.densityDpi = resources.displayMetrics.densityDpi
            CaptureSession.onCaptured = { path ->
                if (!isFinishing && !isDestroyed) {
                    val i = Intent(this, CropAndTranslateActivity::class.java).apply {
                        putExtra(CropAndTranslateActivity.EXTRA_IMAGE_PATH, path)
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    startActivity(i)
                    finish()
                }
            }
            CaptureSession.onError = { err ->
                Toast.makeText(this, "Ошибка захвата: $err", Toast.LENGTH_LONG).show()
                if (!isFinishing && !isDestroyed) finish()
            }
            ContextCompat.startForegroundService(this, Intent(this, CaptureService::class.java))
        } else {
            Toast.makeText(this, "Захват экрана отменён", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    override fun onDestroy() {
        super.onDestroy()
        CaptureSession.onCaptured = null
        CaptureSession.onError = null
    }

    private fun getRealScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }
}
