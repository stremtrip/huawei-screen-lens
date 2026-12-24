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
import android.hardware.input.InputManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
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
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class GameTranslateService : Service() {

    companion object {
        private const val CHANNEL_ID = "screen_lens_game"
        private const val NOTIF_ID = 702
        @Volatile var isRunning = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ocrExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "GameOcrWorker")
    }
    private val ocrDispatcher = ocrExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + ocrDispatcher)

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var gameOcr: GameOcrSession? = null

    private var overlayView: GameOverlayView? = null
    private var controlBar: LinearLayout? = null

    private var screenW = 1080
    private var screenH = 2400
    private var capW = 540
    private var capH = 1200

    @Volatile private var autoMode = true
    @Volatile private var hasActiveBlocks = false
    private val scanning = AtomicBoolean(false)
    private var lastPostOverlayFp: IntArray? = null
    private var lastCapturedCopy: Bitmap? = null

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
        val mp = mgr.getMediaProjection(code, data) ?: run { stopSelf(); return START_NOT_STICKY }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { mainHandler.post { shutdown() } }
        }, mainHandler)

        val (sw, sh) = getCurrentScreenSize()
        screenW = sw; screenH = sh
        capW = (sw / 2).coerceAtLeast(320)
        capH = (sh / 2).coerceAtLeast(320)

        bgThread = HandlerThread("GameOcrReader").apply { start() }
        imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mp.createVirtualDisplay(
            "ScreenLensGame", capW, capH, (resources.displayMetrics.densityDpi / 2).coerceAtLeast(160),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, Handler(bgThread!!.looper)
        )

        setupOverlays()
        isRunning = true
        Toast.makeText(this, "Игровой переводчик запущен", Toast.LENGTH_SHORT).show()

        scope.launch {
            gameOcr = GameOcrSession(this@GameTranslateService)
            delay(500)
            while (isActive && isRunning) {
                if (autoMode && overlayView?.translationsVisible == true) {
                    performScan(force = false)
                }
                delay(1600)
            }
        }
        return START_NOT_STICKY
    }

    private fun startGameForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Перевод игр", NotificationManager.IMPORTANCE_LOW))
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Huawei Screen Lens — Перевод игр")
            .setContentText("Лёгкий перевод поверх экрана активен")
            .setSmallIcon(R.drawable.ic_game_tile)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun safeTouchPassAlpha(): Float {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val im = getSystemService(Context.INPUT_SERVICE) as InputManager
            (im.maximumObscuringOpacityForTouch - 0.02f).coerceIn(0.55f, 0.78f)
        } else {
            0.92f
        }
    }

    private fun setupOverlays() {
        val ov = GameOverlayView(this).apply { visibility = View.GONE }
        val ovParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = safeTouchPassAlpha()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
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
            y = (100 * dp).toInt()
        }

        val dragHandle = makePillBtn("⋮", Color.parseColor("#8E96B0"))
        val bAuto = makePillBtn("⏸", Color.parseColor("#00D2FF"))
        val bScan = makePillBtn("↻", Color.WHITE)
        val bZone = makePillBtn(zoneSymbol(prefs.gameScanZone), Color.parseColor("#FFB300"))
        val bEye = makePillBtn("👁", Color.WHITE)
        val bClose = makePillBtn("✕", Color.parseColor("#FF5C77"))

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
            lastPostOverlayFp = null
            scope.launch { performScan(force = true) }
        }

        bZone.setOnClickListener {
            prefs.gameScanZone = (prefs.gameScanZone + 1) % 3
            bZone.text = zoneSymbol(prefs.gameScanZone)
            lastPostOverlayFp = null
            val label = when (prefs.gameScanZone) {
                1 -> "Зона: низ (диалоги)"
                2 -> "Зона: центр"
                else -> "Зона: весь экран"
            }
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
            val (w, h) = getCurrentScreenSize()
            ov.showZoneHint(getScanRect(w, h, prefs.gameScanZone))
            mainHandler.postDelayed({ ov.showZoneHint(null) }, 1200)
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
        else -> Rect(0, (h * 0.05f).toInt(), w, (h * 0.95f).toInt())
    }

    private suspend fun performScan(force: Boolean) {
        val ocr = gameOcr ?: return
        if (!scanning.compareAndSet(false, true)) return
        try {
            val (sw, sh) = withContext(Dispatchers.Main) { getCurrentScreenSize() }
            if (sw != screenW || sh != screenH) {
                withContext(Dispatchers.Main) { resizeCapture(sw, sh) }
                delay(160)
            }

            // Шаг 1: проверяем кадр БЕЗ скрытия оверлея — если экран не менялся, вообще ничего не мигает
            val preview = acquireFrameBitmap(useFallback = force)
            if (preview == null) return

            val zoneCap = getScanRect(preview.width, preview.height, prefs.gameScanZone)
            val previewCrop = cropSafe(preview, zoneCap)
            preview.recycle()

            val previewFp = computeFingerprint(previewCrop)
            val prevFp = lastPostOverlayFp
            if (!force && prevFp != null && fingerprintDiff(prevFp, previewFp) < 10) {
                previewCrop.recycle()
                return
            }

            // Шаг 2: экран реально изменился (или нажата ↻). Прячем только текст (панель не трогаем)
            val cleanCrop: Bitmap = if (hasActiveBlocks) {
                previewCrop.recycle()
                withContext(Dispatchers.Main) { overlayView?.visibility = View.GONE }
                delay(85)
                val cleanFull = acquireFrameBitmap(useFallback = true)
                if (cleanFull == null) {
                    withContext(Dispatchers.Main) {
                        if (hasActiveBlocks && overlayView?.translationsVisible == true) overlayView?.visibility = View.VISIBLE
                    }
                    return
                }
                cropSafe(cleanFull, zoneCap).also { cleanFull.recycle() }
            } else {
                previewCrop
            }

            val blocks = try {
                ocr.recognizeBlocks(cleanCrop)
            } finally {
                cleanCrop.recycle()
            }

            val barRect = withContext(Dispatchers.Main) { getControlBarRect() }
            val scaleX = screenW.toFloat() / capW.toFloat()
            val scaleY = screenH.toFloat() / capH.toFloat()

            val shifted = blocks.mapNotNull { b ->
                val sr = Rect(
                    ((b.rect.left + zoneCap.left) * scaleX).toInt(),
                    ((b.rect.top + zoneCap.top) * scaleY).toInt(),
                    ((b.rect.right + zoneCap.left) * scaleX).toInt(),
                    ((b.rect.bottom + zoneCap.top) * scaleY).toInt()
                )
                if (barRect != null && barRect.contains(sr.centerX(), sr.centerY())) null
                else TextBlock(sr, b.originalText, b.bgColor)
            }

            if (shifted.isEmpty()) {
                hasActiveBlocks = false
                withContext(Dispatchers.Main) { overlayView?.updateBlocks(emptyList()) }
                lastPostOverlayFp = previewFp
                return
            }

            val translated = Translator.translateBatchCached(shifted.map { it.originalText }, prefs.targetLang)
            shifted.forEachIndexed { idx, b -> b.translatedText = translated.getOrElse(idx) { b.originalText } }

            hasActiveBlocks = true
            withContext(Dispatchers.Main) { overlayView?.updateBlocks(shifted) }

            // Сохраняем эталон кадра уже С переводом, чтобы дальше не мигало на статичной сцене
            delay(180)
            val afterBmp = acquireFrameBitmap(useFallback = false)
            if (afterBmp != null) {
                val afterCrop = cropSafe(afterBmp, zoneCap)
                afterBmp.recycle()
                lastPostOverlayFp = computeFingerprint(afterCrop)
                afterCrop.recycle()
            } else {
                lastPostOverlayFp = previewFp
            }
        } catch (_: Exception) {
            withContext(Dispatchers.Main) {
                if (hasActiveBlocks && overlayView?.translationsVisible == true) overlayView?.visibility = View.VISIBLE
            }
        } finally {
            scanning.set(false)
        }
    }

    private fun cropSafe(bmp: Bitmap, r: Rect): Bitmap {
        val l = r.left.coerceIn(0, bmp.width - 1)
        val t = r.top.coerceIn(0, bmp.height - 1)
        val w = r.width().coerceIn(1, bmp.width - l)
        val h = r.height().coerceIn(1, bmp.height - t)
        return Bitmap.createBitmap(bmp, l, t, w, h)
    }

    private fun getControlBarRect(): Rect? {
        val bar = controlBar ?: return null
        val loc = IntArray(2)
        bar.getLocationOnScreen(loc)
        return Rect(loc[0] - 12, loc[1] - 12, loc[0] + bar.width + 12, loc[1] + bar.height + 12)
    }

    private fun resizeCapture(sw: Int, sh: Int) {
        screenW = sw; screenH = sh
        capW = (sw / 2).coerceAtLeast(320)
        capH = (sh / 2).coerceAtLeast(320)
        lastPostOverlayFp = null
        lastCapturedCopy?.recycle(); lastCapturedCopy = null
        try { imageReader?.close() } catch (_: Exception) {}
        val nr = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        imageReader = nr
        virtualDisplay?.resize(capW, capH, (resources.displayMetrics.densityDpi / 2).coerceAtLeast(160))
        virtualDisplay?.surface = nr.surface
    }

    private fun acquireFrameBitmap(useFallback: Boolean): Bitmap? {
        val reader = imageReader ?: return null
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
        if (image == null) {
            return if (useFallback) lastCapturedCopy?.copy(Bitmap.Config.ARGB_8888, false) else null
        }
        return try {
            val plane = image.planes[0]
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * capW
            val raw = Bitmap.createBitmap(capW + rowPadding / pixelStride, capH, Bitmap.Config.ARGB_8888)
            raw.copyPixelsFromBuffer(plane.buffer)
            val clean = if (rowPadding == 0) raw else Bitmap.createBitmap(raw, 0, 0, capW, capH).also { raw.recycle() }
            lastCapturedCopy?.recycle()
            lastCapturedCopy = clean.copy(Bitmap.Config.ARGB_8888, false)
            clean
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
        hasActiveBlocks = false
        scope.cancel()
        try { gameOcr?.close() } catch (_: Exception) {}
        try { ocrExecutor.shutdownNow() } catch (_: Exception) {}
        try { lastCapturedCopy?.recycle() } catch (_: Exception) {}
        try { overlayView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { controlBar?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        try { bgThread?.quitSafely() } catch (_: Exception) {}
        gameOcr = null; lastCapturedCopy = null; overlayView = null; controlBar = null
        virtualDisplay = null; imageReader = null; projection = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }
}
