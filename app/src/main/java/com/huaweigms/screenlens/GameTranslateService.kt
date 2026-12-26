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
import kotlin.math.abs

private data class TrackedBlock(
    val id: Long,
    val screenRect: Rect,
    val capRect: Rect,
    val originalText: String,
    val translatedText: String,
    val bgColor: Int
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
    val capW: Int,
    val capH: Int
)

class GameTranslateService : Service() {

    companion object {
        private const val CHANNEL_ID = "screen_lens_game"
        private const val NOTIF_ID = 702
        private const val GRID_STEP = 6
        @Volatile var isRunning = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ocrExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "GameOcrWorker")
    }
    private val translateExecutor = Executors.newFixedThreadPool(10)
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
    @Volatile private var capW = 800
    @Volatile private var capH = 1780
    @Volatile private var cachedBarRectScreen: Rect? = null
    @Volatile private var sizeDirty = false

    private var gridBufA: IntArray? = null
    private var gridBufB: IntArray? = null
    private var useBufA = true
    private var refGrid: LumaGrid? = null
    private var masksPrev2: List<Rect> = emptyList()
    private var masksPrev1: List<Rect> = emptyList()
    private var lastVelDx = 0
    private var lastVelDy = 0
    private val subVelDx = IntArray(4)
    private val subVelDy = IntArray(4)
    private var lastFrameProcessMs = 0L
    private var frameCounter = 0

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
    @Volatile private var needCleanAfterSettle = false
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
            (resources.displayMetrics.densityDpi * capW / screenW.coerceAtLeast(1)).coerceAtLeast(160),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, tHandler
        )

        setupOverlays()
        isRunning = true
        Toast.makeText(this, "v2.7 (${Prefs.aiModeShortTag(prefs.aiMode)}) запущен", Toast.LENGTH_SHORT).show()

        scope.launch(ocrDispatcher) {
            gameOcr = GameOcrSession(this@GameTranslateService, prefs.ocrLang, prefs.targetLang)
            pendingOcr = true
        }

        scope.launch(ocrDispatcher) {
            delay(180)
            while (isActive && isRunning) {
                try { maybeLaunchOcr() } catch (_: Exception) {}
                delay(40)
            }
        }
        return START_NOT_STICKY
    }

    // Высокое разрешение 800px для чёткого OCR мелких игровых шрифтов
    private fun applyCaptureDimensions(sw: Int, sh: Int) {
        screenW = sw; screenH = sh
        val scale = minOf(1.0f, 800f / minOf(sw, sh).coerceAtLeast(1).toFloat())
        capW = (sw * scale).toInt().coerceAtLeast(420)
        capH = (sh * scale).toInt().coerceAtLeast(420)
    }

    private fun startGameForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Перевод игр", NotificationManager.IMPORTANCE_LOW))
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Huawei Screen Lens — Перевод игр")
            .setContentText("Чёткий OCR, 60 FPS трекинг и чистый перевод активны")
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
        mainHandler.post { overlayView?.updateBlocks(emptyList()) }
    }
    private fun pushOverlaySnapshot() {
        val snap = synchronized(blocksLock) { trackedBlocks.map { TextBlock(Rect(it.screenRect), it.originalText, it.bgColor, it.translatedText) } }
        mainHandler.post { overlayView?.updateBlocks(snap) }
    }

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
        if (!wantSnapNow && now - lastFrameProcessMs < 13L) {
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
                req.complete(FrameSnapshot(snapBmp!!, curCapW, curCapH))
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
                overlayDirty = shiftBlocksInCapRegion(
                    zoneCap, dxCap, dyCap, (dxCap * scaleX).toInt(), (dyCap * scaleY).toInt(), zoneCap
                )
                anyMotion = true
            } else {
                lastVelDx = 0; lastVelDy = 0
                val gw = zoneGrid.width(); val gh = zoneGrid.height()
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
                        if (shiftBlocksInCapRegion(subCap, dxCap, dyCap, (dxCap * scaleX).toInt(), (dyCap * scaleY).toInt(), zoneCap, movedBlocks)) {
                            overlayDirty = true
                        }
                        anyMotion = true
                    } else {
                        subVelDx[idx] = 0; subVelDy[idx] = 0
                    }
                }

                if (!anyMotion) {
                    if (estFull.diff0 in 1..4 && estFull.changedRatio < 0.05f) {
                        advanceRef = false
                    } else if (estFull.diff0 >= 5 || estFull.changedRatio >= 0.04f) {
                        pendingOcr = true
                        // Заметная смена окна/меню -> после остановки делаем 1 чистый проход (никаких призраков!)
                        if (estFull.changedRatio >= 0.28f || estFull.diff0 >= 16) {
                            needCleanAfterSettle = true
                        }
                    }
                }
            }

            if (anyMotion) {
                lastMotionMs = now
                pendingOcr = true
                needCleanAfterSettle = true
            }
            if (overlayDirty) pushOverlaySnapshot()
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
        // НЕ запускаем OCR прямо во время скролла — иначе будут дубли! Ждём 120мс после остановки.
        val settleMs = if (isVision) 220L else 120L
        val minGap = if (isVision) 850L else 140L
        val ready = forceCleanNext || (now - lastMotionMs >= settleMs && now - lastOcrMs >= minGap)

        if (ready && ocrBusy.compareAndSet(false, true)) {
            val doClean = forceCleanNext || needCleanAfterSettle
            forceCleanNext = false; needCleanAfterSettle = false; pendingOcr = false; lastOcrMs = now
            try { runOcrCycle(doClean) } finally { ocrBusy.set(false) }
        }
    }

    private suspend fun requestFreshSnapshot(hideOverlay: Boolean): FrameSnapshot? {
        val deferred = CompletableDeferred<FrameSnapshot?>()
        if (hideOverlay) {
            withContext(Dispatchers.Main) { overlayView?.visibility = View.GONE }
            snapshotNotBeforeMs = SystemClock.uptimeMillis() + 36L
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
        zoneCap: Rect, movedIds: MutableSet<Long>? = null
    ): Boolean {
        var changed = false
        synchronized(blocksLock) {
            val it = trackedBlocks.iterator()
            while (it.hasNext()) {
                val b = it.next()
                if ((movedIds != null && b.id in movedIds) || !regionCap.contains(b.capRect.centerX(), b.capRect.centerY())) continue
                b.capRect.offset(dxCap, dyCap); b.screenRect.offset(dxScr, dyScr)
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

    private fun buildCurrentGridMasks(scaleX: Float, scaleY: Float, step: Int): List<Rect> {
        val list = ArrayList<Rect>(28)
        val rendered = overlayView?.getRenderedMasksScreen().orEmpty()
        for (i in rendered.indices) {
            val sr = rendered[i]
            list.add(
                Rect(
                    ((sr.left / scaleX).toInt() - 12) / step,
                    ((sr.top / scaleY).toInt() - 10) / step,
                    ((sr.right / scaleX).toInt() + 12) / step,
                    ((sr.bottom / scaleY).toInt() + 10) / step
                )
            )
        }
        synchronized(blocksLock) {
            for (b in trackedBlocks) {
                list.add(
                    Rect(
                        (b.capRect.left - 16) / step, (b.capRect.top - 12) / step,
                        (b.capRect.right + 16) / step, (b.capRect.bottom + 12) / step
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

    private suspend fun runOcrCycle(doClean: Boolean) {
        val startSession = sessionEpoch.get()
        val startScene = sceneEpoch.get()
        val barRect = cachedBarRectScreen
        val hasExisting = synchronized(blocksLock) { trackedBlocks.isNotEmpty() }
        val mode = prefs.aiMode

        val snap = requestFreshSnapshot(hideOverlay = (doClean || mode == "ai_vision") && hasExisting) ?: return
        val fullBmp = snap.bitmap
        val scaleX = screenW.toFloat() / snap.capW.toFloat()
        val scaleY = screenH.toFloat() / snap.capH.toFloat()
        val zoneCap = getScanRect(fullBmp.width, fullBmp.height, prefs.gameScanZone)
        val crop = cropSafe(fullBmp, zoneCap); fullBmp.recycle()

        if (mode == "ai_vision" && prefs.hasAiKey()) {
            val visionBlocks = try { AiOnlineClient.recognizeAndTranslateImage(crop, prefs.targetLang, prefs) } finally { crop.recycle() }
            if (!isRunning || sessionEpoch.get() != startSession || sceneEpoch.get() != startScene) return
            if (visionBlocks != null) {
                synchronized(blocksLock) {
                    trackedBlocks.clear(); pendingBlocks.clear()
                    for (vb in visionBlocks) {
                        val capFull = Rect(vb.rect.left + zoneCap.left, vb.rect.top + zoneCap.top, vb.rect.right + zoneCap.left, vb.rect.bottom + zoneCap.top)
                        val sr = capFullToScreenRect(capFull, scaleX, scaleY)
                        if (barRect != null && barRect.contains(sr.centerX(), sr.centerY())) continue
                        addOrReplaceTrackedLocked(TrackedBlock(idGen.getAndIncrement(), sr, capFull, vb.originalText, vb.translatedText, vb.bgColor))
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
        val activeMasksLocal = if (doClean) {
            if (barCapLocal != null) listOf(barCapLocal) else emptyList()
        } else {
            val rendered = overlayView?.getRenderedMasksScreen().orEmpty()
            val masks = ArrayList<Rect>(rendered.size + trackedBlocks.size + pendingBlocks.size + 1)
            for (sr in rendered) {
                masks.add(
                    Rect(
                        ((sr.left / scaleX).toInt() - zoneCap.left - 14).coerceAtLeast(0),
                        ((sr.top / scaleY).toInt() - zoneCap.top - 10).coerceAtLeast(0),
                        ((sr.right / scaleX).toInt() - zoneCap.left + 14).coerceAtMost(zoneCap.width()),
                        ((sr.bottom / scaleY).toInt() - zoneCap.top + 10).coerceAtMost(zoneCap.height())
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
        // Если пользователь начал скроллить, пока шёл OCR — не накладываем устаревшие координаты!
        if (SystemClock.uptimeMillis() - lastMotionMs < 80L) {
            pendingOcr = true
            needCleanAfterSettle = true
            return
        }

        val detected = rawDetected.mapNotNull { b ->
            val capFull = Rect(b.rect.left + zoneCap.left, b.rect.top + zoneCap.top, b.rect.right + zoneCap.left, b.rect.bottom + zoneCap.top)
            val sr = capFullToScreenRect(capFull, scaleX, scaleY)
            if (barRect != null && barRect.contains(sr.centerX(), sr.centerY())) return@mapNotNull null
            Triple(b, capFull, sr)
        }

        val candidates = if (doClean && hasExisting) {
            reconcileCleanStrict(detected)
        } else {
            detected.filter { (cand, _, sr) ->
                synchronized(blocksLock) {
                    trackedBlocks.none { isDuplicateBlock(it.screenRect, it.originalText, sr, cand.originalText) } &&
                        pendingBlocks.none { isDuplicateBlock(it.screenRect, it.originalText, sr, cand.originalText) }
                }
            }
        }
        if (candidates.isEmpty()) return

        val target = prefs.targetLang
        val toFetch = mutableListOf<PendingBlock>()
        var addedInstant = false

        for ((cand, capFull, sr) in candidates) {
            val (hit, cachedVal) = Translator.getCachedGameTranslation(cand.originalText, target)
            if (hit) {
                if (!cachedVal.isNullOrBlank()) {
                    synchronized(blocksLock) {
                        addOrReplaceTrackedLocked(TrackedBlock(idGen.getAndIncrement(), sr, capFull, cand.originalText, cachedVal, cand.bgColor))
                    }
                    addedInstant = true
                }
            } else {
                val pb = PendingBlock(idGen.getAndIncrement(), sr, capFull, cand.originalText, cand.bgColor)
                synchronized(blocksLock) {
                    pendingBlocks.removeAll { isDuplicateBlock(it.screenRect, it.originalText, sr, cand.originalText) }
                    pendingBlocks.add(pb)
                }
                toFetch.add(pb)
            }
        }
        if (addedInstant) pushOverlaySnapshot()
        if (toFetch.isEmpty()) return

        if (mode == "ai_text" && prefs.hasAiKey()) {
            scope.launch(translateDispatcher) {
                val aiMap = AiOnlineClient.translateBlocksBatch(toFetch.map { it.id to it.originalText }, target, prefs)
                if (aiMap != null) {
                    val stale = !isRunning || sessionEpoch.get() != startSession || sceneEpoch.get() != startScene
                    var updated = false
                    synchronized(blocksLock) {
                        for (pb in toFetch) {
                            val live = pendingBlocks.firstOrNull { it.id == pb.id }
                            pendingBlocks.removeAll { it.id == pb.id }
                            val tr = aiMap[pb.id]
                            Translator.putGameCache(pb.originalText, target, tr)
                            if (!stale && live != null && !tr.isNullOrBlank()) {
                                addOrReplaceTrackedLocked(TrackedBlock(live.id, Rect(live.screenRect), Rect(live.capRect), live.originalText, tr, live.bgColor))
                                updated = true
                            }
                        }
                    }
                    if (updated) pushOverlaySnapshot()
                    return@launch
                }
                translateViaGoogleParallel(toFetch, target, startSession, startScene)
            }
        } else {
            translateViaGoogleParallel(toFetch, target, startSession, startScene)
        }
    }

    // Каждый блок переводится Google Translate отдельно в 10 потоков — чисто, точно и быстро (~250мс)
    private fun translateViaGoogleParallel(toFetch: List<PendingBlock>, target: String, startSession: Long, startScene: Long) {
        for (pb in toFetch) {
            scope.launch(translateDispatcher) {
                val tr = try { Translator.translateGameBlock(pb.originalText, target) } catch (_: Exception) { null }
                val stale = !isRunning || sessionEpoch.get() != startSession || sceneEpoch.get() != startScene
                var updated = false
                synchronized(blocksLock) {
                    val live = pendingBlocks.firstOrNull { it.id == pb.id }
                    pendingBlocks.removeAll { it.id == pb.id }
                    if (!stale && live != null && !tr.isNullOrBlank()) {
                        addOrReplaceTrackedLocked(TrackedBlock(live.id, Rect(live.screenRect), Rect(live.capRect), live.originalText, tr, live.bgColor))
                        updated = true
                    }
                }
                if (updated) pushOverlaySnapshot()
            }
        }
    }

    // Жёсткая дедупликация: не допускает ни наложений, ни раздвоения одного и того же текста рядом
    private fun isDuplicateBlock(r1: Rect, t1: String, r2: Rect, t2: String): Boolean {
        val exp = Rect(r1.left - 8, r1.top - 6, r1.right + 8, r1.bottom + 6)
        if (OcrEngine.overlapRatio(exp, r2) > 0.15f) return true
        val dx = abs(r1.centerX() - r2.centerX())
        val dy = abs(r1.centerY() - r2.centerY())
        if (dx < 140 && dy < 75 && textSimilarity(t1, t2) >= 0.72f) return true
        return false
    }

    private fun addOrReplaceTrackedLocked(newBlock: TrackedBlock) {
        trackedBlocks.removeAll { isDuplicateBlock(it.screenRect, it.originalText, newBlock.screenRect, newBlock.originalText) }
        trackedBlocks.add(newBlock)
    }

    // Чистая сверка после остановки скролла: точно привязывает все оставшиеся блоки и убирает ушедшие (0 дублей!)
    private fun reconcileCleanStrict(
        detected: List<Triple<TextBlock, Rect, Rect>>
    ): List<Triple<TextBlock, Rect, Rect>> {
        val consumed = BooleanArray(detected.size)
        var changed = false
        synchronized(blocksLock) {
            pendingBlocks.clear()
            val it = trackedBlocks.iterator()
            while (it.hasNext()) {
                val ex = it.next()
                var bestIdx = -1
                var bestScore = 0f
                for (i in detected.indices) {
                    if (consumed[i]) continue
                    val (fb, _, fsr) = detected[i]
                    val sim = textSimilarity(ex.originalText, fb.originalText)
                    val ov = OcrEngine.overlapRatio(ex.screenRect, fsr)
                    val dist = abs(ex.screenRect.centerX() - fsr.centerX()) + abs(ex.screenRect.centerY() - fsr.centerY())
                    val score = when {
                        ov >= 0.18f && sim >= 0.62f -> 2.0f + ov + sim
                        sim >= 0.80f && dist < 160 -> 1.5f + sim - dist / 400f
                        else -> 0f
                    }
                    if (score > bestScore) { bestScore = score; bestIdx = i }
                }
                if (bestIdx >= 0) {
                    val (_, freshCap, freshScr) = detected[bestIdx]
                    ex.screenRect.set(freshScr)
                    ex.capRect.set(freshCap)
                    consumed[bestIdx] = true
                    changed = true
                } else {
                    it.remove()
                    changed = true
                }
            }
        }
        if (changed) pushOverlaySnapshot()
        return detected.indices.filter { !consumed[it] }.map { detected[it] }
    }

    private fun inflatedLocalMask(capFull: Rect, zoneCap: Rect): Rect {
        val padX = 26; val padY = (capFull.height() * 0.46f).toInt().coerceIn(14, 36)
        return Rect((capFull.left - zoneCap.left - padX).coerceAtLeast(0), (capFull.top - zoneCap.top - padY).coerceAtLeast(0),
            (capFull.right - zoneCap.left + padX).coerceAtMost(zoneCap.width()), (capFull.bottom - zoneCap.top + padY).coerceAtMost(zoneCap.height()))
    }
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
            virtualDisplay?.resize(capW, capH, (resources.displayMetrics.densityDpi * capW / screenW.coerceAtLeast(1)).coerceAtLeast(160))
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
