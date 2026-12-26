package com.huaweigms.screenlens

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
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
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private data class TrackedBlock(
    val id: Long,
    val screenRect: Rect,
    val capRect: Rect,
    val originalText: String,
    val translatedText: String,
    val bgColor: Int,
    var anchor: FeatureAnchor?,
    var missedChecks: Int = 0,
    var missedCleanScans: Int = 0
)

private data class PendingBlock(
    val id: Long,
    val screenRect: Rect,
    val capRect: Rect,
    val originalText: String,
    val bgColor: Int
)

private data class FrameSnapshot(
    val bitmap: Bitmap,
    val accumCapX: Int,
    val accumCapY: Int,
    val capW: Int,
    val capH: Int
)

class GameTranslateService : Service() {

    companion object {
        private const val CHANNEL_ID = "screen_lens_game"
        private const val NOTIF_ID = 702
        private const val GRID_STEP = 4
        @Volatile var isRunning = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ocrExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "GameOcrWorker")
    }
    private val translateExecutor = Executors.newFixedThreadPool(6)
    private val ocrDispatcher = ocrExecutor.asCoroutineDispatcher()
    private val translateDispatcher = translateExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + ocrDispatcher)

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs

    private val readerLock = Any()
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var trackerThread: HandlerThread? = null
    private var trackerHandler: Handler? = null
    private var gameOcr: GameOcrSession? = null
    private var overlayView: GameOverlayView? = null
    private var controlBar: LinearLayout? = null

    @Volatile private var screenW = 1080
    @Volatile private var screenH = 2400
    @Volatile private var capW = 640
    @Volatile private var capH = 1420
    @Volatile private var cachedBarRectScreen: Rect? = null
    @Volatile private var sizeDirty = false

    // Двойная буферизация для опорного и текущего кадра без аллокаций
    private var gridBufA: IntArray? = null
    private var gridBufB: IntArray? = null
    private var useBufA = true
    private var refGrid: LumaGrid? = null
    // 2-кадровая история масок оверлея (компенсирует 1-кадровую задержку SurfaceFlinger)
    private var masksPrev2: List<Rect> = emptyList()
    private var masksPrev1: List<Rect> = emptyList()
    private var lastVelDx = 0
    private var lastVelDy = 0
    private val subVelDx = IntArray(4)
    private val subVelDy = IntArray(4)
    private var lastFrameProcessMs = 0L
    private var frameCounter = 0
    private var consecutiveSceneCutFrames = 0

    // Накопленный сдвиг экрана — компенсирует движение текста, пока работает OCR!
    @Volatile private var globalAccumCapX = 0
    @Volatile private var globalAccumCapY = 0
    @Volatile private var snapshotRequest: CompletableDeferred<FrameSnapshot?>? = null
    @Volatile private var snapshotNotBeforeMs = 0L

    private val idGen = AtomicLong(1L)
    private val sessionEpoch = AtomicLong(1L)
    private val sceneEpoch = AtomicLong(1L)
    private val blocksLock = Any()
    private val trackedBlocks = mutableListOf<TrackedBlock>()
    private val pendingBlocks = mutableListOf<PendingBlock>()

    @Volatile private var autoMode = true
    @Volatile private var pendingOcr = true
    @Volatile private var forceCleanNext = false
    @Volatile private var lastMotionMs = 0L
    @Volatile private var lastOcrMs = 0L
    private val ocrBusy = AtomicBoolean(false)

    private val gameLangCycle = listOf("auto", "eng", "latin", "jpn", "chi_sim", "kor", "rus")
    private val modeCycle = listOf("fast", "ai_text", "ai_vision")

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        sizeDirty = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = Prefs(this)
        try { startGameForeground() } catch (e: Exception) {
            Toast.makeText(this, "Ошибка сервиса: ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf(); return START_NOT_STICKY
        }
        val code = CaptureSession.resultCode
        val data = CaptureSession.data
        CaptureSession.data = null
        if (code != Activity.RESULT_OK || data == null) {
            Toast.makeText(this, "Нет разрешения на захват экрана", Toast.LENGTH_SHORT).show()
            stopSelf(); return START_NOT_STICKY
        }
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mgr.getMediaProjection(code, data) ?: run { stopSelf(); return START_NOT_STICKY }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { mainHandler.post { shutdown() } }
        }, mainHandler)

        val (sw, sh) = getCurrentScreenSize()
        applyCaptureDimensions(sw, sh)

        val tThread = HandlerThread("GameMotionTracker", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
        val tHandler = Handler(tThread.looper)
        trackerThread = tThread
        trackerHandler = tHandler

        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ r -> onFrameAvailable(r) }, tHandler)
        imageReader = reader

        virtualDisplay = mp.createVirtualDisplay(
            "ScreenLensGame", capW, capH,
            (resources.displayMetrics.densityDpi * capW / screenW.coerceAtLeast(1)).coerceAtLeast(140),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, tHandler
        )

        setupOverlays()
        isRunning = true
        Toast.makeText(this, "v2.6 (${Prefs.aiModeShortTag(prefs.aiMode)} / Live-трекер) запущен", Toast.LENGTH_SHORT).show()

        scope.launch(ocrDispatcher) {
            gameOcr = GameOcrSession(this@GameTranslateService, prefs.ocrLang, prefs.targetLang)
            pendingOcr = true
        }

        // Фоновый планировщик OCR (не зависит от того, приходят ли новые кадры на статичном экране!)
        scope.launch(ocrDispatcher) {
            delay(180)
            while (isActive && isRunning) {
                try { maybeLaunchOcr() } catch (_: Exception) {}
                delay(45)
            }
        }
        return START_NOT_STICKY
    }

    private fun applyCaptureDimensions(sw: Int, sh: Int) {
        screenW = sw; screenH = sh
        val scale = minOf(1.0f, 640f / minOf(sw, sh).coerceAtLeast(1).toFloat())
        capW = (sw * scale).toInt().coerceAtLeast(360)
        capH = (sh * scale).toInt().coerceAtLeast(360)
    }

    private fun startGameForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Перевод игр", NotificationManager.IMPORTANCE_LOW))
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Huawei Screen Lens — Перевод игр")
            .setContentText("Живой трекинг без задержек и быстрый ИИ-перевод")
            .setSmallIcon(R.drawable.ic_game_tile).build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(NOTIF_ID, notif)
    }

    private fun safeTouchPassAlpha(): Float = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val im = getSystemService(Context.INPUT_SERVICE) as InputManager
        (im.maximumObscuringOpacityForTouch - 0.005f).coerceIn(0.76f, 0.795f)
    } else 1.0f

    private fun setupOverlays() {
        val ov = GameOverlayView(this).apply {
            overlayStyle = prefs.overlayStyle
            visibility = View.GONE
        }
        val ovParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            alpha = safeTouchPassAlpha()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        wm.addView(ov, ovParams); overlayView = ov

        val dp = resources.displayMetrics.density
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding((4 * dp).toInt(), (3 * dp).toInt(), (4 * dp).toInt(), (3 * dp).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E8121624")); cornerRadius = 22f * dp
                setStroke((1.2f * dp).toInt(), Color.parseColor("#00D2FF"))
            }
        }
        val barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = (10 * dp).toInt(); y = (96 * dp).toInt() }

        val dragHandle = makePillBtn("⋮", Color.parseColor("#8E96B0"), 14f)
        val bAuto = makePillBtn("⏸", Color.parseColor("#00D2FF"), 14f)
        val bScan = makePillBtn("↻", Color.WHITE, 14f)
        val bMode = makePillBtn(Prefs.aiModeShortTag(prefs.aiMode), Color.parseColor("#C792EA"), 11f)
        val bStyle = makePillBtn("🎨", Color.parseColor("#FFD166"), 13f)
        val bLang = makePillBtn(Prefs.ocrShortTag(prefs.ocrLang), Color.parseColor("#7CFF9B"), 11f)
        val bZone = makePillBtn(zoneSymbol(prefs.gameScanZone), Color.parseColor("#FFB300"), 14f)
        val bEye = makePillBtn("👁", Color.WHITE, 13f)
        val bClose = makePillBtn("✕", Color.parseColor("#FF5C77"), 13f)

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        dragHandle.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; startX = barParams.x; startY = barParams.y; true }
                MotionEvent.ACTION_MOVE -> {
                    barParams.x = startX + (ev.rawX - downX).toInt()
                    barParams.y = startY + (ev.rawY - downY).toInt()
                    try { wm.updateViewLayout(bar, barParams) } catch (_: Exception) {}
                    updateCachedBarRect(); true
                }
                else -> false
            }
        }
        bAuto.setOnClickListener {
            autoMode = !autoMode; bAuto.text = if (autoMode) "⏸" else "▶"
            Toast.makeText(this, if (autoMode) "Автоперевод: ВКЛ" else "Пауза (жми ↻)", Toast.LENGTH_SHORT).show()
        }
        bScan.setOnClickListener { forceCleanNext = true; pendingOcr = true }
        bScan.setOnLongClickListener {
            clearAllBlocks(); Translator.clearCache(); forceCleanNext = true; pendingOcr = true
            Toast.makeText(this, "Кэш и плашки сброшены", Toast.LENGTH_SHORT).show(); true
        }
        bMode.setOnClickListener {
            val next = modeCycle[(modeCycle.indexOf(prefs.aiMode).coerceAtLeast(0) + 1) % modeCycle.size]
            if (next != "fast" && !prefs.hasAiKey()) {
                Toast.makeText(this, "Добавь API-ключ в приложении", Toast.LENGTH_LONG).show(); return@setOnClickListener
            }
            prefs.aiMode = next; bMode.text = Prefs.aiModeShortTag(next); clearAllBlocks()
            Toast.makeText(this, Prefs.aiModeLabel(next), Toast.LENGTH_SHORT).show()
            forceCleanNext = true; pendingOcr = true
        }
        bStyle.setOnClickListener {
            val next = (prefs.overlayStyle + 1) % 3
            prefs.overlayStyle = next
            ov.overlayStyle = next
            Toast.makeText(this, "Стиль: ${Prefs.overlayStyleShort(next)}", Toast.LENGTH_SHORT).show()
        }
        bLang.setOnClickListener {
            val next = gameLangCycle[(gameLangCycle.indexOf(prefs.ocrLang).coerceAtLeast(0) + 1) % gameLangCycle.size]
            prefs.ocrLang = next; bLang.text = Prefs.ocrShortTag(next); clearAllBlocks()
            Toast.makeText(this, "OCR: ${Prefs.ocrLangLabel(next)}", Toast.LENGTH_SHORT).show()
            scope.launch(ocrDispatcher) { gameOcr?.switchLanguage(next, prefs.targetLang); forceCleanNext = true; pendingOcr = true }
        }
        bZone.setOnClickListener {
            prefs.gameScanZone = (prefs.gameScanZone + 1) % 3; bZone.text = zoneSymbol(prefs.gameScanZone); clearAllBlocks()
            val (w, h) = getCurrentScreenSize()
            ov.showZoneHint(getScanRect(w, h, prefs.gameScanZone))
            mainHandler.postDelayed({ ov.showZoneHint(null) }, 1000)
            forceCleanNext = true; pendingOcr = true
        }
        bEye.setOnClickListener { ov.translationsVisible = !ov.translationsVisible; bEye.alpha = if (ov.translationsVisible) 1f else 0.4f }
        bClose.setOnClickListener { shutdown() }

        listOf(dragHandle, bAuto, bScan, bMode, bStyle, bLang, bZone, bEye, bClose).forEach { bar.addView(it) }
        wm.addView(bar, barParams); controlBar = bar; bar.post { updateCachedBarRect() }
    }

    private fun updateCachedBarRect() {
        val bar = controlBar ?: return; val loc = IntArray(2); bar.getLocationOnScreen(loc)
        cachedBarRectScreen = Rect(loc[0] - 10, loc[1] - 10, loc[0] + bar.width + 10, loc[1] + bar.height + 10)
    }
    private fun makePillBtn(label: String, color: Int, sizeSp: Float): TextView {
        val dp = resources.displayMetrics.density
        return TextView(this).apply { text = label; setTextColor(color); textSize = sizeSp; gravity = Gravity.CENTER; setPadding((5 * dp).toInt(), (4 * dp).toInt(), (5 * dp).toInt(), (4 * dp).toInt()) }
    }
    private fun zoneSymbol(z: Int): String = when (z) { 1 -> "▄"; 2 -> "▣"; else -> "⬚" }
    private fun getScanRect(w: Int, h: Int, zone: Int): Rect = when (zone) {
        1 -> Rect((w * 0.03f).toInt(), (h * 0.56f).toInt(), (w * 0.97f).toInt(), (h * 0.97f).toInt())
        2 -> Rect((w * 0.05f).toInt(), (h * 0.18f).toInt(), (w * 0.95f).toInt(), (h * 0.82f).toInt())
        else -> Rect(0, (h * 0.04f).toInt(), w, (h * 0.96f).toInt())
    }
    private fun clearAllBlocks() {
        sessionEpoch.incrementAndGet(); sceneEpoch.incrementAndGet()
        synchronized(blocksLock) { trackedBlocks.clear(); pendingBlocks.clear() }
        refGrid = null; lastVelDx = 0; lastVelDy = 0
        for (i in subVelDx.indices) { subVelDx[i] = 0; subVelDy[i] = 0 }
        consecutiveSceneCutFrames = 0
        mainHandler.post { overlayView?.updateBlocks(emptyList()) }
    }
    private fun pushOverlaySnapshot() {
        val snap = synchronized(blocksLock) { trackedBlocks.map { TextBlock(Rect(it.screenRect), it.originalText, it.bgColor, it.translatedText) } }
        mainHandler.post { overlayView?.updateBlocks(snap) }
    }

    // Вызывается мгновенно при поступлении каждого нового кадра экрана (0 мс задержки опроса!)
    private fun onFrameAvailable(reader: ImageReader) {
        if (!isRunning) {
            try { reader.acquireLatestImage()?.close() } catch (_: Exception) {}
            return
        }
        val now = SystemClock.uptimeMillis()
        frameCounter++

        if (sizeDirty || frameCounter % 50 == 0) {
            sizeDirty = false
            val (sw, sh) = getCurrentScreenSize()
            if (sw != screenW || sh != screenH) {
                try { reader.acquireLatestImage()?.close() } catch (_: Exception) {}
                clearAllBlocks()
                mainHandler.post { resizeCapture(sw, sh) }
                return
            }
        }

        val pendingReq = snapshotRequest
        val wantSnapNow = pendingReq != null && now >= snapshotNotBeforeMs
        // Не перегружаем CPU на 120 Гц, если не нужен снимок для OCR
        if (!wantSnapNow && now - lastFrameProcessMs < 11L) {
            try { reader.acquireLatestImage()?.close() } catch (_: Exception) {}
            return
        }
        lastFrameProcessMs = now

        val curCapW = capW
        val curCapH = capH
        var currGrid: LumaGrid? = null
        var snapBmp: Bitmap? = null

        synchronized(readerLock) {
            if (reader !== imageReader) return
            val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return
            try {
                val plane = image.planes[0]
                val buf = plane.buffer
                val rStride = plane.rowStride
                val pStride = plane.pixelStride

                val reuse = if (useBufA) gridBufA else gridBufB
                currGrid = GameMotionTracker.buildLumaGridFromBuffer(buf, curCapW, curCapH, rStride, pStride, GRID_STEP, reuse)
                if (useBufA) gridBufA = currGrid!!.data else gridBufB = currGrid!!.data
                useBufA = !useBufA

                if (wantSnapNow) {
                    val rowPixels = (rStride / pStride).coerceAtLeast(curCapW)
                    val raw = Bitmap.createBitmap(rowPixels, curCapH, Bitmap.Config.ARGB_8888)
                    buf.rewind()
                    raw.copyPixelsFromBuffer(buf)
                    snapBmp = if (rowPixels == curCapW) raw else Bitmap.createBitmap(raw, 0, 0, curCapW, curCapH).also { raw.recycle() }
                }
            } catch (_: Exception) {
            } finally {
                image.close()
            }
        }

        val grid = currGrid ?: return
        processMotionOnGrid(grid, now)

        if (wantSnapNow && snapBmp != null) {
            val req = snapshotRequest
            if (req != null && req === pendingReq) {
                snapshotRequest = null
                req.complete(FrameSnapshot(snapBmp!!, globalAccumCapX, globalAccumCapY, curCapW, curCapH))
            } else {
                snapBmp?.recycle()
            }
        }
    }

    private fun processMotionOnGrid(currGrid: LumaGrid, now: Long) {
        val zoneCap = getScanRect(capW, capH, prefs.gameScanZone)
        val scaleX = screenW.toFloat() / capW.toFloat()
        val scaleY = screenH.toFloat() / capH.toFloat()
        val currMasks = buildCurrentGridMasks(scaleX, scaleY, GRID_STEP)
        val pGrid = refGrid

        var advanceRef = true

        if (pGrid != null && pGrid.w == currGrid.w && pGrid.h == currGrid.h) {
            val combinedMasks = masksPrev2 + masksPrev1 + currMasks
            val zoneGrid = Rect(zoneCap.left / GRID_STEP, zoneCap.top / GRID_STEP, zoneCap.right / GRID_STEP, zoneCap.bottom / GRID_STEP)
            val estFull = GameMotionTracker.estimateRegionMotion(pGrid, currGrid, zoneGrid, combinedMasks, lastVelDx, lastVelDy)

            var overlayDirty = false
            var anyMotion = false

            if (estFull.moved) {
                val dxCap = estFull.dxGrid * GRID_STEP
                val dyCap = estFull.dyGrid * GRID_STEP
                lastVelDx = estFull.dxGrid; lastVelDy = estFull.dyGrid
                globalAccumCapX += dxCap; globalAccumCapY += dyCap
                consecutiveSceneCutFrames = 0
                overlayDirty = shiftBlocksInCapRegion(
                    zoneCap, dxCap, dyCap, (dxCap * scaleX).toInt(), (dyCap * scaleY).toInt(),
                    estFull.dxGrid, estFull.dyGrid, zoneCap
                )
                anyMotion = true
            } else {
                lastVelDx = 0; lastVelDy = 0
                val gw = zoneGrid.width(); val gh = zoneGrid.height()
                // 4 независимые зоны: левая колонка (чат), центр (окно/диалог), правая колонка, нижняя полоса
                val subRegions = arrayOf(
                    Rect(zoneGrid.left, zoneGrid.top, zoneGrid.left + (gw * 0.42f).toInt(), zoneGrid.bottom),
                    Rect(zoneGrid.left + (gw * 0.22f).toInt(), zoneGrid.top + (gh * 0.14f).toInt(), zoneGrid.left + (gw * 0.78f).toInt(), zoneGrid.top + (gh * 0.86f).toInt()),
                    Rect(zoneGrid.left + (gw * 0.58f).toInt(), zoneGrid.top, zoneGrid.right, zoneGrid.bottom),
                    Rect(zoneGrid.left, zoneGrid.top + (gh * 0.52f).toInt(), zoneGrid.right, zoneGrid.bottom)
                )
                val movedBlocks = HashSet<Long>()
                for (idx in subRegions.indices) {
                    val srGrid = subRegions[idx]
                    val subCap = Rect(srGrid.left * GRID_STEP, srGrid.top * GRID_STEP, srGrid.right * GRID_STEP, srGrid.bottom * GRID_STEP)
                    val hasHere = synchronized(blocksLock) { trackedBlocks.any { subCap.contains(it.capRect.centerX(), it.capRect.centerY()) } }
                    if (!hasHere) { subVelDx[idx] = 0; subVelDy[idx] = 0; continue }

                    val estSub = GameMotionTracker.estimateRegionMotion(pGrid, currGrid, srGrid, combinedMasks, subVelDx[idx], subVelDy[idx])
                    if (estSub.moved) {
                        val dxCap = estSub.dxGrid * GRID_STEP; val dyCap = estSub.dyGrid * GRID_STEP
                        subVelDx[idx] = estSub.dxGrid; subVelDy[idx] = estSub.dyGrid
                        if (shiftBlocksInCapRegion(subCap, dxCap, dyCap, (dxCap * scaleX).toInt(), (dyCap * scaleY).toInt(), estSub.dxGrid, estSub.dyGrid, zoneCap, movedBlocks)) {
                            overlayDirty = true
                        }
                        anyMotion = true
                    } else {
                        subVelDx[idx] = 0; subVelDy[idx] = 0
                    }
                }

                if (!anyMotion) {
                    // Если сдвиг пока меньше 1 клетки (медленный плавный скролл), держим refGrid, чтобы накопить >=1 клетки!
                    if (estFull.diff0 in 1..4 && estFull.changedRatio < 0.05f) {
                        advanceRef = false
                    } else if (estFull.diff0 >= 5 || estFull.changedRatio >= 0.04f) {
                        pendingOcr = true
                        val isRealSceneCut = estFull.sampleCount >= 18 && estFull.changedRatio >= 0.52f && estFull.diff0 >= 22
                        if (isRealSceneCut) {
                            consecutiveSceneCutFrames++
                            if (consecutiveSceneCutFrames >= 2) {
                                // Подтверждённая смена экрана/меню (2 кадра подряд без скролла)
                                consecutiveSceneCutFrames = 0
                                sceneEpoch.incrementAndGet()
                                forceCleanNext = true
                                if (verifyAnchorsInRegion(currGrid, zoneCap, zoneCap, scaleX, scaleY, combinedMasks, aggressive = true)) {
                                    overlayDirty = true
                                }
                            }
                        } else {
                            consecutiveSceneCutFrames = 0
                            // Мягкая проверка якорей ТОЛЬКО когда экран успокоился (не во время скролла!)
                            if (now - lastMotionMs >= 260L) {
                                if (verifyAnchorsInRegion(currGrid, zoneCap, zoneCap, scaleX, scaleY, combinedMasks, aggressive = false)) {
                                    overlayDirty = true
                                }
                            }
                        }
                    }
                } else {
                    consecutiveSceneCutFrames = 0
                }
            }

            if (anyMotion) { lastMotionMs = now; pendingOcr = true }
            if (overlayDirty) pushOverlaySnapshot()
        }

        // Обновляем якоря только для блоков, у которых их ещё нет, и строго вне масок оверлея
        val allMasks = masksPrev1 + currMasks
        synchronized(blocksLock) {
            for (b in trackedBlocks) {
                if (b.anchor == null) {
                    b.anchor = GameMotionTracker.sampleFeatureAnchor(currGrid, b.capRect, allMasks)
                }
            }
        }

        if (advanceRef) {
            refGrid = currGrid
            masksPrev2 = masksPrev1
            masksPrev1 = buildCurrentGridMasks(scaleX, scaleY, GRID_STEP)
        }
    }

    private suspend fun maybeLaunchOcr() {
        val wantOcr = forceCleanNext || (autoMode && pendingOcr && overlayView?.translationsVisible == true)
        if (!wantOcr || gameOcr == null || ocrBusy.get()) return

        val now = SystemClock.uptimeMillis()
        val isVision = prefs.aiMode == "ai_vision" && prefs.hasAiKey()
        val isScrolling = now - lastMotionMs < 140L
        val minGap = when {
            isVision -> 850L
            isScrolling -> 240L // Инкрементально допереводим новые строки даже во время скролла!
            else -> 90L
        }
        val ready = forceCleanNext || (now - lastOcrMs >= minGap && (!isVision || !isScrolling))
        if (ready && ocrBusy.compareAndSet(false, true)) {
            val doClean = forceCleanNext
            forceCleanNext = false; pendingOcr = false; lastOcrMs = now
            try { runOcrCycle(doClean) } finally { ocrBusy.set(false) }
        }
    }

    private suspend fun requestFreshSnapshot(hideOverlay: Boolean): FrameSnapshot? {
        val deferred = CompletableDeferred<FrameSnapshot?>()
        if (hideOverlay) {
            withContext(Dispatchers.Main) { overlayView?.visibility = View.GONE }
            snapshotNotBeforeMs = SystemClock.uptimeMillis() + 34L
            snapshotRequest = deferred
            val res = withTimeoutOrNull(260L) { deferred.await() }
            if (snapshotRequest === deferred) snapshotRequest = null
            withContext(Dispatchers.Main) {
                if (overlayView?.hasVisibleContent() == true) overlayView?.visibility = View.VISIBLE
            }
            return res
        } else {
            snapshotNotBeforeMs = 0L
            snapshotRequest = deferred
            val res = withTimeoutOrNull(180L) { deferred.await() }
            if (snapshotRequest === deferred) snapshotRequest = null
            return res
        }
    }

    private fun shiftBlocksInCapRegion(
        regionCap: Rect, dxCap: Int, dyCap: Int, dxScr: Int, dyScr: Int,
        dxGrid: Int, dyGrid: Int, zoneCap: Rect, movedIds: MutableSet<Long>? = null
    ): Boolean {
        var changed = false
        synchronized(blocksLock) {
            val it = trackedBlocks.iterator()
            while (it.hasNext()) {
                val b = it.next()
                if ((movedIds != null && b.id in movedIds) || !regionCap.contains(b.capRect.centerX(), b.capRect.centerY())) continue
                b.capRect.offset(dxCap, dyCap); b.screenRect.offset(dxScr, dyScr)
                b.anchor?.let { a -> a.cx += dxGrid; a.cy += dyGrid }
                b.missedChecks = 0
                movedIds?.add(b.id); changed = true
                if (!Rect.intersects(b.capRect, zoneCap)) it.remove()
            }
            val pit = pendingBlocks.iterator()
            while (pit.hasNext()) {
                val p = pit.next()
                if (!regionCap.contains(p.capRect.centerX(), p.capRect.centerY())) continue
                p.capRect.offset(dxCap, dyCap); p.screenRect.offset(dxScr, dyScr)
                if (!Rect.intersects(p.capRect, zoneCap)) pit.remove()
            }
        }
        return changed
    }

    private fun verifyAnchorsInRegion(
        currGrid: LumaGrid, regionCap: Rect, zoneCap: Rect,
        scaleX: Float, scaleY: Float, masks: List<Rect>, aggressive: Boolean
    ): Boolean {
        var changed = false
        synchronized(blocksLock) {
            val it = trackedBlocks.iterator()
            while (it.hasNext()) {
                val b = it.next()
                if (!regionCap.contains(b.capRect.centerX(), b.capRect.centerY())) continue
                val anchor = b.anchor ?: continue
                val res = GameMotionTracker.trackSingleAnchor(currGrid, anchor, masks)
                if (!res.alive) {
                    b.missedChecks++
                    // Удаляем только после 4 промахов подряд (или 2 при подтверждённой смене сцены)
                    val limit = if (aggressive) 2 else 4
                    if (b.missedChecks >= limit) {
                        it.remove(); changed = true
                    }
                } else {
                    b.missedChecks = 0
                    if (res.dxGrid != 0 || res.dyGrid != 0) {
                        val dxCap = res.dxGrid * GRID_STEP; val dyCap = res.dyGrid * GRID_STEP
                        b.capRect.offset(dxCap, dyCap); b.screenRect.offset((dxCap * scaleX).toInt(), (dyCap * scaleY).toInt())
                        anchor.cx += res.dxGrid; anchor.cy += res.dyGrid
                        if (!Rect.intersects(b.capRect, zoneCap)) it.remove()
                        changed = true
                    }
                }
            }
        }
        return changed
    }

    // Маскируем РЕАЛЬНЫЕ отрисованные капсулы из GameOverlayView (включая расширение под русский текст!)
    private fun buildCurrentGridMasks(scaleX: Float, scaleY: Float, step: Int): List<Rect> {
        val list = ArrayList<Rect>(28)
        val rendered = overlayView?.getRenderedMasksScreen().orEmpty()
        for (i in rendered.indices) {
            val sr = rendered[i]
            list.add(
                Rect(
                    ((sr.left / scaleX).toInt() - 14) / step,
                    ((sr.top / scaleY).toInt() - 10) / step,
                    ((sr.right / scaleX).toInt() + 14) / step,
                    ((sr.bottom / scaleY).toInt() + 10) / step
                )
            )
        }
        synchronized(blocksLock) {
            for (b in trackedBlocks) {
                list.add(
                    Rect(
                        (b.capRect.left - 18) / step, (b.capRect.top - 12) / step,
                        (b.capRect.right + 18) / step, (b.capRect.bottom + 12) / step
                    )
                )
            }
        }
        cachedBarRectScreen?.let { bar ->
            list.add(
                Rect(
                    (bar.left / scaleX).toInt() / step - 2, (bar.top / scaleY).toInt() / step - 2,
                    (bar.right / scaleX).toInt() / step + 2, (bar.bottom / scaleY).toInt() / step + 2
                )
            )
        }
        return list
    }

    private suspend fun runOcrCycle(forceClean: Boolean) {
        val startSession = sessionEpoch.get(); val startScene = sceneEpoch.get()
        val barRect = cachedBarRectScreen
        val hasExisting = synchronized(blocksLock) { trackedBlocks.isNotEmpty() }
        val mode = prefs.aiMode

        val snap = requestFreshSnapshot(hideOverlay = (forceClean || mode == "ai_vision") && hasExisting) ?: return
        val fullBmp = snap.bitmap
        val scaleX = screenW.toFloat() / snap.capW.toFloat()
        val scaleY = screenH.toFloat() / snap.capH.toFloat()
        val zoneCap = getScanRect(fullBmp.width, fullBmp.height, prefs.gameScanZone)
        val crop = cropSafe(fullBmp, zoneCap); fullBmp.recycle()

        if (mode == "ai_vision" && prefs.hasAiKey()) {
            val visionBlocks = try { AiOnlineClient.recognizeAndTranslateImage(crop, prefs.targetLang, prefs) } finally { crop.recycle() }
            if (!isRunning || sessionEpoch.get() != startSession || sceneEpoch.get() != startScene) return
            if (visionBlocks != null) {
                val driftX = globalAccumCapX - snap.accumCapX
                val driftY = globalAccumCapY - snap.accumCapY
                val masks = masksPrev1
                synchronized(blocksLock) {
                    trackedBlocks.clear(); pendingBlocks.clear()
                    for (vb in visionBlocks) {
                        val capFull = Rect(
                            vb.rect.left + zoneCap.left + driftX, vb.rect.top + zoneCap.top + driftY,
                            vb.rect.right + zoneCap.left + driftX, vb.rect.bottom + zoneCap.top + driftY
                        )
                        if (!Rect.intersects(capFull, zoneCap)) continue
                        val sr = capFullToScreenRect(capFull, scaleX, scaleY)
                        if (barRect != null && barRect.contains(sr.centerX(), sr.centerY())) continue
                        val anchor = refGrid?.let { GameMotionTracker.sampleFeatureAnchor(it, capFull, masks) }
                        trackedBlocks.add(TrackedBlock(idGen.getAndIncrement(), sr, capFull, vb.originalText, vb.translatedText, vb.bgColor, anchor))
                    }
                }
                pushOverlaySnapshot()
            }
            return
        }

        val ocr = gameOcr ?: run { crop.recycle(); return }
        val barCapLocal = barRect?.let {
            Rect(((it.left / scaleX) - zoneCap.left).toInt(), ((it.top / scaleY) - zoneCap.top).toInt(), ((it.right / scaleX) - zoneCap.left).toInt(), ((it.bottom / scaleY) - zoneCap.top).toInt())
        }
        val activeMasksLocal = if (forceClean) {
            if (barCapLocal != null) listOf(barCapLocal) else emptyList()
        } else {
            val rendered = overlayView?.getRenderedMasksScreen().orEmpty()
            val masks = ArrayList<Rect>(rendered.size + trackedBlocks.size + pendingBlocks.size + 1)
            for (sr in rendered) {
                masks.add(
                    Rect(
                        ((sr.left / scaleX).toInt() - zoneCap.left - 12).coerceAtLeast(0),
                        ((sr.top / scaleY).toInt() - zoneCap.top - 8).coerceAtLeast(0),
                        ((sr.right / scaleX).toInt() - zoneCap.left + 12).coerceAtMost(zoneCap.width()),
                        ((sr.bottom / scaleY).toInt() - zoneCap.top + 8).coerceAtMost(zoneCap.height())
                    )
                )
            }
            synchronized(blocksLock) {
                for (b in trackedBlocks) masks.add(inflatedLocalMask(b.capRect, zoneCap))
                for (p in pendingBlocks) masks.add(inflatedLocalMask(p.capRect, zoneCap))
            }
            if (barCapLocal != null) masks.add(barCapLocal)
            masks
        }

        val rawDetected = try { ocr.recognizeBlocks(crop, activeMasksLocal) } catch (_: Exception) { emptyList() }
        crop.recycle()
        if (!isRunning || sessionEpoch.get() != startSession || sceneEpoch.get() != startScene) return

        // Компенсируем движение экрана, которое произошло ПОКА работал OCR!
        val driftX = globalAccumCapX - snap.accumCapX
        val driftY = globalAccumCapY - snap.accumCapY

        val shiftedDetected = rawDetected.mapNotNull { b ->
            val capFull = Rect(
                b.rect.left + zoneCap.left + driftX, b.rect.top + zoneCap.top + driftY,
                b.rect.right + zoneCap.left + driftX, b.rect.bottom + zoneCap.top + driftY
            )
            if (!Rect.intersects(capFull, zoneCap)) return@mapNotNull null
            val sr = capFullToScreenRect(capFull, scaleX, scaleY)
            if (barRect != null && barRect.contains(sr.centerX(), sr.centerY())) return@mapNotNull null
            Triple(b, capFull, sr)
        }

        val candidates = if (forceClean && hasExisting) {
            reconcileAfterClean(shiftedDetected)
        } else {
            shiftedDetected.filter { (_, _, sr) ->
                synchronized(blocksLock) {
                    trackedBlocks.none { rectsNearOrOverlap(it.screenRect, sr, 12) } &&
                        pendingBlocks.none { rectsNearOrOverlap(it.screenRect, sr, 12) }
                }
            }
        }
        if (candidates.isEmpty()) return

        val target = prefs.targetLang; val toFetch = mutableListOf<PendingBlock>()
        var addedInstant = false; val masks = masksPrev1
        for ((cand, capFull, sr) in candidates) {
            val (hit, cachedVal) = Translator.getCachedGameTranslation(cand.originalText, target)
            if (hit) {
                if (!cachedVal.isNullOrBlank()) {
                    val anchor = refGrid?.let { GameMotionTracker.sampleFeatureAnchor(it, capFull, masks) }
                    synchronized(blocksLock) {
                        trackedBlocks.removeAll { OcrEngine.overlapRatio(it.screenRect, sr) > 0.30f }
                        trackedBlocks.add(TrackedBlock(idGen.getAndIncrement(), sr, capFull, cand.originalText, cachedVal, cand.bgColor, anchor))
                    }
                    addedInstant = true
                }
            } else {
                val pb = PendingBlock(idGen.getAndIncrement(), sr, capFull, cand.originalText, cand.bgColor)
                synchronized(blocksLock) { pendingBlocks.add(pb) }
                toFetch.add(pb)
            }
        }
        if (addedInstant) pushOverlaySnapshot()
        if (toFetch.isEmpty()) return

        if (mode == "ai_text" && prefs.hasAiKey()) {
            scope.launch(translateDispatcher) {
                val aiMap = AiOnlineClient.translateBlocksBatch(toFetch.map { it.id to it.originalText }, target, prefs)
                if (aiMap != null) {
                    applyBatchResult(toFetch, aiMap, target, startSession, startScene, saveToCache = true)
                    return@launch
                }
                translateViaGoogleBatched(toFetch, target, startSession, startScene)
            }
        } else {
            scope.launch(translateDispatcher) {
                translateViaGoogleBatched(toFetch, target, startSession, startScene)
            }
        }
    }

    private fun applyBatchResult(
        toFetch: List<PendingBlock>,
        map: Map<Long, String?>,
        target: String,
        startSession: Long,
        startScene: Long,
        saveToCache: Boolean
    ) {
        val stale = !isRunning || sessionEpoch.get() != startSession || sceneEpoch.get() != startScene
        var updated = false
        synchronized(blocksLock) {
            for (pb in toFetch) {
                val live = pendingBlocks.firstOrNull { it.id == pb.id }
                pendingBlocks.removeAll { it.id == pb.id }
                val tr = map[pb.id]
                if (saveToCache) Translator.putGameCache(pb.originalText, target, tr)
                if (!stale && live != null && !tr.isNullOrBlank()) {
                    val anchor = refGrid?.let { GameMotionTracker.sampleFeatureAnchor(it, live.capRect, masksPrev1) }
                    trackedBlocks.removeAll { OcrEngine.overlapRatio(it.screenRect, live.screenRect) > 0.30f }
                    trackedBlocks.add(TrackedBlock(live.id, Rect(live.screenRect), Rect(live.capRect), live.originalText, tr, live.bgColor, anchor))
                    updated = true
                }
            }
        }
        if (updated) pushOverlaySnapshot()
    }

    private fun translateViaGoogleBatched(toFetch: List<PendingBlock>, target: String, startSession: Long, startScene: Long) {
        for (chunk in toFetch.chunked(10)) {
            val batchRes = Translator.translateGameBatch(chunk.map { it.id to it.originalText }, target)
            if (batchRes != null) {
                applyBatchResult(chunk, batchRes, target, startSession, startScene, saveToCache = false)
            } else {
                for (pb in chunk) {
                    scope.launch(translateDispatcher) {
                        val tr = try { Translator.translateGameBlock(pb.originalText, target) } catch (_: Exception) { null }
                        applyBatchResult(listOf(pb), mapOf(pb.id to tr), target, startSession, startScene, saveToCache = false)
                    }
                }
            }
        }
    }

    // Мягкая сверка: не сносим старый блок из-за одного промаха OCR (удаляем только при новом тексте на том же месте или 2 промахах подряд)
    private fun reconcileAfterClean(
        detected: List<Triple<TextBlock, Rect, Rect>>
    ): List<Triple<TextBlock, Rect, Rect>> {
        val consumed = BooleanArray(detected.size); var changed = false
        synchronized(blocksLock) {
            val it = trackedBlocks.iterator()
            while (it.hasNext()) {
                val ex = it.next(); var bestIdx = -1; var bestOv = 0.20f
                for (i in detected.indices) {
                    if (consumed[i]) continue
                    val ov = OcrEngine.overlapRatio(ex.screenRect, detected[i].third)
                    if (ov > bestOv) { bestOv = ov; bestIdx = i }
                }
                if (bestIdx >= 0) {
                    val (freshBlock, freshCap, freshScr) = detected[bestIdx]
                    if (textSimilarity(ex.originalText, freshBlock.originalText) >= 0.58f) {
                        ex.screenRect.set(freshScr)
                        ex.capRect.set(freshCap)
                        ex.missedCleanScans = 0; ex.missedChecks = 0
                        consumed[bestIdx] = true; changed = true
                    } else {
                        // На этом месте появился другой текст — заменяем старый блок
                        it.remove(); changed = true
                    }
                } else {
                    ex.missedCleanScans++
                    if (ex.missedCleanScans >= 2) {
                        it.remove(); changed = true
                    }
                }
            }
        }
        if (changed) pushOverlaySnapshot()
        return detected.indices.filter { !consumed[it] }.map { detected[it] }
    }

    private fun inflatedLocalMask(capFull: Rect, zoneCap: Rect): Rect {
        val padX = 24; val padY = (capFull.height() * 0.44f).toInt().coerceIn(12, 34)
        return Rect((capFull.left - zoneCap.left - padX).coerceAtLeast(0), (capFull.top - zoneCap.top - padY).coerceAtLeast(0),
            (capFull.right - zoneCap.left + padX).coerceAtMost(zoneCap.width()), (capFull.bottom - zoneCap.top + padY).coerceAtMost(zoneCap.height()))
    }
    private fun rectsNearOrOverlap(a: Rect, b: Rect, margin: Int): Boolean =
        OcrEngine.overlapRatio(Rect(a.left - margin, a.top - margin, a.right + margin, a.bottom + margin), b) > 0.14f
    private fun capFullToScreenRect(capFull: Rect, scaleX: Float, scaleY: Float): Rect = Rect(
        (capFull.left * scaleX).toInt(), (capFull.top * scaleY).toInt(),
        (capFull.right * scaleX).toInt(), (capFull.bottom * scaleY).toInt()
    )
    private fun textSimilarity(a: String, b: String): Float {
        val sa = a.lowercase().filter { it.isLetterOrDigit() }; val sb = b.lowercase().filter { it.isLetterOrDigit() }
        if (sa == sb) return 1f; if (sa.length < 2 || sb.length < 2) return 0f
        val setA = (0 until sa.length - 1).map { sa.substring(it, it + 2) }.toHashSet()
        val setB = (0 until sb.length - 1).map { sb.substring(it, it + 2) }.toHashSet()
        return (2f * setA.count { it in setB }) / (setA.size + setB.size).coerceAtLeast(1)
    }
    private fun cropSafe(bmp: Bitmap, r: Rect): Bitmap {
        val l = r.left.coerceIn(0, bmp.width - 1); val t = r.top.coerceIn(0, bmp.height - 1)
        return Bitmap.createBitmap(bmp, l, t, r.width().coerceIn(1, bmp.width - l), r.height().coerceIn(1, bmp.height - t))
    }
    private fun resizeCapture(sw: Int, sh: Int) {
        synchronized(readerLock) {
            applyCaptureDimensions(sw, sh); refGrid = null; gridBufA = null; gridBufB = null
            try { imageReader?.close() } catch (_: Exception) {}
            val nr = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3)
            trackerHandler?.let { h -> nr.setOnImageAvailableListener({ r -> onFrameAvailable(r) }, h) }
            imageReader = nr
            virtualDisplay?.resize(capW, capH, (resources.displayMetrics.densityDpi * capW / screenW.coerceAtLeast(1)).coerceAtLeast(140))
            virtualDisplay?.surface = nr.surface
        }
    }
    private fun getCurrentScreenSize(): Pair<Int, Int> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        wm.currentWindowMetrics.bounds.let { it.width() to it.height() }
    } else {
        val dm = DisplayMetrics(); @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm); dm.widthPixels to dm.heightPixels
    }
    private fun shutdown() {
        isRunning = false; clearAllBlocks(); scope.cancel()
        snapshotRequest?.cancel(); snapshotRequest = null
        try { gameOcr?.close() } catch (_: Exception) {}
        try { ocrExecutor.shutdownNow() } catch (_: Exception) {}
        try { translateExecutor.shutdownNow() } catch (_: Exception) {}
        try { overlayView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { controlBar?.let { wm.removeView(it) } } catch (_: Exception) {}
        synchronized(readerLock) {
            try { virtualDisplay?.release() } catch (_: Exception) {}
            try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Exception) {}
            try { imageReader?.close() } catch (_: Exception) {}
            try { projection?.stop() } catch (_: Exception) {}
            virtualDisplay = null; imageReader = null; projection = null
        }
        try { trackerThread?.quitSafely() } catch (_: Exception) {}
        trackerThread = null; trackerHandler = null
        gameOcr = null; overlayView = null; controlBar = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }
    override fun onDestroy() { shutdown(); super.onDestroy() }
}
