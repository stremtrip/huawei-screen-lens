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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private data class TrackedBlock(
    val id: Long, val screenRect: Rect, val capRect: Rect,
    val originalText: String, val translatedText: String, val bgColor: Int, var anchor: FeatureAnchor?
)

private data class PendingBlock(
    val id: Long, val screenRect: Rect, val capRect: Rect, val originalText: String, val bgColor: Int
)

class GameTranslateService : Service() {

    companion object {
        private const val CHANNEL_ID = "screen_lens_game"
        private const val NOTIF_ID = 702
        private const val GRID_STEP = 4
        @Volatile var isRunning = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val trackerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY); r.run() }, "GameMotionTracker")
    }
    private val ocrExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "GameOcrWorker")
    }
    private val translateExecutor = Executors.newFixedThreadPool(6)
    private val trackerDispatcher = trackerExecutor.asCoroutineDispatcher()
    private val ocrDispatcher = ocrExecutor.asCoroutineDispatcher()
    private val translateDispatcher = translateExecutor.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + ocrDispatcher)

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs

    private val readerLock = Any()
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var bgThread: HandlerThread? = null
    private var gameOcr: GameOcrSession? = null
    private var overlayView: GameOverlayView? = null
    private var controlBar: LinearLayout? = null

    @Volatile private var screenW = 1080
    @Volatile private var screenH = 2400
    @Volatile private var capW = 640
    @Volatile private var capH = 1420
    @Volatile private var cachedBarRectScreen: Rect? = null
    @Volatile private var sizeDirty = false

    private var gridBufA: IntArray? = null
    private var gridBufB: IntArray? = null
    private var useBufA = true
    private var prevGrid: LumaGrid? = null
    private var prevMasksGrid: List<Rect> = emptyList()
    private var lastVelDx = 0
    private var lastVelDy = 0
    private var frameCounter = 0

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
        bgThread = HandlerThread("GameOcrReader").apply { start() }
        imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3)
        virtualDisplay = mp.createVirtualDisplay(
            "ScreenLensGame", capW, capH,
            (resources.displayMetrics.densityDpi * capW / screenW.coerceAtLeast(1)).coerceAtLeast(140),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface, null, Handler(bgThread!!.looper)
        )
        setupOverlays()
        isRunning = true
        Toast.makeText(this, "v2.5 (${Prefs.aiModeShortTag(prefs.aiMode)} / 60 FPS) запущен", Toast.LENGTH_SHORT).show()
        scope.launch(ocrDispatcher) {
            gameOcr = GameOcrSession(this@GameTranslateService, prefs.ocrLang, prefs.targetLang)
            pendingOcr = true
        }
        scope.launch(trackerDispatcher) {
            delay(120)
            while (isActive && isRunning) {
                val t0 = SystemClock.uptimeMillis()
                try { trackerTick() } catch (_: Exception) {}
                val elapsed = SystemClock.uptimeMillis() - t0
                delay((16L - elapsed).coerceAtLeast(2L))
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
            .setContentText("60 FPS трекинг и быстрый ИИ-перевод активен")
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
        prevGrid = null; lastVelDx = 0; lastVelDy = 0
        mainHandler.post { overlayView?.updateBlocks(emptyList()) }
    }
    private fun pushOverlaySnapshot() {
        val snap = synchronized(blocksLock) { trackedBlocks.map { TextBlock(Rect(it.screenRect), it.originalText, it.bgColor, it.translatedText) } }
        mainHandler.post { overlayView?.updateBlocks(snap) }
    }

    private suspend fun trackerTick() {
        frameCounter++
        if (sizeDirty || frameCounter % 40 == 0) {
            sizeDirty = false
            val (sw, sh) = getCurrentScreenSize()
            if (sw != screenW || sh != screenH) {
                clearAllBlocks(); withContext(Dispatchers.Main) { resizeCapture(sw, sh) }; delay(80); return
            }
        }

        val now = SystemClock.uptimeMillis()
        val currGrid = grabLatestGridFast()
        val zoneCap = getScanRect(capW, capH, prefs.gameScanZone)
        val scaleX = screenW.toFloat() / capW.toFloat()
        val scaleY = screenH.toFloat() / capH.toFloat()

        if (currGrid != null) {
            val currMasksGrid = buildCurrentGridMasks(scaleX, scaleY, GRID_STEP)
            val pGrid = prevGrid
            if (pGrid != null && pGrid.w == currGrid.w && pGrid.h == currGrid.h) {
                val combinedMasks = prevMasksGrid + currMasksGrid
                val zoneGrid = Rect(zoneCap.left / GRID_STEP, zoneCap.top / GRID_STEP, zoneCap.right / GRID_STEP, zoneCap.bottom / GRID_STEP)
                val estFull = GameMotionTracker.estimateRegionMotion(pGrid, currGrid, zoneGrid, combinedMasks, lastVelDx, lastVelDy)
                var overlayDirty = false; var anyMotion = false

                if (estFull.moved) {
                    val dxCap = estFull.dxGrid * GRID_STEP; val dyCap = estFull.dyGrid * GRID_STEP
                    lastVelDx = estFull.dxGrid; lastVelDy = estFull.dyGrid
                    overlayDirty = shiftBlocksInCapRegion(zoneCap, dxCap, dyCap, (dxCap * scaleX).toInt(), (dyCap * scaleY).toInt(), estFull.dxGrid, estFull.dyGrid, zoneCap)
                    anyMotion = true
                } else {
                    lastVelDx = 0; lastVelDy = 0
                    val gw = zoneGrid.width()
                    val subRegions = listOf(
                        Rect(zoneGrid.left, zoneGrid.top, zoneGrid.left + (gw * 0.40f).toInt(), zoneGrid.bottom),
                        Rect(zoneGrid.left + (gw * 0.36f).toInt(), zoneGrid.top, zoneGrid.left + (gw * 0.72f).toInt(), zoneGrid.bottom),
                        Rect(zoneGrid.left + (gw * 0.64f).toInt(), zoneGrid.top, zoneGrid.right, zoneGrid.bottom)
                    )
                    val movedBlocks = HashSet<Long>()
                    for (srGrid in subRegions) {
                        val subCap = Rect(srGrid.left * GRID_STEP, srGrid.top * GRID_STEP, srGrid.right * GRID_STEP, srGrid.bottom * GRID_STEP)
                        val hasHere = synchronized(blocksLock) { trackedBlocks.any { subCap.contains(it.capRect.centerX(), it.capRect.centerY()) } }
                        if (!hasHere) continue
                        val estSub = GameMotionTracker.estimateRegionMotion(pGrid, currGrid, srGrid, combinedMasks)
                        if (estSub.moved) {
                            val dxCap = estSub.dxGrid * GRID_STEP; val dyCap = estSub.dyGrid * GRID_STEP
                            if (shiftBlocksInCapRegion(subCap, dxCap, dyCap, (dxCap * scaleX).toInt(), (dyCap * scaleY).toInt(), estSub.dxGrid, estSub.dyGrid, zoneCap, movedBlocks)) overlayDirty = true
                            anyMotion = true
                        } else if (estSub.diff0 >= 4 || estSub.changedRatio >= 0.035f) {
                            val bigSub = estSub.changedRatio >= 0.24f || estSub.diff0 >= 15
                            if (verifyAnchorsInRegion(currGrid, subCap, zoneCap, scaleX, scaleY, bigSub, movedBlocks)) overlayDirty = true
                            if (bigSub) { sceneEpoch.incrementAndGet(); forceCleanNext = true }
                            pendingOcr = true
                        }
                    }
                    if (!anyMotion && (estFull.diff0 >= 3 || estFull.changedRatio >= 0.025f)) {
                        val bigFull = estFull.changedRatio >= 0.25f || estFull.diff0 >= 15
                        if (bigFull) {
                            if (verifyAnchorsInRegion(currGrid, zoneCap, zoneCap, scaleX, scaleY, true, emptySet())) overlayDirty = true
                            sceneEpoch.incrementAndGet(); forceCleanNext = true
                        }
                        pendingOcr = true
                    }
                }
                if (anyMotion) { lastMotionMs = now; pendingOcr = true }
                if (overlayDirty) pushOverlaySnapshot()
            }
            synchronized(blocksLock) {
                for (b in trackedBlocks) if (b.anchor == null) b.anchor = GameMotionTracker.sampleFeatureAnchor(currGrid, b.capRect, currMasksGrid)
            }
            prevGrid = currGrid
            prevMasksGrid = buildCurrentGridMasks(scaleX, scaleY, GRID_STEP)
        }

        val wantOcr = forceCleanNext || (autoMode && pendingOcr && overlayView?.translationsVisible == true)
        if (wantOcr && gameOcr != null && !ocrBusy.get()) {
            val isVision = prefs.aiMode == "ai_vision" && prefs.hasAiKey()
            val settle = if (isVision) 180L else 45L
            val minGap = if (isVision) 750L else 85L
            val settled = forceCleanNext || (now - lastMotionMs >= settle && now - lastOcrMs >= minGap)
            if (settled && ocrBusy.compareAndSet(false, true)) {
                val doClean = forceCleanNext; forceCleanNext = false; pendingOcr = false; lastOcrMs = now
                scope.launch(ocrDispatcher) { try { runOcrCycle(doClean) } finally { ocrBusy.set(false) } }
            }
        }
    }

    private fun grabLatestGridFast(): LumaGrid? {
        synchronized(readerLock) {
            val reader = imageReader ?: return null
            val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return null
            return try {
                val plane = image.planes[0]
                val reuse = if (useBufA) gridBufA else gridBufB
                val grid = GameMotionTracker.buildLumaGridFromBuffer(
                    plane.buffer, capW, capH, plane.rowStride, plane.pixelStride, GRID_STEP, reuse
                )
                if (useBufA) gridBufA = grid.data else gridBufB = grid.data
                useBufA = !useBufA
                grid
            } catch (_: Exception) { null } finally { image.close() }
        }
    }

    private fun grabLatestBitmapCopy(): Bitmap? {
        synchronized(readerLock) {
            val reader = imageReader ?: return null
            val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return null
            return try {
                val plane = image.planes[0]
                val buf = plane.buffer
                val rStride = plane.rowStride; val pStride = plane.pixelStride
                val rowPixels = (rStride / pStride).coerceAtLeast(capW)
                val raw = Bitmap.createBitmap(rowPixels, capH, Bitmap.Config.ARGB_8888)
                buf.rewind()
                raw.copyPixelsFromBuffer(buf)
                if (rowPixels == capW) raw else Bitmap.createBitmap(raw, 0, 0, capW, capH).also { raw.recycle() }
            } catch (_: Exception) { null } finally { image.close() }
        }
    }

    private suspend fun captureBitmapForOcr(hideOverlay: Boolean): Bitmap? {
        if (hideOverlay) {
            drainReader()
            withContext(Dispatchers.Main) { overlayView?.visibility = View.GONE }
            delay(32)
            var bmp: Bitmap? = null
            for (i in 0 until 6) {
                bmp = grabLatestBitmapCopy()
                if (bmp != null) break
                delay(14)
            }
            withContext(Dispatchers.Main) {
                if (overlayView?.hasVisibleContent() == true) overlayView?.visibility = View.VISIBLE
            }
            return bmp
        }
        var bmp = grabLatestBitmapCopy()
        if (bmp == null) {
            delay(18)
            bmp = grabLatestBitmapCopy()
        }
        return bmp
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
        scaleX: Float, scaleY: Float, strict: Boolean, skipIds: Set<Long>
    ): Boolean {
        var changed = false
        synchronized(blocksLock) {
            val it = trackedBlocks.iterator()
            while (it.hasNext()) {
                val b = it.next()
                if (b.id in skipIds || !regionCap.contains(b.capRect.centerX(), b.capRect.centerY())) continue
                val anchor = b.anchor ?: continue
                val res = GameMotionTracker.trackSingleAnchor(currGrid, anchor, strict)
                if (!res.alive) { it.remove(); changed = true }
                else if (res.dxGrid != 0 || res.dyGrid != 0) {
                    val dxCap = res.dxGrid * GRID_STEP; val dyCap = res.dyGrid * GRID_STEP
                    b.capRect.offset(dxCap, dyCap); b.screenRect.offset((dxCap * scaleX).toInt(), (dyCap * scaleY).toInt())
                    anchor.cx += res.dxGrid; anchor.cy += res.dyGrid
                    if (!Rect.intersects(b.capRect, zoneCap)) it.remove()
                    changed = true
                }
            }
        }
        return changed
    }

    private fun buildCurrentGridMasks(scaleX: Float, scaleY: Float, step: Int): List<Rect> {
        val list = ArrayList<Rect>(20)
        synchronized(blocksLock) {
            for (b in trackedBlocks) list.add(Rect((b.capRect.left - 16) / step, (b.capRect.top - 10) / step, (b.capRect.right + 16) / step, (b.capRect.bottom + 10) / step))
        }
        cachedBarRectScreen?.let { bar ->
            list.add(Rect((bar.left / scaleX).toInt() / step - 2, (bar.top / scaleY).toInt() / step - 2, (bar.right / scaleX).toInt() / step + 2, (bar.bottom / scaleY).toInt() / step + 2))
        }
        return list
    }

    private suspend fun runOcrCycle(forceClean: Boolean) {
        val startSession = sessionEpoch.get(); val startScene = sceneEpoch.get()
        val scaleX = screenW.toFloat() / capW.toFloat(); val scaleY = screenH.toFloat() / capH.toFloat()
        val barRect = cachedBarRectScreen
        val hasExisting = synchronized(blocksLock) { trackedBlocks.isNotEmpty() }
        val mode = prefs.aiMode

        val fullBmp = captureBitmapForOcr(hideOverlay = (forceClean || mode == "ai_vision") && hasExisting) ?: return
        val zoneCap = getScanRect(fullBmp.width, fullBmp.height, prefs.gameScanZone)
        val crop = cropSafe(fullBmp, zoneCap); fullBmp.recycle()

        if (mode == "ai_vision" && prefs.hasAiKey()) {
            val visionBlocks = try { AiOnlineClient.recognizeAndTranslateImage(crop, prefs.targetLang, prefs) } finally { crop.recycle() }
            if (!isRunning || sessionEpoch.get() != startSession || sceneEpoch.get() != startScene) return
            if (visionBlocks != null) {
                val masks = prevMasksGrid
                synchronized(blocksLock) {
                    trackedBlocks.clear(); pendingBlocks.clear()
                    for (vb in visionBlocks) {
                        val sr = toScreenRect(vb.rect, zoneCap, scaleX, scaleY)
                        if (barRect != null && barRect.contains(sr.centerX(), sr.centerY())) continue
                        val capFull = Rect(vb.rect.left + zoneCap.left, vb.rect.top + zoneCap.top, vb.rect.right + zoneCap.left, vb.rect.bottom + zoneCap.top)
                        val anchor = prevGrid?.let { GameMotionTracker.sampleFeatureAnchor(it, capFull, masks) }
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
            val masks = synchronized(blocksLock) {
                val l = ArrayList<Rect>(trackedBlocks.size + pendingBlocks.size + 1)
                for (b in trackedBlocks) l.add(inflatedLocalMask(b.capRect, zoneCap))
                for (p in pendingBlocks) l.add(inflatedLocalMask(p.capRect, zoneCap))
                l
            }
            if (barCapLocal != null) masks + barCapLocal else masks
        }

        val rawDetected = try { ocr.recognizeBlocks(crop, activeMasksLocal) } catch (_: Exception) { emptyList() }
        crop.recycle()
        if (!isRunning || sessionEpoch.get() != startSession || sceneEpoch.get() != startScene) return

        val detected = rawDetected.filter { b ->
            barRect == null || !barRect.contains(toScreenRect(b.rect, zoneCap, scaleX, scaleY).centerX(), toScreenRect(b.rect, zoneCap, scaleX, scaleY).centerY())
        }
        val candidates = if (forceClean && hasExisting) reconcileAfterClean(detected, zoneCap, scaleX, scaleY) else {
            detected.filter { cand ->
                val sr = toScreenRect(cand.rect, zoneCap, scaleX, scaleY)
                synchronized(blocksLock) {
                    trackedBlocks.none { rectsNearOrOverlap(it.screenRect, sr, 14) } && pendingBlocks.none { rectsNearOrOverlap(it.screenRect, sr, 14) }
                }
            }
        }
        if (candidates.isEmpty()) return

        val target = prefs.targetLang; val toFetch = mutableListOf<PendingBlock>()
        var addedInstant = false; val masks = prevMasksGrid
        for (cand in candidates) {
            val capFull = Rect(cand.rect.left + zoneCap.left, cand.rect.top + zoneCap.top, cand.rect.right + zoneCap.left, cand.rect.bottom + zoneCap.top)
            val sr = toScreenRect(cand.rect, zoneCap, scaleX, scaleY)
            val (hit, cachedVal) = Translator.getCachedGameTranslation(cand.originalText, target)
            if (hit) {
                if (!cachedVal.isNullOrBlank()) {
                    val anchor = prevGrid?.let { GameMotionTracker.sampleFeatureAnchor(it, capFull, masks) }
                    synchronized(blocksLock) {
                        trackedBlocks.removeAll { OcrEngine.overlapRatio(it.screenRect, sr) > 0.25f }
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
                    val anchor = prevGrid?.let { GameMotionTracker.sampleFeatureAnchor(it, live.capRect, prevMasksGrid) }
                    trackedBlocks.removeAll { OcrEngine.overlapRatio(it.screenRect, live.screenRect) > 0.25f }
                    trackedBlocks.add(TrackedBlock(live.id, Rect(live.screenRect), Rect(live.capRect), live.originalText, tr, live.bgColor, anchor))
                    updated = true
                }
            }
        }
        if (updated) pushOverlaySnapshot()
    }

    private fun translateViaGoogleBatched(toFetch: List<PendingBlock>, target: String, startSession: Long, startScene: Long) {
        // Пакетами по 10 штук — 1 HTTP-запрос вместо 10!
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

    private fun reconcileAfterClean(detected: List<TextBlock>, zoneCap: Rect, scaleX: Float, scaleY: Float): List<TextBlock> {
        val detScr = detected.map { it to toScreenRect(it.rect, zoneCap, scaleX, scaleY) }
        val consumed = BooleanArray(detScr.size); var changed = false
        synchronized(blocksLock) {
            val it = trackedBlocks.iterator()
            while (it.hasNext()) {
                val ex = it.next(); var bestIdx = -1; var bestOv = 0.22f
                for (i in detScr.indices) {
                    if (consumed[i]) continue
                    val ov = OcrEngine.overlapRatio(ex.screenRect, detScr[i].second)
                    if (ov > bestOv) { bestOv = ov; bestIdx = i }
                }
                if (bestIdx >= 0 && textSimilarity(ex.originalText, detScr[bestIdx].first.originalText) >= 0.65f) {
                    val f = detScr[bestIdx]; ex.screenRect.set(f.second)
                    ex.capRect.set(f.first.rect.left + zoneCap.left, f.first.rect.top + zoneCap.top, f.first.rect.right + zoneCap.left, f.first.rect.bottom + zoneCap.top)
                    consumed[bestIdx] = true; changed = true
                } else { it.remove(); changed = true }
            }
        }
        if (changed) pushOverlaySnapshot()
        return detScr.indices.filter { !consumed[it] }.map { detScr[it].first }
    }

    private fun drainReader() { synchronized(readerLock) { try { imageReader?.acquireLatestImage()?.close() } catch (_: Exception) {} } }

    private fun inflatedLocalMask(capFull: Rect, zoneCap: Rect): Rect {
        val padX = 24; val padY = (capFull.height() * 0.44f).toInt().coerceIn(12, 34)
        return Rect((capFull.left - zoneCap.left - padX).coerceAtLeast(0), (capFull.top - zoneCap.top - padY).coerceAtLeast(0),
            (capFull.right - zoneCap.left + padX).coerceAtMost(zoneCap.width()), (capFull.bottom - zoneCap.top + padY).coerceAtMost(zoneCap.height()))
    }
    private fun rectsNearOrOverlap(a: Rect, b: Rect, margin: Int): Boolean =
        OcrEngine.overlapRatio(Rect(a.left - margin, a.top - margin, a.right + margin, a.bottom + margin), b) > 0.14f
    private fun toScreenRect(capLocal: Rect, zoneCap: Rect, scaleX: Float, scaleY: Float): Rect = Rect(
        ((capLocal.left + zoneCap.left) * scaleX).toInt(), ((capLocal.top + zoneCap.top) * scaleY).toInt(),
        ((capLocal.right + zoneCap.left) * scaleX).toInt(), ((capLocal.bottom + zoneCap.top) * scaleY).toInt()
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
            applyCaptureDimensions(sw, sh); prevGrid = null; gridBufA = null; gridBufB = null
            try { imageReader?.close() } catch (_: Exception) {}
            val nr = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3); imageReader = nr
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
        try { gameOcr?.close() } catch (_: Exception) {}
        try { trackerExecutor.shutdownNow() } catch (_: Exception) {}
        try { ocrExecutor.shutdownNow() } catch (_: Exception) {}
        try { translateExecutor.shutdownNow() } catch (_: Exception) {}
        try { overlayView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { controlBar?.let { wm.removeView(it) } } catch (_: Exception) {}
        synchronized(readerLock) {
            try { virtualDisplay?.release() } catch (_: Exception) {}
            try { imageReader?.close() } catch (_: Exception) {}
            try { projection?.stop() } catch (_: Exception) {}
            virtualDisplay = null; imageReader = null; projection = null
        }
        try { bgThread?.quitSafely() } catch (_: Exception) {}
        gameOcr = null; overlayView = null; controlBar = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }
    override fun onDestroy() { shutdown(); super.onDestroy() }
}
