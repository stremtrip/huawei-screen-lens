package com.huaweigms.screenlens

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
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
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class GameTranslateService : Service() {

    companion object {
        private const val CHANNEL_ID = "screen_lens_game"
        private const val NOTIF_ID = 702
        @Volatile var isRunning = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null

    private var overlayView: GameOverlayView? = null
    private var controlBar: LinearLayout? = null
    private var btnAuto: TextView? = null
    private var btnEye: TextView? = null
    private var btnZone: TextView? = null

    private var curW = 1080
    private var curH = 2400
    private var autoMode = true
    private val scanning = AtomicBoolean(false)
    private var lastFingerprint: IntArray? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = Prefs(this)

        try {
            startGameForeground()
        } catch (e: Exception) {
            Toast.makeText(this, "Ошибка сервиса: ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        val code = CaptureSession.resultCode
        val data = CaptureSession.data
        CaptureSession.data = null
        if (code != Activity.RESULT_OK || data == null) {
            Toast.makeText(this, "Нет разрешения на захват экрана", Toast.LENGTH_SHORT).show()
            stopSelf()
            return START_NOT_STICKY
        }

        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mgr.getMediaProjection(code, data)
        if (mp == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { mainHandler.post { shutdown() } }
        }, mainHandler)

        val (w, h) = getCurrentScreenSize()
        curW = w; curH = h
        bgThread = HandlerThread("GameOcrReader").apply { start() }
        imageReader = ImageReader.newInstance(curW, curH, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mp.createVirtualDisplay(
            "ScreenLensGame", curW, curH, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, Handler(bgThread!!.looper)
        )

        setupOverlays()
        isRunning = true
        Toast.makeText(this, "Игровой переводчик запущен", Toast.LENGTH_SHORT).show()

        scope.launch {
            delay(700)
            while (isActive && isRunning) {
                if (autoMode && overlayView?.translationsVisible == true) {
                    performScan(force = false)
                }
                delay(2800)
            }
        }
        return START_NOT_STICKY
    }

    private fun startGameForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Перевод игр", NotificationManager.IMPORTANCE_LOW))
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Huawei Screen Lens — Перевод игр")
            .setContentText("Автоматический перевод текста поверх экрана активен")
            .setSmallIcon(R.drawable.ic_game_tile)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun setupOverlays() {
        val ov = GameOverlayView(this)
        val ovParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        wm.addView(ov, ovParams)
        overlayView = ov

        val dp = resources.displayMetrics.density
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((6 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt(), (4 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E0141829"))
                cornerRadius = 22f * dp
                setStroke((1.5f * dp).toInt(), Color.parseColor("#00D2FF"))
            }
        }

        val barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16 * dp).toInt()
            y = (110 * dp).toInt()
        }

        val dragHandle = makePillBtn("⋮", Color.parseColor("#8E96B0"))
        val bAuto = makePillBtn("⏸", Color.parseColor("#00D2FF"))
        val bScan = makePillBtn("↻", Color.WHITE)
        val bZone = makePillBtn(zoneSymbol(prefs.gameScanZone), Color.parseColor("#FFB300"))
        val bEye = makePillBtn("👁", Color.WHITE)
        val bClose = makePillBtn("✕", Color.parseColor("#FF5C77"))

        btnAuto = bAuto; btnEye = bEye; btnZone = bZone

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        dragHandle.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; startX = barParams.x; startY = barParams.y; true }
                MotionEvent.ACTION_MOVE -> {
                    barParams.x = startX + (ev.rawX - downX).toInt()
                    barParams.y = startY + (ev.rawY - downY).toInt()
                    try { wm.updateViewLayout(bar, barParams) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }

        bAuto.setOnClickListener {
            autoMode = !autoMode
            bAuto.text = if (autoMode) "⏸" else "▶"
            Toast.makeText(this, if (autoMode) "Автоперевод: ВКЛ" else "Автоперевод: пауза (жми ↻)", Toast.LENGTH_SHORT).show()
        }

        bScan.setOnClickListener {
            lastFingerprint = null
            scope.launch { performScan(force = true) }
        }

        bZone.setOnClickListener {
            prefs.gameScanZone = (prefs.gameScanZone + 1) % 3
            bZone.text = zoneSymbol(prefs.gameScanZone)
            lastFingerprint = null
            val label = when (prefs.gameScanZone) {
                1 -> "Зона: низ экрана (диалоги и субтитры)"
                2 -> "Зона: центр экрана"
                else -> "Зона: весь экран"
            }
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
            val (w, h) = getCurrentScreenSize()
            ov.showZoneHint(getScanRect(w, h, prefs.gameScanZone))
            mainHandler.postDelayed({ ov.showZoneHint(null) }, 1400)
            scope.launch { performScan(force = true) }
        }

        bEye.setOnClickListener {
            ov.translationsVisible = !ov.translationsVisible
            bEye.alpha = if (ov.translationsVisible) 1.0f else 0.4f
        }

        bClose.setOnClickListener { shutdown() }

        listOf(dragHandle, bAuto, bScan, bZone, bEye, bClose).forEach { bar.addView(it) }
        wm.addView(bar, barParams)
        controlBar = bar
    }

    private fun makePillBtn(label: String, color: Int): TextView {
        val dp = resources.displayMetrics.density
        return TextView(this).apply {
            text = label
            setTextColor(color)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding((9 * dp).toInt(), (5 * dp).toInt(), (9 * dp).toInt(), (5 * dp).toInt())
        }
    }

    private fun zoneSymbol(z: Int): String = when (z) { 1 -> "▄"; 2 -> "▣"; else -> "⬚" }

    private fun getScanRect(w: Int, h: Int, zone: Int): Rect = when (zone) {
        1 -> Rect((w * 0.04f).toInt(), (h * 0.58f).toInt(), (w * 0.96f).toInt(), (h * 0.96f).toInt())
        2 -> Rect((w * 0.06f).toInt(), (h * 0.20f).toInt(), (w * 0.94f).toInt(), (h * 0.80f).toInt())
        else -> Rect(0, (h * 0.04f).toInt(), w, (h * 0.96f).toInt())
    }

    private suspend fun performScan(force: Boolean) {
        if (!scanning.compareAndSet(false, true)) return
        try {
            val (w, h) = withContext(Dispatchers.Main) { getCurrentScreenSize() }
            if (w != curW || h != curH) {
                withContext(Dispatchers.Main) { resizeCapture(w, h) }
                delay(150)
            }

            // Прячем наш оверлей на ~90мс, чтобы захватить чистый кадр игры без русского слоя
            withContext(Dispatchers.Main) {
                overlayView?.visibility = View.INVISIBLE
                controlBar?.visibility = View.INVISIBLE
            }
            delay(95)

            val fullBmp = acquireFrameBitmap()

            withContext(Dispatchers.Main) {
                overlayView?.visibility = View.VISIBLE
                controlBar?.visibility = View.VISIBLE
            }

            if (fullBmp == null) return

            val zoneRect = getScanRect(fullBmp.width, fullBmp.height, prefs.gameScanZone)
            val cropped = Bitmap.createBitmap(
                fullBmp,
                zoneRect.left.coerceIn(0, fullBmp.width - 1),
                zoneRect.top.coerceIn(0, fullBmp.height - 1),
                zoneRect.width().coerceIn(1, fullBmp.width - zoneRect.left),
                zoneRect.height().coerceIn(1, fullBmp.height - zoneRect.top)
            )
            fullBmp.recycle()

            val fp = computeFingerprint(cropped)
            val prev = lastFingerprint
            if (!force && prev != null && fingerprintDiff(prev, fp) < 5) {
                cropped.recycle()
                return
            }
            lastFingerprint = fp

            val blocks = try {
                OcrEngine.recognizeBlocks(this, cropped, lang = "eng", fastMode = true, onlyEnglish = true)
            } finally {
                cropped.recycle()
            }

            if (blocks.isEmpty()) {
                withContext(Dispatchers.Main) { overlayView?.updateBlocks(emptyList()) }
                return
            }

            // Переводим в глобальные координаты экрана и переводим пачкой с кэшем
            val shifted = blocks.map { b ->
                TextBlock(
                    Rect(b.rect.left + zoneRect.left, b.rect.top + zoneRect.top, b.rect.right + zoneRect.left, b.rect.bottom + zoneRect.top),
                    b.originalText,
                    b.bgColor
                )
            }
            val translated = Translator.translateBatchCached(shifted.map { it.originalText }, prefs.targetLang)
            shifted.forEachIndexed { idx, b -> b.translatedText = translated.getOrElse(idx) { b.originalText } }

            withContext(Dispatchers.Main) { overlayView?.updateBlocks(shifted) }
        } catch (_: Exception) {
            withContext(Dispatchers.Main) {
                overlayView?.visibility = View.VISIBLE
                controlBar?.visibility = View.VISIBLE
            }
        } finally {
            scanning.set(false)
        }
    }

    private fun resizeCapture(w: Int, h: Int) {
        curW = w; curH = h
        lastFingerprint = null
        try { imageReader?.close() } catch (_: Exception) {}
        val nr = ImageReader.newInstance(curW, curH, PixelFormat.RGBA_8888, 2)
        imageReader = nr
        virtualDisplay?.resize(curW, curH, resources.displayMetrics.densityDpi)
        virtualDisplay?.surface = nr.surface
    }

    private fun acquireFrameBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return null
        return try {
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * curW
            val raw = Bitmap.createBitmap(curW + rowPadding / pixelStride, curH, Bitmap.Config.ARGB_8888)
            raw.copyPixelsFromBuffer(plane.buffer)
            if (rowPadding == 0) raw else Bitmap.createBitmap(raw, 0, 0, curW, curH).also { raw.recycle() }
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }
    }

    private fun computeFingerprint(bmp: Bitmap): IntArray {
        val grid = 12
        val out = IntArray(grid * grid)
        val stepX = (bmp.width / grid).coerceAtLeast(1)
        val stepY = (bmp.height / grid).coerceAtLeast(1)
        var i = 0
        for (gy in 0 until grid) {
            val y = (gy * stepY + stepY / 2).coerceAtMost(bmp.height - 1)
            for (gx in 0 until grid) {
                val x = (gx * stepX + stepX / 2).coerceAtMost(bmp.width - 1)
                val p = bmp.getPixel(x, y)
                out[i++] = (Color.red(p) * 30 + Color.green(p) * 59 + Color.blue(p) * 11) / 100
            }
        }
        return out
    }

    private fun fingerprintDiff(a: IntArray, b: IntArray): Int {
        var sum = 0
        for (i in a.indices) sum += abs(a[i] - b[i])
        return sum / a.size
    }

    private fun getCurrentScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    private fun shutdown() {
        isRunning = false
        scope.cancel()
        try { overlayView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { controlBar?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { bgThread?.quitSafely() } catch (_: Exception) {}
        overlayView = null; controlBar = null; virtualDisplay = null; imageReader = null; projection = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }
}
