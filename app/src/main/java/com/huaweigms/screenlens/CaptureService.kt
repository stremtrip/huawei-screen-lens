package com.huaweigms.screenlens

import android.app.Activity
import android.app.Notification
import android.app.Activity
import android.app.NotificationChannel
import android.app.Activity
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

class CaptureService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var bgThread: HandlerThread? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val finished = AtomicBoolean(false)
    private var emptyFrames = 0

    private val timeoutRunnable = Runnable {
        if (finished.compareAndSet(false, true)) {
            reportError("таймаут — экран не отдал кадр")
        }
    }

    companion object {
        private const val CHANNEL_ID = "screen_lens_capture"
        private const val NOTIF_ID = 701
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        finished.set(false)
        emptyFrames = 0
        try {
            startCaptureForeground()
        } catch (e: Exception) {
            reportError("foreground: ${e.message}")
            return START_NOT_STICKY
        }

        val code = CaptureSession.resultCode
        val data = CaptureSession.data
        val width = CaptureSession.width
        val height = CaptureSession.height
        val density = CaptureSession.densityDpi
        CaptureSession.data = null

        if (code != Activity.RESULT_OK || data == null) {
            reportError("нет токена разрешения")
            return START_NOT_STICKY
        }

        mainHandler.postDelayed(timeoutRunnable, 4500)
        mainHandler.postDelayed({
            captureSingleFrame(code, data, width, height, density)
        }, 450)

        return START_NOT_STICKY
    }

    private fun startCaptureForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "Захват экрана", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Huawei Screen Lens")
            .setContentText("Захват экрана...")
            .setSmallIcon(R.drawable.ic_tile)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun captureSingleFrame(resultCode: Int, data: Intent, width: Int, height: Int, density: Int) {
        try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mgr.getMediaProjection(resultCode, data)
            if (mp == null) {
                if (finished.compareAndSet(false, true)) reportError("MediaProjection == null")
                return
            }
            projection = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    mainHandler.post { cleanupAndStop() }
                }
            }, mainHandler)

            val thread = HandlerThread("ScreenLensCapture").apply { start() }
            bgThread = thread
            val bgHandler = Handler(thread.looper)

            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            imageReader = reader
            reader.setOnImageAvailableListener({ r ->
                if (finished.get()) return@setOnImageAvailableListener
                val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val plane = image.planes[0]
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * width
                    val rawBmp = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
                    rawBmp.copyPixelsFromBuffer(plane.buffer)
                    val finalBmp = if (rowPadding == 0) {
                        rawBmp
                    } else {
                        Bitmap.createBitmap(rawBmp, 0, 0, width, height).also { rawBmp.recycle() }
                    }

                    // Пропускаем пустой полностью прозрачный первый кадр (бывает на части GPU)
                    if (isTransparentFrame(finalBmp) && emptyFrames < 3) {
                        emptyFrames++
                        finalBmp.recycle()
                        return@setOnImageAvailableListener
                    }

                    if (!finished.compareAndSet(false, true)) {
                        finalBmp.recycle()
                        return@setOnImageAvailableListener
                    }

                    val outFile = File(cacheDir, "last_capture.png")
                    FileOutputStream(outFile).use { finalBmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    finalBmp.recycle()

                    val path = outFile.absolutePath
                    mainHandler.post {
                        cleanupAndStop()
                        val cb = CaptureSession.onCaptured
                        if (cb != null) {
                            cb(path)
                        } else {
                            val openIntent = Intent(this, CropAndTranslateActivity::class.java).apply {
                                putExtra(CropAndTranslateActivity.EXTRA_IMAGE_PATH, path)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                            }
                            startActivity(openIntent)
                        }
                    }
                } catch (e: Exception) {
                    if (finished.compareAndSet(false, true)) {
                        mainHandler.post { reportError(e.message ?: "ошибка обработки кадра") }
                    }
                } finally {
                    image.close()
                }
            }, bgHandler)

            virtualDisplay = mp.createVirtualDisplay(
                "ScreenLensCapture", width, height, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface, null, bgHandler
            )
        } catch (e: Exception) {
            if (finished.compareAndSet(false, true)) {
                reportError(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun isTransparentFrame(bmp: Bitmap): Boolean {
        val xs = intArrayOf(bmp.width / 4, bmp.width / 2, bmp.width * 3 / 4)
        val ys = intArrayOf(bmp.height / 4, bmp.height / 2, bmp.height * 3 / 4)
        for (x in xs) for (y in ys) {
            if (Color.alpha(bmp.getPixel(x, y)) != 0) return false
        }
        return true
    }

    private fun reportError(msg: String) {
        cleanupAndStop()
        val errCb = CaptureSession.onError
        if (errCb != null) {
            errCb(msg)
        } else {
            Toast.makeText(applicationContext, "Ошибка захвата: $msg", Toast.LENGTH_LONG).show()
        }
    }

    private fun cleanupAndStop() {
        mainHandler.removeCallbacks(timeoutRunnable)
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { bgThread?.quitSafely() } catch (_: Exception) {}
        virtualDisplay = null; imageReader = null; projection = null; bgThread = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }
}
